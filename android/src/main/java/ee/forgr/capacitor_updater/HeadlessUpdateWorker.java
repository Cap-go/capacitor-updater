/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import androidx.annotation.NonNull;
import androidx.core.content.pm.PackageInfoCompat;
import androidx.work.Constraints;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import com.getcapacitor.CapConfig;
import com.getcapacitor.PluginConfig;
import com.getcapacitor.plugin.WebView;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Runs a live update check with no Activity and no Capacitor bridge, for example when an
 * update-check push wakes a killed app. Delegates the entire check, gate enforcement
 * (`httpsOnly`, `builtinMinimum`, `allowPreview`, `http3`, `publicKey`, V4 checksum,
 * retry cap) and in-process download to the shared Rust engine (`headlessUpdateCheck`).
 */
public class HeadlessUpdateWorker extends Worker {

    static final String UNIQUE_WORK_NAME = "capacitor_updater_headless_update_check";
    private static final String PLUGIN_VERSION = "9.1.9";

    public HeadlessUpdateWorker(@NonNull final Context context, @NonNull final WorkerParameters params) {
        super(context, params);
    }

    /** Queue a headless update check. Safe to call from any thread, including an FCM service. */
    public static void enqueue(@NonNull final Context context) {
        final OneTimeWorkRequest.Builder builder = new OneTimeWorkRequest.Builder(HeadlessUpdateWorker.class)
            .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag(UNIQUE_WORK_NAME);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST);
        }
        WorkManager.getInstance(context.getApplicationContext()).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            builder.build()
        );
    }

    @NonNull
    @Override
    public Result doWork() {
        final Context context = getApplicationContext();
        try {
            final PluginConfig config = CapConfig.loadDefault(context).getPluginConfiguration("CapacitorUpdater");
            final boolean osLogging = config.getBoolean("osLogging", true);
            final Logger logger = new Logger("CapgoUpdater", new Logger.Options(osLogging));
            try {
                final String status = run(context, logger);
                logger.info("Headless update check finished: " + status);
            } catch (final Exception e) {
                logger.error("Headless update check failed: " + e.getMessage());
            }
        } catch (final Exception e) {
            final Logger fallback = new Logger("CapgoUpdater", new Logger.Options(true));
            fallback.error("Headless update check skipped: invalid Capacitor config (" + e.getMessage() + ")");
        }
        // Never retry: the next launch or push runs a fresh check.
        return Result.success();
    }

    static String run(final Context context, final Logger logger) throws PackageManager.NameNotFoundException {
        if (CapacitorUpdaterPlugin.isInstanceLoaded()) {
            return "handed_over";
        }
        if (!CapgoCoreNative.isAvailable()) {
            logger.error("Headless update check skipped: native core unavailable: " + CapgoCoreNative.loadError());
            return "failed";
        }
        final CapConfig capConfig = CapConfig.loadDefault(context);
        final PluginConfig config = capConfig.getPluginConfiguration("CapacitorUpdater");
        final String serverUrl = capConfig.getServerUrl();
        final boolean serverUrlConfigured = serverUrl != null && !serverUrl.isEmpty();
        final PackageInfo packageInfo = getPackageInfo(context);
        final String versionName = config.getString("version", packageInfo.versionName);
        final String versionCode = Long.toString(PackageInfoCompat.getLongVersionCode(packageInfo));

        String appId = context.getPackageName();
        appId = CapacitorUpdaterPlugin.getRootConfigString(context, "appId", appId);
        appId = config.getString("appId", appId);
        if (appId == null || appId.isEmpty()) {
            return "skipped";
        }

        final SharedPreferences prefs = context.getSharedPreferences(WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
        final JSONObject identity;
        final JSONObject input;
        try {
            identity = new JSONObject()
                .put("appId", appId)
                .put("pluginVersion", PLUGIN_VERSION)
                .put("versionBuild", versionName == null ? "" : versionName)
                .put("versionCode", versionCode)
                .put("versionOs", Build.VERSION.RELEASE)
                .put("deviceId", DeviceIdHelper.getOrCreateDeviceId(context, prefs));
            final JSONObject nativeInfo = new JSONObject()
                .put("versionName", versionName == null ? "" : versionName)
                .put("versionCode", versionCode)
                .put("serverUrlConfigured", serverUrlConfigured)
                .put("noBackupDir", context.getNoBackupFilesDir().getAbsolutePath());
            input = new JSONObject()
                .put("config", config.getConfigJSON())
                .put("native", nativeInfo)
                .put("applyCurrent", !CapacitorUpdaterPlugin.isInstanceLoaded());
        } catch (final JSONException e) {
            logger.error("Headless update check skipped: invalid config payload: " + e.getMessage());
            return "failed";
        }

        try (CapgoEngine engine = CapgoUpdater.createHeadlessEngine(context, prefs, identity, WebView.CAP_SERVER_PATH, logger)) {
            final JSONObject result = engine.call("headlessUpdateCheck", input);
            return result.optString("status", "failed");
        } catch (final CapgoCore.Failure | RuntimeException e) {
            logger.error("Headless update check failed: " + e.getMessage());
            return "failed";
        }
    }

    private static PackageInfo getPackageInfo(final Context context) throws PackageManager.NameNotFoundException {
        final PackageManager packageManager = context.getPackageManager();
        final String packageName = context.getPackageName();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0));
        }
        return packageManager.getPackageInfo(packageName, 0);
    }
}
