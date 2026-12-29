package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class CoreInstallBenchmark {

    private static CapgoEngine openEngine(final Context context, final String tag) throws Exception {
        final SharedPreferences prefs = context.getSharedPreferences("CapgoBench_" + tag, Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        final JSONObject identity = CapgoCore.input(
            "appId",
            "app.capgo.bench",
            "pluginVersion",
            "9.1.9",
            "versionBuild",
            "1.0.0",
            "versionCode",
            "1",
            "versionOs",
            "11",
            "deviceId",
            "bench-device"
        );
        final Logger logger = new Logger(tag, new Logger.Options(Logger.LogLevel.silent));
        return CapgoUpdater.createHeadlessEngine(context, prefs, identity, "serverBasePath", logger);
    }

    @Test
    public void identicalNamesKeepArchiveOrderOnAndroid() throws Exception {
        final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final File root = Files.createTempDirectory(context.getCacheDir().toPath(), "duplicate").toFile();
        try (CapgoEngine engine = openEngine(context, "duplicate")) {
            final File archive = new File(root, "duplicate.zip");
            try (ZipOutputStream output = new ZipOutputStream(new FileOutputStream(archive))) {
                for (int i = 0; i < 33; i++) {
                    output.putNextEntry(new ZipEntry("entry-" + i + ".js"));
                    output.write(i);
                    output.closeEntry();
                }
            }
            // ZipOutputStream disallows repeated names. Change both the local and central names
            // without touching the entry data, CRCs, record lengths or offsets.
            final byte[] bytes = Files.readAllBytes(archive.toPath());
            final byte[] name = "entry-32.js".getBytes(StandardCharsets.US_ASCII);
            int changed = 0;
            for (int i = 0; i <= bytes.length - name.length; i++) {
                if (bytes[i] != name[0] || !Arrays.equals(name, Arrays.copyOfRange(bytes, i, i + name.length))) {
                    continue;
                }
                bytes[i + 7] = '1';
                changed++;
            }
            assertEquals(2, changed);
            Files.write(archive.toPath(), bytes);
            final File output = new File(root, "extracted");
            engine.call("extractZip", CapgoCore.input("zipPath", archive.getAbsolutePath(), "destination", output.getAbsolutePath()));
            assertArrayEquals(new byte[] { 32 }, Files.readAllBytes(new File(output, "entry-31.js").toPath()));
        } finally {
            remove(root);
        }
    }

    @Test
    public void storedRecordsMatchOrderedExtraction() throws Exception {
        final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final File root = Files.createTempDirectory(context.getCacheDir().toPath(), "stored").toFile().getCanonicalFile();
        try (CapgoEngine engine = openEngine(context, "stored")) {
            final File zip = new File(root, "stored.zip");
            try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
                for (int i = 0; i < 32; i++) {
                    final byte[] bytes = new byte[] { (byte) i };
                    final CRC32 crc = new CRC32();
                    crc.update(bytes);
                    final ZipEntry entry = new ZipEntry("f" + i);
                    entry.setMethod(ZipEntry.STORED);
                    entry.setSize(bytes.length);
                    entry.setCrc(crc.getValue());
                    out.putNextEntry(entry);
                    out.write(bytes);
                    out.closeEntry();
                }
            }
            final File extracted = new File(root, "extracted");
            engine.call("extractZip", CapgoCore.input("zipPath", zip.getAbsolutePath(), "destination", extracted.getAbsolutePath()));
            for (int i = 0; i < 32; i++) {
                assertArrayEquals(new byte[] { (byte) i }, Files.readAllBytes(new File(extracted, "f" + i).toPath()));
            }
            Log.i("CapgoBench", "STORED ordered parity passed");
        } finally {
            remove(root);
        }
    }

    @Test
    public void measure() throws Exception {
        final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final File cache = context.getCacheDir();
        final File root = Files.createTempDirectory(cache.toPath(), "install").toFile();
        File cached = null;
        try (CapgoEngine engine = openEngine(context, "install")) {
            final File zip = new File(root, "fixture.zip");
            final byte[] data = new byte[65536];
            new Random(37).nextBytes(data);
            final File source = new File(root, "source");
            Files.write(source.toPath(), data);
            final String hash = sha256Hex(data);
            final String name = UUID.randomUUID() + ".js";
            cached = new File(cache, "capgo_downloads/" + hash + "_" + name);
            Files.createDirectories(cached.getParentFile().toPath());
            Files.write(cached.toPath(), data);
            final JSONArray manifest = new JSONArray();
            for (int i = 0; i < 512; i++) {
                manifest.put(new JSONObject().put("file_name", "dir" + i + "/" + name).put("file_hash", hash));
            }
            final File zipWithDirectory = new File(root, "with-directory.zip");
            writeFixture(zip, data, false);
            writeFixture(zipWithDirectory, data, true);
            for (int run = 0; run < 6; run++) {
                final File links = new File(root, "links");
                assertTrue(links.mkdir());
                long start = System.nanoTime();
                final JSONObject missingResult = engine.call("missingBundleFiles", CapgoCore.input("manifest", manifest, "sessionKey", ""));
                final long lookup = System.nanoTime() - start;
                final JSONArray missing = missingResult.optJSONArray("missing");
                assertTrue(missing == null || missing.length() == 0);
                start = System.nanoTime();
                for (int i = 0; i < 512; i++) {
                    engine.call(
                        "linkImmutableFile",
                        CapgoCore.input("source", source.getAbsolutePath(), "destination", new File(links, i + ".js").getAbsolutePath())
                    );
                }
                final long linkTime = System.nanoTime() - start;
                for (int i = 0; i < 512; i++) {
                    assertArrayEquals(data, Files.readAllBytes(new File(links, i + ".js").toPath()));
                }
                remove(links);
                // Alternate order so neither fixture always pays the first extraction cost.
                final boolean directoryFirst = run % 2 == 1;
                final long first = measureUnzip(engine, root, directoryFirst ? zipWithDirectory : zip, data);
                final long second = measureUnzip(engine, root, directoryFirst ? zip : zipWithDirectory, data);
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
            if (cached != null) {
                Files.deleteIfExists(cached.toPath());
            }
            remove(root);
        }
    }

    private static String sha256Hex(final byte[] bytes) throws Exception {
        final StringBuilder hex = new StringBuilder(64);
        for (final byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) {
            hex.append(String.format("%02x", value));
        }
        return hex.toString();
    }

    private static void writeFixture(final File zip, final byte[] data, final boolean includeDirectory) throws Exception {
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

    private static long measureUnzip(final CapgoEngine engine, final File root, final File zip, final byte[] data) throws Exception {
        final File out = new File(root, "extracted");
        final long start = System.nanoTime();
        engine.call("extractZip", CapgoCore.input("zipPath", zip.getAbsolutePath(), "destination", out.getAbsolutePath()));
        final long elapsed = System.nanoTime() - start;
        for (int i = 0; i < 512; i++) {
            assertArrayEquals(data, Files.readAllBytes(new File(out, "assets/" + i + ".js").toPath()));
        }
        remove(out);
        return elapsed;
    }

    private static void remove(final File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (final File child : children) {
                remove(child);
            }
        }
        assertTrue(file.delete());
    }
}
