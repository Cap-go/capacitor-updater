/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Retry pacing shared by all files of one manifest download.
 *
 * <p>Each file gets {@link #QUICK_ATTEMPTS} tries. Up to {@link #MAX_ATTEMPTS} are allowed to ride out a short
 * network drop, but only while the whole download has spent less than {@link #OUTAGE_BUDGET_MS} in outages, so a
 * dead server or a flapping link costs one bounded window instead of one per file.
 */
final class ManifestRetries {

    static final int QUICK_ATTEMPTS = 3;
    static final int MAX_ATTEMPTS = 6;
    static final long OUTAGE_BUDGET_MS = 15_000L;
    private static final long FIRST_DELAY_MS = 250L;
    private static final long STEP_MS = 50L;

    interface Pause {
        void sleep(long ms) throws InterruptedException;
    }

    // Replaced in unit tests only.
    static volatile LongSupplier clock = () -> System.nanoTime() / 1_000_000L;
    static volatile Pause pause = Thread::sleep;

    private final int maxAttempts;
    private final BooleanSupplier downloadFailed;
    private final BooleanSupplier releaseLaunch;
    private boolean inOutage = false;
    private long outageStartedAt = 0L;
    private long spentMs = 0L;

    /**
     * @param downloadFailed true once another file failed for good
     * @param releaseLaunch asked before each wait longer than the quick ones; false if a launch still waits on this download
     */
    ManifestRetries(int maxAttempts, BooleanSupplier downloadFailed, BooleanSupplier releaseLaunch) {
        this.maxAttempts = maxAttempts;
        this.downloadFailed = downloadFailed;
        this.releaseLaunch = releaseLaunch;
    }

    /** Waits before the next try of a file whose try number {@code attempt} failed. False means give up. */
    boolean await(int attempt, BooleanSupplier shouldStop) throws IOException, InterruptedException {
        final long base = FIRST_DELAY_MS << (attempt - 1);
        // Jitter only lengthens the wait, so the shortest file still covers the whole window.
        final long delay = base + ThreadLocalRandom.current().nextLong(base / 4 + 1);
        final boolean withinBudget = enterOutage(delay);
        if (attempt >= QUICK_ATTEMPTS && (attempt >= maxAttempts || !withinBudget || !releaseLaunch.getAsBoolean())) {
            return false;
        }
        for (long left = delay; left > 0; left -= STEP_MS) {
            if (DownloadService.shouldStopTransfer(shouldStop)) throw new IOException(DownloadService.DOWNLOAD_STOPPED_ERROR);
            if (downloadFailed.getAsBoolean()) return false;
            pause.sleep(Math.min(left, STEP_MS));
        }
        return true;
    }

    private synchronized boolean enterOutage(long delay) {
        final long now = clock.getAsLong();
        if (!inOutage) {
            inOutage = true;
            outageStartedAt = now;
        }
        return spentMs + (now - outageStartedAt) + delay <= OUTAGE_BUDGET_MS;
    }

    /** A file arrived: the network is back. */
    synchronized void onFileDownloaded() {
        if (inOutage) {
            spentMs += clock.getAsLong() - outageStartedAt;
            inOutage = false;
        }
    }
}
