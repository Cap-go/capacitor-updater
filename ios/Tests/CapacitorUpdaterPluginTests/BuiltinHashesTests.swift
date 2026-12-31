import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

private final class TestableCapgoUpdater: CapgoUpdater {
    var builtinFolderOverride = FileManager.default.temporaryDirectory.appendingPathComponent("builtin-hashes-\(UUID().uuidString)")

    override func builtinFolderURL() -> URL {
        builtinFolderOverride
    }
}

final class BuiltinHashesTests: XCTestCase {
    private var implementation: TestableCapgoUpdater!
    private var builtinFolder: URL {
        implementation.builtinFolderOverride
    }

    override func setUpWithError() throws {
        try super.setUpWithError()
        CryptoCipher.setLogger(Logger(withTag: "BuiltinHashesTests", options: Logger.Options(level: .silent)))
        implementation = TestableCapgoUpdater()
        try FileManager.default.createDirectory(at: builtinFolder, withIntermediateDirectories: true)
    }

    override func tearDown() {
        try? FileManager.default.removeItem(at: builtinFolder)
        implementation = nil
        CryptoCipher.setLogger(Logger.quietForTests())
        super.tearDown()
    }

    private func writeHashTable(files: [String: String], sizes: [String: Int64]? = nil) throws {
        var filesPayload: [String: Any] = [:]
        for (key, hash) in files {
            if let size = sizes?[key] {
                filesPayload[key] = ["sha256": hash, "size": size]
            } else {
                let fileURL = builtinFolder.appendingPathComponent(key)
                if FileManager.default.fileExists(atPath: fileURL.path),
                   let fileSize = try? fileURL.resourceValues(forKeys: [.fileSizeKey]).fileSize {
                    filesPayload[key] = ["sha256": hash, "size": Int64(fileSize)]
                } else {
                    filesPayload[key] = ["sha256": hash]
                }
            }
        }
        let payload: [String: Any] = ["files": filesPayload]
        let data = try JSONSerialization.data(withJSONObject: payload)
        try data.write(to: builtinFolder.appendingPathComponent(CapgoUpdater.builtinHashesFileName))
    }

    func testDownloadManifestLoadsBuiltinTableOnlyAfterCacheMiss() throws {
        implementation.setLogger(Logger.quietForTests())
        defer { implementation.shutdown() }
        let server = try LoopbackHTTPServer()
        defer { server.stop() }
        server.respond { _ in .init(status: 404, body: Data()) }
        implementation.httpsOnly = false

        let manager = FileManager.default
        let cache = manager.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("capgo_downloads")
        try manager.createDirectory(at: cache, withIntermediateDirectories: true)
        let prefix = UUID().uuidString
        let names = ["\(prefix).js", "\(prefix)-legacy.js.br", "\(prefix)-one.js", "\(prefix)-two.js"]
        let payload = Data(prefix.utf8)
        let hasher = CryptoCipher.RunningChecksum()
        hasher.update(payload)
        let hash = hasher.hex()
        let cached = names.prefix(2).map { cache.appendingPathComponent("\(hash)_\($0)") }
        defer {
            for file in cached { try? manager.removeItem(at: file) }
        }
        for file in cached { try payload.write(to: file) }
        for name in names.suffix(2) { try payload.write(to: builtinFolder.appendingPathComponent(name)) }
        try writeHashTable(files: [names[2]: hash, names[3]: hash])

        let manifest = names.map { ManifestEntry(file_name: $0, file_hash: hash, download_url: server.baseURL.absoluteString) }
        for (entries, expectedLoads) in [(Array(manifest.prefix(2)), 0), (manifest, 1)] {
            let bundle = try implementation.downloadManifest(manifest: entries, version: "1.0.\(expectedLoads)", sessionKey: "")
            defer { _ = implementation.delete(id: bundle.getId(), removeInfo: true) }
            XCTAssertEqual(implementation.builtinHashesTableLoadCount, expectedLoads)
            XCTAssertTrue(server.requests.isEmpty)
            let directory = try implementation.getBundleDirectory(id: bundle.getId())
            for entry in entries {
                let name = try XCTUnwrap(entry.file_name)
                let target = try CapgoUpdater.resolveManifestTargetPath(baseDirectory: directory, fileName: name)
                XCTAssertEqual(try Data(contentsOf: target), payload)
            }
        }
    }

    func testBuiltinTableKeepsValidRowsAlongsideInvalidSizes() throws {
        let hash = String(repeating: "a", count: 64)
        let files: [String: Any] = [
            "legacy.js": hash,
            "café.js": ["sha256": hash],
            "null.js": ["sha256": hash, "size": NSNull()],
            "exact.js": ["sha256": hash, "size": 1],
            "invalid.js": ["sha256": hash, "size": true]
        ]
        let data = try JSONSerialization.data(withJSONObject: ["files": files])
        try data.write(to: builtinFolder.appendingPathComponent(CapgoUpdater.builtinHashesFileName))

        let manifest = try files.keys.map { name in
            let url = builtinFolder.appendingPathComponent(name)
            try Data("x".utf8).write(to: url)
            let expected = name == "invalid.js" ? CryptoCipher.calcChecksum(filePath: url) : hash
            return ManifestEntry(file_name: name, file_hash: expected, download_url: nil)
        }
        XCTAssertTrue(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").isEmpty)
        XCTAssertEqual(implementation.builtinHashesTableLoadCount, 1)
    }

    func testGetMissingBundleFilesFallsBackToHashingWhenTableSizeStale() throws {
        let content = "stale size row \(UUID().uuidString)"
        let fileURL = builtinFolder.appendingPathComponent("index.html")
        try content.write(to: fileURL, atomically: true, encoding: .utf8)
        let hash = CryptoCipher.calcChecksum(filePath: fileURL)
        let tableHash = String(repeating: "b", count: 64)
        let staleSize = Int64((try fileURL.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0) + 99)
        try writeHashTable(files: ["index.html": tableHash], sizes: ["index.html": staleSize])
        let manifest = [
            ManifestEntry(file_name: "index.html", file_hash: hash, download_url: nil)
        ]
        XCTAssertTrue(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").isEmpty)
    }

    func testGetMissingBundleFilesUsesHashTableWithoutReadingBuiltinFile() throws {
        let content = "table match \(UUID().uuidString)"
        let fileURL = builtinFolder.appendingPathComponent("index.html")
        try content.write(to: fileURL, atomically: true, encoding: .utf8)
        let expectedHash = String(repeating: "a", count: 64)
        try writeHashTable(files: ["index.html": expectedHash])
        let manifest = [
            ManifestEntry(file_name: "index.html", file_hash: expectedHash, download_url: nil)
        ]
        XCTAssertTrue(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").isEmpty)
    }

    func testGetMissingBundleFilesReportsMissingWhenTableMatchesButFileAbsent() throws {
        let expectedHash = String(repeating: "a", count: 64)
        try writeHashTable(files: ["index.html": expectedHash])
        let manifest = [
            ManifestEntry(file_name: "index.html", file_hash: expectedHash, download_url: nil)
        ]
        XCTAssertEqual(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").count, 1)
    }

    func testGetMissingBundleFilesReportsMissingWhenHashTableDisagrees() throws {
        let content = "table mismatch \(UUID().uuidString)"
        let fileURL = builtinFolder.appendingPathComponent("index.html")
        try content.write(to: fileURL, atomically: true, encoding: .utf8)
        let manifestHash = CryptoCipher.calcChecksum(filePath: fileURL)
        let tableHash = String(repeating: "b", count: 64)
        try writeHashTable(files: ["index.html": tableHash])
        let manifest = [
            ManifestEntry(file_name: "index.html", file_hash: manifestHash, download_url: nil)
        ]
        XCTAssertEqual(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").count, 1)
    }

    func testGetMissingBundleFilesFallsBackToHashingWhenPathNotInTable() throws {
        let content = "fallback content \(UUID().uuidString)"
        let fileURL = builtinFolder.appendingPathComponent("app.js")
        try content.write(to: fileURL, atomically: true, encoding: .utf8)
        let hash = CryptoCipher.calcChecksum(filePath: fileURL)
        try writeHashTable(files: ["other.js": hash])
        let manifest = [
            ManifestEntry(file_name: "app.js", file_hash: hash, download_url: nil)
        ]
        XCTAssertTrue(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").isEmpty)
    }

    func testBuiltinTableAcceptsOnly64ASCIIHexDigits() throws {
        let mixed = String(repeating: "09aAfFbC", count: 8)
        let prefix = String(repeating: "a", count: 63)
        let invalid = [
            prefix, mixed + "0", prefix + "g", prefix + ":", prefix + "Ａ",
            prefix + "a\u{301}", prefix + "👩‍💻", String(repeating: "é", count: 32)
        ]
        var files: [String: Any] = ["mixed.js": mixed]
        try Data("different content".utf8).write(to: builtinFolder.appendingPathComponent("mixed.js"))
        var manifest = [ManifestEntry(file_name: "mixed.js", file_hash: mixed.lowercased(), download_url: nil)]
        for (index, hash) in invalid.enumerated() {
            let name = "invalid-\(index).js"
            let url = builtinFolder.appendingPathComponent(name)
            try Data(UUID().uuidString.utf8).write(to: url)
            files[name] = ["sha256": hash]
            // Invalid rows must fall back to the file checksum.
            manifest.append(ManifestEntry(file_name: name, file_hash: CryptoCipher.calcChecksum(filePath: url), download_url: nil))
        }
        let data = try JSONSerialization.data(withJSONObject: ["files": files])
        try data.write(to: builtinFolder.appendingPathComponent(CapgoUpdater.builtinHashesFileName))
        XCTAssertTrue(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").isEmpty)
    }

    func testGetMissingBundleFilesFallsBackWhenTableEntryIsMalformed() throws {
        let content = "malformed table \(UUID().uuidString)"
        let fileURL = builtinFolder.appendingPathComponent("index.html")
        try content.write(to: fileURL, atomically: true, encoding: .utf8)
        let hash = CryptoCipher.calcChecksum(filePath: fileURL)
        try writeHashTable(files: ["index.html": "not-a-sha256"])
        let manifest = [
            ManifestEntry(file_name: "index.html", file_hash: hash, download_url: nil)
        ]
        XCTAssertTrue(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").isEmpty)
    }

    func testGetMissingBundleFilesFallsBackWhenTableSizeIsMalformed() throws {
        let content = "malformed size \(UUID().uuidString)"
        let fileURL = builtinFolder.appendingPathComponent("index.html")
        try content.write(to: fileURL, atomically: true, encoding: .utf8)
        let hash = CryptoCipher.calcChecksum(filePath: fileURL)
        let tableHash = String(repeating: "c", count: 64)
        let table = "{\"files\":{\"index.html\":{\"sha256\":\"\(tableHash)\",\"size\":\"not-a-number\"}}}"
        try table.write(to: builtinFolder.appendingPathComponent(CapgoUpdater.builtinHashesFileName), atomically: true, encoding: .utf8)
        let manifest = [
            ManifestEntry(file_name: "index.html", file_hash: hash, download_url: nil)
        ]
        XCTAssertTrue(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").isEmpty)
    }

    func testGetMissingBundleFilesFallsBackWhenHashTableMissingOrMalformed() throws {
        let content = "no table \(UUID().uuidString)"
        let fileURL = builtinFolder.appendingPathComponent("index.html")
        try content.write(to: fileURL, atomically: true, encoding: .utf8)
        let hash = CryptoCipher.calcChecksum(filePath: fileURL)
        try "{ not json".write(to: builtinFolder.appendingPathComponent(CapgoUpdater.builtinHashesFileName), atomically: true, encoding: .utf8)
        let manifest = [
            ManifestEntry(file_name: "index.html", file_hash: hash, download_url: nil)
        ]
        XCTAssertTrue(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").isEmpty)
    }

    func testBuiltinHashesTableReadOnceAcrossManyLookupsAndUpdates() throws {
        let contentA = "entry a \(UUID().uuidString)"
        let contentB = "entry b \(UUID().uuidString)"
        let fileA = builtinFolder.appendingPathComponent("index.html")
        let fileB = builtinFolder.appendingPathComponent("app.js")
        try contentA.write(to: fileA, atomically: true, encoding: .utf8)
        try contentB.write(to: fileB, atomically: true, encoding: .utf8)
        let hashA = String(repeating: "d", count: 64)
        let hashB = String(repeating: "e", count: 64)
        try writeHashTable(files: ["index.html": hashA, "app.js": hashB])

        for i in 0..<12 {
            let manifest = [
                ManifestEntry(file_name: "index.html", file_hash: hashA, download_url: nil),
                ManifestEntry(file_name: "app.js", file_hash: hashB, download_url: nil)
            ]
            if i.isMultiple(of: 2) {
                XCTAssertTrue(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").isEmpty)
            } else {
                _ = implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "")
            }
        }

        XCTAssertEqual(implementation.builtinHashesTableLoadCount, 1)
    }

    func testBuiltinHashesTableReadOnceWhenMissingOrMalformed() throws {
        let content = "no valid table \(UUID().uuidString)"
        let fileURL = builtinFolder.appendingPathComponent("index.html")
        try content.write(to: fileURL, atomically: true, encoding: .utf8)
        let hash = CryptoCipher.calcChecksum(filePath: fileURL)
        try "{ not json".write(to: builtinFolder.appendingPathComponent(CapgoUpdater.builtinHashesFileName), atomically: true, encoding: .utf8)

        for _ in 0..<8 {
            let manifest = [
                ManifestEntry(file_name: "index.html", file_hash: hash, download_url: nil)
            ]
            XCTAssertTrue(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").isEmpty)
        }

        XCTAssertEqual(implementation.builtinHashesTableLoadCount, 1)
    }

    func testGetMissingBundleFilesFallsBackWhenTableSizeIsBoolean() throws {
        let fileURL = builtinFolder.appendingPathComponent("index.html")
        try "x".write(to: fileURL, atomically: true, encoding: .utf8)
        let hash = CryptoCipher.calcChecksum(filePath: fileURL)
        let tableHash = String(repeating: "c", count: 64)
        for size in ["true", "-5", "0.5"] {
            let table = "{\"files\":{\"index.html\":{\"sha256\":\"\(tableHash)\",\"size\":\(size)}}}"
            try table.write(to: builtinFolder.appendingPathComponent(CapgoUpdater.builtinHashesFileName), atomically: true, encoding: .utf8)
            let manifest = [
                ManifestEntry(file_name: "index.html", file_hash: hash, download_url: nil)
            ]
            let updater = TestableCapgoUpdater()
            updater.builtinFolderOverride = builtinFolder
            XCTAssertTrue(updater.getMissingBundleFiles(manifest: manifest, sessionKey: "").isEmpty, "size \(size)")
        }
    }
}
