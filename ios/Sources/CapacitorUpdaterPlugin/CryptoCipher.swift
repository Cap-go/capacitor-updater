/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation
import CryptoKit

public struct CryptoCipher {
    private static var logger: Logger!

    public static func setLogger(_ logger: Logger) {
        self.logger = logger
    }

    private static func hexStringToData(_ hex: String) -> Data? {
        var data = Data()
        var hexIterator = hex.makeIterator()
        while let char1 = hexIterator.next(), let char2 = hexIterator.next() {
            guard let byte = UInt8(String([char1, char2]), radix: 16) else {
                return nil
            }
            data.append(byte)
        }
        return data
    }

    private static func isHexString(_ str: String) -> Bool {
        let hexCharacterSet = CharacterSet(charactersIn: "0123456789abcdefABCDEF")
        return str.unicodeScalars.allSatisfy { hexCharacterSet.contains($0) }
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
        if publicKey.isEmpty {
            logger.info("No encryption set (public key) ignored")
            return BundleChecksum(plain: checksum, ciphertext: nil)
        }
        do {
            // The encrypted checksum is hex encoded. The base64 format of CLI uploads made for plugin
            // versions older than 5.30.0 / 6.30.0 / 7.30.0 is no longer accepted since 9.0.0.
            // An odd length is rejected too: hexStringToData would silently drop the last digit.
            guard checksum.count.isMultiple(of: 2), isHexString(checksum), let checksumBytes = hexStringToData(checksum) else {
                logger.error("Cannot decode checksum as hex. Re-upload the bundle with a current Capgo CLI.")
                logger.debug("Checksum value: \(checksum)")
                throw CustomError.cannotDecode
            }
            logger.debug("Received checksum format: hex (length: \(checksum.count) chars, \(checksumBytes.count) bytes)")

            if checksumBytes.isEmpty {
                logger.error("Decoded checksum is empty")
                throw CustomError.cannotDecode
            }

            // RSA-2048 encrypted data must be exactly 256 bytes
            // If the checksum is not 256 bytes, the bundle was not encrypted properly
            if checksumBytes.count != 256 {
                // swiftlint:disable:next line_length
                logger.error("Checksum is not RSA encrypted (size: \(checksumBytes.count) bytes, expected 256 for RSA-2048). Bundle must be uploaded with encryption when public key is configured.")
                throw CustomError.cannotDecode
            }

            guard let rsaPublicKey = RSAPublicKey.load(rsaPublicKey: publicKey) else {
                logger.error("The public key is not a valid RSA Public key")
                throw CustomError.cannotDecode
            }

            guard let decryptedChecksum = rsaPublicKey.decrypt(data: checksumBytes) else {
                logger.error("decryptChecksum fail")
                throw NSError(domain: "Failed to decrypt session key data", code: 2, userInfo: nil)
            }

            guard decryptedChecksum.count == signedChecksumPayloadBytes else {
                logger.error("Signed checksum has no ciphertext digest. Re-upload the bundle with a Capgo CLI that supports updater 9.")
                logger.debug("Decrypted checksum bytes: \(decryptedChecksum.count), expected: \(signedChecksumPayloadBytes)")
                throw CustomError.cannotDecode
            }

            let hex = decryptedChecksum.map { String(format: "%02x", $0) }.joined()
            logger.debug("Decrypted checksum: SHA-256 of plaintext and ciphertext (64 bytes)")
            return BundleChecksum(plain: String(hex.prefix(64)), ciphertext: String(hex.suffix(64)))
        } catch {
            logger.error("Checksum decryption failed")
            logger.debug("Error: \(error.localizedDescription)")
            throw CustomError.cannotDecode
        }
    }

    /// Returns the SHA-256 of the plaintext from the signed bundle checksum, or `checksum` unchanged when no public
    /// key is configured. See `decryptBundleChecksum(checksum:publicKey:)`.
    public static func decryptChecksum(checksum: String, publicKey: String) throws -> String {
        try decryptBundleChecksum(checksum: checksum, publicKey: publicKey).plain
    }

    /// Rejects `filePath` unless its SHA-256 equals the signed ciphertext checksum. Runs before decryption, so
    /// CBC padding is only ever checked on signed ciphertext.
    static func verifyCiphertextChecksum(filePath: URL, expectedCiphertextSha256: String?) throws {
        guard let expected = expectedCiphertextSha256, expected.count == 64, isHexString(expected) else {
            throw CiphertextChecksumError.missing
        }
        let actual = try calcChecksumOrThrow(filePath: filePath)
        if actual.lowercased() != expected.lowercased() {
            logger.error("Encrypted file checksum mismatch, refusing to decrypt")
            logger.debug("Expected: \(expected), Got: \(actual)")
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
        logger.debug("\(label): \(algorithm) hex format (length: \(hexChecksum.count) chars)")
        if algorithm.contains("unknown") {
            logger.error("Unknown checksum algorithm detected")
            logger.debug("Char count: \(hexChecksum.count), Expected: 64 (SHA-256)")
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
            logger.error("Cannot calculate checksum")
            logger.debug("Path: \(filePath.path), Error: \(error)")
            return ""
        }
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

    final class RunningChecksum {
        private var sha256 = SHA256()

        func update(_ data: Data) {
            guard !data.isEmpty else {
                return
            }
            sha256.update(data: data)
        }

        func hex() -> String {
            CryptoCipher.hexString(from: sha256)
        }
    }

    static func hexString(from sha256: SHA256) -> String {
        return sha256.finalize().compactMap { String(format: "%02x", $0) }.joined()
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
        let sessionKeyParts = sessionKey.components(separatedBy: ":")
        return sessionKeyParts.count == 2 && !sessionKeyParts[0].isEmpty && !sessionKeyParts[1].isEmpty
    }

    static func validateDecryptionKey(publicKey: String, sessionKey: String) throws {
        guard !publicKey.isEmpty else {
            return
        }
        _ = try prepareDecryptionKey(publicKey: publicKey, sessionKey: sessionKey)
    }

    /// Decrypts `filePath` in place. `expectedCiphertextSha256` is `BundleChecksum.ciphertext`: the file is hashed
    /// and rejected before any AES work when it does not match.
    public static func decryptFile(
        filePath: URL, publicKey: String, sessionKey: String, version _: String, expectedCiphertextSha256: String?
    ) throws {
        if publicKey.isEmpty || !isValidSessionKey(sessionKey) {
            logger.info("Encryption not set, no public key or session, ignored")
            return
        }
        try DecryptionSession(publicKey: publicKey, sessionKey: sessionKey)
            .decryptFile(filePath: filePath, expectedCiphertextSha256: expectedCiphertextSha256)
    }

    // Scoped to one manifest. Key material is immutable; CBC state stays local to each file.
    final class DecryptionSession {
        private let publicKey: String
        private let sessionKey: String
        private let lock = NSLock()
        private var prepared: Result<AES128Key, Error>?

        init(publicKey: String, sessionKey: String) {
            self.publicKey = publicKey
            self.sessionKey = sessionKey
        }

        private func key() throws -> AES128Key {
            lock.lock()
            defer { lock.unlock() }
            if let prepared { return try prepared.get() }
            let result = Result { try CryptoCipher.prepareDecryptionKey(publicKey: publicKey, sessionKey: sessionKey) }
            prepared = result
            return try result.get()
        }

        var isEncrypted: Bool {
            !publicKey.isEmpty
        }

        func decryptFile(filePath: URL, expectedCiphertextSha256: String?) throws {
            guard isEncrypted else {
                CryptoCipher.logger.info("Encryption not set, no public key or session, ignored")
                return
            }
            // Authenticate the encrypted bytes first: tampered ciphertext never reaches the cipher.
            try CryptoCipher.verifyCiphertextChecksum(filePath: filePath, expectedCiphertextSha256: expectedCiphertextSha256)
            try CryptoCipher.decryptPreparedFile(filePath: filePath, aesPrivateKey: key())
        }
    }

    private static func prepareDecryptionKey(publicKey: String, sessionKey: String) throws -> AES128Key {
        guard isValidSessionKey(sessionKey) else { throw CustomError.cannotDecode }
        // The bundle is encrypted from here on: an unusable key must fail, never leave it encrypted.
        if !publicKey.hasPrefix("-----BEGIN RSA PUBLIC KEY-----") {
            logger.error("The public key is not a valid RSA Public key")
            throw CustomError.cannotDecode
        }

        do {
            guard let rsaPublicKey = RSAPublicKey.load(rsaPublicKey: publicKey) else {
                logger.error("The public key is not a valid RSA Public key")
                throw CustomError.cannotDecode
            }

            let sessionKeyComponents = sessionKey.components(separatedBy: ":")
            let ivBase64 = sessionKeyComponents[0]
            let encryptedKeyBase64 = sessionKeyComponents[1]

            guard let ivData = Data(base64Encoded: ivBase64) else {
                logger.error("Cannot decode sessionKey IV")
                logger.debug("IV value: \(ivBase64)")
                throw CustomError.cannotDecode
            }

            if ivData.count != 16 {
                logger.error("IV data has invalid length")
                logger.debug("Length: \(ivData.count), Expected: 16")
                throw CustomError.cannotDecode
            }

            guard let sessionKeyDataEncrypted = Data(base64Encoded: encryptedKeyBase64) else {
                logger.error("Cannot decode sessionKey data")
                logger.debug("Key value: \(encryptedKeyBase64)")
                throw NSError(domain: "Invalid session key data", code: 1, userInfo: nil)
            }

            guard let sessionKeyDataDecrypted = rsaPublicKey.decrypt(data: sessionKeyDataEncrypted) else {
                logger.error("Failed to decrypt session key data")
                throw NSError(domain: "Failed to decrypt session key data", code: 2, userInfo: nil)
            }

            if sessionKeyDataDecrypted.count != 16 {
                logger.error("Decrypted session key has invalid length")
                logger.debug("Length: \(sessionKeyDataDecrypted.count), Expected: 16")
                throw NSError(domain: "Invalid decrypted session key", code: 5, userInfo: nil)
            }

            return AES128Key(iv: ivData, aes128Key: sessionKeyDataDecrypted, logger: logger)
        } catch {
            logger.error("File decryption failed")
            throw CustomError.cannotDecode
        }
    }

    private static func decryptPreparedFile(filePath: URL, aesPrivateKey: AES128Key) throws {
        do {
            let encryptedSize = (try FileManager.default.attributesOfItem(atPath: filePath.path)[.size] as? NSNumber)?.uint64Value ?? 0
            if encryptedSize == 0 {
                logger.error("Encrypted file data is empty")
                throw NSError(domain: "Empty encrypted data", code: 6, userInfo: nil)
            }

            try aesPrivateKey.decrypt(from: filePath, to: filePath)
            let decryptedSize = (try FileManager.default.attributesOfItem(atPath: filePath.path)[.size] as? NSNumber)?.uint64Value ?? 0
            if decryptedSize == 0 {
                logger.error("Decrypted data is empty")
                throw NSError(domain: "Empty decrypted data", code: 7, userInfo: nil)
            }
        } catch {
            logger.error("File decryption failed")
            throw CustomError.cannotDecode
        }
    }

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
            .replacingOccurrences(of: "\n", with: "")
            .replacingOccurrences(of: "\r", with: "")
            .replacingOccurrences(of: " ", with: "")

        // Return first 20 characters of the base64-encoded key
        return String(cleanedKey.prefix(20))
    }
}
