/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.security.UnrecoverableEntryException;
import java.security.cert.CertificateException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Helper class to manage device ID persistence across app installations.
 * Uses Android Keystore-backed storage and backup-restorable SharedPreferences.
 *
 * The device ID is a random UUID stored in encrypted preferences and mirrored
 * to appUUID so Android backup/restore can keep it across reinstalls, while a
 * device-local no-backup mirror in getNoBackupFilesDir() lets subsequent cold
 * starts skip second-SharedPreferences XML parsing, Keystore Binder IPC, and
 * TEE AES-GCM decryption without ever traveling in Android Auto Backup.
 */
public class DeviceIdHelper {

    private static final String KEYSTORE_ALIAS = "capgo_device_id_key";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    static final String LEGACY_PREFS_KEY = "appUUID";
    static final String MIRROR_FILE_NAME = "capgo_device_id.mirror";
    private static final int MAX_MIRROR_BYTES = 256;
    private static final String DEVICE_ID_PREFS = "capgo_device_id";
    private static final String DEVICE_ID_KEY = "deviceId";
    private static final String IV_KEY = "iv";
    private static final int GCM_TAG_LENGTH = 128;

    private static final class CachedKeystoreEntry {

        final String encryptedDeviceId;
        final String iv;
        final String deviceId;

        CachedKeystoreEntry(String encryptedDeviceId, String iv, String deviceId) {
            this.encryptedDeviceId = encryptedDeviceId;
            this.iv = iv;
            this.deviceId = deviceId;
        }
    }

    // Tracks an ID whose legacy SharedPreferences.commit() failed so same-process retries do not mistake it for durable.
    private static String unpersistedLegacyDeviceId = null;
    // Memoizes decrypted Keystore device IDs per SharedPreferences instance, validated against the
    // live ciphertext and IV so any clear or mutation in preferences transparently falls back to Keystore.
    private static final WeakHashMap<SharedPreferences, CachedKeystoreEntry> keystoreCache = new WeakHashMap<>();
    // Process-local cache of validated Keystore-synced mirror values keyed by no-backup mirror file path.
    private static final Map<String, String> cachedMirroredIdsByPath = new HashMap<>();

    interface KeystoreStorage {
        String read(Context context);
        void save(Context context, String deviceId) throws Exception;
    }

    private static final KeystoreStorage DEFAULT_KEYSTORE_STORAGE = new KeystoreStorage() {
        @Override
        public String read(Context context) {
            return getDeviceIdFromKeystore(context);
        }

        @Override
        public void save(Context context, String deviceId) throws Exception {
            saveDeviceIdToKeystore(context, deviceId);
        }
    };

    static synchronized void resetPersistenceStateForTesting() {
        unpersistedLegacyDeviceId = null;
        cachedMirroredIdsByPath.clear();
        keystoreCache.clear();
    }

    /** Drops the no-backup mirror (file and process cache) so tests can exercise the Keystore path. */
    static synchronized void clearNoBackupMirrorForTesting(Context context) {
        File mirrorFile = resolveMirrorFile(context);
        clearNoBackupMirror(mirrorFile, mirrorFile != null ? mirrorFile.getAbsolutePath() : null);
    }

    /**
     * Gets or creates a device ID intended to persist across launches and reinstalls.
     *
     * This method:
     * 1. Returns the device-local Keystore-synced mirror from getNoBackupFilesDir()
     *    (or process RAM cache) when present, skipping second-XML file open,
     *    Android Keystore Binder IPC, and TEE AES-GCM decryption on cold start
     * 2. Otherwise checks for an existing ID in Keystore-encrypted storage
     * 3. Falls back to legacy SharedPreferences restored by Android backup
     * 4. Generates a new UUID if neither exists
     * 5. Persists to Keystore when available, writes the no-backup mirror file, and mirrors
     *    appUUID into legacy SharedPreferences (via apply() once durable in Keystore, or
     *    synchronously via commit() when legacy SharedPreferences is the only durable store).
     *    If both Keystore and legacy persistence fail and no durable legacy copy exists,
     *    returns a session-only ID that a later launch may not reproduce.
     *
     * @param context Application context
     * @param legacyPrefs Legacy SharedPreferences (for migration and backup/fallback)
     * @return Device ID as a lowercase UUID string
     */
    public static synchronized String getOrCreateDeviceId(Context context, SharedPreferences legacyPrefs) {
        return getOrCreateDeviceId(context, legacyPrefs, DEFAULT_KEYSTORE_STORAGE);
    }

    static synchronized String getOrCreateDeviceId(Context context, SharedPreferences legacyPrefs, KeystoreStorage keystoreStorage) {
        File mirrorFile = resolveMirrorFile(context);
        String mirrorPath = mirrorFile != null ? mirrorFile.getAbsolutePath() : null;

        // Fast path: once a device ID is confirmed persisted in Keystore on this install, read
        // the device-local no-backup mirror (excluded from Android Auto Backup and wiped on
        // reinstall) to avoid opening a second SharedPreferences XML file, Keystore Binder IPC,
        // and TEE AES-GCM decryption on cold start.
        if (mirrorPath != null) {
            String cachedId = cachedMirroredIdsByPath.get(mirrorPath);
            if (cachedId != null && !cachedId.equals(unpersistedLegacyDeviceId)) {
                mirrorLegacyDeviceIdAsync(legacyPrefs, cachedId);
                return cachedId;
            }
            String mirroredId = readMirrorFile(mirrorFile);
            if (mirroredId != null && !mirroredId.equals(unpersistedLegacyDeviceId)) {
                cachedMirroredIdsByPath.put(mirrorPath, mirroredId);
                mirrorLegacyDeviceIdAsync(legacyPrefs, mirroredId);
                return mirroredId;
            }
        }

        // Try to get device ID from Keystore storage first
        String deviceId = context != null ? keystoreStorage.read(context) : null;
        String normalizedKeystoreId = normalizeDeviceId(deviceId);

        if (normalizedKeystoreId != null) {
            saveNoBackupMirror(mirrorFile, mirrorPath, normalizedKeystoreId);
            mirrorLegacyDeviceIdAsync(legacyPrefs, normalizedKeystoreId);
            return normalizedKeystoreId;
        }

        // Migration: Check legacy SharedPreferences for an existing device ID.
        // Keep durability tracking separate from identity selection so a failed normalization write never replaces an existing ID.
        String storedLegacyId = readLegacyDeviceId(legacyPrefs);
        String normalizedLegacyId = normalizeDeviceId(storedLegacyId);
        boolean hasStoredLegacy = normalizedLegacyId != null;
        boolean hadDurableLegacyCopy = hasStoredLegacy && !normalizedLegacyId.equals(unpersistedLegacyDeviceId);
        deviceId = hasStoredLegacy ? normalizedLegacyId : UUID.randomUUID().toString().toLowerCase(Locale.ROOT);

        // Save to Keystore storage when available
        boolean savedInKeystore = false;
        if (context != null) {
            try {
                keystoreStorage.save(context, deviceId);
                savedInKeystore = true;
            } catch (Exception ignored) {
                // Keystore unavailable; fall back to durable legacy write below.
            }
        }

        if (savedInKeystore) {
            saveNoBackupMirror(mirrorFile, mirrorPath, deviceId);
            mirrorLegacyDeviceIdAsync(legacyPrefs, deviceId);
            return deviceId;
        }

        clearNoBackupMirror(mirrorFile, mirrorPath);
        boolean savedInLegacy = saveLegacyDeviceId(legacyPrefs, deviceId);
        if (!hadDurableLegacyCopy && !savedInLegacy) {
            try {
                android.util.Log.e("CapgoUpdater", "Failed to persist generated device ID; continuing with non-persisted session ID");
            } catch (Exception ignored) {
                // Ignore logging failures in non-Android unit test environments.
            }
        }

        return deviceId;
    }

    /**
     * Retrieves the device ID from Keystore-encrypted storage.
     *
     * @param context Application context
     * @return Device ID string or null if not found
     */
    private static String getDeviceIdFromKeystore(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(DEVICE_ID_PREFS, Context.MODE_PRIVATE);
            if (prefs == null) {
                return null;
            }
            String encryptedDeviceId = prefs.getString(DEVICE_ID_KEY, null);
            String ivString = prefs.getString(IV_KEY, null);

            if (encryptedDeviceId == null || ivString == null) {
                keystoreCache.remove(prefs);
                return null;
            }

            CachedKeystoreEntry cached = keystoreCache.get(prefs);
            if (cached != null && encryptedDeviceId.equals(cached.encryptedDeviceId) && ivString.equals(cached.iv)) {
                return cached.deviceId;
            }
            if (cached != null) {
                keystoreCache.remove(prefs);
            }

            // Get the encryption key from Keystore
            SecretKey key = getOrCreateKey();
            if (key == null) {
                return null;
            }

            // Decrypt the device ID
            byte[] encryptedBytes = android.util.Base64.decode(encryptedDeviceId, android.util.Base64.DEFAULT);
            byte[] iv = android.util.Base64.decode(ivString, android.util.Base64.DEFAULT);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            GCMParameterSpec spec = new GCMParameterSpec(GCM_TAG_LENGTH, iv);
            cipher.init(Cipher.DECRYPT_MODE, key, spec);

            byte[] decryptedBytes = cipher.doFinal(encryptedBytes);
            String decrypted = new String(decryptedBytes, StandardCharsets.UTF_8);
            if (!decrypted.isEmpty()) {
                String normalized = decrypted.toLowerCase(Locale.ROOT);
                keystoreCache.put(prefs, new CachedKeystoreEntry(encryptedDeviceId, ivString, normalized));
                return normalized;
            }
            return decrypted;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Saves the device ID to Keystore-encrypted storage.
     *
     * The device ID is encrypted using AES/GCM with a key stored in Android Keystore.
     *
     * @param context Application context
     * @param deviceId The device ID to save
     */
    private static void saveDeviceIdToKeystore(Context context, String deviceId) throws Exception {
        // Get or create encryption key in Keystore
        SecretKey key = getOrCreateKey();
        if (key == null) {
            throw new Exception("Failed to get encryption key");
        }

        // Encrypt the device ID
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);

        byte[] iv = cipher.getIV();
        byte[] encryptedBytes = cipher.doFinal(deviceId.getBytes(StandardCharsets.UTF_8));

        // Store encrypted device ID and IV in SharedPreferences
        SharedPreferences prefs = context.getSharedPreferences(DEVICE_ID_PREFS, Context.MODE_PRIVATE);
        if (prefs == null) {
            throw new IOException("Encrypted device ID SharedPreferences unavailable");
        }
        String encodedDeviceId = android.util.Base64.encodeToString(encryptedBytes, android.util.Base64.DEFAULT);
        String encodedIv = android.util.Base64.encodeToString(iv, android.util.Base64.DEFAULT);
        boolean committed = prefs.edit().putString(DEVICE_ID_KEY, encodedDeviceId).putString(IV_KEY, encodedIv).commit();
        if (!committed) {
            keystoreCache.remove(prefs);
            throw new IOException("Failed to commit encrypted device ID");
        }
        keystoreCache.put(prefs, new CachedKeystoreEntry(encodedDeviceId, encodedIv, deviceId.toLowerCase(Locale.ROOT)));
    }

    /**
     * Gets or creates the encryption key in Android Keystore.
     *
     * The key is configured to not require user authentication.
     *
     * @return SecretKey from Keystore or null if failed
     */
    private static SecretKey getOrCreateKey() {
        try {
            KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
            keyStore.load(null);

            // Check if key already exists
            if (keyStore.containsAlias(KEYSTORE_ALIAS)) {
                KeyStore.SecretKeyEntry entry = (KeyStore.SecretKeyEntry) keyStore.getEntry(KEYSTORE_ALIAS, null);
                return entry.getSecretKey();
            }

            // Create new key
            KeyGenerator keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);

            KeyGenParameterSpec keySpec = new KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build();

            keyGenerator.init(keySpec);
            return keyGenerator.generateKey();
        } catch (
            KeyStoreException
            | CertificateException
            | NoSuchAlgorithmException
            | IOException
            | NoSuchProviderException
            | UnrecoverableEntryException e
        ) {
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static File resolveMirrorFile(Context context) {
        if (context == null) {
            return null;
        }
        try {
            File noBackupDir = context.getNoBackupFilesDir();
            if (noBackupDir == null) {
                return null;
            }
            return new File(noBackupDir, MIRROR_FILE_NAME);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String normalizeDeviceId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    private static String readLegacyDeviceId(SharedPreferences legacyPrefs) {
        if (legacyPrefs == null) {
            return null;
        }
        try {
            return legacyPrefs.getString(LEGACY_PREFS_KEY, null);
        } catch (ClassCastException ignored) {
            return null;
        }
    }

    private static String readMirrorFile(File mirrorFile) {
        if (mirrorFile == null || !mirrorFile.isFile()) {
            return null;
        }
        long length = mirrorFile.length();
        if (length <= 0 || length > MAX_MIRROR_BYTES) {
            return null;
        }
        byte[] buffer = new byte[(int) length];
        int offset = 0;
        try (FileInputStream in = new FileInputStream(mirrorFile)) {
            while (offset < buffer.length) {
                int read = in.read(buffer, offset, buffer.length - offset);
                if (read < 0) {
                    break;
                }
                offset += read;
            }
        } catch (IOException ignored) {
            return null;
        }
        if (offset <= 0) {
            return null;
        }
        String raw = new String(buffer, 0, offset, StandardCharsets.UTF_8);
        String normalized = normalizeDeviceId(raw);
        if (normalized == null || !raw.equals(normalized)) {
            return null;
        }
        return normalized;
    }

    private static void saveNoBackupMirror(File mirrorFile, String mirrorPath, String deviceId) {
        if (mirrorFile == null || mirrorPath == null || deviceId == null || deviceId.isEmpty()) {
            return;
        }
        if (writeMirrorFile(mirrorFile, deviceId)) {
            cachedMirroredIdsByPath.put(mirrorPath, deviceId);
        }
    }

    private static void clearNoBackupMirror(File mirrorFile, String mirrorPath) {
        if (mirrorPath != null) {
            cachedMirroredIdsByPath.remove(mirrorPath);
        }
        if (mirrorFile != null && mirrorFile.isFile()) {
            mirrorFile.delete();
        }
    }

    private static boolean writeMirrorFile(File mirrorFile, String deviceId) {
        File parent = mirrorFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            return false;
        }
        if (mirrorFile.isDirectory()) {
            return false;
        }
        File tempFile = new File(parent, "." + mirrorFile.getName() + "." + UUID.randomUUID() + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tempFile)) {
                out.write(deviceId.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            if (!tempFile.renameTo(mirrorFile)) {
                if (mirrorFile.exists() && !mirrorFile.delete()) {
                    tempFile.delete();
                    return false;
                }
                if (!tempFile.renameTo(mirrorFile)) {
                    tempFile.delete();
                    return false;
                }
            }
            return true;
        } catch (IOException ignored) {
            tempFile.delete();
            return false;
        }
    }

    private static void mirrorLegacyDeviceIdAsync(SharedPreferences legacyPrefs, String deviceId) {
        if (legacyPrefs == null || deviceId == null || deviceId.isEmpty()) {
            return;
        }
        if (deviceId.equals(readLegacyDeviceId(legacyPrefs)) && !deviceId.equals(unpersistedLegacyDeviceId)) {
            return;
        }
        // Keystore already holds the durable copy; use apply() to avoid blocking the UI thread on disk fsync.
        legacyPrefs.edit().putString(LEGACY_PREFS_KEY, deviceId).apply();
        if (deviceId.equals(unpersistedLegacyDeviceId)) {
            unpersistedLegacyDeviceId = null;
        }
    }

    private static boolean saveLegacyDeviceId(SharedPreferences legacyPrefs, String deviceId) {
        if (legacyPrefs == null || deviceId == null || deviceId.isEmpty()) {
            return false;
        }

        if (deviceId.equals(readLegacyDeviceId(legacyPrefs)) && !deviceId.equals(unpersistedLegacyDeviceId)) {
            return true;
        }

        boolean committed = legacyPrefs.edit().putString(LEGACY_PREFS_KEY, deviceId).commit();
        if (committed) {
            if (deviceId.equals(unpersistedLegacyDeviceId)) {
                unpersistedLegacyDeviceId = null;
            }
            return true;
        }
        unpersistedLegacyDeviceId = deviceId;
        return false;
    }
}
