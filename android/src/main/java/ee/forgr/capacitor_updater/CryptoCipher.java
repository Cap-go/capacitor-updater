/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

/**
 * Created by Awesometic
 * It's encrypt returns Base64 encoded, and also decrypt for Base64 encoded cipher
 * references: http://stackoverflow.com/questions/12471999/rsa-encryption-decryption-in-android
 */
import android.util.Base64;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.X509EncodedKeySpec;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class CryptoCipher {

    private static volatile Logger logger;
    private static final Object LOGGER_LOCK = new Object();
    private static final String DOWNLOAD_STOPPED_ERROR = "download_stopped";
    private static final long ASYNC_DECRYPT_THRESHOLD_BYTES = 512L * 1024L;
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();
    static final int PARALLEL_CHECKSUM_THRESHOLD = 32;
    private static final int MAX_PARALLEL_CHECKSUM_WORKERS = 8;
    private static final ThreadLocal<MessageDigest> SHA256_CACHE = new ThreadLocal<>();
    private static final ThreadLocal<CachedRsaCipher> RSA_CIPHER_CACHE = new ThreadLocal<>();
    private static final ThreadLocal<CachedAesCipher> AES_CBC_CIPHER_CACHE = new ThreadLocal<>();
    private static final Object CHECKSUM_POOL_LOCK = new Object();
    private static volatile ThreadPoolExecutor checksumPool;

    private static final class CachedRsaCipher {

        final Cipher cipher;
        PublicKey key;

        CachedRsaCipher(final Cipher cipher, final PublicKey key) {
            this.cipher = cipher;
            this.key = key;
        }
    }

    private static final class CachedAesCipher {

        final Cipher cipher;
        PreparedKey preparedKey;

        CachedAesCipher(final Cipher cipher, final PreparedKey preparedKey) {
            this.cipher = cipher;
            this.preparedKey = preparedKey;
        }
    }

    static int checksumWorkerCount(final int itemCount) {
        if (itemCount < PARALLEL_CHECKSUM_THRESHOLD) {
            return 1;
        }
        final int cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
        return Math.min(Math.min(MAX_PARALLEL_CHECKSUM_WORKERS, cpus), (itemCount + 15) / 16);
    }

    static ThreadPoolExecutor getChecksumPool() {
        ThreadPoolExecutor pool = checksumPool;
        if (pool != null) {
            return pool;
        }
        synchronized (CHECKSUM_POOL_LOCK) {
            pool = checksumPool;
            if (pool == null) {
                final int maxWorkers = Math.min(MAX_PARALLEL_CHECKSUM_WORKERS, Math.max(1, Runtime.getRuntime().availableProcessors()));
                final AtomicInteger nextId = new AtomicInteger(1);
                pool = new ThreadPoolExecutor(maxWorkers, maxWorkers, 5L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), (runnable) -> {
                    final Thread t = new Thread(runnable, "capgo-rsa-checksum-" + nextId.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                });
                pool.allowCoreThreadTimeOut(true);
                checksumPool = pool;
            }
            return pool;
        }
    }

    static MessageDigest acquireSha256() throws IOException {
        MessageDigest cached = SHA256_CACHE.get();
        if (cached != null) {
            cached.reset();
            return cached;
        }
        try {
            MessageDigest created = MessageDigest.getInstance("SHA-256");
            SHA256_CACHE.set(created);
            return created;
        } catch (NoSuchAlgorithmException error) {
            throw new IOException("SHA-256 algorithm not available", error);
        }
    }

    static String sha256Hex(final byte[] bytes, final int offset, final int length) throws IOException {
        MessageDigest digest = acquireSha256();
        digest.update(bytes, offset, length);
        return digestToHex(digest);
    }

    public static void setLogger(Logger loggerInstance) {
        synchronized (LOGGER_LOCK) {
            logger = loggerInstance;
        }
    }

    public static void setLoggerIfAbsent(Logger loggerInstance) {
        if (loggerInstance == null) {
            return;
        }
        synchronized (LOGGER_LOCK) {
            if (logger == null) {
                logger = loggerInstance;
            }
        }
    }

    public static Logger getLogger() {
        return logger;
    }

    public static byte[] decryptRSA(byte[] source, PublicKey publicKey)
        throws NoSuchPaddingException, NoSuchAlgorithmException, InvalidAlgorithmParameterException, InvalidKeyException, IllegalBlockSizeException, BadPaddingException {
        CachedRsaCipher entry = RSA_CIPHER_CACHE.get();
        boolean completed = false;
        try {
            if (entry == null) {
                Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                cipher.init(Cipher.DECRYPT_MODE, publicKey);
                entry = new CachedRsaCipher(cipher, publicKey);
                RSA_CIPHER_CACHE.set(entry);
            } else if (entry.key != publicKey) {
                entry.key = null;
                entry.cipher.init(Cipher.DECRYPT_MODE, publicKey);
                entry.key = publicKey;
            }
            byte[] result = entry.cipher.doFinal(source);
            completed = true;
            return result;
        } finally {
            if (!completed) {
                // Discard cached cipher on any failure (including Error) so provider state cannot leak across calls.
                RSA_CIPHER_CACHE.remove();
            }
        }
    }

    public static byte[] decryptAES(byte[] cipherText, SecretKey key, byte[] iv) throws GeneralSecurityException {
        if (key == null || iv == null) {
            throw new IllegalArgumentException("AES key and IV must not be null");
        }
        IvParameterSpec ivParameterSpec = new IvParameterSpec(iv);
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        SecretKeySpec keySpec = new SecretKeySpec(key.getEncoded(), "AES");
        cipher.init(Cipher.DECRYPT_MODE, keySpec, ivParameterSpec);
        return cipher.doFinal(cipherText);
    }

    public static SecretKey byteToSessionKey(byte[] sessionKey) {
        // rebuild key using SecretKeySpec
        return new SecretKeySpec(sessionKey, 0, sessionKey.length, "AES");
    }

    private static PublicKey readX509PublicKey(byte[] x509Bytes) throws GeneralSecurityException {
        KeyFactory keyFactory = KeyFactory.getInstance("RSA");
        X509EncodedKeySpec keySpec = new X509EncodedKeySpec(x509Bytes);
        try {
            return keyFactory.generatePublic(keySpec);
        } catch (InvalidKeySpecException e) {
            throw new IllegalArgumentException("Unexpected key format!", e);
        }
    }

    public static PublicKey stringToPublicKey(String public_key) throws GeneralSecurityException {
        String pkcs1Pem = public_key
            .replaceAll("\\s+", "")
            .replace("-----BEGINRSAPUBLICKEY-----", "")
            .replace("-----ENDRSAPUBLICKEY-----", "");

        byte[] pkcs1EncodedBytes = Base64.decode(pkcs1Pem, Base64.DEFAULT);
        return readPkcs1PublicKey(pkcs1EncodedBytes);
    }

    // since the public key is in pkcs1 format, we have to convert it to x509 format similar
    // to what needs done with the private key converting to pkcs8 format
    // so, the rest of the code below here is adapted from here https://stackoverflow.com/a/54246646
    private static final int SEQUENCE_TAG = 0x30;
    private static final int BIT_STRING_TAG = 0x03;
    private static final byte[] NO_UNUSED_BITS = new byte[] { 0x00 };
    private static final byte[] RSA_ALGORITHM_IDENTIFIER_SEQUENCE = {
        (byte) 0x30,
        (byte) 0x0d,
        (byte) 0x06,
        (byte) 0x09,
        (byte) 0x2a,
        (byte) 0x86,
        (byte) 0x48,
        (byte) 0x86,
        (byte) 0xf7,
        (byte) 0x0d,
        (byte) 0x01,
        (byte) 0x01,
        (byte) 0x01,
        (byte) 0x05,
        (byte) 0x00
    };

    private static PublicKey readPkcs1PublicKey(byte[] pkcs1Bytes)
        throws NoSuchAlgorithmException, InvalidKeySpecException, GeneralSecurityException {
        // convert the pkcs1 public key to an x509 favorable format
        byte[] keyBitString = createDEREncoding(BIT_STRING_TAG, joinPublic(NO_UNUSED_BITS, pkcs1Bytes));
        byte[] keyInfoValue = joinPublic(RSA_ALGORITHM_IDENTIFIER_SEQUENCE, keyBitString);
        byte[] keyInfoSequence = createDEREncoding(SEQUENCE_TAG, keyInfoValue);
        return readX509PublicKey(keyInfoSequence);
    }

    private static byte[] joinPublic(byte[]... bas) {
        int len = 0;
        for (int i = 0; i < bas.length; i++) {
            len += bas[i].length;
        }

        byte[] buf = new byte[len];
        int off = 0;
        for (int i = 0; i < bas.length; i++) {
            System.arraycopy(bas[i], 0, buf, off, bas[i].length);
            off += bas[i].length;
        }

        return buf;
    }

    public static boolean isValidSessionKey(final String sessionKey) {
        if (sessionKey == null || sessionKey.isEmpty()) {
            return false;
        }
        final int separator = sessionKey.indexOf(':');
        return separator > 0 && separator < sessionKey.length() - 1 && sessionKey.indexOf(':', separator + 1) == -1;
    }

    /**
     * Decrypts {@code file} in place. {@code expectedCiphertextSha256} is the SHA-256 of the encrypted bytes taken from
     * the signed checksum ({@link BundleChecksum#ciphertext}): the file is hashed and rejected before any AES work when
     * it does not match, so tampered ciphertext never reaches the cipher.
     */
    public static void decryptFile(
        final File file,
        final String publicKey,
        final String ivSessionKey,
        final String expectedCiphertextSha256
    ) throws IOException {
        if (publicKey == null || publicKey.isEmpty()) {
            final Logger log = logger;
            if (log != null) log.info("Encryption not set, no public key, ignored");
            return;
        }
        new DecryptionSession(publicKey, ivSessionKey).decryptFile(file, expectedCiphertextSha256);
    }

    static final String CIPHERTEXT_CHECKSUM_MISMATCH = "Checksum verification failed: encrypted bytes do not match the signed checksum";

    /**
     * Bundles signed for updater 8 carry only the plaintext SHA-256 ({@link BundleChecksum#ciphertext} is null).
     * They have no ciphertext digest to check, so only the decrypted bytes are verified.
     */
    private static boolean isLegacySignedChecksum(final String expectedCiphertextSha256) {
        return expectedCiphertextSha256 == null;
    }

    /** Rejects {@code file} unless its SHA-256 equals the signed ciphertext checksum. Runs before decryption. */
    static void verifyCiphertextChecksum(final File file, final String expectedCiphertextSha256) throws IOException {
        verifyCiphertextChecksum(file, expectedCiphertextSha256, null);
    }

    static void verifyCiphertextChecksum(final File file, final String expectedCiphertextSha256, final BooleanSupplier shouldStop)
        throws IOException {
        if (isLegacySignedChecksum(expectedCiphertextSha256)) {
            return;
        }
        if (!isSha256Hex(expectedCiphertextSha256)) {
            throw new IOException("Encrypted bundle has no signed ciphertext checksum. Re-upload the bundle with a current Capgo CLI.");
        }
        final String actual = calcChecksumOrThrow(file, shouldStop);
        verifyCiphertextDigest(actual, expectedCiphertextSha256);
    }

    /** Rejects unless {@code actualCiphertextSha256} matches the signed ciphertext checksum. Runs before decryption. */
    static void verifyCiphertextDigest(final String actualCiphertextSha256, final String expectedCiphertextSha256) throws IOException {
        if (isLegacySignedChecksum(expectedCiphertextSha256)) {
            return;
        }
        if (!isSha256Hex(expectedCiphertextSha256)) {
            throw new IOException("Encrypted bundle has no signed ciphertext checksum. Re-upload the bundle with a current Capgo CLI.");
        }
        if (actualCiphertextSha256 == null || !expectedCiphertextSha256.equalsIgnoreCase(actualCiphertextSha256)) {
            final Logger log = logger;
            if (log != null) {
                log.error("Encrypted file checksum mismatch, refusing to decrypt");
                log.debug("Expected: " + expectedCiphertextSha256 + ", Got: " + actualCiphertextSha256);
            }
            throw new IOException(CIPHERTEXT_CHECKSUM_MISMATCH);
        }
    }

    private static int hexNibble(final char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    static boolean isSha256Hex(final String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            if (hexNibble(value.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    // A manifest shares key setup; streaming file decryption creates a fresh CBC cipher per file, while decryptBytes reuses a ThreadLocal CBC cipher.
    static final class DecryptionSession {

        private final String publicKey;
        private final String ivSessionKey;
        private final PublicKey parsedPublicKey;
        private PreparedKey prepared;
        private IOException failure;

        DecryptionSession(String publicKey, String ivSessionKey) {
            this(publicKey, ivSessionKey, null);
        }

        DecryptionSession(String publicKey, String ivSessionKey, PublicKey parsedPublicKey) {
            this.publicKey = publicKey;
            this.ivSessionKey = ivSessionKey;
            this.parsedPublicKey = parsedPublicKey;
        }

        private synchronized PreparedKey key() throws IOException {
            if (failure != null) throw new IOException(failure.getMessage(), failure);
            if (prepared == null) {
                try {
                    prepared = prepareDecryptionKey(publicKey, ivSessionKey, parsedPublicKey);
                } catch (IOException error) {
                    failure = error;
                    throw error;
                } catch (RuntimeException error) {
                    // Malformed Base64 throws IllegalArgumentException: cache it like any other bad key.
                    failure = new IOException("AES file decryption failed: invalid session key", error);
                    throw failure;
                }
            }
            return prepared;
        }

        boolean isEncrypted() {
            return publicKey != null && !publicKey.isEmpty();
        }

        void decryptFile(File file, String expectedCiphertextSha256) throws IOException {
            decryptFile(file, file, expectedCiphertextSha256, false);
        }

        void decryptManifestFile(File sourceFile, File targetFile, String expectedCiphertextSha256) throws IOException {
            decryptFile(sourceFile, targetFile, expectedCiphertextSha256, true, null);
        }

        void decryptManifestFile(File sourceFile, File targetFile, String expectedCiphertextSha256, BooleanSupplier shouldStop)
            throws IOException {
            decryptFile(sourceFile, targetFile, expectedCiphertextSha256, true, shouldStop);
        }

        void decryptFile(File sourceFile, File targetFile, String expectedCiphertextSha256, boolean allowEmptyOutput) throws IOException {
            decryptFile(sourceFile, targetFile, expectedCiphertextSha256, allowEmptyOutput, null);
        }

        void decryptFile(
            File sourceFile,
            File targetFile,
            String expectedCiphertextSha256,
            boolean allowEmptyOutput,
            BooleanSupplier shouldStop
        ) throws IOException {
            decryptFile(sourceFile, targetFile, expectedCiphertextSha256, allowEmptyOutput, shouldStop, null);
        }

        void decryptFile(
            File sourceFile,
            File targetFile,
            String expectedCiphertextSha256,
            boolean allowEmptyOutput,
            BooleanSupplier shouldStop,
            MessageDigest plaintext
        ) throws IOException {
            decryptFile(sourceFile, targetFile, expectedCiphertextSha256, allowEmptyOutput, shouldStop, plaintext, null);
        }

        void decryptFile(
            File sourceFile,
            File targetFile,
            String expectedCiphertextSha256,
            boolean allowEmptyOutput,
            BooleanSupplier shouldStop,
            MessageDigest plaintext,
            String precomputedCiphertextSha256
        ) throws IOException {
            if (!isEncrypted()) {
                final Logger log = logger;
                if (log != null) log.info("Encryption not set, no public key or session, ignored");
                return;
            }
            if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            // Authenticate the encrypted bytes first: CBC padding is only ever checked on signed ciphertext.
            if (precomputedCiphertextSha256 != null && !precomputedCiphertextSha256.isEmpty()) {
                verifyCiphertextDigest(precomputedCiphertextSha256, expectedCiphertextSha256);
            } else {
                verifyCiphertextChecksum(sourceFile, expectedCiphertextSha256, shouldStop);
            }
            if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            PreparedKey key = key();
            decryptAesFile(sourceFile, targetFile, key.key, key.iv, allowEmptyOutput, shouldStop, plaintext);
        }

        byte[] decryptBytes(
            byte[] cipherBytes,
            int length,
            String expectedCiphertextSha256,
            String precomputedCiphertextSha256,
            boolean allowEmptyOutput,
            MessageDigest plaintext
        ) throws IOException {
            if (!isEncrypted()) {
                final Logger log = logger;
                if (log != null) log.info("Encryption not set, no public key or session, ignored");
                byte[] copy = new byte[length];
                System.arraycopy(cipherBytes, 0, copy, 0, length);
                if (plaintext != null && length > 0) plaintext.update(copy, 0, length);
                return copy;
            }
            String actualCipher =
                precomputedCiphertextSha256 != null && !precomputedCiphertextSha256.isEmpty()
                    ? precomputedCiphertextSha256
                    : sha256Hex(cipherBytes, 0, length);
            verifyCiphertextDigest(actualCipher, expectedCiphertextSha256);
            if (length == 0) {
                throw new IOException("Empty encrypted data");
            }
            PreparedKey key = key();
            try {
                final byte[] plain;
                boolean completed = false;
                try {
                    CachedAesCipher entry = AES_CBC_CIPHER_CACHE.get();
                    if (entry == null) {
                        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
                        cipher.init(Cipher.DECRYPT_MODE, key.keySpec, key.ivSpec);
                        entry = new CachedAesCipher(cipher, key);
                        AES_CBC_CIPHER_CACHE.set(entry);
                    } else if (entry.preparedKey != key) {
                        entry.preparedKey = null;
                        entry.cipher.init(Cipher.DECRYPT_MODE, key.keySpec, key.ivSpec);
                        entry.preparedKey = key;
                    }
                    plain = entry.cipher.doFinal(cipherBytes, 0, length);
                    completed = true;
                } finally {
                    if (!completed) {
                        // Discard cached cipher on any failure (including Error) so provider state cannot leak across calls.
                        AES_CBC_CIPHER_CACHE.remove();
                    }
                }
                if (!allowEmptyOutput && plain.length == 0) {
                    throw new IOException("Empty decrypted data");
                }
                if (plaintext != null && plain.length > 0) {
                    plaintext.update(plain, 0, plain.length);
                }
                return plain;
            } catch (GeneralSecurityException e) {
                throw new IOException("AES file decryption failed: " + e.getMessage(), e);
            }
        }
    }

    private static final class PreparedKey {

        final SecretKey key;
        final byte[] iv;
        final SecretKeySpec keySpec;
        final IvParameterSpec ivSpec;

        PreparedKey(SecretKey key, byte[] iv) throws IOException {
            byte[] keyBytes = key != null ? key.getEncoded() : null;
            if (keyBytes == null || keyBytes.length != 16) {
                throw new IOException("AES file decryption failed: session key must be 16 bytes");
            }
            if (iv == null || iv.length != 16) {
                throw new IOException("AES file decryption failed: IV must be 16 bytes");
            }
            this.key = key;
            this.iv = iv;
            this.keySpec = new SecretKeySpec(keyBytes, "AES");
            this.ivSpec = new IvParameterSpec(iv);
        }
    }

    private static PreparedKey prepareDecryptionKey(String publicKey, String ivSessionKey, PublicKey parsedPublicKey) throws IOException {
        if (!isValidSessionKey(ivSessionKey)) throw new IOException("AES file decryption failed: session key is required");
        // The bundle is encrypted from here on: an unusable key must fail, never leave it encrypted.
        if (parsedPublicKey == null && (publicKey == null || !publicKey.startsWith("-----BEGIN RSA PUBLIC KEY-----"))) {
            final Logger log = logger;
            if (log != null) {
                log.error("The public key is not a valid RSA Public key");
            }
            throw new IOException("AES file decryption failed: the public key is not a valid RSA public key");
        }

        try {
            String[] parts = ivSessionKey.split(":", -1);
            String ivB64 = parts[0];
            String sessionKeyB64 = parts[1];
            byte[] iv = Base64.decode(ivB64.getBytes(), Base64.DEFAULT);
            byte[] sessionKey = Base64.decode(sessionKeyB64.getBytes(), Base64.DEFAULT);
            if (iv.length != 16) {
                throw new IOException("AES file decryption failed: IV must be 16 bytes");
            }
            PublicKey pKey = parsedPublicKey != null ? parsedPublicKey : CryptoCipher.stringToPublicKey(publicKey);
            byte[] decryptedSessionKey = CryptoCipher.decryptRSA(sessionKey, pKey);
            if (decryptedSessionKey == null || decryptedSessionKey.length != 16) {
                throw new IOException("AES file decryption failed: decrypted session key must be 16 bytes");
            }

            SecretKey sKey = CryptoCipher.byteToSessionKey(decryptedSessionKey);
            return new PreparedKey(sKey, iv);
        } catch (GeneralSecurityException e) {
            final Logger log = logger;
            if (log != null) {
                log.info("decryptFile fail");
            }
            throw new IOException("AES file decryption failed: " + e.getMessage(), e);
        }
    }

    static void decryptAesFile(File file, SecretKey key, byte[] iv) throws IOException {
        decryptAesFile(file, file, key, iv, false);
    }

    static void decryptAesFile(File inputFile, File outputFile, SecretKey key, byte[] iv, boolean allowEmptyOutput) throws IOException {
        decryptAesFile(inputFile, outputFile, key, iv, allowEmptyOutput, null);
    }

    static void decryptAesFile(
        File inputFile,
        File outputFile,
        SecretKey key,
        byte[] iv,
        boolean allowEmptyOutput,
        BooleanSupplier shouldStop
    ) throws IOException {
        decryptAesFile(inputFile, outputFile, key, iv, allowEmptyOutput, shouldStop, null);
    }

    static void decryptAesFile(
        File inputFile,
        File outputFile,
        SecretKey key,
        byte[] iv,
        boolean allowEmptyOutput,
        BooleanSupplier shouldStop,
        MessageDigest plaintext
    ) throws IOException {
        if (key == null) {
            throw new IOException("AES file decryption failed: missing session key");
        }
        if (iv == null) {
            throw new IOException("AES file decryption failed: missing IV");
        }
        if (iv.length != 16) {
            throw new IOException("AES file decryption failed: IV must be 16 bytes");
        }
        byte[] keyBytes = key.getEncoded();
        if (keyBytes == null || keyBytes.length != 16) {
            throw new IOException("AES file decryption failed: session key must be 16 bytes");
        }
        if (inputFile == null || inputFile.length() == 0) {
            throw new IOException("Empty encrypted data");
        }
        if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        File target = outputFile != null ? outputFile : inputFile;
        File parent = target.getAbsoluteFile().getParentFile();
        if (parent == null) {
            throw new IOException("Cannot create temp file for " + target.getAbsolutePath());
        }
        File tempFile = File.createTempFile("capgo-aes-", ".tmp", parent);
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new IvParameterSpec(iv));
            try (FileInputStream fis = new FileInputStream(inputFile); FileOutputStream fos = new FileOutputStream(tempFile)) {
                decryptAesStream(fis, fos, inputFile.length(), cipher, shouldStop, plaintext);
            }
            if (!allowEmptyOutput && tempFile.length() == 0) {
                throw new IOException("Empty decrypted data");
            }
            if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            replaceFile(tempFile, target);
            tempFile = null;
        } catch (GeneralSecurityException e) {
            throw new IOException("AES file decryption failed: " + e.getMessage(), e);
        } finally {
            if (tempFile != null && tempFile.exists()) {
                tempFile.delete();
            }
        }
    }

    static void decryptAesStream(
        InputStream fis,
        OutputStream fos,
        long inputLength,
        Cipher cipher,
        BooleanSupplier shouldStop,
        MessageDigest plaintext
    ) throws IOException, GeneralSecurityException {
        final int bufSize = ioBufferBytes();
        byte[] inBuf = new byte[bufSize];
        final boolean useAsyncWriter = inputLength > ASYNC_DECRYPT_THRESHOLD_BYTES;
        if (useAsyncWriter) {
            // Overlap AES-CBC decrypt + SHA-256 with disk writes using two recycled buffers.
            // Capacity 3 leaves room for both in-flight buffers plus doneToken/wakeSentinel without blocking.
            final byte[] slotA = new byte[bufSize + 16];
            final byte[] slotB = new byte[bufSize + 16];
            final byte[] wakeSentinel = new byte[0];
            final java.util.concurrent.ArrayBlockingQueue<Object> work = new java.util.concurrent.ArrayBlockingQueue<>(3);
            final java.util.concurrent.ArrayBlockingQueue<byte[]> free = new java.util.concurrent.ArrayBlockingQueue<>(3);
            free.add(slotA);
            free.add(slotB);
            final java.util.concurrent.atomic.AtomicReference<Throwable> writeError = new java.util.concurrent.atomic.AtomicReference<>();
            final Object doneToken = new Object();
            Thread writerThread = null;
            try {
                writerThread = new Thread(() -> {
                    try {
                        while (true) {
                            Object item = work.take();
                            if (item == doneToken) break;
                            Object[] pair = (Object[]) item;
                            byte[] data = (byte[]) pair[0];
                            int len = (Integer) pair[1];
                            fos.write(data, 0, len);
                            free.put(data);
                        }
                    } catch (IOException ioe) {
                        writeError.compareAndSet(null, ioe);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        writeError.compareAndSet(null, new IOException(DOWNLOAD_STOPPED_ERROR, ie));
                    } catch (Throwable err) {
                        writeError.compareAndSet(null, err);
                    } finally {
                        if (writeError.get() != null) {
                            work.clear();
                            free.offer(wakeSentinel);
                        }
                    }
                }, "capgo-aes-writer");
                writerThread.setDaemon(true);
                writerThread.start();
            } catch (Throwable spawnFailed) {
                writerThread = null;
            }
            if (writerThread != null) {
                try {
                    int n;
                    while ((n = fis.read(inBuf)) != -1) {
                        byte[] outBuf = takeFreeBuffer(free, writeError, wakeSentinel, shouldStop);
                        int outLen = cipher.update(inBuf, 0, n, outBuf, 0);
                        if (outLen > 0) {
                            if (plaintext != null) plaintext.update(outBuf, 0, outLen);
                            work.put(new Object[] { outBuf, outLen });
                        } else {
                            free.put(outBuf);
                        }
                    }
                    byte[] outBuf = takeFreeBuffer(free, writeError, wakeSentinel, shouldStop);
                    int last = cipher.doFinal(outBuf, 0);
                    if (last > 0) {
                        if (plaintext != null) plaintext.update(outBuf, 0, last);
                        work.put(new Object[] { outBuf, last });
                    } else {
                        free.put(outBuf);
                    }
                    work.put(doneToken);
                    while (writerThread.isAlive()) {
                        if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                            throw new IOException(DOWNLOAD_STOPPED_ERROR);
                        }
                        writerThread.join(100L);
                    }
                    if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    throwIfWriteError(writeError);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException(DOWNLOAD_STOPPED_ERROR, ie);
                } finally {
                    if (writerThread.isAlive()) {
                        writerThread.interrupt();
                        try {
                            writerThread.join(2000L);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            } else {
                decryptAesInline(fis, fos, cipher, inBuf, new byte[bufSize + 16], shouldStop, plaintext);
            }
        } else {
            decryptAesInline(fis, fos, cipher, inBuf, new byte[bufSize + 16], shouldStop, plaintext);
        }
    }

    private static void throwIfWriteError(java.util.concurrent.atomic.AtomicReference<Throwable> writeError) throws IOException {
        Throwable err = writeError.get();
        if (err == null) return;
        if (err instanceof IOException ioe) throw ioe;
        if (err instanceof Error fatal) throw fatal;
        if (err instanceof RuntimeException runtime) throw runtime;
        throw new IOException("AES async writer failed: " + err.getMessage(), err);
    }

    private static byte[] takeFreeBuffer(
        java.util.concurrent.ArrayBlockingQueue<byte[]> free,
        java.util.concurrent.atomic.AtomicReference<Throwable> writeError,
        byte[] wakeSentinel,
        BooleanSupplier shouldStop
    ) throws IOException, InterruptedException {
        while (true) {
            if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            throwIfWriteError(writeError);
            byte[] buf = free.poll(100L, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (buf == null) continue;
            if (buf == wakeSentinel) {
                throwIfWriteError(writeError);
                throw new IOException("AES async writer exited unexpectedly");
            }
            return buf;
        }
    }

    private static void decryptAesInline(
        InputStream fis,
        OutputStream fos,
        Cipher cipher,
        byte[] inBuf,
        byte[] outBuf,
        BooleanSupplier shouldStop,
        MessageDigest plaintext
    ) throws IOException, GeneralSecurityException {
        int n;
        while ((n = fis.read(inBuf)) != -1) {
            if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            int outLen = cipher.update(inBuf, 0, n, outBuf, 0);
            if (outLen > 0) {
                fos.write(outBuf, 0, outLen);
                if (plaintext != null) plaintext.update(outBuf, 0, outLen);
            }
        }
        if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        int last = cipher.doFinal(outBuf, 0);
        if (last > 0) {
            fos.write(outBuf, 0, last);
            if (plaintext != null) plaintext.update(outBuf, 0, last);
        }
    }

    static void replaceFile(File from, File to) throws IOException {
        if (from.renameTo(to)) {
            return;
        }
        throw new IOException("Failed to replace file: " + to.getAbsolutePath());
    }

    private static byte[] decodeHexOrNull(final String s) {
        if (s == null) {
            return null;
        }
        final int len = s.length();
        if (len == 0 || (len & 1) != 0) {
            return null;
        }
        final byte[] data = new byte[len >> 1];
        for (int i = 0; i < len; i += 2) {
            final int hi = hexNibble(s.charAt(i));
            final int lo = hexNibble(s.charAt(i + 1));
            if (hi < 0 || lo < 0) {
                return null;
            }
            data[i >> 1] = (byte) ((hi << 4) | lo);
        }
        return data;
    }

    /** Plaintext and ciphertext SHA-256 digests recovered from a signed bundle checksum, as lowercase hex. */
    public static final class BundleChecksum {

        /** SHA-256 of the decrypted bundle or file, the value compared after decryption. */
        public final String plain;
        /**
         * SHA-256 of the encrypted bytes as served, checked before decryption. {@code null} without a public key and
         * for the plaintext-only checksums older Capgo CLIs sign.
         */
        public final String ciphertext;

        BundleChecksum(final String plain, final String ciphertext) {
            this.plain = plain;
            this.ciphertext = ciphertext;
        }
    }

    static final class BatchChecksumResult {

        final BundleChecksum checksum;
        final IOException error;

        BatchChecksumResult(final BundleChecksum checksum, final IOException error) {
            this.checksum = checksum;
            this.error = error;
        }
    }

    /** Size of the signed checksum payload: SHA-256 of the plaintext followed by SHA-256 of the ciphertext. */
    static final int SIGNED_CHECKSUM_PAYLOAD_BYTES = 64;

    /**
     * Decrypts the RSA encrypted bundle checksum. The signed payload is either the 32-byte SHA-256 of the plaintext,
     * or 64 bytes: the SHA-256 of the plaintext followed by the SHA-256 of the encrypted bytes (Capgo CLI "V4"
     * checksum). Returns {@code checksum} as the plain digest when no public key is configured. The input is hex, or
     * the base64 of CLI uploads made for plugin versions older than 5.30.0 / 6.30.0 / 7.30.0, and must be 256 bytes
     * signed with the matching private key. Updater 9 only accepts the 64-byte hex form.
     */
    public static BundleChecksum decryptBundleChecksum(String checksum, String publicKey) throws IOException {
        if (publicKey == null || publicKey.isEmpty()) {
            final Logger log = logger;
            if (log != null) {
                log.error("No encryption set (public key) ignored");
            }
            return new BundleChecksum(checksum, null);
        }
        return decryptBundleChecksumInternal(checksum, publicKey, null);
    }

    static BundleChecksum decryptBundleChecksum(String checksum, PublicKey parsedPublicKey) throws IOException {
        if (parsedPublicKey == null) {
            final Logger log = logger;
            if (log != null) {
                log.error("No encryption set (public key) ignored");
            }
            return new BundleChecksum(checksum, null);
        }
        return decryptBundleChecksumInternal(checksum, null, parsedPublicKey);
    }

    /**
     * Decrypts a batch of optional checksums in parallel (inline below {@link #PARALLEL_CHECKSUM_THRESHOLD}),
     * capturing per-entry results and errors without aborting sibling entries. Null or empty entries leave
     * their result slot {@code null}.
     */
    static BatchChecksumResult[] decryptBundleChecksumsBatch(final String[] checksums, final PublicKey parsedPublicKey) {
        if (checksums == null || checksums.length == 0) {
            return new BatchChecksumResult[0];
        }
        final int count = checksums.length;
        final BatchChecksumResult[] results = new BatchChecksumResult[count];
        if (parsedPublicKey == null) {
            for (int i = 0; i < count; i++) {
                final String raw = checksums[i];
                if (raw != null && !raw.isEmpty()) {
                    results[i] = new BatchChecksumResult(new BundleChecksum(raw, null), null);
                }
            }
            return results;
        }
        final int workers = checksumWorkerCount(count);
        if (workers <= 1) {
            for (int i = 0; i < count; i++) {
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                final String raw = checksums[i];
                if (raw == null || raw.isEmpty()) {
                    continue;
                }
                try {
                    results[i] = new BatchChecksumResult(decryptBundleChecksumInternal(raw, null, parsedPublicKey), null);
                } catch (IOException e) {
                    results[i] = new BatchChecksumResult(null, e);
                }
            }
            return results;
        }
        final int chunkSize = (count + workers - 1) / workers;
        final ThreadPoolExecutor pool = getChecksumPool();
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        @SuppressWarnings("unchecked")
        final Future<BatchChecksumResult[]>[] futures = new Future[workers - 1];
        final int[] chunkStarts = new int[workers - 1];
        for (int w = 1; w < workers; w++) {
            final int start = w * chunkSize;
            final int end = Math.min(count, start + chunkSize);
            if (start >= end) {
                continue;
            }
            chunkStarts[w - 1] = start;
            futures[w - 1] = pool.submit(() -> {
                final BatchChecksumResult[] chunk = new BatchChecksumResult[end - start];
                try {
                    for (int i = start; i < end; i++) {
                        if (cancelled.get() || Thread.interrupted()) {
                            return null;
                        }
                        final String raw = checksums[i];
                        if (raw == null || raw.isEmpty()) {
                            continue;
                        }
                        try {
                            chunk[i - start] = new BatchChecksumResult(decryptBundleChecksumInternal(raw, null, parsedPublicKey), null);
                        } catch (IOException e) {
                            chunk[i - start] = new BatchChecksumResult(null, e);
                        }
                    }
                    return cancelled.get() || Thread.interrupted() ? null : chunk;
                } finally {
                    if (cancelled.get()) {
                        Thread.interrupted();
                    }
                }
            });
        }
        final int localEnd = Math.min(count, chunkSize);
        boolean interrupted = false;
        for (int i = 0; i < localEnd; i++) {
            if (Thread.currentThread().isInterrupted()) {
                interrupted = true;
                break;
            }
            final String raw = checksums[i];
            if (raw == null || raw.isEmpty()) {
                continue;
            }
            try {
                results[i] = new BatchChecksumResult(decryptBundleChecksumInternal(raw, null, parsedPublicKey), null);
            } catch (IOException e) {
                results[i] = new BatchChecksumResult(null, e);
            }
        }
        if (interrupted) {
            cancelled.set(true);
            for (Future<BatchChecksumResult[]> f : futures) {
                if (f != null) f.cancel(true);
            }
            return results;
        }
        for (int w = 0; w < futures.length; w++) {
            final Future<BatchChecksumResult[]> future = futures[w];
            if (future == null) {
                continue;
            }
            try {
                final BatchChecksumResult[] chunk = future.get();
                if (chunk != null) {
                    System.arraycopy(chunk, 0, results, chunkStarts[w], chunk.length);
                }
            } catch (InterruptedException ie) {
                cancelled.set(true);
                for (Future<BatchChecksumResult[]> f : futures) {
                    if (f != null) f.cancel(true);
                }
                Thread.currentThread().interrupt();
                break;
            } catch (CancellationException ce) {
                // Cancelled chunk leaves slots null for fail-safe fallback.
            } catch (ExecutionException ee) {
                // Individual entries record their own IOException; unexpected worker errors leave unfinished slots null for fail-safe fallback.
                final Logger log = logger;
                if (log != null) {
                    final Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
                    log.error("Unexpected checksum batch worker failure: " + cause);
                }
            }
        }
        return results;
    }

    private static boolean isHexDigits(final String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (hexNibble(value.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    private static byte[] decodeBase64Checksum(final String checksum) throws IOException {
        try {
            return Base64.decode(checksum, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            throw new IOException("Bundle checksum is neither hex nor base64 encoded.", e);
        }
    }

    private static BundleChecksum decryptBundleChecksumInternal(String checksum, String publicKey, PublicKey parsedPublicKey)
        throws IOException {
        final Logger log = logger;
        try {
            if (checksum == null) {
                throw new IOException("Bundle checksum is missing.");
            }
            // Hex, or base64 for CLI uploads made for plugin versions older than 5.30.0 / 6.30.0 / 7.30.0.
            final byte[] checksumBytes;
            final String detectedFormat;
            if (isHexDigits(checksum)) {
                checksumBytes = decodeHexOrNull(checksum);
                if (checksumBytes == null) {
                    throw new IOException("Bundle checksum has an odd number of hex digits.");
                }
                detectedFormat = "hex";
            } else {
                checksumBytes = decodeBase64Checksum(checksum);
                detectedFormat = "base64";
            }
            if (log != null && log.level == Logger.LogLevel.debug) {
                log.debug(
                    "Received checksum format: " +
                        detectedFormat +
                        " (length: " +
                        checksum.length() +
                        " chars, " +
                        checksumBytes.length +
                        " bytes)"
                );
            }

            // RSA-2048 encrypted data must be exactly 256 bytes
            // If the checksum is not 256 bytes, the bundle was not encrypted properly
            if (checksumBytes.length != 256) {
                if (log != null) {
                    log.error(
                        "Checksum is not RSA encrypted (size: " +
                            checksumBytes.length +
                            " bytes, expected 256 for RSA-2048). Bundle must be uploaded with encryption when public key is configured."
                    );
                }
                throw new IOException("Bundle checksum is not encrypted. Upload bundle with --key flag when encryption is configured.");
            }

            PublicKey pKey = parsedPublicKey != null ? parsedPublicKey : CryptoCipher.stringToPublicKey(publicKey);
            byte[] decryptedChecksum = CryptoCipher.decryptRSA(checksumBytes, pKey);
            if (decryptedChecksum == null) {
                throw new IOException("Bundle checksum could not be decrypted.");
            }
            final String hex = bytesToHex(decryptedChecksum);
            if (decryptedChecksum.length != SIGNED_CHECKSUM_PAYLOAD_BYTES) {
                // Plaintext digest only. Anything but a SHA-256 is logged here and fails the later comparison.
                logChecksumInfo("Decrypted checksum", hex);
                return new BundleChecksum(hex, null);
            }
            final BundleChecksum result = new BundleChecksum(hex.substring(0, 64), hex.substring(64));
            if (log != null && log.level == Logger.LogLevel.debug) {
                log.debug("Decrypted checksum: SHA-256 of plaintext and ciphertext (64 bytes)");
            }
            return result;
        } catch (GeneralSecurityException e) {
            if (log != null) {
                log.error("Checksum decryption failed");
                log.debug("Error: " + e.getMessage());
            }
            throw new IOException("Decryption failed: " + e.getMessage());
        }
    }

    static String decryptChecksum(String checksum, PublicKey parsedPublicKey) throws IOException {
        return decryptBundleChecksum(checksum, parsedPublicKey).plain;
    }

    /**
     * Returns the SHA-256 of the plaintext from the signed bundle checksum, or {@code checksum} unchanged when no
     * public key is configured. See {@link #decryptBundleChecksum(String, String)}.
     */
    public static String decryptChecksum(String checksum, String publicKey) throws IOException {
        return decryptBundleChecksum(checksum, publicKey).plain;
    }

    private static String bytesToHex(final byte[] bytes) {
        final char[] chars = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            final int v = bytes[i] & 0xff;
            chars[i * 2] = HEX_CHARS[v >>> 4];
            chars[i * 2 + 1] = HEX_CHARS[v & 0x0f];
        }
        return new String(chars);
    }

    /**
     * Detect checksum algorithm based on hex string length.
     * SHA-256 = 64 hex chars (32 bytes)
     * CRC32 = 8 hex chars (4 bytes)
     */
    public static String detectChecksumAlgorithm(String hexChecksum) {
        if (hexChecksum == null || hexChecksum.isEmpty()) {
            return "empty";
        }
        int len = hexChecksum.length();
        if (len == 64) {
            return "SHA-256";
        } else if (len == 8) {
            return "CRC32 (deprecated)";
        } else {
            return "unknown (" + len + " hex chars)";
        }
    }

    /**
     * Log checksum info and warn if deprecated algorithm detected.
     */
    public static void logChecksumInfo(String label, String hexChecksum) {
        final Logger log = logger;
        if (log == null) {
            return;
        }
        String algorithm = detectChecksumAlgorithm(hexChecksum);
        int length = hexChecksum == null ? 0 : hexChecksum.length();
        log.debug(label + ": " + algorithm + " hex format (length: " + length + " chars)");
        if (algorithm.contains("CRC32")) {
            log.error("CRC32 checksum detected - deprecated algorithm");
        } else if (algorithm.contains("unknown")) {
            log.error("Unknown checksum algorithm detected");
            log.debug("Char count: " + length + ", Expected: 64 (SHA-256)");
        }
    }

    // 256 KiB for large or unknown inputs and decode.
    // 64 workers * 256 KiB = 16 MiB for one buffer; AES/Brotli hold two (~32 MiB).
    static final int IO_BUFFER_BYTES = 256 * 1024;

    static int ioBufferBytes() {
        return IO_BUFFER_BYTES;
    }

    // A length hint only controls allocation. Always read to EOF, even if the size changes.
    static int ioBufferBytes(long sizeHint) {
        return sizeHint < 0 ? IO_BUFFER_BYTES : (int) Math.max(8 * 1024, Math.min(sizeHint, IO_BUFFER_BYTES));
    }

    static int checksumBufferBytes() {
        return IO_BUFFER_BYTES;
    }

    static int copyBufferBytes() {
        return IO_BUFFER_BYTES;
    }

    public static String calcChecksum(File file) {
        try {
            return calcChecksumOrThrow(file);
        } catch (IOException e) {
            final Logger log = logger;
            if (log != null) {
                log.error("Cannot calculate checksum");
                log.debug("Path: " + (file != null ? file.getPath() : "null") + ", Error: " + e.getMessage());
            }
            return "";
        }
    }

    public static String calcChecksum(InputStream inputStream) {
        return calcChecksum(inputStream, -1);
    }

    static String calcChecksum(InputStream inputStream, long sizeHint) {
        try {
            return calcChecksumOrThrow(inputStream, null, ioBufferBytes(sizeHint));
        } catch (IOException error) {
            final Logger log = logger;
            if (log != null) {
                log.error("Cannot calculate checksum");
                log.debug("Error: " + error.getMessage());
            }
            return "";
        }
    }

    static String calcChecksumOrThrow(File file) throws IOException {
        return calcChecksumOrThrow(file, null);
    }

    static String calcChecksumOrThrow(File file, BooleanSupplier shouldStop) throws IOException {
        if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        try (FileInputStream input = new FileInputStream(file)) {
            return calcChecksumOrThrow(input, shouldStop, ioBufferBytes(file.length()));
        }
    }

    static String calcChecksumOrThrow(InputStream input) throws IOException {
        return calcChecksumOrThrow(input, null);
    }

    static String calcChecksumOrThrow(InputStream input, BooleanSupplier shouldStop) throws IOException {
        return calcChecksumOrThrow(input, shouldStop, checksumBufferBytes());
    }

    private static String calcChecksumOrThrow(InputStream input, BooleanSupplier shouldStop, int bufferBytes) throws IOException {
        if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IOException("SHA-256 algorithm not available", error);
        }
        byte[] buffer = new byte[bufferBytes];
        int length;
        while ((length = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            digest.update(buffer, 0, length);
        }
        if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        return digestToHex(digest);
    }

    static String digestToHex(MessageDigest digest) {
        return bytesToHex(digest.digest());
    }

    static String shortPathKey(String fileName) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((fileName == null ? "" : fileName).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return digestToHex(digest).substring(0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            return Integer.toHexString((fileName == null ? "" : fileName).hashCode());
        }
    }

    private static byte[] createDEREncoding(int tag, byte[] value) {
        if (tag < 0 || tag >= 0xFF) {
            throw new IllegalArgumentException("Currently only single byte tags supported");
        }

        byte[] lengthEncoding = createDERLengthEncoding(value.length);

        int size = 1 + lengthEncoding.length + value.length;
        byte[] derEncodingBuf = new byte[size];

        int off = 0;
        derEncodingBuf[off++] = (byte) tag;
        System.arraycopy(lengthEncoding, 0, derEncodingBuf, off, lengthEncoding.length);
        off += lengthEncoding.length;
        System.arraycopy(value, 0, derEncodingBuf, off, value.length);

        return derEncodingBuf;
    }

    private static byte[] createDERLengthEncoding(int size) {
        if (size <= 0x7F) {
            // single byte length encoding
            return new byte[] { (byte) size };
        } else if (size <= 0xFF) {
            // double byte length encoding
            return new byte[] { (byte) 0x81, (byte) size };
        } else if (size <= 0xFFFF) {
            // triple byte length encoding
            return new byte[] { (byte) 0x82, (byte) (size >> Byte.SIZE), (byte) size };
        }

        throw new IllegalArgumentException("size too large, only up to 64KiB length encoding supported: " + size);
    }

    /**
     * Get first 20 characters of the public key for identification.
     * Returns 20-character string or empty string if key is invalid/empty.
     * The first 12 chars are always "MIIBCgKCAQEA" for RSA 2048-bit keys,
     * so the unique part starts at character 13.
     */
    public static String calcKeyId(String publicKey) {
        if (publicKey == null || publicKey.isEmpty()) {
            return "";
        }

        // Remove PEM headers and whitespace to get the raw key data
        String cleanedKey = publicKey
            .replaceAll("\\s+", "")
            .replace("-----BEGINRSAPUBLICKEY-----", "")
            .replace("-----ENDRSAPUBLICKEY-----", "");

        // Return first 20 characters of the base64-encoded key
        return cleanedKey.length() >= 20 ? cleanedKey.substring(0, 20) : cleanedKey;
    }
}
