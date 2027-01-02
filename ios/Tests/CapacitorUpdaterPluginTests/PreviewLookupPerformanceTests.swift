import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class PreviewLookupPerformanceTests: XCTestCase {
    private final class CountingPreviewCapgoUpdater: CapgoUpdater {
        let isolatedLibraryDir: URL
        var currentBundleIdValue = "current-ok"
        var listCalls = 0
        var hasListedBundleEntryCalls = 0

        init(isolatedLibraryDir: URL) {
            self.isolatedLibraryDir = isolatedLibraryDir
            super.init()
        }

        override func getBundleDirectory(id: String) throws -> URL {
            try Self.resolveBundleDirectory(libraryDir: isolatedLibraryDir, bundleId: id)
        }

        override func getCurrentBundleId() -> String {
            currentBundleIdValue
        }

        override func list(raw: Bool = false) -> [BundleInfo] {
            listCalls += 1
            return super.list(raw: raw)
        }

        override func hasListedBundleEntry(id: String) -> Bool {
            hasListedBundleEntryCalls += 1
            return super.hasListedBundleEntry(id: id)
        }

        deinit {
            // SwiftLint required_deinit; no owned resources to release.
        }
    }

    private struct BundleFixture {
        let id: String
        let version: String
        let status: BundleStatus
        let createDir: Bool
        let createIndex: Bool
    }

    private let previewSessionsKey = "CapacitorUpdater.previewSessions"
    private let salt = String(UUID().uuidString.prefix(8))
    private var previousSessions: Any?
    private var tempLibraryDir: URL?
    private var seededIds: [String] = []

    override func setUpWithError() throws {
        try super.setUpWithError()
        previousSessions = UserDefaults.standard.object(forKey: previewSessionsKey)
        UserDefaults.standard.removeObject(forKey: previewSessionsKey)
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("capgo-preview-lookup-tests-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        tempLibraryDir = dir
    }

    override func tearDownWithError() throws {
        for id in seededIds {
            UserDefaults.standard.removeObject(forKey: "\(id)_info")
        }
        seededIds.removeAll()
        if let previousSessions {
            UserDefaults.standard.set(previousSessions, forKey: previewSessionsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: previewSessionsKey)
        }
        if let tempLibraryDir {
            try? FileManager.default.removeItem(at: tempLibraryDir)
        }
        try super.tearDownWithError()
    }

    private func seedBundle(updater: CountingPreviewCapgoUpdater, fixture: BundleFixture) throws {
        if fixture.createDir {
            let dir = try updater.getBundleDirectory(id: fixture.id)
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            if fixture.createIndex {
                try Data("<html></html>".utf8).write(to: dir.appendingPathComponent("index.html"))
            }
        }
        let info = BundleInfo(
            id: fixture.id,
            version: fixture.version,
            status: fixture.status,
            downloaded: Date(),
            checksum: "sum-\(fixture.id)"
        )
        try UserDefaults.standard.setObj(info, forKey: "\(fixture.id)_info")
        seededIds.append(fixture.id)
    }

    func testBundleExistsRejectsSymlinkedBundleDirectory() throws {
        let dir = try XCTUnwrap(tempLibraryDir)
        let updater = CountingPreviewCapgoUpdater(isolatedLibraryDir: dir)
        let realId = "\(salt)rl"
        let symlinkId = "\(salt)sy"
        try seedBundle(
            updater: updater,
            fixture: BundleFixture(id: realId, version: "1.0.0", status: .SUCCESS, createDir: true, createIndex: true)
        )

        let outsideTarget = dir.appendingPathComponent("outside-target")
        try FileManager.default.createDirectory(at: outsideTarget, withIntermediateDirectories: true)
        try Data("<html></html>".utf8).write(to: outsideTarget.appendingPathComponent("index.html"))

        let symlinkDest = try updater.getBundleDirectory(id: symlinkId)
        try FileManager.default.createDirectory(
            at: symlinkDest.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try FileManager.default.createSymbolicLink(at: symlinkDest, withDestinationURL: outsideTarget)
        try seedBundle(
            updater: updater,
            fixture: BundleFixture(
                id: symlinkId,
                version: "1.0.1",
                status: .SUCCESS,
                createDir: false,
                createIndex: false
            )
        )

        XCTAssertTrue(updater.bundleExists(id: realId))
        XCTAssertFalse(updater.bundleExists(id: symlinkId))
    }

    #if CAPGO_UPDATER_PREVIEW
    func testEmptyPreviewSessionsSkipsListAndEntryChecks() throws {
        let dir = try XCTUnwrap(tempLibraryDir)
        let updater = CountingPreviewCapgoUpdater(isolatedLibraryDir: dir)
        let plugin = CapacitorUpdaterPlugin()
        plugin.implementation = updater

        let previews = plugin.listPreviewInfos(cleanup: true)

        XCTAssertTrue(previews.isEmpty)
        XCTAssertEqual(updater.listCalls, 0)
        XCTAssertEqual(updater.hasListedBundleEntryCalls, 0)
    }

    func testPreviewLookupsMatchListParityWithoutScanningAllBundles() throws {
        let dir = try XCTUnwrap(tempLibraryDir)
        let updater = CountingPreviewCapgoUpdater(isolatedLibraryDir: dir)
        let currentId = "\(salt)cu"
        let pendingId = "\(salt)pe"
        let deletingId = "\(salt)dg"
        let errorId = "\(salt)er"
        let deletedId = "\(salt)de"
        let missingDirId = "\(salt)mi"
        let missingIndexId = "\(salt)ni"
        let mismatchId = "\(salt)mm"
        let builtinMismatchId = "\(salt)bm"
        updater.currentBundleIdValue = currentId

        let fixtures = [
            BundleFixture(id: currentId, version: "2.0.0", status: .SUCCESS, createDir: true, createIndex: true),
            BundleFixture(id: pendingId, version: "1.5.0", status: .PENDING, createDir: true, createIndex: true),
            BundleFixture(id: deletingId, version: "1.6.0", status: .DELETING, createDir: true, createIndex: true),
            BundleFixture(id: errorId, version: "1.1.0", status: .ERROR, createDir: true, createIndex: true),
            BundleFixture(id: deletedId, version: "1.2.0", status: .DELETED, createDir: true, createIndex: true),
            BundleFixture(id: missingDirId, version: "1.3.0", status: .SUCCESS, createDir: false, createIndex: false),
            BundleFixture(id: missingIndexId, version: "1.4.0", status: .SUCCESS, createDir: true, createIndex: false),
            BundleFixture(id: mismatchId, version: "1.7.0", status: .SUCCESS, createDir: true, createIndex: true),
            BundleFixture(id: builtinMismatchId, version: "1.8.0", status: .SUCCESS, createDir: true, createIndex: true)
        ]
        for fixture in fixtures {
            try seedBundle(updater: updater, fixture: fixture)
        }
        let mismatched = BundleInfo(
            id: "\(salt)xx",
            version: "1.7.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "sum-\(mismatchId)"
        )
        try UserDefaults.standard.setObj(mismatched, forKey: "\(mismatchId)_info")
        seededIds.append(mismatchId)
        let builtinMismatched = BundleInfo(
            id: BundleInfo.ID_BUILTIN,
            version: "1.8.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "sum-\(builtinMismatchId)"
        )
        try UserDefaults.standard.setObj(builtinMismatched, forKey: "\(builtinMismatchId)_info")
        seededIds.append(builtinMismatchId)

        UserDefaults.standard.set([
            BundleInfo.ID_BUILTIN: ["name": "Builtin", "lastUsedAt": "2026-01-01T00:00:00.000Z"],
            currentId: ["name": "Current", "lastUsedAt": "2026-01-03T00:00:00.000Z"],
            pendingId: ["name": "Pending", "lastUsedAt": "2026-01-02T00:00:00.000Z"],
            deletingId: ["name": "Deleting", "lastUsedAt": "2026-01-01T12:00:00.000Z"],
            errorId: ["name": "Error"],
            deletedId: ["name": "Deleted"],
            missingDirId: ["name": "MissingDir"],
            missingIndexId: ["name": "MissingIndex", "lastUsedAt": "2026-01-01T06:00:00.000Z"],
            mismatchId: ["name": "Mismatch"],
            builtinMismatchId: ["name": "BuiltinMismatch"]
        ], forKey: previewSessionsKey)

        let plugin = CapacitorUpdaterPlugin()
        plugin.implementation = updater
        plugin.previewSessionEnabled = true

        let previews = plugin.listPreviewInfos(cleanup: false)
        let listedIds = Set(previews.compactMap { $0["id"] as? String })
        XCTAssertEqual(listedIds, Set([BundleInfo.ID_BUILTIN, currentId, pendingId, deletingId, missingIndexId]))
        XCTAssertEqual(previews.first?["id"] as? String, currentId)
        XCTAssertEqual(previews.first?["isActive"] as? Bool, true)

        XCTAssertNotNil(plugin.storedPreviewInfo(id: BundleInfo.ID_BUILTIN))
        XCTAssertNotNil(plugin.storedPreviewInfo(id: currentId))
        XCTAssertNotNil(plugin.storedPreviewInfo(id: pendingId))
        XCTAssertNotNil(plugin.storedPreviewInfo(id: deletingId))
        XCTAssertNotNil(plugin.storedPreviewInfo(id: missingIndexId))
        XCTAssertNil(plugin.storedPreviewInfo(id: errorId))
        XCTAssertNil(plugin.storedPreviewInfo(id: deletedId))
        XCTAssertNil(plugin.storedPreviewInfo(id: missingDirId))
        XCTAssertNil(plugin.storedPreviewInfo(id: mismatchId))
        XCTAssertNil(plugin.storedPreviewInfo(id: builtinMismatchId))

        XCTAssertEqual(updater.listCalls, 0)
        XCTAssertGreaterThan(updater.hasListedBundleEntryCalls, 0)
    }
    #endif

    deinit {
        // SwiftLint required_deinit; no owned resources to release.
    }
}
