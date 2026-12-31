package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import android.content.Context;
import android.content.SharedPreferences;
import com.getcapacitor.plugin.WebView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.Key;
import java.security.KeyStore;
import java.security.KeyStoreSpi;
import java.security.MessageDigest;
import java.security.Provider;
import java.security.Security;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class MissingFilesAndDeviceIdCacheTest {

    private static final String KEYSTORE_ALIAS = "capgo_device_id_key";
    private static final AtomicInteger KEYSTORE_ENTRY_LOOKUPS = new AtomicInteger();
    private static volatile SecretKey TEST_AES_KEY;

    public static final class CountingAndroidKeyStoreSpi extends KeyStoreSpi {

        private final Map<String, KeyStore.Entry> entries = new HashMap<>();

        @Override
        public void engineLoad(InputStream stream, char[] password) {
            if (TEST_AES_KEY != null) {
                entries.put(KEYSTORE_ALIAS, new KeyStore.SecretKeyEntry(TEST_AES_KEY));
            }
        }

        @Override
        public KeyStore.Entry engineGetEntry(String alias, KeyStore.ProtectionParameter protParam) {
            KEYSTORE_ENTRY_LOOKUPS.incrementAndGet();
            return entries.get(alias);
        }

        @Override
        public boolean engineContainsAlias(String alias) {
            return entries.containsKey(alias);
        }

        @Override
        public Key engineGetKey(String alias, char[] password) {
            return TEST_AES_KEY;
        }

        @Override
        public Certificate[] engineGetCertificateChain(String alias) {
            return null;
        }

        @Override
        public Certificate engineGetCertificate(String alias) {
            return null;
        }

        @Override
        public Date engineGetCreationDate(String alias) {
            return new Date();
        }

        @Override
        public void engineSetKeyEntry(String alias, Key key, char[] password, Certificate[] chain) {}

        @Override
        public void engineSetKeyEntry(String alias, byte[] key, Certificate[] chain) {}

        @Override
        public void engineSetCertificateEntry(String alias, Certificate cert) {}

        @Override
        public void engineDeleteEntry(String alias) {
            entries.remove(alias);
        }

        @Override
        public Enumeration<String> engineAliases() {
            return Collections.enumeration(entries.keySet());
        }

        @Override
        public int engineSize() {
            return entries.size();
        }

        @Override
        public boolean engineIsKeyEntry(String alias) {
            return entries.containsKey(alias);
        }

        @Override
        public boolean engineIsCertificateEntry(String alias) {
            return false;
        }

        @Override
        public String engineGetCertificateAlias(Certificate cert) {
            return null;
        }

        @Override
        public void engineStore(OutputStream stream, char[] password) {}
    }

    private static final class CountingAndroidKeyStoreProvider extends Provider {

        CountingAndroidKeyStoreProvider() {
            super("AndroidKeyStore", 1.0, "Counting AndroidKeyStore for tests");
            put("KeyStore.AndroidKeyStore", CountingAndroidKeyStoreSpi.class.getName());
        }
    }

    private Context context;
    private File cacheDir;
    private File builtinPublicDir;
    private File currentBundleDir;
    private CapgoUpdater updater;

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        cacheDir = new File(context.getCacheDir(), "capgo_downloads");
        builtinPublicDir = new File(context.getFilesDir(), "public");
        currentBundleDir = new File(context.getFilesDir(), "versions/parallel_" + UUID.randomUUID());
        deleteTree(cacheDir);
        deleteTree(builtinPublicDir);
        assertTrue(cacheDir.mkdirs() || cacheDir.isDirectory());
        assertTrue(builtinPublicDir.mkdirs() || builtinPublicDir.isDirectory());
        assertTrue(currentBundleDir.mkdirs());

        SharedPreferences webviewPrefs = context.getSharedPreferences(WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
        assertTrue(webviewPrefs.edit().putString(WebView.CAP_SERVER_PATH, currentBundleDir.getPath()).commit());

        updater = new CapgoUpdater(mock(Logger.class));
        updater.appContext = context;
        updater.documentsDir = context.getFilesDir();
        updater.prefs = webviewPrefs;
        updater.CAP_SERVER_PATH = WebView.CAP_SERVER_PATH;
    }

    @After
    public void tearDown() {
        Thread.interrupted(); // Ensure test never leaves thread interrupt flag set.
        Security.removeProvider("AndroidKeyStore");
        DeviceIdHelper.resetPersistenceStateForTesting();
        deleteTree(cacheDir);
        deleteTree(builtinPublicDir);
        deleteTree(currentBundleDir);
    }

    @Test
    public void parallelMissingFilesPreservesOrderAndAllLocalSources() throws Exception {
        final int total = 180;
        final JSONArray manifest = new JSONArray();
        final List<String> expectedMissing = new ArrayList<>();

        for (int i = 0; i < total; i++) {
            final String content = "payload-entry-" + i + "-" + "x".repeat(64);
            final String hash = sha256(content);
            if (i % 9 == 0) {
                // Missing completely
                final String name = "assets/missing_" + i + ".js";
                manifest.put(manifestEntry(name, hash));
                expectedMissing.add(name);
            } else if (i % 9 == 1) {
                // Tampered file in currentBundle -> must be reported missing
                final String name = "assets/tampered_" + i + ".js";
                writeFile(new File(currentBundleDir, name), "tampered-" + i);
                manifest.put(manifestEntry(name, hash));
                expectedMissing.add(name);
            } else if (i % 9 == 2) {
                // Cache hit (regular)
                final String name = "assets/cached_" + i + ".js";
                writeFile(new File(cacheDir, hash + "_cached_" + i + ".js"), content);
                manifest.put(manifestEntry(name, hash));
            } else if (i % 9 == 3) {
                // Cache hit (legacy .br)
                final String name = "assets/legacy_" + i + ".js.br";
                writeFile(new File(cacheDir, hash + "_legacy_" + i + ".js.br"), content);
                manifest.put(manifestEntry(name, hash));
            } else if (i % 9 == 4) {
                // Builtin filesDir/public hit
                final String name = "assets/builtin_" + i + ".js";
                writeFile(new File(builtinPublicDir, name), content);
                manifest.put(manifestEntry(name, hash));
            } else if (i % 9 == 5) {
                // currentBundle hit with .br suffix stripped
                final String name = "assets/packed_" + i + ".js.br";
                writeFile(new File(currentBundleDir, "assets/packed_" + i + ".js"), content);
                manifest.put(manifestEntry(name, hash));
            } else {
                // currentBundle direct hit (exercises parallel SHA-256 hashing)
                final String name = "assets/current_" + i + ".js";
                writeFile(new File(currentBundleDir, name), content);
                manifest.put(manifestEntry(name, hash));
            }
        }

        final JSONArray missing = updater.getMissingBundleFiles(manifest, "");
        assertEquals(expectedMissing, extractFileNames(missing));
    }

    @Test
    public void parallelMissingFilesRejectsSymlinksAndTraversal() throws Exception {
        final File outside = new File(context.getFilesDir(), "outside_" + UUID.randomUUID());
        try {
            final String linkedContent = "outside-secret-file";
            final String linkedDirContent = "outside-dir-secret";
            final String traversalContent = "traversal-secret";
            writeFile(new File(outside, "a.js"), linkedContent);
            writeFile(new File(outside, "b.js"), linkedDirContent);
            writeFile(new File(context.getFilesDir(), "versions/escape.js"), traversalContent);

            Files.createSymbolicLink(new File(currentBundleDir, "link_file.js").toPath(), new File(outside, "a.js").toPath());
            Files.createSymbolicLink(new File(currentBundleDir, "link_dir").toPath(), outside.toPath());

            final JSONArray manifest = new JSONArray();
            manifest.put(manifestEntry("link_file.js", sha256(linkedContent)));
            manifest.put(manifestEntry("link_dir/b.js", sha256(linkedDirContent)));
            manifest.put(manifestEntry("../escape.js", sha256(traversalContent)));
            for (int i = 0; i < 80; i++) {
                final String name = "assets/ok_" + i + ".js";
                final String body = "ok-" + i;
                writeFile(new File(currentBundleDir, name), body);
                manifest.put(manifestEntry(name, sha256(body)));
            }

            final JSONArray missing = updater.getMissingBundleFiles(manifest, "");
            assertEquals(List.of("link_file.js", "link_dir/b.js", "../escape.js"), extractFileNames(missing));
        } finally {
            deleteTree(outside);
            new File(context.getFilesDir(), "versions/escape.js").delete();
        }
    }

    @Test
    public void smallManifestInlinePathAndEmptyManifestWorkCorrectly() throws Exception {
        assertEquals(0, updater.getMissingBundleFiles(new JSONArray(), "").length());

        final JSONArray manifest = new JSONArray();
        final List<String> expectedMissing = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            final String name = "small/" + i + ".js";
            final String body = "small-body-" + i;
            if (i % 4 == 0) {
                expectedMissing.add(name);
            } else {
                writeFile(new File(currentBundleDir, name), body);
            }
            manifest.put(manifestEntry(name, sha256(body)));
        }

        final JSONArray missing = updater.getMissingBundleFiles(manifest, "");
        assertEquals(expectedMissing, extractFileNames(missing));
    }

    @Test
    public void interruptedCallerStopsAndConservativelyReportsMissing() throws Exception {
        final JSONArray manifest = new JSONArray();
        for (int i = 0; i < 96; i++) {
            final String name = "assets/int_" + i + ".js";
            final String body = "interrupt-body-" + i;
            writeFile(new File(currentBundleDir, name), body);
            manifest.put(manifestEntry(name, sha256(body)));
        }

        Thread.currentThread().interrupt();
        try {
            final JSONArray missing = updater.getMissingBundleFiles(manifest, "");
            assertTrue("Interrupt flag must be preserved", Thread.currentThread().isInterrupted());
            assertEquals("Interrupted scan must conservatively treat unchecked files as missing", 96, missing.length());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void deviceIdHelperMemoizesKeystoreDecryptAndInvalidatesOnChange() throws Exception {
        installCountingKeystore();
        DeviceIdHelper.resetPersistenceStateForTesting();

        final SharedPreferences encryptedPrefs = context.getSharedPreferences("capgo_device_id", Context.MODE_PRIVATE);
        final SharedPreferences legacyPrefs = context.getSharedPreferences("legacy_memo_test", Context.MODE_PRIVATE);
        encryptedPrefs.edit().clear().commit();
        legacyPrefs.edit().clear().commit();

        // 1. Initial creation encrypts and warms the cache.
        KEYSTORE_ENTRY_LOOKUPS.set(0);
        final String firstId = DeviceIdHelper.getOrCreateDeviceId(context, legacyPrefs);
        assertNotNull(firstId);
        assertFalse(firstId.isEmpty());
        assertEquals("Initial save should hit Keystore once", 1, KEYSTORE_ENTRY_LOOKUPS.get());

        // Repeat calls immediately hit the warmed cache with zero Keystore lookups.
        for (int i = 0; i < 25; i++) {
            // Drop the no-backup mirror so each lookup must be answered by the Keystore memo.
            DeviceIdHelper.clearNoBackupMirrorForTesting(context);
            assertEquals(firstId, DeviceIdHelper.getOrCreateDeviceId(context, legacyPrefs));
        }
        assertEquals("Cached calls must not touch Keystore", 1, KEYSTORE_ENTRY_LOOKUPS.get());

        // 2. Simulate cold process boot: clear in-memory cache and legacy appUUID so firstId can only come from decryption.
        // The no-backup mirror answers cold boots before Keystore; drop it so this exercises the Keystore memo.
        DeviceIdHelper.resetPersistenceStateForTesting();
        DeviceIdHelper.clearNoBackupMirrorForTesting(context);
        assertTrue(legacyPrefs.edit().remove("appUUID").commit());
        KEYSTORE_ENTRY_LOOKUPS.set(0);
        assertEquals(firstId, DeviceIdHelper.getOrCreateDeviceId(context, legacyPrefs));
        assertEquals("Cold boot must decrypt via Keystore exactly once", 1, KEYSTORE_ENTRY_LOOKUPS.get());
        assertEquals("Cold boot decrypt must restore legacy appUUID mirror", firstId, legacyPrefs.getString("appUUID", null));

        for (int i = 0; i < 50; i++) {
            // The cold lookup recreated the mirror; drop it so repeats exercise the decrypted-value memo.
            DeviceIdHelper.clearNoBackupMirrorForTesting(context);
            assertEquals(firstId, DeviceIdHelper.getOrCreateDeviceId(context, legacyPrefs));
        }
        assertEquals("Subsequent repeat calls must stay memoized", 1, KEYSTORE_ENTRY_LOOKUPS.get());

        // 3. Clearing encrypted prefs invalidates the cache and falls back to legacyPrefs + re-encrypts.
        assertTrue(encryptedPrefs.edit().clear().commit());
        DeviceIdHelper.clearNoBackupMirrorForTesting(context);
        KEYSTORE_ENTRY_LOOKUPS.set(0);
        assertEquals(firstId, DeviceIdHelper.getOrCreateDeviceId(context, legacyPrefs));
        assertEquals("Cleared encrypted prefs must re-encrypt via Keystore", 1, KEYSTORE_ENTRY_LOOKUPS.get());

        // 4. Mutating stored ciphertext invalidates the cache and triggers Keystore decrypt.
        assertTrue(encryptedPrefs.edit().putString("deviceId", "corrupted-ciphertext").commit());
        DeviceIdHelper.clearNoBackupMirrorForTesting(context);
        KEYSTORE_ENTRY_LOOKUPS.set(0);
        assertEquals(firstId, DeviceIdHelper.getOrCreateDeviceId(context, legacyPrefs));
        assertTrue("Mutated ciphertext must bypass memoized cache and invoke Keystore", KEYSTORE_ENTRY_LOOKUPS.get() >= 1);
    }

    @Test
    public void deviceIdHelperIsolatesDistinctSharedPreferencesInstances() throws Exception {
        installCountingKeystore();
        DeviceIdHelper.resetPersistenceStateForTesting();

        final SharedPreferences encA = context.getSharedPreferences("capgo_enc_iso_a", Context.MODE_PRIVATE);
        final SharedPreferences encB = context.getSharedPreferences("capgo_enc_iso_b", Context.MODE_PRIVATE);
        final SharedPreferences legacyA = context.getSharedPreferences("capgo_leg_iso_a", Context.MODE_PRIVATE);
        final SharedPreferences legacyB = context.getSharedPreferences("capgo_leg_iso_b", Context.MODE_PRIVATE);
        encA.edit().clear().commit();
        encB.edit().clear().commit();
        legacyA.edit().putString("appUUID", "11111111-1111-1111-1111-111111111111").commit();
        legacyB.edit().putString("appUUID", "22222222-2222-2222-2222-222222222222").commit();

        final Context ctxA = mock(Context.class);
        final Context ctxB = mock(Context.class);
        when(ctxA.getSharedPreferences("capgo_device_id", Context.MODE_PRIVATE)).thenReturn(encA);
        when(ctxB.getSharedPreferences("capgo_device_id", Context.MODE_PRIVATE)).thenReturn(encB);

        assertEquals("11111111-1111-1111-1111-111111111111", DeviceIdHelper.getOrCreateDeviceId(ctxA, legacyA));
        assertEquals("22222222-2222-2222-2222-222222222222", DeviceIdHelper.getOrCreateDeviceId(ctxB, legacyB));

        KEYSTORE_ENTRY_LOOKUPS.set(0);
        assertEquals("11111111-1111-1111-1111-111111111111", DeviceIdHelper.getOrCreateDeviceId(ctxA, legacyA));
        assertEquals("22222222-2222-2222-2222-222222222222", DeviceIdHelper.getOrCreateDeviceId(ctxB, legacyB));
        assertEquals("Both isolated instances should serve from cache", 0, KEYSTORE_ENTRY_LOOKUPS.get());
    }

    private static void installCountingKeystore() throws Exception {
        final KeyGenerator kg = KeyGenerator.getInstance("AES");
        kg.init(256);
        TEST_AES_KEY = kg.generateKey();
        KEYSTORE_ENTRY_LOOKUPS.set(0);
        Security.removeProvider("AndroidKeyStore");
        Security.addProvider(new CountingAndroidKeyStoreProvider());
    }

    private static JSONObject manifestEntry(String fileName, String fileHash) throws Exception {
        return new JSONObject()
            .put("file_name", fileName)
            .put("file_hash", fileHash)
            .put("download_url", "https://example.com/" + fileName);
    }

    private static List<String> extractFileNames(JSONArray array) throws Exception {
        final List<String> names = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            names.add(array.getJSONObject(i).getString("file_name"));
        }
        return names;
    }

    private static void writeFile(File file, String content) throws IOException {
        final File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            assertTrue(parent.mkdirs());
        }
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String sha256(String content) throws Exception {
        final MessageDigest md = MessageDigest.getInstance("SHA-256");
        final byte[] digest = md.digest(content.getBytes(StandardCharsets.UTF_8));
        final StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) {
            final String hex = Integer.toHexString(0xff & b);
            if (hex.length() == 1) sb.append('0');
            sb.append(hex);
        }
        return sb.toString();
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory() && !Files.isSymbolicLink(file.toPath())) {
            final File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteTree(child);
                }
            }
        }
        file.delete();
    }
}
