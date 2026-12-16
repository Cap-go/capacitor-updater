import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class InstallPerfTests: XCTestCase {
    private let zipFiles = 512
    private let zipFileBytes = 64 * 1024
    private let manifestFiles = 10_000
    private let manifestFileBytes = 2048
    private let runs = 3
    private let oldZipBuffer = 16 * 1024

    func testNativeFileOperations() throws {
        let manager = FileManager.default
        let root = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try manager.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? manager.removeItem(at: root) }
        let source = root.appendingPathComponent("source")
        let bytes = Data(repeating: 42, count: zipFileBytes)
        try bytes.write(to: source)
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "install", options: Logger.Options(level: .silent)))
        defer { updater.shutdown() }
        let zip = root.appendingPathComponent("fixture.zip")
        try writeStoredZip(to: zip, fileCount: zipFiles, fileBytes: zipFileBytes)
        for run in 0..<6 {
            let links = root.appendingPathComponent("links")
            try manager.createDirectory(at: links, withIntermediateDirectories: true)
            let start = DispatchTime.now().uptimeNanoseconds
            for index in 0..<zipFiles {
                try updater.linkOrCopyImmutableFile(from: source, to: links.appendingPathComponent("\(index).js"))
            }
            let elapsed = DispatchTime.now().uptimeNanoseconds - start
            let unzip = try timeUnzip(root: root, zipURL: zip, id: "archive", bufferSize: CryptoCipher.ioBufferBytes())
            for index in 0..<zipFiles {
                XCTAssertEqual(try Data(contentsOf: links.appendingPathComponent("\(index).js")), bytes)
                var expected = Data(repeating: UInt8(index & 255), count: zipFileBytes)
                expected[1] = UInt8(index >> 8)
                XCTAssertEqual(try Data(contentsOf: root.appendingPathComponent("archive/f\(index).js")), expected)
            }
            try manager.removeItem(at: links)
            print("NATIVE_INSTALL run=\(run) link_ns=\(elapsed) unzip_ms=\(unzip)")
        }
    }

    func testColdManifestInstall() throws {
        let server = try LoopbackHTTPServer()
        defer { server.stop() }
        let bytes = Data(repeating: 91, count: 65536)
        let hasher = CryptoCipher.RunningChecksum()
        hasher.update(bytes)
        let hash = hasher.hex()
        server.respond { _ in .init(status: 200, body: bytes) }
        let updater = CapgoUpdater()
        updater.httpsOnly = false
        updater.setLogger(Logger(withTag: "cold-install", options: Logger.Options(level: .silent)))
        defer { updater.shutdown() }
        let cache = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("capgo_downloads")
        for run in 0..<6 {
            let prefix = UUID().uuidString
            let names = (0..<64).map { "\(prefix)-\($0).js" }
            let manifest = names.map { name in
                ManifestEntry(file_name: name, file_hash: hash, download_url: server.baseURL.appendingPathComponent(name).absoluteString)
            }
            defer {
                for name in names { try? FileManager.default.removeItem(at: cache.appendingPathComponent("\(hash)_\(name)")) }
            }
            let start = DispatchTime.now().uptimeNanoseconds
            let result = try updater.downloadManifest(manifest: manifest, version: "2.0.\(run)", sessionKey: "")
            let elapsed = DispatchTime.now().uptimeNanoseconds - start
            defer { _ = updater.delete(id: result.getId(), removeInfo: true) }
            let directory = try updater.getBundleDirectory(id: result.getId())
            for name in names {
                XCTAssertEqual(try Data(contentsOf: directory.appendingPathComponent(name)), bytes)
            }
            print("COLD_INSTALL run=\(run) ns=\(elapsed)")
        }
    }

    func testWarmManifestInstall() throws {
        let manager = FileManager.default
        let cache = manager.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("capgo_downloads")
        try manager.createDirectory(at: cache, withIntermediateDirectories: true)
        let updater = CapgoUpdater()
        // A cache miss must fail the benchmark without contacting an external host.
        let server = try LoopbackHTTPServer()
        defer { server.stop() }
        server.respond { _ in .init(status: 404, body: Data()) }
        let cacheMissURL = server.baseURL.absoluteString
        updater.httpsOnly = false
        updater.setLogger(Logger(withTag: "warm-install", options: Logger.Options(level: .silent)))
        var files = [URL]()
        defer {
            updater.shutdown()
            for file in files { try? manager.removeItem(at: file) }
        }
        let prefix = UUID().uuidString
        let payload = Data(repeating: 42, count: 2048)
        let hasher = CryptoCipher.RunningChecksum()
        hasher.update(payload)
        let hash = hasher.hex()
        var manifest = [ManifestEntry]()
        for index in 0..<512 {
            let name = "\(prefix)-\(index).js"
            let source = cache.appendingPathComponent("\(hash)_\(name)")
            try payload.write(to: source)
            files.append(source)
            manifest.append(ManifestEntry(file_name: "assets/\(name)", file_hash: hash, download_url: cacheMissURL))
        }
        for run in 0..<6 {
            let start = DispatchTime.now().uptimeNanoseconds
            let result = try updater.downloadManifest(manifest: manifest, version: "1.0.\(run)", sessionKey: "")
            let elapsed = DispatchTime.now().uptimeNanoseconds - start
            defer { _ = updater.delete(id: result.getId(), removeInfo: true) }
            let directory = try updater.getBundleDirectory(id: result.getId())
            for entry in manifest {
                let url = directory.appendingPathComponent(try XCTUnwrap(entry.file_name))
                XCTAssertEqual(try Data(contentsOf: url), payload)
            }
            print("WARM_INSTALL run=\(run) ns=\(elapsed)")
        }
    }

    func testCompareZipAndManifestInstallBeforeAfter() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-install-perf-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        let zipURL = root.appendingPathComponent("bundle.zip")
        try writeStoredZip(to: zipURL, fileCount: zipFiles, fileBytes: zipFileBytes)
        let zipBytes = (try FileManager.default.attributesOfItem(atPath: zipURL.path)[.size] as? NSNumber)?.intValue ?? 0
        print("CAPGO_INSTALL_PERF platform=ios fixture=zip files=\(zipFiles) bytes_each=\(zipFileBytes) zip_bytes=\(zipBytes)")

        var unzipBefore: [Int64] = []
        var unzipAfter: [Int64] = []
        for index in 0..<runs {
            unzipBefore.append(try timeUnzip(root: root, zipURL: zipURL, id: "unzip-before-\(index)", bufferSize: oldZipBuffer))
            unzipAfter.append(try timeUnzip(root: root, zipURL: zipURL, id: "unzip-after-\(index)", bufferSize: CryptoCipher.ioBufferBytes()))
        }

        let builtin = root.appendingPathComponent("builtin")
        try FileManager.default.createDirectory(at: builtin, withIntermediateDirectories: true)
        var sources: [URL] = []
        var hashes: [String] = []
        var payload = Data(repeating: 0x11, count: manifestFileBytes)
        for index in 0..<manifestFiles {
            payload[0] = UInt8(index & 0xff)
            payload[1] = UInt8((index >> 8) & 0xff)
            payload[2] = UInt8((index >> 16) & 0xff)
            let source = builtin.appendingPathComponent("f\(index).js")
            try payload.write(to: source)
            sources.append(source)
            hashes.append(CryptoCipher.calcChecksum(filePath: source))
        }

        var manifestBefore: [Int64] = []
        var manifestAfter: [Int64] = []
        for index in 0..<runs {
            manifestBefore.append(try timeManifestSequential1KiB(root: root, name: "manifest-before-\(index)", sources: sources, hashes: hashes))
            manifestAfter.append(try timeManifestProduction(root: root, name: "manifest-after-\(index)", sources: sources, hashes: hashes))
        }

        printResult(platform: "ios", scenario: "unzip_32mb_512files", before: unzipBefore, after: unzipAfter)
        printResult(platform: "ios", scenario: "manifest_10k_builtin_copy", before: manifestBefore, after: manifestAfter)
    }
}

extension InstallPerfTests {
    private func timeUnzip(root: URL, zipURL: URL, id: String, bufferSize: Int) throws -> Int64 {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "install-perf", options: Logger.Options(level: .silent)))
        let zipCopy = root.appendingPathComponent("\(id).zip")
        try? FileManager.default.removeItem(at: zipCopy)
        try FileManager.default.copyItem(at: zipURL, to: zipCopy)
        let persist = root.appendingPathComponent(id)
        try? FileManager.default.removeItem(at: persist)
        let start = DispatchTime.now().uptimeNanoseconds
        try updater.saveDownloaded(sourceZip: zipCopy, id: id, base: root, notify: false, bufferSize: bufferSize)
        let elapsed = Int64((DispatchTime.now().uptimeNanoseconds - start) / 1_000_000)
        XCTAssertEqual(zipFiles, try countFiles(in: persist))
        return elapsed
    }

    private func timeManifestProduction(root: URL, name: String, sources: [URL], hashes: [String]) throws -> Int64 {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "install-perf", options: Logger.Options(level: .silent)))
        let destDir = root.appendingPathComponent(name)
        try? FileManager.default.removeItem(at: destDir)
        try FileManager.default.createDirectory(at: destDir, withIntermediateDirectories: true)
        let files = Swift.zip(sources, hashes).map { source, hash in
            (source: source, dest: destDir.appendingPathComponent(source.lastPathComponent), hash: hash)
        }
        let start = DispatchTime.now().uptimeNanoseconds
        try updater.copyMatchingBuiltinFilesForTests(files: files)
        let elapsed = Int64((DispatchTime.now().uptimeNanoseconds - start) / 1_000_000)
        XCTAssertEqual(manifestFiles, try countFiles(in: destDir))
        return elapsed
    }

    private func timeManifestSequential1KiB(root: URL, name: String, sources: [URL], hashes: [String]) throws -> Int64 {
        let destDir = root.appendingPathComponent(name)
        try? FileManager.default.removeItem(at: destDir)
        try FileManager.default.createDirectory(at: destDir, withIntermediateDirectories: true)
        let queue = OperationQueue()
        queue.maxConcurrentOperationCount = CapgoUpdater.manifestMaxConcurrentFiles
        let start = DispatchTime.now().uptimeNanoseconds
        let lock = NSLock()
        var firstError: Error?
        for (source, hash) in Swift.zip(sources, hashes) {
            queue.addOperation {
                do {
                    let actual = Self.sha256OneKiB(file: source)
                    guard actual.lowercased() == hash.lowercased() else {
                        throw NSError(domain: "CapgoInstallPerf", code: 3, userInfo: [NSLocalizedDescriptionKey: "checksum mismatch"])
                    }
                    let dest = destDir.appendingPathComponent(source.lastPathComponent)
                    try FileManager.default.copyItem(at: source, to: dest)
                } catch {
                    lock.lock()
                    if firstError == nil {
                        firstError = error
                    }
                    lock.unlock()
                }
            }
        }
        queue.waitUntilAllOperationsAreFinished()
        if let firstError {
            throw firstError
        }
        let elapsed = Int64((DispatchTime.now().uptimeNanoseconds - start) / 1_000_000)
        XCTAssertEqual(manifestFiles, try countFiles(in: destDir))
        return elapsed
    }

    private func printResult(platform: String, scenario: String, before: [Int64], after: [Int64]) {
        print(
            "CAPGO_INSTALL_PERF platform=\(platform) scenario=\(scenario) before_ms=\(median(before)) after_ms=\(median(after)) before_runs=\(before) after_runs=\(after)"
        )
    }

    private func median(_ values: [Int64]) -> Int64 {
        let sorted = values.sorted()
        return sorted[sorted.count / 2]
    }

    private func writeStoredZip(to zipURL: URL, fileCount: Int, fileBytes: Int) throws {
        var writer = TestZipWriter()
        for index in 0..<fileCount {
            var payload = Data(repeating: UInt8(index & 0xff), count: fileBytes)
            payload[0] = UInt8(index & 0xff)
            payload[1] = UInt8((index >> 8) & 0xff)
            writer.addFile("www/f\(index).js", payload)
        }
        try writer.write(to: zipURL)
    }

    private func countFiles(in dir: URL) throws -> Int {
        let entries = try FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: [.isDirectoryKey], options: [])
        var count = 0
        for entry in entries {
            let isDir = (try entry.resourceValues(forKeys: [.isDirectoryKey]).isDirectory) ?? false
            if isDir {
                count += try countFiles(in: entry)
            } else {
                count += 1
            }
        }
        return count
    }

    private static func sha256OneKiB(file: URL) -> String {
        guard let handle = try? FileHandle(forReadingFrom: file) else {
            return ""
        }
        defer { try? handle.close() }
        var hasher = CryptoCipher.RunningChecksum()
        while true {
            let chunk = (try? handle.read(upToCount: 1024)) ?? Data()
            if chunk.isEmpty {
                break
            }
            hasher.update(chunk)
        }
        return hasher.hex()
    }
}
