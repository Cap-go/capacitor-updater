/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import android.os.Build;
import androidx.annotation.ChecksSdkIntAtLeast;
import androidx.annotation.RequiresApi;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Java APIs this line cannot use directly: it supports Android 6 (API 23), and java.util.function,
 * CompletableFuture and the default collection methods need API 24, java.nio.file API 26.
 */
final class Compat {

    private Compat() {}

    interface BooleanSupplier {
        boolean getAsBoolean();
    }

    interface LongSupplier {
        long getAsLong();
    }

    interface Supplier<T> {
        T get();
    }

    interface Consumer<T> {
        void accept(T value);
    }

    interface BiConsumer<T, U> {
        void accept(T first, U second);
    }

    interface IntConsumer {
        void accept(int value);
    }

    interface LongConsumer {
        void accept(long value);
    }

    interface Predicate<T> {
        boolean test(T value);
    }

    interface Function<T, R> {
        R apply(T value);
    }

    interface BiFunction<T, U, R> {
        R apply(T first, U second);
    }

    static <T> ThreadLocal<T> threadLocal(final Supplier<T> initial) {
        return new ThreadLocal<T>() {
            @Override
            protected T initialValue() {
                return initial.get();
            }
        };
    }

    static <T> Set<T> newConcurrentSet() {
        return Collections.newSetFromMap(new ConcurrentHashMap<>());
    }

    /** Raises {@code value} to {@code candidate} when that is larger, and returns the result. */
    static long raise(final AtomicLong value, final long candidate) {
        while (true) {
            final long current = value.get();
            if (candidate <= current) return current;
            if (value.compareAndSet(current, candidate)) return candidate;
        }
    }

    // The map helpers lock the map. A concurrent map stays atomic as long as every compound update goes through here.

    static <K, V> V computeIfAbsent(final Map<K, V> map, final K key, final Function<K, V> create) {
        synchronized (map) {
            V value = map.get(key);
            if (value == null) {
                value = create.apply(key);
                map.put(key, value);
            }
            return value;
        }
    }

    static <K, V> V compute(final Map<K, V> map, final K key, final BiFunction<K, V, V> update) {
        synchronized (map) {
            final V value = update.apply(key, map.get(key));
            if (value == null) map.remove(key);
            else map.put(key, value);
            return value;
        }
    }

    static <K, V> V computeIfPresent(final Map<K, V> map, final K key, final BiFunction<K, V, V> update) {
        synchronized (map) {
            return map.get(key) == null ? null : compute(map, key, update);
        }
    }

    static <K> void increment(final Map<K, Integer> map, final K key) {
        compute(map, key, (ignored, count) -> count == null ? 1 : count + 1);
    }

    static <K, V> boolean remove(final Map<K, V> map, final K key, final V expected) {
        synchronized (map) {
            if (expected == null || !expected.equals(map.get(key))) return false;
            map.remove(key);
            return true;
        }
    }

    static <T> boolean removeIf(final Collection<T> values, final Predicate<T> filter) {
        boolean removed = false;
        for (final Iterator<T> iterator = values.iterator(); iterator.hasNext(); ) {
            if (filter.test(iterator.next())) {
                iterator.remove();
                removed = true;
            }
        }
        return removed;
    }

    static <T> boolean anyMatch(final Collection<T> values, final Predicate<T> filter) {
        for (final T value : values) if (filter.test(value)) return true;
        return false;
    }

    // Plain JVM tests report SDK 0 and have java.nio.file.
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.O)
    static boolean hasNioFiles() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0;
    }

    static boolean isSymbolicLink(final File file) {
        if (hasNioFiles()) return Nio.isSymbolicLink(file);
        try {
            // Resolve the parent only: the name itself then changes exactly when it is a link.
            final File parent = file.getAbsoluteFile().getParentFile();
            if (parent == null) return false;
            final File entry = new File(parent.getCanonicalFile(), file.getName());
            return !entry.getCanonicalFile().equals(entry);
        } catch (IOException unresolvable) {
            return true;
        }
    }

    static void deleteIfExists(final File file) throws IOException {
        if (hasNioFiles()) Nio.deleteIfExists(file);
        else if (!file.delete() && file.exists()) throw new IOException("Cannot delete " + file);
    }

    static void createDirectories(final File directory) throws IOException {
        if (hasNioFiles()) Nio.createDirectories(directory);
        else if (!directory.mkdirs() && !directory.isDirectory()) throw new IOException("Cannot create " + directory);
    }

    static byte[] readAllBytes(final File file) throws IOException {
        if (hasNioFiles()) return Nio.readAllBytes(file);
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] bytes = new byte[(int) Math.min(Integer.MAX_VALUE - 8, Math.max(1, file.length() + 1))];
            int length = 0;
            for (int read; (read = input.read(bytes, length, bytes.length - length)) >= 0; ) {
                length += read;
                if (length == bytes.length) bytes = Arrays.copyOf(bytes, length * 2);
            }
            return Arrays.copyOf(bytes, length);
        }
    }

    static void write(final File file, final byte[] bytes) throws IOException {
        if (hasNioFiles()) {
            Nio.write(file, bytes);
            return;
        }
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(bytes);
        }
    }

    /** Fails when {@code target} already exists. */
    static void move(final File source, final File target) throws IOException {
        if (hasNioFiles()) {
            Nio.move(source, target);
            return;
        }
        if (target.exists() || isSymbolicLink(target)) throw new IOException("Move target already exists: " + target);
        rename(source, target);
    }

    static void moveAtomicallyReplacing(final File source, final File target) throws IOException {
        if (hasNioFiles()) Nio.moveAtomicallyReplacing(source, target);
        else rename(source, target);
    }

    private static void rename(final File source, final File target) throws IOException {
        if (!source.renameTo(target)) throw new IOException("Cannot move " + source + " to " + target);
    }

    /** Never opens a file, or follows a link, that is already there. */
    static OutputStream createNewFile(final File file) throws IOException {
        if (hasNioFiles()) return Nio.createNewFile(file);
        if (!file.createNewFile()) throw new IOException("File already exists: " + file);
        return new FileOutputStream(file);
    }

    /** Visits entry names until {@code visitor} returns false. */
    static void visitNames(final File directory, final Predicate<String> visitor) throws IOException {
        if (hasNioFiles()) {
            Nio.visitNames(directory, visitor);
            return;
        }
        final String[] names = directory.list();
        if (names == null) throw new IOException("Cannot list " + directory);
        for (final String name : names) if (!visitor.test(name)) return;
    }

    /** Keeps java.nio.file out of classes that older Android versions have to load. */
    @RequiresApi(Build.VERSION_CODES.O)
    private static final class Nio {

        static boolean isSymbolicLink(final File file) {
            return Files.isSymbolicLink(file.toPath());
        }

        static void deleteIfExists(final File file) throws IOException {
            Files.deleteIfExists(file.toPath());
        }

        static void createDirectories(final File directory) throws IOException {
            Files.createDirectories(directory.toPath());
        }

        static byte[] readAllBytes(final File file) throws IOException {
            return Files.readAllBytes(file.toPath());
        }

        static void write(final File file, final byte[] bytes) throws IOException {
            Files.write(file.toPath(), bytes);
        }

        static void move(final File source, final File target) throws IOException {
            Files.move(source.toPath(), target.toPath());
        }

        static void moveAtomicallyReplacing(final File source, final File target) throws IOException {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }

        static OutputStream createNewFile(final File file) throws IOException {
            return Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        }

        static void visitNames(final File directory, final Predicate<String> visitor) throws IOException {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory.toPath())) {
                for (final Path entry : entries) if (!visitor.test(entry.getFileName().toString())) return;
            } catch (DirectoryIteratorException error) {
                throw error.getCause();
            }
        }
    }

    /** The parts of java.util.concurrent.CompletableFuture the plugin uses, with the same semantics. */
    static class CompletableFuture<T> implements Future<T> {

        private final Object lock = new Object();
        private boolean done;
        private T value;
        private Throwable failure;
        private List<Runnable> listeners = new ArrayList<>();

        static <T> CompletableFuture<T> completedFuture(final T value) {
            final CompletableFuture<T> future = new CompletableFuture<>();
            future.complete(value);
            return future;
        }

        static CompletableFuture<Void> runAsync(final Runnable task, final Executor executor) {
            final CompletableFuture<Void> future = new CompletableFuture<>();
            executor.execute(() -> {
                try {
                    task.run();
                    future.complete(null);
                } catch (Throwable error) {
                    future.completeExceptionally(error);
                }
            });
            return future;
        }

        /** Completes once every future has, with one of their failures if any failed. */
        static CompletableFuture<Void> allOf(final Collection<CompletableFuture<Void>> futures) {
            final CompletableFuture<Void> all = new CompletableFuture<>();
            if (futures.isEmpty()) all.complete(null);
            final AtomicInteger pending = new AtomicInteger(futures.size());
            final Throwable[] first = new Throwable[1];
            for (final CompletableFuture<Void> future : futures) {
                future.whenComplete((ignored, error) -> {
                    synchronized (first) {
                        if (first[0] == null) first[0] = error;
                    }
                    if (pending.decrementAndGet() > 0) return;
                    final Throwable failure;
                    synchronized (first) {
                        failure = first[0];
                    }
                    if (failure == null) all.complete(null);
                    else all.completeExceptionally(failure);
                });
            }
            return all;
        }

        public boolean complete(final T result) {
            return finish(result, null);
        }

        public boolean completeExceptionally(final Throwable error) {
            if (error == null) throw new NullPointerException();
            return finish(null, error);
        }

        private boolean finish(final T result, final Throwable error) {
            final List<Runnable> ready;
            synchronized (lock) {
                if (done) return false;
                done = true;
                value = result;
                failure = error;
                ready = listeners;
                listeners = null;
                lock.notifyAll();
            }
            for (final Runnable listener : ready) listener.run();
            return true;
        }

        /** Runs {@code action} inline when already complete, otherwise on the completing thread. */
        public void whenComplete(final BiConsumer<? super T, ? super Throwable> action) {
            final Runnable listener = () -> {
                try {
                    action.accept(value, failure);
                } catch (Throwable ignored) {
                    // As in the JDK, a failing listener never reaches the completing thread.
                }
            };
            synchronized (lock) {
                if (!done) {
                    listeners.add(listener);
                    return;
                }
            }
            listener.run();
        }

        public void whenCompleteAsync(final BiConsumer<? super T, ? super Throwable> action, final Executor executor) {
            whenComplete((result, error) -> executor.execute(() -> action.accept(result, error)));
        }

        public void thenAccept(final Consumer<? super T> action) {
            whenComplete((result, error) -> {
                if (error == null) action.accept(result);
            });
        }

        @Override
        public boolean cancel(final boolean mayInterruptIfRunning) {
            return finish(null, new CancellationException()) || isCancelled();
        }

        @Override
        public boolean isCancelled() {
            synchronized (lock) {
                return failure instanceof CancellationException;
            }
        }

        @Override
        public boolean isDone() {
            synchronized (lock) {
                return done;
            }
        }

        public boolean isCompletedExceptionally() {
            synchronized (lock) {
                return failure != null;
            }
        }

        /** Returns {@code fallback} while incomplete. Only meant for futures that did not fail. */
        public T getNow(final T fallback) {
            synchronized (lock) {
                if (!done) return fallback;
                if (failure instanceof CancellationException) throw (CancellationException) failure;
                if (failure != null) throw new IllegalStateException(failure);
                return value;
            }
        }

        @Override
        public T get() throws InterruptedException, ExecutionException {
            synchronized (lock) {
                if (Thread.interrupted()) throw new InterruptedException();
                while (!done) lock.wait();
                return result();
            }
        }

        @Override
        public T get(final long timeout, final TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            final long deadline = System.nanoTime() + unit.toNanos(timeout);
            synchronized (lock) {
                if (Thread.interrupted()) throw new InterruptedException();
                while (!done) {
                    final long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) throw new TimeoutException();
                    TimeUnit.NANOSECONDS.timedWait(lock, remaining);
                }
                return result();
            }
        }

        /** Waits for completion, whatever the outcome. An interrupt is kept for the caller. */
        public void awaitDone() {
            boolean interrupted = false;
            synchronized (lock) {
                while (!done) {
                    try {
                        lock.wait();
                    } catch (InterruptedException error) {
                        interrupted = true;
                    }
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }

        private T result() throws ExecutionException {
            if (failure instanceof CancellationException) throw (CancellationException) failure;
            if (failure != null) throw new ExecutionException(failure);
            return value;
        }
    }
}
