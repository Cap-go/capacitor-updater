/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import okio.AsyncTimeout;

/**
 * Retry pacing shared by all files of one manifest download.
 *
 * <p>Every file keeps the {@link #QUICK_ATTEMPTS} tries and the 250 ms and 500 ms waits it had before. Only when a
 * file used them all on a network drop (timeout, reset, no route, unknown host) is the download riding out an outage:
 * then a single file, the probe, retries after 1, 2 and 4 s, and every other file waits for its answer instead of
 * sending requests. The first answer from the server ends the outage and the files go on. A server that answers with
 * an error, a launch that waits for the download, or a probe that runs out of {@link #MAX_PROBES} tries or of the
 * {@link #LONG_WAIT_WINDOW_MS} window fails the download as before. So a dead network costs at most {@link #MAX_PROBES}
 * more requests than before, and a server that answers with errors costs none.
 */
final class ManifestRetries {

    static final int QUICK_ATTEMPTS = 3;
    static final int MAX_ATTEMPTS = 6;
    static final int MAX_PROBES = 3;
    static final long LONG_WAIT_WINDOW_MS = 15_000L;
    static final String NETWORK_OUTAGE_ERROR = "manifest_network_outage";
    private static final long QUICK_DELAY_MS = 250L;
    private static final long PROBE_DELAY_MS = 1_000L;
    private static final long STEP_MS = 50L;
    // How long a held file waits for the probe to report its own error first.
    private static final int LOST_REPORT_STEPS = 20;

    interface Pause {
        void sleep(long ms) throws InterruptedException;
    }

    // Replaced in unit tests only.
    static volatile LongSupplier clock = () -> System.nanoTime() / 1_000_000L;
    static volatile Pause pause = Thread::sleep;

    private final boolean rideOutDrops;
    private final BooleanSupplier downloadFailed;
    private final BooleanSupplier launchWaiting;
    // Guarded by this.
    private Thread probe;
    private int probes;
    private boolean outageLost;
    private Long windowOpenedAt;

    /**
     * @param rideOutDrops false keeps the quick tries only, as before
     * @param downloadFailed true once another file failed for good
     * @param launchWaiting read only during an outage; true ends it, so a launch never waits for it
     */
    ManifestRetries(boolean rideOutDrops, BooleanSupplier downloadFailed, BooleanSupplier launchWaiting) {
        this.rideOutDrops = rideOutDrops;
        this.downloadFailed = downloadFailed;
        this.launchWaiting = launchWaiting;
    }

    /** Called before every request. Holds the file while another file probes an outage. False means give up. */
    boolean beforeRequest(BooleanSupplier shouldStop) throws IOException, InterruptedException {
        int lostSteps = 0;
        while (true) {
            if (DownloadService.shouldStopTransfer(shouldStop)) throw new IOException(DownloadService.DOWNLOAD_STOPPED_ERROR);
            if (downloadFailed.getAsBoolean()) return false;
            final boolean lost;
            synchronized (this) {
                if (remainingProbeMillis() == 0) return false;
                lost = outageLost;
                if (!lost && (probe == null || probe == Thread.currentThread())) return true;
            }
            if (lost) {
                // Give the probe a moment to record its own error as the failure of the download.
                if (++lostSteps > LOST_REPORT_STEPS) return false;
            } else if (launchWaiting.getAsBoolean()) {
                loseOutageWhileProbing();
                continue;
            }
            pause.sleep(STEP_MS);
        }
    }

    /** The file thread is ending on an unexpected error: an outage it probes is lost, so no file waits for it. */
    void abandon() {
        endProbeOf(Thread.currentThread());
    }

    /** Remaining shared budget, including the in-flight transfer. Negative outside an outage. */
    synchronized long remainingProbeMillis() {
        if (probe == null || windowOpenedAt == null) return -1;
        long remaining = LONG_WAIT_WINDOW_MS - (clock.getAsLong() - windowOpenedAt);
        if (remaining <= 0) outageLost = true;
        return Math.max(0, remaining);
    }

    // OkHttp snapshots call deadlines at execute(). Use Okio's watchdog so recovery can disarm the limit.
    final class ProbeTimeout extends AsyncTimeout implements AutoCloseable {

        private final Runnable cancel;
        private final Thread owner = Thread.currentThread();

        ProbeTimeout(Runnable cancel) {
            this.cancel = cancel;
        }

        @Override
        protected void timedOut() {
            synchronized (ManifestRetries.this) {
                if (probe != owner) return;
                outageLost = true;
            }
            cancel.run();
        }

        @Override
        public void close() {
            exit();
        }
    }

    synchronized ProbeTimeout watchProbe(Runnable cancel) {
        if (probe != Thread.currentThread()) return null;
        long remaining = remainingProbeMillis();
        if (remaining <= 0) throw new DownloadService.DownloadRetryException(NETWORK_OUTAGE_ERROR);
        ProbeTimeout timeout = new ProbeTimeout(cancel);
        timeout.timeout(remaining, TimeUnit.MILLISECONDS);
        timeout.enter();
        return timeout;
    }

    /** A complete transfer or retryable HTTP answer releases siblings before local processing. */
    synchronized boolean succeeded() {
        if (remainingProbeMillis() == 0 || outageLost) return false;
        probe = null;
        return true;
    }

    /**
     * Waits after try number {@code attempt} of a file failed. True means try again (after {@link #beforeRequest}).
     *
     * @param retryable the failure may pass on a new try (as before this class)
     * @param networkDrop the request got no answer from the server at all
     */
    boolean await(int attempt, boolean retryable, boolean networkDrop, BooleanSupplier shouldStop)
        throws IOException, InterruptedException
    {
        return await(attempt, retryable, networkDrop, false, shouldStop);
    }

    /**
     * @param cleanRetry a resumed transfer was rejected after the quick tries: one more try without the partial, after
     *     the 750 ms of a third quick wait. The server answered, so this is not an outage.
     */
    boolean await(int attempt, boolean retryable, boolean networkDrop, boolean cleanRetry, BooleanSupplier shouldStop)
        throws IOException, InterruptedException
    {
        if (retryable && !networkDrop && (cleanRetry || attempt < QUICK_ATTEMPTS) && !succeeded()) return false;
        if (cleanRetry && retryable) return sleep(QUICK_DELAY_MS * QUICK_ATTEMPTS, shouldStop, false);
        if (attempt < QUICK_ATTEMPTS) {
            if (!retryable) {
                endProbeOf(Thread.currentThread());
                return false;
            }
            return sleep(QUICK_DELAY_MS * attempt, shouldStop, false);
        }
        final Thread self = Thread.currentThread();
        if (!retryable || !networkDrop || !rideOutDrops || attempt >= MAX_ATTEMPTS || launchWaiting.getAsBoolean()) {
            endProbeOf(self);
            return false;
        }
        final long delay;
        synchronized (this) {
            if (outageLost) return false;
            // Another file probes: wait in beforeRequest for its answer, without a request of our own.
            if (probe != null && probe != self) return true;
            if (probes >= MAX_PROBES) {
                outageLost = true;
                return false;
            }
            probe = self;
            final long base = PROBE_DELAY_MS << probes;
            probes++;
            // Jitter only lengthens the wait.
            delay = base + ThreadLocalRandom.current().nextLong(base / 4 + 1);
        }
        return sleep(delay, shouldStop, true);
    }

    private boolean sleep(long delay, BooleanSupplier shouldStop, boolean probing) throws IOException, InterruptedException {
        // The checks also run after the last step, so no request starts once the download stopped or failed, once a
        // launch joined, or when a stalled process wakes up past the window.
        final Thread self = Thread.currentThread();
        for (long left = delay; ; left -= STEP_MS) {
            if (DownloadService.shouldStopTransfer(shouldStop)) throw new IOException(DownloadService.DOWNLOAD_STOPPED_ERROR);
            if (downloadFailed.getAsBoolean()) return false;
            if (probing) {
                synchronized (this) {
                    if (outageLost) return false;
                    // Another request got an answer (or another file took over): try again, held if another file probes.
                    if (probe != self) return true;
                }
                if (launchWaiting.getAsBoolean() || !fitsWindow(Math.max(left, 0))) {
                    endProbeOf(self);
                    return false;
                }
            }
            if (left <= 0) return true;
            pause.sleep(Math.min(left, STEP_MS));
        }
    }

    private synchronized void endProbeOf(Thread thread) {
        // A probe that got an error answer or cannot go on ends the outage as lost.
        if (probe == thread) outageLost = true;
    }

    private synchronized void loseOutageWhileProbing() {
        // Only an outage still in progress: once a request got an answer, files go on.
        if (probe != null) outageLost = true;
    }

    private synchronized boolean fitsWindow(long left) {
        final long now = clock.getAsLong();
        if (windowOpenedAt == null) windowOpenedAt = now;
        return now - windowOpenedAt + left <= LONG_WAIT_WINDOW_MS;
    }
}
