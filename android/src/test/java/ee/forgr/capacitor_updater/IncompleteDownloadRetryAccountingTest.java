package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public class IncompleteDownloadRetryAccountingTest {

    private static final String VERSION = "2.0.0";
    private CapgoUpdater updater;

    @Before
    public void setUp() {
        final SharedPreferences prefs = RuntimeEnvironment.getApplication().getSharedPreferences(
            "retry-accounting-test",
            Context.MODE_PRIVATE
        );
        prefs.edit().clear().commit();
        updater = new CapgoUpdater(null);
        updater.prefs = prefs;
        updater.editor = prefs.edit();
    }

    @Test
    public void reservationChargesTheNextStartEvenWithoutAdmission() {
        updater.reserveIncompleteDownloadRetry(VERSION);
        assertTrue(updater.hasIncompleteDownloadRetryReservation(VERSION));

        // Simulates a new process: the record that justified the retry is gone, but the reservation survived.
        final boolean charged = updater.chargeIncompleteDownloadRetry(VERSION, false) == CapgoUpdater.RETRY_CHARGED;
        assertTrue(charged);
        assertEquals(1, updater.incompleteDownloadRetryCount(VERSION));

        updater.settleIncompleteDownloadRetry(VERSION, charged, true, false);
        assertEquals(1, updater.incompleteDownloadRetryCount(VERSION));
        assertFalse(updater.hasIncompleteDownloadRetryReservation(VERSION));
    }

    @Test
    public void notStartedRefundsButKeepsReservation() {
        updater.reserveIncompleteDownloadRetry(VERSION);
        final boolean charged = updater.chargeIncompleteDownloadRetry(VERSION, true) == CapgoUpdater.RETRY_CHARGED;
        updater.settleIncompleteDownloadRetry(VERSION, charged, false, false);

        assertEquals(0, updater.incompleteDownloadRetryCount(VERSION));
        assertTrue(updater.hasIncompleteDownloadRetryReservation(VERSION));
    }

    @Test
    public void reusedRefundsAndClearsReservation() {
        updater.incrementIncompleteDownloadRetryCount(VERSION);
        updater.reserveIncompleteDownloadRetry(VERSION);
        final boolean charged = updater.chargeIncompleteDownloadRetry(VERSION, true) == CapgoUpdater.RETRY_CHARGED;
        assertEquals(2, updater.incompleteDownloadRetryCount(VERSION));

        updater.settleIncompleteDownloadRetry(VERSION, charged, false, true);
        assertEquals(1, updater.incompleteDownloadRetryCount(VERSION));
        assertFalse(updater.hasIncompleteDownloadRetryReservation(VERSION));
    }

    @Test
    public void firstDownloadWithoutAdmissionOrReservationIsFree() {
        assertEquals(CapgoUpdater.RETRY_NOT_CHARGED, updater.chargeIncompleteDownloadRetry(VERSION, false));
        assertEquals(0, updater.incompleteDownloadRetryCount(VERSION));
    }

    @Test
    public void integrityBlockedRetriesStayBoundedUntilSuccess() {
        updater.markIntegrityBlockedVersion(VERSION);
        for (int i = 0; i < CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES; i++) {
            final boolean charged =
                updater.chargeIncompleteDownloadRetry(VERSION, updater.isIntegrityBlockedVersion(VERSION)) == CapgoUpdater.RETRY_CHARGED;
            updater.settleIncompleteDownloadRetry(VERSION, charged, true, false);
        }
        assertEquals(CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES, updater.incompleteDownloadRetryCount(VERSION));
        assertTrue(updater.isIntegrityBlockedVersion(VERSION));
        // At the cap, an admitted charge is refused atomically instead of starting another replacement.
        assertEquals(CapgoUpdater.RETRY_REFUSED, updater.chargeIncompleteDownloadRetry(VERSION, true));
        assertEquals(CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES, updater.incompleteDownloadRetryCount(VERSION));

        updater.resetIncompleteDownloadRetryCount(VERSION);
        assertEquals(0, updater.incompleteDownloadRetryCount(VERSION));
        assertFalse(updater.isIntegrityBlockedVersion(VERSION));
    }

    @Test
    public void onlyTheChargedAttemptSettlesItsCharge() {
        updater.reserveIncompleteDownloadRetry(VERSION);
        final boolean charged = updater.chargeIncompleteDownloadRetry(VERSION, true) == CapgoUpdater.RETRY_CHARGED;
        assertTrue(charged);
        updater.bindChargedRetryAttempt(VERSION, "AAAAAAAAAA");
        updater.settleIncompleteDownloadRetry(VERSION, charged, true, false);
        assertEquals("AAAAAAAAAA", updater.pendingRetryChargeAttempt(VERSION));

        // A different same-version attempt (for example a manual download) refused before its request: not refunded.
        updater.retireChargedRetryAttempt(VERSION, "BBBBBBBBBB", true);
        assertEquals(1, updater.incompleteDownloadRetryCount(VERSION));
        assertTrue(updater.hasPendingRetryCharge(VERSION));

        // The charged attempt's own pre-request refusal returns its slot and restores the reservation, once.
        updater.retireChargedRetryAttempt(VERSION, "AAAAAAAAAA", true);
        assertEquals(0, updater.incompleteDownloadRetryCount(VERSION));
        assertTrue(updater.hasIncompleteDownloadRetryReservation(VERSION));
        assertFalse(updater.hasPendingRetryCharge(VERSION));
        updater.retireChargedRetryAttempt(VERSION, "AAAAAAAAAA", true);
        assertEquals(0, updater.incompleteDownloadRetryCount(VERSION));
    }

    @Test
    public void zipDestSweepOnlyMatchesArchiveRecordKeys() {
        assertTrue(CapgoUpdater.isZipDestKey("Ab3dE5gH9k" + CapgoUpdater.ZIP_DEST_SUFFIX));
        assertFalse(CapgoUpdater.isZipDestKey("release" + CapgoUpdater.ZIP_DEST_SUFFIX));
        assertFalse(CapgoUpdater.isZipDestKey("capgo_incomplete_retry_count_x" + CapgoUpdater.ZIP_DEST_SUFFIX));
        assertFalse(CapgoUpdater.isZipDestKey(CapgoUpdater.ZIP_DEST_SUFFIX));
    }

    @Test
    public void substitutedBundleMustMatchTheOfferedZipChecksum() {
        final BundleInfo cached = new BundleInfo("Ab3dE5gH9k", VERSION, BundleStatus.SUCCESS, new java.util.Date(), "abc123");
        assertTrue(CapacitorUpdaterPlugin.matchesOfferedChecksum(cached, "ABC123"));
        assertFalse(CapacitorUpdaterPlugin.matchesOfferedChecksum(cached, "def456"));
        assertFalse(CapacitorUpdaterPlugin.matchesOfferedChecksum(cached, ""));
        // Manifest offers are not decided by a ZIP checksum.
        assertTrue(CapacitorUpdaterPlugin.matchesOfferedChecksum(cached, null));
    }
}
