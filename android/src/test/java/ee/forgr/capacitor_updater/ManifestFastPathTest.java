package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.res.AssetManager;
import androidx.work.Data;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public class ManifestFastPathTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Before
    public void setUp() throws Exception {
        DownloadService.setHttpsOnly(false);
        resetBuiltinHashesCache();
    }

    @After
    public void tearDown() throws Exception {
        DownloadService.setHttpsOnly(true);
        DownloadService.setLogger(null);
        CryptoCipher.setLogger(null);
        resetBuiltinHashesCache();
    }

    private static void resetBuiltinHashesCache() throws Exception {
        final Field hashesField = DownloadService.class.getDeclaredField("builtinHashes");
        hashesField.setAccessible(true);
        hashesField.set(null, null);
        final Field extAssetsField = DownloadService.class.getDeclaredField("compressedExtAssetsRef");
        extAssetsField.setAccessible(true);
        extAssetsField.set(null, null);
        final Field extSetField = DownloadService.class.getDeclaredField("compressedAssetExtensions");
        extSetField.setAccessible(true);
        extSetField.set(null, java.util.Collections.emptySet());
    }

    private static String sha256(final byte[] data) throws Exception {
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(data);
        return CryptoCipher.digestToHex(digest);
    }

    private static byte[] patternBytes(final int length) {
        final byte[] data = new byte[length];
        for (int i = 0; i < length; i++) {
            data[i] = (byte) ((i * 37 + 13) & 0xff);
        }
        return data;
    }

    private static byte[] wrapQualityZeroBrotli(final byte[] raw) {
        final byte[] wrapped = new byte[raw.length + 4];
        wrapped[0] = 0x0b;
        wrapped[1] = 0x02;
        wrapped[2] = (byte) 0x80;
        System.arraycopy(raw, 0, wrapped, 3, raw.length);
        wrapped[wrapped.length - 1] = 0x03;
        return wrapped;
    }

    // -------------------------------------------------------------------------
    // 1. Lexical fresh-dir path validation & symlink-escape preservation
    // -------------------------------------------------------------------------

    @Test
    public void resolveInsideFreshCanonicalBaseRejectsAllUnsafePaths() throws Exception {
        final File base = temporary.newFolder("fresh-base").getCanonicalFile();
        final String[] unsafePaths = {
            null,
            "",
            ".",
            "./",
            "./.",
            "././.",
            "..",
            "../secret.js",
            "../fresh-base2/secret.js",
            "assets/../../secret.js",
            "assets/..",
            "assets/sub/../app.js",
            "/etc/passwd",
            "/",
            "//etc/passwd",
            "assets\\app.js",
            "\\secret.js",
            "assets\0app.js",
            "\0"
        };

        for (final String unsafe : unsafePaths) {
            assertThrows("Expected IOException for unsafe path: " + unsafe, IOException.class, () ->
                CapgoUpdater.resolveInsideFreshCanonicalBase(base, unsafe)
            );
        }
        assertThrows(IOException.class, () -> CapgoUpdater.resolveInsideFreshCanonicalBase(null, "index.html"));

        // Equivalent relative forms normalize identically and match full canonical resolution.
        final File expected = CapgoUpdater.resolveInsideCanonicalBase(base, "assets/app.js");
        assertEquals(expected, CapgoUpdater.resolveInsideFreshCanonicalBase(base, "assets/app.js"));
        assertEquals(expected, CapgoUpdater.resolveInsideFreshCanonicalBase(base, "./assets/app.js"));
        assertEquals(expected, CapgoUpdater.resolveInsideFreshCanonicalBase(base, "assets//app.js"));
        assertEquals(expected, CapgoUpdater.resolveInsideFreshCanonicalBase(base, "assets/./app.js"));
        assertEquals(expected, CapgoUpdater.resolveInsideFreshCanonicalBase(base, "assets/app.js/"));

        // Dotted filenames that are not traversal segments stay allowed.
        assertEquals(
            CapgoUpdater.resolveInsideCanonicalBase(base, ".well-known/a..b.js"),
            CapgoUpdater.resolveInsideFreshCanonicalBase(base, ".well-known/a..b.js")
        );
    }

    @Test
    public void handleManifestDownloadStillRejectsSymlinkEscapeInPreExistingDest() throws Exception {
        final File docs = temporary.newFolder("docs");
        final File outside = temporary.newFolder("outside");
        final File existingDest = new File(docs, "existing_bundle");
        assertTrue(existingDest.mkdirs());
        Files.createSymbolicLink(new File(existingDest, "escape").toPath(), outside.toPath());

        // Pre-existing directory with symlink must be rejected by resolveInsideCanonicalBase.
        assertThrows(IOException.class, () -> CapgoUpdater.resolveInsideCanonicalBase(existingDest.getCanonicalFile(), "escape/pwn.js"));

        // End-to-end handleManifestDownload on a pre-existing dest with an escaping symlink must fail.
        final Context context = RuntimeEnvironment.getApplication();
        final DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
        doReturn(context).when(worker).getApplicationContext();
        doReturn(UUID.randomUUID()).when(worker).getId();
        doReturn(new Data.Builder().putString(DownloadService.VERSION, "1.0.0").putString(DownloadService.ID, "symlink-test").build())
            .when(worker)
            .getInputData();
        doReturn(false).when(worker).isStopped();
        doReturn(DownloadProgressTest.ProgressWrite.done()).when(worker).setProgressAsync(any());
        DownloadService.setLogger(mock(Logger.class));

        final JSONArray manifest = new JSONArray();
        final JSONObject entry = new JSONObject();
        entry.put("file_name", "escape/pwn.js");
        entry.put("file_hash", sha256("pwn".getBytes(StandardCharsets.UTF_8)));
        entry.put("download_url", "http://127.0.0.1:1/pwn.js");
        manifest.put(entry);

        final Method handle = DownloadService.class.getDeclaredMethod(
            "handleManifestDownload",
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            JSONArray.class
        );
        handle.setAccessible(true);
        assertThrows(InvocationTargetException.class, () ->
            handle.invoke(worker, "symlink-test", docs.getAbsolutePath(), "existing_bundle", "1.0.0", "", "", manifest)
        );
        assertFalse("Escaping symlink target must never be written", new File(outside, "pwn.js").exists());
    }

    // -------------------------------------------------------------------------
    // 2. Compressed APK assets: zero openFd storm + single open + stale-size safety
    // -------------------------------------------------------------------------

    @Test
    public void compressedApkAssetsAvoidOpenFdExceptionStormAndPreserveStaleSizeFallback() throws Exception {
        final byte[] content = "export const hello = 'compressed';".getBytes(StandardCharsets.UTF_8);
        final String actualHash = sha256(content);
        final String wrongHash = "0000000000000000000000000000000000000000000000000000000000000000";
        final byte[] staleContent = "updated-bytes-different-length".getBytes(StandardCharsets.UTF_8);
        final String staleActualHash = sha256(staleContent);

        final StringBuilder table = new StringBuilder("{\"files\":{");
        final int count = 40;
        for (int i = 0; i < count; i++) {
            final String ext = i % 2 == 0 ? ".js" : ".css";
            if (i > 0) table.append(',');
            table
                .append("\"assets/f-")
                .append(i)
                .append(ext)
                .append("\":{\"sha256\":\"")
                .append(actualHash)
                .append("\",\"size\":")
                .append(content.length)
                .append('}');
        }
        // Stale entry: table records wrong hash AND wrong size, while actual APK bytes match staleActualHash.
        table
            .append(",\"assets/stale.js\":{\"sha256\":\"")
            .append(wrongHash)
            .append("\",\"size\":")
            .append(staleContent.length + 77)
            .append("},\"assets/empty.js\":{\"sha256\":\"")
            .append(sha256(new byte[0]))
            .append("\",\"size\":0}}}");
        final byte[] tableBytes = table.toString().getBytes(StandardCharsets.UTF_8);

        final AtomicInteger openFdCalls = new AtomicInteger();
        final AtomicInteger openCalls = new AtomicInteger();
        final Map<String, ByteArrayInputStream> spies = new HashMap<>();

        final AssetManager assets = mock(AssetManager.class);
        when(assets.openFd(anyString())).thenAnswer((inv) -> {
            openFdCalls.incrementAndGet();
            throw new FileNotFoundException("This file can not be opened as a file descriptor; it is probably compressed");
        });
        when(assets.open(anyString())).thenAnswer((inv) -> {
            final String path = inv.getArgument(0);
            if (DownloadService.BUILTIN_HASHES_ASSET.equals(path)) {
                return new ByteArrayInputStream(tableBytes);
            }
            openCalls.incrementAndGet();
            if ("public/assets/stale.js".equals(path)) {
                return new ByteArrayInputStream(staleContent);
            }
            if ("public/assets/empty.js".equals(path)) {
                return new ByteArrayInputStream(new byte[0]);
            }
            final ByteArrayInputStream s = spy(new ByteArrayInputStream(content));
            spies.put(path, s);
            return s;
        });

        final File outDir = temporary.newFolder("builtin-out");

        // 40 hash mismatches across 2 extensions (.js, .css): openFd must only be probed ONCE per extension (2 total).
        for (int i = 0; i < count; i++) {
            final String rel = "assets/f-" + i + (i % 2 == 0 ? ".js" : ".css");
            final File dest = new File(outDir, "m-" + i);
            assertFalse(DownloadService.tryCopyBuiltinAsset(assets, rel, dest, wrongHash));
            assertFalse(dest.exists());
        }
        assertEquals("openFd must be called at most once per compressed extension", 2, openFdCalls.get());
        assertEquals("Each asset must be opened only once", count, openCalls.get());

        // Subsequent builtinAssetMatches calls must trigger ZERO openFd calls and open each asset strictly ONCE without reading bytes.
        openFdCalls.set(0);
        openCalls.set(0);
        spies.clear();
        for (int i = 0; i < count; i++) {
            final String rel = "assets/f-" + i + (i % 2 == 0 ? ".js" : ".css");
            final boolean expectMatch = i % 2 == 0;
            assertEquals(expectMatch, DownloadService.builtinAssetMatches(assets, rel, expectMatch ? actualHash : wrongHash));
        }
        assertEquals("Known compressed extensions must skip openFd completely", 0, openFdCalls.get());
        assertEquals("builtinAssetMatches must open each asset strictly once (no double open)", count, openCalls.get());
        for (final ByteArrayInputStream s : spies.values()) {
            verify(s, never()).read(any(byte[].class));
        }

        // Stale-size table entry must fall back to hashing real bytes and succeed on both APIs.
        assertTrue(DownloadService.builtinAssetMatches(assets, "assets/stale.js", staleActualHash));
        final File staleDest = new File(outDir, "stale.js");
        assertTrue(DownloadService.tryCopyBuiltinAsset(assets, "assets/stale.js", staleDest, staleActualHash));
        assertArrayEquals(staleContent, Files.readAllBytes(staleDest.toPath()));

        // Zero-byte compressed asset works cleanly.
        assertTrue(DownloadService.builtinAssetMatches(assets, "assets/empty.js", sha256(new byte[0])));
    }

    // -------------------------------------------------------------------------
    // 3. Plain manifest files bypass saturated decodeSemaphore
    // -------------------------------------------------------------------------

    @Test
    public void plainManifestFilesBypassSaturatedDecodeSemaphore() throws Exception {
        DownloadService.setLogger(mock(Logger.class));
        CryptoCipher.setLogger(mock(Logger.class));

        final byte[] largePlain = patternBytes(300 * 1024); // > 256 KiB -> disk path
        final String largeHash = sha256(largePlain);
        final byte[] smallPlain = patternBytes(4 * 1024); // <= 256 KiB -> inline path
        final String smallHash = sha256(smallPlain);
        final byte[] brotliRaw = "hello brotli".getBytes(StandardCharsets.UTF_8);
        final byte[] brotliWire = wrapQualityZeroBrotli(brotliRaw);
        final String brotliHash = sha256(brotliRaw);

        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            final ExecutorService srvPool = Executors.newCachedThreadPool();
            final Thread accept = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        final Socket sock = server.accept();
                        srvPool.submit(() -> {
                            try (Socket s = sock) {
                                final BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream()));
                                final String reqLine = reader.readLine();
                                String line;
                                while ((line = reader.readLine()) != null && !line.isEmpty()) {}
                                final byte[] body;
                                if (reqLine != null && reqLine.contains("/large")) body = largePlain;
                                else if (reqLine != null && reqLine.contains("/brotli")) body = brotliWire;
                                else body = smallPlain;
                                final OutputStream out = s.getOutputStream();
                                final String hdr = "HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
                                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                                out.write(body);
                                out.flush();
                            } catch (IOException ignored) {}
                        });
                    } catch (IOException ignored) {
                        break;
                    }
                }
            });
            accept.setDaemon(true);
            accept.start();

            try {
                final File root = temporary.newFolder("sem-test");
                assertTrue(new File(root, "capgo_downloads").mkdirs());
                final Context ctx = mock(Context.class);
                when(ctx.getCacheDir()).thenReturn(root);
                final DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
                doReturn(ctx).when(worker).getApplicationContext();
                doReturn(UUID.randomUUID()).when(worker).getId();
                doReturn(new Data.Builder().putString(DownloadService.VERSION, "1.0.0").putString(DownloadService.ID, "sem").build())
                    .when(worker)
                    .getInputData();
                doReturn(false).when(worker).isStopped();

                final Method once = DownloadService.class.getDeclaredMethod(
                    "downloadAndVerifyOnce",
                    String.class,
                    File.class,
                    File.class,
                    String.class,
                    String.class,
                    CryptoCipher.DecryptionSession.class,
                    boolean.class,
                    String.class,
                    Semaphore.class
                );
                once.setAccessible(true);

                // Permanently hold all permits on decodeSemaphore (simulating saturated Brotli decodes).
                final Semaphore saturated = spy(new Semaphore(2));
                saturated.acquire(2);

                final File largeTarget = new File(root, "large.bin");
                final File smallTarget = new File(root, "small.bin");
                final ExecutorService runners = Executors.newFixedThreadPool(2);
                try {
                    final Future<?> fLarge = runners.submit(() -> {
                        try {
                            once.invoke(
                                worker,
                                "http://127.0.0.1:" + server.getLocalPort() + "/large",
                                largeTarget,
                                null,
                                largeHash,
                                null,
                                new CryptoCipher.DecryptionSession("", ""),
                                false,
                                "large.bin",
                                saturated
                            );
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    });
                    final Future<?> fSmall = runners.submit(() -> {
                        try {
                            once.invoke(
                                worker,
                                "http://127.0.0.1:" + server.getLocalPort() + "/small",
                                smallTarget,
                                null,
                                smallHash,
                                null,
                                new CryptoCipher.DecryptionSession("", ""),
                                false,
                                "small.bin",
                                saturated
                            );
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    });

                    // Both plain downloads must finish without ever waiting on saturated permits.
                    fLarge.get(5, TimeUnit.SECONDS);
                    fSmall.get(5, TimeUnit.SECONDS);
                } finally {
                    runners.shutdownNow();
                }

                assertArrayEquals(largePlain, Files.readAllBytes(largeTarget.toPath()));
                assertArrayEquals(smallPlain, Files.readAllBytes(smallTarget.toPath()));
                verify(saturated, never()).acquire();

                // Brotli file MUST still acquire decodeSemaphore.
                saturated.release(2);
                final File brotliTarget = new File(root, "app.js");
                once.invoke(
                    worker,
                    "http://127.0.0.1:" + server.getLocalPort() + "/brotli",
                    brotliTarget,
                    null,
                    brotliHash,
                    null,
                    new CryptoCipher.DecryptionSession("", ""),
                    true,
                    "app.js.br",
                    saturated
                );
                assertArrayEquals(brotliRaw, Files.readAllBytes(brotliTarget.toPath()));
                verify(saturated).acquire();
            } finally {
                srvPool.shutdownNow();
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. Plain small manifest inline path + checksum + spill-to-disk
    // -------------------------------------------------------------------------

    @Test
    public void plainSmallManifestFilesUseInlinePathVerifyChecksumAndSpillOverLimit() throws Exception {
        DownloadService.setLogger(mock(Logger.class));
        CryptoCipher.setLogger(mock(Logger.class));

        final byte[] smallPlain = patternBytes(512);
        final String smallHash = sha256(smallPlain);
        final byte[] chunkedSmall = patternBytes(8 * 1024);
        final String chunkedSmallHash = sha256(chunkedSmall);
        final byte[] chunkedLarge = patternBytes(DownloadService.MANIFEST_INLINE_MAX_BYTES + 4096);
        final String chunkedLargeHash = sha256(chunkedLarge);

        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            final ExecutorService srvPool = Executors.newCachedThreadPool();
            final Thread accept = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        final Socket sock = server.accept();
                        srvPool.submit(() -> {
                            try (Socket s = sock) {
                                final BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream()));
                                final String reqLine = reader.readLine();
                                String line;
                                while ((line = reader.readLine()) != null && !line.isEmpty()) {}
                                final OutputStream out = s.getOutputStream();
                                if (reqLine != null && reqLine.contains("/small")) {
                                    out.write(
                                        (
                                            "HTTP/1.1 200 OK\r\nContent-Length: " +
                                            smallPlain.length +
                                            "\r\nConnection: close\r\n\r\n"
                                        ).getBytes(StandardCharsets.US_ASCII)
                                    );
                                    out.write(smallPlain);
                                } else if (reqLine != null && reqLine.contains("/chunked-small")) {
                                    // Unknown Content-Length (connection-close delimited) <= inline cap
                                    out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                                    out.write(chunkedSmall);
                                } else {
                                    // Unknown Content-Length > inline cap -> forces spill to disk
                                    out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                                    out.write(chunkedLarge);
                                }
                                out.flush();
                            } catch (IOException ignored) {}
                        });
                    } catch (IOException ignored) {
                        break;
                    }
                }
            });
            accept.setDaemon(true);
            accept.start();

            try {
                final File root = temporary.newFolder("inline-plain-test");
                final Context ctx = mock(Context.class);
                when(ctx.getCacheDir()).thenReturn(root);
                final DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
                doReturn(ctx).when(worker).getApplicationContext();
                doReturn(UUID.randomUUID()).when(worker).getId();
                doReturn(new Data.Builder().putString(DownloadService.VERSION, "1.0.0").putString(DownloadService.ID, "inline").build())
                    .when(worker)
                    .getInputData();
                doReturn(false).when(worker).isStopped();

                final Method once = DownloadService.class.getDeclaredMethod(
                    "downloadAndVerifyOnce",
                    String.class,
                    File.class,
                    File.class,
                    String.class,
                    String.class,
                    CryptoCipher.DecryptionSession.class,
                    boolean.class,
                    String.class,
                    Semaphore.class
                );
                once.setAccessible(true);

                // 1) Small plain HTTP 200 with Content-Length: inline path, byte-exact, no leftover partials.
                final File smallDest = new File(root, "out/small.js");
                once.invoke(
                    worker,
                    "http://127.0.0.1:" + server.getLocalPort() + "/small",
                    smallDest,
                    null,
                    smallHash,
                    null,
                    new CryptoCipher.DecryptionSession("", ""),
                    false,
                    "small.js",
                    new Semaphore(2)
                );
                assertArrayEquals(smallPlain, Files.readAllBytes(smallDest.toPath()));

                // 2) Checksum mismatch on inline plain path rejects and does not write target.
                final File badDest = new File(root, "out/bad.js");
                final InvocationTargetException badEx = assertThrows(InvocationTargetException.class, () ->
                    once.invoke(
                        worker,
                        "http://127.0.0.1:" + server.getLocalPort() + "/small",
                        badDest,
                        null,
                        "f".repeat(64),
                        null,
                        new CryptoCipher.DecryptionSession("", ""),
                        false,
                        "bad.js",
                        new Semaphore(2)
                    )
                );
                assertTrue(badEx.getCause().getMessage().contains("Checksum verification failed"));
                assertFalse(badDest.exists());

                // 3) Unknown-length <= inline cap stays inline and installs byte-exact.
                final File chunkedSmallDest = new File(root, "out/chunked-small.js");
                once.invoke(
                    worker,
                    "http://127.0.0.1:" + server.getLocalPort() + "/chunked-small",
                    chunkedSmallDest,
                    null,
                    chunkedSmallHash,
                    null,
                    new CryptoCipher.DecryptionSession("", ""),
                    false,
                    "chunked-small.js",
                    new Semaphore(2)
                );
                assertArrayEquals(chunkedSmall, Files.readAllBytes(chunkedSmallDest.toPath()));

                // 4) Unknown-length > inline cap spills to disk cleanly and installs byte-exact.
                final File chunkedLargeDest = new File(root, "out/chunked-large.js");
                once.invoke(
                    worker,
                    "http://127.0.0.1:" + server.getLocalPort() + "/chunked-large",
                    chunkedLargeDest,
                    null,
                    chunkedLargeHash,
                    null,
                    new CryptoCipher.DecryptionSession("", ""),
                    false,
                    "chunked-large.js",
                    new Semaphore(2)
                );
                assertArrayEquals(chunkedLarge, Files.readAllBytes(chunkedLargeDest.toPath()));

                // No partial temp files remain in capgo_downloads.
                final File[] leftoverPartials = new File(root, "capgo_downloads").listFiles((dir, name) -> name.startsWith("partial_"));
                assertEquals(0, leftoverPartials == null ? 0 : leftoverPartials.length);
            } finally {
                srvPool.shutdownNow();
            }
        }
    }

    @Test
    public void readInlineOrSpillHandlesZeroExactCapSpillAndMaxBytes() throws Exception {
        // 0-byte response
        final byte[] empty = DownloadService.readInlineOrSpill(
            new ByteArrayInputStream(new byte[0]),
            0,
            -1L,
            () -> false,
            (b, l) -> {
                throw new AssertionError("should not spill empty");
            }
        );
        assertNotNull(empty);
        assertEquals(0, empty.length);

        // Exact MANIFEST_INLINE_MAX_BYTES stays inline (no spill)
        final byte[] exactCap = patternBytes(DownloadService.MANIFEST_INLINE_MAX_BYTES);
        final byte[] exactResult = DownloadService.readInlineOrSpill(
            new ByteArrayInputStream(exactCap),
            exactCap.length,
            -1L,
            () -> false,
            (b, l) -> {
                throw new AssertionError("should not spill at exact cap");
            }
        );
        assertArrayEquals(exactCap, exactResult);

        // MANIFEST_INLINE_MAX_BYTES + 1 spills with exact bytes and matching digest
        final byte[] overCap = patternBytes(DownloadService.MANIFEST_INLINE_MAX_BYTES + 1);
        final File spillFile = new File(temporary.newFolder("spill"), "over.tmp");
        final MessageDigest[] digestHolder = new MessageDigest[1];
        final byte[] spilled = DownloadService.readInlineOrSpill(
            new ByteArrayInputStream(overCap),
            -1L,
            -1L,
            () -> false,
            (b, l) -> {
                digestHolder[0] = CryptoCipher.acquireSha256();
                return new DownloadService.SpillTarget(spillFile, digestHolder[0]);
            }
        );
        assertNull(spilled);
        assertArrayEquals(overCap, Files.readAllBytes(spillFile.toPath()));
        assertEquals(sha256(overCap), CryptoCipher.digestToHex(digestHolder[0]));

        // maxBytes enforcement rejects oversized stream before spill
        final byte[] tooLarge = patternBytes(2048);
        final IOException maxErr = assertThrows(IOException.class, () ->
            DownloadService.readInlineOrSpill(
                new ByteArrayInputStream(tooLarge),
                -1L,
                1024L,
                () -> false,
                (b, l) -> {
                    throw new AssertionError("should fail maxBytes before spill");
                }
            )
        );
        assertTrue(maxErr.getMessage().contains("exceeds maximum uncompressed size"));
    }

    @Test
    public void chunkedPlainSpillFailureResumesFromSpilledOffsetAndLeavesNoFreshOrphans() throws Exception {
        DownloadService.setLogger(mock(Logger.class));
        CryptoCipher.setLogger(mock(Logger.class));

        final int totalSize = 600 * 1024;
        final int cutOffset = 400 * 1024; // > MANIFEST_INLINE_MAX_BYTES (256 KiB), so response spills before failing
        final byte[] payload = patternBytes(totalSize);
        final String expectedHash = sha256(payload);
        final java.util.List<Integer> rangeOffsets = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            final ExecutorService srvPool = Executors.newCachedThreadPool();
            final Thread accept = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        final Socket sock = server.accept();
                        srvPool.submit(() -> {
                            try (Socket s = sock) {
                                final BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream()));
                                final String reqLine = reader.readLine();
                                int offset = 0;
                                String line;
                                while ((line = reader.readLine()) != null && !line.isEmpty()) {
                                    if (line.regionMatches(true, 0, "Range: bytes=", 0, 13)) {
                                        final String rangeVal = line.substring(13).trim();
                                        final int dash = rangeVal.indexOf('-');
                                        if (dash > 0) {
                                            offset = Integer.parseInt(rangeVal.substring(0, dash));
                                        }
                                    }
                                }
                                final boolean testMaxBytes = reqLine != null && reqLine.contains("/oversize");
                                if (!testMaxBytes) {
                                    rangeOffsets.add(offset);
                                }
                                final OutputStream out = s.getOutputStream();
                                if (testMaxBytes) {
                                    out.write(
                                        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".getBytes(
                                            StandardCharsets.US_ASCII
                                        )
                                    );
                                    final int chunkSize = 32 * 1024;
                                    int sent = 0;
                                    while (sent < totalSize) {
                                        final int len = Math.min(chunkSize, totalSize - sent);
                                        out.write((Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                                        out.write(payload, sent, len);
                                        out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                                        sent += len;
                                    }
                                    out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                                    out.flush();
                                } else if (offset == 0) {
                                    // Chunked transfer with unknown Content-Length cut mid-stream after spilling to disk.
                                    out.write(
                                        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".getBytes(
                                            StandardCharsets.US_ASCII
                                        )
                                    );
                                    final int chunkSize = 32 * 1024;
                                    int sent = 0;
                                    while (sent < cutOffset) {
                                        final int len = Math.min(chunkSize, cutOffset - sent);
                                        out.write((Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                                        out.write(payload, sent, len);
                                        out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                                        sent += len;
                                    }
                                    // Abrupt close without terminating 0\r\n\r\n chunk triggers IOException after spill.
                                    out.flush();
                                } else {
                                    final int remaining = payload.length - offset;
                                    final String hdr =
                                        "HTTP/1.1 206 Partial Content\r\n" +
                                        "Content-Range: bytes " +
                                        offset +
                                        "-" +
                                        (payload.length - 1) +
                                        "/" +
                                        payload.length +
                                        "\r\n" +
                                        "Content-Length: " +
                                        remaining +
                                        "\r\nConnection: close\r\n\r\n";
                                    out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                                    out.write(payload, offset, remaining);
                                    out.flush();
                                }
                            } catch (IOException ignored) {}
                        });
                    } catch (IOException ignored) {
                        break;
                    }
                }
            });
            accept.setDaemon(true);
            accept.start();

            try {
                final File root = temporary.newFolder("spill-resume-test");
                final File cacheDir = new File(root, "capgo_downloads");
                assertTrue(cacheDir.mkdirs());
                assertTrue(new File(root, "out").mkdirs());
                final Context ctx = mock(Context.class);
                when(ctx.getCacheDir()).thenReturn(root);
                final DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
                doReturn(ctx).when(worker).getApplicationContext();
                doReturn(UUID.randomUUID()).when(worker).getId();
                doReturn(
                    new Data.Builder().putString(DownloadService.VERSION, "1.0.0").putString(DownloadService.ID, "spill-resume").build()
                )
                    .when(worker)
                    .getInputData();
                doReturn(false).when(worker).isStopped();

                final Method download = DownloadService.class.getDeclaredMethod(
                    "downloadAndVerify",
                    String.class,
                    File.class,
                    File.class,
                    String.class,
                    String.class,
                    CryptoCipher.DecryptionSession.class,
                    boolean.class,
                    String.class
                );
                download.setAccessible(true);

                // 1) Mid-stream drop after spilling past 256 KiB must resume from cutOffset (not byte 0) with 0 .fresh- orphans.
                final File target = new File(root, "out/app.js");
                download.invoke(
                    worker,
                    "http://127.0.0.1:" + server.getLocalPort() + "/app.js",
                    target,
                    null,
                    expectedHash,
                    null,
                    new CryptoCipher.DecryptionSession("", ""),
                    false,
                    "app.js"
                );

                assertArrayEquals(payload, Files.readAllBytes(target.toPath()));
                assertEquals("Retry must resume from exact spilled offset", Arrays.asList(0, cutOffset), rangeOffsets);
                File[] orphans = cacheDir.listFiles((dir, name) -> name.contains(".fresh-") || name.startsWith("partial_"));
                assertEquals("No .fresh- or partial_ files may remain after resumed install", 0, orphans == null ? 0 : orphans.length);

                // 2) Exceeding maxBytes after spilling must delete the spilled .fresh- file (0 orphans).
                final Method onceWithMax = DownloadService.class.getDeclaredMethod(
                    "downloadAndVerifyOnce",
                    String.class,
                    File.class,
                    File.class,
                    String.class,
                    String.class,
                    CryptoCipher.DecryptionSession.class,
                    boolean.class,
                    String.class,
                    Semaphore.class,
                    long.class,
                    java.util.function.BooleanSupplier.class
                );
                onceWithMax.setAccessible(true);
                final File oversizeTarget = new File(root, "out/oversize.js");
                final InvocationTargetException ex = assertThrows(InvocationTargetException.class, () ->
                    onceWithMax.invoke(
                        worker,
                        "http://127.0.0.1:" + server.getLocalPort() + "/oversize",
                        oversizeTarget,
                        null,
                        expectedHash,
                        null,
                        new CryptoCipher.DecryptionSession("", ""),
                        false,
                        "oversize.js",
                        new Semaphore(2),
                        350L * 1024L,
                        (java.util.function.BooleanSupplier) () -> false
                    )
                );
                assertTrue(ex.getCause().getMessage().contains("exceeds maximum uncompressed size"));
                assertFalse(oversizeTarget.exists());
                orphans = cacheDir.listFiles((dir, name) -> name.contains(".fresh-") || name.startsWith("partial_"));
                assertEquals(
                    "No .fresh- or partial_ files may leak on post-spill maxBytes failure",
                    0,
                    orphans == null ? 0 : orphans.length
                );
            } finally {
                srvPool.shutdownNow();
            }
        }
    }
}
