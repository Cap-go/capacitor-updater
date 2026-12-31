import XCTest
@testable import CapacitorUpdaterPlugin

private final class SpySetSuccessUpdater: CapgoUpdater {
    var saveBundleInfoCalls: [(id: String, status: String?)] = []
    var failSaveForId: String?
    var onDelete: ((String) -> Void)?
    /// Fallback key value observed at each `setSuccess` flush, in call order.
    var synchronizeFallbackSnapshots: [String?] = []

    override func synchronizeDefaults() {
        synchronizeFallbackSnapshots.append(UserDefaults.standard.string(forKey: "pastVersion"))
        super.synchronizeDefaults()
    }

    override func delete(id: String) -> Bool {
        guard let onDelete else { return super.delete(id: id) }
        onDelete(id)
        return false
    }

    override func saveBundleInfo(id: String, bundle: BundleInfo?) -> Bool {
        saveBundleInfoCalls.append((id: id, status: bundle?.getStatus()))
        if let failSaveForId, failSaveForId == id {
            return false
        }
        return super.saveBundleInfo(id: id, bundle: bundle)
    }
}

final class SetSuccessFastPathTests: XCTestCase {
    private let infoSuffix = "_info"
    private let fallbackKey = "pastVersion"
    private let pendingDeleteKey = "pendingDeleteIds"
    private let retryCountPrefix = "capgo_incomplete_retry_count_"
    private let retryReservationPrefix = "capgo_incomplete_retry_reserved_"
    private let integrityBlockedPrefix = "capgo_integrity_blocked_version_"
    private let interruptedPrefix = "capgo_interrupted_download_bundle_"

    private var savedFallback: Any?
    private var savedPendingDelete: Any?
    private var createdKeys: [String] = []

    override func setUp() {
        super.setUp()
        let defaults = UserDefaults.standard
        savedFallback = defaults.object(forKey: fallbackKey)
        savedPendingDelete = defaults.object(forKey: pendingDeleteKey)
        createdKeys = []
    }

    override func tearDown() {
        let defaults = UserDefaults.standard
        for key in createdKeys {
            defaults.removeObject(forKey: key)
        }
        if let savedFallback {
            defaults.set(savedFallback, forKey: fallbackKey)
        } else {
            defaults.removeObject(forKey: fallbackKey)
        }
        if let savedPendingDelete {
            defaults.set(savedPendingDelete, forKey: pendingDeleteKey)
        } else {
            defaults.removeObject(forKey: pendingDeleteKey)
        }
        defaults.synchronize()
        super.tearDown()
    }

    private func track(_ key: String) -> String {
        createdKeys.append(key)
        return key
    }

    private func makeUpdater() -> SpySetSuccessUpdater {
        let updater = SpySetSuccessUpdater()
        updater.setLogger(Logger(withTag: "setSuccessFastPath", options: Logger.Options(level: .silent)))
        return updater
    }

    func testSteadyStateSetSuccessSkipsRedundantBundleSave() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }

        let bundleId = "steadyIos01"
        let version = "1.4.0-steady-\(UUID().uuidString)"
        let infoKey = track("\(bundleId)\(infoSuffix)")
        let bundle = BundleInfo(id: bundleId, version: version, status: .SUCCESS, downloaded: Date(), checksum: "abc123")
        try UserDefaults.standard.setObj(bundle, forKey: infoKey)
        UserDefaults.standard.set(bundleId, forKey: fallbackKey)
        UserDefaults.standard.synchronize()

        let storedBefore = UserDefaults.standard.data(forKey: infoKey)
        updater.setSuccess(bundle: bundle, autoDeletePrevious: false)
        updater.setSuccess(bundle: bundle, autoDeletePrevious: true)

        XCTAssertTrue(updater.saveBundleInfoCalls.isEmpty, "Steady-state setSuccess must skip saveBundleInfo")
        XCTAssertTrue(updater.synchronizeFallbackSnapshots.isEmpty, "Steady-state setSuccess must not flush UserDefaults")
        XCTAssertEqual(UserDefaults.standard.data(forKey: infoKey), storedBefore)
        XCTAssertEqual(UserDefaults.standard.string(forKey: fallbackKey), bundleId)

        // Builtin steady-state also skips saveBundleInfo.
        let builtin = BundleInfo(id: BundleInfo.ID_BUILTIN, version: "1.0.0", status: .SUCCESS, checksum: "")
        UserDefaults.standard.set(BundleInfo.ID_BUILTIN, forKey: fallbackKey)
        updater.setSuccess(bundle: builtin, autoDeletePrevious: false)
        XCTAssertTrue(updater.saveBundleInfoCalls.isEmpty)
        XCTAssertTrue(updater.synchronizeFallbackSnapshots.isEmpty)
        XCTAssertEqual(UserDefaults.standard.string(forKey: fallbackKey), BundleInfo.ID_BUILTIN)
    }

    func testFirstBootTransitionPersistsSuccessClearsMarkersAndBecomesSteadyState() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }

        let bundleId = "firstBootIos1"
        let version = "2.1.0-\(UUID().uuidString)"
        let infoKey = track("\(bundleId)\(infoSuffix)")
        let countKey = track(retryCountPrefix + version)
        let reservedKey = track(retryReservationPrefix + version)
        let blockedKey = track(integrityBlockedPrefix + version)
        let interruptedKey = track(interruptedPrefix + bundleId)

        let pending = BundleInfo(id: bundleId, version: version, status: .PENDING, downloaded: Date(), checksum: "def456")
        try UserDefaults.standard.setObj(pending, forKey: infoKey)
        UserDefaults.standard.set(2, forKey: countKey)
        UserDefaults.standard.set(true, forKey: reservedKey)
        UserDefaults.standard.set(true, forKey: blockedKey)
        UserDefaults.standard.set(true, forKey: interruptedKey)
        UserDefaults.standard.set(BundleInfo.ID_BUILTIN, forKey: fallbackKey)
        UserDefaults.standard.synchronize()

        updater.setSuccess(bundle: pending, autoDeletePrevious: false)

        XCTAssertEqual(updater.saveBundleInfoCalls.count, 1)
        XCTAssertEqual(updater.saveBundleInfoCalls.first?.id, bundleId)
        XCTAssertEqual(updater.saveBundleInfoCalls.first?.status, BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(updater.getBundleInfo(id: bundleId).getStatus(), BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(UserDefaults.standard.string(forKey: fallbackKey), bundleId)
        XCTAssertNil(UserDefaults.standard.object(forKey: countKey))
        XCTAssertNil(UserDefaults.standard.object(forKey: reservedKey))
        XCTAssertNil(UserDefaults.standard.object(forKey: blockedKey))
        XCTAssertNil(UserDefaults.standard.object(forKey: interruptedKey))
        XCTAssertEqual(updater.synchronizeFallbackSnapshots, [bundleId], "First-boot transition must flush exactly once")

        // Second call is steady-state and performs 0 saveBundleInfo calls and 0 flushes.
        updater.saveBundleInfoCalls.removeAll()
        updater.synchronizeFallbackSnapshots.removeAll()
        updater.setSuccess(bundle: updater.getBundleInfo(id: bundleId), autoDeletePrevious: false)
        XCTAssertTrue(updater.saveBundleInfoCalls.isEmpty)
        XCTAssertTrue(updater.synchronizeFallbackSnapshots.isEmpty)
    }

    func testAutoDeletePreviousEnqueuesPendingDeleteWhenDeletingPersistFails() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }

        let oldId = "oldIosFail01"
        let newId = "newIosFail02"
        let oldKey = track("\(oldId)\(infoSuffix)")
        let newKey = track("\(newId)\(infoSuffix)")
        let oldBundle = BundleInfo(id: oldId, version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "111")
        let newBundle = BundleInfo(id: newId, version: "2.0.0", status: .PENDING, downloaded: Date(), checksum: "222")

        try UserDefaults.standard.setObj(oldBundle, forKey: oldKey)
        try UserDefaults.standard.setObj(newBundle, forKey: newKey)
        UserDefaults.standard.set(oldId, forKey: fallbackKey)
        UserDefaults.standard.removeObject(forKey: pendingDeleteKey)
        UserDefaults.standard.synchronize()

        // Keep the immediate background delete from consuming the durable retry before we inspect it.
        let attempted = expectation(description: "Attempted previous bundle deletion")
        updater.onDelete = { id in
            XCTAssertEqual(id, oldId)
            attempted.fulfill()
        }
        updater.failSaveForId = oldId
        updater.setSuccess(bundle: newBundle, autoDeletePrevious: true)

        XCTAssertEqual(updater.getBundleInfo(id: newId).getStatus(), BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(UserDefaults.standard.string(forKey: fallbackKey), newId)
        wait(for: [attempted], timeout: 5)
        XCTAssertTrue(updater.saveBundleInfoCalls.contains { $0.id == oldId && $0.status == BundleStatus.DELETING.storedValue })
        XCTAssertEqual(UserDefaults.standard.string(forKey: pendingDeleteKey), oldId, "A failed deletion must leave the previous ID queued")
        XCTAssertEqual(
            updater.synchronizeFallbackSnapshots,
            [oldId, newId],
            "The DELETING marker must be flushed before the fallback switch, then the switch flushed"
        )
    }
}
