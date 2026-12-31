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
import java.security.GeneralSecurityException;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.X509EncodedKeySpec;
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
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.DECRYPT_MODE, publicKey);
        byte[] decryptedBytes = cipher.doFinal(source);
        return decryptedBytes;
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
        String[] sessionKeyParts = sessionKey.split(":", -1);
        return sessionKeyParts.length == 2 && !sessionKeyParts[0].isEmpty() && !sessionKeyParts[1].isEmpty();
    }

    public static void decryptFile(final File file, final String publicKey, final String ivSessionKey) throws IOException {
        if (publicKey == null || publicKey.isEmpty()) {
            final Logger log = logger;
            if (log != null) log.info("Encryption not set, no public key, ignored");
            return;
        }
        new DecryptionSession(publicKey, ivSessionKey).decryptFile(file);
    }

    // A manifest shares key setup, while each file still creates its own CBC cipher.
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

        void decryptFile(File file) throws IOException {
            decryptFile(file, file, false, null);
        }

        void decryptManifestFile(File sourceFile, File targetFile, BooleanSupplier shouldStop) throws IOException {
            decryptFile(sourceFile, targetFile, true, shouldStop);
        }

        void decryptFile(File sourceFile, File targetFile, boolean allowEmptyOutput, BooleanSupplier shouldStop) throws IOException {
            if (!isEncrypted()) {
                final Logger log = logger;
                if (log != null) log.info("Encryption not set, no public key or session, ignored");
                return;
            }
            if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            PreparedKey key = key();
            decryptAesFile(sourceFile, targetFile, key.key, key.iv, allowEmptyOutput, shouldStop);
        }
    }

    private static final class PreparedKey {

        final SecretKey key;
        final byte[] iv;

        PreparedKey(SecretKey key, byte[] iv) {
            this.key = key;
            this.iv = iv;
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
            byte[] inBuf = new byte[ioBufferBytes()];
            // Reuse one output buffer. cipher.update(in) allocates a new byte[] per chunk.
            byte[] outBuf = new byte[inBuf.length + 16];
            try (FileInputStream fis = new FileInputStream(inputFile); FileOutputStream fos = new FileOutputStream(tempFile)) {
                int n;
                while ((n = fis.read(inBuf)) != -1) {
                    if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    int outLen = cipher.update(inBuf, 0, n, outBuf, 0);
                    if (outLen > 0) {
                        fos.write(outBuf, 0, outLen);
                    }
                }
                if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                    throw new IOException(DOWNLOAD_STOPPED_ERROR);
                }
                int last = cipher.doFinal(outBuf, 0);
                if (last > 0) {
                    fos.write(outBuf, 0, last);
                }
            }
            if (!allowEmptyOutput && tempFile.length() == 0) {
                throw new IOException("Empty decrypted data");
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

    static void replaceFile(File from, File to) throws IOException {
        if (from.renameTo(to)) {
            return;
        }
        throw new IOException("Failed to replace file: " + to.getAbsolutePath());
    }

    private static String bytesToHex(byte[] bytes) {
        final StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
        }
        return hex.toString();
    }

    private static byte[] hexStringToByteArray(String s) {
        int len = s.length();
        byte[] data = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            data[i / 2] = (byte) ((Character.digit(s.charAt(i), 16) << 4) + Character.digit(s.charAt(i + 1), 16));
        }
        return data;
    }

    public static String decryptChecksum(String checksum, String publicKey) throws IOException {
        if (publicKey == null || publicKey.isEmpty()) {
            final Logger log = logger;
            if (log != null) {
                log.error("No encryption set (public key) ignored");
            }
            return checksum;
        }
        return decryptChecksumInternal(checksum, publicKey, null);
    }

    static String decryptChecksum(String checksum, PublicKey parsedPublicKey) throws IOException {
        if (parsedPublicKey == null) {
            final Logger log = logger;
            if (log != null) {
                log.error("No encryption set (public key) ignored");
            }
            return checksum;
        }
        return decryptChecksumInternal(checksum, null, parsedPublicKey);
    }

    private static String decryptChecksumInternal(String checksum, String publicKey, PublicKey parsedPublicKey) throws IOException {
        final Logger log = logger;
        try {
            if (checksum == null) {
                throw new IOException("Bundle checksum is missing.");
            }
            // TODO: remove this in a month or two
            // Determine if input is hex or base64 encoded
            // Hex strings only contain 0-9 and a-f, while base64 contains other characters
            byte[] checksumBytes;
            String detectedFormat;
            if (checksum.matches("^[0-9a-fA-F]+$")) {
                // An odd length is rejected: hexStringToByteArray would read past the last digit.
                if (checksum.length() % 2 != 0) {
                    throw new IOException("Bundle checksum has an odd number of hex digits.");
                }
                // Hex encoded (new format from CLI for plugin versions >= 5.30.0, 6.30.0, 7.30.0)
                checksumBytes = hexStringToByteArray(checksum);
                detectedFormat = "hex";
            } else {
                // TODO: remove backwards compatibility
                // Base64 encoded (old format for backwards compatibility)
                checksumBytes = Base64.decode(checksum, Base64.DEFAULT);
                detectedFormat = "base64";
            }
            if (log != null) {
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
            // Return as hex string to match calcChecksum output format
            String result = bytesToHex(decryptedChecksum);

            // Detect checksum algorithm based on length
            String detectedAlgorithm;
            if (decryptedChecksum.length == 32) {
                detectedAlgorithm = "SHA-256";
            } else if (decryptedChecksum.length == 4) {
                detectedAlgorithm = "CRC32 (deprecated)";
                if (log != null) {
                    log.error("CRC32 checksum detected - deprecated algorithm");
                }
            } else {
                detectedAlgorithm = "unknown (" + decryptedChecksum.length + " bytes)";
                if (log != null) {
                    log.error("Unknown checksum algorithm detected");
                    log.debug("Byte count: " + decryptedChecksum.length + ", Expected: 32 (SHA-256)");
                }
            }
            if (log != null) {
                log.debug(
                    "Decrypted checksum: " +
                        detectedAlgorithm +
                        " hex format (length: " +
                        result.length() +
                        " chars, " +
                        decryptedChecksum.length +
                        " bytes)"
                );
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

    // 256 KiB: one size for checksum, copy, and decode.
    // 64 workers * 256 KiB = 16 MiB for one buffer; AES/Brotli hold two (~32 MiB).
    static final int IO_BUFFER_BYTES = 256 * 1024;

    static int ioBufferBytes() {
        return IO_BUFFER_BYTES;
    }

    static int checksumBufferBytes() {
        return IO_BUFFER_BYTES;
    }

    static int copyBufferBytes() {
        return IO_BUFFER_BYTES;
    }

    public static String calcChecksum(File file) {
        try (FileInputStream fis = new FileInputStream(file)) {
            return calcChecksum(fis);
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
        try {
            return calcChecksumOrThrow(inputStream);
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
            return calcChecksumOrThrow(input, shouldStop);
        }
    }

    static String calcChecksumOrThrow(InputStream input) throws IOException {
        return calcChecksumOrThrow(input, null);
    }

    static String calcChecksumOrThrow(InputStream input, BooleanSupplier shouldStop) throws IOException {
        if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IOException("SHA-256 algorithm not available", error);
        }
        byte[] buffer = new byte[checksumBufferBytes()];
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
        byte[] hash = digest.digest();
        StringBuilder hexString = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            String hex = Integer.toHexString(0xff & b);
            if (hex.length() == 1) hexString.append('0');
            hexString.append(hex);
        }
        return hexString.toString();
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
