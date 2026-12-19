/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation
import CryptoKit

public struct CryptoCipher {
    private static var logger: Logger?
    private static let fallbackLogger = Logger(
        withTag: "CryptoCipher",
        options: Logger.Options(level: .silent)
    )

    public static func setLogger(_ logger: Logger) {
        self.logger = logger
    }

    private static func resolvedLogger() -> Logger {
        logger ?? fallbackLogger
    }

    private static func logInfo(_ message: String) {
        logger?.info(message)
    }

    private static func logError(_ message: String) {
        logger?.error(message)
    }

    private static func logDebug(_ message: String) {
        logger?.debug(message)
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

    public static func decryptChecksum(checksum: String, publicKey: String) throws -> String {
        if publicKey.isEmpty {
            logInfo("No encryption set (public key) ignored")
            return checksum
        }
        do {
            // Determine if input is hex or base64 encoded
            // Hex strings only contain 0-9 and a-f, while base64 contains other characters
            let checksumBytes: Data
            let detectedFormat: String
            if isHexString(checksum) {
                // Hex encoded (new format from CLI for plugin versions >= 5.30.0, 6.30.0, 7.30.0)
                guard let hexData = hexStringToData(checksum) else {
                    logError("Cannot decode checksum as hex")
                    logDebug("Checksum value: \(checksum)")
                    throw CustomError.cannotDecode
                }
                checksumBytes = hexData
                detectedFormat = "hex"
            } else {
                // TODO: remove backwards compatibility
                // Base64 encoded (old format for backwards compatibility)
                guard let base64Data = Data(base64Encoded: checksum) else {
                    logError("Cannot decode checksum as base64")
                    logDebug("Checksum value: \(checksum)")
                    throw CustomError.cannotDecode
                }
                checksumBytes = base64Data
                detectedFormat = "base64"
            }
            // swiftlint:disable:next line_length
            logDebug("Received checksum format: \(detectedFormat) (length: \(checksum.count) chars, \(checksumBytes.count) bytes)")

            if checksumBytes.isEmpty {
                logError("Decoded checksum is empty")
                throw CustomError.cannotDecode
            }

            // RSA-2048 encrypted data must be exactly 256 bytes
            // If the checksum is not 256 bytes, the bundle was not encrypted properly
            if checksumBytes.count != 256 {
                // swiftlint:disable:next line_length
                logError("Checksum is not RSA encrypted (size: \(checksumBytes.count) bytes, expected 256 for RSA-2048). Bundle must be uploaded with encryption when public key is configured.")
                throw CustomError.cannotDecode
            }

            guard let rsaPublicKey = RSAPublicKey.load(rsaPublicKey: publicKey) else {
                logError("The public key is not a valid RSA Public key")
                throw CustomError.cannotDecode
            }

            guard let decryptedChecksum = rsaPublicKey.decrypt(data: checksumBytes) else {
                logError("decryptChecksum fail")
                throw NSError(domain: "Failed to decrypt session key data", code: 2, userInfo: nil)
            }

            // Return as hex string to match calcChecksum output format
            let result = decryptedChecksum.map { String(format: "%02x", $0) }.joined()

            // Detect checksum algorithm based on length
            let detectedAlgorithm: String
            if decryptedChecksum.count == 32 {
                detectedAlgorithm = "SHA-256"
            } else if decryptedChecksum.count == 4 {
                detectedAlgorithm = "CRC32 (deprecated)"
                logError("CRC32 checksum detected - deprecated algorithm")
            } else {
                detectedAlgorithm = "unknown (\(decryptedChecksum.count) bytes)"
                logError("Unknown checksum algorithm detected")
                logDebug("Byte count: \(decryptedChecksum.count), Expected: 32 (SHA-256)")
            }
            // swiftlint:disable:next line_length
            logDebug("Decrypted checksum: \(detectedAlgorithm) hex format (length: \(result.count) chars, \(decryptedChecksum.count) bytes)")
            return result
        } catch {
            logError("Checksum decryption failed")
            logDebug("Error: \(error.localizedDescription)")
            throw CustomError.cannotDecode
        }
    }

    /// Detect checksum algorithm based on hex string length.
    /// SHA-256 = 64 hex chars (32 bytes)
    /// CRC32 = 8 hex chars (4 bytes)
    public static func detectChecksumAlgorithm(_ hexChecksum: String) -> String {
        if hexChecksum.isEmpty {
            return "empty"
        }
        let len = hexChecksum.count
        if len == 64 {
            return "SHA-256"
        } else if len == 8 {
            return "CRC32 (deprecated)"
        } else {
            return "unknown (\(len) hex chars)"
        }
    }

    /// Log checksum info and warn if deprecated algorithm detected.
    public static func logChecksumInfo(label: String, hexChecksum: String) {
        let algorithm = detectChecksumAlgorithm(hexChecksum)
        logDebug("\(label): \(algorithm) hex format (length: \(hexChecksum.count) chars)")
        if algorithm.contains("CRC32") {
            logError("CRC32 checksum detected - deprecated algorithm")
        } else if algorithm.contains("unknown") {
            logError("Unknown checksum algorithm detected")
            logDebug("Char count: \(hexChecksum.count), Expected: 64 (SHA-256)")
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
            logError("Cannot calculate checksum")
            logDebug("Path: \(filePath.path), Error: \(error)")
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

    public static func decryptFile(filePath: URL, publicKey: String, sessionKey: String, version: String) throws {
        if publicKey.isEmpty || !isValidSessionKey(sessionKey) {
            logInfo("Encryption not set, no public key or session, ignored")
            return
        }
        try DecryptionSession(publicKey: publicKey, sessionKey: sessionKey).decryptFile(filePath: filePath)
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

        func decryptFile(filePath: URL) throws {
            guard isEncrypted else {
                CryptoCipher.logInfo("Encryption not set, no public key or session, ignored")
                return
            }
            try CryptoCipher.decryptPreparedFile(filePath: filePath, aesPrivateKey: key())
        }
    }

    private static func prepareDecryptionKey(publicKey: String, sessionKey: String) throws -> AES128Key {
        guard isValidSessionKey(sessionKey) else { throw CustomError.cannotDecode }
        // The bundle is encrypted from here on: an unusable key must fail, never leave it encrypted.
        if !publicKey.hasPrefix("-----BEGIN RSA PUBLIC KEY-----") {
            logError("The public key is not a valid RSA Public key")
            throw CustomError.cannotDecode
        }

        do {
            guard let rsaPublicKey = RSAPublicKey.load(rsaPublicKey: publicKey) else {
                logError("The public key is not a valid RSA Public key")
                throw CustomError.cannotDecode
            }

            let sessionKeyComponents = sessionKey.components(separatedBy: ":")
            let ivBase64 = sessionKeyComponents[0]
            let encryptedKeyBase64 = sessionKeyComponents[1]

            guard let ivData = Data(base64Encoded: ivBase64) else {
                logError("Cannot decode sessionKey IV")
                logDebug("IV value: \(ivBase64)")
                throw CustomError.cannotDecode
            }

            if ivData.count != 16 {
                logError("IV data has invalid length")
                logDebug("Length: \(ivData.count), Expected: 16")
                throw CustomError.cannotDecode
            }

            guard let sessionKeyDataEncrypted = Data(base64Encoded: encryptedKeyBase64) else {
                logError("Cannot decode sessionKey data")
                logDebug("Key value: \(encryptedKeyBase64)")
                throw NSError(domain: "Invalid session key data", code: 1, userInfo: nil)
            }

            guard let sessionKeyDataDecrypted = rsaPublicKey.decrypt(data: sessionKeyDataEncrypted) else {
                logError("Failed to decrypt session key data")
                throw NSError(domain: "Failed to decrypt session key data", code: 2, userInfo: nil)
            }

            if sessionKeyDataDecrypted.count != 16 {
                logError("Decrypted session key has invalid length")
                logDebug("Length: \(sessionKeyDataDecrypted.count), Expected: 16")
                throw NSError(domain: "Invalid decrypted session key", code: 5, userInfo: nil)
            }

            return AES128Key(iv: ivData, aes128Key: sessionKeyDataDecrypted, logger: resolvedLogger())
        } catch {
            logError("File decryption failed")
            throw CustomError.cannotDecode
        }
    }

    private static func decryptPreparedFile(filePath: URL, aesPrivateKey: AES128Key) throws {
        do {
            let encryptedSize = (try FileManager.default.attributesOfItem(atPath: filePath.path)[.size] as? NSNumber)?.uint64Value ?? 0
            if encryptedSize == 0 {
                logError("Encrypted file data is empty")
                throw NSError(domain: "Empty encrypted data", code: 6, userInfo: nil)
            }

            try aesPrivateKey.decrypt(from: filePath, to: filePath)
            let decryptedSize = (try FileManager.default.attributesOfItem(atPath: filePath.path)[.size] as? NSNumber)?.uint64Value ?? 0
            if decryptedSize == 0 {
                logError("Decrypted data is empty")
                throw NSError(domain: "Empty decrypted data", code: 7, userInfo: nil)
            }
        } catch {
            logError("File decryption failed")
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
