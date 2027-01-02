package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.app.Activity;
import android.content.SharedPreferences;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentMatchers;

public class InlineSha256DeltaCacheTest {

    private Path tempRoot;
    private Path docsDir;
    private File filesDir;
    private File cacheDir;
    private CapgoUpdater updater;

    @Before
    public void setUp() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        tempRoot = Files.createTempDirectory("capgo-inline-sha256-test");
        docsDir = tempRoot.resolve("docs");
        filesDir = tempRoot.resolve("files").toFile();
        cacheDir = tempRoot.resolve("cache").toFile();
        Files.createDirectories(docsDir);
        assertTrue(filesDir.mkdirs());
        assertTrue(cacheDir.mkdirs());

        final Activity activity = mock(Activity.class);
        when(activity.getFilesDir()).thenReturn(filesDir);
        when(activity.getCacheDir()).thenReturn(cacheDir);

        updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {}

            @Override
            public void notifyDownload(String id, int percent) {}
        };
        updater.documentsDir = docsDir.toFile();
        updater.activity = activity;
    }

    @After
    public void tearDown() throws IOException {
        if (updater != null) {
            updater.shutdown(false);
        }
        if (tempRoot != null && Files.exists(tempRoot)) {
            // The updater can finish deleting a trash entry between directory enumeration and stat.
            Files.walkFileTree(
                tempRoot,
                new SimpleFileVisitor<Path>() {
                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                        if (error instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
                        throw error;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        Files.deleteIfExists(file);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                        if (error != null) throw error;
                        Files.deleteIfExists(dir);
                        return FileVisitResult.CONTINUE;
                    }
                }
            );
        }
    }

    private static void addEntry(ZipOutputStream zos, String name, byte[] data, int method) throws IOException {
        final ZipEntry entry = new ZipEntry(name);
        entry.setMethod(method);
        if (method == ZipEntry.STORED) {
            final CRC32 crc = new CRC32();
            crc.update(data);
            entry.setSize(data.length);
            entry.setCompressedSize(data.length);
            entry.setCrc(crc.getValue());
        }
        zos.putNextEntry(entry);
        if (data.length > 0) {
            zos.write(data);
        }
        zos.closeEntry();
    }

    private static String flattenAssets(CapgoUpdater updater, File extractedDir, File bundleDir) throws Exception {
        final Method flatten = CapgoUpdater.class.getDeclaredMethod("flattenAssets", File.class, File.class);
        flatten.setAccessible(true);
        return (String) flatten.invoke(updater, extractedDir, bundleDir);
    }

    @Test
    public void inlineSha256MatchesExactFileHashesForParallelZipAndFlattenedRoot() throws Exception {
        final File zip = tempRoot.resolve("parallel-nested.zip").toFile();
        // Larger than ParallelZip's 64 KiB minimum worker buffer so parallel hashing spans several updates.
        final byte[] multiChunk = new byte[100_000];
        new Random(42).nextBytes(multiChunk);

        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip))) {
            addEntry(zos, "bundle-root/index.html", "<html>root</html>".getBytes(StandardCharsets.UTF_8), ZipEntry.DEFLATED);
            addEntry(zos, "bundle-root/empty-stored.txt", new byte[0], ZipEntry.STORED);
            addEntry(zos, "bundle-root/empty-deflated.txt", new byte[0], ZipEntry.DEFLATED);
            addEntry(zos, "bundle-root/stored-multi.bin", multiChunk, ZipEntry.STORED);
            addEntry(zos, "bundle-root/deflated-multi.bin", multiChunk, ZipEntry.DEFLATED);
            for (int i = 0; i < 32; i++) {
                final byte[] body = ("chunk-file-" + i + "-" + "x".repeat(i * 17)).getBytes(StandardCharsets.UTF_8);
                final int method = i % 2 == 0 ? ZipEntry.DEFLATED : ZipEntry.STORED;
                addEntry(zos, "bundle-root/assets/f" + i + ".js", body, method);
            }
        }

        final Map<String, String> extractedHashes = new ConcurrentHashMap<>();
        // Entries above 64 KiB force multi-chunk hashing across both STORED and DEFLATED entries.
        final File extractedDir = updater.unzip("parallel-id", zip, "tmp_parallel", 4096, () -> false, extractedHashes);
        assertEquals(37, extractedHashes.size());

        final File bundleDir = CapgoUpdater.resolveBundleDirectory(docsDir.toFile(), "parallel-id");
        final String flattenedPrefix = flattenAssets(updater, extractedDir, bundleDir);
        assertEquals("bundle-root", flattenedPrefix);

        final Map<String, String> remapped = CapgoUpdater.remapFlattenedHashes(extractedHashes, flattenedPrefix);
        assertNotNull(remapped);
        assertEquals(37, remapped.size());
        assertTrue(remapped.containsKey("index.html"));
        assertTrue(remapped.containsKey("empty-stored.txt"));
        assertTrue(remapped.containsKey("empty-deflated.txt"));
        assertTrue(remapped.containsKey("stored-multi.bin"));
        assertTrue(remapped.containsKey("deflated-multi.bin"));
        assertFalse(remapped.containsKey("bundle-root/index.html"));

        for (Map.Entry<String, String> entry : remapped.entrySet()) {
            final File onDisk = new File(bundleDir, entry.getKey());
            assertTrue("Missing extracted file: " + entry.getKey(), onDisk.isFile());
            assertEquals("Hash mismatch for " + entry.getKey(), CryptoCipher.calcChecksum(onDisk), entry.getValue());
        }

        final Map<String, String> mixedRoots = new HashMap<>();
        mixedRoots.put("Root/index.html", "aaa");
        mixedRoots.put("root/app.js", "bbb");
        assertNull(CapgoUpdater.remapFlattenedHashes(mixedRoots, "Root"));
        final Map<String, String> sameRoot = new HashMap<>();
        sameRoot.put("Root/index.html", "aaa");
        sameRoot.put("Root/app.js", "bbb");
        final Map<String, String> sameRootRemapped = CapgoUpdater.remapFlattenedHashes(sameRoot, "Root");
        assertNotNull(sameRootRemapped);
        assertEquals(2, sameRootRemapped.size());
        final Map<String, String> finderZip = new HashMap<>();
        finderZip.put("dist/index.html", "aaa");
        finderZip.put("dist/app.js", "bbb");
        finderZip.put("__MACOSX/dist/._index.html", "ccc");
        finderZip.put(".DS_Store", "ddd");
        finderZip.put("dist/.DS_Store", "eee");
        final Map<String, String> finderRemapped = CapgoUpdater.remapFlattenedHashes(finderZip, "dist");
        assertNotNull(finderRemapped);
        assertEquals(2, finderRemapped.size());
        assertEquals("aaa", finderRemapped.get("index.html"));
        assertEquals("bbb", finderRemapped.get("app.js"));
        final Map<String, String> macosxAlias = new HashMap<>();
        macosxAlias.put("__macosxApp/index.html", "aaa");
        macosxAlias.put("__MACOSXApp/app.js", "bbb");
        assertNull(CapgoUpdater.remapFlattenedHashes(macosxAlias, "__macosxApp"));
        final Map<String, String> nestedMacosxAlias = new HashMap<>();
        nestedMacosxAlias.put("dist/index.html", "aaa");
        nestedMacosxAlias.put("dist/__macosxA/app.js", "bbb");
        nestedMacosxAlias.put("dist/__MACOSXA/other.js", "ccc");
        assertNull(CapgoUpdater.remapFlattenedHashes(nestedMacosxAlias, "dist"));

        updater.cacheBundleFiles("parallel-id", remapped);
        final File downloadsDir = new File(cacheDir, "capgo_downloads");
        for (Map.Entry<String, String> entry : remapped.entrySet()) {
            final File onDisk = new File(bundleDir, entry.getKey());
            final File cached = new File(downloadsDir, entry.getValue() + "_" + onDisk.getName());
            assertTrue("Missing delta cache file for " + entry.getKey(), cached.isFile());
        }
    }

    @Test
    public void finderSidecarsPreserveHashesUnlessAParentAliasesAKeptDirectory() {
        final Map<String, String> archive = new HashMap<>();
        for (int i = 0; i < 8000; i++) {
            archive.put("dist/assets/group/f" + i + ".js", "hash" + i);
            archive.put("dist/assets/group/._f" + i + ".js", "metadata");
        }
        archive.put("dist/Other/.DS_Store", "metadata");
        archive.put("dist/other/.DS_Store", "metadata");
        final Map<String, String> remapped = CapgoUpdater.remapFlattenedHashes(archive, "dist");
        assertNotNull(remapped);
        assertEquals(8000, remapped.size());
        for (int i = 0; i < 8000; i++) {
            assertEquals("hash" + i, remapped.get("assets/group/f" + i + ".js"));
        }
        archive.put("dist/assets/Group/.DS_Store", "metadata");
        assertNull(CapgoUpdater.remapFlattenedHashes(archive, "dist"));
    }

    @Test
    public void inlineSha256MatchesExactFileHashesForSequentialZipInputStream() throws Exception {
        final File zip = tempRoot.resolve("small-seq.zip").toFile();
        final byte[] multiChunk = new byte[20_000];
        new Random(99).nextBytes(multiChunk);

        // < 32 entries triggers the sequential ZipInputStream path in CapgoUpdater.unzip.
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip))) {
            addEntry(zos, "index.html", "<html>seq</html>".getBytes(StandardCharsets.UTF_8), ZipEntry.DEFLATED);
            addEntry(zos, "zero.bin", new byte[0], ZipEntry.STORED);
            addEntry(zos, "zero-def.bin", new byte[0], ZipEntry.DEFLATED);
            addEntry(zos, "assets/large-stored.bin", multiChunk, ZipEntry.STORED);
            addEntry(zos, "assets/large-deflated.bin", multiChunk, ZipEntry.DEFLATED);
        }

        final Map<String, String> extractedHashes = new ConcurrentHashMap<>();
        final File extractedDir = updater.unzip("seq-id", zip, "tmp_seq", 4096, () -> false, extractedHashes);
        assertEquals(5, extractedHashes.size());

        final File bundleDir = CapgoUpdater.resolveBundleDirectory(docsDir.toFile(), "seq-id");
        final String flattenedPrefix = flattenAssets(updater, extractedDir, bundleDir);
        assertNull(flattenedPrefix);

        for (Map.Entry<String, String> entry : extractedHashes.entrySet()) {
            final File onDisk = new File(bundleDir, entry.getKey());
            assertEquals(CryptoCipher.calcChecksum(onDisk), entry.getValue());
        }
    }

    @Test
    public void precomputedCacheSkipsBuiltinPreservesExistingAndAvoidsRehashing() throws Exception {
        final String id = "precomputed-bundle";
        final File bundleDir = CapgoUpdater.resolveBundleDirectory(docsDir.toFile(), id);
        assertTrue(bundleDir.mkdirs());

        final byte[] sharedBytes = "<html>shared builtin</html>".getBytes(StandardCharsets.UTF_8);
        final File sharedFile = new File(bundleDir, "index.html");
        Files.write(sharedFile.toPath(), sharedBytes);
        final String sharedHash = CryptoCipher.calcChecksum(sharedFile);

        final File builtinPublic = new File(filesDir, "public");
        assertTrue(builtinPublic.mkdirs());
        Files.write(new File(builtinPublic, "index.html").toPath(), sharedBytes);

        final File appFile = new File(bundleDir, "app.js");
        Files.write(appFile.toPath(), "console.log('new');".getBytes(StandardCharsets.UTF_8));
        final String distinctPrecomputedHash = "1".repeat(64);

        final File existingFile = new File(bundleDir, "existing.js");
        Files.write(existingFile.toPath(), "new-body-must-not-overwrite".getBytes(StandardCharsets.UTF_8));
        final String existingHash = "2".repeat(64);
        final File downloadsDir = new File(cacheDir, "capgo_downloads");
        assertTrue(downloadsDir.mkdirs());
        final File preExistingCacheEntry = new File(downloadsDir, existingHash + "_existing.js");
        Files.write(preExistingCacheEntry.toPath(), "sentinel-existing-cache".getBytes(StandardCharsets.UTF_8));

        final File hiddenFile = new File(bundleDir, ".hidden");
        Files.write(hiddenFile.toPath(), "secret".getBytes(StandardCharsets.UTF_8));
        final String hiddenHash = "3".repeat(64);

        final File symlinkFile = new File(bundleDir, "link.js");
        Files.createSymbolicLink(symlinkFile.toPath(), appFile.toPath());
        final String symlinkHash = "4".repeat(64);

        final Map<String, String> precomputed = new HashMap<>();
        precomputed.put("index.html", sharedHash);
        precomputed.put("app.js", distinctPrecomputedHash);
        precomputed.put("existing.js", existingHash);
        precomputed.put(".hidden", hiddenHash);
        precomputed.put("link.js", symlinkHash);

        updater.cacheBundleFiles(id, precomputed);

        assertFalse("Builtin-matching file must be skipped", new File(downloadsDir, sharedHash + "_index.html").exists());
        assertTrue(
            "Precomputed hash must be used without rehashing disk",
            new File(downloadsDir, distinctPrecomputedHash + "_app.js").isFile()
        );
        assertFalse(
            "Disk re-hash entry must not be created when precomputed hash is provided",
            new File(downloadsDir, CryptoCipher.calcChecksum(appFile) + "_app.js").exists()
        );
        assertEquals(
            "Existing cache entry must not be overwritten",
            "sentinel-existing-cache",
            Files.readString(preExistingCacheEntry.toPath())
        );
        assertFalse("Hidden files must be skipped", new File(downloadsDir, hiddenHash + "_.hidden").exists());
        final String[] cachedNames = downloadsDir.list();
        assertNotNull(cachedNames);
        for (final String cachedName : cachedNames) {
            assertFalse("Symlinks must not be cached under any name: " + cachedName, cachedName.startsWith(symlinkHash + "_"));
        }
    }

    @Test
    public void failedUnzipClearsHashesAndLeavesZeroCachedFiles() throws Exception {
        // Valid 2-file archive (< 32 entries -> sequential ZipInputStream) where entry 1 finishes
        // and records a hash before entry 2 breaches maxUnzipBytes mid-stream.
        final File zip = tempRoot.resolve("oversized-second-entry.zip").toFile();
        final byte[] firstEntry = "a".repeat(100).getBytes(StandardCharsets.UTF_8);
        final byte[] secondEntry = "b".repeat(500).getBytes(StandardCharsets.UTF_8);
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip))) {
            addEntry(zos, "first.js", firstEntry, ZipEntry.DEFLATED);
            addEntry(zos, "second.js", secondEntry, ZipEntry.DEFLATED);
        }

        final AtomicInteger insertedCount = new AtomicInteger();
        final Map<String, String> extractedHashes = new ConcurrentHashMap<>() {
            @Override
            public String put(String key, String value) {
                insertedCount.incrementAndGet();
                return super.put(key, value);
            }
        };

        boolean threw = false;
        try {
            updater.unzip("failed-id", zip, "tmp_failed", 4096, 250L, 10, extractedHashes);
        } catch (IOException expected) {
            threw = true;
        }
        assertTrue("Second entry exceeding maxUnzipBytes must fail extraction", threw);
        assertEquals("Entry 1 must have recorded its inline hash before entry 2 failed", 1, insertedCount.get());
        assertTrue("Failure cleanup must clear previously recorded inline hashes", extractedHashes.isEmpty());
        assertFalse("Temp extraction directory must be removed on failure", new File(docsDir.toFile(), "tmp_failed").exists());
        final File downloadsDir = new File(cacheDir, "capgo_downloads");
        final String[] cached = downloadsDir.list();
        assertTrue("Failed unzip must leave zero cached files", cached == null || cached.length == 0);
    }

    @Test
    public void caseCollisionArchiveInvalidatesInlineHashesAndCachesFinalOnDiskDigest() throws Exception {
        for (int extraFiles : new int[] { 0, 32 }) {
            final File zip = tempRoot.resolve("case-collision-" + extraFiles + ".zip").toFile();
            final byte[] firstBytes = ("first-version-" + extraFiles).getBytes(StandardCharsets.UTF_8);
            final byte[] secondBytes = ("second-version-" + extraFiles).getBytes(StandardCharsets.UTF_8);
            final String firstHash = CryptoCipher.sha256Hex(firstBytes, 0, firstBytes.length);
            final String secondHash = CryptoCipher.sha256Hex(secondBytes, 0, secondBytes.length);

            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip))) {
                addEntry(zos, "index.html", ("<html>case-" + extraFiles + "</html>").getBytes(StandardCharsets.UTF_8), ZipEntry.DEFLATED);
                addEntry(zos, "Foo.js", firstBytes, ZipEntry.DEFLATED);
                addEntry(zos, "foo.js", secondBytes, ZipEntry.DEFLATED);
                for (int i = 0; i < extraFiles; i++) {
                    addEntry(zos, "assets/extra-" + i + ".js", ("extra-" + i).getBytes(StandardCharsets.UTF_8), ZipEntry.DEFLATED);
                }
            }

            final String id = "case-" + extraFiles;
            final Map<String, String> extractedHashes = new ConcurrentHashMap<>();
            final File extractedDir = updater.unzip(id, zip, "tmp_case_" + extraFiles, 4096, () -> false, extractedHashes);
            assertTrue("Case-colliding archive must clear inline hashes (extraFiles=" + extraFiles + ")", extractedHashes.isEmpty());

            final File bundleDir = CapgoUpdater.resolveBundleDirectory(docsDir.toFile(), id);
            flattenAssets(updater, extractedDir, bundleDir);

            // Empty map falls back to null -> disk-scan hashing in finishDownload.
            updater.cacheBundleFiles(id, null);

            final File downloadsDir = new File(cacheDir, "capgo_downloads");
            final File[] onDisk = bundleDir.listFiles((dir, name) -> name.equalsIgnoreCase("foo.js"));
            assertNotNull(onDisk);
            assertTrue(onDisk.length >= 1);
            for (File diskFile : onDisk) {
                final String diskHash = CryptoCipher.calcChecksum(diskFile);
                final File cached = new File(downloadsDir, diskHash + "_" + diskFile.getName());
                assertTrue("Expected cache entry matching on-disk digest for " + diskFile.getName(), cached.isFile());
                assertEquals(diskHash, CryptoCipher.calcChecksum(cached));
            }
            if (onDisk.length == 1) {
                assertFalse("Must not cache overwritten first digest under Foo.js", new File(downloadsDir, firstHash + "_Foo.js").exists());
                assertFalse("Must not cache overwritten first digest under foo.js", new File(downloadsDir, firstHash + "_foo.js").exists());
                assertTrue(
                    "Final overwritten bytes must be cached under secondHash",
                    new File(downloadsDir, secondHash + "_Foo.js").isFile() || new File(downloadsDir, secondHash + "_foo.js").isFile()
                );
            }
        }
    }

    private static SharedPreferences mockInMemoryPrefs() {
        final Map<String, Object> values = new ConcurrentHashMap<>();
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(prefs.edit()).thenReturn(editor);
        when(prefs.getString(ArgumentMatchers.anyString(), ArgumentMatchers.any())).thenAnswer((inv) -> {
            final Object val = values.get(inv.getArgument(0));
            return val instanceof String ? (String) val : inv.getArgument(1);
        });
        when(prefs.getLong(ArgumentMatchers.anyString(), ArgumentMatchers.anyLong())).thenAnswer((inv) -> {
            final Object val = values.get(inv.getArgument(0));
            return val instanceof Long ? (Long) val : inv.getArgument(1);
        });
        when(prefs.contains(ArgumentMatchers.anyString())).thenAnswer((inv) -> values.containsKey(inv.getArgument(0)));
        when(editor.putString(ArgumentMatchers.anyString(), ArgumentMatchers.any())).thenAnswer((inv) -> {
            final String key = inv.getArgument(0);
            final String val = inv.getArgument(1);
            if (val == null) {
                values.remove(key);
            } else {
                values.put(key, val);
            }
            return editor;
        });
        when(editor.putLong(ArgumentMatchers.anyString(), ArgumentMatchers.anyLong())).thenAnswer((inv) -> {
            values.put(inv.getArgument(0), inv.getArgument(1));
            return editor;
        });
        when(editor.remove(ArgumentMatchers.anyString())).thenAnswer((inv) -> {
            values.remove(inv.getArgument(0));
            return editor;
        });
        when(editor.commit()).thenReturn(true);
        return prefs;
    }

    @Test
    public void finishDownloadSchedulesDeltaCacheWithInlineHashesAndSkipsOnFailure() throws Exception {
        final CountDownLatch cacheFinished = new CountDownLatch(1);
        final AtomicInteger asyncScheduleCount = new AtomicInteger();
        final AtomicReference<Map<String, String>> scheduledHashes = new AtomicReference<>();

        final SharedPreferences prefs = mockInMemoryPrefs();
        final CapgoUpdater finalizingUpdater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {}

            @Override
            public void sendStats(String action, String versionName) {}

            @Override
            public void notifyDownload(String id, int percent) {}

            @Override
            public void notifyListeners(String eventName, Map<String, Object> ret) {}

            @Override
            void cacheBundleFilesAsync(final String id, final Map<String, String> precomputedHashes) {
                asyncScheduleCount.incrementAndGet();
                scheduledHashes.set(precomputedHashes);
                super.cacheBundleFilesAsync(id, precomputedHashes);
            }

            @Override
            void cacheBundleFiles(final String id, final Map<String, String> precomputedHashes) {
                try {
                    super.cacheBundleFiles(id, precomputedHashes);
                } finally {
                    cacheFinished.countDown();
                }
            }
        };
        finalizingUpdater.documentsDir = docsDir.toFile();
        finalizingUpdater.activity = updater.activity;
        finalizingUpdater.prefs = prefs;
        finalizingUpdater.editor = prefs.edit();

        try {
            // 1. Failing finalization (bad checksum) must never schedule delta caching.
            final File badZip = new File(docsDir.toFile(), "bad-archive.zip");
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(badZip))) {
                addEntry(zos, "index.html", "<html>bad</html>".getBytes(StandardCharsets.UTF_8), ZipEntry.DEFLATED);
            }
            assertFalse(finalizingUpdater.finishDownload("bad1234567", "bad-archive.zip", "1.0.0", "", "0".repeat(64), false, false));
            assertEquals("Failed finalization must not schedule delta caching", 0, asyncScheduleCount.get());

            // 2. Successful finalization of a nested-root ZIP schedules delta caching with flattened inline hashes.
            final File goodZip = new File(docsDir.toFile(), "good-archive.zip");
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(goodZip))) {
                addEntry(zos, "bundle-root/index.html", "<html>finalized</html>".getBytes(StandardCharsets.UTF_8), ZipEntry.DEFLATED);
                addEntry(zos, "bundle-root/assets/app.js", "console.log('finalized');".getBytes(StandardCharsets.UTF_8), ZipEntry.STORED);
            }
            final String zipChecksum = CryptoCipher.calcChecksum(goodZip);
            final String bundleId = "fin1234567";
            assertTrue(finalizingUpdater.finishDownload(bundleId, "good-archive.zip", "1.0.1", "", zipChecksum, false, false));
            assertEquals("Successful finalization must schedule delta caching once", 1, asyncScheduleCount.get());
            assertTrue("Background delta cache population must complete", cacheFinished.await(5, TimeUnit.SECONDS));

            final Map<String, String> hashes = scheduledHashes.get();
            assertNotNull("finishDownload must pass inline hashes to cacheBundleFilesAsync", hashes);
            assertEquals(2, hashes.size());
            assertTrue(hashes.containsKey("index.html"));
            assertTrue(hashes.containsKey("assets/app.js"));
            assertFalse(hashes.containsKey("bundle-root/index.html"));

            final File bundleDir = CapgoUpdater.resolveBundleDirectory(docsDir.toFile(), bundleId);
            final File downloadsDir = new File(cacheDir, "capgo_downloads");
            for (Map.Entry<String, String> entry : hashes.entrySet()) {
                final File onDisk = new File(bundleDir, entry.getKey());
                final String actualHash = CryptoCipher.calcChecksum(onDisk);
                assertEquals(actualHash, entry.getValue());
                assertTrue(
                    "Expected background delta cache file for " + entry.getKey(),
                    new File(downloadsDir, actualHash + "_" + onDisk.getName()).isFile()
                );
            }
        } finally {
            finalizingUpdater.shutdown(false);
        }
    }

    @Test
    public void finishDownloadSurvivesDeltaCacheOutOfMemoryError() throws Exception {
        final AtomicBoolean cacheAttempted = new AtomicBoolean(false);
        final AtomicBoolean notified100 = new AtomicBoolean(false);
        final AtomicBoolean emittedUpdateAvailable = new AtomicBoolean(false);

        final SharedPreferences prefs = mockInMemoryPrefs();
        final CapgoUpdater oomUpdater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {}

            @Override
            public void sendStats(String action, String versionName) {}

            @Override
            public void notifyDownload(String id, int percent) {
                if (percent == 100) {
                    notified100.set(true);
                }
            }

            @Override
            public void notifyListeners(String eventName, Map<String, Object> ret) {
                if ("updateAvailable".equals(eventName)) {
                    emittedUpdateAvailable.set(true);
                }
            }

            @Override
            void cacheBundleFilesAsync(final String id, final Map<String, String> precomputedHashes) {
                cacheAttempted.set(true);
                throw new OutOfMemoryError("unable to create native thread");
            }
        };
        oomUpdater.documentsDir = docsDir.toFile();
        oomUpdater.activity = updater.activity;
        oomUpdater.prefs = prefs;
        oomUpdater.editor = prefs.edit();
        oomUpdater.directUpdate = false;

        try {
            final File zip = new File(docsDir.toFile(), "oom-archive.zip");
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip))) {
                addEntry(zos, "index.html", "<html>oom-safe</html>".getBytes(StandardCharsets.UTF_8), ZipEntry.DEFLATED);
            }
            final String zipChecksum = CryptoCipher.calcChecksum(zip);
            final String bundleId = "oom1234567";

            assertTrue(
                "finishDownload must succeed even if delta-cache scheduling throws OutOfMemoryError",
                oomUpdater.finishDownload(bundleId, "oom-archive.zip", "1.0.2", "", zipChecksum, true, false)
            );
            assertTrue("Delta cache scheduling hook must have been invoked", cacheAttempted.get());
            assertFalse("Downloaded ZIP must still be removed after publication", zip.exists());

            final File bundleDir = CapgoUpdater.resolveBundleDirectory(docsDir.toFile(), bundleId);
            assertTrue("Published bundle files must remain intact", new File(bundleDir, "index.html").isFile());
            assertEquals("Published bundle must remain PENDING", BundleStatus.PENDING, oomUpdater.getBundleInfo(bundleId).getStatus());
            assertTrue("Completion 100% progress notification must still run", notified100.get());
            assertTrue("updateAvailable notification must still run", emittedUpdateAvailable.get());
            final BundleInfo nextBundle = oomUpdater.getNextBundle();
            assertNotNull("Next-bundle dispatch must still set next bundle", nextBundle);
            assertEquals(bundleId, nextBundle.getId());
        } finally {
            oomUpdater.shutdown(false);
        }
    }

    @Test
    public void parallelFallbackCachesLargeBundleWithoutPrecomputedHashes() throws Exception {
        final String id = "fallback-parallel-bundle";
        final File bundleDir = CapgoUpdater.resolveBundleDirectory(docsDir.toFile(), id);
        final File assetsDir = new File(bundleDir, "assets");
        assertTrue(assetsDir.mkdirs());

        final Map<String, String> expectedHashes = new HashMap<>();
        for (int i = 0; i < 48; i++) {
            final File file = new File(assetsDir, "mod-" + i + ".js");
            Files.write(file.toPath(), ("module-" + i + "-payload").getBytes(StandardCharsets.UTF_8));
            expectedHashes.put(file.getName(), CryptoCipher.calcChecksum(file));
        }

        updater.cacheBundleFiles(id);

        final File downloadsDir = new File(cacheDir, "capgo_downloads");
        for (Map.Entry<String, String> entry : expectedHashes.entrySet()) {
            assertTrue(
                "Missing fallback-cached file " + entry.getKey(),
                new File(downloadsDir, entry.getValue() + "_" + entry.getKey()).isFile()
            );
        }
    }

    @Test
    public void cacheBundleFilesAsyncDoesNotHeadOfLineBlockIoExecutor() throws Exception {
        final CountDownLatch cacheStarted = new CountDownLatch(1);
        final CountDownLatch releaseCache = new CountDownLatch(1);
        final CountDownLatch cacheFinished = new CountDownLatch(1);
        final CountDownLatch ioCompleted = new CountDownLatch(1);
        final AtomicBoolean ioRanWhileCacheBlocked = new AtomicBoolean(false);

        final CapgoUpdater blockingUpdater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            void cacheBundleFiles(final String id, final Map<String, String> precomputedHashes) {
                cacheStarted.countDown();
                try {
                    // Stay blocked until the test releases; a timed wait can return while the latch is still held.
                    releaseCache.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    cacheFinished.countDown();
                }
            }
        };
        try {
            final Field ioField = CapgoUpdater.class.getDeclaredField("io");
            ioField.setAccessible(true);
            final ExecutorService ioExecutor = (ExecutorService) ioField.get(blockingUpdater);

            blockingUpdater.cacheBundleFilesAsync("blocked-bundle", new HashMap<>());
            assertTrue("cacheBundleFilesAsync must start on background executor", cacheStarted.await(5, TimeUnit.SECONDS));

            // Submit a task onto the single-threaded io executor while cacheBundleFiles is blocked.
            ioExecutor.execute(() -> {
                ioRanWhileCacheBlocked.set(cacheFinished.getCount() > 0);
                ioCompleted.countDown();
            });

            assertTrue("io executor must not be blocked by cacheBundleFilesAsync", ioCompleted.await(2, TimeUnit.SECONDS));
            assertTrue("io task must complete while cacheBundleFiles is still running", ioRanWhileCacheBlocked.get());
        } finally {
            releaseCache.countDown();
            blockingUpdater.shutdown(false);
        }
    }
}
