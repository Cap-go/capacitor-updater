/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import android.content.SharedPreferences;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Website mode (Capgo Website Live plan): the deployed static website is the source of truth.
 * Capgo only answers whether the app may update and from which URL; files are fetched directly
 * from the website. No channels, stats, encryption or checksum signatures are involved.
 */
final class WebsiteModeUpdater {

    static final String DEFAULT_WEBSITE_LIVE_URL = "https://plugin.capgo.app/website_live";
    static final String VERSION_PREFIX = "web-";
    static final int MAX_ASSET_COUNT = 1000;
    static final long MAX_ASSET_BYTES = 100L * 1024L * 1024L;
    /** Total bytes a single crawl may download; past it the update fails. */
    static final long MAX_TOTAL_BYTES = 300L * 1024L * 1024L;
    static final long MAX_CHECK_INTERVAL_SECONDS = 24L * 60L * 60L;
    /** Floor for check_interval_seconds (also used when it is missing) so devices cannot stampede the backend. */
    static final long MIN_CHECK_INTERVAL_SECONDS = 300L;
    static final int MAX_FAILED_VERSIONS = 50;
    /** A failed website version is retried once this has elapsed (the site may be fixed without changing index.html). */
    static final long FAILED_VERSION_TTL_MS = 24L * 60L * 60L * 1000L;

    static final String PREF_LAST_CHECK_MS = "CapacitorUpdater.websiteMode.lastCheckMs";
    static final String PREF_CHECK_INTERVAL_MS = "CapacitorUpdater.websiteMode.checkIntervalMs";
    static final String PREF_LAST_MODE = "CapacitorUpdater.websiteMode.lastMode";
    /** App ID the stored throttle interval and mode were recorded for: another app ID is never throttled by them. */
    static final String PREF_LAST_APP_ID = "CapacitorUpdater.websiteMode.lastAppId";
    static final String PREF_FAILED_VERSIONS = "CapacitorUpdater.websiteMode.failedVersions";

    static final String MODE_WEBSITE = "website";
    static final String MODE_CAPGO = "capgo";

    /**
     * href is only taken from {@code <link>} elements (stylesheets, icons, manifest, preloads) and SVG
     * {@code <use>}/{@code <image>} (sprites, also {@code xlink:href}): {@code <a href>} is navigation,
     * handled separately by {@link #PAGE_LINK_PATTERN}.
     * Unquoted attribute values ({@code <script src=/main.js>}) are valid HTML: they end at whitespace or
     * {@code >} and are only matched in a well-formed start tag (tag name, then attributes made of name and
     * optional value), so script code such as {@code el.src=x} or {@code if (i<n) { const src = item.js }} is
     * not taken for markup. Like the HTML tokenizer, an unquoted value keeps {@code =}, {@code <}, quotes and backticks after its first
     * character ({@code <script src=/main.js?rev=42>} loads {@code /main.js?rev=42}); a quote only opens a
     * quoted value when it comes first.
     */
    private static final String UNQUOTED_VALUE_TEXT = "[^\\s\"'>][^\\s>]*";
    private static final String UNQUOTED_VALUE = "(" + UNQUOTED_VALUE_TEXT + ")";
    /** Attributes of a start tag before the one matched; non-capturing so each pattern keeps one group. */
    private static final String START_TAG_ATTRIBUTES =
        "(?:\\s+[\\w:.@-]+(?:\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|" + UNQUOTED_VALUE_TEXT + "))?)*?";
    private static final String[] MARKUP_PATTERNS = new String[] {
        "src\\s*=\\s*[\"']([^\"']+)[\"']",
        "<link\\b[^>]*?\\bhref\\s*=\\s*[\"']([^\"']+)[\"']",
        "srcset\\s*=\\s*[\"']([^\"']+)[\"']",
        "url\\(\\s*[\"']?([^\"')]+)[\"']?\\s*\\)",
        "@import\\s+[\"']([^\"']+)[\"']",
        "<(?:use|image|feimage)\\b[^>]*?\\bhref\\s*=\\s*[\"']([^\"']+)[\"']",
        "<[a-z][\\w:-]*" + START_TAG_ATTRIBUTES + "\\s+src\\s*=\\s*" + UNQUOTED_VALUE,
        "<link" + START_TAG_ATTRIBUTES + "\\s+href\\s*=\\s*" + UNQUOTED_VALUE,
        "<[a-z][\\w:-]*" + START_TAG_ATTRIBUTES + "\\s+srcset\\s*=\\s*" + UNQUOTED_VALUE,
        "<(?:use|image|feimage)" + START_TAG_ATTRIBUTES + "\\s+(?:xlink:)?href\\s*=\\s*" + UNQUOTED_VALUE
    };
    private static final Pattern SRCSET_PATTERN = Pattern.compile(MARKUP_PATTERNS[2], Pattern.CASE_INSENSITIVE);
    private static final Pattern UNQUOTED_SRCSET_PATTERN = Pattern.compile(MARKUP_PATTERNS[8], Pattern.CASE_INSENSITIVE);
    private static final Pattern[] COMPILED_MARKUP_PATTERNS = new Pattern[] {
        Pattern.compile(MARKUP_PATTERNS[0], Pattern.CASE_INSENSITIVE),
        Pattern.compile(MARKUP_PATTERNS[1], Pattern.CASE_INSENSITIVE),
        SRCSET_PATTERN,
        Pattern.compile(MARKUP_PATTERNS[3], Pattern.CASE_INSENSITIVE),
        Pattern.compile(MARKUP_PATTERNS[4], Pattern.CASE_INSENSITIVE),
        Pattern.compile(MARKUP_PATTERNS[5], Pattern.CASE_INSENSITIVE),
        Pattern.compile(MARKUP_PATTERNS[6], Pattern.CASE_INSENSITIVE),
        Pattern.compile(MARKUP_PATTERNS[7], Pattern.CASE_INSENSITIVE),
        UNQUOTED_SRCSET_PATTERN,
        Pattern.compile(MARKUP_PATTERNS[9], Pattern.CASE_INSENSITIVE)
    };

    private static boolean isSrcsetPattern(final Pattern pattern) {
        return pattern == SRCSET_PATTERN || pattern == UNQUOTED_SRCSET_PATTERN;
    }

    /**
     * CSS {@code url()} and {@code @import}: their values are CSS (also inside an HTML {@code <style>}), never HTML
     * attribute values, so character references are not decoded in them.
     */
    private static boolean isCssPattern(final Pattern pattern) {
        return pattern == COMPILED_MARKUP_PATTERNS[3] || pattern == COMPILED_MARKUP_PATTERNS[4];
    }

    /**
     * {@code <a href>}/{@code <area href>} of the entry HTML: same-origin static pages (.html/.htm) are
     * bundled best effort so multi-page sites keep working offline. SPA routes (no extension) are not files.
     */
    static final Pattern PAGE_LINK_PATTERN = Pattern.compile(
        "<a(?:rea)?\\b[^>]*?\\bhref\\s*=\\s*[\"']([^\"']+)[\"']",
        Pattern.CASE_INSENSITIVE
    );
    /**
     * First {@code <base href>} of an HTML document (see {@link #effectiveBaseUrl}). Only the real {@code href}
     * attribute counts (preceded by whitespace in a well-formed start tag, like {@link #START_TAG_ATTRIBUTES}), so
     * {@code <base data-href="https://cdn.example/" href="/">} reads {@code /}. The value may be quoted (single or
     * double, running to the matching quote) or unquoted ({@code <base href=/app/>}, ending at whitespace or
     * {@code >}). Group 1 is the value in every form.
     */
    private static final Pattern BASE_HREF_PATTERN = Pattern.compile(
        "<base" + START_TAG_ATTRIBUTES + "\\s+href\\s*=\\s*[\"']?((?<=\")[^\"]+|(?<=')[^']+|(?<![\"'])" + UNQUOTED_VALUE_TEXT + ")",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern PAGE_EXTENSION = Pattern.compile("\\.html?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SRCSET_ITEM = Pattern.compile("^(\\s*)(\\S+)(.*)$", Pattern.DOTALL);
    private static final Pattern JS_ASSET_PATTERN = Pattern.compile(
        "[\"'`]([^\"'`\\s]+\\.(?:js|mjs|css|json|wasm|png|jpg|jpeg|gif|svg|webp|avif|ico|woff|woff2|ttf|otf|txt)(?:\\?[^\"'`\\s]*)?)[\"'`]",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern REQUIRED_EXTENSION = Pattern.compile("\\.(?:js|mjs|css)$", Pattern.CASE_INSENSITIVE);
    /** Video and audio are never bundled: they stay loaded from the network. */
    private static final Pattern MEDIA_EXTENSION = Pattern.compile("\\.(?:mp4|webm|mov|mp3|m4a|ogg|wav)$", Pattern.CASE_INSENSITIVE);
    /** Data files referenced from JS may be API responses, so their URLs in JS are never rewritten. */
    private static final Pattern DATA_EXTENSION = Pattern.compile("\\.(?:json|txt)$", Pattern.CASE_INSENSITIVE);

    /** Parsed body of {@code GET website_live?app_id=}. Unknown fields are ignored. */
    static final class LiveResponse {

        final boolean allowed;
        final String mode;
        final String websiteUrl;
        final String downloadBaseUrl;
        final long checkIntervalSeconds;
        final String reason;

        LiveResponse(
            final boolean allowed,
            final String mode,
            final String websiteUrl,
            final String downloadBaseUrl,
            final long checkIntervalSeconds,
            final String reason
        ) {
            this.allowed = allowed;
            this.mode = mode;
            this.websiteUrl = websiteUrl;
            this.downloadBaseUrl = downloadBaseUrl;
            this.checkIntervalSeconds = checkIntervalSeconds;
            this.reason = reason;
        }

        boolean isCapgoMode() {
            return MODE_CAPGO.equals(this.mode);
        }

        /** True only when the website may be downloaded and its URL is usable. */
        boolean isWebsiteUpdateAllowed() {
            return this.allowed && MODE_WEBSITE.equals(this.mode) && parseHttpsUrl(this.websiteUrl) != null;
        }

        static LiveResponse parse(final String body) {
            if (body == null || body.trim().isEmpty()) {
                return null;
            }
            try {
                final JSONObject json = new JSONObject(body);
                final boolean allowed = json.optBoolean("allowed", false);
                final String mode = optString(json, "mode");
                final String websiteUrl = optString(json, "website_url");
                final String downloadBaseUrl = optString(json, "download_base_url");
                final String reason = optString(json, "reason");
                long interval = json.optLong("check_interval_seconds", 0L);
                if (interval < MIN_CHECK_INTERVAL_SECONDS) {
                    interval = MIN_CHECK_INTERVAL_SECONDS;
                }
                if (interval > MAX_CHECK_INTERVAL_SECONDS) {
                    interval = MAX_CHECK_INTERVAL_SECONDS;
                }
                return new LiveResponse(allowed, mode, websiteUrl, downloadBaseUrl, interval, reason);
            } catch (JSONException e) {
                return null;
            }
        }

        private static String optString(final JSONObject json, final String key) {
            if (!json.has(key) || json.isNull(key)) {
                return "";
            }
            final Object value = json.opt(key);
            return value instanceof String ? (String) value : "";
        }
    }

    static final class FetchResponse {

        final int statusCode;
        final byte[] data;
        final String contentType;
        /**
         * URL that answered after same-origin redirects (the transport URL, so under download_base_url when one
         * is used), or null when unknown / not redirected. Relative refs inside the body resolve against it.
         */
        final URL finalUrl;

        FetchResponse(final int statusCode, final byte[] data, final String contentType) {
            this(statusCode, data, contentType, null);
        }

        FetchResponse(final int statusCode, final byte[] data, final String contentType, final URL finalUrl) {
            this.statusCode = statusCode;
            this.data = data == null ? new byte[0] : data;
            this.contentType = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
            this.finalUrl = finalUrl;
        }

        boolean isSuccess() {
            return this.statusCode >= 200 && this.statusCode < 300;
        }
    }

    interface Fetcher {
        /**
         * @param bypassCache true for website files (always fetch the deployed bytes); false for the
         *     live check, whose answer may come from the edge cache but never from a device cache
         */
        FetchResponse fetch(URL url, boolean bypassCache) throws IOException;

        /**
         * Same as {@link #fetch(URL, boolean)}, but a body larger than {@code maxBytes} must be rejected before it is
         * buffered: from its declared Content-Length, or while streaming an undeclared body, with a
         * {@link TransferException} marked {@link TransferException#tooLarge}. The crawl passes
         * min(remaining crawl budget, per-file limit). The default ignores the limit (the crawl still checks it).
         */
        default FetchResponse fetch(URL url, boolean bypassCache, long maxBytes) throws IOException {
            return fetch(url, bypassCache);
        }
    }

    /** Minimal persistent key-value store so the logic stays testable on the JVM. */
    interface Store {
        String getString(String key, String fallback);

        long getLong(String key, long fallback);

        void putString(String key, String value);

        void putLong(String key, long value);
    }

    static Store sharedPreferencesStore(final SharedPreferences prefs) {
        return new Store() {
            @Override
            public String getString(final String key, final String fallback) {
                return prefs.getString(key, fallback);
            }

            @Override
            public long getLong(final String key, final long fallback) {
                return prefs.getLong(key, fallback);
            }

            @Override
            public void putString(final String key, final String value) {
                prefs.edit().putString(key, value).apply();
            }

            @Override
            public void putLong(final String key, final long value) {
                prefs.edit().putLong(key, value).apply();
            }
        };
    }

    static final int MAX_WEBSITE_REDIRECTS = 5;

    /** Logging hook so the crawl can report skipped optional assets. */
    interface Log {
        void info(String message);
    }

    /**
     * A transfer that failed after part of the body was received (too large while streaming, connection
     * lost). The crawl charges {@link #receivedBytes} to its byte budget even though the asset is skipped.
     */
    static final class TransferException extends IOException {

        final long receivedBytes;
        /** The body was larger than the requested limit (declared or streamed). */
        final boolean tooLarge;

        TransferException(final String message, final long receivedBytes) {
            this(message, receivedBytes, false);
        }

        TransferException(final String message, final long receivedBytes, final boolean tooLarge) {
            super(message);
            this.receivedBytes = receivedBytes;
            this.tooLarge = tooLarge;
        }
    }

    /** Thrown when the attempt-scoped cancellation check of a download returns true. */
    static final class CancelledException extends IOException {

        CancelledException() {
            super("Website download cancelled");
        }
    }

    private static void throwIfCancelled(final BooleanSupplier isCancelled) throws CancelledException {
        if (isCancelled != null && isCancelled.getAsBoolean()) {
            throw new CancelledException();
        }
    }

    static Fetcher okHttpFetcher() {
        return new Fetcher() {
            @Override
            public FetchResponse fetch(final URL url, final boolean bypassCache) throws IOException {
                return fetch(url, bypassCache, MAX_ASSET_BYTES);
            }

            @Override
            public FetchResponse fetch(final URL url, final boolean bypassCache, final long maxBytes) throws IOException {
                return okHttpFetch(url, bypassCache, Math.min(maxBytes, MAX_ASSET_BYTES));
            }
        };
    }

    private static FetchResponse okHttpFetch(final URL url, final boolean bypassCache, final long maxBytes) throws IOException {
        // Redirects are followed by hand so every hop can be checked against
        // the requested origin: files are saved under the requested path, so
        // another origin must never supply bundle code. The shared client and
        // its policy for other downloads stay unchanged.
        final OkHttpClient.Builder clientBuilder = DownloadService.sharedClient
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false);
        if (!bypassCache) {
            // The live check must reach the network (the edge may cache it): no local
            // OkHttp cache, and no Cache-Control request header sent to the server.
            clientBuilder.cache(null);
        }
        final OkHttpClient client = clientBuilder.build();
        HttpUrl target = HttpUrl.get(url.toString());
        for (int hop = 0; hop <= MAX_WEBSITE_REDIRECTS; hop++) {
            final Request.Builder builder = new Request.Builder().url(target).header("Accept", "*/*").get();
            if (bypassCache) {
                builder.header("Cache-Control", "no-cache");
            }
            final Request request = builder.build();
            try (Response response = client.newCall(request).execute()) {
                if (response.isRedirect()) {
                    final String location = response.header("Location");
                    final HttpUrl next = location == null ? null : response.request().url().resolve(location);
                    if (next == null || !isSameOrigin(url, next.url())) {
                        throw new IOException("Cross-origin redirect from " + url + " blocked");
                    }
                    target = next;
                    continue;
                }
                final ResponseBody body = response.body();
                final String contentType = response.header("Content-Type", "");
                // The URL that answered: relative refs in a redirected stylesheet or script resolve against it.
                final URL finalUrl = response.request().url().url();
                if (!response.isSuccessful() || body == null) {
                    return new FetchResponse(response.code(), new byte[0], contentType, finalUrl);
                }
                final long declared = body.contentLength();
                if (declared > maxBytes) {
                    // Rejected from the declared size: no body read, nothing charged to the budget.
                    throw new TransferException("Asset too large: " + url, 0, true);
                }
                try (InputStream stream = body.byteStream()) {
                    return new FetchResponse(response.code(), readLimited(stream, url, maxBytes), contentType, finalUrl);
                }
            }
        }
        throw new IOException("Too many redirects: " + url);
    }

    /** Reads at most {@code maxBytes}; any failure reports the bytes already received as a {@link TransferException}. */
    static byte[] readLimited(final InputStream stream, final URL url, final long maxBytes) throws IOException {
        final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        final byte[] buffer = new byte[16 * 1024];
        long total = 0;
        int read;
        while (true) {
            try {
                read = stream.read(buffer);
            } catch (IOException e) {
                throw new TransferException(e.getMessage() == null ? "Transfer failed: " + url : e.getMessage(), total);
            }
            if (read == -1) {
                break;
            }
            total += read;
            if (total > maxBytes) {
                throw new TransferException("Asset too large: " + url, total, true);
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private final Fetcher fetcher;
    private final Store store;
    private final String websiteLiveUrl;
    private Log log = (message) -> {};
    /** Crawl byte budget; only lowered by tests. */
    long maxTotalBytes = MAX_TOTAL_BYTES;
    /** Per-asset size cap; only lowered by tests. */
    long maxAssetBytes = MAX_ASSET_BYTES;

    WebsiteModeUpdater(final String websiteLiveUrl, final Fetcher fetcher, final Store store) {
        this.websiteLiveUrl = websiteLiveUrl == null || websiteLiveUrl.trim().isEmpty() ? DEFAULT_WEBSITE_LIVE_URL : websiteLiveUrl.trim();
        this.fetcher = fetcher;
        this.store = store;
    }

    String getWebsiteLiveUrl() {
        return this.websiteLiveUrl;
    }

    void setLog(final Log log) {
        this.log = log == null ? (message) -> {} : log;
    }

    // ---- Backend contract ----

    /** Plain HTTP is only accepted for loopback hosts (local development). */
    static boolean isLoopbackHost(final String host) {
        return (
            "localhost".equals(host) ||
            "127.0.0.1".equals(host) ||
            "10.0.2.2".equals(host) || // NOSONAR Android emulator host alias (Maestro / local dev)
            "::1".equals(host) ||
            "[::1]".equals(host)
        );
    }

    /** Same scheme, host and port: redirects must not change where bundle files come from. */
    static boolean isSameOrigin(final URL a, final URL b) {
        return (
            a.getProtocol().equalsIgnoreCase(b.getProtocol()) &&
            a.getHost().equalsIgnoreCase(b.getHost()) &&
            (a.getPort() == -1 ? a.getDefaultPort() : a.getPort()) == (b.getPort() == -1 ? b.getDefaultPort() : b.getPort())
        );
    }

    /** Asset paths are stored relative to the bundle root, so the website must be served from its root. */
    static boolean isRootWebsiteUrl(final URL url) {
        final String path = url.getPath();
        return path == null || path.isEmpty() || "/".equals(path) || "/index.html".equals(path);
    }

    /**
     * Only app_id is sent: the response is device independent and edge cached.
     * The live answer picks the code the app runs, so it must come over HTTPS.
     */
    static String buildLiveCheckUrl(final String websiteLiveUrl, final String appId) {
        final HttpUrl base = HttpUrl.parse(websiteLiveUrl);
        if (base == null || (!base.isHttps() && !isLoopbackHost(base.host()))) {
            return null;
        }
        return base
            .newBuilder()
            .removeAllQueryParameters("app_id")
            .addQueryParameter("app_id", appId == null ? "" : appId)
            .build()
            .toString();
    }

    LiveResponse fetchLiveResponse(final String appId) throws IOException {
        final String checkUrl = buildLiveCheckUrl(this.websiteLiveUrl, appId);
        if (checkUrl == null) {
            throw new IOException("Invalid websiteLiveUrl");
        }
        // No cache bypass header: the live answer is device independent and edge cached.
        // The fetcher never serves it from a device-side cache.
        final FetchResponse response = this.fetcher.fetch(new URL(checkUrl), false);
        if (!response.isSuccess()) {
            throw new IOException("Website live check failed with HTTP " + response.statusCode);
        }
        final LiveResponse parsed = LiveResponse.parse(new String(response.data, StandardCharsets.UTF_8));
        if (parsed == null) {
            throw new IOException("Website live check returned an invalid response");
        }
        return parsed;
    }

    // ---- Persistent state ----

    boolean isThrottled(final long nowMs) {
        return isThrottled(nowMs, "");
    }

    /** Only the last check of the same {@code appId} throttles: a setAppId() always gets a fresh live check. */
    boolean isThrottled(final long nowMs, final String appId) {
        if (!isRecordedFor(appId)) {
            return false;
        }
        final long last = this.store.getLong(PREF_LAST_CHECK_MS, 0L);
        final long interval = this.store.getLong(PREF_CHECK_INTERVAL_MS, 0L);
        if (last <= 0 || interval <= 0) {
            return false;
        }
        // A clock moved backwards must not block checks forever.
        if (nowMs < last) {
            return false;
        }
        return nowMs - last < interval;
    }

    void recordCheck(final long nowMs, final LiveResponse response) {
        recordCheck(nowMs, response, "");
    }

    void recordCheck(final long nowMs, final LiveResponse response, final String appId) {
        this.store.putString(PREF_LAST_APP_ID, appId == null ? "" : appId);
        this.store.putLong(PREF_LAST_CHECK_MS, nowMs);
        this.store.putLong(PREF_CHECK_INTERVAL_MS, response == null ? 0L : response.checkIntervalSeconds * 1000L);
        this.store.putString(PREF_LAST_MODE, response != null && response.isCapgoMode() ? MODE_CAPGO : MODE_WEBSITE);
    }

    boolean lastKnownModeIsCapgo() {
        return lastKnownModeIsCapgo("");
    }

    /** The mode recorded for {@code appId}; website mode when the last live answer was for another app ID. */
    boolean lastKnownModeIsCapgo(final String appId) {
        return isRecordedFor(appId) && MODE_CAPGO.equals(this.store.getString(PREF_LAST_MODE, MODE_WEBSITE));
    }

    private boolean isRecordedFor(final String appId) {
        return this.store.getString(PREF_LAST_APP_ID, "").equals(appId == null ? "" : appId);
    }

    boolean isFailedVersion(final String version) {
        return isFailedVersion(version, System.currentTimeMillis());
    }

    /** A failed version is skipped for {@link #FAILED_VERSION_TTL_MS}, then retried. */
    boolean isFailedVersion(final String version, final long nowMs) {
        if (version == null) {
            return false;
        }
        final Long failedAt = readFailedVersions().get(version);
        return failedAt != null && !isFailedEntryExpired(failedAt, nowMs);
    }

    void markFailedVersion(final String version) {
        markFailedVersion(version, System.currentTimeMillis());
    }

    void markFailedVersion(final String version, final long nowMs) {
        if (version == null || !version.startsWith(VERSION_PREFIX)) {
            return;
        }
        final List<String> failed = new ArrayList<>();
        for (Map.Entry<String, Long> entry : readFailedVersions().entrySet()) {
            if (!entry.getKey().equals(version) && !isFailedEntryExpired(entry.getValue(), nowMs)) {
                failed.add(entry.getKey() + ":" + entry.getValue());
            }
        }
        failed.add(version + ":" + nowMs);
        while (failed.size() > MAX_FAILED_VERSIONS) {
            failed.remove(0);
        }
        this.store.putString(PREF_FAILED_VERSIONS, String.join(",", failed));
    }

    /** A clock moved backwards counts as expired so a version is never blocked for longer than intended. */
    private static boolean isFailedEntryExpired(final long failedAtMs, final long nowMs) {
        return failedAtMs <= 0 || nowMs < failedAtMs || nowMs - failedAtMs >= FAILED_VERSION_TTL_MS;
    }

    /** Stored as "version:failedAtMs" entries; legacy entries without a timestamp count as expired. */
    private Map<String, Long> readFailedVersions() {
        final String raw = this.store.getString(PREF_FAILED_VERSIONS, "");
        final Map<String, Long> result = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return result;
        }
        for (String value : raw.split(",")) {
            if (value.isEmpty()) {
                continue;
            }
            final int colon = value.lastIndexOf(':');
            long failedAt = 0L;
            String version = value;
            if (colon > 0) {
                version = value.substring(0, colon);
                try {
                    failedAt = Long.parseLong(value.substring(colon + 1));
                } catch (NumberFormatException e) {
                    failedAt = 0L;
                }
            }
            result.remove(version);
            result.put(version, failedAt);
        }
        return result;
    }

    /**
     * keepUrlPathAfterReload default: a website is an SPA whose route must survive the reload that
     * applies an update (as in the website updater), so website mode keeps the path unless configured.
     */
    static boolean defaultKeepUrlPathAfterReload(final boolean websiteMode) {
        return websiteMode;
    }

    static boolean isWebsiteVersion(final String version) {
        return version != null && version.startsWith(VERSION_PREFIX);
    }

    // ---- Automatic notifyAppReady ----

    /**
     * Evaluated in the main frame after it finished loading. A website bundle is the customer's plain
     * website: it never imports the updater, so nothing calls notifyAppReady(). This script calls it
     * through the native plugin proxy (so the readiness generation guard still applies) once the
     * document is complete and shows content. A blank page never calls it, so the rollback still runs.
     */
    static final String AUTO_READY_SCRIPT =
        "(function(){" +
        "if(window.__capgoWebsiteAutoReady){return;}" +
        "window.__capgoWebsiteAutoReady=true;" +
        "var tries=0;" +
        // Media and form elements only count when rendered: in the DOM but hidden (zero size, visibility
        // hidden/collapse on the element, display:none or opacity 0 on it or any ancestor) is still a blank page.
        "function vis(e){var s=window.getComputedStyle(e);if(s.visibility==='hidden'||s.visibility==='collapse'){return false;}" +
        "for(var n=e;n&&n.nodeType===1;n=n.parentElement){var c=window.getComputedStyle(n);" +
        "if(c.display==='none'||parseFloat(c.opacity)===0){return false;}if(n===document.documentElement){break;}}" +
        "return true;}" +
        // A box only counts when it is non-empty and intersects the viewport: content rendered offscreen (an
        // error message pushed out of view, a hidden-by-position shell) is still a blank screen for the user.
        "function sized(r){var d=document.documentElement,w=window.innerWidth||d.clientWidth,h=window.innerHeight||d.clientHeight;" +
        "return r.width>0&&r.height>0&&r.right>0&&r.bottom>0&&r.left<w&&r.top<h;}" +
        "function shown(e){return sized(e.getBoundingClientRect())&&vis(e);}" +
        // Text counts when its own rendered box is non-empty (measured with a Range: a display:contents parent has
        // no box of its own) and its parent chain is visible: innerText would include text under an ancestor at
        // opacity 0 (an app shell that never faded in because its JS failed).
        "function hasContent(){var b=document.body;if(!b){return false;}" +
        "var w=document.createTreeWalker(b,NodeFilter.SHOW_TEXT,null,false),t;" +
        "while((t=w.nextNode())){var p=t.parentElement||t.parentNode;" +
        "if(p&&p.nodeType===1&&!/^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE)$/i.test(p.nodeName)&&" +
        "String(t.nodeValue||'').trim().length>0){var g=document.createRange();g.selectNodeContents(t);" +
        "if(sized(g.getBoundingClientRect())&&vis(p)){return true;}}}" +
        "var els=b.querySelectorAll('img,svg,canvas,video,picture,iframe,input,button,textarea,select');" +
        "for(var i=0;i<els.length;i++){if(shown(els[i])){return true;}}return false;}" +
        "function tick(){try{var cap=window.Capacitor;var p=cap&&cap.Plugins&&cap.Plugins.CapacitorUpdater;" +
        "var call=p&&typeof p.notifyAppReady==='function'?function(){return p.notifyAppReady();}:" +
        "(cap&&typeof cap.nativePromise==='function'?function(){return cap.nativePromise('CapacitorUpdater','notifyAppReady',{});}:null);" +
        "if(document.readyState==='complete'&&hasContent()&&call){" +
        "var r=call();if(r&&typeof r.catch==='function'){r.catch(function(){});}return;}}catch(_){}" +
        "if(tries++<60){setTimeout(tick,500);}}" +
        "if(document.readyState==='complete'){tick();}else{window.addEventListener('load',tick);}" +
        "})();";

    /**
     * True when a finished main-frame load should auto-mark the current website bundle as ready:
     * website mode with auto notify enabled, a web-* bundle, and a page served from the app origin
     * that is not the Capacitor error page.
     */
    static boolean shouldAutoNotifyReady(
        final boolean websiteMode,
        final boolean autoNotifyReady,
        final String currentVersion,
        final String pageUrl,
        final String appUrl,
        final String errorUrl
    ) {
        if (!websiteMode || !autoNotifyReady || !isWebsiteVersion(currentVersion)) {
            return false;
        }
        if (pageUrl == null || pageUrl.isEmpty() || appUrl == null || appUrl.isEmpty()) {
            return false;
        }
        if (errorUrl != null && !errorUrl.isEmpty() && stripQueryAndFragment(pageUrl).equals(stripQueryAndFragment(errorUrl))) {
            return false;
        }
        final String pageOrigin = originOf(pageUrl);
        return pageOrigin != null && pageOrigin.equals(originOf(appUrl));
    }

    private static String stripQueryAndFragment(final String url) {
        int end = url.length();
        final int query = url.indexOf('?');
        final int fragment = url.indexOf('#');
        if (query >= 0) {
            end = Math.min(end, query);
        }
        if (fragment >= 0) {
            end = Math.min(end, fragment);
        }
        return url.substring(0, end);
    }

    private static String originOf(final String url) {
        try {
            final URI uri = new URI(url);
            final String scheme = uri.getScheme();
            final String host = uri.getHost();
            if (scheme == null || host == null) {
                return null;
            }
            final String normalizedScheme = scheme.toLowerCase(Locale.ROOT);
            final int port = uri.getPort() != -1 ? uri.getPort() : "http".equals(normalizedScheme) ? 80 : 443;
            return normalizedScheme + "://" + host.toLowerCase(Locale.ROOT) + ":" + port;
        } catch (final Exception e) {
            return null;
        }
    }

    // ---- Website download ----

    /** Result of crawling a website into a bundle directory. */
    static final class WebsiteDownloadResult {

        final int fileCount;
        /**
         * One record per written file (including {@code index.html} and every written path case variant):
         * {@link #fileRecord(String, String) relative path + NUL + SHA-256 hex} of the installed bytes (after the
         * URL rewrite pass), sorted by UTF-8 bytes.
         */
        final List<String> fileDigests;

        WebsiteDownloadResult(final int fileCount, final List<String> fileDigests) {
            this.fileCount = fileCount;
            this.fileDigests = fileDigests;
        }
    }

    /** Version hash record of one written file: relative bundle path, NUL (never part of a path), SHA-256 hex. */
    static String fileRecord(final String relativePath, final String sha256) {
        return relativePath + "\u0000" + sha256;
    }

    /** Orders records by their UTF-8 bytes (unsigned), the same order on iOS and Android. */
    private static int compareUtf8(final String a, final String b) {
        final byte[] x = a.getBytes(StandardCharsets.UTF_8);
        final byte[] y = b.getBytes(StandardCharsets.UTF_8);
        final int length = Math.min(x.length, y.length);
        for (int i = 0; i < length; i++) {
            final int diff = (x[i] & 0xff) - (y[i] & 0xff);
            if (diff != 0) {
                return diff;
            }
        }
        return x.length - y.length;
    }

    /**
     * Deterministic bundle version: {@code web-}&lt;first 12 hex of sha256(normalized URL + "\n" + entry HTML +
     * for each file record sorted by UTF-8 bytes: "\n" + relative path + NUL + sha256 hex of the installed bytes)&gt;.
     * The entry HTML is the fetched entry; installed bytes are those written after the URL rewrite pass.
     * Records cover every written file (index.html included), so renaming or moving a file changes the version
     * and the crawl order does not. The URL is part of the hash so moving the app to another domain also
     * produces a new version.
     */
    static String versionForWebsite(final URL websiteUrl, final byte[] html, final List<String> fileDigests) {
        final List<String> sorted = new ArrayList<>(fileDigests == null ? Collections.emptyList() : fileDigests);
        sorted.sort(WebsiteModeUpdater::compareUtf8);
        final byte[] prefix = (normalizedWebsiteUrl(websiteUrl) + "\n").getBytes(StandardCharsets.UTF_8);
        int extra = 0;
        for (String digest : sorted) {
            extra += 1 + digest.getBytes(StandardCharsets.UTF_8).length;
        }
        final byte[] input = new byte[prefix.length + html.length + extra];
        System.arraycopy(prefix, 0, input, 0, prefix.length);
        System.arraycopy(html, 0, input, prefix.length, html.length);
        int offset = prefix.length + html.length;
        for (String digest : sorted) {
            input[offset++] = '\n';
            final byte[] bytes = digest.getBytes(StandardCharsets.UTF_8);
            System.arraycopy(bytes, 0, input, offset, bytes.length);
            offset += bytes.length;
        }
        return VERSION_PREFIX + sha256Hex(input).substring(0, 12);
    }

    /** URL and entry HTML only (no crawled assets). Used to assert URL normalization in unit tests. */
    static String versionForWebsite(final URL websiteUrl, final byte[] html) {
        return versionForWebsite(websiteUrl, html, Collections.emptyList());
    }

    /** Lowercase scheme and host, default port dropped, empty path as "/", query kept, fragment dropped. */
    static String normalizedWebsiteUrl(final URL url) {
        final String scheme = url.getProtocol().toLowerCase(Locale.ROOT);
        final String host = url.getHost().toLowerCase(Locale.ROOT);
        final int port = url.getPort();
        final String portPart = port == -1 || port == url.getDefaultPort() ? "" : ":" + port;
        final String path = url.getPath() == null || url.getPath().isEmpty() ? "/" : url.getPath();
        final String query = url.getQuery() == null ? "" : "?" + url.getQuery();
        return scheme + "://" + host + portPart + path + query;
    }

    byte[] fetchEntryHtml(final URL websiteUrl, final URL downloadBase) throws IOException {
        return fetchEntryHtml(websiteUrl, downloadBase, null);
    }

    /**
     * Same as {@link #fetchEntryHtml(URL, URL)}; throws {@link CancelledException} when {@code isCancelled} returns true first.
     * The entry is installed as the bundle's root {@code index.html} and its relative refs are resolved against the
     * website URL, so a redirect that moves it to another directory ({@code /} to {@code /release/index.html}, where
     * {@code ./main.js} means {@code /release/main.js}) is rejected. A redirect within the same directory
     * ({@code /} to {@code /index.html}) is accepted.
     */
    byte[] fetchEntryHtml(final URL websiteUrl, final URL downloadBase, final BooleanSupplier isCancelled) throws IOException {
        throwIfCancelled(isCancelled);
        final URL transportUrl = rebase(websiteUrl, downloadBase);
        final FetchResponse response = this.fetcher.fetch(transportUrl, true, this.maxAssetBytes);
        if (!response.isSuccess()) {
            throw new IOException("HTTP " + response.statusCode + " while fetching website entry");
        }
        if (!isSameDirectory(transportUrl, response.finalUrl)) {
            throw new IOException(
                "Website entry redirected to another directory (" +
                    response.finalUrl.getPath() +
                    "): set website_url to the final entry URL"
            );
        }
        if (response.data.length == 0) {
            throw new IOException("Website entry is empty");
        }
        if (response.data.length > this.maxAssetBytes) {
            throw new IOException("Asset too large");
        }
        return response.data;
    }

    /**
     * True when {@code finalUrl} (null when not redirected) is on the origin of {@code url} and in the same directory
     * (path up to its last {@code /}), so relative refs resolve the same against both. Query and file name may differ.
     */
    static boolean isSameDirectory(final URL url, final URL finalUrl) {
        if (finalUrl == null) {
            return true;
        }
        return isSameOrigin(url, finalUrl) && directoryOf(url).equals(directoryOf(finalUrl));
    }

    private static String directoryOf(final URL url) {
        final String path = url.getPath() == null || url.getPath().isEmpty() ? "/" : url.getPath();
        return path.substring(0, path.lastIndexOf('/') + 1);
    }

    /** One file saved by the crawl. */
    private static final class SavedFile {

        final String path;
        final URL url;
        final String sha256;

        SavedFile(final String path, final URL url, final String sha256) {
            this.path = path;
            this.url = url;
            this.sha256 = sha256;
        }
    }

    /** A saved HTML, CSS or JS file whose same-origin absolute asset URLs are rewritten once the crawl is done. */
    private static final class TextFile {

        final String path;
        final URL baseUrl;
        final boolean javaScript;
        /**
         * The file was served from another path (same-origin redirect) than the one it is saved under: its relative
         * refs resolved against {@link #baseUrl} on the website, so saved ones become root-relative to keep working.
         */
        final boolean relocated;
        /** An HTML document: its attribute values hold character references ({@code &amp;}). */
        final boolean html;

        TextFile(final String path, final URL baseUrl, final boolean javaScript, final boolean relocated, final boolean html) {
            this.path = path;
            this.baseUrl = baseUrl;
            this.javaScript = javaScript;
            this.relocated = relocated;
            this.html = html;
        }
    }

    /**
     * Crawls same-origin assets referenced by the entry HTML, CSS and JS into {@code targetDir}.
     * Paths stay identical to the website so the bundle behaves like the webDir build.
     * Required assets (scripts and stylesheets of the entry HTML, JS code chunks) fail the update when
     * missing; every other asset is skipped on any failure.
     *
     * @return crawl result (file count and sorted per-file path + digest records)
     */
    WebsiteDownloadResult downloadWebsite(final byte[] entryHtml, final URL websiteUrl, final URL downloadBase, final File targetDir)
        throws IOException {
        return downloadWebsite(entryHtml, websiteUrl, downloadBase, targetDir, null);
    }

    /** Crawl progress, 5..95 and never decreasing (the queue grows while files are parsed). */
    interface ProgressListener {
        void onProgress(int percent);
    }

    static int crawlPercent(final int processed, final int remaining) {
        return Math.min(95, 5 + (int) ((processed / (double) Math.max(processed + remaining, 1)) * 90));
    }

    WebsiteDownloadResult downloadWebsite(
        final byte[] entryHtml,
        final URL websiteUrl,
        final URL downloadBase,
        final File targetDir,
        final ProgressListener progress
    ) throws IOException {
        return downloadWebsite(entryHtml, websiteUrl, downloadBase, targetDir, progress, null);
    }

    /**
     * Same as {@link #downloadWebsite(byte[], URL, URL, File, ProgressListener)} with an attempt-scoped cancellation
     * check: {@code isCancelled} (may be null) is called before every fetch; once it returns true the crawl stops
     * with a {@link CancelledException} and reports no further progress.
     */
    WebsiteDownloadResult downloadWebsite(
        final byte[] entryHtml,
        final URL websiteUrl,
        final URL downloadBase,
        final File targetDir,
        final ProgressListener progress,
        final BooleanSupplier isCancelled
    ) throws IOException {
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw new IOException("Unable to create website download directory");
        }
        final String entryText = new String(entryHtml, StandardCharsets.UTF_8);
        save(entryHtml, new File(targetDir, "index.html"), targetDir);
        // Keyed by lowercased path to detect case collisions (case-insensitive file systems).
        final Map<String, SavedFile> saved = new HashMap<>();
        // Exact written path (case kept) to the SHA-256 of its bytes (fetched, then installed once rewritten).
        final Map<String, String> writtenPaths = new LinkedHashMap<>();
        // Exact written path to the website URL its bytes were served from (after same-origin redirects).
        final Map<String, URL> sources = new HashMap<>();
        final List<TextFile> textFiles = new ArrayList<>();
        saved.put("index.html", new SavedFile("index.html", websiteUrl, sha256Hex(entryHtml)));
        writtenPaths.put("index.html", sha256Hex(entryHtml));
        // Relative refs of an HTML document resolve against its same-origin <base href>, if any.
        final URL entryBase = effectiveBaseUrl(entryText, websiteUrl, websiteUrl);
        // A cross-origin <base href> is ignored by the crawler but not by the browser: the installed HTML is left
        // as served (rewritten root-relative refs would resolve against that base too).
        final boolean entryForeignBase = hasForeignBase(entryText, websiteUrl, websiteUrl);
        if (!entryForeignBase) {
            textFiles.add(new TextFile("index.html", entryBase, false, false, true));
        }
        long totalBytes = entryHtml.length;

        final ArrayDeque<Asset> queue = new ArrayDeque<>();
        final Set<String> queued = new HashSet<>();
        final Map<String, List<URL>> requiredReferences = new LinkedHashMap<>();
        final AssetSink enqueueAsset = (asset) -> enqueue(asset, queue, queued);
        discoverMarkupAssets(stripHtmlComments(entryText), entryBase, websiteUrl, true, entryForeignBase, true, enqueueAsset);

        int processed = 0;
        int lastPercent = 0;
        while (!queue.isEmpty()) {
            throwIfCancelled(isCancelled);
            final Asset asset = queue.poll();
            if (++processed > MAX_ASSET_COUNT) {
                throw new IOException("Website references more than " + MAX_ASSET_COUNT + " assets");
            }
            final int percent = crawlPercent(processed, queue.size());
            if (progress != null && percent > lastPercent) {
                lastPercent = percent;
                progress.onProgress(percent);
            }
            final String relativePath;
            try {
                relativePath = localPath(asset.url);
            } catch (IOException e) {
                if (asset.required) {
                    throw e;
                }
                this.log.info("Skipping website asset " + asset.url.getPath() + ": " + e.getMessage());
                continue;
            }
            final String key = relativePath.toLowerCase(Locale.ROOT);
            if ("index.html".equals(key)) {
                continue;
            }
            FetchResponse response = null;
            String failure;
            final URL transportUrl = rebase(asset.url, downloadBase);
            // A body is never buffered past the remaining crawl budget nor the per-file limit.
            final long remainingBudget = Math.max(0L, this.maxTotalBytes - totalBytes);
            final long limit = Math.min(this.maxAssetBytes, remainingBudget);
            throwIfCancelled(isCancelled);
            try {
                response = this.fetcher.fetch(transportUrl, true, limit);
                failure = null;
            } catch (TransferException e) {
                // Bytes received before the transfer failed still count, even when the asset is skipped.
                failure = e.getMessage();
                totalBytes = chargeBudget(totalBytes, e.receivedBytes);
                if (e.tooLarge && remainingBudget <= this.maxAssetBytes) {
                    // Larger than what the budget has left: the website is over budget, as if it had been read.
                    throw budgetExceeded();
                }
            } catch (IOException e) {
                failure = e.getMessage();
            }
            if (response != null) {
                if (response.data.length > this.maxAssetBytes) {
                    throw new IOException("Asset too large");
                }
                totalBytes = chargeBudget(totalBytes, response.data.length);
                if (!response.isSuccess()) {
                    failure = "HTTP " + response.statusCode;
                } else if (isHtmlFallback(asset.url, response)) {
                    failure = "HTML fallback page served instead of the file";
                } else if (isPage(asset.url) && Arrays.equals(response.data, entryHtml)) {
                    failure = "entry HTML served instead of the page";
                }
            }
            if (failure != null) {
                if (asset.required) {
                    throw new IOException("Failed to download " + asset.url.getPath() + ": " + failure);
                }
                this.log.info("Skipping website asset " + asset.url.getPath() + ": " + failure);
                continue;
            }

            final String hash = sha256Hex(response.data);
            // A same-origin redirect (/style.css -> /theme/main.css) moves the base of the file's relative refs.
            final URL contentUrl = siteUrlForResponse(asset.url, transportUrl, response.finalUrl, downloadBase);
            final boolean parsed =
                isCss(asset.url, response.contentType) || isJavaScript(asset.url, response.contentType) || isPage(asset.url);
            final SavedFile existing = saved.get(key);
            if (existing != null) {
                if (!existing.sha256.equals(hash)) {
                    throw new IOException(
                        "Path collision: " +
                            existing.url.getPath() +
                            " and " +
                            asset.url.getPath() +
                            " map to the same bundle file " +
                            relativePath +
                            " with different content"
                    );
                }
                // Same bytes: nothing new for the exact path. A path differing only by case is still written
                // because Android file systems are case-sensitive (iOS skips it: there it is the same file).
                if (writtenPaths.containsKey(relativePath)) {
                    final URL source = sources.get(relativePath);
                    // One installed file has one location: the relative refs of a CSS, JS or HTML file (resolved and
                    // rewritten for the URL that served it first) would be wrong for bytes served from another
                    // directory (style.css?v=1 redirected to /a/style.css, ?v=2 to /b/style.css) when they resolve to
                    // other files there. Bytes whose references resolve the same in both directories are reused.
                    if (
                        parsed &&
                        source != null &&
                        !directoryOf(source).equals(directoryOf(contentUrl)) &&
                        !dependencies(asset.url, response, source, websiteUrl).equals(
                            dependencies(asset.url, response, contentUrl, websiteUrl)
                        )
                    ) {
                        throw new IOException(
                            "Redirect conflict: " +
                                asset.url.getPath() +
                                " is installed as " +
                                relativePath +
                                " but was served from " +
                                directoryOf(source) +
                                " and " +
                                directoryOf(contentUrl) +
                                ": its relative references cannot resolve against both"
                        );
                    }
                    continue;
                }
            }
            try {
                save(response.data, new File(targetDir, relativePath), targetDir);
            } catch (IOException e) {
                // e.g. "/images" saved as a file and "/images/logo.png" needing it as a directory.
                if (asset.required) {
                    throw e;
                }
                this.log.info("Skipping website asset " + asset.url.getPath() + ": " + e.getMessage());
                continue;
            }
            if (existing == null) {
                saved.put(key, new SavedFile(relativePath, asset.url, hash));
            }
            writtenPaths.put(relativePath, hash);
            sources.put(relativePath, contentUrl);

            // References are queued as they are found, so the asset limit stops discovery early.
            final boolean relocated = !contentUrl.toString().equals(asset.url.toString());
            if (isCss(asset.url, response.contentType)) {
                textFiles.add(new TextFile(relativePath, contentUrl, false, relocated, false));
                final String text = new String(response.data, StandardCharsets.UTF_8);
                discoverMarkupAssets(text, contentUrl, websiteUrl, false, enqueueAsset);
            } else if (isJavaScript(asset.url, response.contentType)) {
                textFiles.add(new TextFile(relativePath, contentUrl, true, relocated, false));
                final String text = new String(response.data, StandardCharsets.UTF_8);
                discoverJavaScriptAssets(text, contentUrl, websiteUrl, (child) -> {
                    if (!child.requiredCandidates.isEmpty()) {
                        requiredReferences.put(candidatesKey(child.requiredCandidates), child.requiredCandidates);
                    }
                    enqueue(child, queue, queued);
                });
            } else if (isPage(asset.url)) {
                // Links point to the requested path, so a redirected page is saved there: its refs resolve against
                // the URL that served it and saved relative ones become root-relative (like a redirected stylesheet).
                final String text = new String(response.data, StandardCharsets.UTF_8);
                final URL pageBase = effectiveBaseUrl(text, contentUrl, websiteUrl);
                if (!hasForeignBase(text, contentUrl, websiteUrl)) {
                    textFiles.add(new TextFile(relativePath, pageBase, false, relocated, true));
                }
                discoverMarkupAssets(stripHtmlComments(text), pageBase, websiteUrl, false, false, true, enqueueAsset);
            }
        }

        // A code chunk referenced from JS must exist under at least one of its candidate paths,
        // otherwise the bundle would break when the chunk is lazily loaded (e.g. deploy race).
        // Exact (case-sensitive) match: a differently cased URL is only saved if that exact path was written.
        final Predicate<URL> isSaved = (url) -> {
            try {
                return writtenPaths.containsKey(localPath(url));
            } catch (IOException e) {
                return false;
            }
        };
        for (List<URL> candidates : requiredReferences.values()) {
            boolean found = false;
            for (URL candidate : candidates) {
                if (isSaved.test(candidate)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                throw new IOException("Missing code chunk referenced from JS: " + candidates.get(0).getPath());
            }
        }

        // Digests of the fetched bytes, to find the files the rewrite pass changes.
        final Map<String, String> fetchedDigests = new HashMap<>(writtenPaths);
        // Same-origin absolute URLs of saved files become root-relative so the app loads them from the bundle.
        for (TextFile textFile : textFiles) {
            final File file = new File(targetDir, textFile.path);
            // Only UTF-8 files are rewritten: decoding with replacement and re-encoding would change other bytes.
            final String text = decodeUtf8(readFile(file));
            if (text == null) {
                this.log.info("Not rewriting non UTF-8 file " + textFile.path);
                continue;
            }
            final String rewritten = textFile.javaScript
                ? rewriteJavaScriptAssetUrls(text, textFile.baseUrl, websiteUrl, isSaved, textFile.relocated)
                : rewriteAbsoluteAssetUrls(text, textFile.baseUrl, websiteUrl, isSaved, textFile.relocated, textFile.html);
            if (!rewritten.equals(text)) {
                save(rewritten.getBytes(StandardCharsets.UTF_8), file, targetDir);
            }
        }
        // Subresource Integrity: a script or stylesheet whose installed bytes differ from the fetched ones (rewritten
        // URLs) would be rejected by the WebView, so the integrity of each HTML reference to it is recomputed from the
        // installed bytes. Done once every file is rewritten, whatever the crawl order.
        // Only digests are cached (keyed by path and algorithm), never file bodies: files are hashed while streamed.
        final Map<String, Boolean> changedPaths = new HashMap<>();
        final Map<String, String> installedDigests = new HashMap<>();
        final InstalledIntegrity installedIntegrity = (url, algorithm) -> {
            final String path;
            try {
                path = localPath(url);
            } catch (IOException e) {
                return null;
            }
            final String fetched = fetchedDigests.get(path);
            if (fetched == null || !writtenPaths.containsKey(path)) {
                return null;
            }
            final File file = new File(targetDir, path);
            if (!changedPaths.containsKey(path)) {
                final byte[] sha256 = fileDigest(file, "sha256");
                installedDigests.put(path + "\u0000sha256", base64(sha256));
                changedPaths.put(path, !hex(sha256).equals(fetched));
            }
            if (!changedPaths.get(path)) {
                return null;
            }
            final String key = path + "\u0000" + algorithm;
            if (!installedDigests.containsKey(key)) {
                installedDigests.put(key, base64(fileDigest(file, algorithm)));
            }
            return algorithm + "-" + installedDigests.get(key);
        };
        for (TextFile textFile : textFiles) {
            if (!textFile.html) {
                continue;
            }
            final File file = new File(targetDir, textFile.path);
            final String text = decodeUtf8(readFile(file));
            if (text == null) {
                continue;
            }
            final String updated = updateSubresourceIntegrity(text, textFile.baseUrl, websiteUrl, installedIntegrity);
            if (!updated.equals(text)) {
                save(updated.getBytes(StandardCharsets.UTF_8), file, targetDir);
            }
        }
        // The version covers the installed bytes: a rewritten file is hashed as written, so a change in how files
        // are rewritten produces a new version while an identical crawl produces the same one.
        for (TextFile textFile : textFiles) {
            if (writtenPaths.containsKey(textFile.path)) {
                writtenPaths.put(textFile.path, sha256Hex(readFile(new File(targetDir, textFile.path))));
            }
        }
        final List<String> records = new ArrayList<>();
        for (Map.Entry<String, String> file : writtenPaths.entrySet()) {
            records.add(fileRecord(file.getKey(), file.getValue()));
        }
        records.sort(WebsiteModeUpdater::compareUtf8);
        return new WebsiteDownloadResult(writtenPaths.size(), records);
    }

    /**
     * Same-origin URLs a parsed file (CSS, JS or HTML page) references when served from {@code contentUrl}, discovered
     * the same way as during the crawl. Two directories serving the same bytes are equivalent when these are equal.
     */
    private static Set<String> dependencies(final URL assetUrl, final FetchResponse response, final URL contentUrl, final URL rootUrl)
        throws IOException {
        final Set<String> result = new HashSet<>();
        final AssetSink collect = (asset) -> result.add(asset.url.toString());
        final String text = new String(response.data, StandardCharsets.UTF_8);
        if (isCss(assetUrl, response.contentType)) {
            discoverMarkupAssets(text, contentUrl, rootUrl, false, collect);
        } else if (isJavaScript(assetUrl, response.contentType)) {
            discoverJavaScriptAssets(text, contentUrl, rootUrl, collect);
        } else {
            final URL pageBase = effectiveBaseUrl(text, contentUrl, rootUrl);
            result.add("base:" + pageBase);
            discoverMarkupAssets(stripHtmlComments(text), pageBase, rootUrl, false, false, true, collect);
        }
        return result;
    }

    /** Adds received bytes to the crawl total; fails once the crawl-wide budget is exceeded. */
    private long chargeBudget(final long totalBytes, final long receivedBytes) throws IOException {
        final long total = totalBytes + Math.max(0L, receivedBytes);
        if (total > this.maxTotalBytes) {
            throw budgetExceeded();
        }
        return total;
    }

    private IOException budgetExceeded() {
        return new IOException("Website is larger than the " + this.maxTotalBytes + " bytes download budget");
    }

    /**
     * Website URL whose content a fetch returned: {@code siteUrl} unless the transport followed a same-origin
     * redirect. With download_base_url the final transport URL is mapped back to the website path (the base path
     * removed, the base query dropped); a final URL outside the base keeps {@code siteUrl}.
     */
    static URL siteUrlForResponse(final URL siteUrl, final URL transportUrl, final URL finalUrl, final URL downloadBase) {
        if (finalUrl == null || finalUrl.toString().equals(transportUrl.toString())) {
            return siteUrl;
        }
        String candidate = finalUrl.toString();
        if (downloadBase != null) {
            if (!isSameOrigin(downloadBase, finalUrl)) {
                return siteUrl;
            }
            String basePath = downloadBase.getPath() == null ? "" : downloadBase.getPath();
            while (basePath.endsWith("/")) {
                basePath = basePath.substring(0, basePath.length() - 1);
            }
            final String finalPath = finalUrl.getPath() == null || finalUrl.getPath().isEmpty() ? "/" : finalUrl.getPath();
            if (!finalPath.startsWith(basePath + "/")) {
                return siteUrl;
            }
            final String baseQuery = downloadBase.getQuery() == null ? "" : downloadBase.getQuery();
            String query = finalUrl.getQuery() == null ? "" : finalUrl.getQuery();
            if (!baseQuery.isEmpty() && query.equals(baseQuery)) {
                query = "";
            } else if (!baseQuery.isEmpty() && query.startsWith(baseQuery + "&")) {
                query = query.substring(baseQuery.length() + 1);
            }
            final String port = siteUrl.getPort() == -1 ? "" : ":" + siteUrl.getPort();
            candidate =
                siteUrl.getProtocol() +
                "://" +
                siteUrl.getHost() +
                port +
                finalPath.substring(basePath.length()) +
                (query.isEmpty() ? "" : "?" + query);
        }
        final URL mapped = sameOriginUrl(candidate, siteUrl, siteUrl);
        return mapped != null ? mapped : siteUrl;
    }

    /**
     * True when the document's first {@code <base href>} points to another origin than the website (or downgrades
     * its scheme). The crawler ignores such a base, but the browser does not: relative and root-relative refs of
     * the installed page resolve against it.
     */
    static boolean hasForeignBase(final String html, final URL documentUrl, final URL rootUrl) {
        if (html == null) {
            return false;
        }
        final Matcher matcher = BASE_HREF_PATTERN.matcher(stripHtmlComments(html));
        if (!matcher.find()) {
            return false;
        }
        final String value = decodeHtmlAttribute(matcher.group(1)).trim();
        if (value.isEmpty()) {
            return false;
        }
        try {
            final URL base = new URL(documentUrl, value);
            final String protocol = base.getProtocol().toLowerCase(Locale.ROOT);
            return ("http".equals(protocol) || "https".equals(protocol)) && !isSameOrigin(base, rootUrl);
        } catch (MalformedURLException e) {
            // An unparsable base is ignored by the browser too; non-HTTP bases are not handled here.
            return false;
        }
    }

    /**
     * SPA hosts often answer unknown paths with index.html and HTTP 200. For a script or stylesheet
     * that HTML page means the file is missing.
     */
    static boolean isHtmlFallback(final URL url, final FetchResponse response) {
        if (!REQUIRED_EXTENSION.matcher(url.getPath()).find()) {
            return false;
        }
        if (response.contentType.contains("text/html")) {
            return true;
        }
        final int length = Math.min(response.data.length, 1024);
        String head = new String(response.data, 0, length, StandardCharsets.UTF_8);
        if (head.startsWith("﻿")) {
            head = head.substring(1);
        }
        head = head.trim().toLowerCase(Locale.ROOT);
        return head.startsWith("<!doctype html") || head.startsWith("<html");
    }

    private static String candidatesKey(final List<URL> candidates) {
        final StringBuilder key = new StringBuilder();
        for (URL candidate : candidates) {
            key.append(candidate.toString()).append('\n');
        }
        return key.toString();
    }

    static boolean isMedia(final URL url) {
        return MEDIA_EXTENSION.matcher(url.getPath()).find();
    }

    /**
     * HTML/CSS: discovered same-origin absolute asset URLs (https://app.example.com/assets/a.js) become
     * root-relative (/assets/a.js), matching where they are stored in the bundle, so the WebView loads them
     * from the bundle instead of the network. Values that are not discovered assets, and media, are left untouched.
     */
    static String rewriteAbsoluteAssetUrls(final String text, final URL baseUrl, final URL rootUrl) {
        return rewriteAbsoluteAssetUrls(text, baseUrl, rootUrl, (url) -> !isMedia(url));
    }

    /** Same as {@link #rewriteAbsoluteAssetUrls(String, URL, URL)}, only for URLs accepted by {@code accept}. */
    static String rewriteAbsoluteAssetUrls(final String text, final URL baseUrl, final URL rootUrl, final Predicate<URL> accept) {
        return rewriteAbsoluteAssetUrls(text, baseUrl, rootUrl, accept, false);
    }

    /**
     * Same as {@link #rewriteAbsoluteAssetUrls(String, URL, URL, Predicate)}; with {@code relocated} (a file saved under
     * another path than the one that served it) accepted relative refs also become root-relative paths.
     */
    static String rewriteAbsoluteAssetUrls(
        final String text,
        final URL baseUrl,
        final URL rootUrl,
        final Predicate<URL> accept,
        final boolean relocated
    ) {
        return rewriteAbsoluteAssetUrls(text, baseUrl, rootUrl, accept, relocated, false);
    }

    /**
     * Same as {@link #rewriteAbsoluteAssetUrls(String, URL, URL, Predicate, boolean)}; with {@code html} (an HTML
     * document) attribute values are read with their character references decoded ({@code ?a=1&amp;b=2} is
     * {@code ?a=1&b=2}, as the browser requests it) and a rewritten value is written back escaped
     * ({@link #escapeHtmlAttribute}). CSS {@code url()} and {@code @import} values are CSS, never decoded.
     */
    static String rewriteAbsoluteAssetUrls(
        final String text,
        final URL baseUrl,
        final URL rootUrl,
        final Predicate<URL> accept,
        final boolean relocated,
        final boolean html
    ) {
        if (text == null) {
            return null;
        }
        String result = text;
        for (Pattern pattern : COMPILED_MARKUP_PATTERNS) {
            final boolean srcset = isSrcsetPattern(pattern);
            final ValueRewriter rewriter = (value) -> {
                if (srcset) {
                    return rewriteSrcset(value, baseUrl, rootUrl, accept, relocated);
                }
                String rewritten = rewriteAbsoluteValue(value, baseUrl, rootUrl, accept);
                if (rewritten == null && relocated) {
                    rewritten = rewriteRelativeValue(value, baseUrl, rootUrl, accept);
                }
                return rewritten != null ? rewritten : absoluteMediaValue(value, baseUrl, rootUrl);
            };
            if (html && isCssPattern(pattern)) {
                result = rewriteHtmlCss(result, pattern, rewriter);
            } else {
                result = rewriteMatches(result, pattern, attributeRewriter(html, rewriter));
            }
        }
        // A same-origin absolute <base href> becomes root-relative so relative refs keep resolving into the bundle.
        result = rewriteMatches(
            result,
            BASE_HREF_PATTERN,
            attributeRewriter(html, (value) -> rewriteAbsoluteValue(value, baseUrl, rootUrl, (url) -> true))
        );
        // Links only point into the bundle for pages that were saved; other links stay as they are.
        result = rewriteMatches(
            result,
            PAGE_LINK_PATTERN,
            attributeRewriter(html, (value) -> rewriteAbsoluteValue(value, baseUrl, rootUrl, (url) -> isPage(url) && accept.test(url)))
        );
        return result;
    }

    /**
     * CSS {@code url()} / {@code @import} of an HTML document: outside start tags ({@code <style>} bodies) the CSS is
     * literal; in a {@code style} attribute it is an attribute value, so it is rewritten decoded and escaped back.
     */
    private static String rewriteHtmlCss(final String html, final Pattern pattern, final ValueRewriter rewriter) {
        final String literal = rewriteMatches(html, pattern, rewriter, htmlStartTagRanges(html));
        final List<int[]> styles = styleAttributeRanges(literal);
        final StringBuilder out = new StringBuilder();
        int last = 0;
        for (int[] style : styles) {
            final String decoded = decodeHtmlAttribute(literal.substring(style[0], style[1]));
            final String rewritten = rewriteMatches(decoded, pattern, rewriter);
            if (!rewritten.equals(decoded)) {
                // An unquoted value ends at whitespace: keep its quoting and escape what would end or break it.
                final char before = style[0] > 0 ? literal.charAt(style[0] - 1) : 0;
                final boolean unquoted = before != '"' && before != '\'';
                out.append(literal, last, style[0]).append(escapeHtmlAttribute(rewritten, unquoted));
                last = style[1];
            }
        }
        if (last == 0) {
            return literal;
        }
        out.append(literal, last, literal.length());
        return out.toString();
    }

    /** Value ranges of the {@code style} attribute of each real start tag, in document order. */
    private static List<int[]> styleAttributeRanges(final String html) {
        final List<int[]> result = new ArrayList<>();
        if (html.toLowerCase(Locale.ROOT).indexOf("style") < 0) {
            return result;
        }
        for (int[] tag : htmlStartTagRanges(html)) {
            final int[] style = attributeValueRanges(html, tag[0], tag[1]).get("style");
            if (style != null) {
                result.add(style);
            }
        }
        return result;
    }

    /** True when {@code position} is inside one of the sorted, disjoint {@code ranges} ({start, end}). */
    private static boolean isInside(final List<int[]> ranges, final int position) {
        int low = 0;
        int high = ranges.size() - 1;
        while (low <= high) {
            final int mid = (low + high) >>> 1;
            final int[] range = ranges.get(mid);
            if (position < range[0]) {
                high = mid - 1;
            } else if (position >= range[1]) {
                low = mid + 1;
            } else {
                return true;
            }
        }
        return false;
    }

    /** For an HTML attribute: {@code rewriter} sees the decoded value and its result is escaped back. */
    private static ValueRewriter attributeRewriter(final boolean attribute, final ValueRewriter rewriter) {
        if (!attribute) {
            return rewriter;
        }
        return (value) -> {
            final String rewritten = rewriter.rewrite(decodeHtmlAttribute(value));
            return rewritten == null ? null : escapeHtmlAttribute(rewritten);
        };
    }

    /**
     * Decodes the character references of an HTML attribute value, as the browser does before using it as a URL:
     * {@code &amp; &lt; &gt; &quot; &apos;} (named, only with their {@code ;}; also {@code &AMP; &LT; &GT; &QUOT;}) and
     * numeric {@code &#NN;} / {@code &#xHH;} ({@code ;} optional). A numeric reference to NUL, a surrogate or past
     * U+10FFFF decodes to U+FFFD. Anything else, including other named references, is kept as written.
     */
    static String decodeHtmlAttribute(final String value) {
        if (value == null || value.indexOf('&') < 0) {
            return value;
        }
        final int n = value.length();
        final StringBuilder out = new StringBuilder(n);
        int i = 0;
        while (i < n) {
            final char c = value.charAt(i);
            if (c != '&') {
                out.append(c);
                i++;
                continue;
            }
            if (i + 1 < n && value.charAt(i + 1) == '#') {
                int j = i + 2;
                final boolean hex = j < n && (value.charAt(j) == 'x' || value.charAt(j) == 'X');
                if (hex) {
                    j++;
                }
                final int digitsStart = j;
                long codePoint = 0;
                while (j < n && Character.digit(value.charAt(j), hex ? 16 : 10) >= 0 && value.charAt(j) < 128) {
                    codePoint = Math.min(codePoint * (hex ? 16 : 10) + Character.digit(value.charAt(j), hex ? 16 : 10), 0x110000L);
                    j++;
                }
                if (j == digitsStart) {
                    out.append(c);
                    i++;
                    continue;
                }
                if (j < n && value.charAt(j) == ';') {
                    j++;
                }
                final boolean invalid = codePoint == 0 || codePoint > 0x10FFFF || (codePoint >= 0xD800 && codePoint <= 0xDFFF);
                out.appendCodePoint(invalid ? 0xFFFD : (int) codePoint);
                i = j;
                continue;
            }
            boolean matched = false;
            for (String[] entity : HTML_NAMED_REFERENCES) {
                if (value.startsWith(entity[0], i)) {
                    out.append(entity[1]);
                    i += entity[0].length();
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static final String[][] HTML_NAMED_REFERENCES = new String[][] {
        { "&amp;", "&" },
        { "&lt;", "<" },
        { "&gt;", ">" },
        { "&quot;", "\"" },
        { "&apos;", "'" },
        { "&AMP;", "&" },
        { "&LT;", "<" },
        { "&GT;", ">" },
        { "&QUOT;", "\"" }
    };

    /**
     * Same as {@link #escapeHtmlAttribute(String)}; for an unquoted value also escapes what would end or break it (HTML
     * whitespace, {@code =} and backtick), so {@code background:&#32;url(/a.png)} keeps its declaration once decoded
     * and rewritten.
     */
    static String escapeHtmlAttribute(final String value, final boolean unquoted) {
        final String escaped = escapeHtmlAttribute(value);
        if (!unquoted) {
            return escaped;
        }
        final StringBuilder out = new StringBuilder(escaped.length());
        for (int i = 0; i < escaped.length(); i++) {
            final char c = escaped.charAt(i);
            switch (c) {
                case ' ':
                    out.append("&#32;");
                    break;
                case '\t':
                    out.append("&#9;");
                    break;
                case '\n':
                    out.append("&#10;");
                    break;
                case '\f':
                    out.append("&#12;");
                    break;
                case '\r':
                    out.append("&#13;");
                    break;
                case '=':
                    out.append("&#61;");
                    break;
                case '`':
                    out.append("&#96;");
                    break;
                default:
                    out.append(c);
            }
        }
        return out.toString();
    }

    /** Escapes a value written into an HTML attribute (quoted with either quote, or unquoted): {@code & " ' < >}. */
    static String escapeHtmlAttribute(final String value) {
        final StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            final char c = value.charAt(i);
            switch (c) {
                case '&':
                    out.append("&amp;");
                    break;
                case '"':
                    out.append("&quot;");
                    break;
                case '\'':
                    out.append("&#39;");
                    break;
                case '<':
                    out.append("&lt;");
                    break;
                case '>':
                    out.append("&gt;");
                    break;
                default:
                    out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * {@code <alg>-<base64 digest>} of the installed bytes of the saved file {@code url} maps to, with {@code algorithm}
     * (sha256, sha384 or sha512), when they differ from the fetched ones; otherwise null.
     */
    interface InstalledIntegrity {
        String get(URL url, String algorithm) throws IOException;
    }

    /** One attribute of a start tag: name (1) and value, double quoted (2), single quoted (3) or unquoted (4). */
    private static final Pattern TAG_ATTRIBUTE_PATTERN = Pattern.compile(
        "\\s+([\\w:.@-]+)(?:\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|(" + UNQUOTED_VALUE_TEXT + ")))?"
    );
    /** Hash algorithms of integrity metadata, weakest first (the browser only checks the strongest one present). */
    private static final String[] SRI_ALGORITHMS = new String[] { "sha256", "sha384", "sha512" };

    /**
     * Subresource Integrity of an HTML document: the {@code integrity} of each {@code <script src>} / {@code <link href>}
     * whose installed file differs from the fetched one ({@code installedIntegrity} non-null, e.g. URLs rewritten inside
     * it) is replaced by a digest of the installed bytes, with the strongest algorithm of the original metadata.
     * Integrity of unchanged files, and metadata without a supported algorithm (which the browser does not check), is
     * kept. Only real start tags are read ({@link #htmlStartTagRanges}): tag-like text in comments or raw text
     * ({@code <textarea>}, {@code <script>} code) is left untouched.
     */
    static String updateSubresourceIntegrity(
        final String html,
        final URL baseUrl,
        final URL rootUrl,
        final InstalledIntegrity installedIntegrity
    ) throws IOException {
        if (html == null || html.toLowerCase(Locale.ROOT).indexOf("integrity") < 0) {
            return html;
        }
        final StringBuilder out = new StringBuilder();
        int last = 0;
        for (int[] tag : htmlStartTagRanges(html)) {
            final String name = tagName(html, tag[0]);
            if (!"script".equals(name) && !"link".equals(name)) {
                continue;
            }
            final Map<String, int[]> attributes = attributeValueRanges(html, tag[0], tag[1]);
            final int[] url = attributes.get("script".equals(name) ? "src" : "href");
            final int[] integrity = attributes.get("integrity");
            if (url == null || integrity == null) {
                continue;
            }
            final String algorithm = strongestIntegrityAlgorithm(html.substring(integrity[0], integrity[1]));
            final URL resolved = sameOriginUrl(decodeHtmlAttribute(html.substring(url[0], url[1])), baseUrl, rootUrl);
            final String updated = algorithm == null || resolved == null ? null : installedIntegrity.get(resolved, algorithm);
            if (updated != null) {
                out.append(html, last, integrity[0]).append(updated);
                last = integrity[1];
            }
        }
        if (last == 0) {
            return html;
        }
        out.append(html, last, html.length());
        return out.toString();
    }

    /** Lowercased name of the start tag at {@code tagStart} (up to whitespace, {@code /} or {@code >}). */
    private static String tagName(final String html, final int tagStart) {
        int end = tagStart + 1;
        while (end < html.length() && !isHtmlWhitespace(html.charAt(end)) && html.charAt(end) != '/' && html.charAt(end) != '>') {
            end++;
        }
        return html.substring(tagStart + 1, end).toLowerCase(Locale.ROOT);
    }

    /**
     * Value ranges ({start, end}) of the attributes of the start tag {@code [tagStart, tagEnd)}, by lowercased name.
     * Like the HTML parser, only the first of duplicated attributes counts; attributes without a value are left out.
     */
    private static Map<String, int[]> attributeValueRanges(final String html, final int tagStart, final int tagEnd) {
        final Map<String, int[]> result = new HashMap<>();
        final Set<String> seen = new HashSet<>();
        final Matcher attribute = TAG_ATTRIBUTE_PATTERN.matcher(html);
        attribute.region(tagStart + 1, tagEnd);
        while (attribute.find()) {
            final String name = attribute.group(1).toLowerCase(Locale.ROOT);
            if (!seen.add(name)) {
                continue;
            }
            for (int g = 2; g <= 4; g++) {
                if (attribute.group(g) != null) {
                    result.put(name, new int[] { attribute.start(g), attribute.end(g) });
                    break;
                }
            }
        }
        return result;
    }

    /** Strongest supported algorithm (sha256, sha384, sha512) of integrity {@code metadata}, or null. */
    static String strongestIntegrityAlgorithm(final String metadata) {
        int strongest = -1;
        for (String token : decodeHtmlAttribute(metadata).trim().split("\\s+")) {
            final int dash = token.indexOf('-');
            if (dash <= 0) {
                continue;
            }
            final String algorithm = token.substring(0, dash).toLowerCase(Locale.ROOT);
            for (int i = 0; i < SRI_ALGORITHMS.length; i++) {
                if (SRI_ALGORITHMS[i].equals(algorithm)) {
                    strongest = Math.max(strongest, i);
                }
            }
        }
        return strongest < 0 ? null : SRI_ALGORITHMS[strongest];
    }

    /** Digest of a file with {@code algorithm} (sha256, sha384, sha512), hashed while streamed (the body is not kept). */
    static byte[] fileDigest(final File file, final String algorithm) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-" + algorithm.substring(3));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algorithm + " unavailable", e);
        }
        try (FileInputStream input = new FileInputStream(file)) {
            final byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return digest.digest();
    }

    private static String hex(final byte[] bytes) {
        final StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            builder.append(String.format(Locale.ROOT, "%02x", b));
        }
        return builder.toString();
    }

    private static final char[] BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    /** Standard Base64 with padding (java.util.Base64 needs API 26). */
    static String base64(final byte[] data) {
        final StringBuilder out = new StringBuilder(((data.length + 2) / 3) * 4);
        for (int i = 0; i < data.length; i += 3) {
            final int b0 = data[i] & 0xff;
            final int b1 = i + 1 < data.length ? data[i + 1] & 0xff : 0;
            final int b2 = i + 2 < data.length ? data[i + 2] & 0xff : 0;
            out.append(BASE64_ALPHABET[b0 >> 2]);
            out.append(BASE64_ALPHABET[((b0 & 0x3) << 4) | (b1 >> 4)]);
            out.append(i + 1 < data.length ? BASE64_ALPHABET[((b1 & 0xf) << 2) | (b2 >> 6)] : '=');
            out.append(i + 2 < data.length ? BASE64_ALPHABET[b2 & 0x3f] : '=');
        }
        return out.toString();
    }

    /**
     * JS: only exact string literals that are same-origin absolute URLs of files saved into the bundle become
     * root-relative. Other URLs (API endpoints, data files, anything not saved) are left untouched.
     */
    static String rewriteJavaScriptAssetUrls(final String text, final URL baseUrl, final URL rootUrl, final Predicate<URL> isSaved) {
        return rewriteJavaScriptAssetUrls(text, baseUrl, rootUrl, isSaved, false);
    }

    /**
     * Same as {@link #rewriteJavaScriptAssetUrls(String, URL, URL, Predicate)}; with {@code relocated} (a script saved
     * under another path than the one that served it) module-relative literals ("./x.js", "../x.js") of saved files
     * also become root-relative paths. Bare names are left alone: they may be resolved against the document.
     */
    static String rewriteJavaScriptAssetUrls(
        final String text,
        final URL baseUrl,
        final URL rootUrl,
        final Predicate<URL> isSaved,
        final boolean relocated
    ) {
        if (text == null) {
            return null;
        }
        final Predicate<URL> accept = (url) -> !DATA_EXTENSION.matcher(url.getPath()).find() && isSaved.test(url);
        return rewriteMatches(text, JS_ASSET_PATTERN, (value) -> {
            final String rewritten = rewriteAbsoluteValue(value, baseUrl, rootUrl, accept);
            if (rewritten != null || !relocated || !(value.startsWith("./") || value.startsWith("../"))) {
                return rewritten;
            }
            return rewriteRelativeValue(value, baseUrl, rootUrl, accept);
        });
    }

    private interface ValueRewriter {
        String rewrite(String value);
    }

    private static String rewriteMatches(final String text, final Pattern pattern, final ValueRewriter rewriter) {
        return rewriteMatches(text, pattern, rewriter, null);
    }

    /** Same as {@link #rewriteMatches(String, Pattern, ValueRewriter)}, skipping matches that start inside {@code skip}. */
    private static String rewriteMatches(final String text, final Pattern pattern, final ValueRewriter rewriter, final List<int[]> skip) {
        final Matcher matcher = pattern.matcher(text);
        final StringBuilder out = new StringBuilder();
        int last = 0;
        while (matcher.find()) {
            if (skip != null && isInside(skip, matcher.start())) {
                continue;
            }
            final String rewritten = rewriter.rewrite(matcher.group(1));
            if (rewritten != null) {
                out.append(text, last, matcher.start(1)).append(rewritten);
                last = matcher.end(1);
            }
        }
        if (last == 0) {
            return text;
        }
        out.append(text, last, text.length());
        return out.toString();
    }

    private static String rewriteAbsoluteValue(final String value, final URL baseUrl, final URL rootUrl, final Predicate<URL> accept) {
        final String trimmed = value.trim();
        final String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://") && !lower.startsWith("http://") && !lower.startsWith("//")) {
            return null;
        }
        final URL url = sameOriginUrl(trimmed, baseUrl, rootUrl);
        if (url == null || !accept.test(url)) {
            return null;
        }
        final String path = url.getPath() == null || url.getPath().isEmpty() ? "/" : url.getPath();
        final String query = url.getQuery() == null ? "" : "?" + url.getQuery();
        final int hash = trimmed.indexOf('#');
        return path + query + (hash >= 0 ? trimmed.substring(hash) : "");
    }

    /**
     * A relative ref (not absolute, not root-relative) resolved against {@code baseUrl} becomes the root-relative path
     * of that file when {@code accept} takes it, so it no longer depends on where the containing file is saved.
     */
    private static String rewriteRelativeValue(final String value, final URL baseUrl, final URL rootUrl, final Predicate<URL> accept) {
        final String trimmed = value.trim();
        final String lower = trimmed.toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || trimmed.startsWith("/") || lower.startsWith("https:") || lower.startsWith("http:")) {
            return null;
        }
        final URL url = sameOriginUrl(trimmed, baseUrl, rootUrl);
        if (url == null || !accept.test(url)) {
            return null;
        }
        final String path = url.getPath() == null || url.getPath().isEmpty() ? "/" : url.getPath();
        final String query = url.getQuery() == null ? "" : "?" + url.getQuery();
        final int hash = trimmed.indexOf('#');
        return path + query + (hash >= 0 ? trimmed.substring(hash) : "");
    }

    /**
     * Media is never bundled, so a relative media ref (resolved against the document base) is made absolute on
     * the website's own HTTPS origin: inside the app it would otherwise point at the bundle, where it does not
     * exist. Absolute media URLs, other origins and non-HTTPS sites are left untouched.
     */
    private static String absoluteMediaValue(final String value, final URL baseUrl, final URL rootUrl) {
        final String trimmed = value.trim();
        final String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("//")) {
            return null;
        }
        if (!"https".equalsIgnoreCase(rootUrl.getProtocol())) {
            return null;
        }
        final URL url = sameOriginUrl(trimmed, baseUrl, rootUrl);
        if (url == null || !isMedia(url)) {
            return null;
        }
        final int hash = trimmed.indexOf('#');
        return url.toString() + (hash >= 0 ? trimmed.substring(hash) : "");
    }

    private static String rewriteSrcset(
        final String value,
        final URL baseUrl,
        final URL rootUrl,
        final Predicate<URL> accept,
        final boolean relocated
    ) {
        final String[] items = value.split(",", -1);
        boolean changed = false;
        for (int i = 0; i < items.length; i++) {
            final Matcher item = SRCSET_ITEM.matcher(items[i]);
            if (!item.matches()) {
                continue;
            }
            String rewritten = rewriteAbsoluteValue(item.group(2), baseUrl, rootUrl, accept);
            if (rewritten == null && relocated) {
                rewritten = rewriteRelativeValue(item.group(2), baseUrl, rootUrl, accept);
            }
            if (rewritten != null) {
                items[i] = item.group(1) + rewritten + item.group(3);
                changed = true;
            }
        }
        return changed ? String.join(",", items) : null;
    }

    /** Receives raw reference values as they are found. */
    private interface ValueSink {
        void accept(String value) throws IOException;
    }

    /** Receives assets as they are discovered. */
    interface AssetSink {
        void accept(Asset asset) throws IOException;
    }

    /** Fails as soon as more unique assets are queued than can ever be processed, so one huge file cannot grow the queue unbounded. */
    private static void enqueue(final Asset asset, final ArrayDeque<Asset> queue, final Set<String> queued) throws IOException {
        final String key = asset.url.toString();
        if (queued.add(key)) {
            if (queued.size() > MAX_ASSET_COUNT) {
                throw new IOException("Website references more than " + MAX_ASSET_COUNT + " assets");
            }
            queue.add(asset);
        }
    }

    static final class Asset {

        final URL url;
        final boolean required;
        /**
         * For JS code chunk references: every candidate URL of the reference. The update fails
         * unless at least one of them downloads; each single candidate may still 404.
         */
        final List<URL> requiredCandidates;

        Asset(final URL url, final boolean required) {
            this(url, required, Collections.emptyList());
        }

        Asset(final URL url, final boolean required, final List<URL> requiredCandidates) {
            this.url = url;
            this.required = required;
            this.requiredCandidates = requiredCandidates;
        }
    }

    /**
     * Asset refs found in HTML or CSS. Scripts and stylesheets referenced from the entry HTML are
     * required (any failure fails the update); other refs (icons, links, manifests) are best effort.
     * Video and audio are never bundled.
     */
    static List<Asset> discoverMarkupAssets(final String text, final URL baseUrl, final URL rootUrl, final boolean fromEntryHtml) {
        final List<Asset> result = new ArrayList<>();
        try {
            discoverMarkupAssets(text, baseUrl, rootUrl, fromEntryHtml, result::add);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return result;
    }

    /** Same as {@link #discoverMarkupAssets(String, URL, URL, boolean)}, feeding each asset to {@code sink} as it is found. */
    static void discoverMarkupAssets(
        final String text,
        final URL baseUrl,
        final URL rootUrl,
        final boolean fromEntryHtml,
        final AssetSink sink
    ) throws IOException {
        discoverMarkupAssets(text, baseUrl, rootUrl, fromEntryHtml, false, sink);
    }

    /**
     * Same as {@link #discoverMarkupAssets(String, URL, URL, boolean, AssetSink)}. With {@code foreignBase} (the document
     * has a cross-origin {@code <base href>}, see {@link #hasForeignBase}) any required script or stylesheet fails the
     * crawl: the installed page is left as served, so relative refs would load from the foreign base and absolute
     * ones from the live website, never from the bundle. Optional refs (images, icons) do not make it fail.
     */
    static void discoverMarkupAssets(
        final String text,
        final URL baseUrl,
        final URL rootUrl,
        final boolean fromEntryHtml,
        final boolean foreignBase,
        final AssetSink sink
    ) throws IOException {
        discoverMarkupAssets(text, baseUrl, rootUrl, fromEntryHtml, foreignBase, fromEntryHtml, sink);
    }

    /**
     * Same as {@link #discoverMarkupAssets(String, URL, URL, boolean, boolean, AssetSink)}; {@code html} (an HTML
     * document, not a stylesheet) decodes the character references of attribute values ({@link #decodeHtmlAttribute}),
     * so {@code src="/main.js?v=1&amp;lang=en"} is fetched as {@code /main.js?v=1&lang=en} like the browser does.
     * CSS {@code url()} and {@code @import} values are never decoded. The shorter overloads use {@code fromEntryHtml}.
     */
    static void discoverMarkupAssets(
        final String text,
        final URL baseUrl,
        final URL rootUrl,
        final boolean fromEntryHtml,
        final boolean foreignBase,
        final boolean html,
        final AssetSink sink
    ) throws IOException {
        if (text == null) {
            return;
        }
        List<int[]> startTags = null;
        List<String> styles = null;
        for (Pattern pattern : COMPILED_MARKUP_PATTERNS) {
            final boolean srcset = isSrcsetPattern(pattern);
            final ValueSink onValue = (value) -> {
                final List<String> candidates = srcset ? srcsetCandidates(value) : Collections.singletonList(value);
                for (String candidate : candidates) {
                    final URL url = sameOriginUrl(candidate, baseUrl, rootUrl);
                    if (url != null && !isMedia(url)) {
                        final boolean required = fromEntryHtml && REQUIRED_EXTENSION.matcher(url.getPath()).find();
                        if (required && foreignBase) {
                            throw new IOException(
                                "Unsupported cross-origin <base href>: required asset " +
                                    candidate.trim() +
                                    " would not load from the bundle"
                            );
                        }
                        sink.accept(new Asset(url, required));
                    }
                }
            };
            final Matcher matcher = pattern.matcher(text);
            if (html && isCssPattern(pattern)) {
                // CSS of an HTML document: literal outside start tags (<style> bodies), decoded in style attributes.
                if (startTags == null) {
                    startTags = htmlStartTagRanges(text);
                    styles = new ArrayList<>();
                    for (int[] style : styleAttributeRanges(text)) {
                        styles.add(decodeHtmlAttribute(text.substring(style[0], style[1])));
                    }
                }
                while (matcher.find()) {
                    if (!isInside(startTags, matcher.start())) {
                        onValue.accept(matcher.group(1));
                    }
                }
                for (String style : styles) {
                    final Matcher styleMatcher = pattern.matcher(style);
                    while (styleMatcher.find()) {
                        onValue.accept(styleMatcher.group(1));
                    }
                }
            } else {
                while (matcher.find()) {
                    onValue.accept(html ? decodeHtmlAttribute(matcher.group(1)) : matcher.group(1));
                }
            }
        }
        if (fromEntryHtml) {
            // Linked static pages, one level deep (their own assets are crawled, their links are not).
            final Matcher matcher = PAGE_LINK_PATTERN.matcher(text);
            while (matcher.find()) {
                final URL url = sameOriginUrl(html ? decodeHtmlAttribute(matcher.group(1)) : matcher.group(1), baseUrl, rootUrl);
                if (url != null && isPage(url)) {
                    sink.accept(new Asset(url, false));
                }
            }
        }
    }

    /**
     * HTML text with every {@code <!-- ... -->} comment replaced by a space, so commented-out tags are not
     * discovered (a stale {@code <!-- <script src="/old.js"> -->} would otherwise become a required asset that
     * 404s on every check). A comment ends at the first {@code -->} or {@code --!>} (the HTML parser accepts both);
     * an unterminated {@code <!--} comments out the rest of the document, as in a browser;
     * {@code <!-->} and {@code <!--->} are complete empty comments (abrupt closing), so markup after them is kept.
     * Comment markers are only recognized in markup: inside a tag (quoted attribute values) or a raw text element
     * such as {@code <script>} they are text, like the HTML parser treats them.
     * The text of raw text elements the browser never parses as markup ({@code <textarea>}, {@code <title>},
     * {@code <noscript>}, ...) is replaced by a space too, so {@code <textarea><script src="/old.js"></textarea>}
     * is not discovered; {@code <style>} (CSS {@code url()}) and {@code <script>} (markup the code may write) keep
     * their text, and every start tag keeps its attributes.
     * Only used for HTML discovery: CSS/JS discovery and the rewrite pass see the original text.
     */
    static String stripHtmlComments(final String html) {
        if (html == null) {
            return null;
        }
        final int n = html.length();
        final StringBuilder out = new StringBuilder(n);
        int i = 0;
        while (i < n) {
            final char c = html.charAt(i);
            if (c != '<' || i + 1 >= n) {
                out.append(c);
                i++;
                continue;
            }
            if (html.startsWith("<!--", i)) {
                out.append(' ');
                // "<!-->" and "<!--->" are complete (empty) comments for the HTML parser (abrupt closing).
                if (html.startsWith("<!-->", i)) {
                    i += 5;
                    continue;
                }
                if (html.startsWith("<!--->", i)) {
                    i += 6;
                    continue;
                }
                // A comment ends at the first "-->" or "--!>" (both close it for the HTML parser).
                final int end = commentEnd(html, i + 4);
                if (end < 0) {
                    break;
                }
                i = end;
                continue;
            }
            final char next = html.charAt(i + 1);
            if (!(isAsciiLetter(next) || next == '/' || next == '!' || next == '?')) {
                out.append(c);
                i++;
                continue;
            }
            // A tag is copied whole: "<!--" inside a quoted attribute value is attribute text, not a comment.
            final int tagEnd = htmlTagEnd(html, i + 1);
            out.append(html, i, tagEnd);
            final String rawTextElement = rawTextElementName(html, i, tagEnd);
            i = tagEnd;
            if (rawTextElement != null) {
                // Raw text elements (script, style, ...) hold no markup until their end tag, so no comments either.
                final int close = indexOfEndTag(html, rawTextElement, i);
                if (keepsRawText(rawTextElement)) {
                    out.append(html, i, close);
                } else {
                    out.append(' ');
                }
                i = close;
            }
        }
        return out.toString();
    }

    /**
     * Ranges ({start, end}, end just past {@code >}) of the real start tags of an HTML document, in order: the markup
     * tokens {@link #stripHtmlComments} keeps. Comments, end tags, {@code <!doctype>}, and the text of raw text
     * elements ({@code <script>}, {@code <style>}, {@code <textarea>}, ...) are not start tags, even when they contain
     * tag-like text.
     */
    static List<int[]> htmlStartTagRanges(final String html) {
        final List<int[]> result = new ArrayList<>();
        final int n = html.length();
        int i = 0;
        while (i < n) {
            if (html.charAt(i) != '<' || i + 1 >= n) {
                i++;
                continue;
            }
            if (html.startsWith("<!--", i)) {
                if (html.startsWith("<!-->", i)) {
                    i += 5;
                    continue;
                }
                if (html.startsWith("<!--->", i)) {
                    i += 6;
                    continue;
                }
                final int end = commentEnd(html, i + 4);
                if (end < 0) {
                    break;
                }
                i = end;
                continue;
            }
            final char next = html.charAt(i + 1);
            if (!(isAsciiLetter(next) || next == '/' || next == '!' || next == '?')) {
                i++;
                continue;
            }
            final int tagEnd = htmlTagEnd(html, i + 1);
            if (isAsciiLetter(next)) {
                result.add(new int[] { i, tagEnd });
            }
            final String rawTextElement = rawTextElementName(html, i, tagEnd);
            i = tagEnd;
            if (rawTextElement != null) {
                i = indexOfEndTag(html, rawTextElement, i);
            }
        }
        return result;
    }

    /** Index just past the first {@code -->} or {@code --!>} at or after {@code from}, or -1 when the comment is unterminated. */
    private static int commentEnd(final String html, final int from) {
        int at = html.indexOf("--", from);
        while (at >= 0) {
            if (html.startsWith(">", at + 2)) {
                return at + 3;
            }
            if (html.startsWith("!>", at + 2)) {
                return at + 4;
            }
            at = html.indexOf("--", at + 1);
        }
        return -1;
    }

    private static final Pattern RAW_TEXT_START_TAG = Pattern.compile(
        "<(script|style|textarea|title|xmp|iframe|noembed|noframes|noscript)(?=[ \\t\\n\\f\\r/>])",
        Pattern.CASE_INSENSITIVE
    );

    /** Index just past the {@code >} closing the tag that starts before {@code from}; quotes only open after {@code =}. */
    private static int htmlTagEnd(final String html, final int from) {
        final int n = html.length();
        char quote = 0;
        boolean expectValue = false;
        for (int j = from; j < n; j++) {
            final char d = html.charAt(j);
            if (quote != 0) {
                if (d == quote) {
                    quote = 0;
                }
            } else if (d == '>') {
                return j + 1;
            } else if (d == '=') {
                expectValue = true;
            } else if (expectValue && (d == '"' || d == '\'')) {
                quote = d;
                expectValue = false;
            } else if (!isHtmlWhitespace(d)) {
                expectValue = false;
            }
        }
        return n;
    }

    private static boolean isAsciiLetter(final char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    private static boolean isHtmlWhitespace(final char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\f' || c == '\r';
    }

    private static String rawTextElementName(final String html, final int tagStart, final int tagEnd) {
        final Matcher matcher = RAW_TEXT_START_TAG.matcher(html);
        matcher.region(tagStart, tagEnd);
        // Like the HTML parser, a trailing "/" does not make <script/> self-closing.
        if (!matcher.lookingAt()) {
            return null;
        }
        return matcher.group(1);
    }

    /** Raw text whose content discovery still reads: CSS of {@code <style>}, markup strings of {@code <script>}. */
    private static boolean keepsRawText(final String name) {
        return "script".equalsIgnoreCase(name) || "style".equalsIgnoreCase(name);
    }

    /** Start of the {@code </name} end tag (name complete, then whitespace, {@code /} or {@code >}), or the text end. */
    private static int indexOfEndTag(final String html, final String name, final int from) {
        final int n = html.length();
        int at = from;
        while (true) {
            at = html.indexOf("</", at);
            if (at < 0) {
                return n;
            }
            final int nameEnd = at + 2 + name.length();
            if (nameEnd < n && html.regionMatches(true, at + 2, name, 0, name.length())) {
                final char after = html.charAt(nameEnd);
                if (isHtmlWhitespace(after) || after == '/' || after == '>') {
                    return at;
                }
            }
            at += 2;
        }
    }

    /**
     * Base URL relative refs of an HTML document resolve against: its first {@code <base href>} when it is on the
     * website origin, otherwise the document URL. A cross-origin base is ignored so it can never make the crawler
     * fetch from another origin.
     */
    static URL effectiveBaseUrl(final String html, final URL documentUrl, final URL rootUrl) {
        if (html == null) {
            return documentUrl;
        }
        // A commented-out <base> is ignored by the browser, so it must not move relative refs either.
        final Matcher matcher = BASE_HREF_PATTERN.matcher(stripHtmlComments(html));
        if (!matcher.find()) {
            return documentUrl;
        }
        final URL base = sameOriginUrl(decodeHtmlAttribute(matcher.group(1)), documentUrl, rootUrl);
        return base != null ? base : documentUrl;
    }

    /** A static HTML page (.html/.htm) other than the entry. */
    static boolean isPage(final URL url) {
        return PAGE_EXTENSION.matcher(url.getPath()).find();
    }

    /**
     * Heuristic string refs inside JS bundles. Bundlers emit both module-relative refs ("./chunk.js")
     * and base-relative refs ("assets/chunk.js"), so both resolutions are tried and a single candidate
     * may miss. Only real bundler chunk URLs (literals starting with "./", "../", "/" or a same-origin
     * absolute URL) of code (.js/.mjs/.css) must resolve; bare names ("pdf.worker.js") are best effort.
     */
    static List<Asset> discoverJavaScriptAssets(final String text, final URL baseUrl, final URL rootUrl) {
        final List<Asset> result = new ArrayList<>();
        try {
            discoverJavaScriptAssets(text, baseUrl, rootUrl, result::add);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return result;
    }

    /** Same as {@link #discoverJavaScriptAssets(String, URL, URL)}, feeding each asset to {@code sink} as it is found. */
    static void discoverJavaScriptAssets(final String text, final URL baseUrl, final URL rootUrl, final AssetSink sink) throws IOException {
        if (text == null) {
            return;
        }
        final Matcher matcher = JS_ASSET_PATTERN.matcher(text);
        while (matcher.find()) {
            final String value = matcher.group(1);
            final String lower = value.toLowerCase(Locale.ROOT);
            final boolean absolute = lower.startsWith("https://") || lower.startsWith("http://");
            final boolean explicit = absolute || value.startsWith("/") || value.startsWith("./") || value.startsWith("../");
            final List<URL> candidates = new ArrayList<>(2);
            final URL relativeToModule = sameOriginUrl(value, baseUrl, rootUrl);
            if (relativeToModule != null) {
                candidates.add(relativeToModule);
            }
            if (!explicit && !value.contains("://")) {
                final URL relativeToRoot = sameOriginUrl(value, rootUrl, rootUrl);
                if (
                    relativeToRoot != null && (relativeToModule == null || !relativeToRoot.toString().equals(relativeToModule.toString()))
                ) {
                    candidates.add(relativeToRoot);
                }
            }
            if (candidates.isEmpty() || isMedia(candidates.get(0))) {
                continue;
            }
            final boolean code = explicit && REQUIRED_EXTENSION.matcher(candidates.get(0).getPath()).find();
            final List<URL> required = code ? Collections.unmodifiableList(candidates) : Collections.emptyList();
            for (URL candidate : candidates) {
                sink.accept(new Asset(candidate, false, required));
            }
        }
    }

    static URL sameOriginUrl(final String value, final URL baseUrl, final URL rootUrl) {
        try {
            final String trimmed = value == null ? "" : value.trim();
            if (
                trimmed.isEmpty() ||
                trimmed.startsWith("#") ||
                trimmed.startsWith("data:") ||
                trimmed.startsWith("blob:") ||
                trimmed.startsWith("mailto:") ||
                trimmed.startsWith("tel:") ||
                trimmed.startsWith("javascript:")
            ) {
                return null;
            }
            final URL url = new URL(baseUrl, trimmed);
            if (!"http".equals(url.getProtocol()) && !"https".equals(url.getProtocol())) {
                return null;
            }
            // Scheme is part of the origin: an https site must never pull code over http.
            if (
                !url.getProtocol().equalsIgnoreCase(rootUrl.getProtocol()) ||
                !url.getHost().equalsIgnoreCase(rootUrl.getHost()) ||
                effectivePort(url) != effectivePort(rootUrl)
            ) {
                return null;
            }
            // Rebuilt from the raw (still percent-encoded) path and query: decoding them would change their
            // meaning (e.g. %26 in a query value). Credentials and the fragment are dropped. URL.getFile() is
            // used rather than toURI(), which throws on raw spaces and loses hosts containing '_'. Raw spaces
            // are encoded as %20 (what an HTTP request line and iOS URL parsing both expect).
            final String port = url.getPort() == -1 || url.getPort() == url.getDefaultPort() ? "" : ":" + url.getPort();
            final String file = url.getFile() == null ? "" : url.getFile().replace(" ", "%20");
            return new URL(url.getProtocol() + "://" + url.getHost() + port + file);
        } catch (Exception e) {
            return null;
        }
    }

    /** Maps a website URL to a path inside the bundle; rejects traversal and control segments. */
    static String localPath(final URL url) throws IOException {
        String path = url.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return "index.html";
        }
        if (path.endsWith("/")) {
            path = path + "index.html";
        }
        final List<String> parts = new ArrayList<>();
        for (String rawPart : path.split("/")) {
            if (rawPart.isEmpty()) {
                continue;
            }
            final String part = percentDecodeOrRaw(rawPart);
            if (".".equals(part) || "..".equals(part) || part.contains("\0") || part.contains("\\") || part.contains("/")) {
                throw new IOException("Invalid asset path: " + url.getPath());
            }
            parts.add(part);
        }
        if (parts.isEmpty()) {
            return "index.html";
        }
        return String.join("/", parts);
    }

    /**
     * Percent-decodes one path segment like iOS {@code removingPercentEncoding}: '+' stays '+', and a malformed
     * escape (e.g. "100%.png", "%lang%") or bytes that are not valid UTF-8 yield the raw segment unchanged.
     * The caller still applies every traversal/illegal-character check to the result.
     */
    static String percentDecodeOrRaw(final String raw) {
        if (raw.indexOf('%') < 0) {
            return raw;
        }
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            final char c = raw.charAt(i);
            if (c == '%') {
                if (i + 2 >= raw.length()) {
                    return raw;
                }
                final int hi = Character.digit(raw.charAt(i + 1), 16);
                final int lo = Character.digit(raw.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    return raw;
                }
                bytes.write((hi << 4) | lo);
                i += 2;
            } else {
                // Copy the whole run of literal text up to the next '%' at once, so a surrogate pair (emoji)
                // is encoded as one code point instead of two unpaired halves ('?').
                int end = raw.indexOf('%', i);
                if (end < 0) {
                    end = raw.length();
                }
                final byte[] encoded = raw.substring(i, end).getBytes(StandardCharsets.UTF_8);
                bytes.write(encoded, 0, encoded.length);
                i = end - 1;
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray()))
                .toString();
        } catch (CharacterCodingException e) {
            return raw;
        }
    }

    /** When download_base_url is set, fetch the same path (and query) from that base, keeping the base query. */
    static URL rebase(final URL url, final URL downloadBase) throws MalformedURLException {
        if (downloadBase == null) {
            return url;
        }
        String basePath = downloadBase.getPath() == null ? "" : downloadBase.getPath();
        while (basePath.endsWith("/")) {
            basePath = basePath.substring(0, basePath.length() - 1);
        }
        final String path = url.getPath() == null || url.getPath().isEmpty() ? "/" : url.getPath();
        // Query parameters of the base (e.g. a signed CDN token) are kept, followed by the asset's own query.
        final String baseQuery = downloadBase.getQuery() == null ? "" : downloadBase.getQuery();
        final String assetQuery = url.getQuery() == null ? "" : url.getQuery();
        final String joined = baseQuery.isEmpty() ? assetQuery : assetQuery.isEmpty() ? baseQuery : baseQuery + "&" + assetQuery;
        final String query = joined.isEmpty() ? "" : "?" + joined;
        return new URL(downloadBase.getProtocol(), downloadBase.getHost(), downloadBase.getPort(), basePath + path + query);
    }

    /** Website code is executed by the app, so only HTTPS origins are accepted. */
    static URL parseHttpsUrl(final String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        try {
            final URL url = new URL(value.trim());
            if (!"https".equals(url.getProtocol())) {
                return null;
            }
            if (url.getHost() == null || url.getHost().isEmpty()) {
                return null;
            }
            return url;
        } catch (MalformedURLException e) {
            return null;
        }
    }

    private static String decodeUtf8(final byte[] data) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data))
                .toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static byte[] readFile(final File file) throws IOException {
        try (FileInputStream input = new FileInputStream(file)) {
            final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            final byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static void save(final byte[] data, final File target, final File root) throws IOException {
        final String rootPath = root.getCanonicalPath() + File.separator;
        if (!target.getCanonicalPath().startsWith(rootPath)) {
            throw new IOException("Asset path escapes bundle directory");
        }
        final File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Unable to create directory for asset");
        }
        if (target.isDirectory()) {
            // A route (e.g. /about) was saved as a file and now collides with a nested asset, or vice versa.
            throw new IOException("Asset path collides with a directory: " + target.getName());
        }
        try (FileOutputStream output = new FileOutputStream(target)) {
            output.write(data);
        }
    }

    private static boolean isCss(final URL url, final String contentType) {
        return contentType.contains("text/css") || url.getPath().toLowerCase(Locale.ROOT).endsWith(".css");
    }

    private static boolean isJavaScript(final URL url, final String contentType) {
        final String path = url.getPath().toLowerCase(Locale.ROOT);
        return contentType.contains("javascript") || path.endsWith(".js") || path.endsWith(".mjs");
    }

    private static int effectivePort(final URL url) {
        return url.getPort() == -1 ? url.getDefaultPort() : url.getPort();
    }

    private static List<String> srcsetCandidates(final String value) {
        final List<String> result = new ArrayList<>();
        for (String item : value.split(",")) {
            final String trimmed = item.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            result.add(trimmed.split("\\s+")[0]);
        }
        return result;
    }

    static String sha256Hex(final byte[] data) {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            final StringBuilder builder = new StringBuilder();
            for (byte b : digest.digest(data)) {
                builder.append(String.format(Locale.ROOT, "%02x", b));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
