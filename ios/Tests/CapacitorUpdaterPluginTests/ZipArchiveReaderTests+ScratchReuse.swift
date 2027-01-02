import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

extension ZipArchiveReaderTests {
    private struct EntryFixture {
        let path: String
        let payload: Data
        let method: TestZipWriter.Method
    }

    private func extractViaDescriptor(
        _ reader: ZipArchiveReader,
        _ entry: ZipEntry,
        scratch: ZipArchiveReader.ExtractionScratch
    ) throws -> Data {
        let outURL = root.appendingPathComponent("desc-\(UUID().uuidString).bin")
        let descriptor = Darwin.open(outURL.path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0o644)
        XCTAssertGreaterThanOrEqual(descriptor, 0)
        defer { try? FileManager.default.removeItem(at: outURL) }
        var closed = false
        defer {
            if !closed { Darwin.close(descriptor) }
        }
        try reader.extractToDescriptor(entry, fd: descriptor, scratch: scratch)
        XCTAssertEqual(Darwin.close(descriptor), 0)
        closed = true
        return try Data(contentsOf: outURL)
    }

    private func patchCentralHeaderUInt32(_ data: inout Data, fieldOffset: Int, value: UInt32) throws {
        let signature = Data([0x50, 0x4B, 0x01, 0x02])
        let range = try XCTUnwrap(data.range(of: signature), "central directory not found")
        var littleEndian = value.littleEndian
        let bytes = Data(bytes: &littleEndian, count: 4)
        data.replaceSubrange((range.lowerBound + fieldOffset)..<(range.lowerBound + fieldOffset + 4), with: bytes)
    }

    private func assertRejectsAllPaths(_ reader: ZipArchiveReader, _ entry: ZipEntry, expected: ZipError) {
        let scratch = ZipArchiveReader.ExtractionScratch(bufferSize: 4096)
        XCTAssertThrowsError(try extractViaDescriptor(reader, entry, scratch: scratch)) { error in
            XCTAssertEqual(error as? ZipError, expected)
        }
        XCTAssertThrowsError(try reader.extract(entry, bufferSize: 4096, scratch: scratch) { _ in }) { error in
            XCTAssertEqual(error as? ZipError, expected)
        }
        XCTAssertThrowsError(try readAll(reader, entry, bufferSize: 4096)) { error in
            XCTAssertEqual(error as? ZipError, expected)
        }
    }

    func testOneShotAndStreamingParityAcrossSizeBoundaries() throws {
        let oneShotLimit = ZipArchiveReader.ExtractionScratch.oneShotMaxBytes
        let fixtures = [
            EntryFixture(path: "empty-deflate.bin", payload: Data(), method: .deflate),
            EntryFixture(path: "one-byte.bin", payload: Data([0x7A]), method: .deflate),
            EntryFixture(path: "small.js", payload: compressibleData(count: 12_345), method: .deflate),
            EntryFixture(path: "exact-boundary.js", payload: compressibleData(count: oneShotLimit), method: .deflate),
            EntryFixture(path: "above-boundary.js", payload: compressibleData(count: oneShotLimit + 1), method: .deflate),
            EntryFixture(path: "large.js", payload: compressibleData(count: oneShotLimit + 65_536), method: .deflate),
            EntryFixture(path: "stored.bin", payload: randomData(count: 32_768), method: .stored),
            EntryFixture(path: "empty-stored.bin", payload: Data(), method: .stored)
        ]
        var writer = TestZipWriter()
        for fixture in fixtures {
            writer.addFile(fixture.path, fixture.payload, method: fixture.method)
        }
        let reader = try ZipArchiveReader(url: try writeZip(writer, name: "boundaries.zip"))
        let scratch = ZipArchiveReader.ExtractionScratch(bufferSize: 4096)

        for (index, fixture) in fixtures.enumerated() {
            let entry = reader.entries[index]
            XCTAssertEqual(entry.crc32, TestZipWriter.crc32(fixture.payload))
            XCTAssertEqual(try extractViaDescriptor(reader, entry, scratch: scratch), fixture.payload)

            var viaScratchExtract = Data()
            try reader.extract(entry, bufferSize: 4096, scratch: scratch) { chunk in
                XCTAssertLessThanOrEqual(chunk.count, 4096)
                viaScratchExtract.append(chunk)
            }
            XCTAssertEqual(viaScratchExtract, fixture.payload)
            XCTAssertEqual(try readAll(reader, entry, bufferSize: 4096), fixture.payload)
        }
    }

    func testOneShotRejectsSpoofedSizesCorruptCRC32AndTruncatedStreams() throws {
        let oneShotLimit = ZipArchiveReader.ExtractionScratch.oneShotMaxBytes
        let sizeTamperCases: [(Int, UInt32)] = [
            (10_000, 100),
            (10_000, 0),
            (oneShotLimit + 1, UInt32(oneShotLimit)),
            (1_000, 4_000)
        ]
        for (caseIndex, testCase) in sizeTamperCases.enumerated() {
            var writer = TestZipWriter()
            writer.addFile("app.js", compressibleData(count: testCase.0), method: .deflate)
            var data = writer.build()
            try patchCentralHeaderUInt32(&data, fieldOffset: 24, value: testCase.1)
            let url = root.appendingPathComponent("tamper-size-\(caseIndex).zip")
            try data.write(to: url)
            let reader = try ZipArchiveReader(url: url)
            assertRejectsAllPaths(reader, reader.entries[0], expected: .corruptedEntryData)
        }

        let crcCases = [
            EntryFixture(path: "crc-oneshot.js", payload: compressibleData(count: 4_096), method: .deflate),
            EntryFixture(path: "crc-stream.js", payload: compressibleData(count: oneShotLimit + 8_192), method: .deflate),
            EntryFixture(path: "crc-stored.bin", payload: Data("stored-payload".utf8), method: .stored),
            EntryFixture(path: "crc-empty.txt", payload: Data(), method: .deflate)
        ]
        for fixture in crcCases {
            var writer = TestZipWriter()
            writer.addFile(fixture.path, fixture.payload, method: fixture.method)
            var data = writer.build()
            try patchCentralHeaderUInt32(&data, fieldOffset: 16, value: TestZipWriter.crc32(fixture.payload) ^ 0x1)
            let url = root.appendingPathComponent("\(fixture.path).zip")
            try data.write(to: url)
            let reader = try ZipArchiveReader(url: url)
            assertRejectsAllPaths(reader, reader.entries[0], expected: .corruptedEntryData)
        }

        var truncWriter = TestZipWriter()
        truncWriter.addFile("trunc.txt", compressibleData(count: 1_024), method: .deflate)
        var truncZip = truncWriter.build()
        try patchCentralHeaderUInt32(&truncZip, fieldOffset: 20, value: 1)
        let truncURL = root.appendingPathComponent("trunc-stream.zip")
        try truncZip.write(to: truncURL)
        let truncReader = try ZipArchiveReader(url: truncURL)
        assertRejectsAllPaths(truncReader, truncReader.entries[0], expected: .truncatedEntryData)
    }
}
