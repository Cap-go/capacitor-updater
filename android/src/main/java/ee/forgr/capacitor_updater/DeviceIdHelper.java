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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.security.UnrecoverableEntryException;
import java.security.cert.CertificateException;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Helper class to manage device ID persistence across app installations.
 * Uses Android Keystore-backed storage and backup-restorable SharedPreferences.
 *
 * The device ID is a random UUID stored in encrypted preferences and mirrored
 * to appUUID so Android backup/restore can keep it across reinstalls.
 */
public class DeviceIdHelper {

    private static final String KEYSTORE_ALIAS = "capgo_device_id_key";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    static final String LEGACY_PREFS_KEY = "appUUID";
    static final String KEYSTORE_SYNCED_PREFS_KEY = "appUUIDKeystoreSynced";
    private static final String DEVICE_ID_PREFS = "capgo_device_id";
    private static final String DEVICE_ID_KEY = "deviceId";
    private static final String IV_KEY = "iv";
    private static final int GCM_TAG_LENGTH = 128;
    // Tracks an ID whose legacy SharedPreferences.commit() failed so same-process retries do not mistake it for durable.
    private static String unpersistedLegacyDeviceId = null;
    // Process-local cache of the last validated Keystore-synced mirror value.
    private static String cachedKeystoreSyncedDeviceId = null;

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
        cachedKeystoreSyncedDeviceId = null;
    }

    /**
     * Gets or creates a device ID intended to persist across launches and reinstalls.
     *
     * This method:
     * 1. Returns the in-RAM Keystore-synced mirror from legacy SharedPreferences when present,
     *    skipping second-XML file open, Android Keystore Binder IPC, and TEE AES-GCM decryption
     * 2. Otherwise checks for an existing ID in Keystore-encrypted storage
     * 3. Falls back to legacy SharedPreferences restored by Android backup
     * 4. Generates a new UUID if neither exists
     * 5. Persists to Keystore when available and mirrors into legacy SharedPreferences
     *    (asynchronously via apply() once durable in Keystore, or synchronously via commit()
     *    when legacy SharedPreferences is the only durable store).
     *    If both Keystore and legacy persistence fail and no durable legacy copy exists,
     *    returns a session-only ID that a later launch may not reproduce.
     *
     * @param context Application context
     * @param legacyPrefs Legacy SharedPreferences (for migration and cold-start mirror)
     * @return Device ID as a lowercase UUID string
     */
    public static synchronized String getOrCreateDeviceId(Context context, SharedPreferences legacyPrefs) {
        return getOrCreateDeviceId(context, legacyPrefs, DEFAULT_KEYSTORE_STORAGE);
    }

    static synchronized String getOrCreateDeviceId(Context context, SharedPreferences legacyPrefs, KeystoreStorage keystoreStorage) {
        // Fast path: once a device ID is confirmed persisted in Keystore, read the mirror directly
        // from legacyPrefs (already loaded in RAM during plugin init) to avoid opening a second
        // SharedPreferences XML file, Keystore Binder IPC, and TEE AES-GCM decryption on cold start.
        String mirroredId = readKeystoreSyncedMirror(legacyPrefs);
        if (mirroredId != null) {
            return mirroredId;
        }

        // Try to get device ID from Keystore storage first
        String deviceId = context != null ? keystoreStorage.read(context) : null;
        String normalizedKeystoreId = normalizeDeviceId(deviceId);

        if (normalizedKeystoreId != null) {
            saveKeystoreSyncedMirror(legacyPrefs, normalizedKeystoreId);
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
            saveKeystoreSyncedMirror(legacyPrefs, deviceId);
            return deviceId;
        }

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
            String encryptedDeviceId = prefs.getString(DEVICE_ID_KEY, null);
            String ivString = prefs.getString(IV_KEY, null);

            if (encryptedDeviceId == null || ivString == null) {
                return null;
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
            return new String(decryptedBytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Saves the device ID to Keystore-encrypted storage.
     *
     * The device ID is encrypted using AES/GCM with a key stored in Android Keystore.
     * The Keystore key persists across reinstalls on Android 6.0+ (API 23+).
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
        boolean committed = prefs
            .edit()
            .putString(DEVICE_ID_KEY, android.util.Base64.encodeToString(encryptedBytes, android.util.Base64.DEFAULT))
            .putString(IV_KEY, android.util.Base64.encodeToString(iv, android.util.Base64.DEFAULT))
            .commit();
        if (!committed) {
            throw new IOException("Failed to commit encrypted device ID");
        }
    }

    /**
     * Gets or creates the encryption key in Android Keystore.
     *
     * The key is configured to persist across reinstalls and not require user authentication.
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

    private static boolean isKeystoreSyncedFlagSet(SharedPreferences legacyPrefs) {
        if (legacyPrefs == null) {
            return false;
        }
        try {
            return legacyPrefs.getBoolean(KEYSTORE_SYNCED_PREFS_KEY, false);
        } catch (ClassCastException ignored) {
            return false;
        }
    }

    private static boolean hasKeystoreSyncedKey(SharedPreferences legacyPrefs) {
        if (legacyPrefs == null) {
            return false;
        }
        try {
            return legacyPrefs.getBoolean(KEYSTORE_SYNCED_PREFS_KEY, false);
        } catch (ClassCastException ignored) {
            return true;
        }
    }

    private static String readKeystoreSyncedMirror(SharedPreferences legacyPrefs) {
        if (!isKeystoreSyncedFlagSet(legacyPrefs)) {
            return null;
        }
        String mirrored = readLegacyDeviceId(legacyPrefs);
        if (mirrored == null) {
            return null;
        }
        if (
            cachedKeystoreSyncedDeviceId != null &&
            cachedKeystoreSyncedDeviceId.equals(mirrored) &&
            !cachedKeystoreSyncedDeviceId.equals(unpersistedLegacyDeviceId)
        ) {
            return cachedKeystoreSyncedDeviceId;
        }
        String normalized = normalizeDeviceId(mirrored);
        if (normalized == null || !mirrored.equals(normalized) || normalized.equals(unpersistedLegacyDeviceId)) {
            return null;
        }
        cachedKeystoreSyncedDeviceId = normalized;
        return normalized;
    }

    private static void saveKeystoreSyncedMirror(SharedPreferences legacyPrefs, String deviceId) {
        if (legacyPrefs == null || deviceId == null || deviceId.isEmpty()) {
            return;
        }

        if (
            isKeystoreSyncedFlagSet(legacyPrefs) &&
            deviceId.equals(readLegacyDeviceId(legacyPrefs)) &&
            !deviceId.equals(unpersistedLegacyDeviceId)
        ) {
            cachedKeystoreSyncedDeviceId = deviceId;
            return;
        }

        // Keystore already holds the durable copy; use apply() to avoid blocking the UI thread on disk fsync.
        legacyPrefs.edit().putString(LEGACY_PREFS_KEY, deviceId).putBoolean(KEYSTORE_SYNCED_PREFS_KEY, true).apply();
        if (deviceId.equals(unpersistedLegacyDeviceId)) {
            unpersistedLegacyDeviceId = null;
        }
        cachedKeystoreSyncedDeviceId = deviceId;
    }

    private static boolean saveLegacyDeviceId(SharedPreferences legacyPrefs, String deviceId) {
        if (legacyPrefs == null || deviceId == null || deviceId.isEmpty()) {
            return false;
        }

        boolean clearStaleSyncedFlag = hasKeystoreSyncedKey(legacyPrefs);
        if (!clearStaleSyncedFlag && deviceId.equals(readLegacyDeviceId(legacyPrefs)) && !deviceId.equals(unpersistedLegacyDeviceId)) {
            return true;
        }

        SharedPreferences.Editor editor = legacyPrefs.edit().putString(LEGACY_PREFS_KEY, deviceId);
        if (clearStaleSyncedFlag) {
            editor.remove(KEYSTORE_SYNCED_PREFS_KEY);
        }
        boolean committed = editor.commit();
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
