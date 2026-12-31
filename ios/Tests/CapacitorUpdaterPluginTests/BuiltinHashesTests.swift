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

extension BuiltinHashesTests {
    func testBuiltinFileHashMemoizesAcrossRepeatCallsWithoutHashTable() throws {
        let fileURL = builtinFolder.appendingPathComponent("bundle.js")
        try "memoized builtin content \(UUID().uuidString)".write(to: fileURL, atomically: true, encoding: .utf8)
        let validHash = CryptoCipher.calcChecksum(filePath: fileURL)
        let wrongHash = String(repeating: "f", count: 64)

        for idx in 0..<10 {
            let expected = idx.isMultiple(of: 2) ? validHash : wrongHash
            let missing = implementation.getMissingBundleFiles(
                manifest: [ManifestEntry(file_name: "bundle.js", file_hash: expected, download_url: nil)],
                sessionKey: ""
            )
            XCTAssertEqual(missing.isEmpty, idx.isMultiple(of: 2))
        }

        XCTAssertEqual(implementation.builtinFileHashComputeCount, 1)
    }

    func testBuiltinFileHashMemoInvalidatesOnContentChangeAndDeletion() throws {
        let fileURL = builtinFolder.appendingPathComponent("mutable.js")
        try "version one".write(to: fileURL, atomically: true, encoding: .utf8)
        let hashV1 = CryptoCipher.calcChecksum(filePath: fileURL)

        XCTAssertTrue(
            implementation.getMissingBundleFiles(
                manifest: [ManifestEntry(file_name: "mutable.js", file_hash: hashV1, download_url: nil)],
                sessionKey: ""
            ).isEmpty
        )
        XCTAssertEqual(implementation.builtinFileHashComputeCount, 1)

        // Atomic write updates inode, size, and mtime.
        try "version two with longer payload".write(to: fileURL, atomically: true, encoding: .utf8)
        let hashV2 = CryptoCipher.calcChecksum(filePath: fileURL)
        XCTAssertNotEqual(hashV1, hashV2)

        XCTAssertEqual(
            implementation.getMissingBundleFiles(
                manifest: [ManifestEntry(file_name: "mutable.js", file_hash: hashV1, download_url: nil)],
                sessionKey: ""
            ).count,
            1
        )
        XCTAssertTrue(
            implementation.getMissingBundleFiles(
                manifest: [ManifestEntry(file_name: "mutable.js", file_hash: hashV2, download_url: nil)],
                sessionKey: ""
            ).isEmpty
        )
        XCTAssertEqual(implementation.builtinFileHashComputeCount, 2)

        // Deleting the file must immediately report missing.
        try FileManager.default.removeItem(at: fileURL)
        XCTAssertEqual(
            implementation.getMissingBundleFiles(
                manifest: [ManifestEntry(file_name: "mutable.js", file_hash: hashV2, download_url: nil)],
                sessionKey: ""
            ).count,
            1
        )
    }

    func testBuiltinFileHashMemoInvalidatesOnSameSizeRewriteRestoringMtime() throws {
        let fileURL = builtinFolder.appendingPathComponent("same-size.js")
        let initial = "same-size-initial-payload"
        try initial.write(to: fileURL, atomically: true, encoding: .utf8)
        let hashV1 = CryptoCipher.calcChecksum(filePath: fileURL)
        var beforeStat = Darwin.stat()
        XCTAssertEqual(stat(fileURL.path, &beforeStat), 0)
        XCTAssertTrue(
            implementation.getMissingBundleFiles(
                manifest: [ManifestEntry(file_name: "same-size.js", file_hash: hashV1, download_url: nil)],
                sessionKey: ""
            ).isEmpty
        )
        XCTAssertEqual(implementation.builtinFileHashComputeCount, 1)

        // In-place same-size overwrite restoring exact nanosecond mtime must still invalidate via ctime.
        let replacement = String(repeating: "z", count: initial.utf8.count)
        let handle = try FileHandle(forWritingTo: fileURL)
        try handle.seek(toOffset: 0)
        try handle.write(contentsOf: Data(replacement.utf8))
        try handle.close()
        var restoredTimes = [beforeStat.st_atimespec, beforeStat.st_mtimespec]
        XCTAssertEqual(utimensat(AT_FDCWD, fileURL.path, &restoredTimes, 0), 0)
        var afterStat = Darwin.stat()
        XCTAssertEqual(stat(fileURL.path, &afterStat), 0)
        XCTAssertEqual(afterStat.st_ino, beforeStat.st_ino)
        XCTAssertEqual(afterStat.st_size, beforeStat.st_size)
        XCTAssertEqual(afterStat.st_mtimespec.tv_sec, beforeStat.st_mtimespec.tv_sec)
        XCTAssertEqual(afterStat.st_mtimespec.tv_nsec, beforeStat.st_mtimespec.tv_nsec)
        XCTAssertTrue(
            afterStat.st_ctimespec.tv_sec != beforeStat.st_ctimespec.tv_sec ||
                afterStat.st_ctimespec.tv_nsec != beforeStat.st_ctimespec.tv_nsec
        )

        let hashV2 = CryptoCipher.calcChecksum(filePath: fileURL)
        XCTAssertNotEqual(hashV1, hashV2)
        XCTAssertEqual(
            implementation.getMissingBundleFiles(
                manifest: [ManifestEntry(file_name: "same-size.js", file_hash: hashV1, download_url: nil)],
                sessionKey: ""
            ).count,
            1
        )
        XCTAssertTrue(
            implementation.getMissingBundleFiles(
                manifest: [ManifestEntry(file_name: "same-size.js", file_hash: hashV2, download_url: nil)],
                sessionKey: ""
            ).isEmpty
        )
        XCTAssertEqual(implementation.builtinFileHashComputeCount, 2)
    }

    func testBuiltinFileHashMemoRespectsSymlinkTargetChangesAndBoundedCap() throws {
        XCTAssertEqual(CapgoUpdater.defaultMaxCachedBuiltinFileHashes, 4096)

        let targetURL = builtinFolder.appendingPathComponent("target.txt")
        let linkURL = builtinFolder.appendingPathComponent("alias.txt")
        try "symlink-v1".write(to: targetURL, atomically: true, encoding: .utf8)
        try FileManager.default.createSymbolicLink(at: linkURL, withDestinationURL: targetURL)
        let hashV1 = CryptoCipher.calcChecksum(filePath: targetURL)

        XCTAssertTrue(
            implementation.getMissingBundleFiles(
                manifest: [ManifestEntry(file_name: "alias.txt", file_hash: hashV1, download_url: nil)],
                sessionKey: ""
            ).isEmpty
        )
        try "symlink-v2-updated".write(to: targetURL, atomically: true, encoding: .utf8)
        let hashV2 = CryptoCipher.calcChecksum(filePath: targetURL)
        XCTAssertEqual(
            implementation.getMissingBundleFiles(
                manifest: [ManifestEntry(file_name: "alias.txt", file_hash: hashV1, download_url: nil)],
                sessionKey: ""
            ).count,
            1
        )
        XCTAssertTrue(
            implementation.getMissingBundleFiles(
                manifest: [ManifestEntry(file_name: "alias.txt", file_hash: hashV2, download_url: nil)],
                sessionKey: ""
            ).isEmpty
        )

        // Enforce bounded cache capacity.
        let bounded = TestableCapgoUpdater()
        bounded.builtinFolderOverride = builtinFolder
        bounded.maxCachedBuiltinFileHashes = 3
        for idx in 0..<6 {
            let name = "cap_\(idx).js"
            let url = builtinFolder.appendingPathComponent(name)
            try "payload-\(idx)".write(to: url, atomically: true, encoding: .utf8)
            let fileHash = CryptoCipher.calcChecksum(filePath: url)
            XCTAssertTrue(
                bounded.getMissingBundleFiles(
                    manifest: [ManifestEntry(file_name: name, file_hash: fileHash, download_url: nil)],
                    sessionKey: ""
                ).isEmpty
            )
            XCTAssertLessThanOrEqual(bounded.cachedBuiltinFileHashCount, 3)
        }
    }
}
