package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** Android 7, like Android 6, has no java.nio.file. It is the oldest version Robolectric runs. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 24)
public class CompatTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void filesWorkWithoutNio() throws Exception {
        assertFalse(Compat.hasNioFiles());
        File directory = new File(folder.getRoot(), "a/b");
        Compat.createDirectories(directory);
        Compat.createDirectories(directory);

        byte[] bytes = new byte[100_000];
        Arrays.fill(bytes, (byte) 7);
        File file = new File(directory, "one");
        Compat.write(file, bytes);
        assertArrayEquals(bytes, Compat.readAllBytes(file));
        File empty = new File(directory, "empty");
        Compat.write(empty, new byte[0]);
        assertEquals(0, Compat.readAllBytes(empty).length);

        assertThrows(IOException.class, () -> Compat.createNewFile(file));
        assertArrayEquals(bytes, Compat.readAllBytes(file));
        File created = new File(directory, "created");
        try (OutputStream output = Compat.createNewFile(created)) {
            output.write(1);
        }
        assertEquals(1, created.length());
        assertThrows(IOException.class, () -> Compat.move(file, created));
        assertTrue(file.exists());

        Set<String> names = new HashSet<>();
        Compat.visitNames(directory, names::add);
        assertEquals(new HashSet<>(Arrays.asList("one", "empty", "created")), names);
        File link = new File(directory, "link");
        java.nio.file.Files.createSymbolicLink(link.toPath(), file.toPath());
        assertTrue(Compat.isSymbolicLink(link));
        assertFalse(Compat.isSymbolicLink(file));
        assertFalse(Compat.isSymbolicLink(new File(directory, "missing")));
        assertThrows(IOException.class, () -> Compat.createNewFile(link));
        Compat.deleteIfExists(link);
        assertTrue(file.exists());
        Compat.moveAtomicallyReplacing(empty, created);
        assertEquals(0, created.length());

        assertThrows(IOException.class, () -> Compat.visitNames(file, (name) -> true));

        Compat.deleteIfExists(created);
        Compat.deleteIfExists(created);
        assertFalse(created.exists());
        assertThrows(IOException.class, () -> Compat.deleteIfExists(directory));
    }

    @Test
    public void mapHelpersMatchTheDefaultMethods() {
        Map<String, Integer> counts = new HashMap<>();
        Compat.increment(counts, "a");
        Compat.increment(counts, "a");
        assertEquals(2, (int) counts.get("a"));
        assertNull(Compat.computeIfPresent(counts, "b", (key, count) -> 1));
        Compat.computeIfPresent(counts, "a", (key, count) -> count == 2 ? null : count);
        assertTrue(counts.isEmpty());
        assertEquals(5, (int) Compat.computeIfAbsent(counts, "c", (key) -> 5));
        assertEquals(5, (int) Compat.computeIfAbsent(counts, "c", (key) -> 6));
        assertFalse(Compat.remove(counts, "c", 6));
        assertTrue(Compat.remove(counts, "c", 5));

        AtomicLong value = new AtomicLong(3);
        assertEquals(3, Compat.raise(value, 2));
        assertEquals(4, Compat.raise(value, 4));
        assertEquals(4, value.get());

        ThreadLocal<Long> local = Compat.threadLocal(() -> 9L);
        assertEquals(9L, (long) local.get());
    }

    @Test
    public void futuresSettleOnceAndNotifyEveryListener() throws Exception {
        Compat.CompletableFuture<String> future = new Compat.CompletableFuture<>();
        List<String> seen = new ArrayList<>();
        future.whenComplete((value, error) -> {
            throw new IllegalStateException("listener failure stays contained");
        });
        future.thenAccept(seen::add);
        assertThrows(TimeoutException.class, () -> future.get(1, TimeUnit.MILLISECONDS));
        assertEquals("pending", future.getNow("pending"));
        assertTrue(future.complete("done"));
        assertFalse(future.complete("again"));
        assertFalse(future.cancel(true));
        future.thenAccept(seen::add);
        assertEquals(Arrays.asList("done", "done"), seen);
        assertEquals("done", future.get());

        Compat.CompletableFuture<String> cancelled = new Compat.CompletableFuture<>();
        assertTrue(cancelled.cancel(true));
        assertTrue(cancelled.isCancelled());
        assertThrows(CancellationException.class, cancelled::get);
    }

    @Test
    public void allOfWaitsForEveryTaskBeforeReportingAFailure() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            AtomicLong finished = new AtomicLong();
            List<Compat.CompletableFuture<Void>> tasks = new ArrayList<>();
            tasks.add(
                Compat.CompletableFuture.runAsync(() -> {
                    throw new IllegalStateException("broken");
                }, pool)
            );
            tasks.add(
                Compat.CompletableFuture.runAsync(() -> {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                    finished.incrementAndGet();
                }, pool)
            );
            Compat.CompletableFuture<Void> all = Compat.CompletableFuture.allOf(tasks);
            ExecutionException error = assertThrows(ExecutionException.class, () -> all.get(10, TimeUnit.SECONDS));
            assertEquals("broken", error.getCause().getMessage());
            assertEquals(1, finished.get());
        } finally {
            pool.shutdownNow();
        }
        Compat.CompletableFuture.allOf(new ArrayList<>()).awaitDone();
    }
}
