/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import android.annotation.SuppressLint;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * File operations for release lines whose minSdk is below Android 8 (API 26), where java.nio.file does not exist.
 * Newer systems keep using java.nio.file.
 */
@SuppressLint("NewApi")
final class FileCompat {

    /** Whether java.nio.file is available. Tests turn it off to run the older path. */
    static volatile boolean nio = hasNio();

    private FileCompat() {}

    private static boolean hasNio() {
        try {
            Class.forName("java.nio.file.Files");
            return true;
        } catch (ClassNotFoundException | LinkageError missing) {
            return false;
        }
    }

    static boolean isSymbolicLink(final File file) {
        if (nio) return Files.isSymbolicLink(file.toPath());
        try {
            return OsConstants.S_ISLNK(Os.lstat(file.getPath()).st_mode);
        } catch (ErrnoException missing) {
            return false;
        }
    }

    static void deleteIfExists(final File file) throws IOException {
        if (nio) {
            Files.deleteIfExists(file.toPath());
        } else if (!file.delete() && file.exists()) {
            throw new IOException("Cannot delete " + file.getPath());
        }
    }

    static void createDirectories(final File directory) throws IOException {
        if (nio) {
            Files.createDirectories(directory.toPath());
        } else if (!directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Cannot create directory " + directory.getPath());
        }
    }

    static void write(final File file, final byte[] bytes) throws IOException {
        if (nio) {
            Files.write(file.toPath(), bytes);
            return;
        }
        try (OutputStream output = new FileOutputStream(file)) {
            output.write(bytes);
        }
    }

    static byte[] readAllBytes(final File file) throws IOException {
        if (nio) return Files.readAllBytes(file.toPath());
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            if (input.length() > Integer.MAX_VALUE) throw new IOException("File too large: " + file.getPath());
            final byte[] bytes = new byte[(int) input.length()];
            input.readFully(bytes);
            return bytes;
        }
    }

    /** Atomically moves a file on the same filesystem, replacing the target. */
    static void replace(final File source, final File target) throws IOException {
        if (nio) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } else if (!source.renameTo(target)) {
            throw new IOException("Cannot move " + source.getPath() + " to " + target.getPath());
        }
    }

    /** Moves a file or directory on the same filesystem and fails when the target exists. */
    static void move(final File source, final File target) throws IOException {
        if (nio) {
            Files.move(source.toPath(), target.toPath());
        } else if (target.exists() || !source.renameTo(target)) {
            throw new IOException("Cannot move " + source.getPath() + " to " + target.getPath());
        }
    }

    /** Opens a file that must not exist yet. */
    static OutputStream createNew(final File file) throws IOException {
        if (nio) return Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        if (!file.createNewFile()) throw new IOException("File already exists: " + file.getPath());
        return new FileOutputStream(file);
    }
}
