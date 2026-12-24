package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.robolectric.RuntimeEnvironment;

public abstract class ActivationTestFixture {

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    static final class StatsCapturingUpdater extends CapgoUpdater {

        final List<String> stats = new ArrayList<>();

        @Override
        public void sendStats(final String action, final String versionName, final String oldVersionName) {
            stats.add(action + ":" + versionName);
        }

        StatsCapturingUpdater() {
            super(mock(Logger.class));
        }

        @Override
        public void sendStats(final String action, final String versionName) {
            this.stats.add(action + ":" + versionName);
        }
    }

    /** Creates isolated persistent updater state with the native version already upgraded to 2.0.0. */
    StatsCapturingUpdater activationUpdater() throws IOException {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.documentsDir = this.temporaryFolder.newFolder();
        updater.CAP_SERVER_PATH = "server-path";
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("activation-floor", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();
        updater.versionBuild = "2.0.0";
        return updater;
    }

    /** Installs a real on-disk bundle and its metadata as if it survived a native upgrade. */
    BundleInfo retainedBundle(final CapgoUpdater updater, final String id, final String version) throws IOException {
        File directory = CapgoUpdater.resolveBundleDirectory(updater.documentsDir, id);
        assertTrue(directory.mkdirs());
        Files.write(new File(directory, "index.html").toPath(), "<html></html>".getBytes(StandardCharsets.UTF_8));
        BundleInfo bundle = new BundleInfo(id, version, BundleStatus.SUCCESS, new Date(), "checksum");
        assertTrue(updater.saveBundleInfo(id, bundle));
        return bundle;
    }
}
