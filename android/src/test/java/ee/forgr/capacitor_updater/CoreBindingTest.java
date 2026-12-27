package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Smoke test of the JNI binding: one core call and one engine call. The shared contract fixtures
 * (native-contract-tests/) run in Rust (core/tests/contract.rs).
 */
public class CoreBindingTest {

    @Test
    public void coreCallReturnsValuesAndErrorCodes() throws Exception {
        final JSONObject resolved = CapgoCore.call("resolvePathInside", CapgoCore.input("base", "/data/versions", "path", "abc"));
        assertEquals("/data/versions/abc", resolved.getString("path"));
        try {
            CapgoCore.call("resolvePathInside", CapgoCore.input("base", "/data/versions", "path", "../abc"));
            fail("path traversal must fail");
        } catch (final CapgoCore.Failure failure) {
            assertEquals("path_traversal", failure.code);
        }
    }

    @Test
    public void engineCallReachesTheHost() throws Exception {
        final File root = Files.createTempDirectory("capgo-binding").toFile();
        final Map<String, String> store = new ConcurrentHashMap<>();
        final CapgoEngineHost host = new CapgoEngineHost() {
            @Override
            void log(final int level, final String message) {}

            @Override
            String kvGet(final String key, final String defaultValue) {
                return store.getOrDefault(key, defaultValue);
            }

            @Override
            boolean kvContains(final String key) {
                return store.containsKey(key);
            }

            @Override
            void kvSet(final String key, final String value) {
                if (value == null) {
                    store.remove(key);
                } else {
                    store.put(key, value);
                }
            }

            @Override
            String kvKeysJson() {
                return new JSONArray(store.keySet()).toString();
            }

            @Override
            void emit(final String event, final String payloadJson) {}

            @Override
            String hook(final String name, final String payloadJson) {
                return "cleartextPermitted".equals(name) ? "{\"permitted\":true}" : null;
            }
        };
        final CapgoEngine engine = new CapgoEngine(
            CapgoCore.input(
                "platform",
                "android",
                "appId",
                "app.capgo.binding",
                "bundleRoot",
                new File(root, "versions").getAbsolutePath(),
                "storageRoot",
                root.getAbsolutePath()
            ),
            host
        );
        try {
            final JSONObject saved = engine.call(
                "bundleSave",
                CapgoCore.input("id", "abc", "bundle", CapgoCore.input("id", "abc", "version", "1.2.3", "status", "success"))
            );
            assertEquals(true, saved.getBoolean("saved"));
            assertEquals("1.2.3", engine.call("bundleGet", CapgoCore.input("id", "abc")).getString("version"));
        } finally {
            engine.close();
            deleteRecursively(root);
        }
    }

    @Test
    public void supplementaryUnicodeRoundTripsAsStandardUtf8ThroughJni() throws Exception {
        final String emoji = "\uD83D\uDE00";
        final String inputId = "user-" + emoji + "-test";
        final String kvId = "from-kv-" + emoji;
        final byte[] standardUtf8 = new byte[] { (byte) 0xF0, (byte) 0x9F, (byte) 0x98, (byte) 0x80 };
        final byte[] modifiedUtf8 = new byte[] { (byte) 0xED, (byte) 0xA0, (byte) 0xBD, (byte) 0xED, (byte) 0xB8, (byte) 0x80 };

        final JSONObject resolved = CapgoCore.call("resolvePathInside", CapgoCore.input("base", "/data/versions", "path", "dir-" + emoji));
        assertEquals("/data/versions/dir-" + emoji, resolved.getString("path"));

        final File root = Files.createTempDirectory("capgo-jni-utf8").toFile();
        final ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        final int port = server.getLocalPort();
        final AtomicReference<byte[]> firstBody = new AtomicReference<>();
        final AtomicReference<byte[]> secondBody = new AtomicReference<>();
        final AtomicReference<Throwable> serverError = new AtomicReference<>();
        final Thread acceptThread = new Thread(() -> {
            try {
                firstBody.set(readOneHttpRequestBody(server));
                secondBody.set(readOneHttpRequestBody(server));
            } catch (final Throwable t) {
                serverError.set(t);
            }
        });
        acceptThread.setDaemon(true);
        acceptThread.start();

        final Map<String, String> store1 = new ConcurrentHashMap<>();
        final CapgoEngine engine1 = new CapgoEngine(
            CapgoCore.input(
                "platform",
                "android",
                "appId",
                "app.capgo.utf8",
                "bundleRoot",
                new File(root, "versions1").getAbsolutePath(),
                "storageRoot",
                new File(root, "storage1").getAbsolutePath(),
                "httpsOnly",
                false
            ),
            mapHost(store1)
        );
        final Map<String, String> store2 = new ConcurrentHashMap<>();
        store2.put("CapacitorUpdater.customId", kvId);
        final CapgoEngine engine2 = new CapgoEngine(
            CapgoCore.input(
                "platform",
                "android",
                "appId",
                "app.capgo.utf8",
                "bundleRoot",
                new File(root, "versions2").getAbsolutePath(),
                "storageRoot",
                new File(root, "storage2").getAbsolutePath(),
                "httpsOnly",
                false
            ),
            mapHost(store2)
        );
        try {
            final String url = "http://127.0.0.1:" + port + "/updates";
            engine1.call(
                "pluginLoad",
                CapgoCore.input(
                    "config",
                    CapgoCore.input("autoUpdate", false, "persistCustomId", true, "httpsOnly", false, "updateUrl", url, "statsUrl", ""),
                    "native",
                    CapgoCore.input("versionName", "1.0.0", "versionCode", "1")
                )
            );
            engine1.call("pluginMethod", CapgoCore.input("name", "setCustomId", "args", CapgoCore.input("customId", inputId)));
            assertEquals(inputId, store1.get("CapacitorUpdater.customId"));
            assertEquals(inputId, engine1.call("config", null).getString("customId"));
            engine1.call("getLatest", CapgoCore.input("updateUrl", url));

            engine2.call(
                "pluginLoad",
                CapgoCore.input(
                    "config",
                    CapgoCore.input("autoUpdate", false, "persistCustomId", true, "httpsOnly", false, "updateUrl", url, "statsUrl", ""),
                    "native",
                    CapgoCore.input("versionName", "1.0.0", "versionCode", "1")
                )
            );
            assertEquals(kvId, engine2.call("config", null).getString("customId"));
            engine2.call("getLatest", CapgoCore.input("updateUrl", url));

            // Empty string round-trip.
            engine1.call("pluginMethod", CapgoCore.input("name", "setCustomId", "args", CapgoCore.input("customId", "")));
            assertEquals("", engine1.call("config", null).getString("customId"));

            acceptThread.join(5000);
            assertTrue("server error: " + serverError.get(), serverError.get() == null);
            final byte[] body1 = firstBody.get();
            final byte[] body2 = secondBody.get();
            assertNotNull("first getLatest body missing", body1);
            assertNotNull("second getLatest body missing", body2);
            assertTrue("first body missing standard UTF-8 emoji", containsBytes(body1, standardUtf8));
            assertFalse("first body contained modified UTF-8 emoji", containsBytes(body1, modifiedUtf8));
            assertTrue("second body missing standard UTF-8 emoji", containsBytes(body2, standardUtf8));
            assertFalse("second body contained modified UTF-8 emoji", containsBytes(body2, modifiedUtf8));
        } finally {
            final long deadline = System.currentTimeMillis() + 2000;
            while (
                (!store1.containsKey("LatestNativeBuildVersion") || !store2.containsKey("LatestNativeBuildVersion")) &&
                System.currentTimeMillis() < deadline
            ) {
                try {
                    Thread.sleep(20);
                } catch (final InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                engine1.call("statsShutdown", null);
            } catch (final Throwable ignored) {}
            try {
                engine2.call("statsShutdown", null);
            } catch (final Throwable ignored) {}
            engine1.close();
            engine2.close();
            server.close();
            deleteRecursively(root);
        }
    }

    private static CapgoEngineHost mapHost(final Map<String, String> store) {
        return new CapgoEngineHost() {
            @Override
            void log(final int level, final String message) {}

            @Override
            String kvGet(final String key, final String defaultValue) {
                return store.getOrDefault(key, defaultValue);
            }

            @Override
            boolean kvContains(final String key) {
                return store.containsKey(key);
            }

            @Override
            void kvSet(final String key, final String value) {
                if (value == null) {
                    store.remove(key);
                } else {
                    store.put(key, value);
                }
            }

            @Override
            String kvKeysJson() {
                return new JSONArray(store.keySet()).toString();
            }

            @Override
            void emit(final String event, final String payloadJson) {}

            @Override
            String hook(final String name, final String payloadJson) {
                return "cleartextPermitted".equals(name) ? "{\"permitted\":true}" : null;
            }
        };
    }

    private static byte[] readOneHttpRequestBody(final ServerSocket server) throws Exception {
        try (Socket socket = server.accept()) {
            socket.setSoTimeout(5000);
            final InputStream in = socket.getInputStream();
            final ByteArrayOutputStream raw = new ByteArrayOutputStream();
            final byte[] buf = new byte[1024];
            int headerEnd = -1;
            int contentLength = 0;
            while (headerEnd < 0) {
                final int n = in.read(buf);
                if (n < 0) break;
                raw.write(buf, 0, n);
                final byte[] cur = raw.toByteArray();
                headerEnd = indexOf(cur, "\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            }
            final byte[] initial = raw.toByteArray();
            if (headerEnd >= 0) {
                final String headers = new String(initial, 0, headerEnd, StandardCharsets.US_ASCII);
                for (final String line : headers.split("\r\n")) {
                    if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                        contentLength = Integer.parseInt(line.substring("content-length:".length()).trim());
                    }
                }
                final int bodyStart = headerEnd + 4;
                while (raw.size() - bodyStart < contentLength) {
                    final int n = in.read(buf);
                    if (n < 0) break;
                    raw.write(buf, 0, n);
                }
                final byte[] all = raw.toByteArray();
                final byte[] body = new byte[Math.max(0, Math.min(contentLength, all.length - bodyStart))];
                System.arraycopy(all, bodyStart, body, 0, body.length);
                final OutputStream out = socket.getOutputStream();
                out.write(
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".getBytes(
                        StandardCharsets.US_ASCII
                    )
                );
                out.flush();
                return body;
            }
            return new byte[0];
        }
    }

    private static int indexOf(final byte[] haystack, final byte[] needle) {
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            boolean match = true;
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    match = false;
                    break;
                }
            }
            if (match) return i;
        }
        return -1;
    }

    private static boolean containsBytes(final byte[] haystack, final byte[] needle) {
        return indexOf(haystack, needle) >= 0;
    }

    private static void deleteRecursively(final File file) {
        for (int attempt = 0; attempt < 40; attempt++) {
            if (tryDeleteRecursively(file)) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (file.exists()) {
            fail("cannot delete " + file);
        }
    }

    private static boolean tryDeleteRecursively(final File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (final File child : children) {
                tryDeleteRecursively(child);
            }
        }
        return file.delete() || !file.exists();
    }
}
