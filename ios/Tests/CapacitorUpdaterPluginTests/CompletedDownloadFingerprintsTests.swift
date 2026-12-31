import XCTest
@testable import CapacitorUpdaterPlugin

final class CompletedDownloadFingerprintsTests: XCTestCase {
    func testRetainedZipsSweepOnCrossingThenEverySixteenCompletions() {
        var store = CompletedDownloadFingerprints()
        var probes = 0
        for index in 0..<200 {
            let candidates = store.record(id: String(index), fingerprint: .zip)
            XCTAssertEqual(candidates.count, index.isMultiple(of: 16) ? index : 0)
            XCTAssertFalse(candidates.contains { $0.id == String(index) })
            probes += candidates.count
        }
        XCTAssertEqual(probes, 1248)
        XCTAssertEqual(store.ids.count, 200)
    }

    func testOnlyDeferredZipCandidatesNeedRevalidationBeforeManifestReuse() {
        var store = CompletedDownloadFingerprints()
        for index in 0..<17 {
            _ = store.record(id: String(index), fingerprint: .zip)
        }
        XCTAssertFalse(store.needsStorageCheckBeforeManifest(id: "0"))
        XCTAssertTrue(store.record(id: "latest", fingerprint: .zip).isEmpty)
        XCTAssertTrue(store.needsStorageCheckBeforeManifest(id: "0"))
        XCTAssertTrue(store.needsStorageCheckBeforeManifest(id: "16"))
        XCTAssertFalse(store.needsStorageCheckBeforeManifest(id: "latest"))
        XCTAssertFalse(store.needsStorageCheckBeforeManifest(id: "unknown"))
        store.removeValue(forKey: "0")
        XCTAssertFalse(store.needsStorageCheckBeforeManifest(id: "0"))
        _ = store.record(id: "16", fingerprint: .zip)
        XCTAssertFalse(store.needsStorageCheckBeforeManifest(id: "16"))
        XCTAssertTrue(store.needsStorageCheckBeforeManifest(id: "latest"))
        XCTAssertFalse(store.record(id: "manifest", fingerprint: .manifest([])).isEmpty)
        XCTAssertFalse(store.needsStorageCheckBeforeManifest(id: "latest"))
    }

    func testMixedPruningAndManualRemovalResetThreshold() {
        var store = CompletedDownloadFingerprints()
        for index in 0..<17 {
            _ = store.record(id: String(index), fingerprint: .zip)
        }
        for _ in 0..<15 {
            XCTAssertTrue(store.record(id: "16", fingerprint: .zip).isEmpty)
        }
        let candidates = store.record(id: "16", fingerprint: .zip)
        for candidate in candidates where candidate.id != "0" {
            store.removeIfUnchanged(candidate)
        }
        XCTAssertEqual(store.ids, ["0", "16"])
        for index in 1...15 {
            _ = store.record(id: String(index), fingerprint: .zip)
        }
        store.removeValue(forKey: "0")
        XCTAssertNil(store["0"])
        XCTAssertEqual(store.record(id: "other", fingerprint: .zip).count, 16)
    }

    func testStaleOnlyChurnStaysBounded() {
        var store = CompletedDownloadFingerprints()
        for index in 0..<10000 {
            let id = String(index)
            for candidate in store.record(id: id, fingerprint: .zip) {
                store.removeIfUnchanged(candidate)
            }
            XCTAssertLessThanOrEqual(store.ids.count, 16)
            XCTAssertEqual(store[id], .zip)
        }
    }

    func testLargeManifestSweepsImmediatelyAndOnFollowingZip() {
        var store = CompletedDownloadFingerprints()
        for index in 0..<17 {
            _ = store.record(id: String(index), fingerprint: .zip)
        }
        let entries = (0..<10000).map { ManifestFingerprintEntry(targetPath: "file-\($0)", fileHash: "hash") }
        XCTAssertEqual(store.record(id: "manifest", fingerprint: .manifest(entries)).count, 17)
        let candidates = store.record(id: "zip", fingerprint: .zip)
        XCTAssertEqual(candidates.count, 18)
        for candidate in candidates where candidate.id == "manifest" {
            store.removeIfUnchanged(candidate)
        }
        XCTAssertNil(store["manifest"])
        XCTAssertTrue(store.record(id: "another", fingerprint: .zip).isEmpty)
    }

    func testOldStorageMissCannotRemoveReplacedOrRecreatedRecord() throws {
        var store = CompletedDownloadFingerprints()
        for index in 0..<16 {
            _ = store.record(id: String(index), fingerprint: .zip)
        }
        // Pause the sweep after storage probes and interleave two other downloads before applying it.
        let first = store.record(id: "new", fingerprint: .zip)
        let replaced = try XCTUnwrap(first.first { $0.id == "0" })
        let recreated = try XCTUnwrap(first.first { $0.id == "1" })
        _ = store.record(id: "0", fingerprint: .zip)
        store.removeValue(forKey: "1")
        _ = store.record(id: "1", fingerprint: .manifest([]))
        store.removeIfUnchanged(replaced)
        store.removeIfUnchanged(recreated)
        XCTAssertEqual(store["0"], .zip)
        XCTAssertEqual(store["1"], .manifest([]))
    }
}
