package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.crypto.Cipher;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class CryptoHexFastPathTest {

    private static final String REGEX = "^[0-9a-fA-F]+$";

    @BeforeClass
    public static void setUpClass() {
        CryptoCipher.setLogger(new Logger("CryptoHexFastPathTest", new Logger.Options(Logger.LogLevel.silent)));
    }

    private static String repeat(final char c, final int count) {
        final char[] chars = new char[count];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    private static String toHexLower(final byte[] bytes) {
        final StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (final byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    @Test
    public void isHexStringAndIsSha256HexMatchRegexParity() {
        final String validLower64 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        final String validUpper64 = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF";
        final String validMixed64 = "0123456789abcdef0123456789ABCDEF9876543210fedcba9876543210FEDCBA";
        final String validHex512 = repeat('a', 256) + repeat('F', 256);

        final List<String> samples = new ArrayList<>(
            Arrays.asList(
                null,
                "",
                "a",
                "ab",
                "abc",
                repeat('0', 63),
                repeat('0', 65),
                repeat('9', 128),
                validLower64,
                validUpper64,
                validMixed64,
                validHex512,
                // Non-ASCII digits / letters / surrogate pairs.
                "\u0660\u0661",
                repeat('\u0660', 64),
                repeat('a', 63) + "\u0660",
                repeat('a', 63) + "\uFF10",
                repeat('a', 63) + "\uFF21",
                repeat('a', 62) + "\uD83D\uDD25",
                // Line terminators / whitespace.
                "00\n",
                repeat('a', 64) + "\n",
                repeat('a', 63) + "\n",
                repeat('a', 63) + "\r",
                repeat('a', 63) + " ",
                repeat('a', 63) + "\0"
            )
        );

        // Exhaustive check of all char values 0..255 in 64-char and 512-char strings.
        for (int code = 0; code <= 255; code++) {
            final char c = (char) code;
            samples.add(String.valueOf(c));
            samples.add(c + repeat('a', 63));
            samples.add(repeat('a', 31) + c + repeat('b', 32));
            samples.add(repeat('a', 63) + c);
            samples.add(repeat('a', 511) + c);
        }

        for (final String sample : samples) {
            final boolean expectedHex = sample != null && sample.matches(REGEX);
            final boolean expectedSha256 = sample != null && sample.length() == 64 && sample.matches(REGEX);

            assertEquals("isHexString parity mismatch for: " + sample, expectedHex, CryptoCipher.isHexString(sample));
            assertEquals("CryptoCipher.isSha256Hex parity mismatch for: " + sample, expectedSha256, CryptoCipher.isSha256Hex(sample));
            assertEquals("DownloadService.isSha256Hex parity mismatch for: " + sample, expectedSha256, DownloadService.isSha256Hex(sample));
        }

        assertTrue(CryptoCipher.isSha256Hex(validLower64));
        assertTrue(CryptoCipher.isSha256Hex(validUpper64));
        assertTrue(CryptoCipher.isSha256Hex(validMixed64));
        assertTrue(CryptoCipher.isHexString(validHex512));
        assertFalse(CryptoCipher.isSha256Hex(validHex512));
    }

    @Test
    public void decryptBundleChecksumRejectsInvalidHexAndAcceptsValidEncryptedHex() throws Exception {
        final KeyPairGenerator keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        final KeyPair keyPair = keyGen.generateKeyPair();
        final PublicKey publicKey = keyPair.getPublic();
        final PrivateKey privateKey = keyPair.getPrivate();

        final List<String> nonHexInputs = Arrays.asList(
            null,
            "",
            "a",
            "abc",
            "00\n",
            repeat('a', 63) + "g",
            repeat('a', 511) + "/",
            repeat('a', 511) + ":",
            repeat('a', 511) + "@",
            repeat('a', 511) + "G",
            repeat('a', 511) + "`",
            repeat('a', 511) + "g",
            repeat('a', 511) + "\u0660",
            repeat('a', 510) + "\u0660\u0661",
            repeat('a', 511) + "\n",
            repeat('a', 512) + "0"
        );

        for (final String badInput : nonHexInputs) {
            final IOException err = assertThrows(IOException.class, () -> CryptoCipher.decryptBundleChecksum(badInput, publicKey));
            assertTrue(
                "Expected hex validation error for input length " +
                    (badInput == null ? "null" : badInput.length()) +
                    ", got: " +
                    err.getMessage(),
                err.getMessage().contains("Bundle checksum is not hex encoded")
            );
        }

        // Valid even-length hex of non-RSA length passes hex check and hits RSA length check.
        final IOException wrongLengthErr = assertThrows(IOException.class, () ->
            CryptoCipher.decryptBundleChecksum(repeat('a', 64), publicKey)
        );
        assertTrue(wrongLengthErr.getMessage().contains("Bundle checksum is not encrypted"));

        // Valid RSA-2048 encrypted 64-byte (plaintext + ciphertext SHA-256) payload succeeds in lower, upper, and mixed hex.
        final byte[] payload = new byte[64];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 3 + 1);
        }
        final Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsa.init(Cipher.ENCRYPT_MODE, privateKey);
        final byte[] encrypted = rsa.doFinal(payload);
        assertEquals(256, encrypted.length);

        final String hexLower = toHexLower(encrypted);
        final String hexUpper = hexLower.toUpperCase(Locale.US);
        final String hexMixed = hexLower.substring(0, 256) + hexUpper.substring(256);
        final String expectedFullHex = toHexLower(payload);
        final String expectedPlain = expectedFullHex.substring(0, 64);
        final String expectedCipher = expectedFullHex.substring(64);

        for (final String candidate : Arrays.asList(hexLower, hexUpper, hexMixed)) {
            final CryptoCipher.BundleChecksum result = CryptoCipher.decryptBundleChecksum(candidate, publicKey);
            assertNotNull(result);
            assertEquals(expectedPlain, result.plain);
            assertEquals(expectedCipher, result.ciphertext);
        }
    }
}
