import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class ManifestRuntimePerfFixesTests: XCTestCase {
    private let shaA = String(repeating: "a", count: 64)
    private let shaB = String(repeating: "b", count: 64)

    override func tearDown() {
        CryptoCipher.setLogger(Logger.quietForTests())
        super.tearDown()
    }

    func testCleanupReturnsLowercasedSnapshotAndValidatesHitsAndMisses() throws {
        let manager = FileManager.default
        let root = manager.temporaryDirectory.appendingPathComponent("perf-fixes-\(UUID().uuidString)", isDirectory: true)
        let cache = root.appendingPathComponent("cache", isDirectory: true)
        let dest = root.appendingPathComponent("dest", isDirectory: true)
        try manager.createDirectory(at: cache, withIntermediateDirectories: true)
        try manager.createDirectory(at: dest, withIntermediateDirectories: true)
        defer { try? manager.removeItem(at: root) }

        let cutoff = Date(timeIntervalSince1970: 1_700_000_000)
        let staleTemp = cache.appendingPathComponent("partial_old.tmp")
        try Data("old".utf8).write(to: staleTemp)
        try manager.setAttributes([.modificationDate: cutoff.addingTimeInterval(-10)], ofItemAtPath: staleTemp.path)

        let upperCacheName = "\(shaA)_App.JS"
        let upperCacheURL = cache.appendingPathComponent(upperCacheName)
        try Data("console.log(1);".utf8).write(to: upperCacheURL)

        let zeroURL = cache.appendingPathComponent("\(shaB)_zero.js")
        try Data().write(to: zeroURL)

        let rawSnapshot = try XCTUnwrap(CapgoUpdater.cleanupOldManifestPartials(in: cache, cutoff: cutoff))
        XCTAssertFalse(rawSnapshot.contains("partial_old.tmp"))
        XCTAssertTrue(rawSnapshot.contains(CapgoUpdater.cacheLookupKey(upperCacheName)))
        XCTAssertTrue(rawSnapshot.contains("\(shaB)_zero.js"))

        // Case-insensitive APFS lookup hits even with different casing in query URL.
        let snapshot = CapgoUpdater.ManifestCacheSnapshot(initialEntries: rawSnapshot, trackedWriteKeys: [])
        XCTAssertTrue(snapshot.mayContain(cache.appendingPathComponent("\(shaA)_app.js")))

        let updater = CapgoUpdater()
        updater.setLogger(Logger.quietForTests())

        let hitDest = dest.appendingPathComponent("app.js")
        XCTAssertTrue(updater.tryCopyFromCache(from: upperCacheURL, to: hitDest, expectedHash: shaA, cacheSnapshot: snapshot))
        XCTAssertEqual(try String(contentsOf: hitDest, encoding: .utf8), "console.log(1);")

        // Snapshot hit on 0-byte file with non-empty hash still fails live validation.
        let zeroDest = dest.appendingPathComponent("zero.js")
        XCTAssertFalse(updater.tryCopyFromCache(from: zeroURL, to: zeroDest, expectedHash: shaB, cacheSnapshot: snapshot))

        // Untracked file created after snapshot is skipped in O(1).
        let lateURL = cache.appendingPathComponent("\(shaB)_late.js")
        try Data("late".utf8).write(to: lateURL)
        XCTAssertFalse(snapshot.mayContain(lateURL))
        let lateDest = dest.appendingPathComponent("late.js")
        XCTAssertFalse(updater.tryCopyFromCache(from: lateURL, to: lateDest, expectedHash: shaB, cacheSnapshot: snapshot))
    }

    func testSnapshotHandlesDuplicateManifestWritesAndUnreadableDirFallback() throws {
        let manager = FileManager.default
        let root = manager.temporaryDirectory.appendingPathComponent("perf-fixes-dup-\(UUID().uuidString)", isDirectory: true)
        let cache = root.appendingPathComponent("cache", isDirectory: true)
        let dest = root.appendingPathComponent("dest", isDirectory: true)
        try manager.createDirectory(at: cache, withIntermediateDirectories: true)
        try manager.createDirectory(at: dest, withIntermediateDirectories: true)
        defer { try? manager.removeItem(at: root) }

        let updater = CapgoUpdater()
        updater.setLogger(Logger.quietForTests())

        let dupURL = cache.appendingPathComponent("\(shaA)_dup.js")
        let snapshot = CapgoUpdater.ManifestCacheSnapshot(
            initialEntries: [],
            trackedWriteKeys: [CapgoUpdater.cacheLookupKey(dupURL.lastPathComponent)]
        )
        XCTAssertFalse(snapshot.mayContain(dupURL))
        try Data("dup-body".utf8).write(to: dupURL)
        snapshot.recordWritten(dupURL)
        XCTAssertTrue(snapshot.mayContain(dupURL))
        let dupDest = dest.appendingPathComponent("dup.js")
        XCTAssertTrue(updater.tryCopyFromCache(from: dupURL, to: dupDest, expectedHash: shaA, cacheSnapshot: snapshot))
        XCTAssertEqual(try String(contentsOf: dupDest, encoding: .utf8), "dup-body")

        // Unreadable/missing directory returns nil snapshot and falls back to live probe.
        let missingDir = root.appendingPathComponent("does-not-exist", isDirectory: true)
        XCTAssertNil(CapgoUpdater.cleanupOldManifestPartials(in: missingDir))
        let nilSnapshot = CapgoUpdater.ManifestCacheSnapshot(initialEntries: nil)
        XCTAssertTrue(nilSnapshot.mayContain(dupURL))
        let fallbackDest = dest.appendingPathComponent("dup-fallback.js")
        XCTAssertTrue(updater.tryCopyFromCache(from: dupURL, to: fallbackDest, expectedHash: shaA, cacheSnapshot: nilSnapshot))
    }

    func testCachedUserAgentUpdatesWhenInputsChangeAndPreservesSanitization() {
        let updater = CapgoUpdater()
        updater.appId = "com.example.app"
        updater.pluginVersion = "8.1.0"
        updater.versionOs = "18.1"

        XCTAssertEqual(updater.userAgent, CapgoUpdater.buildUserAgent(appId: "com.example.app", pluginVersion: "8.1.0", versionOs: "18.1"))
        XCTAssertEqual(updater.userAgent, "CapacitorUpdater/8.1.0 (com.example.app) ios/18.1")

        updater.appId = " com.example\r\nnext\u{0007} "
        XCTAssertEqual(updater.userAgent, "CapacitorUpdater/8.1.0 (com.examplenext) ios/18.1")

        updater.pluginVersion = "8.2.0\n"
        XCTAssertEqual(updater.userAgent, "CapacitorUpdater/8.2.0 (com.examplenext) ios/18.1")

        updater.versionOs = "18.4"
        XCTAssertEqual(updater.userAgent, "CapacitorUpdater/8.2.0 (com.examplenext) ios/18.4")

        updater.appId = ""
        updater.pluginVersion = "   "
        updater.versionOs = "\u{0000}"
        XCTAssertEqual(updater.userAgent, "CapacitorUpdater/unknown (unknown) ios/unknown")
    }

    func testLogChecksumInfoPreservesErrorAtInfoAndDebugMessagesAtDebug() {
        let infoLogger = Logger(withTag: "ChecksumInfoTest", options: Logger.Options(level: .info))
        var infoEntries: [(level: String, message: String)] = []
        infoLogger.setJSLogHandler { level, message in
            infoEntries.append((level, message))
        }
        CryptoCipher.setLogger(infoLogger)

        CryptoCipher.logChecksumInfo(label: "Expected", hexChecksum: shaA)
        CryptoCipher.logChecksumInfo(label: "Expected", hexChecksum: "")
        XCTAssertTrue(infoEntries.isEmpty, "Valid 64-char and empty checksums must not log at INFO")

        CryptoCipher.logChecksumInfo(label: "Expected", hexChecksum: "deadbeef")
        XCTAssertEqual(infoEntries.count, 1)
        XCTAssertEqual(infoEntries[0].level, "error")
        XCTAssertTrue(infoEntries[0].message.contains("Unknown checksum algorithm detected"))

        // CRLF pair has 2 UTF-8 bytes per grapheme (32 chars total for 64 bytes) and must still be flagged as unknown.
        infoEntries.removeAll()
        CryptoCipher.logChecksumInfo(label: "Expected", hexChecksum: String(repeating: "\r\n", count: 32))
        XCTAssertEqual(infoEntries.count, 1)
        XCTAssertEqual(infoEntries[0].level, "error")

        let debugLogger = Logger(withTag: "ChecksumDebugTest", options: Logger.Options(level: .debug))
        var debugEntries: [(level: String, message: String)] = []
        debugLogger.setJSLogHandler { level, message in
            debugEntries.append((level, message))
        }
        CryptoCipher.setLogger(debugLogger)

        CryptoCipher.logChecksumInfo(label: "Expected", hexChecksum: shaA)
        CryptoCipher.logChecksumInfo(label: "Expected", hexChecksum: "")
        CryptoCipher.logChecksumInfo(label: "Expected", hexChecksum: "deadbeef")

        XCTAssertEqual(debugEntries.count, 5)
        XCTAssertEqual(debugEntries[0].level, "debug")
        XCTAssertTrue(debugEntries[0].message.contains("Expected: SHA-256 hex format (length: 64 chars)"))
        XCTAssertEqual(debugEntries[1].level, "debug")
        XCTAssertTrue(debugEntries[1].message.contains("Expected: empty hex format (length: 0 chars)"))
        XCTAssertEqual(debugEntries[2].level, "debug")
        XCTAssertTrue(debugEntries[2].message.contains("Expected: unknown (8 hex chars) hex format (length: 8 chars)"))
        XCTAssertEqual(debugEntries[3].level, "error")
        XCTAssertTrue(debugEntries[3].message.contains("Unknown checksum algorithm detected"))
        XCTAssertEqual(debugEntries[4].level, "debug")
        XCTAssertTrue(debugEntries[4].message.contains("Char count: 8, Expected: 64 (SHA-256)"))
    }
}
