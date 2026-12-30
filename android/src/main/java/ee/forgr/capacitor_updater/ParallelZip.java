package ee.forgr.capacitor_updater;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

final class ParallelZip {

    // Support ZIP32 archives up to 2 GiB - 1 while bounding central directory memory and worker buffers.
    private static final long MAX_ZIP32_BYTES = Integer.MAX_VALUE;
    private static final long MAX_CENTRAL_DIRECTORY_BYTES = 16L * 1024L * 1024L;
    private static final int MIN_PARALLEL_ENTRIES = 32;
    private static final long MIN_LARGE_ARCHIVE_BYTES = 1024L * 1024L;
    private static final int ZIP64_EXTRA_HEADER_ID = 0x0001;
    private static final int EOCD_MIN_SIZE = 22;
    private static final int EOCD_MAX_COMMENT = 0xffff;
    private static final int ZIP64_EOCD_LOCATOR_SIZE = 20;
    private static final int EXTRA_PREFETCH_BYTES = 64;

    // Archives above this size must also leave the device memory headroom and declare a small index.
    static final long SMALL_ARCHIVE_BYTES = 48L * 1024 * 1024;
    // Larger archives must declare a small central directory before it is loaded. About 13,000 typical entries.
    static final int MAX_LARGE_INDEX_BYTES = 1024 * 1024;
    private static final int MAX_WORKERS = 4;
    // Each worker holds its own buffers and writes its own file. Two bound both for a long extraction.
    static final int MAX_LARGE_WORKERS = 2;

    private ParallelZip() {}

    // Stream entries directly from RandomAccessFile with bounded per-worker memory.
    // Returning false leaves the archive to the ordered streaming reader.
    static boolean extract(
        CapgoUpdater updater,
        File source,
        File root,
        int bufferSize,
        long limit,
        int maxEntries,
        java.util.function.BooleanSupplier stopped,
        IntConsumer progress
    ) throws IOException {
        long sourceLength = source.length();
        if (sourceLength > MAX_ZIP32_BYTES || root.exists() || bufferSize <= 0) return false;
        boolean large = sourceLength > SMALL_ARCHIVE_BYTES;
        if (large && updater.isLowRamDevice()) return false;
        Zip32Directory directory = inspectSupportedZip32Directory(source);
        if (directory == null) return false;
        // The declared index size decides before ZipFile loads the directory.
        if (large && directory.centralDirectorySize > MAX_LARGE_INDEX_BYTES) return false;
        sourceLength = directory.fileLength;
        final ZipFile zip;
        try {
            zip = new ZipFile(source);
        } catch (ZipException error) {
            // Android can reject exact duplicates while indexing, before destination preflight.
            // Only that case can use the existing ordered reader. Other indexing errors remain fatal.
            // Large archives always used that reader, so it also decides on their indexing errors.
            String message = error.getMessage();
            if (
                large ||
                "invalid CEN header (duplicate entry)".equals(message) ||
                (message != null && message.startsWith("Duplicate entry name:"))
            ) {
                return false;
            }
            throw error;
        }
        try (zip) {
            int entryCount = zip.size();
            if (entryCount == 0 || (entryCount < MIN_PARALLEL_ENTRIES && sourceLength < MIN_LARGE_ARCHIVE_BYTES)) {
                return false;
            }
            if (maxEntries > 0 && entryCount > maxEntries) throw new IOException(
                "Zip archive exceeds maximum entry count (" + maxEntries + ")"
            );
            if (entryCount != directory.totalEntries) return false;
            final File canonicalRoot = root.getCanonicalFile();
            final boolean freshRoot =
                !Files.exists(root.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(canonicalRoot.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS);
            Set<File> parents = new HashSet<>();
            Set<File> targets = new HashSet<>();
            ArrayList<ZipEntry> entries = new ArrayList<>(entryCount);
            ArrayList<File> files = new ArrayList<>(entryCount);
            long total = 0;
            Enumeration<? extends ZipEntry> enumeration = zip.entries();
            while (enumeration.hasMoreElements()) {
                throwIfStopped(stopped);
                ZipEntry entry = enumeration.nextElement();
                if (maxEntries > 0 && entries.size() >= maxEntries) {
                    throw new IOException("Zip archive exceeds maximum entry count (" + maxEntries + ")");
                }
                File target = updater.resolveZipEntry(canonicalRoot, entry.getName(), true, freshRoot);
                if (entry.getSize() < 0 || entry.getSize() > Long.MAX_VALUE - total || (limit > 0 && entry.getSize() > limit - total)) {
                    throw new IOException("Zip archive exceeds maximum uncompressed size (" + limit + " bytes)");
                }
                total += entry.getSize();
                // Even an apparently empty directory has a local record and CRC to validate.
                if (entry.isDirectory()) {
                    if (entry.getSize() != 0) return false;
                    parents.add(target);
                } else {
                    parents.add(target.getParentFile());
                    if (!targets.add(target)) return false; // Preserve ordered overwrite.
                }
                entries.add(entry);
                files.add(target);
            }
            if (entries.size() != entryCount) return false;
            // A file that is also an ancestor needs ordered extraction: the first
            // entry determines whether directory creation or file opening fails.
            for (File parent : parents) {
                for (File dir = parent; dir != null && !dir.equals(canonicalRoot); dir = dir.getParentFile()) {
                    if (targets.contains(dir)) return false;
                }
            }
            long[] offsets = new long[entries.size()];
            if (!localRecordsMatch(source, directory, entries, offsets)) return false;
            throwIfStopped(stopped);
            if (!canonicalRoot.mkdirs()) {
                updater.sendStats("directory_path_fail");
                throw new IOException("Cannot create extraction directory");
            }
            for (File parent : parents) {
                throwIfStopped(stopped);
                updater.ensureZipDirectory(parent);
            }
            int count = workerCount(large, files.size(), Math.max(1, Runtime.getRuntime().availableProcessors()));
            AtomicInteger next = new AtomicInteger();
            AtomicReference<IOException> failure = new AtomicReference<>();
            java.util.function.BooleanSupplier abort = () -> failure.get() != null || stopped.getAsBoolean();
            if (count == 1) {
                java.util.function.BooleanSupplier inlineAbort = () -> abort.getAsBoolean() || Thread.currentThread().isInterrupted();
                runWorker(source, entries, files, offsets, bufferSize, next, failure, inlineAbort, progress);
                if (failure.get() != null) throw failure.get();
                if (Thread.currentThread().isInterrupted()) {
                    throw new java.io.InterruptedIOException("ZIP extraction interrupted");
                }
                if (stopped.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                return true;
            }
            ExecutorService pool = Executors.newFixedThreadPool(count);
            ArrayList<CompletableFuture<Void>> workers = new ArrayList<>(count);
            try {
                for (int i = 0; i < count; i++) {
                    workers.add(
                        CompletableFuture.runAsync(
                            () -> runWorker(source, entries, files, offsets, bufferSize, next, failure, abort, progress),
                            pool
                        )
                    );
                }
            } finally {
                pool.shutdown();
                // Cleanup must never race a worker, even on cancellation or submission failure.
                CompletableFuture<Void> done = CompletableFuture.allOf(workers.toArray(new CompletableFuture<?>[0]));
                try {
                    if (Thread.interrupted()) throw new InterruptedException();
                    done.get();
                } catch (InterruptedException interrupted) {
                    failure.compareAndSet(null, new java.io.InterruptedIOException("ZIP extraction interrupted"));
                    try {
                        done.handle((ignored, error) -> null).join();
                    } finally {
                        Thread.currentThread().interrupt();
                    }
                } catch (ExecutionException error) {
                    throw new IOException("ZIP extraction failed", error.getCause());
                }
            }
            if (failure.get() != null) throw failure.get();
            throwIfStopped(stopped);
            return true;
        }
    }

    private static void throwIfStopped(java.util.function.BooleanSupplier stopped) {
        if (stopped.getAsBoolean()) throw new java.util.concurrent.CancellationException();
    }

    static int workerCount(boolean large, int files, int processors) {
        return Math.min(large ? MAX_LARGE_WORKERS : MAX_WORKERS, Math.min(files, processors));
    }

    private static void runWorker(
        File source,
        ArrayList<ZipEntry> entries,
        ArrayList<File> files,
        long[] offsets,
        int bufferSize,
        AtomicInteger next,
        AtomicReference<IOException> failure,
        java.util.function.BooleanSupplier abort,
        IntConsumer progress
    ) {
        byte[] buffer = new byte[Math.max(65536, bufferSize)];
        byte[] compressed = new byte[128 * 1024];
        Inflater inflater = new Inflater(true);
        try (RandomAccessFile archive = new RandomAccessFile(source, "r")) {
            while (!abort.getAsBoolean()) {
                int index = next.getAndIncrement();
                if (index >= files.size()) return;
                ZipEntry entry = entries.get(index);
                unpackLocalRecord(archive, offsets[index], entry, files.get(index), buffer, compressed, inflater, abort);
                if (!abort.getAsBoolean()) progress.accept(files.size());
            }
        } catch (IOException error) {
            failure.compareAndSet(null, error);
        } finally {
            inflater.end();
        }
    }

    private static final class Zip32Directory {

        final long fileLength;
        final long centralDirectoryOffset;
        final long centralDirectorySize;
        final int totalEntries;

        Zip32Directory(long fileLength, long centralDirectoryOffset, long centralDirectorySize, int totalEntries) {
            this.fileLength = fileLength;
            this.centralDirectoryOffset = centralDirectoryOffset;
            this.centralDirectorySize = centralDirectorySize;
            this.totalEntries = totalEntries;
        }
    }

    // Inspect EOCD within ZipFile's bounded tail window (22-byte EOCD + up to 65,535-byte comment).
    // Returns a validated Zip32Directory for parallel extraction, null to safely fall back to
    // streaming ZipInputStream (ZIP64, >16 MiB CEN, multi-disk, or valid EOCD with trailing bytes),
    // or throws ZipException when no EOCD exists within the bounded window (truncated/malformed file
    // or trailing data pushing EOCD past the window, matching ZipFile's tail-search bound).
    private static Zip32Directory inspectSupportedZip32Directory(File source) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(source, "r")) {
            long actualLength = input.length();
            if (actualLength > MAX_ZIP32_BYTES) return null;
            if (actualLength < EOCD_MIN_SIZE) {
                throw new ZipException("Missing ZIP end of central directory");
            }

            int fastSize = (int) Math.min(actualLength, EOCD_MIN_SIZE + ZIP64_EOCD_LOCATOR_SIZE);
            long fastStart = actualLength - fastSize;
            byte[] fast = new byte[fastSize];
            input.seek(fastStart);
            input.readFully(fast);
            ByteBuffer fastBuf = ByteBuffer.wrap(fast).order(ByteOrder.LITTLE_ENDIAN);
            int fastEocd = fastSize - EOCD_MIN_SIZE;
            if (fastBuf.getInt(fastEocd) == 0x06054b50 && Short.toUnsignedInt(fastBuf.getShort(fastEocd + 20)) == 0) {
                return validateZip32Eocd(input, actualLength, fastBuf, fastStart, fastEocd);
            }

            int searchSize = (int) Math.min(actualLength, EOCD_MIN_SIZE + EOCD_MAX_COMMENT + ZIP64_EOCD_LOCATOR_SIZE);
            long searchStart = actualLength - searchSize;
            byte[] tail = new byte[searchSize];
            input.seek(searchStart);
            input.readFully(tail);
            ByteBuffer tailBuf = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);
            int minEocdPos = Math.max(0, searchSize - EOCD_MIN_SIZE - EOCD_MAX_COMMENT);

            // Pass 1: exact-EOF EOCD (declared comment extends precisely to EOF).
            for (int pos = searchSize - EOCD_MIN_SIZE; pos >= minEocdPos; pos--) {
                if (
                    tailBuf.getInt(pos) == 0x06054b50 && Short.toUnsignedInt(tailBuf.getShort(pos + 20)) == searchSize - EOCD_MIN_SIZE - pos
                ) {
                    return validateZip32Eocd(input, actualLength, tailBuf, searchStart, pos);
                }
            }

            // Pass 2: structurally valid EOCD with trailing bytes after its declared comment
            // within the bounded window -> fall back to streaming ZipInputStream without letting
            // ZipFile index a potentially >16 MiB central directory.
            for (int pos = searchSize - EOCD_MIN_SIZE - 1; pos >= minEocdPos; pos--) {
                if (tailBuf.getInt(pos) == 0x06054b50) {
                    int remainingAfterEocd = searchSize - EOCD_MIN_SIZE - pos;
                    int commentLen = Short.toUnsignedInt(tailBuf.getShort(pos + 20));
                    if (commentLen < remainingAfterEocd && isPlausibleEocdRecord(input, actualLength, tailBuf, searchStart, pos)) {
                        return null;
                    }
                }
            }

            throw new ZipException("Missing ZIP end of central directory");
        }
    }

    private static boolean isPlausibleEocdRecord(
        RandomAccessFile input,
        long fileLength,
        ByteBuffer buf,
        long bufStart,
        int eocdPos
    ) throws IOException {
        long eocdFileOffset = bufStart + eocdPos;
        if (eocdPos >= ZIP64_EOCD_LOCATOR_SIZE && buf.getInt(eocdPos - ZIP64_EOCD_LOCATOR_SIZE) == 0x07064b50) {
            long locatorFileOffset = eocdFileOffset - ZIP64_EOCD_LOCATOR_SIZE;
            long zip64EocdOffset = buf.getLong(eocdPos - ZIP64_EOCD_LOCATOR_SIZE + 8);
            if (zip64EocdOffset >= 0 && zip64EocdOffset <= locatorFileOffset - 56L) {
                byte[] zip64Header = new byte[56];
                input.seek(zip64EocdOffset);
                input.readFully(zip64Header);
                ByteBuffer z64 = ByteBuffer.wrap(zip64Header).order(ByteOrder.LITTLE_ENDIAN);
                long recordSize = z64.getLong(4);
                long z64TotalEntries = z64.getLong(32);
                long z64CenSize = z64.getLong(40);
                long z64CenOffset = z64.getLong(48);
                if (
                    z64.getInt(0) == 0x06064b50 &&
                    recordSize >= 44L &&
                    recordSize <= locatorFileOffset - zip64EocdOffset - 12L &&
                    z64TotalEntries >= 0 &&
                    z64CenSize >= 0 &&
                    z64CenOffset >= 0 &&
                    z64CenSize <= zip64EocdOffset &&
                    z64CenOffset == zip64EocdOffset - z64CenSize
                ) {
                    if (z64TotalEntries == 0 && z64CenSize == 0 && z64CenOffset == 0) {
                        return true;
                    }
                    if (z64TotalEntries > 0 && z64CenSize >= 46L && z64CenOffset >= 30L) {
                        input.seek(z64CenOffset);
                        if (Integer.reverseBytes(input.readInt()) == 0x02014b50) {
                            return true;
                        }
                    }
                }
            }
        }
        int diskEntries = Short.toUnsignedInt(buf.getShort(eocdPos + 8));
        int totalEntries = Short.toUnsignedInt(buf.getShort(eocdPos + 10));
        long cenSize = Integer.toUnsignedLong(buf.getInt(eocdPos + 12));
        long cenOffset = Integer.toUnsignedLong(buf.getInt(eocdPos + 16));
        if (diskEntries == 0 && totalEntries == 0 && cenSize == 0 && cenOffset == 0 && eocdFileOffset == 0) {
            return true;
        }
        int cenEntries = diskEntries > 0 ? diskEntries : totalEntries;
        if (
            cenEntries == 0 ||
            cenSize < 46L ||
            cenSize > eocdFileOffset ||
            cenOffset != eocdFileOffset - cenSize ||
            cenOffset < 30L ||
            46L > fileLength - cenOffset
        ) {
            return false;
        }
        byte[] cenHeader = new byte[46];
        input.seek(cenOffset);
        input.readFully(cenHeader);
        ByteBuffer cenBuf = ByteBuffer.wrap(cenHeader).order(ByteOrder.LITTLE_ENDIAN);
        if (cenBuf.getInt(0) != 0x02014b50) return false;
        int nameLen = Short.toUnsignedInt(cenBuf.getShort(28));
        int extraLen = Short.toUnsignedInt(cenBuf.getShort(30));
        int commentLen = Short.toUnsignedInt(cenBuf.getShort(32));
        long firstCenEntryLen = 46L + nameLen + extraLen + commentLen;
        if (firstCenEntryLen > cenSize) return false;
        long localHeaderOffset = Integer.toUnsignedLong(cenBuf.getInt(42));
        if (localHeaderOffset > cenOffset - 30L) return false;
        byte[] lfhHeader = new byte[30];
        input.seek(localHeaderOffset);
        input.readFully(lfhHeader);
        ByteBuffer lfhBuf = ByteBuffer.wrap(lfhHeader).order(ByteOrder.LITTLE_ENDIAN);
        if (lfhBuf.getInt(0) != 0x04034b50) return false;
        if (Short.toUnsignedInt(lfhBuf.getShort(8)) != Short.toUnsignedInt(cenBuf.getShort(10))) return false;
        if (firstCenEntryLen == cenSize) {
            if (cenEntries != 1 && totalEntries != 1) return false;
            long lfhHeaderTotal = 30L + Short.toUnsignedInt(lfhBuf.getShort(26)) + Short.toUnsignedInt(lfhBuf.getShort(28));
            long cenCompressed = Integer.toUnsignedLong(cenBuf.getInt(20));
            long minEnd = localHeaderOffset + lfhHeaderTotal + cenCompressed;
            int lfhFlags = Short.toUnsignedInt(lfhBuf.getShort(6));
            if ((lfhFlags & 8) != 0) {
                if (cenOffset != minEnd + 12L && cenOffset != minEnd + 16L) return false;
            } else if (cenOffset != minEnd) {
                return false;
            }
            return true;
        }
        if (cenEntries <= 1 && totalEntries <= 1) return false;
        long secondCenOffset = cenOffset + firstCenEntryLen;
        if (46L > eocdFileOffset - secondCenOffset) return false;
        input.seek(secondCenOffset);
        return Integer.reverseBytes(input.readInt()) == 0x02014b50;
    }

    private static Zip32Directory validateZip32Eocd(
        RandomAccessFile input,
        long fileLength,
        ByteBuffer buf,
        long bufStart,
        int eocdPos
    ) throws IOException {
        if (eocdPos >= ZIP64_EOCD_LOCATOR_SIZE && buf.getInt(eocdPos - ZIP64_EOCD_LOCATOR_SIZE) == 0x07064b50) {
            return null;
        }
        int diskNumber = Short.toUnsignedInt(buf.getShort(eocdPos + 4));
        int cenStartDisk = Short.toUnsignedInt(buf.getShort(eocdPos + 6));
        int diskEntries = Short.toUnsignedInt(buf.getShort(eocdPos + 8));
        int totalEntries = Short.toUnsignedInt(buf.getShort(eocdPos + 10));
        long cenSize = Integer.toUnsignedLong(buf.getInt(eocdPos + 12));
        long cenOffset = Integer.toUnsignedLong(buf.getInt(eocdPos + 16));
        long eocdFileOffset = bufStart + eocdPos;
        if (
            diskNumber != 0 ||
            cenStartDisk != 0 ||
            diskEntries != totalEntries ||
            totalEntries == 0 ||
            totalEntries == 0xffff ||
            cenSize == 0 ||
            cenSize == 0xffffffffL ||
            cenOffset == 0xffffffffL ||
            cenSize > MAX_CENTRAL_DIRECTORY_BYTES ||
            cenSize > eocdFileOffset ||
            cenOffset != eocdFileOffset - cenSize ||
            cenOffset < 30 ||
            4L > fileLength - cenOffset
        ) {
            return null;
        }
        input.seek(0);
        if (Integer.reverseBytes(input.readInt()) != 0x04034b50) return null;
        input.seek(cenOffset);
        if (Integer.reverseBytes(input.readInt()) != 0x02014b50) {
            throw new ZipException("Invalid ZIP central directory signature");
        }
        return new Zip32Directory(fileLength, cenOffset, cenSize, totalEntries);
    }

    static boolean hasValidNonZip64ExtraFields(byte[] bytes, int offset, int length) {
        if (bytes == null || length < 0 || offset < 0 || length > bytes.length - offset) return false;
        int pos = offset;
        int end = offset + length;
        while (pos < end) {
            if (end - pos < 4) return false;
            int headerId = (bytes[pos] & 0xff) | ((bytes[pos + 1] & 0xff) << 8);
            int dataSize = (bytes[pos + 2] & 0xff) | ((bytes[pos + 3] & 0xff) << 8);
            pos += 4;
            if (dataSize > end - pos) return false;
            if (headerId == ZIP64_EXTRA_HEADER_ID) return false;
            pos += dataSize;
        }
        return true;
    }

    // ZipFile skips local data descriptors. Only parallelize ordinary ZIP32 records
    // in physical order. Let ZipInputStream validate other layouts before publication.
    private static boolean localRecordsMatch(
        File source,
        Zip32Directory directory,
        ArrayList<ZipEntry> entries,
        long[] offsets
    ) throws IOException {
        // ZIP32 local header (30) + max name (65535) + max extra (65535).
        final int headerSize = 30;
        ByteBuffer record = ByteBuffer.allocate(headerSize + 0xffff + 0xffff).order(ByteOrder.LITTLE_ENDIAN);
        byte[] recordBytes = record.array();
        try (RandomAccessFile input = new RandomAccessFile(source, "r")) {
            long length = input.length();
            if (length != directory.fileLength || length > MAX_ZIP32_BYTES) return false;
            long localAreaEnd = directory.centralDirectoryOffset;
            long position = 0;
            for (int i = 0; i < entries.size(); i++) {
                ZipEntry entry = entries.get(i);
                long compressedSize = entry.getCompressedSize();
                long uncompressedSize = entry.getSize();
                long expectedCrc = entry.getCrc();
                if (
                    compressedSize < 0 ||
                    uncompressedSize < 0 ||
                    expectedCrc < 0 ||
                    expectedCrc > 0xffffffffL ||
                    compressedSize >= 0xffffffffL ||
                    uncompressedSize >= 0xffffffffL ||
                    compressedSize > localAreaEnd
                ) {
                    return false;
                }
                byte[] centralExtra = entry.getExtra();
                if (centralExtra != null && !hasValidNonZip64ExtraFields(centralExtra, 0, centralExtra.length)) {
                    return false;
                }
                byte[] name = entry.getName().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (name.length > 0xffff) return false;
                int headerAndName = headerSize + name.length;
                if (headerAndName > localAreaEnd - position) return false;
                int prefetch = (int) Math.min(localAreaEnd - position, (long) headerAndName + EXTRA_PREFETCH_BYTES);
                input.readFully(recordBytes, 0, prefetch);
                if (record.getInt(0) != 0x04034b50 || Short.toUnsignedInt(record.getShort(8)) != entry.getMethod()) {
                    return false;
                }
                int flags = Short.toUnsignedInt(record.getShort(6));
                int nameLength = Short.toUnsignedInt(record.getShort(26));
                int extraLength = Short.toUnsignedInt(record.getShort(28));
                // Keep unusual flags (encryption, masked headers, etc.) on the ordered reader.
                if ((flags & ~0x080e) != 0) return false;
                // ZipFile uses the central name for STORED data; the ordered reader uses the local name.
                if (nameLength != name.length) return false;
                for (int j = 0; j < name.length; j++) {
                    if (recordBytes[headerSize + j] != name[j]) return false;
                }
                if (
                    entry.getMethod() != ZipEntry.DEFLATED && (entry.getMethod() != ZipEntry.STORED || uncompressedSize != compressedSize)
                ) {
                    return false;
                }
                long localHeaderTotal = (long) headerAndName + extraLength;
                if (localHeaderTotal > localAreaEnd - position) return false;
                if (extraLength > 0) {
                    int totalNeeded = headerAndName + extraLength;
                    if (totalNeeded > prefetch) {
                        input.readFully(recordBytes, prefetch, totalNeeded - prefetch);
                    }
                    if (!hasValidNonZip64ExtraFields(recordBytes, headerAndName, extraLength)) {
                        return false;
                    }
                }
                long localCrc = Integer.toUnsignedLong(record.getInt(14));
                long localCompressed = Integer.toUnsignedLong(record.getInt(18));
                long localUncompressed = Integer.toUnsignedLong(record.getInt(22));
                if (localCompressed == 0xffffffffL || localUncompressed == 0xffffffffL) {
                    return false;
                }
                long dataOffset = position + localHeaderTotal;
                if (compressedSize > localAreaEnd - dataOffset) return false;
                offsets[i] = dataOffset;
                long end = dataOffset + compressedSize;
                input.seek(end);
                position = end;
                if ((flags & 8) != 0) {
                    if (entry.getMethod() != ZipEntry.DEFLATED) return false;
                    // A valid descriptor is always followed by another header. Read the
                    // signed form in one call and put back four bytes for unsigned records.
                    if (16L > length - end) return false;
                    input.readFully(recordBytes, 0, 16);
                    int offset = record.getInt(0) == 0x08074b50 ? 4 : 0;
                    position = end + 12L + offset;
                    if (position > localAreaEnd) return false;
                    if (offset == 0) input.seek(position);
                    long descCrc = Integer.toUnsignedLong(record.getInt(offset));
                    long descCompressed = Integer.toUnsignedLong(record.getInt(offset + 4));
                    long descUncompressed = Integer.toUnsignedLong(record.getInt(offset + 8));
                    if (descCrc != expectedCrc || descCompressed != compressedSize || descUncompressed != uncompressedSize) {
                        return false;
                    }
                } else {
                    if (localCrc != expectedCrc || localCompressed != compressedSize || localUncompressed != uncompressedSize) {
                        return false;
                    }
                }
            }
            if (position != localAreaEnd || 4L > length - position) return false;
            return Integer.reverseBytes(input.readInt()) == 0x02014b50;
        }
    }

    // Read from the physical record validated above. ZipFile can redirect STORED
    // reads through stale directory offsets and ignore trailing DEFLATE bytes.
    private static void unpackLocalRecord(
        RandomAccessFile archive,
        long offset,
        ZipEntry entry,
        File target,
        byte[] buffer,
        byte[] compressed,
        Inflater inflater,
        java.util.function.BooleanSupplier abort
    ) throws IOException {
        archive.seek(offset);
        long unread = entry.getCompressedSize();
        long remaining = entry.getSize();
        CRC32 crc = new CRC32();
        boolean deflated = entry.getMethod() == ZipEntry.DEFLATED;
        if (deflated) inflater.reset();
        // Directories have no output file, but must still finish a valid empty stream.
        try (
            OutputStream output = entry.isDirectory()
                ? null
                : Files.newOutputStream(target.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        ) {
            while (true) {
                if (abort.getAsBoolean()) return;
                int count;
                if (deflated) {
                    if (inflater.finished()) break;
                    if (inflater.needsInput() && unread > 0) {
                        int n = (int) Math.min(unread, compressed.length);
                        archive.readFully(compressed, 0, n);
                        inflater.setInput(compressed, 0, n);
                        unread -= n;
                    }
                    count = inflater.inflate(buffer);
                    if (count == 0) {
                        if (inflater.finished()) break;
                        if (inflater.needsInput() && unread > 0) continue;
                        throw new IOException("Incomplete ZIP stream");
                    }
                } else {
                    if (unread == 0) break;
                    count = (int) Math.min(unread, buffer.length);
                    archive.readFully(buffer, 0, count);
                    unread -= count;
                }
                if (count > remaining || output == null) throw new IOException("ZIP entry exceeds declared size");
                remaining -= count;
                crc.update(buffer, 0, count);
                output.write(buffer, 0, count);
            }
            // Inflater can finish before the end of its input, including within the last block.
            if (deflated && inflater.getBytesRead() != entry.getCompressedSize()) throw new IOException("ZIP compressed size mismatch");
        } catch (DataFormatException error) {
            throw new IOException("Invalid ZIP stream", error);
        }
        if (remaining != 0 || crc.getValue() != entry.getCrc()) throw new IOException("ZIP entry size or CRC mismatch");
    }
}
