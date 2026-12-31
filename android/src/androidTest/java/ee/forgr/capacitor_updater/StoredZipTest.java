package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;

import android.util.Log;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Test;

public class StoredZipTest {

    @Test
    public void storedRecordsMatchOrderedExtractionAndDescriptorsDeclineBeforeWriting() throws Exception {
        var app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File root = Files.createTempDirectory(app.getCacheDir().toPath(), "stored").toFile().getCanonicalFile();
        CapgoUpdater updater = new CapgoUpdater(new Logger("stored"));
        updater.documentsDir = root;
        updater.appContext = app;
        try {
            File zip = new File(root, "stored.zip");
            try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
                for (int i = 0; i < 32; i++) {
                    byte[] bytes = new byte[] { (byte) i };
                    CRC32 crc = new CRC32();
                    crc.update(bytes);
                    ZipEntry entry = new ZipEntry("f" + i);
                    entry.setMethod(ZipEntry.STORED);
                    entry.setSize(bytes.length);
                    entry.setCrc(crc.getValue());
                    out.putNextEntry(entry);
                    out.write(bytes);
                    out.closeEntry();
                }
            }
            File parallel = new File(root, "parallel");
            assertTrue(ParallelZip.extract(updater, zip, parallel, 4096, 256, 32, () -> false, (ignored) -> {}));
            // An existing output directory forces the production ordered reader.
            File ordered = new File(root, "ordered");
            assertTrue(ordered.mkdir());
            updater.unzip("test", zip, "ordered");
            for (int i = 0; i < 32; i++) {
                byte[] expected = Files.readAllBytes(new File(ordered, "f" + i).toPath());
                assertArrayEquals(new byte[] { (byte) i }, expected);
                assertArrayEquals(expected, Files.readAllBytes(new File(parallel, "f" + i).toPath()));
            }
            addLastDescriptor(zip);
            File fallback = new File(root, "fallback");
            assertFalse(ParallelZip.extract(updater, zip, fallback, 4096, 256, 32, () -> false, (ignored) -> {}));
            assertFalse(fallback.exists());
            Log.i("CapgoBench", "STORED ordered parity and descriptor fallback passed");
        } finally {
            updater.shutdown(false);
            updater.deleteDirectory(root);
        }
    }

    // Insert a signed ZIP32 descriptor after the last payload so all local offsets stay valid.
    private static void addLastDescriptor(File zip) throws Exception {
        byte[] bytes = Files.readAllBytes(zip.toPath());
        ByteBuffer records = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int directory = records.getInt(bytes.length - 6);
        int last = directory;
        for (int i = 1; i < 32; i++) {
            last += 46 + records.getShort(last + 28) + records.getShort(last + 30) + records.getShort(last + 32);
        }
        assertEquals(0x02014b50, records.getInt(last));
        int local = records.getInt(last + 42);
        assertEquals(0x04034b50, records.getInt(local));
        records.putShort(local + 6, (short) (records.getShort(local + 6) | 8));
        records.putShort(last + 8, (short) (records.getShort(last + 8) | 8));
        records
            .putInt(local + 14, 0)
            .putInt(local + 18, 0)
            .putInt(local + 22, 0);
        records.putInt(bytes.length - 6, directory + 16);
        ByteBuffer result = ByteBuffer.allocate(bytes.length + 16).order(ByteOrder.LITTLE_ENDIAN);
        result
            .put(bytes, 0, directory)
            .putInt(0x08074b50)
            .put(bytes, last + 16, 12)
            .put(bytes, directory, bytes.length - directory);
        Files.write(zip.toPath(), result.array());
    }
}
