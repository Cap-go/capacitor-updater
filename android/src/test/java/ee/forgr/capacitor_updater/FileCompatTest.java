package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class FileCompatTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @After
    public void restoreNio() {
        FileCompat.nio = true;
    }

    @Test
    public void behavesTheSameWithAndWithoutNio() throws Exception {
        for (boolean nio : new boolean[] { true, false }) {
            FileCompat.nio = nio;
            File root = new File(temp.getRoot(), "nio-" + nio + "/nested");
            FileCompat.createDirectories(root);
            FileCompat.createDirectories(root);
            assertTrue(root.isDirectory());

            File first = new File(root, "first");
            File second = new File(root, "second");
            FileCompat.write(first, new byte[] { 1, 2, 3 });
            FileCompat.write(second, new byte[] { 4 });
            assertThrows(IOException.class, () -> FileCompat.move(first, second));
            assertThrows(IOException.class, () -> FileCompat.createDirectories(first));
            FileCompat.replace(first, second);
            assertFalse(first.exists());
            assertArrayEquals(new byte[] { 1, 2, 3 }, FileCompat.readAllBytes(second));
            assertThrows(IOException.class, () -> FileCompat.readAllBytes(first));

            assertThrows(IOException.class, () -> FileCompat.createNew(second));
            assertArrayEquals(new byte[] { 1, 2, 3 }, FileCompat.readAllBytes(second));
            try (OutputStream output = FileCompat.createNew(first)) {
                output.write(7);
            }
            assertArrayEquals(new byte[] { 7 }, FileCompat.readAllBytes(first));

            assertThrows(IOException.class, () -> FileCompat.deleteIfExists(root));
            FileCompat.move(root, new File(root.getParentFile(), "moved"));
            FileCompat.deleteIfExists(root);
            FileCompat.deleteIfExists(new File(root.getParentFile(), "moved/first"));
            assertFalse(new File(root.getParentFile(), "moved/first").exists());
        }
    }
}
