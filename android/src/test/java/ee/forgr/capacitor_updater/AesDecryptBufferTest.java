package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class AesDecryptBufferTest {

    private static final byte[] KEY_BYTES = keyBytes();
    private static final byte[] IV = ivBytes();

    @Test
    public void decryptAesStreamSizesSmallBuffersFromKnownLength() throws Exception {
        assertEquals(8192, decryptReadBufferBytes(encrypt(plain(2048))));
        assertEquals(8192, decryptReadBufferBytes(encrypt(plain(0))));
        assertEquals(12000, decryptReadBufferBytes(encrypt(plain(11984))));
        assertEquals(256 * 1024, decryptReadBufferBytes(encrypt(plain(256 * 1024))));
        assertEquals(256 * 1024, decryptReadBufferBytes(encrypt(plain(512 * 1024 + 1))));
        assertEquals(256 * 1024, decryptReadBufferBytesUnknownLength(encrypt(plain(2048))));
    }

    @Test
    public void decryptAesFileRoundTripsPadBoundaryAndAsyncSizes() throws Exception {
        final Path dir = Files.createTempDirectory("capgo-aes-sizes");
        try {
            final SecretKeySpec key = new SecretKeySpec(KEY_BYTES, "AES");
            for (final int size : new int[] { 1, 15, 16, 17, 2048, 8192, 256 * 1024, 512 * 1024 + 1 }) {
                final byte[] plain = plain(size);
                final File file = dir.resolve("cipher-" + size + ".bin").toFile();
                Files.write(file.toPath(), encrypt(plain));
                final MessageDigest digest = MessageDigest.getInstance("SHA-256");
                CryptoCipher.decryptAesFile(file, file, key, IV, false, null, digest);
                assertArrayEquals(plain, Files.readAllBytes(file.toPath()));
                assertEquals(CryptoCipher.calcChecksum(file), CryptoCipher.digestToHex(digest));
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    public void staleLengthHintStillReadsCiphertextToEof() throws Exception {
        final byte[] plain = plain(12_000);
        final byte[] ciphertext = encrypt(plain);
        final Cipher dec = decryptCipher();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        CryptoCipher.decryptAesStream(new ByteArrayInputStream(ciphertext), out, 1, dec, () -> false, null);
        assertArrayEquals(plain, out.toByteArray());
    }

    @Test
    public void shortAndCorruptCiphertextStillFail() throws Exception {
        final Path dir = Files.createTempDirectory("capgo-aes-corrupt");
        try {
            final SecretKeySpec key = new SecretKeySpec(KEY_BYTES, "AES");
            final byte[] valid = encrypt("capgo-aes-buffer".getBytes(StandardCharsets.UTF_8));
            final byte[][] bad = new byte[][] { Arrays.copyOf(valid, 8), Arrays.copyOf(valid, valid.length + 3), flipLast(valid) };
            for (final byte[] cipherBytes : bad) {
                final File file = Files.createTempFile(dir, "cipher", ".bin").toFile();
                Files.write(file.toPath(), cipherBytes);
                try {
                    CryptoCipher.decryptAesFile(file, key, IV);
                    fail("short or corrupt AES ciphertext must be rejected");
                } catch (IOException e) {
                    assertTrue(e.getMessage().contains("AES file decryption failed"));
                }
                assertArrayEquals(cipherBytes, Files.readAllBytes(file.toPath()));
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    public void decryptAesStreamHonorsCancellationOnSmallBuffers() throws Exception {
        final byte[] ciphertext = encrypt(plain(2048));
        final Cipher dec = decryptCipher();
        try {
            CryptoCipher.decryptAesStream(
                new ByteArrayInputStream(ciphertext),
                new ByteArrayOutputStream(),
                ciphertext.length,
                dec,
                () -> true,
                null
            );
            fail("cancelled small decrypt must stop");
        } catch (IOException e) {
            assertEquals("download_stopped", e.getMessage());
        }
    }

    private static int decryptReadBufferBytes(final byte[] ciphertext) throws Exception {
        final AtomicInteger largest = new AtomicInteger();
        final InputStream in = new ByteArrayInputStream(ciphertext) {
            @Override
            public int read(final byte[] b, final int off, final int len) {
                largest.accumulateAndGet(b.length, Math::max);
                return super.read(b, off, len);
            }
        };
        CryptoCipher.decryptAesStream(in, new ByteArrayOutputStream(), ciphertext.length, decryptCipher(), () -> false, null);
        return largest.get();
    }

    private static int decryptReadBufferBytesUnknownLength(final byte[] ciphertext) throws Exception {
        final AtomicInteger largest = new AtomicInteger();
        final InputStream in = new ByteArrayInputStream(ciphertext) {
            @Override
            public int read(final byte[] b, final int off, final int len) {
                largest.accumulateAndGet(b.length, Math::max);
                return super.read(b, off, len);
            }
        };
        CryptoCipher.decryptAesStream(in, new ByteArrayOutputStream(), -1, decryptCipher(), () -> false, null);
        return largest.get();
    }

    private static Cipher decryptCipher() throws Exception {
        final Cipher dec = Cipher.getInstance("AES/CBC/PKCS5Padding");
        dec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(KEY_BYTES, "AES"), new IvParameterSpec(IV));
        return dec;
    }

    private static byte[] encrypt(final byte[] plain) throws Exception {
        final Cipher enc = Cipher.getInstance("AES/CBC/PKCS5Padding");
        enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(KEY_BYTES, "AES"), new IvParameterSpec(IV));
        return enc.doFinal(plain);
    }

    private static byte[] plain(final int size) {
        final byte[] plain = new byte[size];
        for (int i = 0; i < size; i++) {
            plain[i] = (byte) (i * 31);
        }
        return plain;
    }

    private static void deleteRecursively(final Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk
                .sorted((left, right) -> right.compareTo(left))
                .forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                        path.toFile().deleteOnExit();
                    }
                });
        }
    }

    private static byte[] flipLast(final byte[] data) {
        final byte[] copy = data.clone();
        copy[copy.length - 1] ^= 0x5a;
        return copy;
    }

    private static byte[] keyBytes() {
        final byte[] key = new byte[16];
        for (int i = 0; i < 16; i++) {
            key[i] = (byte) (31 - i);
        }
        return key;
    }

    private static byte[] ivBytes() {
        final byte[] iv = new byte[16];
        for (int i = 0; i < 16; i++) {
            iv[i] = (byte) i;
        }
        return iv;
    }
}
