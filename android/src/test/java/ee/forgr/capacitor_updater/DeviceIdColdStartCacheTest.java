/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DeviceIdColdStartCacheTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Before
    public void setUp() {
        DeviceIdHelper.resetPersistenceStateForTesting();
    }

    @After
    public void tearDown() {
        DeviceIdHelper.resetPersistenceStateForTesting();
    }

    private Context mockContextWithNoBackupDir(File noBackupDir) {
        final Context context = mock(Context.class);
        when(context.getNoBackupFilesDir()).thenReturn(noBackupDir);
        return context;
    }

    private void writeText(File file, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    public void coldStartHitReadsNoBackupMirrorAndSkipsKeystoreAndSecondPrefsOpen() throws Exception {
        final File noBackupDir = tempFolder.newFolder("nobackup-hit");
        final Context context = mockContextWithNoBackupDir(noBackupDir);
        final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        final String expected = "abcdef01-2345-6789-abcd-ef0123456789";
        prefs.putRaw(DeviceIdHelper.LEGACY_PREFS_KEY, expected);
        writeText(new File(noBackupDir, DeviceIdHelper.MIRROR_FILE_NAME), expected);

        final CountingKeystore keystore = new CountingKeystore(expected);

        final String resolved = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals(expected, resolved);
        assertEquals(0, keystore.readCalls.get());
        assertEquals(0, keystore.saveCalls.get());
        assertEquals(0, prefs.editCalls.get());
        verify(context, never()).getSharedPreferences(anyString(), anyInt());
    }

    @Test
    public void coldStartAndWarmMirrorHitsRepairMissingLegacyAppUuid() throws Exception {
        final File noBackupDir = tempFolder.newFolder("nobackup-repair-legacy");
        final Context context = mockContextWithNoBackupDir(noBackupDir);
        final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        final String expected = "abcdef01-2345-6789-abcd-ef0123456789";
        writeText(new File(noBackupDir, DeviceIdHelper.MIRROR_FILE_NAME), expected);

        final CountingKeystore keystore = new CountingKeystore(expected);

        // Cold-start mirror file hit with empty legacyPrefs repairs appUUID asynchronously without hitting Keystore.
        final String coldResolved = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals(expected, coldResolved);
        assertEquals(0, keystore.readCalls.get());
        assertEquals(0, keystore.saveCalls.get());
        assertEquals(expected, prefs.getString(DeviceIdHelper.LEGACY_PREFS_KEY, null));
        assertEquals(1, prefs.applyCalls.get());
        assertEquals(0, prefs.commitCalls.get());
        verify(context, never()).getSharedPreferences(anyString(), anyInt());

        // Subsequent warm RAM hit when appUUID already matches performs zero edits.
        final String warmNoop = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);
        assertEquals(expected, warmNoop);
        assertEquals(1, prefs.editCalls.get());

        // If legacyPrefs is cleared in-process, the warm RAM cache fast path also repairs appUUID asynchronously.
        prefs.edit().clear().commit();
        final int appliesBeforeRepair = prefs.applyCalls.get();
        final int commitsBeforeRepair = prefs.commitCalls.get();

        final String warmRepaired = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals(expected, warmRepaired);
        assertEquals(0, keystore.readCalls.get());
        assertEquals(0, keystore.saveCalls.get());
        assertEquals(expected, prefs.getString(DeviceIdHelper.LEGACY_PREFS_KEY, null));
        assertEquals(appliesBeforeRepair + 1, prefs.applyCalls.get());
        assertEquals(commitsBeforeRepair, prefs.commitCalls.get());
    }

    @Test
    public void freshInstallSavesToKeystoreWritesNoBackupMirrorAndSkipsKeystoreOnNextColdStart() throws Exception {
        final File noBackupDir = tempFolder.newFolder("nobackup-fresh");
        final Context context = mockContextWithNoBackupDir(noBackupDir);
        final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        final CountingKeystore keystore = new CountingKeystore(null);

        final String firstId = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertNotNull(firstId);
        assertEquals(firstId.toLowerCase(Locale.ROOT), firstId);
        assertEquals(1, keystore.readCalls.get());
        assertEquals(1, keystore.saveCalls.get());
        assertEquals(firstId, keystore.storedValue);
        final File mirrorFile = new File(noBackupDir, DeviceIdHelper.MIRROR_FILE_NAME);
        assertTrue(mirrorFile.isFile());
        assertEquals(firstId, prefs.getString(DeviceIdHelper.LEGACY_PREFS_KEY, null));
        assertFalse(prefs.contains("appUUIDKeystoreSynced"));
        assertEquals(1, prefs.applyCalls.get());
        assertEquals(0, prefs.commitCalls.get());

        // Simulate a cold start in a fresh process: in-memory cache cleared, no-backup mirror present on disk.
        DeviceIdHelper.resetPersistenceStateForTesting();
        final int editsBeforeColdStart = prefs.editCalls.get();

        final String secondId = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals(firstId, secondId);
        assertEquals(1, keystore.readCalls.get());
        assertEquals(1, keystore.saveCalls.get());
        assertEquals(editsBeforeColdStart, prefs.editCalls.get());
        verify(context, never()).getSharedPreferences(anyString(), anyInt());
    }

    @Test
    public void reinstallWithEmptyNoBackupDirRestoresKeystoreIdAndRecreatesMirror() throws Exception {
        final File noBackupDir = tempFolder.newFolder("nobackup-reinstall");
        final Context context = mockContextWithNoBackupDir(noBackupDir);
        final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        final CountingKeystore keystore = new CountingKeystore("ABCDEF01-2345-6789-ABCD-EF0123456789");

        final String restored = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals("abcdef01-2345-6789-abcd-ef0123456789", restored);
        assertEquals(1, keystore.readCalls.get());
        assertEquals(0, keystore.saveCalls.get());
        assertTrue(new File(noBackupDir, DeviceIdHelper.MIRROR_FILE_NAME).isFile());
        assertEquals(1, prefs.applyCalls.get());
        assertEquals(0, prefs.commitCalls.get());

        // Simulate subsequent cold start: Keystore must not be touched again.
        DeviceIdHelper.resetPersistenceStateForTesting();
        final String coldStartId = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals("abcdef01-2345-6789-abcd-ef0123456789", coldStartId);
        assertEquals(1, keystore.readCalls.get());
        assertEquals(0, keystore.saveCalls.get());
        verify(context, never()).getSharedPreferences(anyString(), anyInt());
    }

    @Test
    public void autoBackupRestoreWithoutNoBackupDirRePopulatesKeystoreAndCreatesMirror() throws Exception {
        final File noBackupDir = tempFolder.newFolder("nobackup-restore");
        final Context context = mockContextWithNoBackupDir(noBackupDir);
        final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        // Auto Backup restored legacyPrefs appUUID, while noBackupFilesDir and Keystore were wiped.
        prefs.putRaw(DeviceIdHelper.LEGACY_PREFS_KEY, "RESTORED-UUID-1234");
        final CountingKeystore keystore = new CountingKeystore(null);

        final String migrated = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals("restored-uuid-1234", migrated);
        assertEquals(1, keystore.readCalls.get());
        assertEquals(1, keystore.saveCalls.get());
        assertEquals("restored-uuid-1234", keystore.storedValue);
        assertTrue(new File(noBackupDir, DeviceIdHelper.MIRROR_FILE_NAME).isFile());

        DeviceIdHelper.resetPersistenceStateForTesting();
        assertEquals("restored-uuid-1234", DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore));
        assertEquals(1, keystore.readCalls.get());
        assertEquals(1, keystore.saveCalls.get());
    }

    @Test
    public void corruptedEmptyOrOversizedMirrorFileFallsBackSafelyToKeystoreAndRepairs() throws Exception {
        final String realKeystoreId = "11223344-5566-7788-99aa-bbccddeeff00";
        final String oversized = "a".repeat(300);
        final String[] corruptedPayloads = new String[] { "", "   ", "UPPER-CASE-UUID", "  padded-id  ", oversized };

        for (int i = 0; i < corruptedPayloads.length; i++) {
            DeviceIdHelper.resetPersistenceStateForTesting();
            final File noBackupDir = tempFolder.newFolder("nobackup-corrupt-" + i);
            final Context context = mockContextWithNoBackupDir(noBackupDir);
            final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
            writeText(new File(noBackupDir, DeviceIdHelper.MIRROR_FILE_NAME), corruptedPayloads[i]);
            final CountingKeystore keystore = new CountingKeystore(realKeystoreId);

            final String repaired = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

            assertEquals(realKeystoreId, repaired);
            assertEquals(1, keystore.readCalls.get());

            // Next cold start uses the repaired no-backup mirror and skips Keystore.
            DeviceIdHelper.resetPersistenceStateForTesting();
            assertEquals(realKeystoreId, DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore));
            assertEquals(1, keystore.readCalls.get());
        }

        // Directory at mirror file path also falls back cleanly without crashing.
        DeviceIdHelper.resetPersistenceStateForTesting();
        final File dirNoBackup = tempFolder.newFolder("nobackup-dir-collision");
        assertTrue(new File(dirNoBackup, DeviceIdHelper.MIRROR_FILE_NAME).mkdir());
        final Context dirContext = mockContextWithNoBackupDir(dirNoBackup);
        final CountingKeystore dirKeystore = new CountingKeystore(realKeystoreId);
        assertEquals(realKeystoreId, DeviceIdHelper.getOrCreateDeviceId(dirContext, new InMemorySharedPreferences(), dirKeystore));
        assertEquals(1, dirKeystore.readCalls.get());
    }

    @Test
    public void keystoreUnavailableClearsStaleNoBackupMirrorAndRecoversWhenKeystoreReturns() throws Exception {
        final File noBackupDir = tempFolder.newFolder("nobackup-unavailable");
        final Context context = mockContextWithNoBackupDir(noBackupDir);
        final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        final File mirrorFile = new File(noBackupDir, DeviceIdHelper.MIRROR_FILE_NAME);
        // Stale corrupted mirror file must be removed when Keystore is unavailable.
        writeText(mirrorFile, "   ");

        final CountingKeystore keystore = new CountingKeystore(null);
        keystore.failSave = true;

        final String fallbackId = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertNotNull(fallbackId);
        assertFalse(fallbackId.isEmpty());
        assertEquals(1, keystore.readCalls.get());
        assertEquals(1, keystore.saveCalls.get());
        assertEquals(fallbackId, prefs.getString(DeviceIdHelper.LEGACY_PREFS_KEY, null));
        assertFalse(mirrorFile.exists());
        assertEquals(1, prefs.commitCalls.get());

        // Next launch: Keystore is healthy again -> saves fallback ID and writes no-backup mirror.
        DeviceIdHelper.resetPersistenceStateForTesting();
        keystore.failSave = false;

        final String recoveredId = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals(fallbackId, recoveredId);
        assertEquals(2, keystore.readCalls.get());
        assertEquals(2, keystore.saveCalls.get());
        assertEquals(fallbackId, keystore.storedValue);
        assertTrue(mirrorFile.isFile());

        // Subsequent cold start skips Keystore completely.
        DeviceIdHelper.resetPersistenceStateForTesting();
        assertEquals(fallbackId, DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore));
        assertEquals(2, keystore.readCalls.get());
        assertEquals(2, keystore.saveCalls.get());
    }

    @Test
    public void concurrentAccessReturnsSingleConsistentIdAndHitsKeystoreOnce() throws Exception {
        final File noBackupDir = tempFolder.newFolder("nobackup-concurrent");
        final Context context = mockContextWithNoBackupDir(noBackupDir);
        final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        final CountingKeystore keystore = new CountingKeystore(null);

        final int threads = 8;
        final ExecutorService executor = Executors.newFixedThreadPool(threads);
        final CountDownLatch ready = new CountDownLatch(threads);
        final CountDownLatch start = new CountDownLatch(1);
        final List<Callable<String>> tasks = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            tasks.add(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);
            });
        }

        try {
            final List<Future<String>> futures = new ArrayList<>();
            for (Callable<String> task : tasks) {
                futures.add(executor.submit(task));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            final Set<String> observed = new HashSet<>();
            for (Future<String> future : futures) {
                observed.add(future.get(5, TimeUnit.SECONDS));
            }

            assertEquals(1, observed.size());
            assertEquals(1, keystore.readCalls.get());
            assertEquals(1, keystore.saveCalls.get());
            assertTrue(new File(noBackupDir, DeviceIdHelper.MIRROR_FILE_NAME).isFile());
        } finally {
            executor.shutdownNow();
        }
    }

    private static final class CountingKeystore implements DeviceIdHelper.KeystoreStorage {

        final AtomicInteger readCalls = new AtomicInteger();
        final AtomicInteger saveCalls = new AtomicInteger();
        volatile String storedValue;
        volatile boolean failSave = false;

        CountingKeystore(String initialValue) {
            this.storedValue = initialValue;
        }

        @Override
        public String read(Context context) {
            readCalls.incrementAndGet();
            return storedValue;
        }

        @Override
        public void save(Context context, String deviceId) throws Exception {
            saveCalls.incrementAndGet();
            if (failSave) {
                throw new IOException("simulated keystore write failure");
            }
            storedValue = deviceId;
        }
    }

    private static final class InMemorySharedPreferences implements SharedPreferences {

        private final Map<String, Object> values = new HashMap<>();
        final AtomicInteger editCalls = new AtomicInteger();
        final AtomicInteger applyCalls = new AtomicInteger();
        final AtomicInteger commitCalls = new AtomicInteger();

        synchronized void putRaw(String key, Object value) {
            values.put(key, value);
        }

        @Override
        public synchronized Map<String, ?> getAll() {
            return new HashMap<>(values);
        }

        @Override
        public synchronized String getString(String key, String defValue) {
            Object value = values.get(key);
            if (value == null) {
                return defValue;
            }
            return (String) value;
        }

        @Override
        @SuppressWarnings("unchecked")
        public synchronized Set<String> getStringSet(String key, Set<String> defValues) {
            Object value = values.get(key);
            return value == null ? defValues : (Set<String>) value;
        }

        @Override
        public synchronized int getInt(String key, int defValue) {
            Object value = values.get(key);
            return value == null ? defValue : (Integer) value;
        }

        @Override
        public synchronized long getLong(String key, long defValue) {
            Object value = values.get(key);
            return value == null ? defValue : (Long) value;
        }

        @Override
        public synchronized float getFloat(String key, float defValue) {
            Object value = values.get(key);
            return value == null ? defValue : (Float) value;
        }

        @Override
        public synchronized boolean getBoolean(String key, boolean defValue) {
            Object value = values.get(key);
            if (value == null) {
                return defValue;
            }
            return (Boolean) value;
        }

        @Override
        public synchronized boolean contains(String key) {
            return values.containsKey(key);
        }

        @Override
        public Editor edit() {
            editCalls.incrementAndGet();
            return new InMemoryEditor();
        }

        @Override
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}

        @Override
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}

        private final class InMemoryEditor implements Editor {

            private final Map<String, Object> staged = new HashMap<>();
            private final Set<String> removals = new HashSet<>();
            private boolean clearAll = false;

            @Override
            public Editor putString(String key, String value) {
                staged.put(key, value);
                removals.remove(key);
                return this;
            }

            @Override
            public Editor putStringSet(String key, Set<String> valuesSet) {
                staged.put(key, valuesSet == null ? null : Collections.unmodifiableSet(new HashSet<>(valuesSet)));
                removals.remove(key);
                return this;
            }

            @Override
            public Editor putInt(String key, int value) {
                staged.put(key, value);
                removals.remove(key);
                return this;
            }

            @Override
            public Editor putLong(String key, long value) {
                staged.put(key, value);
                removals.remove(key);
                return this;
            }

            @Override
            public Editor putFloat(String key, float value) {
                staged.put(key, value);
                removals.remove(key);
                return this;
            }

            @Override
            public Editor putBoolean(String key, boolean value) {
                staged.put(key, value);
                removals.remove(key);
                return this;
            }

            @Override
            public Editor remove(String key) {
                removals.add(key);
                staged.remove(key);
                return this;
            }

            @Override
            public Editor clear() {
                clearAll = true;
                staged.clear();
                removals.clear();
                return this;
            }

            private void flush() {
                synchronized (InMemorySharedPreferences.this) {
                    if (clearAll) {
                        values.clear();
                    }
                    for (String key : removals) {
                        values.remove(key);
                    }
                    for (Map.Entry<String, Object> entry : staged.entrySet()) {
                        if (entry.getValue() == null) {
                            values.remove(entry.getKey());
                        } else {
                            values.put(entry.getKey(), entry.getValue());
                        }
                    }
                }
            }

            @Override
            public boolean commit() {
                commitCalls.incrementAndGet();
                flush();
                return true;
            }

            @Override
            public void apply() {
                applyCalls.incrementAndGet();
                flush();
            }
        }
    }
}
