/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Compression
import Foundation

extension ZipArchiveReader {
    /// Reusable per-worker scratch buffers for ZIP extraction.
    /// Not thread-safe: allocate one instance per worker (or one for serial extraction).
    final class ExtractionScratch {
        static let oneShotMaxBytes = 256 * 1024

        let bufferSize: Int
        let readBuffer: UnsafeMutablePointer<UInt8>
        let readBufferCapacity: Int
        let inflateBuffer: UnsafeMutablePointer<UInt8>
        let inflateBufferCapacity: Int
        let deflateScratch: UnsafeMutableRawPointer

        init(bufferSize: Int) {
            let allocationSize = max(1, bufferSize)
            self.bufferSize = bufferSize
            self.readBufferCapacity = max(allocationSize, Self.oneShotMaxBytes)
            // +1 sentinel byte detects inflated output exceeding declared uncompressedSize.
            self.inflateBufferCapacity = max(allocationSize, Self.oneShotMaxBytes + 1)
            self.readBuffer = UnsafeMutablePointer<UInt8>.allocate(capacity: readBufferCapacity)
            self.inflateBuffer = UnsafeMutablePointer<UInt8>.allocate(capacity: inflateBufferCapacity)
            let scratchSize = max(1, compression_decode_scratch_buffer_size(COMPRESSION_ZLIB))
            self.deflateScratch = UnsafeMutableRawPointer.allocate(byteCount: scratchSize, alignment: 16)
        }

        deinit {
            readBuffer.deallocate()
            inflateBuffer.deallocate()
            deflateScratch.deallocate()
        }
    }

    struct DeflateBuffers {
        let read: UnsafeMutablePointer<UInt8>
        let inflate: UnsafeMutablePointer<UInt8>
        let sourceCapacity: Int
        let destinationCapacity: Int
    }

    static func writeAllDescriptor(_ outFd: Int32, ptr: UnsafeRawPointer, count: Int) throws {
        var writtenTotal = 0
        while writtenTotal < count {
            let written = Darwin.write(outFd, ptr.advanced(by: writtenTotal), count - writtenTotal)
            if written < 0 && errno == EINTR { continue }
            guard written > 0 else {
                throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
            }
            writtenTotal += written
        }
    }

    /// One-shot raw DEFLATE into `scratch.inflateBuffer` reusing `scratch.deflateScratch` to avoid per-entry
    /// 128 KiB `compression_stream_init`/`destroy` allocations. Returns exact decoded byte count when valid,
    /// throws `.corruptedEntryData` immediately on declared-size overrun or CRC-32 mismatch, or returns `nil`
    /// to fall back to streaming validation for entries > 256 KiB or exact truncation-vs-corruption errors.
    func decodeDeflateOneShot(
        _ entry: ZipEntry,
        dataOffset: UInt64,
        scratch: ExtractionScratch
    ) throws -> Int? {
        let maxBytes = UInt64(ExtractionScratch.oneShotMaxBytes)
        guard entry.uncompressedSize > 0,
              entry.compressedSize > 0,
              entry.compressedSize <= maxBytes,
              entry.uncompressedSize <= maxBytes else {
            return nil
        }
        let compressedCount = Int(entry.compressedSize)
        let expectedCount = Int(entry.uncompressedSize)
        try ZipBytes.readExactly(
            handle: fileHandle,
            into: scratch.readBuffer,
            at: dataOffset,
            count: compressedCount,
            eofError: .truncatedEntryData
        )
        // Allocate +1 sentinel capacity so streams inflating beyond declared uncompressedSize fill expectedCount + 1.
        let decoded = compression_decode_buffer(
            scratch.inflateBuffer,
            expectedCount + 1,
            scratch.readBuffer,
            compressedCount,
            scratch.deflateScratch,
            COMPRESSION_ZLIB
        )
        if decoded > expectedCount {
            throw ZipError.corruptedEntryData
        }
        guard decoded == expectedCount else {
            return nil
        }
        let actualCRC = ZipBytes.updateCRC32(0, bytes: scratch.inflateBuffer, count: decoded)
        guard actualCRC == entry.crc32 else {
            throw ZipError.corruptedEntryData
        }
        return decoded
    }

    /// Streams raw DEFLATE (RFC 1951), rejecting output differing from the central directory's uncompressed size
    /// or CRC-32. This bounds decompression bombs to the declared size.
    func inflateStreaming(
        _ entry: ZipEntry,
        dataOffset: UInt64,
        buffers: DeflateBuffers,
        sink: (UnsafePointer<UInt8>, Int) throws -> Void
    ) throws {
        let stream = UnsafeMutablePointer<compression_stream>.allocate(capacity: 1)
        defer { stream.deallocate() }
        guard compression_stream_init(stream, COMPRESSION_STREAM_DECODE, COMPRESSION_ZLIB) == COMPRESSION_STATUS_OK else {
            throw ZipError.corruptedEntryData
        }
        defer { compression_stream_destroy(stream) }
        var remaining = entry.compressedSize
        var cursor = dataOffset
        stream.pointee.src_ptr = UnsafePointer(buffers.read)
        stream.pointee.src_size = 0
        var producedTotal: UInt64 = 0
        var runningCRC: UInt32 = 0
        var finished = false
        while !finished {
            if stream.pointee.src_size == 0 && remaining > 0 {
                let chunk = Int(min(UInt64(buffers.sourceCapacity), remaining))
                try ZipBytes.readExactly(handle: fileHandle, into: buffers.read, at: cursor, count: chunk, eofError: .truncatedEntryData)
                stream.pointee.src_ptr = UnsafePointer(buffers.read)
                stream.pointee.src_size = chunk
                cursor += UInt64(chunk)
                remaining -= UInt64(chunk)
            }
            stream.pointee.dst_ptr = buffers.inflate
            stream.pointee.dst_size = buffers.destinationCapacity
            let status = compression_stream_process(stream, remaining == 0 ? Int32(COMPRESSION_STREAM_FINALIZE.rawValue) : 0)
            let produced = buffers.destinationCapacity - stream.pointee.dst_size
            if produced > 0 {
                let (nextProduced, addOverflow) = producedTotal.addingReportingOverflow(UInt64(produced))
                guard !addOverflow, nextProduced <= entry.uncompressedSize else { throw ZipError.corruptedEntryData }
                producedTotal = nextProduced
                runningCRC = ZipBytes.updateCRC32(runningCRC, bytes: buffers.inflate, count: produced)
                try sink(UnsafePointer(buffers.inflate), produced)
            }
            switch status {
            case COMPRESSION_STATUS_END:
                guard producedTotal == entry.uncompressedSize, runningCRC == entry.crc32 else { throw ZipError.corruptedEntryData }
                finished = true
            case COMPRESSION_STATUS_OK:
                if remaining == 0 && stream.pointee.src_size == 0 && produced == 0 { throw ZipError.truncatedEntryData }
            default:
                throw ZipError.corruptedEntryData
            }
        }
    }

    private func extractStoredToDescriptor(
        _ entry: ZipEntry,
        dataOffset: UInt64,
        fd outFd: Int32,
        scratch: ExtractionScratch
    ) throws {
        guard entry.compressedSize == entry.uncompressedSize else { throw ZipError.corruptedEntryData }
        guard entry.uncompressedSize <= fileSize, dataOffset <= fileSize - entry.uncompressedSize else {
            throw ZipError.truncatedEntryData
        }
        var remaining = entry.uncompressedSize
        var cursor = dataOffset
        var runningCRC: UInt32 = 0
        while remaining > 0 {
            let chunk = Int(min(UInt64(scratch.bufferSize), remaining))
            try ZipBytes.readExactly(
                handle: fileHandle,
                into: scratch.readBuffer,
                at: cursor,
                count: chunk,
                eofError: .truncatedEntryData
            )
            runningCRC = ZipBytes.updateCRC32(runningCRC, bytes: scratch.readBuffer, count: chunk)
            try Self.writeAllDescriptor(outFd, ptr: scratch.readBuffer, count: chunk)
            cursor += UInt64(chunk)
            remaining -= UInt64(chunk)
        }
        guard runningCRC == entry.crc32 else { throw ZipError.corruptedEntryData }
    }

    private func extractDeflateToDescriptor(
        _ entry: ZipEntry,
        dataOffset: UInt64,
        fd outFd: Int32,
        scratch: ExtractionScratch
    ) throws {
        if entry.compressedSize == 0 && entry.uncompressedSize == 0 {
            guard entry.crc32 == 0 else { throw ZipError.corruptedEntryData }
            return
        }
        guard entry.compressedSize <= fileSize, dataOffset <= fileSize - entry.compressedSize else {
            throw ZipError.truncatedEntryData
        }
        if let decoded = try decodeDeflateOneShot(entry, dataOffset: dataOffset, scratch: scratch) {
            try Self.writeAllDescriptor(outFd, ptr: scratch.inflateBuffer, count: decoded)
            return
        }
        let buffers = DeflateBuffers(
            read: scratch.readBuffer,
            inflate: scratch.inflateBuffer,
            sourceCapacity: scratch.bufferSize,
            destinationCapacity: scratch.bufferSize
        )
        try inflateStreaming(entry, dataOffset: dataOffset, buffers: buffers) { ptr, count in
            try Self.writeAllDescriptor(outFd, ptr: ptr, count: count)
        }
    }

    /// Zero-allocation extraction of a regular file entry straight to an open POSIX descriptor.
    func extractToDescriptor(
        _ entry: ZipEntry,
        fd outFd: Int32,
        scratch: ExtractionScratch
    ) throws {
        guard scratch.bufferSize > 0 else { throw ZipError.invalidBufferSize }
        if entry.type == .directory { return }
        if entry.isEncrypted { throw ZipError.encryptedEntry }
        let (localMethod, dataOffset) = try resolveLocalEntryData(entry)
        switch localMethod {
        case Self.compressionMethodStored:
            try extractStoredToDescriptor(entry, dataOffset: dataOffset, fd: outFd, scratch: scratch)
        case Self.compressionMethodDeflate:
            try extractDeflateToDescriptor(entry, dataOffset: dataOffset, fd: outFd, scratch: scratch)
        default:
            throw ZipError.unsupportedCompressionMethod(localMethod)
        }
    }
}
