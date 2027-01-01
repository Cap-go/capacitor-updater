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

    private final class LowDiskUpdater: CapgoUpdater {
        var freeSpace: Int64?
        var builtinFolder: URL?
        var estimateCount = 0
        var afterEstimate: () -> Void = {}
        /// Replaces the count's time limit, for tests whose result must not depend on runner speed.
        var countLimit: TimeInterval?

        override func builtinFolderURL() -> URL {
            builtinFolder ?? super.builtinFolderURL()
        }

        override func availableDiskSpaceBytes(for path: String) throws -> Int64? {
            try freeSpace ?? super.availableDiskSpaceBytes(for: path)
        }

        override func missingFilesDiskEstimate(
            manifest: [ManifestEntry], sessionKey: String, limit: TimeInterval
        ) -> (missing: Int, bytes: Int64, copied: Set<String>) {
            estimateCount += 1
            defer { afterEstimate() }
            return super.missingFilesDiskEstimate(manifest: manifest, sessionKey: sessionKey, limit: countLimit ?? limit)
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
    private var updater: LowDiskUpdater!
    private var current: URL!
    // swiftlint:enable implicitly_unwrapped_optional

    override func setUpWithError() throws {
        try super.setUpWithError()
        server = try LoopbackHTTPServer()
        updater = LowDiskUpdater()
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

    private func install(_ manifest: [ManifestEntry], beforeTransfer: (() throws -> Void)? = nil, onRequest: @escaping () -> Void = {}) throws -> URL {
        let files = remote
        let log = requests
        server.respond { request in
            log.add(request.path)
            onRequest()
            guard let body = files[request.path] else { return .init(status: 404, body: Data()) }
            return .init(status: 200, body: body)
        }
        let bundle = try updater.downloadManifestWithTransferHook(
            manifest: manifest, version: "2.0.0", sessionKey: "", link: nil, comment: nil, beforeTransfer: beforeTransfer
        )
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

// MARK: - Low disk space

extension CurrentBundleReuseTests {
    /// 600 files count for 118 MiB when all of them are downloads. 110 MiB is above the 100 MiB floor.
    private var lowSpace: Int64 { 110 * 1024 * 1024 }

    private func largeManifest(installed: Bool) throws -> [ManifestEntry] {
        var manifest = try (0..<599).map { try entry("\($0).js", "same \($0)", installed: installed ? "same \($0)" : nil) }
        manifest.append(try entry("index.html", "new", installed: "old"))
        return manifest
    }

    private func assertRefusedForSpace(_ manifest: [ManifestEntry], file: StaticString = #filePath, line: UInt = #line) {
        let bundles = Set(updater.list(raw: true).map { $0.getId() })
        XCTAssertThrowsError(try install(manifest), file: file, line: line) { error in
            guard case CustomError.insufficientDiskSpace = error else {
                return XCTFail("Expected insufficientDiskSpace, got \(error)", file: file, line: line)
            }
        }
        XCTAssertEqual(requests.names, [], file: file, line: line)
        XCTAssertEqual(Set(updater.list(raw: true).map { $0.getId() }), bundles, "a refusal leaves no record", file: file, line: line)
    }

    func testLowDiskSpaceCountsOnlyTheFilesToDownload() throws {
        updater.freeSpace = lowSpace
        // A full count on slow runners; the 5 s production limit could skip the builtin check.
        updater.countLimit = 120

        let target = try install(try largeManifest(installed: true))

        XCTAssertEqual(requests.names, ["/index.html"])
        XCTAssertEqual(try read("index.html", in: target), salted("new"))
        XCTAssertEqual(try read("598.js", in: target), salted("same 598"))
    }

    func testLowDiskSpaceStillRefusesANewBundle() throws {
        updater.freeSpace = lowSpace
        // A full count on slow runners; the 5 s production limit could skip the builtin check.
        updater.countLimit = 120

        assertRefusedForSpace(try largeManifest(installed: false))
    }

    func testDiskSpaceFloorAppliesWhenNothingIsMissing() throws {
        updater.freeSpace = 99 * 1024 * 1024

        assertRefusedForSpace([try entry("a.js", "same", installed: "same")])
        assertRefusedForSpace(try largeManifest(installed: true))
        XCTAssertEqual(updater.estimateCount, 0, "below the floor a count can only refuse: no file may be read")
    }

    func testLowDiskSpaceStillRejectsATamperedDownload() throws {
        updater.freeSpace = lowSpace
        // A full count on slow runners; the 5 s production limit could skip the builtin check.
        updater.countLimit = 120
        let manifest = try largeManifest(installed: true)
        remote["/index.html"] = Data("evil".utf8)

        XCTAssertThrowsError(try install(manifest)) { error in
            if case CustomError.insufficientDiskSpace = error { XCTFail("The download must start") }
        }
        XCTAssertEqual(Set(requests.names), ["/index.html"])
        XCTAssertFalse(updater.list(raw: true).contains { $0.getVersionName() == "2.0.0" && !$0.isErrorStatus() })
        for bundle in updater.list(raw: true) where bundle.getVersionName() == "2.0.0" { installed.append(bundle.getId()) }
        updater.resetIncompleteDownloadRetryCount(version: "2.0.0")
    }

    func testFilesAreCountedOnlyWhenTheFullEstimateDoesNotFit() throws {
        let manifest = try largeManifest(installed: true)
        updater.freeSpace = 120 * 1024 * 1024
        _ = try install(manifest)
        XCTAssertEqual(updater.estimateCount, 0)
    }

    func testFilesNotCheckedInTimeCountAsDownloads() throws {
        let manifest = try largeManifest(installed: true)

        let unchecked = updater.missingFilesDiskEstimate(manifest: manifest, sessionKey: "", limit: 0)
        XCTAssertEqual(unchecked.missing, 600)
        XCTAssertEqual(unchecked.bytes, CapgoUpdater.manifestDiskEstimate(fileCount: 600))
        // The byte floor is the same for 1 to 512 files: the count proves every entry was checked.
        let checked = updater.missingFilesDiskEstimate(manifest: manifest, sessionKey: "", limit: 60)
        XCTAssertEqual(checked.missing, 1)
        XCTAssertEqual(checked.bytes, CapgoUpdater.manifestDiskEstimate(fileCount: 1))
    }

    /// 6 MiB, so 100 MiB + 2 x 6 MiB does not fit in `lowSpace`.
    private func installWithLargeBuiltin(matching: Bool) throws {
        let builtin = manager.temporaryDirectory.appendingPathComponent(salt)
        defer { try? manager.removeItem(at: builtin) }
        updater.builtinFolder = builtin
        updater.freeSpace = lowSpace
        // A full count on slow runners; the 5 s production limit could skip the builtin check.
        updater.countLimit = 120
        // Hashing 600 files and 6 MiB can pass the 5 s limit on a busy runner: the builtin copy must be counted.
        let large = String(repeating: "x", count: 6 * 1024 * 1024)
        try write(large, to: builtin.appendingPathComponent("large.js"))
        var manifest = try largeManifest(installed: true)
        if matching {
            manifest.append(try entry("large.js", large, installed: nil))
            assertRefusedForSpace(manifest)
        } else {
            manifest.append(try entry("large.js", "cached", installed: nil))
            try write("cached", to: cache.appendingPathComponent("\(hash("cached"))_large.js"))
            let target = try install(manifest)
            XCTAssertEqual(requests.names, ["/index.html"])
            XCTAssertEqual(try read("large.js", in: target), salted("cached"))
        }
    }

    func testBuiltinFileShadowedByTheCacheIsNotCounted() throws {
        try installWithLargeBuiltin(matching: false)
    }

    func testBuiltinFileThatWillBeCopiedIsCounted() throws {
        try installWithLargeBuiltin(matching: true)
    }

    func testBuiltinFileThatLeavesTheCacheAfterTheCountIsCountedAgain() throws {
        let builtin = manager.temporaryDirectory.appendingPathComponent(salt)
        defer { try? manager.removeItem(at: builtin) }
        updater.builtinFolder = builtin
        updater.freeSpace = lowSpace
        // A full count on slow runners; the 5 s production limit could skip the builtin check.
        updater.countLimit = 120
        let large = String(repeating: "x", count: 6 * 1024 * 1024)
        try write(large, to: builtin.appendingPathComponent("large.js"))
        let cached = cache.appendingPathComponent("\(hash(large))_large.js")
        try write(large, to: cached)
        defer { try? manager.removeItem(at: cached) }
        var manifest = try largeManifest(installed: true)
        manifest.append(try entry("large.js", large, installed: nil))
        updater.afterEstimate = { [weak updater] in
            if updater?.estimateCount == 1 { try? FileManager.default.removeItem(at: cached) }
        }
        let bundles = Set(updater.list(raw: true).map { $0.getId() })

        XCTAssertThrowsError(try install(manifest)) { error in
            guard case CustomError.insufficientDiskSpace = error else { return XCTFail("Expected insufficientDiskSpace, got \(error)") }
        }

        XCTAssertEqual(updater.estimateCount, 2, "the uncounted copy counts again")
        XCTAssertEqual(Set(updater.list(raw: true).map { $0.getId() }), bundles, "a refusal leaves no record")
    }

    func testFilesLostAfterTheCountStopTheDownloadWithoutChargingARetry() throws {
        let version = "2.0.0"
        updater.freeSpace = lowSpace
        // A full count on slow runners; the 5 s production limit could skip the builtin check.
        updater.countLimit = 120
        let manifest = try largeManifest(installed: true)
        let directory: URL = current
        updater.afterEstimate = { try? FileManager.default.removeItem(at: directory) }
        updater.resetIncompleteDownloadRetryCount(version: version)
        updater.incrementIncompleteDownloadRetryCount(version: version)
        updater.reserveIncompleteDownloadRetry(version: version)
        defer { updater.resetIncompleteDownloadRetryCount(version: version) }
        let bundles = Set(updater.list(raw: true).map { $0.getId() })
        var folder: URL?

        XCTAssertThrowsError(try install(manifest, beforeTransfer: {
            XCTAssertTrue(self.updater.chargeIncompleteDownloadRetry(version: version, admittedRetry: false))
            XCTAssertEqual(self.updater.incompleteDownloadRetryCount(version: version), 2)
            folder = try? self.updater.getBundleDirectory(id: self.updater.list(raw: true).first { !bundles.contains($0.getId()) }?.getId() ?? "")
        })) { error in
            guard case CustomError.insufficientDiskSpace = error else { return XCTFail("Expected insufficientDiskSpace, got \(error)") }
        }

        XCTAssertEqual(updater.estimateCount, 2, "counted again once for the whole download")
        XCTAssertLessThanOrEqual(requests.names.count, 1, "never more than the downloads that were admitted")
        XCTAssertEqual(Set(updater.list(raw: true).map { $0.getId() }), bundles, "no bundle can be selected")
        XCTAssertFalse(manager.fileExists(atPath: try XCTUnwrap(folder).path))
        XCTAssertEqual(updater.incompleteDownloadRetryCount(version: version), 1)
        XCTAssertTrue(updater.hasIncompleteDownloadRetryReservation(version: version))
    }

    func testARefusedRecountWinsOverAnEarlierWorkerError() throws {
        let version = "2.0.0"
        updater.freeSpace = lowSpace
        // A full count on slow runners; the 5 s production limit could skip the builtin check.
        updater.countLimit = 120
        let manifest = try largeManifest(installed: true)
        remote = [:]
        let directory: URL = current
        let log = requests
        updater.afterEstimate = { [weak updater] in
            guard updater?.estimateCount == 2 else {
                try? FileManager.default.removeItem(at: directory)
                return
            }
            // Let the admitted download record its 404 first.
            let deadline = Date().addingTimeInterval(5)
            while log.names.isEmpty, Date() < deadline { usleep(10_000) }
            usleep(300_000)
        }
        updater.resetIncompleteDownloadRetryCount(version: version)
        updater.incrementIncompleteDownloadRetryCount(version: version)
        updater.reserveIncompleteDownloadRetry(version: version)
        defer { updater.resetIncompleteDownloadRetryCount(version: version) }
        let bundles = Set(updater.list(raw: true).map { $0.getId() })

        XCTAssertThrowsError(try install(manifest, beforeTransfer: {
            XCTAssertTrue(self.updater.chargeIncompleteDownloadRetry(version: version, admittedRetry: false))
        })) { error in
            guard case CustomError.insufficientDiskSpace = error else { return XCTFail("Expected insufficientDiskSpace, got \(error)") }
        }

        XCTAssertEqual(updater.estimateCount, 2)
        XCTAssertEqual(Set(updater.list(raw: true).map { $0.getId() }), bundles, "no ERROR record")
        XCTAssertEqual(updater.incompleteDownloadRetryCount(version: version), 1)
        XCTAssertTrue(updater.hasIncompleteDownloadRetryReservation(version: version))
    }

    func testARefusedRecountRemovesOnlyItsOwnPartials() throws {
        updater.freeSpace = lowSpace
        // A full count on slow runners; the 5 s production limit could skip the builtin check.
        updater.countLimit = 120
        let manifest = try largeManifest(installed: true)
        let (directory, folder): (URL, URL) = (current, cache)
        let other = CapgoUpdater.manifestPartialURL(cacheFolder: folder, downloadId: "other\(salt)", hash: hash("other"), fileName: "a.js")
        try write("other", to: other)
        defer { try? manager.removeItem(at: other) }
        func partials() -> Set<String> {
            Set(((try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? []).filter { $0.hasPrefix("partial_") })
        }
        let before = partials()
        // The body stops after its first chunk, a full write block that reaches the disk at once, so the refusal always cancels in the middle of it.
        let refused = AtomicBool(initialValue: false)
        server.respond { _ in
            .init(
                status: 200, body: Data(count: 2 * 1024 * 1024), chunkSize: CapgoUpdater.streamBlockBytes,
                waitBeforeContinuingBody: { refused.value }, waitBeforeContinuingBodyTimeout: 10
            )
        }
        var sawPartial = false
        updater.afterEstimate = { [weak updater] in
            try? FileManager.default.removeItem(at: directory)
            let deadline = Date().addingTimeInterval(updater?.estimateCount == 2 ? 8 : 0)
            while !sawPartial, Date() < deadline {
                sawPartial = partials().subtracting(before).contains {
                    (try? Data(contentsOf: folder.appendingPathComponent($0)))?.isEmpty == false
                }
            }
        }

        XCTAssertThrowsError(try updater.downloadManifest(manifest: manifest, version: "2.0.0", sessionKey: "")) { error in
            guard case CustomError.insufficientDiskSpace = error else { return XCTFail("Expected insufficientDiskSpace, got \(error)") }
        }
        refused.value = true
        XCTAssertTrue(sawPartial, "the refusal must come in the middle of a body")
        XCTAssertEqual(partials(), before, "only the partials of the refused download are removed")
    }

    func testAFewFilesLostAfterTheCountAreDownloaded() throws {
        updater.freeSpace = lowSpace
        // A full count on slow runners; the 5 s production limit could skip the builtin check.
        updater.countLimit = 120
        let manifest = try largeManifest(installed: true)
        let lost = (0..<3).map { current.appendingPathComponent("\($0).js") }
        updater.afterEstimate = { for file in lost { try? FileManager.default.removeItem(at: file) } }

        let target = try install(manifest)

        XCTAssertEqual(requests.names, ["/0.js", "/1.js", "/2.js", "/index.html"])
        XCTAssertEqual(updater.estimateCount, 2, "counted again once, not once per file")
        XCTAssertEqual(try read("2.js", in: target), salted("same 2"))
    }
}
