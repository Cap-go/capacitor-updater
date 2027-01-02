import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class BundleInfoCacheTests: XCTestCase {
    private let suitePrefix = "bundle_cache_\(UUID().uuidString.prefix(8))_"
    private var createdIds: [String] = []
    // swiftlint:disable implicitly_unwrapped_optional
    private var updater: CapgoUpdater!
    // swiftlint:enable implicitly_unwrapped_optional

    override func setUpWithError() throws {
        try super.setUpWithError()
        updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "bundle-cache-tests", options: Logger.Options(level: .silent)))
    }

    override func tearDownWithError() throws {
        for id in createdIds {
            UserDefaults.standard.removeObject(forKey: "\(id)_info")
        }
        createdIds.removeAll()
        updater.shutdown()
        try super.tearDownWithError()
    }

    private func makeId(_ suffix: String) -> String {
        let id = "\(suitePrefix)\(suffix)"
        createdIds.append(id)
        return id
    }

    private func makeBundle(id: String, version: String, status: BundleStatus = .SUCCESS) -> BundleInfo {
        BundleInfo(
            id: id,
            version: version,
            status: status,
            downloaded: "2026-12-30T10:00:00.000Z",
            checksum: "abc123",
            link: "https://cdn.example.com/\(id).zip",
            comment: "c-\(version)"
        )
    }

    func testCacheHitReusesDecodedInstanceAndReflectsExternalUserDefaultsEdits() throws {
        let id = makeId("coherent")
        let key = "\(id)_info"
        let cache = BundleInfoCache(capacity: 16)
        let firstBundle = makeBundle(id: id, version: "1.0.0", status: .SUCCESS)
        try cache.save(id: id, key: key, bundle: firstBundle)

        let first = try cache.get(id: id, key: key)
        let second = try cache.get(id: id, key: key)
        XCTAssertTrue(first === second, "Unchanged raw UserDefaults data must hit the cache")
        XCTAssertEqual(first.getVersionName(), "1.0.0")

        // Mutate UserDefaults directly outside the cache to verify raw-Data validation.
        let secondBundle = makeBundle(id: id, version: "2.0.0", status: .ERROR)
        try UserDefaults.standard.setObj(secondBundle, forKey: key)
        let refreshed = try cache.get(id: id, key: key)
        XCTAssertFalse(refreshed === first)
        XCTAssertEqual(refreshed.getVersionName(), "2.0.0")
        XCTAssertEqual(refreshed.getStatus(), BundleStatus.ERROR.storedValue)

        // Corrupt raw bytes directly: must throw and evict the stale entry.
        UserDefaults.standard.set(Data("not-json".utf8), forKey: key)
        XCTAssertThrowsError(try cache.get(id: id, key: key))
        XCTAssertEqual(cache.cachedCount, 0)

        // Restore valid value, warm cache, then remove directly from UserDefaults.
        try UserDefaults.standard.setObj(firstBundle, forKey: key)
        _ = try cache.get(id: id, key: key)
        XCTAssertEqual(cache.cachedCount, 1)
        UserDefaults.standard.removeObject(forKey: key)
        XCTAssertThrowsError(try cache.get(id: id, key: key))
        XCTAssertEqual(cache.cachedCount, 0)
    }

    func testCapgoUpdaterGetBundleInfoInvalidatesOnExternalMutationAndDeletion() throws {
        let id = makeId("updater")
        let key = "\(id)_info"
        let initialBundle = makeBundle(id: id, version: "1.2.3", status: .SUCCESS)
        XCTAssertTrue(updater.saveBundleInfo(id: id, bundle: initialBundle))
        XCTAssertEqual(updater.getBundleInfo(id: id).getVersionName(), "1.2.3")

        // External direct write to UserDefaults.standard must immediately be seen.
        let externalBundle = makeBundle(id: id, version: "4.5.6", status: .DOWNLOADING)
        try UserDefaults.standard.setObj(externalBundle, forKey: key)
        let updated = updater.getBundleInfo(id: id)
        XCTAssertEqual(updated.getVersionName(), "4.5.6")
        XCTAssertEqual(updated.getStatus(), BundleStatus.DOWNLOADING.storedValue)

        // External direct deletion must return the PENDING placeholder.
        UserDefaults.standard.removeObject(forKey: key)
        let missing = updater.getBundleInfo(id: id)
        XCTAssertEqual(missing.getStatus(), BundleStatus.PENDING.storedValue)
        XCTAssertEqual(missing.getVersionName(), BundleInfo.ID_BUILTIN)
    }

    func testCacheCapacityBoundIsEnforced() throws {
        let cache = BundleInfoCache(capacity: 8)
        for index in 0..<24 {
            let id = makeId("cap_\(index)")
            try cache.save(id: id, key: "\(id)_info", bundle: makeBundle(id: id, version: "1.0.\(index)"))
            XCTAssertLessThanOrEqual(cache.cachedCount, 8)
        }
        XCTAssertEqual(cache.cachedCount, 8)
    }

    func testConcurrentCacheReadsWritesAndExternalMutations() throws {
        let cache = BundleInfoCache(capacity: 16)
        let ids = (0..<12).map { makeId("conc_\($0)") }
        for (idx, id) in ids.enumerated() {
            try cache.save(id: id, key: "\(id)_info", bundle: makeBundle(id: id, version: "1.0.\(idx)"))
        }

        let group = DispatchGroup()
        let queue = DispatchQueue(label: "capgo.bundleInfoCache.concurrent", attributes: .concurrent)
        for worker in 0..<6 {
            group.enter()
            queue.async {
                defer { group.leave() }
                for step in 0..<150 {
                    let id = ids[(worker + step) % ids.count]
                    let key = "\(id)_info"
                    if step % 15 == 0 {
                        let next = self.makeBundle(id: id, version: "\(worker).\(step).0")
                        try? cache.save(id: id, key: key, bundle: next)
                    } else if step % 23 == 0 {
                        let ext = self.makeBundle(id: id, version: "9.\(step).0")
                        try? UserDefaults.standard.setObj(ext, forKey: key)
                    } else {
                        if let info = try? cache.get(id: id, key: key) {
                            XCTAssertEqual(info.getId(), id)
                        }
                    }
                }
            }
        }
        XCTAssertEqual(group.wait(timeout: .now() + 15), .success)
        XCTAssertLessThanOrEqual(cache.cachedCount, 16)
    }

    func testReentrantUserDefaultsObserverDuringSaveDoesNotDeadlock() {
        let id = makeId("reentrant")
        let key = "\(id)_info"
        var observedVersion: String?
        let observer = NotificationCenter.default.addObserver(
            forName: UserDefaults.didChangeNotification,
            object: UserDefaults.standard,
            queue: nil
        ) { [weak self] _ in
            guard let self else { return }
            if UserDefaults.standard.data(forKey: key) != nil {
                observedVersion = self.updater.getBundleInfo(id: id).getVersionName()
            }
        }
        defer { NotificationCenter.default.removeObserver(observer) }

        let bundle = makeBundle(id: id, version: "7.8.9", status: .SUCCESS)
        XCTAssertTrue(updater.saveBundleInfo(id: id, bundle: bundle))
        XCTAssertEqual(observedVersion, "7.8.9")
        XCTAssertEqual(updater.getBundleInfo(id: id).getVersionName(), "7.8.9")
    }

    func testRawListReusesDecodedCacheForUnchangedSnapshotRows() throws {
        let id = String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(10))
        createdIds.append(id)
        let bundle = makeBundle(id: id, version: "3.1.4", status: .SUCCESS)
        XCTAssertTrue(updater.saveBundleInfo(id: id, bundle: bundle))

        let first = updater.getBundleInfo(id: id)
        let listed = updater.list(raw: true).first { $0.getId() == id }
        XCTAssertEqual(listed?.getVersionName(), "3.1.4")
        XCTAssertTrue(listed === first, "Raw list must reuse the decoded cache for an unchanged prefs row")
    }
}
