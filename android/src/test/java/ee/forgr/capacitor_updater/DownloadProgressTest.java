package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import androidx.work.Data;
import com.google.common.util.concurrent.ListenableFuture;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class DownloadProgressTest {

    @After
    public void restoreHttpsOnly() {
        DownloadService.setHttpsOnly(true);
    }

    @Test
    public void restoreHttpsOnlyResetsVolatileFlag() {
        DownloadService.setHttpsOnly(false);
        restoreHttpsOnly();
        assertTrue(DownloadService.httpsOnly);
    }

    @Test
    public void repeatedOrLatePercentagesDoNotWriteWorkManagerProgressAgain() throws Exception {
        DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
        List<Integer> writes = new ArrayList<>();
        doAnswer((call) -> {
            Data value = call.getArgument(0);
            writes.add(value.getInt(DownloadService.PERCENT, -1));
            return ProgressWrite.done();
        })
            .when(worker)
            .setProgressAsync(any(Data.class));
        Method update = DownloadService.class.getDeclaredMethod("setProgress", int.class);
        update.setAccessible(true);
        for (int percent : new int[] { 10, 10, 9, 11, 11, 70 }) update.invoke(worker, percent);
        assertEquals(Arrays.asList(10, 11, 70), writes);
    }

    /** A WorkManager progress write that the test completes; listeners run inline when it is already done. */
    static final class ProgressWrite extends CompletableFuture<Void> implements ListenableFuture<Void> {

        static ProgressWrite done() {
            ProgressWrite write = new ProgressWrite();
            write.complete(null);
            return write;
        }

        @Override
        public void addListener(Runnable listener, Executor executor) {
            whenComplete((ignored, error) -> executor.execute(listener));
        }
    }

    private final List<Integer> sent = new ArrayList<>();
    private final List<ProgressWrite> pending = new ArrayList<>();

    private DownloadService slowProgressWorker() {
        DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
        doAnswer((call) -> {
            sent.add(call.getArgument(0, Data.class).getInt(DownloadService.PERCENT, -1));
            pending.add(new ProgressWrite());
            return pending.get(pending.size() - 1);
        })
            .when(worker)
            .setProgressAsync(any(Data.class));
        return worker;
    }

    private static void progress(DownloadService worker, int... percents) throws Exception {
        Method update = DownloadService.class.getDeclaredMethod("setProgress", int.class);
        update.setAccessible(true);
        for (int percent : percents) update.invoke(worker, percent);
    }

    @Test
    public void slowStorageKeepsOneProgressWriteInFlightAndThenSendsTheLatest() throws Exception {
        DownloadService worker = slowProgressWorker();
        progress(worker, IntStream.rangeClosed(10, 50).toArray());
        assertEquals(List.of(10), sent);
        pending.get(0).complete(null);
        assertEquals(List.of(10, 50), sent);
        progress(worker, 60, 70);
        assertEquals(List.of(10, 50), sent);
        pending.get(1).complete(null);
        assertEquals(List.of(10, 50, 70), sent);
        pending.get(2).complete(null);
        assertEquals("Nothing newer to send", List.of(10, 50, 70), sent);
    }

    @Test
    public void failedOrCancelledProgressWritesDoNotBlockLaterOnes() throws Exception {
        DownloadService worker = slowProgressWorker();
        progress(worker, 10, 20, 30);
        pending.get(0).completeExceptionally(new IllegalStateException("work is finished"));
        assertEquals(List.of(10, 30), sent);
        progress(worker, 40);
        pending.get(1).cancel(true);
        assertEquals(List.of(10, 30, 40), sent);
    }

    @Test
    public void progressRaisedWhileAWriteCompletesInlineIsSentOnceInOrder() throws Exception {
        DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
        AtomicInteger depth = new AtomicInteger();
        AtomicInteger deepest = new AtomicInteger();
        doAnswer((call) -> {
            int percent = call.getArgument(0, Data.class).getInt(DownloadService.PERCENT, -1);
            deepest.accumulateAndGet(depth.incrementAndGet(), Math::max);
            sent.add(percent);
            if (percent == 10) progress(worker, 10, 11);
            depth.decrementAndGet();
            return ProgressWrite.done();
        })
            .when(worker)
            .setProgressAsync(any(Data.class));
        progress(worker, 10, 12);
        assertEquals(List.of(10, 11, 12), sent);
        assertEquals("Writes must not nest", 1, deepest.get());
    }

    @Test
    public void stoppingDropsWaitingProgressBeforeTheRunEnds() throws Exception {
        DownloadService worker = slowProgressWorker();
        progress(worker, 10, 20);
        worker.onStopped();
        pending.get(0).complete(null);
        progress(worker, 30);
        assertEquals("Nothing may be written after the stop", List.of(10), sent);
    }

    @Test
    public void stoppingCancelsCallsWhileAProgressWriteIsStillBeingQueued() throws Exception {
        DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
        CountDownLatch queueing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        doAnswer((call) -> {
            queueing.countDown();
            release.await(10, TimeUnit.SECONDS);
            return ProgressWrite.done();
        })
            .when(worker)
            .setProgressAsync(any(Data.class));
        okhttp3.Call http = mock(okhttp3.Call.class);
        doAnswer((call) -> {
            cancelled.countDown();
            return null;
        })
            .when(http)
            .cancel();
        Field calls = DownloadService.class.getDeclaredField("activeCalls");
        calls.setAccessible(true);
        calls.set(worker, new java.util.HashSet<>(List.of(http)));

        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> {
            try {
                progress(worker, 10);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertTrue(queueing.await(5, TimeUnit.SECONDS));
        CompletableFuture<Void> stop = CompletableFuture.runAsync(worker::onStopped);
        try {
            assertTrue("The stop waited for the progress write", cancelled.await(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        writer.get(5, TimeUnit.SECONDS);
        stop.get(5, TimeUnit.SECONDS);
    }

    private enum Exit {
        SUCCESS,
        RETRY,
        FAILURE,
        STOPPED,
        THROWN
    }

    @Test
    public void everyExitDropsWaitingProgressAndANewRunStartsClean() throws Exception {
        for (Exit exit : Exit.values()) {
            sent.clear();
            pending.clear();
            DownloadService worker = slowProgressWorker();
            File root = Files.createTempDirectory("capgo-progress-exit").toFile();
            DownloadService.setHttpsOnly(false);
            try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
                Thread responder = new Thread(() -> {
                    while (!server.isClosed()) {
                        try (Socket socket = server.accept()) {
                            BufferedReader input = new BufferedReader(
                                new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)
                            );
                            String line;
                            while ((line = input.readLine()) != null && !line.isEmpty()) {}
                            String status = exit == Exit.RETRY ? "503 Unavailable" : "200 OK";
                            socket
                                .getOutputStream()
                                .write(
                                    ("HTTP/1.1 " + status + "\r\nContent-Length: 1\r\nConnection: close\r\n\r\nx").getBytes(
                                        StandardCharsets.US_ASCII
                                    )
                                );
                        } catch (IOException ignored) {}
                    }
                });
                responder.start();
                Data input = new Data.Builder()
                    .putString(DownloadService.URL, "http://127.0.0.1:" + server.getLocalPort() + "/bundle.zip")
                    .putString(DownloadService.ID, "bundle-id")
                    .putString(DownloadService.DOCDIR, root.getAbsolutePath())
                    .putString(DownloadService.FILEDEST, "bundle.zip")
                    .putString(DownloadService.VERSION, "1.0.0")
                    .putString(DownloadService.CHECKSUM, exit == Exit.FAILURE ? "" : "sha256-checksum")
                    .build();
                doReturn(exit == Exit.STOPPED)
                    .when(worker)
                    .isStopped();
                doReturn(0).when(worker).getRunAttemptCount();
                doReturn(org.robolectric.RuntimeEnvironment.getApplication()).when(worker).getApplicationContext();
                // Progress arrives while the run is active and storage has not finished the first write.
                doAnswer((call) -> {
                    progress(worker, 10, 11);
                    if (exit == Exit.THROWN) throw new AssertionError("fatal");
                    return input;
                })
                    .when(worker)
                    .getInputData();

                for (int run = 1; run <= 2; run++) {
                    Object result;
                    try {
                        result = worker.doWork();
                    } catch (AssertionError fatal) {
                        result = fatal;
                    }
                    Class<?> expected = switch (exit) {
                        case SUCCESS -> androidx.work.ListenableWorker.Result.Success.class;
                        case RETRY, STOPPED -> androidx.work.ListenableWorker.Result.Retry.class;
                        case FAILURE -> androidx.work.ListenableWorker.Result.Failure.class;
                        case THROWN -> AssertionError.class;
                    };
                    assertEquals(exit.name(), expected, result.getClass());
                    assertEquals(exit + " run " + run, run, sent.size());
                    assertEquals(exit + " run " + run + " starts from its first percentage", 10, (int) sent.get(run - 1));
                    pending.get(run - 1).complete(null);
                    progress(worker, 60, 70);
                    assertEquals(exit + " run " + run + " queued progress behind its result", run, sent.size());
                }
                server.close();
                responder.join(2000);
            } finally {
                DownloadService.setHttpsOnly(true);
                // Async rename-aside unlinks may still be running; let them finish before deleting the tree.
                CapgoUpdater.drainPendingBundleDeletions(10_000L);
                try (Stream<java.nio.file.Path> files = Files.walk(root.toPath())) {
                    files.sorted(Comparator.reverseOrder()).forEach((path) -> path.toFile().delete());
                }
            }
        }
    }

    /** Verifies that single-file zip downloads emit 1%-granularity progress updates between 10% and 70%. */
    @Test
    public void singleFileDownloadEmitsOnePercentGranularityBetweenTenAndSeventy() throws Exception {
        DownloadService.setHttpsOnly(false);
        File root = Files.createTempDirectory("capgo-zip-progress").toFile();
        int stepBytes = 400;
        byte[] payload = new byte[100 * stepBytes];
        Semaphore progressAck = new Semaphore(0);
        AtomicBoolean ackTimedOut = new AtomicBoolean(false);
        ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
        Thread responder = new Thread(() -> {
            try (Socket socket = server.accept()) {
                BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String line;
                while ((line = input.readLine()) != null && !line.isEmpty()) {}
                OutputStream out = socket.getOutputStream();
                String headers = "HTTP/1.1 200 OK\r\nContent-Length: " + payload.length + "\r\nConnection: close\r\n\r\n";
                out.write(headers.getBytes(StandardCharsets.US_ASCII));
                int sent = 0;
                for (int pct = 10; pct <= 70; pct++) {
                    int targetSent = pct * stepBytes + 1;
                    out.write(payload, sent, targetSent - sent);
                    out.flush();
                    sent = targetSent;
                    if (!progressAck.tryAcquire(5, TimeUnit.SECONDS)) {
                        ackTimedOut.set(true);
                        return;
                    }
                }
                out.write(payload, sent, payload.length - sent);
                out.flush();
            } catch (Exception ignored) {}
        });
        responder.start();
        try {
            DownloadService.setLogger(mock(Logger.class));
            DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
            doReturn(Data.EMPTY).when(worker).getInputData();
            doReturn(false).when(worker).isStopped();
            Field lastProgressField = DownloadService.class.getDeclaredField("lastProgressPercent");
            lastProgressField.setAccessible(true);
            lastProgressField.setInt(worker, -1);

            List<Integer> writes = new ArrayList<>();
            doAnswer((call) -> {
                Data value = call.getArgument(0);
                writes.add(value.getInt(DownloadService.PERCENT, -1));
                progressAck.release();
                return ProgressWrite.done();
            })
                .when(worker)
                .setProgressAsync(any(Data.class));

            Method singleFileDownload = DownloadService.class.getDeclaredMethod(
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
            singleFileDownload.setAccessible(true);
            try {
                singleFileDownload.invoke(
                    worker,
                    "http://127.0.0.1:" + server.getLocalPort() + "/bundle.zip",
                    "bundle-id",
                    root.getAbsolutePath(),
                    "bundle.zip",
                    "1.0.0",
                    "",
                    "sha256-checksum",
                    ""
                );
            } catch (InvocationTargetException error) {
                assertFalse("Timed out waiting for progress acknowledgement", ackTimedOut.get());
                throw error;
            }

            assertFalse("Timed out waiting for progress acknowledgement", ackTimedOut.get());
            List<Integer> expected = IntStream.rangeClosed(10, 70).boxed().collect(Collectors.toList());
            assertEquals(expected, writes);
        } finally {
            DownloadService.setHttpsOnly(true);
            server.close();
            responder.join(2000);
            // Async rename-aside unlinks may still be running; let them finish before deleting the tree.
            CapgoUpdater.drainPendingBundleDeletions(10_000L);
            try (Stream<java.nio.file.Path> files = Files.walk(root.toPath())) {
                files.sorted(Comparator.reverseOrder()).forEach((file) -> file.toFile().delete());
            }
        }
    }

    private static InputStream droppingStream(byte[] payload, int chunkSize) {
        return new InputStream() {
            private int pos = 0;

            @Override
            public int read() throws IOException {
                byte[] single = new byte[1];
                int n = read(single, 0, 1);
                return n == -1 ? -1 : single[0] & 0xFF;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (pos >= payload.length) {
                    throw new IOException("connection dropped");
                }
                int take = Math.min(Math.min(len, chunkSize), payload.length - pos);
                System.arraycopy(payload, pos, b, off, take);
                pos += take;
                return take;
            }
        };
    }

    private static byte[] patternBytes(int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ((i * 31 + 17) & 0xFF);
        }
        return data;
    }

    @Test
    public void writeHttpBodyHashedPreservesPartialBytesOnMidStreamDrop() throws Exception {
        File root = Files.createTempDirectory("capgo-hashed-partial").toFile();
        try {
            // Sub-block drop: 100 KiB (< 256 KiB block size)
            byte[] small = patternBytes(100 * 1024);
            File smallDest = new File(root, "small.tmp");
            try {
                DownloadService.writeHttpBodyHashed(smallDest, droppingStream(small, 16 * 1024), 200, 0, () -> false, null, -1L);
                fail("Expected IOException on mid-stream drop (100 KiB)");
            } catch (IOException e) {
                assertEquals("connection dropped", e.getMessage());
            }
            assertArrayEquals(small, Files.readAllBytes(smallDest.toPath()));

            // Cross-block drop: 300 KiB (> 256 KiB block size)
            byte[] large = patternBytes(300 * 1024);
            File largeDest = new File(root, "large.tmp");
            try {
                DownloadService.writeHttpBodyHashed(largeDest, droppingStream(large, 32 * 1024), 200, 0, () -> false, null, -1L);
                fail("Expected IOException on mid-stream drop (300 KiB)");
            } catch (IOException e) {
                assertEquals("connection dropped", e.getMessage());
            }
            assertArrayEquals(large, Files.readAllBytes(largeDest.toPath()));

            // maxBytes enforcement: must fail without writing past maxBytes
            byte[] tooBig = patternBytes(64 * 1024);
            File cappedDest = new File(root, "capped.tmp");
            try {
                DownloadService.writeHttpBodyHashed(cappedDest, droppingStream(tooBig, 32 * 1024), 200, 0, () -> false, null, 16 * 1024L);
                fail("Expected IOException when exceeding maxBytes");
            } catch (IOException e) {
                assertTrue(e.getMessage().contains("exceeds maximum uncompressed size"));
            }
            assertTrue("Must not write past maxBytes", cappedDest.length() <= 16 * 1024L);
        } finally {
            // Async rename-aside unlinks may still be running; let them finish before deleting the tree.
            CapgoUpdater.drainPendingBundleDeletions(10_000L);
            try (Stream<java.nio.file.Path> files = Files.walk(root.toPath())) {
                files.sorted(Comparator.reverseOrder()).forEach((file) -> file.toFile().delete());
            }
        }
    }

    @Test
    public void readInlineOrSpillDoesNotWrapSpilledIOException() throws Exception {
        File root = Files.createTempDirectory("capgo-spill-partial").toFile();
        try {
            byte[] payload = patternBytes(600 * 1024);
            File spilledFile = new File(root, "spilled.tmp");
            try {
                DownloadService.readInlineOrSpill(
                    droppingStream(payload, 32 * 1024),
                    payload.length,
                    -1L,
                    () -> false,
                    (buffered, length) -> new DownloadService.SpillTarget(spilledFile, CryptoCipher.acquireSha256())
                );
                fail("Expected IOException on mid-stream drop after spill");
            } catch (IOException e) {
                assertFalse(
                    "Post-spill IOException must not be wrapped in InlineTransferFailedException",
                    e instanceof DownloadService.InlineTransferFailedException
                );
                assertEquals("connection dropped", e.getMessage());
            }
            assertArrayEquals(payload, Files.readAllBytes(spilledFile.toPath()));
        } finally {
            // Async rename-aside unlinks may still be running; let them finish before deleting the tree.
            CapgoUpdater.drainPendingBundleDeletions(10_000L);
            try (Stream<java.nio.file.Path> files = Files.walk(root.toPath())) {
                files.sorted(Comparator.reverseOrder()).forEach((file) -> file.toFile().delete());
            }
        }
    }

    @Test
    public void decryptAesStreamWakesProducerWhenAsyncWriterFails() throws Exception {
        byte[] keyBytes = patternBytes(16);
        byte[] ivBytes = patternBytes(16);
        byte[] plain = patternBytes(768 * 1024);
        Cipher enc = Cipher.getInstance("AES/CBC/PKCS5Padding");
        enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new IvParameterSpec(ivBytes));
        byte[] ciphertext = enc.doFinal(plain);

        Cipher dec = Cipher.getInstance("AES/CBC/PKCS5Padding");
        dec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new IvParameterSpec(ivBytes));

        AtomicInteger chunksRead = new AtomicInteger(0);
        InputStream countingIn = new ByteArrayInputStream(ciphertext) {
            @Override
            public int read(byte[] b, int off, int len) {
                int n = super.read(b, off, len);
                if (n > 0) chunksRead.incrementAndGet();
                return n;
            }
        };

        AtomicReference<Thread> runnerRef = new AtomicReference<>();
        AtomicBoolean observedWait = new AtomicBoolean(false);
        OutputStream failingOut = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("simulated disk full");
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (System.nanoTime() < deadline) {
                    Thread producer = runnerRef.get();
                    if (
                        chunksRead.get() >= 3 &&
                        producer != null &&
                        (producer.getState() == Thread.State.WAITING || producer.getState() == Thread.State.TIMED_WAITING)
                    ) {
                        observedWait.set(true);
                        break;
                    }
                    try {
                        Thread.sleep(5L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                throw new IOException("simulated disk full");
            }
        };

        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread runner = new Thread(() -> {
            try {
                CryptoCipher.decryptAesStream(countingIn, failingOut, ciphertext.length, dec, () -> false, null);
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        runnerRef.set(runner);
        runner.start();
        runner.join(5000L);
        if (runner.isAlive()) {
            runner.interrupt();
            runner.join(1000L);
            fail("decryptAesStream hung waiting for free buffer after async writer failure");
        }
        assertTrue("Expected producer to reach buffer wait before writer failed", observedWait.get());
        assertTrue("Expected IOException, got " + thrown.get(), thrown.get() instanceof IOException);
        assertEquals("simulated disk full", thrown.get().getMessage());
    }

    @Test
    public void decryptAesStreamHonorsCancellationWhileWaitingForWriter() throws Exception {
        byte[] keyBytes = patternBytes(16);
        byte[] ivBytes = patternBytes(16);
        byte[] plain = patternBytes(768 * 1024);
        Cipher enc = Cipher.getInstance("AES/CBC/PKCS5Padding");
        enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new IvParameterSpec(ivBytes));
        byte[] ciphertext = enc.doFinal(plain);

        Cipher dec = Cipher.getInstance("AES/CBC/PKCS5Padding");
        dec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new IvParameterSpec(ivBytes));

        CountDownLatch allInputRead = new CountDownLatch(1);
        CountDownLatch enteredFinalWrite = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        AtomicBoolean stopped = new AtomicBoolean(false);

        InputStream trackingIn = new ByteArrayInputStream(ciphertext) {
            @Override
            public int read(byte[] b, int off, int len) {
                int n = super.read(b, off, len);
                if (n == -1) allInputRead.countDown();
                return n;
            }
        };

        OutputStream gatedOut = new OutputStream() {
            private int written = 0;

            @Override
            public void write(int b) {}

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                written += len;
                if (written >= 768 * 1024) {
                    enteredFinalWrite.countDown();
                    try {
                        releaseWrite.await(3L, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("download_stopped", ie);
                    }
                }
            }
        };

        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread runner = new Thread(() -> {
            try {
                CryptoCipher.decryptAesStream(trackingIn, gatedOut, ciphertext.length, dec, stopped::get, null);
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        runner.start();
        try {
            assertTrue("Expected writer to enter gated write", enteredFinalWrite.await(3L, TimeUnit.SECONDS));
            assertTrue("Expected producer to finish reading input", allInputRead.await(3L, TimeUnit.SECONDS));
            stopped.set(true);
            runner.join(3000L);
            if (runner.isAlive()) {
                runner.interrupt();
                runner.join(1000L);
                fail("decryptAesStream did not observe cancellation while waiting for writer");
            }
            assertTrue("Expected IOException, got " + thrown.get(), thrown.get() instanceof IOException);
            assertEquals("download_stopped", thrown.get().getMessage());
        } finally {
            releaseWrite.countDown();
            runner.join(2000L);
        }
    }

    @Test
    public void handleInlineManifestBytesFlushesPartialOnCancellation() throws Exception {
        File root = Files.createTempDirectory("capgo-inline-cancel").toFile();
        try {
            File partial = new File(root, "partial.tmp");
            File target = new File(root, "index.html");
            byte[] wireBytes = new byte[] { 0x1B, 0x00, 0x06 };
            String wireSha256 = CryptoCipher.sha256Hex(wireBytes, 0, wireBytes.length);
            String emptySha256 = CryptoCipher.sha256Hex(new byte[0], 0, 0);
            AtomicInteger stopChecks = new AtomicInteger(0);
            DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
            doReturn(Data.EMPTY).when(worker).getInputData();
            CryptoCipher.DecryptionSession session = new CryptoCipher.DecryptionSession("", "");

            try {
                worker.handleInlineManifestBytes(
                    wireBytes,
                    wireSha256,
                    partial,
                    target,
                    null,
                    emptySha256,
                    null,
                    session,
                    true,
                    "index.html",
                    new Semaphore(1),
                    1024L * 1024L,
                    () -> stopChecks.incrementAndGet() >= 3
                );
                fail("Expected IOException(download_stopped) on cancellation");
            } catch (IOException e) {
                assertEquals("download_stopped", e.getMessage());
            }
            assertTrue("Expected partial file to be flushed on cancellation", partial.exists());
            assertArrayEquals(wireBytes, Files.readAllBytes(partial.toPath()));
            assertFalse("Target file must not exist after cancellation", target.exists());
        } finally {
            // Async rename-aside unlinks may still be running; let them finish before deleting the tree.
            CapgoUpdater.drainPendingBundleDeletions(10_000L);
            try (Stream<java.nio.file.Path> files = Files.walk(root.toPath())) {
                files.sorted(Comparator.reverseOrder()).forEach((file) -> file.toFile().delete());
            }
        }
    }
}
