import Darwin
import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

private final class PreflightTestableCapgoUpdater: CapgoUpdater {
    var builtinFolderOverride: URL

    init(builtinFolder: URL) {
        self.builtinFolderOverride = builtinFolder
        super.init()
    }

    override func builtinFolderURL() -> URL {
        builtinFolderOverride
    }

    deinit {
        // SwiftLint required_deinit
    }
}

final class ZipAndManifestPreflightFastPathTests: XCTestCase {
    private var root = URL(fileURLWithPath: NSTemporaryDirectory())

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-preflight-fastpath-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: root)
    }

    /// `fileExists` can miss a case variant that exclusive create still treats as the same name.
    private func volumeCollidesCaseVariantNames() throws -> Bool {
        let first = root.appendingPathComponent("case-probe")
        try Data().write(to: first)
        let second = root.appendingPathComponent("CASE-PROBE")
        let descriptor = Darwin.open(second.path, O_WRONLY | O_CREAT | O_EXCL, 0o644)
        if descriptor >= 0 {
            Darwin.close(descriptor)
            try FileManager.default.removeItem(at: second)
            return false
        }
        let code = errno
        guard code == EEXIST else {
            throw POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO)
        }
        return true
    }

    func testLexicalNormalizationMatchesStandardizedFileURLParity() throws {
        let base = URL(fileURLWithPath: "/capgo-manifest-root").standardizedFileURL
        let validInputs: [(String, Bool)] = [
            ("index.html", true),
            ("assets/app.js", true),
            ("assets/", true),
            ("./assets//nested/./chunk.js", true),
            ("assets/Stra\u{df}e.js", false),
            ("assets/STRASSE.js", true),
            ("caf\u{e9}.js", false),
            ("cafe\u{301}.js", false),
            ("a/\u{0301}b", false),
            ("a/..\u{0301}", false)
        ]
        for (input, expectedASCII) in validInputs {
            let expectedURL = try CapgoUpdater.resolvePathInsideDirectory(baseDirectory: base, relativePath: input)
            let (normalized, isASCII) = try CapgoUpdater.normalizeLexicalRelativePath(input)
            XCTAssertEqual(isASCII, expectedASCII, "ASCII flag mismatch for \(input)")
            XCTAssertEqual("/capgo-manifest-root/\(normalized)", expectedURL.path, "Path parity mismatch for \(input)")
        }

        let rejectedInputs = [
            "",
            ".",
            "./",
            "./.",
            "..",
            "../etc/passwd",
            "foo/../bar",
            "../\u{0301}foo",
            "a/../\u{0301}b",
            "/etc/passwd",
            "~/secret",
            "assets\\index.js",
            "assets\0app.js"
        ]
        for bad in rejectedInputs {
            XCTAssertThrowsError(try CapgoUpdater.normalizeLexicalRelativePath(bad), "Expected rejection for \(bad)")
        }
    }

    func testAsciiFastPathCaseFoldingAndLowercasingMatchICUParity() {
        let samples = [
            "assets/index.html",
            "Assets/Chunks/App.JS",
            "Stra\u{df}e.js",
            "STRASSE.js",
            "caf\u{e9}.js",
            "CAF\u{c9}.js",
            "cafe\u{301}.js",
            "a/\u{0301}B"
        ]
        for sample in samples {
            XCTAssertEqual(CapgoUpdater.fastLowercased(sample), sample.lowercased(), "fastLowercased parity for \(sample)")
            XCTAssertEqual(
                CapgoUpdater.fastCaseFolded(sample),
                sample.folding(options: .caseInsensitive, locale: nil),
                "fastCaseFolded parity for \(sample)"
            )
        }
        XCTAssertEqual(CapgoUpdater.fastCaseFolded("Stra\u{df}e.js"), CapgoUpdater.fastCaseFolded("STRASSE.js"))
        XCTAssertEqual(CapgoUpdater.fastLowercased("CAF\u{c9}.js"), CapgoUpdater.fastLowercased("caf\u{e9}.js"))
    }

    func testExtractRegularFilesHandlesCaseCollisionsUnicodeAndCombiningMarkTraversal() throws {
        let base = root.appendingPathComponent("bundles")
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "preflight-tests", options: Logger.Options(level: .error)))

        // Case-insensitive collision with Straße / STRASSE falls back to ordered extraction (last wins)
        var writer = TestZipWriter()
        writer.addFile("Stra\u{df}e.js", Data("first".utf8))
        for index in 0..<32 {
            writer.addFile("assets/\(index).js", Data([UInt8(index)]))
        }
        writer.addFile("STRASSE.js", Data("second".utf8))
        let unicodeZip = root.appendingPathComponent("strasse.zip")
        try writer.write(to: unicodeZip)
        try updater.saveDownloaded(sourceZip: unicodeZip, id: "strasse", base: base, notify: false)
        XCTAssertEqual(try Data(contentsOf: base.appendingPathComponent("strasse/STRASSE.js")), Data("second".utf8))
        XCTAssertEqual(try Data(contentsOf: base.appendingPathComponent("strasse/assets/31.js")), Data([31]))

        // Combining-mark traversal right after `/` MUST be rejected even in >= 32-entry archives
        var evilWriter = TestZipWriter()
        for index in 0..<32 {
            evilWriter.addFile("assets/\(index).js", Data([1]))
        }
        evilWriter.addFile("../\u{0301}escape.js", Data("bad".utf8))
        let evilZip = root.appendingPathComponent("evil-combining.zip")
        try evilWriter.write(to: evilZip)
        XCTAssertThrowsError(try updater.saveDownloaded(sourceZip: evilZip, id: "evil", base: base, notify: false))
        XCTAssertFalse(FileManager.default.fileExists(atPath: base.appendingPathComponent("evil").path))
    }

    #if DEBUG
    func testParallelExtractFallsBackToOrderedWhenFilesystemNamesCollideDespiteDistinctKeys() throws {
        // Simulate collision keys that disagree with the filesystem, so the parallel create hits EEXIST.
        try XCTSkipUnless(
            try volumeCollidesCaseVariantNames(),
            "Requires a case-insensitive filesystem"
        )
        CapgoUpdater.parallelZipTargetKeyOverride = { $0 }
        defer { CapgoUpdater.parallelZipTargetKeyOverride = nil }
        let base = root.appendingPathComponent("bundles")
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "preflight-tests", options: Logger.Options(level: .silent)))

        var writer = TestZipWriter()
        writer.addFile("App.js", Data("first".utf8))
        for index in 0..<32 {
            writer.addFile("assets/\(index).js", Data([UInt8(index)]))
        }
        writer.addFile("APP.js", Data("second".utf8))
        let zip = root.appendingPathComponent("fs-collision.zip")
        try writer.write(to: zip)
        try updater.saveDownloaded(sourceZip: zip, id: "fs-collision", base: base, notify: false)

        let bundle = base.appendingPathComponent("fs-collision")
        XCTAssertEqual(try Data(contentsOf: bundle.appendingPathComponent("APP.js")), Data("second".utf8))
        XCTAssertEqual(try Data(contentsOf: bundle.appendingPathComponent("assets/31.js")), Data([31]))
        let topLevel = try FileManager.default.contentsOfDirectory(atPath: bundle.path).filter { $0.lowercased() == "app.js" }
        XCTAssertEqual(topLevel.count, 1)
    }
    #endif

    func testCaseVariantFilesAndDirectoriesExtractWithoutStatByName() throws {
        let base = root.appendingPathComponent("bundles")
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "preflight-tests", options: Logger.Options(level: .silent)))
        let caseInsensitive = try volumeCollidesCaseVariantNames()

        for extraFiles in [0, 32] {
            // Ordered (few entries) and parallel (>= 32 entries) extraction of plain ASCII case variants.
            var collision = TestZipWriter()
            collision.addFile("index.html", Data("<html></html>".utf8))
            collision.addFile("Foo.js", Data("first".utf8))
            collision.addFile("foo.js", Data("second".utf8))
            for index in 0..<extraFiles {
                collision.addFile("assets/\(index).js", Data([UInt8(index)]))
            }
            let collisionZip = root.appendingPathComponent("collision-\(extraFiles).zip")
            try collision.write(to: collisionZip)
            let collisionId = "collision-\(extraFiles)"
            try updater.saveDownloaded(sourceZip: collisionZip, id: collisionId, base: base, notify: false)
            let collisionBundle = base.appendingPathComponent(collisionId)
            XCTAssertEqual(try Data(contentsOf: collisionBundle.appendingPathComponent("foo.js")), Data("second".utf8))
            let fooNames = try FileManager.default.contentsOfDirectory(atPath: collisionBundle.path).filter { $0.lowercased() == "foo.js" }
            XCTAssertEqual(fooNames.count, caseInsensitive ? 1 : 2, "extraFiles=\(extraFiles)")

            // Mixed-case roots name one directory on a case-insensitive volume.
            var mixed = TestZipWriter()
            mixed.addFile("Root/index.html", Data("html".utf8))
            mixed.addFile("root/app.js", Data("script".utf8))
            for index in 0..<extraFiles {
                mixed.addFile("Root/assets/\(index).js", Data([UInt8(index)]))
            }
            let mixedZip = root.appendingPathComponent("mixed-\(extraFiles).zip")
            try mixed.write(to: mixedZip)
            let mixedId = "mixed-\(extraFiles)"
            try updater.saveDownloaded(sourceZip: mixedZip, id: mixedId, base: base, notify: false)
            let mixedBundle = base.appendingPathComponent(mixedId)
            if caseInsensitive {
                XCTAssertEqual(try Data(contentsOf: mixedBundle.appendingPathComponent("index.html")), Data("html".utf8))
                XCTAssertEqual(try Data(contentsOf: mixedBundle.appendingPathComponent("app.js")), Data("script".utf8))
            } else {
                XCTAssertEqual(try Data(contentsOf: mixedBundle.appendingPathComponent("Root/index.html")), Data("html".utf8))
                XCTAssertEqual(try Data(contentsOf: mixedBundle.appendingPathComponent("root/app.js")), Data("script".utf8))
            }
        }
    }

    func testCombiningMarkDirectoryAfterSlashExtractsOnOrderedAndParallelPaths() throws {
        let base = root.appendingPathComponent("bundles")
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "preflight-tests", options: Logger.Options(level: .silent)))
        for extraFiles in [0, 32] {
            var writer = TestZipWriter()
            writer.addFile("index.html", Data("<html></html>".utf8))
            writer.addFile("a/\u{0301}b/f.js", Data("mark".utf8))
            for index in 0..<extraFiles {
                writer.addFile("assets/\(index).js", Data([UInt8(index)]))
            }
            let zip = root.appendingPathComponent("mark-\(extraFiles).zip")
            try writer.write(to: zip)
            let id = "mark-\(extraFiles)"
            try updater.saveDownloaded(sourceZip: zip, id: id, base: base, notify: false)
            let file = base.appendingPathComponent(id).appendingPathComponent("a").appendingPathComponent("\u{0301}b").appendingPathComponent("f.js")
            XCTAssertEqual(try Data(contentsOf: file), Data("mark".utf8), "extraFiles=\(extraFiles)")
        }
    }

    func testDirectoryCreationNeverFollowsSymlinksOutsideTheRoot() throws {
        let sandbox = root.appendingPathComponent("sandbox")
        let outside = root.appendingPathComponent("outside")
        try FileManager.default.createDirectory(at: sandbox, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: outside, withIntermediateDirectories: true)
        try FileManager.default.createSymbolicLink(atPath: sandbox.appendingPathComponent("escape").path, withDestinationPath: outside.path)
        try FileManager.default.createDirectory(at: sandbox.appendingPathComponent("inner"), withIntermediateDirectories: true)
        try FileManager.default.createSymbolicLink(atPath: sandbox.appendingPathComponent("alias").path, withDestinationPath: "inner")
        try Data().write(to: sandbox.appendingPathComponent("file"))

        XCTAssertThrowsError(try CapgoUpdater.createDirectoriesNoFollow(root: sandbox, relativePath: "escape/made"))
        XCTAssertFalse(FileManager.default.fileExists(atPath: outside.appendingPathComponent("made").path))
        XCTAssertThrowsError(try CapgoUpdater.createDirectoriesNoFollow(root: sandbox, relativePath: "file/made"))
        XCTAssertThrowsError(try CapgoUpdater.createDirectoriesNoFollow(root: sandbox, relativePath: "a/../b"))
        try CapgoUpdater.createDirectoriesNoFollow(root: sandbox, relativePath: "alias/made")
        XCTAssertTrue(FileManager.default.fileExists(atPath: sandbox.appendingPathComponent("inner/made").path))
        try CapgoUpdater.createDirectoriesNoFollow(root: sandbox, relativePath: "inner/made")

        // Combining marks after `/` still split into separate components.
        try CapgoUpdater.createDirectoriesNoFollow(root: sandbox, relativePath: "mark/\u{0301}b")
        XCTAssertTrue(FileManager.default.fileExists(atPath: sandbox.appendingPathComponent("mark").appendingPathComponent("\u{0301}b").path))
        XCTAssertThrowsError(try CapgoUpdater.createDirectoriesNoFollow(root: sandbox, relativePath: "mark/../\u{0301}b"))
        XCTAssertThrowsError(try CapgoUpdater.createDirectoriesNoFollow(root: sandbox, relativePath: "escape/\u{0301}made"))
        XCTAssertFalse(FileManager.default.fileExists(atPath: outside.appendingPathComponent("\u{0301}made").path))

        // A directory outside the root is never removed through a case-variant or symlinked path.
        XCTAssertThrowsError(try CapgoUpdater.removeEntryNoFollow(at: outside, root: sandbox))
        XCTAssertTrue(FileManager.default.fileExists(atPath: outside.path))
        try CapgoUpdater.removeEntryNoFollow(at: sandbox.appendingPathComponent("escape"), root: sandbox)
        XCTAssertTrue(FileManager.default.fileExists(atPath: outside.path), "Removing a symlink must not touch its target")
        try CapgoUpdater.removeEntryNoFollow(at: sandbox.appendingPathComponent("inner"), root: sandbox)
        XCTAssertFalse(FileManager.default.fileExists(atPath: sandbox.appendingPathComponent("inner").path))
    }

    func testBuiltinFileMatchesFastPathParityAndPrefixCacheInvalidation() throws {
        let builtinA = root.appendingPathComponent("publicA")
        let builtinB = root.appendingPathComponent("publicB")
        try FileManager.default.createDirectory(at: builtinA.appendingPathComponent("assets"), withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: builtinB, withIntermediateDirectories: true)

        let asciiFile = builtinA.appendingPathComponent("assets/app.js")
        let unicodeFile = builtinA.appendingPathComponent("caf\u{e9}.js")
        let otherFile = builtinB.appendingPathComponent("index.html")
        try Data("console.log(1)".utf8).write(to: asciiFile)
        try Data("console.log(2)".utf8).write(to: unicodeFile)
        try Data("<html></html>".utf8).write(to: otherFile)

        let expectedHashA = String(repeating: "a", count: 64)
        let expectedHashU = String(repeating: "b", count: 64)
        let expectedHashB = String(repeating: "c", count: 64)

        let tableA: [String: Any] = ["files": [
            "assets/app.js": expectedHashA,
            "caf\u{e9}.js": expectedHashU
        ]]
        try JSONSerialization.data(withJSONObject: tableA).write(to: builtinA.appendingPathComponent(CapgoUpdater.builtinHashesFileName))

        let updater = PreflightTestableCapgoUpdater(builtinFolder: builtinA)
        updater.setLogger(Logger(withTag: "builtin-fastpath", options: Logger.Options(level: .silent)))

        // Pre-standardized ASCII path, non-standardized ASCII path, and non-ASCII path all match
        XCTAssertTrue(updater.builtinFileMatches(asciiFile.standardizedFileURL, expectedHash: expectedHashA.uppercased()))
        let unnormalized = URL(fileURLWithPath: builtinA.path + "/./assets//app.js")
        XCTAssertTrue(updater.builtinFileMatches(unnormalized, expectedHash: expectedHashA))
        XCTAssertTrue(updater.builtinFileMatches(unicodeFile, expectedHash: expectedHashU))
        XCTAssertFalse(updater.builtinFileMatches(asciiFile, expectedHash: String(repeating: "f", count: 64)))

        // Changing builtinFolderURL invalidates the cached base prefix cleanly
        updater.builtinFolderOverride = builtinB
        let actualHashB = CryptoCipher.calcChecksum(filePath: otherFile)
        XCTAssertTrue(updater.builtinFileMatches(otherFile, expectedHash: actualHashB))
        XCTAssertFalse(updater.builtinFileMatches(otherFile, expectedHash: expectedHashB))
    }

    func testBuiltinFileMatchesHitsHashTableWhenBaseStartsWithPrivatePrefix() throws {
        // Use a real `/private/tmp/...` base URL (mirrors physical iOS `/private/var/...` app bundle paths).
        // `standardizedFileURL` strips `/private` when `/tmp/...` exists; both the cached base prefix and
        // candidate file URLs (whether standardized or still prefixed with `/private`) must hit the hash table.
        let folderName = "capgo-private-builtin-\(UUID().uuidString)"
        let privateBase = URL(fileURLWithPath: "/private/tmp/\(folderName)/public")
        defer { try? FileManager.default.removeItem(atPath: "/private/tmp/\(folderName)") }
        try FileManager.default.createDirectory(at: privateBase.appendingPathComponent("assets"), withIntermediateDirectories: true)

        let rawFileURL = privateBase.appendingPathComponent("assets/app.js")
        try Data("actual-file-bytes".utf8).write(to: rawFileURL)
        let realFileHash = CryptoCipher.calcChecksum(filePath: rawFileURL)
        let syntheticTableHash = String(repeating: "d", count: 64)
        XCTAssertNotEqual(realFileHash, syntheticTableHash)

        let table: [String: Any] = ["files": ["assets/app.js": syntheticTableHash]]
        try JSONSerialization.data(withJSONObject: table).write(to: privateBase.appendingPathComponent(CapgoUpdater.builtinHashesFileName))

        let updater = PreflightTestableCapgoUpdater(builtinFolder: privateBase)
        updater.setLogger(Logger(withTag: "builtin-private-prefix", options: Logger.Options(level: .silent)))

        // 1. Standardized target URL from `resolveManifestTargetPath` (`/tmp/...`, `/private` stripped)
        let resolvedTarget = try CapgoUpdater.resolveManifestTargetPath(baseDirectory: privateBase, fileName: "assets/app.js")
        XCTAssertTrue(updater.builtinFileMatches(resolvedTarget, expectedHash: syntheticTableHash))
        XCTAssertFalse(updater.builtinFileMatches(resolvedTarget, expectedHash: realFileHash))

        // 2. Raw `/private/tmp/...` file URL also hits the table instead of re-hashing
        XCTAssertTrue(updater.builtinFileMatches(rawFileURL, expectedHash: syntheticTableHash))
        XCTAssertFalse(updater.builtinFileMatches(rawFileURL, expectedHash: realFileHash))
    }

    func testValidateAndBuildDownloadDescriptorParity() throws {
        let plugin = CapacitorUpdaterPlugin()
        let entries = [
            ManifestEntry(file_name: "./assets//app.js.br", file_hash: "h1", download_url: "https://example.com/app.js.br"),
            ManifestEntry(file_name: "caf\u{e9}.js", file_hash: "h2", download_url: "https://example.com/cafe.js"),
            ManifestEntry(file_name: "Stra\u{df}e.js", file_hash: "h3", download_url: "https://example.com/strasse.js")
        ]
        let validated = try plugin.validateAndBuildDownloadDescriptor(
            url: nil,
            version: "99.0.0",
            sessionKey: "",
            expectedZipChecksum: "",
            manifestEntries: entries
        )
        guard case let .manifest(builtEntries, _) = validated.descriptor else {
            return XCTFail("Expected manifest descriptor")
        }
        XCTAssertEqual(builtEntries.map(\.targetPath), [
            "/capgo-manifest-root/Stra\u{df}e.js",
            "/capgo-manifest-root/assets/app.js",
            URL(fileURLWithPath: "/capgo-manifest-root/caf\u{e9}.js").standardizedFileURL.path
        ])

        // Case-insensitive & .br collision rejected
        let dupEntries = [
            ManifestEntry(file_name: "assets/App.js", file_hash: "h1", download_url: "https://example.com/1"),
            ManifestEntry(file_name: "assets/app.js.br", file_hash: "h2", download_url: "https://example.com/2")
        ]
        XCTAssertThrowsError(try plugin.validateAndBuildDownloadDescriptor(
            url: nil,
            version: "99.0.0",
            sessionKey: "",
            expectedZipChecksum: "",
            manifestEntries: dupEntries
        ))
    }
}
