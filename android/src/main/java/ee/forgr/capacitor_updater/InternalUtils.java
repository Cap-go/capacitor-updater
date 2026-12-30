package ee.forgr.capacitor_updater;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.os.Build;
import com.getcapacitor.JSObject;
import com.getcapacitor.util.JSONUtils;
import java.io.BufferedReader;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.WeakHashMap;
import org.json.JSONException;
import org.json.JSONObject;

public class InternalUtils {

    static final String CAPACITOR_CONFIG_ASSET = "capacitor.config.json";

    private static final class CachedRootConfig {

        static final CachedRootConfig ABSENT = new CachedRootConfig(null, null);

        final String rawJson;
        final JSONObject rootJson;

        CachedRootConfig(final String rawJson, final JSONObject rootJson) {
            this.rawJson = rawJson;
            this.rootJson = rootJson;
        }
    }

    // APK assets are immutable per AssetManager; weak keys keep Robolectric/mock tests isolated and GC-safe.
    private static final Map<AssetManager, CachedRootConfig> ROOT_CONFIG_CACHE = new WeakHashMap<>();

    /**
     * Converts a Map to JSObject for proper bridge serialization.
     */
    public static JSObject mapToJSObject(Map<String, Object> map) {
        JSObject jsObject = new JSObject();
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            jsObject.put(entry.getKey(), entry.getValue());
        }
        return jsObject;
    }

    public static String getPackageName(PackageManager pm, String packageName) {
        try {
            PackageInfo pInfo = getPackageInfoInternal(pm, packageName);
            return pInfo != null ? pInfo.packageName : null;
        } catch (PackageManager.NameNotFoundException e) {
            // Exception is handled internally, and null is returned to indicate the package name could not be retrieved
            return null;
        }
    }

    private static String readAssetStreamAsString(final AssetManager assets, final String assetPath) throws IOException {
        final StringBuilder buffer = new StringBuilder();
        try (final BufferedReader reader = new BufferedReader(new InputStreamReader(assets.open(assetPath), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                buffer.append(line).append('\n');
            }
        }
        return buffer.toString();
    }

    private static CachedRootConfig getCachedRootConfig(final Context context) {
        if (context == null) {
            return CachedRootConfig.ABSENT;
        }
        final AssetManager assets = context.getAssets();
        if (assets == null) {
            return CachedRootConfig.ABSENT;
        }
        synchronized (ROOT_CONFIG_CACHE) {
            final CachedRootConfig cached = ROOT_CONFIG_CACHE.get(assets);
            if (cached != null) {
                return cached;
            }
        }
        CachedRootConfig computed = CachedRootConfig.ABSENT;
        try {
            final String raw = readAssetStreamAsString(assets, CAPACITOR_CONFIG_ASSET);
            JSONObject parsed = null;
            try {
                parsed = new JSONObject(raw);
            } catch (JSONException ignored) {
                // Keep raw JSON cached for readAssetAsString while root config lookups fall back cleanly.
            }
            computed = new CachedRootConfig(raw, parsed);
        } catch (IOException ignored) {
            // Keep ABSENT sentinel when asset is unreadable or missing.
        }
        synchronized (ROOT_CONFIG_CACHE) {
            final CachedRootConfig existing = ROOT_CONFIG_CACHE.get(assets);
            if (existing != null) {
                return existing;
            }
            ROOT_CONFIG_CACHE.put(assets, computed);
            return computed;
        }
    }

    static String readAssetAsString(final Context context, final String assetPath) throws IOException {
        if (context == null) {
            throw new FileNotFoundException(assetPath);
        }
        if (CAPACITOR_CONFIG_ASSET.equals(assetPath)) {
            final CachedRootConfig cached = getCachedRootConfig(context);
            if (cached.rawJson == null) {
                throw new FileNotFoundException(CAPACITOR_CONFIG_ASSET);
            }
            return cached.rawJson;
        }
        final AssetManager assets = context.getAssets();
        if (assets == null) {
            throw new FileNotFoundException(assetPath);
        }
        return readAssetStreamAsString(assets, assetPath);
    }

    /** Replaces CapConfig.getString for root keys: Capacitor 9 removed it. */
    public static String getRootConfigString(Context context, String key, String defaultValue) {
        if (context == null || key == null) {
            return defaultValue;
        }
        final CachedRootConfig cached = getCachedRootConfig(context);
        if (cached.rootJson == null) {
            return defaultValue;
        }
        return JSONUtils.getString(cached.rootJson, key, defaultValue);
    }

    private static PackageInfo getPackageInfoInternal(PackageManager pm, String packageName) throws PackageManager.NameNotFoundException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0));
        } else {
            return getPackageInfoLegacy(pm, packageName, (int) (long) 0);
        }
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getPackageInfoLegacy(
        PackageManager pm,
        String packageName,
        int flags
    ) throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(packageName, flags);
    }
}
