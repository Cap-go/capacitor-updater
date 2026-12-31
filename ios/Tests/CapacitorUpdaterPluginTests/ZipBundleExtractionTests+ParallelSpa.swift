import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

extension ZipBundleExtractionTests {
    private struct BundleFixture {
        let path: String
        let payload: Data
        let method: TestZipWriter.Method
    }

    func testParallelExtractionPolicyForLargeSpaSmallAndSymlinkArchives() throws {
        var spaWriter = TestZipWriter()
        let chunk = compressibleData(count: 600_000)
        spaWriter.addFile("index.html", Data("<html></html>".utf8), method: .deflate)
        spaWriter.addFile("assets/vendor.js", chunk, method: .deflate)
        spaWriter.addFile("assets/app.js", chunk, method: .deflate)
        let spaReader = try ZipArchiveReader(url: try writeZip(spaWriter, name: "policy-spa.zip"))
        let spaTotal = spaReader.entries.reduce(UInt64(0)) { $0 + $1.uncompressedSize }
        XCTAssertLessThan(spaReader.entries.count, CapgoUpdater.parallelZipEntryThreshold)
        XCTAssertGreaterThanOrEqual(spaTotal, CapgoUpdater.parallelZipByteThreshold)
        XCTAssertTrue(CapgoUpdater.shouldExtractZipInParallel(entries: spaReader.entries, totalUncompressedBytes: spaTotal))

        XCTAssertTrue(CapgoUpdater.shouldExtractZipInParallel(
            entries: Array(spaReader.entries.prefix(2)),
            totalUncompressedBytes: CapgoUpdater.parallelZipByteThreshold
        ))
        XCTAssertFalse(CapgoUpdater.shouldExtractZipInParallel(
            entries: Array(spaReader.entries.prefix(2)),
            totalUncompressedBytes: CapgoUpdater.parallelZipByteThreshold - 1
        ))
        XCTAssertFalse(CapgoUpdater.shouldExtractZipInParallel(
            entries: Array(spaReader.entries.prefix(1)),
            totalUncompressedBytes: CapgoUpdater.parallelZipByteThreshold * 4
        ))

        spaWriter.addSymlink("assets/latest.js", target: "app.js")
        let symlinkReader = try ZipArchiveReader(url: try writeZip(spaWriter, name: "policy-symlink.zip"))
        XCTAssertFalse(CapgoUpdater.shouldExtractZipInParallel(entries: symlinkReader.entries, totalUncompressedBytes: spaTotal))
    }

    func testSaveDownloadedExtractsLargeSpaSmallAndSymlinkBundles() throws {
        let base = root.appendingPathComponent("spa-bundles")
        let updater = makeUpdater()
        let oneShotLimit = ZipArchiveReader.ExtractionScratch.oneShotMaxBytes

        let spaFiles = [
            BundleFixture(path: "index.html", payload: Data("<html><body>spa</body></html>".utf8), method: .deflate),
            BundleFixture(path: "assets/empty.txt", payload: Data(), method: .deflate),
            BundleFixture(path: "assets/boundary.js", payload: compressibleData(count: oneShotLimit), method: .deflate),
            BundleFixture(path: "assets/vendor.js", payload: compressibleData(count: 600_000), method: .deflate),
            BundleFixture(path: "assets/app.js", payload: compressibleData(count: 500_000), method: .deflate),
            BundleFixture(path: "assets/icon.bin", payload: Data(repeating: 0x5A, count: 16_384), method: .stored)
        ]
        var spaWriter = TestZipWriter()
        for item in spaFiles {
            spaWriter.addFile(item.path, item.payload, method: item.method)
        }
        try updater.saveDownloaded(sourceZip: try writeZip(spaWriter, name: "spa.zip"), id: "spa", base: base, notify: false)
        for item in spaFiles {
            XCTAssertEqual(try Data(contentsOf: base.appendingPathComponent("spa/\(item.path)")), item.payload)
        }

        var smallWriter = TestZipWriter()
        smallWriter.addFile("index.html", Data("small".utf8), method: .deflate)
        smallWriter.addFile("app.js", compressibleData(count: 40_000), method: .deflate)
        try updater.saveDownloaded(sourceZip: try writeZip(smallWriter, name: "small.zip"), id: "small", base: base, notify: false)
        XCTAssertEqual(try Data(contentsOf: base.appendingPathComponent("small/app.js")), compressibleData(count: 40_000))

        spaWriter.addSymlink("assets/alias.js", target: "app.js")
        try updater.saveDownloaded(sourceZip: try writeZip(spaWriter, name: "spa-link.zip"), id: "spa-link", base: base, notify: false)
        XCTAssertEqual(
            try FileManager.default.destinationOfSymbolicLink(atPath: base.appendingPathComponent("spa-link/assets/alias.js").path),
            "app.js"
        )
        XCTAssertEqual(try Data(contentsOf: base.appendingPathComponent("spa-link/assets/vendor.js")), compressibleData(count: 600_000))
    }

    func testSaveDownloadedRejectsSpoofedBombAndCorruptCRC32InSpaBundle() throws {
        let base = root.appendingPathComponent("spa-tamper")
        let cdSig = Data([0x50, 0x4B, 0x01, 0x02])

        var bombWriter = TestZipWriter()
        bombWriter.addFile("bomb.js", compressibleData(count: 64_000), method: .deflate)
        var bombData = bombWriter.build()
        let cdRange = try XCTUnwrap(bombData.range(of: cdSig))
        var spoofedSize = UInt32(64).littleEndian
        bombData.replaceSubrange((cdRange.lowerBound + 24)..<(cdRange.lowerBound + 28), with: Data(bytes: &spoofedSize, count: 4))
        let bombURL = root.appendingPathComponent("spoofed-bomb.zip")
        try bombData.write(to: bombURL)
        let boundedUpdater = makeUpdater()
        boundedUpdater.maxZipTotalUncompressedBytesOverride = 1_024
        XCTAssertThrowsError(try boundedUpdater.saveDownloaded(sourceZip: bombURL, id: "bomb", base: base, notify: false))
        XCTAssertFalse(FileManager.default.fileExists(atPath: base.appendingPathComponent("bomb").path))

        var spaWriter = TestZipWriter()
        spaWriter.addFile("assets/vendor.js", compressibleData(count: 600_000), method: .deflate)
        spaWriter.addFile("assets/app.js", compressibleData(count: 600_000), method: .deflate)
        var badCrcData = spaWriter.build()
        let badCrcRange = try XCTUnwrap(badCrcData.range(of: cdSig))
        badCrcData[badCrcRange.lowerBound + 16] ^= 0xFF
        let badCrcURL = root.appendingPathComponent("bad-crc.zip")
        try badCrcData.write(to: badCrcURL)
        XCTAssertThrowsError(try makeUpdater().saveDownloaded(sourceZip: badCrcURL, id: "bad-crc", base: base, notify: false))
        XCTAssertFalse(FileManager.default.fileExists(atPath: base.appendingPathComponent("bad-crc").path))
    }
}
