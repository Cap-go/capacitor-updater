package ee.forgr.capacitor_updater;

import java.io.IOException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import okhttp3.Protocol;
import okhttp3.Response;

/**
 * Per-run concurrency for manifest file downloads.
 *
 * <p>Every run starts at the base cap (32, or 6 on low-RAM devices). HTTP/2 and HTTP/3 multiplex requests on one
 * connection, so per-request latency, not sockets, bounds a delta update: the run raises its cap only after the host has
 * answered several requests over a multiplexed protocol and none over HTTP/1.x. One HTTP/1.x response returns the run
 * to the base cap for good. Low-RAM devices never ramp.
 *
 * <p>Only network waits ramp. Copies from the delta cache, the APK and the installed bundle keep the base width, and
 * response bodies held in memory share a byte budget equal to the base cap times the largest per-transfer buffer: the
 * worst case the base cap already allowed. A body the budget cannot cover is never held back (an unread HTTP/2 stream
 * keeps buffering inside OkHttp); it streams to disk through a {@link #LEAN_BUFFER_BYTES} buffer instead.
 */
final class ManifestConcurrency {

    /** Capgo's file hosts advertise HTTP/2 MAX_CONCURRENT_STREAMS=256. */
    static final int MULTIPLEXED_MAX_FILES = 256;
    /** Multiplexed responses required before the cap is raised. */
    static final int MULTIPLEXED_PROBE_RESPONSES = 4;
    /** Largest buffer one transfer holds: the inline body cap and the streaming write buffer. */
    static final int TRANSFER_BUFFER_BYTES = Math.max(DownloadService.MANIFEST_INLINE_MAX_BYTES, CryptoCipher.IO_BUFFER_BYTES);

    /** Write buffer of a body streamed to disk once the budget is spent. */
    static final int LEAN_BUFFER_BYTES = 16 * 1024;

    private static final long LOCAL_WORK_POLL_MS = 50L;

    private final int baseLimit;
    private final int rampLimit;
    private final ThreadPoolExecutor executor;
    private final Semaphore memory;
    private final Semaphore localWork;
    private int multiplexedResponses;
    private boolean serialSeen;
    private int limit;

    ManifestConcurrency(boolean lowRamDevice, int totalFiles) {
        this(lowRamDevice, totalFiles, (executor) -> {});
    }

    /** {@code onTerminated} runs once every task of the run has finished, even after a bounded shutdown wait expired. */
    ManifestConcurrency(boolean lowRamDevice, int totalFiles, Consumer<ThreadPoolExecutor> onTerminated) {
        int files = Math.max(1, totalFiles);
        this.baseLimit = Math.min(DownloadService.manifestMaxConcurrentFiles(lowRamDevice), files);
        this.rampLimit = Math.min(rampLimit(lowRamDevice), files);
        this.limit = baseLimit;
        this.memory = new Semaphore(memoryBudgetBytes(lowRamDevice));
        this.localWork = new Semaphore(baseLimit, true);
        // Threads above a lowered cap end as soon as they are idle.
        this.executor = new ThreadPoolExecutor(baseLimit, baseLimit, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()) {
            @Override
            protected void terminated() {
                onTerminated.accept(this);
            }
        };
    }

    static int rampLimit(boolean lowRamDevice) {
        return lowRamDevice ? DownloadService.manifestMaxConcurrentFiles(true) : MULTIPLEXED_MAX_FILES;
    }

    static int memoryBudgetBytes(boolean lowRamDevice) {
        return DownloadService.manifestMaxConcurrentFiles(lowRamDevice) * TRANSFER_BUFFER_BYTES;
    }

    /** HTTP/2 and HTTP/3 (OkHttp reports HttpEngine's h3 as QUIC). Unknown protocols count as HTTP/1.x. */
    static boolean isMultiplexed(Protocol protocol) {
        return protocol == Protocol.HTTP_2 || protocol == Protocol.QUIC || protocol == Protocol.H2_PRIOR_KNOWLEDGE;
    }

    /** Bytes a transfer may hold in memory: its declared length when it fits inline, else one full buffer. */
    static int transferCost(long contentLength, boolean canInline) {
        if (canInline && contentLength >= 0 && contentLength <= DownloadService.MANIFEST_INLINE_MAX_BYTES) {
            return (int) Math.max(1L, contentLength);
        }
        return TRANSFER_BUFFER_BYTES;
    }

    ThreadPoolExecutor executor() {
        return executor;
    }

    synchronized int limit() {
        return limit;
    }

    // Count one probe per download, but let any serial redirect hop veto the ramp.
    void observeResponse(Response response) {
        for (Response hop = response; hop != null; hop = hop.priorResponse()) {
            if (!isMultiplexed(hop.protocol())) {
                observe(hop.protocol());
                return;
            }
        }
        observe(response.protocol());
    }

    synchronized void observe(Protocol protocol) {
        if (serialSeen) {
            return;
        }
        if (!isMultiplexed(protocol)) {
            serialSeen = true;
            setLimit(baseLimit);
            return;
        }
        if (++multiplexedResponses >= MULTIPLEXED_PROBE_RESPONSES) {
            setLimit(rampLimit);
        }
    }

    private void setLimit(int next) {
        if (next == limit) {
            return;
        }
        // Raise the maximum before the core size and lower the core size first: core must never exceed max.
        if (next > limit) {
            executor.setMaximumPoolSize(next);
            executor.setCorePoolSize(next);
        } else {
            executor.setCorePoolSize(next);
            executor.setMaximumPoolSize(next);
        }
        limit = next;
    }

    /** Reserves {@code bytes} of the in-memory budget without waiting. False: stream the body through a lean buffer. */
    boolean tryReserveMemory(int bytes) {
        return memory.tryAcquire(bytes);
    }

    void releaseMemory(int bytes) {
        memory.release(bytes);
    }

    int availableMemory() {
        return memory.availablePermits();
    }

    /** Waits for a local copy slot (base width), polling {@code shouldStop} so a cancelled run never hangs here. */
    void acquireLocalWork(BooleanSupplier shouldStop) throws IOException {
        try {
            while (!localWork.tryAcquire(LOCAL_WORK_POLL_MS, TimeUnit.MILLISECONDS)) {
                if (DownloadService.shouldStopTransfer(shouldStop)) {
                    throw new IOException(DownloadService.DOWNLOAD_STOPPED_ERROR);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(DownloadService.DOWNLOAD_STOPPED_ERROR, e);
        }
    }

    void releaseLocalWork() {
        localWork.release();
    }

    int availableLocalWork() {
        return localWork.availablePermits();
    }
}
