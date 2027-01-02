package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Looper;
import androidx.annotation.NonNull;
import androidx.work.Configuration;
import androidx.work.Constraints;
import androidx.work.ListenableWorker;
import androidx.work.NetworkType;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerFactory;
import androidx.work.WorkerParameters;
import androidx.work.impl.WorkManagerImpl;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowConnectivityManager;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class UnvalidatedNetworkDownloadTest {

    private static final int INTERNET = NetworkCapabilities.NET_CAPABILITY_INTERNET;
    private static final int VALIDATED = NetworkCapabilities.NET_CAPABILITY_VALIDATED;
    private static final int CAPTIVE_PORTAL = NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL;
    private static final int NOT_VPN = NetworkCapabilities.NET_CAPABILITY_NOT_VPN;
    // Hidden in the SDK.
    private static final int NOT_VCN_MANAGED = 28;

    private static final Constraints CONNECTED = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();

    private Context context;
    private ConnectivityManager connectivity;

    @Before
    public void setUp() {
        this.context = RuntimeEnvironment.getApplication();
        this.connectivity = (ConnectivityManager) this.context.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    // A real network also carries these, which NetworkRequest.Builder asks for by default.
    private static NetworkCapabilities network(final int... capabilities) {
        final NetworkCapabilities network = ShadowNetworkCapabilities.newInstance();
        for (final int base : new int[] {
            NetworkCapabilities.NET_CAPABILITY_TRUSTED,
            NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED,
            NOT_VCN_MANAGED
        }) {
            Shadows.shadowOf(network).addCapability(base);
        }
        Shadows.shadowOf(network).removeCapability(NOT_VPN);
        for (final int capability : capabilities) {
            Shadows.shadowOf(network).addCapability(capability);
        }
        return network;
    }

    private Constraints constraintsOn(final NetworkCapabilities current) {
        Shadows.shadowOf(this.connectivity).setNetworkCapabilities(this.connectivity.getActiveNetwork(), current);
        return DownloadWorkerManager.networkConstraints(this.context, false, true);
    }

    @Test
    public void unvalidatedInternet_requiresANetworkButNotValidation() {
        final Constraints constraints = this.constraintsOn(network(INTERNET, NOT_VPN));
        final NetworkRequest request = constraints.getRequiredNetworkRequest();

        assertNotNull("An unvalidated network must not wait for validation", request);
        assertTrue(request.hasCapability(INTERNET));
        assertFalse(request.hasCapability(VALIDATED));
        assertTrue(request.canBeSatisfiedBy(network(INTERNET, NOT_VPN)));
        assertTrue("A VPN is accepted, as with CONNECTED", request.canBeSatisfiedBy(network(INTERNET)));
        assertTrue(request.canBeSatisfiedBy(network(INTERNET, NOT_VPN, VALIDATED)));
        assertFalse("Offline work must stay queued", request.canBeSatisfiedBy(null));
        assertFalse("A network without internet must not start work", request.canBeSatisfiedBy(network(NOT_VPN)));
    }

    @Test
    public void everyOtherNetworkState_keepsTheConnectedConstraint() {
        assertEquals("validated", CONNECTED, this.constraintsOn(network(INTERNET, NOT_VPN, VALIDATED)));
        assertEquals("validated VPN", CONNECTED, this.constraintsOn(network(INTERNET, VALIDATED)));
        assertEquals("captive portal", CONNECTED, this.constraintsOn(network(INTERNET, NOT_VPN, CAPTIVE_PORTAL)));
        assertEquals("no internet", CONNECTED, this.constraintsOn(network(NOT_VPN)));
        assertEquals("offline", CONNECTED, this.constraintsOn(null));
    }

    @Test
    public void unreadableNetworkState_keepsTheConnectedConstraint() {
        final ConnectivityManager broken = mock(ConnectivityManager.class);
        when(broken.getNetworkCapabilities(any())).thenThrow(new SecurityException("Package android does not belong to 10000"));
        final Context host = mock(Context.class);
        assertEquals(CONNECTED, DownloadWorkerManager.networkConstraints(host, false, true));
        when(host.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(broken);
        assertEquals(CONNECTED, DownloadWorkerManager.networkConstraints(host, false, true));
    }

    @Test
    public void beforeAndroid9_keepsTheConnectedConstraint() {
        final int sdk = Build.VERSION.SDK_INT;
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", Build.VERSION_CODES.O_MR1);
        try {
            assertEquals(CONNECTED, this.constraintsOn(network(INTERNET, NOT_VPN)));
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", sdk);
        }
    }

    @Test
    public void emulatorsStillNeedNoNetwork() {
        assertEquals(Constraints.NONE, DownloadWorkerManager.networkConstraints(this.context, true, true));
    }

    public static final class StartedWorker extends Worker {

        static volatile CountDownLatch started;

        public StartedWorker(@NonNull final Context context, @NonNull final WorkerParameters params) {
            super(context, params);
        }

        @NonNull
        @Override
        public Result doWork() {
            started.countDown();
            return Result.success();
        }
    }

    // Library resources are not packaged in these tests. WorkManager only reads its default booleans.
    private static Context workManagerContext(final Context base) {
        final Resources original = base.getResources();
        final Resources resources = new Resources(base.getAssets(), original.getDisplayMetrics(), original.getConfiguration()) {
            @Override
            public boolean getBoolean(final int id) {
                return false;
            }
        };
        return new ContextWrapper(base) {
            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public Resources getResources() {
                return resources;
            }
        };
    }

    private static void forgetWorkManager() {
        ReflectionHelpers.setStaticField(WorkManagerImpl.class, "sDelegatedInstance", null);
        ReflectionHelpers.setStaticField(WorkManagerImpl.class, "sDefaultInstance", null);
    }

    /** Reads a stored request back as WorkManager 2.10.0 and 2.10.1 do: the default capabilities return. */
    @Implements(className = "androidx.work.impl.utils.NetworkRequest28", isInAndroidSdk = false)
    public static class OldRequestDecoder {

        @Implementation
        protected static NetworkRequest createNetworkRequest(final int[] capabilities, final int[] transports) {
            final NetworkRequest.Builder request = new NetworkRequest.Builder();
            for (final int capability : capabilities) request.addCapability(capability);
            for (final int transport : transports) request.addTransportType(transport);
            return request.build();
        }
    }

    /** Real WorkManager and database, started through the updater as an automatic check does. */
    private final class Queue implements AutoCloseable {

        final Context app = workManagerContext(UnvalidatedNetworkDownloadTest.this.context);
        final CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        final String fingerprint = Build.FINGERPRINT;

        Queue() {
            // Robolectric's own fingerprint is taken for an emulator.
            ReflectionHelpers.setStaticField(Build.class, "FINGERPRINT", "phone");
            forgetWorkManager();
            StartedWorker.started = new CountDownLatch(1);
            WorkManager.initialize(
                this.app,
                new Configuration.Builder()
                    .setWorkerFactory(
                        new WorkerFactory() {
                            @Override
                            public ListenableWorker createWorker(
                                @NonNull final Context appContext,
                                @NonNull final String workerClassName,
                                @NonNull final WorkerParameters parameters
                            ) {
                                return new StartedWorker(appContext, parameters);
                            }
                        }
                    )
                    .build()
            );
            this.updater.appContext = this.app;
            this.updater.documentsDir = this.app.getFilesDir();
            this.updater.prefs = this.app.getSharedPreferences("unvalidated", Context.MODE_PRIVATE);
            this.updater.editor = this.updater.prefs.edit();
        }

        /** Starts the given automatic retry (0 is the first download), charged as the plugin does. */
        void download(final String version, final int retry) {
            for (int i = 1; i < retry; i++) this.updater.incrementIncompleteDownloadRetryCount(version);
            if (retry > 0) assertEquals(CapgoUpdater.RETRY_CHARGED, this.updater.chargeIncompleteDownloadRetry(version, true));
            assertNotNull(this.updater.downloadBackground("https://example.com/bundle.zip", version, "", "checksum", null, false));
        }

        WorkInfo stored(final String version) throws Exception {
            final List<WorkInfo> work = WorkManager.getInstance(this.app).getWorkInfosByTag(version).get(10, TimeUnit.SECONDS);
            assertEquals(1, work.size());
            return work.get(0);
        }

        void networkBecomes(final NetworkCapabilities current) {
            final ConnectivityManager manager = UnvalidatedNetworkDownloadTest.this.connectivity;
            Shadows.shadowOf(manager).setNetworkCapabilities(manager.getActiveNetwork(), current);
            for (final ConnectivityManager.NetworkCallback callback : List.copyOf(Shadows.shadowOf(manager).getNetworkCallbacks())) {
                callback.onCapabilitiesChanged(manager.getActiveNetwork(), current);
            }
        }

        /** WorkManager hands the worker over on the main thread, which is this one. */
        boolean startsWithin(final int milliseconds) throws Exception {
            for (int i = 0; i < milliseconds / 10; i++) {
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                if (StartedWorker.started.await(10, TimeUnit.MILLISECONDS)) return true;
            }
            return false;
        }

        @Override
        public void close() {
            WorkManagerImpl.getInstance(this.app).closeDatabase();
            forgetWorkManager();
            ReflectionHelpers.setStaticField(Build.class, "FINGERPRINT", this.fingerprint);
        }
    }

    @Test
    public void queuedDownload_startsOnAnUnvalidatedNetwork() throws Exception {
        this.constraintsOn(network(INTERNET));
        try (Queue queue = new Queue()) {
            queue.download("1.2.3", 0);

            assertTrue("The download never started", queue.startsWithin(10_000));
            final NetworkRequest stored = queue.stored("1.2.3").getConstraints().getRequiredNetworkRequest();
            assertNotNull(stored);
            assertFalse("The stored request must keep accepting a VPN", stored.hasCapability(NOT_VPN));
            assertFalse(stored.hasCapability(VALIDATED));
        }
    }

    // WorkManager can read an unvalidated network, then register after the test validates it.
    // Android delivers current capabilities on registration, but Robolectric only saves the callback.
    @Implements(ConnectivityManager.class)
    public static class InitialCapabilitiesConnectivityManager extends ShadowConnectivityManager {

        @Implementation
        @Override
        protected void registerDefaultNetworkCallback(final ConnectivityManager.NetworkCallback callback) {
            super.registerDefaultNetworkCallback(callback);
            final Network active = getActiveNetwork();
            if (active != null) {
                final NetworkCapabilities capabilities = getNetworkCapabilities(active);
                if (capabilities != null) callback.onCapabilitiesChanged(active, capabilities);
            }
        }
    }

    @Test
    @Config(
        shadows = { OldRequestDecoder.class, InitialCapabilitiesConnectivityManager.class },
        instrumentedPackages = "androidx.work.impl.utils"
    )
    public void requestChangedByStorage_returnsToConnected() throws Exception {
        this.constraintsOn(network(INTERNET));
        try (Queue queue = new Queue()) {
            queue.download("1.2.3", 0);

            for (int i = 0; i < 500 && !CONNECTED.equals(queue.stored("1.2.3").getConstraints()); i++) Thread.sleep(10);
            assertEquals("A VPN would stay blocked", CONNECTED, queue.stored("1.2.3").getConstraints());
            queue.networkBecomes(network(INTERNET, VALIDATED));
            assertTrue("The download must start once the VPN is validated", queue.startsWithin(10_000));
        }
    }

    @Test
    public void lastAutomaticRetry_waitsOutACaptivePortal() throws Exception {
        this.constraintsOn(network(INTERNET, NOT_VPN));
        try (Queue queue = new Queue()) {
            queue.download("1.2.3", CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES);
            assertEquals(CONNECTED, queue.stored("1.2.3").getConstraints());

            queue.networkBecomes(network(INTERNET, NOT_VPN, CAPTIVE_PORTAL));
            assertFalse("The portal would use up the last retry", queue.startsWithin(300));
            queue.networkBecomes(network(INTERNET, NOT_VPN, VALIDATED));
            assertTrue("The download must start after sign-in", queue.startsWithin(10_000));
        }
    }

    @Test
    public void earlierAutomaticRetries_doNotWaitForValidation() throws Exception {
        this.constraintsOn(network(INTERNET, NOT_VPN));
        try (Queue queue = new Queue()) {
            queue.download("1.2.3", CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES - 1);
            assertTrue("A retry remains after this one", queue.startsWithin(10_000));
        }
    }
}
