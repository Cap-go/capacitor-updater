package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.getcapacitor.Bridge;
import java.io.File;
import java.io.IOException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ShakeMenuGoHomeTest extends ActivationTestFixture {

    @Test
    public void goHomeReportsRefusedQueueWithoutReloadingCurrentBundle() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo live = retainedBundle(updater, "current001", "2.2.0");
        assertTrue(updater.stagePendingReload(live));
        BundleInfo old = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.setNextBundle(old.getId()));
        updater.builtinMinimum = true;
        Bridge bridge = mock(Bridge.class);
        Logger logger = mock(Logger.class);

        ShakeMenu.goHome(updater, bridge, logger);

        assertNull(updater.getNextBundle());
        assertEquals(live.getId(), updater.getCurrentBundle().getId());
        assertTrue(new File(CapgoUpdater.resolveBundleDirectory(updater.documentsDir, live.getId()), "index.html").isFile());
        verifyNoInteractions(bridge);
        verify(logger).error("Go Home could not activate bundle " + old.getId());
        verify(logger, never()).info("Reload app done");
    }
}
