import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

/// Overrides builtinFolderURL() with a writable temp directory — the real app
/// bundle (Bundle.main) is read-only at test-runtime, so tests can't write
/// fixture files there directly.
private final class TestableCapgoUpdater: CapgoUpdater {
    var builtinFolderOverride = FileManager.default.temporaryDirectory.appendingPathComponent("populate-delta-cache-builtin-\(UUID().uuidString)")
    var bundleDirectoryOverride: URL?

    override func builtinFolderURL() -> URL {
        builtinFolderOverride
    }

    override func getBundleDirectory(id: String) throws -> URL {
        if let bundleDirectoryOverride {
            return bundleDirectoryOverride
        }
        return try super.getBundleDirectory(id: id)
    }
}

final class PopulateDeltaCacheTests: XCTestCase {
    private var implementation: TestableCapgoUpdater!
    private var bundleId: String!
    private var bundleDir: URL!
    private var registeredCacheFiles: [URL] = []
    private let cacheFolder = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first!.appendingPathComponent("capgo_downloads")
    private var builtinFolder: URL {
        implementation.builtinFolderOverride
    }

    // Loaded from the same RSA fixture native-contract-tests/crypto-rsa.json uses
    // (see RsaContractTests.swift), so the encrypted-manifest path is exercised
    // against real contract data rather than an invented key/ciphertext pair.
    private enum Fixture {
        static let contract: [String: Any] = {
            guard let url = try? locateContractFile(),
                  let data = try? Data(contentsOf: url),
                  let value = try? JSONSerialization.jsonObject(with: data),
                  let dict = value as? [String: Any] else {
                XCTFail("Unable to load RSA contract fixture")
                return [:]
            }
            return dict
        }()

        static var publicKeyPem: String {
            contract["publicKeyPem"] as? String ?? ""
        }

        static var firstDecryptChecksumCase: (checksumHex: String, decryptedHex: String) {
            guard let cases = contract["decryptChecksum"] as? [[String: Any]],
                  let first = cases.first,
                  let input = first["input"] as? [String: Any],
                  let expect = first["expect"] as? [String: Any],
                  let checksumHex = input["checksumHex"] as? String,
                  let decryptedHex = expect["decryptedHex"] as? String else {
                XCTFail("Missing decryptChecksum fixture case")
                return ("", "")
            }
            return (checksumHex, decryptedHex)
        }

        private static func locateContractFile() throws -> URL {
            let fileManager = FileManager.default
            let roots = [
                URL(fileURLWithPath: fileManager.currentDirectoryPath),
                URL(fileURLWithPath: #filePath)
            ]
            for root in roots {
                var current = root
                while current.path != "/" {
                    let candidate = current
                        .appendingPathComponent("native-contract-tests")
                        .appendingPathComponent("crypto-rsa.json")
                    if fileManager.fileExists(atPath: candidate.path) {
                        return candidate
                    }
                    current.deleteLastPathComponent()
                }
            }
            throw NSError(domain: "PopulateDeltaCacheTests", code: 1, userInfo: [NSLocalizedDescriptionKey: "crypto-rsa.json not found"])
        }
    }

    override func setUpWithError() throws {
        try super.setUpWithError()
        let logger = Logger(withTag: "PopulateDeltaCacheTests", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(logger)
        implementation = TestableCapgoUpdater()
        implementation.setLogger(logger)
        bundleId = "delta-cache-\(UUID().uuidString)"
        bundleDir = try implementation.getBundleDirectory(id: bundleId)
        try FileManager.default.createDirectory(at: bundleDir, withIntermediateDirectories: true)
    }

    override func tearDown() {
        if implementation != nil {
            try? FileManager.default.removeItem(at: bundleDir)
        }
        try? FileManager.default.removeItem(at: builtinFolder)
        for file in registeredCacheFiles {
            try? FileManager.default.removeItem(at: file)
        }
        registeredCacheFiles = []
        implementation = nil
        // CryptoCipher's logger is shared/static with no getter to snapshot the prior
        // value, so restore a normal (non-silent) default rather than leaving other
        // test suites silenced by this one.
        CryptoCipher.setLogger(Logger.quietForTests())
        super.tearDown()
    }

    private enum FixtureError: Error {
        case writeFailed(String)
    }

    @discardableResult
    private func write(_ content: String, named name: String, in directory: URL) throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let url = directory.appendingPathComponent(name)
        guard let data = content.data(using: .utf8) else {
            throw FixtureError.writeFailed("Could not encode fixture content for \(name)")
        }
        try data.write(to: url)
        return url
    }

    /// Computes the cache path for (hash, name), clears any stale entry left over from
    /// an unrelated run (content/hash is deterministic, so paths can collide across
    /// runs), and registers it for teardown cleanup regardless of test outcome.
    private func expectedCacheFile(hash: String, name: String) -> URL {
        let file = cacheFolder.appendingPathComponent("\(hash)_\(name)")
        try? FileManager.default.removeItem(at: file)
        registeredCacheFiles.append(file)
        return file
    }

    func testManifestProgressIsMonotonicAndDoesNotRepeatPercentages() throws {
        let updater = try XCTUnwrap(implementation)
        updater.setLogger(Logger(withTag: "manifest-progress-test", options: Logger.Options(level: .silent)))
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        let content = "<html>progress-\(UUID().uuidString)</html>"
        let source = try write(content, named: "source.html", in: bundleDir)
        let hash = CryptoCipher.calcChecksum(filePath: source)
        var entries: [ManifestEntry] = []
        for index in 0..<120 {
            let name = index == 0 ? "index.html" : "file-\(index).txt"
            try Data(content.utf8).write(to: expectedCacheFile(hash: hash, name: name))
            entries.append(ManifestEntry(file_name: name, file_hash: hash, download_url: "https://cached-fixture.invalid/\(name)"))
        }
        let completed = expectation(description: "manifest completed")
        var percents: [Int] = []
        var installedId: String?
        updater.notifyDownloadRaw = { _, percent, _, bundle in
            percents.append(percent)
            if percent == 100 {
                installedId = bundle?.getId()
                completed.fulfill()
            }
        }
        let manifest = entries
        DispatchQueue.global().async {
            do {
                _ = try updater.downloadManifest(manifest: manifest, version: "progress-test", sessionKey: "")
            } catch {
                DispatchQueue.main.async {
                    XCTFail("Manifest failed: \(error)")
                    completed.fulfill()
                }
            }
        }
        wait(for: [completed], timeout: 10)
        if let installedId { _ = updater.delete(id: installedId) }
        XCTAssertEqual(percents.first, 0)
        XCTAssertEqual(percents.last, 100)
        XCTAssertEqual(percents, percents.sorted())
        XCTAssertEqual(Set(percents).count, percents.count)
        XCTAssertLessThanOrEqual(percents.count, 63)
    }

    // MARK: - manifestHashLookup

    func testManifestHashLookupStripsBrotliSuffixAndReturnsPlainHash() {
        let manifest = [
            ManifestEntry(file_name: "assets/app.js.br", file_hash: "plainhash", download_url: nil)
        ]

        let lookup = implementation.manifestHashLookup(manifest: manifest, sessionKey: "")

        XCTAssertEqual(lookup["assets/app.js"]?.hash, "plainhash")
        XCTAssertEqual(lookup["assets/app.js"]?.originalFileName, "assets/app.js.br")
        XCTAssertNil(lookup["assets/app.js.br"])
    }

    func testManifestHashLookupDecryptsEncryptedManifestHashes() {
        let (checksumHex, decryptedHex) = Fixture.firstDecryptChecksumCase
        implementation.setPublicKey(Fixture.publicKeyPem)
        let manifest = [
            ManifestEntry(file_name: "index.html", file_hash: checksumHex, download_url: nil)
        ]

        let lookup = implementation.manifestHashLookup(manifest: manifest, sessionKey: "a:b")

        XCTAssertEqual(lookup["index.html"]?.hash, decryptedHex)
    }

    func testManifestHashLookupSkipsEntriesMissingFileNameOrHash() {
        let manifest = [
            ManifestEntry(file_name: nil, file_hash: "hash", download_url: nil),
            ManifestEntry(file_name: "no-hash.js", file_hash: nil, download_url: nil)
        ]

        XCTAssertTrue(implementation.manifestHashLookup(manifest: manifest, sessionKey: "").isEmpty)
    }

    // MARK: - populateDeltaCache: (a) reuse manifest hashes instead of re-hashing

    func testPopulateDeltaCacheReusesManifestHashInsteadOfRecomputing() throws {
        let fileURL = try write("hello world \(bundleId!)", named: "app.js", in: bundleDir)
        let realHash = CryptoCipher.calcChecksum(filePath: fileURL)
        let manifestHash = "deliberately-different-\(realHash)"
        let manifest = [
            ManifestEntry(file_name: "app.js", file_hash: manifestHash, download_url: nil)
        ]
        let manifestCacheFile = expectedCacheFile(hash: manifestHash, name: "app.js")
        let realCacheFile = expectedCacheFile(hash: realHash, name: "app.js")

        implementation.populateDeltaCache(for: bundleId, manifest: manifest, sessionKey: "")

        XCTAssertTrue(FileManager.default.fileExists(atPath: manifestCacheFile.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: realCacheFile.path))
    }

    func testPopulateDeltaCacheFallsBackToRealHashWhenNoManifestEntry() throws {
        let fileURL = try write("hello world \(bundleId!)", named: "app.js", in: bundleDir)
        let realHash = CryptoCipher.calcChecksum(filePath: fileURL)
        let realCacheFile = expectedCacheFile(hash: realHash, name: "app.js")

        implementation.populateDeltaCache(for: bundleId)

        XCTAssertTrue(FileManager.default.fileExists(atPath: realCacheFile.path))
    }

    func testCachedZipSkipsBuiltinHashTable() throws {
        let file = try write("cached \(bundleId!)", named: "cached.js", in: bundleDir)
        let cached = expectedCacheFile(hash: CryptoCipher.calcChecksum(filePath: file), name: "cached.js")
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        try FileManager.default.linkItem(at: file, to: cached)

        implementation.populateDeltaCache(
            for: bundleId,
            precomputedHashes: ["cached.js": CryptoCipher.calcChecksum(filePath: file)]
        )
        XCTAssertEqual(implementation.builtinHashesTableLoadCount, 0)
        implementation.populateDeltaCache(for: bundleId)

        XCTAssertEqual(implementation.builtinHashesTableLoadCount, 0)
        XCTAssertEqual(try Data(contentsOf: cached), try Data(contentsOf: file))
    }

    func testZipWithCachedIndexAndNewAssetsSkipsBuiltinTable() throws {
        let index = try write("cached \(bundleId!)", named: "index.html", in: bundleDir)
        try write("older", named: "index.html", in: builtinFolder)
        let cached = expectedCacheFile(hash: CryptoCipher.calcChecksum(filePath: index), name: "index.html")
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        try FileManager.default.linkItem(at: index, to: cached)

        let fresh = try write("new \(bundleId!)", named: "app.js", in: bundleDir)
        let hash = CryptoCipher.calcChecksum(filePath: fresh)
        let added = expectedCacheFile(hash: hash, name: "app.js")
        // A stale legacy entry must not make a missing builtin reusable.
        let table = ["files": ["app.js": hash]]
        try JSONSerialization.data(withJSONObject: table).write(to: builtinFolder.appendingPathComponent(CapgoUpdater.builtinHashesFileName))

        implementation.populateDeltaCache(for: bundleId)

        XCTAssertEqual(implementation.builtinHashesTableLoadCount, 0)
        XCTAssertEqual(try Data(contentsOf: added), try Data(contentsOf: fresh))
        XCTAssertEqual(try Data(contentsOf: cached), try Data(contentsOf: index))
    }

    func testZipChecksSymlinkedBuiltinBeforeCaching() throws {
        let file = try write("shared \(bundleId!)", named: "app.js", in: bundleDir)
        let target = try write("shared \(bundleId!)", named: "target.js", in: builtinFolder)
        let link = builtinFolder.appendingPathComponent("app.js")
        try FileManager.default.createSymbolicLink(at: link, withDestinationURL: target)
        let cached = expectedCacheFile(hash: CryptoCipher.calcChecksum(filePath: file), name: "app.js")

        implementation.populateDeltaCache(for: bundleId)

        XCTAssertEqual(implementation.builtinHashesTableLoadCount, 1)
        XCTAssertFalse(FileManager.default.fileExists(atPath: cached.path))
    }

    func testPartiallyCachedZipStillChecksBuiltinAndCachesNewFiles() throws {
        let hit = try write("hit \(bundleId!)", named: "hit.js", in: bundleDir)
        let cached = expectedCacheFile(hash: CryptoCipher.calcChecksum(filePath: hit), name: "hit.js")
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        try FileManager.default.linkItem(at: hit, to: cached)
        let shared = try write("shared \(bundleId!)", named: "shared.js", in: bundleDir)
        try write("shared \(bundleId!)", named: "shared.js", in: builtinFolder)
        let builtin = expectedCacheFile(hash: CryptoCipher.calcChecksum(filePath: shared), name: "shared.js")
        let fresh = try write("new \(bundleId!)", named: "new.js", in: bundleDir)
        let added = expectedCacheFile(hash: CryptoCipher.calcChecksum(filePath: fresh), name: "new.js")

        implementation.populateDeltaCache(for: bundleId)

        XCTAssertEqual(implementation.builtinHashesTableLoadCount, 1)
        XCTAssertFalse(FileManager.default.fileExists(atPath: builtin.path))
        XCTAssertEqual(try Data(contentsOf: added), try Data(contentsOf: fresh))
        XCTAssertEqual(try Data(contentsOf: cached), try Data(contentsOf: hit))
    }

    // MARK: - populateDeltaCache: (b) skip caching builtin-origin files

    func testPopulateDeltaCacheSkipsFilesAlreadyAvailableFromBuiltin() throws {
        let content = "shared builtin content \(bundleId!)"
        let fileURL = try write(content, named: "shared.js", in: bundleDir)
        let realHash = CryptoCipher.calcChecksum(filePath: fileURL)
        try write(content, named: "shared.js", in: builtinFolder)
        let cacheFile = expectedCacheFile(hash: realHash, name: "shared.js")

        implementation.populateDeltaCache(for: bundleId)

        XCTAssertFalse(FileManager.default.fileExists(atPath: cacheFile.path))
    }

    func testPopulateDeltaCacheStillCachesFilesNotPresentInBuiltin() throws {
        let fileURL = try write("only in this bundle \(bundleId!)", named: "new.js", in: bundleDir)
        let realHash = CryptoCipher.calcChecksum(filePath: fileURL)
        let cacheFile = expectedCacheFile(hash: realHash, name: "new.js")

        implementation.populateDeltaCache(for: bundleId)

        XCTAssertTrue(FileManager.default.fileExists(atPath: cacheFile.path))
    }

    /// Regression test: brotli manifest entries are extracted without the `.br`
    /// suffix, while builtin assets are stored uncompressed. populateDeltaCache must
    /// resolve the builtin path the same way as isManifestEntryAvailableLocally.
    func testPopulateDeltaCacheSkipsBrotliFilesAlreadyAvailableFromBuiltin() throws {
        let content = "shared builtin content \(bundleId!)"
        let extractedFileURL = try write(content, named: "app.js", in: bundleDir.appendingPathComponent("assets"))
        let realHash = CryptoCipher.calcChecksum(filePath: extractedFileURL)
        try write(content, named: "app.js", in: builtinFolder.appendingPathComponent("assets"))
        let manifest = [
            ManifestEntry(file_name: "assets/app.js.br", file_hash: realHash, download_url: nil)
        ]
        let cacheFile = expectedCacheFile(hash: realHash, name: "app.js")

        implementation.populateDeltaCache(for: bundleId, manifest: manifest, sessionKey: "")

        XCTAssertFalse(FileManager.default.fileExists(atPath: cacheFile.path))
    }

    // MARK: - getMissingBundleFiles: trust hash-named cache without re-reading

    func testGetMissingBundleFilesTreatsHashNamedCacheAsReusable() throws {
        let hash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        let cacheFile = expectedCacheFile(hash: hash, name: "app.js")
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        // Content does not need to match the hash: the filename is the trust source
        // (checksum was verified when the cache entry was written).
        try "not-the-hashed-bytes".write(to: cacheFile, atomically: true, encoding: .utf8)
        let manifest = [
            ManifestEntry(file_name: "app.js", file_hash: hash, download_url: nil)
        ]

        let missing = implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "")

        XCTAssertTrue(missing.isEmpty)
    }

    func testGetMissingBundleFilesIgnoresEmptyHashNamedCache() throws {
        let hash = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        let cacheFile = expectedCacheFile(hash: hash, name: "app.js")
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        try Data().write(to: cacheFile)
        let manifest = [
            ManifestEntry(file_name: "app.js", file_hash: hash, download_url: nil)
        ]

        let missing = implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "")

        XCTAssertEqual(missing.count, 1)
        XCTAssertEqual(missing.first?.file_name, "app.js")
    }

    func testGetMissingBundleFilesReusesEmptyFileForEmptySha256() throws {
        let hash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        let cacheFile = expectedCacheFile(hash: hash, name: "empty.txt")
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        try Data().write(to: cacheFile)
        let manifest = [
            ManifestEntry(file_name: "empty.txt", file_hash: hash, download_url: nil)
        ]

        let missing = implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "")

        XCTAssertTrue(missing.isEmpty)
    }

    func testGetMissingBundleFilesRejectsUnsafeCacheHash() throws {
        let hash = "../evil"
        let cacheFile = expectedCacheFile(hash: hash, name: "app.js")
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        try "payload".write(to: cacheFile, atomically: true, encoding: .utf8)
        let manifest = [
            ManifestEntry(file_name: "app.js", file_hash: hash, download_url: nil)
        ]

        let missing = implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "")

        XCTAssertEqual(missing.count, 1)
    }

    func testGetMissingBundleFilesDoesNotTrustCrc32CacheHash() throws {
        let hash = "deadbeef"
        let cacheFile = expectedCacheFile(hash: hash, name: "app.js")
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        try "payload".write(to: cacheFile, atomically: true, encoding: .utf8)
        let manifest = [
            ManifestEntry(file_name: "app.js", file_hash: hash, download_url: nil)
        ]

        let missing = implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "")

        XCTAssertEqual(missing.count, 1)
    }

    func testGetMissingBundleFilesTreatsLegacyBrotliCacheNameAsReusable() throws {
        let hash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        let cacheFile = expectedCacheFile(hash: hash, name: "app.js.br")
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        try "legacy-brotli-cache".write(to: cacheFile, atomically: true, encoding: .utf8)
        let manifest = [
            ManifestEntry(file_name: "app.js.br", file_hash: hash, download_url: nil)
        ]

        let missing = implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "")

        XCTAssertTrue(missing.isEmpty)
    }
}

extension PopulateDeltaCacheTests {
    func testGetMissingBundleFilesReusesUncompressedBuiltinForBrotliEntry() throws {
        let testId = try XCTUnwrap(bundleId)
        let name = "\(testId).js"
        let source = try write("builtin \(testId)", named: name, in: builtinFolder.appendingPathComponent("assets"))
        let hash = CryptoCipher.calcChecksum(filePath: source)
        let manifest = [ManifestEntry(file_name: "assets/\(name).br", file_hash: hash, download_url: nil)]

        XCTAssertTrue(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").isEmpty)

        // A decoded filename match alone must not bypass checksum verification.
        try "different content".write(to: source, atomically: true, encoding: .utf8)
        XCTAssertEqual(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").count, 1)
    }

    func testDownloadManifestReusesSignedUncompressedBuiltinForBrotliEntry() throws {
        implementation.setLogger(Logger(withTag: "BrotliBuiltinTest", options: Logger.Options(level: .silent)))
        implementation.setPublicKey(Fixture.publicKeyPem)
        let name = "\(try XCTUnwrap(bundleId)).js"
        let source = try write("", named: name, in: builtinFolder.appendingPathComponent("assets"))
        let (signedHash, plainHash) = Fixture.firstDecryptChecksumCase
        XCTAssertEqual(CryptoCipher.calcChecksum(filePath: source), plainHash)
        let manifest = [ManifestEntry(
            file_name: "assets/\(name).br",
            file_hash: signedHash,
            // Invalid URL makes any attempted download fail immediately: this must reuse builtin.
            download_url: "http://["
        )]

        // Only checksum recovery is needed when builtin matches; no file/session decryption occurs.
        let result = try implementation.downloadManifest(manifest: manifest, version: "1.0.0", sessionKey: "a:b")
        defer {
            _ = implementation.delete(id: result.getId(), removeInfo: true)
            implementation.shutdown()
        }
        let destination = try implementation.getBundleDirectory(id: result.getId())
        XCTAssertEqual(try Data(contentsOf: destination.appendingPathComponent("assets/\(name)")), Data())
        XCTAssertFalse(FileManager.default.fileExists(atPath: destination.appendingPathComponent("assets/\(name).br").path))
    }

    func testMissingBrotliEntryCannotReuseFileOutsideBuiltin() throws {
        let name = "\(try XCTUnwrap(bundleId))-outside.js"
        let source = try write("outside", named: name, in: builtinFolder.deletingLastPathComponent())
        defer { try? FileManager.default.removeItem(at: source) }
        let hash = CryptoCipher.calcChecksum(filePath: source)
        let manifest = [ManifestEntry(file_name: "../\(name).br", file_hash: hash, download_url: nil)]

        XCTAssertEqual(implementation.getMissingBundleFiles(manifest: manifest, sessionKey: "").count, 1)
    }

    func testPopulateDeltaCacheResolvesSymlinkedBundleDirectory() throws {
        // Simulate physical iOS /var -> /private/var symlink mismatch where a parent directory
        // is a symlink with a different path prefix length than FileManager.enumerator's URLs.
        let tempRoot = FileManager.default.temporaryDirectory.appendingPathComponent("symlink-delta-\(UUID().uuidString)")
        let realParent = tempRoot.appendingPathComponent("real/nested/storage")
        let realBundle = realParent.appendingPathComponent("bundle")
        let shortLink = tempRoot.appendingPathComponent("s")
        try FileManager.default.createDirectory(at: realBundle, withIntermediateDirectories: true)
        try FileManager.default.createSymbolicLink(at: shortLink, withDestinationURL: realParent)
        defer { try? FileManager.default.removeItem(at: tempRoot) }

        let fileURL = try write("symlinked bundle content \(bundleId!)", named: "app.js", in: realBundle.appendingPathComponent("assets"))
        let realHash = CryptoCipher.calcChecksum(filePath: fileURL)
        let manifestHash = "symlink-reused-\(realHash)"
        let manifest = [
            ManifestEntry(file_name: "assets/app.js", file_hash: manifestHash, download_url: nil)
        ]
        let manifestCacheFile = expectedCacheFile(hash: manifestHash, name: "app.js")
        let realCacheFile = expectedCacheFile(hash: realHash, name: "app.js")

        implementation.bundleDirectoryOverride = shortLink.appendingPathComponent("bundle")
        defer { implementation.bundleDirectoryOverride = nil }
        implementation.populateDeltaCache(for: bundleId, manifest: manifest, sessionKey: "")

        XCTAssertTrue(FileManager.default.fileExists(atPath: manifestCacheFile.path), "symlinked bundle dir must match manifest hash")
        XCTAssertFalse(FileManager.default.fileExists(atPath: realCacheFile.path), "must not fall back to re-hashing")
    }

    func testDownloadManifestRejectsEmptyManifest() {
        implementation.setLogger(Logger(withTag: "PopulateDeltaCacheTests", options: Logger.Options(level: .silent)))
        XCTAssertThrowsError(try implementation.downloadManifest(manifest: [], version: "1.0.0", sessionKey: "")) { error in
            let nsError = error as NSError
            XCTAssertEqual(nsError.domain, "ManifestDownloadError")
            XCTAssertEqual(nsError.code, 4)
        }
    }

    func testInlineSha256MatchesExactFileHashesForParallelAndFlattenedZip() throws {
        let workDir = FileManager.default.temporaryDirectory.appendingPathComponent("inline-sha-par-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: workDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: workDir) }

        var writer = TestZipWriter()
        let multiChunk = Data((0..<40_000).map { UInt8(($0 * 31 + 7) & 0xff) })
        writer.addFile("bundle-root/index.html", Data("<html>parallel</html>".utf8), method: .deflate)
        writer.addFile("bundle-root/empty-stored.txt", Data(), method: .stored)
        writer.addFile("bundle-root/empty-deflated.txt", Data(), method: .deflate)
        writer.addFile("bundle-root/stored-multi.bin", multiChunk, method: .stored)
        writer.addFile("bundle-root/deflated-multi.bin", multiChunk, method: .deflate)
        // Larger than ExtractionScratch.oneShotMaxBytes (256 KiB) so the streaming inline-hash path runs.
        let streamingChunk = Data((0..<300_000).map { UInt8(($0 * 37 + 11) & 0xff) })
        writer.addFile("bundle-root/deflated-streaming.bin", streamingChunk, method: .deflate)
        for idx in 0..<32 {
            let body = Data("chunk-\(idx)-\(String(repeating: "a", count: idx * 17))".utf8)
            writer.addFile("bundle-root/assets/f\(idx).js", body, method: idx.isMultiple(of: 2) ? .deflate : .stored)
        }

        let zipURL = workDir.appendingPathComponent("bundle.zip")
        try writer.build().write(to: zipURL)
        let baseDir = workDir.appendingPathComponent("versions")
        let id = "inline-par-\(UUID().uuidString)"
        let hashes = try XCTUnwrap(
            implementation.saveDownloadedCollectingHashes(sourceZip: zipURL, id: id, base: baseDir, notify: false, bufferSize: 4096)
        )

        XCTAssertEqual(hashes.count, 38)
        XCTAssertNotNil(hashes["deflated-streaming.bin"])
        XCTAssertNotNil(hashes["index.html"])
        XCTAssertNotNil(hashes["empty-stored.txt"])
        XCTAssertNotNil(hashes["empty-deflated.txt"])
        XCTAssertNotNil(hashes["stored-multi.bin"])
        XCTAssertNotNil(hashes["deflated-multi.bin"])
        XCTAssertNil(hashes["bundle-root/index.html"])

        let extractedRoot = baseDir.appendingPathComponent(id)
        for (relPath, hash) in hashes {
            let diskURL = extractedRoot.appendingPathComponent(relPath)
            XCTAssertEqual(hash, CryptoCipher.calcChecksum(filePath: diskURL), "Hash mismatch for \(relPath)")
        }

        implementation.bundleDirectoryOverride = extractedRoot
        defer { implementation.bundleDirectoryOverride = nil }
        for (relPath, hash) in hashes {
            let name = (relPath as NSString).lastPathComponent
            _ = expectedCacheFile(hash: hash, name: name)
        }
        implementation.populateDeltaCache(for: id, precomputedHashes: hashes)
        for (relPath, hash) in hashes {
            let name = (relPath as NSString).lastPathComponent
            XCTAssertTrue(
                FileManager.default.fileExists(atPath: cacheFolder.appendingPathComponent("\(hash)_\(name)").path),
                "Expected cached entry for \(relPath)"
            )
        }
    }

    func testInlineSha256MatchesExactFileHashesForSerialZip() throws {
        let workDir = FileManager.default.temporaryDirectory.appendingPathComponent("inline-sha-seq-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: workDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: workDir) }

        var writer = TestZipWriter()
        let multiChunk = Data((0..<20_000).map { UInt8(($0 * 13 + 3) & 0xff) })
        writer.addFile("index.html", Data("<html>serial</html>".utf8), method: .deflate)
        writer.addFile("zero-stored.bin", Data(), method: .stored)
        writer.addFile("zero-deflated.bin", Data(), method: .deflate)
        writer.addFile("assets/multi-stored.bin", multiChunk, method: .stored)
        writer.addFile("assets/multi-deflated.bin", multiChunk, method: .deflate)
        // Larger than ExtractionScratch.oneShotMaxBytes (256 KiB) so the streaming inline-hash path runs.
        let streamingChunk = Data((0..<300_000).map { UInt8(($0 * 29 + 5) & 0xff) })
        writer.addFile("assets/streaming-deflated.bin", streamingChunk, method: .deflate)

        let zipURL = workDir.appendingPathComponent("small.zip")
        try writer.build().write(to: zipURL)
        let baseDir = workDir.appendingPathComponent("versions")
        let id = "inline-seq-\(UUID().uuidString)"
        let hashes = try XCTUnwrap(
            implementation.saveDownloadedCollectingHashes(sourceZip: zipURL, id: id, base: baseDir, notify: false, bufferSize: 4096)
        )

        XCTAssertEqual(hashes.count, 6)
        XCTAssertNotNil(hashes["assets/streaming-deflated.bin"])
        let extractedRoot = baseDir.appendingPathComponent(id)
        for (relPath, hash) in hashes {
            let diskURL = extractedRoot.appendingPathComponent(relPath)
            XCTAssertEqual(hash, CryptoCipher.calcChecksum(filePath: diskURL), "Serial hash mismatch for \(relPath)")
        }
    }

    func testPopulateDeltaCachePrecomputedSkipsBuiltinPreservesExistingAndRejectsSymlinks() throws {
        let sharedContent = "shared builtin content \(bundleId!)"
        let sharedFile = try write(sharedContent, named: "index.html", in: bundleDir)
        let sharedHash = CryptoCipher.calcChecksum(filePath: sharedFile)
        try write(sharedContent, named: "index.html", in: builtinFolder)

        let appFile = try write("console.log('app'); \(bundleId!)", named: "app.js", in: bundleDir)
        let realAppHash = CryptoCipher.calcChecksum(filePath: appFile)
        let precomputedAppHash = String(repeating: "1", count: 64)

        _ = try write("new-body-must-not-overwrite", named: "existing.js", in: bundleDir)
        let existingHash = String(repeating: "2", count: 64)
        let existingCache = expectedCacheFile(hash: existingHash, name: "existing.js")
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        try "sentinel-existing".write(to: existingCache, atomically: true, encoding: .utf8)

        _ = try write("hidden", named: ".hidden", in: bundleDir)
        let hiddenHash = String(repeating: "3", count: 64)

        let symlinkURL = bundleDir.appendingPathComponent("link.js")
        try FileManager.default.createSymbolicLink(at: symlinkURL, withDestinationURL: appFile)
        let symlinkHash = String(repeating: "4", count: 64)

        let sharedCache = expectedCacheFile(hash: sharedHash, name: "index.html")
        let precomputedCache = expectedCacheFile(hash: precomputedAppHash, name: "app.js")
        let realAppCache = expectedCacheFile(hash: realAppHash, name: "app.js")
        let hiddenCache = expectedCacheFile(hash: hiddenHash, name: ".hidden")
        let symlinkCache = expectedCacheFile(hash: symlinkHash, name: "link.js")

        implementation.populateDeltaCache(
            for: bundleId,
            precomputedHashes: [
                "index.html": sharedHash,
                "app.js": precomputedAppHash,
                "existing.js": existingHash,
                ".hidden": hiddenHash,
                "link.js": symlinkHash
            ]
        )

        XCTAssertFalse(FileManager.default.fileExists(atPath: sharedCache.path), "Builtin-matching file must be skipped")
        XCTAssertTrue(FileManager.default.fileExists(atPath: precomputedCache.path), "Precomputed hash must be used directly")
        XCTAssertFalse(FileManager.default.fileExists(atPath: realAppCache.path), "Must not re-hash file on disk")
        XCTAssertEqual(try String(contentsOf: existingCache, encoding: .utf8), "sentinel-existing", "Existing cache entry must not be overwritten")
        XCTAssertFalse(FileManager.default.fileExists(atPath: hiddenCache.path), "Hidden files must be skipped")
        XCTAssertFalse(FileManager.default.fileExists(atPath: symlinkCache.path), "Symlinks must not be cached")
    }

    func testFailedUnzipLeavesNoStoredHashes() throws {
        let workDir = FileManager.default.temporaryDirectory.appendingPathComponent("inline-sha-fail-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: workDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: workDir) }

        var writer = TestZipWriter()
        for idx in 0..<32 {
            writer.addFile("f\(idx).js", Data("payload-\(idx)".utf8), method: .deflate)
        }
        var corruptData = writer.build()
        let mid = corruptData.count / 2
        for idx in mid..<min(corruptData.count, mid + 64) {
            corruptData[idx] ^= 0xff
        }
        let zipURL = workDir.appendingPathComponent("corrupt.zip")
        try corruptData.write(to: zipURL)
        let id = "inline-fail-\(UUID().uuidString)"
        XCTAssertThrowsError(try implementation.saveDownloaded(sourceZip: zipURL, id: id, base: workDir.appendingPathComponent("versions"), notify: false))
        XCTAssertNil(implementation.takeExtractedHashes(for: id))
    }

    func testPrecomputedCacheKeepsCombiningMarkNamesAndSkipsHiddenCombiningMarks() throws {
        let visible = "\u{0301}app.js"
        let hidden = ".\u{0301}hidden"
        let visibleURL = try write("visible-\(bundleId!)", named: visible, in: bundleDir)
        let hiddenURL = try write("hidden-\(bundleId!)", named: hidden, in: bundleDir)
        let visibleHash = CryptoCipher.calcChecksum(filePath: visibleURL)
        let hiddenHash = CryptoCipher.calcChecksum(filePath: hiddenURL)
        let visibleCache = expectedCacheFile(hash: visibleHash, name: visible)
        let hiddenCache = expectedCacheFile(hash: hiddenHash, name: hidden)

        implementation.populateDeltaCache(
            for: bundleId,
            precomputedHashes: [visible: visibleHash, hidden: hiddenHash]
        )

        XCTAssertTrue(FileManager.default.fileExists(atPath: visibleCache.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: hiddenCache.path))
    }

    func testInlineSha256KeepsCombiningMarkNameAfterParallelExtract() throws {
        let workDir = FileManager.default.temporaryDirectory.appendingPathComponent("inline-sha-combining-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: workDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: workDir) }

        var writer = TestZipWriter()
        writer.addFile("index.html", Data("<html>combining</html>".utf8), method: .deflate)
        let combiningName = "\u{0301}app.js"
        let combiningBody = Data("combining-\(bundleId!)".utf8)
        writer.addFile(combiningName, combiningBody, method: .stored)
        for idx in 0..<32 {
            writer.addFile("assets/f\(idx).js", Data("payload-\(idx)".utf8), method: .deflate)
        }

        let zipURL = workDir.appendingPathComponent("bundle.zip")
        try writer.build().write(to: zipURL)
        let baseDir = workDir.appendingPathComponent("versions")
        let id = "inline-combining-\(UUID().uuidString)"
        let hashes = try XCTUnwrap(
            implementation.saveDownloadedCollectingHashes(sourceZip: zipURL, id: id, base: baseDir, notify: false, bufferSize: 4096)
        )
        XCTAssertEqual(hashes[combiningName], CryptoCipher.sha256Hex(combiningBody))
    }

    func testPopulateDeltaCacheParallelFallbackCachesLargeBundleWithoutPrecomputedHashes() throws {
        let assetsDir = bundleDir.appendingPathComponent("assets")
        var expected: [(String, URL)] = []
        for idx in 0..<48 {
            let name = "mod-\(bundleId!)-\(idx).js"
            let fileURL = try write("module-\(idx)-payload-\(bundleId!)", named: name, in: assetsDir)
            let hash = CryptoCipher.calcChecksum(filePath: fileURL)
            expected.append((name, expectedCacheFile(hash: hash, name: name)))
        }

        implementation.populateDeltaCache(for: bundleId)

        for (name, cacheFile) in expected {
            XCTAssertTrue(FileManager.default.fileExists(atPath: cacheFile.path), "Parallel fallback must cache \(name)")
        }
    }

    func testMixedCaseZipRootsCacheBothFilesAfterExtraction() throws {
        let work = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: work, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: work) }

        let html = Data("html-\(bundleId!)".utf8)
        let script = Data("script-\(bundleId!)".utf8)
        var writer = TestZipWriter()
        writer.addFile("Root/index.html", html, method: .deflate)
        writer.addFile("root/app.js", script, method: .stored)
        let archive = work.appendingPathComponent("mixed.zip")
        try writer.build().write(to: archive)
        let base = work.appendingPathComponent("versions")
        let hashes = try implementation.saveDownloadedCollectingHashes(
            sourceZip: archive, id: bundleId, base: base, notify: false
        )
        let installed = base.appendingPathComponent(bundleId)
        if FileManager.default.fileExists(atPath: installed.appendingPathComponent("index.html").path) {
            XCTAssertNil(hashes, "A flattened mixed-case root requires a scan")
        }
        implementation.bundleDirectoryOverride = installed
        defer { implementation.bundleDirectoryOverride = nil }
        let cachedHTML = expectedCacheFile(hash: CryptoCipher.sha256Hex(html), name: "index.html")
        let cachedScript = expectedCacheFile(hash: CryptoCipher.sha256Hex(script), name: "app.js")
        implementation.populateDeltaCache(for: bundleId, precomputedHashes: hashes)
        XCTAssertEqual(try Data(contentsOf: cachedHTML), html)
        XCTAssertEqual(try Data(contentsOf: cachedScript), script)
    }

    func testCaseCollisionZipDiscardsInlineHashesAndCachesFinalOnDiskDigest() throws {
        for extraFiles in [0, 32] {
            let workDir = FileManager.default.temporaryDirectory.appendingPathComponent("inline-sha-case-\(extraFiles)-\(UUID().uuidString)")
            try FileManager.default.createDirectory(at: workDir, withIntermediateDirectories: true)
            defer { try? FileManager.default.removeItem(at: workDir) }

            let firstPayload = Data("first-version-\(extraFiles)-\(bundleId!)".utf8)
            let secondPayload = Data("second-version-\(extraFiles)-\(bundleId!)".utf8)
            let firstHash = CryptoCipher.sha256Hex(firstPayload)
            let secondHash = CryptoCipher.sha256Hex(secondPayload)

            var writer = TestZipWriter()
            writer.addFile("index.html", Data("<html>case-\(extraFiles)</html>".utf8), method: .deflate)
            writer.addFile("Foo.js", firstPayload, method: .deflate)
            writer.addFile("foo.js", secondPayload, method: .deflate)
            for idx in 0..<extraFiles {
                writer.addFile("assets/extra-\(idx).js", Data("extra-\(idx)-\(bundleId!)".utf8), method: .deflate)
            }

            let zipURL = workDir.appendingPathComponent("case.zip")
            try writer.build().write(to: zipURL)
            let baseDir = workDir.appendingPathComponent("versions")
            let id = "case-\(extraFiles)-\(UUID().uuidString)"

            let precomputed = try implementation.saveDownloadedCollectingHashes(
                sourceZip: zipURL,
                id: id,
                base: baseDir,
                notify: false
            )
            XCTAssertNil(precomputed, "Folded-path collision must discard inline hashes (extraFiles=\(extraFiles))")

            let extractedRoot = baseDir.appendingPathComponent(id)
            implementation.bundleDirectoryOverride = extractedRoot
            defer { implementation.bundleDirectoryOverride = nil }

            let staleFirstUpper = expectedCacheFile(hash: firstHash, name: "Foo.js")
            let staleFirstLower = expectedCacheFile(hash: firstHash, name: "foo.js")
            let finalSecondUpper = expectedCacheFile(hash: secondHash, name: "Foo.js")
            let finalSecondLower = expectedCacheFile(hash: secondHash, name: "foo.js")
            let indexHash = CryptoCipher.calcChecksum(filePath: extractedRoot.appendingPathComponent("index.html"))
            let indexCache = expectedCacheFile(hash: indexHash, name: "index.html")
            for idx in 0..<extraFiles {
                let extraName = "extra-\(idx).js"
                let extraHash = CryptoCipher.calcChecksum(filePath: extractedRoot.appendingPathComponent("assets/\(extraName)"))
                _ = expectedCacheFile(hash: extraHash, name: extraName)
            }

            implementation.populateDeltaCache(for: id, precomputedHashes: precomputed)

            XCTAssertTrue(FileManager.default.fileExists(atPath: indexCache.path))
            let onDiskEntries = try FileManager.default.contentsOfDirectory(atPath: extractedRoot.path)
            let caseFiles = onDiskEntries.filter { $0.lowercased() == "foo.js" }
            XCTAssertFalse(caseFiles.isEmpty)
            for name in caseFiles {
                let diskURL = extractedRoot.appendingPathComponent(name)
                let diskHash = CryptoCipher.calcChecksum(filePath: diskURL)
                let cachedURL = cacheFolder.appendingPathComponent("\(diskHash)_\(name)")
                XCTAssertTrue(FileManager.default.fileExists(atPath: cachedURL.path), "Expected cache entry matching on-disk digest for \(name)")
                XCTAssertEqual(CryptoCipher.calcChecksum(filePath: cachedURL), diskHash)
            }
            if caseFiles.count == 1 {
                // Case-insensitive volume: Foo.js was overwritten by foo.js, so firstHash must never be cached.
                XCTAssertFalse(FileManager.default.fileExists(atPath: staleFirstUpper.path), "Must not cache overwritten digest under Foo.js")
                XCTAssertFalse(FileManager.default.fileExists(atPath: staleFirstLower.path), "Must not cache overwritten digest under foo.js")
                XCTAssertTrue(
                    FileManager.default.fileExists(atPath: finalSecondUpper.path) || FileManager.default.fileExists(atPath: finalSecondLower.path),
                    "Final overwritten bytes must be cached under secondHash"
                )
            }
        }
    }

    func testApfsFoldCollisionMissedBySwiftCaseFoldDiscardsInlineHashes() throws {
        // APFS folds U+1C80 and U+0432 to the same file; Swift `.caseInsensitive` folding does not.
        let firstName = "\u{1C80}.js"
        let secondName = "\u{0432}.js"
        let workDir = FileManager.default.temporaryDirectory.appendingPathComponent("inline-sha-apfs-fold-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: workDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: workDir) }

        let firstPayload = Data("first-apfs-fold-\(bundleId!)".utf8)
        let secondPayload = Data("second-apfs-fold-\(bundleId!)".utf8)
        let firstHash = CryptoCipher.sha256Hex(firstPayload)
        let secondHash = CryptoCipher.sha256Hex(secondPayload)

        var writer = TestZipWriter()
        writer.addFile("index.html", Data("<html>apfs-fold</html>".utf8), method: .deflate)
        writer.addFile(firstName, firstPayload, method: .deflate)
        // Enough extra files to take the parallel path, then collide at the end so ordered replay runs.
        for idx in 0..<32 {
            writer.addFile("assets/extra-\(idx).js", Data("extra-\(idx)-\(bundleId!)".utf8), method: .deflate)
        }
        writer.addFile(secondName, secondPayload, method: .deflate)
        let zipURL = workDir.appendingPathComponent("apfs-fold.zip")
        try writer.build().write(to: zipURL)
        let baseDir = workDir.appendingPathComponent("versions")
        let id = "apfs-fold-\(UUID().uuidString)"

        var percents: [Int] = []
        implementation.notifyDownloadRaw = { _, percent, _, _ in percents.append(percent) }

        // Parallel workers report progress through DispatchQueue.main.async. Extract off the main
        // thread, then drain the main queue so callbacks are recorded in order before asserting.
        let extractDone = expectation(description: "apfs-fold extract")
        var precomputed: [String: String]?
        var extractError: Error?
        DispatchQueue.global().async {
            do {
                precomputed = try self.implementation.saveDownloadedCollectingHashes(
                    sourceZip: zipURL,
                    id: id,
                    base: baseDir,
                    notify: true
                )
            } catch {
                extractError = error
            }
            DispatchQueue.main.async {
                extractDone.fulfill()
            }
        }
        wait(for: [extractDone], timeout: 10)
        if let extractError {
            throw extractError
        }

        let extractedRoot = baseDir.appendingPathComponent(id)
        let extractedNames = try FileManager.default.contentsOfDirectory(atPath: extractedRoot.path)
        let survivingNames = extractedNames.filter { $0 == firstName || $0 == secondName }
        XCTAssertFalse(survivingNames.isEmpty)

        if survivingNames.count == 2 {
            // Case-sensitive volume: both names survive, so inline hashes may be kept.
            XCTAssertEqual(try Data(contentsOf: extractedRoot.appendingPathComponent(firstName)), firstPayload)
            XCTAssertEqual(try Data(contentsOf: extractedRoot.appendingPathComponent(secondName)), secondPayload)
        } else {
            XCTAssertNil(precomputed, "APFS fold collision missed by Swift must discard inline hashes")
            implementation.bundleDirectoryOverride = extractedRoot
            defer { implementation.bundleDirectoryOverride = nil }

            let survivingName = try XCTUnwrap(survivingNames.first)
            let survivingURL = extractedRoot.appendingPathComponent(survivingName)
            let staleFirst = expectedCacheFile(hash: firstHash, name: firstName)
            let staleSecond = expectedCacheFile(hash: firstHash, name: secondName)
            let expectedFinal = expectedCacheFile(hash: secondHash, name: survivingName)
            let indexHash = CryptoCipher.calcChecksum(filePath: extractedRoot.appendingPathComponent("index.html"))
            _ = expectedCacheFile(hash: indexHash, name: "index.html")
            for idx in 0..<32 {
                let extraName = "extra-\(idx).js"
                let extraHash = CryptoCipher.calcChecksum(filePath: extractedRoot.appendingPathComponent("assets/\(extraName)"))
                _ = expectedCacheFile(hash: extraHash, name: extraName)
            }

            implementation.populateDeltaCache(for: id, precomputedHashes: precomputed)
            XCTAssertFalse(FileManager.default.fileExists(atPath: staleFirst.path), "Must not cache overwritten digest")
            XCTAssertFalse(FileManager.default.fileExists(atPath: staleSecond.path), "Must not cache overwritten digest")
            XCTAssertEqual(CryptoCipher.calcChecksum(filePath: survivingURL), secondHash)
            XCTAssertTrue(FileManager.default.fileExists(atPath: expectedFinal.path))
        }

        XCTAssertTrue(percents.contains(where: { $0 > 75 }), "Parallel extraction must report intermediate progress")
        XCTAssertEqual(percents, percents.sorted(), "Download progress must not go backwards")
    }
}

final class IoBufferSizeTests: XCTestCase {
    func testIoBuffersAre256KiBForChecksumAndCopy() {
        XCTAssertEqual(CryptoCipher.ioBufferBytes(), 256 * 1024)
        XCTAssertEqual(CryptoCipher.checksumBufferBytes(), 256 * 1024)
        XCTAssertEqual(CryptoCipher.copyBufferBytes(), 256 * 1024)
    }
}

final class ManifestConcurrencyTests: XCTestCase {
    func testManifestConcurrencyStartsAt32() {
        XCTAssertEqual(CapgoUpdater.manifestMaxConcurrentFiles, 32)
        XCTAssertEqual(CapgoUpdater.manifestMultiplexedConcurrentFiles, 64)
        let updater = CapgoUpdater()
        XCTAssertEqual(updater.manifestConcurrency.limit, 32)
        XCTAssertEqual(updater.manifestConcurrency.queue.maxConcurrentOperationCount, 32)
    }

    private func policy() -> ManifestConcurrencyPolicy {
        ManifestConcurrencyPolicy(baseLimit: 32, rampLimit: 64, queueName: "test.manifest")
    }

    func testRampsOnlyAfterMultiplexedResponsesDuringARun() {
        let policy = policy()
        // Outside a run nothing is learned.
        for _ in 0..<10 { policy.observe(protocolName: "h2", runID: "first") }
        XCTAssertEqual(policy.limit, 32)
        policy.beginRun("first")
        for _ in 1..<ManifestConcurrencyPolicy.multiplexedProbeResponses {
            policy.observe(protocolName: "h2", runID: "first")
            XCTAssertEqual(policy.limit, 32)
        }
        policy.observe(protocolName: "h3", runID: "first")
        XCTAssertEqual(policy.limit, 64)
        XCTAssertEqual(policy.queue.maxConcurrentOperationCount, 64)
        policy.endRun("first")
        XCTAssertEqual(policy.limit, 32)
        XCTAssertEqual(policy.queue.maxConcurrentOperationCount, 32)
    }

    func testHttp1HostStaysAt32ForTheRun() {
        let policy = policy()
        policy.beginRun("first")
        policy.observe(protocolName: "http/1.1", runID: "first")
        for _ in 0..<10 { policy.observe(protocolName: "h2", runID: "first") }
        XCTAssertEqual(policy.limit, 32)
        policy.endRun("first")
        // A new run probes again.
        policy.beginRun("first")
        for _ in 0..<ManifestConcurrencyPolicy.multiplexedProbeResponses { policy.observe(protocolName: "h2", runID: "first") }
        XCTAssertEqual(policy.limit, 64)
        policy.endRun("first")
    }

    func testHttp1AfterRampReturnsTo32AndNilProtocolIsIgnored() {
        let policy = policy()
        policy.beginRun("first")
        for _ in 0..<ManifestConcurrencyPolicy.multiplexedProbeResponses { policy.observe(protocolName: "h2", runID: "first") }
        XCTAssertEqual(policy.limit, 64)
        policy.observe(protocolName: nil, runID: "first")
        policy.observe(protocolName: "", runID: "first")
        XCTAssertEqual(policy.limit, 64)
        policy.observe(protocolName: "http/1.0", runID: "first")
        XCTAssertEqual(policy.limit, 32)
        policy.observe(protocolName: "h2", runID: "first")
        XCTAssertEqual(policy.limit, 32)
        policy.endRun("first")
    }

    func testOverlappingRunsShareOneProbe() {
        let policy = policy()
        policy.beginRun("first")
        for _ in 0..<ManifestConcurrencyPolicy.multiplexedProbeResponses { policy.observe(protocolName: "h2", runID: "first") }
        policy.beginRun("second")
        XCTAssertEqual(policy.limit, 64)
        policy.endRun("second")
        XCTAssertEqual(policy.limit, 64)
        policy.endRun("first")
        XCTAssertEqual(policy.limit, 32)
    }

    func testOnlyHttp2AndHttp3CountAsMultiplexed() {
        XCTAssertTrue(ManifestConcurrencyPolicy.isMultiplexed("h2"))
        XCTAssertTrue(ManifestConcurrencyPolicy.isMultiplexed("h3"))
        XCTAssertTrue(ManifestConcurrencyPolicy.isMultiplexed("h3-29"))
        XCTAssertTrue(ManifestConcurrencyPolicy.isMultiplexed("H2"))
        XCTAssertFalse(ManifestConcurrencyPolicy.isMultiplexed("http/1.1"))
        XCTAssertFalse(ManifestConcurrencyPolicy.isMultiplexed("http/1.0"))
        XCTAssertFalse(ManifestConcurrencyPolicy.isMultiplexed("spdy/3.1"))
    }

    func testZipAndLateMetricsCannotChangeAnActiveRun() {
        let policy = policy()
        policy.beginRun("old")
        policy.beginRun("current")
        policy.endRun("old")
        for _ in 0..<4 {
            policy.observe(protocolName: "h2", runID: nil)
            policy.observe(protocolName: "h2", runID: "old")
        }
        XCTAssertEqual(policy.limit, 32)
        for _ in 0..<4 { policy.observe(protocolName: "h2", runID: "current") }
        policy.observe(protocolName: "http/1.1", runID: nil)
        policy.observe(protocolName: "http/1.1", runID: "old")
        XCTAssertEqual(policy.limit, 64)
        policy.endRun("current")
    }

    func testDecodedBodySpillsAtItsReservation() throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("manifest-spill-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: file) }
        let plan = CapgoUpdater.StreamingTransferPlan(directFileURL: file, inlineMaxBytes: 512 * 1024, hashWireBytes: true)
        plan.memoryBudget = ManifestMemoryBudget(capacity: 512 * 1024)
        defer { plan.releaseMemory() }
        let delegate = CapgoUpdater.StreamingDataTransferDelegate(
            plan: plan, outcome: CapgoUpdater.BlockingResult<CapgoUpdater.DownloadRequestResult>(),
            resumedBytes: 0, onActivity: {}, onProgress: nil, onMetrics: nil
        )
        let url = try XCTUnwrap(URL(string: "https://cdn.example.test/file"))
        let response = try XCTUnwrap(HTTPURLResponse(url: url, statusCode: 200, httpVersion: "HTTP/1.1",
                                                    headerFields: ["Content-Length": "1024"]))
        let session = URLSession(configuration: .ephemeral)
        defer { session.invalidateAndCancel() }
        let task = session.dataTask(with: url)
        delegate.urlSession(session, dataTask: task, didReceive: response) { XCTAssertEqual($0, .allow) }
        XCTAssertEqual(plan.inlineMaxBytes, 1024)
        let prefix = Data(repeating: 0x41, count: 1024)
        let tail = Data(repeating: 0x42, count: 4096)
        delegate.urlSession(session, dataTask: task, didReceive: prefix)
        XCTAssertFalse(plan.startedWritingFile)
        delegate.urlSession(session, dataTask: task, didReceive: tail)
        delegate.urlSession(session, task: task, didCompleteWithError: nil)
        XCTAssertTrue(plan.wroteDirectFile)
        XCTAssertNil(plan.inlineData)
        XCTAssertEqual(try Data(contentsOf: file), prefix + tail)
    }

    func testMemoryBudgetMatchesTheBaseCapWorstCase() {
        let updater = CapgoUpdater()
        XCTAssertEqual(CapgoUpdater.manifestTransferBufferBytes, 512 * 1024)
        XCTAssertEqual(updater.manifestMemoryBudget.capacity, 32 * 512 * 1024)
        let budget = ManifestMemoryBudget(capacity: 1000)
        XCTAssertTrue(budget.tryReserve(600))
        XCTAssertFalse(budget.tryReserve(600))
        XCTAssertTrue(budget.tryReserve(400))
        budget.release(1000)
        XCTAssertEqual(budget.availableBytes, 1000)
        budget.release(50)
        XCTAssertEqual(budget.availableBytes, 1000)
    }

    func testPlanReleasesEveryReservationOnce() {
        let budget = ManifestMemoryBudget(capacity: 1000)
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-plan-\(UUID().uuidString)")
        let plan = CapgoUpdater.StreamingTransferPlan(directFileURL: url, inlineMaxBytes: 512, hashWireBytes: true)
        XCTAssertTrue(plan.reserveMemory(5000), "no budget means no limit")
        plan.memoryBudget = budget
        XCTAssertTrue(plan.reserveMemory(700))
        XCTAssertFalse(plan.reserveMemory(400))
        XCTAssertEqual(budget.availableBytes, 300)
        plan.releaseMemory()
        plan.releaseMemory()
        XCTAssertEqual(budget.availableBytes, 1000)
    }
}

final class StreamDecodeTests: XCTestCase {
    private var updater: CapgoUpdater!
    private var tempDir: URL!

    override func setUp() {
        super.setUp()
        updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "StreamDecodeTests", options: Logger.Options(level: .silent)))
        CryptoCipher.setLogger(Logger(withTag: "StreamDecodeTests", options: Logger.Options(level: .silent)))
        tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-brotli-\(UUID().uuidString)")
        try? FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
    }

    override func tearDown() {
        if let tempDir {
            try? FileManager.default.removeItem(at: tempDir)
        }
        super.tearDown()
    }

    func testDecompressBrotliStreamsEmptyWrapperAndRealPayload() throws {
        let dir = tempDir!

        let emptyIn = dir.appendingPathComponent("empty.br")
        let emptyOut = dir.appendingPathComponent("empty.txt")
        try Data([0x1B, 0x00, 0x06]).write(to: emptyIn)
        try updater.decompressBrotli(from: emptyIn, to: emptyOut, fileName: "empty.br")
        XCTAssertEqual(try Data(contentsOf: emptyOut).count, 0)

        let wrappedIn = dir.appendingPathComponent("hello.br")
        let wrappedOut = dir.appendingPathComponent("hello.txt")
        try Data([0x0b, 0x02, 0x80, 0x68, 0x65, 0x6c, 0x6c, 0x6f, 0x03]).write(to: wrappedIn)
        try updater.decompressBrotli(from: wrappedIn, to: wrappedOut, fileName: "hello.br")
        XCTAssertEqual(try String(contentsOf: wrappedOut, encoding: .utf8), "hello")

        let realIn = dir.appendingPathComponent("payload.br")
        let realOut = dir.appendingPathComponent("payload.txt")
        try dataFromHex("1ba702f88d94abed6831a46e4b75213df69d8b08871d5db158a9b062f007672bc101c92bf781d73386bfc50a00").write(to: realIn)
        let expected = String(repeating: "Capgo stream brotli test payload. ", count: 20)
        let hashed = try updater.decompressBrotli(from: realIn, to: realOut, fileName: "payload.br")
        XCTAssertEqual(try String(contentsOf: realOut, encoding: .utf8), expected)
        XCTAssertEqual(hashed, CryptoCipher.calcChecksum(filePath: realOut))
    }

    func testShouldAppendHttpBodyOnlyForPartialContent() {
        XCTAssertFalse(CapgoUpdater.shouldAppendHttpBody(statusCode: 200, existingBytes: 100))
        XCTAssertTrue(CapgoUpdater.shouldAppendHttpBody(statusCode: 206, existingBytes: 100))
        XCTAssertFalse(CapgoUpdater.shouldAppendHttpBody(statusCode: 206, existingBytes: 0))
    }

    func testManifestPartialURLIsStableForSha256AndPath() {
        let cache = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-partial-\(UUID().uuidString)")
        let hash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        let nested = CapgoUpdater.manifestPartialURL(cacheFolder: cache, downloadId: "bundle-a", hash: hash, fileName: "nested/app.js")
        let root = CapgoUpdater.manifestPartialURL(cacheFolder: cache, downloadId: "bundle-a", hash: hash, fileName: "app.js")
        let vendor = CapgoUpdater.manifestPartialURL(cacheFolder: cache, downloadId: "bundle-a", hash: hash, fileName: "vendor/app.js")
        XCTAssertNotEqual(nested.lastPathComponent, root.lastPathComponent)
        XCTAssertNotEqual(nested.lastPathComponent, vendor.lastPathComponent)
        XCTAssertEqual(nested.lastPathComponent, CapgoUpdater.manifestPartialURL(cacheFolder: cache, downloadId: "bundle-a", hash: hash, fileName: "nested/app.js").lastPathComponent)
        // Concurrent downloads of the same file never share a partial.
        XCTAssertNotEqual(nested.lastPathComponent, CapgoUpdater.manifestPartialURL(cacheFolder: cache, downloadId: "bundle-b", hash: hash, fileName: "nested/app.js").lastPathComponent)
        XCTAssertTrue(nested.lastPathComponent.hasPrefix("partial_"))
        XCTAssertTrue(nested.lastPathComponent.contains("_\(hash)_"))
        let escaping = CapgoUpdater.manifestPartialURL(cacheFolder: cache, downloadId: "../../escape", hash: hash, fileName: "app.js")
        XCTAssertTrue(escaping.standardizedFileURL.path.hasPrefix(cache.standardizedFileURL.path + "/"))
        XCTAssertLessThan(nested.lastPathComponent.count, 255)
        XCTAssertTrue(nested.lastPathComponent.hasSuffix(".tmp"))
        let unsafe = CapgoUpdater.manifestPartialURL(cacheFolder: cache, downloadId: "bundle-a", hash: "../evil", fileName: "app.js")
        XCTAssertTrue(unsafe.lastPathComponent.hasPrefix("partial_"))
        XCTAssertTrue(unsafe.standardizedFileURL.path.hasPrefix(cache.standardizedFileURL.path + "/"))
        XCTAssertFalse(unsafe.lastPathComponent.contains(".."))
    }

    func testMissingCacheMoveRetriesAfterSiblingRestoresDirectory() throws {
        let manager = FileManager.default
        let root = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try manager.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? manager.removeItem(at: root) }
        let cache = root.appendingPathComponent("cache")
        let source = root.appendingPathComponent("download")
        let destination = cache.appendingPathComponent("partial.tmp")
        let payload = Data("complete".utf8)
        try payload.write(to: source)
        var attempts = 0
        try CapgoUpdater.moveDownload(to: destination, cacheFolder: cache) {
            attempts += 1
            do {
                try manager.moveItem(at: source, to: destination)
            } catch {
                // A sibling repairs the missing parent before this worker handles its error.
                try manager.createDirectory(at: cache, withIntermediateDirectories: true)
                throw error
            }
        }
        XCTAssertEqual(attempts, 2)
        XCTAssertEqual(try Data(contentsOf: destination), payload)
    }

    func testCacheMoveRetriesOnlyMissingCachePathsAndOnlyOnce() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let cache = root.appendingPathComponent("cache")
        let destination = cache.appendingPathComponent("partial.tmp")
        let cases: [(URL, CocoaError.Code, Int)] = [
            (root.appendingPathComponent("other.tmp"), .fileNoSuchFile, 1),
            (destination, .fileWriteNoPermission, 1),
            (destination, .fileNoSuchFile, 2)
        ]
        for (path, code, expectedAttempts) in cases {
            var attempts = 0
            XCTAssertThrowsError(try CapgoUpdater.moveDownload(to: path, cacheFolder: cache) {
                attempts += 1
                throw CocoaError(code)
            }) { error in
                XCTAssertEqual((error as? CocoaError)?.code, code)
            }
            XCTAssertEqual(attempts, expectedAttempts)
        }
    }

    func testStoreDownloadedFileReplacesOn200AndAppendsOn206() throws {
        let updater = TestableCapgoUpdater()
        updater.setLogger(Logger(withTag: "StreamDecodeTests", options: Logger.Options(level: .silent)))
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-range-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        var full = Data(count: 4096)
        for i in 0..<full.count {
            full[i] = UInt8(i % 256)
        }
        let first = full.prefix(1500)
        let second = full.suffix(from: 1500)
        let dest = dir.appendingPathComponent("partial.bin")
        try Data(first).write(to: dest)

        let chunk206 = dir.appendingPathComponent("chunk206.bin")
        try Data(second).write(to: chunk206)
        let url = URL(string: "https://example.invalid/file.bin")!
        let partialResponse = HTTPURLResponse(url: url, statusCode: 206, httpVersion: "HTTP/1.1", headerFields: nil)
        try updater.storeDownloadedFile(chunk206, at: dest, existingBytes: Int64(first.count), response: partialResponse)
        XCTAssertEqual(try Data(contentsOf: dest), full)

        let replaceChunk = dir.appendingPathComponent("chunk200.bin")
        let other = Data("replaced-full-body".utf8)
        try other.write(to: replaceChunk)
        let okResponse = HTTPURLResponse(url: url, statusCode: 200, httpVersion: "HTTP/1.1", headerFields: nil)
        try updater.storeDownloadedFile(replaceChunk, at: dest, existingBytes: Int64(full.count), response: okResponse)
        XCTAssertEqual(try Data(contentsOf: dest), other)
    }

    private func dataFromHex(_ hex: String) -> Data {
        var data = Data()
        var index = hex.startIndex
        while index < hex.endIndex {
            let next = hex.index(index, offsetBy: 2)
            data.append(UInt8(hex[index..<next], radix: 16)!)
            index = next
        }
        return data
    }
}

final class ImmutableCacheLinkTests: XCTestCase {
    func testLinkedCacheSurvivesDeletingBundleAndAtomicReplacement() throws {
        let manager = FileManager.default
        let root = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try manager.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? manager.removeItem(at: root) }
        let source = root.appendingPathComponent("bundle.js")
        let cache = root.appendingPathComponent("cache/app.js")
        let restored = root.appendingPathComponent("restored.js")
        let original = Data("verified content".utf8)
        try original.write(to: source)
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "cache-link-test", options: Logger.Options(level: .silent)))
        let alias = root.appendingPathComponent("alias.js")
        try manager.createSymbolicLink(at: alias, withDestinationURL: source)
        try updater.linkOrCopyImmutableFile(from: alias, to: cache)
        try manager.removeItem(at: source)
        XCTAssertEqual(try Data(contentsOf: cache), original)
        try updater.linkOrCopyImmutableFile(from: cache, to: restored)
        try Data("replacement".utf8).write(to: restored, options: .atomic)
        XCTAssertEqual(try Data(contentsOf: cache), original)
        XCTAssertEqual(try manager.contentsOfDirectory(atPath: root.path).filter { $0.hasPrefix("capgo-link-") }.count, 0)
    }
}
