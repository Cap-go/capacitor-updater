import Darwin
import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class MissingBundleFilesParallelTests: XCTestCase {
    private final class CustomBuiltinUpdater: CapgoUpdater {
        let testBuiltinDir: URL

        init(builtinDir: URL) {
            self.testBuiltinDir = builtinDir
            super.init()
        }

        deinit {}

        override func builtinFolderURL() -> URL {
            testBuiltinDir
        }
    }

    private let manager = FileManager.default
    private let cache = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("capgo_downloads")
    private let salt = UUID().uuidString
    private var createdCacheFiles: [URL] = []
    private var savedPath: String?
    // swiftlint:disable implicitly_unwrapped_optional
    private var builtinDir: URL!
    private var currentDir: URL!
    private var updater: CustomBuiltinUpdater!
    // swiftlint:enable implicitly_unwrapped_optional

    override func setUpWithError() throws {
        try super.setUpWithError()
        builtinDir = manager.temporaryDirectory.appendingPathComponent("capgo-builtin-\(salt)")
        try manager.createDirectory(at: builtinDir, withIntermediateDirectories: true)
        try manager.createDirectory(at: cache, withIntermediateDirectories: true)

        updater = CustomBuiltinUpdater(builtinDir: builtinDir)
        updater.setLogger(Logger(withTag: "missing-parallel", options: Logger.Options(level: .silent)))
        savedPath = UserDefaults.standard.string(forKey: updater.CAP_SERVER_PATH)
        currentDir = try updater.getBundleDirectory(id: String(salt.prefix(8)) + "mp")
        try manager.createDirectory(at: currentDir, withIntermediateDirectories: true)
        UserDefaults.standard.set(currentDir.path, forKey: updater.CAP_SERVER_PATH)
    }

    override func tearDownWithError() throws {
        UserDefaults.standard.set(savedPath, forKey: updater.CAP_SERVER_PATH)
        updater.shutdown()
        try? manager.removeItem(at: builtinDir)
        try? manager.removeItem(at: currentDir)
        for file in createdCacheFiles {
            try? manager.removeItem(at: file)
        }
        try super.tearDownWithError()
    }

    func testParallelMissingFilesPreservesExactManifestOrderAndSources() throws {
        var manifest: [ManifestEntry] = []
        var expectedMissing: [String] = []
        let total = 180

        for idx in 0..<total {
            let content = "parallel-entry-\(idx)-\(salt)"
            let digest = CryptoCipher.sha256Hex(Data(content.utf8))
            switch idx % 8 {
            case 0:
                let name = "assets/missing_\(idx).js"
                manifest.append(makeEntry(name, hash: digest))
                expectedMissing.append(name)
            case 1:
                let name = "assets/tampered_\(idx).js"
                try write("tampered-\(idx)-\(salt)", to: currentDir.appendingPathComponent(name))
                manifest.append(makeEntry(name, hash: digest))
                expectedMissing.append(name)
            case 2:
                let name = "assets/cached_\(idx).js"
                let cacheFile = cache.appendingPathComponent("\(digest)_cached_\(idx).js")
                try write(content, to: cacheFile)
                createdCacheFiles.append(cacheFile)
                manifest.append(makeEntry(name, hash: digest))
            case 3:
                let name = "assets/legacy_\(idx).js.br"
                let cacheFile = cache.appendingPathComponent("\(digest)_legacy_\(idx).js.br")
                try write(content, to: cacheFile)
                createdCacheFiles.append(cacheFile)
                manifest.append(makeEntry(name, hash: digest))
            case 4:
                let name = "assets/builtin_\(idx).js"
                try write(content, to: builtinDir.appendingPathComponent(name))
                manifest.append(makeEntry(name, hash: digest))
            case 5:
                let name = "assets/packed_\(idx).js.br"
                try write(content, to: currentDir.appendingPathComponent("assets/packed_\(idx).js"))
                manifest.append(makeEntry(name, hash: digest))
            default:
                let name = "assets/current_\(idx).js"
                try write(content, to: currentDir.appendingPathComponent(name))
                manifest.append(makeEntry(name, hash: digest))
            }
        }

        let missing = updater.getMissingBundleFiles(manifest: manifest, sessionKey: "")
        XCTAssertEqual(missing.compactMap(\.file_name), expectedMissing)
    }

    func testParallelMissingFilesRejectsSymlinksAndTraversal() throws {
        let outside = manager.temporaryDirectory.appendingPathComponent("capgo-outside-\(salt)")
        defer { try? manager.removeItem(at: outside) }
        let filePayload = "outside-file-\(salt)"
        let dirPayload = "outside-dir-\(salt)"
        try write(filePayload, to: outside.appendingPathComponent("a.js"))
        try write(dirPayload, to: outside.appendingPathComponent("b.js"))

        let symlinkFile = currentDir.appendingPathComponent("link_file.js")
        let symlinkDir = currentDir.appendingPathComponent("link_dir")
        try manager.createSymbolicLink(at: symlinkFile, withDestinationURL: outside.appendingPathComponent("a.js"))
        try manager.createSymbolicLink(at: symlinkDir, withDestinationURL: outside)

        var manifest: [ManifestEntry] = [
            makeEntry("link_file.js", hash: CryptoCipher.sha256Hex(Data(filePayload.utf8))),
            makeEntry("link_dir/b.js", hash: CryptoCipher.sha256Hex(Data(dirPayload.utf8))),
            makeEntry("../escape.js", hash: CryptoCipher.sha256Hex(Data("escape".utf8)))
        ]
        for idx in 0..<80 {
            let name = "assets/safe_\(idx).js"
            let body = "safe-body-\(idx)-\(salt)"
            try write(body, to: currentDir.appendingPathComponent(name))
            manifest.append(makeEntry(name, hash: CryptoCipher.sha256Hex(Data(body.utf8))))
        }

        let missing = updater.getMissingBundleFiles(manifest: manifest, sessionKey: "")
        XCTAssertEqual(missing.compactMap(\.file_name), ["link_file.js", "link_dir/b.js", "../escape.js"])

        // Direct O_NOFOLLOW + S_IFREG check on verifyRegularFileChecksum
        let buffer = UnsafeMutableRawPointer.allocate(byteCount: 64 * 1024, alignment: 64)
        defer { buffer.deallocate() }
        XCTAssertFalse(
            CapgoUpdater.verifyRegularFileChecksum(
                file: symlinkFile,
                expectedHash: CryptoCipher.sha256Hex(Data(filePayload.utf8)),
                buffer: buffer,
                bufferSize: 64 * 1024
            )
        )
        XCTAssertFalse(
            CapgoUpdater.verifyRegularFileChecksum(
                file: currentDir,
                expectedHash: CryptoCipher.sha256Hex(Data()),
                buffer: buffer,
                bufferSize: 64 * 1024
            )
        )
    }

    func testSmallManifestInlinePathAndEmptyManifest() throws {
        XCTAssertTrue(updater.getMissingBundleFiles(manifest: [], sessionKey: "").isEmpty)

        var manifest: [ManifestEntry] = []
        var expectedMissing: [String] = []
        for idx in 0..<20 {
            let name = "small/\(idx).js"
            let body = "small-\(idx)-\(salt)"
            if idx % 4 == 0 {
                expectedMissing.append(name)
            } else {
                try write(body, to: currentDir.appendingPathComponent(name))
            }
            manifest.append(makeEntry(name, hash: CryptoCipher.sha256Hex(Data(body.utf8))))
        }

        let missing = updater.getMissingBundleFiles(manifest: manifest, sessionKey: "")
        XCTAssertEqual(missing.compactMap(\.file_name), expectedMissing)
    }

    func testVerifyRegularFileChecksumReleasesFileDescriptors() throws {
        let fdBefore = openFileDescriptorCount()
        let buffer = UnsafeMutableRawPointer.allocate(byteCount: 64 * 1024, alignment: 64)
        defer { buffer.deallocate() }

        for idx in 0..<300 {
            let file = currentDir.appendingPathComponent("fd_\(idx).js")
            let body = "fd-check-\(idx)-\(salt)"
            try write(body, to: file)
            XCTAssertTrue(
                CapgoUpdater.verifyRegularFileChecksum(
                    file: file,
                    expectedHash: CryptoCipher.sha256Hex(Data(body.utf8)).uppercased(),
                    buffer: buffer,
                    bufferSize: 64 * 1024
                )
            )
        }

        let fdAfter = openFileDescriptorCount()
        XCTAssertLessThanOrEqual(fdAfter - fdBefore, 8, "verifyRegularFileChecksum must not leak file descriptors")
    }

    private func makeEntry(_ name: String, hash: String) -> ManifestEntry {
        ManifestEntry(file_name: name, file_hash: hash, download_url: "https://example.com/\(name)")
    }

    private func write(_ content: String, to url: URL) throws {
        try manager.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data(content.utf8).write(to: url)
    }

    private func openFileDescriptorCount() -> Int {
        return (try? manager.contentsOfDirectory(atPath: "/dev/fd").count) ?? 0
    }
}
