package ee.forgr.capacitor_updater;

import android.content.Context;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

public class DataManager {

    private static DataManager instance;

    private static final class CachedManifest {

        private final byte[] bytes;
        private JSONArray parsed;

        CachedManifest(byte[] bytes, JSONArray parsed) {
            this.bytes = bytes;
            this.parsed = parsed;
        }

        void cacheIfAbsent(JSONArray snapshot) {
            if (parsed == null && snapshot != null) parsed = snapshot;
        }

        JSONArray getOrParse() throws IOException {
            if (parsed == null) parsed = parseManifest(bytes);
            return parsed;
        }
    }

    // A claim preserves binding identity. A new submission always creates a new binding.
    private static final class LegacyBinding {

        private final CachedManifest manifest;

        LegacyBinding(CachedManifest manifest) {
            this.manifest = manifest;
        }

        CachedManifest manifest() {
            return manifest;
        }
    }

    private record Stage(JSONArray value, UUID owner, String legacyVersion, UUID replacement, LegacyBinding binding) {
        Stage(JSONArray value, UUID owner) {
            this(value, owner, null, null, null);
        }
    }

    // A caller may restage an ID while a previous worker is still waiting to read it.
    private final Map<String, Map<String, Stage>> legacyReaders = new HashMap<>();
    private final Map<String, Stage> manifestsById = new HashMap<>();

    // Weak identity map keyed by the exact byte[] returned by captureManifest(id).
    // Holds a frozen defensive copy so same-process workers skip redundant JSON re-parsing
    // while remaining isolated from post-capture caller mutations of the staged JSONArray.
    private final Map<byte[], JSONArray> capturedSnapshots = new WeakHashMap<>();

    // KEEP may discard a later request after its payload was saved. Only the original
    // WorkRequest can use the live observer, even when a retry has identical bytes.
    private record QueuedManifest(String digest, CachedManifest manifest, File createdFile) {}

    private record QueuedRequest(String version, QueuedManifest payload, boolean submitted, boolean completed, boolean liveOnly) {}

    private final Map<String, Map<UUID, QueuedRequest>> queued = new HashMap<>();

    private DataManager() {}

    // Keep signed URLs out of backups and out of WorkManager's size-limited input data.
    static final String MANIFEST_DIGEST = "manifest_digest";

    private static final String GROUP_SUFFIX = ".d";
    private static final String SNAPSHOT_SUFFIX = ".json";
    private static final String TEMP_SUFFIX = SNAPSHOT_SUFFIX + ".tmp";

    private static File snapshotDirectory(Context context) {
        File root = context.getNoBackupFilesDir();
        return root == null ? null : new File(root, "capgo_manifests");
    }

    private static File snapshotGroup(File directory, String id) {
        if (!isDownloadId(id)) throw new IllegalArgumentException("Invalid manifest download ID");
        return new File(directory, id + GROUP_SUFFIX);
    }

    private static boolean isDownloadId(String id) {
        // A caller ID must be one filename component, including after UTF-8 conversion.
        // Leave room for the longest suffix within Android's 255-byte name limit.
        return (
            id != null &&
            !id.isEmpty() &&
            !id.equals(".") &&
            !id.equals("..") &&
            id.indexOf('/') < 0 &&
            id.indexOf('\\') < 0 &&
            id.indexOf('\0') < 0 &&
            id.getBytes(StandardCharsets.UTF_8).length <= 255 - TEMP_SUFFIX.length() &&
            StandardCharsets.UTF_8.newEncoder().canEncode(id)
        );
    }

    private static void removeSnapshot(File file) {
        try {
            if (file.getName().endsWith(GROUP_SUFFIX) && !Compat.isSymbolicLink(file)) {
                File[] children = file.listFiles();
                if (children != null) {
                    for (File child : children) Compat.deleteIfExists(child);
                }
            }
            Compat.deleteIfExists(file);
        } catch (IOException ignored) {
            // A later launch retries cleanup. Do not mask a terminal worker result.
        }
    }

    // Identity tokens only authorize the query that captured them. A collected
    // key is also a cache miss, so the worst case is deferring cleanup.
    private final Map<String, Object> snapshotRevisions = new java.util.WeakHashMap<>();

    private Object snapshotRevision(String id) {
        return Compat.computeIfAbsent(snapshotRevisions, id, (key) -> new Object());
    }

    private static String snapshotId(File file) {
        String name = file.getName();
        String suffix = name.endsWith(GROUP_SUFFIX) ? GROUP_SUFFIX : name.endsWith(TEMP_SUFFIX) ? TEMP_SUFFIX : SNAPSHOT_SUFFIX;
        if (!name.endsWith(suffix)) return null;
        String id = name.substring(0, name.length() - suffix.length());
        return isDownloadId(id) ? id : null;
    }

    // WorkManager may finish in a new process without the original completion observer.
    void cleanupFinishedManifests(Context context) {
        if (context == null) return;
        File directory = snapshotDirectory(context);
        File[] files = directory == null ? null : directory.listFiles();
        // A legacy worker can finish without a completion observer. Capture
        // before querying so a later handoff cannot be removed by a stale result.
        Map<String, Object> revisions = new HashMap<>();
        Map<String, java.util.List<Stage>> capturedReaders = new HashMap<>();
        synchronized (this) {
            if (files != null) for (File file : files) {
                String id = snapshotId(file);
                if (id != null) revisions.put(id, snapshotRevision(id));
            }
            for (Map.Entry<String, Map<String, Stage>> entry : legacyReaders.entrySet()) {
                String id = entry.getKey();
                for (Stage reader : entry.getValue().values()) {
                    if (!hasManifestRequest(id, reader.replacement())) {
                        Compat.computeIfAbsent(capturedReaders, id, (key) -> new java.util.ArrayList<>()).add(reader);
                    }
                }
            }
        }
        if (capturedReaders.isEmpty() && (files == null || files.length == 0)) return;
        var active = DownloadWorkerManager.getAllUnfinishedDownloadTags(context);
        if (active == null) return;
        synchronized (this) {
            for (Map.Entry<String, java.util.List<Stage>> entry : capturedReaders.entrySet()) {
                if (active.contains(entry.getKey())) continue;
                for (Stage reader : entry.getValue()) removeLegacyReader(entry.getKey(), reader);
            }
        }
        if (files == null) return;
        for (File file : files) {
            String id = snapshotId(file);
            if (id == null || active.contains(id)) continue;
            synchronized (this) {
                if (pendingSubmissions.containsValue(id) || snapshotRevisions.get(id) != revisions.get(id)) continue;
                if (getManifest(id) == null && !queued.containsKey(id)) removeSnapshot(file);
            }
        }
    }

    static boolean hasSnapshot(Context context, String id) {
        if (context == null || !isDownloadId(id)) return false;
        File directory = snapshotDirectory(context);
        if (directory == null) return false;
        if (new File(directory, id + SNAPSHOT_SUFFIX).isFile()) return true;
        String[] names = snapshotGroup(directory, id).list();
        if (names != null) {
            for (String name : names) if (CryptoCipher.isSha256Hex(name)) return true;
        }
        return false;
    }

    synchronized byte[] captureManifest(String id) {
        JSONArray manifest = getManifest(id);
        if (manifest == null) throw new IllegalStateException("Manifest is null");
        byte[] bytes = manifest.toString().getBytes(StandardCharsets.UTF_8);
        JSONArray snapshot = copyJsonArray(manifest);
        if (snapshot != null) capturedSnapshots.put(bytes, snapshot);
        return bytes;
    }

    String persistManifest(Context context, String id) {
        return persistManifest(context, id, null, captureManifest(id));
    }

    String persistManifest(Context context, String id, UUID requestId, byte[] bytes) {
        return persistManifest(context, id, requestId, bytes, null);
    }

    synchronized String persistManifest(Context context, String id, UUID requestId, byte[] bytes, String version) {
        return prepareManifest(context, id, requestId, bytes, version, getManifest(id), null);
    }

    static final String LIVE_ONLY = "manifest_live_only";

    synchronized String prepareManifest(
        Context context,
        String id,
        UUID requestId,
        byte[] bytes,
        String version,
        JSONArray staged,
        androidx.work.Data.Builder inputs
    ) {
        snapshotRevisions.remove(id);
        boolean snapshotSafe = isDownloadId(id);
        if (!snapshotSafe && (inputs == null || requestId == null || id == null)) {
            throw new IllegalArgumentException("Invalid manifest download ID");
        }
        try {
            String digest = CryptoCipher.calcChecksumOrThrow(new ByteArrayInputStream(bytes));
            boolean liveOnly = false;
            File createdFile = null;
            try {
                // Native queue IDs need not be filenames. Never pass a logical-only ID to storage.
                if (!snapshotSafe) throw new IOException("Manifest ID requires live-only delivery");
                File directory = snapshotDirectory(context);
                if (directory == null) throw new IOException("Manifest storage unavailable");
                File group = snapshotGroup(directory, id);
                Compat.createDirectories(group);
                File file = new File(group, digest);
                // A file already on disk may belong to a worker from another process.
                // Only roll back a file created here, after the last live reference fails.
                createdFile = file.exists() ? null : file;
                File temp = new File(group, digest + ".tmp");
                try {
                    Compat.write(temp, bytes);
                    Compat.moveAtomicallyReplacing(temp, file);
                } catch (IOException failure) {
                    // A successful atomic move already removed the temporary path.
                    Compat.deleteIfExists(temp);
                    throw failure;
                }
            } catch (IOException storage) {
                if (inputs == null) throw storage;
                // Keep the UUID-bound live payload, but never restore a stale disk copy.
                createdFile = null;
                liveOnly = true;
                inputs.putBoolean(LIVE_ONLY, true);
            }
            if (requestId != null) {
                Map<UUID, QueuedRequest> requests = Compat.computeIfAbsent(queued, id, (key) -> new HashMap<>());
                JSONArray snapshot = capturedSnapshots.get(bytes);
                QueuedManifest payload = new QueuedManifest(digest, new CachedManifest(bytes, snapshot), createdFile);
                for (QueuedRequest request : requests.values()) {
                    QueuedManifest other = request.payload();
                    if (other.digest().equals(digest) && request.liveOnly() == liveOnly && createdFile == null) {
                        other.manifest().cacheIfAbsent(snapshot);
                        payload = other;
                        break;
                    }
                }
                requests.put(requestId, new QueuedRequest(version, payload, false, false, liveOnly));
                if (staged != null && staged == getManifest(id)) manifestsById.put(id, new Stage(staged, requestId));
            }
            return digest;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot save download manifest", e);
        }
    }

    // Pre-digest workers need the staged array even while KEEP is deciding.
    // Modern workers use their own UUID-bound bytes independently of this stage.
    synchronized void bindLegacyReader(String id, String version, JSONArray staged, byte[] frozen, UUID owner, UUID replacement) {
        if (staged == null || (owner != null && hasManifestRequest(id, owner))) return;
        var readers = Compat.computeIfAbsent(legacyReaders, id, (key) -> new HashMap<>());
        Stage previous = readers.get(version);
        Stage current = manifestsById.get(id);
        boolean replaceStage = current == previous || (current != null && current.value() == staged);
        CachedManifest cached = new CachedManifest(frozen, capturedSnapshots.get(frozen));
        if (previous != null && (owner == null || owner.equals(previous.owner()))) {
            owner = previous.owner();
            staged = previous.value();
            cached = previous.binding().manifest();
        }
        Stage reader = new Stage(staged, owner, version, replacement, new LegacyBinding(cached));
        readers.put(version, reader);
        if (replaceStage) manifestsById.put(id, reader);
    }

    private void removeLegacyReader(String id, Stage reader) {
        var readers = legacyReaders.get(id);
        if (readers == null || readers.get(reader.legacyVersion()) != reader) return;
        readers.remove(reader.legacyVersion());
        if (readers.isEmpty()) legacyReaders.remove(id);
        if (manifestsById.get(id) == reader) manifestsById.remove(id);
    }

    synchronized void confirmAdmission(String id, UUID requestId) {
        var requests = queued.get(id);
        QueuedRequest request = requests == null ? null : requests.get(requestId);
        var readers = legacyReaders.get(id);
        if (request == null || readers == null) return;
        Stage reader = readers.get(request.version());
        if (reader != null && requestId.equals(reader.replacement())) removeLegacyReader(id, reader);
    }

    // A missing KEEP candidate never ran. Its legacy predecessor still needs the array.
    synchronized void discardKeepCandidate(String id, UUID requestId) {
        rollbackEnqueue(id, requestId);
        Stage current = manifestsById.get(id);
        if (current != null && requestId.equals(current.owner())) manifestsById.remove(id);
    }

    synchronized JSONArray queuedManifest(String id, String digest, UUID requestId) throws IOException {
        return queuedManifest(id, digest, requestId, null);
    }

    synchronized JSONArray queuedManifest(String id, String digest, UUID requestId, String version) throws IOException {
        var readers = legacyReaders.get(id);
        Stage reader = readers == null ? null : readers.get(version);
        if (digest == null) {
            Stage stage = reader != null ? reader : manifestsById.get(id);
            if (stage == null || (stage.owner() != null && !stage.owner().equals(requestId))) return null;
            if (stage.owner() == null) {
                if (stage.legacyVersion() != null && !stage.legacyVersion().equals(version)) return null;
                Stage claimed = new Stage(stage.value(), requestId, stage.legacyVersion(), stage.replacement(), stage.binding());
                if (reader != null) readers.put(version, claimed);
                if (manifestsById.get(id) == stage) manifestsById.put(id, claimed);
            }
            return stage.binding() == null ? stage.value() : stage.binding().manifest().getOrParse();
        }
        // A surviving digest-backed worker uses its own disk snapshot.
        if (reader != null && requestId.equals(reader.owner())) removeLegacyReader(id, reader);
        Map<UUID, QueuedRequest> requests = queued.get(id);
        QueuedRequest request = requests == null ? null : requests.get(requestId);
        QueuedManifest payload = request == null ? null : request.payload();
        return payload == null || !payload.digest().equals(digest) ? null : payload.manifest().getOrParse();
    }

    // A worker returning success still needs its observer until WorkManager delivers
    // the terminal state. Shutdown takes this same monitor before detaching.
    synchronized boolean reserveManifestPublication(String id, UUID requestId) {
        var requests = queued.get(id);
        var request = requests == null ? null : requests.get(requestId);
        if (request == null) return false;
        requests.put(requestId, new QueuedRequest(request.version(), request.payload(), request.submitted(), true, request.liveOnly()));
        return true;
    }

    // If WorkManager has not yet delivered a UUID, only a single matching
    // submission is unambiguous. Leave competing candidates to the observer.
    synchronized boolean retainManifestObserver(String id, String version, UUID pinned) {
        var requests = queued.get(id);
        if (requests == null) return false;
        boolean found = false;
        for (var entry : requests.entrySet()) {
            var request = entry.getValue();
            if (!request.submitted() || !version.equals(request.version())) continue;
            if (pinned != null && !pinned.equals(entry.getKey())) continue;
            if (found || request.completed()) return true;
            found = true;
        }
        return false;
    }

    synchronized boolean hasManifestRequest(String id, UUID requestId) {
        var requests = queued.get(id);
        return requests != null && requests.containsKey(requestId);
    }

    // A failed snapshot write leaves the observer as the only publication owner.
    synchronized UUID liveOnlyRequest(String id, String version, UUID pinned) {
        var requests = queued.get(id);
        if (requests == null || retainManifestObserver(id, version, pinned)) return null;
        for (var entry : requests.entrySet()) {
            var request = entry.getValue();
            if (
                request.liveOnly() &&
                request.submitted() &&
                version.equals(request.version()) &&
                (pinned == null || pinned.equals(entry.getKey()))
            ) return entry.getKey();
        }
        return null;
    }

    // Drop only the live observer binding. Keep the durable payload for recovery.
    synchronized UUID detachManifestObserver(String id, String version, UUID pinned) {
        if (retainManifestObserver(id, version, pinned) || liveOnlyRequest(id, version, pinned) != null) return null;
        Map<UUID, QueuedRequest> requests = queued.get(id);
        if (requests == null) return null;
        var entries = requests.entrySet().iterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            if (!entry.getValue().submitted() || !version.equals(entry.getValue().version())) continue;
            UUID uuid = entry.getKey();
            if (pinned != null && !pinned.equals(uuid)) continue;
            QueuedManifest shared = entry.getValue().payload();
            snapshotRevisions.remove(id);
            entries.remove();
            if (requests.isEmpty()) {
                queued.remove(id);
            } else if (shared.createdFile() != null) {
                // A detached worker is now a disk-only owner, just like work from a
                // previous process. Siblings may no longer unlink its file on rollback.
                QueuedManifest durable = new QueuedManifest(shared.digest(), shared.manifest(), null);
                for (Map.Entry<UUID, QueuedRequest> sibling : requests.entrySet()) {
                    QueuedRequest other = sibling.getValue();
                    if (other.payload() != shared) continue;
                    sibling.setValue(new QueuedRequest(other.version(), durable, other.submitted(), other.completed(), other.liveOnly()));
                }
            }
            Stage stage = manifestsById.get(id);
            if (stage != null && uuid.equals(stage.owner())) manifestsById.remove(id);
            return uuid;
        }
        return null;
    }

    synchronized void rollbackEnqueue(String id, UUID requestId) {
        Map<UUID, QueuedRequest> requests = queued.get(id);
        if (requests == null) return;
        QueuedRequest removed = requests.remove(requestId);
        if (removed == null) return;
        QueuedManifest failed = removed.payload();
        if (requests.isEmpty()) queued.remove(id);
        if (failed.createdFile() == null || Compat.anyMatch(requests.values(), (request) -> request.payload() == failed)) return;
        removeSnapshot(failed.createdFile());
        // A nonempty directory still belongs to another request.
        failed.createdFile().getParentFile().delete();
    }

    // A shutdown can detach the observer before WorkManager commits the enqueue.
    private final Map<UUID, String> pendingSubmissions = new HashMap<>();

    synchronized void beginSubmission(String id, UUID requestId) {
        pendingSubmissions.put(requestId, id);
        markSubmitted(id, requestId);
    }

    synchronized void endSubmission(UUID requestId) {
        String id = pendingSubmissions.remove(requestId);
        if (id != null) snapshotRevisions.remove(id);
    }

    synchronized void markSubmitted(String id, UUID requestId) {
        snapshotRevisions.remove(id);
        Map<UUID, QueuedRequest> requests = queued.get(id);
        if (requests != null) {
            Compat.computeIfPresent(requests, requestId, (key, request) ->
                new QueuedRequest(request.version(), request.payload(), true, request.completed(), request.liveOnly())
            );
        }
    }

    // Retire only this request. Legacy snapshots without a UUID wait for an idle
    // sweep because a successor can already own the same queue name.
    synchronized void retireObservedManifest(String id, String version, UUID requestId) {
        cancellationCleanup(id, version, requestId).run();
    }

    // Capture UUIDs before cancellation so a delayed completion cannot remove a retry.
    synchronized Runnable cancellationCleanup(String id, String version, UUID exactRequest) {
        Map<UUID, QueuedRequest> requests = queued.get(id);
        java.util.List<UUID> cancelled = new java.util.ArrayList<>();
        if (requests != null) {
            for (Map.Entry<UUID, QueuedRequest> entry : requests.entrySet()) {
                UUID uuid = entry.getKey();
                QueuedRequest request = entry.getValue();
                if (
                    request.submitted() &&
                    (exactRequest != null ? exactRequest.equals(uuid) : version == null || version.equals(request.version()))
                ) cancelled.add(uuid);
            }
        }
        Stage staged = manifestsById.get(id);
        java.util.List<Stage> captured = new java.util.ArrayList<>();
        var readers = legacyReaders.get(id);
        if (readers != null) {
            for (Stage reader : readers.values()) {
                // Canonical cancellation covers legacy work only when both names coincide.
                if (
                    exactRequest != null
                        ? exactRequest.equals(reader.owner()) || exactRequest.equals(reader.replacement())
                        : version == null ||
                              (version.equals(reader.legacyVersion()) &&
                                  DownloadWorkerManager.uniqueDownloadName(id, version).equals(
                                      DownloadWorkerManager.legacyDownloadName(id, version)
                                  ))
                ) {
                    captured.add(reader);
                }
            }
        }
        return () -> {
            synchronized (this) {
                for (UUID uuid : cancelled) rollbackEnqueue(id, uuid);
                var currentReaders = legacyReaders.get(id);
                if (currentReaders != null) {
                    for (Stage reader : captured) {
                        Stage current = currentReaders.get(reader.legacyVersion());
                        if (current != null && current.binding() == reader.binding()) removeLegacyReader(id, current);
                    }
                }
                if (
                    staged != null &&
                    staged.legacyVersion() == null &&
                    manifestsById.get(id) == staged &&
                    (cancelled.contains(staged.owner()) || (exactRequest != null && exactRequest.equals(staged.owner())))
                ) manifestsById.remove(id);
            }
        };
    }

    // After process death there is no UUID map. Keep disk snapshots until WorkManager
    // confirms there are no survivors, including work for other versions of this ID.
    synchronized boolean needsSnapshotSweep(Context context, String id) {
        return !pendingSubmissions.containsValue(id) && !queued.containsKey(id) && getManifest(id) == null && hasSnapshot(context, id);
    }

    synchronized Runnable captureIdleCleanup(Context context, String id) {
        if (!needsSnapshotSweep(context, id)) return null;
        Object revision = snapshotRevision(id);
        return () -> {
            synchronized (this) {
                if (snapshotRevisions.get(id) == revision && needsSnapshotSweep(context, id)) clearManifest(context, id);
            }
        };
    }

    synchronized JSONArray loadManifest(Context context, String id, String expectedDigest) throws IOException {
        if (expectedDigest == null || id == null) return getManifest(id);
        File directory = snapshotDirectory(context);
        if (directory == null) return null;
        if (!CryptoCipher.isSha256Hex(expectedDigest)) throw new IOException("Invalid manifest digest");
        File file = new File(snapshotGroup(directory, id), expectedDigest);
        // Flat snapshots belong to requests queued before digest-specific storage.
        if (!file.isFile()) file = new File(directory, id + SNAPSHOT_SUFFIX);
        if (!file.isFile()) return null;
        byte[] bytes = Compat.readAllBytes(file);
        if (!expectedDigest.equals(CryptoCipher.calcChecksumOrThrow(new ByteArrayInputStream(bytes)))) {
            throw new IOException("Saved manifest checksum mismatch");
        }
        return parseManifest(bytes);
    }

    private static final Object UNCOPYABLE_JSON_VALUE = new Object();

    private static JSONArray copyJsonArray(JSONArray source) {
        JSONArray copy = new JSONArray();
        for (int i = 0; i < source.length(); i++) {
            Object copied = copyJsonValue(source.opt(i));
            if (copied == UNCOPYABLE_JSON_VALUE) return null;
            copy.put(copied == null ? JSONObject.NULL : copied);
        }
        return copy;
    }

    private static JSONObject copyJsonObject(JSONObject source) {
        JSONObject copy = new JSONObject();
        Iterator<String> keys = source.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object copied = copyJsonValue(source.opt(key));
            if (copied == UNCOPYABLE_JSON_VALUE) return null;
            if (copied == null) continue;
            try {
                copy.put(key, copied);
            } catch (org.json.JSONException e) {
                return null;
            }
        }
        return copy;
    }

    private static Object copyJsonValue(Object value) {
        if (value == null || value == JSONObject.NULL) return value;
        if (
            value instanceof String ||
            value instanceof Boolean ||
            value instanceof Integer ||
            value instanceof Long ||
            value instanceof Double ||
            value instanceof Float ||
            value instanceof Short ||
            value instanceof Byte
        ) return value;
        if (value instanceof JSONObject obj) {
            JSONObject copied = copyJsonObject(obj);
            return copied == null ? UNCOPYABLE_JSON_VALUE : copied;
        }
        if (value instanceof JSONArray arr) {
            JSONArray copied = copyJsonArray(arr);
            return copied == null ? UNCOPYABLE_JSON_VALUE : copied;
        }
        return UNCOPYABLE_JSON_VALUE;
    }

    private static JSONArray parseManifest(byte[] bytes) throws IOException {
        try {
            return new JSONArray(new String(bytes, StandardCharsets.UTF_8));
        } catch (org.json.JSONException e) {
            throw new IOException("Invalid saved manifest", e);
        }
    }

    synchronized void clearManifest(Context context, String id) {
        clearManifest(id);
        if (!isDownloadId(id) || context == null) return;
        File directory = snapshotDirectory(context);
        if (directory == null) return;
        removeSnapshot(snapshotGroup(directory, id));
        File file = new File(directory, id + SNAPSHOT_SUFFIX);
        removeSnapshot(file);
        removeSnapshot(new File(directory, file.getName() + ".tmp"));
    }

    synchronized Runnable allSubmittedCleanup() {
        java.util.List<Runnable> cleanups = new java.util.ArrayList<>();
        var ids = new java.util.HashSet<>(queued.keySet());
        ids.addAll(manifestsById.keySet());
        ids.addAll(legacyReaders.keySet());
        for (String id : ids) {
            cleanups.add(cancellationCleanup(id, null, null));
        }
        return () -> {
            for (Runnable cleanup : cleanups) cleanup.run();
        };
    }

    public static synchronized DataManager getInstance() {
        if (instance == null) {
            instance = new DataManager();
        }
        return instance;
    }

    public synchronized void setManifest(String downloadId, JSONArray manifest) {
        if (downloadId == null || manifest == null) {
            return;
        }
        this.manifestsById.put(downloadId, new Stage(manifest, null));
    }

    public synchronized JSONArray getManifest(String downloadId) {
        if (downloadId == null) {
            return null;
        }
        Stage stage = manifestsById.get(downloadId);
        return stage == null ? null : stage.value();
    }

    public synchronized JSONArray getAndClearManifest(String downloadId) {
        if (downloadId == null) {
            return null;
        }
        legacyReaders.remove(downloadId);
        queued.remove(downloadId);
        Stage stage = manifestsById.remove(downloadId);
        return stage == null ? null : stage.value();
    }

    synchronized void discardUnownedStage(String id, JSONArray expected) {
        Stage stage = manifestsById.get(id);
        if (stage != null && stage.owner() == null && stage.value() == expected) manifestsById.remove(id);
    }

    synchronized void discardStagedManifest(String id, JSONArray expected) {
        if (getManifest(id) == expected) manifestsById.remove(id);
    }

    public synchronized void clearManifest(String downloadId) {
        if (downloadId != null) {
            legacyReaders.remove(downloadId);
            queued.remove(downloadId);
            this.manifestsById.remove(downloadId);
        }
    }

    public synchronized void clearAllManifests() {
        legacyReaders.clear();
        queued.clear();
        capturedSnapshots.clear();
        this.manifestsById.clear();
    }
}
