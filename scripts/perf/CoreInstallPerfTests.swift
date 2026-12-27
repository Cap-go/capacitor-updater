import CryptoKit
import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

private final class LoopbackCleartextCapgoUpdater: CapgoUpdater {
    override func engineHook(_ name: String, _ payload: [String: Any]) -> [String: Any]? {
        if name == "cleartextPermitted" {
            return ["permitted": true]
        }
        return super.engineHook(name, payload)
    }
}

final class InstallPerfTests: XCTestCase {
    private let zipFiles = 512
    private let zipFileBytes = 64 * 1024

    func testNativeFileOperations() throws {
        let manager = FileManager.default
        let root = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try manager.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? manager.removeItem(at: root) }
        let source = root.appendingPathComponent("source")
        let bytes = Data(repeating: 42, count: zipFileBytes)
        try bytes.write(to: source)
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let zip = root.appendingPathComponent("fixture.zip")
        try Self.writeStoredZip(to: zip, fileCount: zipFiles, fileBytes: zipFileBytes)
        for run in 0..<6 {
            let links = root.appendingPathComponent("links")
            try manager.createDirectory(at: links, withIntermediateDirectories: true)
            let start = DispatchTime.now().uptimeNanoseconds
            for index in 0..<zipFiles {
                try updater.engineCall(
                    "linkImmutableFile",
                    ["source": source.path, "destination": links.appendingPathComponent("\(index).js").path]
                )
            }
            let elapsed = DispatchTime.now().uptimeNanoseconds - start
            let archive = root.appendingPathComponent("archive")
            try? manager.removeItem(at: archive)
            let unzipStart = DispatchTime.now().uptimeNanoseconds
            try updater.engineCall("extractZip", ["zipPath": zip.path, "destination": archive.path])
            let unzipMs = Int64((DispatchTime.now().uptimeNanoseconds - unzipStart) / 1_000_000)
            for index in 0..<zipFiles {
                XCTAssertEqual(try Data(contentsOf: links.appendingPathComponent("\(index).js")), bytes)
                var expected = Data(repeating: UInt8(index & 255), count: zipFileBytes)
                expected[1] = UInt8(index >> 8)
                XCTAssertEqual(try Data(contentsOf: archive.appendingPathComponent("f\(index).js")), expected)
            }
            try manager.removeItem(at: links)
            try manager.removeItem(at: archive)
            print("NATIVE_INSTALL run=\(run) link_ns=\(elapsed) unzip_ms=\(unzipMs)")
        }
    }

    func testColdManifestInstall() throws {
        let bytes = Data(repeating: 91, count: 65_536)
        let hash = Self.sha256Hex(bytes)
        let server = try LocalHttpServer { _, connection in
            connection.respond(
                "HTTP/1.1 200 OK\r\nContent-Length: \(bytes.count)\r\nConnection: close\r\n\r\n",
                body: bytes
            )
        }
        defer { server.stop() }
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let cache = updater.cacheFolder
        for run in 0..<6 {
            let prefix = UUID().uuidString
            let names = (0..<64).map { "\(prefix)-\($0).js" }
            let manifest = names.map { name in
                ManifestEntry(
                    file_name: name,
                    file_hash: hash,
                    download_url: "http://127.0.0.1:\(server.port)/\(name)"
                )
            }
            defer {
                for name in names {
                    try? FileManager.default.removeItem(at: cache.appendingPathComponent("\(hash)_\(name)"))
                }
            }
            let start = DispatchTime.now().uptimeNanoseconds
            let result = try updater.downloadManifest(manifest: manifest, version: "2.0.\(run)", sessionKey: "")
            let elapsed = DispatchTime.now().uptimeNanoseconds - start
            let bundleId = try XCTUnwrap(result["id"] as? String)
            defer { updater.deleteBundle(id: bundleId) }
            let directory = try updater.bundleDirectory(id: bundleId)
            for name in names {
                XCTAssertEqual(try Data(contentsOf: directory.appendingPathComponent(name)), bytes)
            }
            print("COLD_INSTALL run=\(run) ns=\(elapsed)")
        }
    }

    func testWarmManifestInstall() throws {
        let manager = FileManager.default
        let updater = makeUpdater()
        let cache = updater.cacheFolder
        try manager.createDirectory(at: cache, withIntermediateDirectories: true)
        // A cache miss must fail the benchmark without contacting an external host.
        let server = try LocalHttpServer { _, connection in
            connection.respond("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        }
        defer { server.stop() }
        let cacheMissURL = "http://127.0.0.1:\(server.port)/missing"
        var files: [URL] = []
        defer {
            updater.shutdown()
            for file in files {
                try? manager.removeItem(at: file)
            }
        }
        let prefix = UUID().uuidString
        let payload = Data(repeating: 42, count: 2_048)
        let hash = Self.sha256Hex(payload)
        var manifest: [ManifestEntry] = []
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
            let bundleId = try XCTUnwrap(result["id"] as? String)
            defer { updater.deleteBundle(id: bundleId) }
            let directory = try updater.bundleDirectory(id: bundleId)
            for entry in manifest {
                let url = directory.appendingPathComponent(try XCTUnwrap(entry.file_name))
                XCTAssertEqual(try Data(contentsOf: url), payload)
            }
            print("WARM_INSTALL run=\(run) ns=\(elapsed)")
        }
    }

    private func makeUpdater() -> CapgoUpdater {
        let updater = LoopbackCleartextCapgoUpdater()
        updater.appId = "app.capgo.bench"
        updater.deviceID = "bench-device"
        updater.pluginVersion = "9.1.9"
        updater.versionBuild = "1.0.0"
        updater.setLogger(Logger(withTag: "install-perf", options: Logger.Options(level: .silent)))
        _ = try? updater.engineCall("configure", ["httpsOnly": false, "http3": true])
        return updater
    }

    private static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    private static func writeStoredZip(to zipURL: URL, fileCount: Int, fileBytes: Int) throws {
        var output = Data()
        var central = Data()
        for index in 0..<fileCount {
            var payload = Data(repeating: UInt8(index & 0xff), count: fileBytes)
            payload[1] = UInt8(index >> 8)
            let name = Data("f\(index).js".utf8)
            let crc = crc32(payload)
            let offset = UInt32(output.count)
            let size = UInt32(payload.count)

            output.appendLE32(0x0403_4b50)
            output.appendLE16(20)
            output.appendLE16(0x0800)
            output.appendLE16(0)
            output.appendLE16(0)
            output.appendLE16(0)
            output.appendLE32(crc)
            output.appendLE32(size)
            output.appendLE32(size)
            output.appendLE16(UInt16(name.count))
            output.appendLE16(0)
            output.append(name)
            output.append(payload)

            central.appendLE32(0x0201_4b50)
            central.appendLE16(0x031e)
            central.appendLE16(20)
            central.appendLE16(0x0800)
            central.appendLE16(0)
            central.appendLE16(0)
            central.appendLE16(0)
            central.appendLE32(crc)
            central.appendLE32(size)
            central.appendLE32(size)
            central.appendLE16(UInt16(name.count))
            central.appendLE16(0)
            central.appendLE16(0)
            central.appendLE16(0)
            central.appendLE16(0)
            central.appendLE32(0o100644 << 16)
            central.appendLE32(offset)
            central.append(name)
        }
        let centralOffset = UInt32(output.count)
        let centralSize = UInt32(central.count)
        output.append(central)
        output.appendLE32(0x0605_4b50)
        output.appendLE16(0)
        output.appendLE16(0)
        output.appendLE16(UInt16(fileCount))
        output.appendLE16(UInt16(fileCount))
        output.appendLE32(centralSize)
        output.appendLE32(centralOffset)
        output.appendLE16(0)
        try output.write(to: zipURL)
    }

    private static let crcTable: [UInt32] = (0..<256).map { index in
        var value = UInt32(index)
        for _ in 0..<8 {
            value = (value & 1) == 1 ? (0xedb8_8320 ^ (value >> 1)) : (value >> 1)
        }
        return value
    }

    private static func crc32(_ data: Data) -> UInt32 {
        var crc: UInt32 = 0xffff_ffff
        for byte in data {
            crc = crcTable[Int((crc ^ UInt32(byte)) & 0xff)] ^ (crc >> 8)
        }
        return crc ^ 0xffff_ffff
    }
}

private extension Data {
    mutating func appendLE16(_ value: UInt16) {
        append(UInt8(value & 0xff))
        append(UInt8((value >> 8) & 0xff))
    }

    mutating func appendLE32(_ value: UInt32) {
        append(UInt8(value & 0xff))
        append(UInt8((value >> 8) & 0xff))
        append(UInt8((value >> 16) & 0xff))
        append(UInt8((value >> 24) & 0xff))
    }
}
