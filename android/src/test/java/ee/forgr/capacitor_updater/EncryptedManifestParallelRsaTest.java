package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.res.AssetManager;
import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.InvalidKeyException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class EncryptedManifestParallelRsaTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static KeyPair primaryKeyPair;
    private static KeyPair secondaryKeyPair;
    private static String primaryPublicKeyPem;

    @BeforeClass
    public static void setUpClass() throws Exception {
        CryptoCipher.setLogger(new Logger("EncryptedManifestParallelRsaTest", new Logger.Options(Logger.LogLevel.silent)));
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair first = gen.generateKeyPair();
        KeyPair second = gen.generateKeyPair();
        BigInteger firstModulus = ((RSAPublicKey) first.getPublic()).getModulus();
        BigInteger secondModulus = ((RSAPublicKey) second.getPublic()).getModulus();
        while (firstModulus.equals(secondModulus)) {
            second = gen.generateKeyPair();
            secondModulus = ((RSAPublicKey) second.getPublic()).getModulus();
        }
        // Order moduli so primary < secondary: any ciphertext under primary is strictly smaller than secondary's
        // modulus, making wrong-key decryption deterministically throw BadPaddingException instead of
        // IllegalBlockSizeException (DATA_TOO_LARGE_FOR_MODULUS).
        if (firstModulus.compareTo(secondModulus) < 0) {
            primaryKeyPair = first;
            secondaryKeyPair = second;
        } else {
            primaryKeyPair = second;
            secondaryKeyPair = first;
        }
        primaryPublicKeyPem = toPkcs1Pem(primaryKeyPair.getPublic());
    }

    /** Extract PKCS#1 RSAPublicKey DER from X.509 SPKI DER (standard 24-byte header for RSA-2048). */
    private static String toPkcs1Pem(PublicKey publicKey) {
        byte[] spki = publicKey.getEncoded();
        // Skip ASN.1 SPKI wrapper to raw RSAPublicKey BIT STRING payload.
        int idx = 0;
        if (spki[idx++] != 0x30) throw new IllegalStateException("Expected SEQUENCE");
        idx = skipDerLength(spki, idx);
        // AlgorithmIdentifier SEQUENCE
        if (spki[idx++] != 0x30) throw new IllegalStateException("Expected AlgorithmIdentifier SEQUENCE");
        int algLen = readDerLength(spki, idx);
        idx = skipDerLength(spki, idx) + algLen;
        // BIT STRING
        if (spki[idx++] != 0x03) throw new IllegalStateException("Expected BIT STRING");
        int bitLen = readDerLength(spki, idx);
        idx = skipDerLength(spki, idx);
        if (spki[idx++] != 0x00) throw new IllegalStateException("Expected 0 unused bits");
        byte[] pkcs1 = Arrays.copyOfRange(spki, idx, idx + bitLen - 1);
        return "-----BEGIN RSA PUBLIC KEY-----\n" + Base64.getEncoder().encodeToString(pkcs1) + "\n-----END RSA PUBLIC KEY-----";
    }

    private static int readDerLength(byte[] der, int offset) {
        int b = der[offset] & 0xff;
        if ((b & 0x80) == 0) return b;
        int numBytes = b & 0x7f;
        int len = 0;
        for (int i = 0; i < numBytes; i++) {
            len = (len << 8) | (der[offset + 1 + i] & 0xff);
        }
        return len;
    }

    private static int skipDerLength(byte[] der, int offset) {
        int b = der[offset] & 0xff;
        return (b & 0x80) == 0 ? offset + 1 : offset + 1 + (b & 0x7f);
    }

    private static String bytesToHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(out);
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static String signV4Checksum(PrivateKey privateKey, byte[] plainSha256, byte[] cipherSha256) throws Exception {
        byte[] payload = new byte[64];
        System.arraycopy(plainSha256, 0, payload, 0, 32);
        System.arraycopy(cipherSha256, 0, payload, 32, 32);
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, privateKey);
        return bytesToHex(cipher.doFinal(payload));
    }

    private static String makeSessionKey(PrivateKey privateKey, byte[] iv, byte[] aesKey) throws Exception {
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, privateKey);
        byte[] encKey = cipher.doFinal(aesKey);
        return Base64.getEncoder().encodeToString(iv) + ":" + Base64.getEncoder().encodeToString(encKey);
    }

    @Test
    public void isSha256HexMatchesExactAsciiHexContract() {
        assertFalse(CryptoCipher.isSha256Hex(null));
        assertFalse(CryptoCipher.isSha256Hex(""));
        assertFalse(CryptoCipher.isSha256Hex("a".repeat(63)));
        assertFalse(CryptoCipher.isSha256Hex("a".repeat(65)));
        assertTrue(CryptoCipher.isSha256Hex("0123456789abcdef0123456789ABCDEF0123456789abcdef0123456789ABCDEF"));
        for (char bad : new char[] { '/', ':', '@', 'G', 'g', '`', ' ', '-', '\u0660' }) {
            assertFalse("Should reject " + bad, CryptoCipher.isSha256Hex("a".repeat(63) + bad));
        }
    }

    @Test
    public void threadLocalRsaCipherHandlesKeyRotationAndErrorsWithoutPoisoning() throws Exception {
        PublicKey k1 = primaryKeyPair.getPublic();
        PublicKey k2 = secondaryKeyPair.getPublic();
        byte[] p1 = sha256("payload-1".getBytes(StandardCharsets.UTF_8));
        byte[] p2 = sha256("payload-2".getBytes(StandardCharsets.UTF_8));

        Cipher enc1 = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        enc1.init(Cipher.ENCRYPT_MODE, primaryKeyPair.getPrivate());
        byte[] c1 = enc1.doFinal(p1);

        Cipher enc2 = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        enc2.init(Cipher.ENCRYPT_MODE, secondaryKeyPair.getPrivate());
        byte[] c2 = enc2.doFinal(p2);

        // Same key reuse
        assertArrayEquals(p1, CryptoCipher.decryptRSA(c1, k1));
        assertArrayEquals(p1, CryptoCipher.decryptRSA(c1, k1));

        // Key rotation on the same thread
        assertArrayEquals(p2, CryptoCipher.decryptRSA(c2, k2));
        assertArrayEquals(p1, CryptoCipher.decryptRSA(c1, k1));

        // Tampered ciphertext throws and does NOT poison subsequent valid decrypt
        byte[] tampered = c1.clone();
        tampered[128] ^= 0x55;
        assertThrows(BadPaddingException.class, () -> CryptoCipher.decryptRSA(tampered, k1));
        assertArrayEquals(p1, CryptoCipher.decryptRSA(c1, k1));

        // Wrong key throws deterministically (modulus(k1) < modulus(k2) => c1 < modulus(k2)) and does NOT poison
        // subsequent valid decrypt
        assertThrows(BadPaddingException.class, () -> CryptoCipher.decryptRSA(c1, k2));
        assertArrayEquals(p2, CryptoCipher.decryptRSA(c2, k2));

        // Block >= modulus (Conscrypt IllegalBlockSizeException / SunJCE BadPaddingException) also does NOT poison
        // subsequent valid decrypt
        byte[] oversizedBlock = new byte[256];
        Arrays.fill(oversizedBlock, (byte) 0xFF);
        Exception oversizedError = assertThrows(Exception.class, () -> CryptoCipher.decryptRSA(oversizedBlock, k2));
        assertTrue(
            "Expected BadPaddingException or IllegalBlockSizeException, got " + oversizedError.getClass().getName(),
            oversizedError instanceof BadPaddingException || oversizedError instanceof IllegalBlockSizeException
        );
        assertArrayEquals(p2, CryptoCipher.decryptRSA(c2, k2));

        // Null key throws InvalidKeyException and does NOT poison subsequent valid decrypt
        assertThrows(InvalidKeyException.class, () -> CryptoCipher.decryptRSA(c1, null));
        assertArrayEquals(p1, CryptoCipher.decryptRSA(c1, k1));

        // Error (not just Exception/RuntimeException) during init evicts cached cipher without poisoning subsequent calls
        RSAPublicKey throwingErrorKey = new RSAPublicKey() {
            @Override
            public BigInteger getPublicExponent() {
                throw new AssertionError("simulated-key-error");
            }

            @Override
            public BigInteger getModulus() {
                throw new AssertionError("simulated-key-error");
            }

            @Override
            public String getAlgorithm() {
                return "RSA";
            }

            @Override
            public String getFormat() {
                return "X.509";
            }

            @Override
            public byte[] getEncoded() {
                throw new AssertionError("simulated-key-error");
            }
        };
        assertThrows(AssertionError.class, () -> CryptoCipher.decryptRSA(c1, throwingErrorKey));
        assertArrayEquals(p1, CryptoCipher.decryptRSA(c1, k1));
    }

    @Test
    public void decryptBundleChecksumsBatchParitySmallAndLargeManifests() throws Exception {
        for (int count : new int[] { 0, 1, 20, 31, 32, 128 }) {
            String[] raw = new String[count];
            String[] expectedPlain = new String[count];
            String[] expectedCipher = new String[count];
            for (int i = 0; i < count; i++) {
                byte[] p = sha256(("plain-" + count + "-" + i).getBytes(StandardCharsets.UTF_8));
                byte[] c = sha256(("cipher-" + count + "-" + i).getBytes(StandardCharsets.UTF_8));
                raw[i] = signV4Checksum(primaryKeyPair.getPrivate(), p, c);
                expectedPlain[i] = bytesToHex(p);
                expectedCipher[i] = bytesToHex(c);
            }

            // Encrypted batch via parsed PublicKey
            CryptoCipher.BatchChecksumResult[] batch = CryptoCipher.decryptBundleChecksumsBatch(raw, primaryKeyPair.getPublic());
            assertEquals(count, batch.length);
            for (int i = 0; i < count; i++) {
                assertNotNull("Expected result at index " + i, batch[i]);
                assertNull("Unexpected error at index " + i, batch[i].error);
                assertNotNull("Expected checksum at index " + i, batch[i].checksum);
                CryptoCipher.BundleChecksum serial = CryptoCipher.decryptBundleChecksum(raw[i], primaryKeyPair.getPublic());
                assertEquals(serial.plain, batch[i].checksum.plain);
                assertEquals(serial.ciphertext, batch[i].checksum.ciphertext);
                assertEquals(expectedPlain[i], batch[i].checksum.plain);
                assertEquals(expectedCipher[i], batch[i].checksum.ciphertext);
            }

            // Plaintext passthrough when parsedPublicKey is null
            CryptoCipher.BatchChecksumResult[] plain = CryptoCipher.decryptBundleChecksumsBatch(expectedPlain, null);
            assertEquals(count, plain.length);
            for (int i = 0; i < count; i++) {
                assertNotNull("Expected plain result at index " + i, plain[i]);
                assertNull("Unexpected plain error at index " + i, plain[i].error);
                assertEquals(expectedPlain[i], plain[i].checksum.plain);
                assertNull(plain[i].checksum.ciphertext);
            }
        }
    }

    @Test
    public void decryptBundleChecksumsBatchCapturesInvalidEntriesAtStartMiddleEnd() throws Exception {
        final int count = 96;
        String[] valid = new String[count];
        for (int i = 0; i < count; i++) {
            byte[] p = sha256(("p-" + i).getBytes(StandardCharsets.UTF_8));
            byte[] c = sha256(("c-" + i).getBytes(StandardCharsets.UTF_8));
            valid[i] = signV4Checksum(primaryKeyPair.getPrivate(), p, c);
        }

        // Non-hex at index 0, wrong length at middle, tampered signature at end
        int[] badIndices = new int[] { 0, count / 2, count - 1 };
        for (int badIdx : badIndices) {
            String[] copy = valid.clone();
            if (badIdx == 0) {
                copy[badIdx] = "not-valid-hex!";
            } else if (badIdx == count / 2) {
                copy[badIdx] = "a".repeat(64);
            } else {
                // Flip a hex char in the RSA signature
                char first = copy[badIdx].charAt(0);
                copy[badIdx] = (first == '0' ? '1' : '0') + copy[badIdx].substring(1);
            }
            CryptoCipher.BatchChecksumResult[] results = CryptoCipher.decryptBundleChecksumsBatch(copy, primaryKeyPair.getPublic());
            assertEquals(count, results.length);
            for (int i = 0; i < count; i++) {
                assertNotNull("Slot " + i + " must be populated", results[i]);
                if (i == badIdx) {
                    assertNull("Invalid entry at " + badIdx + " must not produce checksum", results[i].checksum);
                    assertNotNull("Invalid entry at " + badIdx + " must record IOException", results[i].error);
                } else {
                    assertNotNull("Valid sibling slot " + i + " must succeed", results[i].checksum);
                    assertNull("Valid sibling slot " + i + " must have no error", results[i].error);
                }
            }
        }

        // Multiple invalid entries each report their specific IOException without hiding earlier failures
        String[] multiBad = valid.clone();
        multiBad[5] = "abc";
        multiBad[70] = "aa".repeat(32);
        CryptoCipher.BatchChecksumResult[] multiResults = CryptoCipher.decryptBundleChecksumsBatch(multiBad, primaryKeyPair.getPublic());
        assertNotNull(multiResults[5].error);
        assertTrue(
            "Expected index 5 encoding error, got: " + multiResults[5].error.getMessage(),
            multiResults[5].error.getMessage().contains("not hex or base64 encoded")
        );
        assertNotNull(multiResults[70].error);
        assertTrue(
            "Expected index 70 length error, got: " + multiResults[70].error.getMessage(),
            multiResults[70].error.getMessage().contains("not encrypted")
        );
    }

    @Test
    public void decryptBundleChecksumsBatchHandlesMixedValidEmptyAndTamperedEntries() throws Exception {
        final int count = 64;
        String[] mixed = new String[count];
        String[] expectedPlain = new String[count];
        for (int i = 0; i < count; i++) {
            if (i % 10 == 0) {
                mixed[i] = "";
            } else if (i == 17) {
                mixed[i] = null;
            } else if (i == 33) {
                mixed[i] = "bad-hex";
            } else if (i == 55) {
                mixed[i] = "ab".repeat(32); // 32 bytes, not 256
            } else {
                byte[] p = sha256(("mix-p-" + i).getBytes(StandardCharsets.UTF_8));
                byte[] c = sha256(("mix-c-" + i).getBytes(StandardCharsets.UTF_8));
                mixed[i] = signV4Checksum(primaryKeyPair.getPrivate(), p, c);
                expectedPlain[i] = bytesToHex(p);
            }
        }

        CryptoCipher.BatchChecksumResult[] results = CryptoCipher.decryptBundleChecksumsBatch(mixed, primaryKeyPair.getPublic());
        assertEquals(count, results.length);
        for (int i = 0; i < count; i++) {
            if (i % 10 == 0 || i == 17) {
                assertNull("Empty/null slot " + i, results[i]);
            } else if (i == 33 || i == 55) {
                assertNotNull("Error slot " + i, results[i]);
                assertNull(results[i].checksum);
                assertNotNull(results[i].error);
            } else {
                assertNotNull("Valid slot " + i, results[i]);
                assertNull(results[i].error);
                assertNotNull(results[i].checksum);
                assertEquals(expectedPlain[i], results[i].checksum.plain);
                assertNotNull(results[i].checksum.ciphertext);
            }
        }
    }

    @Test
    public void decryptionSessionDecryptBytesReusesAesCipherSafelyAcrossDistinctPayloadsAndSessions() throws Exception {
        SecureRandom rng = new SecureRandom();
        byte[] iv1 = new byte[16];
        byte[] key1 = new byte[16];
        byte[] iv2 = new byte[16];
        byte[] key2 = new byte[16];
        rng.nextBytes(iv1);
        rng.nextBytes(key1);
        rng.nextBytes(iv2);
        rng.nextBytes(key2);

        String sessionKey1 = makeSessionKey(primaryKeyPair.getPrivate(), iv1, key1);
        String sessionKey2 = makeSessionKey(primaryKeyPair.getPrivate(), iv2, key2);

        CryptoCipher.DecryptionSession s1 = new CryptoCipher.DecryptionSession(
            primaryPublicKeyPem,
            sessionKey1,
            primaryKeyPair.getPublic()
        );
        CryptoCipher.DecryptionSession s2 = new CryptoCipher.DecryptionSession(
            primaryPublicKeyPem,
            sessionKey2,
            primaryKeyPair.getPublic()
        );

        Cipher enc1 = Cipher.getInstance("AES/CBC/PKCS5Padding");
        enc1.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key1, "AES"), new IvParameterSpec(iv1));
        Cipher enc2 = Cipher.getInstance("AES/CBC/PKCS5Padding");
        enc2.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key2, "AES"), new IvParameterSpec(iv2));

        // Decrypt 100 distinct multi-block 2KiB payloads alternating between sessions on the same thread.
        for (int i = 0; i < 100; i++) {
            byte[] plain = new byte[2048];
            for (int j = 0; j < plain.length; j++) {
                plain[j] = (byte) ((i * 29 + j * 13) & 0xff);
            }
            byte[] c1 = enc1.doFinal(plain);
            String c1Hash = bytesToHex(sha256(c1));
            byte[] out1 = s1.decryptBytes(c1, c1.length, c1Hash, c1Hash, true, null);
            assertArrayEquals("s1 mismatch at " + i, plain, out1);

            byte[] c2 = enc2.doFinal(plain);
            String c2Hash = bytesToHex(sha256(c2));
            byte[] out2 = s2.decryptBytes(c2, c2.length, c2Hash, c2Hash, true, null);
            assertArrayEquals("s2 mismatch at " + i, plain, out2);

            // Tampered ciphertext rejected before AES, never poisoning next call
            if (i % 25 == 0) {
                byte[] bad = c1.clone();
                bad[0] ^= 0x01;
                assertThrows(IOException.class, () -> s1.decryptBytes(bad, bad.length, c1Hash, null, true, null));
            }
        }
    }

    @Test
    public void getMissingBundleFilesHandlesLargeEncryptedManifestInParallel() throws Exception {
        File cacheDir = temp.newFolder("cache");
        File capgoCache = new File(cacheDir, "capgo_downloads");
        assertTrue(capgoCache.mkdirs());
        File filesDir = temp.newFolder("files");

        Context ctx = mock(Context.class);
        AssetManager assets = mock(AssetManager.class);
        when(assets.open(anyString())).thenThrow(new java.io.FileNotFoundException("no asset"));
        when(ctx.getCacheDir()).thenReturn(cacheDir);
        when(ctx.getFilesDir()).thenReturn(filesDir);
        when(ctx.getAssets()).thenReturn(assets);

        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            protected Context context() {
                return ctx;
            }
        };
        updater.setPublicKey(primaryPublicKeyPem);
        updater.documentsDir = temp.newFolder("docs");

        final int total = 64;
        JSONArray manifest = new JSONArray();
        for (int i = 0; i < total; i++) {
            String fileName = "assets/file-" + i + ".js";
            JSONObject entry = new JSONObject();
            entry.put("file_name", fileName);
            entry.put("download_url", "https://example.com/" + fileName);
            if (i == 40) {
                // Invalid checksum entry must be treated as missing (fail-safe)
                entry.put("file_hash", "invalid-not-hex");
            } else {
                byte[] content = ("content-" + i).getBytes(StandardCharsets.UTF_8);
                byte[] pHash = sha256(content);
                byte[] cHash = sha256(("cipher-" + i).getBytes(StandardCharsets.UTF_8));
                String pHex = bytesToHex(pHash);
                entry.put("file_hash", signV4Checksum(primaryKeyPair.getPrivate(), pHash, cHash));
                if (i % 2 == 0) {
                    // Place even entries in delta cache
                    Files.write(new File(capgoCache, pHex + "_file-" + i + ".js").toPath(), content);
                }
            }
            manifest.put(entry);
        }

        // Valid session key format -> 31 cached (evens except 40), 33 missing (32 odds + 40)
        JSONArray missing = updater.getMissingBundleFiles(manifest, "ivBase64:keyBase64");
        assertEquals(33, missing.length());

        // Missing/invalid session key -> all 64 entries reported missing (fail closed)
        JSONArray missingNoSession = updater.getMissingBundleFiles(manifest, "");
        assertEquals(total, missingNoSession.length());
    }

    @Test
    public void decryptBundleChecksumsBatchLogsUnexpectedWorkerExceptions() throws Exception {
        final int count = 64;
        String[] raw = new String[count];
        byte[] p = sha256("worker-log-plain".getBytes(StandardCharsets.UTF_8));
        byte[] c = sha256("worker-log-cipher".getBytes(StandardCharsets.UTF_8));
        String signed = signV4Checksum(primaryKeyPair.getPrivate(), p, c);
        Arrays.fill(raw, signed);

        RSAPublicKey realKey = (RSAPublicKey) primaryKeyPair.getPublic();
        RSAPublicKey workerThrowingKey = new RSAPublicKey() {
            private void failOnWorker() {
                if (Thread.currentThread().getName().startsWith("capgo-rsa-checksum-")) {
                    throw new AssertionError("simulated-worker-crash");
                }
            }

            @Override
            public BigInteger getPublicExponent() {
                failOnWorker();
                return realKey.getPublicExponent();
            }

            @Override
            public BigInteger getModulus() {
                failOnWorker();
                return realKey.getModulus();
            }

            @Override
            public String getAlgorithm() {
                return realKey.getAlgorithm();
            }

            @Override
            public String getFormat() {
                return realKey.getFormat();
            }

            @Override
            public byte[] getEncoded() {
                failOnWorker();
                return realKey.getEncoded();
            }
        };

        Logger previousLogger = CryptoCipher.getLogger();
        Logger spyLogger = mock(Logger.class);
        CryptoCipher.setLogger(spyLogger);
        try {
            CryptoCipher.BatchChecksumResult[] results = CryptoCipher.decryptBundleChecksumsBatch(raw, workerThrowingKey);
            assertEquals(count, results.length);
            // Local chunk (index 0) succeeded while worker slots failed safely and logged their exception.
            assertNotNull(results[0]);
            assertNull(results[0].error);
            if (Runtime.getRuntime().availableProcessors() > 1) {
                verify(spyLogger, atLeastOnce()).error(
                    argThat((msg) -> msg != null && msg.contains("Unexpected checksum batch worker failure"))
                );
            }
        } finally {
            CryptoCipher.setLogger(previousLogger);
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch, CountDownLatch onInterrupt) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        boolean interrupted = false;
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            try {
                if (latch.await(remaining, TimeUnit.NANOSECONDS)) {
                    break;
                }
            } catch (InterruptedException ie) {
                interrupted = true;
                if (onInterrupt != null) {
                    onInterrupt.countDown();
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitPoolTasksCompleted(ThreadPoolExecutor pool, long targetCompleted) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (pool.getCompletedTaskCount() < targetCompleted && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertTrue("Expected checksum pool tasks to complete promptly", pool.getCompletedTaskCount() >= targetCompleted);
    }

    @Test
    public void decryptBundleChecksumsBatchInterruptionDoesNotMutateReturnedArrayAndStopsWorkersPromptly() throws Exception {
        final int count = 64;
        final int workers = CryptoCipher.checksumWorkerCount(count);
        assumeTrue("Requires parallel checksum workers", workers > 1);
        final int submittedWorkers = workers - 1;
        final ThreadPoolExecutor pool = CryptoCipher.getChecksumPool();

        final String[] raw = new String[count];
        final String[] expectedPlain = new String[count];
        final String[] expectedCipher = new String[count];
        for (int i = 0; i < count; i++) {
            byte[] p = sha256(("interrupt-plain-" + i).getBytes(StandardCharsets.UTF_8));
            byte[] c = sha256(("interrupt-cipher-" + i).getBytes(StandardCharsets.UTF_8));
            expectedPlain[i] = bytesToHex(p);
            expectedCipher[i] = bytesToHex(c);
            raw[i] = signV4Checksum(primaryKeyPair.getPrivate(), p, c);
        }

        final RSAPublicKey realKey = (RSAPublicKey) primaryKeyPair.getPublic();

        // Phase 1: Block one worker mid-chunk on valid entries, interrupt the caller, snapshot the returned array,
        // release the worker, and verify the returned array never mutates afterward.
        final CountDownLatch workerBlocked = new CountDownLatch(1);
        final CountDownLatch workerInterrupted = new CountDownLatch(1);
        final CountDownLatch releaseWorker = new CountDownLatch(1);
        final AtomicBoolean blockedOneWorker = new AtomicBoolean(false);
        final RSAPublicKey blockingKey = new RSAPublicKey() {
            @Override
            public BigInteger getPublicExponent() {
                return realKey.getPublicExponent();
            }

            @Override
            public BigInteger getModulus() {
                if (Thread.currentThread().getName().startsWith("capgo-rsa-checksum-") && blockedOneWorker.compareAndSet(false, true)) {
                    workerBlocked.countDown();
                    awaitUninterruptibly(releaseWorker, workerInterrupted);
                }
                return realKey.getModulus();
            }

            @Override
            public String getAlgorithm() {
                return realKey.getAlgorithm();
            }

            @Override
            public String getFormat() {
                return realKey.getFormat();
            }

            @Override
            public byte[] getEncoded() {
                return realKey.getEncoded();
            }
        };

        final long completedBeforeValid = pool.getCompletedTaskCount();
        final CountDownLatch callerReturned = new CountDownLatch(1);
        final AtomicReference<CryptoCipher.BatchChecksumResult[]> callerResult = new AtomicReference<>();
        final AtomicBoolean callerInterruptedAfterReturn = new AtomicBoolean(false);
        Thread callerThread = new Thread(() -> {
            callerResult.set(CryptoCipher.decryptBundleChecksumsBatch(raw, blockingKey));
            callerInterruptedAfterReturn.set(Thread.currentThread().isInterrupted());
            callerReturned.countDown();
        }, "test-batch-interrupt-caller-valid");
        callerThread.start();
        try {
            assertTrue("Blocked worker should enter key init", workerBlocked.await(5, TimeUnit.SECONDS));
            callerThread.interrupt();
            assertTrue("Caller should return promptly on interrupt", callerReturned.await(5, TimeUnit.SECONDS));
            callerThread.join(5000);
            assertTrue("Caller interrupt flag must be restored", callerInterruptedAfterReturn.get());

            CryptoCipher.BatchChecksumResult[] returned = callerResult.get();
            assertNotNull(returned);
            assertEquals(count, returned.length);
            CryptoCipher.BatchChecksumResult[] snapshot = returned.clone();

            int nullSlots = 0;
            for (int i = 0; i < count; i++) {
                if (snapshot[i] == null) {
                    nullSlots++;
                } else {
                    assertNull(snapshot[i].error);
                    assertNotNull(snapshot[i].checksum);
                    assertEquals(expectedPlain[i], snapshot[i].checksum.plain);
                    assertEquals(expectedCipher[i], snapshot[i].checksum.ciphertext);
                }
            }
            assertTrue("Interrupted batch should leave unfinished worker slots null for fail-safe fallback", nullSlots > 0);
            assertTrue("cancel(true) should interrupt the blocked worker", workerInterrupted.await(5, TimeUnit.SECONDS));

            releaseWorker.countDown();
            awaitPoolTasksCompleted(pool, completedBeforeValid + submittedWorkers);

            for (int i = 0; i < count; i++) {
                assertSame("Returned array slot " + i + " must remain stable after worker release", snapshot[i], returned[i]);
            }
        } finally {
            releaseWorker.countDown();
            callerThread.interrupt();
            callerThread.join(2000);
        }

        // Phase 2: Tampered entries evict ThreadLocal cipher on every attempt, so each attempted entry calls
        // getModulus() during cipher.init(). Verify a cancelled worker stops after its single in-flight entry.
        byte[] tamperedBytes = new byte[raw[0].length() / 2];
        for (int i = 0; i < tamperedBytes.length; i++) {
            tamperedBytes[i] = (byte) Integer.parseInt(raw[0].substring(i * 2, i * 2 + 2), 16);
        }
        tamperedBytes[128] ^= 0x55;
        String tamperedHex = bytesToHex(tamperedBytes);
        final String[] tamperedRaw = new String[count];
        Arrays.fill(tamperedRaw, tamperedHex);

        final AtomicInteger singleInitModulusCalls = new AtomicInteger(0);
        RSAPublicKey probeKey = new RSAPublicKey() {
            @Override
            public BigInteger getPublicExponent() {
                return realKey.getPublicExponent();
            }

            @Override
            public BigInteger getModulus() {
                singleInitModulusCalls.incrementAndGet();
                return realKey.getModulus();
            }

            @Override
            public String getAlgorithm() {
                return realKey.getAlgorithm();
            }

            @Override
            public String getFormat() {
                return realKey.getFormat();
            }

            @Override
            public byte[] getEncoded() {
                return realKey.getEncoded();
            }
        };
        assertThrows(BadPaddingException.class, () -> CryptoCipher.decryptRSA(tamperedBytes, probeKey));
        final int modulusCallsPerInit = singleInitModulusCalls.get();
        assertTrue("Expected at least one getModulus() call per cipher.init()", modulusCallsPerInit >= 1);

        final CountDownLatch workerBlockedTampered = new CountDownLatch(1);
        final CountDownLatch releaseWorkerTampered = new CountDownLatch(1);
        final AtomicReference<Thread> trackedWorker = new AtomicReference<>();
        final AtomicInteger trackedWorkerModulusCalls = new AtomicInteger(0);
        final RSAPublicKey countingBlockingKey = new RSAPublicKey() {
            @Override
            public BigInteger getPublicExponent() {
                return realKey.getPublicExponent();
            }

            @Override
            public BigInteger getModulus() {
                if (Thread.currentThread().getName().startsWith("capgo-rsa-checksum-")) {
                    trackedWorker.compareAndSet(null, Thread.currentThread());
                    if (Thread.currentThread() == trackedWorker.get()) {
                        int call = trackedWorkerModulusCalls.incrementAndGet();
                        if (call == 1) {
                            workerBlockedTampered.countDown();
                            awaitUninterruptibly(releaseWorkerTampered, null);
                        }
                    }
                }
                return realKey.getModulus();
            }

            @Override
            public String getAlgorithm() {
                return realKey.getAlgorithm();
            }

            @Override
            public String getFormat() {
                return realKey.getFormat();
            }

            @Override
            public byte[] getEncoded() {
                return realKey.getEncoded();
            }
        };

        final long completedBeforeTampered = pool.getCompletedTaskCount();
        final CountDownLatch callerReturnedTampered = new CountDownLatch(1);
        final AtomicReference<CryptoCipher.BatchChecksumResult[]> callerResultTampered = new AtomicReference<>();
        final AtomicBoolean callerInterruptedTampered = new AtomicBoolean(false);
        Thread callerThreadTampered = new Thread(() -> {
            callerResultTampered.set(CryptoCipher.decryptBundleChecksumsBatch(tamperedRaw, countingBlockingKey));
            callerInterruptedTampered.set(Thread.currentThread().isInterrupted());
            callerReturnedTampered.countDown();
        }, "test-batch-interrupt-caller-tampered");
        callerThreadTampered.start();
        try {
            assertTrue("Blocked worker should enter tampered key init", workerBlockedTampered.await(5, TimeUnit.SECONDS));
            callerThreadTampered.interrupt();
            assertTrue("Caller should return promptly on tampered interrupt", callerReturnedTampered.await(5, TimeUnit.SECONDS));
            callerThreadTampered.join(5000);
            assertTrue("Caller interrupt flag must be restored", callerInterruptedTampered.get());

            CryptoCipher.BatchChecksumResult[] returned = callerResultTampered.get();
            assertNotNull(returned);
            CryptoCipher.BatchChecksumResult[] snapshot = returned.clone();

            releaseWorkerTampered.countDown();
            awaitPoolTasksCompleted(pool, completedBeforeTampered + submittedWorkers);

            assertEquals(
                "Cancelled worker must stop before the next entry in its chunk",
                modulusCallsPerInit,
                trackedWorkerModulusCalls.get()
            );
            for (int i = 0; i < count; i++) {
                assertSame("Tampered returned slot " + i + " must remain stable after worker release", snapshot[i], returned[i]);
            }
        } finally {
            releaseWorkerTampered.countDown();
            callerThreadTampered.interrupt();
            callerThreadTampered.join(2000);
        }

        // Phase 3: Subsequent non-interrupted batch on the same shared pool succeeds completely (no stale interrupts
        // or poisoned ThreadLocal ciphers).
        CryptoCipher.BatchChecksumResult[] recovery = CryptoCipher.decryptBundleChecksumsBatch(raw, primaryKeyPair.getPublic());
        assertEquals(count, recovery.length);
        for (int i = 0; i < count; i++) {
            assertNotNull("slot " + i + " should recover cleanly", recovery[i]);
            assertNull(recovery[i].error);
            assertEquals(expectedPlain[i], recovery[i].checksum.plain);
            assertEquals(expectedCipher[i], recovery[i].checksum.ciphertext);
        }
    }
}
