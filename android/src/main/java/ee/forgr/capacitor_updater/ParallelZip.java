package ee.forgr.capacitor_updater;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
                            try {
                                while (!abort.getAsBoolean()) {
                                    int index = next.getAndIncrement();
                                    if (index >= files.size()) return;
                                    unpack(zip, entries.get(index), files.get(index), buffer, abort);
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

    // ZipFile does not guarantee the streaming reader's CRC check. Enforce both size and CRC here.
    private static void unpack(
        ZipFile zip,
        ZipEntry entry,
        File target,
        byte[] buffer,
        java.util.function.BooleanSupplier abort
    ) throws IOException {
        CRC32 crc = new CRC32();
        long remaining = entry.getSize();
        try (
            InputStream input = zip.getInputStream(entry);
            OutputStream output = Files.newOutputStream(target.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        ) {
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
