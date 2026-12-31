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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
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
        return DownloadWorkerManager.networkConstraints(this.context, false);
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
        assertEquals(CONNECTED, DownloadWorkerManager.networkConstraints(host, false));
        when(host.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(broken);
        assertEquals(CONNECTED, DownloadWorkerManager.networkConstraints(host, false));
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
        assertEquals(Constraints.NONE, DownloadWorkerManager.networkConstraints(this.context, true));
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

    /** Real WorkManager and database: the queued row is read back before its constraint is evaluated. */
    @Test
    public void queuedDownload_startsOnAnUnvalidatedNetwork() throws Exception {
        final Network active = this.connectivity.getActiveNetwork();
        Shadows.shadowOf(this.connectivity).setNetworkCapabilities(active, network(INTERNET));
        final Context app = workManagerContext(this.context);
        forgetWorkManager();
        StartedWorker.started = new CountDownLatch(1);
        try {
            WorkManager.initialize(
                app,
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
            final CompletableFuture<DownloadWorkerManager.ObservedWork> queued = new CompletableFuture<>();
            DownloadWorkerManager.enqueueDownload(
                app,
                "https://example.com/bundle.zip",
                "unvalidatedId",
                app.getFilesDir().getAbsolutePath(),
                "bundle.zip",
                "1.2.3",
                "",
                "checksum",
                "",
                false,
                false,
                "app.example",
                "8.0.0",
                true,
                "store",
                "",
                "device",
                "1",
                "1",
                "14",
                "",
                "",
                false,
                0,
                queued::complete,
                () -> queued.cancel(false),
                queued::completeExceptionally
            );
            queued.get(10, TimeUnit.SECONDS);

            // WorkManager hands the worker over on the main thread, which is this one.
            boolean started = false;
            for (int i = 0; i < 1000 && !started; i++) {
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                started = StartedWorker.started.await(10, TimeUnit.MILLISECONDS);
            }
            final List<WorkInfo> work = WorkManager.getInstance(app).getWorkInfosByTag("unvalidatedId").get(10, TimeUnit.SECONDS);
            assertEquals(1, work.size());
            assertTrue("The download never started, state " + work.get(0).getState(), started);
            final NetworkRequest stored = work.get(0).getConstraints().getRequiredNetworkRequest();
            assertNotNull(stored);
            assertFalse("The stored request must keep accepting a VPN", stored.hasCapability(NOT_VPN));
            assertFalse(stored.hasCapability(VALIDATED));
        } finally {
            WorkManagerImpl.getInstance(app).closeDatabase();
            forgetWorkManager();
        }
    }
}
