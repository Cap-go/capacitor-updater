/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import java.util.Objects;
import java.util.function.DoubleSupplier;
import java.util.function.LongConsumer;

/**
 * Retry budget and cancellation of the automatic foreground update check (same rules as UpdateCheckRetry.swift).
 *
 * A session opens with a foreground check and closes for good on the first cancellation cause, so nothing can
 * retry again before the next foreground. While waiting, only a delayed task exists: no thread, no wake lock.
 */
final class UpdateCheckRetry {

    /** Runs a task after a delay and returns what cancels it. */
    interface Scheduler {
        Runnable schedule(Runnable task, long delayMs);
    }

    static final int MAX_RETRIES = 3;
    private static final long[] BASE_DELAYS_MS = { 2_000L, 8_000L, 30_000L };
    private static final double MAX_JITTER = 0.5d;

    private final Scheduler scheduler;
    private final DoubleSupplier random;

    // All guarded by this.
    private boolean open;
    private int attempts;
    // Identifies one scheduled retry: any later transition makes older tokens stale.
    private long token;
    private String identity;
    private Runnable cancelPending;
    private Runnable cancelRequest;

    UpdateCheckRetry(final Scheduler scheduler, final DoubleSupplier random) {
        this.scheduler = scheduler;
        this.random = random;
    }

    static long delayMs(final int attempt, final double random) {
        final long base = BASE_DELAYS_MS[attempt];
        return base + (long) (base * MAX_JITTER * Math.min(1d, Math.max(0d, random)));
    }

    /** A foreground check starts: drop the previous session and get a fresh budget. */
    void openSession() {
        this.close();
        synchronized (this) {
            this.open = true;
            this.attempts = 0;
        }
    }

    /** Cancels the waiting or running retry and refuses new ones until the next session. */
    void close() {
        final Runnable pending;
        final Runnable request;
        synchronized (this) {
            this.open = false;
            this.token++;
            pending = this.cancelPending;
            request = this.cancelRequest;
            this.cancelPending = null;
            this.cancelRequest = null;
        }
        if (pending != null) {
            pending.run();
        }
        if (request != null) {
            request.run();
        }
    }

    /**
     * Schedules the next retry of a check that got no HTTP response.
     *
     * @param identity server, app and channel the check was for; see {@link #isCurrent}
     * @return the delay in ms, or -1 when the session is closed or its budget is spent
     */
    synchronized long schedule(final String identity, final LongConsumer retry) {
        if (!this.open || this.attempts >= MAX_RETRIES) {
            return -1L;
        }
        final long delay = delayMs(this.attempts++, this.random.getAsDouble());
        final long retryToken = ++this.token;
        this.identity = identity;
        this.cancelRequest = null;
        this.cancelPending = this.scheduler.schedule(() -> retry.accept(retryToken), delay);
        return delay;
    }

    /** False once the retry was cancelled or replaced, or when it would now ask for something else. */
    synchronized boolean isCurrent(final long retryToken, final String currentIdentity) {
        return this.open && this.token == retryToken && Objects.equals(this.identity, currentIdentity);
    }

    /** Attaches what aborts the running request, or aborts it at once when the retry was cancelled meanwhile. */
    void attachRequest(final long retryToken, final Runnable cancel) {
        synchronized (this) {
            if (this.open && this.token == retryToken) {
                this.cancelRequest = cancel;
                return;
            }
        }
        cancel.run();
    }

    /** Ends the session for a retry whose response is about to be used. Only one caller can win. */
    synchronized boolean claim(final long retryToken, final String currentIdentity) {
        if (!this.isCurrent(retryToken, currentIdentity)) {
            return false;
        }
        this.open = false;
        this.token++;
        this.cancelPending = null;
        this.cancelRequest = null;
        return true;
    }
}
