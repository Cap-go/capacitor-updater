import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

/// The delta cache is purgeable: a manifest update must then reuse the installed bundle instead of the network.
final class CurrentBundleReuseTests: XCTestCase {
    private final class RequestLog {
        private let lock = NSLock()
        private var paths: [String] = []

        var names: [String] {
            lock.lock()
            defer { lock.unlock() }
            return paths.sorted()
        }

        func add(_ path: String) {
            lock.lock()
            paths.append(path)
            lock.unlock()
        }

        deinit {
            // SwiftLint required_deinit; no owned resources to release.
        }
    }

    private let manager = FileManager.default
    private let cache = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("capgo_downloads")
    // Unique content per run, so no other test can have filled the shared delta cache with it.
    private let salt = UUID().uuidString
    private let requests = RequestLog()
    private var remote: [String: Data] = [:]
    private var hashes: Set<String> = []
    private var installed: [String] = []
    private var savedPath: String?
    // swiftlint:disable implicitly_unwrapped_optional
    private var server: LoopbackHTTPServer!
    private var updater: CapgoUpdater!
    private var current: URL!
    // swiftlint:enable implicitly_unwrapped_optional

    override func setUpWithError() throws {
        try super.setUpWithError()
        server = try LoopbackHTTPServer()
        updater = CapgoUpdater()
        updater.httpsOnly = false
        updater.timeout = 5
        updater.setLogger(Logger(withTag: "current-bundle", options: Logger.Options(level: .silent)))
        savedPath = UserDefaults.standard.string(forKey: updater.CAP_SERVER_PATH)
        current = try updater.getBundleDirectory(id: String(salt.prefix(8)) + "ab")
        try manager.createDirectory(at: current, withIntermediateDirectories: true)
        UserDefaults.standard.set(current.path, forKey: updater.CAP_SERVER_PATH)
    }

    override func tearDownWithError() throws {
        updater.currentBundleLinkOverrideForTesting = nil
        updater.currentBundleAfterHashHookForTesting = nil
        UserDefaults.standard.set(savedPath, forKey: updater.CAP_SERVER_PATH)
        for id in installed { _ = updater.delete(id: id, removeInfo: true) }
        updater.shutdown()
        server.stop()
        try? manager.removeItem(at: current)
        for name in (try? manager.contentsOfDirectory(atPath: cache.path)) ?? [] where hashes.contains(String(name.prefix(64))) {
            try? manager.removeItem(at: cache.appendingPathComponent(name))
        }
        try super.tearDownWithError()
    }

    func testPurgedCacheDownloadsOnlyChangedFiles() throws {
        var manifest = try (0..<40).map { try entry("assets/\($0).js", "same \($0)", installed: "same \($0)") }
        manifest.append(try entry("index.html", "new", installed: "old"))
        manifest.append(try entry("assets/new.js", "added", installed: nil))
        manifest.append(try entry("packed.js.br", "decoded", installed: nil))
        try write("decoded", to: current.appendingPathComponent("packed.js"))

        XCTAssertEqual(
            updater.getMissingBundleFiles(manifest: manifest, sessionKey: "").compactMap(\.file_name), ["index.html", "assets/new.js"]
        )
        let target = try install(manifest)

        XCTAssertEqual(requests.names, ["/assets/new.js", "/index.html"])
        for index in 0..<40 { XCTAssertEqual(try read("assets/\(index).js", in: target), salted("same \(index)")) }
        XCTAssertEqual(try read("index.html", in: target), salted("new"))
        XCTAssertEqual(try read("packed.js", in: target), salted("decoded"))
        XCTAssertEqual(try read("index.html", in: current), salted("old"), "a mismatch must never write through to the live bundle")
    }

    func testPartialPurgeFillsOnlyTheHoles() throws {
        let manifest = [
            try entry("cached.js", "cached", installed: nil),
            try entry("purged.js", "purged", installed: "purged"),
            try entry("changed.js", "new", installed: "old")
        ]
        try write("cached", to: cache.appendingPathComponent("\(hash("cached"))_cached.js"))

        let target = try install(manifest)

        XCTAssertEqual(requests.names, ["/changed.js"])
        XCTAssertEqual(try read("cached.js", in: target), salted("cached"))
        XCTAssertEqual(try read("purged.js", in: target), salted("purged"))
    }

    func testTamperedCurrentFileIsDownloaded() throws {
        let target = try install([try entry("index.html", "good", installed: "evil"), try entry("empty.js", "code", installed: "")])

        XCTAssertEqual(requests.names, ["/empty.js", "/index.html"])
        XCTAssertEqual(try read("index.html", in: target), salted("good"))
        XCTAssertEqual(try read("index.html", in: current), salted("evil"))
        XCTAssertEqual(try manager.contentsOfDirectory(atPath: target.path).sorted(), ["empty.js", "index.html"])
    }

    func testLinksOutOfTheBundleAreRejected() throws {
        let outside = manager.temporaryDirectory.appendingPathComponent(salt)
        defer { try? manager.removeItem(at: outside) }
        try write("file", to: outside.appendingPathComponent("a.js"))
        try write("directory", to: outside.appendingPathComponent("b.js"))
        try manager.createSymbolicLink(at: current.appendingPathComponent("a.js"), withDestinationURL: outside.appendingPathComponent("a.js"))
        try manager.createSymbolicLink(at: current.appendingPathComponent("dir"), withDestinationURL: outside)

        _ = try install([try entry("a.js", "file", installed: nil), try entry("dir/b.js", "directory", installed: nil)])

        XCTAssertEqual(requests.names, ["/a.js", "/dir/b.js"])
        XCTAssertNil(CapgoUpdater.resolveCurrentBundleFile(bundleRoot: current, fileName: "../\(current.lastPathComponent)/a.js"))
    }

    func testBuiltinOrMissingCurrentBundleIsSkipped() throws {
        let manifest = [try entry("a.js", "same", installed: "same")]
        for path in ["public", "", current.deletingLastPathComponent().appendingPathComponent("missing001").path] {
            UserDefaults.standard.set(path, forKey: updater.CAP_SERVER_PATH)
            XCTAssertEqual(updater.getMissingBundleFiles(manifest: manifest, sessionKey: "").count, 1, path)
        }
    }

    func testBundleDeletedMidwayFallsBackToTheNetwork() throws {
        var manifest = [try entry("first.js", "new", installed: nil)]
        manifest += try (0..<200).map { try entry("\($0).js", "same \($0)", installed: "same \($0)") }
        let directory: URL = current

        let target = try install(manifest) { try? FileManager.default.removeItem(at: directory) }

        for index in 0..<200 { XCTAssertEqual(try read("\(index).js", in: target), salted("same \(index)")) }
    }

    private func trackLinkCalls() -> () -> Int {
        var linkCalls = 0
        updater.currentBundleLinkOverrideForTesting = { src, dst in
            linkCalls += 1
            return Darwin.link(src, dst)
        }
        return { linkCalls }
    }

    func testModifiedFilePerformsZeroLinkOrDestinationMutations() throws {
        try write("old", to: current.appendingPathComponent("assets/app.js"))
        let destParent = manager.temporaryDirectory.appendingPathComponent("capgo-zero-mut-\(salt)/assets")
        defer { try? manager.removeItem(at: destParent.deletingLastPathComponent()) }
        let cacheFile = cache.appendingPathComponent("\(hash("new"))_app.js")
        let linkCount = trackLinkCalls()

        let reused = updater.tryReuseCurrentBundleFile(
            bundleRoot: current,
            fileName: "assets/app.js",
            to: destParent.appendingPathComponent("app.js"),
            expectedHash: hash("new"),
            bundleRealPath: CapgoUpdater.resolveCanonicalDirectoryPath(current),
            cacheFilePath: cacheFile
        )

        XCTAssertFalse(reused)
        XCTAssertEqual(linkCount(), 0, "modified file must perform zero link mutations")
        XCTAssertFalse(manager.fileExists(atPath: destParent.path))
        XCTAssertFalse(manager.fileExists(atPath: cacheFile.path))
    }

    func testUnchangedFileHardlinksAndRepopulatesDeltaCache() throws {
        let source = current.appendingPathComponent("assets/chunk.js")
        try write("unchanged", to: source)
        let expectedHash = hash("unchanged")
        let destParent = manager.temporaryDirectory.appendingPathComponent("capgo-hardlink-\(salt)/assets")
        defer { try? manager.removeItem(at: destParent.deletingLastPathComponent()) }
        let dest = destParent.appendingPathComponent("chunk.js")
        let cacheFile = cache.appendingPathComponent("\(expectedHash)_chunk.js")
        XCTAssertFalse(manager.fileExists(atPath: cacheFile.path))

        let reused = updater.tryReuseCurrentBundleFile(
            bundleRoot: current,
            fileName: "assets/chunk.js",
            to: dest,
            expectedHash: expectedHash,
            bundleRealPath: CapgoUpdater.resolveCanonicalDirectoryPath(current),
            cacheFilePath: cacheFile
        )

        XCTAssertTrue(reused)
        XCTAssertEqual(try String(contentsOf: dest, encoding: .utf8), salted("unchanged"))
        XCTAssertTrue(manager.fileExists(atPath: cacheFile.path))
        var srcStat = Darwin.stat()
        var destStat = Darwin.stat()
        var cacheStat = Darwin.stat()
        XCTAssertEqual(Darwin.lstat(source.path, &srcStat), 0)
        XCTAssertEqual(Darwin.lstat(dest.path, &destStat), 0)
        XCTAssertEqual(Darwin.lstat(cacheFile.path, &cacheStat), 0)
        XCTAssertEqual(srcStat.st_ino, destStat.st_ino)
        XCTAssertEqual(srcStat.st_ino, cacheStat.st_ino)
    }

    func testCopyFallbackVerifiesOpenDescriptorWhenHardlinkFails() throws {
        let source = current.appendingPathComponent("fallback.js")
        try write("fallback-body", to: source)
        let destParent = manager.temporaryDirectory.appendingPathComponent("capgo-fallback-\(salt)")
        defer { try? manager.removeItem(at: destParent) }
        let dest = destParent.appendingPathComponent("fallback.js")
        updater.currentBundleLinkOverrideForTesting = { _, _ in
            errno = EXDEV
            return -1
        }

        let reused = updater.tryReuseCurrentBundleFile(
            bundleRoot: current,
            fileName: "fallback.js",
            to: dest,
            expectedHash: hash("fallback-body"),
            bundleRealPath: CapgoUpdater.resolveCanonicalDirectoryPath(current)
        )

        XCTAssertTrue(reused)
        XCTAssertEqual(try String(contentsOf: dest, encoding: .utf8), salted("fallback-body"))
        var srcStat = Darwin.stat()
        var destStat = Darwin.stat()
        XCTAssertEqual(Darwin.lstat(source.path, &srcStat), 0)
        XCTAssertEqual(Darwin.lstat(dest.path, &destStat), 0)
        XCTAssertNotEqual(srcStat.st_ino, destStat.st_ino)
    }

    func testDirectSymlinkAndTraversalRejectionPerformsZeroLinks() throws {
        let outside = manager.temporaryDirectory.appendingPathComponent("capgo-outside-\(salt)")
        let destDir = manager.temporaryDirectory.appendingPathComponent("capgo-reject-\(salt)")
        defer {
            try? manager.removeItem(at: outside)
            try? manager.removeItem(at: destDir)
        }
        try write("secret", to: outside.appendingPathComponent("escape.js"))
        try write("secret", to: outside.appendingPathComponent("\u{0301}x.js"))
        try manager.createSymbolicLink(
            at: current.appendingPathComponent("sym.js"),
            withDestinationURL: outside.appendingPathComponent("escape.js")
        )
        try manager.createSymbolicLink(at: current.appendingPathComponent("symdir"), withDestinationURL: outside)
        let expectedHash = hash("secret")
        let realRoot = CapgoUpdater.resolveCanonicalDirectoryPath(current)
        let linkCount = trackLinkCalls()

        for (candidate, outName) in [
            ("sym.js", "sym.js"),
            ("symdir/escape.js", "escape.js"),
            ("symdir/\u{0301}x.js", "combining.js"),
            ("../\u{0301}escape.js", "combining-trav.js"),
            ("../\(current.lastPathComponent)/sym.js", "trav.js")
        ] {
            XCTAssertFalse(
                updater.tryReuseCurrentBundleFile(
                    bundleRoot: current,
                    fileName: candidate,
                    to: destDir.appendingPathComponent(outName),
                    expectedHash: expectedHash,
                    bundleRealPath: realRoot
                ),
                candidate
            )
        }
        XCTAssertTrue(CapgoUpdater.containsPathTraversalSegment("../\u{0301}escape.js"))
        XCTAssertTrue(CapgoUpdater.isStaleUpdaterTempFileName("capgo-cache-deadbeef-1.tmp"))
        XCTAssertEqual(linkCount(), 0)
        XCTAssertFalse(manager.fileExists(atPath: destDir.path))
    }

    func testConcurrentToctouReplacementIsRejected() throws {
        let source = current.appendingPathComponent("race.js")
        let replacement = current.appendingPathComponent("tampered.tmp")
        try write("good", to: source)
        try write("evil", to: replacement)
        let destDir = manager.temporaryDirectory.appendingPathComponent("capgo-toctou-\(salt)")
        defer { try? manager.removeItem(at: destDir) }
        let dest = destDir.appendingPathComponent("race.js")
        updater.currentBundleAfterHashHookForTesting = {
            _ = Darwin.rename(replacement.path, source.path)
        }

        let reused = updater.tryReuseCurrentBundleFile(
            bundleRoot: current,
            fileName: "race.js",
            to: dest,
            expectedHash: hash("good"),
            bundleRealPath: CapgoUpdater.resolveCanonicalDirectoryPath(current)
        )

        XCTAssertFalse(reused, "swapped inode must be rejected")
        XCTAssertFalse(manager.fileExists(atPath: dest.path))
        let leftovers = (try? manager.contentsOfDirectory(atPath: destDir.path)) ?? []
        XCTAssertTrue(leftovers.isEmpty, "no temp files should remain: \(leftovers)")
    }

    private func install(_ manifest: [ManifestEntry], onRequest: @escaping () -> Void = {}) throws -> URL {
        let files = remote
        let log = requests
        server.respond { request in
            log.add(request.path)
            onRequest()
            guard let body = files[request.path] else { return .init(status: 404, body: Data()) }
            return .init(status: 200, body: body)
        }
        let bundle = try updater.downloadManifest(manifest: manifest, version: "2.0.0", sessionKey: "")
        installed.append(bundle.getId())
        return try updater.getBundleDirectory(id: bundle.getId())
    }

    /// Serves `content`; the installed bundle holds `installed` at the same path, or nothing when nil.
    private func entry(_ name: String, _ content: String, installed: String?) throws -> ManifestEntry {
        remote["/\(name)"] = Data(salted(content).utf8)
        if let installed {
            try write(installed, to: current.appendingPathComponent(name))
        }
        return ManifestEntry(file_name: name, file_hash: hash(content), download_url: server.baseURL.appendingPathComponent(name).absoluteString)
    }

    private func salted(_ content: String) -> String { content.isEmpty ? "" : "\(content) \(salt)" }

    private func hash(_ content: String) -> String {
        let value = CryptoCipher.sha256Hex(Data(salted(content).utf8))
        hashes.insert(value)
        return value
    }

    private func write(_ content: String, to file: URL) throws {
        try manager.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data(salted(content).utf8).write(to: file)
    }

    private func read(_ name: String, in root: URL) throws -> String {
        try String(contentsOf: root.appendingPathComponent(name), encoding: .utf8)
    }
}
