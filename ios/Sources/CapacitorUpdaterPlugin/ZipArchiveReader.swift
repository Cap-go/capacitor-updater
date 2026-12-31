/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation

enum ZipError: Error, Equatable {
    case unreadableArchive
    case missingEndOfCentralDirectory
    case invalidCentralDirectory
    case invalidLocalFileHeader
    case truncatedEntryData
    case corruptedEntryData
    case encryptedEntry
    case unsupportedCompressionMethod(UInt16)
    case invalidBufferSize
    case entryTooLarge
    case tooManyEntries(UInt64)
    case centralDirectoryTooLarge(UInt64)
}

enum ZipEntryType {
    case file
    case directory
    case symlink
}

struct ZipEntry {
    let path: String
    let type: ZipEntryType
    let generalPurposeFlags: UInt16
    let compressionMethod: UInt16
    let crc32: UInt32
    let compressedSize: UInt64
    let uncompressedSize: UInt64
    let localHeaderOffset: UInt64

    var isEncrypted: Bool {
        return generalPurposeFlags & 0x0001 != 0
    }
}

/// Small read-only ZIP reader used to extract downloaded bundles.
///
/// Supports stored (0) and deflate (8) entries, ZIP64 archives, and streams entry contents in
/// `bufferSize` chunks so large files are never fully loaded in memory. Encrypted entries and other
/// compression methods are rejected. Every offset and size read from the archive is bounds-checked, so a
/// corrupt archive throws instead of crashing.
///
/// This reader does not validate entry paths. Callers must resolve `ZipEntry.path` against the destination
/// directory (see `CapgoUpdater.resolvePathInsideDirectory`) before writing anything.
final class ZipArchiveReader {
    static let compressionMethodStored: UInt16 = 0
    static let compressionMethodDeflate: UInt16 = 8
    private static let localFileHeaderSignature: UInt32 = 0x0403_4b50
    private static let localFileHeaderSize = 30

    let entries: [ZipEntry]
    let fileHandle: FileHandle
    let fileSize: UInt64

    init(url: URL, maxEntries: Int? = nil, maxCentralDirectoryBytes: UInt64? = nil) throws {
        let handle: FileHandle
        do {
            handle = try FileHandle(forReadingFrom: url)
        } catch {
            throw ZipError.unreadableArchive
        }
        do {
            let size = try handle.seekToEnd()
            self.fileHandle = handle
            self.fileSize = size
            self.entries = try ZipCentralDirectory.readEntries(
                handle: handle,
                fileSize: size,
                maxEntries: maxEntries,
                maxCentralDirectoryBytes: maxCentralDirectoryBytes
            )
        } catch {
            try? handle.close()
            throw error
        }
    }

    deinit {
        try? fileHandle.close()
    }

    /// Streams the uncompressed contents of `entry` to `consumer` in chunks of at most `bufferSize` bytes.
    /// Directory entries produce no data.
    func extract(
        _ entry: ZipEntry,
        bufferSize: Int,
        scratch: ExtractionScratch? = nil,
        consumer: (Data) throws -> Void
    ) throws {
        guard bufferSize > 0 else {
            throw ZipError.invalidBufferSize
        }
        if entry.type == .directory {
            return
        }
        if entry.isEncrypted {
            throw ZipError.encryptedEntry
        }

        let (localMethod, dataOffset) = try resolveLocalEntryData(entry)

        // Like the previous ZIPFoundation-based extraction, the local header decides the compression method
        // while sizes come from the central directory.
        switch localMethod {
        case Self.compressionMethodStored:
            // A stored entry's payload is its content; a size mismatch would read past it into the next records.
            guard entry.compressedSize == entry.uncompressedSize else {
                throw ZipError.corruptedEntryData
            }
            try readStored(
                from: dataOffset,
                size: entry.uncompressedSize,
                expectedCRC32: entry.crc32,
                bufferSize: bufferSize,
                consumer: consumer
            )
        case Self.compressionMethodDeflate:
            if entry.compressedSize == 0 && entry.uncompressedSize == 0 {
                // Some writers store empty files as deflate with no payload at all.
                guard entry.crc32 == 0 else {
                    throw ZipError.corruptedEntryData
                }
                return
            }
            try readDeflated(
                entry,
                dataOffset: dataOffset,
                bufferSize: bufferSize,
                scratch: scratch,
                consumer: consumer
            )
        default:
            throw ZipError.unsupportedCompressionMethod(localMethod)
        }
    }

    func resolveLocalEntryData(_ entry: ZipEntry) throws -> (method: UInt16, dataOffset: UInt64) {
        let header = try readLocalHeader(for: entry)
        guard header.signature == Self.localFileHeaderSignature else {
            throw ZipError.invalidLocalFileHeader
        }
        if header.flags & 0x0001 != 0 {
            throw ZipError.encryptedEntry
        }
        let headerLength = UInt64(Self.localFileHeaderSize) + header.nameLength + header.extraLength
        let (dataOffset, overflow) = entry.localHeaderOffset.addingReportingOverflow(headerLength)
        guard !overflow, dataOffset <= fileSize else {
            throw ZipError.invalidLocalFileHeader
        }
        return (header.method, dataOffset)
    }

    private struct LocalHeader {
        let flags: UInt16
        let method: UInt16
        let nameLength: UInt64
        let extraLength: UInt64
        let signature: UInt32
    }

    private func readLocalHeader(for entry: ZipEntry) throws -> LocalHeader {
        var headerBuf = (
            UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0),
            UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0),
            UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0),
            UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0)
        )
        return try withUnsafeMutableBytes(of: &headerBuf) { raw in
            guard entry.localHeaderOffset <= fileSize,
                  UInt64(Self.localFileHeaderSize) <= fileSize - entry.localHeaderOffset,
                  let baseAddress = raw.baseAddress else {
                throw ZipError.invalidCentralDirectory
            }
            try ZipBytes.readExactly(
                handle: fileHandle,
                into: baseAddress,
                at: entry.localHeaderOffset,
                count: Self.localFileHeaderSize
            )
            func u16(_ off: Int) -> UInt16 { UInt16(raw[off]) | (UInt16(raw[off + 1]) << 8) }
            func u32(_ off: Int) -> UInt32 {
                UInt32(raw[off])
                    | (UInt32(raw[off + 1]) << 8)
                    | (UInt32(raw[off + 2]) << 16)
                    | (UInt32(raw[off + 3]) << 24)
            }
            return LocalHeader(
                flags: u16(6),
                method: u16(8),
                nameLength: UInt64(u16(26)),
                extraLength: UInt64(u16(28)),
                signature: u32(0)
            )
        }
    }

    /// Reads the full contents of a small entry (e.g. a symlink target), refusing entries larger than `maxBytes`.
    func readSmallEntry(
        _ entry: ZipEntry,
        maxBytes: Int,
        bufferSize: Int,
        scratch: ExtractionScratch? = nil
    ) throws -> Data {
        var result = Data()
        try extract(entry, bufferSize: bufferSize, scratch: scratch) { chunk in
            guard result.count + chunk.count <= maxBytes else {
                throw ZipError.entryTooLarge
            }
            result.append(chunk)
        }
        return result
    }

    private func readStored(
        from offset: UInt64,
        size: UInt64,
        expectedCRC32: UInt32,
        bufferSize: Int,
        consumer: (Data) throws -> Void
    ) throws {
        guard size <= fileSize, offset <= fileSize - size else {
            throw ZipError.truncatedEntryData
        }
        var remaining = size
        var runningCRC: UInt32 = 0
        while remaining > 0 {
            let chunkSize = Int(min(UInt64(bufferSize), remaining))
            try autoreleasepool {
                let chunk = try ZipBytes.readChunk(
                    handle: fileHandle, fileSize: fileSize, at: offset + (size - remaining),
                    count: chunkSize, eofError: .truncatedEntryData
                )
                runningCRC = chunk.withUnsafeBytes { raw in
                    guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return runningCRC }
                    return ZipBytes.updateCRC32(runningCRC, bytes: base, count: chunk.count)
                }
                try consumer(chunk)
            }
            remaining -= UInt64(chunkSize)
        }
        guard runningCRC == expectedCRC32 else {
            throw ZipError.corruptedEntryData
        }
    }

    private func readDeflated(
        _ entry: ZipEntry,
        dataOffset: UInt64,
        bufferSize: Int,
        scratch: ExtractionScratch?,
        consumer: (Data) throws -> Void
    ) throws {
        guard entry.compressedSize <= fileSize, dataOffset <= fileSize - entry.compressedSize else {
            throw ZipError.truncatedEntryData
        }
        if let scratch, let decoded = try decodeDeflateOneShot(entry, dataOffset: dataOffset, scratch: scratch) {
            var offset = 0
            while offset < decoded {
                let chunk = min(bufferSize, decoded - offset)
                try autoreleasepool {
                    try consumer(Data(bytes: scratch.inflateBuffer.advanced(by: offset), count: chunk))
                }
                offset += chunk
            }
            return
        }
        // Clamp ZIP64 sizes before conversion and keep both pointers valid for empty streams.
        let sourceCapacity = max(1, Int(min(UInt64(bufferSize), entry.compressedSize)))
        let destinationCapacity = max(1, Int(min(UInt64(bufferSize), entry.uncompressedSize)))
        if let scratch,
           scratch.readBufferCapacity >= sourceCapacity,
           scratch.inflateBufferCapacity >= destinationCapacity {
            let buffers = DeflateBuffers(
                read: scratch.readBuffer, inflate: scratch.inflateBuffer,
                sourceCapacity: sourceCapacity, destinationCapacity: destinationCapacity
            )
            try inflateStreaming(entry, dataOffset: dataOffset, buffers: buffers) { ptr, count in
                try autoreleasepool { try consumer(Data(bytes: ptr, count: count)) }
            }
            return
        }
        let sourceBuffer = UnsafeMutablePointer<UInt8>.allocate(capacity: sourceCapacity)
        defer { sourceBuffer.deallocate() }
        let destinationBuffer = UnsafeMutablePointer<UInt8>.allocate(capacity: destinationCapacity)
        defer { destinationBuffer.deallocate() }
        let buffers = DeflateBuffers(
            read: sourceBuffer, inflate: destinationBuffer,
            sourceCapacity: sourceCapacity, destinationCapacity: destinationCapacity
        )
        try inflateStreaming(entry, dataOffset: dataOffset, buffers: buffers) { ptr, count in
            try autoreleasepool { try consumer(Data(bytes: ptr, count: count)) }
        }
    }
}
