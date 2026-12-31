/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

/**
 * The single daily retry rule for a bundle rolled back because it never called notifyAppReady.
 *
 * <p>The plugin cannot tell a broken bundle from a slow device, so the exact failed bundle (same version and
 * checksum) is skipped by automatic updates, but at most for {@link #RETRY_INTERVAL_MS}. Once that much time has
 * passed, the next automatic check downloads it again. Only a new install that rolls back again starts a new wait.
 *
 * <p>Time is measured on the monotonic clock (elapsedRealtime, which counts deep sleep) while the device has not
 * rebooted, so changing the wall clock has no effect. After a reboot the wall clock is used: if it reads earlier than
 * the recorded time (clock moved back, or the failure was recorded while the clock was set into the future), the wait
 * restarts from now. The wait is therefore never longer than {@link #RETRY_INTERVAL_MS} after the clock is correct,
 * and moving the clock back never grants a retry.
 */
final class FailedActivationRetryPolicy {

    static final long RETRY_INTERVAL_MS = 24L * 60 * 60 * 1000;

    /**
     * Without a boot identifier, two readings belong to the same boot when their estimated boot times agree this
     * closely. A wrong guess can shorten the wait by at most this much.
     */
    static final long BOOT_TIME_TOLERANCE_MS = 5L * 60 * 1000;

    /** A point in time read from both clocks. bootId is null when the platform does not expose one. */
    static final class Instant {

        final long wallMs;
        final long monotonicMs;
        final String bootId;

        Instant(final long wallMs, final long monotonicMs, final String bootId) {
            this.wallMs = wallMs;
            this.monotonicMs = monotonicMs;
            this.bootId = bootId == null || bootId.isEmpty() ? null : bootId;
        }
    }

    enum Decision {
        /** Keep skipping the failed bundle. */
        WAIT,
        /** Keep skipping, and store now as the new failure time: the wall clock reads earlier than the record. */
        WAIT_RESTART_FROM_NOW,
        /** Download the failed bundle once more. */
        RETRY
    }

    private FailedActivationRetryPolicy() {}

    static Decision decide(final Instant failedAt, final Instant now) {
        if (failedAt == null) {
            return Decision.WAIT_RESTART_FROM_NOW;
        }
        if (isSameBoot(failedAt, now)) {
            return now.monotonicMs - failedAt.monotonicMs >= RETRY_INTERVAL_MS ? Decision.RETRY : Decision.WAIT;
        }
        if (now.wallMs < failedAt.wallMs) {
            return Decision.WAIT_RESTART_FROM_NOW;
        }
        return now.wallMs - failedAt.wallMs >= RETRY_INTERVAL_MS ? Decision.RETRY : Decision.WAIT;
    }

    private static boolean isSameBoot(final Instant failedAt, final Instant now) {
        if (now.monotonicMs < failedAt.monotonicMs) {
            return false;
        }
        if (failedAt.bootId != null && now.bootId != null) {
            return failedAt.bootId.equals(now.bootId);
        }
        if (failedAt.bootId != null || now.bootId != null) {
            return false;
        }
        final long failedBootTime = failedAt.wallMs - failedAt.monotonicMs;
        final long nowBootTime = now.wallMs - now.monotonicMs;
        return Math.abs(failedBootTime - nowBootTime) <= BOOT_TIME_TOLERANCE_MS;
    }
}
