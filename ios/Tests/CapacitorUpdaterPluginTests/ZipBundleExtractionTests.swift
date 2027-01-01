import Compression
import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

/// End-to-end extraction through `CapgoUpdater.saveDownloaded`, including the path traversal guards.
final class ZipBundleExtractionTests: XCTestCase {
    var root = URL(fileURLWithPath: NSTemporaryDirectory())

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-zip-extract-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: root)
    }

    func writeZip(_ writer: TestZipWriter, name: String = "test.zip") throws -> URL {
        let url = root.appendingPathComponent(name)
        try writer.write(to: url)
        return url
    }

    func makeUpdater() -> CapgoUpdater {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "zip-extract-tests", options: Logger.Options(level: .silent)))
        return updater
    }

    func compressibleData(count: Int) -> Data {
        let pattern = Data("capgo-live-update-".utf8)
        var data = Data(capacity: count)
        while data.count < count {
            data.append(pattern)
        }
        return data.prefix(count)
    }

    func testLargeArchiveCanReplaceExplicitAndImplicitDirectories() throws {
        let base = root.appendingPathComponent("bundles")
        for explicit in [false, true] {
            var writer = TestZipWriter()
            writer.addFile("index.html", Data("ok".utf8))
            if explicit {
                writer.addDirectory("assets")
            } else {
                writer.addFile("assets/deep/old.js", Data([42]))
            }
            for index in 0..<32 {
                writer.addFile("other/\(index).js", Data([42]))
            }
            writer.addFile("assets", Data("replacement".utf8))
            let bundle = explicit ? "explicit" : "implicit"
            let archive = try writeZip(writer, name: bundle + ".zip")
            try makeUpdater().saveDownloaded(sourceZip: archive, id: bundle, base: base, notify: false)
            let replacement = base.appendingPathComponent(bundle).appendingPathComponent("assets")
            XCTAssertEqual(try Data(contentsOf: replacement), Data("replacement".utf8))
        }
    }

    func testParallelZipMatchesSequentialPermissionsAndCanonicalDuplicateOrder() throws {
        let base = root.appendingPathComponent("bundles")
        let updater = makeUpdater()
        var writer = TestZipWriter()
        writer.addFile("index.html", Data("ok".utf8))
        try updater.saveDownloaded(sourceZip: writeZip(writer), id: "small", base: base, notify: false)
        for index in 0..<32 {
            writer.addFile("assets/\(index).js", Data([42]))
        }
        try updater.saveDownloaded(sourceZip: writeZip(writer, name: "large.zip"), id: "large", base: base, notify: false)
        func mode(_ id: String) throws -> Int {
            let path = base.appendingPathComponent("\(id)/index.html").path
            return try XCTUnwrap(FileManager.default.attributesOfItem(atPath: path)[.posixPermissions] as? Int)
        }
        XCTAssertEqual(try mode("small"), try mode("large"))

        writer.addFile("caf\u{e9}.js", Data("first".utf8))
        writer.addFile("cafe\u{301}.js", Data("last".utf8))
        try updater.saveDownloaded(sourceZip: writeZip(writer, name: "unicode.zip"), id: "unicode", base: base, notify: false)
        XCTAssertEqual(try Data(contentsOf: base.appendingPathComponent("unicode/caf\u{e9}.js")), Data("last".utf8))
    }

    func testLargeArchiveKeepsLastDuplicateInOrder() throws {
        let base = root.appendingPathComponent("bundles")
        var writer = TestZipWriter()
        writer.addFile("index.html", Data("first".utf8))
        for index in 0..<32 {
            writer.addFile("assets/\(index).js", Data([42]))
        }
        writer.addFile("index.html", Data("last".utf8))
        try makeUpdater().saveDownloaded(sourceZip: writeZip(writer), id: "duplicates", base: base, notify: false)
        XCTAssertEqual(try Data(contentsOf: base.appendingPathComponent("duplicates/index.html")), Data("last".utf8))
    }

    func testParallelExtractionKeepsIndependentOffsetsAndRejectsTraversal() throws {
        let base = root.appendingPathComponent("bundles")
        var writer = TestZipWriter()
        writer.addFile("index.html", Data("ok".utf8))
        for index in 0..<48 {
            let bytes = Data(repeating: UInt8(index), count: 8193 + index)
            writer.addFile("assets/\(index).js", bytes, method: index.isMultiple(of: 2) ? .deflate : .stored)
        }
        let updater = makeUpdater()
        try updater.saveDownloaded(sourceZip: writeZip(writer), id: "parallel", base: base, notify: false, bufferSize: 4096)
        for index in 0..<48 {
            let url = base.appendingPathComponent("parallel/assets/\(index).js")
            XCTAssertEqual(try Data(contentsOf: url), Data(repeating: UInt8(index), count: 8193 + index))
        }
        let invalidPaths = ["../outside", "assets/../outside", "/absolute", "assets\\app.js", "assets/\0app.js", "."]
        for (index, path) in invalidPaths.enumerated() {
            var invalid = writer
            invalid.addFile(path, Data([42]))
            let unsafe = try writeZip(invalid, name: "unsafe-\(index).zip")
            XCTAssertThrowsError(try updater.saveDownloaded(sourceZip: unsafe, id: "rejected", base: base, notify: false))
            XCTAssertFalse(FileManager.default.fileExists(atPath: base.appendingPathComponent("rejected").path))
        }
    }

    func testSaveDownloadedExtractsNestedFilesDirectoriesAndSymlinks() throws {
        let appJs = compressibleData(count: 120_000)
        var writer = TestZipWriter()
        writer.addFile("index.html", Data("<html></html>".utf8), method: .deflate)
        writer.addDirectory("assets")
        writer.addFile("assets/app.js", appJs, method: .deflate)
        writer.addFile("assets/deep/nested/data.bin", Data([1, 2, 3]))
        writer.addSymlink("assets/alias.js", target: "app.js")
        let zipURL = try writeZip(writer)

        let base = root.appendingPathComponent("bundles")
        try makeUpdater().saveDownloaded(sourceZip: zipURL, id: "bundle1", base: base, notify: false, bufferSize: 4096)

        let bundle = base.appendingPathComponent("bundle1")
        XCTAssertEqual(try Data(contentsOf: bundle.appendingPathComponent("index.html")), Data("<html></html>".utf8))
        XCTAssertEqual(try Data(contentsOf: bundle.appendingPathComponent("assets/app.js")), appJs)
        XCTAssertEqual(try Data(contentsOf: bundle.appendingPathComponent("assets/deep/nested/data.bin")), Data([1, 2, 3]))
        XCTAssertEqual(
            try FileManager.default.destinationOfSymbolicLink(atPath: bundle.appendingPathComponent("assets/alias.js").path),
            "app.js"
        )
        XCTAssertFalse(FileManager.default.fileExists(atPath: zipURL.path), "source zip is removed after extraction")
    }

    /// Nested links stored before their target must install when unzip stages under `/var`.
    /// `F_GETPATH` returns `/private/var/...`; `standardizedFileURL` strips `/private` only if the path exists.
    func testSaveDownloadedKeepsNestedSymlinkStoredBeforeTargetWhenPathIsUnderVar() throws {
        var staging = URL(fileURLWithPath: "/var/tmp", isDirectory: true)
            .appendingPathComponent("capgo-zip-var-symlink-\(UUID().uuidString)", isDirectory: true)
        if (try? FileManager.default.createDirectory(at: staging, withIntermediateDirectories: true)) == nil {
            staging = root.appendingPathComponent("var-symlink-staging", isDirectory: true)
            try FileManager.default.createDirectory(at: staging, withIntermediateDirectories: true)
        }
        defer { try? FileManager.default.removeItem(at: staging) }

        var writer = TestZipWriter()
        writer.addFile("index.html", Data("<html></html>".utf8))
        writer.addDirectory("assets")
        writer.addSymlink("assets/alias.js", target: "app.js")
        writer.addFile("assets/app.js", Data("app".utf8))
        writer.addSymlink("assets/missing.js", target: "later.js")
        let zipURL = try writeZip(writer, name: "nested-before-target.zip")
        let base = root.appendingPathComponent("var-symlink-bundles")
        let updater = makeUpdater()
        updater.unzipStagingRootOverride = staging

        try updater.saveDownloaded(sourceZip: zipURL, id: "ok", base: base, notify: false)

        let bundle = base.appendingPathComponent("ok")
        let alias = bundle.appendingPathComponent("assets/alias.js").path
        let missing = bundle.appendingPathComponent("assets/missing.js").path
        XCTAssertEqual(try FileManager.default.destinationOfSymbolicLink(atPath: alias), "app.js")
        XCTAssertEqual(try Data(contentsOf: bundle.appendingPathComponent("assets/alias.js")), Data("app".utf8))
        XCTAssertEqual(try FileManager.default.destinationOfSymbolicLink(atPath: missing), "later.js")
        let leftovers = try FileManager.default.contentsOfDirectory(atPath: staging.path)
            .filter { $0.hasPrefix("capgo_unzip_") }
        XCTAssertTrue(leftovers.isEmpty, "the temp unzip folder is removed after install")
    }

    func testSaveDownloadedUnflattensSingleTopLevelFolder() throws {
        var writer = TestZipWriter()
        writer.addDirectory("dist")
        writer.addFile("dist/index.html", Data("<html></html>".utf8))
        let zipURL = try writeZip(writer)
        let base = root.appendingPathComponent("bundles")
        try makeUpdater().saveDownloaded(sourceZip: zipURL, id: "bundle2", base: base, notify: false)
        XCTAssertTrue(FileManager.default.fileExists(atPath: base.appendingPathComponent("bundle2/index.html").path))
    }

    func testSaveDownloadedRejectsPathTraversalEntries() throws {
        let maliciousPaths = [
            "../escape.txt",
            "assets/../../escape.txt",
            "/tmp/capgo-absolute-escape.txt",
            "..\\escape.txt",
            "./../escape.txt"
        ]
        for (index, path) in maliciousPaths.enumerated() {
            var writer = TestZipWriter()
            writer.addFile("index.html", Data("<html></html>".utf8))
            writer.addFile(path, Data("pwned".utf8))
            let zipURL = try writeZip(writer, name: "traversal-\(index).zip")
            let base = root.appendingPathComponent("bundles-\(index)")

            XCTAssertThrowsError(
                try makeUpdater().saveDownloaded(sourceZip: zipURL, id: "evil", base: base, notify: false),
                "entry \(path) must be rejected"
            )
            XCTAssertFalse(FileManager.default.fileExists(atPath: base.appendingPathComponent("evil").path))
            XCTAssertFalse(FileManager.default.fileExists(atPath: root.appendingPathComponent("escape.txt").path))
            XCTAssertFalse(FileManager.default.fileExists(atPath: base.appendingPathComponent("escape.txt").path))
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: "/tmp/capgo-absolute-escape.txt"))
    }

    func testSaveDownloadedRejectsEscapingSymlinks() throws {
        let targets = ["../../outside", "/etc/passwd", "../../../../../../etc/hosts"]
        for (index, target) in targets.enumerated() {
            var writer = TestZipWriter()
            writer.addFile("index.html", Data("<html></html>".utf8))
            writer.addSymlink("assets/link", target: target)
            let zipURL = try writeZip(writer, name: "symlink-\(index).zip")
            let base = root.appendingPathComponent("symlink-bundles-\(index)")
            XCTAssertThrowsError(
                try makeUpdater().saveDownloaded(sourceZip: zipURL, id: "evil", base: base, notify: false),
                "symlink target \(target) must be rejected"
            )
            XCTAssertFalse(FileManager.default.fileExists(atPath: base.appendingPathComponent("evil").path))
        }
    }

    func testSaveDownloadedRejectsCorruptZip() throws {
        let zipURL = root.appendingPathComponent("corrupt.zip")
        try Data("definitely not a zip file".utf8).write(to: zipURL)
        let base = root.appendingPathComponent("bundles")
        XCTAssertThrowsError(try makeUpdater().saveDownloaded(sourceZip: zipURL, id: "broken", base: base, notify: false))
        XCTAssertFalse(FileManager.default.fileExists(atPath: base.appendingPathComponent("broken").path))
    }

    func testSaveDownloadedRejectsEmptyZipAndDirectoryOnlyZip() throws {
        let emptyZip = try writeZip(TestZipWriter(), name: "empty.zip")
        let baseEmpty = root.appendingPathComponent("bundles-empty")
        XCTAssertThrowsError(try makeUpdater().saveDownloaded(sourceZip: emptyZip, id: "empty", base: baseEmpty, notify: false))
        XCTAssertFalse(FileManager.default.fileExists(atPath: baseEmpty.appendingPathComponent("empty").path))

        var dirOnly = TestZipWriter()
        dirOnly.addDirectory("assets")
        let dirZip = try writeZip(dirOnly, name: "dir-only.zip")
        let baseDir = root.appendingPathComponent("bundles-dir-only")
        XCTAssertThrowsError(try makeUpdater().saveDownloaded(sourceZip: dirZip, id: "dir-only", base: baseDir, notify: false))
        XCTAssertFalse(FileManager.default.fileExists(atPath: baseDir.appendingPathComponent("dir-only").path))
    }

    func testSaveDownloadedEnforcesEntryCountAndUncompressedSizeLimits() throws {
        var manyWriter = TestZipWriter()
        for index in 0..<5 {
            manyWriter.addFile("file-\(index).txt", Data("ok".utf8))
        }
        let manyZip = try writeZip(manyWriter, name: "many.zip")
        let updaterCount = makeUpdater()
        updaterCount.maxZipEntryCountOverride = 3
        let baseCount = root.appendingPathComponent("bundles-count")
        XCTAssertThrowsError(try updaterCount.saveDownloaded(sourceZip: manyZip, id: "too-many", base: baseCount, notify: false))
        XCTAssertFalse(FileManager.default.fileExists(atPath: baseCount.appendingPathComponent("too-many").path))

        var bigWriter = TestZipWriter()
        bigWriter.addFile("big.bin", compressibleData(count: 10_000), method: .deflate)
        let bigZip = try writeZip(bigWriter, name: "big.zip")
        let updaterSize = makeUpdater()
        updaterSize.maxZipTotalUncompressedBytesOverride = 4_096
        let baseSize = root.appendingPathComponent("bundles-size")
        XCTAssertThrowsError(try updaterSize.saveDownloaded(sourceZip: bigZip, id: "too-big", base: baseSize, notify: false))
        XCTAssertFalse(FileManager.default.fileExists(atPath: baseSize.appendingPathComponent("too-big").path))
    }

    func testDecompressBrotliEnforcesPerFileOutputSizeLimit() throws {
        let plain = Data(repeating: 0x41, count: 65_536)
        var compressedBuffer = [UInt8](repeating: 0, count: plain.count)
        let compressedSize = plain.withUnsafeBytes { src -> Int in
            guard let srcBase = src.bindMemory(to: UInt8.self).baseAddress else {
                return 0
            }
            return compression_encode_buffer(
                &compressedBuffer,
                compressedBuffer.count,
                srcBase,
                plain.count,
                nil,
                COMPRESSION_BROTLI
            )
        }
        XCTAssertGreaterThan(compressedSize, 0)
        let source = root.appendingPathComponent("bomb.br")
        let dest = root.appendingPathComponent("bomb.out")
        try Data(compressedBuffer.prefix(compressedSize)).write(to: source)

        let updater = makeUpdater()
        updater.maxBrotliDecompressedBytesOverride = 4_096
        XCTAssertThrowsError(try updater.decompressBrotli(from: source, to: dest, fileName: "bomb.br")) { error in
            let nsError = error as NSError
            XCTAssertEqual(nsError.domain, "BrotliDecompressionError")
            XCTAssertEqual(nsError.code, 2)
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: dest.path))
    }
}
