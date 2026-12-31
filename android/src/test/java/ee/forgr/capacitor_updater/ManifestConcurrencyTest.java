package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.Protocol;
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
        assertEquals(4096, ManifestConcurrency.transferCost(4096));
        assertEquals(1, ManifestConcurrency.transferCost(0));
        assertEquals(ManifestConcurrency.TRANSFER_BUFFER_BYTES, ManifestConcurrency.transferCost(-1));
        assertEquals(ManifestConcurrency.TRANSFER_BUFFER_BYTES, ManifestConcurrency.transferCost(10L * 1024 * 1024));
        // At the base cap every transfer fits at once, so HTTP/1.1 and low-RAM runs never wait for memory.
        assertTrue(32L * ManifestConcurrency.transferCost(-1) <= ManifestConcurrency.memoryBudgetBytes(false));
    }

    @Test
    public void exhaustedBudgetWaitsAndAStoppedRunNeverHangs() throws Exception {
        ManifestConcurrency policy = new ManifestConcurrency(false, 100);
        try {
            int budget = policy.availableMemory();
            policy.acquireMemory(budget, () -> false);
            AtomicBoolean stop = new AtomicBoolean(false);
            AtomicInteger outcome = new AtomicInteger();
            Thread waiter = new Thread(() -> {
                try {
                    policy.acquireMemory(1, stop::get);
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

            policy.releaseMemory(budget);
            policy.acquireMemory(ManifestConcurrency.TRANSFER_BUFFER_BYTES, () -> false);
            policy.releaseMemory(ManifestConcurrency.TRANSFER_BUFFER_BYTES);
            assertEquals(budget, policy.availableMemory());
        } finally {
            policy.executor().shutdownNow();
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
