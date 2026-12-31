import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class ManifestRuntimePerfFixesTests: XCTestCase {
    private let shaA = String(repeating: "a", count: 64)

    override func tearDown() {
        CryptoCipher.setLogger(Logger.quietForTests())
        super.tearDown()
    }

    func testCacheReuseRejectsTruncatedReplacement() throws {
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

        CapgoUpdater.cleanupOldManifestPartials(in: cache, cutoff: cutoff)
        XCTAssertFalse(manager.fileExists(atPath: staleTemp.path))

        // A second updater publishes the verified file after the initial directory scan.
        let hash = "089001a35679a33ef3db0ca350db9b9a2f0136e0e327577b04b3b98127470961"
        let source = cache.appendingPathComponent("\(hash)_late.js")
        let destination = dest.appendingPathComponent("late.js")
        try Data("late".utf8).write(to: source, options: .atomic)
        let updater = CapgoUpdater()
        updater.setLogger(Logger.quietForTests())
        XCTAssertTrue(updater.tryCopyFromCache(from: source, to: destination, expectedHash: hash))
        XCTAssertEqual(try Data(contentsOf: destination), Data("late".utf8))

        try Data().write(to: source, options: .atomic)
        let rejected = dest.appendingPathComponent("rejected.js")
        XCTAssertFalse(updater.tryCopyFromCache(from: source, to: rejected, expectedHash: hash))
        XCTAssertFalse(manager.fileExists(atPath: rejected.path))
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

    func testCachedUserAgentInvalidatesBetweenComposedAndDecomposedUnicode() {
        let updater = CapgoUpdater()
        updater.pluginVersion = "8.1.0"
        updater.versionOs = "18.1"

        // Composed U+00E9 is ISO-8859-1 (kept); decomposed "e" + U+0301 strips U+0301 -> "e".
        // Swift considers "\u{00E9}" == "e\u{0301}" true, so setters must always invalidate.
        updater.appId = "caf\u{00E9}"
        XCTAssertEqual(updater.userAgent, "CapacitorUpdater/8.1.0 (caf\u{00E9}) ios/18.1")

        updater.appId = "cafe\u{0301}"
        XCTAssertEqual(updater.userAgent, "CapacitorUpdater/8.1.0 (cafe) ios/18.1")

        updater.appId = "caf\u{00E9}"
        XCTAssertEqual(updater.userAgent, "CapacitorUpdater/8.1.0 (caf\u{00E9}) ios/18.1")
    }

    func testCachedUserAgentIsThreadSafeUnderConcurrentReadsAndWrites() {
        let updater = CapgoUpdater()
        updater.appId = "com.example.initial"
        updater.pluginVersion = "8.0.0"
        updater.versionOs = "18.0"

        let iterations = 400
        let queue = DispatchQueue(label: "com.capgo.ua.stress", attributes: .concurrent)
        let group = DispatchGroup()

        for workerIndex in 0..<4 {
            group.enter()
            queue.async {
                for step in 0..<iterations {
                    if workerIndex % 2 == 0 {
                        updater.appId = "com.example.app.\(step % 5)"
                        updater.pluginVersion = "8.\(step % 3).0"
                        updater.versionOs = "18.\(step % 4)"
                    } else {
                        let header = updater.userAgent
                        XCTAssertTrue(header.hasPrefix("CapacitorUpdater/"))
                        XCTAssertTrue(header.contains("ios/18."))
                    }
                }
                group.leave()
            }
        }

        XCTAssertEqual(group.wait(timeout: .now() + 10), .success)
        updater.appId = "com.example.final"
        updater.pluginVersion = "8.9.0"
        updater.versionOs = "18.5"
        XCTAssertEqual(updater.userAgent, "CapacitorUpdater/8.9.0 (com.example.final) ios/18.5")
    }

    func testMakeJSONPostRequestUsesFreshUserAgentAfterWarmingUrlSession() throws {
        let updater = CapgoUpdater()
        updater.setLogger(Logger.quietForTests())
        updater.appId = "com.example.initial"
        updater.pluginVersion = "8.1.0"
        updater.versionOs = "18.1"

        // Warm cached urlSession without hitting the network (httpsOnly rejects plain http immediately).
        let blockedURL = try XCTUnwrap(URL(string: "http://example.invalid/warm"))
        let expectation = expectation(description: "blocked warm request completes")
        updater.startRawDataTask(URLRequest(url: blockedURL)) { _, _, _ in
            expectation.fulfill()
        }
        wait(for: [expectation], timeout: 5)

        let initialRequest = try updater.makeJSONPostRequest(urlString: "https://api.capgo.app/updates") { Data("{}".utf8) }.get()
        XCTAssertEqual(
            initialRequest.value(forHTTPHeaderField: "User-Agent"),
            "CapacitorUpdater/8.1.0 (com.example.initial) ios/18.1"
        )

        updater.appId = "com.example.updated"
        let updatedRequest = try updater.makeJSONPostRequest(urlString: "https://api.capgo.app/updates") { Data("{}".utf8) }.get()
        XCTAssertEqual(
            updatedRequest.value(forHTTPHeaderField: "User-Agent"),
            "CapacitorUpdater/8.1.0 (com.example.updated) ios/18.1"
        )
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
