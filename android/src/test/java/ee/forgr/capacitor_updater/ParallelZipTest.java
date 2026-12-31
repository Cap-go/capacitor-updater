package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipOutputStream;
import org.junit.After;
import org.junit.Test;

public class ParallelZipTest {

    private File testRoot;

    @After
    public void tearDown() throws Exception {
        if (testRoot != null) {
            deleteRecursively(testRoot);
            testRoot = null;
        }
    }

    private CapgoUpdater createUpdater(File docsDir, List<String> statsEvents) {
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public void sendStats(String action) {
                if (statsEvents != null) statsEvents.add(action);
            }

            @Override
            void notifyDownload(String id, int percent) {}
        };
        updater.documentsDir = docsDir;
        return updater;
    }

    @Test
    public void extractsArchiveLargerThan48MiBWithParallelZip() throws Exception {
        testRoot = Files.createTempDirectory("capgo-pzip-over48m").toFile();
        File zip = new File(testRoot, "over48m.zip");
        // 50 x 1 MiB STORED = 50 MiB (>48 MiB previous hard cap), fast to build and verify.
        final int fileCount = 50;
        final int fileBytes = 1024 * 1024;
        byte[] template = new byte[fileBytes];
        new Random(42).nextBytes(template);
        long[] expectedCrcs = new long[fileCount];

        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip))) {
            zos.setMethod(ZipOutputStream.STORED);
            for (int i = 0; i < fileCount; i++) {
                template[0] = (byte) i;
                template[1] = (byte) (i >> 8);
                template[fileBytes - 1] = (byte) (i ^ 0x5a);
                CRC32 crc = new CRC32();
                crc.update(template);
                expectedCrcs[i] = crc.getValue();

                ZipEntry entry = new ZipEntry("assets/chunk-" + i + ".bin");
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(fileBytes);
                entry.setCompressedSize(fileBytes);
                entry.setCrc(expectedCrcs[i]);
                zos.putNextEntry(entry);
                zos.write(template);
                zos.closeEntry();
            }
        }

        assertTrue("Fixture must exceed 48 MiB, got " + zip.length(), zip.length() > 48L * 1024 * 1024);

        CapgoUpdater updater = createUpdater(testRoot, null);
        File target = new File(testRoot, "out").getCanonicalFile();
        assertTrue(
            ParallelZip.extract(
                updater,
                zip,
                target,
                CryptoCipher.ioBufferBytes(),
                64L * 1024 * 1024,
                fileCount,
                () -> false,
                (ignored) -> {}
            )
        );
        for (int i = 0; i < fileCount; i++) {
            File extracted = new File(target, "assets/chunk-" + i + ".bin");
            assertEquals(fileBytes, extracted.length());
            assertEquals(expectedCrcs[i], fileCrc(extracted));
        }
    }

    @Test
    public void extractsLargeFewerThan32EntryArchivesAndSkipsTinyOnes() throws Exception {
        testRoot = Files.createTempDirectory("capgo-pzip-few-entries").toFile();
        CapgoUpdater updater = createUpdater(testRoot, null);

        // 1) 16 x 128 KiB? Needs >= 1 MiB archive: use 16 x 256 KiB STORED = 4 MiB (<32 entries, >=1 MiB).
        File zip16 = new File(testRoot, "sixteen-large.zip");
        final int count16 = 16;
        final int size16 = 256 * 1024;
        byte[] payload = new byte[size16];
        new Random(17).nextBytes(payload);
        long[] crcs16 = new long[count16];
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip16))) {
            zos.setMethod(ZipOutputStream.STORED);
            for (int i = 0; i < count16; i++) {
                payload[0] = (byte) i;
                CRC32 crc = new CRC32();
                crc.update(payload);
                crcs16[i] = crc.getValue();
                ZipEntry entry = new ZipEntry("assets/big-" + i + ".bin");
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(size16);
                entry.setCompressedSize(size16);
                entry.setCrc(crcs16[i]);
                zos.putNextEntry(entry);
                zos.write(payload);
                zos.closeEntry();
            }
        }
        assertTrue(zip16.length() >= 1024 * 1024);
        File target16 = new File(testRoot, "out16").getCanonicalFile();
        assertTrue(ParallelZip.extract(updater, zip16, target16, 65536, 16L * 1024 * 1024, 32, () -> false, (ignored) -> {}));
        for (int i = 0; i < count16; i++) {
            File f = new File(target16, "assets/big-" + i + ".bin");
            assertEquals(size16, f.length());
            assertEquals(crcs16[i], fileCrc(f));
        }

        // 2) Single-entry large archive (1 x 1.5 MiB) exercises the inline single-worker path.
        File zip1 = new File(testRoot, "single-large.zip");
        byte[] singleData = new byte[1536 * 1024];
        new Random(99).nextBytes(singleData);
        CRC32 singleCrc = new CRC32();
        singleCrc.update(singleData);
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip1))) {
            ZipEntry entry = new ZipEntry("bundle.wasm");
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(singleData.length);
            entry.setCompressedSize(singleData.length);
            entry.setCrc(singleCrc.getValue());
            zos.putNextEntry(entry);
            zos.write(singleData);
            zos.closeEntry();
        }
        File target1 = new File(testRoot, "out1").getCanonicalFile();
        assertTrue(ParallelZip.extract(updater, zip1, target1, 65536, 4L * 1024 * 1024, 10, () -> false, (ignored) -> {}));
        assertArrayEquals(singleData, Files.readAllBytes(new File(target1, "bundle.wasm").toPath()));

        // 3) Small <32-entry archive (<1 MiB) stays on the lightweight ZipInputStream path.
        File tiny = new File(testRoot, "tiny.zip");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tiny))) {
            for (int i = 0; i < 4; i++) {
                zos.putNextEntry(new ZipEntry("f" + i + ".txt"));
                zos.write(("hello-" + i).getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        File tinyTarget = new File(testRoot, "tiny-out").getCanonicalFile();
        assertFalse(ParallelZip.extract(updater, tiny, tinyTarget, 4096, 1024 * 1024, 32, () -> false, (ignored) -> {}));
        assertFalse(tinyTarget.exists());
    }

    @Test
    public void extractsInfoZipExtraFieldsStoredDeflatedDataDescriptorAndLargeExtra() throws Exception {
        testRoot = Files.createTempDirectory("capgo-pzip-extras").toFile();
        CapgoUpdater updater = createUpdater(testRoot, null);

        // 1) Info-ZIP style 0x5455 (UT, 9 bytes) + 0x7875 (ux, 11 bytes) = 28-byte local extra,
        //    mixing directory, STORED, DEFLATED (no descriptor), and DEFLATED (bit-3 descriptor).
        byte[] infoZipLocalExtra = buildInfoZipExtra(9, 11);
        byte[] infoZipCentralExtra = buildInfoZipExtra(5, 11);
        byte[] largeLocalExtra = buildLargeValidExtra(200); // > EXTRA_PREFETCH_BYTES (64)

        List<SyntheticEntry> entries = new ArrayList<>();
        entries.add(SyntheticEntry.directory("www/", infoZipLocalExtra, infoZipCentralExtra));
        entries.add(SyntheticEntry.directory("www/assets/", infoZipLocalExtra, infoZipCentralExtra));
        for (int i = 0; i < 32; i++) {
            byte[] content = ("module-" + i + "-" + "payload".repeat(40 + i)).getBytes(StandardCharsets.UTF_8);
            byte[] localExtra = i == 5 ? largeLocalExtra : infoZipLocalExtra;
            if (i % 3 == 0) {
                entries.add(SyntheticEntry.stored("www/assets/s" + i + ".js", content, localExtra, infoZipCentralExtra));
            } else if (i % 3 == 1) {
                entries.add(SyntheticEntry.deflated("www/assets/d" + i + ".js", content, false, true, localExtra, infoZipCentralExtra));
            } else {
                entries.add(
                    SyntheticEntry.deflated("www/assets/dd" + i + ".js", content, true, i % 2 == 0, localExtra, infoZipCentralExtra)
                );
            }
        }

        File synthZip = new File(testRoot, "infozip-synth.zip");
        writeSyntheticZip(synthZip, entries, "capgo-zip-comment");

        File target = new File(testRoot, "synth-out").getCanonicalFile();
        assertTrue(ParallelZip.extract(updater, synthZip, target, 4096, 16L * 1024 * 1024, 64, () -> false, (ignored) -> {}));
        assertTrue(new File(target, "www/assets").isDirectory());
        for (SyntheticEntry e : entries) {
            if (!e.directory) {
                assertArrayEquals(e.data, Files.readAllBytes(new File(target, e.name).toPath()));
            }
        }

        // 2) Java ZipOutputStream with FileTime (emits 0x5455 local extra + bit-3 data descriptor).
        File tsZip = new File(testRoot, "timestamped.zip");
        FileTime fixedTime = FileTime.fromMillis(1700000000000L);
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tsZip))) {
            for (int i = 0; i < 36; i++) {
                ZipEntry entry = new ZipEntry("www/t" + i + ".js");
                entry.setLastModifiedTime(fixedTime);
                zos.putNextEntry(entry);
                zos.write(("ts-file-" + i).getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        File tsTarget = new File(testRoot, "ts-out").getCanonicalFile();
        assertTrue(ParallelZip.extract(updater, tsZip, tsTarget, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {}));
        for (int i = 0; i < 36; i++) {
            assertEquals(
                "ts-file-" + i,
                new String(Files.readAllBytes(new File(tsTarget, "www/t" + i + ".js").toPath()), java.nio.charset.StandardCharsets.UTF_8)
            );
        }

        // 3) Real Info-ZIP `zip -r` CLI archive if available on this host.
        if (new File("/usr/bin/zip").canExecute()) {
            File stage = new File(testRoot, "cli-stage");
            File www = new File(stage, "www/js");
            assertTrue(www.mkdirs());
            for (int i = 0; i < 34; i++) {
                Files.write(
                    new File(www, "app-" + i + ".js").toPath(),
                    ("console.log(" + i + ");\n".repeat(20)).getBytes(java.nio.charset.StandardCharsets.UTF_8)
                );
            }
            File cliZip = new File(testRoot, "cli-infozip.zip");
            Process proc = new ProcessBuilder("/usr/bin/zip", "-q", "-r", cliZip.getAbsolutePath(), "www").directory(stage).start();
            assertEquals(0, proc.waitFor());
            File cliTarget = new File(testRoot, "cli-out").getCanonicalFile();
            assertTrue(ParallelZip.extract(updater, cliZip, cliTarget, 4096, 4L * 1024 * 1024, 64, () -> false, (ignored) -> {}));
            for (int i = 0; i < 34; i++) {
                assertEquals(
                    "console.log(" + i + ");\n".repeat(20),
                    new String(
                        Files.readAllBytes(new File(cliTarget, "www/js/app-" + i + ".js").toPath()),
                        java.nio.charset.StandardCharsets.UTF_8
                    )
                );
            }
        }
    }

    @Test
    public void validatesExtraFieldTlvHelper() {
        assertTrue(ParallelZip.hasValidNonZip64ExtraFields(new byte[0], 0, 0));
        assertTrue(ParallelZip.hasValidNonZip64ExtraFields(buildInfoZipExtra(9, 11), 0, 28));
        assertTrue(ParallelZip.hasValidNonZip64ExtraFields(buildInfoZipExtra(5, 0), 0, 13));
        assertFalse(ParallelZip.hasValidNonZip64ExtraFields(null, 0, 0));
        // Truncated header (<4 bytes)
        assertFalse(ParallelZip.hasValidNonZip64ExtraFields(new byte[] { 0x55, 0x54, 0x01 }, 0, 3));
        // Subfield length exceeds remaining bytes
        assertFalse(ParallelZip.hasValidNonZip64ExtraFields(new byte[] { 0x55, 0x54, 0x09, 0x00, 0x01, 0x02 }, 0, 6));
        // Unsigned uint16 subfield length (0x8000 must not sign-extend to negative)
        assertFalse(ParallelZip.hasValidNonZip64ExtraFields(new byte[] { 0x55, 0x54, 0x00, (byte) 0x80, 0x01, 0x02 }, 0, 6));
        // ZIP64 tag 0x0001 rejected alone or after valid field
        assertFalse(ParallelZip.hasValidNonZip64ExtraFields(new byte[] { 0x01, 0x00, 0x00, 0x00 }, 0, 4));
        byte[] validThenZip64 = concat(buildTlv(0x5455, new byte[5]), buildTlv(0x0001, new byte[16]));
        assertFalse(ParallelZip.hasValidNonZip64ExtraFields(validThenZip64, 0, validThenZip64.length));
    }

    @Test
    public void rejectsMalformedExtraFieldsAndZip64HeadersBeforeWriting() throws Exception {
        testRoot = Files.createTempDirectory("capgo-pzip-adv-extra").toFile();
        CapgoUpdater updater = createUpdater(testRoot, null);

        // 1) Truncated local extra field (3 bytes)
        assertExtraDeclined(updater, "trunc-local", new byte[] { 0x55, 0x54, 0x01 }, new byte[0]);

        // 2) Local extra subfield declaring more bytes than extraLength
        assertExtraDeclined(updater, "overflow-sub", new byte[] { 0x55, 0x54, 0x20, 0x00, 1, 2, 3, 4 }, new byte[0]);

        // 3) ZIP64 0x0001 in local extra field (after a valid 0x5455 block)
        byte[] localZip64 = concat(buildTlv(0x5455, new byte[5]), buildTlv(0x0001, new byte[16]));
        assertExtraDeclined(updater, "zip64-local", localZip64, new byte[0]);

        // 4) ZIP64 0x0001 in central directory extra field
        assertExtraDeclined(updater, "zip64-central", buildInfoZipExtra(9, 11), buildTlv(0x0001, new byte[16]));

        // 5) Local header extraLength overflowing file size
        File overflowFile = new File(testRoot, "extra-eof-overflow.zip");
        writeSyntheticZip(overflowFile, make32StoredEntries(buildInfoZipExtra(9, 11), new byte[0]), "");
        byte[] raw = Files.readAllBytes(overflowFile.toPath());
        ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort(28, (short) 0xffff);
        Files.write(overflowFile.toPath(), raw);
        File targetOverflow = new File(testRoot, "out-overflow").getCanonicalFile();
        assertFalse(ParallelZip.extract(updater, overflowFile, targetOverflow, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {}));
        assertFalse(targetOverflow.exists());

        // 6) ZIP64 EOCD locator signature 0x07064b50 placed immediately before EOCD
        File zip64Locator = new File(testRoot, "zip64-locator.zip");
        writeSyntheticZip(zip64Locator, make32StoredEntries(buildInfoZipExtra(9, 11), new byte[0]), "");
        byte[] orig = Files.readAllBytes(zip64Locator.toPath());
        int eocdPos = orig.length - 22;
        byte[] withLocator = new byte[orig.length + 20];
        System.arraycopy(orig, 0, withLocator, 0, eocdPos);
        ByteBuffer loc = ByteBuffer.wrap(withLocator).order(ByteOrder.LITTLE_ENDIAN);
        loc.putInt(eocdPos, 0x07064b50);
        System.arraycopy(orig, eocdPos, withLocator, eocdPos + 20, 22);
        Files.write(zip64Locator.toPath(), withLocator);
        File targetLoc = new File(testRoot, "out-loc").getCanonicalFile();
        assertFalse(ParallelZip.extract(updater, zip64Locator, targetLoc, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {}));
        assertFalse(targetLoc.exists());
    }

    @Test
    public void enforcesSecurityInvariantsWithExtraFields() throws Exception {
        testRoot = Files.createTempDirectory("capgo-pzip-security-extra").toFile();
        List<String> stats = new ArrayList<>();
        CapgoUpdater updater = createUpdater(testRoot, stats);
        byte[] infoExtra = buildInfoZipExtra(9, 11);

        // 1) Path traversal with extra fields
        List<SyntheticEntry> traversalEntries = make32StoredEntries(infoExtra, new byte[0]);
        traversalEntries.set(0, SyntheticEntry.stored("../escape.js", "evil".getBytes(StandardCharsets.UTF_8), infoExtra, new byte[0]));
        File traversalZip = new File(testRoot, "traversal.zip");
        writeSyntheticZip(traversalZip, traversalEntries, "");
        stats.clear();
        assertThrows(IOException.class, () -> updater.unzip("sec", traversalZip, "out-trav", 4096, 1024 * 1024, 64));
        assertTrue(stats.contains("canonical_path_fail"));
        assertFalse(new File(testRoot, "out-trav").exists());
        assertFalse(new File(testRoot, "escape.js").exists());

        // 2) Corrupt CRC with extra fields (both payload corruption & local header mismatch)
        List<SyntheticEntry> crcEntries = make32StoredEntries(infoExtra, new byte[0]);
        File corruptPayloadZip = new File(testRoot, "corrupt-payload.zip");
        writeSyntheticZip(corruptPayloadZip, crcEntries, "");
        byte[] bytes = Files.readAllBytes(corruptPayloadZip.toPath());
        int firstDataOffset = 30 + crcEntries.get(0).name.length() + infoExtra.length;
        bytes[firstDataOffset] ^= 0x7f;
        Files.write(corruptPayloadZip.toPath(), bytes);
        assertThrows(IOException.class, () -> updater.unzip("sec", corruptPayloadZip, "out-crc", 4096, 1024 * 1024, 64));
        assertFalse(new File(testRoot, "out-crc").exists());

        // 3) Mismatched local header name with extra fields declines ParallelZip cleanly
        File mismatchNameZip = new File(testRoot, "mismatch-name.zip");
        writeSyntheticZip(mismatchNameZip, make32StoredEntries(infoExtra, new byte[0]), "");
        byte[] mBytes = Files.readAllBytes(mismatchNameZip.toPath());
        mBytes[30] = 'x';
        Files.write(mismatchNameZip.toPath(), mBytes);
        File targetMismatch = new File(testRoot, "out-mismatch").getCanonicalFile();
        assertFalse(ParallelZip.extract(updater, mismatchNameZip, targetMismatch, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {}));
        assertFalse(targetMismatch.exists());

        // 4) Uncompressed size limit (zip bomb gate) with extra fields
        File limitZip = new File(testRoot, "limit.zip");
        writeSyntheticZip(limitZip, make32StoredEntries(infoExtra, new byte[0]), "");
        assertThrows(IOException.class, () -> updater.unzip("sec", limitZip, "out-limit", 4096, 10L, 64));
        assertFalse(new File(testRoot, "out-limit").exists());
        assertThrows(IOException.class, () -> updater.unzip("sec", limitZip, "out-maxentries", 4096, 1024 * 1024, 10));
        assertFalse(new File(testRoot, "out-maxentries").exists());
    }

    @Test
    public void rejectsArchivesWithTrailingBytesAfterEocdAndOversizedCentralDirectory() throws Exception {
        testRoot = Files.createTempDirectory("capgo-pzip-trailing-eocd").toFile();
        CapgoUpdater updater = createUpdater(testRoot, null);
        byte[] infoExtra = buildInfoZipExtra(9, 11);

        // 1) Normal 32-entry archive succeeds in ParallelZip, but adding 1 trailing byte after EOCD
        //    must be rejected by ParallelZip and safely handled by ZipInputStream fallback.
        List<SyntheticEntry> entries = make32StoredEntries(infoExtra, new byte[0]);
        File cleanZip = new File(testRoot, "clean.zip");
        writeSyntheticZip(cleanZip, entries, "");
        File cleanTarget = new File(testRoot, "clean-out").getCanonicalFile();
        assertTrue(ParallelZip.extract(updater, cleanZip, cleanTarget, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {}));

        File trailingZip = new File(testRoot, "trailing.zip");
        byte[] cleanBytes = Files.readAllBytes(cleanZip.toPath());
        byte[] trailingBytes = Arrays.copyOf(cleanBytes, cleanBytes.length + 1);
        trailingBytes[cleanBytes.length] = 0x7f;
        Files.write(trailingZip.toPath(), trailingBytes);
        File trailingTarget = new File(testRoot, "trailing-out").getCanonicalFile();
        assertFalse(ParallelZip.extract(updater, trailingZip, trailingTarget, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {}));
        assertFalse(trailingTarget.exists());

        File fallbackOut = updater.unzip("fallback", trailingZip, "fallback-out", 4096, 1024 * 1024, 64);
        assertEquals(
            "entry-content-0",
            new String(Files.readAllBytes(new File(fallbackOut, "www/f0.js").toPath()), java.nio.charset.StandardCharsets.UTF_8)
        );
        assertEquals(
            "entry-content-31",
            new String(Files.readAllBytes(new File(fallbackOut, "www/f31.js").toPath()), java.nio.charset.StandardCharsets.UTF_8)
        );

        // 2) Archive whose central directory exceeds 16 MiB (280 * 60 KiB central comments ~= 16.8 MiB)
        //    must be rejected both cleanly and when trailing bytes are appended after EOCD.
        File oversizedCenZip = new File(testRoot, "oversized-cen.zip");
        writeOversizedCenZip(oversizedCenZip, 280, 60_000, new byte[0]);
        File oversizedTarget = new File(testRoot, "oversized-out").getCanonicalFile();
        assertFalse(
            ParallelZip.extract(updater, oversizedCenZip, oversizedTarget, 4096, 16L * 1024 * 1024, 512, () -> false, (ignored) -> {})
        );
        assertFalse(oversizedTarget.exists());

        File oversizedTrailingZip = new File(testRoot, "oversized-cen-trailing.zip");
        writeOversizedCenZip(oversizedTrailingZip, 280, 60_000, new byte[] { 0x01 });
        File oversizedTrailingTarget = new File(testRoot, "oversized-trailing-out").getCanonicalFile();
        assertFalse(
            ParallelZip.extract(
                updater,
                oversizedTrailingZip,
                oversizedTrailingTarget,
                4096,
                16L * 1024 * 1024,
                512,
                () -> false,
                (ignored) -> {}
            )
        );
        assertFalse(oversizedTrailingTarget.exists());

        // Fallback streaming ZipInputStream enforces maxEntries without indexing the >16 MiB CEN.
        assertThrows(IOException.class, () -> updater.unzip("over-cap", oversizedTrailingZip, "over-cap-out", 4096, 16L * 1024 * 1024, 10));
        assertFalse(new File(testRoot, "over-cap-out").exists());
    }

    @Test
    public void rejectsTruncatedStoredArchiveAndCleansUpDestination() throws Exception {
        testRoot = Files.createTempDirectory("capgo-pzip-trunc-stored").toFile();
        List<String> stats = new ArrayList<>();
        CapgoUpdater updater = createUpdater(testRoot, stats);

        // Build a 32-entry STORED archive with index.html first, then truncate after
        // 31 complete entries and 5 bytes of the final (32nd) local file header.
        List<SyntheticEntry> entries = new ArrayList<>();
        entries.add(SyntheticEntry.stored("index.html", "<html>ok</html>".getBytes(StandardCharsets.UTF_8), new byte[0], new byte[0]));
        for (int i = 1; i < 32; i++) {
            entries.add(
                SyntheticEntry.stored("www/asset-" + i + ".js", ("asset-" + i).getBytes(StandardCharsets.UTF_8), new byte[0], new byte[0])
            );
        }
        File fullZip = new File(testRoot, "full32.zip");
        writeSyntheticZip(fullZip, entries, "");
        byte[] fullBytes = Files.readAllBytes(fullZip.toPath());

        int offsetOfLastLocalHeader = 0;
        for (int i = 0; i < 31; i++) {
            SyntheticEntry e = entries.get(i);
            offsetOfLastLocalHeader += 30 + e.name.getBytes(StandardCharsets.UTF_8).length + e.localExtra.length + e.compressed.length;
        }
        assertEquals(0x04034b50, ByteBuffer.wrap(fullBytes).order(ByteOrder.LITTLE_ENDIAN).getInt(offsetOfLastLocalHeader));

        File truncatedZip = new File(testRoot, "truncated32.zip");
        Files.write(truncatedZip.toPath(), Arrays.copyOf(fullBytes, offsetOfLastLocalHeader + 5));

        File parallelTarget = new File(testRoot, "parallel-trunc-out").getCanonicalFile();
        assertThrows(ZipException.class, () ->
            ParallelZip.extract(updater, truncatedZip, parallelTarget, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {})
        );
        assertFalse(parallelTarget.exists());

        stats.clear();
        assertThrows(IOException.class, () -> updater.unzip("trunc", truncatedZip, "unzip-trunc-out", 4096, 1024 * 1024, 64));
        assertTrue(stats.contains("unzip_fail"));
        assertFalse(new File(testRoot, "unzip-trunc-out").exists());
    }

    @Test
    public void rejectsCorruptCentralDirectorySignatureAndCleansUpDestination() throws Exception {
        testRoot = Files.createTempDirectory("capgo-pzip-corrupt-cen-sig").toFile();
        List<String> stats = new ArrayList<>();
        CapgoUpdater updater = createUpdater(testRoot, stats);

        File zip = new File(testRoot, "corrupt-cen-sig.zip");
        writeSyntheticZip(zip, make32StoredEntries(new byte[0], new byte[0]), "");
        byte[] bytes = Files.readAllBytes(zip.toPath());
        int eocdPos = bytes.length - 22;
        int cenOffset = ByteBuffer.wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .getInt(eocdPos + 16);
        assertEquals(0x02014b50, ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(cenOffset));

        // Corrupt the first central directory header signature while keeping EOCD intact.
        bytes[cenOffset] ^= 0x7f;
        Files.write(zip.toPath(), bytes);

        File parallelTarget = new File(testRoot, "parallel-corrupt-cen-out").getCanonicalFile();
        assertThrows(ZipException.class, () ->
            ParallelZip.extract(updater, zip, parallelTarget, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {})
        );
        assertFalse(parallelTarget.exists());

        stats.clear();
        assertThrows(IOException.class, () -> updater.unzip("corrupt-cen", zip, "unzip-corrupt-cen-out", 4096, 1024 * 1024, 64));
        assertTrue(stats.contains("unzip_fail"));
        assertFalse(new File(testRoot, "unzip-corrupt-cen-out").exists());
    }

    @Test
    public void rejectsTruncatedArchiveWithEmbeddedCenAndEocdPayloadBytes() throws Exception {
        testRoot = Files.createTempDirectory("capgo-pzip-embedded-eocd").toFile();
        List<String> stats = new ArrayList<>();
        CapgoUpdater updater = createUpdater(testRoot, stats);

        // 1) Exact probe: 32-entry STORED archive with index.html first; entry 2 has a 160-byte
        //    payload with 0x02014b50 at offset 0 and EOCD-shaped bytes at offset 64
        //    (diskEntries=1, totalEntries=1, cenSize=64, cenOffset=0, commentLen=0),
        //    truncated after 31 complete entries and 5 bytes of the 32nd header.
        byte[] embeddedPayload = new byte[160];
        ByteBuffer emb = ByteBuffer.wrap(embeddedPayload).order(ByteOrder.LITTLE_ENDIAN);
        emb.putInt(0, 0x02014b50);
        emb.putInt(64, 0x06054b50);
        emb.putShort(64 + 8, (short) 1);
        emb.putShort(64 + 10, (short) 1);
        emb.putInt(64 + 12, 64);
        emb.putInt(64 + 16, 0);
        emb.putShort(64 + 20, (short) 0);

        List<SyntheticEntry> entries = new ArrayList<>();
        entries.add(SyntheticEntry.stored("index.html", "<html>ok</html>".getBytes(StandardCharsets.UTF_8), new byte[0], new byte[0]));
        entries.add(SyntheticEntry.stored("www/embedded.bin", embeddedPayload, new byte[0], new byte[0]));
        for (int i = 2; i < 32; i++) {
            entries.add(
                SyntheticEntry.stored("www/asset-" + i + ".js", ("asset-" + i).getBytes(StandardCharsets.UTF_8), new byte[0], new byte[0])
            );
        }
        File fullZip = new File(testRoot, "embedded-full.zip");
        writeSyntheticZip(fullZip, entries, "");
        byte[] fullBytes = Files.readAllBytes(fullZip.toPath());
        int lastLocalHeaderOffset = 0;
        for (int i = 0; i < 31; i++) {
            SyntheticEntry e = entries.get(i);
            lastLocalHeaderOffset += 30 + e.name.getBytes(StandardCharsets.UTF_8).length + e.localExtra.length + e.compressed.length;
        }
        File truncatedEmbeddedZip = new File(testRoot, "embedded-trunc.zip");
        Files.write(truncatedEmbeddedZip.toPath(), Arrays.copyOf(fullBytes, lastLocalHeaderOffset + 5));

        File parallelTarget = new File(testRoot, "parallel-embedded-out").getCanonicalFile();
        assertThrows(ZipException.class, () ->
            ParallelZip.extract(updater, truncatedEmbeddedZip, parallelTarget, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {})
        );
        assertFalse(parallelTarget.exists());

        stats.clear();
        assertThrows(IOException.class, () ->
            updater.unzip("embedded-trunc", truncatedEmbeddedZip, "unzip-embedded-out", 4096, 1024 * 1024, 64)
        );
        assertTrue(stats.contains("unzip_fail"));
        assertFalse(new File(testRoot, "unzip-embedded-out").exists());

        // 2) Harder probe: embedded payload sets cenOffset == outerFileOffset(payload[0])
        //    and puts a valid-looking 64-byte CEN entry pointing localHeaderOffset=0 at outer entry 0.
        int entry2PayloadOffset = 30 + "index.html".length() + "<html>ok</html>".length() + (30 + "www/embedded.bin".length());
        byte[] craftedPayload = new byte[160];
        ByteBuffer crafted = ByteBuffer.wrap(craftedPayload).order(ByteOrder.LITTLE_ENDIAN);
        crafted.putInt(0, 0x02014b50);
        crafted.putShort(10, (short) ZipEntry.STORED);
        crafted.putInt(20, "<html>ok</html>".length());
        crafted.putInt(24, "<html>ok</html>".length());
        crafted.putShort(28, (short) 18); // 46 + 18 == 64 == cenSize
        crafted.putInt(42, 0); // points to outer entry 0 local header
        crafted.putInt(64, 0x06054b50);
        crafted.putShort(64 + 8, (short) 1);
        crafted.putShort(64 + 10, (short) 1);
        crafted.putInt(64 + 12, 64);
        crafted.putInt(64 + 16, entry2PayloadOffset);
        crafted.putShort(64 + 20, (short) 0);

        entries.set(1, SyntheticEntry.stored("www/embedded.bin", craftedPayload, new byte[0], new byte[0]));
        File fullCraftedZip = new File(testRoot, "crafted-full.zip");
        writeSyntheticZip(fullCraftedZip, entries, "");
        byte[] fullCraftedBytes = Files.readAllBytes(fullCraftedZip.toPath());
        File truncatedCraftedZip = new File(testRoot, "crafted-trunc.zip");
        Files.write(truncatedCraftedZip.toPath(), Arrays.copyOf(fullCraftedBytes, lastLocalHeaderOffset + 5));

        stats.clear();
        assertThrows(IOException.class, () ->
            updater.unzip("crafted-trunc", truncatedCraftedZip, "unzip-crafted-out", 4096, 1024 * 1024, 64)
        );
        assertTrue(stats.contains("unzip_fail"));
        assertFalse(new File(testRoot, "unzip-crafted-out").exists());
    }

    @Test
    public void rejectsUnlocatableOrMalformedEocdLayoutsBeforeZipFile() throws Exception {
        testRoot = Files.createTempDirectory("capgo-pzip-bad-eocd").toFile();
        CapgoUpdater updater = createUpdater(testRoot, null);

        // 1) Truncated (<22 bytes) and non-ZIP garbage (>=22 bytes) throw ZipException (missing EOCD)
        File truncated = new File(testRoot, "truncated.zip");
        Files.write(truncated.toPath(), new byte[] { 0x50, 0x4b, 0x03, 0x04, 0x00 });
        File truncTarget = new File(testRoot, "trunc-out").getCanonicalFile();
        assertThrows(ZipException.class, () ->
            ParallelZip.extract(updater, truncated, truncTarget, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {})
        );
        assertFalse(truncTarget.exists());
        assertThrows(IOException.class, () -> updater.unzip("trunc-tiny", truncated, "trunc-unzip-out", 4096, 1024 * 1024, 64));
        assertFalse(new File(testRoot, "trunc-unzip-out").exists());

        File garbage = new File(testRoot, "garbage.zip");
        byte[] junk = new byte[128];
        Arrays.fill(junk, (byte) 'A');
        Files.write(garbage.toPath(), junk);
        File junkTarget = new File(testRoot, "junk-out").getCanonicalFile();
        assertThrows(ZipException.class, () ->
            ParallelZip.extract(updater, garbage, junkTarget, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {})
        );
        assertFalse(junkTarget.exists());
        assertThrows(IOException.class, () -> updater.unzip("junk", garbage, "junk-unzip-out", 4096, 1024 * 1024, 64));
        assertFalse(new File(testRoot, "junk-unzip-out").exists());

        // 2) Trailing data beyond bounded EOCD search window (>65,535 bytes) throws ZipException
        File baseZip = new File(testRoot, "base.zip");
        writeSyntheticZip(baseZip, make32StoredEntries(new byte[0], new byte[0]), "");
        byte[] baseBytes = Files.readAllBytes(baseZip.toPath());
        int eocdPos = baseBytes.length - 22;

        byte[] beyondWindow = Arrays.copyOf(baseBytes, baseBytes.length + 70_000);
        File beyondWindowZip = new File(testRoot, "beyond-window.zip");
        Files.write(beyondWindowZip.toPath(), beyondWindow);
        File beyondTarget = new File(testRoot, "beyond-out").getCanonicalFile();
        assertThrows(ZipException.class, () ->
            ParallelZip.extract(updater, beyondWindowZip, beyondTarget, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {})
        );
        assertFalse(beyondTarget.exists());

        // 3) Genuine ZIP64 EOCD + locator + trailing bytes still declines cleanly (returns false, no ZipFile indexing)
        ByteBuffer baseEocd = ByteBuffer.wrap(baseBytes).order(ByteOrder.LITTLE_ENDIAN);
        long baseCenSize = Integer.toUnsignedLong(baseEocd.getInt(eocdPos + 12));
        long baseCenOffset = Integer.toUnsignedLong(baseEocd.getInt(eocdPos + 16));
        byte[] withZip64AndTrailing = new byte[baseBytes.length + 56 + 20 + 4];
        System.arraycopy(baseBytes, 0, withZip64AndTrailing, 0, eocdPos);
        ByteBuffer z64Buf = ByteBuffer.wrap(withZip64AndTrailing).order(ByteOrder.LITTLE_ENDIAN);
        // 56-byte ZIP64 End of Central Directory Record at eocdPos
        z64Buf.putInt(eocdPos, 0x06064b50);
        z64Buf.putLong(eocdPos + 4, 44L);
        z64Buf.putShort(eocdPos + 12, (short) 45);
        z64Buf.putShort(eocdPos + 14, (short) 45);
        z64Buf.putInt(eocdPos + 16, 0);
        z64Buf.putInt(eocdPos + 20, 0);
        z64Buf.putLong(eocdPos + 24, 32L);
        z64Buf.putLong(eocdPos + 32, 32L);
        z64Buf.putLong(eocdPos + 40, baseCenSize);
        z64Buf.putLong(eocdPos + 48, baseCenOffset);
        // 20-byte ZIP64 End of Central Directory Locator at eocdPos + 56
        int locatorPos = eocdPos + 56;
        z64Buf.putInt(locatorPos, 0x07064b50);
        z64Buf.putInt(locatorPos + 4, 0);
        z64Buf.putLong(locatorPos + 8, eocdPos);
        z64Buf.putInt(locatorPos + 16, 1);
        System.arraycopy(baseBytes, eocdPos, withZip64AndTrailing, locatorPos + 20, 22);
        withZip64AndTrailing[withZip64AndTrailing.length - 1] = 0x5a;
        File zip64TrailingZip = new File(testRoot, "zip64-trailing.zip");
        Files.write(zip64TrailingZip.toPath(), withZip64AndTrailing);
        File zip64TrailingTarget = new File(testRoot, "zip64-trailing-out").getCanonicalFile();
        assertFalse(
            ParallelZip.extract(updater, zip64TrailingZip, zip64TrailingTarget, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {})
        );
        assertFalse(zip64TrailingTarget.exists());

        // 4) Multi-disk EOCD (diskNumber = 1) — both clean and with trailing byte(s) — and mismatched diskEntries != totalEntries
        byte[] multiDisk = baseBytes.clone();
        ByteBuffer.wrap(multiDisk)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(eocdPos + 4, (short) 1);
        File multiDiskZip = new File(testRoot, "multidisk.zip");
        Files.write(multiDiskZip.toPath(), multiDisk);
        File multiDiskTarget = new File(testRoot, "multidisk-out").getCanonicalFile();
        assertFalse(ParallelZip.extract(updater, multiDiskZip, multiDiskTarget, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {}));
        assertFalse(multiDiskTarget.exists());

        // Trailing-byte variant with a complete 1-entry STORED archive + diskNumber = 1 + 1 trailing byte
        File singleEntryZip = new File(testRoot, "single-multidisk-base.zip");
        writeSyntheticZip(
            singleEntryZip,
            List.of(
                SyntheticEntry.stored("index.html", "<html>multidisk</html>".getBytes(StandardCharsets.UTF_8), new byte[0], new byte[0])
            ),
            ""
        );
        byte[] singleBase = Files.readAllBytes(singleEntryZip.toPath());
        byte[] singleMultiDiskTrailing = Arrays.copyOf(singleBase, singleBase.length + 1);
        ByteBuffer.wrap(singleMultiDiskTrailing)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(singleBase.length - 22 + 4, (short) 1);
        singleMultiDiskTrailing[singleBase.length] = 0x2a;
        File singleMultiDiskTrailingZip = new File(testRoot, "single-multidisk-trailing.zip");
        Files.write(singleMultiDiskTrailingZip.toPath(), singleMultiDiskTrailing);
        File singleMultiDiskTarget = new File(testRoot, "single-multidisk-out").getCanonicalFile();
        assertFalse(
            ParallelZip.extract(
                updater,
                singleMultiDiskTrailingZip,
                singleMultiDiskTarget,
                4096,
                1024 * 1024,
                64,
                () -> false,
                (ignored) -> {}
            )
        );
        assertFalse(singleMultiDiskTarget.exists());
        File singleMultiDiskUnzipOut = updater.unzip(
            "multidisk-trailing",
            singleMultiDiskTrailingZip,
            "single-multidisk-unzip-out",
            4096,
            1024 * 1024,
            64
        );
        assertEquals(
            "<html>multidisk</html>",
            new String(
                Files.readAllBytes(new File(singleMultiDiskUnzipOut, "index.html").toPath()),
                java.nio.charset.StandardCharsets.UTF_8
            )
        );

        byte[] mismatchCount = baseBytes.clone();
        ByteBuffer.wrap(mismatchCount)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(eocdPos + 8, (short) 31);
        File mismatchCountZip = new File(testRoot, "mismatch-count.zip");
        Files.write(mismatchCountZip.toPath(), mismatchCount);
        File mismatchCountTarget = new File(testRoot, "mismatch-count-out").getCanonicalFile();
        assertFalse(
            ParallelZip.extract(updater, mismatchCountZip, mismatchCountTarget, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {})
        );
        assertFalse(mismatchCountTarget.exists());

        // 5) Fake EOCD appended inside ZIP comment with bogus cenOffset
        ByteBuffer fakeEocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        fakeEocd.putInt(0x06054b50);
        fakeEocd.putShort((short) 0);
        fakeEocd.putShort((short) 0);
        fakeEocd.putShort((short) 1);
        fakeEocd.putShort((short) 1);
        fakeEocd.putInt(64);
        fakeEocd.putInt(0);
        fakeEocd.putShort((short) 0);
        byte[] withFakeComment = Arrays.copyOf(baseBytes, baseBytes.length + 22);
        ByteBuffer.wrap(withFakeComment)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(eocdPos + 20, (short) 22);
        System.arraycopy(fakeEocd.array(), 0, withFakeComment, baseBytes.length, 22);
        File fakeCommentZip = new File(testRoot, "fake-comment-eocd.zip");
        Files.write(fakeCommentZip.toPath(), withFakeComment);
        File fakeCommentTarget = new File(testRoot, "fake-comment-out").getCanonicalFile();
        assertFalse(ParallelZip.extract(updater, fakeCommentZip, fakeCommentTarget, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {}));
        assertFalse(fakeCommentTarget.exists());
    }

    private void assertExtraDeclined(CapgoUpdater updater, String label, byte[] badLocalExtra, byte[] badCentralExtra) throws Exception {
        List<SyntheticEntry> entries = make32StoredEntries(buildInfoZipExtra(9, 11), new byte[0]);
        entries.set(
            3,
            SyntheticEntry.stored("www/bad.js", "bad-extra-entry".getBytes(StandardCharsets.UTF_8), badLocalExtra, badCentralExtra)
        );
        File zip = new File(testRoot, label + ".zip");
        writeSyntheticZip(zip, entries, "");
        File target = new File(testRoot, "out-" + label).getCanonicalFile();
        assertFalse(
            "Expected ParallelZip to decline " + label,
            ParallelZip.extract(updater, zip, target, 4096, 1024 * 1024, 64, () -> false, (ignored) -> {})
        );
        assertFalse(target.exists());
    }

    private static List<SyntheticEntry> make32StoredEntries(byte[] localExtra, byte[] centralExtra) {
        List<SyntheticEntry> list = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            byte[] content = ("entry-content-" + i).getBytes(StandardCharsets.UTF_8);
            list.add(SyntheticEntry.stored("www/f" + i + ".js", content, localExtra, centralExtra));
        }
        return list;
    }

    private static byte[] buildInfoZipExtra(int utLen, int uxLen) {
        byte[] ut = new byte[utLen];
        if (utLen > 0) ut[0] = 0x03;
        byte[] ux = new byte[uxLen];
        if (uxLen > 0) ux[0] = 0x01;
        return concat(buildTlv(0x5455, ut), buildTlv(0x7875, ux));
    }

    private static byte[] buildLargeValidExtra(int targetMinBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] block = new byte[32];
        Arrays.fill(block, (byte) 0x42);
        while (out.size() < targetMinBytes) {
            byte[] tlv = buildTlv(0x5455, block);
            out.write(tlv, 0, tlv.length);
        }
        return out.toByteArray();
    }

    private static byte[] buildTlv(int headerId, byte[] payload) {
        ByteBuffer buf = ByteBuffer.allocate(4 + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) headerId);
        buf.putShort((short) payload.length);
        buf.put(payload);
        return buf.array();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] res = new byte[a.length + b.length];
        System.arraycopy(a, 0, res, 0, a.length);
        System.arraycopy(b, 0, res, a.length, b.length);
        return res;
    }

    private static long fileCrc(File file) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(Files.readAllBytes(file.toPath()));
        return crc.getValue();
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }

    private static final class SyntheticEntry {

        final String name;
        final boolean directory;
        final int method;
        final boolean dataDescriptor;
        final boolean signedDescriptor;
        final byte[] data;
        final byte[] compressed;
        final long crc;
        final byte[] localExtra;
        final byte[] centralExtra;

        private SyntheticEntry(
            String name,
            boolean directory,
            int method,
            boolean dataDescriptor,
            boolean signedDescriptor,
            byte[] data,
            byte[] compressed,
            long crc,
            byte[] localExtra,
            byte[] centralExtra
        ) {
            this.name = name;
            this.directory = directory;
            this.method = method;
            this.dataDescriptor = dataDescriptor;
            this.signedDescriptor = signedDescriptor;
            this.data = data;
            this.compressed = compressed;
            this.crc = crc;
            this.localExtra = localExtra;
            this.centralExtra = centralExtra;
        }

        static SyntheticEntry directory(String name, byte[] localExtra, byte[] centralExtra) {
            return new SyntheticEntry(name, true, ZipEntry.STORED, false, false, new byte[0], new byte[0], 0L, localExtra, centralExtra);
        }

        static SyntheticEntry stored(String name, byte[] data, byte[] localExtra, byte[] centralExtra) {
            CRC32 crc = new CRC32();
            crc.update(data);
            return new SyntheticEntry(name, false, ZipEntry.STORED, false, false, data, data, crc.getValue(), localExtra, centralExtra);
        }

        static SyntheticEntry deflated(
            String name,
            byte[] data,
            boolean dataDescriptor,
            boolean signedDescriptor,
            byte[] localExtra,
            byte[] centralExtra
        ) {
            CRC32 crc = new CRC32();
            crc.update(data);
            Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
            try {
                deflater.setInput(data);
                deflater.finish();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                while (!deflater.finished()) {
                    int n = deflater.deflate(buf);
                    out.write(buf, 0, n);
                }
                return new SyntheticEntry(
                    name,
                    false,
                    ZipEntry.DEFLATED,
                    dataDescriptor,
                    signedDescriptor,
                    data,
                    out.toByteArray(),
                    crc.getValue(),
                    localExtra,
                    centralExtra
                );
            } finally {
                deflater.end();
            }
        }
    }

    private static void writeSyntheticZip(File dest, List<SyntheticEntry> entries, String comment) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int[] localOffsets = new int[entries.size()];
        for (int i = 0; i < entries.size(); i++) {
            SyntheticEntry e = entries.get(i);
            localOffsets[i] = out.size();
            byte[] nameBytes = e.name.getBytes(StandardCharsets.UTF_8);
            int flags = 0x0800 | (e.dataDescriptor ? 0x0008 : 0);
            ByteBuffer lfh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
            lfh.putInt(0x04034b50);
            lfh.putShort((short) 20);
            lfh.putShort((short) flags);
            lfh.putShort((short) e.method);
            lfh.putShort((short) 0);
            lfh.putShort((short) 0);
            lfh.putInt(e.dataDescriptor ? 0 : (int) e.crc);
            lfh.putInt(e.dataDescriptor ? 0 : e.compressed.length);
            lfh.putInt(e.dataDescriptor ? 0 : e.data.length);
            lfh.putShort((short) nameBytes.length);
            lfh.putShort((short) e.localExtra.length);
            out.write(lfh.array());
            out.write(nameBytes);
            out.write(e.localExtra);
            out.write(e.compressed);
            if (e.dataDescriptor) {
                ByteBuffer dd = ByteBuffer.allocate(e.signedDescriptor ? 16 : 12).order(ByteOrder.LITTLE_ENDIAN);
                if (e.signedDescriptor) dd.putInt(0x08074b50);
                dd.putInt((int) e.crc);
                dd.putInt(e.compressed.length);
                dd.putInt(e.data.length);
                out.write(dd.array());
            }
        }
        int cenStart = out.size();
        for (int i = 0; i < entries.size(); i++) {
            SyntheticEntry e = entries.get(i);
            byte[] nameBytes = e.name.getBytes(StandardCharsets.UTF_8);
            int flags = 0x0800 | (e.dataDescriptor ? 0x0008 : 0);
            ByteBuffer cdh = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN);
            cdh.putInt(0x02014b50);
            cdh.putShort((short) 20);
            cdh.putShort((short) 20);
            cdh.putShort((short) flags);
            cdh.putShort((short) e.method);
            cdh.putShort((short) 0);
            cdh.putShort((short) 0);
            cdh.putInt((int) e.crc);
            cdh.putInt(e.compressed.length);
            cdh.putInt(e.data.length);
            cdh.putShort((short) nameBytes.length);
            cdh.putShort((short) e.centralExtra.length);
            cdh.putShort((short) 0);
            cdh.putShort((short) 0);
            cdh.putShort((short) 0);
            cdh.putInt(0);
            cdh.putInt(localOffsets[i]);
            out.write(cdh.array());
            out.write(nameBytes);
            out.write(e.centralExtra);
        }
        int cenSize = out.size() - cenStart;
        byte[] commentBytes = comment.getBytes(StandardCharsets.UTF_8);
        ByteBuffer eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        eocd.putInt(0x06054b50);
        eocd.putShort((short) 0);
        eocd.putShort((short) 0);
        eocd.putShort((short) entries.size());
        eocd.putShort((short) entries.size());
        eocd.putInt(cenSize);
        eocd.putInt(cenStart);
        eocd.putShort((short) commentBytes.length);
        out.write(eocd.array());
        out.write(commentBytes);
        Files.write(dest.toPath(), out.toByteArray());
    }

    private static void writeOversizedCenZip(File dest, int entryCount, int centralCommentLen, byte[] trailingBytes) throws IOException {
        byte[] payload = "x".getBytes(StandardCharsets.UTF_8);
        CRC32 crc = new CRC32();
        crc.update(payload);
        long crcVal = crc.getValue();
        byte[] centralComment = new byte[centralCommentLen];
        Arrays.fill(centralComment, (byte) 'C');

        int[] localOffsets = new int[entryCount];
        long offset = 0;
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(dest), 65536)) {
            for (int i = 0; i < entryCount; i++) {
                localOffsets[i] = (int) offset;
                byte[] nameBytes = ("www/c" + i + ".txt").getBytes(StandardCharsets.UTF_8);
                ByteBuffer lfh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
                lfh.putInt(0x04034b50);
                lfh.putShort((short) 20);
                lfh.putShort((short) 0x0800);
                lfh.putShort((short) ZipEntry.STORED);
                lfh.putShort((short) 0);
                lfh.putShort((short) 0);
                lfh.putInt((int) crcVal);
                lfh.putInt(payload.length);
                lfh.putInt(payload.length);
                lfh.putShort((short) nameBytes.length);
                lfh.putShort((short) 0);
                out.write(lfh.array());
                out.write(nameBytes);
                out.write(payload);
                offset += 30L + nameBytes.length + payload.length;
            }
            long cenStart = offset;
            for (int i = 0; i < entryCount; i++) {
                byte[] nameBytes = ("www/c" + i + ".txt").getBytes(StandardCharsets.UTF_8);
                ByteBuffer cdh = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN);
                cdh.putInt(0x02014b50);
                cdh.putShort((short) 20);
                cdh.putShort((short) 20);
                cdh.putShort((short) 0x0800);
                cdh.putShort((short) ZipEntry.STORED);
                cdh.putShort((short) 0);
                cdh.putShort((short) 0);
                cdh.putInt((int) crcVal);
                cdh.putInt(payload.length);
                cdh.putInt(payload.length);
                cdh.putShort((short) nameBytes.length);
                cdh.putShort((short) 0);
                cdh.putShort((short) centralComment.length);
                cdh.putShort((short) 0);
                cdh.putShort((short) 0);
                cdh.putInt(0);
                cdh.putInt(localOffsets[i]);
                out.write(cdh.array());
                out.write(nameBytes);
                out.write(centralComment);
                offset += 46L + nameBytes.length + centralComment.length;
            }
            long cenSize = offset - cenStart;
            ByteBuffer eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
            eocd.putInt(0x06054b50);
            eocd.putShort((short) 0);
            eocd.putShort((short) 0);
            eocd.putShort((short) entryCount);
            eocd.putShort((short) entryCount);
            eocd.putInt((int) cenSize);
            eocd.putInt((int) cenStart);
            eocd.putShort((short) 0);
            out.write(eocd.array());
            if (trailingBytes.length > 0) {
                out.write(trailingBytes);
            }
        }
    }
}
