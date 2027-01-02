import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class ManifestLookupFastPathTests: XCTestCase {
    private let fileManager = FileManager.default
    private let cacheFolder = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("capgo_downloads")
    private let emptySha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    private var tempRoot: URL! // swiftlint:disable:this implicitly_unwrapped_optional
    private var createdCacheNames: [String] = []
    private var updater: CapgoUpdater! // swiftlint:disable:this implicitly_unwrapped_optional
    private var savedServerPath: String?

    override func setUpWithError() throws {
        try super.setUpWithError()
        tempRoot = fileManager.temporaryDirectory.appendingPathComponent("capgo-fastpath-\(UUID().uuidString)")
        try fileManager.createDirectory(at: tempRoot, withIntermediateDirectories: true)
        try fileManager.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "manifest-fastpath", options: Logger.Options(level: .silent)))
        savedServerPath = UserDefaults.standard.string(forKey: updater.CAP_SERVER_PATH)
        UserDefaults.standard.set("public", forKey: updater.CAP_SERVER_PATH)
    }

    override func tearDownWithError() throws {
        UserDefaults.standard.set(savedServerPath, forKey: updater.CAP_SERVER_PATH)
        updater.shutdown()
        for name in createdCacheNames {
            try? fileManager.removeItem(at: cacheFolder.appendingPathComponent(name))
        }
        createdCacheNames.removeAll()
        try? fileManager.removeItem(at: tempRoot)
        try super.tearDownWithError()
    }

    private func makeHash(_ seed: Int) -> String {
        CryptoCipher.sha256Hex(Data("fastpath-\(tempRoot.lastPathComponent)-\(seed)".utf8))
    }

    @discardableResult
    private func createCacheFile(name: String, content: Data) throws -> URL {
        let url = cacheFolder.appendingPathComponent(name)
        try content.write(to: url)
        createdCacheNames.append(name)
        return url
    }

    private func populateRegularCacheManifest(count: Int) throws -> [ManifestEntry] {
        var manifest: [ManifestEntry] = []
        manifest.reserveCapacity(count + 16)
        for index in 0..<count {
            let hash = makeHash(index)
            let dirIndex = index % 20
            let isBrotli = index % 10 == 0
            let isLegacyBrotli = index % 30 == 0
            let baseName = "chunk-\(index).js"
            let fileName = isBrotli ? "assets/dir-\(dirIndex)/\(baseName).br" : "assets/dir-\(dirIndex)/\(baseName)"
            let cacheName = isLegacyBrotli ? "\(hash)_\(baseName).br" : "\(hash)_\(baseName)"
            try createCacheFile(name: cacheName, content: Data("x".utf8))
            manifest.append(ManifestEntry(file_name: fileName, file_hash: hash, download_url: nil))
        }
        return manifest
    }

    private func populateCacheEdgeEntries(tag: String) throws -> (entries: [ManifestEntry], expectedMissing: [String]) {
        var entries: [ManifestEntry] = []
        let emptyTargetName = "empty-\(tag).txt"
        try createCacheFile(name: "\(emptySha256)_\(emptyTargetName)", content: Data())
        entries.append(ManifestEntry(file_name: "assets/\(emptyTargetName)", file_hash: emptySha256, download_url: nil))

        let zeroHash = makeHash(9001)
        let zeroName = "zero-\(tag).js"
        try createCacheFile(name: "\(zeroHash)_\(zeroName)", content: Data())
        entries.append(ManifestEntry(file_name: "assets/\(zeroName)", file_hash: zeroHash, download_url: nil))

        let outsideFile = tempRoot.appendingPathComponent("outside.js")
        try Data("outside-secret".utf8).write(to: outsideFile)
        let symlinkHash = makeHash(9002)
        let symlinkName = "symlink-\(tag).js"
        let symlinkCacheName = "\(symlinkHash)_\(symlinkName)"
        try fileManager.createSymbolicLink(at: cacheFolder.appendingPathComponent(symlinkCacheName), withDestinationURL: outsideFile)
        createdCacheNames.append(symlinkCacheName)
        entries.append(ManifestEntry(file_name: "assets/\(symlinkName)", file_hash: symlinkHash, download_url: nil))

        let dirHash = makeHash(9003)
        let dirName = "dir-\(tag).js"
        let dirCacheName = "\(dirHash)_\(dirName)"
        try fileManager.createDirectory(at: cacheFolder.appendingPathComponent(dirCacheName), withIntermediateDirectories: true)
        createdCacheNames.append(dirCacheName)
        entries.append(ManifestEntry(file_name: "assets/\(dirName)", file_hash: dirHash, download_url: nil))

        let traversalHash = makeHash(9004)
        let traversalBase = "evil-\(tag).js"
        try createCacheFile(name: "\(traversalHash)_\(traversalBase)", content: Data("cached".utf8))
        let invalidPaths = [
            "../\(traversalBase)", "assets/../../\(traversalBase)", "/\(traversalBase)", "~/\(traversalBase)",
            "assets\\\(traversalBase)", "assets\0\(traversalBase)", ".", "./", "..br", ".br"
        ]
        for badPath in invalidPaths {
            entries.append(ManifestEntry(file_name: badPath, file_hash: traversalHash, download_url: nil))
        }
        return (entries, ["assets/\(zeroName)", "assets/\(symlinkName)", "assets/\(dirName)"] + invalidPaths)
    }

    func testWarmCache3000FileGetMissingBundleFilesParity() throws {
        var manifest = try populateRegularCacheManifest(count: 3000)
        let edge = try populateCacheEdgeEntries(tag: tempRoot.lastPathComponent)
        manifest.append(contentsOf: edge.entries)

        let missing = updater.getMissingBundleFiles(manifest: manifest, sessionKey: "")
        XCTAssertEqual(missing.compactMap(\.file_name), edge.expectedMissing)
    }

    private func makeSymlinkGuardedBundle() throws -> URL {
        let bundle = tempRoot.appendingPathComponent("bundle")
        let siblingPrefix = tempRoot.appendingPathComponent("bundle-evil")
        let outside = tempRoot.appendingPathComponent("outside")
        try fileManager.createDirectory(at: bundle.appendingPathComponent("a/b/c"), withIntermediateDirectories: true)
        try fileManager.createDirectory(at: siblingPrefix, withIntermediateDirectories: true)
        try fileManager.createDirectory(at: outside, withIntermediateDirectories: true)

        try Data("root".utf8).write(to: bundle.appendingPathComponent("index.html"))
        try Data("deep".utf8).write(to: bundle.appendingPathComponent("a/b/c/app.js"))
        try Data("brotli".utf8).write(to: bundle.appendingPathComponent("a/b/packed.js"))

        let outsideFile = outside.appendingPathComponent("secret.js")
        try Data("secret".utf8).write(to: outsideFile)
        try Data("pwn".utf8).write(to: siblingPrefix.appendingPathComponent("pwn.js"))

        try fileManager.createSymbolicLink(at: bundle.appendingPathComponent("leaf-out.js"), withDestinationURL: outsideFile)
        try fileManager.createSymbolicLink(
            at: bundle.appendingPathComponent("a/leaf-in.js"),
            withDestinationURL: bundle.appendingPathComponent("index.html")
        )
        try fileManager.createSymbolicLink(at: bundle.appendingPathComponent("escape-dir"), withDestinationURL: outside)
        try fileManager.createSymbolicLink(at: bundle.appendingPathComponent("sibling-dir"), withDestinationURL: siblingPrefix)
        try fileManager.createSymbolicLink(at: bundle.appendingPathComponent("a/escape-nested"), withDestinationURL: outside)
        return bundle
    }

    func testResolveCurrentBundleFileAndResolverParityAndSymlinkGuards() throws {
        let bundle = try makeSymlinkGuardedBundle()
        let resolver = try XCTUnwrap(CapgoUpdater.CurrentBundleFileResolver(bundleRoot: bundle))

        let validCases = [
            ("index.html", "index.html"), ("./index.html", "index.html"),
            ("a/b/c/app.js", "a/b/c/app.js"), ("a//b/./c/app.js", "a/b/c/app.js"),
            ("a/b/packed.js.br", "a/b/packed.js")
        ]
        for (input, expectedRel) in validCases {
            let expectedPath = bundle.standardizedFileURL.appendingPathComponent(expectedRel).path
            XCTAssertEqual(resolver.resolve(fileName: input)?.path, expectedPath, input)
            XCTAssertEqual(CapgoUpdater.resolveCurrentBundleFile(bundleRoot: bundle, fileName: input)?.path, expectedPath, input)
        }

        let rejectedCases = [
            "leaf-out.js", "a/leaf-in.js", "escape-dir/secret.js", "escape-dir/secret.js",
            "sibling-dir/pwn.js", "a/escape-nested/secret.js", "a/b", "missing.js",
            "no-such-dir/a.js", "no-such-dir/b.js", "../outside/secret.js", "/etc/passwd",
            "~/secret.js", "a\\b.js", "a\0b.js", "."
        ]
        for rejected in rejectedCases {
            XCTAssertNil(resolver.resolve(fileName: rejected), "resolver must reject \(rejected)")
            XCTAssertNil(CapgoUpdater.resolveCurrentBundleFile(bundleRoot: bundle, fileName: rejected), "static must reject \(rejected)")
        }

        XCTAssertNil(CapgoUpdater.CurrentBundleFileResolver(bundleRoot: tempRoot.appendingPathComponent("does-not-exist")))
        XCTAssertNil(CapgoUpdater.resolveCurrentBundleFile(bundleRoot: nil, fileName: "index.html"))
    }
}

extension ManifestLookupFastPathTests {
    func testResolveCurrentBundleFileWorksThroughSymlinkedBundleRootAncestor() throws {
        let realParent = tempRoot.appendingPathComponent("real/storage")
        let realBundle = realParent.appendingPathComponent("bundle")
        let linkParent = tempRoot.appendingPathComponent("link")
        try fileManager.createDirectory(at: realBundle.appendingPathComponent("assets"), withIntermediateDirectories: true)
        try fileManager.createSymbolicLink(at: linkParent, withDestinationURL: realParent)
        try Data("ok".utf8).write(to: realBundle.appendingPathComponent("assets/app.js"))

        let symlinkedBundleRoot = linkParent.appendingPathComponent("bundle")
        let resolver = try XCTUnwrap(CapgoUpdater.CurrentBundleFileResolver(bundleRoot: symlinkedBundleRoot))
        let expectedPath = symlinkedBundleRoot.standardizedFileURL.appendingPathComponent("assets/app.js").path
        XCTAssertEqual(resolver.resolve(fileName: "assets/app.js")?.path, expectedPath)
    }

    func testCurrentBundleFileResolverConcurrentAccess() throws {
        let bundle = tempRoot.appendingPathComponent("concurrent-bundle")
        for dirIndex in 0..<10 {
            let dir = bundle.appendingPathComponent("dir-\(dirIndex)")
            try fileManager.createDirectory(at: dir, withIntermediateDirectories: true)
            for fileIndex in 0..<20 {
                try Data("v".utf8).write(to: dir.appendingPathComponent("file-\(fileIndex).js"))
            }
        }
        let resolver = try XCTUnwrap(CapgoUpdater.CurrentBundleFileResolver(bundleRoot: bundle))
        let queue = DispatchQueue(label: "capgo.test.resolver.concurrent", attributes: .concurrent)
        let group = DispatchGroup()
        let lock = NSLock()
        var mismatches = 0

        for idx in 0..<200 {
            group.enter()
            queue.async {
                let dirIndex = idx % 10
                let fileIndex = (idx / 10) % 20
                if resolver.resolve(fileName: "dir-\(dirIndex)/file-\(fileIndex).js") == nil ||
                    resolver.resolve(fileName: "missing-\(dirIndex)/file-\(fileIndex).js") != nil {
                    lock.lock()
                    mismatches += 1
                    lock.unlock()
                }
                group.leave()
            }
        }
        group.wait()
        XCTAssertEqual(mismatches, 0)
    }

    func testNormalizeRelativePathInsideDirectoryErrorParity() {
        let invalid: [(String, CapgoUpdater.SecurePathError)] = [
            ("", .emptyPath), ("a\\b", .windowsPath), ("a\0b", .windowsPath),
            ("../a", .pathTraversal), ("a/../../b", .pathTraversal),
            ("/etc/passwd", .absolutePath), ("~/secret", .absolutePath),
            (".", .pathTraversal), ("./.", .pathTraversal)
        ]
        for (input, expected) in invalid {
            XCTAssertThrowsError(try CapgoUpdater.normalizeRelativePathInsideDirectory(input)) { error in
                XCTAssertEqual(error as? CapgoUpdater.SecurePathError, expected, input)
            }
        }
        XCTAssertEqual(try? CapgoUpdater.normalizeRelativePathInsideDirectory("assets/app.js"), "assets/app.js")
        XCTAssertEqual(try? CapgoUpdater.normalizeRelativePathInsideDirectory("assets//./app.js"), "assets/app.js")
        XCTAssertEqual(try? CapgoUpdater.normalizeRelativePathInsideDirectory("assets/app.js/"), "assets/app.js")
    }

    func testSmallManifestDirectFstatatPathSecurityParity() throws {
        let outside = tempRoot.appendingPathComponent("small-outside.js")
        try Data("outside".utf8).write(to: outside)
        let tag = tempRoot.lastPathComponent
        let regHash = makeHash(8001)
        let zeroHash = makeHash(8002)
        let symHash = makeHash(8003)
        let dirHash = makeHash(8004)

        try createCacheFile(name: "\(regHash)_reg-\(tag).js", content: Data("ok".utf8))
        try createCacheFile(name: "\(emptySha256)_empty-\(tag).txt", content: Data())
        try createCacheFile(name: "\(zeroHash)_zero-\(tag).js", content: Data())
        let symCacheName = "\(symHash)_sym-\(tag).js"
        try fileManager.createSymbolicLink(at: cacheFolder.appendingPathComponent(symCacheName), withDestinationURL: outside)
        createdCacheNames.append(symCacheName)
        let dirCacheName = "\(dirHash)_dir-\(tag).js"
        try fileManager.createDirectory(at: cacheFolder.appendingPathComponent(dirCacheName), withIntermediateDirectories: true)
        createdCacheNames.append(dirCacheName)

        let manifest = [
            ManifestEntry(file_name: "reg-\(tag).js", file_hash: regHash, download_url: nil),
            ManifestEntry(file_name: "empty-\(tag).txt", file_hash: emptySha256, download_url: nil),
            ManifestEntry(file_name: "zero-\(tag).js", file_hash: zeroHash, download_url: nil),
            ManifestEntry(file_name: "sym-\(tag).js", file_hash: symHash, download_url: nil),
            ManifestEntry(file_name: "dir-\(tag).js", file_hash: dirHash, download_url: nil)
        ]
        let missing = updater.getMissingBundleFiles(manifest: manifest, sessionKey: "").compactMap(\.file_name)
        XCTAssertEqual(missing, ["zero-\(tag).js", "sym-\(tag).js", "dir-\(tag).js"])
    }

    func testCurrentBundleFileResolverBeyondDescriptorCapFallsBackToLstat() throws {
        let bundle = tempRoot.appendingPathComponent("many-dirs-bundle")
        let outside = tempRoot.appendingPathComponent("many-dirs-outside")
        try fileManager.createDirectory(at: outside, withIntermediateDirectories: true)
        let outsideFile = outside.appendingPathComponent("secret.js")
        try Data("secret".utf8).write(to: outsideFile)

        for idx in 0..<80 {
            let dir = bundle.appendingPathComponent("d\(idx)/nested")
            try fileManager.createDirectory(at: dir, withIntermediateDirectories: true)
            try Data("ok-\(idx)".utf8).write(to: dir.appendingPathComponent("file.js"))
            try fileManager.createSymbolicLink(at: dir.appendingPathComponent("link.js"), withDestinationURL: outsideFile)
        }

        let resolver = try XCTUnwrap(CapgoUpdater.CurrentBundleFileResolver(bundleRoot: bundle))
        for idx in 0..<80 {
            XCTAssertNotNil(resolver.resolve(fileName: "d\(idx)/nested/file.js"), "regular file in d\(idx)")
            XCTAssertNil(resolver.resolve(fileName: "d\(idx)/nested/link.js"), "symlink leaf in d\(idx) must be rejected")
        }
    }

    func testInBundleDirectorySymlinkParentsResolveOnBothSidesOfDescriptorCap() throws {
        let bundle = tempRoot.appendingPathComponent("alias-dirs-bundle")
        for idx in 0..<80 {
            let real = bundle.appendingPathComponent("real\(idx)")
            try fileManager.createDirectory(at: real, withIntermediateDirectories: true)
            try Data("ok-\(idx)".utf8).write(to: real.appendingPathComponent("file.js"))
            try fileManager.createSymbolicLink(at: bundle.appendingPathComponent("alias\(idx)"), withDestinationURL: real)
        }
        let resolver = try XCTUnwrap(CapgoUpdater.CurrentBundleFileResolver(bundleRoot: bundle))
        for idx in 0..<80 {
            // In-bundle directory symlinks stay allowed past the 64 cached handles, like below the cap.
            XCTAssertNotNil(resolver.resolve(fileName: "alias\(idx)/file.js"), "alias\(idx)")
        }
    }

    func testCaseVariantCacheKeyParityAt63And64Entries() throws {
        let tag = tempRoot.lastPathComponent
        let lowerHash = makeHash(7001).lowercased()
        let upperHash = lowerHash.uppercased()
        XCTAssertNotEqual(lowerHash, upperHash)
        let targetName = "case-\(tag).js"
        try createCacheFile(name: "\(lowerHash)_\(targetName)", content: Data("cached".utf8))

        // Ground-truth filesystem case sensitivity (case-insensitive APFS hits, case-sensitive APFS misses).
        let upperPath = cacheFolder.appendingPathComponent("\(upperHash)_\(targetName)").path
        var info = Darwin.stat()
        let filesystemHitsUpper = Darwin.lstat(upperPath, &info) == 0 && (info.st_mode & S_IFMT) == S_IFREG

        var fillers: [ManifestEntry] = []
        for idx in 0..<63 {
            let fillerHash = makeHash(7100 + idx)
            let fillerName = "filler-\(tag)-\(idx).js"
            try createCacheFile(name: "\(fillerHash)_\(fillerName)", content: Data("f".utf8))
            fillers.append(ManifestEntry(file_name: "assets/\(fillerName)", file_hash: fillerHash, download_url: nil))
        }

        let targetEntry = ManifestEntry(file_name: "assets/\(targetName)", file_hash: upperHash, download_url: nil)
        let manifest63 = Array(fillers.prefix(62)) + [targetEntry]
        let manifest64 = fillers + [targetEntry]

        let missing63 = updater.getMissingBundleFiles(manifest: manifest63, sessionKey: "").compactMap(\.file_name)
        let missing64 = updater.getMissingBundleFiles(manifest: manifest64, sessionKey: "").compactMap(\.file_name)
        let expectedMissing = filesystemHitsUpper ? [] : ["assets/\(targetName)"]

        XCTAssertEqual(missing63, expectedMissing, "63-entry direct fstatat path must match filesystem case semantics")
        XCTAssertEqual(missing64, expectedMissing, "64-entry snapshot path must match 63-entry path and filesystem semantics")
    }

    func testManifestCacheSnapshotReflectsRepeatedKeyMutations() throws {
        let isolatedCache = tempRoot.appendingPathComponent("mutating-cache")
        try fileManager.createDirectory(at: isolatedCache, withIntermediateDirectories: true)
        let outside = tempRoot.appendingPathComponent("mutating-outside.js")
        try Data("outside".utf8).write(to: outside)

        let truncHash = makeHash(7501)
        let unlinkHash = makeHash(7502)
        let symlinkHash = makeHash(7503)
        let truncFile = isolatedCache.appendingPathComponent("\(truncHash)_trunc.js")
        let unlinkFile = isolatedCache.appendingPathComponent("\(unlinkHash)_unlink.js")
        let symlinkFile = isolatedCache.appendingPathComponent("\(symlinkHash)_sym.js")
        try Data("payload".utf8).write(to: truncFile)
        try Data("payload".utf8).write(to: unlinkFile)
        try Data("payload".utf8).write(to: symlinkFile)

        let snapshot = CapgoUpdater.ManifestCacheSnapshot(cacheFolder: isolatedCache, manifestCount: 64)
        XCTAssertTrue(snapshot.containsReusable(expectedHash: truncHash, fileName: "trunc.js"))
        XCTAssertTrue(snapshot.containsReusable(expectedHash: unlinkHash, fileName: "unlink.js"))
        XCTAssertTrue(snapshot.containsReusable(expectedHash: symlinkHash, fileName: "sym.js"))

        // Mutate entries after first lookup; repeated lookups must re-stat instead of returning stale verdicts.
        try Data().write(to: truncFile)
        try fileManager.removeItem(at: unlinkFile)
        try fileManager.removeItem(at: symlinkFile)
        try fileManager.createSymbolicLink(at: symlinkFile, withDestinationURL: outside)

        XCTAssertFalse(snapshot.containsReusable(expectedHash: truncHash, fileName: "trunc.js"))
        XCTAssertFalse(snapshot.containsReusable(expectedHash: unlinkHash, fileName: "unlink.js"))
        XCTAssertFalse(snapshot.containsReusable(expectedHash: symlinkHash, fileName: "sym.js"))
    }

    func testManifestCacheSnapshotFallsBackOnExecuteOnlyCacheDirectory() throws {
        let execOnlyCache = tempRoot.appendingPathComponent("exec-only-cache")
        try fileManager.createDirectory(at: execOnlyCache, withIntermediateDirectories: true)
        defer { try? fileManager.setAttributes([.posixPermissions: 0o755], ofItemAtPath: execOnlyCache.path) }

        let outside = tempRoot.appendingPathComponent("exec-outside.js")
        try Data("outside".utf8).write(to: outside)
        let regHash = makeHash(7601)
        let zeroHash = makeHash(7602)
        let symHash = makeHash(7603)
        let dirHash = makeHash(7604)

        try Data("ok".utf8).write(to: execOnlyCache.appendingPathComponent("\(regHash)_ok.js"))
        try Data().write(to: execOnlyCache.appendingPathComponent("\(emptySha256)_empty.txt"))
        try Data().write(to: execOnlyCache.appendingPathComponent("\(zeroHash)_zero.js"))
        try fileManager.createSymbolicLink(
            at: execOnlyCache.appendingPathComponent("\(symHash)_sym.js"),
            withDestinationURL: outside
        )
        try fileManager.createDirectory(
            at: execOnlyCache.appendingPathComponent("\(dirHash)_dir.js"),
            withIntermediateDirectories: true
        )
        try fileManager.setAttributes([.posixPermissions: 0o111], ofItemAtPath: execOnlyCache.path)

        for count in [1, 100] {
            let snapshot = CapgoUpdater.ManifestCacheSnapshot(cacheFolder: execOnlyCache, manifestCount: count)
            XCTAssertTrue(snapshot.containsReusable(expectedHash: regHash, fileName: "ok.js"), "count=\(count)")
            XCTAssertTrue(snapshot.containsReusable(expectedHash: emptySha256, fileName: "empty.txt"), "count=\(count)")
            XCTAssertFalse(snapshot.containsReusable(expectedHash: zeroHash, fileName: "zero.js"), "count=\(count)")
            XCTAssertFalse(snapshot.containsReusable(expectedHash: symHash, fileName: "sym.js"), "count=\(count)")
            XCTAssertFalse(snapshot.containsReusable(expectedHash: dirHash, fileName: "dir.js"), "count=\(count)")
            XCTAssertFalse(snapshot.containsReusable(expectedHash: makeHash(7699), fileName: "missing.js"), "count=\(count)")
        }
    }
}

extension ManifestLookupFastPathTests {
    func testLastPathComponentMatchesNSStringForCombiningMarkAfterSlash() {
        let inputs = ["dir/\u{0301}name.js", "a/b/\u{0301}", "plain.js", "a//b.js", "dir/sub/", "x/\u{0308}y/z\u{0301}.js.br"]
        for input in inputs {
            XCTAssertEqual(String(CapgoUpdater.lastPathComponent(of: input)), (input as NSString).lastPathComponent, input)
        }
    }

    func testCurrentBundleFileResolverRejectsSwappedParentDirectoryGeneration() throws {
        let bundle = tempRoot.appendingPathComponent("swap-bundle")
        let dir = bundle.appendingPathComponent("assets")
        try fileManager.createDirectory(at: dir, withIntermediateDirectories: true)
        try Data("v1".utf8).write(to: dir.appendingPathComponent("app.js"))

        let resolver = try XCTUnwrap(CapgoUpdater.CurrentBundleFileResolver(bundleRoot: bundle))
        XCTAssertNotNil(resolver.resolve(fileName: "assets/app.js"))

        // Replace the verified parent with a new directory generation; cached verdicts must not be reused.
        try fileManager.moveItem(at: dir, to: bundle.appendingPathComponent("assets-old"))
        try fileManager.createDirectory(at: dir, withIntermediateDirectories: true)
        try Data("v2".utf8).write(to: dir.appendingPathComponent("app.js"))
        XCTAssertNil(resolver.resolve(fileName: "assets/app.js"))

        // A fresh resolver verifies the new generation again.
        let fresh = try XCTUnwrap(CapgoUpdater.CurrentBundleFileResolver(bundleRoot: bundle))
        XCTAssertNotNil(fresh.resolve(fileName: "assets/app.js"))
    }

    func testCurrentBundleFileResolverRejectsRelocatedParentReplacedBySymlink() throws {
        let bundle = tempRoot.appendingPathComponent("reloc-bundle")
        let dir = bundle.appendingPathComponent("assets")
        try fileManager.createDirectory(at: dir, withIntermediateDirectories: true)
        try Data("a".utf8).write(to: dir.appendingPathComponent("a.js"))
        try Data("b".utf8).write(to: dir.appendingPathComponent("b.js"))

        let resolver = try XCTUnwrap(CapgoUpdater.CurrentBundleFileResolver(bundleRoot: bundle))
        XCTAssertNotNil(resolver.resolve(fileName: "assets/a.js"))

        // Relocate the verified directory, keeping its inode, then point the original path at it.
        let relocated = tempRoot.appendingPathComponent("relocated-assets")
        try fileManager.moveItem(at: dir, to: relocated)
        try fileManager.createSymbolicLink(at: dir, withDestinationURL: relocated)
        XCTAssertNil(resolver.resolve(fileName: "assets/b.js"))
    }

    func testCurrentBundleFileResolverRejectsRelocatedAncestorReplacedBySymlink() throws {
        let bundle = tempRoot.appendingPathComponent("reloc-ancestor-bundle")
        let ancestor = bundle.appendingPathComponent("assets")
        let nested = ancestor.appendingPathComponent("nested")
        try fileManager.createDirectory(at: nested, withIntermediateDirectories: true)
        try Data("a".utf8).write(to: nested.appendingPathComponent("a.js"))
        try Data("b".utf8).write(to: nested.appendingPathComponent("b.js"))

        let resolver = try XCTUnwrap(CapgoUpdater.CurrentBundleFileResolver(bundleRoot: bundle))
        XCTAssertNotNil(resolver.resolve(fileName: "assets/nested/a.js"))

        // Move an ancestor out of the bundle and link it back: `nested` keeps its inode, but the path escapes.
        let relocated = tempRoot.appendingPathComponent("relocated-ancestor")
        try fileManager.moveItem(at: ancestor, to: relocated)
        try fileManager.createSymbolicLink(at: ancestor, withDestinationURL: relocated)
        XCTAssertNil(resolver.resolve(fileName: "assets/nested/b.js"))
        XCTAssertNil(resolver.resolve(fileName: "assets/nested/a.js"))
    }

    func testCurrentBundleFileResolverRejectsRelocatedRootReplacedBySymlink() throws {
        let bundle = tempRoot.appendingPathComponent("reloc-root-bundle")
        try fileManager.createDirectory(at: bundle, withIntermediateDirectories: true)
        try Data("root".utf8).write(to: bundle.appendingPathComponent("index.html"))

        let resolver = try XCTUnwrap(CapgoUpdater.CurrentBundleFileResolver(bundleRoot: bundle))
        XCTAssertNotNil(resolver.resolve(fileName: "index.html"))

        // Root paths keep a trailing slash; relocating the bundle and linking it back must still miss.
        let relocated = tempRoot.appendingPathComponent("relocated-root")
        try fileManager.moveItem(at: bundle, to: relocated)
        try fileManager.createSymbolicLink(at: bundle, withDestinationURL: relocated)
        XCTAssertNil(resolver.resolve(fileName: "index.html"))
    }
}

extension ManifestLookupFastPathTests {
    func testNormalizationSplitsOnSeparatorBytesBeforeCombiningMarks() throws {
        // `/` followed by U+0301 is still a separator; `.` segments must be dropped on the same byte boundaries.
        XCTAssertEqual(try CapgoUpdater.normalizeRelativePathInsideDirectory("./a/\u{0301}x/./b.js"), "a/\u{0301}x/b.js")
        XCTAssertEqual(try CapgoUpdater.normalizeRelativePathInsideDirectory("a//./\u{0301}.js"), "a/\u{0301}.js")
        XCTAssertThrowsError(try CapgoUpdater.normalizeRelativePathInsideDirectory("a/\u{0301}/../b.js"))
    }

    func testResolveManifestTargetPathAcceptsRootNameStartingWithCombiningMark() throws {
        let bundle = tempRoot.appendingPathComponent("combining-root-bundle")
        try fileManager.createDirectory(at: bundle, withIntermediateDirectories: true)
        let fileName = "\u{0301}x.js"
        try Data("mark".utf8).write(to: bundle.appendingPathComponent(fileName))

        // Lookup already accepts this name; download must resolve the same path.
        XCTAssertEqual(try CapgoUpdater.normalizeManifestRelativePath(fileName), fileName)
        let resolved = try CapgoUpdater.resolveManifestTargetPath(baseDirectory: bundle, fileName: fileName)
        XCTAssertTrue(CapgoUpdater.pathHasUTF8Prefix(resolved.path, prefix: CapgoUpdater.standardizedBasePath(bundle)))
        XCTAssertEqual(try Data(contentsOf: resolved), Data("mark".utf8))

        let resolver = try XCTUnwrap(CapgoUpdater.CurrentBundleFileResolver(bundleRoot: bundle))
        XCTAssertNotNil(resolver.resolve(fileName: fileName))
        XCTAssertThrowsError(try CapgoUpdater.resolveManifestTargetPath(baseDirectory: bundle, fileName: "../\u{0301}x.js"))
    }

    func testLookupAndDownloadRejectBackslashFollowedByCombiningMark() throws {
        let bundle = tempRoot.appendingPathComponent("backslash-mark-bundle")
        try fileManager.createDirectory(at: bundle.appendingPathComponent("assets"), withIntermediateDirectories: true)
        let fileName = "assets/\\\u{0301}x.js"

        XCTAssertThrowsError(try CapgoUpdater.normalizeManifestRelativePath(fileName))
        XCTAssertThrowsError(try CapgoUpdater.resolveManifestTargetPath(baseDirectory: bundle, fileName: fileName))
        XCTAssertNil(CapgoUpdater.resolveCurrentBundleFile(bundleRoot: bundle, fileName: fileName))
        XCTAssertFalse(CapgoUpdater.isSafeZipSymlinkTarget("assets/\\\u{0301}x.js"))
        XCTAssertTrue(CapgoUpdater.isSafeZipSymlinkTarget("assets/app.js"))
    }

    func testCacheSnapshotMissesBecomeLiveAfterCacheDirectoryChanges() throws {
        let isolatedCache = tempRoot.appendingPathComponent("snapshot-live-cache")
        try fileManager.createDirectory(at: isolatedCache, withIntermediateDirectories: true)
        let lateHash = makeHash(7601)
        let snapshot = CapgoUpdater.ManifestCacheSnapshot(cacheFolder: isolatedCache, manifestCount: 64)
        XCTAssertFalse(snapshot.containsReusable(expectedHash: lateHash, fileName: "late.js"))

        // A concurrent download publishes the file after the snapshot: the miss must not stay definitive.
        try Data("payload".utf8).write(to: isolatedCache.appendingPathComponent("\(lateHash)_late.js"))
        XCTAssertTrue(snapshot.containsReusable(expectedHash: lateHash, fileName: "late.js"))
    }

    func testCacheSnapshotForMissingDirectoryProbesLiveOnceCreated() throws {
        let lateCache = tempRoot.appendingPathComponent("snapshot-created-later")
        let hash = makeHash(7602)
        let snapshot = CapgoUpdater.ManifestCacheSnapshot(cacheFolder: lateCache, manifestCount: 64)
        XCTAssertFalse(snapshot.containsReusable(expectedHash: hash, fileName: "x.js"))
        try fileManager.createDirectory(at: lateCache, withIntermediateDirectories: true)
        try Data("payload".utf8).write(to: lateCache.appendingPathComponent("\(hash)_x.js"))
        XCTAssertTrue(snapshot.containsReusable(expectedHash: hash, fileName: "x.js"))
    }
}

extension ManifestLookupFastPathTests {
    func testCacheSnapshotFollowsReplacedCacheDirectory() throws {
        let cacheDir = tempRoot.appendingPathComponent("snapshot-replaced-cache")
        try fileManager.createDirectory(at: cacheDir, withIntermediateDirectories: true)
        let oldHash = makeHash(7701)
        let newHash = makeHash(7702)
        try Data("old".utf8).write(to: cacheDir.appendingPathComponent("\(oldHash)_old.js"))
        let snapshot = CapgoUpdater.ManifestCacheSnapshot(cacheFolder: cacheDir, manifestCount: 64)
        XCTAssertTrue(snapshot.containsReusable(expectedHash: oldHash, fileName: "old.js"))

        // Replace the whole cache directory: retired files must not be reported, new ones must be found.
        try fileManager.moveItem(at: cacheDir, to: tempRoot.appendingPathComponent("snapshot-replaced-cache-retired"))
        try fileManager.createDirectory(at: cacheDir, withIntermediateDirectories: true)
        try Data("new".utf8).write(to: cacheDir.appendingPathComponent("\(newHash)_new.js"))
        XCTAssertFalse(snapshot.containsReusable(expectedHash: oldHash, fileName: "old.js"))
        XCTAssertTrue(snapshot.containsReusable(expectedHash: newHash, fileName: "new.js"))
    }

    func testCacheSnapshotDefersToFilesystemForNonASCIINames() throws {
        let cacheDir = tempRoot.appendingPathComponent("snapshot-unicode-cache")
        try fileManager.createDirectory(at: cacheDir, withIntermediateDirectories: true)
        let hash = makeHash(7703)
        try Data("sigma".utf8).write(to: cacheDir.appendingPathComponent("\(hash)_\u{03A3}.txt"))
        let snapshot = CapgoUpdater.ManifestCacheSnapshot(cacheFolder: cacheDir, manifestCount: 64)
        // Ground truth is the filesystem's own lookup for the alternate spelling.
        var info = Darwin.stat()
        let liveHit = Darwin.lstat(cacheDir.appendingPathComponent("\(hash)_\u{03C2}.txt").path, &info) == 0
        XCTAssertEqual(snapshot.containsReusable(expectedHash: hash, fileName: "\u{03C2}.txt"), liveHit)
        XCTAssertTrue(snapshot.containsReusable(expectedHash: hash, fileName: "\u{03A3}.txt"))
    }
}

extension ManifestLookupFastPathTests {
    func testCacheSnapshotAsciiQueryMatchesFilesystemForNonASCIIEntry() throws {
        let cacheDir = tempRoot.appendingPathComponent("snapshot-eszett-cache")
        try fileManager.createDirectory(at: cacheDir, withIntermediateDirectories: true)
        let hash = makeHash(7801)
        try Data("eszett".utf8).write(to: cacheDir.appendingPathComponent("\(hash)_\u{00DF}.js"))
        for count in [63, 64] {
            let snapshot = CapgoUpdater.ManifestCacheSnapshot(cacheFolder: cacheDir, manifestCount: count)
            // An ASCII key may alias a non-ASCII entry under filesystem folding; the filesystem decides.
            var info = Darwin.stat()
            let liveHit = Darwin.lstat(cacheDir.appendingPathComponent("\(hash)_ss.js").path, &info) == 0
            XCTAssertEqual(snapshot.containsReusable(expectedHash: hash, fileName: "ss.js"), liveHit, "count \(count)")
        }
    }

    func testCurrentBundleFileResolverResolvesUnderSearchOnlyParent() throws {
        let bundle = tempRoot.appendingPathComponent("search-only-bundle")
        let dir = bundle.appendingPathComponent("assets")
        try fileManager.createDirectory(at: dir, withIntermediateDirectories: true)
        try Data("payload".utf8).write(to: dir.appendingPathComponent("app.js"))
        XCTAssertEqual(chmod(dir.path, 0o111), 0)
        defer { _ = chmod(dir.path, 0o755) }

        let resolver = try XCTUnwrap(CapgoUpdater.CurrentBundleFileResolver(bundleRoot: bundle))
        XCTAssertEqual(resolver.resolve(fileName: "assets/app.js")?.path, dir.appendingPathComponent("app.js").path)
        XCTAssertNil(resolver.resolve(fileName: "assets/missing.js"))
    }

    func testOpenVerifiedLookupDirectoryRejectsOtherGeneration() throws {
        let dir = tempRoot.appendingPathComponent("verified-handle")
        try fileManager.createDirectory(at: dir, withIntermediateDirectories: true)
        var info = Darwin.stat()
        XCTAssertEqual(fstatat(AT_FDCWD, dir.path, &info, 0), 0)
        let matching = CapgoUpdater.CurrentBundleFileResolver.openVerifiedLookupDirectory(
            dir.path,
            device: info.st_dev,
            inode: info.st_ino
        )
        XCTAssertGreaterThanOrEqual(matching, 0)
        if matching >= 0 {
            Darwin.close(matching)
        }
        // The path now names another directory generation: the handle must not be kept.
        try fileManager.moveItem(at: dir, to: tempRoot.appendingPathComponent("verified-handle-old"))
        try fileManager.createDirectory(at: dir, withIntermediateDirectories: true)
        XCTAssertEqual(
            CapgoUpdater.CurrentBundleFileResolver.openVerifiedLookupDirectory(dir.path, device: info.st_dev, inode: info.st_ino),
            -1
        )
    }
}
