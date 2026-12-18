package ee.forgr.capacitor_updater;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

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
                if (entry.isDirectory()) return false;
                parents.add(target.getParentFile());
                if (!targets.add(target)) return false; // Preserve ordered overwrite in the streaming extractor.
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
                            byte[] buffer = new byte[bufferSize];
                            try (FileInputStream archive = new FileInputStream(source)) {
                                while (!abort.getAsBoolean()) {
                                    int index = next.getAndIncrement();
                                    if (index >= files.size()) return;
                                    ZipEntry entry = entries.get(index);
                                    if (entry.getMethod() == ZipEntry.DEFLATED) {
                                        unpackDeflated(archive, offsets[index], entry, files.get(index), buffer, abort);
                                    } else {
                                        try (InputStream stream = zip.getInputStream(entry)) {
                                            unpack(stream, entry, files.get(index), buffer, abort);
                                        }
                                    }
                                    if (!abort.getAsBoolean()) progress.accept(files.size());
                                }
                            } catch (IOException error) {
                                failure.compareAndSet(null, error);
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
        ByteBuffer record = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
        try (RandomAccessFile input = new RandomAccessFile(source, "r")) {
            long length = input.length();
            for (int i = 0; i < entries.size(); i++) {
                ZipEntry entry = entries.get(i);
                offsets[i] = input.getFilePointer();
                input.readFully(record.array());
                if (record.getInt(0) != 0x04034b50 || record.getShort(8) != entry.getMethod()) return false;
                int flags = Short.toUnsignedInt(record.getShort(6));
                int nameLength = Short.toUnsignedInt(record.getShort(26));
                int extraLength = Short.toUnsignedInt(record.getShort(28));
                if ((flags & 1) != 0 || entry.getCompressedSize() < 0 || entry.getCompressedSize() > length) return false;
                // ZipFile uses the central name for STORED data; the ordered reader uses the local name.
                byte[] name = new byte[nameLength];
                input.readFully(name);
                if (!java.util.Arrays.equals(name, entry.getName().getBytes(java.nio.charset.StandardCharsets.UTF_8))) return false;
                long end = input.getFilePointer() + extraLength + entry.getCompressedSize();
                if (end > length) return false;
                input.seek(end);
                int offset = 14;
                if ((flags & 8) != 0) {
                    if (entry.getMethod() != ZipEntry.DEFLATED) return false;
                    input.readFully(record.array(), 0, 12);
                    offset = 0;
                    if (record.getInt(0) == 0x08074b50) {
                        input.readFully(record.array(), 12, 4);
                        offset = 4;
                    }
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

    // ZipFile can ignore trailing compressed bytes. Read one local record on the
    // worker's own cursor so ZipInputStream also checks actual DEFLATE consumption.
    private static void unpackDeflated(
        FileInputStream archive,
        long offset,
        ZipEntry entry,
        File target,
        byte[] buffer,
        java.util.function.BooleanSupplier abort
    ) throws IOException {
        archive.getChannel().position(offset);
        InputStream record = new BufferedInputStream(archive) {
            @Override
            public void close() {} // The worker closes its file after the last record.
        };
        try (ZipInputStream stream = new ZipInputStream(record)) {
            ZipEntry local = stream.getNextEntry();
            if (local == null || !entry.getName().equals(local.getName())) throw new IOException("ZIP entry name mismatch");
            unpack(stream, entry, target, buffer, abort);
            if (!abort.getAsBoolean() && local.getCompressedSize() != entry.getCompressedSize()) throw new IOException(
                "ZIP compressed size mismatch"
            );
        }
    }

    // ZipFile does not guarantee the streaming reader's CRC check. Enforce both size and CRC here.
    private static void unpack(
        InputStream input,
        ZipEntry entry,
        File target,
        byte[] buffer,
        java.util.function.BooleanSupplier abort
    ) throws IOException {
        CRC32 crc = new CRC32();
        long remaining = entry.getSize();
        try (OutputStream output = Files.newOutputStream(target.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (abort.getAsBoolean()) return;
                if (read > remaining) throw new IOException("ZIP entry exceeds declared size");
                remaining -= read;
                crc.update(buffer, 0, read);
                output.write(buffer, 0, read);
            }
        }
        if (remaining != 0 || crc.getValue() != entry.getCrc()) throw new IOException("ZIP entry size or CRC mismatch");
    }
}
