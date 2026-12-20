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

    private ParallelZip() {}

    // Bound the archive indexed in memory. Larger downloads retain the streaming reader.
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
        if (source.length() > 48L * 1024 * 1024 || root.exists() || bufferSize <= 0) return false;
        final ZipFile zip;
        try {
            zip = new ZipFile(source);
        } catch (ZipException error) {
            // Android can reject exact duplicates while indexing, before destination preflight.
            // Only that case can use the existing ordered reader. Other indexing errors remain fatal.
            String message = error.getMessage();
            if (
                "invalid CEN header (duplicate entry)".equals(message) || (message != null && message.startsWith("Duplicate entry name:"))
            ) {
                return false;
            }
            throw error;
        }
        try (zip) {
            if (zip.size() < 32) return false;
            if (maxEntries > 0 && zip.size() > maxEntries) throw new IOException(
                "Zip archive exceeds maximum entry count (" + maxEntries + ")"
            );
            Set<File> parents = new HashSet<>();
            Set<File> targets = new HashSet<>();
            ArrayList<ZipEntry> entries = new ArrayList<>();
            ArrayList<File> files = new ArrayList<>();
            long total = 0;
            Enumeration<? extends ZipEntry> enumeration = zip.entries();
            while (enumeration.hasMoreElements()) {
                ZipEntry entry = enumeration.nextElement();
                File target = updater.resolveZipEntry(root, entry.getName(), true);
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
            // A file that is also an ancestor needs ordered extraction: the first
            // entry determines whether directory creation or file opening fails.
            for (File parent : parents) {
                for (File dir = parent; dir != null && !dir.equals(root); dir = dir.getParentFile()) {
                    if (targets.contains(dir)) return false;
                }
            }
            long[] offsets = new long[entries.size()];
            if (!localRecordsMatch(source, entries, offsets)) return false;
            if (!root.mkdirs()) {
                updater.sendStats("directory_path_fail");
                throw new IOException("Cannot create extraction directory");
            }
            for (File parent : parents) {
                updater.ensureZipDirectory(parent);
            }
            int count = Math.min(4, Math.min(files.size(), Runtime.getRuntime().availableProcessors()));
            ExecutorService pool = Executors.newFixedThreadPool(count);
            AtomicInteger next = new AtomicInteger();
            AtomicReference<IOException> failure = new AtomicReference<>();
            java.util.function.BooleanSupplier abort = () -> failure.get() != null || stopped.getAsBoolean();
            ArrayList<CompletableFuture<Void>> workers = new ArrayList<>();
            try {
                for (int i = 0; i < count; i++) {
                    workers.add(
                        CompletableFuture.runAsync(() -> {
                            byte[] buffer = new byte[Math.max(65536, bufferSize)];
                            byte[] compressed = new byte[128 * 1024];
                            Inflater inflater = new Inflater(true);
                            try (RandomAccessFile archive = new RandomAccessFile(source, "r")) {
                                while (!abort.getAsBoolean()) {
                                    int index = next.getAndIncrement();
                                    if (index >= files.size()) return;
                                    ZipEntry entry = entries.get(index);
                                    unpackLocalRecord(
                                        archive,
                                        offsets[index],
                                        entry,
                                        files.get(index),
                                        buffer,
                                        compressed,
                                        inflater,
                                        abort
                                    );
                                    if (!abort.getAsBoolean()) progress.accept(files.size());
                                }
                            } catch (IOException error) {
                                failure.compareAndSet(null, error);
                            } finally {
                                inflater.end();
                            }
                        }, pool)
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
            if (stopped.getAsBoolean()) throw new java.util.concurrent.CancellationException();
            return true;
        }
    }

    // ZipFile skips local data descriptors. Only parallelize ordinary ZIP32 records
    // in physical order. Let ZipInputStream validate other layouts before publication.
    private static boolean localRecordsMatch(File source, ArrayList<ZipEntry> entries, long[] offsets) throws IOException {
        // ZIP32 names have a 16-bit byte length. Read each header and name together.
        final int headerSize = 30;
        ByteBuffer record = ByteBuffer.allocate(headerSize + 0xffff).order(ByteOrder.LITTLE_ENDIAN);
        try (RandomAccessFile input = new RandomAccessFile(source, "r")) {
            long length = input.length();
            long position = 0;
            for (int i = 0; i < entries.size(); i++) {
                ZipEntry entry = entries.get(i);
                byte[] name = entry.getName().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (name.length > 0xffff || position + headerSize + name.length > length) return false;
                input.readFully(record.array(), 0, headerSize + name.length);
                if (record.getInt(0) != 0x04034b50 || record.getShort(8) != entry.getMethod()) return false;
                int flags = Short.toUnsignedInt(record.getShort(6));
                int nameLength = Short.toUnsignedInt(record.getShort(26));
                int extraLength = Short.toUnsignedInt(record.getShort(28));
                // Keep unusual flags and local extra fields (including ZIP64 sizes) on the ordered reader.
                if (
                    extraLength != 0 || (flags & ~0x080e) != 0 || entry.getCompressedSize() < 0 || entry.getCompressedSize() > length
                ) return false;
                // ZipFile uses the central name for STORED data; the ordered reader uses the local name.
                if (nameLength != name.length) return false;
                for (int j = 0; j < name.length; j++) {
                    if (record.array()[headerSize + j] != name[j]) return false;
                }
                if (
                    entry.getMethod() != ZipEntry.DEFLATED &&
                    (entry.getMethod() != ZipEntry.STORED || entry.getSize() != entry.getCompressedSize())
                ) return false;
                offsets[i] = position + headerSize + nameLength;
                long end = offsets[i] + entry.getCompressedSize();
                if (end > length) return false;
                input.seek(end);
                position = end;
                int offset = 14;
                if ((flags & 8) != 0) {
                    if (entry.getMethod() != ZipEntry.DEFLATED) return false;
                    // A valid descriptor is always followed by another header. Read the
                    // signed form in one call and put back four bytes for unsigned records.
                    input.readFully(record.array(), 0, 16);
                    offset = record.getInt(0) == 0x08074b50 ? 4 : 0;
                    position += 12 + offset;
                    if (offset == 0) input.seek(position);
                }
                if (
                    Integer.toUnsignedLong(record.getInt(offset)) != entry.getCrc() ||
                    Integer.toUnsignedLong(record.getInt(offset + 4)) != entry.getCompressedSize() ||
                    Integer.toUnsignedLong(record.getInt(offset + 8)) != entry.getSize()
                ) return false;
            }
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
