package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import android.content.Context;
import androidx.work.Data;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ZipAndManifestPreflightFastPathTest {

    private Path tempRoot;

    @Before
    public void setUp() throws Exception {
        tempRoot = Files.createTempDirectory("capgo-preflight-fastpath");
    }

    @After
    public void tearDown() throws Exception {
        if (tempRoot != null && Files.exists(tempRoot)) {
            // Async rename-aside unlinks may still be running; let them finish before deleting the tree.
            CapgoUpdater.drainPendingBundleDeletions(10_000L);
            try (var walk = Files.walk(tempRoot)) {
                walk.sorted(Comparator.reverseOrder()).forEach((p) -> p.toFile().delete());
            }
        }
        DownloadService.setHttpsOnly(true);
    }

    private CapgoUpdater newUpdater(File documentsDir) {
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {}
        };
        updater.documentsDir = documentsDir;
        return updater;
    }

    private static File writeZip(File zipFile, String... entries) throws IOException {
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zipFile))) {
            for (String name : entries) {
                out.putNextEntry(new ZipEntry(name));
                if (!name.endsWith("/")) {
                    out.write(("body:" + name).getBytes(StandardCharsets.UTF_8));
                }
                out.closeEntry();
            }
        }
        return zipFile;
    }

    @Test
    public void freshRootLexicalResolutionMatchesCanonicalParity() throws Exception {
        File canonicalBase = new File(tempRoot.toFile(), "fresh-extract").getCanonicalFile();
        String[] validInputs = new String[] {
            "index.html",
            "assets/app.js",
            "assets/",
            "./index.html",
            "assets/./deep//chunk.js",
            "assets/caf\u00e9/Stra\u00dfe.js",
            "a..b/.hidden/.../file.txt",
            "c:relative.js",
            "a:b.js"
        };
        for (String input : validInputs) {
            File expected = CapgoUpdater.resolveInsideCanonicalBase(canonicalBase, input);
            File actual = CapgoUpdater.resolveInsideFreshCanonicalBase(canonicalBase, input);
            assertEquals("Parity mismatch for " + input, expected, actual);
        }

        String[] rejectedInputs = new String[] {
            null,
            "",
            ".",
            "./",
            "./.",
            "..",
            "../secret.js",
            "foo/../bar.js",
            "foo/..",
            "/etc/passwd",
            "//etc/passwd",
            "a\\..\\b",
            "assets\\index.js",
            "assets\0app.js"
        };
        for (String bad : rejectedInputs) {
            assertThrows("Expected rejection for " + bad, IOException.class, () ->
                CapgoUpdater.resolveInsideFreshCanonicalBase(canonicalBase, bad)
            );
        }
    }

    @Test
    public void freshRootParallelAndSerialUnzipParityAndPreExistingSymlinkContainment() throws Exception {
        File docs = Files.createDirectories(tempRoot.resolve("docs")).toFile();
        CapgoUpdater updater = newUpdater(docs);

        // Parallel path (>= 32 entries) into fresh root
        String[] manyEntries = new String[35];
        manyEntries[0] = "empty/";
        manyEntries[1] = "./assets/app.js";
        manyEntries[2] = "assets//nested/caf\u00e9.js";
        for (int i = 3; i < manyEntries.length; i++) {
            manyEntries[i] = "chunks/f-" + i + ".js";
        }
        File parallelZip = writeZip(new File(tempRoot.toFile(), "parallel.zip"), manyEntries);
        File parallelOut = updater.unzip("p1", parallelZip, "out-parallel");
        assertTrue(new File(parallelOut, "empty").isDirectory());
        assertArrayEquals(
            "body:./assets/app.js".getBytes(StandardCharsets.UTF_8),
            Files.readAllBytes(new File(parallelOut, "assets/app.js").toPath())
        );
        assertArrayEquals(
            "body:assets//nested/caf\u00e9.js".getBytes(StandardCharsets.UTF_8),
            Files.readAllBytes(new File(parallelOut, "assets/nested/caf\u00e9.js").toPath())
        );

        // Serial path (< 32 entries) into fresh root (including valid colon filenames)
        File serialZip = writeZip(new File(tempRoot.toFile(), "serial.zip"), "dir/", "./index.html", "dir//sub.js", "c:relative.js");
        File serialOut = updater.unzip("s1", serialZip, "out-serial");
        assertTrue(new File(serialOut, "dir").isDirectory());
        assertArrayEquals(
            "body:./index.html".getBytes(StandardCharsets.UTF_8),
            Files.readAllBytes(new File(serialOut, "index.html").toPath())
        );
        assertArrayEquals(
            "body:c:relative.js".getBytes(StandardCharsets.UTF_8),
            Files.readAllBytes(new File(serialOut, "c:relative.js").toPath())
        );

        // Pre-existing directory containing a symlink escaping outside MUST still be blocked via canonical containment.
        Path outside = Files.createDirectories(tempRoot.resolve("outside"));
        Path existingDest = Files.createDirectories(docs.toPath().resolve("existing-dest"));
        Files.createSymbolicLink(existingDest.resolve("escape"), outside);
        File escapeZip = writeZip(new File(tempRoot.toFile(), "escape.zip"), "escape/pwned.txt");
        assertThrows(IOException.class, () -> updater.unzip("esc", escapeZip, "existing-dest"));
        assertFalse(Files.exists(outside.resolve("pwned.txt")));
    }

    @Test
    public void manifestDownloadSkipsRecoveryOnFreshFirstAttemptAndRecoversOnRetryOrExistingDest() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File filesDir = context.getFilesDir();
        File cacheDir = new File(context.getCacheDir(), "capgo_downloads");
        assertTrue(cacheDir.mkdirs() || cacheDir.isDirectory());

        String payload = "cached-asset-content";
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(payload.getBytes(StandardCharsets.UTF_8));
        String hash = CryptoCipher.digestToHex(digest);
        File cachedAsset = new File(cacheDir, hash + "_index.html");
        Files.writeString(cachedAsset.toPath(), payload);

        JSONArray manifest = new JSONArray().put(
            new JSONObject().put("file_name", "index.html").put("file_hash", hash).put("download_url", "https://example.invalid/index.html")
        );

        // 1. Fresh first attempt (runAttemptCount == 0, destFolder does not exist): skips recoverPlainTransfers
        UUID freshUuid = UUID.randomUUID();
        File freshPartial = DownloadService.manifestPartialFile(cacheDir, freshUuid.toString(), hash, "probe.js");
        File freshSentinel = DownloadService.newPlainTransfer(freshPartial);
        Files.writeString(freshSentinel.toPath(), "untouched");
        invokeHandleManifestDownload(context, freshUuid, 0, "staging_fresh_" + freshUuid, manifest);
        assertTrue("Fresh first attempt must skip recoverPlainTransfers scan", freshSentinel.exists());
        assertFalse(freshPartial.exists());

        // 2. WorkManager retry (runAttemptCount == 1): MUST run recoverPlainTransfers even if destFolder is fresh
        UUID retryUuid = UUID.randomUUID();
        File retryPartial = DownloadService.manifestPartialFile(cacheDir, retryUuid.toString(), hash, "probe.js");
        File retryTransfer = DownloadService.newPlainTransfer(retryPartial);
        Files.writeString(retryTransfer.toPath(), "recovered-bytes");
        invokeHandleManifestDownload(context, retryUuid, 1, "staging_retry_" + retryUuid, manifest);
        assertFalse("Retry attempt must recover .fresh- transfer", retryTransfer.exists());
        assertTrue(retryPartial.exists());
        assertEquals("recovered-bytes", Files.readString(retryPartial.toPath()));

        // 3. Pre-existing destFolder (even on runAttemptCount == 0): MUST sweep orphaned asset temps & recover transfers
        UUID existingUuid = UUID.randomUUID();
        String existingDestName = "staging_existing_" + existingUuid;
        File existingDest = new File(filesDir, existingDestName);
        assertTrue(existingDest.mkdirs());
        File orphanedTemp = new File(existingDest, "capgo_asset_stale.tmp");
        File orphanedBackup = new File(existingDest, ".capgo_bak_stale");
        Files.writeString(orphanedTemp.toPath(), "old");
        Files.writeString(orphanedBackup.toPath(), "old");
        long twoHoursAgo = System.currentTimeMillis() - 7_200_000L;
        assertTrue(orphanedTemp.setLastModified(twoHoursAgo));
        assertTrue(orphanedBackup.setLastModified(twoHoursAgo));

        File existingPartial = DownloadService.manifestPartialFile(cacheDir, existingUuid.toString(), hash, "probe.js");
        File existingTransfer = DownloadService.newPlainTransfer(existingPartial);
        Files.writeString(existingTransfer.toPath(), "sigkill-recovered");

        invokeHandleManifestDownload(context, existingUuid, 0, existingDestName, manifest);
        assertFalse("Pre-existing destFolder must sweep orphaned capgo_asset_*.tmp", orphanedTemp.exists());
        assertFalse("Pre-existing destFolder must sweep orphaned .capgo_bak_*", orphanedBackup.exists());
        assertFalse("Pre-existing destFolder must recover interrupted .fresh- transfer", existingTransfer.exists());
        assertTrue(existingPartial.exists());
    }

    private static void invokeHandleManifestDownload(
        Context context,
        UUID requestId,
        int runAttemptCount,
        String destName,
        JSONArray manifest
    ) throws Exception {
        DownloadService.setLogger(mock(Logger.class));
        DownloadService.setHttpsOnly(false);
        DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
        doReturn(context).when(worker).getApplicationContext();
        doReturn(requestId).when(worker).getId();
        doReturn(runAttemptCount).when(worker).getRunAttemptCount();
        // Set by doWork() from getRunAttemptCount(), which this mocked worker skips.
        java.lang.reflect.Field retry = DownloadService.class.getDeclaredField("workManagerRetry");
        retry.setAccessible(true);
        retry.set(worker, runAttemptCount > 0);
        doReturn(new Data.Builder().putString(DownloadService.VERSION, "2.0.0").putString(DownloadService.ID, requestId.toString()).build())
            .when(worker)
            .getInputData();
        doReturn(false).when(worker).isStopped();
        doReturn(DownloadProgressTest.ProgressWrite.done()).when(worker).setProgressAsync(any());
        Method method = DownloadService.class.getDeclaredMethod(
            "handleManifestDownload",
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            JSONArray.class
        );
        method.setAccessible(true);
        method.invoke(worker, requestId.toString(), context.getFilesDir().getPath(), destName, "2.0.0", "", "", manifest);
    }
}
