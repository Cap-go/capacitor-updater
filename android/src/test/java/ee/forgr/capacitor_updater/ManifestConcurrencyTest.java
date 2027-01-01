package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.Test;

public class ManifestConcurrencyTest {

    @Test
    public void startsAtTheBaseCapAndRampsAfterMultiplexedResponses() {
        ManifestConcurrency policy = new ManifestConcurrency(false, 5000);
        try {
            assertEquals(32, policy.limit());
            for (int i = 1; i < ManifestConcurrency.MULTIPLEXED_PROBE_RESPONSES; i++) {
                policy.observe(Protocol.HTTP_2);
                assertEquals(32, policy.limit());
            }
            policy.observe(Protocol.QUIC);
            assertEquals(256, policy.limit());
            assertEquals(256, policy.executor().getCorePoolSize());
            assertEquals(256, policy.executor().getMaximumPoolSize());
        } finally {
            policy.executor().shutdownNow();
        }
    }

    @Test
    public void serialRedirectBeforeMultiplexedStoragePinsTheBaseCap() {
        ManifestConcurrency policy = new ManifestConcurrency(false, 5000);
        try {
            Request request = new Request.Builder().url("https://cdn.example.test/file").build();
            Response redirect = new Response.Builder().request(request).protocol(Protocol.HTTP_2).code(302).message("Found").build();
            Response storage = redirect.newBuilder().code(200).message("OK").priorResponse(redirect).build();
            for (int i = 1; i < ManifestConcurrency.MULTIPLEXED_PROBE_RESPONSES; i++) policy.observeResponse(storage);
            assertEquals(32, policy.limit());
            policy.observeResponse(storage);
            assertEquals(256, policy.limit());

            Response origin = redirect.newBuilder().protocol(Protocol.HTTP_1_1).build();
            Response middle = redirect.newBuilder().priorResponse(origin).build();
            policy.observeResponse(storage.newBuilder().priorResponse(middle).build());
            assertEquals(32, policy.limit());
            for (int i = 0; i < ManifestConcurrency.MULTIPLEXED_PROBE_RESPONSES; i++) policy.observeResponse(storage);
            assertEquals(32, policy.limit());
        } finally {
            policy.executor().shutdownNow();
        }
    }

    @Test
    public void http1HostStaysAtTheBaseCapForTheWholeRun() {
        ManifestConcurrency policy = new ManifestConcurrency(false, 5000);
        try {
            policy.observe(Protocol.HTTP_1_1);
            for (int i = 0; i < 10; i++) policy.observe(Protocol.HTTP_2);
            assertEquals(32, policy.limit());
            assertEquals(32, policy.executor().getMaximumPoolSize());
        } finally {
            policy.executor().shutdownNow();
        }
    }

    @Test
    public void http1ResponseAfterRampReturnsToTheBaseCap() {
        ManifestConcurrency policy = new ManifestConcurrency(false, 5000);
        try {
            for (int i = 0; i < ManifestConcurrency.MULTIPLEXED_PROBE_RESPONSES; i++) policy.observe(Protocol.HTTP_2);
            assertEquals(256, policy.limit());
            policy.observe(Protocol.HTTP_1_0);
            assertEquals(32, policy.limit());
            assertEquals(32, policy.executor().getCorePoolSize());
            assertEquals(32, policy.executor().getMaximumPoolSize());
            policy.observe(Protocol.HTTP_2);
            assertEquals(32, policy.limit());
        } finally {
            policy.executor().shutdownNow();
        }
    }

    @Test
    public void lowRamDeviceNeverRamps() {
        ManifestConcurrency policy = new ManifestConcurrency(true, 5000);
        try {
            for (int i = 0; i < 20; i++) policy.observe(Protocol.HTTP_2);
            assertEquals(DownloadService.manifestMaxConcurrentFiles(true), policy.limit());
            assertEquals(6 * ManifestConcurrency.TRANSFER_BUFFER_BYTES, policy.availableMemory());
        } finally {
            policy.executor().shutdownNow();
        }
    }

    @Test
    public void capsNeverExceedTheFileCount() {
        ManifestConcurrency policy = new ManifestConcurrency(false, 40);
        try {
            assertEquals(32, policy.limit());
            for (int i = 0; i < ManifestConcurrency.MULTIPLEXED_PROBE_RESPONSES; i++) policy.observe(Protocol.HTTP_2);
            assertEquals(40, policy.limit());
        } finally {
            policy.executor().shutdownNow();
        }
        ManifestConcurrency tiny = new ManifestConcurrency(false, 3);
        try {
            assertEquals(3, tiny.limit());
        } finally {
            tiny.executor().shutdownNow();
        }
    }

    @Test
    public void onlyHttp2AndHttp3CountAsMultiplexed() {
        assertTrue(ManifestConcurrency.isMultiplexed(Protocol.HTTP_2));
        assertTrue(ManifestConcurrency.isMultiplexed(Protocol.QUIC));
        assertTrue(ManifestConcurrency.isMultiplexed(Protocol.H2_PRIOR_KNOWLEDGE));
        assertFalse(ManifestConcurrency.isMultiplexed(Protocol.HTTP_1_1));
        assertFalse(ManifestConcurrency.isMultiplexed(Protocol.HTTP_1_0));
        assertFalse(ManifestConcurrency.isMultiplexed(null));
        // HttpEngine's ALPN names map through Http3.protocolFor; unknown stays HTTP/1.1.
        assertTrue(ManifestConcurrency.isMultiplexed(Http3.protocolFor("h3")));
        assertTrue(ManifestConcurrency.isMultiplexed(Http3.protocolFor("h2")));
        assertFalse(ManifestConcurrency.isMultiplexed(Http3.protocolFor(null)));
    }

    @Test
    public void memoryBudgetMatchesTheBaseCapWorstCase() {
        assertEquals(32 * 256 * 1024, ManifestConcurrency.memoryBudgetBytes(false));
        assertEquals(6 * 256 * 1024, ManifestConcurrency.memoryBudgetBytes(true));
        assertEquals(4096, ManifestConcurrency.transferCost(4096, true));
        assertEquals(1, ManifestConcurrency.transferCost(0, true));
        assertEquals(ManifestConcurrency.TRANSFER_BUFFER_BYTES, ManifestConcurrency.transferCost(-1, true));
        assertEquals(ManifestConcurrency.TRANSFER_BUFFER_BYTES, ManifestConcurrency.transferCost(10L * 1024 * 1024, true));
        // At the base cap every transfer fits at once, so HTTP/1.1 and low-RAM runs never wait for memory.
        assertTrue(32L * ManifestConcurrency.transferCost(-1, true) <= ManifestConcurrency.memoryBudgetBytes(false));
    }

    @Test
    public void resumedSmallBodyReservesTheFullDiskWriteBuffer() {
        assertEquals(CryptoCipher.ioBufferBytes(), ManifestConcurrency.transferCost(4096, false));
        assertEquals(4096, ManifestConcurrency.transferCost(4096, true));
    }

    @Test
    public void exhaustedBudgetNeverWaitsAndReleasesRestoreIt() {
        ManifestConcurrency policy = new ManifestConcurrency(false, 100);
        try {
            int budget = policy.availableMemory();
            assertTrue(policy.tryReserveMemory(budget));
            // Spent budget answers at once: the caller streams through a lean buffer instead of holding the response.
            long started = System.nanoTime();
            assertFalse(policy.tryReserveMemory(1));
            assertTrue(System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(20));
            policy.releaseMemory(budget);
            assertEquals(budget, policy.availableMemory());
            assertTrue(ManifestConcurrency.LEAN_BUFFER_BYTES < ManifestConcurrency.TRANSFER_BUFFER_BYTES);
        } finally {
            policy.executor().shutdownNow();
        }
    }

    @Test
    public void localWorkKeepsTheBaseWidthAfterARampAndAStoppedRunNeverHangs() throws Exception {
        ManifestConcurrency policy = new ManifestConcurrency(false, 1000);
        try {
            for (int i = 0; i < ManifestConcurrency.MULTIPLEXED_PROBE_RESPONSES; i++) policy.observe(Protocol.HTTP_2);
            assertEquals(256, policy.limit());
            assertEquals(32, policy.availableLocalWork());
            for (int i = 0; i < 32; i++) policy.acquireLocalWork(() -> false);
            AtomicBoolean stop = new AtomicBoolean(false);
            AtomicInteger outcome = new AtomicInteger();
            Thread waiter = new Thread(() -> {
                try {
                    policy.acquireLocalWork(stop::get);
                    outcome.set(1);
                } catch (IOException e) {
                    outcome.set(DownloadService.DOWNLOAD_STOPPED_ERROR.equals(e.getMessage()) ? 2 : 3);
                }
            });
            waiter.start();
            Thread.sleep(150);
            assertEquals(0, outcome.get());
            stop.set(true);
            waiter.join(2000);
            assertEquals(2, outcome.get());
            for (int i = 0; i < 32; i++) policy.releaseLocalWork();
            assertEquals(32, policy.availableLocalWork());
        } finally {
            policy.executor().shutdownNow();
        }
    }

    @Test
    public void leanWriteStreamsTheWholeBodyThroughASmallBuffer() throws Exception {
        java.io.File dest = java.io.File.createTempFile("capgo-lean-", ".bin");
        try {
            byte[] payload = new byte[300 * 1024 + 7];
            for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 31);
            int[] largestRead = { 0 };
            java.io.InputStream body = new java.io.ByteArrayInputStream(payload) {
                @Override
                public synchronized int read(byte[] b, int off, int len) {
                    largestRead[0] = Math.max(largestRead[0], b.length);
                    return super.read(b, off, len);
                }
            };
            DownloadService.writeHttpBody(dest, body, 200, 0, () -> false, null, -1L, ManifestConcurrency.LEAN_BUFFER_BYTES);
            assertArrayEquals(payload, java.nio.file.Files.readAllBytes(dest.toPath()));
            assertEquals(ManifestConcurrency.LEAN_BUFFER_BYTES, largestRead[0]);
        } finally {
            dest.delete();
        }
    }

    @Test
    public void rampStartsQueuedWorkOnNewThreads() throws Exception {
        ManifestConcurrency policy = new ManifestConcurrency(false, 100);
        ThreadPoolExecutor executor = policy.executor();
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        try {
            for (int i = 0; i < 100; i++) {
                executor.submit(() -> {
                    peak.accumulateAndGet(running.incrementAndGet(), Math::max);
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    running.decrementAndGet();
                });
            }
            waitFor(() -> running.get() == 32);
            Thread.sleep(50);
            assertEquals(32, peak.get());
            for (int i = 0; i < ManifestConcurrency.MULTIPLEXED_PROBE_RESPONSES; i++) policy.observe(Protocol.HTTP_2);
            waitFor(() -> running.get() == 100);
            assertEquals(100, peak.get());
        } finally {
            release.countDown();
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertTrue("condition not reached", System.nanoTime() < deadline);
            Thread.sleep(5);
        }
    }
}
