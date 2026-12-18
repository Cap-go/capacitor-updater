package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

import android.util.Log;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Test;

public class NativeInstallBenchmark {

    @Test
    public void identicalNamesKeepArchiveOrderOnAndroid() throws Exception {
        File cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
        File root = Files.createTempDirectory(cache.toPath(), "duplicate").toFile();
        try {
            File archive = new File(root, "duplicate.zip");
            try (ZipOutputStream output = new ZipOutputStream(new FileOutputStream(archive))) {
                for (int i = 0; i < 33; i++) {
                    output.putNextEntry(new ZipEntry("entry-" + i + ".js"));
                    output.write(i);
                    output.closeEntry();
                }
            }
            // ZipOutputStream disallows repeated names. Change both the local and central names
            // without touching the entry data, CRCs, record lengths or offsets.
            byte[] bytes = Files.readAllBytes(archive.toPath());
            byte[] name = "entry-32.js".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            int changed = 0;
            for (int i = 0; i <= bytes.length - name.length; i++) {
                if (
                    bytes[i] != name[0] || !java.util.Arrays.equals(name, java.util.Arrays.copyOfRange(bytes, i, i + name.length))
                ) continue;
                bytes[i + 7] = '1';
                changed++;
            }
            org.junit.Assert.assertEquals(2, changed);
            Files.write(archive.toPath(), bytes);
            CapgoUpdater updater = new CapgoUpdater(new Logger("duplicate")) {
                @Override
                public void sendStats(String action) {
                    Log.i("CapgoBench", action);
                }
            };
            updater.documentsDir = root;
            updater.appContext = InstrumentationRegistry.getInstrumentation().getTargetContext();
            File output = updater.unzip("test", archive, "extracted");
            assertArrayEquals(new byte[] { 32 }, Files.readAllBytes(new File(output, "entry-31.js").toPath()));
        } finally {
            remove(root);
        }
    }

    @Test
    public void measure() throws Exception {
        File cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
        File root = Files.createTempDirectory(cache.toPath(), "install").toFile();
        File cached = null;
        try {
            CapgoUpdater updater = new CapgoUpdater(new Logger("install"));
            updater.documentsDir = root;
            updater.appContext = InstrumentationRegistry.getInstrumentation().getTargetContext();
            File zip = new File(root, "fixture.zip");
            byte[] data = new byte[65536];
            new java.util.Random(37).nextBytes(data);
            File source = new File(root, "source");
            Files.write(source.toPath(), data);
            String hash = CryptoCipher.calcChecksumOrThrow(source);
            String name = java.util.UUID.randomUUID() + ".js";
            cached = new File(cache, "capgo_downloads/" + hash + "_" + name);
            Files.createDirectories(cached.getParentFile().toPath());
            Files.write(cached.toPath(), data);
            org.json.JSONArray manifest = new org.json.JSONArray();
            for (int i = 0; i < 512; i++) {
                manifest.put(new org.json.JSONObject().put("file_name", "dir" + i + "/" + name).put("file_hash", hash));
            }
            File zipWithDirectory = new File(root, "with-directory.zip");
            writeFixture(zip, data, false);
            writeFixture(zipWithDirectory, data, true);
            for (int run = 0; run < 6; run++) {
                File links = new File(root, "links");
                assertTrue(links.mkdir());
                long start = System.nanoTime();
                org.json.JSONArray missing = updater.getMissingBundleFiles(manifest, "");
                long lookup = System.nanoTime() - start;
                assertTrue(missing.length() == 0);
                start = System.nanoTime();
                for (int i = 0; i < 512; i++) DownloadService.linkOrCopyImmutableFile(source, new File(links, i + ".js"));
                long linkTime = System.nanoTime() - start;
                for (int i = 0; i < 512; i++) {
                    assertArrayEquals(data, Files.readAllBytes(new File(links, i + ".js").toPath()));
                }
                remove(links);
                // Alternate order so neither fixture always pays the first extraction cost.
                boolean directoryFirst = run % 2 == 1;
                long first = measureUnzip(updater, directoryFirst ? zipWithDirectory : zip, data);
                long second = measureUnzip(updater, directoryFirst ? zip : zipWithDirectory, data);
                Log.i(
                    "CapgoBench",
                    "run=" +
                        run +
                        " lookup_ns=" +
                        lookup +
                        " link_ns=" +
                        linkTime +
                        " unzip_ns=" +
                        (directoryFirst ? second : first) +
                        " unzip_with_directory_ns=" +
                        (directoryFirst ? first : second)
                );
            }
        } finally {
            if (cached != null) Files.deleteIfExists(cached.toPath());
            remove(root);
        }
    }

    private static void writeFixture(File zip, byte[] data, boolean includeDirectory) throws Exception {
        try (ZipOutputStream output = new ZipOutputStream(new FileOutputStream(zip))) {
            if (includeDirectory) {
                output.putNextEntry(new ZipEntry("assets/"));
                output.closeEntry();
            }
            for (int i = 0; i < 512; i++) {
                output.putNextEntry(new ZipEntry("assets/" + i + ".js"));
                output.write(data);
                output.closeEntry();
            }
        }
    }

    private long measureUnzip(CapgoUpdater updater, File zip, byte[] data) throws Exception {
        long start = System.nanoTime();
        File out = updater.unzip("test", zip, "extracted");
        long elapsed = System.nanoTime() - start;
        for (int i = 0; i < 512; i++) {
            assertArrayEquals(data, Files.readAllBytes(new File(out, "assets/" + i + ".js").toPath()));
        }
        remove(out);
        return elapsed;
    }

    private void remove(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) remove(child);
        assertTrue(file.delete());
    }
}
