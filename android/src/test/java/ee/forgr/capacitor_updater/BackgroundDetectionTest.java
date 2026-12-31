package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAppTask;

/**
 * Background detection on Android 8 to 13, where it relies on the task the activity runs in: a queued update
 * installs when the user leaves the app, however the app was started, and never while the app is still on screen.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = { 28, 33 })
public class BackgroundDetectionTest {

    private static final String PACKAGE = "com.example.app";
    private static final String ALIAS = PACKAGE + ".HolidayIcon";
    private static final String SPLASH = PACKAGE + ".SplashActivity";
    private static final String CAMERA = PACKAGE + ".CameraActivity";

    private static final String MAIN = MainActivity.class.getName();
    private static final int OWN_TASK = 7;
    private static final int OTHER_TASK = 8;

    private static TestPlugin plugin;

    /** Forwards its lifecycle to the plugin, as Capacitor's BridgeActivity does. */
    public static class MainActivity extends AppCompatActivity {

        private AppCompatDelegate delegate;

        /** Not needed here, and the real one requires the theme resources. */
        @Override
        public AppCompatDelegate getDelegate() {
            if (this.delegate == null) {
                this.delegate = mock(AppCompatDelegate.class);
                when(this.delegate.attachBaseContext2(any())).thenAnswer((invocation) -> invocation.getArgument(0));
            }
            return this.delegate;
        }

        @Override
        public int getTaskId() {
            return plugin.taskId;
        }

        @Override
        protected void onStart() {
            super.onStart();
            plugin.activity = this;
            plugin.handleOnStart();
        }

        @Override
        protected void onStop() {
            super.onStop();
            plugin.handleOnStop();
        }
    }

    private static final class TestPlugin extends CapacitorUpdaterPlugin {

        AppCompatActivity activity;
        int taskId = OWN_TASK;
        int foregrounds;
        int reloads;
        boolean holdThreads;
        final List<Runnable> heldThreads = new ArrayList<>();

        @Override
        public AppCompatActivity getActivity() {
            return this.activity;
        }

        @Override
        public Context getContext() {
            return RuntimeEnvironment.getApplication();
        }

        @Override
        public void appMovedToForeground() {
            this.foregrounds++;
            super.appMovedToForeground();
        }

        @Override
        public Thread startNewThread(final Runnable function, final Number waitTime) {
            return new Thread();
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            if ("DeferredNotifyAppReadyCheck".equals(function.getClass().getSimpleName())) {
                // Sleeps for appReadyTimeout before it looks for a missing notifyAppReady.
                return new Thread();
            }
            if (this.holdThreads) {
                this.heldThreads.add(function);
            } else {
                function.run();
            }
            return new Thread();
        }

        @Override
        protected boolean _reload() {
            this.reloads++;
            return true;
        }
    }

    private final BundleInfo current = new BundleInfo("current", "1.0.0", BundleStatus.SUCCESS, new Date(), "");
    private final BundleInfo queued = new BundleInfo("queued", "2.0.0", BundleStatus.PENDING, new Date(), "");
    private CapgoUpdater updater;
    private ActivityController<MainActivity> main;
    private int staged;
    /** Runs while setQueuedBundle waits for deleteLock, before it asks whether the bundle is still wanted. */
    private Runnable whileWaitingForTheLock;

    @Before
    public void setUp() throws Exception {
        this.updater = mock(CapgoUpdater.class);
        when(this.updater.getCurrentBundle()).thenReturn(this.current);
        when(this.updater.getFallbackBundle()).thenReturn(this.current);
        when(this.updater.getNextBundle()).thenReturn(this.queued);
        when(this.updater.getBundleInfo(this.queued.getId())).thenReturn(this.queued);
        when(this.updater.captureResetState()).thenReturn(new CapgoUpdater.ResetState("public", BundleInfo.ID_BUILTIN, null));
        this.staged = 0;
        this.whileWaitingForTheLock = null;
        when(this.updater.setQueuedBundle(eq(this.queued), any())).thenAnswer((invocation) -> {
            if (this.whileWaitingForTheLock != null) {
                this.whileWaitingForTheLock.run();
            }
            final BooleanSupplier stillWanted = invocation.getArgument(1);
            if (stillWanted != null && !stillWanted.getAsBoolean()) {
                return false;
            }
            this.staged++;
            when(this.updater.getCurrentBundle()).thenReturn(this.queued);
            when(this.updater.getNextBundle()).thenReturn(null);
            return true;
        });
        plugin = new TestPlugin();
        plugin.implementation = this.updater;
        plugin.setLoggerForTesting(mock(Logger.class));
        plugin.setAutoUpdateModeForTesting("off");
        final DelayUpdateUtils delayUpdateUtils = mock(DelayUpdateUtils.class);
        when(delayUpdateUtils.parseDelayConditions("[]")).thenReturn(new ArrayList<>());
        setField("delayUpdateUtils", delayUpdateUtils);
        setField("prefs", RuntimeEnvironment.getApplication().getSharedPreferences("test", Context.MODE_PRIVATE));
    }

    private static void setField(final String name, final Object value) throws Exception {
        final Field field = CapacitorUpdaterPlugin.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(plugin, value);
    }

    /** Opens the Capacitor activity in a task that {@code base} started. */
    private void open(final Intent base) {
        final Intent own = MAIN.equals(base.getComponent().getClassName()) ? base : intent(MAIN);
        this.open(base, own, MAIN);
    }

    private void open(final Intent base, final Intent own, final String reportedTop) {
        this.tasks(task(base, reportedTop));
        this.main = Robolectric.buildActivity(MainActivity.class, own).create().start().resume();
        assertEquals("the first start checks for updates", 1, plugin.foregrounds);
        assertNothingInstalled();
    }

    /** The activity stops while {@code tasks}, most recent first, are what the system reports. */
    private void stopWith(final ActivityManager.AppTask... tasks) {
        this.tasks(tasks);
        this.main.pause().stop();
    }

    /** The user left, but the thread that installs has not run yet. */
    private void stopWithTheInstallHeld(final String start) {
        plugin.holdThreads = true;
        this.stopWith(task(intent(start), MAIN));
        plugin.holdThreads = false;
    }

    private static void runHeldThreads() {
        final List<Runnable> held = new ArrayList<>(plugin.heldThreads);
        plugin.heldThreads.clear();
        held.forEach(Runnable::run);
    }

    private void comeBack() {
        this.main.restart().resume();
    }

    private void tasks(final ActivityManager.AppTask... tasks) {
        final Context context = RuntimeEnvironment.getApplication();
        shadowOf((ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE)).setAppTasks(List.of(tasks));
    }

    /** The task the Capacitor activity runs in. */
    private static ActivityManager.AppTask task(final Intent base, final String topActivity) {
        return task(OWN_TASK, base, topActivity);
    }

    private static ActivityManager.AppTask task(final int id, final Intent base, final String topActivity) {
        return task(id, base, new ComponentName(PACKAGE, topActivity));
    }

    private static ActivityManager.AppTask task(final int id, final Intent base, final ComponentName topActivity) {
        final ActivityManager.RecentTaskInfo info = new ActivityManager.RecentTaskInfo();
        info.id = id;
        info.baseIntent = base;
        info.topActivity = topActivity;
        final ActivityManager.AppTask task = ShadowAppTask.newInstance();
        ((ShadowAppTask) Shadow.extract(task)).setTaskInfo(info);
        return task;
    }

    private static Intent intent(final String activity) {
        return new Intent(Intent.ACTION_MAIN).setComponent(new ComponentName(PACKAGE, activity));
    }

    private void assertInstalledOnce() {
        assertEquals(1, this.staged);
        assertEquals(1, plugin.reloads);
    }

    private void assertNothingInstalled() {
        assertEquals(0, this.staged);
        assertEquals(0, plugin.reloads);
    }

    // The user leaves the app: install.

    @Test
    public void installsWhenLeavingAnAppStartedByItsMainActivity() throws Exception {
        this.open(intent(MAIN));
        this.stopWith(task(intent(MAIN), MAIN));
        this.assertInstalledOnce();
    }

    @Test
    public void installsWhenLeavingAnAppStartedByASplashActivity() throws Exception {
        this.open(intent(SPLASH));
        this.stopWith(task(intent(SPLASH), MAIN));
        this.assertInstalledOnce();
    }

    @Test
    public void installsWhenLeavingAnAppStartedByANotificationActivity() throws Exception {
        final Intent notification = intent(PACKAGE + ".NotificationActivity").setAction("OPEN_MESSAGE");
        this.open(notification);
        this.stopWith(task(notification, MAIN));
        this.assertInstalledOnce();
    }

    @Test
    public void installsWhenLeavingAnAppStartedByADeepLink() throws Exception {
        final Intent toMain = intent(MAIN).setAction(Intent.ACTION_VIEW).setData(Uri.parse("https://example.com/item/1"));
        this.open(toMain);
        this.stopWith(task(toMain, MAIN));
        this.assertInstalledOnce();
    }

    @Test
    public void installsWhenLeavingAnAppStartedByADeepLinkActivity() throws Exception {
        final Intent toRouter = intent(PACKAGE + ".LinkActivity")
            .setAction(Intent.ACTION_VIEW)
            .setData(Uri.parse("https://example.com/item/1"));
        this.open(toRouter);
        this.stopWith(task(toRouter, MAIN));
        this.assertInstalledOnce();
    }

    /** Android 8 and 9 report the alias as the top activity and the real activity in the base intent. */
    @Test
    public void installsWhenLeavingAnAppStartedByAnAliasReportedAsTopActivity() throws Exception {
        this.open(intent(MAIN), intent(ALIAS), ALIAS);
        this.stopWith(task(intent(MAIN), ALIAS));
        this.assertInstalledOnce();
    }

    /** Android 10 to 13 resolve the alias for both. */
    @Test
    public void installsWhenLeavingAnAppStartedByAResolvedAlias() throws Exception {
        this.open(intent(MAIN), intent(ALIAS), MAIN);
        this.stopWith(task(intent(MAIN), MAIN));
        this.assertInstalledOnce();
    }

    @Test
    public void installsWhenLeavingWhileAnOlderTaskOfTheAppIsStillOpen() throws Exception {
        this.open(intent(SPLASH));
        this.stopWith(task(intent(SPLASH), MAIN), task(OTHER_TASK, intent(CAMERA), CAMERA));
        this.assertInstalledOnce();
    }

    /** Two documents of the app: same activities, different tasks. */
    @Test
    public void installsWhenLeavingTheFrontOneOfTwoIdenticalTasks() throws Exception {
        for (final String start : new String[] { MAIN, SPLASH }) {
            this.setUp();
            this.open(intent(start));
            this.stopWith(task(intent(start), MAIN), task(OTHER_TASK, intent(start), MAIN));
            this.assertInstalledOnce();
        }
    }

    @Test
    public void neverInstallsUnderAnIdenticalTaskOfTheApp() throws Exception {
        for (final String start : new String[] { MAIN, SPLASH }) {
            this.setUp();
            this.open(intent(start));
            this.stopWith(task(OTHER_TASK, intent(start), MAIN), task(intent(start), MAIN));
            this.assertNothingInstalled();
        }
    }

    @Test
    public void comparesWithTheBaseIntentWhenATaskIdIsUnknown() throws Exception {
        for (final int[] ids : new int[][] {
            { -1, OWN_TASK },
            { OWN_TASK, -1 },
            { -1, -1 }
        }) {
            this.setUp();
            plugin.taskId = ids[1];
            this.open(intent(SPLASH));
            this.stopWith(task(ids[0], intent(SPLASH), MAIN));
            this.assertNothingInstalled();

            this.setUp();
            plugin.taskId = ids[1];
            this.open(intent(MAIN));
            this.stopWith(task(ids[0], intent(MAIN), MAIN));
            this.assertInstalledOnce();
        }
    }

    @Test
    public void comparesWithTheBaseIntentWithoutAnActivity() throws Exception {
        plugin.activity = null;
        this.tasks(task(intent(SPLASH), MAIN));
        plugin.handleOnStop();
        this.assertNothingInstalled();

        this.tasks(task(intent(MAIN), MAIN));
        plugin.handleOnStop();
        this.assertInstalledOnce();
    }

    // Foreground side.

    @Test
    public void checksAgainOnEveryReturnToAnAppStartedByASplashActivity() throws Exception {
        this.open(intent(SPLASH));
        for (int returns = 1; returns <= 3; returns++) {
            this.stopWith(task(intent(SPLASH), MAIN));
            this.comeBack();
            assertEquals(1 + returns, plugin.foregrounds);
        }
        this.assertInstalledOnce();
    }

    @Test
    public void closingAnOwnActivityIsNotAReturnToTheApp() throws Exception {
        for (final String start : new String[] { MAIN, SPLASH }) {
            this.setUp();
            this.open(intent(start));
            this.stopWith(task(intent(start), CAMERA));
            this.comeBack();
            assertEquals(start, 1, plugin.foregrounds);
            this.assertNothingInstalled();

            // Leaving the app afterwards installs as usual.
            this.stopWith(task(intent(start), MAIN));
            this.assertInstalledOnce();
        }
    }

    // The user still sees the app: never install.

    @Test
    public void neverInstallsUnderAnotherActivityOfTheTask() throws Exception {
        final ComponentName[] onTop = {
            new ComponentName(PACKAGE, CAMERA),
            new ComponentName("com.android.chrome", "org.chromium.chrome.browser.customtabs.CustomTabActivity"),
            new ComponentName("com.google.android.gms", "com.google.android.gms.wallet.PaymentSheetActivity"),
            new ComponentName("com.google.android.permissioncontroller", "com.android.permissioncontroller.GrantPermissionsActivity")
        };
        for (final String start : new String[] { MAIN, SPLASH }) {
            for (final ComponentName top : onTop) {
                this.setUp();
                this.open(intent(start));
                this.stopWith(task(OWN_TASK, intent(start), top));
                this.assertNothingInstalled();
            }
        }
    }

    @Test
    public void neverInstallsWhileOnlyPaused() throws Exception {
        // A permission dialog or the other half of a split screen takes the focus, the app stays visible.
        for (final String start : new String[] { MAIN, SPLASH }) {
            this.setUp();
            this.open(intent(start));
            this.main.pause();
            this.assertNothingInstalled();
            this.main.resume();
            this.assertNothingInstalled();
            assertEquals(1, plugin.foregrounds);
        }
    }

    @Test
    public void neverInstallsWhenTheActivityIsRecreated() throws Exception {
        for (final String start : new String[] { MAIN, SPLASH }) {
            this.setUp();
            this.open(intent(start));
            // A rotation, or any other configuration change the activity does not handle itself.
            this.main.recreate();
            this.assertNothingInstalled();
        }
    }

    @Test
    public void neverInstallsWhileAnotherTaskOfTheAppIsOnScreen() throws Exception {
        for (final String start : new String[] { MAIN, SPLASH }) {
            this.setUp();
            this.open(intent(start));
            this.stopWith(task(OTHER_TASK, intent(CAMERA), CAMERA), task(intent(start), MAIN));
            this.assertNothingInstalled();
        }
    }

    @Test
    public void neverInstallsWhenTheUserIsAlreadyBack() throws Exception {
        for (final String start : new String[] { MAIN, SPLASH }) {
            this.setUp();
            this.open(intent(start));
            this.stopWithTheInstallHeld(start);
            this.comeBack();
            runHeldThreads();
            this.assertNothingInstalled();
        }
    }

    @Test
    public void staysQueuedWhenTheUserReturnsJustBeforeTheInstall() throws Exception {
        for (final String start : new String[] { MAIN, SPLASH }) {
            this.setUp();
            this.open(intent(start));
            final CapgoUpdater.ResetState state = this.updater.captureResetState();
            when(this.updater.captureResetState()).thenAnswer((invocation) -> {
                this.comeBack();
                return state;
            });
            this.stopWithTheInstallHeld(start);
            runHeldThreads();
            this.assertNothingInstalled();

            // The next time the user leaves, it installs.
            doReturn(state).when(this.updater).captureResetState();
            this.stopWith(task(intent(start), MAIN));
            this.assertInstalledOnce();
        }
    }

    @Test
    public void staysQueuedWhenTheUserReturnsWhileTheInstallWaitsForTheDeleteLock() throws Exception {
        for (final String start : new String[] { MAIN, SPLASH }) {
            this.setUp();
            this.open(intent(start));
            this.whileWaitingForTheLock = this::comeBack;
            this.stopWithTheInstallHeld(start);
            runHeldThreads();
            this.assertNothingInstalled();
            verify(this.updater, never()).clearNextBundleIfMatches(this.queued.getId());

            // The next time the user leaves, it installs.
            this.whileWaitingForTheLock = null;
            this.stopWith(task(intent(start), MAIN));
            this.assertInstalledOnce();
        }
    }
}
