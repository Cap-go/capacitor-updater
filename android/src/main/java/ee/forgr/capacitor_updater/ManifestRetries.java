/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import ee.forgr.capacitor_updater.Compat.BooleanSupplier;
import ee.forgr.capacitor_updater.Compat.LongSupplier;
import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Retry pacing shared by all files of one manifest download.
 *
 * <p>Each file gets {@link #QUICK_ATTEMPTS} tries. Up to {@link #MAX_ATTEMPTS} are allowed to ride out a short
 * network drop, but only inside one window of {@link #LONG_WAIT_WINDOW_MS} per download. It opens at the first longer
 * wait and never moves, so a dead server or a flapping link costs one bounded window instead of one per file.
 */
final class ManifestRetries {

    static final int QUICK_ATTEMPTS = 3;
    static final int MAX_ATTEMPTS = 6;
    static final long LONG_WAIT_WINDOW_MS = 15_000L;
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
    private final BooleanSupplier launchWaiting;
    private Long windowOpenedAt;

    /**
     * @param downloadFailed true once another file failed for good
     * @param launchWaiting read at every step of a wait longer than the quick ones; true ends it, so a launch never waits for it
     */
    ManifestRetries(int maxAttempts, BooleanSupplier downloadFailed, BooleanSupplier launchWaiting) {
        this.maxAttempts = maxAttempts;
        this.downloadFailed = downloadFailed;
        this.launchWaiting = launchWaiting;
    }

    /** Waits before the next try of a file whose try number {@code attempt} failed. False means give up. */
    boolean await(int attempt, BooleanSupplier shouldStop) throws IOException, InterruptedException {
        final long base = FIRST_DELAY_MS << (attempt - 1);
        // Jitter only lengthens the wait, so the shortest file still covers the whole window.
        final long delay = base + ThreadLocalRandom.current().nextLong(base / 4 + 1);
        final boolean longWait = attempt >= QUICK_ATTEMPTS;
        if (longWait && attempt >= maxAttempts) return false;
        // The checks also run after the last step, so no request starts once the download stopped or failed, once a
        // launch joined, or when a stalled process wakes up past the window.
        for (long left = delay; ; left -= STEP_MS) {
            if (DownloadService.shouldStopTransfer(shouldStop)) throw new IOException(DownloadService.DOWNLOAD_STOPPED_ERROR);
            if (downloadFailed.getAsBoolean()) return false;
            if (longWait && (launchWaiting.getAsBoolean() || !fitsWindow(Math.max(left, 0)))) return false;
            if (left <= 0) return true;
            pause.sleep(Math.min(left, STEP_MS));
        }
    }

    private synchronized boolean fitsWindow(long left) {
        final long now = clock.getAsLong();
        if (windowOpenedAt == null) windowOpenedAt = now;
        return now - windowOpenedAt + left <= LONG_WAIT_WINDOW_MS;
    }
}
