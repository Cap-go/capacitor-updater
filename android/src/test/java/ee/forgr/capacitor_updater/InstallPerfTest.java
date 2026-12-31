package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.After;
import org.junit.Test;

public class InstallPerfTest {

    private File perfTestRoot;

    private static final int ZIP_FILES = 512;
    private static final int ZIP_FILE_BYTES = 64 * 1024;
    private static final int MANIFEST_FILES = 10_000;
    private static final int MANIFEST_FILE_BYTES = 2048;
    private static final int RUNS = 3;
    private static final int OLD_ZIP_BUFFER = 8192;
    private static final int OLD_HASH_BUFFER = 1024;

    @Test
    public void parallelZipValidatesDirectoriesAndMultiBlockFiles() throws Exception {
        perfTestRoot = Files.createTempDirectory("capgo-bulk").toFile();
        File zip = new File(perfTestRoot, "bulk.zip");
        byte[] data = new byte[300001];
        new java.util.Random(37).nextBytes(data);
        try (var out = new ZipOutputStream(new FileOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("empty/"));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("assets/"));
            out.closeEntry();
            for (int i = 0; i < 32; i++) {
                out.putNextEntry(new ZipEntry("assets/" + i));
                out.write(data, 0, i == 0 ? 0 : data.length);
                out.closeEntry();
            }
        }
        var updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {}
        };
        updater.documentsDir = perfTestRoot;
        File target = new File(perfTestRoot, "parallel").getCanonicalFile();
        assertTrue(ParallelZip.extract(updater, zip, target, 4096, 31L * data.length, 34, () -> false, (ignored) -> {}));
        assertTrue(new File(target, "empty").isDirectory());
        for (int i = 0; i < 32; i++) {
            org.junit.Assert.assertArrayEquals(i == 0 ? new byte[0] : data, Files.readAllBytes(new File(target, "assets/" + i).toPath()));
        }
        // Keep both size and CRC declarations intact but damage the empty directory stream.
        byte[] bytes = Files.readAllBytes(zip.toPath());
        bytes[30 + "empty/".length()] = 7;
        Files.write(zip.toPath(), bytes);
        org.junit.Assert.assertThrows(IOException.class, () -> updater.unzip("test", zip, "bad", 4096, 31L * data.length, 34));
        org.junit.Assert.assertFalse(new File(perfTestRoot, "bad").exists());
    }

    @Test
    public void largeArchiveRejectsCorruptEmptyDirectoryDescriptor() throws Exception {
        assertCorruptDescriptorRejected("assets/");
    }

    @Test
    public void largeArchiveRejectsCorruptRegularFileDescriptor() throws Exception {
        assertCorruptDescriptorRejected("index.html");
    }

    @Test
    public void storedEntriesUsePhysicalRecordsWhenDirectoryOffsetsAreSwapped() throws Exception {
        perfTestRoot = Files.createTempDirectory("capgo-stored-offset").toFile();
        File zip = new File(perfTestRoot, "stored.zip");
        // These two distinct strings have the same size and CRC32.
        try (var out = new ZipOutputStream(new FileOutputStream(zip))) {
            for (int i = 0; i < 32; i++) {
                byte[] content = (i == 0 ? "plumless" : "buckeroo").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                CRC32 crc = new CRC32();
                crc.update(content);
                var entry = new ZipEntry("f" + i);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(content.length);
                entry.setCrc(crc.getValue());
                out.putNextEntry(entry);
                out.write(content);
                out.closeEntry();
            }
        }
        byte[] bytes = Files.readAllBytes(zip.toPath());
        var records = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int first = records.getInt(bytes.length - 6);
        int second = first + 46 + records.getShort(first + 28) + records.getShort(first + 30) + records.getShort(first + 32);
        assertEquals(0x02014b50, records.getInt(second));
        assertEquals(records.getInt(first + 16), records.getInt(second + 16));
        int original = records.getInt(first + 42);
        records.putInt(first + 42, records.getInt(second + 42));
        records.putInt(second + 42, original);
        Files.write(zip.toPath(), bytes);
        var updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = perfTestRoot;
        File target = new File(perfTestRoot, "output").getCanonicalFile();
        assertTrue(ParallelZip.extract(updater, zip, target, 4096, 256, 32, () -> false, (ignored) -> {}));
        assertEquals("plumless", Files.readString(new File(target, "f0").toPath()));
        assertEquals("buckeroo", Files.readString(new File(target, "f1").toPath()));
    }

    @Test
    public void mismatchedLocalNameLengthDeclinesBeforeWriting() throws Exception {
        perfTestRoot = Files.createTempDirectory("capgo-local-length").toFile();
        File zip = new File(perfTestRoot, "names.zip");
        byte[] archive = signedArchive();
        var updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = perfTestRoot;
        File target = new File(perfTestRoot, "parallel").getCanonicalFile();
        int length = archive[26];
        for (int delta : new int[] { -1, 1 }) {
            archive[26] = (byte) (length + delta);
            Files.write(zip.toPath(), archive);
            org.junit.Assert.assertFalse(ParallelZip.extract(updater, zip, target, 4096, 256, 32, () -> false, (ignored) -> {}));
            org.junit.Assert.assertFalse(target.exists());
        }
    }

    @Test
    public void storedLocalNameMismatchUsesOrderedReader() throws Exception {
        perfTestRoot = Files.createTempDirectory("capgo-local-name").toFile();
        File zip = new File(perfTestRoot, "stored.zip");
        writeStoredZip(zip, 32, 8);
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = perfTestRoot;
        File target = new File(perfTestRoot, "parallel").getCanonicalFile();
        byte[] archive = Files.readAllBytes(zip.toPath());
        assertEquals('f', archive[34]);
        archive[34] = 'g';
        Files.write(zip.toPath(), archive);
        org.junit.Assert.assertFalse(ParallelZip.extract(updater, zip, target, 4096, 256, 32, () -> false, (ignored) -> {}));
        org.junit.Assert.assertFalse(target.exists());
        File output = updater.unzip("test", zip, "ordered", 4096, 256, 32);
        assertTrue(new File(output, "www/g0.js").isFile());
        org.junit.Assert.assertFalse(new File(output, "www/f0.js").exists());
    }

    @Test
    public void largeArchiveRejectsCorruptStoredLocalCrc() throws Exception {
        perfTestRoot = Files.createTempDirectory("capgo-stored-crc").toFile();
        File zip = new File(perfTestRoot, "stored.zip");
        writeStoredZip(zip, 32, 8);
        byte[] archive = Files.readAllBytes(zip.toPath());
        assertEquals(0, archive[6] & 8);
        assertLocalCrcChecked(zip, archive, 14);
    }

    @Test
    public void largeArchiveRejectsCorruptUnsignedDescriptor() throws Exception {
        perfTestRoot = Files.createTempDirectory("capgo-unsigned-crc").toFile();
        File zip = new File(perfTestRoot, "unsigned.zip");
        byte[] signed = signedArchive();
        // Removing the last descriptor signature shifts only the central directory.
        var records = java.nio.ByteBuffer.wrap(signed).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int directory = records.getInt(signed.length - 6);
        int signature = directory - 16;
        assertEquals(0x08074b50, records.getInt(signature));
        records.putInt(signed.length - 6, directory - 4);
        byte[] unsigned = Arrays.copyOf(signed, signed.length - 4);
        System.arraycopy(signed, signature + 4, unsigned, signature, unsigned.length - signature);
        assertLocalCrcChecked(zip, unsigned, signature);
    }

    @Test
    public void unsignedDescriptorBeforeLastFileKeepsParallelOffsets() throws Exception {
        perfTestRoot = Files.createTempDirectory("capgo-unsigned-offset").toFile();
        File zip = new File(perfTestRoot, "unsigned.zip");
        byte[] signed = signedArchive();
        var records = java.nio.ByteBuffer.wrap(signed).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int directory = records.getInt(signed.length - 6);
        // This fixture has no central extras or comments. Only the final file moves.
        int last = directory;
        for (int i = 0; i < 31; i++) last += 46 + records.getShort(last + 28);
        assertEquals(0x02014b50, records.getInt(last));
        int local = records.getInt(last + 42);
        assertEquals(0x04034b50, records.getInt(local));
        int signature = local - 16;
        assertEquals(0x08074b50, records.getInt(signature));
        records.putInt(last + 42, local - 4);
        records.putInt(signed.length - 6, directory - 4);
        byte[] unsigned = Arrays.copyOf(signed, signed.length - 4);
        System.arraycopy(signed, signature + 4, unsigned, signature, unsigned.length - signature);
        Files.write(zip.toPath(), unsigned);
        var updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = perfTestRoot;
        File target = new File(perfTestRoot, "parallel").getCanonicalFile();
        assertTrue(ParallelZip.extract(updater, zip, target, 4096, 32, 32, () -> false, (ignored) -> {}));
        for (int i = 0; i < 32; i++) {
            org.junit.Assert.assertArrayEquals(new byte[] { (byte) i }, Files.readAllBytes(new File(target, "file-" + i).toPath()));
        }
    }

    private static byte[] signedArchive() throws IOException {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            for (int i = 0; i < 32; i++) {
                out.putNextEntry(new ZipEntry("file-" + i));
                out.write(i);
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    @Test
    public void largeArchiveRejectsTrailingDeflateByte() throws Exception {
        assertTrailingDeflateByteRejected(true);
    }

    @Test
    public void largeArchiveRejectsTrailingDeflateByteWithoutDescriptor() throws Exception {
        assertTrailingDeflateByteRejected(false);
    }

    private void assertTrailingDeflateByteRejected(boolean descriptor) throws Exception {
        perfTestRoot = Files.createTempDirectory("capgo-tail").toFile();
        File zip = new File(perfTestRoot, "tail.zip");
        byte[] original = signedArchive();
        var records = java.nio.ByteBuffer.wrap(original).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int directory = records.getInt(original.length - 6);
        int dataEnd = directory - 16;
        assertEquals(0x08074b50, records.getInt(dataEnd));
        int last = directory;
        for (int i = 0; i < 31; i++) last += 46 + records.getShort(last + 28);
        assertEquals(0x02014b50, records.getInt(last));
        int local = records.getInt(last + 42);
        assertEquals(0x04034b50, records.getInt(local));
        if (!descriptor) {
            // Move the final entry's CRC and sizes into its local header, then omit its descriptor.
            records.putShort(local + 6, (short) (records.getShort(local + 6) & ~8));
            records.putShort(last + 8, (short) (records.getShort(last + 8) & ~8));
            System.arraycopy(original, dataEnd + 4, original, local + 14, 12);
            System.arraycopy(original, directory, original, dataEnd, original.length - directory);
            last -= 16;
            directory = dataEnd;
            original = Arrays.copyOf(original, original.length - 16);
            records = java.nio.ByteBuffer.wrap(original).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            records.putInt(original.length - 6, directory);
        }
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {}
        };
        updater.documentsDir = perfTestRoot;
        Files.write(zip.toPath(), original);
        assertTrue(
            ParallelZip.extract(
                updater,
                zip,
                new File(perfTestRoot, "good").getCanonicalFile(),
                4096,
                256,
                32,
                () -> false,
                (ignored) -> {}
            )
        );

        // Keep both size declarations consistent while adding a byte outside the DEFLATE stream.
        int length = records.getInt(last + 20) + 1;
        records.putInt(last + 20, length);
        records.putInt(descriptor ? dataEnd + 8 : local + 18, length);
        records.putInt(original.length - 6, directory + 1);
        byte[] padded = Arrays.copyOf(original, original.length + 1);
        System.arraycopy(original, dataEnd, padded, dataEnd + 1, original.length - dataEnd);
        padded[dataEnd] = 0;
        Files.write(zip.toPath(), padded);
        File target = new File(perfTestRoot, "parallel").getCanonicalFile();
        org.junit.Assert.assertThrows(IOException.class, () ->
            ParallelZip.extract(updater, zip, target, 4096, 256, 32, () -> false, (ignored) -> {})
        );
        org.junit.Assert.assertThrows(IOException.class, () -> updater.unzip("test", zip, "output", 4096, 256, 32));
        org.junit.Assert.assertFalse(new File(perfTestRoot, "output").exists());
    }

    private void assertLocalCrcChecked(File zip, byte[] archive, int crcOffset) throws Exception {
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {}
        };
        updater.documentsDir = perfTestRoot;
        File target = new File(perfTestRoot, "output").getCanonicalFile();
        Files.write(zip.toPath(), archive);
        assertTrue(
            ParallelZip.extract(
                updater,
                zip,
                new File(perfTestRoot, "good").getCanonicalFile(),
                4096,
                256,
                32,
                () -> false,
                (ignored) -> {}
            )
        );
        archive[crcOffset] ^= 1;
        Files.write(zip.toPath(), archive);
        org.junit.Assert.assertFalse(ParallelZip.extract(updater, zip, target, 4096, 256, 32, () -> false, (ignored) -> {}));
        org.junit.Assert.assertFalse(target.exists());
        org.junit.Assert.assertThrows(IOException.class, () -> updater.unzip("test", zip, "output", 4096, 256, 32));
        org.junit.Assert.assertFalse(target.exists());
    }

    private void assertCorruptDescriptorRejected(String name) throws Exception {
        File root = Files.createTempDirectory("capgo-directory-crc").toFile();
        perfTestRoot = root;
        File zip = new File(root, "descriptor.zip");
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {}
        };
        updater.documentsDir = root;
        int descriptorEnd;
        try (java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream(); ZipOutputStream out = new ZipOutputStream(bytes)) {
            out.putNextEntry(new ZipEntry(name));
            if (!name.endsWith("/")) out.write(42);
            out.closeEntry();
            descriptorEnd = bytes.size();
            for (int i = 0; i < 32; i++) {
                out.putNextEntry(new ZipEntry("assets/" + i));
                out.write(i);
                out.closeEntry();
            }
            out.finish();
            byte[] archive = bytes.toByteArray();
            if (!name.endsWith("/")) {
                Files.write(zip.toPath(), archive);
                assertTrue(
                    ParallelZip.extract(updater, zip, new File(root, "good").getCanonicalFile(), 4096, 40, 33, () -> false, (ignored) -> {})
                );
            }
            // The local data descriptor ends in CRC32, compressed size and uncompressed size.
            archive[descriptorEnd - 12] ^= 1;
            Files.write(zip.toPath(), archive);
        }
        org.junit.Assert.assertThrows(IOException.class, () -> updater.unzip("test", zip, "bad", 4096, 40, 33));
        org.junit.Assert.assertFalse(new File(root, "bad").exists());
    }

    @Test
    public void largeArchiveCountsDirectoryPayloadAgainstLimit() throws Exception {
        File root = Files.createTempDirectory("capgo-payload").toFile();
        perfTestRoot = root;
        File zip = new File(root, "payload.zip");
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("assets/"));
            out.write(new byte[8]);
            out.closeEntry();
            for (int i = 0; i < 32; i++) {
                out.putNextEntry(new ZipEntry("assets/" + i));
                out.write(i);
                out.closeEntry();
            }
        }
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {}
        };
        updater.documentsDir = root;
        File output = updater.unzip("test", zip, "payload", 4096, 40, 33);
        assertEquals(32, countFiles(output));
        org.junit.Assert.assertThrows(IOException.class, () -> updater.unzip("test", zip, "over", 4096, 39, 33));
        org.junit.Assert.assertFalse(new File(root, "over").exists());
    }

    @Test
    public void largeArchivePreservesLastWriteForSameDestination() throws Exception {
        File root = Files.createTempDirectory("capgo-ordered").toFile();
        perfTestRoot = root;
        File zip = new File(root, "ordered.zip");
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
            for (int i = 0; i < 34; i++) {
                String name = "files/" + i;
                if (i == 0) name = "index.html";
                if (i == 33) name = "./index.html";
                out.putNextEntry(new ZipEntry(name));
                out.write(i);
                out.closeEntry();
            }
        }
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {}
        };
        updater.documentsDir = root;
        File output = updater.unzip("test", zip, "ordered", 4096, 34, 34);
        org.junit.Assert.assertArrayEquals(new byte[] { 33 }, Files.readAllBytes(new File(output, "index.html").toPath()));
    }

    @Test
    public void zipPathDiagnosticsMatchAcrossParallelThreshold() throws Exception {
        File root = Files.createTempDirectory("capgo-zip-stats").toFile();
        perfTestRoot = root;
        List<String> events = new ArrayList<>();
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {
                events.add(action);
            }
        };
        updater.documentsDir = root;
        for (int count : new int[] { 31, 32 }) {
            List<String> directoryFailure = Arrays.asList("directory_path_fail", "unzip_fail");
            assertZipFailure(updater, events, count, Arrays.asList("windows_path_fail", "unzip_fail"), "assets\\index.js");
            assertZipFailure(updater, events, count, Arrays.asList("canonical_path_fail", "unzip_fail"), "../index.js");
            assertZipFailure(updater, events, count, directoryFailure, "x".repeat(256) + "/index.js");
            for (String child : Arrays.asList("assets/index.js", "assets/nested/index.js")) {
                assertZipFailure(updater, events, count, directoryFailure, "assets", child);
                // In reverse order the directory exists and opening it as a file fails.
                assertZipFailure(updater, events, count, Arrays.asList("unzip_fail"), child, "assets");
            }
        }
    }

    private void assertZipFailure(
        CapgoUpdater updater,
        List<String> events,
        int count,
        List<String> expected,
        String... paths
    ) throws Exception {
        events.clear();
        File zip = new File(perfTestRoot, "invalid.zip");
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
            for (int i = 0; i < count; i++) {
                out.putNextEntry(new ZipEntry(i < paths.length ? paths[i] : "file" + i));
                out.write(i);
                out.closeEntry();
            }
        }
        org.junit.Assert.assertThrows(IOException.class, () -> updater.unzip("test", zip, "output", 4096, 100, count));
        assertEquals("entry count " + count, expected, events);
        org.junit.Assert.assertFalse(new File(perfTestRoot, "output").exists());
    }

    @Test
    public void orderedZipCancellationStopsBeforeOpeningEntry() throws Exception {
        assertOrderedZipCancellation("empty/", 0, (target) -> true);
    }

    @Test
    public void orderedZipCancellationStopsWhileReadingDirectoryPayload() throws Exception {
        assertOrderedZipCancellation("assets/", 8192, File::isDirectory);
    }

    @Test
    public void orderedZipCancellationStopsAfterPartialFileWrite() throws Exception {
        assertOrderedZipCancellation("index.html", 8192, (target) -> target.length() > 0);
    }

    private void assertOrderedZipCancellation(String entry, int bytes, java.util.function.Predicate<File> stop) throws Exception {
        perfTestRoot = Files.createTempDirectory("capgo-ordered-cancel").toFile();
        File zip = new File(perfTestRoot, "ordered.zip");
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
            out.putNextEntry(new ZipEntry(entry));
            out.write(new byte[bytes]);
            out.closeEntry();
        }
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {
                org.junit.Assert.fail(action);
            }
        };
        updater.documentsDir = perfTestRoot;
        File output = new File(perfTestRoot, "cancelled");
        File target = new File(output, entry);
        org.junit.Assert.assertThrows(java.util.concurrent.CancellationException.class, () ->
            updater.unzip("test", zip, output.getName(), 1024, () -> stop.test(target))
        );
        org.junit.Assert.assertFalse(output.exists());
    }

    @Test
    public void streamingZipReportsEachScaledPercentOncePerExtraction() throws Exception {
        perfTestRoot = Files.createTempDirectory("capgo-stream-progress").toFile();
        File zip = new File(perfTestRoot, "stream.zip");
        // Fewer than 32 entries selects streaming. Several entries map to the same percent.
        writeStoredZip(zip, 24, 4096);
        List<Integer> progress = new ArrayList<>();
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            void notifyDownload(String id, int percent) {
                assertEquals("test", id);
                progress.add(percent);
            }
        };
        updater.documentsDir = perfTestRoot;
        for (String dest : Arrays.asList("first", "second")) {
            progress.clear();
            File output = updater.unzip("test", zip, dest);
            assertEquals(24, countFiles(output));
            assertEquals(Arrays.asList(75, 76, 77, 78, 79, 80, 81, 82, 83, 84, 85, 86, 87, 88, 89), progress);
        }
    }

    @Test
    public void streamingZipCleansUpAfterCancellationAndTruncation() throws Exception {
        perfTestRoot = Files.createTempDirectory("capgo-stream-stop").toFile();
        File zip = new File(perfTestRoot, "stream.zip");
        writeStoredZip(zip, 24, 4096);
        List<Integer> progress = new ArrayList<>();
        List<String> stats = new ArrayList<>();
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            void notifyDownload(String id, int percent) {
                progress.add(percent);
            }

            @Override
            public void sendStats(String action) {
                stats.add(action);
            }
        };
        updater.documentsDir = perfTestRoot;
        org.junit.Assert.assertThrows(java.util.concurrent.CancellationException.class, () ->
            updater.unzip("test", zip, "cancelled", 4096, () -> progress.contains(77))
        );
        assertEquals(Arrays.asList(75, 76, 77), progress);
        assertTrue(stats.isEmpty());
        org.junit.Assert.assertFalse(new File(perfTestRoot, "cancelled").exists());

        progress.clear();
        try (var file = new java.io.RandomAccessFile(zip, "rw")) {
            file.setLength(zip.length() / 2);
        }
        // An existing destination forces streaming even without a central directory.
        assertTrue(new File(perfTestRoot, "truncated").mkdir());
        org.junit.Assert.assertThrows(IOException.class, () -> updater.unzip("test", zip, "truncated"));
        assertTrue(progress.size() > 1);
        assertTrue(progress.get(progress.size() - 1) < 90);
        assertEquals(Arrays.asList("unzip_fail"), stats);
        org.junit.Assert.assertFalse(new File(perfTestRoot, "truncated").exists());
    }

    @Test
    public void cancelledParallelZipStopsWithoutInterruptOrFailureStats() throws Exception {
        perfTestRoot = Files.createTempDirectory("capgo-cancelled").toFile();
        File zip = new File(perfTestRoot, "parallel.zip");
        writeStoredZip(zip, 48, 2048);
        AtomicInteger progress = new AtomicInteger();
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {
                org.junit.Assert.fail(action);
            }

            @Override
            void notifyDownload(String id, int percent) {
                progress.set(percent);
            }
        };
        updater.documentsDir = perfTestRoot;
        org.junit.Assert.assertThrows(java.util.concurrent.CancellationException.class, () ->
            updater.unzip("test", zip, "cancelled", 4096, () -> progress.get() > 75)
        );
        assertTrue(progress.get() < 90);
        org.junit.Assert.assertFalse(new File(perfTestRoot, "cancelled").exists());
    }

    @Test
    public void interruptedParallelZipStopsAndCleansUp() throws Exception {
        perfTestRoot = Files.createTempDirectory("capgo-interrupted").toFile();
        File zip = new File(perfTestRoot, "parallel.zip");
        writeStoredZip(zip, 48, 2048);
        Thread caller = Thread.currentThread();
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {}

            @Override
            void notifyDownload(String id, int percent) {
                if (percent > 75) caller.interrupt();
            }
        };
        updater.documentsDir = perfTestRoot;
        try {
            IOException error = org.junit.Assert.assertThrows(IOException.class, () -> updater.unzip("test", zip, "interrupted"));
            assertTrue(error.getCause() instanceof java.io.InterruptedIOException);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        org.junit.Assert.assertFalse(new File(perfTestRoot, "interrupted").exists());
    }

    @Test
    public void parallelZipValidatesLimitsAndCrcAndCleansUp() throws Exception {
        File root = Files.createTempDirectory("capgo-parallel").toFile();
        perfTestRoot = root;
        File zip = new File(root, "parallel.zip");
        writeStoredZip(zip, 48, 2048);
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {}
        };
        updater.documentsDir = root;
        File output = updater.unzip("test", zip, "good", 4096, 48 * 2048, 48);
        assertEquals(48, countFiles(output));
        for (int i = 0; i < 48; i++) {
            byte[] expected = new byte[2048];
            Arrays.fill(expected, (byte) i);
            expected[1] = 0;
            org.junit.Assert.assertArrayEquals(expected, Files.readAllBytes(new File(output, "www/f" + i + ".js").toPath()));
        }
        org.junit.Assert.assertThrows(IOException.class, () -> updater.unzip("test", zip, "size", 4096, 48 * 2048 - 1, 48));
        org.junit.Assert.assertThrows(IOException.class, () -> updater.unzip("test", zip, "count", 4096, 48 * 2048, 47));
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(zip, "rw")) {
            file.seek(500);
            file.write(42);
        }
        org.junit.Assert.assertThrows(IOException.class, () -> updater.unzip("test", zip, "bad"));
        for (String name : Arrays.asList("size", "count", "bad")) {
            org.junit.Assert.assertFalse(new File(root, name).exists());
        }
    }

    @Test
    public void archiveOver48MbExtractsInParallel() throws Exception {
        CapgoUpdater updater = largeZipUpdater(false);
        File zip = writeLargeZip("ok.zip", "last.js", "");
        File target = new File(perfTestRoot, "parallel").getCanonicalFile();
        assertTrue(ParallelZip.extract(updater, zip, target, 4096, LARGE_ZIP_BYTES, 34, () -> false, (ignored) -> {}));
        assertEquals(34, countFiles(target));
        org.junit.Assert.assertArrayEquals(new byte[4096], Files.readAllBytes(new File(target, "last.js").toPath()));
        for (int i : new int[] { 0, 32 }) {
            org.junit.Assert.assertArrayEquals(largeZipPayload(i), Files.readAllBytes(new File(target, "assets/" + i).toPath()));
        }
    }

    // Calls the extractor directly: unzip() would hide a leftover directory by cleaning it up.
    @Test
    public void parallelZipCancelledBeforeWorkersStopsEarly() throws Exception {
        CapgoUpdater updater = largeZipUpdater(false);
        File zip = writeLargeZip("ok.zip", "last.js", "");
        File root = new File(perfTestRoot, "stopped").getCanonicalFile();
        AtomicInteger progress = new AtomicInteger();

        org.junit.Assert.assertThrows(java.util.concurrent.CancellationException.class, () ->
            ParallelZip.extract(updater, zip, root, 4096, 0, 0, () -> true, (ignored) -> progress.incrementAndGet())
        );
        org.junit.Assert.assertFalse(root.exists());

        org.junit.Assert.assertThrows(java.util.concurrent.CancellationException.class, () ->
            ParallelZip.extract(updater, zip, root, 4096, 0, 0, root::exists, (ignored) -> progress.incrementAndGet())
        );
        assertEquals(0, root.list().length);
        assertEquals(0, progress.get());
    }

    @Test
    public void largeArchiveUsesAtMostTwoWorkers() throws Exception {
        for (int processors : new int[] { 1, 2, 4, 8 }) {
            assertEquals(Math.min(2, processors), ParallelZip.workerCount(true, 500, processors));
            assertEquals(Math.min(4, processors), ParallelZip.workerCount(false, 500, processors));
        }

        CapgoUpdater updater = largeZipUpdater(false);
        File large = writeLargeZip("ok.zip", "last.js", "");
        int processors = Runtime.getRuntime().availableProcessors();
        assertWorkers(Math.min(2, processors), updater, large, "large");

        File small = new File(perfTestRoot, "small.zip");
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(small))) {
            for (int i = 0; i < 34; i++) {
                out.putNextEntry(new ZipEntry("assets/" + i));
                out.write(new byte[4096]);
                out.closeEntry();
            }
        }
        assertWorkers(Math.min(4, processors), updater, small, "small");
    }

    // Holds every worker at its first file, so all of them have to show up.
    private void assertWorkers(int expected, CapgoUpdater updater, File zip, String name) throws Exception {
        java.util.Set<Thread> workers = java.util.concurrent.ConcurrentHashMap.newKeySet();
        var release = new java.util.concurrent.CountDownLatch(1);
        ExecutorService runner = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> done = runner.submit(() ->
                ParallelZip.extract(
                    updater,
                    zip,
                    new File(perfTestRoot, name).getCanonicalFile(),
                    4096,
                    0,
                    0,
                    () -> false,
                    (ignored) -> {
                        workers.add(Thread.currentThread());
                        try {
                            release.await();
                        } catch (InterruptedException error) {
                            throw new IllegalStateException(error);
                        }
                    }
                )
            );
            for (int i = 0; i < 1000 && workers.size() < expected; i++) Thread.sleep(10);
            // Time for a worker beyond the limit to appear.
            Thread.sleep(200);
            release.countDown();
            assertTrue(done.get());
            assertEquals(expected, workers.size());
        } finally {
            release.countDown();
            runner.shutdownNow();
        }
    }

    @Test
    public void largeArchiveKeepsOrderedReaderOnLowRamOrLargeIndex() throws Exception {
        CapgoUpdater updater = largeZipUpdater(false);
        CapgoUpdater lowRam = largeZipUpdater(true);
        File target = new File(perfTestRoot, "declined").getCanonicalFile();
        File zip = writeLargeZip("ok.zip", "last.js", "");
        org.junit.Assert.assertFalse(ParallelZip.extract(lowRam, zip, target, 4096, 0, 0, () -> false, (ignored) -> {}));
        assertEquals(34, countFiles(lowRam.unzip("test", zip, "low-ram", 262144, LARGE_ZIP_BYTES, 34)));

        // The declared index size decides before ZipFile loads the directory.
        File index = writeLargeZip("index.zip", "last.js", "x".repeat(ParallelZip.MAX_LARGE_INDEX_BYTES / 33));
        org.junit.Assert.assertFalse(ParallelZip.extract(updater, index, target, 4096, 0, 0, () -> false, (ignored) -> {}));
        org.junit.Assert.assertFalse(target.exists());
        assertEquals(34, countFiles(updater.unzip("test", index, "index", 262144, LARGE_ZIP_BYTES, 34)));
    }

    @Test
    public void truncatedLargeArchiveIsRejectedOnLowRamDevices() throws Exception {
        CapgoUpdater lowRam = largeZipUpdater(true);
        File target = new File(perfTestRoot, "truncated").getCanonicalFile();
        byte[] whole = Files.readAllBytes(writeLargeZip("whole.zip", "last.js", "").toPath());
        // Cut off the central directory: only complete local entries remain, as after an interrupted transfer.
        File truncated = new File(perfTestRoot, "truncated.zip");
        Files.write(truncated.toPath(), Arrays.copyOf(whole, whole.length - 512));
        org.junit.Assert.assertThrows(
            java.util.zip.ZipException.class,
            () -> ParallelZip.extract(lowRam, truncated, target, 4096, 0, 0, () -> false, (ignored) -> {})
        );
        org.junit.Assert.assertFalse(target.exists());
    }

    @Test
    public void largeZip64ArchiveKeepsOrderedReader() throws Exception {
        CapgoUpdater updater = largeZipUpdater(false);
        byte[] plain = Files.readAllBytes(writeLargeZip("plain.zip", "last.js", "").toPath());
        int end = plain.length - 22;
        int size = java.nio.ByteBuffer.wrap(plain)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .getInt(end + 12);
        for (int sentinel : new int[] { 10, 16 }) {
            // Insert a valid ZIP64 end record and locator, then saturate one classic field.
            var zip64 = java.nio.ByteBuffer.allocate(plain.length + 76).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            zip64.put(plain, 0, end);
            zip64
                .putInt(0x06064b50)
                .putLong(44)
                .putShort((short) 45)
                .putShort((short) 45)
                .putInt(0)
                .putInt(0);
            zip64
                .putLong(34)
                .putLong(34)
                .putLong(size)
                .putLong(end - size);
            zip64.putInt(0x07064b50).putInt(0).putLong(end).putInt(1);
            zip64.put(plain, end, 22);
            if (sentinel == 10) zip64.putShort(end + 76 + 10, (short) -1);
            else zip64.putInt(end + 76 + 16, -1);
            File zip = new File(perfTestRoot, "zip64.zip");
            Files.write(zip.toPath(), zip64.array());
            File target = new File(perfTestRoot, "zip64-" + sentinel).getCanonicalFile();
            org.junit.Assert.assertFalse(ParallelZip.extract(updater, zip, target, 4096, 0, 0, () -> false, (ignored) -> {}));
            org.junit.Assert.assertFalse(target.exists());
            assertEquals(34, countFiles(updater.unzip("test", zip, target.getName(), 262144, LARGE_ZIP_BYTES, 34)));
        }
    }

    @Test
    public void largeArchiveValidatesLimitsAndPathsInParallel() throws Exception {
        CapgoUpdater updater = largeZipUpdater(false);
        File zip = writeLargeZip("ok.zip", "last.js", "");
        assertLargeZipRejected(updater, zip, LARGE_ZIP_BYTES - 1, 34, "maximum uncompressed size");
        assertLargeZipRejected(updater, zip, LARGE_ZIP_BYTES, 33, "maximum entry count");
        assertLargeZipRejected(updater, writeLargeZip("path.zip", "../escape.js", ""), LARGE_ZIP_BYTES, 34, "Path traversal");
        org.junit.Assert.assertFalse(new File(perfTestRoot, "escape.js").exists());
    }

    @Test
    public void largeArchiveRejectsUnderstatedSizeCorruptionAndTruncation() throws Exception {
        CapgoUpdater updater = largeZipUpdater(false);
        File zip = writeLargeZip("bad.zip", "last.js", "");
        byte[] good = Files.readAllBytes(zip.toPath());
        var records = java.nio.ByteBuffer.wrap(good).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int directory = records.getInt(good.length - 6);
        int last = directory;
        for (int i = 0; i < 33; i++) last += 46 + records.getShort(last + 28);

        // Both size declarations agree, but the stream inflates past them.
        records.putInt(last + 24, 100);
        records.putInt(directory - 4, 100);
        Files.write(zip.toPath(), good);
        assertLargeZipRejected(updater, zip, LARGE_ZIP_BYTES, 34, "exceeds declared size");
        records.putInt(last + 24, 4096);
        records.putInt(directory - 4, 4096);

        good[good.length / 2] ^= 1;
        Files.write(zip.toPath(), good);
        assertLargeZipRejected(updater, zip, LARGE_ZIP_BYTES, 34, "CRC mismatch");
        good[good.length / 2] ^= 1;

        Files.write(zip.toPath(), Arrays.copyOf(good, good.length - 1024 * 1024));
        org.junit.Assert.assertThrows(IOException.class, () -> updater.unzip("test", zip, "truncated"));
        org.junit.Assert.assertFalse(new File(perfTestRoot, "truncated").exists());
    }

    @Test
    public void cancelledLargeArchiveStopsMidwayAndCleansUp() throws Exception {
        AtomicInteger progress = new AtomicInteger();
        CapgoUpdater updater = largeZipUpdater(false, progress);
        File zip = writeLargeZip("ok.zip", "last.js", "");
        org.junit.Assert.assertThrows(java.util.concurrent.CancellationException.class, () ->
            updater.unzip("test", zip, "cancelled", 4096, () -> progress.get() > 75)
        );
        assertTrue(progress.get() > 75 && progress.get() < 90);
        org.junit.Assert.assertFalse(new File(perfTestRoot, "cancelled").exists());
    }

    @Test
    public void orderedZipFillsBufferBeforeEachWrite() throws Exception {
        CapgoUpdater updater = largeZipUpdater(false);
        byte[] data = new byte[5 * 8192 + 123];
        new java.util.Random(7).nextBytes(data);
        File zip = new File(perfTestRoot, "ordered.zip");
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("app.js"));
            out.write(data);
            out.closeEntry();
        }
        File target = new File(perfTestRoot, "ordered/app.js");
        List<Long> lengths = new ArrayList<>();
        File output = updater.unzip("test", zip, "ordered", 8192, () -> {
            lengths.add(target.length());
            return false;
        });
        // Cancellation is still checked for each small read, while the file grows by whole buffers.
        assertTrue(lengths.size() > 20);
        for (long length : lengths) assertEquals(0, length % 8192);
        org.junit.Assert.assertArrayEquals(data, Files.readAllBytes(new File(output, "app.js").toPath()));
    }

    private static final int LARGE_ZIP_ENTRY_BYTES = 1600 * 1024;
    private static final long LARGE_ZIP_BYTES = 33L * LARGE_ZIP_ENTRY_BYTES + 4096;

    private CapgoUpdater largeZipUpdater(boolean lowRam) throws IOException {
        return largeZipUpdater(lowRam, new AtomicInteger());
    }

    private CapgoUpdater largeZipUpdater(boolean lowRam, AtomicInteger progress) throws IOException {
        if (perfTestRoot == null) perfTestRoot = Files.createTempDirectory("capgo-large").toFile();
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {}

            @Override
            void notifyDownload(String id, int percent) {
                progress.set(percent);
            }
        };
        android.app.ActivityManager manager = mock(android.app.ActivityManager.class);
        org.mockito.Mockito.when(manager.isLowRamDevice()).thenReturn(lowRam);
        updater.appContext = mock(android.content.Context.class);
        org.mockito.Mockito.when(updater.appContext.getSystemService(android.content.Context.ACTIVITY_SERVICE)).thenReturn(manager);
        updater.documentsDir = perfTestRoot;
        return updater;
    }

    private static byte[] largeZipPayload(int index) {
        byte[] payload = new byte[LARGE_ZIP_ENTRY_BYTES];
        Arrays.fill(payload, (byte) index);
        return payload;
    }

    // 33 stored files and one deflated file, just over 48 MiB together.
    private File writeLargeZip(String name, String lastEntry, String comment) throws IOException {
        File zip = new File(perfTestRoot, name);
        try (ZipOutputStream out = new ZipOutputStream(new java.io.BufferedOutputStream(new FileOutputStream(zip)))) {
            for (int i = 0; i < 33; i++) {
                byte[] payload = largeZipPayload(i);
                CRC32 crc = new CRC32();
                crc.update(payload);
                ZipEntry entry = new ZipEntry("assets/" + i);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(payload.length);
                entry.setCrc(crc.getValue());
                if (!comment.isEmpty()) entry.setComment(comment);
                out.putNextEntry(entry);
                out.write(payload);
                out.closeEntry();
            }
            out.putNextEntry(new ZipEntry(lastEntry));
            out.write(new byte[4096]);
            out.closeEntry();
        }
        assertTrue(zip.length() > ParallelZip.SMALL_ARCHIVE_BYTES);
        return zip;
    }

    private void assertLargeZipRejected(CapgoUpdater updater, File zip, long limit, int entries, String reason) throws IOException {
        File target = new File(perfTestRoot, "direct").getCanonicalFile();
        IOException error = org.junit.Assert.assertThrows(IOException.class, () ->
            ParallelZip.extract(updater, zip, target, 4096, limit, entries, () -> false, (ignored) -> {})
        );
        assertTrue(error.getMessage(), error.getMessage().contains(reason));
        org.junit.Assert.assertThrows(IOException.class, () -> updater.unzip("test", zip, "rejected", 4096, limit, entries));
        org.junit.Assert.assertFalse(new File(perfTestRoot, "rejected").exists());
        deleteRecursively(target);
    }

    @Test
    public void compareZipAndManifestInstallBeforeAfter() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        DownloadService.setLogger(mock(Logger.class));
        final File root = Files.createTempDirectory("capgo-install-perf").toFile();
        perfTestRoot = root;

        final File zip = new File(root, "bundle.zip");
        writeStoredZip(zip, ZIP_FILES, ZIP_FILE_BYTES);
        System.out.println(
            "CAPGO_INSTALL_PERF platform=android fixture=zip files=" +
                ZIP_FILES +
                " bytes_each=" +
                ZIP_FILE_BYTES +
                " zip_bytes=" +
                zip.length()
        );

        long[] unzipBefore = new long[RUNS];
        long[] unzipAfter = new long[RUNS];
        for (int i = 0; i < RUNS; i++) {
            unzipBefore[i] = timeUnzip(root, zip, "unzip-before-" + i, OLD_ZIP_BUFFER);
            unzipAfter[i] = timeUnzip(root, zip, "unzip-after-" + i, CryptoCipher.ioBufferBytes());
        }

        final byte[] payload = new byte[ZIP_FILES * ZIP_FILE_BYTES];
        Arrays.fill(payload, (byte) 0x5A);
        long[] writeBefore = new long[RUNS];
        long[] writeAfter = new long[RUNS];
        for (int i = 0; i < RUNS; i++) {
            writeBefore[i] = timeZipWrite(new File(root, "write-before-" + i + ".bin"), payload, OLD_ZIP_BUFFER);
            writeAfter[i] = timeZipWriteHttpBody(new File(root, "write-after-" + i + ".bin"), payload);
        }

        final File builtin = new File(root, "builtin");
        assertTrue(builtin.mkdirs());
        final List<File> sources = new ArrayList<>(MANIFEST_FILES);
        final List<String> hashes = new ArrayList<>(MANIFEST_FILES);
        final byte[] fileBytes = new byte[MANIFEST_FILE_BYTES];
        Arrays.fill(fileBytes, (byte) 0x11);
        for (int i = 0; i < MANIFEST_FILES; i++) {
            fileBytes[0] = (byte) i;
            fileBytes[1] = (byte) (i >> 8);
            fileBytes[2] = (byte) (i >> 16);
            final File source = new File(builtin, "f" + i + ".js");
            Files.write(source.toPath(), fileBytes);
            sources.add(source);
            hashes.add(CryptoCipher.calcChecksum(source));
        }

        long[] manifestBefore = new long[RUNS];
        long[] manifestAfter = new long[RUNS];
        for (int i = 0; i < RUNS; i++) {
            manifestBefore[i] = timeManifestBefore(new File(root, "manifest-before-" + i), sources, hashes);
            manifestAfter[i] = timeManifestAfter(new File(root, "manifest-after-" + i), sources, hashes);
        }

        printResult("android", "unzip_32mb_512files", unzipBefore, unzipAfter);
        printResult("android", "zip_write_32mb", writeBefore, writeAfter);
        printResult("android", "manifest_10k_builtin_copy", manifestBefore, manifestAfter);
    }

    private static long timeUnzip(final File root, final File zip, final String destName, final int bufferSize) throws Exception {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = root;
        final File dest = new File(root, destName);
        deleteRecursively(dest);
        final long start = System.nanoTime();
        final File out = updater.unzip("perf", zip, destName, bufferSize);
        final long elapsed = (System.nanoTime() - start) / 1_000_000L;
        assertEquals(ZIP_FILES, countFiles(out));
        return elapsed;
    }

    private static long timeZipWrite(final File dest, final byte[] payload, final int bufferSize) throws Exception {
        dest.delete();
        final long start = System.nanoTime();
        try (FileOutputStream out = new FileOutputStream(dest); ByteArrayInputStream in = new ByteArrayInputStream(payload)) {
            final byte[] buffer = new byte[bufferSize];
            int n;
            while ((n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
            }
            out.flush();
        }
        final long elapsed = (System.nanoTime() - start) / 1_000_000L;
        assertEquals(payload.length, dest.length());
        return elapsed;
    }

    private static long timeZipWriteHttpBody(final File dest, final byte[] payload) throws Exception {
        dest.delete();
        final long start = System.nanoTime();
        DownloadService.writeHttpBody(dest, new ByteArrayInputStream(payload), 200, 0);
        final long elapsed = (System.nanoTime() - start) / 1_000_000L;
        assertEquals(payload.length, dest.length());
        return elapsed;
    }

    private static long timeManifestBefore(final File destDir, final List<File> sources, final List<String> hashes) throws Exception {
        deleteRecursively(destDir);
        assertTrue(destDir.mkdirs());
        final ExecutorService executor = Executors.newFixedThreadPool(DownloadService.manifestMaxConcurrentFiles());
        final AtomicInteger copied = new AtomicInteger();
        final long start = System.nanoTime();
        final List<Future<?>> futures = new ArrayList<>(sources.size());
        for (int i = 0; i < sources.size(); i++) {
            final File source = sources.get(i);
            final File dest = new File(destDir, source.getName());
            final String expected = hashes.get(i);
            futures.add(
                executor.submit(() -> {
                    try {
                        if (!expected.equalsIgnoreCase(sha256OneKiB(source))) {
                            throw new IOException("checksum mismatch " + source.getName());
                        }
                        DownloadService.copyFileChannel(source, dest);
                        copied.incrementAndGet();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                })
            );
        }
        for (Future<?> future : futures) {
            future.get();
        }
        executor.shutdown();
        final long elapsed = (System.nanoTime() - start) / 1_000_000L;
        assertEquals(MANIFEST_FILES, copied.get());
        return elapsed;
    }

    private static long timeManifestAfter(final File destDir, final List<File> sources, final List<String> hashes) throws Exception {
        deleteRecursively(destDir);
        assertTrue(destDir.mkdirs());
        final ExecutorService executor = Executors.newFixedThreadPool(DownloadService.manifestMaxConcurrentFiles());
        final AtomicInteger copied = new AtomicInteger();
        final long start = System.nanoTime();
        final List<Future<?>> futures = new ArrayList<>(sources.size());
        for (int i = 0; i < sources.size(); i++) {
            final File source = sources.get(i);
            final File dest = new File(destDir, source.getName());
            final String expected = hashes.get(i);
            futures.add(
                executor.submit(() -> {
                    if (!DownloadService.tryCopyBuiltinFile(source, dest, expected)) {
                        throw new RuntimeException("copy failed " + source.getName());
                    }
                    copied.incrementAndGet();
                })
            );
        }
        for (Future<?> future : futures) {
            future.get();
        }
        executor.shutdown();
        final long elapsed = (System.nanoTime() - start) / 1_000_000L;
        assertEquals(MANIFEST_FILES, copied.get());
        return elapsed;
    }

    private static void printResult(final String platform, final String scenario, final long[] before, final long[] after) {
        System.out.println(
            "CAPGO_INSTALL_PERF platform=" +
                platform +
                " scenario=" +
                scenario +
                " before_ms=" +
                median(before) +
                " after_ms=" +
                median(after) +
                " before_runs=" +
                Arrays.toString(before) +
                " after_runs=" +
                Arrays.toString(after)
        );
    }

    private static long median(final long[] values) {
        final long[] copy = Arrays.copyOf(values, values.length);
        Arrays.sort(copy);
        return copy[copy.length / 2];
    }

    private static void writeStoredZip(final File zip, final int fileCount, final int fileBytes) throws IOException {
        final byte[] payload = new byte[fileBytes];
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip))) {
            zos.setMethod(ZipOutputStream.STORED);
            for (int i = 0; i < fileCount; i++) {
                Arrays.fill(payload, (byte) (i & 0xff));
                payload[0] = (byte) i;
                payload[1] = (byte) (i >> 8);
                final ZipEntry entry = new ZipEntry("www/f" + i + ".js");
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(payload.length);
                entry.setCompressedSize(payload.length);
                final CRC32 crc = new CRC32();
                crc.update(payload);
                entry.setCrc(crc.getValue());
                zos.putNextEntry(entry);
                zos.write(payload);
                zos.closeEntry();
            }
        }
    }

    private static String sha256OneKiB(final File file) throws Exception {
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        final byte[] buffer = new byte[OLD_HASH_BUFFER];
        try (FileInputStream in = new FileInputStream(file)) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                digest.update(buffer, 0, n);
            }
        }
        final byte[] bytes = digest.digest();
        final StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }

    private static int countFiles(final File dir) {
        final File[] entries = dir.listFiles();
        if (entries == null) {
            return 0;
        }
        int count = 0;
        for (File entry : entries) {
            if (entry.isDirectory()) {
                count += countFiles(entry);
            } else {
                count++;
            }
        }
        return count;
    }

    @After
    public void tearDown() {
        if (perfTestRoot != null) {
            deleteRecursively(perfTestRoot);
            perfTestRoot = null;
        }
    }

    private static void deleteRecursively(final File file) {
        if (file == null || !file.exists()) {
            return;
        }
        final File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }
}
