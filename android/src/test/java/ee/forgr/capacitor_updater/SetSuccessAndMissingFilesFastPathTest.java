package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import java.io.File;
import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Verifies Fix 1 (setSuccess dirty-checking & atomic commit batching) and
 * Fix 2 (getMissingBundleFiles snapshot/canonicalization/checksum-reuse fast path).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class SetSuccessAndMissingFilesFastPathTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private CountingSharedPreferences countingPrefs;
    private CapgoUpdater updater;

    private static final class CountingSharedPreferences implements SharedPreferences {

        private final SharedPreferences delegate;
        final AtomicInteger editCalls = new AtomicInteger();
        final AtomicInteger commitCalls = new AtomicInteger();
        final AtomicBoolean failNextCommit = new AtomicBoolean();
        final AtomicInteger remainingFailedCommits = new AtomicInteger();
        // Durable snapshot: only successful commits reach "disk"; a failed commit changes memory alone (AOSP).
        private volatile Map<String, ?> durable;

        CountingSharedPreferences(final SharedPreferences delegate) {
            this.delegate = delegate;
            this.durable = new HashMap<>(delegate.getAll());
        }

        Object durableValue(final String key) {
            return durable.get(key);
        }

        void resetCounters() {
            editCalls.set(0);
            commitCalls.set(0);
        }

        @Override
        public Map<String, ?> getAll() {
            return delegate.getAll();
        }

        @Override
        public String getString(final String key, final String defValue) {
            return delegate.getString(key, defValue);
        }

        @Override
        public Set<String> getStringSet(final String key, final Set<String> defValues) {
            return delegate.getStringSet(key, defValues);
        }

        @Override
        public int getInt(final String key, final int defValue) {
            return delegate.getInt(key, defValue);
        }

        @Override
        public long getLong(final String key, final long defValue) {
            return delegate.getLong(key, defValue);
        }

        @Override
        public float getFloat(final String key, final float defValue) {
            return delegate.getFloat(key, defValue);
        }

        @Override
        public boolean getBoolean(final String key, final boolean defValue) {
            return delegate.getBoolean(key, defValue);
        }

        @Override
        public boolean contains(final String key) {
            return delegate.contains(key);
        }

        @Override
        public Editor edit() {
            editCalls.incrementAndGet();
            final Editor inner = delegate.edit();
            return new Editor() {
                @Override
                public Editor putString(final String key, final String value) {
                    inner.putString(key, value);
                    return this;
                }

                @Override
                public Editor putStringSet(final String key, final Set<String> values) {
                    inner.putStringSet(key, values);
                    return this;
                }

                @Override
                public Editor putInt(final String key, final int value) {
                    inner.putInt(key, value);
                    return this;
                }

                @Override
                public Editor putLong(final String key, final long value) {
                    inner.putLong(key, value);
                    return this;
                }

                @Override
                public Editor putFloat(final String key, final float value) {
                    inner.putFloat(key, value);
                    return this;
                }

                @Override
                public Editor putBoolean(final String key, final boolean value) {
                    inner.putBoolean(key, value);
                    return this;
                }

                @Override
                public Editor remove(final String key) {
                    inner.remove(key);
                    return this;
                }

                @Override
                public Editor clear() {
                    inner.clear();
                    return this;
                }

                @Override
                public boolean commit() {
                    commitCalls.incrementAndGet();
                    // Mirror AOSP SharedPreferencesImpl: apply writes to memory before reporting disk commit result.
                    final boolean committed = inner.commit();
                    if (failNextCommit.getAndSet(false)) {
                        return false;
                    }
                    if (remainingFailedCommits.get() > 0) {
                        remainingFailedCommits.decrementAndGet();
                        return false;
                    }
                    if (committed) {
                        durable = new HashMap<>(delegate.getAll());
                    }
                    return committed;
                }

                @Override
                public void apply() {
                    inner.apply();
                }
            };
        }

        @Override
        public void registerOnSharedPreferenceChangeListener(final OnSharedPreferenceChangeListener listener) {
            delegate.registerOnSharedPreferenceChangeListener(listener);
        }

        @Override
        public void unregisterOnSharedPreferenceChangeListener(final OnSharedPreferenceChangeListener listener) {
            delegate.unregisterOnSharedPreferenceChangeListener(listener);
        }
    }

    @Before
    public void setUp() {
        final SharedPreferences raw = RuntimeEnvironment.getApplication().getSharedPreferences(
            "set-success-fastpath-test",
            Context.MODE_PRIVATE
        );
        raw.edit().clear().commit();
        countingPrefs = new CountingSharedPreferences(raw);
        updater = new CapgoUpdater(mock(Logger.class));
        updater.CAP_SERVER_PATH = "serverBasePath";
        updater.prefs = countingPrefs;
        updater.editor = countingPrefs.edit();
        updater.documentsDir = temporary.getRoot();
        countingPrefs.resetCounters();
    }

    @After
    public void tearDown() {
        if (updater != null) {
            updater.shutdown(false);
        }
    }

    private static String sha256(final String text) throws Exception {
        final MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(text.getBytes(StandardCharsets.UTF_8));
        return CryptoCipher.digestToHex(md);
    }

    private static JSONObject manifestEntry(final String fileName, final String fileHash) throws Exception {
        final JSONObject obj = new JSONObject();
        obj.put("file_name", fileName);
        obj.put("file_hash", fileHash);
        return obj;
    }

    private static Set<String> missingNames(final JSONArray missing) throws Exception {
        final Set<String> names = new HashSet<>();
        for (int i = 0; i < missing.length(); i++) {
            names.add(missing.getJSONObject(i).getString("file_name"));
        }
        return names;
    }

    @Test
    public void setSuccessSteadyStateTriggersZeroCommits() {
        final String bundleId = "steady0001";
        final BundleInfo steady = new BundleInfo(bundleId, "1.2.3", BundleStatus.SUCCESS, new Date(), "abc");
        countingPrefs
            .edit()
            .putString(bundleId + "_info", steady.toString())
            .putString("pastVersion", bundleId)
            .commit();
        countingPrefs.resetCounters();

        updater.setSuccess(steady, false);
        updater.setSuccess(steady, true);

        assertEquals("Steady-state OTA setSuccess must issue 0 commits", 0, countingPrefs.commitCalls.get());
        assertEquals("Steady-state OTA setSuccess must not open an editor", 0, countingPrefs.editCalls.get());
        assertEquals(BundleStatus.SUCCESS, updater.getBundleInfo(bundleId).getStatus());
        assertEquals(bundleId, updater.getFallbackBundle().getId());

        // Builtin steady-state once pastVersion is already "builtin" must also perform 0 commits.
        final BundleInfo builtin = new BundleInfo(BundleInfo.ID_BUILTIN, "1.0.0", BundleStatus.SUCCESS, "", "");
        countingPrefs.edit().putString("pastVersion", BundleInfo.ID_BUILTIN).commit();
        countingPrefs.resetCounters();

        updater.setSuccess(builtin, false);
        assertEquals("Steady-state builtin setSuccess must issue 0 commits", 0, countingPrefs.commitCalls.get());
        assertEquals(0, countingPrefs.editCalls.get());
    }

    @Test
    public void setSuccessFirstBootTransitionBatchesIntoOneAtomicCommit() {
        final String bundleId = "firstBoot1";
        final String version = "2.0.0";
        final BundleInfo pending = new BundleInfo(bundleId, version, BundleStatus.PENDING, new Date(), "def");
        countingPrefs
            .edit()
            .putString(bundleId + "_info", pending.toString())
            .putString(bundleId + "_download_generation", "gen-1")
            .putInt("capgo_incomplete_retry_count_" + version, 2)
            .putBoolean("capgo_incomplete_retry_reserved_" + version, true)
            .putString("capgo_incomplete_retry_charge_attempt_" + version, bundleId)
            .putBoolean("capgo_integrity_blocked_version_" + version, true)
            .putBoolean("capgo_interrupted_download_bundle_" + bundleId, true)
            .putString("pastVersion", BundleInfo.ID_BUILTIN)
            .commit();
        countingPrefs.resetCounters();

        updater.setSuccess(pending, false);

        assertEquals("First-boot transition must batch all dirty writes into 1 atomic commit", 1, countingPrefs.commitCalls.get());
        assertEquals(BundleStatus.SUCCESS, updater.getBundleInfo(bundleId).getStatus());
        assertEquals(bundleId, updater.getFallbackBundle().getId());
        assertFalse(countingPrefs.contains(bundleId + "_download_generation"));
        assertEquals(0, updater.incompleteDownloadRetryCount(version));
        assertFalse(updater.hasIncompleteDownloadRetryReservation(version));
        assertFalse(updater.hasPendingRetryCharge(version));
        assertFalse(updater.isIntegrityBlockedVersion(version));
        assertFalse(updater.isInterruptedDownloadBundle(bundleId));

        // Next steady-state boot on the same bundle performs 0 commits.
        countingPrefs.resetCounters();
        updater.setSuccess(updater.getBundleInfo(bundleId), false);
        assertEquals(0, countingPrefs.commitCalls.get());
    }

    @Test
    public void setSuccessAutoDeletePreviousDeletesOldBundleAndQueuesRetryOnFailure() throws Exception {
        final File versionsDir = temporary.newFolder("versions");
        final File oldDir = new File(versionsDir, "oldBundle1");
        final File newDir = new File(versionsDir, "newBundle2");
        assertTrue(oldDir.mkdirs());
        assertTrue(newDir.mkdirs());
        Files.writeString(new File(oldDir, "index.html").toPath(), "<html>old</html>");
        Files.writeString(new File(newDir, "index.html").toPath(), "<html>new</html>");

        final BundleInfo oldBundle = new BundleInfo("oldBundle1", "1.0.0", BundleStatus.SUCCESS, new Date(), "111");
        final BundleInfo newBundle = new BundleInfo("newBundle2", "2.0.0", BundleStatus.PENDING, new Date(), "222");
        countingPrefs
            .edit()
            .putString("oldBundle1_info", oldBundle.toString())
            .putString("newBundle2_info", newBundle.toString())
            .putString("pastVersion", "oldBundle1")
            .putString("serverBasePath", newDir.getCanonicalPath())
            .commit();

        final CountDownLatch deletedLatch = new CountDownLatch(1);
        final ExecutorService syncIo = Executors.newSingleThreadExecutor();
        try {
            final CapgoUpdater spied = spy(updater);
            final java.lang.reflect.Field ioField = CapgoUpdater.class.getDeclaredField("io");
            ioField.setAccessible(true);
            ioField.set(spied, syncIo);

            spied.setSuccess(newBundle, true);
            syncIo.submit(deletedLatch::countDown);
            assertTrue(deletedLatch.await(5, TimeUnit.SECONDS));

            assertEquals(BundleStatus.SUCCESS, spied.getBundleInfo("newBundle2").getStatus());
            assertEquals("newBundle2", spied.getFallbackBundle().getId());
            assertFalse("Previous bundle directory must be deleted", oldDir.exists());
            assertFalse("Previous bundle info must be removed", countingPrefs.contains("oldBundle1_info"));

            // Verify durable retry queue when persisting DELETING fails before fallback switch.
            final File oldDir2 = new File(versionsDir, "oldBundle3");
            assertTrue(oldDir2.mkdirs());
            Files.writeString(new File(oldDir2, "index.html").toPath(), "<html>old3</html>");
            final BundleInfo old3 = new BundleInfo("oldBundle3", "1.5.0", BundleStatus.SUCCESS, new Date(), "333");
            final BundleInfo cur4 = new BundleInfo("newBundle4", "2.5.0", BundleStatus.PENDING, new Date(), "444");
            countingPrefs
                .edit()
                .putString("oldBundle3_info", old3.toString())
                .putString("newBundle4_info", cur4.toString())
                .putString("pastVersion", "oldBundle3")
                .commit();
            final CapgoUpdater failingDeleteSpy = spy(updater);
            ioField.set(failingDeleteSpy, mock(ExecutorService.class));
            doAnswer((invocation) -> {
                final BundleInfo previous = invocation.getArgument(1);
                assertEquals(BundleStatus.DELETING, previous.getStatus());
                // A restart here must see the new success even though the fallback has not switched yet.
                assertEquals(BundleStatus.SUCCESS, BundleInfo.fromJSON(countingPrefs.getString("newBundle4_info", null)).getStatus());
                assertEquals("oldBundle3", countingPrefs.getString("pastVersion", null));
                return false;
            })
                .when(failingDeleteSpy)
                .saveBundleInfo(eq("oldBundle3"), any(BundleInfo.class));

            failingDeleteSpy.setSuccess(cur4, true);

            assertEquals(BundleStatus.SUCCESS, failingDeleteSpy.getBundleInfo("newBundle4").getStatus());
            assertEquals("newBundle4", failingDeleteSpy.getFallbackBundle().getId());
            assertTrue(
                "Failed DELETING persistence must enqueue durable pending delete",
                countingPrefs.getString("pendingDeleteIds", "").contains("oldBundle3")
            );
        } finally {
            syncIo.shutdownNow();
        }
    }

    @Test
    public void standaloneHelpersSkipCommitWhenClean() {
        updater.resetIncompleteDownloadRetryCount("9.0.0");
        updater.clearInterruptedDownloadBundle("absent001");
        assertEquals(0, countingPrefs.commitCalls.get());

        updater.incrementIncompleteDownloadRetryCount("9.0.0");
        updater.markInterruptedDownloadBundle("present01");
        countingPrefs.resetCounters();

        updater.resetIncompleteDownloadRetryCount("9.0.0");
        assertEquals(1, countingPrefs.commitCalls.get());
        updater.resetIncompleteDownloadRetryCount("9.0.0");
        assertEquals(1, countingPrefs.commitCalls.get());

        updater.clearInterruptedDownloadBundle("present01");
        assertEquals(2, countingPrefs.commitCalls.get());
        updater.clearInterruptedDownloadBundle("present01");
        assertEquals(2, countingPrefs.commitCalls.get());

        final BundleInfo info = new BundleInfo("save000001", "1.0.0", BundleStatus.SUCCESS, new Date(), "hash1");
        assertTrue(updater.saveBundleInfo("save000001", info));
        final int afterFirstSave = countingPrefs.commitCalls.get();
        assertTrue(updater.saveBundleInfo("save000001", info));
        assertEquals("Idempotent saveBundleInfo must skip redundant commit", afterFirstSave, countingPrefs.commitCalls.get());
        assertTrue(updater.saveBundleInfo("save000001", info.setStatus(BundleStatus.ERROR)));
        assertEquals(afterFirstSave + 1, countingPrefs.commitCalls.get());
    }

    @Test
    public void getMissingBundleFilesFastPathParityAndTraversalHardening() throws Exception {
        final File cacheRoot = temporary.newFolder("cache");
        final File cacheDownloads = new File(cacheRoot, "capgo_downloads");
        assertTrue(cacheDownloads.mkdirs());
        final File filesDir = temporary.newFolder("files");
        final File currentBundle = new File(filesDir, "versions/curBundle1");
        assertTrue(currentBundle.mkdirs());
        final File outsideFile = temporary.newFile("outside_secret.txt");
        final String secretContent = "TOP_SECRET_OUTSIDE";
        Files.writeString(outsideFile.toPath(), secretContent);
        final String secretHash = sha256(secretContent);

        // 1. Cache fixtures: plain, .br stripped, .br legacy, empty SHA-256, empty mismatch, directory trap.
        final String plainHash = sha256("plain-body");
        Files.writeString(new File(cacheDownloads, plainHash + "_plain.js").toPath(), "plain-body");
        final String brHash = sha256("br-body");
        Files.writeString(new File(cacheDownloads, brHash + "_chunk.js").toPath(), "br-body");
        final String legacyBrHash = sha256("legacy-br");
        Files.writeString(new File(cacheDownloads, legacyBrHash + "_legacy.js.br").toPath(), "legacy-br");
        Files.write(new File(cacheDownloads, CapgoUpdater.EMPTY_SHA256 + "_empty.js").toPath(), new byte[0]);
        final String nonEmptyHash = sha256("not-empty");
        Files.write(new File(cacheDownloads, nonEmptyHash + "_bad_empty.js").toPath(), new byte[0]);
        final String dirTrapHash = sha256("dir-trap");
        assertTrue(new File(cacheDownloads, dirTrapHash + "_dirtrap.js").mkdirs());

        // 2. Current bundle fixtures: root file, nested files sharing parent dir, hash mismatch, symlinks (leaf & parent).
        final String curRootHash = sha256("cur-root");
        Files.writeString(new File(currentBundle, "index.html").toPath(), "cur-root");
        final File curSub = new File(currentBundle, "assets/js");
        assertTrue(curSub.mkdirs());
        final String curSub1Hash = sha256("cur-sub-1");
        final String curSub2Hash = sha256("cur-sub-2");
        Files.writeString(new File(curSub, "a.js").toPath(), "cur-sub-1");
        Files.writeString(new File(curSub, "b.js").toPath(), "cur-sub-2");
        Files.writeString(new File(curSub, "tampered.js").toPath(), "wrong-bytes");
        // Leaf symlink inside currentBundle (must be rejected even when target stays inside currentBundle!).
        Files.createSymbolicLink(new File(curSub, "inroot_link.js").toPath(), new File(curSub, "a.js").toPath());
        // Escaping leaf symlink in currentBundle.
        Files.createSymbolicLink(new File(currentBundle, "escape_leaf.js").toPath(), outsideFile.toPath());
        // Escaping parent directory symlink in currentBundle.
        Files.createSymbolicLink(new File(currentBundle, "escape_dir").toPath(), outsideFile.getParentFile().toPath());

        final AssetManager assets = mock(AssetManager.class);
        when(assets.open(anyString())).thenThrow(new FileNotFoundException("no asset"));
        final Activity ctx = mock(Activity.class);
        when(ctx.getCacheDir()).thenReturn(cacheRoot);
        when(ctx.getFilesDir()).thenReturn(filesDir);
        when(ctx.getAssets()).thenReturn(assets);

        updater.activity = ctx;
        updater.documentsDir = filesDir;
        countingPrefs.edit().putString("serverBasePath", currentBundle.getCanonicalPath()).commit();

        // Phase A: filesDir/public does NOT exist.
        final String publicOnlyHash = sha256("public-only");
        final JSONArray manifest = new JSONArray()
            .put(manifestEntry("plain.js", plainHash))
            .put(manifestEntry("sub/chunk.js.br", brHash))
            .put(manifestEntry("sub/legacy.js.br", legacyBrHash))
            .put(manifestEntry("empty.js", CapgoUpdater.EMPTY_SHA256))
            .put(manifestEntry("bad_empty.js", nonEmptyHash))
            .put(manifestEntry("dirtrap.js", dirTrapHash))
            .put(manifestEntry("index.html", curRootHash))
            .put(manifestEntry("assets/js/a.js.br", curSub1Hash))
            .put(manifestEntry("assets/js/b.js", curSub2Hash))
            .put(manifestEntry("./assets/js/a.js", curSub1Hash))
            .put(manifestEntry("assets/js/tampered.js", curSub1Hash))
            .put(manifestEntry("assets/js/inroot_link.js", curSub1Hash))
            .put(manifestEntry("escape_leaf.js", secretHash))
            .put(manifestEntry("escape_dir/outside_secret.txt", secretHash))
            .put(manifestEntry("pub/only.js", publicOnlyHash))
            .put(manifestEntry("pub/inroot_pub_link.js", publicOnlyHash))
            .put(manifestEntry("pub/escape_pub_link.js", secretHash))
            .put(manifestEntry("pub/escape_pub_dir/outside_secret.txt", secretHash))
            .put(manifestEntry("../outside_secret.txt", secretHash))
            .put(manifestEntry("assets/../../outside_secret.txt", secretHash))
            .put(manifestEntry("/etc/passwd", secretHash))
            .put(manifestEntry("assets\\a.js", curSub1Hash))
            .put(manifestEntry("assets/a\0.js", curSub1Hash))
            .put(manifestEntry(".", curRootHash))
            .put(manifestEntry(".br", curRootHash));

        final Set<String> missingWithoutPublic = missingNames(updater.getMissingBundleFiles(manifest, ""));
        // Reused without publicDir: plain, chunk.br, legacy.br, empty, index.html, a.js.br, b.js -> 7 reused, 18 missing.
        assertFalse(missingWithoutPublic.contains("plain.js"));
        assertFalse(missingWithoutPublic.contains("sub/chunk.js.br"));
        assertFalse(missingWithoutPublic.contains("sub/legacy.js.br"));
        assertFalse(missingWithoutPublic.contains("empty.js"));
        assertFalse(missingWithoutPublic.contains("index.html"));
        assertFalse(missingWithoutPublic.contains("assets/js/a.js.br"));
        assertFalse(missingWithoutPublic.contains("assets/js/b.js"));
        assertTrue(missingWithoutPublic.contains("bad_empty.js"));
        assertTrue(missingWithoutPublic.contains("dirtrap.js"));
        assertTrue(missingWithoutPublic.contains("./assets/js/a.js"));
        assertTrue(missingWithoutPublic.contains("assets/js/tampered.js"));
        assertTrue(missingWithoutPublic.contains("assets/js/inroot_link.js"));
        assertTrue(missingWithoutPublic.contains("escape_leaf.js"));
        assertTrue(missingWithoutPublic.contains("escape_dir/outside_secret.txt"));
        assertTrue(missingWithoutPublic.contains("pub/only.js"));
        assertTrue(missingWithoutPublic.contains("../outside_secret.txt"));
        assertTrue(missingWithoutPublic.contains("assets/../../outside_secret.txt"));
        assertTrue(missingWithoutPublic.contains("/etc/passwd"));
        assertTrue(missingWithoutPublic.contains("assets\\a.js"));
        assertTrue(missingWithoutPublic.contains("assets/a\0.js"));
        assertTrue(missingWithoutPublic.contains("."));
        assertTrue(missingWithoutPublic.contains(".br"));
        assertEquals(18, missingWithoutPublic.size());

        // Phase B: Create filesDir/public with matching file, in-root symlink, and escaping symlinks.
        final File publicDir = new File(filesDir, "public");
        final File pubSub = new File(publicDir, "pub");
        assertTrue(pubSub.mkdirs());
        final File pubTarget = new File(pubSub, "only.js");
        Files.writeString(pubTarget.toPath(), "public-only");
        Files.createSymbolicLink(new File(pubSub, "inroot_pub_link.js").toPath(), pubTarget.toPath());
        Files.createSymbolicLink(new File(pubSub, "escape_pub_link.js").toPath(), outsideFile.toPath());
        Files.createSymbolicLink(new File(pubSub, "escape_pub_dir").toPath(), outsideFile.getParentFile().toPath());

        final Set<String> missingWithPublic = missingNames(updater.getMissingBundleFiles(manifest, ""));
        assertFalse("Regular file in filesDir/public must be reused", missingWithPublic.contains("pub/only.js"));
        assertFalse(
            "In-root symlink in filesDir/public matches base resolveManifestBuiltinFile",
            missingWithPublic.contains("pub/inroot_pub_link.js")
        );
        assertTrue("Escaping leaf symlink in filesDir/public must be rejected", missingWithPublic.contains("pub/escape_pub_link.js"));
        assertTrue(
            "Escaping dir symlink in filesDir/public must be rejected",
            missingWithPublic.contains("pub/escape_pub_dir/outside_secret.txt")
        );
        assertEquals(16, missingWithPublic.size());
    }

    @Test
    public void failedCommitRepairsDiskOnSubsequentSetSuccessAndSaveBundleInfo() throws Exception {
        final String bundleId = "repair0001";
        final BundleInfo pending = new BundleInfo(bundleId, "3.0.0", BundleStatus.PENDING, new Date(), "aaa");
        countingPrefs
            .edit()
            .putString(bundleId + "_info", pending.toString())
            .putString("pastVersion", BundleInfo.ID_BUILTIN)
            .commit();
        countingPrefs.resetCounters();

        // First setSuccess updates in-memory prefs (AOSP behavior) but its disk commit returns false.
        countingPrefs.failNextCommit.set(true);
        updater.setSuccess(pending, false);
        assertEquals(1, countingPrefs.commitCalls.get());
        assertEquals(BundleStatus.SUCCESS, updater.getBundleInfo(bundleId).getStatus());
        assertEquals(bundleId, updater.getFallbackBundle().getId());
        assertEquals(
            "Failed commit must leave the durable row unchanged",
            pending.toString(),
            countingPrefs.durableValue(bundleId + "_info")
        );

        // Second setSuccess in the same process must NOT skip commit while disk repair is pending.
        updater.setSuccess(updater.getBundleInfo(bundleId), false);
        assertEquals("Second setSuccess must retry commit to repair failed disk write", 2, countingPrefs.commitCalls.get());
        assertEquals(
            "Repair must write the SUCCESS row to the durable store",
            BundleStatus.SUCCESS,
            BundleInfo.fromJSON((String) countingPrefs.durableValue(bundleId + "_info")).getStatus()
        );

        // Third setSuccess sees clean state after repair succeeded -> back to 0 commits.
        updater.setSuccess(updater.getBundleInfo(bundleId), false);
        assertEquals("Steady-state setSuccess after repair must return to 0 commits", 2, countingPrefs.commitCalls.get());

        // Same repair guarantee for standalone saveBundleInfo when an earlier commit failed.
        final BundleInfo updated = updater.getBundleInfo(bundleId).setStatus(BundleStatus.ERROR);
        countingPrefs.failNextCommit.set(true);
        assertFalse(updater.saveBundleInfo(bundleId, updated));
        assertEquals(3, countingPrefs.commitCalls.get());
        assertTrue("Second saveBundleInfo with identical state must retry failed commit", updater.saveBundleInfo(bundleId, updated));
        assertEquals(4, countingPrefs.commitCalls.get());
        assertTrue(updater.saveBundleInfo(bundleId, updated));
        assertEquals("Third saveBundleInfo after repair must skip redundant commit", 4, countingPrefs.commitCalls.get());
    }

    @Test
    public void failedHeadlessCommitIsRepairedByUiUpdaterSharingThePrefsStore() throws Exception {
        final String bundleId = "handoff001";
        final BundleInfo steady = new BundleInfo(bundleId, "3.2.0", BundleStatus.SUCCESS, new Date(), "ccc");
        countingPrefs
            .edit()
            .putString(bundleId + "_info", steady.toString())
            .putString("pastVersion", BundleInfo.ID_BUILTIN)
            .putString(CapgoUpdater.FAILED_ACTIVATION_KEY, "3.2.0\nccc")
            .commit();
        updater.setSuccess(steady, false);
        countingPrefs.resetCounters();

        final CapgoUpdater headless = new CapgoUpdater(mock(Logger.class));
        headless.CAP_SERVER_PATH = "serverBasePath";
        headless.prefs = countingPrefs;
        headless.editor = countingPrefs.edit();
        headless.documentsDir = temporary.getRoot();
        try {
            // Headless clear updates memory, but its disk commit fails: the marker is still durable.
            countingPrefs.failNextCommit.set(true);
            headless.clearFailedActivation();
            assertEquals(1, countingPrefs.commitCalls.get());
            assertFalse(countingPrefs.contains(CapgoUpdater.FAILED_ACTIVATION_KEY));
            assertEquals("3.2.0\nccc", countingPrefs.durableValue(CapgoUpdater.FAILED_ACTIVATION_KEY));

            // The UI updater did not record the failure itself, but must still repair the shared store.
            updater.setSuccess(steady, false);
            assertEquals("UI setSuccess must flush the store after the headless failure", 2, countingPrefs.commitCalls.get());
            assertNull(countingPrefs.durableValue(CapgoUpdater.FAILED_ACTIVATION_KEY));

            updater.setSuccess(steady, false);
            assertEquals("Steady-state setSuccess after repair must return to 0 commits", 2, countingPrefs.commitCalls.get());
        } finally {
            headless.shutdown(false);
        }
    }

    @Test
    public void saveBundleInfoRewritesUnrecognizedStoredStatusAsError() throws Exception {
        final String bundleId = "badstat001";
        final BundleInfo errored = new BundleInfo(bundleId, "3.3.0", BundleStatus.ERROR, new Date(), "ddd");
        final JSONObject stored = new JSONObject(errored.toString());
        stored.put("status", "unexpected");
        countingPrefs
            .edit()
            .putString(bundleId + "_info", stored.toString())
            .commit();
        countingPrefs.resetCounters();

        // The unrecognized status reads back as ERROR, but the fast path must not treat it as persisted.
        assertTrue(updater.saveBundleInfo(bundleId, errored));
        assertEquals(1, countingPrefs.commitCalls.get());
        assertEquals("error", new JSONObject((String) countingPrefs.durableValue(bundleId + "_info")).getString("status"));

        assertTrue(updater.saveBundleInfo(bundleId, errored));
        assertEquals("A valid persisted ERROR row must skip the redundant commit", 1, countingPrefs.commitCalls.get());
    }

    @Test
    public void failedWatchdogFallbackCommitTriggersRepairOnNextSetSuccess() {
        final String bundleId = "watchdog01";
        final BundleInfo steady = new BundleInfo(bundleId, "3.1.0", BundleStatus.SUCCESS, new Date(), "bbb");
        countingPrefs
            .edit()
            .putString(bundleId + "_info", steady.toString())
            .putString("pastVersion", BundleInfo.ID_BUILTIN)
            .commit();
        countingPrefs.resetCounters();

        // preserveFallbackForWatchdog writes FALLBACK_VERSION to memory but its disk commit returns false.
        countingPrefs.failNextCommit.set(true);
        updater.preserveFallbackForWatchdog(new CapgoUpdater.ResetState("public", bundleId, null));
        assertEquals(1, countingPrefs.commitCalls.get());
        assertEquals(bundleId, updater.getFallbackBundle().getId());

        // Next setSuccess on the already-SUCCESS bundle must still commit to flush the failed watchdog write.
        updater.setSuccess(steady, false);
        assertEquals("setSuccess must repair disk after failed preserveFallbackForWatchdog commit", 2, countingPrefs.commitCalls.get());

        // Once repaired, subsequent steady-state setSuccess skips commit again.
        updater.setSuccess(steady, false);
        assertEquals(2, countingPrefs.commitCalls.get());
    }

    @Test
    public void getMissingBundleFilesStopsHashingWhenThreadIsInterrupted() throws Exception {
        final File cacheRoot = temporary.newFolder("interrupt_cache");
        final File filesDir = temporary.newFolder("interrupt_files");
        final File currentBundle = new File(filesDir, "versions/intBundle1");
        assertTrue(currentBundle.mkdirs());
        final String content = "interrupt-check-payload";
        final String hash = sha256(content);
        Files.writeString(new File(currentBundle, "app.js").toPath(), content);

        final AssetManager assets = mock(AssetManager.class);
        when(assets.open(anyString())).thenThrow(new FileNotFoundException("no asset"));
        final Activity ctx = mock(Activity.class);
        when(ctx.getCacheDir()).thenReturn(cacheRoot);
        when(ctx.getFilesDir()).thenReturn(filesDir);
        when(ctx.getAssets()).thenReturn(assets);

        updater.activity = ctx;
        updater.documentsDir = filesDir;
        countingPrefs.edit().putString("serverBasePath", currentBundle.getCanonicalPath()).commit();

        final JSONArray manifest = new JSONArray().put(manifestEntry("app.js", hash));
        Thread.currentThread().interrupt();
        try {
            final JSONArray missingWhileInterrupted = updater.getMissingBundleFiles(manifest, "");
            assertTrue("Interrupt flag must be preserved", Thread.currentThread().isInterrupted());
            assertEquals("Interrupted lookup must abort hashing and report entry missing", 1, missingWhileInterrupted.length());
        } finally {
            Thread.interrupted();
        }

        final JSONArray missingAfterClear = updater.getMissingBundleFiles(manifest, "");
        assertEquals("Cleared thread must reuse currentBundle file normally", 0, missingAfterClear.length());
    }

    @Test
    public void failedNextBundleHelperCommitTriggersRepairOnNextSetSuccess() {
        final String bundleId = "nxtRepair1";
        final BundleInfo steady = new BundleInfo(bundleId, "4.0.0", BundleStatus.SUCCESS, new Date(), "ccc");
        countingPrefs
            .edit()
            .putString(bundleId + "_info", steady.toString())
            .putString("pastVersion", bundleId)
            .putString("nextVersion", "queued0001")
            .commit();
        countingPrefs.resetCounters();

        // commitNextBundleSnapshotLocked updates memory but its disk commit returns false (no rollback when memory already matches).
        countingPrefs.failNextCommit.set(true);
        assertFalse(updater.restoreNextBundleSnapshot(null));
        assertEquals(1, countingPrefs.commitCalls.get());

        updater.setSuccess(steady, false);
        assertEquals("setSuccess must repair disk after failed commitNextBundleSnapshotLocked commit", 2, countingPrefs.commitCalls.get());

        updater.setSuccess(steady, false);
        assertEquals(2, countingPrefs.commitCalls.get());

        // ensureNextBundleClearedIfMatches: fail the write and its rollback so repair stays pending.
        countingPrefs.edit().putString("nextVersion", "queued0002").commit();
        countingPrefs.resetCounters();
        countingPrefs.remainingFailedCommits.set(2);
        assertFalse(updater.ensureNextBundleClearedIfMatches("queued0002"));
        assertEquals(2, countingPrefs.commitCalls.get());

        updater.setSuccess(steady, false);
        assertEquals(
            "setSuccess must repair disk after failed ensureNextBundleClearedIfMatches commit and rollback",
            3,
            countingPrefs.commitCalls.get()
        );

        updater.setSuccess(steady, false);
        assertEquals(3, countingPrefs.commitCalls.get());
    }

    @Test
    public void getMissingBundleFilesReportsOversizedCurrentBundleFileMissing() throws Exception {
        final File cacheRoot = temporary.newFolder("oversize_cache");
        final File filesDir = temporary.newFolder("oversize_files");
        final File currentBundle = new File(filesDir, "versions/oversize01");
        assertTrue(currentBundle.mkdirs());
        final long limit = DownloadService.MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES;
        final File big = new File(currentBundle, "big.bin");
        // Sparse, so it takes no disk space. Known SHA-256 of limit + 1 zero bytes.
        final String hash = "7c40fe5ce847740d0f0d0cdde3949d6585804cdec3ae61a15b923165699c8137";
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(big, "rw")) {
            file.setLength(limit + 1);
        }

        final AssetManager assets = mock(AssetManager.class);
        when(assets.open(anyString())).thenThrow(new FileNotFoundException("no asset"));
        final Activity ctx = mock(Activity.class);
        when(ctx.getCacheDir()).thenReturn(cacheRoot);
        when(ctx.getFilesDir()).thenReturn(filesDir);
        when(ctx.getAssets()).thenReturn(assets);

        updater.activity = ctx;
        updater.documentsDir = filesDir;
        countingPrefs.edit().putString("serverBasePath", currentBundle.getCanonicalPath()).commit();

        final JSONArray missing = updater.getMissingBundleFiles(new JSONArray().put(manifestEntry("big.bin", hash)), "");
        assertEquals("Current-bundle files over MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES must be reported missing", 1, missing.length());
        assertEquals("big.bin", missing.getJSONObject(0).getString("file_name"));
    }
}
