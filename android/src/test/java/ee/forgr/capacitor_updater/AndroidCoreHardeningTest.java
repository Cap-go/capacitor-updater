package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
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
import androidx.lifecycle.MutableLiveData;
import androidx.work.Data;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import androidx.work.WorkerParameters;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginConfig;
import com.google.common.util.concurrent.ListenableFuture;
import ee.forgr.capacitor_updater.Compat.CompletableFuture;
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
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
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

        doThrow(new RuntimeException("boom"))
            .when(updater)
            .unzip(anyString(), any(File.class), anyString(), anyInt(), any(Compat.BooleanSupplier.class));
        assertFalse(updater.finishDownload("id12345678", "archive1.zip", "1.0.1", "", checksum, false, false));
        assertFalse("Downloaded archive must be cleaned up on RuntimeException", zipFile.exists());
        verify(updater, times(1)).notifyListeners(org.mockito.ArgumentMatchers.eq("downloadFailed"), org.mockito.ArgumentMatchers.anyMap());

        File zipFile2 = new File(docs, "archive2.zip");
        writeSimpleZip(zipFile2, "index.html", "hello2");
        String checksum2 = CryptoCipher.calcChecksum(zipFile2);

        doThrow(new OutOfMemoryError("oom"))
            .when(updater)
            .unzip(anyString(), any(File.class), anyString(), anyInt(), any(Compat.BooleanSupplier.class));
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
            Runnable.class,
            Runnable.class
        );
        dispatch.setAccessible(true);

        CountDownLatch settled = new CountDownLatch(1);
        Thread caller = Thread.currentThread();
        var retiredOn = new java.util.concurrent.atomic.AtomicReference<Thread>();
        dispatch.invoke(
            updater,
            finalization,
            (Runnable) () -> retiredOn.set(Thread.currentThread()),
            (Runnable) () -> {
                throw new AssertionError("unexpected fatal error");
            },
            (Runnable) settled::countDown
        );

        assertTrue("Cancelled/fallback settlement must run when completion throws Throwable", settled.await(5, TimeUnit.SECONDS));
        assertNotNull(retiredOn.get());
        assertNotSame("Snapshot retirement must run off the caller thread", caller, retiredOn.get());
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
        Files.write(infoFile.toPath(), "1.0.0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));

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
        Files.write(infoFile.toPath(), "1.0.0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));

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
        Files.write(tempFile.toPath(), "partial".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(infoFile.toPath(), "1.0.0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));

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
    public void orphanScansRespectCancellationAndEntryTypes() throws Exception {
        Path root = temporary.newFolder("mixed-root").toPath();
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.documentsDir = root.toFile();
        Path unzip = Files.createDirectory(root.resolve("capgo_unzip_old"));
        Path target = Files.createDirectory(root.resolve("app-data"));
        Path keep = Files.createFile(target.resolve("index.html"));
        Path staging = Files.createSymbolicLink(root.resolve("capgo_manifest_1234567890"), target);
        Path legacy = Files.createSymbolicLink(root.resolve("abcdefghij"), target);
        Path manifestFile = Files.createFile(root.resolve("capgo_manifest_abcdefghij"));
        Path unzipFile = Files.createFile(root.resolve("capgo_unzip_file"));
        Path zipDirectory = Files.createDirectory(root.resolve("temp_1234567890.tmp"));
        Path invalid = Files.createDirectory(root.resolve("12345-7890"));
        Files.createFile(invalid.resolve("index.html"));
        assertTrue(invalid.toFile().setLastModified(1L));

        Thread cancelled = mock(Thread.class);
        when(cancelled.isInterrupted()).thenReturn(true);
        updater.cleanupOrphanedManifestStagingFolders(cancelled);
        updater.cleanupOrphanedTempFolders(cancelled);
        assertTrue(Files.isSymbolicLink(staging));
        assertTrue(Files.isDirectory(unzip));

        updater.sweepAbandonedZips();
        updater.cleanupOrphanedManifestStagingFolders(null);
        updater.cleanupOrphanedTempFolders(null);
        assertFalse(Files.isSymbolicLink(staging));
        assertFalse(Files.exists(unzip));
        assertTrue(Files.isSymbolicLink(legacy));
        assertTrue(Files.exists(keep));
        assertTrue(Files.isRegularFile(manifestFile));
        assertTrue(Files.isRegularFile(unzipFile));
        assertTrue(Files.isDirectory(zipDirectory));
        assertTrue(Files.isDirectory(invalid));
        updater.shutdown(false);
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

        Files.write(orphanTemp.toPath(), "x".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(orphanInfo.toPath(), "1.0.0".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(activeTemp.toPath(), "y".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(activeInfo.toPath(), "2.0.0".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(unrelated.toPath(), "z".getBytes(java.nio.charset.StandardCharsets.UTF_8));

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

        // Terminal certificate/handshake/peer TLS failures stay permanent; read-time SSLException resets stay retryable.
        assertTrue(DownloadService.isPermanentZipIOException(new javax.net.ssl.SSLHandshakeException("handshake failed")));
        assertTrue(DownloadService.isPermanentZipIOException(new javax.net.ssl.SSLPeerUnverifiedException("hostname mismatch")));
        assertTrue(DownloadService.isPermanentZipIOException(new javax.net.ssl.SSLKeyException("bad key")));
        assertTrue(
            DownloadService.isPermanentZipIOException(new IOException(new java.security.cert.CertificateException("untrusted cert")))
        );
        assertFalse(
            DownloadService.isPermanentZipIOException(
                new SSLException("Read error: I/O error during system call, Connection reset by peer")
            )
        );
        assertFalse(DownloadService.isRetryableManifestError(new javax.net.ssl.SSLHandshakeException("handshake failed")));
        assertFalse(DownloadService.isRetryableManifestError(new javax.net.ssl.SSLPeerUnverifiedException("hostname mismatch")));
        assertFalse(
            DownloadService.isRetryableManifestError(
                new SSLException("wrapped certificate failure", new java.security.cert.CertificateException("untrusted cert"))
            )
        );
        assertTrue(
            DownloadService.isRetryableManifestError(new SSLException("Read error: I/O error during system call, Connection reset by peer"))
        );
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
    public void terminalManifestFailureCancelsBlockedPeerWithoutReportingAnotherFailure() throws Exception {
        DownloadService.setHttpsOnly(false);
        Logger logger = mock(Logger.class);
        DownloadService.setLogger(logger);
        Context context = RuntimeEnvironment.getApplication();
        WorkerParameters params = mock(WorkerParameters.class);
        when(params.getId()).thenReturn(UUID.randomUUID());
        when(params.getInputData()).thenReturn(Data.EMPTY);
        when(params.getProgressUpdater()).thenReturn((app, work, progress) -> DownloadProgressTest.ProgressWrite.done());
        DownloadService worker = new DownloadService(context, params);
        File cache = new File(context.getCacheDir(), "capgo_downloads");
        assertTrue(cache.isDirectory() || cache.mkdirs());
        byte[] complete = "savedtail".getBytes(StandardCharsets.UTF_8);
        String hash = CryptoCipher.sha256Hex(complete, 0, complete.length);
        File partial = DownloadService.manifestPartialFile(cache, worker.getId().toString(), hash, "slow.js");
        Files.write(partial.toPath(), "saved".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        CountDownLatch requested = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> range = new AtomicReference<>();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (
            TestHttpServer slow = new TestHttpServer((line, headers, out) -> {
                range.set(headers.get("range"));
                requested.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            TestHttpServer missing = new TestHttpServer((line, headers, out) -> {
                try {
                    requested.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            });
            TestHttpServer retry = new TestHttpServer((line, headers, out) -> {
                range.set(headers.get("range"));
                out.write(
                    "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 5-8/9\r\nContent-Length: 4\r\n\r\ntail".getBytes(
                        StandardCharsets.US_ASCII
                    )
                );
            })
        ) {
            JSONArray manifest = new JSONArray()
                .put(new JSONObject().put("file_name", "slow.js").put("file_hash", hash).put("download_url", slow.url()))
                .put(new JSONObject().put("file_name", "missing.js").put("file_hash", hash).put("download_url", missing.url()));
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
            // The first future cannot finish until the second task cancels its call.
            Future<InvocationTargetException> failure = executor.submit(() ->
                assertThrows(InvocationTargetException.class, () ->
                    method.invoke(worker, "id12345678", temporary.getRoot().getAbsolutePath(), "dest", "1.0.0", "", "", manifest)
                )
            );
            assertTrue(requested.await(5, TimeUnit.SECONDS));
            assertTrue(failure.get(5, TimeUnit.SECONDS).getCause().getMessage().contains("One or more files failed"));
            assertEquals("bytes=5-", range.get());
            assertEquals("saved", new String(Files.readAllBytes(partial.toPath()), java.nio.charset.StandardCharsets.UTF_8));
            verify(logger).error(org.mockito.ArgumentMatchers.startsWith("Error processing file: missing.js "));
            verify(logger, times(1)).error(org.mockito.ArgumentMatchers.startsWith("Error processing file: "));

            // Retry under the same WorkManager ID. The peer must have released its partial.
            range.set(null);
            manifest.remove(1);
            manifest.getJSONObject(0).put("download_url", retry.url());
            method.invoke(
                new DownloadService(context, params),
                "id12345678",
                temporary.getRoot().getAbsolutePath(),
                "dest",
                "1.0.0",
                "",
                "",
                manifest
            );
            assertEquals("bytes=5-", range.get());
            assertEquals(
                "savedtail",
                new String(
                    Files.readAllBytes(new File(temporary.getRoot(), "dest/slow.js").toPath()),
                    java.nio.charset.StandardCharsets.UTF_8
                )
            );
            assertFalse(partial.exists());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    public void manifestCancellationGuardsRegistrationAndResponseHandoff() throws Exception {
        DownloadService worker = new DownloadService(RuntimeEnvironment.getApplication(), mock(WorkerParameters.class));
        Method execute = DownloadService.class.getDeclaredMethod("executeTrackedCall", Call.class, Compat.BooleanSupplier.class);
        execute.setAccessible(true);

        // A cancellation sweep can finish between the initial check and registration.
        Call late = mock(Call.class);
        AtomicBoolean cancelled = new AtomicBoolean();
        Compat.BooleanSupplier duringRegistration = () -> cancelled.getAndSet(true);
        InvocationTargetException before = assertThrows(InvocationTargetException.class, () ->
            execute.invoke(worker, late, duringRegistration)
        );
        assertEquals("download_stopped", before.getCause().getMessage());
        verify(late).cancel();
        verify(late, times(0)).execute();

        // OkHttp can still return headers when cancellation races with execute().
        cancelled.set(false);
        Call inFlight = mock(Call.class);
        Response response = mock(Response.class);
        when(inFlight.execute()).thenAnswer((invocation) -> {
            cancelled.set(true);
            return response;
        });
        Compat.BooleanSupplier duringRequest = cancelled::get;
        InvocationTargetException after = assertThrows(InvocationTargetException.class, () ->
            execute.invoke(worker, inFlight, duringRequest)
        );
        assertEquals("download_stopped", after.getCause().getMessage());
        verify(inFlight).cancel();
        verify(response).close();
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
    public void workerStartupSweepsExpiredManifestPartialsButKeepsRecentTransfers() throws Exception {
        Context context = mock(Context.class);
        File cache = temporary.newFolder("cache");
        when(context.getCacheDir()).thenReturn(cache);
        File downloads = new File(cache, "capgo_downloads");
        assertTrue(downloads.mkdir());
        File partial = DownloadService.manifestPartialFile(downloads, "expired", "hash", "index.html");
        File fresh = new File(downloads, partial.getName() + ".fresh-1.tmp");
        File recent = DownloadService.manifestPartialFile(downloads, "recent", "hash", "index.html");
        assertTrue(recent.createNewFile());
        for (File expired : List.of(partial, fresh)) {
            assertTrue(expired.createNewFile());
            assertTrue(expired.setLastModified(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2)));
        }
        new DownloadService(context, mock(WorkerParameters.class));
        assertFalse(partial.exists());
        assertFalse(fresh.exists());
        assertTrue(recent.isFile());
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
    public void writeFileAtomicKeepsSmallReadsThroughEofAndGrowsForLargeFiles() throws Exception {
        File out = temporary.newFile();
        for (int size : new int[] { 0, 2048, 8192, 8193, 2 * 1024 * 1024 }) {
            byte[] data = new byte[size];
            new java.util.Random(42).nextBytes(data);
            AtomicInteger largestRead = new AtomicInteger();
            InputStream input = new ByteArrayInputStream(data) {
                @Override
                public int read(byte[] b, int off, int len) {
                    largestRead.accumulateAndGet(len, Math::max);
                    return super.read(b, off, len);
                }
            };
            DownloadService.writeFileAtomic(out, input, CryptoCipher.calcChecksum(new ByteArrayInputStream(data)), size);
            assertEquals(size <= 8193 ? 8192 : CryptoCipher.ioBufferBytes(), largestRead.get());
            assertArrayEquals(data, Files.readAllBytes(out.toPath()));
        }
    }

    @Test
    public void writeFileAtomicHandlesShortReadsAndPreservesTargetOnFailure() throws Exception {
        File dir = temporary.newFolder();
        File out = new File(dir, "asset");
        byte[] data = new byte[32769];
        new java.util.Random(42).nextBytes(data);
        String hash = CryptoCipher.calcChecksum(new ByteArrayInputStream(data));
        InputStream shortReads = new ByteArrayInputStream(data) {
            @Override
            public int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 509));
            }
        };
        DownloadService.writeFileAtomic(out, shortReads, hash, data.length);
        assertArrayEquals(data, Files.readAllBytes(out.toPath()));

        byte[] original = { 7 };
        Files.write(out.toPath(), original);
        assertThrows(IOException.class, () -> DownloadService.writeFileAtomic(out, new ByteArrayInputStream(data), hash, data.length - 1));
        assertThrows(IOException.class, () ->
            DownloadService.writeFileAtomic(out, new ByteArrayInputStream(data, 0, data.length - 1), hash)
        );
        InputStream dropped = new java.io.FilterInputStream(new ByteArrayInputStream(data)) {
            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (in.available() < data.length) {
                    throw new SocketException("connection reset");
                }
                return super.read(b, off, len);
            }
        };
        assertThrows(SocketException.class, () -> DownloadService.writeFileAtomic(out, dropped, hash));
        ByteArrayInputStream interrupted = new ByteArrayInputStream(data);
        IOException stopped = assertThrows(IOException.class, () ->
            DownloadService.writeFileAtomic(out, interrupted, hash, data.length, () -> interrupted.available() == 0)
        );
        assertEquals("download_stopped", stopped.getMessage());
        data[data.length - 1] ^= 1;
        assertThrows(IOException.class, () -> DownloadService.writeFileAtomic(out, new ByteArrayInputStream(data), hash));
        assertArrayEquals(original, Files.readAllBytes(out.toPath()));
        assertArrayEquals(new String[] { "asset" }, dir.list());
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
    public void http3RoutesIdentitySensitiveRequestsToOkHttpWithIdentityHeader() throws Exception {
        Request brReq = Http3.markDownload(new Request.Builder().url("https://cdn.example.com/assets/app.js.br?sig=1")).build();
        assertTrue(Http3.requiresIdentityEncoding(brReq));
        assertFalse(Http3.shouldUseEngine(brReq));

        Request encReq = Http3.markDownload(new Request.Builder().url("https://cdn.example.com/assets/app.js.enc")).build();
        assertTrue(Http3.requiresIdentityEncoding(encReq));
        assertFalse(Http3.shouldUseEngine(encReq));

        Request taggedReq = Http3.markIdentityEncoding(
            Http3.markDownload(new Request.Builder().url("https://cdn.example.com/files/encrypted"))
        ).build();
        assertTrue(Http3.requiresIdentityEncoding(taggedReq));
        assertEquals("identity", taggedReq.header("Accept-Encoding"));
        assertFalse(Http3.shouldUseEngine(taggedReq));

        Request explicitIdentityReq = Http3.markDownload(
            new Request.Builder().url("https://cdn.example.com/assets/app.js").header("Accept-Encoding", "identity")
        ).build();
        assertTrue(Http3.requiresIdentityEncoding(explicitIdentityReq));
        assertFalse(Http3.shouldUseEngine(explicitIdentityReq));

        Request plainReq = Http3.markDownload(new Request.Builder().url("https://cdn.example.com/assets/app.js")).build();
        assertFalse(Http3.requiresIdentityEncoding(plainReq));
        assertTrue(Http3.shouldUseEngine(plainReq));

        Request zipReq = Http3.markDownload(
            new Request.Builder().url("https://cdn.example.com/bundle.zip").header("Range", "bytes=100-")
        ).build();
        assertFalse(Http3.requiresIdentityEncoding(zipReq));
        assertTrue(Http3.shouldUseEngine(zipReq));

        // Verify EngineInterceptor routes .br through OkHttp with Accept-Encoding: identity even when transport is installed
        Http3.resetForTest();
        try {
            AtomicInteger engineCalls = new AtomicInteger();
            Http3.init(RuntimeEnvironment.getApplication(), null, 35, 0, (ctx, log) -> (req, cMs, rMs, call) -> {
                engineCalls.incrementAndGet();
                return new Response.Builder()
                    .request(req)
                    .protocol(Protocol.QUIC)
                    .code(200)
                    .message("OK")
                    .body(ResponseBody.create("engine", MediaType.get("application/octet-stream")))
                    .build();
            });
            AtomicReference<Request> okHttpSaw = new AtomicReference<>();
            Interceptor.Chain chain = mock(Interceptor.Chain.class);
            when(chain.request()).thenReturn(brReq);
            when(chain.proceed(any(Request.class))).thenAnswer((inv) -> {
                Request forwarded = inv.getArgument(0);
                okHttpSaw.set(forwarded);
                return new Response.Builder()
                    .request(forwarded)
                    .protocol(Protocol.HTTP_2)
                    .code(200)
                    .message("OK")
                    .body(ResponseBody.create("okhttp", MediaType.get("application/octet-stream")))
                    .build();
            });
            try (Response resp = new Http3.EngineInterceptor().intercept(chain)) {
                assertEquals("okhttp", resp.body().string());
            }
            assertEquals(0, engineCalls.get());
            assertNotNull(okHttpSaw.get());
            assertEquals("identity", okHttpSaw.get().header("Accept-Encoding"));
        } finally {
            Http3.resetForTest();
        }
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

        // Case 2: request.read() throws IllegalStateException with no queued event -> translates to IOException
        HttpEngineTransport.EngineCall call2 = new HttpEngineTransport.EngineCall("https://cdn.example.com/file.bin", null);
        UrlRequest urlReq2 = mock(UrlRequest.class);
        call2.start(urlReq2);
        doThrow(new IllegalStateException("Request already finished")).when(urlReq2).read(any(ByteBuffer.class));
        InputStream stream2 = call2.bodyStream(1000);
        IOException translated = assertThrows(IOException.class, stream2::read);
        assertTrue(translated.getMessage().contains("HttpEngine read failed"));

        // Case 3: request.read() queues onCanceled() and throws IllegalStateException -> surfaces Canceled IOException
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

        // Case 4 (PRRT_kwDOGRP_2c7ANJ8u): request.read() queues a connection-reset failure via onFailed() and throws
        // IllegalStateException -> stream.read() preserves the translated SocketException type.
        HttpEngineTransport.EngineCall call4 = new HttpEngineTransport.EngineCall("https://cdn.example.com/file.bin", null);
        UrlRequest urlReq4 = mock(UrlRequest.class);
        call4.start(urlReq4);
        android.net.http.NetworkException resetEx = mock(android.net.http.NetworkException.class);
        when(resetEx.getErrorCode()).thenReturn(android.net.http.NetworkException.ERROR_CONNECTION_RESET);
        when(resetEx.getMessage()).thenReturn("ERR_CONNECTION_RESET");
        org.mockito.Mockito.doAnswer((inv) -> {
            call4.onFailed(urlReq4, null, resetEx);
            throw new IllegalStateException("Request failed");
        })
            .when(urlReq4)
            .read(any(ByteBuffer.class));
        InputStream stream4 = call4.bodyStream(1000);
        SocketException socketErr = assertThrows(SocketException.class, stream4::read);
        assertTrue(socketErr.getMessage().contains("ERR_CONNECTION_RESET"));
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

        // Concurrent date formatting across threads: verify exact GMT timestamp per input
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            SimpleDateFormat expectedFormat = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US);
            expectedFormat.setTimeZone(TimeZone.getTimeZone("GMT"));
            List<Long> timestamps = new ArrayList<>();
            List<Callable<String>> calls = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                final long ts = 1_700_000_000_000L + i * 1000L;
                timestamps.add(ts);
                calls.add(() -> new BundleInfo("id" + ts, "1.0.0", BundleStatus.SUCCESS, new Date(ts), "").getDownloaded());
            }
            List<Future<String>> futures = pool.invokeAll(calls, 10, TimeUnit.SECONDS);
            assertEquals(timestamps.size(), futures.size());
            for (int i = 0; i < futures.size(); i++) {
                Future<String> f = futures.get(i);
                assertFalse("Formatting task must complete within invokeAll timeout", f.isCancelled());
                String expected = expectedFormat.format(new Date(timestamps.get(i)));
                assertEquals(expected, f.get(5, TimeUnit.SECONDS));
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
        Files.write(sentinel.toPath(), "keep".getBytes(java.nio.charset.StandardCharsets.UTF_8));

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
        Files.write(file.toPath(), "some-bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8));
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
        Files.write(
            pendingFile.toPath(),
            "[\"malformed\", {\"action\":\"kept_event\",\"timestamp\":1}, 42, {\"action\":\"kept_two\",\"timestamp\":2}]".getBytes(
                java.nio.charset.StandardCharsets.UTF_8
            )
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
            when(mockWm.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.anyUnfinishedTagQuery())).thenThrow(
                new RuntimeException("workmanager boom")
            );
            wmStatic.when(() -> androidx.work.WorkManager.getInstance(any(Context.class))).thenReturn(mockWm);

            // Should not throw NPE when logger is null even if WorkManager throws; fails closed (true) on error
            assertTrue(DownloadWorkerManager.isVersionDownloading(appContext, "1.0.0"));
            assertTrue(DownloadWorkerManager.isBundleWorkUnfinished(appContext, "bundle0001"));
        }

        File docs = temporary.newFolder("docs-list");
        File versionsFile = new File(docs, "versions");
        Files.write(versionsFile.toPath(), "not-a-directory".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.documentsDir = docs;
        assertTrue(updater.list(false).isEmpty());
        updater.shutdown(false);
    }

    // -------------------------------------------------------------------------
    // 13. CodeRabbit PR #1045 review hardening tests (Findings 1-12)
    // -------------------------------------------------------------------------

    @Test
    public void unzipEnforcesByteLimitOnDirectoryEntriesAndAcceptsEmptyDirectories() throws Exception {
        File docs = temporary.newFolder("docs-unzip-dir");
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.documentsDir = docs;
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("unzip-dir-prefs", Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();

        // Empty directory entry must remain valid
        File emptyDirZip = new File(docs, "empty-dir.zip");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(emptyDirZip))) {
            zos.putNextEntry(new ZipEntry("assets/"));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("assets/index.html"));
            zos.write("ok".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        File extracted = updater.unzip("dir1", emptyDirZip, "capgo_unzip_emptydir", 1024, 1024L, 100);
        assertTrue(new File(extracted, "assets").isDirectory());
        assertTrue(new File(extracted, "assets/index.html").isFile());

        // Directory entry carrying payload exceeding maxUnzipBytes must be rejected
        File dirBombZip = new File(docs, "dir-bomb.zip");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(dirBombZip))) {
            zos.putNextEntry(new ZipEntry("payload-dir/"));
            zos.write(new byte[256]);
            zos.closeEntry();
        }
        File bombTarget = new File(docs, "capgo_unzip_dirbomb");
        IOException err = assertThrows(IOException.class, () -> updater.unzip("dir2", dirBombZip, "capgo_unzip_dirbomb", 64, 64L, 100));
        assertNotNull(err.getCause());
        assertTrue(err.getCause().getMessage().contains("maximum uncompressed size"));
        assertFalse("targetDirectory must be cleaned up on directory inflation failure", bombTarget.exists());
        updater.shutdown(false);
    }

    @Test
    public void setNextNotifiesListenersWithBundleAsJSObject() throws Exception {
        File docs = temporary.newFolder("docs-set-next-payload");
        File bundleDir = new File(new File(docs, "versions"), "nextPayl01");
        assertTrue(bundleDir.mkdirs());
        assertTrue(new File(bundleDir, "index.html").createNewFile());

        SharedPreferences prefs = mock(SharedPreferences.class);
        SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(editor.putString(anyString(), anyString())).thenReturn(editor);
        when(editor.commit()).thenReturn(true);
        BundleInfo existing = new BundleInfo("nextPayl01", "1.2.3", BundleStatus.SUCCESS, new Date(), "");
        when(prefs.getString("nextPayl01_info", "")).thenReturn(existing.toString());
        when(prefs.getString("serverBasePath", "public")).thenReturn("public");
        when(prefs.edit()).thenReturn(editor);

        List<String> events = new ArrayList<>();
        AtomicReference<Map<String, Object>> payload = new AtomicReference<>();
        CapgoUpdater updater = new CapgoUpdater(new Logger("test")) {
            @Override
            void notifyListeners(final String id, final Map<String, Object> res) {
                events.add(id);
                payload.set(res);
            }
        };
        updater.documentsDir = docs;
        updater.prefs = prefs;
        updater.CAP_SERVER_PATH = "serverBasePath";

        try {
            assertTrue(updater.setNextBundle("nextPayl01"));

            assertEquals(Collections.singletonList("setNext"), events);
            // A raw Map is stringified by the Capacitor bridge instead of reaching JS as an object.
            Object bundle = payload.get().get("bundle");
            assertTrue("setNext bundle payload must be a JSObject", bundle instanceof JSObject);
            JSObject bundleJson = (JSObject) bundle;
            assertEquals("nextPayl01", bundleJson.getString("id"));
            assertEquals("1.2.3", bundleJson.getString("version"));
            assertEquals("pending", bundleJson.getString("status"));
        } finally {
            updater.shutdown(false);
        }
    }

    @Test
    public void setNextBundleCommitsAtomicallyAndHonorsFailedCommit() throws Exception {
        File docs = temporary.newFolder("docs-set-next");
        File bundleDir = new File(new File(docs, "versions"), "nextAtom01");
        assertTrue(bundleDir.mkdirs());
        assertTrue(new File(bundleDir, "index.html").createNewFile());

        SharedPreferences prefs = mock(SharedPreferences.class);
        SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(editor.putString(anyString(), anyString())).thenReturn(editor);
        when(editor.commit()).thenReturn(true);
        BundleInfo existing = new BundleInfo("nextAtom01", "1.2.3", BundleStatus.SUCCESS, new Date(), "");
        when(prefs.getString("nextAtom01_info", "")).thenReturn(existing.toString());
        when(prefs.getString("serverBasePath", "public")).thenReturn("public");
        when(prefs.edit()).thenReturn(editor);

        CapgoUpdater updater = spy(new CapgoUpdater(new Logger("test")));
        updater.documentsDir = docs;
        updater.prefs = prefs;
        updater.CAP_SERVER_PATH = "serverBasePath";

        assertTrue(updater.setNextBundle("nextAtom01"));
        verify(prefs, times(1)).edit();
        verify(editor, times(1)).putString("nextVersion", "nextAtom01");
        verify(editor, times(1)).putString(
            org.mockito.ArgumentMatchers.eq("nextAtom01_info"),
            org.mockito.ArgumentMatchers.contains("\"status\":\"pending\"")
        );
        verify(editor, times(1)).commit();
        verify(updater, times(1)).notifyListeners(org.mockito.ArgumentMatchers.eq("setNext"), org.mockito.ArgumentMatchers.anyMap());

        // When commit() mutates in-memory prefs before returning false (Android SharedPreferencesImpl behavior),
        // setNextBundle must restore both the previous queue and bundle metadata for failed replacement AND failed clear.
        File bundleDirB = new File(new File(docs, "versions"), "nextAtom02");
        assertTrue(bundleDirB.mkdirs());
        assertTrue(new File(bundleDirB, "index.html").createNewFile());

        final java.util.Map<String, String> backing = new java.util.concurrent.ConcurrentHashMap<>();
        final BundleInfo bundleA = new BundleInfo("nextAtom01", "1.2.3", BundleStatus.PENDING, new Date(), "");
        final BundleInfo bundleB = new BundleInfo("nextAtom02", "1.2.4", BundleStatus.SUCCESS, new Date(), "");
        backing.put("nextVersion", "nextAtom01");
        backing.put("nextAtom01_info", bundleA.toString());
        backing.put("nextAtom02_info", bundleB.toString());
        backing.put("serverBasePath", "public");

        final AtomicBoolean failNextCommit = new AtomicBoolean(false);
        final SharedPreferences livePrefs = mock(SharedPreferences.class);
        when(livePrefs.contains(anyString())).thenAnswer((inv) -> backing.containsKey(inv.getArgument(0)));
        when(livePrefs.getString(anyString(), org.mockito.ArgumentMatchers.nullable(String.class))).thenAnswer((inv) -> {
            final String v = backing.get(inv.getArgument(0));
            return v != null ? v : inv.getArgument(1);
        });
        when(livePrefs.edit()).thenAnswer((inv) -> {
            final java.util.Map<String, String> writes = new HashMap<>();
            final Set<String> removals = new java.util.HashSet<>();
            final SharedPreferences.Editor ed = mock(SharedPreferences.Editor.class);
            when(ed.putString(anyString(), anyString())).thenAnswer((p) -> {
                writes.put(p.getArgument(0), p.getArgument(1));
                removals.remove(p.getArgument(0));
                return ed;
            });
            when(ed.remove(anyString())).thenAnswer((r) -> {
                removals.add(r.getArgument(0));
                writes.remove(r.getArgument(0));
                return ed;
            });
            when(ed.commit()).thenAnswer((c) -> {
                // Mirror Android SharedPreferencesImpl: apply to in-memory map BEFORE returning commit result.
                for (final String k : removals) {
                    backing.remove(k);
                }
                backing.putAll(writes);
                return !failNextCommit.getAndSet(false);
            });
            return ed;
        });

        updater.prefs = livePrefs;
        // 1. Failed replacement: next(B) fails commit -> queue stays A and B's SUCCESS metadata is restored.
        failNextCommit.set(true);
        assertFalse(updater.setNextBundle("nextAtom02"));
        assertFalse("Replacement call must reach the failing commit()", failNextCommit.get());
        assertEquals("nextAtom01", updater.getNextBundle().getId());
        assertEquals(BundleStatus.SUCCESS, updater.getBundleInfo("nextAtom02").getStatus());

        // 2. Failed clear: next(null) fails commit -> queue stays A instead of appearing empty.
        failNextCommit.set(true);
        assertFalse(updater.setNextBundle(null));
        assertFalse("Clear call must reach the failing commit()", failNextCommit.get());
        assertNotNull("Failed clear must restore previous queued bundle A", updater.getNextBundle());
        assertEquals("nextAtom01", updater.getNextBundle().getId());

        // 3. Concurrent status update (setSuccess on PENDING bundle, or setError on SUCCESS bundle) while
        //    setNextBundle's commit fails must NOT be overwritten by rollback.
        File bundleC = new File(new File(docs, "versions"), "nextAtom03");
        assertTrue(bundleC.mkdirs());
        Files.write(new File(bundleC, "index.html").toPath(), "<html>c</html>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        backing.put("nextAtom03_info", new BundleInfo("nextAtom03", "3.0.0", BundleStatus.PENDING, new Date(), "").toString());
        final AtomicReference<Runnable> onNextFailCommit = new AtomicReference<>();
        when(livePrefs.edit()).thenAnswer((inv) -> {
            final java.util.Map<String, String> writes = new HashMap<>();
            final Set<String> removals = new java.util.HashSet<>();
            final SharedPreferences.Editor ed = mock(SharedPreferences.Editor.class);
            when(ed.putString(anyString(), anyString())).thenAnswer((p) -> {
                writes.put(p.getArgument(0), p.getArgument(1));
                removals.remove(p.getArgument(0));
                return ed;
            });
            when(ed.remove(anyString())).thenAnswer((r) -> {
                removals.add(r.getArgument(0));
                writes.remove(r.getArgument(0));
                return ed;
            });
            when(ed.commit()).thenAnswer((c) -> {
                for (final String k : removals) {
                    backing.remove(k);
                }
                backing.putAll(writes);
                if (failNextCommit.getAndSet(false)) {
                    final Runnable hook = onNextFailCommit.getAndSet(null);
                    if (hook != null) {
                        hook.run();
                    }
                    return false;
                }
                return true;
            });
            return ed;
        });
        // 3a. PENDING bundle transitions to SUCCESS concurrently while setNextBundle(C) fails commit -> SUCCESS stays.
        onNextFailCommit.set(() -> updater.setSuccess(updater.getBundleInfo("nextAtom03"), false));
        failNextCommit.set(true);
        assertFalse(updater.setNextBundle("nextAtom03"));
        assertFalse(failNextCommit.get());
        assertEquals("nextAtom01", updater.getNextBundle().getId());
        assertEquals(
            "Concurrent setSuccess must survive failed setNextBundle rollback",
            BundleStatus.SUCCESS,
            updater.getBundleInfo("nextAtom03").getStatus()
        );
        // 3b. SUCCESS bundle transitions to ERROR concurrently while setNextBundle(B) fails commit -> ERROR stays.
        onNextFailCommit.set(() -> updater.setError(updater.getBundleInfo("nextAtom02")));
        failNextCommit.set(true);
        assertFalse(updater.setNextBundle("nextAtom02"));
        assertFalse(failNextCommit.get());
        assertEquals("nextAtom01", updater.getNextBundle().getId());
        assertEquals(
            "Concurrent setError must survive failed setNextBundle rollback",
            BundleStatus.ERROR,
            updater.getBundleInfo("nextAtom02").getStatus()
        );

        // 4. Unregistered bundle directory (has index.html, no metadata row): setNextBundle must persist PENDING metadata.
        File bundleD = new File(new File(docs, "versions"), "nextAtom04");
        assertTrue(bundleD.mkdirs());
        Files.write(new File(bundleD, "index.html").toPath(), "<html>d</html>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertFalse(backing.containsKey("nextAtom04_info"));
        assertTrue(updater.setNextBundle("nextAtom04"));
        assertEquals("nextAtom04", updater.getNextBundle().getId());
        assertTrue("Queueing unregistered bundle must persist metadata row", backing.containsKey("nextAtom04_info"));
        assertEquals(BundleStatus.PENDING, updater.getBundleInfo("nextAtom04").getStatus());

        verify(updater, times(2)).notifyListeners(org.mockito.ArgumentMatchers.eq("setNext"), org.mockito.ArgumentMatchers.anyMap());
        updater.shutdown(false);
    }

    @Test
    public void onStoppedCancelsTrackedCallBlockedDuringBodyRead() throws Exception {
        DownloadService.setHttpsOnly(false);
        Context context = RuntimeEnvironment.getApplication();
        WorkerParameters params = mock(WorkerParameters.class);
        when(params.getInputData()).thenReturn(Data.EMPTY);
        DownloadService service = new DownloadService(context, params);

        CountDownLatch headersWritten = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                String hdr = "HTTP/1.1 200 OK\r\nContent-Length: 4096\r\nConnection: close\r\n\r\nhello";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                headersWritten.countDown();
                try {
                    // Stay blocked until teardown releases it so a timeout cannot simulate cancel-induced IOException.
                    releaseServer.await();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            })
        ) {
            OkHttpClient client = new OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build();
            Call call = client.newCall(new Request.Builder().url(server.url()).build());

            Method executeTracked = DownloadService.class.getDeclaredMethod("executeTrackedCall", Call.class);
            executeTracked.setAccessible(true);
            Field activeCallsField = DownloadService.class.getDeclaredField("activeCalls");
            activeCallsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Set<Call> activeCalls = (Set<Call>) activeCallsField.get(service);

            Response response = (Response) executeTracked.invoke(service, call);
            try {
                assertEquals(200, response.code());
                assertTrue("Call must remain tracked after headers arrive", activeCalls.contains(call));
                assertTrue(headersWritten.await(5, TimeUnit.SECONDS));

                InputStream rawBody = response.body().byteStream();
                byte[] first = new byte[5];
                assertEquals(5, rawBody.read(first));

                CountDownLatch insideBlockingRead = new CountDownLatch(1);
                InputStream observedBody = new java.io.FilterInputStream(rawBody) {
                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        insideBlockingRead.countDown();
                        return super.read(b, off, len);
                    }
                };
                AtomicReference<IOException> readError = new AtomicReference<>();
                CountDownLatch readDone = new CountDownLatch(1);
                Thread reader = new Thread(() -> {
                    try {
                        byte[] buf = new byte[64];
                        while (observedBody.read(buf) != -1) {
                            // wait until cancelled
                        }
                    } catch (IOException e) {
                        readError.set(e);
                    } finally {
                        readDone.countDown();
                    }
                });
                reader.start();
                assertTrue("Reader must enter blocking body read before cancel", insideBlockingRead.await(5, TimeUnit.SECONDS));
                // Wait until the reader thread is actively inside socket read I/O before cancelling.
                long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (System.nanoTime() < waitDeadline) {
                    boolean inSocketRead = false;
                    for (StackTraceElement frame : reader.getStackTrace()) {
                        if (frame.getMethodName().contains("read") && frame.getClassName().contains("Socket")) {
                            inSocketRead = true;
                            break;
                        }
                    }
                    if (inSocketRead) {
                        break;
                    }
                    Thread.yield();
                }

                service.onStopped();
                assertTrue("onStopped() must cancel the in-flight call during body read", call.isCanceled());
                assertTrue("Blocked body read must unblock promptly on cancel", readDone.await(5, TimeUnit.SECONDS));
                assertNotNull("Blocked body read must fail with IOException when cancelled", readError.get());
            } finally {
                releaseServer.countDown();
                response.close();
            }
            assertFalse("Call must be untracked once response closes", activeCalls.contains(call));
        }
    }

    @Test
    public void handleSingleFileDownload416MismatchRestoresOkHttpFallbackMetadata() throws Exception {
        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(new Logger("test"));
        File docs = temporary.newFolder("docs-416-okhttp-meta");
        String id = "zip416meta";
        File tempFile = new File(docs, "temp_" + id + ".tmp");
        File infoFile = new File(docs, "update_" + id + ".dat");
        Files.write(tempFile.toPath(), "stale-longer-partial-data".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        DownloadService.writeZipResumeMetadata(infoFile, "1.0.0", false);

        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                if (headers.get("range") != null) {
                    String response =
                        "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */500\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n";
                    out.write(response.getBytes(StandardCharsets.US_ASCII));
                } else {
                    // Truncated 200 OK triggers retry so we can inspect restored metadata before completion cleanup
                    String response = "HTTP/1.1 200 OK\r\nContent-Length: 500\r\nConnection: close\r\n\r\npartial-10";
                    out.write(response.getBytes(StandardCharsets.US_ASCII));
                }
            })
        ) {
            InvocationTargetException ex = assertThrows(InvocationTargetException.class, () ->
                invokeHandleSingleFileDownload(server.url(), id, docs.getAbsolutePath(), "retry.zip", "1.0.0", "", "a".repeat(64), "")
            );
            assertTrue(ex.getCause() instanceof DownloadService.DownloadRetryException);
        }

        assertTrue("update_<id>.dat must be restored after 416 restart from byte 0", infoFile.isFile());
        List<String> lines = Files.readAllLines(infoFile.toPath());
        assertEquals(2, lines.size());
        assertEquals("1.0.0", lines.get(0));
        assertEquals(DownloadService.ZIP_OKHTTP_FALLBACK, lines.get(1));
    }

    @Test
    public void zipPartial206FromOffsetZeroIsRejectedUnlessCoveringFullTotal() throws Exception {
        DownloadService.ZipWritePlan plan = DownloadService.planZipResumeWrite(206, 50, "bytes 0-99/1000");
        assertEquals(206, plan.statusCode);
        assertEquals(0L, plan.writeOffset);
        assertFalse(DownloadService.shouldAppendHttpBody(plan.statusCode, plan.writeOffset));

        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(new Logger("test"));
        File docs = temporary.newFolder("docs-206-zero");
        String id = "zip206zero";
        File tempFile = new File(docs, "temp_" + id + ".tmp");
        File infoFile = new File(docs, "update_" + id + ".dat");
        Files.write(tempFile.toPath(), new byte[50]);
        Files.write(infoFile.toPath(), "1.0.0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        byte[] partialChunk = new byte[100];
        Arrays.fill(partialChunk, (byte) 'A');
        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                String hdr =
                    "HTTP/1.1 206 Partial Content\r\n" +
                    "Content-Range: bytes 0-99/1000\r\n" +
                    "Content-Length: 100\r\n" +
                    "Connection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write(partialChunk);
            })
        ) {
            InvocationTargetException ex = assertThrows(InvocationTargetException.class, () ->
                invokeHandleSingleFileDownload(server.url(), id, docs.getAbsolutePath(), "incomplete.zip", "1.0.0", "", "a".repeat(64), "")
            );
            assertTrue(ex.getCause() instanceof DownloadService.DownloadRetryException);
            assertEquals("incomplete_download", ex.getCause().getMessage());
            assertFalse("Incomplete 206 from offset 0 must not be published", new File(docs, "incomplete.zip").exists());
        }

        // Full 206 starting at offset 0 covering the entire representation must succeed
        String fullId = "zip206full";
        File fullTemp = new File(docs, "temp_" + fullId + ".tmp");
        File fullInfo = new File(docs, "update_" + fullId + ".dat");
        Files.write(fullTemp.toPath(), new byte[10]);
        Files.write(fullInfo.toPath(), "1.0.0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] fullPayload = "0123456789abcdefghij".getBytes(StandardCharsets.UTF_8);
        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                String hdr =
                    "HTTP/1.1 206 Partial Content\r\n" +
                    "Content-Range: bytes 0-" +
                    (fullPayload.length - 1) +
                    "/" +
                    fullPayload.length +
                    "\r\n" +
                    "Content-Length: " +
                    fullPayload.length +
                    "\r\n" +
                    "Connection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write(fullPayload);
            })
        ) {
            invokeHandleSingleFileDownload(server.url(), fullId, docs.getAbsolutePath(), "full206.zip", "1.0.0", "", "a".repeat(64), "");
        }
        File published = new File(docs, "full206.zip");
        assertTrue(published.isFile());
        assertArrayEquals(fullPayload, Files.readAllBytes(published.toPath()));
    }

    @Test
    public void downloadAndVerifyDeletesPartialWhenDecodedFileExceedsSizeLimit() throws Exception {
        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(new Logger("test"));
        Context context = RuntimeEnvironment.getApplication();
        WorkerParameters params = mock(WorkerParameters.class);
        when(params.getId()).thenReturn(UUID.randomUUID());
        when(params.getInputData()).thenReturn(
            new Data.Builder().putString(DownloadService.ID, "sizeLimit01").putString(DownloadService.VERSION, "1.0.0").build()
        );
        DownloadService service = new DownloadService(context, params);

        File targetDir = temporary.newFolder("manifest-sizelimit");
        File targetFile = new File(targetDir, "big.js");
        // Valid Brotli stream that transfers as only 11 bytes (well below the 64-byte cap) so downloadAndVerifyOnce
        // writes the partial file to disk, then decompresses to 128 bytes of 'x' and trips the 64-byte decoded cap.
        byte[] decodedBytes = new byte[128];
        Arrays.fill(decodedBytes, (byte) 'x');
        byte[] brotliBytes = new byte[] {
            (byte) 0x1b,
            (byte) 0x7f,
            (byte) 0x00,
            (byte) 0xf8,
            (byte) 0x25,
            (byte) 0xf0,
            (byte) 0x22,
            (byte) 0xb1,
            (byte) 0x40,
            (byte) 0x20,
            (byte) 0x03
        };
        String expectedHash = CryptoCipher.calcChecksum(new ByteArrayInputStream(decodedBytes));
        File cacheFolder = new File(context.getCacheDir(), "capgo_downloads");
        File expectedPartial = DownloadService.manifestPartialFile(cacheFolder, service.getId().toString(), expectedHash, "big.js.br");

        Method downloadOnce = DownloadService.class.getDeclaredMethod(
            "downloadAndVerifyOnce",
            String.class,
            File.class,
            File.class,
            String.class,
            String.class,
            CryptoCipher.DecryptionSession.class,
            boolean.class,
            String.class,
            Semaphore.class,
            long.class
        );
        downloadOnce.setAccessible(true);

        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                String hdr = "HTTP/1.1 200 OK\r\nContent-Length: " + brotliBytes.length + "\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write(brotliBytes);
            })
        ) {
            InvocationTargetException ex = assertThrows(InvocationTargetException.class, () ->
                downloadOnce.invoke(
                    service,
                    server.url(),
                    targetFile,
                    null,
                    expectedHash,
                    null,
                    new CryptoCipher.DecryptionSession("", ""),
                    true,
                    "big.js.br",
                    null,
                    64L
                )
            );
            assertTrue(ex.getCause().getMessage().contains("exceeds maximum uncompressed size"));
        }
        assertFalse("Oversized manifest partial must be deleted on terminal decoded size-limit error", expectedPartial.exists());
        assertFalse(targetFile.exists());
    }

    @Test
    public void cooperativeStopAbortsAesAndBrotliAndAwaitExecutorTerminationPreservesInterrupt() throws Exception {
        File dir = temporary.newFolder("coop-stop");

        // writeFileAtomic and decompressBrotli abort promptly on stop
        File out = new File(dir, "stopped.bin");
        IOException writeStop = assertThrows(IOException.class, () ->
            DownloadService.writeFileAtomic(out, new ByteArrayInputStream(new byte[64]), null, 1024, () -> true)
        );
        assertEquals("download_stopped", writeStop.getMessage());
        assertFalse(out.exists());

        File brotliIn = new File(dir, "empty.br");
        Files.write(brotliIn.toPath(), new byte[] { 0x06 });
        IOException brotliStop = assertThrows(IOException.class, () ->
            DownloadService.decompressBrotli(brotliIn, out, "empty.br", null, 1024, () -> true)
        );
        assertEquals("download_stopped", brotliStop.getMessage());

        // CryptoCipher.decryptAesFile aborts promptly on stop
        File enc = new File(dir, "cipher.enc");
        Files.write(enc.toPath(), new byte[32]);
        SecretKey key = new SecretKeySpec(new byte[16], "AES");
        IOException aesStop = assertThrows(IOException.class, () ->
            CryptoCipher.decryptAesFile(enc, new File(dir, "plain.bin"), key, new byte[16], true, () -> true)
        );
        assertEquals("download_stopped", aesStop.getMessage());

        // awaitExecutorTermination waits for active task even when caller thread is already interrupted
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch taskStarted = new CountDownLatch(1);
        AtomicBoolean taskCompleted = new AtomicBoolean(false);
        executor.submit(() -> {
            taskStarted.countDown();
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
                // Simulate brief cleanup before exiting
                long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50);
                while (System.nanoTime() < end) {
                    Thread.yield();
                }
            }
            taskCompleted.set(true);
        });
        assertTrue(taskStarted.await(5, TimeUnit.SECONDS));
        executor.shutdownNow();
        Thread.currentThread().interrupt();
        try {
            assertTrue(DownloadService.awaitExecutorTermination(executor, 5_000L));
            assertTrue("Active task must exit before awaitExecutorTermination returns", taskCompleted.get());
            assertTrue("Caller interrupt status must be preserved", Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted(); // clear interrupt flag for test thread
        }
    }

    @Test
    public void downloadWorkerManagerTimeoutReturnsUnknownAndDefersBackgroundDownload() throws Exception {
        Context appContext = RuntimeEnvironment.getApplication();
        File docs = temporary.newFolder("docs-unknown-state");
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.appContext = appContext;
        updater.documentsDir = docs;
        updater.prefs = appContext.getSharedPreferences("unknown-state-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();
        updater.builtinMinimum = false;

        try (org.mockito.MockedStatic<WorkManager> wmStatic = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            wmStatic
                .when(() -> WorkManager.initialize(any(Context.class), any(androidx.work.Configuration.class)))
                .thenThrow(new IllegalStateException("already initialized"));
            WorkManager mockWm = mock(WorkManager.class);
            @SuppressWarnings("unchecked")
            ListenableFuture<List<WorkInfo>> timedOutFuture = mock(ListenableFuture.class);
            when(timedOutFuture.get(any(Long.class), any(TimeUnit.class))).thenThrow(new TimeoutException("wm slow"));
            when(mockWm.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery("2.5.0"))).thenReturn(timedOutFuture);
            wmStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(mockWm);

            assertEquals(
                DownloadWorkerManager.ActiveDownloadState.UNKNOWN,
                DownloadWorkerManager.getVersionDownloadState(appContext, "2.5.0")
            );
            assertTrue(
                "Timed-out status check must fail closed rather than reporting not-downloading",
                DownloadWorkerManager.isVersionDownloading(appContext, "2.5.0")
            );
            assertTrue("isVersionDownloadActive must defer on UNKNOWN", updater.isVersionDownloadActive("2.5.0"));
            assertTrue(
                "HeadlessUpdateWorker must defer on UNKNOWN even with no UI instance",
                HeadlessUpdateWorker.hasLiveDownloadOwner(updater, "2.5.0", "unknownId1")
            );

            CapgoUpdater.BackgroundDownloadResult res = updater.downloadBackground(
                "https://example.com/bundle.zip",
                "2.5.0",
                "",
                "a".repeat(64),
                null,
                true,
                null
            );
            assertEquals(CapgoUpdater.BackgroundDownloadResult.Status.NOT_STARTED, res.status);
            assertTrue("Must not create duplicate DOWNLOADING bundle when state is UNKNOWN", updater.list(true).isEmpty());
        } finally {
            updater.shutdown(false);
        }
    }

    private void enqueuePublicManifest(Context context, String id) {
        enqueuePublicManifest(context, id, "1.2.3");
    }

    private void enqueuePublicManifest(Context context, String id, String version) {
        enqueuePublicDownload(context, id, version, true);
    }

    private void enqueuePublicDownload(Context context, String id, String version, boolean manifest) {
        DownloadWorkerManager.enqueueDownload(
            context,
            "https://example.com/update",
            id,
            temporary.getRoot().getPath(),
            "dest",
            version,
            "",
            "",
            "",
            manifest,
            false,
            "app",
            "8",
            true,
            "store",
            "",
            "device",
            "build",
            "code",
            "os",
            "custom",
            "channel"
        );
    }

    private void enqueueWithFailure(Context context, String id, String version, CompletableFuture<Throwable> failure) {
        DownloadWorkerManager.enqueueDownload(
            context,
            "https://example.com/update",
            id,
            temporary.getRoot().getPath(),
            "dest",
            version,
            "",
            "",
            "",
            true,
            false,
            "app",
            "8",
            true,
            "store",
            "",
            "device",
            "build",
            "code",
            "os",
            "custom",
            "channel",
            false,
            failure::complete
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    public void deferredPublicAdmissionReportsLegacyReadFailure() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String id = "release",
            version = "ios_stable";
        WorkManager manager = mock(WorkManager.class);
        ListenableFuture<List<WorkInfo>> snapshot = mock(ListenableFuture.class);
        ListenableFuture<List<WorkInfo>> legacy = mock(ListenableFuture.class);
        when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(version))).thenReturn(snapshot);
        when(manager.getWorkInfosForUniqueWork("bundle_release_ios_stable")).thenReturn(legacy);
        TimeoutException timeout = new TimeoutException("legacy unavailable");
        when(legacy.get(any(Long.class), any(TimeUnit.class))).thenThrow(timeout);
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            when(snapshot.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> {
                DataManager.getInstance().setManifest(id, new JSONArray().put("deferred"));
                enqueueWithFailure(context, id, version, failure);
                verify(manager, times(0)).getWorkInfosForUniqueWork(anyString());
                return List.of();
            });
            assertTrue(DownloadWorkerManager.cancelVersionDownloadAndAwait(context, version));
            Throwable error = failure.get(3, TimeUnit.SECONDS);
            assertTrue(error instanceof IllegalStateException);
            assertEquals("Cannot confirm queued download ownership", error.getMessage());
            assertSame(timeout, error.getCause());
            verify(manager, times(2)).getWorkInfosForUniqueWork("bundle_release_ios_stable");
            verify(manager, times(0)).beginUniqueWork(anyString(), any(), any(androidx.work.OneTimeWorkRequest.class));
        } finally {
            DataManager.getInstance().clearManifest(context, id);
        }
    }

    @Test
    public void failedEnqueuePreservesSharedAndPreexistingSnapshots() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "shared.42";
        UUID accepted = UUID.randomUUID();
        UUID failed = UUID.randomUUID();
        try {
            data.setManifest(id, new JSONArray().put("original"));
            byte[] bytes = data.captureManifest(id);
            String digest = data.persistManifest(context, id, failed, bytes);
            data.persistManifest(context, id, accepted, bytes);
            data.rollbackEnqueue(id, failed);
            assertNull(data.queuedManifest(id, digest, failed));
            assertNotNull(data.queuedManifest(id, digest, accepted));
            assertNotNull(data.loadManifest(context, id, digest));

            data.clearAllManifests();
            data.persistManifest(context, id, failed, bytes);
            data.rollbackEnqueue(id, failed);
            assertNotNull(data.loadManifest(context, id, digest));
        } finally {
            data.clearManifest(context, id);
        }
    }

    private static void submitStagedManifest(Context context, String id, String version, UUID requestId) {
        DataManager data = DataManager.getInstance();
        data.persistManifest(context, id, requestId, data.captureManifest(id), version);
        data.markSubmitted(id, requestId);
    }

    @Test
    public void rejectedManifestEnqueueSettlesManualAndBackgroundOwners() throws Exception {
        assertRejectedEnqueue(true);
    }

    @Test
    public void rejectedZipEnqueueSettlesManualAndBackgroundOwners() throws Exception {
        assertRejectedEnqueue(false);
    }

    private void assertRejectedEnqueue(boolean isManifest) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater updater = spy(new CapgoUpdater(new Logger("test")));
        updater.appContext = context;
        updater.documentsDir = temporary.newFolder("rejected");
        updater.prefs = context.getSharedPreferences("rejected-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();
        updater.builtinMinimum = false;
        updater.downloadFutureTimeoutMs = 2000;
        String version = "5.0.0";
        String url = "https://example.com/update";
        JSONArray manifest = new JSONArray(
            "[{\"file_name\":\"index.html\",\"file_hash\":\"" + "a".repeat(64) + "\",\"download_url\":\"https://example.com/index.html\"}]"
        );
        WorkManager manager = mock(WorkManager.class);
        androidx.work.WorkContinuation continuation = mock(androidx.work.WorkContinuation.class);
        String peer = "otherjob01";
        DataManager data = DataManager.getInstance();
        data.setManifest(peer, manifest);
        String peerDigest = data.persistManifest(context, peer);
        try (org.mockito.MockedStatic<WorkManager> work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
            when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(query);
            when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.anyUnfinishedTagQuery())).thenReturn(query);
            when(manager.getWorkInfosForUniqueWorkLiveData(anyString())).thenReturn(new MutableLiveData<>());
            when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
            org.mockito.ArgumentCaptor<androidx.work.OneTimeWorkRequest> request = org.mockito.ArgumentCaptor.forClass(
                androidx.work.OneTimeWorkRequest.class
            );
            when(manager.beginUniqueWork(anyString(), any(), request.capture())).thenReturn(continuation);
            androidx.work.Operation operation = mock(androidx.work.Operation.class);
            when(continuation.enqueue()).thenReturn(operation);
            ListenableFuture<androidx.work.Operation.State.SUCCESS> result = mock(ListenableFuture.class);
            when(operation.getResult()).thenReturn(result);
            when(result.get()).thenThrow(new java.util.concurrent.ExecutionException(new IOException("enqueue failed")));
            org.mockito.Mockito.doAnswer((inv) -> {
                inv.<Runnable>getArgument(0).run();
                return null;
            })
                .when(result)
                .addListener(any(), any());

            assertThrows(CapgoUpdater.ReportedDownloadFailureException.class, () -> {
                if (isManifest) updater.downloadManifest(url, version, "", "", manifest);
                else updater.download(url, version, "", "a".repeat(64));
            });
            String manual = request.getValue().getWorkSpec().input.getString(DownloadService.ID);
            for (int i = 0; i < 3; i++) {
                String id =
                    i == 0
                        ? manual
                        : updater.downloadBackground(
                              url,
                              version,
                              "",
                              isManifest ? "" : "a".repeat(64),
                              isManifest ? manifest : null,
                              true
                          );
                assertNotNull(id);
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (updater.hasPendingDownloadFinalizationForBundleId(id) && System.nanoTime() < until) Thread.sleep(5);
                assertFalse(updater.hasPendingDownloadFinalizationForBundleId(id));
                assertEquals(BundleStatus.ERROR, updater.getBundleInfo(id).getStatus());
                assertNull(data.getManifest(id));
                assertFalse(updater.prefs.contains(id + CapgoUpdater.MANIFEST_DEST_SUFFIX));
                assertFalse(updater.prefs.contains(id + CapgoUpdater.ZIP_DEST_SUFFIX));
                assertNotNull(data.loadManifest(context, peer, peerDigest));
            }
            verify(continuation, times(3)).enqueue();
        } finally {
            data.clearManifest(context, peer);
            updater.shutdown(false);
        }
    }

    @Test
    public void failedManifestEnqueuesReleaseTheirPayloadsBeforeRetry() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String id = "failed.42";
        DataManager data = DataManager.getInstance();
        WorkManager manager = mock(WorkManager.class);
        androidx.work.WorkContinuation continuation = mock(androidx.work.WorkContinuation.class);
        org.mockito.ArgumentCaptor<androidx.work.OneTimeWorkRequest> request = org.mockito.ArgumentCaptor.forClass(
            androidx.work.OneTimeWorkRequest.class
        );
        try (org.mockito.MockedStatic<WorkManager> work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
            when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(query);
            when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
            when(manager.beginUniqueWork(anyString(), any(), request.capture())).thenReturn(continuation);
            androidx.work.Operation operation = mock(androidx.work.Operation.class);
            when(continuation.enqueue()).thenReturn(operation);
            for (int i = 0; i < 4; i++) {
                ListenableFuture<androidx.work.Operation.State.SUCCESS> result = mock(ListenableFuture.class);
                when(operation.getResult()).thenReturn(result);
                if (i < 3) when(result.get()).thenThrow(new java.util.concurrent.ExecutionException(new IOException("enqueue failed")));
                org.mockito.Mockito.doAnswer((inv) -> {
                    inv.<Runnable>getArgument(0).run();
                    return null;
                })
                    .when(result)
                    .addListener(any(), any());
                data.setManifest(id, new JSONArray().put("url-" + i / 2));
                enqueuePublicManifest(context, id);
                assertEquals(i + 1, request.getAllValues().size());
                String digest = request.getValue().getWorkSpec().input.getString(DataManager.MANIFEST_DIGEST);
                assertEquals(i == 3, data.queuedManifest(id, digest, request.getValue().getId()) != null);
                assertEquals(i == 3, DataManager.hasSnapshot(context, id));
            }
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void rejectedEnqueueSubmitsFrozenDuplicate() throws Exception {
        assertParkedSubmission(null);
    }

    @Test
    public void cancellationInvalidatesDispatchedDuplicateBeforeSubmission() throws Exception {
        assertParkedSubmission("bundle");
        assertParkedSubmission("all");
    }

    @Test
    public void versionCancellationOnlyInvalidatesMatchingParkedSubmission() throws Exception {
        assertParkedSubmission("1.2.3");
        assertParkedSubmission("1.2.30");
        assertParkedSubmission("timeout");
        assertParkedSubmission("late");
        assertParkedSubmission("late-success");
    }

    @Test
    public void lateSuccessorSurvivesCancellationTimeout() throws Exception {
        assertParkedSubmission("late-timeout");
    }

    @Test
    public void lateSuccessorSurvivesLaterCancellationFailure() throws Exception {
        assertParkedSubmission("late-partial");
    }

    @Test
    public void lateSuccessorSurvivesCleanupFailureAfterTimeout() throws Exception {
        assertParkedSubmission("late-cleanup");
    }

    @Test
    public void lateSuccessorSurvivesOccupiedFallback() throws Exception {
        assertParkedSubmission("late-occupied");
    }

    @Test
    public void lateSuccessorSurvivesKeptZipCancellationTimeout() throws Exception {
        assertParkedSubmission("late-zip");
    }

    @Test
    public void failedVersionLookupPreservesOriginalFallback() throws Exception {
        assertParkedSubmission("occupied-failed");
    }

    @Test
    public void rejectedZipHoldsCapturedRetryUntilCancellationSucceeds() throws Exception {
        assertParkedSubmission("reject-held");
    }

    @Test
    public void thirdSubmissionSurvivesTwoRejections() throws Exception {
        assertParkedSubmission("twice");
    }

    @Test
    public void rejectedZipResumesCapturedRetryWhenCancellationFails() throws Exception {
        assertParkedSubmission("reject-resume");
    }

    @Test
    @SuppressWarnings("unchecked")
    public void resetSettlesDeferredManualWaiterWithoutWorkInfo() throws Exception {
        assertResetSettlesWaiter(false, null);
    }

    @Test
    public void resetSettlesParkedManualWaiterWithoutWorkInfo() throws Exception {
        assertResetSettlesWaiter(true, null);
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        assertResetSettlesWaiter(true, failure);
        assertTrue(failure.get(3, TimeUnit.SECONDS) instanceof java.util.concurrent.CancellationException);
    }

    private void startManualManifest(CapgoUpdater updater, String id, String version, CompletableFuture<BundleInfo> waiter)
        throws Exception {
        startManualTransfer(updater, id, version, waiter, true);
    }

    @SuppressWarnings("unchecked")
    private void startManualTransfer(
        CapgoUpdater updater,
        String id,
        String version,
        CompletableFuture<BundleInfo> waiter,
        boolean manifest
    ) throws Exception {
        Field futures = CapgoUpdater.class.getDeclaredField("downloadFutures");
        futures.setAccessible(true);
        ((Map<String, CompletableFuture<BundleInfo>>) futures.get(updater)).put(id, waiter);
        Method download = CapgoUpdater.class.getDeclaredMethod(
            "download",
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            JSONArray.class,
            boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class
        );
        download.setAccessible(true);
        download.invoke(
            updater,
            id,
            "https://example.com/update",
            manifest ? updater.manifestStagingDest() : "zipfile001",
            version,
            "",
            "",
            manifest ? new JSONArray().put("fresh") : null,
            false,
            null
        );
    }

    @SuppressWarnings("unchecked")
    private void assertResetSettlesWaiter(boolean parked, CompletableFuture<Throwable> failureResult) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.appContext = context;
        updater.documentsDir = temporary.newFolder();
        updater.prefs = context.getSharedPreferences("deferred-reset", Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();
        String id = "deferred01",
            version = "1.2.3";
        updater.saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(), ""));
        CompletableFuture<BundleInfo> waiter = new CompletableFuture<>();
        WorkManager manager = mock(WorkManager.class);
        ListenableFuture<List<WorkInfo>> snapshot = mock(ListenableFuture.class);
        when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(version))).thenReturn(snapshot);
        MutableLiveData<List<WorkInfo>> live = new MutableLiveData<>();
        when(manager.getWorkInfosForUniqueWorkLiveData(anyString())).thenReturn(live);
        var cancel = mock(androidx.work.Operation.class);
        when(manager.cancelAllWorkByTag(anyString())).thenReturn(cancel);
        when(cancel.getResult()).thenReturn(mock(ListenableFuture.class));
        Logger previous = DownloadWorkerManager.getLogger();
        Logger log = mock(Logger.class);
        DownloadWorkerManager.setLogger(log);
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            when(snapshot.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> {
                try {
                    if (parked) {
                        DataManager.getInstance().setManifest(id, new JSONArray().put("first"));
                        if (failureResult == null) enqueuePublicManifest(context, id);
                        else enqueueWithFailure(context, id, version, failureResult);
                    }
                    startManualManifest(updater, id, version, waiter);
                    DownloadWorkerManager.cancelAllDownloads(context);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                return List.of();
            });
            assertTrue(DownloadWorkerManager.cancelVersionDownloadAndAwait(context, version));
            assertThrows(java.util.concurrent.CancellationException.class, () -> waiter.get(3, TimeUnit.SECONDS));
            org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
            if (parked) {
                drainCancellationExecutor();
                verify(log, times(failureResult == null ? 1 : 0)).debug("Download cancelled before observer selection");
                verify(log, times(0)).warn(org.mockito.ArgumentMatchers.startsWith("Download admission failed"));
            }
            assertFalse(live.hasObservers());
            assertEquals(BundleStatus.ERROR, updater.getBundleInfo(id).getStatus());
            verify(manager, times(0)).beginUniqueWork(anyString(), any(), any(androidx.work.OneTimeWorkRequest.class));
        } finally {
            DownloadWorkerManager.setLogger(previous);
            updater.shutdown(false);
        }
    }

    private void drainCancellationExecutor() throws Exception {
        Field field = DownloadWorkerManager.class.getDeclaredField("cancelExecutor");
        field.setAccessible(true);
        ((java.util.concurrent.ExecutorService) field.get(null)).submit(() -> {}).get(3, TimeUnit.SECONDS);
    }

    @Test
    public void freshManifestDuringVersionSnapshotWaitsForOldOwnerCancellation() throws Exception {
        assertFreshManifestCancellation(false, false, true);
    }

    @Test
    public void freshManifestDuringSnapshotSurvivesCancellationTimeout() throws Exception {
        assertFreshManifestCancellation(true, false, true);
    }

    @Test
    public void freshManifestAfterTimeoutWaitsForCancellationCompletion() throws Exception {
        assertFreshManifestCancellation(true, true, true);
    }

    @Test
    public void failedCancellationAfterTimeoutRechecksSurvivingOwner() throws Exception {
        assertFreshManifestCancellation(true, false, false);
    }

    private void assertFreshManifestCancellation(boolean timeout, boolean afterTimeout, boolean success) throws Exception {
        assertFreshManifestCancellation(timeout, afterTimeout, success, false);
    }

    @Test
    public void freshLegacySubmissionWaitsForVersionCancellation() throws Exception {
        assertFreshManifestCancellation(false, false, true, true);
        assertFreshManifestCancellation(true, true, true, true);
        assertFreshManifestCancellation(true, false, false, true);
    }

    @SuppressWarnings("unchecked")
    private void assertFreshManifestCancellation(boolean timeout, boolean afterTimeout, boolean success, boolean legacy) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String id = legacy ? "fresh_queue" : "freshqueue";
        WorkManager manager = mock(WorkManager.class);
        WorkInfo old = mock(WorkInfo.class);
        UUID uuid = UUID.randomUUID();
        when(old.getId()).thenReturn(uuid);
        when(old.getTags()).thenReturn(Set.of(id, "1.2.3", "capacitor_updater_download"));
        when(old.getState()).thenReturn(WorkInfo.State.ENQUEUED);
        ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
        ListenableFuture<List<WorkInfo>> snapshot = mock(ListenableFuture.class);
        when(manager.getWorkInfosForUniqueWork("bundle_" + id + "_1.2.3")).thenReturn(query);
        if (legacy) {
            ListenableFuture<List<WorkInfo>> empty = mock(ListenableFuture.class);
            when(empty.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
            when(manager.getWorkInfosForUniqueWork(DownloadWorkerManager.uniqueDownloadName(id, "1.2.3"))).thenReturn(empty);
        }
        when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery("1.2.3"))).thenReturn(snapshot);
        var cancellation = mock(androidx.work.Operation.class);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> cancelled = mock(ListenableFuture.class);
        when(manager.cancelWorkById(uuid)).thenReturn(cancellation);
        when(cancellation.getResult()).thenReturn(cancelled);
        var active = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(cancelled.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> {
            if (timeout) throw new TimeoutException();
            active.set(false);
            return null;
        });
        when(query.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> active.get() ? List.of(old) : List.of());
        var continuation = mock(androidx.work.WorkContinuation.class);
        when(manager.beginUniqueWork(anyString(), any(), any(androidx.work.OneTimeWorkRequest.class))).thenReturn(continuation);
        var submission = mock(androidx.work.Operation.class);
        when(continuation.enqueue()).thenReturn(submission);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> accepted = mock(ListenableFuture.class);
        when(submission.getResult()).thenReturn(accepted);
        var done = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer((inv) -> {
            inv.<Runnable>getArgument(0).run();
            done.countDown();
            return null;
        })
            .when(accepted)
            .addListener(any(), any());
        if (!success && !legacy) stubKeptOwner(manager, continuation);
        if (success && legacy) stubAdmittedCandidate(manager);
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.appContext = context;
        updater.documentsDir = temporary.newFolder();
        updater.prefs = context.getSharedPreferences("legacy-observer", Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();
        // A missing row would make the observer immediately cancel its own fresh request.
        if (legacy) assertTrue(updater.saveBundleInfo(id, new BundleInfo(id, "1.2.3", BundleStatus.DOWNLOADING, new Date(), "")));
        MutableLiveData<List<WorkInfo>> legacyLive = new MutableLiveData<>(),
            currentLive = new MutableLiveData<>();
        when(manager.getWorkInfosForUniqueWorkLiveData("bundle_" + id + "_1.2.3")).thenReturn(legacyLive);
        when(manager.getWorkInfosForUniqueWorkLiveData(DownloadWorkerManager.uniqueDownloadName(id, "1.2.3"))).thenReturn(currentLive);
        CompletableFuture<BundleInfo> waiter = new CompletableFuture<>();
        DataManager data = DataManager.getInstance();
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            Runnable enqueue = () -> {
                if (legacy) {
                    try {
                        startManualManifest(updater, id, "1.2.3", waiter);
                    } catch (Exception ex) {
                        throw new AssertionError(ex);
                    }
                    return;
                }
                data.setManifest(id, new JSONArray().put("fresh"));
                enqueuePublicManifest(context, id);
                if (success) enqueuePublicManifest(context, id);
            };
            when(snapshot.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> {
                assertEquals(TimeUnit.NANOSECONDS, inv.getArgument(1));
                assertTrue(inv.<Long>getArgument(0) < TimeUnit.SECONDS.toNanos(10));
                if (!afterTimeout) enqueue.run();
                return List.of(old);
            });
            assertEquals(!timeout, DownloadWorkerManager.cancelVersionDownloadAndAwait(context, "1.2.3"));
            if (timeout) {
                var callback = org.mockito.ArgumentCaptor.forClass(Runnable.class);
                verify(cancelled).addListener(callback.capture(), any());
                if (afterTimeout) enqueue.run();
                if (legacy) {
                    org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                    assertFalse("Do not observe the cancelling legacy request", legacyLive.hasObservers());
                }
                // Drain queued dispatches while the old UUID is still visible.
                Field field = DownloadWorkerManager.class.getDeclaredField("cancelExecutor");
                field.setAccessible(true);
                var executor = (java.util.concurrent.ExecutorService) field.get(null);
                Thread dispatcher = executor.submit(Thread::currentThread).get(3, TimeUnit.SECONDS);
                verify(query, times(1)).get(any(Long.class), any(TimeUnit.class));
                if (success) active.set(false);
                else when(cancelled.get()).thenThrow(new java.util.concurrent.ExecutionException(new IOException("cancel rejected")));
                assertTrue(DownloadWorkerManager.isCancelling(id));
                if (success) callback.getValue().run();
                else {
                    // Rejection goes straight to release without a cleanup sweep.
                    // Stop it at deleteLock and check the queue marker mid-callback.
                    Field markers = DownloadWorkerManager.class.getDeclaredField("outstandingCancellations");
                    markers.setAccessible(true);
                    Field reservations = DownloadWorkerManager.class.getDeclaredField("pendingEnqueues");
                    reservations.setAccessible(true);
                    String name = DownloadWorkerManager.uniqueDownloadName(id, "1.2.3");
                    CapgoUpdater.deleteLock.lock();
                    java.util.concurrent.Future<?> completion;
                    try {
                        synchronized (reservations.get(null)) {
                            assertEquals(uuid, ((Map<?, ?>) markers.get(null)).get(name));
                        }
                        completion = executor.submit(callback.getValue());
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                        while (!CapgoUpdater.deleteLock.hasQueuedThread(dispatcher) && System.nanoTime() < deadline) {
                            Thread.sleep(1);
                        }
                        assertTrue(CapgoUpdater.deleteLock.hasQueuedThread(dispatcher));
                        synchronized (reservations.get(null)) {
                            assertFalse(
                                "Retire the marker before releasing the bundle claim",
                                ((Map<?, ?>) markers.get(null)).containsKey(name)
                            );
                        }
                    } finally {
                        CapgoUpdater.deleteLock.unlock();
                    }
                    completion.get(3, TimeUnit.SECONDS);
                }
                assertFalse(DownloadWorkerManager.isCancelling(id));
                if (!success) {
                    executor.submit(() -> {}).get(3, TimeUnit.SECONDS);
                    verify(query, times(2)).get(any(Long.class), any(TimeUnit.class));
                    if (legacy) {
                        org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                        assertTrue(legacyLive.hasObservers());
                        assertFalse(currentLive.hasObservers());
                        verify(continuation, times(0)).enqueue();
                    } else {
                        verify(continuation).enqueue();
                        verify(manager).getWorkInfoById(any(UUID.class));
                    }
                    return;
                }
            }
            assertTrue(done.await(3, TimeUnit.SECONDS));
            verify(continuation).enqueue();
            if (legacy) {
                verify(manager).getWorkInfoById(any(UUID.class));
                org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                assertFalse(legacyLive.hasObservers());
                assertTrue(currentLive.hasObservers());
                assertFalse(waiter.isDone());
            }
        } finally {
            updater.shutdown(false);
            data.clearManifest(context, id);
        }
    }

    @Test
    public void manifestLookupSpanningCancellationPreservesLateSubmission() throws Exception {
        assertLookupDuringCancellation(true, false);
        assertLookupDuringCancellation(false, false);
    }

    @Test
    public void zipSubmittedDuringVersionLookupCanKeepCancelledRequest() throws Exception {
        assertLookupDuringCancellation(true, true);
    }

    @Test
    public void legacyLookupSpanningCancellationPreservesLateSubmission() throws Exception {
        assertLookupDuringCancellation(true, false, true);
    }

    private void assertLookupDuringCancellation(boolean coalesce, boolean zip) throws Exception {
        assertLookupDuringCancellation(coalesce, zip, false);
    }

    private void assertLookupDuringCancellation(boolean coalesce, boolean zip, boolean legacy) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String id = legacy ? "legacy_lookup" : coalesce ? "lookup0001" : "lookup0002";
        DataManager data = DataManager.getInstance();
        WorkManager manager = mock(WorkManager.class);
        WorkInfo existing = mock(WorkInfo.class);
        UUID uuid = UUID.randomUUID();
        when(existing.getId()).thenReturn(uuid);
        when(existing.getTags()).thenReturn(Set.of(id, "1.2.3", "capacitor_updater_download"));
        when(existing.getState()).thenReturn(WorkInfo.State.ENQUEUED);
        ListenableFuture<List<WorkInfo>> lookup = mock(ListenableFuture.class);
        ListenableFuture<List<WorkInfo>> snapshot = mock(ListenableFuture.class);
        when(manager.getWorkInfosForUniqueWork("bundle_" + id + "_1.2.3")).thenReturn(lookup);
        if (legacy) {
            ListenableFuture<List<WorkInfo>> current = mock(ListenableFuture.class);
            when(current.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
            when(manager.getWorkInfosForUniqueWork(DownloadWorkerManager.uniqueDownloadName(id, "1.2.3"))).thenReturn(current);
        }
        when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery("1.2.3"))).thenReturn(snapshot);
        androidx.work.Operation cancellation = mock(androidx.work.Operation.class);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> delayed = mock(ListenableFuture.class);
        when(manager.cancelWorkById(uuid)).thenReturn(cancellation);
        when(cancellation.getResult()).thenReturn(delayed);
        when(delayed.get(any(Long.class), any(TimeUnit.class))).thenThrow(new TimeoutException());
        var callback = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        var continuation = mock(androidx.work.WorkContinuation.class);
        var request = org.mockito.ArgumentCaptor.forClass(androidx.work.OneTimeWorkRequest.class);
        when(manager.beginUniqueWork(anyString(), any(), request.capture())).thenReturn(continuation);
        var submission = mock(androidx.work.Operation.class);
        when(continuation.enqueue()).thenReturn(submission);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> accepted = mock(ListenableFuture.class);
        when(submission.getResult()).thenReturn(accepted);
        var done = new java.util.concurrent.CountDownLatch(zip ? 2 : 1);
        var submittedZip = new CountDownLatch(1);
        var parked = new CountDownLatch(1);
        var cancelResult = new CompletableFuture<Boolean>();
        org.mockito.Mockito.doAnswer((inv) -> {
            inv.<Runnable>getArgument(0).run();
            submittedZip.countDown();
            done.countDown();
            return null;
        })
            .when(accepted)
            .addListener(any(), any());
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            when(snapshot.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> {
                JSONArray late = new JSONArray().put("late");
                data.setManifest(id, late);
                enqueuePublicManifest(context, id);
                late.put("mutation");
                if (zip) {
                    parked.countDown();
                    assertTrue(submittedZip.await(3, TimeUnit.SECONDS));
                }
                return List.of(existing);
            });
            AtomicInteger queries = new AtomicInteger(zip ? 1 : 0);
            when(lookup.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> {
                int index = queries.getAndIncrement();
                if (index == 1) return List.of(existing);
                if (index > 1) return List.of();
                data.setManifest(id, new JSONArray().put("early"));
                enqueuePublicManifest(context, id);
                assertFalse(DownloadWorkerManager.cancelVersionDownloadAndAwait(context, "1.2.3"));
                verify(delayed).addListener(callback.capture(), any());
                return coalesce ? List.of(existing) : List.of();
            });
            if (zip) {
                // Pause after reservation but before the ZIP is submitted. KEEP succeeds
                // while the version query is waiting and leaves the older UUID in place.
                when(manager.beginUniqueWork(anyString(), any(), request.capture())).thenAnswer((inv) -> {
                    if (parked.getCount() != 0) {
                        java.util.concurrent.CompletableFuture.runAsync(() -> {
                            try (var worker = org.mockito.Mockito.mockStatic(WorkManager.class)) {
                                worker.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
                                cancelResult.complete(DownloadWorkerManager.cancelVersionDownloadAndAwait(context, "1.2.3"));
                            } catch (Throwable error) {
                                cancelResult.completeExceptionally(error);
                            }
                        });
                        assertTrue(parked.await(3, TimeUnit.SECONDS));
                    }
                    return continuation;
                });
                enqueuePublicDownload(context, id, "1.2.3", false);
                assertFalse(cancelResult.get(4, TimeUnit.SECONDS));
                verify(delayed).addListener(callback.capture(), any());
            } else {
                data.setManifest(id, new JSONArray().put("first"));
                enqueuePublicManifest(context, id);
            }
            callback.getValue().run();
            assertTrue(done.await(3, TimeUnit.SECONDS));
            Field executorField = DownloadWorkerManager.class.getDeclaredField("cancelExecutor");
            executorField.setAccessible(true);
            ((java.util.concurrent.ExecutorService) executorField.get(null)).submit(() -> {}).get(3, TimeUnit.SECONDS);
            verify(continuation, times(zip ? 2 : 1)).enqueue();
            var submitted = request.getValue();
            String digest = submitted.getWorkSpec().input.getString(DataManager.MANIFEST_DIGEST);
            assertEquals(
                new JSONArray().put(coalesce ? "late" : "first").toString(),
                data.queuedManifest(id, digest, submitted.getId()).toString()
            );
        } finally {
            data.clearManifest(context, id);
        }
    }

    private void assertParkedSubmission(String cancel) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String id = "fallbk." + UUID.randomUUID().toString().substring(0, 8);
        DataManager.getInstance().setManifest(id, new JSONArray("[{\"file_name\":\"index.html\"}]"));
        WorkManager manager = mock(WorkManager.class);
        androidx.work.WorkContinuation continuation = mock(androidx.work.WorkContinuation.class);
        org.mockito.ArgumentCaptor<androidx.work.OneTimeWorkRequest> request = org.mockito.ArgumentCaptor.forClass(
            androidx.work.OneTimeWorkRequest.class
        );
        try (org.mockito.MockedStatic<WorkManager> work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            when(manager.beginUniqueWork(anyString(), any(), request.capture())).thenReturn(continuation);
            ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
            when(manager.getWorkInfosForUniqueWork("bundle_" + id + "_1.2.3")).thenReturn(query);
            when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
            androidx.work.Operation operation = mock(androidx.work.Operation.class);
            ListenableFuture<androidx.work.Operation.State.SUCCESS> committed = mock(ListenableFuture.class);
            when(operation.getResult()).thenReturn(committed);
            when(continuation.enqueue()).thenReturn(operation);
            Runnable enqueue = () -> enqueuePublicManifest(context, id);
            DataManager data = DataManager.getInstance();
            when(committed.get()).thenThrow(new java.util.concurrent.ExecutionException(new IOException("rejected")));
            boolean resume = "reject-resume".equals(cancel);
            boolean rejected = resume || "reject-held".equals(cancel);
            boolean keptZip = rejected || "late-zip".equals(cancel);
            boolean failedLookup = "occupied-failed".equals(cancel);
            boolean twice = "twice".equals(cancel);
            boolean occupied = twice || rejected || "late-occupied".equals(cancel) || failedLookup;
            if (keptZip) enqueuePublicDownload(context, id, "1.2.3", false);
            else enqueue.run();
            JSONArray before = new JSONArray().put("before cutoff");
            String originalBytes = before.toString();
            if (occupied) {
                data.setManifest(id, before);
                enqueue.run();
                before.put("mutated");
            }
            boolean failCleanup = "late-cleanup".equals(cancel);
            boolean timedOut = keptZip || failCleanup || "late-timeout".equals(cancel);
            boolean partial = "late-partial".equals(cancel);
            boolean lateSuccess = (occupied && !failedLookup && !twice) || timedOut || partial || "late-success".equals(cancel);
            if (lateSuccess && !rejected) org.mockito.Mockito.doReturn(null).when(committed).get();
            verify(continuation).enqueue();
            var callback = org.mockito.ArgumentCaptor.forClass(Runnable.class);
            verify(committed).addListener(callback.capture(), any());
            ListenableFuture<androidx.work.Operation.State.SUCCESS> accepted = mock(ListenableFuture.class);
            var done = new java.util.concurrent.CountDownLatch(1);
            org.mockito.Mockito.doAnswer((inv) -> {
                inv.<Runnable>getArgument(0).run();
                done.countDown();
                return null;
            })
                .when(accepted)
                .addListener(any(), any());
            if (twice) {
                ListenableFuture<androidx.work.Operation.State.SUCCESS> secondFailure = mock(ListenableFuture.class);
                when(secondFailure.get()).thenThrow(new java.util.concurrent.CancellationException());
                org.mockito.Mockito.doAnswer((inv) -> {
                    inv.<Runnable>getArgument(0).run();
                    return null;
                })
                    .when(secondFailure)
                    .addListener(any(), any());
                when(operation.getResult()).thenReturn(secondFailure, accepted);
                cancel = null;
            } else when(operation.getResult()).thenReturn(accepted);
            JSONArray next = new JSONArray().put("second");
            String frozen = failedLookup || resume ? originalBytes : next.toString();
            data.setManifest(id, next);
            if ("late".equals(cancel) || lateSuccess || failedLookup) {
                ListenableFuture<List<WorkInfo>> snapshot = mock(ListenableFuture.class);
                when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery("1.2.3"))).thenReturn(snapshot);
                WorkInfo first = mock(WorkInfo.class);
                UUID original = keptZip ? UUID.randomUUID() : request.getValue().getId();
                when(first.getId()).thenReturn(original);
                when(first.getState()).thenReturn(WorkInfo.State.ENQUEUED);
                when(first.getTags()).thenReturn(Set.of(id, "1.2.3", "capacitor_updater_download"));
                if (lateSuccess) {
                    when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(first), List.of());
                    when(manager.cancelWorkById(original)).thenReturn(operation);
                }
                WorkInfo later = mock(WorkInfo.class);
                if (partial) when(later.getState()).thenThrow(new IllegalStateException("second lookup failed"));
                ListenableFuture<androidx.work.Operation.State.SUCCESS> delayed = mock(ListenableFuture.class);
                if (timedOut) {
                    androidx.work.Operation cancellation = mock(androidx.work.Operation.class);
                    when(cancellation.getResult()).thenReturn(delayed);
                    when(delayed.get(any(Long.class), any(TimeUnit.class))).thenThrow(new TimeoutException());
                    when(manager.cancelWorkById(original)).thenReturn(cancellation);
                }
                when(snapshot.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> {
                    enqueue.run();
                    next.put("mutated");
                    if (failedLookup) throw new TimeoutException();
                    if (lateSuccess) callback.getValue().run();
                    if (partial) return List.of(first, later);
                    return lateSuccess ? List.of(first) : List.of();
                });
                Runnable cleanup = mock(Runnable.class);
                if (failCleanup) {
                    DataManager managerWithFailure = mock(DataManager.class, org.mockito.AdditionalAnswers.delegatesTo(data));
                    doThrow(new IllegalStateException("cleanup failed")).when(cleanup).run();
                    org.mockito.Mockito.doReturn(cleanup).when(managerWithFailure).cancellationCleanup(id, "1.2.3", original);
                    try (var managers = org.mockito.Mockito.mockStatic(DataManager.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
                        managers.when(DataManager::getInstance).thenReturn(managerWithFailure);
                        assertFalse(DownloadWorkerManager.cancelVersionDownloadAndAwait(context, "1.2.3"));
                    }
                } else assertEquals(
                    !failedLookup && !timedOut && !partial,
                    DownloadWorkerManager.cancelVersionDownloadAndAwait(context, "1.2.3")
                );
                if (timedOut) {
                    var completion = org.mockito.ArgumentCaptor.forClass(Runnable.class);
                    verify(delayed).addListener(completion.capture(), any());
                    assertFalse(DownloadWorkerManager.cancelVersionDownloadAndAwait(context, "1.2.3"));
                    verify(manager).getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery("1.2.3"));
                    Field executorField = DownloadWorkerManager.class.getDeclaredField("cancelExecutor");
                    executorField.setAccessible(true);
                    ((java.util.concurrent.ExecutorService) executorField.get(null)).submit(() -> {}).get(3, TimeUnit.SECONDS);
                    verify(continuation).enqueue();
                    if (resume) when(delayed.get()).thenThrow(new java.util.concurrent.ExecutionException(new IOException("rejected")));
                    completion.getValue().run();
                    if (failCleanup) verify(cleanup).run();
                }
                if (lateSuccess) verify(manager).cancelWorkById(original);
                cancel = null;
            } else {
                enqueue.run();
                next.put("mutated");
            }

            if (cancel != null) {
                Field field = DownloadWorkerManager.class.getDeclaredField("cancelExecutor");
                field.setAccessible(true);
                var executor = (java.util.concurrent.ExecutorService) field.get(null);
                var release = new java.util.concurrent.CountDownLatch(1);
                var blocker = executor.submit(() -> release.await(5, TimeUnit.SECONDS));
                try {
                    callback.getValue().run();
                    when(manager.cancelUniqueWork("bundle_" + id + "_1.2.3")).thenReturn(operation);
                    when(manager.cancelAllWorkByTag("capacitor_updater_download")).thenReturn(operation);
                    if ("all".equals(cancel)) DownloadWorkerManager.cancelAllDownloads(context);
                    else if ("bundle".equals(cancel)) DownloadWorkerManager.cancelBundleDownload(context, id, "1.2.3");
                    else if ("timeout".equals(cancel)) {
                        ListenableFuture<List<WorkInfo>> timeout = mock(ListenableFuture.class);
                        when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery("1.2.3"))).thenReturn(
                            timeout
                        );
                        when(timeout.get(any(Long.class), any(TimeUnit.class))).thenThrow(new TimeoutException());
                        assertFalse(DownloadWorkerManager.cancelVersionDownloadAndAwait(context, "1.2.3"));
                    } else {
                        when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(cancel))).thenReturn(query);
                        assertTrue(DownloadWorkerManager.cancelVersionDownloadAndAwait(context, cancel));
                    }
                    if ("all".equals(cancel) || "bundle".equals(cancel)) assertEquals(0, done.getCount());
                } finally {
                    release.countDown();
                    assertTrue(blocker.get(5, TimeUnit.SECONDS));
                }
                executor.submit(() -> {}).get(3, TimeUnit.SECONDS);
                if (!"1.2.30".equals(cancel) && !"timeout".equals(cancel)) {
                    verify(manager, times(1)).getWorkInfosForUniqueWork("bundle_" + id + "_1.2.3");
                    verify(continuation).enqueue();
                    assertFalse(DataManager.hasSnapshot(context, id));
                    return;
                }
            } else if (!lateSuccess) callback.getValue().run();
            assertTrue(done.await(3, TimeUnit.SECONDS));
            verify(continuation, times(twice ? 3 : 2)).enqueue();
            var second = request.getValue();
            String digest = second.getWorkSpec().input.getString(DataManager.MANIFEST_DIGEST);
            assertEquals(frozen, data.queuedManifest(id, digest, second.getId()).toString());
            assertEquals(frozen, data.loadManifest(context, id, digest).toString());
        } finally {
            DataManager.getInstance().clearManifest(context, id);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void transientLegacyReadFailureRetriesObserverAndManifestAdmission() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String id = "retryLegacy";
        String version = "ios_stable";
        String legacy = "bundle_" + id + "_" + version;
        String name = DownloadWorkerManager.uniqueDownloadName(id, version);
        WorkManager manager = mock(WorkManager.class);
        ListenableFuture<List<WorkInfo>> failed = mock(ListenableFuture.class);
        ListenableFuture<List<WorkInfo>> empty = mock(ListenableFuture.class);
        ListenableFuture<List<WorkInfo>> retained = mock(ListenableFuture.class);
        WorkInfo old = mock(WorkInfo.class);
        when(old.getState()).thenReturn(WorkInfo.State.ENQUEUED);
        when(old.getId()).thenReturn(UUID.randomUUID());
        when(old.getTags()).thenReturn(java.util.Set.of(id, version, "capacitor_updater_download"));
        when(failed.get(any(Long.class), any(TimeUnit.class)))
            .thenThrow(new TimeoutException())
            .thenThrow(new java.util.concurrent.ExecutionException(new IOException("transient")));
        when(empty.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
        when(retained.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(old));
        when(manager.getWorkInfosForUniqueWork(legacy)).thenReturn(
            failed,
            empty,
            failed,
            empty,
            failed,
            retained,
            failed,
            retained,
            failed
        );
        when(manager.getWorkInfosForUniqueWork(name)).thenReturn(empty);
        var continuation = mock(androidx.work.WorkContinuation.class);
        when(
            manager.beginUniqueWork(
                org.mockito.ArgumentMatchers.eq(name),
                org.mockito.ArgumentMatchers.eq(androidx.work.ExistingWorkPolicy.KEEP),
                any(androidx.work.OneTimeWorkRequest.class)
            )
        ).thenReturn(continuation);
        var operation = mock(androidx.work.Operation.class);
        when(continuation.enqueue()).thenReturn(operation);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> result = mock(ListenableFuture.class);
        when(operation.getResult()).thenReturn(result);
        org.mockito.Mockito.doAnswer((inv) -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        })
            .when(result)
            .addListener(any(), any());
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            assertEquals(name, new DownloadWorkerManager.ObservedWork(manager, id, version).name);
            DataManager.getInstance().setManifest(id, new JSONArray().put("fresh"));
            enqueuePublicManifest(context, id, version);
            verify(continuation).enqueue();
            assertEquals(old.getId(), new DownloadWorkerManager.ObservedWork(manager, id, version).pinnedId());
            JSONArray duplicate = new JSONArray().put("duplicate");
            DataManager.getInstance().setManifest(id, duplicate);
            enqueuePublicManifest(context, id, version);
            duplicate.put(0, "mutated");
            assertEquals("duplicate", DataManager.getInstance().queuedManifest(id, null, old.getId()).getString(0));
            DataManager.getInstance().retireObservedManifest(id, version, old.getId());
            assertThrows(IllegalStateException.class, () -> new DownloadWorkerManager.ObservedWork(manager, id, version));
            verify(manager, times(10)).getWorkInfosForUniqueWork(legacy);
            IllegalStateException zipFailure = assertThrows(IllegalStateException.class, () ->
                enqueuePublicDownload(context, id, version, false)
            );
            assertEquals("Cannot confirm queued download ownership", zipFailure.getMessage());
            verify(continuation).enqueue();
        }
    }

    // KEEP succeeds without creating a row for the submitted UUID when
    // WorkManager retains another request. Deliver both completed futures.
    @SuppressWarnings("unchecked")
    private androidx.work.Operation stubKeptOwner(WorkManager manager, androidx.work.WorkContinuation continuation) throws Exception {
        var operation = mock(androidx.work.Operation.class);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> committed = mock(ListenableFuture.class);
        ListenableFuture<WorkInfo> absent = mock(ListenableFuture.class);
        when(continuation.enqueue()).thenReturn(operation);
        when(operation.getResult()).thenReturn(committed);
        when(manager.getWorkInfoById(any(UUID.class))).thenReturn(absent);
        when(absent.get()).thenReturn(null);
        for (ListenableFuture<?> future : List.of(committed, absent)) {
            org.mockito.Mockito.doAnswer((inv) -> {
                inv.<Runnable>getArgument(0).run();
                return null;
            })
                .when(future)
                .addListener(any(), any());
        }
        return operation;
    }

    @Test
    @SuppressWarnings("unchecked")
    public void cancelledWorkManagerSubmissionLogsAdmissionFailure() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        WorkManager manager = mock(WorkManager.class);
        var continuation = mock(androidx.work.WorkContinuation.class);
        var operation = mock(androidx.work.Operation.class);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> result = mock(ListenableFuture.class);
        when(manager.beginUniqueWork(anyString(), any(), any(androidx.work.OneTimeWorkRequest.class))).thenReturn(continuation);
        when(continuation.enqueue()).thenReturn(operation);
        when(operation.getResult()).thenReturn(result);
        when(result.get()).thenThrow(new java.util.concurrent.CancellationException("submission cancelled"));
        org.mockito.Mockito.doAnswer((inv) -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        })
            .when(result)
            .addListener(any(), any());
        Logger previous = DownloadWorkerManager.getLogger();
        Logger log = mock(Logger.class);
        DownloadWorkerManager.setLogger(log);
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            enqueuePublicDownload(context, "cancelledsubmission", "1.2.3", false);
            drainCancellationExecutor();
            verify(log).warn("Download admission failed: java.util.concurrent.CancellationException: submission cancelled");
        } finally {
            DownloadWorkerManager.setLogger(previous);
        }
    }

    @SuppressWarnings("unchecked")
    private void stubAdmittedCandidate(WorkManager manager) throws Exception {
        ListenableFuture<WorkInfo> accepted = mock(ListenableFuture.class);
        when(manager.getWorkInfoById(any(UUID.class))).thenReturn(accepted);
        WorkInfo active = mock(WorkInfo.class);
        when(active.getState()).thenReturn(WorkInfo.State.RUNNING);
        when(accepted.get()).thenReturn(active);
        org.mockito.Mockito.doAnswer((inv) -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        })
            .when(accepted)
            .addListener(any(), any());
    }

    @Test
    public void parkedManifestGetsOwnSubmissionAfterKeepDropsZip() throws Exception {
        assertParkedManifestAfterKeep(KeepOutcome.DROPPED);
    }

    @Test
    public void parkedManifestGetsOwnSubmissionAfterPredecessorFinishes() throws Exception {
        assertParkedManifestAfterKeep(KeepOutcome.SUCCEEDED);
    }

    @Test
    public void parkedManifestGetsOwnSubmissionAfterPredecessorFails() throws Exception {
        assertParkedManifestAfterKeep(KeepOutcome.FAILED);
    }

    @Test
    public void stalledKeepConfirmationReleasesParkedManifest() throws Exception {
        assertParkedManifestAfterKeep(KeepOutcome.STALLED);
    }

    @Test
    public void parkedManifestSurvivesUnexpectedConfirmationFailure() throws Exception {
        assertParkedManifestAfterKeep(KeepOutcome.THREW);
    }

    private void enqueueObservedZip(
        Context context,
        String id,
        Compat.Consumer<DownloadWorkerManager.ObservedWork> observe,
        Compat.Consumer<Throwable> failed
    ) {
        DownloadWorkerManager.enqueueDownload(
            context,
            "https://example.com/update",
            id,
            temporary.getRoot().getPath(),
            "dest",
            "1.2.3",
            "",
            "",
            "",
            false,
            false,
            "app",
            "8",
            true,
            "store",
            "",
            "device",
            "build",
            "code",
            "os",
            "custom",
            "channel",
            false,
            0,
            observe,
            () -> {},
            failed,
            false
        );
    }

    @Test
    public void rejectedBundleCancellationPreservesRetainedObserver() throws Exception {
        assertRejectedCancel(false);
    }

    @Test
    public void rejectedCancelAllPreservesRetainedObserver() throws Exception {
        assertRejectedCancel(true);
    }

    @SuppressWarnings("unchecked")
    private void assertRejectedCancel(boolean all) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        var manager = mock(WorkManager.class);
        var continuation = mock(androidx.work.WorkContinuation.class);
        when(manager.beginUniqueWork(anyString(), any(), any(androidx.work.OneTimeWorkRequest.class))).thenReturn(continuation);
        stubKeptOwner(manager, continuation);
        var operation = mock(androidx.work.Operation.class);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> rejected = mock(ListenableFuture.class);
        when(operation.getResult()).thenReturn(rejected);
        when(rejected.get()).thenThrow(new java.util.concurrent.ExecutionException(new IOException("rejected")));
        org.mockito.Mockito.doAnswer((inv) -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        })
            .when(rejected)
            .addListener(any(), any());
        when(manager.cancelUniqueWork(anyString())).thenReturn(operation);
        when(manager.cancelAllWorkByTag(anyString())).thenReturn(operation);
        ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
        when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(query);
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        WorkInfo row = mock(WorkInfo.class);
        when(row.getId()).thenReturn(UUID.randomUUID());
        when(row.getState()).thenReturn(WorkInfo.State.RUNNING);
        when(query.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> {
            reading.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError();
            return List.of(row);
        });
        var selected = new CompletableFuture<DownloadWorkerManager.ObservedWork>();
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            String id = "rejectedcancel" + all;
            enqueueObservedZip(context, id, selected::complete, selected::completeExceptionally);
            assertTrue(reading.await(3, TimeUnit.SECONDS));
            if (all) DownloadWorkerManager.cancelAllDownloads(context);
            else DownloadWorkerManager.cancelBundleDownload(context, id, "1.2.3");
            if (all) verify(manager).cancelAllWorkByTag("capacitor_updater_download");
            else verify(manager).cancelUniqueWork(DownloadWorkerManager.uniqueDownloadName(id, "1.2.3"));
            verify(rejected).get();
            release.countDown();
            assertSame(row, selected.get(3, TimeUnit.SECONDS).select(List.of(row)));
        } finally {
            release.countDown();
        }
    }

    @Test
    public void delayedActiveObserverSettlesWithoutTakingReplacement() throws Exception {
        assertMissingObserver(false, false, false);
    }

    @Test
    public void provisionalObserverReleasesWaiterWhenKeepRetainedAnotherUuid() throws Exception {
        assertMissingObserver(true, false, false);
    }

    @Test
    public void prunedObserverLeavesReplacementRegistrationAndSnapshotIntact() throws Exception {
        assertMissingObserver(false, true, false);
    }

    @Test
    public void provisionalObserverReleasesWaiterWhenQueueStaysEmpty() throws Exception {
        assertMissingObserver(true, false, true);
    }

    @Test
    public void confirmedActiveObserverReleasesWaiterWhenQueueStaysEmpty() throws Exception {
        assertMissingObserver(false, false, true);
    }

    @Test
    public void prunedLiveOnlyWorkSettlesShutdownDestination() throws Exception {
        assertMissingObserver(false, false, true, true);
    }

    @Test
    public void provisionalLiveOnlyWorkSettlesShutdownDestination() throws Exception {
        assertMissingObserver(true, false, true, true);
    }

    @Test
    public void registeredSuccessorProtectsStagingBeforeDestinationWrite() throws Exception {
        assertStagingGuard(true);
    }

    @Test
    public void changedDestinationProtectsStagingAfterFinalizationRetires() throws Exception {
        assertStagingGuard(false);
    }

    private void assertStagingGuard(boolean registered) throws Exception {
        String id = "stagingguard" + registered;
        String version = "1.2.3";
        var updater = new CapgoUpdater(new Logger("test"));
        updater.appContext = RuntimeEnvironment.getApplication();
        updater.documentsDir = temporary.newFolder();
        updater.prefs = updater.appContext.getSharedPreferences(id, Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();
        String dest = updater.manifestStagingDest();
        File staging = new File(updater.documentsDir, dest);
        String key = id + CapgoUpdater.MANIFEST_DEST_SUFFIX;
        Method settle = CapgoUpdater.class.getDeclaredMethod("settleCancelledManifest", String.class, String.class, String.class);
        settle.setAccessible(true);
        try {
            // A terminal row skips matchesDownloadingRow, isolating the destination check.
            BundleStatus status = registered ? BundleStatus.DOWNLOADING : BundleStatus.PENDING;
            assertTrue(updater.saveBundleInfo(id, new BundleInfo(id, version, status, new Date(), "")));
            stageTestManifest(updater, id, dest);
            assertTrue(staging.mkdirs());
            if (registered) {
                // The successor has registered but has not written its own destination.
                Method register = CapgoUpdater.class.getDeclaredMethod("registerDownloadFinalization", String.class, boolean.class);
                register.setAccessible(true);
                Method retire = CapgoUpdater.class.getDeclaredMethod("retireDownloadFinalization", register.getReturnType());
                retire.setAccessible(true);
                Object owner = register.invoke(updater, id, false);
                try {
                    assertTrue(updater.hasPendingDownloadFinalizationForBundleId(id));
                    settle.invoke(updater, id, dest, version);
                } finally {
                    retire.invoke(null, owner);
                }
            } else {
                assertFalse(updater.hasPendingDownloadFinalizationForBundleId(id));
                settle.invoke(updater, id, updater.manifestStagingDest(), version);
            }
            assertEquals(status, updater.getBundleInfo(id).getStatus());
            assertEquals(dest, updater.prefs.getString(key, null));
            assertTrue(staging.isDirectory());
            // The exact destination is retired once unprotected.
            assertFalse(updater.hasPendingDownloadFinalizationForBundleId(id));
            settle.invoke(updater, id, dest, version);
            assertEquals(registered ? BundleStatus.ERROR : BundleStatus.PENDING, updater.getBundleInfo(id).getStatus());
            assertNull(updater.prefs.getString(key, null));
            assertFalse(staging.exists());
        } finally {
            updater.shutdown(false);
        }
    }

    @Test
    public void prunedLiveOnlyShutdownPreservesReplacementStaging() throws Exception {
        assertMissingObserver(false, true, false, true);
    }

    private void assertMissingObserver(boolean provisional, boolean successor, boolean empty) throws Exception {
        assertMissingObserver(provisional, successor, empty, false);
    }

    private void assertMissingObserver(boolean provisional, boolean successor, boolean empty, boolean liveOnly) throws Exception {
        assertMissingObserver(provisional, successor, empty, liveOnly, MissingRead.ABSENT);
    }

    @Test
    public void cancelledZipAfterWaiterReleaseReportsOnceAndClearsArchive() throws Exception {
        assertMissingObserver(false, false, false, false, MissingRead.ZIP_CANCELLED);
    }

    @Test
    public void resetCancelledZipRetiresChargeWithoutRefundOrFailure() throws Exception {
        assertMissingObserver(false, false, false, false, MissingRead.ZIP_RESET);
    }

    @Test
    public void missingManifestAfterResetSettlesWithoutReporting() throws Exception {
        assertMissingObserver(false, false, false, false, MissingRead.ABSENT_RESET);
    }

    @Test
    public void missingManifestAfterDeletionRetiresStagingWithoutRecreatingRow() throws Exception {
        assertMissingObserver(false, false, false, false, MissingRead.DELETED);
    }

    @Test
    public void launchAfterPayloadRetirementSuppressesOnlyPreResetFailures() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        var updater = spy(new CapgoUpdater(new Logger("test")));
        updater.appContext = app;
        updater.documentsDir = temporary.newFolder();
        updater.prefs = app.getSharedPreferences("lost-reset-launch", Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();
        updater.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        try (var work = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)) {
            updater.prefs.edit().putLong(CapgoUpdater.RESET_GENERATION, 2L).commit();
            for (String id : List.of("lostold001", "lostnew001")) {
                boolean old = id.equals("lostold001");
                assertTrue(updater.saveBundleInfo(id, new BundleInfo(id, old ? "1" : "2", BundleStatus.DOWNLOADING, new Date(), "")));
                updater.saveDownloadDestination(id, "capgo_manifest_" + id, true, old ? 1L : 2L);
                updater.prefs
                    .edit()
                    .putString(id + "_failure_settlement", UUID.randomUUID() + ":capgo_manifest_" + id)
                    .putInt(id + "_failure_settlement_count", 4)
                    .commit();
            }
            updater.reconcileInterruptedDownloadsOnLaunch();
            updater.reconcileInterruptedDownloadsOnLaunch();
            for (String id : List.of("lostold001", "lostnew001")) {
                assertEquals(BundleStatus.ERROR, updater.getBundleInfo(id).getStatus());
                assertFalse(updater.prefs.contains(id + "_failure_settlement"));
                assertFalse(updater.prefs.contains(id + "_failure_settlement_count"));
            }
            verify(updater, times(0)).sendStats("download_fail", "1");
            verify(updater).sendStats("download_fail", "2");
        } finally {
            updater.shutdown(false);
        }
    }

    private static void stageTestManifest(CapgoUpdater updater, String id, String dest) {
        updater.saveDownloadDestination(id, dest, true, updater.prefs.getLong(CapgoUpdater.RESET_GENERATION, 0));
    }

    private enum MissingRead {
        DELETED,
        ABSENT_RESET,
        DELETING_REFUSED,
        REFUSED,
        ZIP_RESET,
        ZIP_CANCELLED,
        CANCELLED,
        RESET,
        RETRY,
        FAILED,
        ABSENT,
        UNAVAILABLE,
        FINISHED,
        RUNNING,
        DELAYED
    }

    @Test
    public void emptyQueuePublishesRunningProvisionalManifest() throws Exception {
        assertMissingObserver(true, false, true, false, MissingRead.RUNNING);
    }

    @Test
    public void differentQueueRowStillPublishesDelayedManifest() throws Exception {
        assertMissingObserver(true, false, false, false, MissingRead.DELAYED);
    }

    @Test
    public void liveOnlyShutdownRetiresRunningManifest() throws Exception {
        assertMissingObserver(true, false, true, true, MissingRead.RUNNING);
    }

    @Test
    public void shutdownRefusalRetiresStagingAndRefundsWhileDeleting() throws Exception {
        assertMissingObserver(true, false, true, true, MissingRead.DELETING_REFUSED);
    }

    @Test
    public void rejectedShutdownCancellationRefundsConfirmedPreRequestRefusal() throws Exception {
        assertMissingObserver(true, false, true, true, MissingRead.REFUSED);
    }

    @Test
    public void rejectedShutdownCancellationRetiresLateFailureWithoutReporting() throws Exception {
        assertMissingObserver(true, false, true, true, MissingRead.FAILED);
    }

    @Test
    public void liveOnlyShutdownRetiresDelayedManifest() throws Exception {
        assertMissingObserver(true, false, true, true, MissingRead.DELAYED);
    }

    @Test
    public void liveOnlySubscriptionRetriesWithoutAnotherQueueEmission() throws Exception {
        assertMissingObserver(true, false, true, true, MissingRead.RETRY);
    }

    @Test
    public void exactCancellationAfterWaiterReleaseReportsOnce() throws Exception {
        assertMissingObserver(true, false, true, false, MissingRead.CANCELLED);
    }

    @Test
    public void resetCancellationAfterWaiterReleaseDoesNotReportFailure() throws Exception {
        assertMissingObserver(true, false, true, false, MissingRead.RESET);
    }

    @Test
    public void exactFailureAfterWaiterReleaseReportsOnce() throws Exception {
        assertMissingObserver(true, false, true, false, MissingRead.FAILED);
    }

    @Test
    public void failedExactSubscriptionKeepsQueuePublisher() throws Exception {
        assertMissingObserver(false, false, true, false, MissingRead.UNAVAILABLE);
    }

    @Test
    public void emptyQueueRetiresConfirmedFinishedManifest() throws Exception {
        assertMissingObserver(true, false, true, false, MissingRead.FINISHED);
    }

    @SuppressWarnings("unchecked")
    private void assertMissingObserver(boolean provisional, boolean successor, boolean empty, boolean liveOnly, MissingRead read)
        throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        Context context = liveOnly
            ? new android.content.ContextWrapper(app) {
                  private final File blocked = temporary.newFile();

                  @Override
                  public File getNoBackupFilesDir() {
                      return blocked;
                  }
              }
            : app;
        boolean zip = read == MissingRead.ZIP_CANCELLED || read == MissingRead.ZIP_RESET;
        boolean absent = read == MissingRead.DELETED || read == MissingRead.ABSENT || read == MissingRead.ABSENT_RESET;
        boolean reset = read == MissingRead.ABSENT_RESET || read == MissingRead.RESET || read == MissingRead.ZIP_RESET;
        String id = zip ? "lostzip001" : UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        var updater = spy(new CapgoUpdater(new Logger("test")));
        updater.appContext = context;
        updater.documentsDir = temporary.newFolder();
        updater.prefs = context.getSharedPreferences(id, Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();
        var manager = mock(WorkManager.class);
        var continuation = mock(androidx.work.WorkContinuation.class);
        var requests = org.mockito.ArgumentCaptor.forClass(androidx.work.OneTimeWorkRequest.class);
        when(manager.beginUniqueWork(anyString(), any(), requests.capture())).thenReturn(continuation);
        stubKeptOwner(manager, continuation);
        ListenableFuture<List<WorkInfo>> queue = mock(ListenableFuture.class);
        ListenableFuture<WorkInfo> unavailable = mock(ListenableFuture.class);
        if (provisional) {
            when(manager.getWorkInfoById(any(UUID.class))).thenReturn(unavailable);
            when(unavailable.get()).thenThrow(new java.util.concurrent.ExecutionException(new IOException("unavailable")));
            org.mockito.Mockito.doAnswer((inv) -> {
                inv.<Runnable>getArgument(0).run();
                return null;
            })
                .when(unavailable)
                .addListener(any(), any());

            when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(queue);
            // The first read is the manifest preflight, before KEEP.
            var preflight = when(queue.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
            if (!empty) preflight.thenThrow(new TimeoutException(), new TimeoutException());
        } else stubAdmittedCandidate(manager);
        var live = new MutableLiveData<List<WorkInfo>>();
        when(manager.getWorkInfosForUniqueWorkLiveData(anyString())).thenReturn(live);
        var waiter = new CompletableFuture<BundleInfo>();
        boolean restart = liveOnly && successor;
        var next = restart ? new CapgoUpdater(new Logger("replacement")) : updater;
        File replacementFolder = null;
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(app)).thenReturn(manager);
            if (liveOnly) work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            assertTrue(updater.saveBundleInfo(id, new BundleInfo(id, "1.2.3", BundleStatus.DOWNLOADING, new Date(), "")));
            Field ioField = CapgoUpdater.class.getDeclaredField("io");
            ioField.setAccessible(true);
            var io = (java.util.concurrent.ExecutorService) ioField.get(updater);
            var decision = new AtomicReference<>(CapgoUpdater.DownloadTerminalDecision.IN_PROGRESS);
            Field decisions = CapgoUpdater.class.getDeclaredField("downloadTerminalDecisions");
            decisions.setAccessible(true);
            ((Map<String, AtomicReference<CapgoUpdater.DownloadTerminalDecision>>) decisions.get(updater)).put(id, decision);
            var exact = new MutableLiveData<WorkInfo>();
            if (read == MissingRead.DELAYED && !empty) {
                when(manager.getWorkInfoByIdLiveData(any(UUID.class))).thenReturn(exact);
                waiter = new CompletableFuture<BundleInfo>() {
                    @Override
                    public BundleInfo get(long timeout, TimeUnit unit)
                        throws InterruptedException, java.util.concurrent.ExecutionException, TimeoutException {
                        WorkInfo other = mock(WorkInfo.class);
                        when(other.getId()).thenReturn(UUID.randomUUID());
                        live.setValue(List.of(other));
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                        while (!isDone() && System.nanoTime() < deadline) {
                            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                            Thread.sleep(5);
                        }
                        assertTrue(isCancelled());
                        return super.get(timeout, unit);
                    }
                };
                org.mockito.Mockito.doReturn(waiter).when(updater).newDownloadFuture();
                Method await = CapgoUpdater.class.getDeclaredMethod(
                    "awaitManualDownload",
                    String.class,
                    String.class,
                    String.class,
                    String.class,
                    String.class,
                    String.class,
                    JSONArray.class
                );
                await.setAccessible(true);
                var failure = org.junit.Assert.assertThrows(java.lang.reflect.InvocationTargetException.class, () ->
                    await.invoke(
                        updater,
                        id,
                        "https://example.com/update",
                        updater.manifestStagingDest(),
                        "1.2.3",
                        "",
                        "",
                        new JSONArray().put("fresh")
                    )
                );
                assertTrue(failure.getCause() instanceof CapgoUpdater.UnconfirmedDownloadException);
                verify(updater, times(0)).sendStats("download_fail", "1.2.3");
            } else startManualTransfer(updater, id, "1.2.3", waiter, !zip);
            UUID original = requests.getValue().getId();
            String digest = requests.getValue().getWorkSpec().input.getString(DataManager.MANIFEST_DIGEST);
            boolean fallback = read == MissingRead.UNAVAILABLE;
            if (fallback) when(manager.getWorkInfoByIdLiveData(original)).thenThrow(new IllegalStateException("unavailable"));
            else if (read == MissingRead.RETRY) when(manager.getWorkInfoByIdLiveData(original))
                .thenThrow(new IllegalStateException("transient"))
                .thenReturn(exact);
            else when(manager.getWorkInfoByIdLiveData(original)).thenReturn(exact);
            if (read == MissingRead.DELETED) assertTrue(updater.saveBundleInfo(id, null));
            if (absent) exact.setValue(null);
            else if (read == MissingRead.RUNNING) {
                WorkInfo activeRow = mock(WorkInfo.class);
                when(activeRow.getId()).thenReturn(original);
                when(activeRow.getState()).thenReturn(WorkInfo.State.RUNNING);
                when(activeRow.getProgress()).thenReturn(Data.EMPTY);
                exact.setValue(activeRow);
            }
            WorkInfo success = mock(WorkInfo.class);
            when(success.getId()).thenReturn(original);
            when(success.getState()).thenReturn(WorkInfo.State.SUCCEEDED);
            when(success.getProgress()).thenReturn(Data.EMPTY);
            File partial = null;
            boolean deleting = read == MissingRead.DELETING_REFUSED;
            boolean refusal = deleting || read == MissingRead.REFUSED;
            boolean failed = refusal || read == MissingRead.FAILED;
            if (zip || read == MissingRead.ABSENT_RESET || (liveOnly && failed)) {
                assertEquals(CapgoUpdater.RETRY_CHARGED, updater.chargeIncompleteDownloadRetry("1.2.3", true));
                updater.bindChargedRetryAttempt("1.2.3", id);
                assertEquals(id, updater.pendingRetryChargeAttempt("1.2.3"));
            }
            if (read == MissingRead.ABSENT_RESET) updater.prefs.edit().putLong(CapgoUpdater.RESET_GENERATION, 1L).commit();
            if (zip) {
                partial = new File(updater.documentsDir, updater.prefs.getString(id + CapgoUpdater.ZIP_DEST_SUFFIX, null));
                assertTrue(partial.createNewFile());
            } else if (absent && !liveOnly && !successor) {
                partial = new File(updater.documentsDir, updater.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null));
                assertTrue(partial.mkdirs());
            } else if (!absent) {
                String dest = updater.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null);
                var folder = new File(updater.documentsDir, dest);
                assertTrue(folder.mkdirs());
                java.nio.file.Files.write(
                    new File(folder, "index.html").toPath(),
                    "retained".getBytes(java.nio.charset.StandardCharsets.UTF_8)
                );
                when(success.getOutputData()).thenReturn(
                    new Data.Builder()
                        .putString(DownloadService.FILEDEST, dest)
                        .putString(DownloadService.VERSION, "1.2.3")
                        .putBoolean(DownloadService.IS_MANIFEST, true)
                        .putBoolean(DownloadService.PRE_REQUEST_REFUSAL, refusal)
                        .build()
                );
                if (failed) when(success.getState()).thenReturn(WorkInfo.State.FAILED);
                if (read == MissingRead.FINISHED) exact.setValue(success);
            }
            assertEquals(!liveOnly && !zip, DataManager.hasSnapshot(context, id));
            assertTrue(updater.isVersionDownloadObservedInThisProcess("1.2.3"));
            var nextWaiter = new CompletableFuture<BundleInfo>();
            if (restart) {
                // Start a new updater after shutdown requests cancellation but
                // before the original observer sees the replacement's row.
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                assertTrue(live.hasObservers());
                assertTrue(requests.getValue().getWorkSpec().input.getBoolean(DataManager.LIVE_ONLY, false));
                updater.shutdown(true);
                verify(manager).cancelWorkById(original);
                assertFalse(waiter.isDone());
                next.appContext = app;
                next.documentsDir = updater.documentsDir;
                next.prefs = updater.prefs;
                next.editor = next.prefs.edit();
            }
            if (successor) startManualManifest(next, id, "1.2.3", nextWaiter);
            if (restart) {
                String dest = next.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null);
                assertNotNull(dest);
                replacementFolder = new File(next.documentsDir, dest);
                assertTrue(replacementFolder.mkdirs());
                assertEquals(CapgoUpdater.RETRY_CHARGED, next.chargeIncompleteDownloadRetry("1.2.3", true));
                next.bindChargedRetryAttempt("1.2.3", id);
                org.junit.Assert.assertNotEquals(original, requests.getValue().getId());
            }
            WorkInfo replacement = mock(WorkInfo.class);
            when(replacement.getId()).thenReturn(successor ? requests.getValue().getId() : UUID.randomUUID());
            when(replacement.getState()).thenReturn(WorkInfo.State.ENQUEUED);
            when(replacement.getProgress()).thenReturn(Data.EMPTY);
            live.setValue(empty ? List.of() : List.of(replacement));
            if (empty) {
                var main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper());
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (!live.hasObservers() && System.nanoTime() < limit) {
                    main.idle();
                    Thread.sleep(5);
                }
                assertTrue(live.hasObservers());
                // A matching row cancels the pending release, even if the
                // observer's initial view of the queue was empty.
                WorkInfo active = mock(WorkInfo.class);
                when(active.getId()).thenReturn(original);
                when(active.getState()).thenReturn(WorkInfo.State.RUNNING);
                when(active.getProgress()).thenReturn(Data.EMPTY);
                live.setValue(List.of(active));
                main.idleFor(1100, TimeUnit.MILLISECONDS);
                assertTrue(live.hasObservers());
                assertFalse(waiter.isDone());
                assertEquals(!liveOnly && !zip, DataManager.hasSnapshot(context, id));
                if (liveOnly) {
                    assertTrue(requests.getValue().getWorkSpec().input.getBoolean(DataManager.LIVE_ONLY, false));
                    if (failed) when(manager.cancelWorkById(original)).thenThrow(new IllegalStateException("rejected"));
                    updater.shutdown(true);
                    verify(manager).cancelWorkById(original);
                    assertNotNull(updater.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null));
                }
                var unblock = new CountDownLatch(1);
                var blocked = io.submit(() -> unblock.await(5, TimeUnit.SECONDS));
                try {
                    live.setValue(List.of());
                    main.idleFor(600, TimeUnit.MILLISECONDS);
                    assertTrue(updater.isVersionDownloadObservedInThisProcess("1.2.3"));
                    assertFalse(waiter.isDone());
                    live.setValue(List.of());
                    main.idleFor(500, TimeUnit.MILLISECONDS);
                    if (!liveOnly) {
                        assertTrue(waiter.isCancelled());
                        assertEquals(CapgoUpdater.DownloadTerminalDecision.MISSING_WORK, decision.get());
                        assertTrue(updater.hasPendingDownloadFinalizationForBundleId(id));
                        assertTrue(DataManager.getInstance().hasManifestRequest(id, original));
                    }
                } finally {
                    unblock.countDown();
                }
                assertTrue(blocked.get(3, TimeUnit.SECONDS));
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (!waiter.isDone() && System.nanoTime() < deadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                Thread.sleep(5);
            }
            assertTrue(waiter.isCancelled());
            io.submit(() -> {}).get(3, TimeUnit.SECONDS);
            if (provisional) verify(queue, times(empty ? 2 : 3)).get(any(Long.class), any(TimeUnit.class));
            if (read == MissingRead.RETRY) {
                assertTrue(live.hasObservers());
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(1000, TimeUnit.MILLISECONDS);
            }
            verify(manager, times(read == MissingRead.RETRY ? 2 : 1)).getWorkInfoByIdLiveData(original);
            File deletingFolder = null;
            boolean keep = read != MissingRead.FINISHED && !absent;
            if (keep) {
                assertEquals(!fallback, exact.hasObservers());
                assertEquals(fallback, live.hasObservers());
                assertTrue(updater.hasPendingDownloadFinalizationForBundleId(id));
                assertTrue(updater.isVersionDownloadObservedInThisProcess("1.2.3"));
                if (!zip) {
                    var data = DataManager.getInstance();
                    assertNotNull(data.queuedManifest(id, digest, original));
                    if (!liveOnly) assertNotNull(data.loadManifest(app, id, digest));
                    assertNotNull(updater.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null));
                    if (!failed) assertTrue(data.reserveManifestPublication(id, original));
                }
                if (reset) updater.prefs.edit().putLong(CapgoUpdater.RESET_GENERATION, 1L).commit();
                if (zip || read == MissingRead.CANCELLED || read == MissingRead.RESET) when(success.getState()).thenReturn(
                    WorkInfo.State.CANCELLED
                );

                if (deleting) {
                    deletingFolder = new File(updater.documentsDir, updater.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null));
                    assertTrue(deletingFolder.isDirectory());
                    assertTrue(updater.saveBundleInfo(id, updater.getBundleInfo(id).setStatus(BundleStatus.DELETING)));
                }
                if (fallback) live.setValue(List.of(success));
                else exact.setValue(success);
            }
            if (!absent) {
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (updater.hasPendingDownloadFinalizationForBundleId(id) && System.nanoTime() < limit) Thread.sleep(5);
                io.submit(() -> {}).get(3, TimeUnit.SECONDS);
                assertTrue(updater.hasStoredBundleInfoForRetry(id));
                if (zip) {
                    assertNull(updater.pendingRetryChargeAttempt("1.2.3"));
                    assertEquals(1, updater.incompleteDownloadRetryCount("1.2.3"));
                }
                if (liveOnly) {
                    if (failed) {
                        assertNull(updater.pendingRetryChargeAttempt("1.2.3"));
                        assertEquals(refusal ? 0 : 1, updater.incompleteDownloadRetryCount("1.2.3"));
                        assertEquals(refusal, updater.hasIncompleteDownloadRetryReservation("1.2.3"));
                    }
                    assertEquals(deleting ? BundleStatus.DELETING : BundleStatus.ERROR, updater.getBundleInfo(id).getStatus());
                    if (deleting) assertFalse(deletingFolder.exists());
                    assertFalse(new File(updater.documentsDir, "versions/" + id + "/index.html").exists());
                    assertFalse(updater.prefs.contains(id + CapgoUpdater.MANIFEST_DEST_SUFFIX));
                    verify(updater, times(0)).notifyListeners(org.mockito.ArgumentMatchers.eq("downloadFailed"), any());
                    verify(updater, times(0)).sendStats("download_fail", "1.2.3");
                } else if (reset) {
                    verify(updater, times(0)).notifyListeners(org.mockito.ArgumentMatchers.eq("downloadFailed"), any());
                    verify(updater, times(0)).sendStats("download_fail", "1.2.3");
                } else if (zip || read == MissingRead.FAILED || read == MissingRead.CANCELLED) {
                    assertEquals(BundleStatus.ERROR, updater.getBundleInfo(id).getStatus());
                    verify(updater).notifyListeners(org.mockito.ArgumentMatchers.eq("downloadFailed"), any());
                    verify(updater).sendStats("download_fail", "1.2.3");
                } else {
                    assertEquals(BundleStatus.PENDING, updater.getBundleInfo(id).getStatus());
                    assertEquals(
                        "retained",
                        new String(
                            java.nio.file.Files.readAllBytes(new File(updater.documentsDir, "versions/" + id + "/index.html").toPath()),
                            java.nio.charset.StandardCharsets.UTF_8
                        )
                    );
                    verify(updater, times(0)).notifyListeners(org.mockito.ArgumentMatchers.eq("downloadFailed"), any());
                    verify(updater, times(0)).sendStats("download_fail", "1.2.3");
                }
                assertTrue(waiter.isCancelled());
            }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            assertFalse(exact.hasObservers());
            assertEquals(successor, updater.hasPendingDownloadFinalizationForBundleId(id));
            assertEquals(successor, next.isVersionDownloadObservedInThisProcess("1.2.3"));
            assertFalse(DataManager.getInstance().hasManifestRequest(id, original));
            assertEquals(successor, DataManager.hasSnapshot(app, id));
            if (partial != null) {
                assertFalse(partial.exists());
                assertFalse(updater.prefs.contains(id + (zip ? CapgoUpdater.ZIP_DEST_SUFFIX : CapgoUpdater.MANIFEST_DEST_SUFFIX)));
                if (read == MissingRead.DELETED) {
                    assertFalse(updater.hasStoredBundleInfoForRetry(id));
                    verify(updater, times(0)).sendStats("download_fail", "1.2.3");
                    return;
                }
                assertTrue(
                    updater
                        .list(true)
                        .stream()
                        .anyMatch((row) -> id.equals(row.getId()) && row.getStatus() == BundleStatus.ERROR)
                );
                assertEquals(!reset, updater.prefs.getBoolean("capgo_incomplete_fail_reported_" + id, false));
                if (reset) {
                    assertNull(updater.pendingRetryChargeAttempt("1.2.3"));
                    assertEquals(1, updater.incompleteDownloadRetryCount("1.2.3"));
                }
                assertEquals(BundleStatus.ERROR, updater.getBundleInfo(id).getStatus());
                updater.reconcileInterruptedDownloadsOnLaunch();
                verify(updater, times(reset ? 0 : 1)).sendStats("download_fail", "1.2.3");
            }
            if (!absent) return;
            int failures = reset || liveOnly || successor ? 0 : 1;
            verify(updater, times(failures)).notifyListeners(org.mockito.ArgumentMatchers.eq("downloadFailed"), any());
            verify(updater, times(failures)).sendStats("download_fail", "1.2.3");
            if (successor) {
                assertFalse(nextWaiter.isDone());
                assertTrue(DataManager.getInstance().hasManifestRequest(id, replacement.getId()));
            }
            if (restart) {
                assertFalse(updater.isVersionDownloadObservedInThisProcess("1.2.3"));
                assertTrue(replacementFolder.isDirectory());
                assertEquals(replacementFolder.getName(), next.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null));
                assertEquals(id, next.pendingRetryChargeAttempt("1.2.3"));
            } else if (liveOnly) assertNull(updater.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null));
            assertEquals(successor ? BundleStatus.DOWNLOADING : BundleStatus.ERROR, updater.getBundleInfo(id).getStatus());
        } finally {
            updater.shutdown(false);
            if (restart) next.shutdown(false);
            DataManager.getInstance().clearManifest(app, id);
        }
    }

    @Test
    public void unparkedObserverPinsRetainedResultBeforeLaterEnqueue() throws Exception {
        assertRetainedReadAcrossCancellation(false, false);
    }

    @Test
    public void cancelledOwnerLookupCannotSelectReplacement() throws Exception {
        assertRetainedReadAcrossCancellation(true, false);
    }

    @Test
    public void cancelledOwnerLookupWithPrunedRowSettlesManualWaiter() throws Exception {
        assertRetainedReadAcrossCancellation(true, true);
    }

    @SuppressWarnings("unchecked")
    private void assertRetainedReadAcrossCancellation(boolean cancel, boolean pruned) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String id = "retainedread" + cancel + pruned;
        var manager = mock(WorkManager.class);
        var continuation = mock(androidx.work.WorkContinuation.class);
        var request = org.mockito.ArgumentCaptor.forClass(androidx.work.OneTimeWorkRequest.class);
        when(manager.beginUniqueWork(anyString(), any(), request.capture())).thenReturn(continuation);
        var operation = stubKeptOwner(manager, continuation);
        when(manager.cancelUniqueWork(anyString())).thenReturn(operation);
        ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
        when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(query);
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        WorkInfo row = mock(WorkInfo.class);
        when(row.getId()).thenReturn(UUID.randomUUID());
        when(row.getState()).thenReturn(cancel ? WorkInfo.State.RUNNING : WorkInfo.State.SUCCEEDED);
        var updater = spy(new CapgoUpdater(new Logger("test")));
        updater.appContext = context;
        updater.documentsDir = temporary.newFolder();
        updater.prefs = context.getSharedPreferences(id, Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();
        var waiter = new CompletableFuture<BundleInfo>();
        String version = "1.2.3";
        String replacement = updater.manifestStagingDest();
        when(manager.getWorkInfosForUniqueWorkLiveData(anyString())).thenReturn(new MutableLiveData<>());
        var preflight = new java.util.concurrent.atomic.AtomicBoolean(cancel);
        when(query.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> {
            if (preflight.getAndSet(false)) return List.of();
            reading.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("owner lookup blocked");
            return pruned ? List.of() : List.of(row);
        });
        var selected = new Compat.CompletableFuture<DownloadWorkerManager.ObservedWork>();
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            if (cancel) {
                assertTrue(updater.saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(), "")));
                startManualManifest(updater, id, version, waiter);
            } else enqueueObservedZip(context, id, selected::complete, selected::completeExceptionally);
            assertTrue(reading.await(3, TimeUnit.SECONDS));
            if (cancel) {
                DownloadWorkerManager.cancelBundleDownload(context, id, "1.2.3");
                preflight.set(true);
                stubAdmittedCandidate(manager);
                DataManager.getInstance().setManifest(id, new JSONArray().put("replacement"));
                enqueuePublicManifest(context, id, version);
                updater.prefs
                    .edit()
                    .putString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, replacement)
                    .commit();
                assertEquals(CapgoUpdater.RETRY_CHARGED, updater.chargeIncompleteDownloadRetry(version, true));
                updater.bindChargedRetryAttempt(version, id);
                verify(continuation, times(2)).enqueue();
                when(row.getId()).thenReturn(request.getValue().getId());
            }
            release.countDown();
            if (cancel) {
                assertThrows(java.util.concurrent.CancellationException.class, () -> waiter.get(3, TimeUnit.SECONDS));
                assertEquals(BundleStatus.DOWNLOADING, updater.getBundleInfo(id).getStatus());
                assertEquals(replacement, updater.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null));
                var successor = request.getValue();
                String digest = successor.getWorkSpec().input.getString(DataManager.MANIFEST_DIGEST);
                assertEquals("replacement", DataManager.getInstance().queuedManifest(id, digest, successor.getId()).getString(0));
                assertEquals(id, updater.pendingRetryChargeAttempt(version));
                assertFalse(updater.hasPendingDownloadFinalizationForBundleId(id));
                verify(updater, times(0)).notifyListeners(
                    org.mockito.ArgumentMatchers.eq("downloadFailed"),
                    org.mockito.ArgumentMatchers.anyMap()
                );
                verify(updater, times(0)).sendStats("download_fail", version);
            } else {
                var observed = selected.get(3, TimeUnit.SECONDS);
                assertEquals(row.getId(), observed.pinnedId());
                assertSame(row, observed.select(List.of()));
            }
        } finally {
            release.countDown();
            updater.shutdown(false);
            DataManager.getInstance().clearManifest(context, id);
        }
    }

    @Test
    public void droppedZipWithMissingOwnerFailsWithoutTakingSuccessorResult() throws Exception {
        assertParkedManifestAfterKeep(KeepOutcome.MISSING_OWNER);
    }

    @Test
    public void lateManifestRechecksKeepAfterCancellationLookupFails() throws Exception {
        assertParkedManifestAfterKeep(KeepOutcome.CROSSED_CANCELLATION);
    }

    @Test
    public void droppedZipRetriesLookupAndFollowsRunningOwner() throws Exception {
        assertParkedManifestAfterKeep(KeepOutcome.RUNNING);
    }

    @Test
    public void droppedZipFailsOriginalAndReleasesSuccessorAfterBothReadsTimeout() throws Exception {
        assertParkedManifestAfterKeep(KeepOutcome.UNAVAILABLE);
    }

    @Test
    public void stalledKeepWithoutQueueOwnerPinsOnlyOriginal() throws Exception {
        assertParkedManifestAfterKeep(KeepOutcome.STALLED_MISSING);
    }

    @Test
    public void stalledKeepWithBothQueueReadsUnavailablePinsOnlyOriginal() throws Exception {
        assertParkedManifestAfterKeep(KeepOutcome.STALLED_UNAVAILABLE);
    }

    private enum KeepOutcome {
        STALLED_UNAVAILABLE,
        STALLED_MISSING,
        UNAVAILABLE,
        RUNNING,
        MISSING_OWNER,
        CROSSED_CANCELLATION,
        DROPPED,
        STALLED,
        SUCCEEDED,
        FAILED,
        THREW
    }

    @SuppressWarnings("unchecked")
    private void assertParkedManifestAfterKeep(KeepOutcome outcome) throws Exception {
        boolean stalled =
            outcome == KeepOutcome.STALLED_UNAVAILABLE || outcome == KeepOutcome.STALLED || outcome == KeepOutcome.STALLED_MISSING;
        boolean running = outcome == KeepOutcome.RUNNING;
        boolean dropped =
            outcome == KeepOutcome.UNAVAILABLE || running || outcome == KeepOutcome.DROPPED || outcome == KeepOutcome.MISSING_OWNER;
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "parkedafterkeep" + outcome.name().replace("_", "");
        WorkManager manager = mock(WorkManager.class);
        var continuation = mock(androidx.work.WorkContinuation.class);
        var request = org.mockito.ArgumentCaptor.forClass(androidx.work.OneTimeWorkRequest.class);
        when(manager.beginUniqueWork(anyString(), any(), request.capture())).thenReturn(continuation);
        var next = stubKeptOwner(manager, continuation);
        ListenableFuture<WorkInfo> hanging = mock(ListenableFuture.class);
        if (!dropped) when(manager.getWorkInfoById(any(UUID.class))).thenReturn(hanging);
        boolean crossing = outcome == KeepOutcome.CROSSED_CANCELLATION;
        WorkInfo finished = mock(WorkInfo.class);
        if (!stalled && !dropped) {
            if (crossing) when(finished.getState()).thenReturn(WorkInfo.State.RUNNING);
            else if (outcome == KeepOutcome.THREW) when(finished.getState()).thenThrow(new IllegalStateException("unreadable state"));
            else when(finished.getState()).thenReturn(WorkInfo.State.valueOf(outcome.name()));
            when(hanging.get()).thenReturn(finished);
            org.mockito.Mockito.doAnswer((inv) -> {
                inv.<Runnable>getArgument(0).run();
                return null;
            })
                .when(hanging)
                .addListener(any(), any());
        }
        var pending = mock(androidx.work.Operation.class);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> result = mock(ListenableFuture.class);
        when(pending.getResult()).thenReturn(result);
        when(continuation.enqueue()).thenReturn(pending, next);
        ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
        when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(query);
        when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            WorkInfo retained = mock(WorkInfo.class);
            when(retained.getId()).thenReturn(UUID.randomUUID());
            when(retained.getState()).thenReturn(WorkInfo.State.SUCCEEDED);
            CountDownLatch reading = new CountDownLatch(1);
            CountDownLatch resume = new CountDownLatch(1);
            var ownerReads = new AtomicInteger();
            var readsAtSelection = new AtomicInteger();
            ListenableFuture<List<WorkInfo>> preflight = mock(ListenableFuture.class);
            if (outcome == KeepOutcome.STALLED) {
                when(finished.getState()).thenReturn(WorkInfo.State.SUCCEEDED);
                when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(finished), List.of());
            } else if (running) {
                when(retained.getState()).thenReturn(WorkInfo.State.RUNNING);
                when(query.get(any(Long.class), any(TimeUnit.class)))
                    .thenAnswer((inv) -> {
                        reading.countDown();
                        if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("owner read not released");
                        throw new TimeoutException();
                    })
                    .thenReturn(List.of(retained));
            } else if (outcome == KeepOutcome.UNAVAILABLE || outcome == KeepOutcome.STALLED_UNAVAILABLE) {
                when(preflight.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
                when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(query, query, preflight);
                when(query.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> {
                    ownerReads.incrementAndGet();
                    throw new TimeoutException();
                });
            } else if (outcome == KeepOutcome.DROPPED) {
                when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(retained));
            }
            var observed = new AtomicReference<DownloadWorkerManager.ObservedWork>();
            var failed = new AtomicReference<Throwable>();
            CountDownLatch originalSelected = new CountDownLatch(1);
            enqueueObservedZip(
                context,
                id,
                (selected) -> {
                    readsAtSelection.set(ownerReads.get());
                    observed.set(selected);
                    originalSelected.countDown();
                },
                failed::set
            );
            UUID original = request.getValue().getId();
            when(finished.getId()).thenReturn(original);
            JSONArray manifest = new JSONArray().put("successor");
            data.setManifest(id, manifest);
            var follower = new AtomicReference<DownloadWorkerManager.ObservedWork>();
            CountDownLatch followed = new CountDownLatch(1);
            if (running) enqueueObservedZip(
                context,
                id,
                (selected) -> {
                    follower.set(selected);
                    followed.countDown();
                },
                failed::set
            );
            else if (!crossing) enqueuePublicManifest(context, id);
            verify(continuation).enqueue();
            var listener = org.mockito.ArgumentCaptor.forClass(Runnable.class);
            verify(result).addListener(listener.capture(), any());
            if (crossing) {
                ListenableFuture<List<WorkInfo>> snapshot = mock(ListenableFuture.class);
                when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery("1.2.3"))).thenReturn(snapshot);
                when(snapshot.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> {
                    listener.getValue().run();
                    when(finished.getState()).thenReturn(WorkInfo.State.SUCCEEDED);
                    enqueuePublicManifest(context, id);
                    throw new TimeoutException("unconfirmed cancellation");
                });
                assertFalse(DownloadWorkerManager.cancelVersionDownloadAndAwait(context, "1.2.3"));
            } else if (stalled) {
                Field field = DownloadWorkerManager.class.getDeclaredField("cancelExecutor");
                field.setAccessible(true);
                CountDownLatch blocked = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                var blocker = ((java.util.concurrent.ExecutorService) field.get(null)).submit(() -> {
                    blocked.countDown();
                    return release.await(8, TimeUnit.SECONDS);
                });
                try {
                    assertTrue(blocked.await(2, TimeUnit.SECONDS));
                    listener.getValue().run();
                    verify(hanging, org.mockito.Mockito.timeout(5000).times(2)).cancel(false);
                } finally {
                    release.countDown();
                }
                assertTrue(blocker.get(2, TimeUnit.SECONDS));
                verify(continuation, org.mockito.Mockito.timeout(3000).times(2)).enqueue();
                var late = org.mockito.ArgumentCaptor.forClass(Runnable.class);
                verify(hanging, times(2)).addListener(late.capture(), any());
                for (Runnable callback : late.getAllValues()) callback.run();
                verify(hanging, times(0)).get();
            } else listener.getValue().run();
            if (running) {
                try {
                    assertTrue(reading.await(3, TimeUnit.SECONDS));
                    drainCancellationExecutor();
                } finally {
                    resume.countDown();
                }
                assertTrue(originalSelected.await(3, TimeUnit.SECONDS));
                assertTrue(followed.await(3, TimeUnit.SECONDS));
                verify(query, times(2)).get(any(Long.class), any(TimeUnit.class));
                verify(continuation).enqueue();
                assertEquals(retained.getId(), observed.get().pinnedId());
                assertEquals(retained.getId(), follower.get().pinnedId());
                assertSame(retained, observed.get().select(List.of(retained)));
                return;
            }
            if (dropped) verify(continuation, org.mockito.Mockito.timeout(3000).times(2)).enqueue();
            drainCancellationExecutor();
            verify(continuation, times(2)).enqueue();
            var admitted = request.getValue();
            WorkInfo successor = mock(WorkInfo.class);
            when(successor.getId()).thenReturn(admitted.getId());
            when(successor.getState()).thenReturn(WorkInfo.State.ENQUEUED);
            if (outcome == KeepOutcome.UNAVAILABLE || outcome == KeepOutcome.STALLED_UNAVAILABLE) {
                verify(query, times(2)).get(any(Long.class), any(TimeUnit.class));
                verify(preflight).get(any(Long.class), any(TimeUnit.class));
                if (outcome == KeepOutcome.STALLED_UNAVAILABLE) assertEquals(2, readsAtSelection.get());
            }
            if (outcome == KeepOutcome.UNAVAILABLE) {
                assertNull(observed.get());
                assertTrue(failed.get() instanceof TimeoutException);
            } else if (outcome == KeepOutcome.STALLED_MISSING || outcome == KeepOutcome.STALLED_UNAVAILABLE) {
                assertNull(failed.get());
                assertEquals(original, observed.get().pinnedId());
                assertNull(observed.get().select(List.of(successor)));
                assertSame(finished, observed.get().select(List.of(successor, finished)));
            } else if (outcome == KeepOutcome.MISSING_OWNER) {
                assertNull(observed.get());
                assertTrue(failed.get() instanceof IllegalStateException);
            } else if (dropped) {
                assertEquals(retained.getId(), observed.get().pinnedId());
                assertSame(retained, observed.get().select(List.of(successor)));
                assertSame(retained, observed.get().select(List.of(successor, retained)));
            } else {
                if (stalled) assertSame(finished, observed.get().select(List.of(successor)));
                else assertEquals(original, observed.get().pinnedId());
                if (stalled) when(finished.getState()).thenReturn(WorkInfo.State.SUCCEEDED);
                if (outcome == KeepOutcome.SUCCEEDED || outcome == KeepOutcome.FAILED) {
                    assertSame(finished, observed.get().select(List.of(successor)));
                    assertSame(finished, observed.get().select(List.of()));
                }
                assertSame(finished, observed.get().select(List.of(successor, finished)));
                assertEquals(original, observed.get().pinnedId());
            }
            String digest = admitted.getWorkSpec().input.getString(DataManager.MANIFEST_DIGEST);
            assertEquals(manifest.toString(), data.queuedManifest(id, digest, admitted.getId()).toString());
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void unreadableQueueAllowsOnlyMatchingLegacyWorkerToClaimKeptManifest() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "unknownlegacy";
        WorkManager manager = mock(WorkManager.class);
        var continuation = mock(androidx.work.WorkContinuation.class);
        stubKeptOwner(manager, continuation);
        when(manager.beginUniqueWork(anyString(), any(), any(androidx.work.OneTimeWorkRequest.class))).thenReturn(continuation);
        ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
        when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(query);
        when(query.get(any(Long.class), any(TimeUnit.class))).thenThrow(new TimeoutException());
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            JSONArray manifest = new JSONArray().put("legacy");
            data.setManifest(id, manifest);
            enqueuePublicManifest(context, id);
            UUID old = UUID.randomUUID();
            String frozen = manifest.toString();
            manifest.put("mutated");
            assertNull(data.queuedManifest(id, null, UUID.randomUUID(), "other"));
            assertEquals(frozen, data.queuedManifest(id, null, old, "1.2.3").toString());
            assertNull(data.queuedManifest(id, null, UUID.randomUUID(), "1.2.3"));
            data.retireObservedManifest(id, "1.2.3", old);
            assertNull(data.getManifest(id));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void terminalReplacementRetiresLegacyStageWithoutKeepConfirmation() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "fastreplacement";
        UUID old = UUID.randomUUID();
        UUID replacement = UUID.randomUUID();
        JSONArray manifest = new JSONArray().put("index.html");
        data.setManifest(id, manifest);
        try {
            String digest = data.persistManifest(context, id, replacement, data.captureManifest(id), "1.0");
            data.bindLegacyReader(id, "1.0", manifest, data.captureManifest(id), old, replacement);
            data.markSubmitted(id, replacement);
            assertEquals(manifest.toString(), data.queuedManifest(id, null, old).toString());
            data.retireObservedManifest(id, "1.0", replacement);
            assertNull(data.getManifest(id));
            assertNull(data.loadManifest(context, id, digest));
            data.confirmAdmission(id, replacement);
            assertNull(data.getManifest(id));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void parkingAnotherManifestCannotRevokeBoundLegacyReader() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "overlappedlegacy";
        UUID owner = UUID.randomUUID();
        UUID candidate = UUID.randomUUID();
        JSONArray first = new JSONArray().put("first");
        JSONArray parked = new JSONArray().put("parked");
        try {
            data.setManifest(id, first);
            data.persistManifest(context, id, candidate, data.captureManifest(id), "1");
            data.bindLegacyReader(id, "1", first, data.captureManifest(id), owner, candidate);
            data.markSubmitted(id, candidate);
            data.setManifest(id, parked);
            assertSame(parked, data.getManifest(id));
            assertEquals(first.toString(), data.queuedManifest(id, null, owner, "1").toString());
            data.discardStagedManifest(id, parked);
            data.discardKeepCandidate(id, candidate);
            assertEquals(first.toString(), data.queuedManifest(id, null, owner, "1").toString());
            assertNull(data.queuedManifest(id, null, UUID.randomUUID(), "1"));
            data.setManifest(id, parked);
            data.retireObservedManifest(id, "1", owner);
            assertSame(parked, data.getManifest(id));
            data.discardStagedManifest(id, parked);
            assertNull(data.queuedManifest(id, null, owner, "1"));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void legacyManifestRemainsReadableAfterKeepDiscardsReplacement() throws Exception {
        assertLegacyManifestHandoff("keptold", false);
    }

    @Test
    public void legacyManifestCanStartWhileKeepIsPending() throws Exception {
        assertLegacyManifestHandoff("readingold", true);
    }

    @SuppressWarnings("unchecked")
    private void assertLegacyManifestHandoff(String id, boolean early) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        WorkManager manager = mock(WorkManager.class);
        var continuation = mock(androidx.work.WorkContinuation.class);
        stubKeptOwner(manager, continuation);
        UUID old = UUID.randomUUID();
        WorkInfo existing = mock(WorkInfo.class);
        when(existing.getId()).thenReturn(old);
        when(existing.getState()).thenReturn(WorkInfo.State.ENQUEUED);
        ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
        when(manager.getWorkInfosForUniqueWork(DownloadWorkerManager.uniqueDownloadName(id, "1.2.3"))).thenReturn(query);
        when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(existing));
        JSONArray manifest = new JSONArray().put("index.html");
        data.setManifest(id, manifest);
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            when(manager.beginUniqueWork(anyString(), any(), any(androidx.work.OneTimeWorkRequest.class))).thenAnswer((inv) -> {
                assertNull(data.queuedManifest(id, null, UUID.randomUUID()));
                if (early) assertEquals(manifest.toString(), data.queuedManifest(id, null, old).toString());
                return continuation;
            });
            enqueuePublicManifest(context, id);
            verify(continuation).enqueue();
            assertNull(data.queuedManifest(id, null, UUID.randomUUID()));
            assertEquals(manifest.toString(), data.queuedManifest(id, null, old).toString());
            data.retireObservedManifest(id, "1.2.3", old);
            assertNull(data.getManifest(id));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void unavailableManifestLookupLetsKeepArbitrateAndRetiresOnlyDiscardedRequest() throws Exception {
        assertManifestLookupFallback(false);
    }

    @Test
    public void failedKeepConfirmationPreservesPotentiallyAcceptedManifest() throws Exception {
        assertManifestLookupFallback(true);
    }

    @SuppressWarnings("unchecked")
    @Test
    public void staleUnfinishedLookupStillLetsKeepAdmitTheFreshManifest() throws Exception {
        assertManifestLookupFallback(false, true);
    }

    private void assertManifestLookupFallback(boolean confirmationFails) throws Exception {
        assertManifestLookupFallback(confirmationFails, false);
    }

    private void assertManifestLookupFallback(boolean confirmationFails, boolean stale) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String id = "lookupfail";
        DataManager data = DataManager.getInstance();
        WorkManager manager = mock(WorkManager.class);
        var continuation = mock(androidx.work.WorkContinuation.class);
        var operation = mock(androidx.work.Operation.class);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> result = mock(ListenableFuture.class);
        ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
        ListenableFuture<WorkInfo> byId = mock(ListenableFuture.class);
        var requests = org.mockito.ArgumentCaptor.forClass(androidx.work.OneTimeWorkRequest.class);
        String name = "bundle_" + id + "_1.2.3";
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            when(manager.getWorkInfosForUniqueWork(name)).thenReturn(query);
            UUID staleId = UUID.randomUUID();
            if (stale) {
                WorkInfo previous = mock(WorkInfo.class);
                when(previous.getState()).thenReturn(WorkInfo.State.ENQUEUED);
                when(previous.getId()).thenReturn(staleId);
                when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(previous));
            } else when(query.get(any(Long.class), any(TimeUnit.class)))
                .thenThrow(new TimeoutException())
                .thenThrow(new java.util.concurrent.ExecutionException(new IOException("unavailable")));
            when(
                manager.beginUniqueWork(
                    org.mockito.ArgumentMatchers.eq(name),
                    org.mockito.ArgumentMatchers.eq(androidx.work.ExistingWorkPolicy.KEEP),
                    requests.capture()
                )
            ).thenReturn(continuation);
            when(continuation.enqueue()).thenReturn(operation);
            when(operation.getResult()).thenReturn(result);
            when(manager.getWorkInfoById(any(UUID.class))).thenReturn(byId);
            if (confirmationFails) {
                when(byId.get())
                    .thenThrow(new java.util.concurrent.ExecutionException(new IOException("unknown outcome")))
                    .thenThrow(new java.util.concurrent.ExecutionException(new IOException("still unavailable")))
                    .thenThrow(new java.util.concurrent.ExecutionException(new IOException("transient failure")))
                    .thenReturn(null);
            } else {
                WorkInfo active = mock(WorkInfo.class);
                when(active.getState()).thenReturn(WorkInfo.State.ENQUEUED);
                when(byId.get()).thenReturn(active).thenReturn(null);
            }
            CountDownLatch retainedChecked = new CountDownLatch(2);
            CountDownLatch discardedChecked = new CountDownLatch(4);
            List<Long> checks = new java.util.concurrent.CopyOnWriteArrayList<>();
            for (ListenableFuture<?> future : List.of(result, byId)) {
                org.mockito.Mockito.doAnswer((inv) -> {
                    if (future == byId) checks.add(System.nanoTime());
                    inv.<Runnable>getArgument(0).run();
                    if (future == byId) {
                        retainedChecked.countDown();
                        discardedChecked.countDown();
                    }
                    return null;
                })
                    .when(future)
                    .addListener(any(), any());
            }
            JSONArray first = new JSONArray().put("original");
            data.setManifest(id, first);
            enqueuePublicManifest(context, id);
            var accepted = requests.getValue();
            if (stale) assertNull(data.queuedManifest(id, null, staleId));
            if (confirmationFails) {
                assertTrue(retainedChecked.await(3, TimeUnit.SECONDS));
                assertTrue(checks.get(1) - checks.get(0) >= TimeUnit.MILLISECONDS.toNanos(100));
            }
            String digest = accepted.getWorkSpec().input.getString(DataManager.MANIFEST_DIGEST);
            assertNotNull(digest);
            assertEquals(first.toString(), data.queuedManifest(id, digest, accepted.getId()).toString());
            data.setManifest(id, new JSONArray().put("duplicate"));
            enqueuePublicManifest(context, id);
            verify(continuation, times(2)).enqueue();
            var discarded = requests.getValue();
            if (confirmationFails) assertTrue(discardedChecked.await(3, TimeUnit.SECONDS));
            verify(manager, times(confirmationFails ? 2 : 1)).getWorkInfoById(accepted.getId());
            verify(manager, times(confirmationFails ? 2 : 1)).getWorkInfoById(discarded.getId());
            assertFalse(data.hasManifestRequest(id, discarded.getId()));
            assertTrue(data.hasManifestRequest(id, accepted.getId()));
            assertEquals(1, new File(context.getNoBackupFilesDir(), "capgo_manifests/" + id + ".d").list().length);
            data.clearAllManifests();
            assertEquals(first.toString(), data.loadManifest(context, id, digest).toString());
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void legacyEnqueueDownloadQueuesNonPreviewManifest() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String id = "release.42";
        DataManager.getInstance().setManifest(id, new JSONArray("[{\"file_name\":\"index.html\"}]"));
        WorkManager manager = mock(WorkManager.class);
        androidx.work.WorkContinuation continuation = mock(androidx.work.WorkContinuation.class);
        org.mockito.ArgumentCaptor<androidx.work.OneTimeWorkRequest> request = org.mockito.ArgumentCaptor.forClass(
            androidx.work.OneTimeWorkRequest.class
        );
        try (org.mockito.MockedStatic<WorkManager> work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            when(manager.beginUniqueWork(anyString(), any(), request.capture())).thenReturn(continuation);
            WorkInfo retained = mock(WorkInfo.class);
            when(retained.getState()).thenReturn(WorkInfo.State.ENQUEUED);
            ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
            when(manager.getWorkInfosForUniqueWork("bundle_release.42_1.2.3")).thenReturn(query);
            when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
            androidx.work.Operation operation = mock(androidx.work.Operation.class);
            ListenableFuture<androidx.work.Operation.State.SUCCESS> committed = mock(ListenableFuture.class);
            when(operation.getResult()).thenReturn(committed);
            when(continuation.enqueue()).thenReturn(operation);
            Runnable enqueue = () -> enqueuePublicManifest(context, id);
            DataManager data = DataManager.getInstance();
            JSONArray original = data.getManifest(id);
            org.mockito.Mockito.doAnswer((invocation) -> {
                // The first lookup has no UUID owner yet. Both repeat calls must
                // capture the same stage without requiring the caller to restage it.
                enqueue.run();
                assertSame(original, data.getManifest(id));
                enqueue.run();
                assertSame(original, data.getManifest(id));
                data.setManifest(id, new JSONArray().put("concurrent retry"));
                enqueue.run();
                return List.of();
            })
                .when(query)
                .get(any(Long.class), any(TimeUnit.class));
            enqueue.run();
            verify(query).get(any(Long.class), any(TimeUnit.class));
            verify(continuation).enqueue();
            Data input = request.getValue().getWorkSpec().input;
            assertTrue(input.getBoolean(DownloadService.IS_MANIFEST, false));
            assertEquals(CapgoUpdater.PROCESS_ID, input.getString(CapgoUpdater.RESET_STAGING_PROCESS));
            assertFalse(input.getBoolean(DownloadService.QUEUED_PREVIEW, true));
            assertEquals(id, input.getString(DownloadService.ID));
            assertEquals("channel", input.getString(DownloadService.DEFAULT_CHANNEL));
            String digest = input.getString(DataManager.MANIFEST_DIGEST);
            assertNotNull(digest);
            assertEquals(original.toString(), data.loadManifest(context, id, digest).toString());

            // KEEP retains the first request while offline, even if a retry refreshed the URLs.
            data.setManifest(id, new JSONArray("[{\"file_name\":\"second.html\"}]"));
            enqueue.run();
            File group = new File(context.getNoBackupFilesDir(), "capgo_manifests/" + id + ".d");
            assertEquals(1, group.list().length);
            org.mockito.Mockito.doReturn(List.of(retained)).when(query).get(any(Long.class), any(TimeUnit.class));
            org.mockito.ArgumentCaptor<Runnable> listener = org.mockito.ArgumentCaptor.forClass(Runnable.class);
            verify(committed).addListener(listener.capture(), any());
            stubAdmittedCandidate(manager);
            listener.getValue().run();
            UUID retainedId = request.getValue().getId();
            when(retained.getId()).thenReturn(retainedId);
            stubKeptOwner(manager, continuation);
            for (int i = 0; i < 10; i++) {
                data.setManifest(id, new JSONArray().put("url-" + i));
                enqueue.run();
            }
            assertEquals(11, request.getAllValues().size());
            for (var retry : request.getAllValues().subList(1, 11)) {
                verify(manager).getWorkInfoById(retry.getId());
                assertFalse(data.hasManifestRequest(id, retry.getId()));
            }
            assertEquals(1, group.list().length);
            assertEquals(original.toString(), data.queuedManifest(id, digest, retainedId).toString());
            assertNull(data.queuedManifest(id, digest, UUID.randomUUID()));
            data.clearAllManifests();
            assertEquals(original.toString(), data.loadManifest(context, id, digest).toString());

            // Simulate an existing flat snapshot from before the storage upgrade.
            data.clearManifest(context, id);
            File legacy = new File(context.getNoBackupFilesDir(), "capgo_manifests/" + id + ".json");
            java.nio.file.Files.write(legacy.toPath(), original.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(original.toString(), data.loadManifest(context, id, digest).toString());
            java.nio.file.Files.write(legacy.toPath(), new byte[] { 0 });
            assertThrows(IOException.class, () -> data.loadManifest(context, id, digest));
        } finally {
            DataManager.getInstance().clearManifest(context, id);
        }
    }

    @Test
    public void failedDownloadFallbackRecordsErrorAndProtectsDeletingBundle() throws Exception {
        Context appContext = RuntimeEnvironment.getApplication();
        File docs = temporary.newFolder("docs-failed-fallback");
        CapgoUpdater updater = spy(new CapgoUpdater(new Logger("test")));
        updater.appContext = appContext;
        updater.documentsDir = docs;
        updater.prefs = appContext.getSharedPreferences("failed-fallback-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();

        String id = "failfb0001";
        updater.saveBundleInfo(id, new BundleInfo(id, "1.1.0", BundleStatus.DOWNLOADING, new Date(), ""));
        DataManager.getInstance().setManifest(id, new JSONArray("[{\"file_name\":\"index.html\"}]"));
        UUID submittedId = UUID.randomUUID();
        submitStagedManifest(appContext, id, "1.1.0", submittedId);
        doThrow(new RuntimeException("cleanup exploded")).when(updater).cleanupManifestStagingAfterDownloadFailed(id, "dest", true);

        MutableLiveData<List<WorkInfo>> liveData = new MutableLiveData<>();
        WorkManager mockWm = mock(WorkManager.class);
        when(mockWm.getWorkInfosForUniqueWorkLiveData("bundle_" + id + "_1.1.0")).thenReturn(liveData);

        Field futuresField = CapgoUpdater.class.getDeclaredField("downloadFutures");
        futuresField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, CompletableFuture<BundleInfo>> futures = (Map<String, CompletableFuture<BundleInfo>>) futuresField.get(updater);
        CompletableFuture<BundleInfo> waiter = new CompletableFuture<>();
        futures.put(id, waiter);

        Method observe = CapgoUpdater.class.getDeclaredMethod(
            "observeWorkProgress",
            Context.class,
            String.class,
            String.class,
            boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class
        );
        observe.setAccessible(true);

        try (org.mockito.MockedStatic<WorkManager> wmStatic = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            wmStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(mockWm);
            observe.invoke(updater, appContext, id, "1.1.0", false, null);
            org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

            WorkInfo failedInfo = mock(WorkInfo.class);
            when(failedInfo.getId()).thenReturn(submittedId);
            when(failedInfo.getState()).thenReturn(WorkInfo.State.FAILED);
            when(failedInfo.getProgress()).thenReturn(Data.EMPTY);
            when(failedInfo.getOutputData()).thenReturn(
                new Data.Builder()
                    .putString(DownloadService.ERROR, "boom")
                    .putString(DownloadService.VERSION, "1.1.0")
                    .putString(DownloadService.FILEDEST, "dest")
                    .putBoolean(DownloadService.IS_MANIFEST, true)
                    .build()
            );
            liveData.setValue(Collections.singletonList(failedInfo));

            BundleInfo settled = waiter.get(5, TimeUnit.SECONDS);
            assertEquals(BundleStatus.ERROR, settled.getStatus());
            assertEquals(BundleStatus.ERROR, updater.getBundleInfo(id).getStatus());
            assertTrue(updater.isInterruptedDownloadBundle(id));
            assertNull("Observer must clear manifest on FAILED", DataManager.getInstance().getManifest(id));

            // Deleting bundle racing with failing cleanup must NOT be overwritten with ERROR, and waiter must still settle
            String deletingId = "faildel002";
            updater.saveBundleInfo(deletingId, new BundleInfo(deletingId, "1.2.0", BundleStatus.DOWNLOADING, new Date(), ""));
            org.mockito.Mockito.doAnswer((inv) -> {
                updater.saveBundleInfo(deletingId, new BundleInfo(deletingId, "1.2.0", BundleStatus.DELETING, new Date(), ""));
                throw new RuntimeException("cleanup exploded during delete");
            })
                .when(updater)
                .cleanupManifestStagingAfterDownloadFailed(deletingId, "dest2", true);
            CompletableFuture<BundleInfo> deletingWaiter = new CompletableFuture<>();
            futures.put(deletingId, deletingWaiter);
            MutableLiveData<List<WorkInfo>> deletingLiveData = new MutableLiveData<>();
            when(mockWm.getWorkInfosForUniqueWorkLiveData("bundle_" + deletingId + "_1.2.0")).thenReturn(deletingLiveData);

            observe.invoke(updater, appContext, deletingId, "1.2.0", false, null);
            org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

            WorkInfo deletingFailed = mock(WorkInfo.class);
            when(deletingFailed.getState()).thenReturn(WorkInfo.State.FAILED);
            when(deletingFailed.getProgress()).thenReturn(Data.EMPTY);
            when(deletingFailed.getOutputData()).thenReturn(
                new Data.Builder()
                    .putString(DownloadService.ERROR, "boom")
                    .putString(DownloadService.VERSION, "1.2.0")
                    .putString(DownloadService.FILEDEST, "dest2")
                    .putBoolean(DownloadService.IS_MANIFEST, true)
                    .build()
            );
            deletingLiveData.setValue(Collections.singletonList(deletingFailed));

            BundleInfo deletingSettled = deletingWaiter.get(5, TimeUnit.SECONDS);
            assertEquals(BundleStatus.ERROR, deletingSettled.getStatus());
            assertEquals(BundleStatus.DELETING, updater.getBundleInfo(deletingId).getStatus());
        } finally {
            updater.shutdown(false);
        }
    }

    @Test
    public void manifestSnapshotsRequireOneSafeFilenameComponent() {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        for (String id : List.of(".", "..", "../escape", "/absolute", "sub/file", "sub\\file", "null\0byte", "é".repeat(124))) {
            data.setManifest(id, new JSONArray());
            assertThrows(IllegalArgumentException.class, () -> data.persistManifest(context, id));
            assertFalse(DataManager.hasSnapshot(context, id));
            data.clearManifest(context, id);
        }
    }

    @Test
    public void logicalManifestIdsStayLiveWithoutBecomingSnapshotPaths() throws Exception {
        Context context = mock(Context.class);
        DataManager data = DataManager.getInstance();
        for (String id : List.of("", "release/mobile", "é".repeat(124))) {
            JSONArray manifest = new JSONArray().put("index.html");
            data.setManifest(id, manifest);
            UUID request = UUID.randomUUID();
            try {
                Data.Builder inputs = new Data.Builder();
                String digest = data.prepareManifest(context, id, request, data.captureManifest(id), "1.0", manifest, inputs);
                assertTrue(inputs.build().getBoolean(DataManager.LIVE_ONLY, false));
                assertEquals(manifest.toString(), data.queuedManifest(id, digest, request).toString());
                assertNull(data.queuedManifest(id, digest, UUID.randomUUID()));
                assertFalse(DataManager.hasSnapshot(context, id));
            } finally {
                data.clearManifest(context, id);
            }
        }
        verify(context, times(0)).getNoBackupFilesDir();
    }

    @Test
    public void cancellationRetiresClaimButNotSubsequentBinding() throws Exception {
        DataManager data = DataManager.getInstance();
        String id = "claimduringcancel";
        UUID worker = UUID.randomUUID();
        JSONArray first = new JSONArray().put("first");
        try {
            data.setManifest(id, first);
            data.bindLegacyReader(id, "1", first, data.captureManifest(id), null, UUID.randomUUID());
            Runnable cancel = data.cancellationCleanup(id, "1", null);
            assertEquals("first", data.queuedManifest(id, null, worker, "1").getString(0));
            cancel.run();
            assertNull(data.getManifest(id));
            assertNull(data.queuedManifest(id, null, worker, "1"));

            data.setManifest(id, first);
            data.bindLegacyReader(id, "1", first, data.captureManifest(id), null, UUID.randomUUID());
            Runnable earlier = data.cancellationCleanup(id, "1", null);
            data.bindLegacyReader(id, "1", first, data.captureManifest(id), worker, UUID.randomUUID());
            earlier.run();
            assertEquals("first", data.queuedManifest(id, null, worker, "1").getString(0));
        } finally {
            data.clearManifest(id);
        }
    }

    @Test
    public void idleSweepReleasesFinishedReaderButPreservesClaimDuringLookup() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "claimedfallback";
        UUID owner = UUID.randomUUID();
        JSONArray fallback = new JSONArray().put("fallback");
        data.setManifest(id, fallback);
        data.bindLegacyReader(id, "1", fallback, data.captureManifest(id), null, UUID.randomUUID());
        try (var work = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)) {
            work.when(() -> DownloadWorkerManager.getAllUnfinishedDownloadTags(context))
                .thenAnswer((inv) -> {
                    assertEquals(fallback.toString(), data.queuedManifest(id, null, owner, "1").toString());
                    return Set.of();
                })
                .thenReturn(Set.of(id), Set.of());
            data.cleanupFinishedManifests(context);
            assertEquals(fallback.toString(), data.queuedManifest(id, null, owner, "1").toString());
            data.cleanupFinishedManifests(context);
            assertSame(fallback, data.getManifest(id));
            data.cleanupFinishedManifests(context);
            assertNull(data.getManifest(id));
            assertNull(data.queuedManifest(id, null, owner, "1"));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void idleSweepOnlyReleasesUnclaimedFallbackAfterQueueIsKnownEmpty() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "unclaimedfallback";
        JSONArray fallback = new JSONArray().put("fallback");
        data.setManifest(id, fallback);
        data.bindLegacyReader(id, "1", fallback, data.captureManifest(id), null, UUID.randomUUID());
        try (var work = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)) {
            work.when(() -> DownloadWorkerManager.getAllUnfinishedDownloadTags(context)).thenReturn(null, Set.of(id), Set.of());
            data.cleanupFinishedManifests(context);
            assertSame(fallback, data.getManifest(id));
            data.cleanupFinishedManifests(context);
            assertSame(fallback, data.getManifest(id));
            data.cleanupFinishedManifests(context);
            assertNull(data.getManifest(id));
            assertNull(data.queuedManifest(id, null, UUID.randomUUID(), "1"));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void cancellationSweepCapturesBeforeQueryingWorkManager() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "cancelidle";
        UUID request = UUID.randomUUID();
        WorkManager manager = mock(WorkManager.class);
        var operation = mock(androidx.work.Operation.class);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> done = mock(ListenableFuture.class);
        ListenableFuture<List<WorkInfo>> idle = mock(ListenableFuture.class);
        when(manager.cancelWorkById(any(UUID.class))).thenReturn(operation);
        when(operation.getResult()).thenReturn(done);
        org.mockito.Mockito.doAnswer((inv) -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        })
            .when(done)
            .addListener(any(), any());
        var listener = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        when(idle.get()).thenReturn(List.of());
        var digest = new AtomicReference<String>();
        when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(id))).thenAnswer((inv) -> {
            // The query has sampled idle. Change ownership before it returns its future.
            if (digest.get() == null) {
                data.setManifest(id, new JSONArray().put("current"));
                digest.set(data.persistManifest(context, id, request, data.captureManifest(id), "1"));
                data.markSubmitted(id, request);
                assertEquals(request, data.detachManifestObserver(id, "1", request));
            }
            return idle;
        });
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            data.setManifest(id, new JSONArray().put("old"));
            data.persistManifest(context, id);
            data.clearManifest(id);
            DownloadWorkerManager.cancelDetachedManifest(context, id, UUID.randomUUID(), () -> {});
            verify(idle).addListener(listener.capture(), any());
            listener.getValue().run();
            assertNotNull(data.loadManifest(context, id, digest.get()));
            DownloadWorkerManager.cancelDetachedManifest(context, id, UUID.randomUUID(), () -> {});
            verify(idle, times(2)).addListener(listener.capture(), any());
            listener.getValue().run();
            assertNull(data.loadManifest(context, id, digest.get()));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void staleIdleResultsCannotDeleteNewlyDetachedSnapshot() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "sweepguard";
        var request = UUID.randomUUID();
        data.setManifest(id, new JSONArray().put("old"));
        data.persistManifest(context, id);
        data.clearManifest(id);
        try (var work = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)) {
            Runnable stale = data.captureIdleCleanup(context, id);
            assertNotNull(stale);
            data.setManifest(id, new JSONArray().put("current"));
            String digest = data.persistManifest(context, id, request, data.captureManifest(id), "1");
            work.when(() -> DownloadWorkerManager.getAllUnfinishedDownloadTags(context)).thenAnswer((inv) -> {
                data.markSubmitted(id, request);
                assertEquals(request, data.detachManifestObserver(id, "1", request));
                return Set.of();
            });
            data.cleanupFinishedManifests(context);
            assertNotNull(data.loadManifest(context, id, digest));
            stale.run();
            assertNotNull(data.loadManifest(context, id, digest));
            data.captureIdleCleanup(context, id).run();
            assertNull(data.loadManifest(context, id, digest));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void launchCleanupPreservesPendingManifestAndRetiresFinishedWork() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager manager = DataManager.getInstance();
        String id = "cleanup.001.json";
        File temp = new File(context.getNoBackupFilesDir(), "capgo_manifests/" + id + ".json.tmp");
        manager.setManifest(id, new JSONArray());
        String digest = manager.persistManifest(context, id);
        manager.clearAllManifests();
        try (org.mockito.MockedStatic<DownloadWorkerManager> work = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)) {
            assertTrue(temp.createNewFile());
            work.when(() -> DownloadWorkerManager.getAllUnfinishedDownloadTags(context)).thenReturn(null, Set.of(id), Set.of());
            manager.cleanupFinishedManifests(context);
            assertNotNull(manager.loadManifest(context, id, digest));
            assertTrue(temp.exists());
            manager.cleanupFinishedManifests(context);
            assertNotNull(manager.loadManifest(context, id, digest));
            assertTrue(temp.exists());
            manager.cleanupFinishedManifests(context);
            work.verify(() -> DownloadWorkerManager.getAllUnfinishedDownloadTags(context), times(3));
            work.verifyNoMoreInteractions();
            assertNull(manager.loadManifest(context, id, digest));
            assertFalse(temp.exists());
        } finally {
            manager.clearManifest(context, id);
        }
    }

    @Test
    public void reversedWorkCannotSettleRetainedWaiter() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String id = "release001";
        String version = "release002";
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.appContext = context;
        updater.documentsDir = temporary.newFolder("reversed");
        updater.prefs = context.getSharedPreferences("reversed", Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();
        Field field = CapgoUpdater.class.getDeclaredField("downloadFutures");
        field.setAccessible(true);
        CompletableFuture<BundleInfo> waiter = new CompletableFuture<>();
        ((Map<String, CompletableFuture<BundleInfo>>) field.get(updater)).put(id, waiter);
        WorkManager manager = mock(WorkManager.class);
        try (org.mockito.MockedStatic<WorkManager> managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            MutableLiveData<List<WorkInfo>> tags = new MutableLiveData<>();
            MutableLiveData<List<WorkInfo>> own = new MutableLiveData<>();
            when(manager.getWorkInfosByTagLiveData(id)).thenReturn(tags);
            when(manager.getWorkInfosForUniqueWorkLiveData("bundle_release001_release002")).thenReturn(own);
            Method observe = CapgoUpdater.class.getDeclaredMethod(
                "observeWorkProgress",
                Context.class,
                String.class,
                String.class,
                boolean.class
            );
            observe.setAccessible(true);
            observe.invoke(updater, context, id, version, false);
            org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
            WorkInfo peer = mock(WorkInfo.class);
            WorkInfo retained = mock(WorkInfo.class);
            for (WorkInfo work : List.of(peer, retained)) {
                when(work.getId()).thenReturn(UUID.randomUUID());
                when(work.getTags()).thenReturn(Set.of(id, version, "capacitor_updater_download"));
                when(work.getProgress()).thenReturn(Data.EMPTY);
            }
            when(peer.getState()).thenReturn(WorkInfo.State.CANCELLED);
            when(retained.getState()).thenReturn(WorkInfo.State.ENQUEUED);
            own.setValue(List.of(retained));
            tags.setValue(List.of(peer, retained));
            assertFalse(waiter.isDone());
            // A replacement in the same unique queue must not settle the retained UUID either.
            own.setValue(List.of(peer));
            assertFalse(waiter.isDone());
            when(retained.getState()).thenReturn(WorkInfo.State.CANCELLED);
            own.setValue(List.of(retained));
            assertTrue(waiter.isCancelled());
        } finally {
            updater.shutdown(false);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void publicCancellationSubmitsCanonicalCancelBeforeLegacyLookupCanFail() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        WorkManager manager = mock(WorkManager.class);
        String id = "release_x";
        String name = DownloadWorkerManager.uniqueDownloadName(id, "1.0");
        var operation = mock(androidx.work.Operation.class);
        when(manager.cancelUniqueWork(name)).thenReturn(operation);
        when(operation.getResult()).thenReturn(mock(ListenableFuture.class));
        ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
        when(manager.getWorkInfosForUniqueWork("bundle_release_x_1.0")).thenReturn(query);
        when(query.get(any(Long.class), any(TimeUnit.class))).thenThrow(new TimeoutException());
        CountDownLatch release = new CountDownLatch(1);
        Field field = DownloadWorkerManager.class.getDeclaredField("cancelExecutor");
        field.setAccessible(true);
        var blocker = ((java.util.concurrent.ExecutorService) field.get(null)).submit(() -> release.await(5, TimeUnit.SECONDS));
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            DownloadWorkerManager.cancelBundleDownload(context, id, "1.0");
            verify(manager).cancelUniqueWork(name);
            verify(manager, times(0)).getWorkInfosForUniqueWork("bundle_release_x_1.0");
        } finally {
            release.countDown();
            assertTrue(blocker.get(5, TimeUnit.SECONDS));
            drainCancellationExecutor();
        }
        var order = org.mockito.Mockito.inOrder(manager);
        order.verify(manager).cancelUniqueWork(name);
        order.verify(manager, times(2)).getWorkInfosForUniqueWork("bundle_release_x_1.0");
        verify(query, times(2)).get(any(Long.class), any(TimeUnit.class));
        verify(manager).cancelUniqueWork(name);
        verify(manager, times(0)).cancelWorkById(any());
    }

    @Test
    public void replacementWaitsForPublicLegacyCancellationWithoutBeingCancelledByName() throws Exception {
        assertPublicLegacyReplacement("release_y", false, true);
    }

    @Test
    public void staleLegacyLookupCannotClaimReplacementAfterPublicCancellation() throws Exception {
        assertPublicLegacyReplacement("release_cancelled", true, true);
    }

    @Test
    public void failedPublicCancellationRechecksSurvivingLegacyOwner() throws Exception {
        assertPublicLegacyReplacement("release_surviving", true, false);
    }

    @SuppressWarnings("unchecked")
    private void assertPublicLegacyReplacement(String id, boolean overlap, boolean success) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        WorkManager manager = mock(WorkManager.class);
        String name = DownloadWorkerManager.uniqueDownloadName(id, "1.0");
        WorkInfo old = mock(WorkInfo.class);
        UUID uuid = UUID.randomUUID();
        when(old.getId()).thenReturn(uuid);
        when(old.getTags()).thenReturn(Set.of(id, "1.0", "capacitor_updater_download"));
        when(old.getState()).thenReturn(WorkInfo.State.ENQUEUED);
        ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
        when(manager.getWorkInfosForUniqueWork(DownloadWorkerManager.legacyDownloadName(id, "1.0"))).thenReturn(query);
        when(query.get(any(Long.class), any(TimeUnit.class)))
            .thenThrow(new InterruptedException())
            .thenReturn(List.of(old), List.of());
        var canonical = mock(androidx.work.Operation.class);
        when(manager.cancelUniqueWork(name)).thenReturn(canonical);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> canonicalResult = mock(ListenableFuture.class);
        when(canonical.getResult()).thenReturn(canonicalResult);
        DataManager data = DataManager.getInstance();
        JSONArray stage = new JSONArray().put("old");
        data.setManifest(id, stage);
        data.bindLegacyReader(id, "1.0", stage, data.captureManifest(id), uuid, null);
        var legacy = mock(androidx.work.Operation.class);
        when(manager.cancelWorkById(uuid)).thenReturn(legacy);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> result = mock(ListenableFuture.class);
        when(legacy.getResult()).thenReturn(result);
        var continuation = mock(androidx.work.WorkContinuation.class);
        when(manager.beginUniqueWork(org.mockito.ArgumentMatchers.eq(name), any(), any(androidx.work.OneTimeWorkRequest.class))).thenReturn(
            continuation
        );
        var accepted = mock(androidx.work.Operation.class);
        when(continuation.enqueue()).thenReturn(accepted);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> submitted = mock(ListenableFuture.class);
        when(accepted.getResult()).thenReturn(submitted);
        org.mockito.Mockito.doAnswer((inv) -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        })
            .when(submitted)
            .addListener(any(), any());
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            Runnable replace = () -> {
                DownloadWorkerManager.cancelBundleDownload(context, id, "1.0");
                enqueuePublicDownload(context, id, "1.0", false);
            };
            if (overlap) {
                AtomicInteger reads = new AtomicInteger();
                org.mockito.Mockito.doAnswer((inv) -> {
                    int read = reads.incrementAndGet();
                    if (read == 1) replace.run();
                    return read <= 2 || !success ? List.of(old) : List.of();
                })
                    .when(query)
                    .get(any(Long.class), any(TimeUnit.class));
                enqueuePublicDownload(context, id, "1.0", false);
            } else replace.run();
            drainCancellationExecutor();
            var callback = org.mockito.ArgumentCaptor.forClass(Runnable.class);
            verify(canonicalResult).addListener(callback.capture(), any());
            callback.getValue().run();
            assertEquals(stage.toString(), data.queuedManifest(id, null, uuid).toString());
            verify(result).addListener(callback.capture(), any());
            verify(continuation, times(0)).enqueue();
            if (!success) when(result.get()).thenThrow(new java.util.concurrent.ExecutionException(new IOException("cancel failed")));
            callback.getValue().run();
            drainCancellationExecutor();
            verify(query, times(3)).get(any(Long.class), any(TimeUnit.class));
            verify(continuation, times(success ? 1 : 0)).enqueue();
            verify(manager).cancelUniqueWork(name);
            verify(manager).cancelWorkById(uuid);
            assertSame(success ? null : stage, data.getManifest(id));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void cancellationIncludesSubmissionDuringLegacyLookup() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "release_x";
        WorkManager manager = mock(WorkManager.class);
        try (org.mockito.MockedStatic<WorkManager> managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
            when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(query);
            when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(id))).thenReturn(query);
            androidx.work.Operation operation = mock(androidx.work.Operation.class);
            ListenableFuture<androidx.work.Operation.State.SUCCESS> done = mock(ListenableFuture.class);
            when(operation.getResult()).thenReturn(done);
            org.mockito.Mockito.doAnswer((inv) -> {
                inv.<Runnable>getArgument(0).run();
                return null;
            })
                .when(done)
                .addListener(any(), any());
            androidx.work.WorkContinuation continuation = mock(androidx.work.WorkContinuation.class);
            when(continuation.enqueue()).thenReturn(operation);
            when(manager.beginUniqueWork(anyString(), any(), any(androidx.work.OneTimeWorkRequest.class))).thenReturn(continuation);
            String name = DownloadWorkerManager.uniqueDownloadName(id, "1.0");
            when(manager.cancelUniqueWork(name)).thenReturn(operation);
            AtomicInteger calls = new AtomicInteger();
            when(query.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> {
                if (calls.getAndIncrement() == 0) {
                    data.setManifest(id, new JSONArray().put("submitted"));
                    enqueuePublicManifest(context, id, "1.0");
                }
                return List.of();
            });
            assertTrue(DownloadWorkerManager.cancelBundleDownloadAndAwait(context, id, "1.0"));
            verify(continuation).enqueue();
            verify(manager).cancelUniqueWork(name);
            assertNull(data.getManifest(id));
            assertFalse(DataManager.hasSnapshot(context, id));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void newStageSurvivesOlderCancellation() throws Exception {
        assertStageSurvivesCancellation(false);
    }

    @Test
    public void newStageSurvivesColdCancellation() throws Exception {
        assertStageSurvivesCancellation(true);
    }

    private void assertStageSurvivesCancellation(boolean cold) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "sharedStage";
        UUID first = UUID.randomUUID();
        try {
            data.setManifest(id, new JSONArray().put("first"));
            data.persistManifest(context, id, first, data.captureManifest(id), "1.0");
            data.markSubmitted(id, first);
            if (cold) data.clearAllManifests();
            JSONArray next = new JSONArray().put("next");
            data.setManifest(id, next);
            data.cancellationCleanup(id, "1.0", null).run();
            assertSame(next, data.getManifest(id));
            assertArrayEquals(next.toString().getBytes(StandardCharsets.UTF_8), data.captureManifest(id));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void zipAndManifestShareReservation() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "mixedQueue";
        WorkManager manager = mock(WorkManager.class);
        stubAdmittedCandidate(manager);
        try (var managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
            when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(query);
            when(query.get(any(Long.class), any(TimeUnit.class))).thenAnswer((inv) -> {
                enqueueZip(context, id, "1.0");
                return List.of();
            });
            var continuation = mock(androidx.work.WorkContinuation.class);
            when(manager.beginUniqueWork(anyString(), any(), any(androidx.work.OneTimeWorkRequest.class))).thenReturn(continuation);
            androidx.work.Operation operation = mock(androidx.work.Operation.class);
            ListenableFuture<androidx.work.Operation.State.SUCCESS> done = mock(ListenableFuture.class);
            when(operation.getResult()).thenReturn(done);
            when(continuation.enqueue()).thenReturn(operation);
            org.mockito.Mockito.doAnswer((inv) -> {
                inv.<Runnable>getArgument(0).run();
                return null;
            })
                .when(done)
                .addListener(any(), any());
            data.setManifest(id, new JSONArray().put("manifest"));
            enqueuePublicManifest(context, id, "1.0");
            verify(continuation).enqueue();
            ListenableFuture<androidx.work.Operation.State.SUCCESS> pending = mock(ListenableFuture.class);
            when(operation.getResult()).thenReturn(pending);
            enqueueZip(context, id, "1.0");
            data.setManifest(id, new JSONArray().put("retry"));
            enqueuePublicManifest(context, id, "1.0");
            verify(continuation, times(2)).enqueue();
            var callback = org.mockito.ArgumentCaptor.forClass(Runnable.class);
            verify(pending).addListener(callback.capture(), any());
            callback.getValue().run();
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void lateCancellationReleasesSubmittedManifest() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "lateCancel";
        var uuid = java.util.UUID.randomUUID();
        WorkManager manager = mock(WorkManager.class);
        try (var managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            data.setManifest(id, new JSONArray().put("late"));
            String digest = data.persistManifest(context, id, uuid, data.captureManifest(id), "1.0");
            data.markSubmitted(id, uuid);
            androidx.work.Operation operation = mock(androidx.work.Operation.class);
            ListenableFuture<androidx.work.Operation.State.SUCCESS> done = mock(ListenableFuture.class);
            when(manager.cancelUniqueWork("bundle_lateCancel_1.0")).thenReturn(operation);
            when(operation.getResult()).thenReturn(done);
            when(done.get(any(Long.class), any(TimeUnit.class))).thenThrow(new java.util.concurrent.TimeoutException());
            assertFalse(DownloadWorkerManager.cancelBundleDownloadAndAwait(context, id, "1.0"));
            assertNotNull(data.queuedManifest(id, digest, uuid));
            assertTrue(DataManager.hasSnapshot(context, id));
            var callback = org.mockito.ArgumentCaptor.forClass(Runnable.class);
            verify(done).addListener(callback.capture(), any());
            callback.getValue().run();
            assertNull(data.queuedManifest(id, digest, uuid));
            assertNull(data.getManifest(id));
            assertFalse(DataManager.hasSnapshot(context, id));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void failedCancelAllKeepsSubmittedManifest() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "cancelFailed";
        UUID request = UUID.randomUUID();
        WorkManager manager = mock(WorkManager.class);
        try (var managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            data.setManifest(id, new JSONArray().put("active"));
            String digest = data.persistManifest(context, id, request, data.captureManifest(id), "1.0");
            data.markSubmitted(id, request);
            androidx.work.Operation operation = mock(androidx.work.Operation.class);
            ListenableFuture<androidx.work.Operation.State.SUCCESS> done = mock(ListenableFuture.class);
            when(manager.cancelAllWorkByTag("capacitor_updater_download")).thenReturn(operation);
            when(operation.getResult()).thenReturn(done);
            when(done.get()).thenThrow(new java.util.concurrent.ExecutionException(new IOException("cancel failed")));
            DownloadWorkerManager.cancelAllDownloads(context);
            var callback = org.mockito.ArgumentCaptor.forClass(Runnable.class);
            verify(done).addListener(callback.capture(), any());
            callback.getValue().run();
            assertNotNull(data.queuedManifest(id, digest, request));
            assertNotNull(data.loadManifest(context, id, digest));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void cancelAllPreservesUnsubmittedManifest() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "cancelAll";
        var first = java.util.UUID.randomUUID();
        var next = java.util.UUID.randomUUID();
        WorkManager manager = mock(WorkManager.class);
        try (var managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            data.setManifest(id, new JSONArray().put("first"));
            String old = data.persistManifest(context, id, first, data.captureManifest(id), "1.0");
            data.markSubmitted(id, first);
            data.setManifest(id, new JSONArray().put("next"));
            String digest = data.persistManifest(context, id, next, data.captureManifest(id), "2.0");
            androidx.work.Operation operation = mock(androidx.work.Operation.class);
            ListenableFuture<androidx.work.Operation.State.SUCCESS> done = mock(ListenableFuture.class);
            when(manager.cancelAllWorkByTag("capacitor_updater_download")).thenReturn(operation);
            when(operation.getResult()).thenReturn(done);
            DownloadWorkerManager.cancelAllDownloads(context);
            data.markSubmitted(id, next);
            assertNotNull(data.queuedManifest(id, digest, next));
            assertNotNull(data.queuedManifest(id, old, first));
            var callback = org.mockito.ArgumentCaptor.forClass(Runnable.class);
            verify(done).addListener(callback.capture(), any());
            callback.getValue().run();
            assertNull(data.queuedManifest(id, old, first));
            assertNotNull(data.queuedManifest(id, digest, next));
            assertNull(data.loadManifest(context, id, old));
            assertNotNull(data.loadManifest(context, id, digest));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void cancellationBeforeSubmissionCannotRetireUnsubmittedPayload() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "unsubmitted";
        WorkManager manager = mock(WorkManager.class);
        try (org.mockito.MockedStatic<WorkManager> managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
            when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(query);
            when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(id))).thenReturn(query);
            when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
            androidx.work.Operation operation = mock(androidx.work.Operation.class);
            ListenableFuture<androidx.work.Operation.State.SUCCESS> done = mock(ListenableFuture.class);
            when(operation.getResult()).thenReturn(done);
            org.mockito.Mockito.doAnswer((inv) -> {
                inv.<Runnable>getArgument(0).run();
                return null;
            })
                .when(done)
                .addListener(any(), any());
            when(manager.cancelUniqueWork("bundle_unsubmitted_1.0")).thenReturn(operation);
            androidx.work.WorkContinuation continuation = mock(androidx.work.WorkContinuation.class);
            when(continuation.enqueue()).thenReturn(operation);
            org.mockito.ArgumentCaptor<androidx.work.OneTimeWorkRequest> requests = org.mockito.ArgumentCaptor.forClass(
                androidx.work.OneTimeWorkRequest.class
            );
            when(manager.beginUniqueWork(anyString(), any(), requests.capture())).thenAnswer((inv) -> {
                assertTrue(DataManager.hasSnapshot(context, id));
                assertTrue(DownloadWorkerManager.cancelBundleDownloadAndAwait(context, id, "1.0"));
                return continuation;
            });
            data.setManifest(id, new JSONArray().put("pending"));
            enqueuePublicManifest(context, id, "1.0");
            verify(continuation).enqueue();
            var request = requests.getValue();
            String digest = request.getWorkSpec().input.getString(DataManager.MANIFEST_DIGEST);
            assertNotNull(data.queuedManifest(id, digest, request.getId()));
            data.clearAllManifests();
            assertNotNull(data.loadManifest(context, id, digest));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void cancellingOneVersionKeepsOtherManifestForSameId() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "release";
        WorkManager manager = mock(WorkManager.class);
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.appContext = context;
        updater.documentsDir = temporary.newFolder("shared-id");
        updater.prefs = context.getSharedPreferences("shared-id", Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();
        Method observe = CapgoUpdater.class.getDeclaredMethod(
            "observeWorkProgress",
            Context.class,
            String.class,
            String.class,
            boolean.class
        );
        observe.setAccessible(true);
        try (org.mockito.MockedStatic<WorkManager> managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
            when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(query);
            when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
            androidx.work.Operation operation = mock(androidx.work.Operation.class);
            ListenableFuture<androidx.work.Operation.State.SUCCESS> done = mock(ListenableFuture.class);
            when(operation.getResult()).thenReturn(done);
            org.mockito.Mockito.doAnswer((inv) -> {
                inv.<Runnable>getArgument(0).run();
                return null;
            })
                .when(done)
                .addListener(any(), any());
            androidx.work.WorkContinuation continuation = mock(androidx.work.WorkContinuation.class);
            when(continuation.enqueue()).thenReturn(operation);
            org.mockito.ArgumentCaptor<androidx.work.OneTimeWorkRequest> requests = org.mockito.ArgumentCaptor.forClass(
                androidx.work.OneTimeWorkRequest.class
            );
            when(manager.beginUniqueWork(anyString(), any(), requests.capture())).thenReturn(continuation);
            when(manager.cancelUniqueWork("bundle_release_1.0")).thenReturn(operation);
            for (boolean await : List.of(false, true)) {
                for (boolean shared : List.of(false, true)) {
                    data.setManifest(id, new JSONArray().put("first"));
                    enqueuePublicManifest(context, id, "1.0");
                    var first = requests.getValue();
                    String digest = first.getWorkSpec().input.getString(DataManager.MANIFEST_DIGEST);
                    JSONArray second = new JSONArray().put(shared ? "first" : "second");
                    data.setManifest(id, second);
                    enqueuePublicManifest(context, id, "2.0");
                    var survivor = requests.getValue();
                    String retained = survivor.getWorkSpec().input.getString(DataManager.MANIFEST_DIGEST);
                    MutableLiveData<List<WorkInfo>> live = new MutableLiveData<>();
                    when(manager.getWorkInfosForUniqueWorkLiveData("bundle_" + id + "_1.0")).thenReturn(live);
                    observe.invoke(updater, context, id, "1.0", false);
                    org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                    if (await) assertTrue(DownloadWorkerManager.cancelBundleDownloadAndAwait(context, id, "1.0"));
                    else DownloadWorkerManager.cancelBundleDownload(context, id, "1.0");
                    WorkInfo cancelled = mock(WorkInfo.class);
                    when(cancelled.getId()).thenReturn(first.getId());
                    when(cancelled.getState()).thenReturn(WorkInfo.State.CANCELLED);
                    when(cancelled.getProgress()).thenReturn(Data.EMPTY);
                    when(cancelled.getTags()).thenReturn(first.getTags());
                    live.setValue(List.of(cancelled));
                    assertFalse(updater.hasPendingDownloadFinalizationForBundleId(id));
                    assertNull(data.queuedManifest(id, digest, first.getId()));
                    assertEquals(second.toString(), data.queuedManifest(id, retained, survivor.getId()).toString());
                    data.clearAllManifests();
                    assertEquals(second.toString(), data.loadManifest(context, id, retained).toString());
                    if (!shared) assertNull(data.loadManifest(context, id, digest));
                    data.clearManifest(context, id);
                }
            }

            // After process death the disk group must survive until all same-ID work is finished.
            data.setManifest(id, new JSONArray().put("cold"));
            String saved = data.persistManifest(context, id);
            data.clearAllManifests();
            WorkInfo pending = mock(WorkInfo.class);
            when(pending.getState()).thenReturn(WorkInfo.State.ENQUEUED);
            ListenableFuture<List<WorkInfo>> remaining = mock(ListenableFuture.class);
            when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(id))).thenReturn(remaining);
            when(remaining.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(pending));
            assertTrue(DownloadWorkerManager.cancelBundleDownloadAndAwait(context, id, "1.0"));
            assertNotNull(data.loadManifest(context, id, saved));
            when(pending.getState()).thenReturn(WorkInfo.State.SUCCEEDED);
            assertTrue(DownloadWorkerManager.cancelBundleDownloadAndAwait(context, id, "1.0"));
            assertNull(data.loadManifest(context, id, saved));
        } finally {
            data.clearManifest(context, id);
            updater.shutdown(false);
        }
    }

    @Test
    public void deletingOneBundlePreservesUnrelatedDurableManifest() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String selected = "delete0001";
        String version = "foreign001";
        String unrelated = "foreign002";
        try (org.mockito.MockedStatic<WorkManager> managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            WorkManager manager = mock(WorkManager.class);
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            androidx.work.Operation cancellation = mock(androidx.work.Operation.class);
            when(cancellation.getResult()).thenReturn(mock(ListenableFuture.class));
            when(manager.cancelUniqueWork("bundle_" + selected + "_" + version)).thenReturn(cancellation);
            ListenableFuture<List<WorkInfo>> remaining = mock(ListenableFuture.class);
            when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(selected))).thenReturn(remaining);
            when(remaining.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
            data.setManifest(selected, new JSONArray());
            String selectedDigest = data.persistManifest(context, selected);
            data.setManifest(unrelated, new JSONArray());
            String peerDigest = data.persistManifest(context, unrelated);
            data.clearAllManifests();
            assertTrue(DownloadWorkerManager.cancelBundleDownloadAndAwait(context, selected, version));
            verify(manager).cancelUniqueWork("bundle_" + selected + "_" + version);
            verify(manager, times(0)).cancelAllWorkByTag(anyString());
            assertNull(data.loadManifest(context, selected, selectedDigest));
            assertNotNull(data.loadManifest(context, unrelated, peerDigest));
        } finally {
            data.clearManifest(context, selected);
            data.clearManifest(context, unrelated);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void versionLookupAndCancellationAcceptCallerSuppliedIds() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String version = "1.2.3";
        try (org.mockito.MockedStatic<WorkManager> managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            for (String id : List.of(
                "release-42",
                "release_candidate",
                version,
                "capacitor_updater_download",
                DownloadService.class.getName()
            )) {
                WorkManager manager = mock(WorkManager.class);
                managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
                WorkInfo work = mock(WorkInfo.class);
                UUID uuid = UUID.randomUUID();
                when(work.getId()).thenReturn(uuid);
                when(work.getState()).thenReturn(WorkInfo.State.ENQUEUED);
                when(work.getTags()).thenReturn(
                    new java.util.HashSet<>(List.of("capacitor_updater_download", DownloadService.class.getName(), version, id))
                );
                ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
                when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(work));
                when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(version))).thenReturn(query);
                ListenableFuture<List<WorkInfo>> unrelated = mock(ListenableFuture.class);
                when(unrelated.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
                when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(unrelated);
                when(manager.getWorkInfosForUniqueWork("bundle_" + id + "_" + version)).thenReturn(query);
                androidx.work.Operation cancellation = mock(androidx.work.Operation.class);
                when(cancellation.getResult()).thenReturn(mock(ListenableFuture.class));
                when(manager.cancelWorkById(uuid)).thenReturn(cancellation);

                assertEquals(
                    id,
                    DownloadWorkerManager.ActiveDownloadState.ACTIVE,
                    DownloadWorkerManager.getVersionDownloadState(context, version)
                );
                assertTrue(DownloadWorkerManager.cancelVersionDownloadAndAwait(context, version));
                verify(manager).cancelWorkById(uuid);
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void underscorePairsEnqueueAndCancelIndependently() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        WorkManager manager = mock(WorkManager.class);
        Map<String, WorkInfo> active = new java.util.HashMap<>();
        androidx.work.Operation cancellation = mock(androidx.work.Operation.class);
        when(cancellation.getResult()).thenReturn(mock(ListenableFuture.class));
        try (org.mockito.MockedStatic<WorkManager> managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            when(manager.beginUniqueWork(anyString(), any(), any(androidx.work.OneTimeWorkRequest.class))).thenAnswer((inv) -> {
                androidx.work.OneTimeWorkRequest request = inv.getArgument(2);
                WorkInfo info = mock(WorkInfo.class);
                when(info.getId()).thenReturn(request.getId());
                when(info.getTags()).thenReturn(request.getTags());
                when(info.getState()).thenReturn(WorkInfo.State.ENQUEUED);
                active.putIfAbsent(inv.getArgument(0), info);
                var continuation = mock(androidx.work.WorkContinuation.class);
                var operation = mock(androidx.work.Operation.class);
                ListenableFuture<androidx.work.Operation.State.SUCCESS> done = mock(ListenableFuture.class);
                when(operation.getResult()).thenReturn(done);
                when(continuation.enqueue()).thenReturn(operation);
                org.mockito.Mockito.doAnswer((call) -> {
                    call.<Runnable>getArgument(0).run();
                    return null;
                })
                    .when(done)
                    .addListener(any(), any());
                return continuation;
            });
            when(manager.getWorkInfosForUniqueWork(anyString())).thenAnswer((inv) -> {
                WorkInfo item = active.get(inv.getArgument(0));
                ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
                when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(item == null ? List.of() : List.of(item));
                return query;
            });
            when(manager.cancelUniqueWork(anyString())).thenAnswer((inv) -> {
                active.remove(inv.getArgument(0));
                return cancellation;
            });
            enqueueZip(context, "release_ios", "stable");
            UUID first = active.values().iterator().next().getId();
            assertFalse(DownloadWorkerManager.hasUnfinishedRequest(context, "release", "ios_stable"));
            enqueueZip(context, "release", "ios_stable");
            assertEquals(2, active.size());
            assertTrue(DownloadWorkerManager.cancelBundleDownloadAndAwait(context, "release", "ios_stable"));
            assertEquals(1, active.size());
            assertEquals(first, active.values().iterator().next().getId());

            // A pre-upgrade request under the shared name belongs only to the first pair.
            WorkInfo legacy = active.values().iterator().next();
            active.clear();
            active.put("bundle_release_ios_stable", legacy);
            enqueueZip(context, "release_ios", "stable");
            assertEquals(1, active.size());
            assertEquals(first, active.values().iterator().next().getId());
            assertFalse(DownloadWorkerManager.hasUnfinishedRequest(context, "release", "ios_stable"));
            enqueueZip(context, "release", "ios_stable");
            assertEquals(2, active.size());
            assertTrue(DownloadWorkerManager.cancelBundleDownloadAndAwait(context, "release", "ios_stable"));
            verify(manager, times(0)).cancelWorkById(first);
            assertTrue(DownloadWorkerManager.hasUnfinishedRequest(context, "release_ios", "stable"));
            when(manager.cancelWorkById(first)).thenReturn(cancellation);
            assertTrue(DownloadWorkerManager.cancelBundleDownloadAndAwait(context, "release_ios", "stable"));
            verify(manager).cancelWorkById(first);
        }
    }

    private void enqueueZip(Context context, String id, String version) {
        DownloadWorkerManager.enqueueDownload(
            context,
            "https://example.com/zip",
            id,
            temporary.getRoot().getPath(),
            "dest",
            version,
            "",
            "",
            "",
            false,
            false,
            "app",
            "8",
            true,
            "store",
            "",
            "device",
            "build",
            "code",
            "os",
            "custom",
            "channel"
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    public void reversedUnderscoreTagsCannotCancelAnotherVersion() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String id = "release";
        String version = "release_release";
        WorkManager manager = mock(WorkManager.class);
        WorkInfo work = mock(WorkInfo.class);
        UUID uuid = UUID.randomUUID();
        when(work.getId()).thenReturn(uuid);
        when(work.getState()).thenReturn(WorkInfo.State.ENQUEUED);
        when(work.getTags()).thenReturn(Set.of("capacitor_updater_download", DownloadService.class.getName(), version, id));
        ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
        when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(work));
        ListenableFuture<List<WorkInfo>> empty = mock(ListenableFuture.class);
        when(empty.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
        when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.anyUnfinishedTagQuery())).thenReturn(query);
        when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(empty);
        String name = DownloadWorkerManager.uniqueDownloadName(id, version);
        when(manager.getWorkInfosForUniqueWork(name)).thenReturn(query);
        try (org.mockito.MockedStatic<WorkManager> managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            assertEquals(DownloadWorkerManager.ActiveDownloadState.INACTIVE, DownloadWorkerManager.getVersionDownloadState(context, id));
            assertTrue(DownloadWorkerManager.cancelVersionDownloadAndAwait(context, id));
            verify(manager, times(0)).cancelWorkById(any());
            assertEquals(DownloadWorkerManager.ActiveDownloadState.ACTIVE, DownloadWorkerManager.getVersionDownloadState(context, version));

            // Legacy names encode both orderings identically. Defer rather than cancelling either.
            when(manager.getWorkInfosForUniqueWork(name)).thenReturn(empty);
            when(manager.getWorkInfosForUniqueWork("bundle_release_release_release")).thenReturn(query);
            when(manager.beginUniqueWork(anyString(), any(), any(androidx.work.OneTimeWorkRequest.class))).thenReturn(
                mock(androidx.work.WorkContinuation.class)
            );
            assertThrows(IllegalStateException.class, () -> enqueueZip(context, id, version));
            verify(manager, times(0)).beginUniqueWork(anyString(), any(), any(androidx.work.OneTimeWorkRequest.class));
            assertEquals(DownloadWorkerManager.ActiveDownloadState.UNKNOWN, DownloadWorkerManager.getVersionDownloadState(context, id));
            assertFalse(DownloadWorkerManager.cancelVersionDownloadAndAwait(context, id));
            DataManager data = DataManager.getInstance();
            data.setManifest(id, new JSONArray());
            data.persistManifest(context, id);
            try {
                assertTrue(DownloadWorkerManager.hasUnfinishedRequest(context, id, version));
                assertFalse(DownloadWorkerManager.cancelBundleDownloadAndAwait(context, id, version));
                assertTrue(DataManager.hasSnapshot(context, id));
                verify(manager, times(0)).cancelUniqueWork(anyString());
            } finally {
                data.clearManifest(context, id);
            }
            verify(manager, times(0)).cancelWorkById(any());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void lateOrphanCancellationRetiresOnlyOnSuccess() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String version = "2.0.0";
        String orphan = "orphan0001";
        try (org.mockito.MockedStatic<WorkManager> managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            WorkManager manager = mock(WorkManager.class);
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            WorkInfo work = mock(WorkInfo.class);
            UUID uuid = UUID.randomUUID();
            when(work.getId()).thenReturn(uuid);
            when(work.getState()).thenReturn(WorkInfo.State.RUNNING);
            when(work.getTags()).thenReturn(Set.of("capacitor_updater_download", version, orphan, DownloadService.class.getName()));
            ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
            when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(version))).thenReturn(query);
            ListenableFuture<List<WorkInfo>> unique = mock(ListenableFuture.class);
            when(manager.getWorkInfosForUniqueWork("bundle_" + orphan + "_" + version)).thenReturn(unique);
            when(unique.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(work));
            when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(work));
            androidx.work.Operation cancellation = mock(androidx.work.Operation.class);
            when(manager.cancelWorkById(uuid)).thenReturn(cancellation);
            for (boolean success : new boolean[] { false, true }) {
                ListenableFuture<androidx.work.Operation.State.SUCCESS> done = mock(ListenableFuture.class);
                when(cancellation.getResult()).thenReturn(done);
                when(done.get(any(Long.class), any(TimeUnit.class))).thenThrow(new TimeoutException());
                if (!success) when(done.get()).thenThrow(new java.util.concurrent.ExecutionException(new IOException("failed")));
                List<String> retired = new java.util.ArrayList<>();
                assertFalse(DownloadWorkerManager.cancelOrphanedDownloads(context, version, (ignored) -> false, retired::add));
                assertTrue(retired.isEmpty());
                var callback = org.mockito.ArgumentCaptor.forClass(Runnable.class);
                verify(done).addListener(callback.capture(), any());
                callback.getValue().run();
                assertEquals(success ? List.of(orphan) : List.of(), retired);
            }
        }
    }

    @Test
    public void deferredManifestFailureRequiresDurableWriteAndOriginalGeneration() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater owner = spy(new CapgoUpdater(new Logger("test")));
        owner.appContext = context;
        owner.documentsDir = context.getFilesDir();
        SharedPreferences prefs = context.getSharedPreferences("waitCommit", Context.MODE_PRIVATE);
        String id = "waitfail01",
            version = "1.0.0",
            dest = "capgo_manifest_" + id;
        try {
            owner.prefs = prefs;
            assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(), "")));
            SharedPreferences.Editor failed = mock(SharedPreferences.Editor.class, org.mockito.Mockito.RETURNS_SELF);
            owner.prefs = mock(SharedPreferences.class, org.mockito.AdditionalAnswers.delegatesTo(prefs));
            org.mockito.Mockito.doAnswer((call) -> {
                prefs
                    .edit()
                    .putString(id + "_info", new BundleInfo(id, version, BundleStatus.ERROR, new Date(), "").toString())
                    .apply();
                return false;
            })
                .when(failed)
                .commit();
            org.mockito.Mockito.doReturn(failed).when(owner.prefs).edit();
            assertLateWaitDoesNotRepeatRecoveryFailure(owner, id, version, dest);
            verify(failed, times(2)).commit();
            owner.prefs = prefs;
            assertEquals(BundleStatus.ERROR, owner.getBundleInfo(id).getStatus());
            assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(), "")));
            prefs.edit().putLong(CapgoUpdater.RESET_GENERATION, 1L).commit();
            assertLateWaitDoesNotRepeatRecoveryFailure(owner, id, version, dest);
            assertEquals(BundleStatus.ERROR, owner.getBundleInfo(id).getStatus());
        } finally {
            owner.prefs = prefs;
            owner.shutdown(false);
            prefs.edit().clear().commit();
        }
    }

    @Test
    public void detachedSubmissionProtectsSnapshotAndSharedStageUntilSettlement() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "detachtest";
        UUID request = UUID.randomUUID();
        JSONArray stage = new JSONArray().put("index.html");
        data.setManifest(id, stage);
        try {
            data.persistManifest(context, id, request, data.captureManifest(id), "1");
            data.beginSubmission(id, request);
            data.discardUnownedStage(id, stage);
            assertSame(stage, data.getManifest(id));
            assertEquals(request, data.detachManifestObserver(id, "1", request));
            assertNull(data.captureIdleCleanup(context, id));
            data.endSubmission(request);
            assertNotNull(data.captureIdleCleanup(context, id));
        } finally {
            data.endSubmission(request);
            data.clearManifest(context, id);
        }
    }

    @Test
    public void failedRecoveryCommitRetainsInputsAndRetriesOnlySettlement() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater owner = new CapgoUpdater(new Logger("test"));
        owner.appContext = context;
        owner.documentsDir = context.getFilesDir();
        owner.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        SharedPreferences prefs = context.getSharedPreferences("commitFailure", Context.MODE_PRIVATE);
        owner.prefs = prefs;
        String id = "recover002";
        String dest = "capgo_manifest_recover002";
        String version = "2.0.0";
        assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(), "")));
        stageTestManifest(owner, id, dest);
        DataManager data = DataManager.getInstance();
        data.setManifest(id, new JSONArray());
        String digest = data.persistManifest(context, id);
        data.clearAllManifests();
        try {
            SharedPreferences.Editor failed = mock(SharedPreferences.Editor.class, org.mockito.Mockito.RETURNS_SELF);
            owner.prefs = mock(SharedPreferences.class, org.mockito.AdditionalAnswers.delegatesTo(prefs));
            owner.recoveryRequestId = UUID.randomUUID();
            // The first editor checks the retry charge. Reject the three ERROR writes only.
            org.mockito.Mockito.doReturn(prefs.edit(), failed, failed, failed, prefs.edit()).when(owner.prefs).edit();
            String summary = new JSONObject().put("files_failed", "2").toString();
            owner.recoveryFailureDetail = summary;
            assertFalse(owner.failRecoveredManifest(id, dest, version, false, false));
            owner.recoveryFailureDetail = null;
            assertTrue(owner.hasPendingFailureSettlement(id, dest));
            assertFalse(owner.hasPendingFailureSettlement(id, dest + "new"));
            prefs
                .edit()
                .putString(id + "_info", new BundleInfo(id, version, BundleStatus.ERROR, new Date(), "").toString())
                .apply();
            verify(failed, times(3)).commit();
            assertEquals(dest, prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null));
            assertNotNull(data.loadManifest(context, id, digest));
            org.mockito.Mockito.doReturn(failed, prefs.edit(), prefs.edit()).when(owner.prefs).edit();
            try (var work = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)) {
                work.when(() -> DownloadWorkerManager.isBundleWorkUnfinished(context, id, owner.recoveryRequestId)).thenReturn(false);
                assertTrue(owner.failRecoveredManifest(id, dest, version, false, false));
            }
            assertEquals(summary, owner.recoveryFailureDetail);
            assertFalse(prefs.contains(id + "_failure_settlement_detail"));
            assertFalse(owner.hasPendingFailureSettlement(id, dest));
            assertEquals(BundleStatus.ERROR, owner.getBundleInfo(id).getStatus());
            assertFalse(prefs.contains(id + CapgoUpdater.MANIFEST_DEST_SUFFIX));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void recoveryCancelsOnlySnapshotWorkAndDefersForLiveOwners() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String version = "2.0.0";
        String orphan = "orphan0001";
        String peer = "manual0001";
        DataManager data = DataManager.getInstance();
        try (org.mockito.MockedStatic<WorkManager> managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            WorkManager manager = mock(WorkManager.class);
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            WorkInfo work = mock(WorkInfo.class);
            UUID uuid = UUID.randomUUID();
            when(work.getId()).thenReturn(uuid);
            when(work.getState()).thenReturn(WorkInfo.State.RUNNING);
            when(work.getTags()).thenReturn(Set.of("capacitor_updater_download", version, orphan, DownloadService.class.getName()));
            ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
            when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(version))).thenReturn(query);
            ListenableFuture<List<WorkInfo>> unique = mock(ListenableFuture.class);
            when(manager.getWorkInfosForUniqueWork("bundle_" + orphan + "_" + version)).thenReturn(unique);
            when(unique.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(work));
            when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(work));
            androidx.work.Operation cancellation = mock(androidx.work.Operation.class);
            when(cancellation.getResult()).thenReturn(mock(ListenableFuture.class));
            when(manager.cancelWorkById(uuid)).thenAnswer((inv) -> {
                assertFalse(CapgoUpdater.deleteLock.isHeldByCurrentThread());
                CapgoUpdater registry = new CapgoUpdater(new Logger("test"));
                registry.appContext = context;
                registry.documentsDir = context.getFilesDir();
                registry.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
                registry.prefs = context.getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
                String dest = "capgo_manifest_" + orphan;
                assertTrue(
                    registry.saveBundleInfo(orphan, new BundleInfo(orphan, version, BundleStatus.DOWNLOADING, new java.util.Date(), ""))
                );
                stageTestManifest(registry, orphan, dest);
                assertThrows(IOException.class, () ->
                    registry.recoverManifestDownload(
                        orphan,
                        dest,
                        version,
                        "",
                        null,
                        () -> {
                            throw new AssertionError("Recovery started during cancellation");
                        },
                        () -> false
                    )
                );
                return cancellation;
            });
            data.setManifest(orphan, new JSONArray());
            submitStagedManifest(context, orphan, version, uuid);
            List<String> retired = new java.util.ArrayList<>();
            assertFalse(DownloadWorkerManager.cancelOrphanedDownloads(context, version, (id) -> true, retired::add));
            verify(manager, times(0)).cancelWorkById(any());
            assertNotNull(data.getManifest(orphan));
            assertTrue(retired.isEmpty());
            // The version can itself look like an ID. A reversed pair of tags must never authorize cleanup.
            when(manager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(peer))).thenReturn(query);
            when(work.getTags()).thenReturn(Set.of("capacitor_updater_download", peer, orphan));
            ListenableFuture<List<WorkInfo>> reversed = mock(ListenableFuture.class);
            when(manager.getWorkInfosForUniqueWork("bundle_" + orphan + "_" + peer)).thenReturn(reversed);
            when(reversed.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
            when(manager.getWorkInfosForUniqueWork("bundle_" + peer + "_" + peer)).thenReturn(reversed);
            assertTrue(DownloadWorkerManager.cancelOrphanedDownloads(context, peer, (id) -> false, retired::add));
            verify(manager).getWorkInfosForUniqueWork("bundle_" + orphan + "_" + peer);
            assertEquals(DownloadWorkerManager.ActiveDownloadState.INACTIVE, DownloadWorkerManager.getVersionDownloadState(context, peer));
            verify(manager, times(0)).cancelWorkById(any());
            assertNotNull(data.getManifest(orphan));
            when(work.getTags()).thenReturn(Set.of("capacitor_updater_download", version, orphan));
            WorkInfo live = mock(WorkInfo.class);
            when(live.getState()).thenReturn(WorkInfo.State.RUNNING);
            when(live.getTags()).thenReturn(Set.of("capacitor_updater_download", version, peer));
            when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(work, live));
            when(live.getId()).thenReturn(UUID.randomUUID());
            when(manager.getWorkInfosForUniqueWork("bundle_" + peer + "_" + version)).thenReturn(query);
            data.setManifest(peer, new JSONArray());
            assertFalse(DownloadWorkerManager.cancelOrphanedDownloads(context, version, peer::equals, retired::add));
            assertEquals(List.of(orphan), retired);
            CapgoUpdater.deleteLock.lock();
            try {
                assertFalse(DownloadWorkerManager.isCancelling(orphan));
            } finally {
                CapgoUpdater.deleteLock.unlock();
            }
            verify(manager).cancelWorkById(uuid);
            verify(manager, times(0)).cancelAllWorkByTag(anyString());
            assertNull(data.getManifest(orphan));
            assertNotNull(data.getManifest(peer));
        } finally {
            data.clearManifest(context, peer);
            data.clearManifest(context, orphan);
        }
    }

    @Test
    public void restartedManifestChecksCurrentNativeFloorBeforeRequest() throws Exception {
        assertRejectedManifestRecovery("", "", "3.0.0", "Bundle version 2.0.0 is below native version 3.0.0 (builtinMinimum)");
    }

    @Test
    public void restartedManifestRejectsChangedPublicKeyBeforeRequest() throws Exception {
        assertRejectedManifestRecovery("", "new-key", "1.0.0", "Manifest public key changed");
        assertRejectedManifestRecovery("old-key", "new-key", "1.0.0", "Manifest public key changed");
        assertRejectedManifestRecovery("old-key", "", "1.0.0", "Manifest public key changed");
    }

    @Test
    public void nativeReplacementInvalidatesQueuedManifestEvenWithPermissiveDefaults() throws Exception {
        assertRejectedManifestRecovery("", "", "1.0.0", "Native installation changed", true, 0);
    }

    @Test
    public void restoredManifestUsesLiveBridgeFloorWithoutChangingTransport() throws Exception {
        CapacitorUpdaterPlugin plugin = mock(CapacitorUpdaterPlugin.class);
        PluginConfig live = mock(PluginConfig.class);
        when(plugin.getConfig()).thenReturn(live);
        when(live.getBoolean("builtinMinimum", false)).thenReturn(true);
        when(live.getString(org.mockito.ArgumentMatchers.eq("version"), org.mockito.ArgumentMatchers.nullable(String.class))).thenReturn(
            "4.0.0"
        );
        when(live.getBoolean("httpsOnly", true)).thenReturn(true);
        when(live.getBoolean("http3", true)).thenReturn(false);
        DownloadService.setHttpsOnly(false);
        DownloadService.setAllowHttpsToHttpRedirect(true);
        Http3.resetForTest();
        CapacitorUpdaterPlugin.registerLoadedPlugin(plugin);
        try {
            assertSame(plugin, CapacitorUpdaterPlugin.currentPlugin());
            assertTrue(DownloadService.httpsOnly);
            assertFalse(DownloadService.isAllowHttpsToHttpRedirect());
            assertFalse(Http3.isEnabled());
            assertRejectedManifestRecovery("", "", "1.0.0", "Bundle version 2.0.0 is below native version 4.0.0 (builtinMinimum)");
            assertTrue(DownloadService.httpsOnly);
            assertFalse(DownloadService.isAllowHttpsToHttpRedirect());
        } finally {
            CapacitorUpdaterPlugin.registerLoadedPlugin(null);
            Http3.resetForTest();
        }
    }

    @Test
    public void failedRecoveredPublicationHandsOffDurableFailure() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        var owner = new CapgoUpdater(new Logger("test"));
        owner.appContext = context;
        owner.documentsDir = temporary.newFolder("pendingCommit");
        owner.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        owner.prefs = context.getSharedPreferences("pendingCommit", Context.MODE_PRIVATE);
        owner.builtinMinimum = false;
        String id = "commitfail",
            dest = "capgo_manifest_" + id;
        assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, "5.0.0", BundleStatus.DOWNLOADING, new Date(), "")));
        stageTestManifest(owner, id, dest);
        AtomicReference<SharedPreferences.Editor> rejectedWrite = new AtomicReference<>();
        SharedPreferences stored = owner.prefs;
        try (var downloads = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)) {
            assertThrows(IOException.class, () ->
                owner.recoverManifestDownload(
                    id,
                    dest,
                    "5.0.0",
                    "",
                    "receipt",
                    () -> {
                        File folder = new File(owner.documentsDir, dest);
                        assertTrue(folder.mkdirs());
                        try {
                            Files.write(new File(folder, "index.html").toPath(), "ready".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        } catch (IOException e) {
                            throw new AssertionError(e);
                        }
                        SharedPreferences real = owner.prefs;
                        SharedPreferences.Editor backing = real.edit();
                        SharedPreferences.Editor rejected = mock(
                            SharedPreferences.Editor.class,
                            org.mockito.AdditionalAnswers.delegatesTo(backing)
                        );
                        org.mockito.Mockito.doAnswer((call) -> {
                            backing.apply();
                            return false;
                        })
                            .when(rejected)
                            .commit();
                        owner.prefs = mock(SharedPreferences.class, org.mockito.AdditionalAnswers.delegatesTo(real));
                        rejectedWrite.set(rejected);
                        org.mockito.Mockito.doReturn(rejected, real.edit()).when(owner.prefs).edit();
                    },
                    () -> false
                )
            );
            assertEquals(BundleStatus.DOWNLOADING, owner.getBundleInfo(id).getStatus());
            assertFalse(owner.prefs.contains(id + "_manifest_publication"));
            verify(rejectedWrite.get()).putString(
                org.mockito.ArgumentMatchers.eq(id + "_info"),
                org.mockito.ArgumentMatchers.contains("pending")
            );
            verify(rejectedWrite.get()).putString(id + "_manifest_publication", "receipt");
            verify(rejectedWrite.get()).commit();
            owner.prefs = stored;
            assertTrue(owner.failRecoveredManifest(id, dest, "5.0.0", false, false));
            assertEquals("5.0.0", owner.prefs.getString("capgo_recovered_failure_" + id, null));
            assertEquals(BundleStatus.ERROR, owner.getBundleInfo(id).getStatus());
            assertFalse(owner.bundleExists(id));
        } finally {
            owner.shutdown(false);
        }
    }

    @Test
    public void deferredErrorDuringRecoveryBlocksPublication() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        var owner = new CapgoUpdater(new Logger("test"));
        owner.appContext = context;
        owner.documentsDir = temporary.newFolder("waitRecovery");
        owner.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        owner.prefs = context.getSharedPreferences("waitRecovery", Context.MODE_PRIVATE);
        owner.builtinMinimum = false;
        String id = "waitrace01",
            dest = "capgo_manifest_" + id;
        assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, "5.0.0", BundleStatus.DOWNLOADING, new Date(), "")));
        stageTestManifest(owner, id, dest);
        try (var downloads = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)) {
            assertThrows(IOException.class, () ->
                owner.recoverManifestDownload(
                    id,
                    dest,
                    "5.0.0",
                    "",
                    "receipt",
                    () -> {
                        File folder = new File(owner.documentsDir, dest);
                        assertTrue(folder.mkdirs());
                        try {
                            Files.write(new File(folder, "index.html").toPath(), "ready".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        } catch (IOException e) {
                            throw new AssertionError(e);
                        }
                        assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, "5.0.0", BundleStatus.ERROR, new Date(), "")));
                    },
                    () -> false
                )
            );
            assertEquals(BundleStatus.ERROR, owner.getBundleInfo(id).getStatus());
            assertFalse(owner.bundleExists(id));
        } finally {
            owner.shutdown(false);
        }
    }

    @Test
    public void resetWhilePublishingInvalidatesRecoveredManifest() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater owner = new CapgoUpdater(new Logger("test")) {
            @Override
            void notifyDownload(String id, int percent) {
                if (percent == 71) finalizeResetTransition("builtin", true);
            }
        };
        owner.appContext = context;
        owner.documentsDir = context.getFilesDir();
        owner.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        owner.prefs = context.getSharedPreferences("resetRecovery", Context.MODE_PRIVATE);
        owner.builtinMinimum = false;
        String id = "resetjob01",
            dest = "capgo_manifest_" + id;
        assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, "5.0.0", BundleStatus.DOWNLOADING, new Date(), "")));
        stageTestManifest(owner, id, dest);
        try (var downloads = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)) {
            assertThrows(IOException.class, () ->
                owner.recoverManifestDownload(
                    id,
                    dest,
                    "5.0.0",
                    "",
                    "receipt",
                    () -> {
                        File folder = new File(owner.documentsDir, dest);
                        assertTrue(folder.mkdirs());
                        try {
                            Files.write(new File(folder, "index.html").toPath(), "reset".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        } catch (IOException e) {
                            throw new AssertionError(e);
                        }
                    },
                    () -> false
                )
            );
            downloads.verify(() -> DownloadWorkerManager.cancelAllDownloads(context));
            assertFalse(owner.getBundleInfo(id).getStatus() == BundleStatus.PENDING);
            assertFalse(owner.bundleExists(id));
        }
    }

    @Test
    public void terminalFailureKeepsObserverUntilWorkManagerNotification() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "failed0001";
        DownloadService.setHttpsOnly(true);
        try {
            DownloadService worker = queuedTransferWorker(
                context,
                temporary.newFolder(),
                id,
                "1.0",
                "capgo_manifest_failed01",
                "http://localhost/blocked",
                new byte[] { 42 }
            );
            assertFalse(data.retainManifestObserver(id, "1.0", worker.getId()));
            assertTrue(worker.doWork() instanceof androidx.work.ListenableWorker.Result.Failure);
            assertTrue(data.retainManifestObserver(id, "1.0", worker.getId()));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void shutdownUsesPinnedRequestAndLeavesReplacementAlone() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        DataManager data = DataManager.getInstance();
        String id = "pinowner01",
            version = "1.0";
        UUID first = UUID.randomUUID(),
            second = UUID.randomUUID();
        try {
            data.setManifest(id, new JSONArray().put("first"));
            data.persistManifest(context, id, first, data.captureManifest(id), version);
            assertTrue(data.hasManifestRequest(id, first));
            assertNull(data.detachManifestObserver(id, version, first));
            data.markSubmitted(id, first);
            data.setManifest(id, new JSONArray().put("second"));
            submitStagedManifest(context, id, version, second);
            assertNull(data.detachManifestObserver(id, version, null));
            assertTrue(data.reserveManifestPublication(id, second));
            assertFalse(data.retainManifestObserver(id, version, first));
            assertEquals(first, data.detachManifestObserver(id, version, first));
            assertFalse(data.retainManifestObserver(id, version, first));
            assertNull(data.detachManifestObserver(id, version, first));
            assertTrue(data.retainManifestObserver(id, version, second));
            assertFalse(data.reserveManifestPublication(id, first));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void oversizedHandoffDoesNotRequeueEvictedEvent() throws Exception {
        CapgoUpdater owner = new CapgoUpdater(new Logger("test")),
            worker = new CapgoUpdater(new Logger("test")),
            next = new CapgoUpdater(new Logger("test"));
        File dir = temporary.newFolder();
        owner.noBackupDir = worker.noBackupDir = next.noBackupDir = dir;
        CapgoUpdater.configureStatsFlushForTests(null, false);
        try {
            owner.claimStatsOwnership();
            owner.shutdown(true);
            worker.enqueuePendingStatsEventForTests("event0");
            Field queue = CapgoUpdater.class.getDeclaredField("statsQueue");
            Field inFlight = CapgoUpdater.class.getDeclaredField("statsInFlight");
            queue.setAccessible(true);
            inFlight.setAccessible(true);
            ((List<Object>) inFlight.get(worker)).add(((List<?>) queue.get(worker)).remove(0));
            for (int i = 1; i <= 200; i++) worker.enqueuePendingStatsEventForTests("event" + i);
            CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = owner::releaseStatsOwnership;
            worker.shutdownHeadless(false);
            next.restoreAndClaimStatsOwnership();
            assertEquals(200, next.pendingStatsActionsForTests().size());
            assertEquals("event1", next.pendingStatsActionsForTests().get(0));
            assertFalse(next.pendingStatsActionsForTests().contains("event0"));
        } finally {
            CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = null;
            owner.releaseStatsOwnership();
            next.releaseStatsOwnership();
            next.shutdown(false);
            CapgoUpdater.resetStatsFlushForTests();
        }
    }

    @Test
    public void shutdownDoesNotRetryFailedEmptyStatsWrite() throws Exception {
        CapgoUpdater owner = new CapgoUpdater(new Logger("test"));
        owner.noBackupDir = temporary.newFolder();
        File pending = new File(owner.noBackupDir, "capgo_pending_stats.json");
        File blocked = new File(owner.noBackupDir, "capgo_pending_stats.json.tmp");
        try {
            owner.restoreAndClaimStatsOwnership();
            assertTrue(owner.pendingStatsActionsForTests().isEmpty());
            // The failed first write removes this directory. A retry would then succeed.
            assertTrue(blocked.mkdir());
            owner.shutdown(true);
            assertFalse("The empty write must still be attempted", blocked.exists());
            assertFalse("There are no unsaved events to retry", pending.exists());
        } finally {
            owner.releaseStatsOwnership();
        }
    }

    @Test
    public void shutdownRetriesWriteBeforeOwnershipRelease() throws Exception {
        CapgoUpdater owner = new CapgoUpdater(new Logger("test")),
            next = new CapgoUpdater(new Logger("test"));
        File dir = temporary.newFolder();
        owner.noBackupDir = next.noBackupDir = dir;
        try {
            owner.claimStatsOwnership();
            owner.enqueuePendingStatsEventForTests("foreground");
            assertTrue(new File(dir, "capgo_pending_stats.json.tmp").mkdir());
            owner.shutdown(true);
            owner.releaseStatsOwnership();
            next.restorePendingStats();
            assertEquals(List.of("foreground"), next.pendingStatsActionsForTests());
        } finally {
            owner.releaseStatsOwnership();
            next.shutdown(false);
        }
    }

    @Test
    public void stoppedOwnerPersistsNewestHandoffEventsAtCapacity() throws Exception {
        CapgoUpdater owner = new CapgoUpdater(new Logger("test")),
            worker = new CapgoUpdater(new Logger("test")),
            next = new CapgoUpdater(new Logger("test"));
        File dir = temporary.newFolder("handoff-full");
        owner.noBackupDir = worker.noBackupDir = next.noBackupDir = dir;
        CapgoUpdater.configureStatsFlushForTests(null, false);
        try {
            owner.claimStatsOwnership();
            for (int i = 0; i < 199; i++) owner.enqueuePendingStatsEventForTests("old" + i);
            owner.shutdown(true);
            worker.enqueuePendingStatsEventForTests("old198");
            worker.enqueuePendingStatsEventForTests("saved");
            worker.enqueuePendingStatsEventForTests("omitted");
            worker.enqueuePendingStatsEventForTests("old0");
            CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = owner::releaseStatsOwnership;
            worker.shutdownHeadless(false);
            next.restorePendingStats();
            assertEquals(200, next.pendingStatsActionsForTests().size());
            assertTrue(next.pendingStatsActionsForTests().contains("omitted"));
            assertEquals(1, Collections.frequency(next.pendingStatsActionsForTests(), "old0"));
            assertTrue(next.pendingStatsActionsForTests().contains("saved"));
            next.claimStatsOwnership();
            assertEquals(1, Collections.frequency(next.pendingStatsActionsForTests(), "old198"));
            assertEquals(1, Collections.frequency(next.pendingStatsActionsForTests(), "saved"));
            assertEquals(1, Collections.frequency(next.pendingStatsActionsForTests(), "omitted"));
        } finally {
            CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = null;
            owner.releaseStatsOwnership();
            next.releaseStatsOwnership();
            next.shutdown(false);
            CapgoUpdater.resetStatsFlushForTests();
        }
    }

    @Test
    public void autoResetAndBuiltinSelectionSurviveFailedGenerationCommit() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater owner = new CapgoUpdater(new Logger("test"));
        owner.appContext = context;
        owner.documentsDir = temporary.newFolder();
        owner.CAP_SERVER_PATH = "serverBasePath";
        SharedPreferences stored = context.getSharedPreferences("failed-generation", Context.MODE_PRIVATE);
        stored.edit().clear().putString(owner.CAP_SERVER_PATH, new File(owner.documentsDir, "versions/missing001").getPath()).commit();
        owner.prefs = mock(SharedPreferences.class, org.mockito.AdditionalAnswers.delegatesTo(stored));
        AtomicInteger failures = new AtomicInteger();
        org.mockito.Mockito.doAnswer((invocation) -> {
            SharedPreferences.Editor backing = stored.edit();
            SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class, org.mockito.AdditionalAnswers.delegatesTo(backing));
            org.mockito.Mockito.doAnswer((write) -> {
                backing.putLong(CapgoUpdater.RESET_GENERATION, write.<Long>getArgument(1));
                org.mockito.Mockito.doAnswer((commit) -> {
                    backing.apply(); // A failed commit still updates the in-process values.
                    failures.incrementAndGet();
                    return false;
                })
                    .when(editor)
                    .commit();
                return editor;
            })
                .when(editor)
                .putLong(org.mockito.ArgumentMatchers.eq(CapgoUpdater.RESET_GENERATION), org.mockito.ArgumentMatchers.anyLong());
            return editor;
        })
            .when(owner.prefs)
            .edit();
        try (var downloads = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)) {
            owner.autoReset("8", false);
            assertEquals(2, failures.get());
            assertTrue(owner.getCurrentBundle().isBuiltin());
            assertTrue(owner.set(BundleInfo.ID_BUILTIN));
            assertEquals(4, failures.get());
            downloads.verify(() -> DownloadWorkerManager.cancelAllDownloads(context), times(2));
        } finally {
            owner.shutdown(false);
            stored.edit().clear().commit();
        }
    }

    @Test
    public void resetMarkerRequiresPreferencesButNotTheBundleDirectory() throws Exception {
        Logger log = mock(Logger.class);
        CapgoUpdater owner = new CapgoUpdater(log);
        SharedPreferences stored = RuntimeEnvironment.getApplication().getSharedPreferences("reset-no-directory", Context.MODE_PRIVATE);
        stored.edit().clear().commit();
        try {
            owner.documentsDir = temporary.newFolder();
            assertFalse(owner.finalizeResetTransition("builtin", true));
            verify(log).warn(CapgoUpdater.RESET_MARKER_WARNING);
            owner.documentsDir = null;
            owner.prefs = stored;
            assertTrue(owner.finalizeResetTransition("builtin", true));
            assertEquals(1L, stored.getLong(CapgoUpdater.RESET_GENERATION, 0));
        } finally {
            owner.shutdown(false);
            stored.edit().clear().commit();
        }
    }

    @Test
    public void failedStagingKeepsPreviouslyAdmittedManifestEligible() throws Exception {
        assertFailedStaging(null);
    }

    @Test
    public void failedStagingRestoresExistingProcessMarker() throws Exception {
        assertFailedStaging("prior-process");
    }

    private void assertFailedStaging(String marker) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        var owner = new CapgoUpdater(new Logger("test"));
        owner.appContext = context;
        owner.documentsDir = temporary.newFolder();
        owner.CAP_SERVER_PATH = "serverBasePath";
        owner.builtinMinimum = false;
        SharedPreferences stored = context.getSharedPreferences("failed-stage", Context.MODE_PRIVATE);
        stored
            .edit()
            .clear()
            .putString(CapgoUpdater.RESET_STAGING_PROCESS, marker)
            .putLong(CapgoUpdater.RESET_GENERATION, 7L)
            .putString(owner.CAP_SERVER_PATH, "previous")
            .commit();
        owner.prefs = stored;
        String id = "oldwork001",
            dest = "capgo_manifest_" + id;
        try {
            owner.recoveryGeneration = stored.getLong(CapgoUpdater.RESET_GENERATION, 0);
            assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, "5.0.0", BundleStatus.DOWNLOADING, new Date(), "")));
            stageTestManifest(owner, id, dest);
            SharedPreferences.Editor backing = stored.edit();
            var failing = mock(SharedPreferences.Editor.class, org.mockito.AdditionalAnswers.delegatesTo(backing));
            org.mockito.Mockito.doAnswer((inv) -> {
                backing.apply();
                return false;
            })
                .when(failing)
                .commit();
            owner.prefs = mock(SharedPreferences.class, org.mockito.AdditionalAnswers.delegatesTo(stored));
            org.mockito.Mockito.doReturn(failing, stored.edit()).when(owner.prefs).edit();
            assertFalse(owner.prepareResetStateForTransition());
            assertEquals("previous", stored.getString(owner.CAP_SERVER_PATH, null));
            assertEquals(marker, stored.getString(CapgoUpdater.RESET_STAGING_PROCESS, null));
            assertEquals(7L, stored.getLong(CapgoUpdater.RESET_GENERATION, 0));
            owner.prefs = stored;
            var transfer = new IllegalStateException("transfer reached");
            assertSame(
                transfer,
                assertThrows(IllegalStateException.class, () ->
                    owner.recoverManifestDownload(
                        id,
                        dest,
                        "5.0.0",
                        "",
                        "receipt",
                        () -> {
                            throw transfer;
                        },
                        () -> false
                    )
                )
            );
        } finally {
            owner.shutdown(false);
            stored.edit().clear().commit();
        }
    }

    @Test
    public void failedInitialResetWriteRefusesStagingAndRestoresPath() throws Exception {
        assertInitialResetRunnerWork(false);
    }

    @Test
    public void successfulInitialResetWriteReplacesRunnerAfterCommit() throws Exception {
        assertInitialResetRunnerWork(true);
    }

    private void assertInitialResetRunnerWork(boolean saved) throws Exception {
        CapgoUpdater owner = new CapgoUpdater(new Logger("test"));
        owner.prefs = mock(SharedPreferences.class);
        SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(owner.prefs.edit()).thenReturn(editor);
        when(owner.prefs.getString(anyString(), org.mockito.ArgumentMatchers.eq("public"))).thenReturn("previous");
        when(editor.commit()).thenReturn(saved, true);
        owner.appContext = RuntimeEnvironment.getApplication();
        WorkManager manager = mock(WorkManager.class);
        try (
            var assets = org.mockito.Mockito.mockStatic(InternalUtils.class);
            var work = org.mockito.Mockito.mockStatic(WorkManager.class)
        ) {
            assets
                .when(() -> InternalUtils.readAssetAsString(owner.appContext, InternalUtils.CAPACITOR_CONFIG_ASSET))
                .thenReturn(
                    "{\"plugins\":{\"BackgroundRunner\":{\"label\":\"existing-runner\",\"autoStart\":true,\"interval\":15,\"src\":\"runner.js\"}}}"
                );
            work.when(() -> WorkManager.getInstance(owner.appContext)).thenReturn(manager);
            assertEquals(saved, owner.prepareResetStateForTransition());
            if (saved) {
                var order = org.mockito.Mockito.inOrder(editor, manager);
                order.verify(editor).commit();
                order.verify(manager).cancelUniqueWork("existing-runner");
                order.verify(manager).cancelAllWorkByTag("existing-runner");
                order
                    .verify(manager)
                    .enqueueUniqueWork(
                        org.mockito.ArgumentMatchers.eq("existing-runner"),
                        org.mockito.ArgumentMatchers.eq(androidx.work.ExistingWorkPolicy.REPLACE),
                        any(androidx.work.OneTimeWorkRequest.class)
                    );
            } else {
                org.mockito.Mockito.verifyNoInteractions(manager);
                verify(editor).putString(anyString(), org.mockito.ArgumentMatchers.eq("previous"));
                verify(editor, times(2)).commit();
            }
        } finally {
            owner.shutdown(false);
        }
    }

    @Test
    public void resetReportsUnconfirmedRevocationAndStillRequestsCancellation() throws Exception {
        CapgoUpdater owner = new CapgoUpdater(new Logger("test"));
        owner.appContext = RuntimeEnvironment.getApplication();
        owner.documentsDir = temporary.newFolder();
        owner.prefs = mock(SharedPreferences.class);
        SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(owner.prefs.edit()).thenReturn(editor);
        when(editor.commit()).thenReturn(false);
        try (var downloads = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)) {
            assertFalse(owner.finalizeResetTransition("builtin", true));
            verify(editor).commit();
            downloads.verify(() -> DownloadWorkerManager.cancelAllDownloads(owner.appContext));
        } finally {
            owner.shutdown(false);
        }
    }

    @Test
    public void resetConfirmsGenerationWhileWorkManagerCancellationIsPending() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater owner = new CapgoUpdater(new Logger("test"));
        owner.appContext = context;
        owner.documentsDir = temporary.newFolder();
        owner.prefs = context.getSharedPreferences("reset-pending-cancellation", Context.MODE_PRIVATE);
        owner.prefs.edit().clear().commit();
        WorkManager manager = mock(WorkManager.class);
        androidx.work.Operation operation = mock(androidx.work.Operation.class);
        ListenableFuture<androidx.work.Operation.State.SUCCESS> result = mock(ListenableFuture.class);
        when(manager.cancelAllWorkByTag("capacitor_updater_download")).thenReturn(operation);
        when(operation.getResult()).thenReturn(result);
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            assertTrue(owner.finalizeResetTransition("builtin", true));
            assertEquals(1L, owner.prefs.getLong(CapgoUpdater.RESET_GENERATION, 0));
            var callback = org.mockito.ArgumentCaptor.forClass(Runnable.class);
            verify(result).addListener(callback.capture(), any());
            verify(result, times(0)).get();
            when(result.get()).thenThrow(new java.util.concurrent.ExecutionException(new IOException("cancellation failed")));
            callback.getValue().run();
            assertEquals(1L, owner.prefs.getLong(CapgoUpdater.RESET_GENERATION, 0));
        } finally {
            owner.shutdown(false);
            owner.prefs.edit().clear().commit();
        }
    }

    @Test
    public void stagedResetFencesLiveAndRecoveredManifestsBeforeReloadFinishes() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater owner = new CapgoUpdater(new Logger("test"));
        owner.documentsDir = context.getFilesDir();
        owner.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        owner.prefs = context.getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
        owner.prefs.edit().clear().commit();
        owner.builtinMinimum = false;
        String id = "resetjob01",
            dest = "capgo_manifest_" + id;
        try {
            assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, "5.0.0", BundleStatus.DOWNLOADING, new Date(), "")));
            stageTestManifest(owner, id, dest);
            DownloadService worker = queuedTransferWorker(
                context,
                owner.documentsDir,
                id,
                "5.0.0",
                dest,
                "https://example.invalid/index.html",
                new byte[] { 42 },
                false
            );
            String coldId = "coldreset1";
            String coldDest = "capgo_manifest_" + coldId;
            assertTrue(owner.saveBundleInfo(coldId, new BundleInfo(coldId, "5.0.0", BundleStatus.DOWNLOADING, new Date(), "")));
            stageTestManifest(owner, coldId, coldDest);
            Method register = CapgoUpdater.class.getDeclaredMethod("registerDownloadFinalization", String.class, boolean.class);
            register.setAccessible(true);
            Object observer = register.invoke(owner, id, false);
            Method retire = CapgoUpdater.class.getDeclaredMethod("retireDownloadFinalization", observer.getClass());
            retire.setAccessible(true);
            try {
                owner.prepareResetStateForTransition();
                assertEquals("public", owner.prefs.getString(owner.CAP_SERVER_PATH, null));
                assertEquals(1L, owner.prefs.getLong(CapgoUpdater.RESET_GENERATION, 0));
                assertThrows(IOException.class, () ->
                    owner.recoverManifestDownload(
                        coldId,
                        coldDest,
                        "5.0.0",
                        "",
                        "receipt",
                        () -> org.junit.Assert.fail("old request ran"),
                        () -> false
                    )
                );
                owner.recoveryGeneration = 1;
                assertThrows(IllegalStateException.class, () ->
                    owner.recoverManifestDownload(
                        coldId,
                        coldDest,
                        "5.0.0",
                        "",
                        "receipt",
                        () -> {
                            throw new IllegalStateException("entered transfer");
                        },
                        () -> false
                    )
                );
                owner.recoveryGeneration = 0;
                var result = (androidx.work.ListenableWorker.Result.Failure) worker.doWork();
                assertEquals("Manifest superseded by reset", result.getOutputData().getString(DownloadService.ERROR));

                // A live worker that passed the start check just before reset may already have staged files.
                File staging = new File(owner.documentsDir, dest);
                assertTrue(staging.mkdirs());
                assertTrue(new File(staging, "index.html").createNewFile());
                Method finish = CapgoUpdater.class.getDeclaredMethod(
                    "finishDownload",
                    String.class,
                    String.class,
                    String.class,
                    String.class,
                    String.class,
                    Boolean.class,
                    Boolean.class,
                    CapgoUpdater.BackgroundDownloadContext.class,
                    observer.getClass()
                );
                finish.setAccessible(true);
                assertFalse((Boolean) finish.invoke(owner, id, dest, "5.0.0", "", "", false, true, null, observer));
                assertEquals(BundleStatus.DOWNLOADING, owner.getBundleInfo(id).getStatus());
            } finally {
                retire.invoke(null, observer);
            }
        } finally {
            DataManager.getInstance().clearManifest(context, id);
            owner.shutdown(false);
            owner.prefs.edit().clear().commit();
        }
    }

    @Test
    public void interruptedResetRejectsOnlyTheStagingProcessInTheSameGeneration() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater owner = new CapgoUpdater(new Logger("test"));
        owner.documentsDir = temporary.newFolder();
        owner.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        owner.prefs = context.getSharedPreferences("interruptedReset", Context.MODE_PRIVATE);
        owner.builtinMinimum = false;
        String id = "restart001",
            dest = "capgo_manifest_" + id;
        try {
            owner.prepareResetStateForTransition();
            assertEquals(CapgoUpdater.PROCESS_ID, owner.prefs.getString(CapgoUpdater.RESET_STAGING_PROCESS, null));
            owner.recoveryGeneration = owner.prefs.getLong(CapgoUpdater.RESET_GENERATION, 0);
            assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, "5.0.0", BundleStatus.DOWNLOADING, new Date(), "")));
            stageTestManifest(owner, id, dest);
            // Simulate the stored identity belonging to the process that died before finalization.
            owner.prefs.edit().putString(CapgoUpdater.RESET_STAGING_PROCESS, "previous").commit();
            owner.recoveryProcess = "previous";
            assertThrows(IOException.class, () ->
                owner.recoverManifestDownload(
                    id,
                    dest,
                    "5.0.0",
                    "",
                    "receipt",
                    () -> org.junit.Assert.fail("interrupted transfer ran"),
                    () -> false
                )
            );
            owner.recoveryProcess = CapgoUpdater.PROCESS_ID;
            assertThrows(IllegalStateException.class, () ->
                owner.recoverManifestDownload(
                    id,
                    dest,
                    "5.0.0",
                    "",
                    "receipt",
                    () -> {
                        throw new IllegalStateException("new transfer");
                    },
                    () -> false
                )
            );
        } finally {
            owner.shutdown(false);
            owner.prefs.edit().clear().commit();
        }
    }

    @Test
    public void resetRejectsLateClaimButAllowsNewGeneration() throws Exception {
        assertResetCutoff(false);
    }

    @Test
    public void rollbackRejectsWorkQueuedDuringSwitchButAllowsFreshWork() throws Exception {
        assertResetCutoff(true);
    }

    private void assertResetCutoff(boolean rollback) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater owner = new CapgoUpdater(new Logger("test"));
        owner.appContext = context;
        owner.documentsDir = context.getFilesDir();
        owner.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        owner.prefs = context.getSharedPreferences("resetLate", Context.MODE_PRIVATE);
        owner.builtinMinimum = false;
        String id = "latejob001",
            dest = "capgo_manifest_" + id;
        assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, "5.0.0", BundleStatus.DOWNLOADING, new Date(), "")));
        stageTestManifest(owner, id, dest);
        try (var downloads = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)) {
            if (rollback) {
                CapgoUpdater.ResetState previous = owner.captureResetState();
                owner.prepareResetStateForTransition();
                owner.recoveryGeneration = owner.prefs.getLong(CapgoUpdater.RESET_GENERATION, 0);
                owner.recoveryProcess = "previous";
                owner.restoreResetState(previous);
                assertFalse(owner.prefs.contains(CapgoUpdater.RESET_STAGING_PROCESS));
                // Replaying the same rollback must not invalidate a fresh submission.
                long restored = owner.prefs.getLong(CapgoUpdater.RESET_GENERATION, 0);
                owner.restoreResetState(previous);
                assertEquals(restored, owner.prefs.getLong(CapgoUpdater.RESET_GENERATION, 0));
            } else {
                owner.finalizeResetTransition("builtin", true);
            }
            assertThrows(IOException.class, () ->
                owner.recoverManifestDownload(id, dest, "5.0.0", "", "receipt", () -> org.junit.Assert.fail("old request ran"), () -> false)
            );
            owner.recoveryGeneration = owner.prefs.getLong(CapgoUpdater.RESET_GENERATION, 0);
            assertThrows(IllegalStateException.class, () ->
                owner.recoverManifestDownload(
                    id,
                    dest,
                    "5.0.0",
                    "",
                    "receipt",
                    () -> {
                        throw new IllegalStateException("new transfer");
                    },
                    () -> false
                )
            );
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void unavailableSnapshotStillEnqueuesEligibleManifest() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        Context storage = new android.content.ContextWrapper(app) {
            private final File blocked = temporary.newFile();

            @Override
            public File getNoBackupFilesDir() {
                return blocked;
            }
        };
        String id = "liveonly02";
        var data = DataManager.getInstance();
        var manager = mock(WorkManager.class);
        var continuation = mock(androidx.work.WorkContinuation.class);
        var request = org.mockito.ArgumentCaptor.forClass(androidx.work.OneTimeWorkRequest.class);
        when(manager.beginUniqueWork(anyString(), any(), request.capture())).thenReturn(continuation);
        ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
        when(manager.getWorkInfosForUniqueWork(anyString())).thenReturn(query);
        when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of());
        stubKeptOwner(manager, continuation);
        try (var work = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            work.when(() -> WorkManager.getInstance(storage)).thenReturn(manager);
            JSONArray manifest = new JSONArray().put("index.html");
            data.setManifest(id, manifest);
            enqueuePublicManifest(storage, id);
            verify(continuation).enqueue();
            var submitted = request.getValue();
            var inputs = submitted.getWorkSpec().input;
            assertTrue(inputs.getBoolean(DataManager.LIVE_ONLY, false));
            assertEquals(
                manifest.toString(),
                data.queuedManifest(id, inputs.getString(DataManager.MANIFEST_DIGEST), submitted.getId()).toString()
            );
        } finally {
            data.clearManifest(storage, id);
        }
    }

    @Test
    public void unavailableSnapshotKeepsOnlyUuidBoundLiveManifest() throws Exception {
        Context context = mock(Context.class);
        when(context.getNoBackupFilesDir()).thenReturn(temporary.newFile());
        String id = "liveonly01";
        UUID request = UUID.randomUUID();
        DataManager data = DataManager.getInstance();
        JSONArray staged = new JSONArray().put("original");
        data.setManifest(id, staged);
        try {
            Data.Builder inputs = new Data.Builder();
            String digest = data.prepareManifest(context, id, request, data.captureManifest(id), "1", staged, inputs);
            data.markSubmitted(id, request);
            when(context.getNoBackupFilesDir()).thenReturn(temporary.newFolder());
            UUID retry = UUID.randomUUID();
            assertEquals(digest, data.prepareManifest(context, id, retry, data.captureManifest(id), "1", staged, new Data.Builder()));
            assertTrue(DataManager.hasSnapshot(context, id));
            data.rollbackEnqueue(id, retry);
            staged.put("changed");
            assertTrue(inputs.build().getBoolean(DataManager.LIVE_ONLY, false));
            assertEquals("[\"original\"]", data.queuedManifest(id, digest, request).toString());
            assertNull(data.queuedManifest(id, digest, UUID.randomUUID()));
            assertTrue(data.reserveManifestPublication(id, request));
            assertFalse(DataManager.hasSnapshot(context, id));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void foregroundClaimSerializesWithStoppedHandoff() throws Exception {
        CapgoUpdater owner = new CapgoUpdater(new Logger("test")),
            worker = new CapgoUpdater(new Logger("test"));
        var restored = new java.util.concurrent.CountDownLatch(1);
        var proceed = new java.util.concurrent.CountDownLatch(1);
        CapgoUpdater next = new CapgoUpdater(new Logger("test")) {
            @Override
            public void restorePendingStats() {
                super.restorePendingStats();
                restored.countDown();
                try {
                    assertTrue(proceed.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
        };
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        owner.noBackupDir = worker.noBackupDir = next.noBackupDir = temporary.newFolder("handoff-claim");
        CapgoUpdater.configureStatsFlushForTests(null, false);
        try {
            owner.claimStatsOwnership();
            owner.enqueuePendingStatsEventForTests("foreground");
            owner.shutdown(true);
            worker.enqueuePendingStatsEventForTests("headless");
            var claim = pool.submit(next::restoreAndClaimStatsOwnership);
            assertTrue(restored.await(3, TimeUnit.SECONDS));
            var started = new CompletableFuture<Thread>();
            var handoff = pool.submit(() -> {
                started.complete(Thread.currentThread());
                worker.shutdownHeadless(false);
            });
            Thread sender = started.get(3, TimeUnit.SECONDS);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (true) {
                if (sender.getState() == Thread.State.BLOCKED) {
                    StackTraceElement[] stack = sender.getStackTrace();
                    if (stack.length > 0 && "handOverPendingStats".equals(stack[0].getMethodName())) break;
                }
                assertFalse("Handoff finished without waiting for the persistence lock", handoff.isDone());
                assertTrue("Handoff never reached the persistence lock", System.nanoTime() < deadline);
                Thread.sleep(5);
            }
            proceed.countDown();
            claim.get(3, TimeUnit.SECONDS);
            handoff.get(3, TimeUnit.SECONDS);
            assertEquals(List.of("foreground", "headless"), next.pendingStatsActionsForTests());
        } finally {
            proceed.countDown();
            pool.shutdownNow();
            owner.releaseStatsOwnership();
            next.releaseStatsOwnership();
            next.shutdown(false);
            CapgoUpdater.resetStatsFlushForTests();
        }
    }

    @Test
    public void stoppedOwnerPersistsHeadlessEventsBeforeRelease() throws Exception {
        assertStoppedOwnerPersistence(false, false);
    }

    @Test
    public void stoppedOwnerRetriesTransientHandoffWriteFailure() throws Exception {
        assertStoppedOwnerPersistence(true, false);
    }

    @Test
    public void handoffRecoversStoppedOwnersFailedShutdownWrite() throws Exception {
        assertStoppedOwnerPersistence(false, true);
    }

    @Test
    public void failedShutdownCannotDisplaceNewerStatsDuringHandoff() throws Exception {
        CapgoUpdater owner = new CapgoUpdater(new Logger("test")),
            worker = new CapgoUpdater(new Logger("test")),
            next = new CapgoUpdater(new Logger("test"));
        File dir = temporary.newFolder("handoff-newer");
        owner.noBackupDir = worker.noBackupDir = next.noBackupDir = dir;
        CapgoUpdater.configureStatsFlushForTests(null, false);
        try {
            owner.claimStatsOwnership();
            owner.enqueuePendingStatsEventForTests("older");
            failBothShutdownWrites(owner, dir);
            JSONArray newer = new JSONArray();
            for (int i = 0; i < 200; i++) newer.put(new JSONObject().put("action", "new" + i));
            java.nio.file.Files.write(
                new File(dir, "capgo_pending_stats.json").toPath(),
                newer.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)
            );
            CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = owner::releaseStatsOwnership;
            worker.enqueuePendingStatsEventForTests("headless");
            worker.shutdownHeadless(false);
            next.restorePendingStats();
            List<String> actions = next.pendingStatsActionsForTests();
            assertEquals(200, actions.size());
            assertEquals("new1", actions.get(0));
            assertEquals("headless", actions.get(199));
            assertFalse(actions.contains("older"));
        } finally {
            CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = null;
            owner.releaseStatsOwnership();
            next.shutdown(false);
            CapgoUpdater.resetStatsFlushForTests();
        }
    }

    private void failBothShutdownWrites(CapgoUpdater owner, File dir) throws Exception {
        File tmp = new File(dir, "capgo_pending_stats.json.tmp");
        assertTrue(tmp.mkdir());
        File blocker = new File(tmp, "block");
        assertTrue(blocker.createNewFile());
        owner.shutdown(true);
        assertTrue(blocker.delete());
        assertTrue(tmp.delete());
    }

    private void assertStoppedOwnerPersistence(boolean failFirstWrite, boolean failShutdown) throws Exception {
        CapgoUpdater owner = new CapgoUpdater(new Logger("test")),
            worker = new CapgoUpdater(new Logger("test")),
            next = new CapgoUpdater(new Logger("test"));
        File dir = temporary.newFolder("handoff");
        owner.noBackupDir = worker.noBackupDir = next.noBackupDir = dir;
        CapgoUpdater.configureStatsFlushForTests(null, false);
        try {
            owner.claimStatsOwnership();
            owner.enqueuePendingStatsEventForTests("foreground");
            if (failShutdown) {
                CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = owner::releaseStatsOwnership;
                failBothShutdownWrites(owner, dir);
            } else owner.shutdown(true);
            worker.enqueuePendingStatsEventForTests("headless");
            // The atomic writer removes this empty directory after the first failed open.
            if (failFirstWrite) assertTrue(new File(dir, "capgo_pending_stats.json.tmp").mkdir());
            worker.shutdownHeadless(false);
            next.restorePendingStats();
            assertEquals(List.of("foreground", "headless"), next.pendingStatsActionsForTests());
        } finally {
            CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = null;
            owner.releaseStatsOwnership();
            next.shutdown(false);
            CapgoUpdater.resetStatsFlushForTests();
        }
    }

    @Test
    public void recoveryAndActivationCannotClaimTheSameDirectory() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater owner = new CapgoUpdater(new Logger("test"));
        owner.appContext = context;
        owner.documentsDir = context.getFilesDir();
        owner.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        owner.prefs = context.getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
        owner.builtinMinimum = false;
        String id = "restart002";
        String dest = "capgo_manifest_" + id;
        BundleInfo row = new BundleInfo(id, "5.0.0", BundleStatus.DOWNLOADING, new java.util.Date(), "");
        assertTrue(owner.saveBundleInfo(id, row));
        stageTestManifest(owner, id, dest);
        File index = new File(owner.documentsDir, "versions/" + id + "/index.html");
        Files.createDirectories(index.getParentFile().toPath());
        Files.write(index.toPath(), new byte[] { 1 });
        assertThrows(IllegalStateException.class, () ->
            owner.recoverManifestDownload(
                id,
                dest,
                "5.0.0",
                "",
                null,
                () -> {
                    assertFalse(CapgoUpdater.deleteLock.isHeldByCurrentThread());
                    assertFalse(index.exists());
                    assertFalse(owner.set(id));
                    assertEquals(BundleStatus.DOWNLOADING, owner.getBundleInfo(id).getStatus());
                    // Simulate the interval between moving the verified directory and committing PENDING.
                    try {
                        Files.createDirectories(index.getParentFile().toPath());
                        Files.write(index.toPath(), new byte[] { 2 });
                    } catch (IOException e) {
                        throw new AssertionError(e);
                    }
                    assertFalse(owner.stagePendingReload(row));
                    assertFalse(owner.set(id));
                    throw new IllegalStateException("interrupted publication");
                },
                () -> false
            )
        );
        // Activation wins before the next recovery claim. The active files must stay intact.
        assertTrue(owner.stagePendingReload(row));
        assertThrows(IOException.class, () ->
            owner.recoverManifestDownload(
                id,
                dest,
                "5.0.0",
                "",
                null,
                () -> {
                    throw new AssertionError("active bundle was reclaimed");
                },
                () -> false
            )
        );
        assertArrayEquals(new byte[] { 2 }, Files.readAllBytes(index.toPath()));
    }

    @Test
    public void failedRecoverySettlesItsOwnRowAfterLaunchSkipsActiveTransfer() throws Exception {
        assertFailedColdWorkerReport(false);
    }

    @Test
    public void unchargedPreviewWorkerDoesNotReportFailureOnRegularLaunch() throws Exception {
        assertFailedColdWorkerReport(true);
    }

    // Exercise both sides of the handoff from the recovery preference to the persisted stats queue.
    private void assertLateWaitDoesNotRepeatRecoveryFailure(CapgoUpdater owner, String id, String version, String dest) throws Exception {
        Method defer = CapgoUpdater.class.getDeclaredMethod(
            "deferManifestWaitFailure",
            String.class,
            String.class,
            String.class,
            long.class
        );
        defer.setAccessible(true);
        defer.invoke(owner, id, version, dest, 0L);
        Field io = CapgoUpdater.class.getDeclaredField("io");
        io.setAccessible(true);
        ((java.util.concurrent.ExecutorService) io.get(owner)).submit(() -> {}).get(5, TimeUnit.SECONDS);
        verify(owner, times(0)).sendStats("download_fail", version);
        verify(owner, times(0)).notifyListeners(org.mockito.ArgumentMatchers.eq("downloadFailed"), any());
    }

    private void assertFailedColdWorkerReport(boolean preview) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater owner = spy(new CapgoUpdater(new Logger("test")));
        owner.appContext = context;
        owner.documentsDir = context.getFilesDir();
        owner.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        owner.prefs = context.getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
        String id = "recover001";
        String dest = "capgo_manifest_recover001";
        String version = "1.0.0";
        assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new java.util.Date(), "")));
        stageTestManifest(owner, id, dest);
        assertThrows(IllegalStateException.class, () ->
            owner.recoverManifestDownload(
                id,
                dest,
                version,
                "",
                null,
                () -> {
                    owner.reconcileInterruptedDownloadsOnLaunch();
                    assertEquals(BundleStatus.DOWNLOADING, owner.getBundleInfo(id).getStatus());
                    throw new IllegalStateException("interrupted transfer");
                },
                () -> false
            )
        );
        DataManager data = DataManager.getInstance();
        data.setManifest(id, new JSONArray());
        String digest = data.persistManifest(context, id);
        data.clearAllManifests();
        WorkerParameters params = mock(WorkerParameters.class);
        when(params.getId()).thenReturn(UUID.randomUUID());
        when(params.getInputData()).thenReturn(
            new Data.Builder()
                .putString(DownloadService.ID, id)
                .putString(DownloadService.DOCDIR, context.getFilesDir().getAbsolutePath())
                .putString(DownloadService.FILEDEST, dest)
                .putString(DownloadService.VERSION, version)
                .putLong(DownloadService.NATIVE_UPDATE_TIME, HeadlessUpdateWorker.getPackageInfo(context).lastUpdateTime)
                .putString(DataManager.MANIFEST_DIGEST, digest)
                .putBoolean(DownloadService.QUEUED_PREVIEW, preview)
                .putBoolean(DownloadService.IS_MANIFEST, true)
                .build()
        );
        CapacitorUpdaterPlugin.instanceLoaded = true;
        try {
            androidx.work.ListenableWorker.Result failure = runRecoveredWorker(context, params);
            assertTrue(failure instanceof androidx.work.ListenableWorker.Result.Failure);
            assertEquals(
                preview ? "Preview session ended" : "Bridge configuration unavailable",
                failure.getOutputData().getString(DownloadService.ERROR)
            );
        } finally {
            CapacitorUpdaterPlugin.registerLoadedPlugin(null);
        }
        assertEquals(BundleStatus.ERROR, owner.getBundleInfo(id).getStatus());
        assertTrue(owner.isInterruptedDownloadBundle(id));
        assertNull(data.loadManifest(context, id, digest));
        assertFalse(owner.prefs.contains(id + CapgoUpdater.MANIFEST_DEST_SUFFIX));
        owner.statsUrl = "https://example.com/stats";
        CapgoUpdater.configureStatsFlushForTests(null, false);
        try {
            if (!preview) {
                assertTrue(owner.prefs.contains("capgo_recovered_failure_" + id));
                assertLateWaitDoesNotRepeatRecoveryFailure(owner, id, version, dest);
                // Older rows can have only the queued report. It must suppress the waiter on its own.
                String claim = "capgo_incomplete_fail_reported_" + id;
                assertTrue(owner.prefs.getBoolean(claim, false));
                assertTrue(owner.prefs.edit().remove(claim).commit());
                try {
                    assertLateWaitDoesNotRepeatRecoveryFailure(owner, id, version, dest);
                    assertFalse(owner.prefs.contains(claim));
                    assertEquals(version, owner.prefs.getString("capgo_recovered_failure_" + id, null));
                } finally {
                    assertTrue(owner.prefs.edit().putBoolean(claim, true).commit());
                }
            }
            owner.reconcileInterruptedDownloadsOnLaunch();
            owner.reconcileInterruptedDownloadsOnLaunch();
            assertFalse(owner.prefs.contains("capgo_recovered_failure_" + id));
            if (!preview) assertLateWaitDoesNotRepeatRecoveryFailure(owner, id, version, dest);
            assertEquals(preview ? List.of() : List.of("download_fail"), owner.pendingStatsActionsForTests());
        } finally {
            owner.shutdown(false);
            CapgoUpdater.resetStatsFlushForTests();
        }
        for (BundleStatus status : List.of(BundleStatus.DELETING, BundleStatus.DELETED, BundleStatus.PENDING)) {
            assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, version, status, new java.util.Date(), "")));
            stageTestManifest(owner, id, dest);
            owner.failRecoveredManifest(id, dest, version, false, false);
            assertEquals(status, owner.getBundleInfo(id).getStatus());
        }
    }

    @Test
    public void headlessShutdownPreservesReportsFromInterveningPluginLifetime() throws Exception {
        assertInterveningStatsOwner(false);
    }

    @Test
    public void staleWorkerMergesNewStatsWithForegroundReports() throws Exception {
        assertInterveningStatsOwner(true);
    }

    private void assertInterveningStatsOwner(boolean newEvent) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater headless = new CapgoUpdater(new Logger("test"));
        CapgoUpdater plugin = new CapgoUpdater(new Logger("test"));
        CapgoUpdater restarted = new CapgoUpdater(new Logger("test"));
        CapgoUpdater.configureStatsFlushForTests(null, false);
        File directory = temporary.newFolder("shared-stats");
        for (CapgoUpdater updater : List.of(headless, plugin, restarted)) {
            updater.appContext = context;
            updater.documentsDir = context.getFilesDir();
            updater.noBackupDir = directory;
            updater.prefs = context.getSharedPreferences("intervening-plugin", Context.MODE_PRIVATE);
            updater.statsUrl = "https://example.com/stats";
            updater.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        }
        try {
            headless.restorePendingStats();
            String key = "capgo_recovered_failure_regular001";
            plugin.prefs.edit().putString(key, "3.0.0").commit();
            plugin.restorePendingStats();
            plugin.claimStatsOwnership();
            plugin.reconcileInterruptedDownloadsOnLaunch();
            assertFalse(plugin.prefs.contains(key));
            assertEquals(List.of("download_fail"), plugin.pendingStatsActionsForTests());
            plugin.shutdown(true);
            plugin.releaseStatsOwnership();
            if (newEvent) assertTrue(headless.enqueueStats("set_next", "4.0.0", "", null, null));
            headless.shutdownHeadless(false);
            restarted.restorePendingStats();
            restarted.reconcileInterruptedDownloadsOnLaunch();
            assertEquals(
                newEvent ? List.of("download_fail", "set_next") : List.of("download_fail"),
                restarted.pendingStatsActionsForTests()
            );
        } finally {
            plugin.releaseStatsOwnership();
            plugin.shutdown(false);
            headless.shutdown(false);
            restarted.shutdown(false);
            CapgoUpdater.resetStatsFlushForTests();
        }
    }

    @Test
    public void flushAdmitsRecoveredReportAfterFullQueueDrains() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater owner = new CapgoUpdater(new Logger("test"));
        owner.appContext = context;
        owner.documentsDir = context.getFilesDir();
        owner.noBackupDir = temporary.newFolder();
        owner.prefs = context.getSharedPreferences("fullQueue", Context.MODE_PRIVATE);
        owner.statsUrl = "https://example.com/stats";
        owner.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        String key = "capgo_recovered_failure_regular001";
        CapgoUpdater.configureStatsFlushForTests(null, false);
        OkHttpClient original = DownloadService.sharedClient;
        try {
            owner.restorePendingStats();
            for (int i = 0; i < 200; i++) owner.enqueuePendingStatsEventForTests("event" + i);
            owner.prefs.edit().putString(key, "3.0.0").commit();
            owner.reconcileInterruptedDownloadsOnLaunch();
            assertTrue(owner.prefs.contains(key));
            assertFalse(owner.pendingStatsActionsForTests().contains("download_fail"));
            Field queue = CapgoUpdater.class.getDeclaredField("statsQueue");
            queue.setAccessible(true);
            ((List<?>) queue.get(owner)).clear();
            OkHttpClient sender = mock(OkHttpClient.class);
            DownloadService.sharedClient = sender;
            when(sender.newCall(any())).thenReturn(mock(okhttp3.Call.class));
            owner.flushStatsQueueForTests();
            verify(sender).newCall(any());
            assertFalse(owner.prefs.contains(key));
        } finally {
            DownloadService.sharedClient = original;
            owner.shutdown(false);
            CapgoUpdater.resetStatsFlushForTests();
        }
    }

    @Test
    public void recoveredFailureReportSurvivesRowRemovalAndSkipsPreview() {
        Context context = RuntimeEnvironment.getApplication();
        CapgoUpdater worker = new CapgoUpdater(new Logger("test"));
        worker.appContext = context;
        worker.documentsDir = context.getFilesDir();
        worker.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        worker.prefs = context.getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
        for (String id : List.of("regular001", "preview001", "oldreset01")) {
            worker.recoveryGeneration = id.equals("oldreset01") ? -1 : 0;
            worker.previewSession = id.startsWith("preview");
            String dest = "capgo_manifest_" + id;
            assertTrue(worker.saveBundleInfo(id, new BundleInfo(id, "3.0.0", BundleStatus.DOWNLOADING, new java.util.Date(), "")));
            stageTestManifest(worker, id, dest);
            worker.failRecoveredManifest(id, dest, "3.0.0", false, false);
            assertEquals(BundleStatus.ERROR, worker.getBundleInfo(id).getStatus());
            if (id.equals("oldreset01")) assertFalse(worker.prefs.contains("capgo_recovered_failure_" + id));
            assertTrue(worker.saveBundleInfo(id, null));
        }
        worker.previewSession = false;
        String key = "capgo_recovered_failure_regular001";
        CapgoUpdater.configureStatsFlushForTests(null, false);
        CapgoUpdater restarted = new CapgoUpdater(new Logger("test"));
        try {
            worker.reconcileInterruptedDownloadsOnLaunch();
            assertTrue(worker.prefs.contains(key));
            worker.statsUrl = "https://example.com/stats";
            File invalid = new File(worker.documentsDir, "missing/subdir");
            worker.noBackupDir = invalid;
            worker.reconcileInterruptedDownloadsOnLaunch();
            assertTrue(worker.prefs.contains(key));
            OkHttpClient original = DownloadService.sharedClient;
            OkHttpClient sender = mock(OkHttpClient.class);
            try {
                DownloadService.sharedClient = sender;
                worker.flushStatsQueueForTests();
                worker.noBackupDir = context.getNoBackupFilesDir();
                SharedPreferences real = worker.prefs;
                worker.prefs = mock(SharedPreferences.class, org.mockito.AdditionalAnswers.delegatesTo(real));
                SharedPreferences.Editor rejected = mock(SharedPreferences.Editor.class, org.mockito.Mockito.RETURNS_SELF);
                when(rejected.commit()).thenAnswer((inv) -> {
                    real.edit().remove(key).commit();
                    return false;
                });
                org.mockito.Mockito.doReturn(rejected, real.edit()).when(worker.prefs).edit();
                worker.reconcileInterruptedDownloadsOnLaunch();
                verify(rejected).remove(key);
                verify(rejected).commit();
                worker.prefs = real;
                assertTrue(real.contains(key));
                org.mockito.Mockito.verifyNoInteractions(sender);
                when(sender.newCall(any())).thenReturn(mock(okhttp3.Call.class));
                worker.flushStatsQueueForTests();
                assertFalse(real.contains(key));
                verify(sender).newCall(any());
                assertTrue(worker.pendingStatsActionsForTests().isEmpty());
            } finally {
                DownloadService.sharedClient = original;
            }
            worker.noBackupDir = context.getNoBackupFilesDir();
            worker.reconcileInterruptedDownloadsOnLaunch();
            assertFalse(worker.prefs.contains(key));
            // Simulate process death after the queue write but before preference acknowledgement.
            worker.prefs.edit().putString(key, "3.0.0").commit();
            restarted.appContext = context;
            restarted.documentsDir = worker.documentsDir;
            restarted.noBackupDir = worker.noBackupDir;
            restarted.prefs = worker.prefs;
            restarted.statsUrl = worker.statsUrl;
            restarted.restorePendingStats();
            assertEquals(List.of("download_fail"), restarted.pendingStatsActionsForTests());
            restarted.reconcileInterruptedDownloadsOnLaunch();
            assertEquals(List.of("download_fail"), restarted.pendingStatsActionsForTests());
            assertFalse(worker.prefs.contains(key));
        } finally {
            restarted.shutdown(false);
            worker.shutdown(false);
            CapgoUpdater.resetStatsFlushForTests();
        }
    }

    @Test
    public void unavailableBridgeStillBlocksUnfinishedManifestRecovery() throws Exception {
        CapacitorUpdaterPlugin.instanceLoaded = true;
        try {
            assertNull(CapacitorUpdaterPlugin.currentPlugin());
            assertRejectedManifestRecovery("", "", "1.0.0", "Bridge configuration unavailable");
        } finally {
            CapacitorUpdaterPlugin.registerLoadedPlugin(null);
        }
    }

    @Test
    public void recoveredPolicyRefusalOnlyRefundsTheFirstAttempt() throws Exception {
        for (boolean preview : new boolean[] { false, true }) {
            CapgoUpdater registry = new CapgoUpdater(new Logger("test"));
            registry.prefs = RuntimeEnvironment.getApplication().getSharedPreferences(
                com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME,
                Context.MODE_PRIVATE
            );
            registry.previewSession = preview;
            for (int attempt : new int[] { 0, 1 }) {
                assertEquals(CapgoUpdater.RETRY_CHARGED, registry.chargeIncompleteDownloadRetry("2.0.0", true));
                registry.bindChargedRetryAttempt("2.0.0", "upgrade001");
                assertRejectedManifestRecovery(
                    "",
                    "",
                    "1.0.0",
                    preview ? "Preview session ended" : "Native installation changed",
                    true,
                    attempt
                );
                assertFalse(registry.hasPendingRetryCharge("2.0.0"));
                assertEquals(attempt, registry.incompleteDownloadRetryCount("2.0.0"));
                assertEquals(attempt == 0, registry.hasIncompleteDownloadRetryReservation("2.0.0"));
            }
        }
    }

    private void assertRejectedManifestRecovery(String queuedKey, String currentKey, String floor, String expectedError) throws Exception {
        assertRejectedManifestRecovery(queuedKey, currentKey, floor, expectedError, false, 0);
    }

    private void assertRejectedManifestRecovery(
        String queuedKey,
        String currentKey,
        String floor,
        String expectedError,
        boolean replaced,
        int attempt
    ) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String id = "upgrade001";
        DataManager data = DataManager.getInstance();
        AtomicInteger requests = new AtomicInteger();
        try (
            TestHttpServer server = new TestHttpServer((line, headers, out) -> requests.incrementAndGet());
            org.mockito.MockedStatic<com.getcapacitor.CapConfig> configs = org.mockito.Mockito.mockStatic(com.getcapacitor.CapConfig.class)
        ) {
            com.getcapacitor.CapConfig cap = mock(com.getcapacitor.CapConfig.class);
            configs.when(() -> com.getcapacitor.CapConfig.loadDefault(context)).thenReturn(cap);
            PluginConfig config = mock(PluginConfig.class);
            when(cap.getPluginConfiguration("CapacitorUpdater")).thenReturn(config);
            when(config.getString("publicKey", "")).thenReturn(currentKey);
            when(config.getBoolean("httpsOnly", true)).thenReturn(false);
            when(config.getBoolean("allowHttpsToHttpRedirect", false)).thenReturn(true);
            when(config.getBoolean("builtinMinimum", false)).thenReturn(true);
            when(
                config.getString(org.mockito.ArgumentMatchers.eq("version"), org.mockito.ArgumentMatchers.nullable(String.class))
            ).thenReturn(floor);
            data.setManifest(
                id,
                new JSONArray().put(
                    new JSONObject()
                        .put("file_name", "index.html")
                        .put("file_hash", CryptoCipher.calcChecksum(new ByteArrayInputStream(new byte[0])))
                        .put("download_url", server.url())
                )
            );
            String digest = data.persistManifest(context, id);
            data.clearAllManifests();
            WorkerParameters params = mock(WorkerParameters.class);
            when(params.getId()).thenReturn(UUID.randomUUID());
            when(params.getRunAttemptCount()).thenReturn(attempt);
            when(params.getInputData()).thenReturn(
                new Data.Builder()
                    .putString(DownloadService.ID, id)
                    .putString(DownloadService.DOCDIR, context.getFilesDir().getAbsolutePath())
                    .putString(DownloadService.FILEDEST, "capgo_manifest_upgrade001")
                    .putString(DownloadService.PUBLIC_KEY, queuedKey)
                    .putString(DownloadService.VERSION_BUILD, "1.0.0")
                    .putString(DownloadService.VERSION, "2.0.0")
                    .putLong(
                        DownloadService.NATIVE_UPDATE_TIME,
                        HeadlessUpdateWorker.getPackageInfo(context).lastUpdateTime + (replaced ? 1 : 0)
                    )
                    .putString(DataManager.MANIFEST_DIGEST, digest)
                    .putBoolean(DownloadService.IS_MANIFEST, true)
                    .build()
            );
            androidx.work.ListenableWorker.Result result = new DownloadService(context, params).doWork();
            assertTrue(result instanceof androidx.work.ListenableWorker.Result.Failure);
            assertEquals(expectedError, result.getOutputData().getString(DownloadService.ERROR));
            assertEquals(0, requests.get());
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void recoveredSenderChecksPersistedDestinationForEveryEvent() throws Exception {
        String original = "https://original.example/stats";
        PluginConfig config = mock(PluginConfig.class);
        when(config.getString("statsUrl", CapacitorUpdaterPlugin.statsUrlDefault)).thenReturn(original);
        when(config.getBoolean("persistModifyUrl", false)).thenReturn(true);
        Context context = mock(Context.class);
        SharedPreferences prefs = mock(SharedPreferences.class);
        when(context.getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE)).thenReturn(prefs);
        when(prefs.getString(CapacitorUpdaterPlugin.STATS_URL_PREF_KEY, original)).thenReturn(original);
        var worker = mock(DownloadService.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        org.mockito.Mockito.doReturn(context).when(worker).getApplicationContext();
        org.mockito.Mockito.doReturn(new Data.Builder().putString(DownloadService.STATS_URL, original).build()).when(worker).getInputData();
        Field field = DownloadService.class.getDeclaredField("recoveredTransport");
        field.setAccessible(true);
        field.set(worker, new DownloadService.ManifestTransport(Data.EMPTY, config));
        var send = DownloadService.class.getDeclaredMethod("sendStatsAsync", String.class, String.class);
        send.setAccessible(true);
        var previous = DownloadService.sharedClient;
        var client = mock(OkHttpClient.class);
        var call = mock(okhttp3.Call.class);
        when(client.newCall(any())).thenReturn(call);
        try {
            DownloadService.sharedClient = client;
            var plugin = mock(CapacitorUpdaterPlugin.class);
            when(plugin.getConfig()).thenReturn(config);
            plugin.statsDestinationReady = new CompletableFuture<>();
            CapacitorUpdaterPlugin.registerLoadedPlugin(plugin);
            try {
                send.invoke(worker, "download_manifest_start", "1.0");
                verify(client, times(0)).newCall(any());
                plugin.implementation = mock(CapgoUpdater.class);
                plugin.implementation.statsUrl = original;
                plugin.statsDestinationReady.complete(true);
                verify(call).enqueue(any());
                plugin.statsDestinationReady = new CompletableFuture<>();
                send.invoke(worker, "download_manifest_complete", "1.0");
                plugin.implementation.statsUrl = "https://replacement.example/stats";
                plugin.statsDestinationReady.complete(true);
                verify(client).newCall(any());
                org.mockito.Mockito.clearInvocations(client, call);
            } finally {
                CapacitorUpdaterPlugin.registerLoadedPlugin(null);
                DownloadService.setHttpsOnly(true);
                Http3.resetForTest();
            }
            send.invoke(worker, "download_manifest_start", "1.0");
            verify(call).enqueue(any());
            when(prefs.getString(CapacitorUpdaterPlugin.STATS_URL_PREF_KEY, original)).thenReturn("https://replacement.example/stats");
            send.invoke(worker, "download_manifest_complete", "1.0");
            var sent = org.mockito.ArgumentCaptor.forClass(okhttp3.Request.class);
            verify(client).newCall(sent.capture());
            assertEquals(original, sent.getValue().url().toString());
            when(prefs.getString(CapacitorUpdaterPlugin.STATS_URL_PREF_KEY, original)).thenReturn(original);
            send.invoke(worker, "download_manifest_complete", "1.0");
            verify(client, times(2)).newCall(sent.capture());
            verify(call, times(2)).enqueue(any());
            assertEquals(original, sent.getValue().url().toString());
            var body = new okio.Buffer();
            sent.getValue().body().writeTo(body);
            assertEquals("download_manifest_complete", new org.json.JSONObject(body.readUtf8()).getString("action"));
        } finally {
            DownloadService.sharedClient = previous;
        }
    }

    @Test
    public void recoveredStatsRequireCurrentDestinationEvenAfterTransferStarts() {
        String original = "https://original.example/stats";
        String changed = "https://replacement.example/stats";
        PluginConfig config = mock(PluginConfig.class);
        when(config.getString("statsUrl", CapacitorUpdaterPlugin.statsUrlDefault)).thenReturn(original);
        when(config.getBoolean("persistModifyUrl", false)).thenReturn(true);
        var policy = new DownloadService.ManifestTransport(Data.EMPTY, config);
        SharedPreferences prefs = mock(SharedPreferences.class);
        when(prefs.getString(CapacitorUpdaterPlugin.STATS_URL_PREF_KEY, original)).thenReturn(original, changed, "");
        assertTrue(DownloadService.permitsRecoveredStats(original, policy, prefs));
        assertFalse(DownloadService.permitsRecoveredStats(original, policy, prefs));
        assertFalse(DownloadService.permitsRecoveredStats(original, policy, prefs));
        when(config.getBoolean("persistModifyUrl", false)).thenReturn(false);
        var fixed = new DownloadService.ManifestTransport(Data.EMPTY, config);
        assertTrue(DownloadService.permitsRecoveredStats(original, fixed, prefs));
        assertFalse(DownloadService.permitsRecoveredStats(changed, fixed, prefs));
    }

    @Test
    public void overlappingManifestRequestsRetainIndependentRedirectPolicies() throws Exception {
        PluginConfig config = mock(PluginConfig.class);
        when(config.getBoolean("httpsOnly", true)).thenReturn(false);
        when(config.getBoolean("allowHttpsToHttpRedirect", false)).thenReturn(true);
        when(config.getBoolean("http3", true)).thenReturn(true);
        when(config.getInt("responseTimeout", 20)).thenReturn(900);
        assertEquals(600, DownloadService.responseTimeoutSeconds(900));
        assertEquals(20, DownloadService.responseTimeoutSeconds(0));
        DownloadService.ManifestTransport strict = new DownloadService.ManifestTransport(
            new Data.Builder().putBoolean(DownloadService.HTTP3, false).build(),
            config
        );
        assertEquals(600, strict.timeoutSeconds);
        okhttp3.Request first = Http3.markDownload(new okhttp3.Request.Builder().url("https://example.com/a"))
            .tag(DownloadService.ManifestTransport.class, strict)
            .build();
        DownloadService.ManifestTransport permissive = new DownloadService.ManifestTransport(
            new Data.Builder()
                .putBoolean(DownloadService.QUEUED_HTTPS_ONLY, false)
                .putBoolean(DownloadService.QUEUED_ALLOW_DOWNGRADE, true)
                .build(),
            config
        );
        okhttp3.Request second = first.newBuilder().tag(DownloadService.ManifestTransport.class, permissive).build();
        DownloadService.setHttpsOnly(false);
        DownloadService.setAllowHttpsToHttpRedirect(true);
        try {
            assertThrows(IOException.class, () ->
                DownloadService.assertHttpsAllowed(first.newBuilder().url("http://example.com/b").build())
            );
            assertFalse(DownloadService.allowsDowngrade(first));
            assertFalse(Http3.shouldUseEngine(first));
            DownloadService.setHttpsOnly(true);
            DownloadService.setAllowHttpsToHttpRedirect(false);
            DownloadService.assertHttpsAllowed(second.newBuilder().url("http://example.com/b").build());
            assertTrue(DownloadService.allowsDowngrade(second));
            assertTrue(Http3.shouldUseEngine(second));
        } finally {
            DownloadService.setHttpsOnly(true);
            DownloadService.setAllowHttpsToHttpRedirect(false);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void finishedWorkDoesNotProtectAbandonedSnapshot() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        String id = "expired001";
        CapgoUpdater registry = new CapgoUpdater(new Logger("test"));
        registry.appContext = context;
        registry.documentsDir = context.getFilesDir();
        registry.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        registry.prefs = context.getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
        assertTrue(registry.saveBundleInfo(id, new BundleInfo(id, "5.0.0", BundleStatus.DOWNLOADING, new java.util.Date(), "")));
        stageTestManifest(registry, id, "capgo_manifest_" + id);
        DataManager data = DataManager.getInstance();
        data.setManifest(id, new JSONArray());
        data.persistManifest(context, id);
        data.clearManifest(id);
        try (org.mockito.MockedStatic<WorkManager> managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            WorkManager workManager = mock(WorkManager.class);
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(workManager);
            WorkInfo finished = mock(WorkInfo.class);
            when(finished.getState()).thenReturn(WorkInfo.State.FAILED);
            ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
            when(workManager.getWorkInfosForUniqueWork("bundle_" + id + "_5.0.0")).thenReturn(query);
            when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(finished));
            when(workManager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(id))).thenReturn(query);
            when(query.get()).thenReturn(List.of(finished));
            androidx.work.Operation cancellation = mock(androidx.work.Operation.class);
            ListenableFuture<androidx.work.Operation.State.SUCCESS> done = mock(ListenableFuture.class);
            when(cancellation.getResult()).thenReturn(done);
            when(workManager.cancelUniqueWork("bundle_" + id + "_5.0.0")).thenReturn(cancellation);
            org.mockito.stubbing.Answer<Void> complete = (inv) -> {
                inv.<Runnable>getArgument(0).run();
                return null;
            };
            org.mockito.Mockito.doAnswer(complete).when(done).addListener(any(), any());
            org.mockito.Mockito.doAnswer(complete).when(query).addListener(any(), any());
            registry.reconcileInterruptedDownloadsOnLaunch();
            assertEquals(BundleStatus.ERROR, registry.getBundleInfo(id).getStatus());
            assertFalse(DataManager.hasSnapshot(context, id));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void restartedWorkerRestoresManifestAndResumesPrivateTransfer() throws Exception {
        assertRestartedManifest("index.html", true);
    }

    @Test
    public void restartedWorkerRejectsMissingEntryPointAfterFlattening() throws Exception {
        assertRestartedManifest("www/app.js", false);
    }

    @Test
    public void restartedWorkerRejectsDirectoryAsEntryPoint() throws Exception {
        assertRestartedManifest("index.html/app.js", false);
    }

    private androidx.work.ListenableWorker.Result runRecoveredWorker(Context context, WorkerParameters params, UUID... peers)
        throws Exception {
        try (var managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            WorkManager manager = mock(WorkManager.class);
            managers.when(() -> WorkManager.getInstance(context)).thenReturn(manager);
            List<WorkInfo> active = new java.util.ArrayList<>();
            WorkInfo current = mock(WorkInfo.class);
            UUID requestId = params.getId();
            when(current.getId()).thenReturn(requestId);
            when(current.getState()).thenReturn(WorkInfo.State.RUNNING);
            active.add(current);
            for (UUID peer : peers) {
                WorkInfo other = mock(WorkInfo.class);
                when(other.getId()).thenReturn(peer);
                when(other.getState()).thenReturn(WorkInfo.State.ENQUEUED);
                active.add(other);
            }
            ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
            when(
                manager.getWorkInfos(
                    WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(params.getInputData().getString(DownloadService.ID))
                )
            ).thenReturn(query);
            when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(active);
            return new DownloadService(context, params).doWork();
        }
    }

    @Test
    public void settlementRetriesOutlastTransfersButStopOnPersistentWriteFailure() throws Exception {
        assertSettlementLimit(false);
    }

    @Test
    public void settlementStopsEvenWhenRestartsLoseTheRetryCounter() throws Exception {
        assertSettlementLimit(true);
    }

    private void assertSettlementLimit(boolean lostCounter) throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences stored = app.getSharedPreferences("settlementBudget", Context.MODE_PRIVATE);
        String id = "settle0002",
            dest = "capgo_manifest_" + id,
            version = "3.0.0";
        UUID request = UUID.randomUUID();
        var owner = new CapgoUpdater(new Logger("test"));
        owner.appContext = app;
        owner.documentsDir = app.getFilesDir();
        owner.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        owner.prefs = stored;
        assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(), "")));
        stageTestManifest(owner, id, dest);
        // Reject ERROR commits after making the edits visible, as SharedPreferences can do.
        SharedPreferences failing = mock(SharedPreferences.class, org.mockito.AdditionalAnswers.delegatesTo(stored));
        org.mockito.Mockito.doAnswer((inv) -> {
            var backing = stored.edit();
            var editor = mock(SharedPreferences.Editor.class, org.mockito.AdditionalAnswers.delegatesTo(backing));
            org.mockito.Mockito.doAnswer((call) -> {
                backing.apply();
                return false;
            })
                .when(editor)
                .commit();
            return editor;
        })
            .when(failing)
            .edit();
        Context context = new android.content.ContextWrapper(app) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                return com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME.equals(name) ? failing : super.getSharedPreferences(name, mode);
            }
        };
        WorkerParameters params = mock(WorkerParameters.class);
        when(params.getId()).thenReturn(request);
        when(params.getRunAttemptCount()).thenReturn(lostCounter ? DownloadService.SETTLEMENT_RUN_LIMIT - 1 : 50);
        when(params.getInputData()).thenReturn(
            new Data.Builder()
                .putString(DownloadService.ID, id)
                .putString(DownloadService.VERSION, version)
                .putString(DownloadService.FILEDEST, dest)
                .putString(DownloadService.DOCDIR, context.getFilesDir().getAbsolutePath())
                .putString(DataManager.MANIFEST_DIGEST, "missing")
                .putBoolean(DownloadService.IS_MANIFEST, true)
                .putBoolean(DownloadService.QUEUED_PREVIEW, true)
                .build()
        );
        try {
            int retries = lostCounter ? 1 : DownloadService.MAX_SETTLEMENT_RETRIES;
            for (int i = 1; i <= retries; i++) {
                assertTrue(runRecoveredWorker(context, params) instanceof androidx.work.ListenableWorker.Result.Retry);
                assertEquals(i, stored.getInt(id + "_failure_settlement_count", 0));
            }
            if (lostCounter) {
                stored.edit().clear().commit();
                assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(), "")));
                stageTestManifest(owner, id, dest);
                when(params.getRunAttemptCount()).thenReturn(DownloadService.SETTLEMENT_RUN_LIMIT);
            }
            var terminal = runRecoveredWorker(context, params);
            assertEquals("Unable to persist manifest failure", terminal.getOutputData().getString(DownloadService.ERROR));
            assertEquals(BundleStatus.ERROR, owner.getBundleInfo(id).getStatus());
            try (var work = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)) {
                work.when(() -> DownloadWorkerManager.hasUnfinishedRequest(app, id, version)).thenReturn(true, false);
                owner.reconcileInterruptedDownloadsOnLaunch();
                assertTrue(stored.contains(id + "_failure_settlement"));
                owner.reconcileInterruptedDownloadsOnLaunch();
                assertFalse(stored.contains(id + "_failure_settlement"));
                assertFalse(stored.contains(id + "_failure_settlement_count"));
                assertFalse(stored.contains(id + CapgoUpdater.MANIFEST_DEST_SUFFIX));
            }
        } finally {
            owner.shutdown(false);
            stored.edit().clear().commit();
        }
    }

    @Test
    public void recoveredDiskFailureReportsOnceAcrossLaunches() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        var owner = new CapgoUpdater(new Logger("test"));
        owner.appContext = context;
        owner.documentsDir = context.getFilesDir();
        owner.prefs = context.getSharedPreferences("diskRecovery", Context.MODE_PRIVATE);
        owner.statsUrl = "https://example.com/stats";
        String id = "diskfail01",
            dest = "capgo_manifest_" + id,
            version = "2.0.0";
        CapgoUpdater.configureStatsFlushForTests(null, false);
        try {
            assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(), "")));
            stageTestManifest(owner, id, dest);
            owner.recoveryFailureDetail = "insufficient_disk_space";
            assertTrue(owner.failRecoveredManifest(id, dest, version, false, false));
            owner.reconcileInterruptedDownloadsOnLaunch();
            owner.reconcileInterruptedDownloadsOnLaunch();
            assertEquals(List.of("insufficient_disk_space"), owner.pendingStatsActionsForTests());
            assertFalse(owner.prefs.contains("capgo_recovered_disk_" + id));
        } finally {
            owner.shutdown(false);
            owner.prefs.edit().clear().commit();
            CapgoUpdater.resetStatsFlushForTests();
        }
    }

    @Test
    public void recoveryRetrySettlesFailureBeforeAttemptingTransfer() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        var owner = new CapgoUpdater(new Logger("test"));
        owner.appContext = context;
        owner.documentsDir = context.getFilesDir();
        owner.prefs = context.getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
        String id = "settle0001",
            dest = "capgo_manifest_" + id,
            version = "2.0.0";
        UUID request = UUID.randomUUID();
        try {
            assertTrue(owner.saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(), "")));
            stageTestManifest(owner, id, dest);
            owner.prefs
                .edit()
                .putString(id + "_failure_settlement", request + ":" + dest)
                .commit();
            WorkerParameters params = mock(WorkerParameters.class);
            when(params.getId()).thenReturn(request);
            when(params.getInputData()).thenReturn(
                new Data.Builder()
                    .putString(DownloadService.ID, id)
                    .putString(DownloadService.VERSION, version)
                    .putString(DownloadService.FILEDEST, dest)
                    .putString(DownloadService.DOCDIR, context.getFilesDir().getAbsolutePath())
                    .putString(DataManager.MANIFEST_DIGEST, "missing")
                    .putBoolean(DownloadService.IS_MANIFEST, true)
                    .build()
            );
            var result = runRecoveredWorker(context, params);
            assertEquals("Recovered manifest failed", result.getOutputData().getString(DownloadService.ERROR));
            assertEquals(BundleStatus.ERROR, owner.getBundleInfo(id).getStatus());
            assertEquals(version, owner.prefs.getString("capgo_recovered_failure_" + id, null));
            assertFalse(owner.prefs.contains(id + "_failure_settlement"));
            assertFalse(owner.prefs.contains(id + CapgoUpdater.MANIFEST_DEST_SUFFIX));
        } finally {
            owner.shutdown(false);
        }
    }

    @Test
    public void survivingWorkerPublishesAfterShutdownCancellationFails() throws Exception {
        assertRestartedManifest("index.html", true, true, false);
    }

    @Test
    public void restartedManifestUsesPreviewContainerDefaultBelowNativeVersion() throws Exception {
        assertRestartedManifest("index.html", true, false, true);
    }

    private void assertRestartedManifest(String fileName, boolean launchable) throws Exception {
        assertRestartedManifest(fileName, launchable, false, false);
    }

    private void assertRestartedManifest(String fileName, boolean launchable, boolean failedCancellation, boolean allowPreview)
        throws Exception {
        Http3.resetForTest();
        DownloadService.setHttpsOnly(true);
        DownloadService.setLogger(new Logger("test"));
        Context context = RuntimeEnvironment.getApplication();
        File docs = context.getFilesDir();
        String id = "restart001";
        String dest = "capgo_manifest_restart001";
        CapgoUpdater registry = new CapgoUpdater(new Logger("test"));
        registry.documentsDir = docs;
        registry.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        registry.prefs = context.getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
        assertTrue(registry.saveBundleInfo(id, new BundleInfo(id, "5.0.0", BundleStatus.DOWNLOADING, new java.util.Date(), "")));
        stageTestManifest(registry, id, dest);
        File stale = new File(docs, dest + "/stale.js");
        Files.createDirectories(stale.getParentFile().toPath());
        Files.write(stale.toPath(), new byte[] { 1 });
        byte[] content = "recovered-after-restart".getBytes(StandardCharsets.UTF_8);
        String hash = CryptoCipher.calcChecksum(new ByteArrayInputStream(content));
        OkHttpClient originalClient = DownloadService.sharedClient;
        AtomicReference<List<Integer>> getTimeouts = new AtomicReference<>();
        OkHttpClient coldClient = originalClient
            .newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .addNetworkInterceptor((chain) -> {
                if ("GET".equals(chain.request().method())) {
                    getTimeouts.set(List.of(chain.connectTimeoutMillis(), chain.readTimeoutMillis(), chain.writeTimeoutMillis()));
                }
                return chain.proceed(chain.request());
            })
            .build();
        DownloadService.sharedClient = coldClient;
        AtomicReference<String> receivedUserAgent = new AtomicReference<>();
        AtomicReference<String> requestedRange = new AtomicReference<>();
        DataManager manager = DataManager.getInstance();
        try (
            org.mockito.MockedStatic<com.getcapacitor.CapConfig> configs = org.mockito.Mockito.mockStatic(com.getcapacitor.CapConfig.class);
            TestHttpServer server = new TestHttpServer((line, headers, out) -> {
                requestedRange.set(headers.get("range"));
                receivedUserAgent.set(headers.get("user-agent"));
                String hdr =
                    "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 5-" +
                    (content.length - 1) +
                    "/" +
                    content.length +
                    "\r\nContent-Length: " +
                    (content.length - 5) +
                    "\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write(content, 5, content.length - 5);
            })
        ) {
            com.getcapacitor.CapConfig cap = mock(com.getcapacitor.CapConfig.class);
            configs.when(() -> com.getcapacitor.CapConfig.loadDefault(context)).thenReturn(cap);
            PluginConfig config = mock(PluginConfig.class);
            when(cap.getPluginConfiguration("CapacitorUpdater")).thenReturn(config);
            when(config.getBoolean("httpsOnly", true)).thenReturn(false);
            when(config.getBoolean("http3", true)).thenReturn(false);
            when(config.getInt("responseTimeout", 20)).thenReturn(60);
            when(config.getBoolean("allowPreview", false)).thenReturn(allowPreview);
            when(config.getBoolean("builtinMinimum", false)).thenReturn(!allowPreview);
            when(
                config.getString(org.mockito.ArgumentMatchers.eq("version"), org.mockito.ArgumentMatchers.nullable(String.class))
            ).thenReturn(allowPreview ? "6.0.0" : "4.0.0");
            JSONArray manifest = new JSONArray(
                "[{\"file_name\":\"" + fileName + "\",\"file_hash\":\"" + hash + "\",\"download_url\":\"" + server.url() + "\"}]"
            );
            manager.setManifest(id, manifest);
            UUID retainedId = UUID.randomUUID();
            registry.appContext = context;
            String digest;
            if (failedCancellation) {
                digest = manager.persistManifest(context, id, retainedId, manager.captureManifest(id), "5.0.0");
                UUID sibling = UUID.randomUUID();
                assertEquals(digest, manager.prepareManifest(context, id, sibling, manager.captureManifest(id), "6.0.0", null, null));
                manager.markSubmitted(id, sibling);
                manager.markSubmitted(id, retainedId);
                try (var managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
                    WorkManager wm = mock(WorkManager.class);
                    managers.when(() -> WorkManager.getInstance(context)).thenReturn(wm);
                    when(wm.getWorkInfosForUniqueWorkLiveData("bundle_" + id + "_5.0.0")).thenReturn(new MutableLiveData<>());
                    androidx.work.Operation cancellation = mock(androidx.work.Operation.class);
                    ListenableFuture<androidx.work.Operation.State.SUCCESS> done = mock(ListenableFuture.class);
                    when(cancellation.getResult()).thenReturn(done);
                    when(wm.cancelWorkById(retainedId)).thenReturn(cancellation);
                    when(done.get()).thenThrow(new java.util.concurrent.ExecutionException(new IOException("rejected")));
                    Method observe = CapgoUpdater.class.getDeclaredMethod(
                        "observeWorkProgress",
                        Context.class,
                        String.class,
                        String.class,
                        boolean.class
                    );
                    observe.setAccessible(true);
                    observe.invoke(registry, context, id, "5.0.0", true);
                    org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                    registry.shutdown(true);
                    var callback = org.mockito.ArgumentCaptor.forClass(Runnable.class);
                    verify(done).addListener(callback.capture(), any());
                    callback.getValue().run();
                    assertEquals(BundleStatus.DOWNLOADING, registry.getBundleInfo(id).getStatus());
                    assertEquals(dest, registry.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null));
                    manager.rollbackEnqueue(id, sibling);
                    assertNotNull(manager.loadManifest(context, id, digest));
                    assertNull(manager.queuedManifest(id, digest, retainedId));
                }
            } else {
                digest = manager.persistManifest(context, id);
                manager.clearAllManifests(); // Process memory is gone, WorkManager inputs and app storage survive.
                assertThrows(IOException.class, () -> manager.loadManifest(context, id, "bad-digest"));
                assertNull(manager.loadManifest(context, "other-id", digest));
                try (org.mockito.MockedStatic<WorkManager> managers = org.mockito.Mockito.mockStatic(WorkManager.class)) {
                    WorkManager workManager = mock(WorkManager.class);
                    managers.when(() -> WorkManager.getInstance(context)).thenReturn(workManager);
                    WorkInfo queued = mock(WorkInfo.class);
                    when(queued.getState()).thenReturn(WorkInfo.State.ENQUEUED);
                    when(queued.getTags()).thenReturn(Set.of("capacitor_updater_download", id, "5.0.0"));
                    ListenableFuture<List<WorkInfo>> query = mock(ListenableFuture.class);
                    when(workManager.getWorkInfosForUniqueWork("bundle_" + id + "_5.0.0")).thenReturn(query);
                    when(query.get(any(Long.class), any(TimeUnit.class))).thenReturn(List.of(queued));
                    registry.reconcileInterruptedDownloadsOnLaunch();
                    assertEquals(BundleStatus.DOWNLOADING, registry.getBundleInfo(id).getStatus());
                    assertNotNull(manager.loadManifest(context, id, digest));
                    verify(workManager).getWorkInfosForUniqueWork("bundle_" + id + "_5.0.0");
                    when(workManager.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery("5.0.0"))).thenReturn(query);
                    when(queued.getId()).thenReturn(retainedId);
                    manager.setManifest(id, manifest);
                    var kept = mock(androidx.work.WorkContinuation.class);
                    when(workManager.beginUniqueWork(anyString(), any(), any(androidx.work.OneTimeWorkRequest.class))).thenReturn(kept);
                    stubKeptOwner(workManager, kept);
                    DownloadWorkerManager.enqueueDownload(
                        context,
                        "https://example.com/update",
                        id,
                        docs.getAbsolutePath(),
                        dest,
                        "5.0.0",
                        "",
                        "",
                        "",
                        true,
                        false,
                        "app",
                        "8",
                        true,
                        "store",
                        "",
                        "device",
                        "build",
                        "code",
                        "os",
                        "custom",
                        "channel"
                    );
                    assertFalse(CapacitorUpdaterPlugin.isInstanceLoaded());
                    assertTrue(HeadlessUpdateWorker.hasLiveDownloadOwner(registry, "5.0.0", id));
                    assertFalse(HeadlessUpdateWorker.hasLiveDownloadOwner(registry, "5.0.0", "another001"));
                }
            }
            // Process death after moving files but before committing PENDING.
            File leftover = new File(docs, "versions/" + id + "/old.js");
            Files.createDirectories(leftover.getParentFile().toPath());
            Files.write(leftover.toPath(), new byte[] { 1 });
            File cache = new File(context.getCacheDir(), "capgo_downloads");
            Files.createDirectories(cache.toPath());
            File transfer = DownloadService.newPlainTransfer(
                DownloadService.manifestPartialFile(cache, retainedId.toString(), hash, fileName)
            );
            Files.write(transfer.toPath(), Arrays.copyOf(content, 5));
            WorkerParameters params = mock(WorkerParameters.class);
            when(params.getId()).thenReturn(retainedId);
            when(params.getProgressUpdater()).thenReturn((app, work, progress) -> DownloadProgressTest.ProgressWrite.done());
            when(params.getInputData()).thenReturn(
                new Data.Builder()
                    .putString(DownloadService.APP_ID, "app.queued")
                    .putString(DownloadService.pluginVersion, "8.1.2")
                    .putString(DownloadService.VERSION_OS, "15")
                    .putBoolean(DownloadService.QUEUED_HTTPS_ONLY, false)
                    .putBoolean(DownloadService.HTTP3, true)
                    .putString(DownloadService.ID, id)
                    .putString(DownloadService.DOCDIR, docs.getAbsolutePath())
                    .putString(DownloadService.FILEDEST, dest)
                    .putString(DownloadService.VERSION, "5.0.0")
                    .putString(DownloadService.SESSIONKEY, "")
                    .putString(DownloadService.PUBLIC_KEY, "")
                    .putString(DownloadService.CHECKSUM, "")
                    .putLong(DownloadService.NATIVE_UPDATE_TIME, HeadlessUpdateWorker.getPackageInfo(context).lastUpdateTime)
                    .putString(DataManager.MANIFEST_DIGEST, digest)
                    .putBoolean(DownloadService.IS_MANIFEST, true)
                    .build()
            );
            if (failedCancellation) {
                Field field = DownloadService.class.getDeclaredField("ACTIVE_MANIFEST_PARTIALS");
                field.setAccessible(true);
                Set<File> active = (Set<File>) field.get(null);
                File partial = DownloadService.manifestPartialFile(cache, retainedId.toString(), hash, fileName);
                assertTrue(active.add(partial));
                try {
                    for (int attempt : new int[] { 0, DownloadService.MAX_ZIP_WORK_RETRIES, DownloadService.MAX_ZIP_WORK_RETRIES + 1 }) {
                        when(params.getRunAttemptCount()).thenReturn(attempt);
                        assertTrue(runRecoveredWorker(context, params) instanceof androidx.work.ListenableWorker.Result.Retry);
                        assertEquals(BundleStatus.DOWNLOADING, registry.getBundleInfo(id).getStatus());
                        assertNotNull(manager.loadManifest(context, id, digest));
                    }
                } finally {
                    active.remove(partial);
                }
            }
            androidx.work.ListenableWorker.Result result = runRecoveredWorker(context, params);
            assertEquals("bytes=5-", requestedRange.get());
            assertEquals("CapacitorUpdater/8.1.2 (app.queued) android/15", receivedUserAgent.get());
            assertEquals(List.of(60_000, 60_000, 60_000), getTimeouts.get());
            assertSame(coldClient, DownloadService.sharedClient);
            assertEquals(20_000, DownloadService.sharedClient.readTimeoutMillis());
            if (!launchable) {
                assertTrue(result instanceof androidx.work.ListenableWorker.Result.Failure);
                assertEquals(BundleStatus.ERROR, registry.getBundleInfo(id).getStatus());
                assertFalse(new File(docs, "versions/" + id).exists());
                assertFalse(registry.prefs.contains(id + "_manifest_publication"));
                assertFalse(registry.prefs.contains(id + CapgoUpdater.MANIFEST_DEST_SUFFIX));
                assertNull(manager.loadManifest(context, id, digest));
                assertNull(registry.getNextBundle());
                return;
            }
            assertEquals(
                result.getOutputData().getString(DownloadService.ERROR),
                androidx.work.ListenableWorker.Result.Success.class,
                result.getClass()
            );
            assertTrue(Http3.isEnabled());
            assertTrue(DownloadService.httpsOnly);
            registry.reconcileInterruptedDownloadsOnLaunch();
            assertEquals(BundleStatus.PENDING, registry.getBundleInfo(id).getStatus());
            assertTrue(registry.bundleExists(id));
            assertFalse(leftover.exists());
            assertNull(registry.getNextBundle());
            assertFalse(registry.prefs.contains(id + CapgoUpdater.MANIFEST_DEST_SUFFIX));
            assertFalse(registry.hasPendingDownloadFinalizationForBundleId(id));
            assertFalse(new File(docs, "versions/" + id + "/stale.js").exists());
            assertArrayEquals(content, Files.readAllBytes(new File(docs, "versions/" + id + "/index.html").toPath()));
            assertNull(manager.loadManifest(context, id, digest));

            // WorkManager may replay the same UUID after PENDING committed but before success was recorded.
            String successor = "restart002";
            assertTrue(
                registry.saveBundleInfo(successor, new BundleInfo(successor, "5.0.0", BundleStatus.DOWNLOADING, new java.util.Date(), ""))
            );
            stageTestManifest(registry, successor, "capgo_manifest_" + successor);
            manager.setManifest(successor, manifest);
            manager.persistManifest(context, successor);
            manager.clearManifest(successor);
            String published = registry.prefs.getString(id + "_info", null);
            requestedRange.set(null);
            manager.setManifest(id, manifest);
            assertEquals(digest, manager.persistManifest(context, id));
            manager.clearManifest(id);
            UUID peer = UUID.randomUUID();
            manager.setManifest(id, new JSONArray().put("peer"));
            String peerDigest = manager.persistManifest(context, id, peer, manager.captureManifest(id), "6.0.0");
            manager.markSubmitted(id, peer);
            assertTrue(runRecoveredWorker(context, params) instanceof androidx.work.ListenableWorker.Result.Success);
            assertNotNull(manager.queuedManifest(id, peerDigest, peer));
            assertNotNull(manager.loadManifest(context, id, peerDigest));
            manager.clearAllManifests();
            assertTrue(runRecoveredWorker(context, params, peer) instanceof androidx.work.ListenableWorker.Result.Success);
            assertNotNull(manager.loadManifest(context, id, peerDigest));
            // The bridge may be tearing down when WorkManager asks for the committed result.
            CapacitorUpdaterPlugin.instanceLoaded = true;
            try {
                assertNull(CapacitorUpdaterPlugin.currentPlugin());
                stageTestManifest(registry, id, dest);
                assertTrue(runRecoveredWorker(context, params) instanceof androidx.work.ListenableWorker.Result.Success);
                assertNull(manager.loadManifest(context, id, digest));
                assertFalse(registry.prefs.contains(id + CapgoUpdater.MANIFEST_DEST_SUFFIX));
                assertTrue(runRecoveredWorker(context, params) instanceof androidx.work.ListenableWorker.Result.Success);
            } finally {
                CapacitorUpdaterPlugin.registerLoadedPlugin(null);
            }
            assertNull(requestedRange.get());
            assertEquals(published, registry.prefs.getString(id + "_info", null));
            assertEquals(BundleStatus.DOWNLOADING, registry.getBundleInfo(successor).getStatus());
            assertNotNull(manager.loadManifest(context, successor, digest));
            manager.clearManifest(context, successor);
            assertArrayEquals(content, Files.readAllBytes(new File(docs, "versions/" + id + "/index.html").toPath()));

            UUID original = params.getId();
            when(params.getId()).thenReturn(UUID.randomUUID());
            assertTrue(runRecoveredWorker(context, params) instanceof androidx.work.ListenableWorker.Result.Failure);
            when(params.getId()).thenReturn(original);
            assertTrue(registry.saveBundleInfo(id, registry.getBundleInfo(id).setStatus(BundleStatus.SUCCESS)));
            assertTrue(runRecoveredWorker(context, params) instanceof androidx.work.ListenableWorker.Result.Success);
            assertEquals(BundleStatus.SUCCESS, registry.getBundleInfo(id).getStatus());
            File entryPoint = new File(docs, "versions/" + id + "/index.html");
            assertTrue(entryPoint.delete());
            assertTrue(runRecoveredWorker(context, params) instanceof androidx.work.ListenableWorker.Result.Failure);
            assertTrue(entryPoint.mkdir());
            assertTrue(runRecoveredWorker(context, params) instanceof androidx.work.ListenableWorker.Result.Failure);
        } finally {
            DownloadService.sharedClient = originalClient;
            Http3.resetForTest();
            manager.clearManifest(context, id);
        }
    }

    private DownloadService queuedTransferWorker(
        Context context,
        File docs,
        String id,
        String version,
        String dest,
        String url,
        byte[] content
    ) throws Exception {
        return queuedTransferWorker(context, docs, id, version, dest, url, content, false);
    }

    private DownloadService queuedTransferWorker(
        Context context,
        File docs,
        String id,
        String version,
        String dest,
        String url,
        byte[] content,
        boolean liveOnly
    ) throws Exception {
        UUID request = UUID.randomUUID();
        String hash = CryptoCipher.calcChecksum(new ByteArrayInputStream(content));
        JSONArray manifest = new JSONArray().put(
            new org.json.JSONObject().put("file_name", "index.html").put("file_hash", hash).put("download_url", url)
        );
        DataManager data = DataManager.getInstance();
        data.setManifest(id, manifest);
        Data.Builder inputs = new Data.Builder();
        Context storage = context;
        if (liveOnly) {
            storage = mock(Context.class);
            when(storage.getNoBackupFilesDir()).thenReturn(temporary.newFile());
        }
        String digest = data.prepareManifest(storage, id, request, data.captureManifest(id), version, manifest, inputs);
        assertEquals(liveOnly, inputs.build().getBoolean(DataManager.LIVE_ONLY, false));
        data.markSubmitted(id, request);
        WorkerParameters params = mock(WorkerParameters.class);
        when(params.getId()).thenReturn(request);
        when(params.getProgressUpdater()).thenReturn((app, work, progress) -> DownloadProgressTest.ProgressWrite.done());
        when(params.getInputData()).thenReturn(
            inputs
                .putString(DownloadService.ID, id)
                .putString(DownloadService.DOCDIR, docs.getAbsolutePath())
                .putString(DownloadService.FILEDEST, dest)
                .putString(DownloadService.VERSION, version)
                .putString(DownloadService.SESSIONKEY, "")
                .putString(DownloadService.PUBLIC_KEY, "")
                .putString(DownloadService.CHECKSUM, "")
                .putString(DataManager.MANIFEST_DIGEST, digest)
                .putBoolean(DownloadService.IS_MANIFEST, true)
                .build()
        );
        return new DownloadService(context, params);
    }

    @Test
    public void sharedBundleIdDoesNotStealLiveTransfer() throws Exception {
        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(new Logger("test"));
        Context context = RuntimeEnvironment.getApplication();
        File docs = temporary.newFolder("two-workers");
        File cache = new File(context.getCacheDir(), "capgo_downloads");
        String id = "shared-id";
        byte[] first = new byte[DownloadService.MANIFEST_INLINE_MAX_BYTES + 1];
        new java.util.Random(27).nextBytes(first);
        byte[] second = "second version".getBytes(StandardCharsets.UTF_8);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (
            TestHttpServer slow = new TestHttpServer((line, headers, out) -> {
                out.write(
                    ("HTTP/1.1 200 OK\r\nContent-Length: " + first.length + "\r\nConnection: close\r\n\r\n").getBytes(
                        StandardCharsets.US_ASCII
                    )
                );
                out.write(first, 0, first.length - 1);
                out.flush();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("second download stalled");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
                out.write(first[first.length - 1]);
            });
            TestHttpServer fast = new TestHttpServer((line, headers, out) -> {
                out.write(
                    ("HTTP/1.1 200 OK\r\nContent-Length: " + second.length + "\r\nConnection: close\r\n\r\n").getBytes(
                        StandardCharsets.US_ASCII
                    )
                );
                out.write(second);
            })
        ) {
            var a = queuedTransferWorker(context, docs, id, "1.0", "capgo_manifest_first00001", slow.url(), first);
            var b = queuedTransferWorker(context, docs, id, "2.0", "capgo_manifest_other00001", fast.url(), second);
            var result = executor.submit(a::doWork);
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                String prefix = "partial_" + CryptoCipher.shortPathKey(a.getId().toString()) + "_";
                File[] open;
                do {
                    open = cache.listFiles(
                        (file) -> file.getName().startsWith(prefix) && file.getName().contains(".tmp.fresh-") && file.length() > 0
                    );
                    if (open != null && open.length > 0) break;
                    Thread.sleep(5);
                } while (!result.isDone() && System.nanoTime() < deadline);
                assertTrue("first transfer should be open", open != null && open.length == 1);
                assertTrue(b.doWork() instanceof androidx.work.ListenableWorker.Result.Success);
                assertArrayEquals(second, Files.readAllBytes(new File(docs, "capgo_manifest_other00001/index.html").toPath()));
                assertTrue("second worker moved the live transfer", open[0].isFile());
                DownloadService.recoverPlainTransfers(cache, a.getId().toString());
                assertTrue("a retry moved its still-active transfer", open[0].isFile());
            } finally {
                release.countDown();
            }
            assertTrue(result.get(5, TimeUnit.SECONDS) instanceof androidx.work.ListenableWorker.Result.Success);
            assertArrayEquals(first, Files.readAllBytes(new File(docs, "capgo_manifest_first00001/index.html").toPath()));
        } finally {
            release.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
            DataManager.getInstance().clearManifest(context, id);
            DownloadService.setHttpsOnly(true);
        }
    }

    @Test
    public void manifestRemainsInDataManagerAfterDoWorkUntilObserverHandlesTerminalState() throws Exception {
        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(new Logger("test"));
        Context appContext = RuntimeEnvironment.getApplication();
        File docs = temporary.newFolder("docs-manifest-keep");
        String id = "mkeep00001";
        String dest = "capgo_manifest_keep01";
        byte[] content = "hello-manifest".getBytes(StandardCharsets.UTF_8);
        String hash = CryptoCipher.calcChecksum(new ByteArrayInputStream(content));

        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                String hdr = "HTTP/1.1 200 OK\r\nContent-Length: " + content.length + "\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write(content);
            })
        ) {
            JSONArray manifest = new JSONArray(
                "[{\"file_name\":\"index.html\",\"file_hash\":\"" + hash + "\",\"download_url\":\"" + server.url() + "\"}]"
            );
            DataManager.getInstance().setManifest(id, manifest);

            WorkerParameters params = mock(WorkerParameters.class);
            when(params.getId()).thenReturn(UUID.randomUUID());
            when(params.getProgressUpdater()).thenReturn((app, work, progress) -> DownloadProgressTest.ProgressWrite.done());
            when(params.getInputData()).thenReturn(
                new Data.Builder()
                    .putString(DownloadService.ID, id)
                    .putString(DownloadService.DOCDIR, docs.getAbsolutePath())
                    .putString(DownloadService.FILEDEST, dest)
                    .putString(DownloadService.VERSION, "5.0.0")
                    .putString(DownloadService.SESSIONKEY, "")
                    .putString(DownloadService.CHECKSUM, "")
                    .putString(DownloadService.PUBLIC_KEY, "")
                    .putBoolean(DownloadService.IS_MANIFEST, true)
                    .putBoolean(DownloadService.HTTP3, false)
                    .build()
            );
            DownloadService worker = new DownloadService(appContext, params);
            androidx.work.ListenableWorker.Result workResult = worker.doWork();
            assertEquals(
                "doWork failed: " + workResult.getOutputData().getString(DownloadService.ERROR),
                androidx.work.ListenableWorker.Result.Success.class,
                workResult.getClass()
            );
            assertSame(
                "Manifest must stay in DataManager until CapgoUpdater observes terminal WorkManager state",
                manifest,
                DataManager.getInstance().getManifest(id)
            );

            // Now CapgoUpdater observes SUCCEEDED and clears the manifest
            CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
            updater.appContext = appContext;
            updater.documentsDir = docs;
            updater.prefs = appContext.getSharedPreferences("manifest-keep-prefs", Context.MODE_PRIVATE);
            updater.prefs.edit().clear().commit();
            updater.editor = updater.prefs.edit();
            updater.saveBundleInfo(id, new BundleInfo(id, "5.0.0", BundleStatus.DOWNLOADING, new Date(), ""));
            Field ioField = CapgoUpdater.class.getDeclaredField("io");
            ioField.setAccessible(true);
            ioField.set(
                updater,
                new java.util.concurrent.AbstractExecutorService() {
                    @Override
                    public void shutdown() {}

                    @Override
                    public List<Runnable> shutdownNow() {
                        return Collections.emptyList();
                    }

                    @Override
                    public boolean isShutdown() {
                        return false;
                    }

                    @Override
                    public boolean isTerminated() {
                        return false;
                    }

                    @Override
                    public boolean awaitTermination(long timeout, TimeUnit unit) {
                        return true;
                    }

                    @Override
                    public void execute(Runnable command) {
                        command.run();
                    }
                }
            );

            MutableLiveData<List<WorkInfo>> liveData = new MutableLiveData<>();
            WorkManager mockWm = mock(WorkManager.class);
            when(mockWm.getWorkInfosForUniqueWorkLiveData("bundle_" + id + "_5.0.0")).thenReturn(liveData);
            Method observe = CapgoUpdater.class.getDeclaredMethod(
                "observeWorkProgress",
                Context.class,
                String.class,
                String.class,
                boolean.class,
                CapgoUpdater.BackgroundDownloadContext.class
            );
            observe.setAccessible(true);

            Field futuresField = CapgoUpdater.class.getDeclaredField("downloadFutures");
            futuresField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, CompletableFuture<BundleInfo>> futures = (Map<String, CompletableFuture<BundleInfo>>) futuresField.get(updater);
            CompletableFuture<BundleInfo> done = new CompletableFuture<>();
            futures.put(id, done);

            try (
                org.mockito.MockedStatic<WorkManager> wmStatic = org.mockito.Mockito.mockStatic(WorkManager.class);
                org.mockito.MockedStatic<DownloadWorkerManager> dwmStatic = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)
            ) {
                wmStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(mockWm);
                observe.invoke(updater, appContext, id, "5.0.0", false, null);
                org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

                WorkInfo succeededInfo = mock(WorkInfo.class);
                UUID workerId = params.getId();
                when(succeededInfo.getId()).thenReturn(workerId);
                when(succeededInfo.getState()).thenReturn(WorkInfo.State.SUCCEEDED);
                when(succeededInfo.getProgress()).thenReturn(Data.EMPTY);
                when(succeededInfo.getOutputData()).thenReturn(workResult.getOutputData());
                liveData.setValue(Collections.singletonList(succeededInfo));

                BundleInfo finalized = done.get(5, TimeUnit.SECONDS);
                assertEquals(BundleStatus.PENDING, finalized.getStatus());
                assertNull("CapgoUpdater observer must clear manifest on SUCCEEDED", DataManager.getInstance().getManifest(id));
            } finally {
                updater.shutdown(false);
            }
        }
    }

    @Test
    public void shutdownCancelsInFlightObservedDownloadAndMarksRecoverableError() throws Exception {
        assertObserverShutdown(false, false);
    }

    @Test
    public void shutdownRetiresStalePinWithoutCancellingReplacement() throws Exception {
        assertObserverShutdown(true, false);
    }

    @Test
    public void shutdownKeepsLiveOnlyOwnerWhenCancellationRejected() throws Exception {
        assertObserverShutdown(false, true);
    }

    @Test
    public void liveOnlyCancellationLeavesReplacementStagingAndChargeAlone() throws Exception {
        assertObserverShutdown(true, true);
    }

    @Test
    public void liveOnlyCancellationPreservesPublishedOrDeletedRows() throws Exception {
        assertObserverShutdown(false, true, BundleStatus.PENDING);
        assertObserverShutdown(false, true, BundleStatus.DELETED);
    }

    @Test
    public void liveOnlyCancellationRetiresRemovedRow() throws Exception {
        assertObserverShutdown(false, true, null);
    }

    @Test
    public void liveOnlyCancellationSettlesDuringVersionClaim() throws Exception {
        Field field = DownloadWorkerManager.class.getDeclaredField("cancelling");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<String> claims = (Set<String>) field.get(null);
        CapgoUpdater.deleteLock.lock();
        try {
            assertTrue(claims.add("headls0001"));
        } finally {
            CapgoUpdater.deleteLock.unlock();
        }
        try {
            assertObserverShutdown(false, true);
        } finally {
            CapgoUpdater.deleteLock.lock();
            try {
                claims.remove("headls0001");
            } finally {
                CapgoUpdater.deleteLock.unlock();
            }
        }
    }

    private void assertObserverShutdown(boolean replaced, boolean liveOnly) throws Exception {
        assertObserverShutdown(replaced, liveOnly, BundleStatus.DOWNLOADING);
    }

    private void assertObserverShutdown(boolean replaced, boolean liveOnly, BundleStatus status) throws Exception {
        Context appContext = RuntimeEnvironment.getApplication();
        File docs = temporary.newFolder("docs-shutdown-cancel-" + status);
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.appContext = appContext;
        updater.documentsDir = docs;
        updater.prefs = appContext.getSharedPreferences("shutdown-cancel-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();

        String id = "headls0001";
        updater.saveBundleInfo(id, new BundleInfo(id, "3.0.0", BundleStatus.DOWNLOADING, new Date(), ""));
        DataManager.getInstance().setManifest(id, new JSONArray("[{\"file_name\":\"index.html\"}]"));
        updater.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
        stageTestManifest(updater, id, "capgo_manifest_" + id);
        UUID submittedId = UUID.randomUUID();
        String digest = null;
        if (liveOnly) {
            Context unavailable = mock(Context.class);
            when(unavailable.getNoBackupFilesDir()).thenReturn(temporary.newFile());
            DataManager data = DataManager.getInstance();
            digest = data.prepareManifest(
                unavailable,
                id,
                submittedId,
                data.captureManifest(id),
                "3.0.0",
                data.getManifest(id),
                new Data.Builder()
            );
            data.markSubmitted(id, submittedId);
        } else submitStagedManifest(appContext, id, "3.0.0", submittedId);

        MutableLiveData<List<WorkInfo>> liveData = new MutableLiveData<>();
        WorkManager mockWm = mock(WorkManager.class);
        when(mockWm.getWorkInfosForUniqueWorkLiveData("bundle_" + id + "_3.0.0")).thenReturn(liveData);

        Method observe = CapgoUpdater.class.getDeclaredMethod(
            "observeWorkProgress",
            Context.class,
            String.class,
            String.class,
            boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class
        );
        observe.setAccessible(true);

        try (org.mockito.MockedStatic<WorkManager> wmStatic = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            wmStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(mockWm);
            androidx.work.Operation cancellation = mock(androidx.work.Operation.class);
            ListenableFuture<androidx.work.Operation.State.SUCCESS> done = mock(ListenableFuture.class);
            when(cancellation.getResult()).thenReturn(done);
            when(mockWm.cancelWorkById(submittedId)).thenReturn(cancellation);
            Field field = CapgoUpdater.class.getDeclaredField("downloadFutures");
            field.setAccessible(true);
            Map<String, CompletableFuture<BundleInfo>> waiters = (Map<String, CompletableFuture<BundleInfo>>) field.get(updater);
            CompletableFuture<BundleInfo> originalWaiter = new CompletableFuture<>();
            if (replaced) waiters.put(id, originalWaiter);
            observe.invoke(updater, appContext, id, "3.0.0", true, null);
            org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

            assertTrue(updater.hasPendingDownloadFinalizationForBundleId(id));
            if (liveOnly) {
                DataManager data = DataManager.getInstance();
                try {
                    org.mockito.Mockito.doThrow(new IllegalStateException("rejected")).when(mockWm).cancelWorkById(submittedId);
                    updater.shutdown(true);
                    verify(mockWm).cancelWorkById(submittedId);
                    org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                    assertTrue(liveData.hasObservers());
                    assertTrue(updater.hasPendingDownloadFinalizationForBundleId(id));
                    assertNotNull(data.queuedManifest(id, digest, submittedId));
                    assertEquals(BundleStatus.DOWNLOADING, updater.getBundleInfo(id).getStatus());
                    if (status != null && status != BundleStatus.DOWNLOADING) assertTrue(
                        updater.saveBundleInfo(id, new BundleInfo(id, "3.0.0", status, new Date(), ""))
                    );
                    File staging = new File(docs, "capgo_manifest_" + id);
                    assertTrue(staging.mkdirs());
                    assertEquals(CapgoUpdater.RETRY_CHARGED, updater.chargeIncompleteDownloadRetry("3.0.0", true));
                    updater.bindChargedRetryAttempt("3.0.0", id);
                    assertEquals(id, updater.pendingRetryChargeAttempt("3.0.0"));
                    WorkInfo cancelled = mock(WorkInfo.class);
                    when(cancelled.getId()).thenReturn(submittedId);
                    when(cancelled.getState()).thenReturn(WorkInfo.State.CANCELLED);
                    when(cancelled.getProgress()).thenReturn(Data.EMPTY);
                    Field ioField = CapgoUpdater.class.getDeclaredField("io");
                    ioField.setAccessible(true);
                    var io = (java.util.concurrent.ExecutorService) ioField.get(updater);
                    var release = new java.util.concurrent.CountDownLatch(1);
                    var blocked = io.submit(() -> release.await(5, TimeUnit.SECONDS));
                    File replacement = new File(docs, "capgo_manifest_replace001");
                    try {
                        liveData.setValue(List.of(cancelled));
                        org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                        assertFalse(liveData.hasObservers());
                        if (status == null) assertTrue(updater.saveBundleInfo(id, null));
                        else assertEquals(status, updater.getBundleInfo(id).getStatus());
                        assertTrue(updater.hasPendingRetryCharge("3.0.0"));
                        if (replaced) {
                            assertTrue(replacement.mkdirs());
                            stageTestManifest(updater, id, replacement.getName());
                        }
                    } finally {
                        release.countDown();
                    }
                    assertTrue(blocked.get(3, TimeUnit.SECONDS));
                    io.submit(() -> {}).get(3, TimeUnit.SECONDS);
                    assertFalse(data.hasManifestRequest(id, submittedId));
                    assertFalse(updater.hasPendingDownloadFinalizationForBundleId(id));
                    if (replaced) {
                        assertTrue(originalWaiter.isCancelled());
                        assertNotSame(originalWaiter, waiters.get(id));
                        assertTrue(replacement.isDirectory());
                        assertEquals(replacement.getName(), updater.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null));
                        assertEquals(id, updater.pendingRetryChargeAttempt("3.0.0"));
                        assertEquals(BundleStatus.DOWNLOADING, updater.getBundleInfo(id).getStatus());
                        return;
                    }
                    assertFalse(updater.hasPendingRetryCharge("3.0.0"));
                    assertEquals(1, updater.incompleteDownloadRetryCount("3.0.0"));
                    assertFalse(staging.exists());
                    assertNull(updater.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null));
                    if (status == null) assertFalse(updater.hasStoredBundleInfoForRetry(id));
                    else assertEquals(
                        status == BundleStatus.DOWNLOADING ? BundleStatus.ERROR : status,
                        updater.getBundleInfo(id).getStatus()
                    );
                } finally {
                    data.clearManifest(appContext, id);
                }
                return;
            }
            if (replaced) {
                WorkInfo original = mock(WorkInfo.class);
                when(original.getId()).thenReturn(submittedId);
                when(original.getState()).thenReturn(WorkInfo.State.RUNNING);
                when(original.getProgress()).thenReturn(Data.EMPTY);
                liveData.setValue(List.of(original));
                DataManager data = DataManager.getInstance();
                data.retireObservedManifest(id, "3.0.0", submittedId);
                UUID replacement = UUID.randomUUID();
                try {
                    data.setManifest(id, new JSONArray().put("replacement"));
                    submitStagedManifest(appContext, id, "3.0.0", replacement);
                    CompletableFuture<BundleInfo> replacementWaiter = new CompletableFuture<>();
                    waiters.put(id, replacementWaiter);
                    updater.shutdown(true);
                    assertFalse(replacementWaiter.isDone());
                    assertSame(replacementWaiter, waiters.get(id));
                    assertTrue(originalWaiter.isCancelled());
                    org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                    assertFalse(liveData.hasObservers());
                    assertFalse(updater.hasPendingDownloadFinalizationForBundleId(id));
                    verify(mockWm, org.mockito.Mockito.never()).cancelUniqueWork(anyString());
                    verify(mockWm, org.mockito.Mockito.never()).cancelWorkById(any());
                    assertEquals(BundleStatus.DOWNLOADING, updater.getBundleInfo(id).getStatus());
                    assertEquals("capgo_manifest_" + id, updater.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null));
                    assertTrue(data.reserveManifestPublication(id, replacement));
                } finally {
                    data.clearManifest(appContext, id);
                }
                return;
            }
            updater.shutdown(true);

            verify(mockWm).cancelWorkById(submittedId);
            var callback = org.mockito.ArgumentCaptor.forClass(Runnable.class);
            verify(done).addListener(callback.capture(), any());
            assertEquals(BundleStatus.DOWNLOADING, updater.getBundleInfo(id).getStatus());
            assertEquals("capgo_manifest_" + id, updater.prefs.getString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, null));
            ListenableFuture<List<WorkInfo>> remaining = mock(ListenableFuture.class);
            when(mockWm.getWorkInfos(WorkManagerActiveQueryAndDataManagerTest.unfinishedTagQuery(id))).thenReturn(remaining);
            when(remaining.get()).thenReturn(List.of());
            org.mockito.Mockito.doAnswer((inv) -> {
                inv.<Runnable>getArgument(0).run();
                return null;
            })
                .when(remaining)
                .addListener(any(), any());
            assertTrue(DataManager.hasSnapshot(appContext, id));
            callback.getValue().run();
            assertNull(DataManager.getInstance().getManifest(id));
            assertFalse(DataManager.hasSnapshot(appContext, id));
            assertFalse(updater.hasPendingDownloadFinalizationForBundleId(id));
            assertEquals(BundleStatus.ERROR, updater.getBundleInfo(id).getStatus());
            assertTrue(updater.isInterruptedDownloadBundle(id));
        }
    }

    @Test
    public void manualDownloadTimeoutCoordinatesWithFinalizationInBothRaceDirections() throws Exception {
        Context appContext = RuntimeEnvironment.getApplication();
        File docs = temporary.newFolder("docs-timeout-race");
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.appContext = appContext;
        updater.documentsDir = docs;
        updater.prefs = appContext.getSharedPreferences("timeout-race-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();
        updater.builtinMinimum = false;
        updater.downloadFutureTimeoutMs = 80L;

        // Race 1 (ZIP): Timeout expires BEFORE finishDownload commits -> ERROR preserved, finishDownload aborts publication
        File zipFile = new File(docs, "late.zip");
        writeSimpleZip(zipFile, "index.html", "late-zip");
        String zipChecksum = CryptoCipher.calcChecksum(zipFile);

        String timedOutId = "raceOut001";
        updater.saveBundleInfo(timedOutId, new BundleInfo(timedOutId, "4.0.0", BundleStatus.DOWNLOADING, new Date(), ""));

        Method awaitManual = CapgoUpdater.class.getDeclaredMethod(
            "awaitManualDownload",
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            JSONArray.class
        );
        awaitManual.setAccessible(true);

        Method finishMethod = CapgoUpdater.class.getDeclaredMethod(
            "finishDownload",
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            Boolean.class,
            Boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class,
            Class.forName("ee.forgr.capacitor_updater.CapgoUpdater$DownloadFinalization")
        );
        finishMethod.setAccessible(true);

        Field finMapField = CapgoUpdater.class.getDeclaredField("downloadFinalizations");
        finMapField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<File, Set<Object>> finMap = (Map<File, Set<Object>>) finMapField.get(null);

        MutableLiveData<List<WorkInfo>> liveData1 = new MutableLiveData<>();
        WorkManager mockWm = mock(WorkManager.class);
        when(mockWm.getWorkInfosForUniqueWorkLiveData(anyString())).thenReturn(liveData1);

        try (
            org.mockito.MockedStatic<WorkManager> wmStatic = org.mockito.Mockito.mockStatic(WorkManager.class);
            org.mockito.MockedStatic<DownloadWorkerManager> dwmStatic = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)
        ) {
            wmStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(mockWm);
            AtomicReference<Object> capturedFinalization = new AtomicReference<>();
            dwmStatic
                .when(() ->
                    DownloadWorkerManager.enqueueDownload(
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        anyBoolean(),
                        anyBoolean(),
                        any(),
                        any(),
                        anyBoolean(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        anyBoolean(),
                        org.mockito.ArgumentMatchers.anyLong(),
                        any(),
                        any(),
                        any(),
                        anyBoolean()
                    )
                )
                .thenAnswer((inv) -> {
                    MockDownloadSubmission.observe(inv);
                    String bid = inv.getArgument(2);
                    File bundleDir = new File(new File(docs, "versions"), bid).getCanonicalFile();
                    Set<Object> set = finMap.get(bundleDir);
                    if (set != null && !set.isEmpty()) {
                        capturedFinalization.set(set.iterator().next());
                    }
                    return null;
                });

            InvocationTargetException timeoutEx = assertThrows(InvocationTargetException.class, () ->
                awaitManual.invoke(updater, timedOutId, "https://example.com/late.zip", "late.zip", "4.0.0", "", zipChecksum, null)
            );
            assertTrue(timeoutEx.getCause().getMessage().contains("Timed out waiting for download"));
            // Error persistence is deferred onto the I/O executor so the deadline-bound waiter never blocks on commit().
            final long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
            while (updater.getBundleInfo(timedOutId).getStatus() != BundleStatus.ERROR && System.nanoTime() < waitDeadline) {
                Thread.sleep(10L);
            }
            assertEquals(BundleStatus.ERROR, updater.getBundleInfo(timedOutId).getStatus());
            assertNotNull(capturedFinalization.get());

            // Now late finishDownload runs after timeout won: must abort without overwriting ERROR with PENDING
            Boolean published = (Boolean) finishMethod.invoke(
                updater,
                timedOutId,
                "late.zip",
                "4.0.0",
                "",
                zipChecksum,
                false,
                false,
                null,
                capturedFinalization.get()
            );
            assertFalse("Late finalization after timeout must abort publication", published);
            assertEquals(BundleStatus.ERROR, updater.getBundleInfo(timedOutId).getStatus());
            assertFalse("Timed-out bundle directory must not be left published", new File(new File(docs, "versions"), timedOutId).exists());

            // Race 2 (Manifest): finishDownload commits PENDING BEFORE timeout expires; controllable future records
            // timed get(timeout, unit) calls and verifies timeout recovery reads committed PENDING with NO second timed wait.
            CapgoUpdater spyUpdater = spy(updater);
            spyUpdater.downloadFutureTimeoutMs = 0L;
            String wonId = "raceWin002";
            spyUpdater.saveBundleInfo(wonId, new BundleInfo(wonId, "4.1.0", BundleStatus.DOWNLOADING, new Date(), ""));
            File manifestStaging = new File(docs, "capgo_manifest_racewin");
            assertTrue(manifestStaging.mkdirs());
            Files.write(new File(manifestStaging, "index.html").toPath(), "manifest-ok".getBytes(java.nio.charset.StandardCharsets.UTF_8));

            AtomicBoolean postTimeoutBranchRan = new AtomicBoolean(false);
            AtomicInteger timedGetCalls = new AtomicInteger(0);
            CompletableFuture<BundleInfo> controllableFuture = new CompletableFuture<BundleInfo>() {
                @Override
                public BundleInfo get(long timeout, TimeUnit unit) throws TimeoutException {
                    timedGetCalls.incrementAndGet();
                    throw new TimeoutException("simulated single-deadline expiry");
                }
            };
            doReturn(controllableFuture).when(spyUpdater).newDownloadFuture();
            org.mockito.Mockito.doAnswer((inv) -> {
                postTimeoutBranchRan.set(true);
                return inv.callRealMethod();
            })
                .when(spyUpdater)
                .readCommittedBundleInfo(org.mockito.ArgumentMatchers.eq(wonId), any(), any(), anyBoolean());

            dwmStatic
                .when(() ->
                    DownloadWorkerManager.enqueueDownload(
                        any(),
                        any(),
                        org.mockito.ArgumentMatchers.eq(wonId),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        anyBoolean(),
                        anyBoolean(),
                        any(),
                        any(),
                        anyBoolean(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        anyBoolean(),
                        org.mockito.ArgumentMatchers.anyLong(),
                        any(),
                        any(),
                        any(),
                        anyBoolean()
                    )
                )
                .thenAnswer((inv) -> {
                    MockDownloadSubmission.observe(inv);
                    File bundleDir = new File(new File(docs, "versions"), wonId).getCanonicalFile();
                    Object fin = finMap.get(bundleDir).iterator().next();
                    // Commit PENDING synchronously while leaving controllableFuture uncompleted so deadline expires.
                    Boolean ok = (Boolean) finishMethod.invoke(
                        spyUpdater,
                        wonId,
                        manifestStaging.getName(),
                        "4.1.0",
                        "",
                        "",
                        false,
                        true,
                        null,
                        fin
                    );
                    assertTrue(ok);
                    return null;
                });

            BundleInfo result = (BundleInfo) awaitManual.invoke(
                spyUpdater,
                wonId,
                "https://example.com/update",
                manifestStaging.getName(),
                "4.1.0",
                "",
                "",
                new JSONArray(
                    "[{\"file_name\":\"index.html\",\"file_hash\":\"" +
                        "a".repeat(64) +
                        "\",\"download_url\":\"https://example.com/index.html\"}]"
                )
            );
            assertTrue("Post-timeout finalizer-wins branch must have executed", postTimeoutBranchRan.get());
            assertEquals("Timeout recovery must not make a second timed wait after deadline expiry", 1, timedGetCalls.get());
            assertNotNull(result);
            assertEquals(BundleStatus.PENDING, result.getStatus());
            assertEquals(BundleStatus.PENDING, spyUpdater.getBundleInfo(wonId).getStatus());
            dwmStatic.verify(
                () -> DownloadWorkerManager.cancelBundleDownload(any(), org.mockito.ArgumentMatchers.eq(wonId), any()),
                times(0)
            );

            // Restore real future factory for Race 3
            org.mockito.Mockito.doCallRealMethod().when(spyUpdater).newDownloadFuture();

            // Race 3 (Interrupt AFTER publication): InterruptedException must return committed PENDING bundle without overwriting it
            String intWonId = "raceInt003";
            spyUpdater.downloadFutureTimeoutMs = 5_000L;
            spyUpdater.saveBundleInfo(intWonId, new BundleInfo(intWonId, "4.2.0", BundleStatus.DOWNLOADING, new Date(), ""));
            File manifestStagingInt = new File(docs, "capgo_manifest_raceint");
            assertTrue(manifestStagingInt.mkdirs());
            Files.write(
                new File(manifestStagingInt, "index.html").toPath(),
                "manifest-int-ok".getBytes(java.nio.charset.StandardCharsets.UTF_8)
            );

            dwmStatic
                .when(() ->
                    DownloadWorkerManager.enqueueDownload(
                        any(),
                        any(),
                        org.mockito.ArgumentMatchers.eq(intWonId),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        anyBoolean(),
                        anyBoolean(),
                        any(),
                        any(),
                        anyBoolean(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        anyBoolean(),
                        org.mockito.ArgumentMatchers.anyLong(),
                        any(),
                        any(),
                        any(),
                        anyBoolean()
                    )
                )
                .thenAnswer((inv) -> {
                    MockDownloadSubmission.observe(inv);
                    File bundleDir = new File(new File(docs, "versions"), intWonId).getCanonicalFile();
                    Object fin = finMap.get(bundleDir).iterator().next();
                    Boolean ok = (Boolean) finishMethod.invoke(
                        spyUpdater,
                        intWonId,
                        manifestStagingInt.getName(),
                        "4.2.0",
                        "",
                        "",
                        false,
                        true,
                        null,
                        fin
                    );
                    assertTrue(ok);
                    Thread.currentThread().interrupt();
                    return null;
                });

            try {
                BundleInfo intResult = (BundleInfo) awaitManual.invoke(
                    spyUpdater,
                    intWonId,
                    "https://example.com/update",
                    manifestStagingInt.getName(),
                    "4.2.0",
                    "",
                    "",
                    new JSONArray(
                        "[{\"file_name\":\"index.html\",\"file_hash\":\"" +
                            "a".repeat(64) +
                            "\",\"download_url\":\"https://example.com/index.html\"}]"
                    )
                );
                assertNotNull(intResult);
                assertEquals(BundleStatus.PENDING, intResult.getStatus());
                assertEquals(BundleStatus.PENDING, spyUpdater.getBundleInfo(intWonId).getStatus());
                assertTrue("Caller interrupt flag must be preserved", Thread.currentThread().isInterrupted());
                dwmStatic.verify(
                    () -> DownloadWorkerManager.cancelBundleDownload(any(), org.mockito.ArgumentMatchers.eq(intWonId), any()),
                    times(0)
                );
            } finally {
                Thread.interrupted();
            }

            // A cold worker may still recover before cancellation or the deferred ERROR write reaches disk.
            org.mockito.Mockito.doNothing().when(spyUpdater).sendStats("download_fail", "4.3.0");
            org.mockito.Mockito.doNothing().when(spyUpdater).sendStats("download_fail", "4.3.1");
            boolean originalPreview = spyUpdater.previewSession;
            try {
                for (String id : List.of("raceInt004", "raceOut005", "preview006", "preview007", "finalInt08", "finalOut09")) {
                    boolean finalized = id.startsWith("final");
                    Field decisions = CapgoUpdater.class.getDeclaredField("downloadTerminalDecisions");
                    decisions.setAccessible(true);
                    var byId = (Map<String, AtomicReference<CapgoUpdater.DownloadTerminalDecision>>) decisions.get(spyUpdater);
                    boolean interrupted = id.equals("raceInt004") || id.equals("preview006") || id.equals("finalInt08");
                    spyUpdater.previewSession = id.startsWith("preview");
                    String version = interrupted ? "4.3.1" : "4.3.0";
                    assertTrue(spyUpdater.saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(), "")));
                    CompletableFuture<BundleInfo> wait = new CompletableFuture<>() {
                        @Override
                        public BundleInfo get(long timeout, TimeUnit unit) throws TimeoutException, InterruptedException {
                            if (finalized) byId.get(id).set(CapgoUpdater.DownloadTerminalDecision.FINALIZED);
                            if (interrupted) throw new InterruptedException();
                            throw new TimeoutException();
                        }
                    };
                    if (!spyUpdater.previewSession) {
                        dwmStatic
                            .when(() -> DownloadWorkerManager.cancelBundleDownload(any(), org.mockito.ArgumentMatchers.eq(id), any()))
                            .thenThrow(new IllegalStateException("cancellation rejected"));
                    }
                    doReturn(wait).when(spyUpdater).newDownloadFuture();
                    try {
                        InvocationTargetException failure = assertThrows(InvocationTargetException.class, () ->
                            awaitManual.invoke(
                                spyUpdater,
                                id,
                                "https://example.com/update",
                                spyUpdater.manifestStagingDest(),
                                version,
                                "",
                                "",
                                new JSONArray().put("file")
                            )
                        );
                        assertTrue(failure.getCause() instanceof IOException);
                        assertEquals(!spyUpdater.previewSession, failure.getCause() instanceof CapgoUpdater.UnconfirmedDownloadException);
                        assertEquals(spyUpdater.previewSession || finalized ? 0 : 1, failure.getCause().getCause().getSuppressed().length);
                        assertTrue(
                            interrupted
                                ? failure.getCause().getCause() instanceof InterruptedException
                                : failure.getCause().getCause() instanceof TimeoutException
                        );
                        assertEquals(interrupted, Thread.currentThread().isInterrupted());
                        dwmStatic.verify(
                            () -> DownloadWorkerManager.cancelBundleDownload(any(), org.mockito.ArgumentMatchers.eq(id), any()),
                            times(finalized ? 0 : 1)
                        );
                    } finally {
                        Thread.interrupted();
                    }
                }
            } finally {
                spyUpdater.previewSession = originalPreview;
            }
            Field ioField = CapgoUpdater.class.getDeclaredField("io");
            ioField.setAccessible(true);
            ((java.util.concurrent.ExecutorService) ioField.get(spyUpdater)).submit(() -> {}).get(5, TimeUnit.SECONDS);
            for (String id : List.of("finalInt08", "finalOut09"))
                assertEquals(BundleStatus.DOWNLOADING, spyUpdater.getBundleInfo(id).getStatus());
            assertEquals(BundleStatus.ERROR, spyUpdater.getBundleInfo("raceInt004").getStatus());
            assertEquals(BundleStatus.ERROR, spyUpdater.getBundleInfo("raceOut005").getStatus());
            for (String version : List.of("4.3.0", "4.3.1")) {
                verify(spyUpdater).sendStats("download_fail", version);
                verify(spyUpdater).notifyListeners(
                    org.mockito.ArgumentMatchers.eq("downloadFailed"),
                    org.mockito.ArgumentMatchers.argThat((event) -> version.equals(event.get("version")))
                );
            }
        } finally {
            updater.shutdown(false);
        }
    }

    @Test
    public void shutdownAfterSucceededClaimsTerminalHandledDoesNotCancelFinalizationOrLeaveDownloading() throws Exception {
        assertShutdownDuringPublication(false, false);
    }

    @Test
    public void shutdownBeforeSuccessNotificationKeepsManifestPublisher() throws Exception {
        assertShutdownDuringPublication(true, false);
    }

    @Test
    public void liveOnlyWorkerCannotPublishAfterShutdownCancellationRejected() throws Exception {
        assertShutdownDuringPublication(true, true);
    }

    @Test
    public void rolledBackResetSettlesStagedManifestWithoutPublishing() throws Exception {
        assertPublicationAfterTransition(false, false, PublicationTransition.ROLLBACK);
    }

    @Test
    public void successfulResetReportsManifestThatFinishedBeforeCancellation() throws Exception {
        assertPublicationAfterTransition(false, false, PublicationTransition.RESET);
    }

    @Test
    public void timeoutBeforeResetFailureReportLeavesReportingToWaiter() throws Exception {
        assertPublicationAfterTransition(false, false, PublicationTransition.TIMEOUT);
    }

    @Test
    public void liveOnlySuccessClaimedBeforeShutdownStillPublishes() throws Exception {
        assertPublicationAfterTransition(true, true, PublicationTransition.CLAIMED_BEFORE_SHUTDOWN);
    }

    private enum PublicationTransition {
        CLAIMED_BEFORE_SHUTDOWN,
        TIMEOUT,
        SHUTDOWN,
        ROLLBACK,
        RESET
    }

    private void assertShutdownDuringPublication(boolean delaySuccess, boolean liveOnly) throws Exception {
        assertPublicationAfterTransition(delaySuccess, liveOnly, PublicationTransition.SHUTDOWN);
    }

    private void assertPublicationAfterTransition(boolean delaySuccess, boolean liveOnly, PublicationTransition transition)
        throws Exception {
        boolean claimed = transition == PublicationTransition.CLAIMED_BEFORE_SHUTDOWN;
        boolean resetStarted = !claimed && transition != PublicationTransition.SHUTDOWN;
        boolean revoked = liveOnly && !claimed;
        Context appContext = RuntimeEnvironment.getApplication();
        File docs = temporary.newFolder("docs-shutdown-race");
        CapgoUpdater updater = spy(new CapgoUpdater(new Logger("test")));
        updater.appContext = appContext;
        updater.documentsDir = docs;
        updater.prefs = appContext.getSharedPreferences("shutdown-race-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();

        String id = "shrace0001";
        updater.saveBundleInfo(id, new BundleInfo(id, "6.0.0", BundleStatus.DOWNLOADING, new Date(), ""));
        File staging = new File(docs, "capgo_manifest_" + id);
        stageTestManifest(updater, id, staging.getName());
        if (!delaySuccess) {
            assertTrue(staging.mkdirs());
            Files.write(new File(staging, "index.html").toPath(), "finished-content".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        List<Runnable> queuedIoTasks = new ArrayList<>();
        Field ioField = CapgoUpdater.class.getDeclaredField("io");
        ioField.setAccessible(true);
        ioField.set(
            updater,
            new java.util.concurrent.AbstractExecutorService() {
                @Override
                public void shutdown() {}

                @Override
                public List<Runnable> shutdownNow() {
                    return Collections.emptyList();
                }

                @Override
                public boolean isShutdown() {
                    return false;
                }

                @Override
                public boolean isTerminated() {
                    return false;
                }

                @Override
                public boolean awaitTermination(long timeout, TimeUnit unit) {
                    return true;
                }

                @Override
                public void execute(Runnable command) {
                    queuedIoTasks.add(command);
                }
            }
        );

        MutableLiveData<List<WorkInfo>> liveData = new MutableLiveData<>();
        WorkManager mockWm = mock(WorkManager.class);
        when(mockWm.getWorkInfosForUniqueWorkLiveData("bundle_" + id + "_6.0.0")).thenReturn(liveData);

        Method observe = CapgoUpdater.class.getDeclaredMethod(
            "observeWorkProgress",
            Context.class,
            String.class,
            String.class,
            boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class
        );
        observe.setAccessible(true);

        Field teardownsField = CapgoUpdater.class.getDeclaredField("activeObserverTeardowns");
        teardownsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<Runnable> teardowns = (Set<Runnable>) teardownsField.get(updater);

        try (
            org.mockito.MockedStatic<WorkManager> wmStatic = org.mockito.Mockito.mockStatic(WorkManager.class);
            org.mockito.MockedStatic<DownloadWorkerManager> dwmStatic = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)
        ) {
            wmStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(mockWm);
            AtomicReference<CapgoUpdater.DownloadTerminalDecision> decision = new AtomicReference<>(
                CapgoUpdater.DownloadTerminalDecision.IN_PROGRESS
            );
            if (resetStarted) {
                Field decisions = CapgoUpdater.class.getDeclaredField("downloadTerminalDecisions");
                decisions.setAccessible(true);
                @SuppressWarnings("unchecked")
                var gates = (Map<String, AtomicReference<CapgoUpdater.DownloadTerminalDecision>>) decisions.get(updater);
                gates.put(id, decision);
            }
            observe.invoke(updater, appContext, id, "6.0.0", false, null);
            org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

            Field futuresField = CapgoUpdater.class.getDeclaredField("downloadFutures");
            futuresField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, CompletableFuture<BundleInfo>> waiters = (Map<String, CompletableFuture<BundleInfo>>) futuresField.get(updater);
            CompletableFuture<BundleInfo> replacement = new CompletableFuture<>();
            waiters.put(id, replacement);

            // Capture teardown snapshot as if shutdown() copied activeObserverTeardowns right before SUCCEEDED ran
            List<Runnable> snapshot = new ArrayList<>(teardowns);
            assertEquals(1, snapshot.size());

            // SUCCEEDED observer wins terminalHandled and enqueues dispatchDownloadFinalization on io
            WorkInfo succeeded = mock(WorkInfo.class);
            if (delaySuccess) {
                byte[] content = "finished-content".getBytes(StandardCharsets.UTF_8);
                DownloadService.setHttpsOnly(false);
                DownloadService.setLogger(new Logger("test"));
                try (
                    TestHttpServer server = new TestHttpServer((line, headers, out) -> {
                        out.write(
                            ("HTTP/1.1 200 OK\r\nContent-Length: " + content.length + "\r\nConnection: close\r\n\r\n").getBytes(
                                StandardCharsets.US_ASCII
                            )
                        );
                        out.write(content);
                    })
                ) {
                    DownloadService worker = queuedTransferWorker(
                        appContext,
                        docs,
                        id,
                        "6.0.0",
                        staging.getName(),
                        server.url(),
                        content,
                        liveOnly
                    );
                    UUID workerId = worker.getId();
                    when(succeeded.getId()).thenReturn(workerId);
                    if (revoked) {
                        when(mockWm.cancelWorkById(workerId)).thenThrow(new IllegalStateException("rejected"));
                        updater.shutdown(false);
                        verify(mockWm).cancelWorkById(workerId);
                    }
                    assertTrue(worker.doWork() instanceof androidx.work.ListenableWorker.Result.Success);
                    if (!revoked) updater.shutdown(false);
                    org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                    assertTrue(liveData.hasObservers());
                } finally {
                    DownloadService.setHttpsOnly(true);
                }
            }
            when(succeeded.getState()).thenReturn(WorkInfo.State.SUCCEEDED);
            when(succeeded.getProgress()).thenReturn(Data.EMPTY);
            when(succeeded.getOutputData()).thenReturn(
                new Data.Builder()
                    .putString(DownloadService.FILEDEST, staging.getName())
                    .putString(DownloadService.VERSION, "6.0.0")
                    .putString(DownloadService.SESSIONKEY, "")
                    .putString(DownloadService.CHECKSUM, "")
                    .putBoolean(DownloadService.IS_MANIFEST, true)
                    .build()
            );
            liveData.setValue(Collections.singletonList(succeeded));
            org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
            assertFalse(liveData.hasObservers());
            assertEquals(1, queuedIoTasks.size());

            if (resetStarted) {
                updater.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
                String previous = new File(docs, "versions/previous01").getPath();
                updater.prefs.edit().putString(updater.CAP_SERVER_PATH, previous).commit();
                CapgoUpdater.ResetState state = updater.captureResetState();
                updater.prepareResetStateForTransition();
                if (transition == PublicationTransition.ROLLBACK) {
                    updater.restoreResetState(state);
                    assertEquals(previous, updater.prefs.getString(updater.CAP_SERVER_PATH, null));
                    assertEquals(2L, updater.prefs.getLong(CapgoUpdater.RESET_GENERATION, 0));
                } else {
                    assertTrue(updater.finalizeResetTransition("6.0.0", true));
                    dwmStatic.verify(() -> DownloadWorkerManager.cancelAllDownloads(appContext));
                    assertEquals("public", updater.prefs.getString(updater.CAP_SERVER_PATH, null));
                    assertEquals(2L, updater.prefs.getLong(CapgoUpdater.RESET_GENERATION, 0));
                }
            } else if (!delaySuccess) {
                snapshot.get(0).run();
            }

            boolean timeout = transition == PublicationTransition.TIMEOUT;
            if (timeout) {
                // The waiter wins after the initial timeout check, just before reporting.
                org.mockito.Mockito.doAnswer((call) -> {
                    Object result = call.callRealMethod();
                    assertTrue(
                        decision.compareAndSet(
                            CapgoUpdater.DownloadTerminalDecision.IN_PROGRESS,
                            CapgoUpdater.DownloadTerminalDecision.TIMED_OUT
                        )
                    );
                    return result;
                })
                    .when(updater)
                    .markDownloadErrorUnlessDeleted(id, "6.0.0", true);
            }
            // Exercise the actual observer settlement after the transition.
            queuedIoTasks.remove(0).run();
            assertSame(replacement, waiters.get(id));
            assertFalse(replacement.isDone());
            assertEquals(resetStarted || revoked ? BundleStatus.ERROR : BundleStatus.PENDING, updater.getBundleInfo(id).getStatus());
            assertEquals(!resetStarted && !revoked, new File(new File(new File(docs, "versions"), id), "index.html").isFile());
            assertFalse(staging.exists());
            if (resetStarted) {
                assertEquals(
                    timeout ? CapgoUpdater.DownloadTerminalDecision.TIMED_OUT : CapgoUpdater.DownloadTerminalDecision.REPORTING_FAILURE,
                    decision.get()
                );
                assertFalse(
                    decision.compareAndSet(
                        CapgoUpdater.DownloadTerminalDecision.IN_PROGRESS,
                        CapgoUpdater.DownloadTerminalDecision.TIMED_OUT
                    )
                );
            }
            verify(updater, times(resetStarted && !timeout ? 1 : 0)).notifyListeners(
                org.mockito.ArgumentMatchers.eq("downloadFailed"),
                org.mockito.ArgumentMatchers.argThat((event) -> "6.0.0".equals(event.get("version")))
            );
            verify(updater, times(resetStarted && !timeout ? 1 : 0)).sendStats("download_fail", "6.0.0");
        } finally {
            updater.shutdown(false);
            DataManager.getInstance().clearManifest(appContext, id);
        }
    }

    @Test
    public void finishDownloadNotificationFailureAfterPublicationDoesNotDeleteBundleDir() throws Exception {
        File docs = temporary.newFolder("docs-post-pub");
        CapgoUpdater updater = spy(new CapgoUpdater(new Logger("test")));
        updater.documentsDir = docs;
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("post-pub-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();
        updater.CAP_SERVER_PATH = "serverBasePath";

        // setNext = true: even when both notifyDownload(100) and notifyListeners("updateAvailable") throw,
        // bundleDir must stay intact, PENDING must be preserved, and setNext must still queue & notify nextBundleReady.
        String id = "postpub001";
        updater.saveBundleInfo(id, new BundleInfo(id, "7.0.0", BundleStatus.DOWNLOADING, new Date(), ""));
        File zipFile = new File(docs, "postpub.zip");
        writeSimpleZip(zipFile, "index.html", "published-bundle");
        String checksum = CryptoCipher.calcChecksum(zipFile);

        doThrow(new RuntimeException("progress boom"))
            .when(updater)
            .notifyDownload(org.mockito.ArgumentMatchers.eq(id), org.mockito.ArgumentMatchers.eq(100));
        doThrow(new RuntimeException("listener boom"))
            .when(updater)
            .notifyListeners(org.mockito.ArgumentMatchers.eq("updateAvailable"), org.mockito.ArgumentMatchers.anyMap());

        assertTrue(
            "Notification failure after publication must not roll back or fail finishDownload",
            updater.finishDownload(id, "postpub.zip", "7.0.0", "", checksum, true, false)
        );
        assertEquals(BundleStatus.PENDING, updater.getBundleInfo(id).getStatus());
        assertTrue(
            "Published bundleDir must remain intact after post-publication notification failure",
            new File(new File(new File(docs, "versions"), id), "index.html").isFile()
        );
        assertFalse("Downloaded archive should still be cleaned up", zipFile.exists());
        BundleInfo queuedNext = updater.getNextBundle();
        assertNotNull("setNext must still queue the bundle even when notifications throw", queuedNext);
        assertEquals(id, queuedNext.getId());
        verify(updater, times(1)).nextBundleReady(any(BundleInfo.class));

        // Also verify directUpdate = true settlement still runs when notifications throw
        String directId = "postpub002";
        updater.directUpdate = true;
        updater.saveBundleInfo(directId, new BundleInfo(directId, "7.1.0", BundleStatus.DOWNLOADING, new Date(), ""));
        File directZip = new File(docs, "postpub-direct.zip");
        writeSimpleZip(directZip, "index.html", "published-direct-bundle");
        String directChecksum = CryptoCipher.calcChecksum(directZip);
        doThrow(new RuntimeException("progress boom"))
            .when(updater)
            .notifyDownload(org.mockito.ArgumentMatchers.eq(directId), org.mockito.ArgumentMatchers.eq(100));

        assertTrue(updater.finishDownload(directId, "postpub-direct.zip", "7.1.0", "", directChecksum, true, false));
        assertEquals(BundleStatus.PENDING, updater.getBundleInfo(directId).getStatus());
        assertTrue(new File(new File(new File(docs, "versions"), directId), "index.html").isFile());
        verify(updater, times(1)).directUpdateFinish(any(BundleInfo.class));
        updater.shutdown(false);
    }

    @Test
    public void verifyCiphertextChecksumAbortsPromptlyWhenStoppedDuringHashing() throws Exception {
        File dir = temporary.newFolder("cipher-hash-stop");
        File file = new File(dir, "blob.enc");
        byte[] data = new byte[3 * CryptoCipher.checksumBufferBytes()];
        Arrays.fill(data, (byte) 0x5a);
        Files.write(file.toPath(), data);
        String expectedHash = CryptoCipher.calcChecksum(file);

        // Normal verification passes when not stopped
        CryptoCipher.verifyCiphertextChecksum(file, expectedHash, () -> false);

        // Read-counting stream flips stop right after the first chunk and asserts remaining chunks are never read
        AtomicInteger readChunks = new AtomicInteger(0);
        AtomicBoolean stopped = new AtomicBoolean(false);
        InputStream countingStream = new InputStream() {
            private final int totalChunks = 4;

            @Override
            public int read() {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n == -1 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                int chunk = readChunks.incrementAndGet();
                if (chunk > totalChunks) {
                    return -1;
                }
                int count = Math.min(len, 64 * 1024);
                Arrays.fill(b, off, off + count, (byte) 0x5a);
                if (chunk == 1) {
                    stopped.set(true);
                }
                return count;
            }
        };
        IOException streamStopErr = assertThrows(IOException.class, () -> CryptoCipher.calcChecksumOrThrow(countingStream, stopped::get));
        assertEquals("download_stopped", streamStopErr.getMessage());
        assertEquals("Hashing must abort immediately after first chunk without reading remaining chunks", 1, readChunks.get());

        // verifyCiphertextChecksum also propagates download_stopped mid-hash on a multi-chunk file
        AtomicInteger fileChecks = new AtomicInteger();
        IOException stopErr = assertThrows(IOException.class, () ->
            CryptoCipher.verifyCiphertextChecksum(file, expectedHash, () -> fileChecks.incrementAndGet() >= 3)
        );
        assertEquals("download_stopped", stopErr.getMessage());

        // Mismatch still fails with CIPHERTEXT_CHECKSUM_MISMATCH
        IOException mismatch = assertThrows(IOException.class, () ->
            CryptoCipher.verifyCiphertextChecksum(file, "0".repeat(64), () -> false)
        );
        assertEquals(CryptoCipher.CIPHERTEXT_CHECKSUM_MISMATCH, mismatch.getMessage());
    }

    @Test
    public void copyStreamUncheckedAbortsOnStopAndDeletesTempFile() throws Exception {
        File dir = temporary.newFolder("copy-unchecked-stop");
        File dest = new File(dir, "index.html");

        // Flip stop right before replaceFile (after stream EOF)
        AtomicBoolean stopped = new AtomicBoolean(false);
        InputStream stream = new InputStream() {
            private boolean sent = false;

            @Override
            public int read() {
                if (!sent) {
                    sent = true;
                    return 'a';
                }
                stopped.set(true);
                return -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (!sent) {
                    sent = true;
                    b[off] = 'a';
                    return 1;
                }
                stopped.set(true);
                return -1;
            }
        };

        IOException err = assertThrows(IOException.class, () -> DownloadService.copyStreamUnchecked(stream, dest, stopped::get));
        assertEquals("download_stopped", err.getMessage());
        assertFalse("Stopped copy must not publish dest", dest.exists());
        String[] leftovers = dir.list();
        assertNotNull(leftovers);
        assertEquals("Temp files must be cleaned up on stop", 0, leftovers.length);
    }

    @Test
    public void interruptedManifestWaitWithActiveTaskPastGraceTimeoutPreservesStaging() throws Exception {
        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(new Logger("test"));
        File docs = temporary.newFolder("docs-stuck-task");
        String id = "stuck00001";
        String dest = "capgo_manifest_stuck00001";
        File stagingDir = new File(docs, dest);

        CountDownLatch taskEntered = new CountDownLatch(1);
        CountDownLatch releaseStuckTask = new CountDownLatch(1);
        android.content.res.AssetManager mockAssets = mock(android.content.res.AssetManager.class);
        when(mockAssets.open(DownloadService.BUILTIN_HASHES_ASSET)).thenThrow(new IOException("no hashes"));
        when(mockAssets.open("public/index.html")).thenReturn(
            new InputStream() {
                @Override
                public int read() {
                    return read(new byte[1], 0, 1);
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    taskEntered.countDown();
                    // Simulate a task that remains active past the shutdown grace period until the test releases it.
                    while (releaseStuckTask.getCount() > 0) {
                        try {
                            releaseStuckTask.await();
                        } catch (InterruptedException ignored) {
                            // Deliberately ignore interrupt to simulate an uninterruptible blocking call
                        }
                    }
                    return -1;
                }
            }
        );

        Context baseContext = RuntimeEnvironment.getApplication();
        Context wrappedContext = spy(baseContext);
        when(wrappedContext.getAssets()).thenReturn(mockAssets);
        when(wrappedContext.getApplicationContext()).thenReturn(wrappedContext);

        JSONArray manifest = new JSONArray(
            "[{\"file_name\":\"index.html\",\"file_hash\":\"" + "a".repeat(64) + "\",\"download_url\":\"http://127.0.0.1:1/index.html\"}]"
        );
        DataManager.getInstance().setManifest(id, manifest);

        WorkerParameters params = mock(WorkerParameters.class);
        when(params.getId()).thenReturn(UUID.randomUUID());
        when(params.getProgressUpdater()).thenReturn((app, work, progress) -> DownloadProgressTest.ProgressWrite.done());
        when(params.getInputData()).thenReturn(
            new Data.Builder()
                .putString(DownloadService.ID, id)
                .putString(DownloadService.DOCDIR, docs.getAbsolutePath())
                .putString(DownloadService.FILEDEST, dest)
                .putString(DownloadService.VERSION, "8.0.0")
                .putString(DownloadService.SESSIONKEY, "")
                .putString(DownloadService.CHECKSUM, "")
                .putString(DownloadService.PUBLIC_KEY, "")
                .putBoolean(DownloadService.IS_MANIFEST, true)
                .putBoolean(DownloadService.HTTP3, false)
                .build()
        );

        DownloadService worker = new DownloadService(wrappedContext, params);
        worker.manifestShutdownGraceTimeoutMs = 50L;

        AtomicReference<androidx.work.ListenableWorker.Result> workResultRef = new AtomicReference<>();
        CountDownLatch workerDone = new CountDownLatch(1);
        Thread workerThread = new Thread(() -> {
            try {
                workResultRef.set(worker.doWork());
            } finally {
                workerDone.countDown();
            }
        });
        try {
            workerThread.start();
            assertTrue("Manifest worker task must enter blocking read", taskEntered.await(5, TimeUnit.SECONDS));

            // Interrupt workerThread while blocked in future.get() and while task stays active past 50ms grace timeout
            workerThread.interrupt();
            assertTrue("doWork() must return once shutdown grace timeout elapses", workerDone.await(5, TimeUnit.SECONDS));
            assertNotNull(workResultRef.get());
            assertEquals(androidx.work.ListenableWorker.Result.Failure.class, workResultRef.get().getClass());
            assertTrue(
                "Failure output must carry INCOMPLETE_DRAIN flag so observer defers staging cleanup",
                workResultRef.get().getOutputData().getBoolean(DownloadService.INCOMPLETE_DRAIN, false)
            );
            assertTrue(
                "Staging folder must NOT be deleted while a worker task is still active past shutdown timeout",
                stagingDir.isDirectory()
            );

            // Simulate FAILED observer marking the bundle ERROR, then running the launch orphan sweep
            // while the blocked manifest task is still active: the sweep must preserve staging.
            CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
            updater.documentsDir = docs;
            updater.prefs = baseContext.getSharedPreferences("incomplete-drain-sweep-" + id, Context.MODE_PRIVATE);
            updater.prefs.edit().clear().commit();
            updater.editor = updater.prefs.edit();
            updater.saveBundleInfo(id, new BundleInfo(id, "8.0.0", BundleStatus.ERROR, new Date(), ""));
            updater.prefs
                .edit()
                .putString(id + CapgoUpdater.MANIFEST_DEST_SUFFIX, dest)
                .commit();
            try {
                assertTrue(
                    "Draining manifest dest must be tracked as active before blocked task exits",
                    DownloadService.hasActiveManifestStagingDest(dest)
                );
                updater.cleanupOrphanedManifestStagingFolders(null);
                assertTrue(
                    "Orphan sweep must preserve staging folder while blocked manifest task is still active even if bundle is ERROR",
                    stagingDir.isDirectory()
                );

                // Unblock the stuck task and wait for its executor to terminate; a subsequent sweep must clean staging.
                releaseStuckTask.countDown();
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (DownloadService.hasActiveManifestStagingDest(dest) && System.nanoTime() < deadline) {
                    Thread.sleep(10L);
                }
                assertFalse(
                    "Draining manifest dest must clear once blocked task exits",
                    DownloadService.hasActiveManifestStagingDest(dest)
                );
                updater.cleanupOrphanedManifestStagingFolders(null);
                assertFalse("Orphan sweep must delete staging folder after blocked manifest task exits", stagingDir.exists());
            } finally {
                updater.shutdown(false);
            }
        } finally {
            releaseStuckTask.countDown();
            workerThread.join(5_000);
        }
    }

    @Test
    public void downloadAndVerifyEnforcesSizeLimitDuringRawTransferAndResumedTransfer() throws Exception {
        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(new Logger("test"));
        Context context = RuntimeEnvironment.getApplication();
        WorkerParameters params = mock(WorkerParameters.class);
        when(params.getId()).thenReturn(UUID.randomUUID());
        when(params.getInputData()).thenReturn(
            new Data.Builder().putString(DownloadService.ID, "rawCap0001").putString(DownloadService.VERSION, "1.0.0").build()
        );
        DownloadService service = new DownloadService(context, params);

        File targetDir = temporary.newFolder("manifest-rawcap");
        File cacheFolder = new File(context.getCacheDir(), "capgo_downloads");
        Method downloadOnce = DownloadService.class.getDeclaredMethod(
            "downloadAndVerifyOnce",
            String.class,
            File.class,
            File.class,
            String.class,
            String.class,
            CryptoCipher.DecryptionSession.class,
            boolean.class,
            String.class,
            Semaphore.class,
            long.class
        );
        downloadOnce.setAccessible(true);

        // 1. Chunked transfer (no Content-Length) exceeding maxUncompressedBytes aborts during raw transfer & deletes partial
        File target1 = new File(targetDir, "chunked.js");
        String hash1 = "1".repeat(64);
        File partial1 = DownloadService.manifestPartialFile(cacheFolder, service.getId().toString(), hash1, "chunked.js");
        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                String hdr = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                String chunk = "40\r\n" + "A".repeat(64) + "\r\n";
                out.write(chunk.getBytes(StandardCharsets.US_ASCII));
                out.write(chunk.getBytes(StandardCharsets.US_ASCII));
                out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            })
        ) {
            InvocationTargetException ex = assertThrows(InvocationTargetException.class, () ->
                downloadOnce.invoke(
                    service,
                    server.url(),
                    target1,
                    null,
                    hash1,
                    null,
                    new CryptoCipher.DecryptionSession("", ""),
                    false,
                    "chunked.js",
                    null,
                    80L
                )
            );
            assertTrue(ex.getCause().getMessage().contains("exceeds maximum uncompressed size"));
        }
        assertFalse("Oversized chunked partial must be discarded immediately", partial1.exists());
        String[] fresh = cacheFolder.list((dir, name) -> name.startsWith(partial1.getName() + ".fresh-") && name.endsWith(".tmp"));
        assertNotNull(fresh);
        assertEquals(0, fresh.length);
        assertFalse(target1.exists());

        // 2. Valid resumed 206 transfer where existing + new bytes exceeds maxUncompressedBytes aborts & deletes partial
        File target2 = new File(targetDir, "resumed.js");
        String hash2 = "2".repeat(64);
        File partial2 = DownloadService.manifestPartialFile(cacheFolder, service.getId().toString(), hash2, "resumed.js");
        assertTrue(cacheFolder.exists() || cacheFolder.mkdirs());
        Files.write(partial2.toPath(), new byte[50]);
        AtomicReference<String> range2 = new AtomicReference<>();
        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                range2.set(headers.get("range"));
                String hdr =
                    "HTTP/1.1 206 Partial Content\r\n" +
                    "Content-Range: bytes 50-99/100\r\n" +
                    "Transfer-Encoding: chunked\r\n" +
                    "Connection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write("32\r\n".getBytes(StandardCharsets.US_ASCII));
                out.write(new byte[50]);
                out.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            })
        ) {
            InvocationTargetException ex = assertThrows(InvocationTargetException.class, () ->
                downloadOnce.invoke(
                    service,
                    server.url(),
                    target2,
                    null,
                    hash2,
                    null,
                    new CryptoCipher.DecryptionSession("", ""),
                    false,
                    "resumed.js",
                    null,
                    80L
                )
            );
            assertTrue(ex.getCause().getMessage().contains("exceeds maximum uncompressed size"));
        }
        assertEquals("bytes=50-", range2.get());
        assertFalse("Oversized resumed partial must be discarded immediately", partial2.exists());
        assertFalse(target2.exists());

        // 3. Encrypted file whose ciphertext wire size (32B due to AES padding) exceeds plaintext cap (20B)
        // while plaintext (16B) <= cap must succeed because wire-byte accounting is kept separate from decoded bytes.
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        String pem = toPkcs1Pem((RSAPublicKey) kp.getPublic());
        byte[] aesKeyBytes = new byte[16];
        Arrays.fill(aesKeyBytes, (byte) 0x33);
        byte[] iv = new byte[16];
        Arrays.fill(iv, (byte) 0x11);
        Cipher aes = Cipher.getInstance("AES/CBC/PKCS5Padding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKeyBytes, "AES"), new IvParameterSpec(iv));
        byte[] plaintext = "0123456789abcdef".getBytes(StandardCharsets.UTF_8); // 16 bytes -> 32 bytes ciphertext
        byte[] ciphertext = aes.doFinal(plaintext);
        assertEquals(32, ciphertext.length);
        Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsa.init(Cipher.ENCRYPT_MODE, (PrivateKey) kp.getPrivate());
        String sessionKey = Base64.getEncoder().encodeToString(iv) + ":" + Base64.getEncoder().encodeToString(rsa.doFinal(aesKeyBytes));
        String plainHash = CryptoCipher.calcChecksum(new ByteArrayInputStream(plaintext));
        String cipherHash = CryptoCipher.calcChecksum(new ByteArrayInputStream(ciphertext));
        File target3 = new File(targetDir, "secret.js");
        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                String hdr = "HTTP/1.1 200 OK\r\nContent-Length: " + ciphertext.length + "\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write(ciphertext);
            })
        ) {
            downloadOnce.invoke(
                service,
                server.url(),
                target3,
                null,
                plainHash,
                cipherHash,
                new CryptoCipher.DecryptionSession(pem, sessionKey, kp.getPublic()),
                false,
                "secret.js",
                null,
                20L
            );
        }
        assertTrue(target3.isFile());
        assertArrayEquals(plaintext, Files.readAllBytes(target3.toPath()));

        // 4. Encrypted, non-Brotli transfer exceeding AES block-padded wire cap (32B for 20B plaintext cap)
        // must be rejected during raw transfer (both fresh and resumed) and discard partial immediately.
        assertEquals(32L, DownloadService.maxManifestTransferBytes(false, true, 20L));
        assertEquals(20L, DownloadService.maxManifestTransferBytes(false, false, 20L));
        assertEquals(-1L, DownloadService.maxManifestTransferBytes(true, true, 20L));

        byte[] oversizedCipher = new byte[48];
        Arrays.fill(oversizedCipher, (byte) 0x77);
        String overHash = "4".repeat(64);
        File target4 = new File(targetDir, "oversized-secret.js");
        File partial4 = DownloadService.manifestPartialFile(cacheFolder, service.getId().toString(), overHash, "oversized-secret.js");
        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                String hdr = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write("30\r\n".getBytes(StandardCharsets.US_ASCII));
                out.write(oversizedCipher);
                out.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            })
        ) {
            InvocationTargetException ex = assertThrows(InvocationTargetException.class, () ->
                downloadOnce.invoke(
                    service,
                    server.url(),
                    target4,
                    null,
                    overHash,
                    CryptoCipher.calcChecksum(new ByteArrayInputStream(oversizedCipher)),
                    new CryptoCipher.DecryptionSession(pem, sessionKey, kp.getPublic()),
                    false,
                    "oversized-secret.js",
                    null,
                    20L
                )
            );
            assertTrue(ex.getCause().getMessage().contains("exceeds maximum uncompressed size"));
        }
        assertFalse("Oversized encrypted non-Brotli partial must be discarded immediately", partial4.exists());
        assertFalse(target4.exists());

        // 5. Resumed 206 encrypted non-Brotli transfer where existing (24B) + new (24B) > 32B wire cap aborts & deletes partial
        String overResHash = "5".repeat(64);
        File target5 = new File(targetDir, "oversized-resumed-secret.js");
        File partial5 = DownloadService.manifestPartialFile(
            cacheFolder,
            service.getId().toString(),
            overResHash,
            "oversized-resumed-secret.js"
        );
        Files.write(partial5.toPath(), new byte[24]);
        AtomicReference<String> range5 = new AtomicReference<>();
        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                range5.set(headers.get("range"));
                String hdr =
                    "HTTP/1.1 206 Partial Content\r\n" +
                    "Content-Range: bytes 24-47/48\r\n" +
                    "Transfer-Encoding: chunked\r\n" +
                    "Connection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write("18\r\n".getBytes(StandardCharsets.US_ASCII));
                out.write(new byte[24]);
                out.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            })
        ) {
            InvocationTargetException ex = assertThrows(InvocationTargetException.class, () ->
                downloadOnce.invoke(
                    service,
                    server.url(),
                    target5,
                    null,
                    overResHash,
                    "6".repeat(64),
                    new CryptoCipher.DecryptionSession(pem, sessionKey, kp.getPublic()),
                    false,
                    "oversized-resumed-secret.js",
                    null,
                    20L
                )
            );
            assertTrue(ex.getCause().getMessage().contains("exceeds maximum uncompressed size"));
        }
        assertEquals("bytes=24-", range5.get());
        assertFalse("Oversized resumed encrypted partial must be discarded immediately", partial5.exists());
        assertFalse(target5.exists());
    }

    @Test
    public void linkOrCopyImmutableFileRejectsOversizedSourceBeforeHardLinking() throws Exception {
        File dir = temporary.newFolder("link-size-cap");
        File source = new File(dir, "large.bin");
        File dest = new File(dir, "dest.bin");
        Files.write(source.toPath(), new byte[128]);

        IOException err = assertThrows(IOException.class, () -> DownloadService.linkOrCopyImmutableFile(source, dest, 64L, null));
        assertTrue(err.getMessage().contains("exceeds maximum uncompressed size"));
        assertFalse("Oversized cache source must not be linked or copied", dest.exists());
    }

    @Test
    public void readCommittedBundleInfoReturnsNullForDeletedOrNonCommittedBundles() {
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("read-committed-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();

        // Deleted / absent bundle must return null (getBundleInfo alone would synthesize PENDING!)
        assertNull(updater.readCommittedBundleInfo("absent0001"));

        // DOWNLOADING / ERROR / DELETING / DELETED must return null
        updater.saveBundleInfo("dl00000001", new BundleInfo("dl00000001", "1.0.0", BundleStatus.DOWNLOADING, new Date(), ""));
        assertNull(updater.readCommittedBundleInfo("dl00000001"));

        updater.saveBundleInfo("err0000001", new BundleInfo("err0000001", "1.0.0", BundleStatus.ERROR, new Date(), ""));
        assertNull(updater.readCommittedBundleInfo("err0000001"));

        updater.saveBundleInfo("delg000001", new BundleInfo("delg000001", "1.0.0", BundleStatus.DELETING, new Date(), ""));
        assertNull(updater.readCommittedBundleInfo("delg000001"));

        updater.saveBundleInfo("deld000001", new BundleInfo("deld000001", "1.0.0", BundleStatus.DELETED, new Date(), ""));
        assertNull(updater.readCommittedBundleInfo("deld000001"));

        // PENDING and SUCCESS return the committed bundle
        updater.saveBundleInfo("pend000001", new BundleInfo("pend000001", "1.0.0", BundleStatus.PENDING, new Date(), ""));
        BundleInfo pending = updater.readCommittedBundleInfo("pend000001");
        assertNotNull(pending);
        assertEquals(BundleStatus.PENDING, pending.getStatus());

        updater.saveBundleInfo("ok00000001", new BundleInfo("ok00000001", "1.0.1", BundleStatus.SUCCESS, new Date(), ""));
        BundleInfo success = updater.readCommittedBundleInfo("ok00000001");
        assertNotNull(success);
        assertEquals(BundleStatus.SUCCESS, success.getStatus());
        updater.shutdown(false);
    }

    @Test
    public void unzipCleansPartialExtractionDirectoryOnRuntimeException() throws Exception {
        File docs = temporary.newFolder("docs-unzip-runtime");
        File zipFile = new File(docs, "two-entries.zip");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))) {
            zos.putNextEntry(new ZipEntry("a.txt"));
            // Make the first entry large enough to advance scaled progress beyond 75%.
            zos.write("abcdefghijklmnopqrstuvwxyz0123456789".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("b.txt"));
            zos.write("second".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        AtomicInteger progressCalls = new AtomicInteger();
        CapgoUpdater updater = new CapgoUpdater(new Logger("test")) {
            @Override
            void notifyDownload(final String id, final int percent) {
                if (progressCalls.incrementAndGet() >= 2) {
                    throw new RuntimeException("progress callback exploded after entry write");
                }
            }
        };
        updater.documentsDir = docs;

        File targetDir = new File(docs, "capgo_unzip_rtfail");
        assertThrows(RuntimeException.class, () -> updater.unzip("rt1", zipFile, "capgo_unzip_rtfail"));
        assertFalse("Partial extraction directory must be deleted when unzip throws RuntimeException", targetDir.exists());
        updater.shutdown(false);
    }

    @Test
    public void finishDownloadMetadataCommitFailureAbortsPublicationAndCleansBundleDir() throws Exception {
        File docs = temporary.newFolder("docs-meta-fail");
        File zipFile = new File(docs, "meta.zip");
        writeSimpleZip(zipFile, "index.html", "meta-content");
        String checksum = CryptoCipher.calcChecksum(zipFile);

        SharedPreferences prefs = mock(SharedPreferences.class);
        SharedPreferences.Editor failingEditor = mock(SharedPreferences.Editor.class);
        when(failingEditor.putString(anyString(), anyString())).thenReturn(failingEditor);
        when(failingEditor.remove(anyString())).thenReturn(failingEditor);
        when(failingEditor.commit()).thenReturn(false);
        when(prefs.edit()).thenReturn(failingEditor);
        when(prefs.contains(anyString())).thenReturn(true);
        when(prefs.getString(anyString(), anyString())).thenAnswer((inv) -> inv.getArgument(1));
        when(prefs.getString("metafail01_info", "")).thenReturn(
            new BundleInfo("metafail01", "1.0.0", BundleStatus.DOWNLOADING, new Date(), "").toString()
        );

        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.documentsDir = docs;
        updater.prefs = prefs;
        updater.editor = failingEditor;

        Field decisionsField = CapgoUpdater.class.getDeclaredField("downloadTerminalDecisions");
        decisionsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, AtomicReference<CapgoUpdater.DownloadTerminalDecision>> decisions = (Map<
            String,
            AtomicReference<CapgoUpdater.DownloadTerminalDecision>
        >) decisionsField.get(updater);
        AtomicReference<CapgoUpdater.DownloadTerminalDecision> decision = new AtomicReference<>(
            CapgoUpdater.DownloadTerminalDecision.IN_PROGRESS
        );
        decisions.put("metafail01", decision);

        Method register = CapgoUpdater.class.getDeclaredMethod("registerDownloadFinalization", String.class, boolean.class);
        register.setAccessible(true);
        Object finalization = register.invoke(updater, "metafail01", false);

        Method finishMethod = CapgoUpdater.class.getDeclaredMethod(
            "finishDownload",
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            Boolean.class,
            Boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class,
            finalization.getClass()
        );
        finishMethod.setAccessible(true);

        Boolean ok = (Boolean) finishMethod.invoke(
            updater,
            "metafail01",
            "meta.zip",
            "1.0.0",
            "",
            checksum,
            false,
            false,
            null,
            finalization
        );
        assertFalse("finishDownload must return false when metadata commit fails", ok);
        assertEquals(
            "terminalDecision must not become FINALIZED when saveBundleInfo commit fails",
            CapgoUpdater.DownloadTerminalDecision.IN_PROGRESS,
            decision.get()
        );
        assertFalse("bundleDir must be cleaned up when metadata commit fails", new File(new File(docs, "versions"), "metafail01").exists());
        updater.shutdown(false);
    }

    @Test
    public void manualDownloadFallbackDoesNotReturnUncommittedPendingOnFailedCommitDuringTimeoutOrInterrupt() throws Exception {
        for (final boolean interruptCase : new boolean[] { false, true }) {
            final String suffix = interruptCase ? "interrupt" : "timeout";
            final String id = "pubrace" + (interruptCase ? "02" : "01");
            final File docs = temporary.newFolder("docs-pub-race-" + suffix);
            final File zipFile = new File(docs, "race.zip");
            writeSimpleZip(zipFile, "index.html", "race-content-" + suffix);
            final String checksum = CryptoCipher.calcChecksum(zipFile);

            // Simulate AOSP SharedPreferencesImpl behavior: commit() updates in-memory reads before returning false.
            final java.util.concurrent.ConcurrentHashMap<String, String> backingMap = new java.util.concurrent.ConcurrentHashMap<>();
            backingMap.put(id + "_info", new BundleInfo(id, "1.0.0", BundleStatus.DOWNLOADING, new Date(), "").toString());
            final CountDownLatch commitEntered = new CountDownLatch(1);
            final CountDownLatch releaseCommit = new CountDownLatch(1);

            final SharedPreferences prefs = mock(SharedPreferences.class);
            when(prefs.contains(anyString())).thenAnswer((inv) -> backingMap.containsKey(inv.getArgument(0)));
            when(prefs.getString(anyString(), anyString())).thenAnswer((inv) -> {
                final String val = backingMap.get(inv.getArgument(0));
                return val != null ? val : inv.getArgument(1);
            });
            when(prefs.edit()).thenAnswer((inv) -> {
                final java.util.Map<String, String> pendingWrites = new java.util.HashMap<>();
                final java.util.Set<String> pendingRemovals = new java.util.HashSet<>();
                final SharedPreferences.Editor ed = mock(SharedPreferences.Editor.class);
                when(ed.putString(anyString(), anyString())).thenAnswer((putInv) -> {
                    final String k = putInv.getArgument(0);
                    final String v = putInv.getArgument(1);
                    pendingWrites.put(k, v);
                    pendingRemovals.remove(k);
                    return ed;
                });
                when(ed.remove(anyString())).thenAnswer((rmInv) -> {
                    final String k = rmInv.getArgument(0);
                    pendingRemovals.add(k);
                    pendingWrites.remove(k);
                    return ed;
                });
                when(ed.commit()).thenAnswer((cInv) -> {
                    for (final String k : pendingRemovals) {
                        backingMap.remove(k);
                    }
                    backingMap.putAll(pendingWrites);
                    if (pendingWrites.containsKey(id + "_info")) {
                        commitEntered.countDown();
                        // Stay blocked until explicit releaseCommit (released in outer finally) so a timer cannot race.
                        releaseCommit.await();
                        return false;
                    }
                    return true;
                });
                return ed;
            });

            final CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
            updater.documentsDir = docs;
            updater.prefs = prefs;
            updater.editor = prefs.edit();

            final Field decisionsField = CapgoUpdater.class.getDeclaredField("downloadTerminalDecisions");
            decisionsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            final Map<String, AtomicReference<CapgoUpdater.DownloadTerminalDecision>> decisions = (Map<
                String,
                AtomicReference<CapgoUpdater.DownloadTerminalDecision>
            >) decisionsField.get(updater);
            final AtomicReference<CapgoUpdater.DownloadTerminalDecision> decision = new AtomicReference<>(
                CapgoUpdater.DownloadTerminalDecision.IN_PROGRESS
            );
            decisions.put(id, decision);

            final Method register = CapgoUpdater.class.getDeclaredMethod("registerDownloadFinalization", String.class, boolean.class);
            register.setAccessible(true);
            final Object finalization = register.invoke(updater, id, false);

            final Method finishMethod = CapgoUpdater.class.getDeclaredMethod(
                "finishDownload",
                String.class,
                String.class,
                String.class,
                String.class,
                String.class,
                Boolean.class,
                Boolean.class,
                CapgoUpdater.BackgroundDownloadContext.class,
                finalization.getClass()
            );
            finishMethod.setAccessible(true);

            final AtomicReference<Boolean> finishOk = new AtomicReference<>();
            final Thread publisherThread = new Thread(() -> {
                try {
                    finishOk.set(
                        (Boolean) finishMethod.invoke(updater, id, "race.zip", "1.0.0", "", checksum, false, false, null, finalization)
                    );
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            final CompletableFuture<BundleInfo> pendingFuture = new CompletableFuture<>();
            final AtomicReference<BundleInfo> fallbackResult = new AtomicReference<>();
            final AtomicReference<Throwable> fallbackError = new AtomicReference<>();
            final CountDownLatch fallbackStarted = new CountDownLatch(1);
            final Thread waiterThread = new Thread(() -> {
                fallbackStarted.countDown();
                try {
                    if (interruptCase) {
                        fallbackResult.set(
                            updater.resolveFinalizedBundleOnInterrupt(id, pendingFuture, decision, new InterruptedException("interrupted"))
                        );
                    } else {
                        fallbackResult.set(
                            updater.resolveFinalizedBundleWithinDeadline(
                                id,
                                pendingFuture,
                                System.nanoTime() - 1L,
                                decision,
                                new java.util.concurrent.TimeoutException("timed out")
                            )
                        );
                    }
                } catch (Throwable t) {
                    fallbackError.set(t);
                }
            });

            try {
                publisherThread.start();
                assertTrue("finishDownload must reach SharedPreferences.commit()", commitEntered.await(5, TimeUnit.SECONDS));
                // Verify in-memory prefs ALREADY expose PENDING while state is PUBLISHING before commit() returns false.
                assertEquals(CapgoUpdater.DownloadTerminalDecision.PUBLISHING, decision.get());
                assertEquals(BundleStatus.PENDING, updater.getBundleInfo(id).getStatus());

                waiterThread.start();
                assertTrue(fallbackStarted.await(5, TimeUnit.SECONDS));
                // Waiter MUST finish promptly while finishDownload() is still stalled inside commit() holding deleteLock,
                // proving neither timeout nor interruption blocks on deleteLock past the deadline.
                waiterThread.join(2_000);
                assertFalse("Fallback must not block on deleteLock while commit() is stalled (" + suffix + ")", waiterThread.isAlive());
                assertNull("Fallback must NOT return uncommitted PENDING bundle (" + suffix + ")", fallbackResult.get());
                assertTrue(
                    "Fallback must throw IOException when commit has not finalized (" + suffix + "), got: " + fallbackError.get(),
                    fallbackError.get() instanceof IOException
                );

                // Now let commit() fail and verify finishDownload() aborts publication and cleans bundleDir.
                releaseCommit.countDown();
                publisherThread.join(5_000);

                assertEquals(Boolean.FALSE, finishOk.get());
                assertFalse(
                    "bundleDir must be deleted after aborted publication (" + suffix + ")",
                    new File(new File(docs, "versions"), id).exists()
                );
                assertEquals(
                    "Failed publication must not leave an in-memory PENDING row with no bundle files (" + suffix + ")",
                    BundleStatus.ERROR,
                    updater.getBundleInfo(id).getStatus()
                );
            } finally {
                releaseCommit.countDown();
                publisherThread.join(5_000);
                waiterThread.join(5_000);
                updater.shutdown(false);
            }
        }
    }

    @Test
    public void finalizedFallbackRespectsDeadlineAndInterruptionWhenAnotherThreadHoldsDeleteLock() throws Exception {
        Context appContext = RuntimeEnvironment.getApplication();
        File docs = temporary.newFolder("docs-finalized-lock-contention");
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.appContext = appContext;
        updater.documentsDir = docs;
        updater.prefs = appContext.getSharedPreferences("finalized-lock-contention-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();
        final String id = "finlock001";
        updater.saveBundleInfo(id, new BundleInfo(id, "1.0.0", BundleStatus.PENDING, new Date(), "abc"));

        final AtomicReference<CapgoUpdater.DownloadTerminalDecision> finalized = new AtomicReference<>(
            CapgoUpdater.DownloadTerminalDecision.FINALIZED
        );
        final CompletableFuture<BundleInfo> incompleteFuture = new CompletableFuture<>();
        final CountDownLatch lockAcquired = new CountDownLatch(1);
        final CountDownLatch releaseLock = new CountDownLatch(1);
        final Thread lockHolder = new Thread(() -> {
            CapgoUpdater.deleteLock.lock();
            try {
                lockAcquired.countDown();
                releaseLock.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                CapgoUpdater.deleteLock.unlock();
            }
        });

        try {
            lockHolder.start();
            assertTrue("Contending thread must acquire deleteLock", lockAcquired.await(5, TimeUnit.SECONDS));

            // 1. Timeout fallback with expired deadline must not block on deleteLock.
            final AtomicReference<Throwable> timeoutErr = new AtomicReference<>();
            final Thread timeoutWaiter = new Thread(() -> {
                try {
                    updater.resolveFinalizedBundleWithinDeadline(
                        id,
                        incompleteFuture,
                        System.nanoTime() - 1L,
                        finalized,
                        new java.util.concurrent.TimeoutException("timed out")
                    );
                } catch (Throwable t) {
                    timeoutErr.set(t);
                }
            });
            timeoutWaiter.start();
            timeoutWaiter.join(2_000);
            assertFalse("Timeout fallback must not block on contended deleteLock", timeoutWaiter.isAlive());
            assertTrue("Timeout fallback must throw IOException", timeoutErr.get() instanceof IOException);

            // 2. Timeout fallback with short remaining deadline must stop at deadline instead of blocking indefinitely.
            final AtomicReference<Throwable> boundedErr = new AtomicReference<>();
            final Thread boundedWaiter = new Thread(() -> {
                try {
                    updater.resolveFinalizedBundleWithinDeadline(
                        id,
                        incompleteFuture,
                        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(40L),
                        finalized,
                        new java.util.concurrent.TimeoutException("timed out")
                    );
                } catch (Throwable t) {
                    boundedErr.set(t);
                }
            });
            boundedWaiter.start();
            boundedWaiter.join(2_000);
            assertFalse("Bounded timeout fallback must stop at deadline on contended deleteLock", boundedWaiter.isAlive());
            assertTrue("Bounded timeout fallback must throw IOException", boundedErr.get() instanceof IOException);

            // 3. Interrupt fallback must return immediately without blocking on contended deleteLock.
            final AtomicReference<Throwable> interruptErr = new AtomicReference<>();
            final Thread interruptWaiter = new Thread(() -> {
                try {
                    updater.resolveFinalizedBundleOnInterrupt(id, incompleteFuture, finalized, new InterruptedException("interrupted"));
                } catch (Throwable t) {
                    interruptErr.set(t);
                }
            });
            interruptWaiter.start();
            interruptWaiter.join(2_000);
            assertFalse("Interrupt fallback must not block on contended deleteLock", interruptWaiter.isAlive());
            assertTrue("Interrupt fallback must throw IOException", interruptErr.get() instanceof IOException);

            // 4. Once deleteLock is released, FINALIZED fallback returns the committed PENDING bundle,
            // and after deletion returns null (throwing IOException).
            releaseLock.countDown();
            lockHolder.join(5_000);
            final BundleInfo committed = updater.resolveFinalizedBundleWithinDeadline(
                id,
                incompleteFuture,
                System.nanoTime() - 1L,
                finalized,
                new java.util.concurrent.TimeoutException("timed out")
            );
            assertNotNull("Uncontended FINALIZED fallback must return committed bundle", committed);
            assertEquals(BundleStatus.PENDING, committed.getStatus());

            updater.saveBundleInfo(id, null);
            assertThrows(IOException.class, () ->
                updater.resolveFinalizedBundleOnInterrupt(id, incompleteFuture, finalized, new InterruptedException("interrupted"))
            );

            // 5. Even when downloadFuture already completed with the published bundle, deletion must prevent
            // both interrupt and timeout fallbacks (even with remaining deadline) from returning the deleted bundle ID.
            final CompletableFuture<BundleInfo> completedFuture = CompletableFuture.completedFuture(committed);
            assertThrows(IOException.class, () ->
                updater.resolveFinalizedBundleOnInterrupt(id, completedFuture, finalized, new InterruptedException("interrupted"))
            );
            assertThrows(IOException.class, () ->
                updater.resolveFinalizedBundleWithinDeadline(
                    id,
                    completedFuture,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(1L),
                    finalized,
                    new java.util.concurrent.TimeoutException("timed out")
                )
            );

            // 6. markDownloadErrorUnlessDeleted must not block the waiter when deleteLock is contended past deadline / on interrupt.
            final String errId = "errlock001";
            updater.saveBundleInfo(errId, new BundleInfo(errId, "1.0.0", BundleStatus.DOWNLOADING, new Date(), ""));
            final CountDownLatch errLockHeld = new CountDownLatch(1);
            final CountDownLatch errLockRelease = new CountDownLatch(1);
            final Thread errLockHolder = new Thread(() -> {
                CapgoUpdater.deleteLock.lock();
                try {
                    errLockHeld.countDown();
                    errLockRelease.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    CapgoUpdater.deleteLock.unlock();
                }
            });
            try {
                errLockHolder.start();
                assertTrue(errLockHeld.await(5, TimeUnit.SECONDS));
                final Thread nonBlockingMarker = new Thread(() ->
                    updater.markDownloadErrorUnlessDeleted(errId, "1.0.0", System.nanoTime() - 1L, false)
                );
                nonBlockingMarker.start();
                nonBlockingMarker.join(2_000);
                assertFalse(
                    "markDownloadErrorUnlessDeleted must not block past deadline on contended deleteLock",
                    nonBlockingMarker.isAlive()
                );
            } finally {
                errLockRelease.countDown();
                errLockHolder.join(5_000);
            }

            // 7. Even when deleteLock is uncontended, a deadline-bound caller must defer SharedPreferences.commit()
            // off the waiter thread so stalled disk I/O cannot hold the caller past its deadline.
            final CountDownLatch stalledCommitEntered = new CountDownLatch(1);
            final CountDownLatch stalledCommitRelease = new CountDownLatch(1);
            final SharedPreferences stallingPrefs = mock(SharedPreferences.class);
            when(stallingPrefs.contains(anyString())).thenReturn(true);
            when(stallingPrefs.getString(anyString(), anyString())).thenAnswer((inv) ->
                new BundleInfo("stall00001", "1.0.0", BundleStatus.DOWNLOADING, new Date(), "").toString()
            );
            when(stallingPrefs.edit()).thenAnswer((inv) -> {
                final SharedPreferences.Editor ed = mock(SharedPreferences.Editor.class);
                when(ed.putString(anyString(), anyString())).thenReturn(ed);
                when(ed.remove(anyString())).thenReturn(ed);
                when(ed.commit()).thenAnswer((cInv) -> {
                    stalledCommitEntered.countDown();
                    stalledCommitRelease.await(10, TimeUnit.SECONDS);
                    return true;
                });
                return ed;
            });
            final CapgoUpdater stallingUpdater = new CapgoUpdater(new Logger("test"));
            stallingUpdater.appContext = appContext;
            stallingUpdater.documentsDir = docs;
            stallingUpdater.prefs = stallingPrefs;
            stallingUpdater.editor = stallingPrefs.edit();
            try {
                final Thread deadlineCaller = new Thread(() ->
                    stallingUpdater.markDownloadErrorUnlessDeleted("stall00001", "1.0.0", System.nanoTime() - 1L, false)
                );
                deadlineCaller.start();
                deadlineCaller.join(2_000);
                assertFalse(
                    "Deadline-bound markDownloadErrorUnlessDeleted must defer commit() even when deleteLock is free",
                    deadlineCaller.isAlive()
                );
                assertTrue(
                    "Deferred persistence task must run commit() on background I/O executor",
                    stalledCommitEntered.await(5, TimeUnit.SECONDS)
                );
            } finally {
                stalledCommitRelease.countDown();
                stallingUpdater.shutdown(false);
            }

            // 8. Unpublished failed-publication PENDING row is replaced with ERROR when allowOverwriteUnpublishedPending=true,
            // while a published PENDING row stays protected when allowOverwriteUnpublishedPending=false and DELETED stays protected always.
            final String pubPendingId = "pubpend001";
            updater.saveBundleInfo(pubPendingId, new BundleInfo(pubPendingId, "1.0.0", BundleStatus.PENDING, new Date(), "abc"));
            updater.markDownloadErrorUnlessDeleted(pubPendingId, "1.0.0", false);
            assertEquals(BundleStatus.PENDING, updater.getBundleInfo(pubPendingId).getStatus());
            updater.markDownloadErrorUnlessDeleted(pubPendingId, "1.0.0", true);
            assertEquals(BundleStatus.ERROR, updater.getBundleInfo(pubPendingId).getStatus());

            final String deletedId = "pubdel0001";
            updater.saveBundleInfo(deletedId, new BundleInfo(deletedId, "1.0.0", BundleStatus.DELETED, new Date(), ""));
            updater.markDownloadErrorUnlessDeleted(deletedId, "1.0.0", true);
            assertEquals(BundleStatus.DELETED, updater.getBundleInfo(deletedId).getStatus());
        } finally {
            releaseLock.countDown();
            lockHolder.join(5_000);
            updater.shutdown(false);
        }
    }

    @Test
    public void failedSetNextBundleCommitRecordsInstallDispatchFailureWhilePreservingBundle() throws Exception {
        File docs = temporary.newFolder("docs-setnext-fail");
        File zipFile = new File(docs, "setnext.zip");
        writeSimpleZip(zipFile, "index.html", "setnext-content");
        String checksum = CryptoCipher.calcChecksum(zipFile);

        CapgoUpdater updater = spy(new CapgoUpdater(new Logger("test")));
        updater.documentsDir = docs;
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("setnext-fail-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();
        updater.directUpdate = false;
        updater.saveBundleInfo("snfail0001", new BundleInfo("snfail0001", "1.0.0", BundleStatus.DOWNLOADING, new Date(), ""));
        doReturn(false).when(updater).setNextBundle("snfail0001");

        Method register = CapgoUpdater.class.getDeclaredMethod("registerDownloadFinalization", String.class, boolean.class);
        register.setAccessible(true);
        Object finalization = register.invoke(updater, "snfail0001", false);

        Method finishMethod = CapgoUpdater.class.getDeclaredMethod(
            "finishDownload",
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            Boolean.class,
            Boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class,
            finalization.getClass()
        );
        finishMethod.setAccessible(true);

        Boolean ok = (Boolean) finishMethod.invoke(
            updater,
            "snfail0001",
            "setnext.zip",
            "1.0.0",
            "",
            checksum,
            true,
            false,
            null,
            finalization
        );
        assertTrue("Published bundle remains successful even when setNextBundle commit fails", ok);
        Field failedField = finalization.getClass().getDeclaredField("installDispatchFailed");
        failedField.setAccessible(true);
        assertTrue("installDispatchFailed must be true when setNextBundle returns false", failedField.getBoolean(finalization));
        assertTrue("Published bundleDir must be preserved", new File(new File(docs, "versions"), "snfail0001").isDirectory());
        assertEquals(BundleStatus.PENDING, updater.getBundleInfo("snfail0001").getStatus());
        updater.shutdown(false);
    }

    @Test
    public void unreportedFallbackFailureThrowsPlainIoExceptionWhileReportedFailureThrowsReportedException() throws Exception {
        Context appContext = RuntimeEnvironment.getApplication();
        File docs = temporary.newFolder("docs-report-flag");
        CapgoUpdater updater = spy(new CapgoUpdater(new Logger("test")));
        updater.appContext = appContext;
        updater.documentsDir = docs;
        updater.prefs = appContext.getSharedPreferences("report-flag-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();
        updater.builtinMinimum = false;

        Field ioField = CapgoUpdater.class.getDeclaredField("io");
        ioField.setAccessible(true);
        ioField.set(
            updater,
            new java.util.concurrent.AbstractExecutorService() {
                @Override
                public void shutdown() {}

                @Override
                public List<Runnable> shutdownNow() {
                    return Collections.emptyList();
                }

                @Override
                public boolean isShutdown() {
                    return false;
                }

                @Override
                public boolean isTerminated() {
                    return false;
                }

                @Override
                public boolean awaitTermination(long timeout, TimeUnit unit) {
                    return true;
                }

                @Override
                public void execute(Runnable command) {
                    command.run();
                }
            }
        );

        Method awaitManual = CapgoUpdater.class.getDeclaredMethod(
            "awaitManualDownload",
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            JSONArray.class
        );
        awaitManual.setAccessible(true);

        try (
            org.mockito.MockedStatic<WorkManager> wmStatic = org.mockito.Mockito.mockStatic(WorkManager.class);
            org.mockito.MockedStatic<DownloadWorkerManager> dwmStatic = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)
        ) {
            WorkManager mockWm = mock(WorkManager.class);
            wmStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(mockWm);

            // Case 1: Cleanup throws BEFORE observer emits downloadFailed -> caller gets plain IOException (NOT ReportedDownloadFailureException)
            // Bound downloadFuture.get() to a short test deadline so missing observer settlement fails promptly instead of waiting 10 minutes.
            org.mockito.Mockito.doAnswer((inv) ->
                new CompletableFuture<BundleInfo>() {
                    @Override
                    public BundleInfo get(long timeout, TimeUnit unit)
                        throws InterruptedException, java.util.concurrent.ExecutionException, java.util.concurrent.TimeoutException {
                        return super.get(Math.min(unit.toMillis(timeout), 2_000L), TimeUnit.MILLISECONDS);
                    }
                }
            )
                .when(updater)
                .newDownloadFuture();
            String idUnreported = "unrep00001";
            updater.saveBundleInfo(idUnreported, new BundleInfo(idUnreported, "9.0.0", BundleStatus.DOWNLOADING, new Date(), ""));
            doThrow(new RuntimeException("cleanup threw before reporting"))
                .when(updater)
                .cleanupManifestStagingAfterDownloadFailed(idUnreported, "dest1", true);

            MutableLiveData<List<WorkInfo>> live1 = new MutableLiveData<>();
            when(mockWm.getWorkInfosForUniqueWorkLiveData("bundle_" + idUnreported + "_9.0.0")).thenReturn(live1);
            dwmStatic
                .when(() ->
                    DownloadWorkerManager.enqueueDownload(
                        any(),
                        any(),
                        org.mockito.ArgumentMatchers.eq(idUnreported),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        anyBoolean(),
                        anyBoolean(),
                        any(),
                        any(),
                        anyBoolean(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        anyBoolean(),
                        org.mockito.ArgumentMatchers.anyLong(),
                        any(),
                        any(),
                        any(),
                        anyBoolean()
                    )
                )
                .thenAnswer((inv) -> {
                    MockDownloadSubmission.observe(inv);
                    org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                    WorkInfo failed = mock(WorkInfo.class);
                    when(failed.getState()).thenReturn(WorkInfo.State.FAILED);
                    when(failed.getProgress()).thenReturn(Data.EMPTY);
                    when(failed.getOutputData()).thenReturn(
                        new Data.Builder()
                            .putString(DownloadService.ERROR, "worker_err")
                            .putString(DownloadService.VERSION, "9.0.0")
                            .putString(DownloadService.FILEDEST, "dest1")
                            .putBoolean(DownloadService.IS_MANIFEST, true)
                            .build()
                    );
                    live1.setValue(Collections.singletonList(failed));
                    return null;
                });

            InvocationTargetException ex1 = assertThrows(InvocationTargetException.class, () ->
                awaitManual.invoke(
                    updater,
                    idUnreported,
                    "https://example.com/update",
                    "dest1",
                    "9.0.0",
                    "",
                    "",
                    new JSONArray(
                        "[{\"file_name\":\"index.html\",\"file_hash\":\"" +
                            "a".repeat(64) +
                            "\",\"download_url\":\"https://example.com/index.html\"}]"
                    )
                )
            );
            assertTrue(ex1.getCause() instanceof IOException);
            assertFalse(
                "Unreported fallback failure must NOT throw ReportedDownloadFailureException",
                ex1.getCause() instanceof CapgoUpdater.ReportedDownloadFailureException
            );
            assertFalse(
                "Unreported fallback failure must be settled by the FAILED observer, not a timeout",
                ex1.getCause().getCause() instanceof java.util.concurrent.TimeoutException
            );
            assertEquals("Download failed with status: error", ex1.getCause().getMessage());

            // Case 2: Normal FAILED observer emits downloadFailed -> caller gets ReportedDownloadFailureException
            String idReported = "rep0000002";
            updater.saveBundleInfo(idReported, new BundleInfo(idReported, "9.1.0", BundleStatus.DOWNLOADING, new Date(), ""));
            updater.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
            org.mockito.Mockito.doAnswer((call) -> {
                updater.prepareResetStateForTransition();
                return call.callRealMethod();
            })
                .when(updater)
                .saveDownloadDestination(idReported, "dest2", true, 0L);
            MutableLiveData<List<WorkInfo>> live2 = new MutableLiveData<>();
            when(mockWm.getWorkInfosForUniqueWorkLiveData("bundle_" + idReported + "_9.1.0")).thenReturn(live2);
            dwmStatic
                .when(() ->
                    DownloadWorkerManager.enqueueDownload(
                        any(),
                        any(),
                        org.mockito.ArgumentMatchers.eq(idReported),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        anyBoolean(),
                        anyBoolean(),
                        any(),
                        any(),
                        anyBoolean(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        anyBoolean(),
                        org.mockito.ArgumentMatchers.anyLong(),
                        any(),
                        any(),
                        any(),
                        anyBoolean()
                    )
                )
                .thenAnswer((inv) -> {
                    MockDownloadSubmission.observe(inv);
                    assertEquals(1L, updater.prefs.getLong(CapgoUpdater.RESET_GENERATION, 0));
                    assertEquals(0L, (long) inv.<Long>getArgument(23));
                    org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                    WorkInfo failed = mock(WorkInfo.class);
                    when(failed.getState()).thenReturn(WorkInfo.State.FAILED);
                    when(failed.getProgress()).thenReturn(Data.EMPTY);
                    when(failed.getOutputData()).thenReturn(
                        new Data.Builder()
                            .putString(DownloadService.ERROR, "worker_err")
                            .putString(DownloadService.VERSION, "9.1.0")
                            .putString(DownloadService.FILEDEST, "dest2")
                            .putBoolean(DownloadService.IS_MANIFEST, true)
                            .build()
                    );
                    live2.setValue(Collections.singletonList(failed));
                    return null;
                });

            InvocationTargetException ex2 = assertThrows(InvocationTargetException.class, () ->
                awaitManual.invoke(
                    updater,
                    idReported,
                    "https://example.com/update",
                    "dest2",
                    "9.1.0",
                    "",
                    "",
                    new JSONArray(
                        "[{\"file_name\":\"index.html\",\"file_hash\":\"" +
                            "a".repeat(64) +
                            "\",\"download_url\":\"https://example.com/index.html\"}]"
                    )
                )
            );
            assertTrue(
                "Reported observer failure must throw ReportedDownloadFailureException to suppress duplicates",
                ex2.getCause() instanceof CapgoUpdater.ReportedDownloadFailureException
            );
        } finally {
            updater.shutdown(false);
        }
    }

    @Test
    public void installDispatchFailureAfterPublicationPreservesBundleAndReleasesLaunchReadiness() throws Exception {
        Context appContext = RuntimeEnvironment.getApplication();
        File docs = temporary.newFolder("docs-dispatch-fail");
        CapgoUpdater updater = spy(new CapgoUpdater(new Logger("test")));
        updater.appContext = appContext;
        updater.documentsDir = docs;
        updater.prefs = appContext.getSharedPreferences("dispatch-fail-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();
        updater.CAP_SERVER_PATH = "serverBasePath";

        Field ioField = CapgoUpdater.class.getDeclaredField("io");
        ioField.setAccessible(true);
        ioField.set(
            updater,
            new java.util.concurrent.AbstractExecutorService() {
                @Override
                public void shutdown() {}

                @Override
                public List<Runnable> shutdownNow() {
                    return Collections.emptyList();
                }

                @Override
                public boolean isShutdown() {
                    return false;
                }

                @Override
                public boolean isTerminated() {
                    return false;
                }

                @Override
                public boolean awaitTermination(long timeout, TimeUnit unit) {
                    return true;
                }

                @Override
                public void execute(Runnable command) {
                    command.run();
                }
            }
        );

        String id = "dispFail01";
        updater.saveBundleInfo(id, new BundleInfo(id, "10.0.0", BundleStatus.DOWNLOADING, new Date(), ""));
        File zipFile = new File(docs, "disp.zip");
        writeSimpleZip(zipFile, "index.html", "dispatch-bundle");
        String checksum = CryptoCipher.calcChecksum(zipFile);

        CapgoUpdater.BackgroundDownloadContext bgCtx = new CapgoUpdater.BackgroundDownloadContext(1L, true);
        doThrow(new RuntimeException("install thread failed"))
            .when(updater)
            .directUpdateFinish(any(BundleInfo.class), org.mockito.ArgumentMatchers.eq(bgCtx));

        MutableLiveData<List<WorkInfo>> liveData = new MutableLiveData<>();
        WorkManager mockWm = mock(WorkManager.class);
        when(mockWm.getWorkInfosForUniqueWorkLiveData("bundle_" + id + "_10.0.0")).thenReturn(liveData);

        Method observe = CapgoUpdater.class.getDeclaredMethod(
            "observeWorkProgress",
            Context.class,
            String.class,
            String.class,
            boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class
        );
        observe.setAccessible(true);

        try (
            org.mockito.MockedStatic<WorkManager> wmStatic = org.mockito.Mockito.mockStatic(WorkManager.class);
            org.mockito.MockedStatic<DownloadWorkerManager> dwmStatic = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)
        ) {
            wmStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(mockWm);
            observe.invoke(updater, appContext, id, "10.0.0", true, bgCtx);
            org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

            WorkInfo succeeded = mock(WorkInfo.class);
            when(succeeded.getState()).thenReturn(WorkInfo.State.SUCCEEDED);
            when(succeeded.getProgress()).thenReturn(Data.EMPTY);
            when(succeeded.getOutputData()).thenReturn(
                new Data.Builder()
                    .putString(DownloadService.FILEDEST, "disp.zip")
                    .putString(DownloadService.VERSION, "10.0.0")
                    .putString(DownloadService.SESSIONKEY, "")
                    .putString(DownloadService.CHECKSUM, checksum)
                    .putBoolean(DownloadService.IS_MANIFEST, false)
                    .build()
            );
            liveData.setValue(Collections.singletonList(succeeded));

            // Published bundle stays intact and PENDING
            assertEquals(BundleStatus.PENDING, updater.getBundleInfo(id).getStatus());
            assertTrue(new File(new File(new File(docs, "versions"), id), "index.html").isFile());
            // Launch readiness was released on the current bundle because install dispatch failed
            verify(updater, times(1)).backgroundDownloadSettled(
                org.mockito.ArgumentMatchers.eq(updater.getCurrentBundle()),
                anyString(),
                org.mockito.ArgumentMatchers.eq(bgCtx)
            );
            verify(updater, times(1)).sendStats("install_dispatch_fail", "10.0.0");
        } finally {
            updater.shutdown(false);
        }
    }

    @Test
    public void backgroundPostPublicationExceptionPreservesPublishedPendingBundle() throws Exception {
        Context appContext = RuntimeEnvironment.getApplication();
        File docs = temporary.newFolder("docs-bg-post-pub");
        File zipFile = new File(docs, "bgpost.zip");
        writeSimpleZip(zipFile, "index.html", "bg-post-pub-content");
        String checksum = CryptoCipher.calcChecksum(zipFile);

        CapgoUpdater updater = spy(new CapgoUpdater(new Logger("test")));
        updater.appContext = appContext;
        updater.documentsDir = docs;
        updater.prefs = appContext.getSharedPreferences("bg-post-pub-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();
        updater.directUpdate = false;

        Field ioField = CapgoUpdater.class.getDeclaredField("io");
        ioField.setAccessible(true);
        ioField.set(
            updater,
            new java.util.concurrent.AbstractExecutorService() {
                @Override
                public void shutdown() {}

                @Override
                public List<Runnable> shutdownNow() {
                    return Collections.emptyList();
                }

                @Override
                public boolean isShutdown() {
                    return false;
                }

                @Override
                public boolean isTerminated() {
                    return false;
                }

                @Override
                public boolean awaitTermination(long timeout, TimeUnit unit) {
                    return true;
                }

                @Override
                public void execute(Runnable command) {
                    command.run();
                }
            }
        );

        final String id = "bgpost0001";
        updater.saveBundleInfo(id, new BundleInfo(id, "10.1.0", BundleStatus.DOWNLOADING, new Date(), ""));
        CapgoUpdater.BackgroundDownloadContext bgCtx = new CapgoUpdater.BackgroundDownloadContext(2L, false);

        MutableLiveData<List<WorkInfo>> liveData = new MutableLiveData<>();
        WorkManager mockWm = mock(WorkManager.class);
        when(mockWm.getWorkInfosForUniqueWorkLiveData("bundle_" + id + "_10.1.0")).thenReturn(liveData);

        Method observe = CapgoUpdater.class.getDeclaredMethod(
            "observeWorkProgress",
            Context.class,
            String.class,
            String.class,
            boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class
        );
        observe.setAccessible(true);

        try (
            org.mockito.MockedStatic<WorkManager> wmStatic = org.mockito.Mockito.mockStatic(WorkManager.class);
            org.mockito.MockedStatic<DownloadWorkerManager> dwmStatic = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)
        ) {
            wmStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(mockWm);
            doThrow(new RuntimeException("cleanup failed after publication")).doCallRealMethod().when(updater).clearManifestStagingDest(id);

            observe.invoke(updater, appContext, id, "10.1.0", false, bgCtx);
            org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

            WorkInfo succeeded = mock(WorkInfo.class);
            when(succeeded.getState()).thenReturn(WorkInfo.State.SUCCEEDED);
            when(succeeded.getProgress()).thenReturn(Data.EMPTY);
            when(succeeded.getOutputData()).thenReturn(
                new Data.Builder()
                    .putString(DownloadService.FILEDEST, "bgpost.zip")
                    .putString(DownloadService.VERSION, "10.1.0")
                    .putString(DownloadService.SESSIONKEY, "")
                    .putString(DownloadService.CHECKSUM, checksum)
                    .putBoolean(DownloadService.IS_MANIFEST, false)
                    .build()
            );
            liveData.setValue(Collections.singletonList(succeeded));

            dwmStatic.verify(
                () -> DownloadWorkerManager.cancelBundleDownload(any(Context.class), org.mockito.ArgumentMatchers.eq(id), anyString()),
                times(0)
            );
            // Background finalization has no terminalDecision, so DownloadFinalization must still track published=true
            // and prevent the post-publication catch block from overwriting the committed PENDING row with ERROR.
            assertEquals(BundleStatus.PENDING, updater.getBundleInfo(id).getStatus());
            assertTrue(new File(new File(new File(docs, "versions"), id), "index.html").isFile());
            verify(updater, times(1)).backgroundDownloadSettled(
                org.mockito.ArgumentMatchers.eq(updater.getCurrentBundle()),
                anyString(),
                org.mockito.ArgumentMatchers.eq(bgCtx)
            );
        } finally {
            updater.shutdown(false);
        }
    }

    @Test
    public void failedObserverSkipsStagingCleanupWhenIncompleteDrainIsSet() throws Exception {
        Context appContext = RuntimeEnvironment.getApplication();
        File docs = temporary.newFolder("docs-inc-drain");
        CapgoUpdater updater = spy(new CapgoUpdater(new Logger("test")));
        updater.appContext = appContext;
        updater.documentsDir = docs;
        updater.prefs = appContext.getSharedPreferences("inc-drain-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();

        Field ioField = CapgoUpdater.class.getDeclaredField("io");
        ioField.setAccessible(true);
        ioField.set(
            updater,
            new java.util.concurrent.AbstractExecutorService() {
                @Override
                public void shutdown() {}

                @Override
                public List<Runnable> shutdownNow() {
                    return Collections.emptyList();
                }

                @Override
                public boolean isShutdown() {
                    return false;
                }

                @Override
                public boolean isTerminated() {
                    return false;
                }

                @Override
                public boolean awaitTermination(long timeout, TimeUnit unit) {
                    return true;
                }

                @Override
                public void execute(Runnable command) {
                    command.run();
                }
            }
        );

        String id = "incdrn0001";
        String stagingName = "capgo_manifest_incdrn01";
        File stagingDir = new File(docs, stagingName);
        assertTrue(stagingDir.mkdirs());
        Files.write(new File(stagingDir, "index.html").toPath(), "in-flight".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        updater.saveBundleInfo(id, new BundleInfo(id, "11.0.0", BundleStatus.DOWNLOADING, new Date(), ""));

        MutableLiveData<List<WorkInfo>> liveData = new MutableLiveData<>();
        WorkManager mockWm = mock(WorkManager.class);
        when(mockWm.getWorkInfosForUniqueWorkLiveData("bundle_" + id + "_11.0.0")).thenReturn(liveData);

        Method observe = CapgoUpdater.class.getDeclaredMethod(
            "observeWorkProgress",
            Context.class,
            String.class,
            String.class,
            boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class
        );
        observe.setAccessible(true);

        try (
            org.mockito.MockedStatic<WorkManager> wmStatic = org.mockito.Mockito.mockStatic(WorkManager.class);
            org.mockito.MockedStatic<DownloadWorkerManager> dwmStatic = org.mockito.Mockito.mockStatic(DownloadWorkerManager.class)
        ) {
            wmStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(mockWm);
            observe.invoke(updater, appContext, id, "11.0.0", false, null);
            org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

            WorkInfo failed = mock(WorkInfo.class);
            when(failed.getState()).thenReturn(WorkInfo.State.FAILED);
            when(failed.getProgress()).thenReturn(Data.EMPTY);
            when(failed.getOutputData()).thenReturn(
                new Data.Builder()
                    .putString(DownloadService.ERROR, "incomplete_drain")
                    .putString(DownloadService.VERSION, "11.0.0")
                    .putString(DownloadService.FILEDEST, stagingName)
                    .putBoolean(DownloadService.IS_MANIFEST, true)
                    .putBoolean(DownloadService.INCOMPLETE_DRAIN, true)
                    .build()
            );
            liveData.setValue(Collections.singletonList(failed));

            assertTrue("FAILED observer must skip deleting staging when INCOMPLETE_DRAIN is set", stagingDir.isDirectory());
            verify(updater, times(0)).cleanupManifestStagingAfterDownloadFailed(anyString(), anyString(), anyBoolean());
            assertEquals(BundleStatus.ERROR, updater.getBundleInfo(id).getStatus());
        } finally {
            updater.shutdown(false);
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private DownloadService createDownloadServiceMock() {
        DownloadService service = mock(DownloadService.class);
        when(service.setProgressAsync(any())).thenReturn(DownloadProgressTest.ProgressWrite.done());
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

    @Test
    public void manualTimeoutDuringPublishingRollsBackCommittedBundleAndManifestRunProtectsStaging() throws Exception {
        // 1. Finding 4 (PRRT_kwDOGRP_2c7ANJ8b): deleteManifestStagingFolderAt skips deletion while another run owns dest.
        final File docs = temporary.newFolder("docs-manifest-run-guard");
        final String stagingDest = CapgoUpdater.MANIFEST_STAGING_PREFIX + "AbCd123456";
        final File stagingDir = new File(docs, stagingDest);
        assertTrue(stagingDir.mkdirs());
        assertTrue(new File(stagingDir, "index.html").createNewFile());
        DownloadService.registerManifestStagingRun(stagingDest);
        try {
            CapgoUpdater.deleteManifestStagingFolderAt(docs, stagingDest, new Logger("test"));
            assertTrue("Active manifest run must protect its staging folder from stale run cleanup", stagingDir.exists());
        } finally {
            DownloadService.unregisterManifestStagingRun(stagingDest);
        }
        CapgoUpdater.deleteManifestStagingFolderAt(docs, stagingDest, new Logger("test"));
        assertFalse("Staging folder must be deleted once no active run owns it", stagingDir.exists());

        // 2. Finding 7 (PRRT_kwDOGRP_2c7ANJ8j): isReusableCacheFile enforces the same max size cap as worker installation.
        final File oversizedMock = mock(File.class);
        when(oversizedMock.isFile()).thenReturn(true);
        when(oversizedMock.length()).thenReturn(DownloadService.MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES + 1L);
        assertFalse(
            "Cache files larger than MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES must not be treated as reusable",
            CapgoUpdater.isReusableCacheFile(oversizedMock, "a".repeat(64))
        );

        // 3. Finding 2 (PRRT_kwDOGRP_2c7ANJ8X): If manual waiter times out while finishDownload is in PUBLISHING,
        // even when SharedPreferences.commit() subsequently returns true, finishDownload rolls back metadata/files
        // and returns false so one attempt cannot both fail download() and publish PENDING / updateAvailable.
        final File pubDocs = temporary.newFolder("docs-pub-timeout-race");
        final String id = "pubRace001";
        final File zipFile = new File(pubDocs, "race.zip");
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(new FileOutputStream(zipFile))) {
            zos.putNextEntry(new java.util.zip.ZipEntry("index.html"));
            zos.write("<html>ok</html>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        final String checksum = CryptoCipher.calcChecksum(zipFile);

        final java.util.Map<String, String> backingMap = new java.util.concurrent.ConcurrentHashMap<>();
        backingMap.put(id + "_info", new BundleInfo(id, "1.0.0", BundleStatus.DOWNLOADING, new Date(), "").toString());
        final CountDownLatch commitEntered = new CountDownLatch(1);
        final CountDownLatch releaseCommit = new CountDownLatch(1);
        final SharedPreferences prefs = mock(SharedPreferences.class);
        when(prefs.contains(anyString())).thenAnswer((inv) -> backingMap.containsKey(inv.getArgument(0)));
        when(prefs.getString(anyString(), org.mockito.ArgumentMatchers.nullable(String.class))).thenAnswer((inv) -> {
            final String val = backingMap.get(inv.getArgument(0));
            return val != null ? val : inv.getArgument(1);
        });
        final AtomicBoolean firstInfoCommit = new AtomicBoolean(true);
        when(prefs.edit()).thenAnswer((inv) -> {
            final java.util.Map<String, String> writes = new HashMap<>();
            final Set<String> removals = new java.util.HashSet<>();
            final SharedPreferences.Editor ed = mock(SharedPreferences.Editor.class);
            when(ed.putString(anyString(), anyString())).thenAnswer((p) -> {
                writes.put(p.getArgument(0), p.getArgument(1));
                removals.remove(p.getArgument(0));
                return ed;
            });
            when(ed.remove(anyString())).thenAnswer((r) -> {
                removals.add(r.getArgument(0));
                writes.remove(r.getArgument(0));
                return ed;
            });
            when(ed.commit()).thenAnswer((c) -> {
                for (final String k : removals) {
                    backingMap.remove(k);
                }
                backingMap.putAll(writes);
                if (writes.containsKey(id + "_info") && firstInfoCommit.compareAndSet(true, false)) {
                    commitEntered.countDown();
                    releaseCommit.await();
                }
                return true;
            });
            return ed;
        });

        final CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.documentsDir = pubDocs;
        updater.prefs = prefs;
        updater.editor = prefs.edit();

        final Field decisionsField = CapgoUpdater.class.getDeclaredField("downloadTerminalDecisions");
        decisionsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        final Map<String, AtomicReference<CapgoUpdater.DownloadTerminalDecision>> decisions = (Map<
            String,
            AtomicReference<CapgoUpdater.DownloadTerminalDecision>
        >) decisionsField.get(updater);
        final AtomicReference<CapgoUpdater.DownloadTerminalDecision> decision = new AtomicReference<>(
            CapgoUpdater.DownloadTerminalDecision.IN_PROGRESS
        );
        decisions.put(id, decision);

        final Method register = CapgoUpdater.class.getDeclaredMethod("registerDownloadFinalization", String.class, boolean.class);
        register.setAccessible(true);
        final Object finalization = register.invoke(updater, id, false);
        final Method finishMethod = CapgoUpdater.class.getDeclaredMethod(
            "finishDownload",
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            Boolean.class,
            Boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class,
            finalization.getClass()
        );
        finishMethod.setAccessible(true);

        final Method unregister = CapgoUpdater.class.getDeclaredMethod("retireDownloadFinalization", finalization.getClass());
        unregister.setAccessible(true);

        final AtomicReference<Boolean> finishOk = new AtomicReference<>();
        final Thread publisherThread = new Thread(() -> {
            try {
                finishOk.set(
                    (Boolean) finishMethod.invoke(updater, id, "race.zip", "1.0.0", "", checksum, false, false, null, finalization)
                );
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        final AtomicReference<Throwable> waiterError = new AtomicReference<>();
        final CountDownLatch waiterStarted = new CountDownLatch(1);
        final Thread waiterThread = new Thread(() -> {
            waiterStarted.countDown();
            try {
                updater.resolveFinalizedBundleWithinDeadline(
                    id,
                    new CompletableFuture<>(),
                    System.nanoTime() - 1L,
                    decision,
                    new java.util.concurrent.TimeoutException("timed out")
                );
            } catch (Throwable t) {
                waiterError.set(t);
            }
        });
        try {
            publisherThread.start();
            assertTrue("finishDownload must enter commit()", commitEntered.await(5, TimeUnit.SECONDS));
            assertEquals(CapgoUpdater.DownloadTerminalDecision.PUBLISHING, decision.get());

            // setNextBundle(id) during PUBLISHING must reject the unpublished bundle immediately
            // while commit() is in flight instead of admitting a bundle that may roll back.
            assertFalse("setNextBundle must reject unpublished bundle while PUBLISHING", updater.setNextBundle(id));
            assertNull("NEXT_VERSION must remain unset while PUBLISHING", updater.getNextBundle());

            // Waiter deadline expires while commit() is in flight -> waiter claims TIMED_OUT and throws IOException
            // without blocking on deleteLock.
            waiterThread.start();
            assertTrue(waiterStarted.await(5, TimeUnit.SECONDS));
            waiterThread.join(2_000);
            assertFalse("Timeout recovery must not block on deleteLock while commit() is stalled", waiterThread.isAlive());
            assertTrue("Timeout recovery must throw IOException, got: " + waiterError.get(), waiterError.get() instanceof IOException);
            assertEquals(CapgoUpdater.DownloadTerminalDecision.TIMED_OUT, decision.get());

            // Now let commit() return true: finishDownload must see tryMarkFinalized() == false, roll back, and NOT publish.
            releaseCommit.countDown();
            publisherThread.join(5_000);

            assertEquals(Boolean.FALSE, finishOk.get());
            assertNull("NEXT_VERSION must not point to rolled-back bundle", updater.getNextBundle());
            assertEquals(BundleStatus.ERROR, updater.getBundleInfo(id).getStatus());
            assertFalse("Timed-out bundle directory must be removed on rollback", new File(new File(pubDocs, "versions"), id).exists());

            // Finalized bundles must remain queueable via setNextBundle even if their finalization is still registered.
            final String finalizedId = "finNext001";
            final File finalizedDir = new File(new File(pubDocs, "versions"), finalizedId);
            assertTrue(finalizedDir.mkdirs());
            Files.write(new File(finalizedDir, "index.html").toPath(), "<html>ok</html>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            updater.saveBundleInfo(finalizedId, new BundleInfo(finalizedId, "2.0.0", BundleStatus.PENDING, new Date(), ""));
            final AtomicReference<CapgoUpdater.DownloadTerminalDecision> finalizedDecision = new AtomicReference<>(
                CapgoUpdater.DownloadTerminalDecision.FINALIZED
            );
            decisions.put(finalizedId, finalizedDecision);
            final Object finalizedReg = register.invoke(updater, finalizedId, false);
            try {
                assertTrue("Finalized bundle must remain queueable", updater.setNextBundle(finalizedId));
                assertNotNull(updater.getNextBundle());
                assertEquals(finalizedId, updater.getNextBundle().getId());
            } finally {
                unregister.invoke(null, finalizedReg);
            }
        } finally {
            releaseCommit.countDown();
            publisherThread.join(5_000);
            waiterThread.join(5_000);
            unregister.invoke(null, finalization);
            updater.shutdown(false);
        }
    }

    @Test
    public void resumedEncryptedManifestDownloadDoesNotRetryOnNoSpaceDuringDecryption() throws Exception {
        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(new Logger("test"));
        Context context = RuntimeEnvironment.getApplication();
        WorkerParameters params = mock(WorkerParameters.class);
        when(params.getId()).thenReturn(UUID.randomUUID());
        when(params.getInputData()).thenReturn(
            new Data.Builder().putString(DownloadService.ID, "enospcEnc1").putString(DownloadService.VERSION, "1.0.0").build()
        );
        DownloadService service = new DownloadService(context, params);

        File targetDir = temporary.newFolder("manifest-enospc-enc");
        File cacheFolder = new File(context.getCacheDir(), "capgo_downloads");
        assertTrue(cacheFolder.exists() || cacheFolder.mkdirs());
        Method downloadOnce = DownloadService.class.getDeclaredMethod(
            "downloadAndVerifyOnce",
            String.class,
            File.class,
            File.class,
            String.class,
            String.class,
            CryptoCipher.DecryptionSession.class,
            boolean.class,
            String.class,
            Semaphore.class,
            long.class
        );
        downloadOnce.setAccessible(true);

        // 1. Resumed encrypted download hitting ENOSPC during decrypt must discard partial and propagate IOException (not DownloadRetryException).
        File target1 = new File(targetDir, "enospc.js");
        String hash1 = "a".repeat(64);
        File partial1 = DownloadService.manifestPartialFile(cacheFolder, service.getId().toString(), hash1, "enospc.js");
        Files.write(partial1.toPath(), "part1".getBytes(StandardCharsets.UTF_8));
        CryptoCipher.DecryptionSession enospcSession = mock(CryptoCipher.DecryptionSession.class);
        when(enospcSession.isEncrypted()).thenReturn(true);
        org.mockito.Mockito.doThrow(new IOException("write failed: ENOSPC (No space left on device)"))
            .when(enospcSession)
            .decryptManifestFile(any(File.class), any(File.class), any(), any());

        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                byte[] tail = "part2".getBytes(StandardCharsets.UTF_8);
                String hdr =
                    "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 5-9/10\r\nContent-Length: " +
                    tail.length +
                    "\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write(tail);
            })
        ) {
            InvocationTargetException ex = assertThrows(InvocationTargetException.class, () ->
                downloadOnce.invoke(
                    service,
                    server.url(),
                    target1,
                    null,
                    hash1,
                    "c".repeat(64),
                    enospcSession,
                    false,
                    "enospc.js",
                    null,
                    1024L
                )
            );
            assertFalse("ENOSPC during resumed decryption must NOT be retryable", DownloadService.isRetryableManifestError(ex.getCause()));
            assertTrue("Must propagate ENOSPC IOException", DownloadService.isNoSpaceError(ex.getCause()));
            assertFalse("Partial must be discarded on ENOSPC during decryption", partial1.exists());
        }

        // 2. Resumed encrypted download hitting ciphertext checksum mismatch must still wrap in DownloadRetryException for a clean retry.
        File target2 = new File(targetDir, "mismatch.js");
        String hash2 = "b".repeat(64);
        File partial2 = DownloadService.manifestPartialFile(cacheFolder, service.getId().toString(), hash2, "mismatch.js");
        Files.write(partial2.toPath(), "part1".getBytes(StandardCharsets.UTF_8));
        CryptoCipher.DecryptionSession mismatchSession = mock(CryptoCipher.DecryptionSession.class);
        when(mismatchSession.isEncrypted()).thenReturn(true);
        org.mockito.Mockito.doThrow(new IOException(CryptoCipher.CIPHERTEXT_CHECKSUM_MISMATCH))
            .when(mismatchSession)
            .decryptManifestFile(any(File.class), any(File.class), any(), any());

        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                byte[] tail = "part2".getBytes(StandardCharsets.UTF_8);
                String hdr =
                    "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 5-9/10\r\nContent-Length: " +
                    tail.length +
                    "\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write(tail);
            })
        ) {
            InvocationTargetException ex = assertThrows(InvocationTargetException.class, () ->
                downloadOnce.invoke(
                    service,
                    server.url(),
                    target2,
                    null,
                    hash2,
                    "d".repeat(64),
                    mismatchSession,
                    false,
                    "mismatch.js",
                    null,
                    1024L
                )
            );
            assertTrue(
                "Ciphertext checksum mismatch on resumed download must remain retryable, got: " + ex.getCause(),
                DownloadService.isRetryableManifestError(ex.getCause())
            );
            assertNotNull(ex.getCause().getCause());
            assertEquals("DownloadRetryException", ex.getCause().getCause().getClass().getSimpleName());
            assertFalse("Partial must be discarded on checksum mismatch", partial2.exists());
        }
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
