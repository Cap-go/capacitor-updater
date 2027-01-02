#if CAPGO_UPDATER_ENCRYPTION
import Foundation
import CommonCrypto
import CryptoKit
import Darwin

///
/// Constants
///
private enum AESConstants {
    static let aesAlgorithm: CCAlgorithm = CCAlgorithm(kCCAlgorithmAES)
    // CommonCrypto's PKCS7 mode accepts corrupted padding and ciphertext that is not block aligned,
    // so decryption runs without padding and PKCS#7 is checked and removed by `strictPkcs7PaddingLength`.
    static let aesOptions: CCOptions = CCOptions(0)
    static let blockSize = kCCBlockSizeAES128
}

/// Returns the PKCS#7 padding length of the final plaintext block, or nil when the padding is invalid.
func strictPkcs7PaddingLength(lastBlock: [UInt8]) -> Int? {
    guard lastBlock.count == AESConstants.blockSize, let padding = lastBlock.last else {
        return nil
    }
    let length = Int(padding)
    guard length >= 1 && length <= AESConstants.blockSize else {
        return nil
    }
    for byte in lastBlock.suffix(length) where byte != padding {
        return nil
    }
    return length
}

// We do all this stuff because ios is shit and open source libraries allow to do decryption with public key
// So we have to do it manually, while in nodejs or Java it's ok and done at language level.

///
/// The AES key. Contains both the initialization vector and secret key.
///
public struct AES128Key {
    /// Initialization vector
    private let initVector: Data
    private let logger: Logger?
    private let aes128Key: Data
    #if DEBUG
    // swiftlint:disable:next identifier_name
    public var __debug_iv: Data { initVector }
    // swiftlint:disable:next identifier_name
    public var __debug_aes128Key: Data { aes128Key }
    #endif
    // swiftlint:disable:next identifier_name
    init(iv: Data, aes128Key: Data, logger: Logger?) {
        self.initVector = iv
        self.aes128Key = aes128Key
        self.logger = logger
    }
    ///
    /// Takes the data and uses the private key to decrypt it. Will call `CCCrypt` in CommonCrypto
    /// and provide it `ivData` for the initialization vector. Will use cipher block chaining (CBC) as
    /// the mode of operation.
    ///
    /// Returns the decrypted data, or nil when the ciphertext is not block aligned or the PKCS#7 padding is invalid.
    ///
    public func decrypt(data: Data) -> Data? {
        guard let plain = decryptBlocks(data) else {
            return nil
        }
        guard let padding = strictPkcs7PaddingLength(lastBlock: Array(plain.suffix(AESConstants.blockSize))) else {
            logger?.error("AES decryption failed: invalid padding")
            return nil
        }
        return plain.prefix(plain.count - padding)
    }

    /// AES-CBC decryption of whole blocks, padding left in place. Nil when `data` is empty or not block aligned.
    func decryptBlocks(_ data: Data) -> Data? {
        guard !data.isEmpty, data.count % AESConstants.blockSize == 0 else {
            logger?.error("AES ciphertext is not block aligned")
            return nil
        }
        var output = Data(count: data.count)
        var decryptedLength: size_t = 0
        let status: CCCryptorStatus = aes128Key.withUnsafeBytes { keyRaw in
            initVector.withUnsafeBytes { ivRaw in
                data.withUnsafeBytes { inRaw in
                    output.withUnsafeMutableBytes { outRaw in
                        CCCrypt(
                            CCOperation(kCCDecrypt),
                            AESConstants.aesAlgorithm,
                            AESConstants.aesOptions,
                            keyRaw.baseAddress,
                            keyRaw.count,
                            ivRaw.baseAddress,
                            inRaw.baseAddress,
                            inRaw.count,
                            outRaw.baseAddress,
                            outRaw.count,
                            &decryptedLength
                        )
                    }
                }
            }
        }
        guard status == kCCSuccess else {
            logger?.error("AES decryption failed with status: \(status)")
            return nil
        }
        output.count = decryptedLength
        return output
    }

    /// Rejects empty ciphertext and ciphertext that is not a whole number of AES blocks.
    private func requireBlockAlignedCiphertext(at source: URL) throws -> Int64 {
        var statBuf = Darwin.stat()
        guard stat(source.path, &statBuf) == 0 else {
            throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno), userInfo: [NSLocalizedDescriptionKey: "Failed to stat AES source"])
        }
        let sourceSize = Int64(statBuf.st_size)
        guard sourceSize > 0, sourceSize % Int64(AESConstants.blockSize) == 0 else {
            logger?.error("AES ciphertext is not block aligned")
            throw NSError(
                domain: "AESDecryptError",
                code: Int(kCCAlignmentError),
                userInfo: [NSLocalizedDescriptionKey: "AES ciphertext is not block aligned"]
            )
        }
        return sourceSize
    }

    private func makeDecryptor() throws -> CCCryptorRef {
        var cryptor: CCCryptorRef?
        let createStatus: CCCryptorStatus = aes128Key.withUnsafeBytes { keyBytes in
            initVector.withUnsafeBytes { ivBytes in
                guard let keyPtr = keyBytes.baseAddress, let ivPtr = ivBytes.baseAddress else {
                    return CCCryptorStatus(kCCParamError)
                }
                return CCCryptorCreate(
                    CCOperation(kCCDecrypt),
                    AESConstants.aesAlgorithm,
                    AESConstants.aesOptions,
                    keyPtr,
                    keyBytes.count,
                    ivPtr,
                    &cryptor
                )
            }
        }
        guard createStatus == kCCSuccess, let cryptor else {
            logger?.error("Failed to create AES cryptor")
            throw NSError(domain: "AESDecryptError", code: Int(createStatus), userInfo: nil)
        }
        return cryptor
    }

    /// AES-CBC file-to-file via POSIX I/O with zero-copy SHA-256 and async write overlap for large files.
    func decrypt(from source: URL, to destination: URL, checksum: CryptoCipher.RunningChecksum? = nil) throws {
        let sourceSize = try requireBlockAlignedCiphertext(at: source)
        let cryptor = try makeDecryptor()
        defer {
            CCCryptorRelease(cryptor)
        }

        let inFd = Darwin.open(source.path, O_RDONLY)
        guard inFd >= 0 else {
            throw NSError(domain: "AESDecryptError", code: 1, userInfo: [NSLocalizedDescriptionKey: "Failed to open AES source"])
        }
        defer {
            Darwin.close(inFd)
        }

        let tempURL = destination.deletingLastPathComponent().appendingPathComponent("capgo-aes-\(UUID().uuidString).tmp")
        let outFd = Darwin.open(tempURL.path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0o644)
        guard outFd >= 0 else {
            throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno), userInfo: [NSLocalizedDescriptionKey: "Failed to create AES temp output"])
        }
        var outClosed = false
        var renamed = false
        defer {
            if !outClosed {
                Darwin.close(outFd)
            }
            if !renamed {
                Darwin.unlink(tempURL.path)
            }
        }

        let bufferSize = CryptoCipher.ioBufferBytes(sourceSize)
        let outBufSize = bufferSize + 2 * AESConstants.blockSize
        let inPtr = UnsafeMutablePointer<UInt8>.allocate(capacity: bufferSize)
        defer { inPtr.deallocate() }
        let useAsyncWriter = sourceSize > 512 * 1024
        let outPtrA = UnsafeMutablePointer<UInt8>.allocate(capacity: outBufSize)
        let outPtrB = useAsyncWriter ? UnsafeMutablePointer<UInt8>.allocate(capacity: outBufSize) : nil
        var activeOut = outPtrA
        var spareOut = outPtrB
        let writerQueue = useAsyncWriter ? DispatchQueue(label: "capgo.aes.writer") : nil
        let writerLock = NSLock()
        let writerSem = useAsyncWriter ? DispatchSemaphore(value: 1) : nil
        var writerError: Error?
        var outPtrsFreed = false
        func finishWriterAndFree() {
            if let queue = writerQueue {
                queue.sync {}
            }
            if !outPtrsFreed {
                outPtrsFreed = true
                outPtrA.deallocate()
                outPtrB?.deallocate()
            }
        }
        defer { finishWriterAndFree() }

        func submitWrite(_ ptr: UnsafeMutablePointer<UInt8>, count: Int) throws {
            guard count > 0 else { return }
            if let queue = writerQueue, let sem = writerSem, let next = spareOut {
                sem.wait()
                let priorError: Error? = writerLock.withLock { writerError }
                if let priorError {
                    sem.signal()
                    throw priorError
                }
                let rawPtr = UnsafeMutableRawPointer(ptr)
                queue.async {
                    do {
                        try Self.writeAll(fd: outFd, pointer: rawPtr, count: count)
                    } catch {
                        writerLock.withLock { if writerError == nil { writerError = error } }
                    }
                    sem.signal()
                }
                spareOut = activeOut
                activeOut = next
            } else {
                try Self.writeAll(fd: outFd, pointer: UnsafeRawPointer(ptr), count: count)
            }
        }

        // The last decrypted block carries the padding, so it is held back until the end.
        // Prepend the held block inside activeOut so every write is one contiguous zero-copy slice.
        var heldBlock = [UInt8](repeating: 0, count: AESConstants.blockSize)
        var hasHeldBlock = false
        func preparePrefix() -> Int {
            guard hasHeldBlock else { return 0 }
            heldBlock.withUnsafeBytes { src in
                UnsafeMutableRawPointer(activeOut).copyMemory(from: src.baseAddress!, byteCount: AESConstants.blockSize)
            }
            return AESConstants.blockSize
        }
        func emit(totalOut: Int) throws {
            guard totalOut >= AESConstants.blockSize else {
                hasHeldBlock = false
                return
            }
            let writeCount = totalOut - AESConstants.blockSize
            let submittedPtr = activeOut
            // Save the new trailing block BEFORE handing submittedPtr off to writerQueue.
            heldBlock.withUnsafeMutableBytes { dst in
                dst.copyMemory(from: UnsafeRawBufferPointer(start: submittedPtr.advanced(by: writeCount), count: AESConstants.blockSize))
            }
            hasHeldBlock = true
            if writeCount > 0 {
                checksum?.update(UnsafeRawBufferPointer(start: submittedPtr, count: writeCount))
                try submitWrite(submittedPtr, count: writeCount)
            }
        }

        while true {
            var readCount = Darwin.read(inFd, inPtr, bufferSize)
            while readCount < 0 && errno == EINTR {
                readCount = Darwin.read(inFd, inPtr, bufferSize)
            }
            if readCount == 0 {
                break
            }
            if readCount < 0 {
                throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno), userInfo: [NSLocalizedDescriptionKey: "AES stream read failed"])
            }
            let prefixLen = preparePrefix()
            var moved: size_t = 0
            let status = CCCryptorUpdate(cryptor, inPtr, readCount, activeOut.advanced(by: prefixLen), outBufSize - prefixLen, &moved)
            guard status == kCCSuccess else {
                logger?.error("AES stream update failed")
                throw NSError(domain: "AESDecryptError", code: Int(status), userInfo: nil)
            }
            try emit(totalOut: prefixLen + moved)
        }

        let prefixLen = preparePrefix()
        var moved: size_t = 0
        let finalStatus = CCCryptorFinal(cryptor, activeOut.advanced(by: prefixLen), outBufSize - prefixLen, &moved)
        guard finalStatus == kCCSuccess else {
            logger?.error("AES stream finalize failed")
            throw NSError(domain: "AESDecryptError", code: Int(finalStatus), userInfo: nil)
        }
        try emit(totalOut: prefixLen + moved)
        if let queue = writerQueue {
            queue.sync {}
            if let error = writerLock.withLock({ writerError }) {
                throw error
            }
        }
        guard hasHeldBlock, let padding = strictPkcs7PaddingLength(lastBlock: heldBlock) else {
            logger?.error("AES decryption failed: invalid padding")
            throw NSError(domain: "AESDecryptError", code: Int(kCCDecodeError), userInfo: [NSLocalizedDescriptionKey: "Invalid AES padding"])
        }
        let finalCount = heldBlock.count - padding
        if finalCount > 0 {
            try heldBlock.withUnsafeBytes { raw in
                let slice = UnsafeRawBufferPointer(rebasing: raw[..<finalCount])
                try Self.writeAll(fd: outFd, pointer: slice.baseAddress!, count: finalCount)
                checksum?.update(slice)
            }
        }
        outClosed = true
        if Darwin.close(outFd) != 0 {
            throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno), userInfo: [NSLocalizedDescriptionKey: "AES stream close failed"])
        }
        if Darwin.rename(tempURL.path, destination.path) != 0 {
            throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno), userInfo: [NSLocalizedDescriptionKey: "AES file replace failed"])
        }
        renamed = true
    }

    private static func writeAll(fd: Int32, pointer: UnsafeRawPointer, count: Int) throws {
        var offset = 0
        while offset < count {
            let written = Darwin.write(fd, pointer.advanced(by: offset), count - offset)
            if written < 0 && errno == EINTR { continue }
            if written <= 0 {
                throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno), userInfo: [NSLocalizedDescriptionKey: "AES stream write failed"])
            }
            offset += written
        }
    }
}
#endif
