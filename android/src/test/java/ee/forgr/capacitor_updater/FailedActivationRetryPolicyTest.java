package ee.forgr.capacitor_updater;

import static ee.forgr.capacitor_updater.FailedActivationRetryPolicy.Decision.RETRY;
import static ee.forgr.capacitor_updater.FailedActivationRetryPolicy.Decision.WAIT;
import static ee.forgr.capacitor_updater.FailedActivationRetryPolicy.Decision.WAIT_RESTART_FROM_NOW;
import static org.junit.Assert.assertEquals;

import ee.forgr.capacitor_updater.FailedActivationRetryPolicy.Instant;
import org.junit.Test;

/** Pure tests of the single daily retry rule for a bundle that failed activation. */
public class FailedActivationRetryPolicyTest {

    private static final long HOUR = 60L * 60 * 1000;
    private static final long DAY = 24 * HOUR;
    private static final long T0 = 1_800_000_000_000L;

    private static FailedActivationRetryPolicy.Decision decide(final Instant failedAt, final Instant now) {
        return FailedActivationRetryPolicy.decide(failedAt, now);
    }

    @Test
    public void sameBootUsesTheMonotonicClockOnly() {
        final Instant failed = new Instant(T0, 10 * HOUR, "7");
        assertEquals(WAIT, decide(failed, new Instant(T0 + 23 * HOUR, 33 * HOUR, "7")));
        assertEquals(RETRY, decide(failed, new Instant(T0 + DAY, 34 * HOUR, "7")));
        // Wall clock moved back a year, but 24 h really passed: retry.
        assertEquals(RETRY, decide(failed, new Instant(T0 - 365 * DAY, 34 * HOUR, "7")));
        // Wall clock moved forward a year, but only one hour passed: no retry.
        assertEquals(WAIT, decide(failed, new Instant(T0 + 365 * DAY, 11 * HOUR, "7")));
    }

    @Test
    public void clockSetIntoTheFutureAtFailureNeverBlocksForever() {
        // Recorded while the clock read ten days ahead; the device then rebooted with the right time.
        final Instant failed = new Instant(T0 + 10 * DAY, 2 * HOUR, "7");
        final Instant corrected = new Instant(T0, HOUR, "8");
        assertEquals(WAIT_RESTART_FROM_NOW, decide(failed, corrected));
        // After the restart the wait is measured from the corrected reading: at most 24 h.
        assertEquals(WAIT, decide(corrected, new Instant(T0 + 23 * HOUR, 24 * HOUR, "8")));
        assertEquals(RETRY, decide(corrected, new Instant(T0 + DAY, 25 * HOUR, "8")));
    }

    @Test
    public void clockMovedBackAfterARebootNeverGrantsARetry() {
        final Instant failed = new Instant(T0, 5 * HOUR, "7");
        for (int day = 1; day <= 30; day++) {
            assertEquals(WAIT_RESTART_FROM_NOW, decide(failed, new Instant(T0 - day * DAY, HOUR, "8")));
        }
    }

    @Test
    public void afterARebootTheWallClockDecides() {
        final Instant failed = new Instant(T0, 30 * HOUR, "7");
        assertEquals(WAIT, decide(failed, new Instant(T0 + 23 * HOUR, HOUR, "8")));
        assertEquals(RETRY, decide(failed, new Instant(T0 + DAY, HOUR, "8")));
        // Lower monotonic reading means a reboot even with the same boot id.
        assertEquals(RETRY, decide(failed, new Instant(T0 + DAY, HOUR, "7")));
    }

    @Test
    public void withoutBootIdsEstimatedBootTimesDecide() {
        final Instant failed = new Instant(T0, 10 * HOUR, null);
        // Same estimated boot time: monotonic clock, unaffected by a wall clock change of a day.
        assertEquals(RETRY, decide(failed, new Instant(T0 + DAY, 34 * HOUR, null)));
        // Different estimated boot time: the wall clock decides, so a clock set forward can grant one retry.
        assertEquals(RETRY, decide(failed, new Instant(T0 + 2 * DAY, 12 * HOUR, null)));
        // Different estimated boot time (rebooted or clock changed): wall clock, never moved back.
        assertEquals(WAIT_RESTART_FROM_NOW, decide(failed, new Instant(T0 - HOUR, 30 * HOUR, null)));
    }

    @Test
    public void recordWithoutTimeStartsTheWaitNow() {
        assertEquals(WAIT_RESTART_FROM_NOW, decide(null, new Instant(T0, HOUR, null)));
    }
}
