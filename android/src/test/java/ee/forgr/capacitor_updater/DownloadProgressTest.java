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
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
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
            return mock(ListenableFuture.class);
        })
            .when(worker)
            .setProgressAsync(any(Data.class));
        Method update = DownloadService.class.getDeclaredMethod("setProgress", int.class);
        update.setAccessible(true);
        for (int percent : new int[] { 10, 10, 9, 11, 11, 70 }) update.invoke(worker, percent);
        assertEquals(Arrays.asList(10, 11, 70), writes);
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
        ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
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
                return mock(ListenableFuture.class);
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
            try (Stream<java.nio.file.Path> files = Files.walk(root.toPath())) {
                files.sorted(Comparator.reverseOrder()).forEach((file) -> file.toFile().delete());
            }
        }
    }
}
