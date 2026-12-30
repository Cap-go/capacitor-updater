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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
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
import org.junit.Test;

public class DeviceIdColdStartCacheTest {

    @Before
    public void setUp() {
        DeviceIdHelper.resetPersistenceStateForTesting();
    }

    @After
    public void tearDown() {
        DeviceIdHelper.resetPersistenceStateForTesting();
    }

    @Test
    public void coldStartHitSkipsKeystoreAndSecondPrefsOpen() {
        final Context context = mock(Context.class);
        final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        final String expected = "abcdef01-2345-6789-abcd-ef0123456789";
        prefs.putRaw(DeviceIdHelper.LEGACY_PREFS_KEY, expected);
        prefs.putRaw(DeviceIdHelper.KEYSTORE_SYNCED_PREFS_KEY, true);

        final CountingKeystore keystore = new CountingKeystore(expected);

        final String resolved = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals(expected, resolved);
        assertEquals(0, keystore.readCalls.get());
        assertEquals(0, keystore.saveCalls.get());
        assertEquals(0, prefs.editCalls.get());
        verifyNoInteractions(context);
    }

    @Test
    public void freshInstallSavesToKeystoreMirrorsAsyncAndSkipsKeystoreOnNextColdStart() {
        final Context context = mock(Context.class);
        final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        final CountingKeystore keystore = new CountingKeystore(null);

        final String firstId = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertNotNull(firstId);
        assertEquals(firstId.toLowerCase(Locale.ROOT), firstId);
        assertEquals(1, keystore.readCalls.get());
        assertEquals(1, keystore.saveCalls.get());
        assertEquals(firstId, keystore.storedValue);
        assertEquals(firstId, prefs.getString(DeviceIdHelper.LEGACY_PREFS_KEY, null));
        assertTrue(prefs.getBoolean(DeviceIdHelper.KEYSTORE_SYNCED_PREFS_KEY, false));
        assertEquals(1, prefs.applyCalls.get());
        assertEquals(0, prefs.commitCalls.get());

        // Simulate a cold start in a fresh process: in-memory cache cleared, legacyPrefs loaded from disk.
        DeviceIdHelper.resetPersistenceStateForTesting();
        final int editsBeforeColdStart = prefs.editCalls.get();

        final String secondId = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals(firstId, secondId);
        assertEquals(1, keystore.readCalls.get());
        assertEquals(1, keystore.saveCalls.get());
        assertEquals(editsBeforeColdStart, prefs.editCalls.get());
        verifyNoInteractions(context);
    }

    @Test
    public void reinstallWithEmptyPrefsRestoresKeystoreIdAndMirrorsForSubsequentColdStarts() {
        final Context context = mock(Context.class);
        final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        final CountingKeystore keystore = new CountingKeystore("ABCDEF01-2345-6789-ABCD-EF0123456789");

        final String restored = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals("abcdef01-2345-6789-abcd-ef0123456789", restored);
        assertEquals(1, keystore.readCalls.get());
        assertEquals(0, keystore.saveCalls.get());
        assertEquals("abcdef01-2345-6789-abcd-ef0123456789", prefs.getString(DeviceIdHelper.LEGACY_PREFS_KEY, null));
        assertTrue(prefs.getBoolean(DeviceIdHelper.KEYSTORE_SYNCED_PREFS_KEY, false));
        assertEquals(1, prefs.applyCalls.get());
        assertEquals(0, prefs.commitCalls.get());

        // Simulate subsequent cold start: Keystore must not be touched again.
        DeviceIdHelper.resetPersistenceStateForTesting();
        final String coldStartId = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals("abcdef01-2345-6789-abcd-ef0123456789", coldStartId);
        assertEquals(1, keystore.readCalls.get());
        assertEquals(0, keystore.saveCalls.get());
        verifyNoInteractions(context);
    }

    @Test
    public void upgradeFromLegacyPrefsWithoutSyncedFlagMigratesToKeystoreOnce() {
        final Context context = mock(Context.class);
        final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        prefs.putRaw(DeviceIdHelper.LEGACY_PREFS_KEY, "LEGACY-UUID-1234");
        final CountingKeystore keystore = new CountingKeystore(null);

        final String migrated = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals("legacy-uuid-1234", migrated);
        assertEquals(1, keystore.readCalls.get());
        assertEquals(1, keystore.saveCalls.get());
        assertEquals("legacy-uuid-1234", keystore.storedValue);
        assertTrue(prefs.getBoolean(DeviceIdHelper.KEYSTORE_SYNCED_PREFS_KEY, false));
        assertEquals(1, prefs.applyCalls.get());
        assertEquals(0, prefs.commitCalls.get());

        DeviceIdHelper.resetPersistenceStateForTesting();
        assertEquals("legacy-uuid-1234", DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore));
        assertEquals(1, keystore.readCalls.get());
        assertEquals(1, keystore.saveCalls.get());
    }

    @Test
    public void corruptedOrEmptyMirrorFallsBackSafelyToKeystoreAndRepairs() {
        final Context context = mock(Context.class);
        final String realKeystoreId = "11223344-5566-7788-99aa-bbccddeeff00";
        final Object[] corruptedValues = new Object[] { null, "", "   ", "UPPER-CASE-UUID", "  padded-id  ", 42 };

        for (Object corrupted : corruptedValues) {
            DeviceIdHelper.resetPersistenceStateForTesting();
            final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
            prefs.putRaw(DeviceIdHelper.KEYSTORE_SYNCED_PREFS_KEY, true);
            if (corrupted != null) {
                prefs.putRaw(DeviceIdHelper.LEGACY_PREFS_KEY, corrupted);
            }
            final CountingKeystore keystore = new CountingKeystore(realKeystoreId);

            final String repaired = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

            assertEquals(realKeystoreId, repaired);
            assertEquals(1, keystore.readCalls.get());
            assertEquals(realKeystoreId, prefs.getString(DeviceIdHelper.LEGACY_PREFS_KEY, null));
            assertTrue(prefs.getBoolean(DeviceIdHelper.KEYSTORE_SYNCED_PREFS_KEY, false));

            // Next cold start uses the repaired mirror and skips Keystore.
            DeviceIdHelper.resetPersistenceStateForTesting();
            assertEquals(realKeystoreId, DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore));
            assertEquals(1, keystore.readCalls.get());
        }

        // Corrupted non-boolean synced flag also falls back cleanly and repairs.
        DeviceIdHelper.resetPersistenceStateForTesting();
        final InMemorySharedPreferences badFlagPrefs = new InMemorySharedPreferences();
        badFlagPrefs.putRaw(DeviceIdHelper.KEYSTORE_SYNCED_PREFS_KEY, "not-a-boolean");
        badFlagPrefs.putRaw(DeviceIdHelper.LEGACY_PREFS_KEY, realKeystoreId);
        final CountingKeystore keystore = new CountingKeystore(realKeystoreId);

        assertEquals(realKeystoreId, DeviceIdHelper.getOrCreateDeviceId(context, badFlagPrefs, keystore));
        assertEquals(1, keystore.readCalls.get());
        assertTrue(badFlagPrefs.getBoolean(DeviceIdHelper.KEYSTORE_SYNCED_PREFS_KEY, false));
    }

    @Test
    public void keystoreUnavailableClearsStaleSyncedFlagAndRecoversWhenKeystoreReturns() {
        final Context context = mock(Context.class);
        final InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        // Stale synced flag with empty value must be cleared when Keystore is unavailable.
        prefs.putRaw(DeviceIdHelper.KEYSTORE_SYNCED_PREFS_KEY, true);
        prefs.putRaw(DeviceIdHelper.LEGACY_PREFS_KEY, "");

        final CountingKeystore keystore = new CountingKeystore(null);
        keystore.failSave = true;

        final String fallbackId = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertNotNull(fallbackId);
        assertFalse(fallbackId.isEmpty());
        assertEquals(1, keystore.readCalls.get());
        assertEquals(1, keystore.saveCalls.get());
        assertEquals(fallbackId, prefs.getString(DeviceIdHelper.LEGACY_PREFS_KEY, null));
        assertFalse(prefs.getBoolean(DeviceIdHelper.KEYSTORE_SYNCED_PREFS_KEY, false));
        assertEquals(1, prefs.commitCalls.get());

        // Next launch: Keystore is healthy again -> saves fallback ID and sets synced flag.
        DeviceIdHelper.resetPersistenceStateForTesting();
        keystore.failSave = false;

        final String recoveredId = DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore);

        assertEquals(fallbackId, recoveredId);
        assertEquals(2, keystore.readCalls.get());
        assertEquals(2, keystore.saveCalls.get());
        assertEquals(fallbackId, keystore.storedValue);
        assertTrue(prefs.getBoolean(DeviceIdHelper.KEYSTORE_SYNCED_PREFS_KEY, false));

        // Subsequent cold start skips Keystore completely.
        DeviceIdHelper.resetPersistenceStateForTesting();
        assertEquals(fallbackId, DeviceIdHelper.getOrCreateDeviceId(context, prefs, keystore));
        assertEquals(2, keystore.readCalls.get());
        assertEquals(2, keystore.saveCalls.get());
    }

    @Test
    public void concurrentAccessReturnsSingleConsistentIdAndHitsKeystoreOnce() throws Exception {
        final Context context = mock(Context.class);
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
