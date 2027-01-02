/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation
import CryptoKit

public struct CryptoCipher {
    private static var logger: Logger?
    private static let hexDigits: [UInt8] = Array("0123456789abcdef".utf8)

    public static func setLogger(_ logger: Logger) {
        self.logger = logger
    }

    internal static func setLoggerForTesting(_ logger: Logger?) {
        self.logger = logger
    }

    @inline(__always)
    private static func hexNibble(_ byte: UInt8) -> UInt8? {
        switch byte {
        case 0x30...0x39: return byte - 0x30
        case 0x61...0x66: return byte - 0x61 + 10
        case 0x41...0x46: return byte - 0x41 + 10
        default: return nil
        }
    }

    private static func hexStringToData(_ hex: String) -> Data? {
        let utf8 = hex.utf8
        let byteLength = utf8.count
        guard byteLength.isMultiple(of: 2) else {
            return nil
        }
        var bytes = [UInt8]()
        bytes.reserveCapacity(byteLength / 2)
        var iterator = utf8.makeIterator()
        while let hiChar = iterator.next(), let loChar = iterator.next() {
            guard let hi = hexNibble(hiChar), let lo = hexNibble(loChar) else {
                return nil
            }
            bytes.append((hi << 4) | lo)
        }
        return Data(bytes)
    }

    private static func isHexString(_ str: String) -> Bool {
        return str.utf8.allSatisfy { hexNibble($0) != nil }
    }

    private static func dataToHex<S: Sequence>(_ bytes: S, byteCount: Int) -> String where S.Element == UInt8 {
        var chars = [UInt8]()
        chars.reserveCapacity(byteCount * 2)
        for byte in bytes {
            chars.append(hexDigits[Int(byte >> 4)])
            chars.append(hexDigits[Int(byte & 0x0F)])
        }
        return String(decoding: chars, as: UTF8.self)
    }

    /// Plaintext and ciphertext SHA-256 digests recovered from a signed bundle checksum, as lowercase hex.
    public struct BundleChecksum {
        /// SHA-256 of the decrypted bundle or file, compared after decryption.
        public let plain: String
        /// SHA-256 of the encrypted bytes as served, checked before decryption. `nil` without a public key.
        public let ciphertext: String?
    }

    /// Size of the signed checksum payload: SHA-256 of the plaintext followed by SHA-256 of the ciphertext.
    static let signedChecksumPayloadBytes = 64
    static let parallelChecksumThreshold = 32
    private static let maxParallelChecksumWorkers = 8

    #if CAPGO_UPDATER_ENCRYPTION
    /// Optional test-only hook invoked once per actual RSA checksum decryption.
    internal static var onRsaChecksumDecryptForTesting: (() -> Void)?
    #endif

    /// Thrown when encrypted bytes do not match the signed ciphertext checksum. Nothing was decrypted.
    enum CiphertextChecksumError: Error, LocalizedError {
        case missing
        case mismatch

        var errorDescription: String? {
            switch self {
            case .missing:
                return "Encrypted bundle has no signed ciphertext checksum. Re-upload the bundle with a current Capgo CLI."
            case .mismatch:
                return "Checksum verification failed: encrypted bytes do not match the signed checksum"
            }
        }
    }

    /// Decrypts the RSA encrypted bundle checksum. Since 9.0.0 the signed payload is 64 bytes: the SHA-256 of the
    /// plaintext followed by the SHA-256 of the encrypted bytes (Capgo CLI "V4" checksum). Returns `checksum` as the
    /// plain digest when no public key is configured. Throws for anything that is not an even-length hex string of
    /// 256 bytes signed with the matching private key, and for the 32-byte payload of older CLIs.
    public static func decryptBundleChecksum(checksum: String, publicKey: String) throws -> BundleChecksum {
        #if CAPGO_UPDATER_ENCRYPTION
        return try decryptBundleChecksum(checksum: checksum, publicKey: publicKey, cachedKey: nil)
        #else
        if publicKey.isEmpty {
            logger?.info("No encryption set (public key) ignored")
            return BundleChecksum(plain: checksum, ciphertext: nil)
        }
        logger?.error("Encryption requires publicKey to be set in capacitor.config before running cap sync")
        throw CustomError.cannotDecode
        #endif
    }

    #if CAPGO_UPDATER_ENCRYPTION
    static func decryptBundleChecksum(checksum: String, publicKey: String, cachedKey: RSAPublicKey?) throws -> BundleChecksum {
        if publicKey.isEmpty {
            logger?.info("No encryption set (public key) ignored")
            return BundleChecksum(plain: checksum, ciphertext: nil)
        }
        do {
            // The encrypted checksum is hex encoded. The base64 format of CLI uploads made for plugin
            // versions older than 5.30.0 / 6.30.0 / 7.30.0 is no longer accepted since 9.0.0.
            // An odd length is rejected too: hexStringToData requires an even number of ASCII hex digits.
            guard let checksumBytes = hexStringToData(checksum) else {
                logger?.error("Cannot decode checksum as hex. Re-upload the bundle with a current Capgo CLI.")
                logger?.debug("Checksum value: \(checksum)")
                throw CustomError.cannotDecode
            }
            logger?.debug("Received checksum format: hex (length: \(checksum.utf8.count) chars, \(checksumBytes.count) bytes)")

            if checksumBytes.isEmpty {
                logger?.error("Decoded checksum is empty")
                throw CustomError.cannotDecode
            }

            // RSA-2048 encrypted data must be exactly 256 bytes
            // If the checksum is not 256 bytes, the bundle was not encrypted properly
            if checksumBytes.count != 256 {
                // swiftlint:disable:next line_length
                logger?.error("Checksum is not RSA encrypted (size: \(checksumBytes.count) bytes, expected 256 for RSA-2048). Bundle must be uploaded with encryption when public key is configured.")
                throw CustomError.cannotDecode
            }

            guard let rsaPublicKey = cachedKey ?? RSAPublicKey.load(rsaPublicKey: publicKey) else {
                logger?.error("The public key is not a valid RSA Public key")
                throw CustomError.cannotDecode
            }

            onRsaChecksumDecryptForTesting?()
            guard let decryptedChecksum = rsaPublicKey.decrypt(data: checksumBytes) else {
                logger?.error("decryptChecksum fail")
                throw NSError(domain: "Failed to decrypt session key data", code: 2, userInfo: nil)
            }

            guard decryptedChecksum.count == signedChecksumPayloadBytes else {
                logger?.error("Signed checksum has no ciphertext digest. Re-upload the bundle with a Capgo CLI that supports updater 9.")
                logger?.debug("Decrypted checksum bytes: \(decryptedChecksum.count), expected: \(signedChecksumPayloadBytes)")
                throw CustomError.cannotDecode
            }

            let hex = dataToHex(decryptedChecksum, byteCount: decryptedChecksum.count)
            logger?.debug("Decrypted checksum: SHA-256 of plaintext and ciphertext (64 bytes)")
            return BundleChecksum(plain: String(hex.prefix(64)), ciphertext: String(hex.suffix(64)))
        } catch {
            logger?.error("Checksum decryption failed")
            logger?.debug("Error: \(error.localizedDescription)")
            throw CustomError.cannotDecode
        }
    }
    #endif

    /// Returns the SHA-256 of the plaintext from the signed bundle checksum, or `checksum` unchanged when no public
    /// key is configured. See `decryptBundleChecksum(checksum:publicKey:)`.
    public static func decryptChecksum(checksum: String, publicKey: String) throws -> String {
        try decryptBundleChecksum(checksum: checksum, publicKey: publicKey).plain
    }

    private static func checksumWorkerCount(for itemCount: Int) -> Int {
        guard itemCount >= parallelChecksumThreshold else {
            return 1
        }
        let cpus = max(1, ProcessInfo.processInfo.activeProcessorCount)
        return min(min(maxParallelChecksumWorkers, cpus), (itemCount + 15) / 16)
    }

    /// Decrypts a batch of bundle checksums, parallelizing across bounded workers when the batch has at least
    /// `parallelChecksumThreshold` entries and running inline for smaller manifests. Throws the first failing
    /// index's error deterministically.
    static func decryptBundleChecksums(checksums: [String], publicKey: String) throws -> [BundleChecksum] {
        guard !checksums.isEmpty else {
            return []
        }
        if publicKey.isEmpty {
            logger?.info("No encryption set (public key) ignored")
            return checksums.map { BundleChecksum(plain: $0, ciphertext: nil) }
        }
        #if CAPGO_UPDATER_ENCRYPTION
        guard let rsaPublicKey = RSAPublicKey.load(rsaPublicKey: publicKey) else {
            logger?.error("The public key is not a valid RSA Public key")
            throw CustomError.cannotDecode
        }
        let count = checksums.count
        let workers = checksumWorkerCount(for: count)
        if workers <= 1 {
            var results: [BundleChecksum] = []
            results.reserveCapacity(count)
            for checksum in checksums {
                results.append(try decryptBundleChecksum(checksum: checksum, publicKey: publicKey, cachedKey: rsaPublicKey))
            }
            return results
        }
        var optionalResults = [BundleChecksum?](repeating: nil, count: count)
        let errorLock = NSLock()
        var firstErrorIndex = Int.max
        var firstError: Error?
        let chunkSize = (count + workers - 1) / workers

        optionalResults.withUnsafeMutableBufferPointer { buffer in
            guard let baseAddress = buffer.baseAddress else { return }
            DispatchQueue.concurrentPerform(iterations: workers) { worker in
                let start = worker * chunkSize
                let end = min(count, start + chunkSize)
                guard start < end else { return }
                for index in start..<end {
                    errorLock.lock()
                    let stopAt = firstErrorIndex
                    errorLock.unlock()
                    if index >= stopAt {
                        break
                    }
                    do {
                        let signed = try decryptBundleChecksum(
                            checksum: checksums[index],
                            publicKey: publicKey,
                            cachedKey: rsaPublicKey
                        )
                        (baseAddress + index).pointee = signed
                    } catch {
                        errorLock.lock()
                        if index < firstErrorIndex {
                            firstErrorIndex = index
                            firstError = error
                        }
                        errorLock.unlock()
                        break
                    }
                }
            }
        }
        if let firstError {
            throw firstError
        }
        return optionalResults.compactMap { $0 }
        #else
        logger?.error("Encryption requires publicKey to be set in capacitor.config before running cap sync")
        throw CustomError.cannotDecode
        #endif
    }

    /// Decrypts a batch of optional bundle checksums (inline below `parallelChecksumThreshold`, parallel above),
    /// recording per-entry results without aborting sibling entries. `nil` or empty inputs leave their slot `nil`.
    static func decryptBundleChecksumsLenient(checksums: [String?], publicKey: String) -> [Result<BundleChecksum, Error>?] {
        guard !checksums.isEmpty else {
            return []
        }
        let count = checksums.count
        var results = [Result<BundleChecksum, Error>?](repeating: nil, count: count)
        if publicKey.isEmpty {
            for index in 0..<count {
                if let raw = checksums[index], !raw.isEmpty {
                    results[index] = .success(BundleChecksum(plain: raw, ciphertext: nil))
                }
            }
            return results
        }
        #if CAPGO_UPDATER_ENCRYPTION
        guard let rsaPublicKey = RSAPublicKey.load(rsaPublicKey: publicKey) else {
            logger?.error("The public key is not a valid RSA Public key")
            for index in 0..<count where !(checksums[index]?.isEmpty ?? true) {
                results[index] = .failure(CustomError.cannotDecode)
            }
            return results
        }
        let workers = checksumWorkerCount(for: count)
        if workers <= 1 {
            for index in 0..<count {
                guard let raw = checksums[index], !raw.isEmpty else {
                    continue
                }
                do {
                    results[index] = .success(try decryptBundleChecksum(checksum: raw, publicKey: publicKey, cachedKey: rsaPublicKey))
                } catch {
                    results[index] = .failure(error)
                }
            }
            return results
        }
        let chunkSize = (count + workers - 1) / workers
        results.withUnsafeMutableBufferPointer { buffer in
            guard let baseAddress = buffer.baseAddress else { return }
            DispatchQueue.concurrentPerform(iterations: workers) { worker in
                let start = worker * chunkSize
                let end = min(count, start + chunkSize)
                guard start < end else { return }
                for index in start..<end {
                    guard let raw = checksums[index], !raw.isEmpty else {
                        continue
                    }
                    do {
                        let signed = try decryptBundleChecksum(checksum: raw, publicKey: publicKey, cachedKey: rsaPublicKey)
                        (baseAddress + index).pointee = .success(signed)
                    } catch {
                        (baseAddress + index).pointee = .failure(error)
                    }
                }
            }
        }
        return results
        #else
        logger?.error("Encryption requires publicKey to be set in capacitor.config before running cap sync")
        for index in 0..<count where !(checksums[index]?.isEmpty ?? true) {
            results[index] = .failure(CustomError.cannotDecode)
        }
        return results
        #endif
    }

    /// Rejects `filePath` unless its SHA-256 equals the signed ciphertext checksum. Runs before decryption, so
    /// CBC padding is only ever checked on signed ciphertext.
    static func verifyCiphertextChecksum(filePath: URL, expectedCiphertextSha256: String?) throws {
        guard let expected = expectedCiphertextSha256, expected.count == 64, isHexString(expected) else {
            throw CiphertextChecksumError.missing
        }
        let actual = try calcChecksumOrThrow(filePath: filePath)
        try verifyCiphertextDigest(actual: actual, expectedCiphertextSha256: expected)
    }

    static func verifyCiphertextDigest(actual: String?, expectedCiphertextSha256: String?) throws {
        guard let expected = expectedCiphertextSha256, expected.count == 64, isHexString(expected) else {
            throw CiphertextChecksumError.missing
        }
        guard let actual, actual.lowercased() == expected.lowercased() else {
            logger?.error("Encrypted file checksum mismatch, refusing to decrypt")
            logger?.debug("Expected: \(expected), Got: \(actual ?? "nil")")
            throw CiphertextChecksumError.mismatch
        }
    }

    /// Detect checksum algorithm based on hex string length.
    /// SHA-256 = 64 hex chars (32 bytes). It is the only supported algorithm.
    public static func detectChecksumAlgorithm(_ hexChecksum: String) -> String {
        if hexChecksum.isEmpty {
            return "empty"
        }
        let len = hexChecksum.count
        if len == 64 {
            return "SHA-256"
        } else {
            return "unknown (\(len) hex chars)"
        }
    }

    /// Log checksum info and warn if the checksum is not SHA-256.
    public static func logChecksumInfo(label: String, hexChecksum: String) {
        let algorithm = detectChecksumAlgorithm(hexChecksum)
        logger?.debug("\(label): \(algorithm) hex format (length: \(hexChecksum.count) chars)")
        if algorithm.contains("unknown") {
            logger?.error("Unknown checksum algorithm detected")
            logger?.debug("Char count: \(hexChecksum.count), Expected: 64 (SHA-256)")
        }
    }

    /// 256 KiB: one size for checksum, copy, and decode.
    /// 64 workers * 256 KiB = 16 MiB for one buffer; AES/Brotli hold two (~32 MiB).
    static let ioBufferBytesValue = 256 * 1024

    static func ioBufferBytes() -> Int {
        return ioBufferBytesValue
    }

    static func checksumBufferBytes() -> Int {
        return ioBufferBytesValue
    }

    static func copyBufferBytes() -> Int {
        return ioBufferBytesValue
    }

    public static func calcChecksum(filePath: URL) -> String {
        do {
            return try calcChecksumOrThrow(filePath: filePath)
        } catch {
            logger?.error("Cannot calculate checksum")
            logger?.debug("Path: \(filePath.path), Error: \(error)")
            return ""
        }
    }

    /// Streams `filePath` through caller-owned scratch memory to avoid per-file `FileHandle`/`Data` allocations.
    static func calcChecksum(filePath: URL, buffer: UnsafeMutablePointer<UInt8>, bufferSize: Int) -> String {
        guard bufferSize > 0 else {
            return calcChecksum(filePath: filePath)
        }
        let fileDescriptor = Darwin.open(filePath.path, O_RDONLY)
        guard fileDescriptor >= 0 else {
            logger?.error("Cannot calculate checksum")
            logger?.debug("Path: \(filePath.path), errno: \(errno)")
            return ""
        }
        defer { Darwin.close(fileDescriptor) }
        var sha256 = SHA256()
        while true {
            let bytesRead = Darwin.read(fileDescriptor, buffer, bufferSize)
            if bytesRead < 0 {
                if errno == EINTR { continue }
                logger?.error("Cannot calculate checksum")
                logger?.debug("Path: \(filePath.path), errno: \(errno)")
                return ""
            }
            if bytesRead == 0 { break }
            sha256.update(bufferPointer: UnsafeRawBufferPointer(start: buffer, count: bytesRead))
        }
        return hexString(from: sha256)
    }

    static func calcChecksumOrThrow(filePath: URL) throws -> String {
        let file = try FileHandle(forReadingFrom: filePath)
        defer { try? file.close() }
        var sha256 = SHA256()
        while true {
            let count = try autoreleasepool {
                let data = try file.read(upToCount: checksumBufferBytes()) ?? Data()
                sha256.update(data: data)
                return data.count
            }
            if count == 0 { break }
        }
        return hexString(from: sha256)
    }

    static func sha256Hex(_ data: Data) -> String {
        var sha256 = SHA256()
        data.withUnsafeBytes { raw in
            if raw.count > 0 {
                sha256.update(bufferPointer: raw)
            }
        }
        return hexString(from: sha256)
    }

    final class RunningChecksum {
        private var sha256 = SHA256()

        func update(_ data: Data) {
            guard !data.isEmpty else {
                return
            }
            sha256.update(data: data)
        }

        func update(_ buffer: UnsafeRawBufferPointer) {
            guard !buffer.isEmpty else {
                return
            }
            sha256.update(bufferPointer: buffer)
        }

        func hex() -> String {
            CryptoCipher.hexString(from: sha256)
        }

        func matchesHex(_ expectedHex: String) -> Bool {
            CryptoCipher.digestMatchesHex(sha256.finalize(), expectedHex: expectedHex)
        }
    }

    static func digestMatchesHex(_ digest: SHA256.Digest, expectedHex: String) -> Bool {
        let utf8 = expectedHex.utf8
        guard utf8.count == SHA256.byteCount * 2 else {
            return false
        }
        var iterator = utf8.makeIterator()
        for byte in digest {
            guard let hiChar = iterator.next(),
                  let loChar = iterator.next(),
                  let highNibble = hexNibble(hiChar),
                  let lowNibble = hexNibble(loChar),
                  ((highNibble << 4) | lowNibble) == byte else {
                return false
            }
        }
        return true
    }

    static func hexString(from sha256: SHA256) -> String {
        let digest = sha256.finalize()
        return dataToHex(digest, byteCount: SHA256.byteCount)
    }

    static func shortPathKey(_ fileName: String) -> String {
        var sha256 = SHA256()
        sha256.update(data: Data(fileName.utf8))
        return String(hexString(from: sha256).prefix(16))
    }

    public static func isValidSessionKey(_ sessionKey: String) -> Bool {
        if sessionKey.isEmpty {
            return false
        }
        // Only accept the common ASCII form here. Leave all other inputs to Foundation.
        let validASCII = sessionKey.utf8.withContiguousStorageIfAvailable { bytes in
            var separator = -1
            for index in bytes.indices {
                let byte = bytes[index]
                guard byte < 128 else { return false }
                if byte == 0x3A { // ":"
                    guard separator == -1 else { return false }
                    separator = index
                }
            }
            return separator > 0 && separator < bytes.count - 1
        }
        if validASCII == true {
            return true
        }

        let sessionKeyParts = sessionKey.components(separatedBy: ":")
        return sessionKeyParts.count == 2 && !sessionKeyParts[0].isEmpty && !sessionKeyParts[1].isEmpty
    }

    static func validateDecryptionKey(publicKey: String, sessionKey: String) throws {
        guard !publicKey.isEmpty else {
            return
        }
        #if CAPGO_UPDATER_ENCRYPTION
        _ = try prepareDecryptionKey(publicKey: publicKey, sessionKey: sessionKey)
        #else
        _ = sessionKey
        logger?.error("Encryption requires publicKey to be set in capacitor.config before running cap sync")
        throw CustomError.cannotDecode
        #endif
    }

    /// Decrypts `filePath` in place. `expectedCiphertextSha256` is `BundleChecksum.ciphertext`: the file is hashed
    /// and rejected before any AES work when it does not match.
    public static func decryptFile(
        filePath: URL, publicKey: String, sessionKey: String, version _: String, expectedCiphertextSha256: String?
    ) throws {
        if publicKey.isEmpty {
            logger?.info("Encryption not set, no public key, ignored")
            return
        }
        try DecryptionSession(publicKey: publicKey, sessionKey: sessionKey)
            .decryptFile(filePath: filePath, expectedCiphertextSha256: expectedCiphertextSha256)
    }

    // Scoped to one manifest. Key material is immutable; CBC state stays local to each file.
    final class DecryptionSession {
        private let publicKey: String
        private let sessionKey: String
        #if CAPGO_UPDATER_ENCRYPTION
        private let lock = NSLock()
        private var prepared: Result<AES128Key, Error>?
        #endif

        init(publicKey: String, sessionKey: String) {
            self.publicKey = publicKey
            self.sessionKey = sessionKey
        }

        #if CAPGO_UPDATER_ENCRYPTION
        private func key() throws -> AES128Key {
            lock.lock()
            defer { lock.unlock() }
            if let prepared { return try prepared.get() }
            let result = Result { try CryptoCipher.prepareDecryptionKey(publicKey: publicKey, sessionKey: sessionKey) }
            prepared = result
            return try result.get()
        }
        #endif

        var isEncrypted: Bool {
            !publicKey.isEmpty
        }

        func decryptFile(
            filePath: URL,
            expectedCiphertextSha256: String?,
            checksum: RunningChecksum? = nil,
            precomputedCiphertextSha256: String? = nil
        ) throws {
            try decryptFile(
                from: filePath,
                to: filePath,
                expectedCiphertextSha256: expectedCiphertextSha256,
                checksum: checksum,
                precomputedCiphertextSha256: precomputedCiphertextSha256
            )
        }

        func decryptFile(
            from sourcePath: URL,
            to targetPath: URL,
            expectedCiphertextSha256: String?,
            checksum: RunningChecksum? = nil,
            precomputedCiphertextSha256: String? = nil
        ) throws {
            guard isEncrypted else {
                CryptoCipher.logger?.info("Encryption not set, no public key, ignored")
                return
            }
            #if CAPGO_UPDATER_ENCRYPTION
            // Authenticate the encrypted bytes first: tampered ciphertext never reaches the cipher.
            if let precomputed = precomputedCiphertextSha256, !precomputed.isEmpty {
                try CryptoCipher.verifyCiphertextDigest(actual: precomputed, expectedCiphertextSha256: expectedCiphertextSha256)
            } else {
                try CryptoCipher.verifyCiphertextChecksum(filePath: sourcePath, expectedCiphertextSha256: expectedCiphertextSha256)
            }
            try CryptoCipher.decryptPreparedFile(from: sourcePath, to: targetPath, aesPrivateKey: key(), checksum: checksum)
            #else
            _ = sourcePath
            _ = targetPath
            _ = expectedCiphertextSha256
            _ = checksum
            _ = precomputedCiphertextSha256
            CryptoCipher.logger?.error("Encryption requires publicKey to be set in capacitor.config before running cap sync")
            throw CustomError.cannotDecode
            #endif
        }

        func decryptData(
            _ data: Data,
            expectedCiphertextSha256: String?,
            precomputedCiphertextSha256: String? = nil,
            checksum: RunningChecksum? = nil
        ) throws -> Data {
            guard isEncrypted else {
                CryptoCipher.logger?.info("Encryption not set, no public key, ignored")
                checksum?.update(data)
                return data
            }
            #if CAPGO_UPDATER_ENCRYPTION
            let actualCipher = (precomputedCiphertextSha256?.isEmpty == false)
                ? precomputedCiphertextSha256!
                : CryptoCipher.sha256Hex(data)
            try CryptoCipher.verifyCiphertextDigest(actual: actualCipher, expectedCiphertextSha256: expectedCiphertextSha256)
            guard !data.isEmpty else {
                CryptoCipher.logger?.error("Encrypted file data is empty")
                throw CustomError.cannotDecode
            }
            guard let plain = try key().decrypt(data: data) else {
                CryptoCipher.logger?.error("File decryption failed")
                throw CustomError.cannotDecode
            }
            checksum?.update(plain)
            return plain
            #else
            _ = data
            _ = expectedCiphertextSha256
            _ = precomputedCiphertextSha256
            _ = checksum
            CryptoCipher.logger?.error("Encryption requires publicKey to be set in capacitor.config before running cap sync")
            throw CustomError.cannotDecode
            #endif
        }
    }

    #if CAPGO_UPDATER_ENCRYPTION
    private static func prepareDecryptionKey(publicKey: String, sessionKey: String) throws -> AES128Key {
        guard isValidSessionKey(sessionKey) else { throw CustomError.cannotDecode }

        do {
            // The bundle is encrypted from here on: an unusable key must fail, never leave it encrypted.
            guard let rsaPublicKey = RSAPublicKey.load(rsaPublicKey: publicKey) else {
                logger?.error("The public key is not a valid RSA Public key")
                throw CustomError.cannotDecode
            }

            let sessionKeyComponents = sessionKey.components(separatedBy: ":")
            let ivBase64 = sessionKeyComponents[0]
            let encryptedKeyBase64 = sessionKeyComponents[1]

            guard let ivData = Data(base64Encoded: ivBase64) else {
                logger?.error("Cannot decode sessionKey IV")
                logger?.debug("IV value: \(ivBase64)")
                throw CustomError.cannotDecode
            }

            if ivData.count != 16 {
                logger?.error("IV data has invalid length")
                logger?.debug("Length: \(ivData.count), Expected: 16")
                throw CustomError.cannotDecode
            }

            guard let sessionKeyDataEncrypted = Data(base64Encoded: encryptedKeyBase64) else {
                logger?.error("Cannot decode sessionKey data")
                logger?.debug("Key value: \(encryptedKeyBase64)")
                throw NSError(domain: "Invalid session key data", code: 1, userInfo: nil)
            }

            guard let sessionKeyDataDecrypted = rsaPublicKey.decrypt(data: sessionKeyDataEncrypted) else {
                logger?.error("Failed to decrypt session key data")
                throw NSError(domain: "Failed to decrypt session key data", code: 2, userInfo: nil)
            }

            if sessionKeyDataDecrypted.count != 16 {
                logger?.error("Decrypted session key has invalid length")
                logger?.debug("Length: \(sessionKeyDataDecrypted.count), Expected: 16")
                throw NSError(domain: "Invalid decrypted session key", code: 5, userInfo: nil)
            }

            return AES128Key(iv: ivData, aes128Key: sessionKeyDataDecrypted, logger: logger)
        } catch {
            logger?.error("File decryption failed")
            throw CustomError.cannotDecode
        }
    }

    private static func decryptPreparedFile(from sourcePath: URL, to targetPath: URL, aesPrivateKey: AES128Key, checksum: RunningChecksum?) throws {
        do {
            var statBuf = Darwin.stat()
            guard stat(sourcePath.path, &statBuf) == 0, statBuf.st_size > 0 else {
                logger?.error("Encrypted file data is empty")
                throw NSError(domain: "Empty encrypted data", code: 6, userInfo: nil)
            }

            try aesPrivateKey.decrypt(from: sourcePath, to: targetPath, checksum: checksum)
        } catch {
            logger?.error("File decryption failed")
            throw CustomError.cannotDecode
        }
    }
    #endif

    /// Get first 20 characters of the public key for identification
    /// Returns 20-character string or empty string if key is invalid/empty
    /// The first 12 chars are always "MIIBCgKCAQEA" for RSA 2048-bit keys,
    /// so the unique part starts at character 13
    public static func calcKeyId(publicKey: String) -> String {
        if publicKey.isEmpty {
            return ""
        }

        // Remove PEM headers and whitespace to get the raw key data
        let cleanedKey = publicKey
            .replacingOccurrences(of: "-----BEGIN RSA PUBLIC KEY-----", with: "")
            .replacingOccurrences(of: "-----END RSA PUBLIC KEY-----", with: "")
            .replacingOccurrences(of: "-----BEGIN PUBLIC KEY-----", with: "")
            .replacingOccurrences(of: "-----END PUBLIC KEY-----", with: "")
            .replacingOccurrences(of: "\n", with: "")
            .replacingOccurrences(of: "\r", with: "")
            .replacingOccurrences(of: " ", with: "")

        // Return first 20 characters of the base64-encoded key
        return String(cleanedKey.prefix(20))
    }
}
