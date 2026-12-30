import Foundation
import Security
import XCTest
@testable import CapacitorUpdaterPlugin

final class RsaContractTests: XCTestCase {
    private static let contract: [String: Any] = {
        do {
            let data = try Data(contentsOf: contractFileURL())
            let value = try JSONSerialization.jsonObject(with: data)
            guard let contract = value as? [String: Any] else {
                throw ContractError.invalidRoot
            }
            return contract
        } catch {
            XCTFail("Unable to load RSA contract fixture: \(error)")
            return [:]
        }
    }()

    private enum ContractError: Error {
        case missingFixture
        case invalidRoot
        case invalidCases(String)
        case invalidCase(String)
    }

    #if CAPGO_UPDATER_ENCRYPTION
    private struct SignedVector {
        let key: String
        let ciphertext: Data
        let plaintext: Data
    }
    #endif

    override class func setUp() {
        super.setUp()
        CryptoCipher.setLogger(Logger(withTag: "RsaContractTests", options: Logger.Options(level: .silent)))
    }

    private static func contractFileURL() throws -> URL {
        let fileManager = FileManager.default
        let roots = [
            URL(fileURLWithPath: fileManager.currentDirectoryPath),
            URL(fileURLWithPath: #filePath)
        ]

        for root in roots {
            var current = root
            while current.path != "/" {
                let candidate = current
                    .appendingPathComponent("native-contract-tests")
                    .appendingPathComponent("crypto-rsa.json")
                if fileManager.fileExists(atPath: candidate.path) {
                    return candidate
                }
                current.deleteLastPathComponent()
            }
        }
        throw ContractError.missingFixture
    }

    private func contractCases(_ key: String) throws -> [[String: Any]] {
        guard let cases = Self.contract[key] as? [[String: Any]] else {
            throw ContractError.invalidCases(key)
        }
        return cases
    }

    private func dictionary(_ source: [String: Any], _ key: String, id: String) throws -> [String: Any] {
        guard let value = source[key] as? [String: Any] else {
            throw ContractError.invalidCase("\(id).\(key)")
        }
        return value
    }

    private func string(_ source: [String: Any], _ key: String, id: String) throws -> String {
        guard let value = source[key] as? String else {
            throw ContractError.invalidCase("\(id).\(key)")
        }
        return value
    }

    #if CAPGO_UPDATER_ENCRYPTION
    private func bool(_ source: [String: Any], _ key: String, id: String) throws -> Bool {
        guard let value = source[key] as? Bool else {
            throw ContractError.invalidCase("\(id).\(key)")
        }
        return value
    }

    private func fixturePublicKey() throws -> String {
        if let key = Self.contract["publicKeyPem"] as? String {
            return key
        }
        throw ContractError.invalidRoot
    }

    private func hexToData(_ hex: String) -> Data? {
        var data = Data()
        var iterator = hex.makeIterator()
        while let char1 = iterator.next(), let char2 = iterator.next() {
            guard let byte = UInt8(String([char1, char2]), radix: 16) else {
                return nil
            }
            data.append(byte)
        }
        return data
    }

    private func dataToHex(_ data: Data) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    func testRsaPublicDecryptMatchesNativeContract() throws {
        let publicKey = try fixturePublicKey()
        guard let rsaPublicKey = RSAPublicKey.load(rsaPublicKey: publicKey) else {
            XCTFail("Fixture public key must load")
            return
        }

        for testCase in try contractCases("rsaPublicDecrypt") {
            let id = try string(testCase, "id", id: "rsaPublicDecrypt")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)
            let ciphertextHex = try string(input, "ciphertextHex", id: id)
            let expectedPlaintextHex = try string(expect, "plaintextHex", id: id)

            guard let ciphertext = hexToData(ciphertextHex) else {
                XCTFail("\(id): invalid ciphertext hex")
                continue
            }

            guard let decrypted = rsaPublicKey.decrypt(data: ciphertext) else {
                XCTFail("\(id): RSA public decrypt returned nil")
                continue
            }

            XCTAssertEqual(dataToHex(decrypted), expectedPlaintextHex, id)
        }
    }

    func testDecryptChecksumMatchesNativeContract() throws {
        let publicKey = try fixturePublicKey()

        for testCase in try contractCases("decryptChecksum") {
            let id = try string(testCase, "id", id: "decryptChecksum")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)
            let checksumHex = try string(input, "checksumHex", id: id)
            let expectedDecryptedHex = try string(expect, "decryptedHex", id: id)

            let expectedCiphertextHex = try string(expect, "ciphertextHex", id: id)

            let result = try CryptoCipher.decryptChecksum(checksum: checksumHex, publicKey: publicKey)
            XCTAssertEqual(result, expectedDecryptedHex, id)
            let signed = try CryptoCipher.decryptBundleChecksum(checksum: checksumHex, publicKey: publicKey)
            XCTAssertEqual(signed.plain, expectedDecryptedHex, id)
            XCTAssertEqual(signed.ciphertext, expectedCiphertextHex, id)
        }
    }

    func testDecryptChecksumInvalidMatchesNativeContract() throws {
        let publicKey = try fixturePublicKey()

        for testCase in try contractCases("decryptChecksumInvalid") {
            let id = try string(testCase, "id", id: "decryptChecksumInvalid")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)
            let checksumHex = try string(input, "checksumHex", id: id)
            let shouldThrow = try bool(expect, "throws", id: id)

            if shouldThrow {
                XCTAssertThrowsError(
                    try CryptoCipher.decryptChecksum(checksum: checksumHex, publicKey: publicKey),
                    id
                )
            } else {
                XCTAssertNoThrow(
                    try CryptoCipher.decryptChecksum(checksum: checksumHex, publicKey: publicKey),
                    id
                )
            }
        }
    }
    #endif

    func testCalcKeyIdMatchesNativeContract() throws {
        for testCase in try contractCases("calcKeyId") {
            let id = try string(testCase, "id", id: "calcKeyId")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)
            let publicKey = try string(input, "publicKeyPem", id: id)
            let expectedKeyId = try string(expect, "keyId", id: id)

            XCTAssertEqual(CryptoCipher.calcKeyId(publicKey: publicKey), expectedKeyId, id)
        }
    }

    #if CAPGO_UPDATER_ENCRYPTION
    func testRsaPublicKeyLoadMatchesNativeContract() throws {
        for testCase in try contractCases("rsaPublicKeyLoad") {
            let id = try string(testCase, "id", id: "rsaPublicKeyLoad")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)
            let publicKey = try string(input, "publicKeyPem", id: id)
            let shouldLoad = try bool(expect, "loads", id: id)

            let loaded = RSAPublicKey.load(rsaPublicKey: publicKey) != nil
            XCTAssertEqual(loaded, shouldLoad, id)
        }
    }

    private func signedVector() throws -> SignedVector {
        let testCase = try XCTUnwrap(contractCases("rsaPublicDecrypt").first)
        let input = try dictionary(testCase, "input", id: "signedVector")
        let expect = try dictionary(testCase, "expect", id: "signedVector")
        let ciphertext = try XCTUnwrap(hexToData(string(input, "ciphertextHex", id: "signedVector")))
        let plaintext = try XCTUnwrap(hexToData(string(expect, "plaintextHex", id: "signedVector")))
        return SignedVector(key: try fixturePublicKey(), ciphertext: ciphertext, plaintext: plaintext)
    }

    func testPublicDecryptRejectsModifiedAndWrongLengthSignatures() throws {
        let vector = try signedVector()
        let key = try XCTUnwrap(RSAPublicKey.load(rsaPublicKey: vector.key))
        XCTAssertNil(key.decrypt(data: Data()))
        XCTAssertNil(key.decrypt(data: Data(vector.ciphertext.dropLast())))
        XCTAssertNil(key.decrypt(data: vector.ciphertext + Data([0])))
        for index in vector.ciphertext.indices {
            var changed = vector.ciphertext
            changed[index] ^= 1
            XCTAssertNil(key.decrypt(data: changed), "Modified signature byte \(index)")
        }
    }

    func testTypeOnePaddingRequiresCompleteValidBlock() {
        let payload = [UInt8](repeating: 0xab, count: 32)
        let valid = Data([0, 1] + [UInt8](repeating: 0xff, count: 221) + [0] + payload)
        XCTAssertEqual(RSAPublicKey.unpadSignature(valid), Data(payload))

        // RFC 8017 permits a minimum of eight padding bytes.
        let longestPayload = Data(repeating: 0xab, count: 245)
        let minimumPadding = Data([0, 1] + [UInt8](repeating: 0xff, count: 8) + [0]) + longestPayload
        XCTAssertEqual(RSAPublicKey.unpadSignature(minimumPadding), longestPayload)
        let shortPadding = Data([0, 1] + [UInt8](repeating: 0xff, count: 7) + [0]) + Data(repeating: 0xab, count: 246)
        XCTAssertNil(RSAPublicKey.unpadSignature(shortPadding))

        for (index, replacement) in [(0, UInt8(1)), (1, UInt8(2)), (2, UInt8(0x7f))] {
            var malformed = valid
            malformed[index] = replacement
            XCTAssertNil(RSAPublicKey.unpadSignature(malformed))
        }
        XCTAssertNil(RSAPublicKey.unpadSignature(Data([0, 1] + [UInt8](repeating: 0xff, count: 254))))
        XCTAssertNil(RSAPublicKey.unpadSignature(Data([0, 1] + [UInt8](repeating: 0xff, count: 253) + [0])))
        XCTAssertNil(RSAPublicKey.unpadSignature(Data(valid.dropLast())))
        XCTAssertNil(RSAPublicKey.unpadSignature(valid + Data([0])))
    }

    func testKeyCacheHandlesInvalidKeysRotationAndConcurrentCallers() throws {
        let vector = try signedVector()
        let original = try XCTUnwrap(RSAPublicKey.load(rsaPublicKey: vector.key))
        XCTAssertEqual(original.decrypt(data: vector.ciphertext), vector.plaintext)
        XCTAssertNil(RSAPublicKey.load(rsaPublicKey: "not-a-public-key"))
        XCTAssertNil(RSAPublicKey.load(rsaPublicKey: "YWJj"))

        let attributes: [CFString: Any] = [kSecAttrKeyType: kSecAttrKeyTypeRSA, kSecAttrKeySizeInBits: 2048]
        let privateKey = try XCTUnwrap(SecKeyCreateRandomKey(attributes as CFDictionary, nil))
        let publicKey = try XCTUnwrap(SecKeyCopyPublicKey(privateKey))
        let encoded = try XCTUnwrap(SecKeyCopyExternalRepresentation(publicKey, nil)) as Data
        let otherPem = "-----BEGIN RSA PUBLIC KEY-----\n\(encoded.base64EncodedString())\n-----END RSA PUBLIC KEY-----"
        let other = try XCTUnwrap(RSAPublicKey.load(rsaPublicKey: otherPem))
        XCTAssertNil(other.decrypt(data: vector.ciphertext))
        XCTAssertEqual(original.decrypt(data: vector.ciphertext), vector.plaintext, "Imported instances retain their own key")

        DispatchQueue.concurrentPerform(iterations: 128) { index in
            let useOriginal = index.isMultiple(of: 2)
            let loaded = RSAPublicKey.load(rsaPublicKey: useOriginal ? vector.key : otherPem)
            XCTAssertNotNil(loaded)
            XCTAssertEqual(loaded?.decrypt(data: vector.ciphertext), useOriginal ? vector.plaintext : nil)
        }

        let escaped = vector.key.replacingOccurrences(of: "\n", with: "\\n")
        let reloaded = try XCTUnwrap(RSAPublicKey.load(rsaPublicKey: escaped))
        XCTAssertEqual(reloaded.decrypt(data: vector.ciphertext), vector.plaintext)
    }
    #endif
}

extension RsaContractTests {
    #if CAPGO_UPDATER_ENCRYPTION
    private struct ChecksumVector {
        let raw: String
        let plain: String
        let ciphertext: String
    }

    private func validFixtureSessionKey() throws -> String {
        let rsaCases = try contractCases("rsaPublicDecrypt")
        let sessionCase = try XCTUnwrap(rsaCases.first)
        let sessionInput = try dictionary(sessionCase, "input", id: "sessionKey")
        let sessionCipherHex = try string(sessionInput, "ciphertextHex", id: "sessionKey")
        let sessionCipherBytes = try XCTUnwrap(hexToData(sessionCipherHex))
        return "\(Data(repeating: 0x01, count: 16).base64EncodedString()):\(sessionCipherBytes.base64EncodedString())"
    }

    private func validFixtureChecksums() throws -> [ChecksumVector] {
        try contractCases("decryptChecksum").map { testCase in
            let id = try string(testCase, "id", id: "decryptChecksum")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)
            return ChecksumVector(
                raw: try string(input, "checksumHex", id: id),
                plain: try string(expect, "decryptedHex", id: id),
                ciphertext: try string(expect, "ciphertextHex", id: id)
            )
        }
    }

    func testDecryptBundleChecksumsParitySmallAndLargeManifests() throws {
        let publicKey = try fixturePublicKey()
        let vectors = try validFixtureChecksums()
        XCTAssertFalse(vectors.isEmpty)

        for count in [0, 1, 20, 31, 32, 128] {
            var raw: [String] = []
            var expectedPlain: [String] = []
            var expectedCipher: [String] = []
            raw.reserveCapacity(count)
            expectedPlain.reserveCapacity(count)
            expectedCipher.reserveCapacity(count)
            for index in 0..<count {
                let vector = vectors[index % vectors.count]
                raw.append(vector.raw)
                expectedPlain.append(vector.plain)
                expectedCipher.append(vector.ciphertext)
            }

            let batch = try CryptoCipher.decryptBundleChecksums(checksums: raw, publicKey: publicKey)
            XCTAssertEqual(batch.count, count)
            for index in 0..<count {
                XCTAssertEqual(batch[index].plain, expectedPlain[index])
                XCTAssertEqual(batch[index].ciphertext, expectedCipher[index])
            }

            // Plaintext passthrough when publicKey is empty.
            let plain = try CryptoCipher.decryptBundleChecksums(checksums: expectedPlain, publicKey: "")
            XCTAssertEqual(plain.count, count)
            for index in 0..<count {
                XCTAssertEqual(plain[index].plain, expectedPlain[index])
                XCTAssertNil(plain[index].ciphertext)
            }
        }
    }

    func testDecryptBundleChecksumsRejectsInvalidEntryAtStartMiddleEnd() throws {
        let publicKey = try fixturePublicKey()
        let vector = try XCTUnwrap(validFixtureChecksums().first)
        let count = 96
        let valid = Array(repeating: vector.raw, count: count)

        for badIndex in [0, count / 2, count - 1] {
            var modified = valid
            if badIndex == 0 {
                modified[badIndex] = "not-valid-hex!"
            } else if badIndex == count / 2 {
                modified[badIndex] = String(repeating: "a", count: 64)
            } else {
                let first = modified[badIndex].first == "0" ? "1" : "0"
                modified[badIndex] = first + String(modified[badIndex].dropFirst())
            }
            XCTAssertThrowsError(
                try CryptoCipher.decryptBundleChecksums(checksums: modified, publicKey: publicKey),
                "Invalid entry at \(badIndex) must throw"
            )
        }
    }

    func testDecryptBundleChecksumsLenientHandlesMixedValidEmptyAndTampered() throws {
        let publicKey = try fixturePublicKey()
        let vector = try XCTUnwrap(validFixtureChecksums().first)
        let count = 64
        var mixed: [String?] = []
        mixed.reserveCapacity(count)
        for index in 0..<count {
            if index == 0 || index == 10 {
                mixed.append("")
            } else if index == 17 {
                mixed.append(nil)
            } else if index == 33 {
                mixed.append("not-hex")
            } else if index == 55 {
                mixed.append(String(repeating: "ab", count: 32))
            } else {
                mixed.append(vector.raw)
            }
        }

        let results = CryptoCipher.decryptBundleChecksumsLenient(checksums: mixed, publicKey: publicKey)
        XCTAssertEqual(results.count, count)
        for index in 0..<count {
            if index == 0 || index == 10 || index == 17 {
                XCTAssertNil(results[index], "Empty/nil slot \(index)")
            } else if index == 33 || index == 55 {
                guard case .failure? = results[index] else {
                    return XCTFail("Expected failure at slot \(index)")
                }
            } else {
                guard case .success(let signed)? = results[index] else {
                    return XCTFail("Expected success at slot \(index)")
                }
                XCTAssertEqual(signed.plain, vector.plain)
                XCTAssertEqual(signed.ciphertext, vector.ciphertext)
            }
        }
    }

    private final class CapturingManifestCapgoUpdater: CapgoUpdater {
        var receivedManifest: [ManifestEntry] = []

        override func sendStats(action _: String, versionName _: String? = nil, oldVersionName _: String? = "") {}

        override func downloadManifestWithTransferHook(
            manifest: [ManifestEntry],
            version: String,
            sessionKey: String,
            link: String?,
            comment: String?,
            beforeTransfer _: (() throws -> Void)?
        ) throws -> BundleInfo {
            receivedManifest = manifest
            // Abort right after manifest entry preparation and checksum validation (before any file transfer).
            return try super.downloadManifestWithTransferHook(
                manifest: manifest,
                version: version,
                sessionKey: sessionKey,
                link: link,
                comment: comment,
                beforeTransfer: {
                    throw NSError(domain: "StopBeforeTransfer", code: 42)
                }
            )
        }
    }

    private final class TestPluginForManifestDecrypt: CapacitorUpdaterPlugin {
        override init() {
            super.init()
            useQuietTestLogger()
        }
    }

    func testValidateAndDownloadManifestDecryptsEncryptedChecksumsOnlyOnce() throws {
        let publicKey = try fixturePublicKey()
        let vector = try XCTUnwrap(validFixtureChecksums().first)
        let sessionKey = try validFixtureSessionKey()

        let updater = CapturingManifestCapgoUpdater()
        updater.setLogger(Logger(withTag: "RsaContractTests", options: Logger.Options(level: .silent)))
        updater.setPublicKey(publicKey)
        defer { updater.shutdown() }

        let plugin = TestPluginForManifestDecrypt()
        plugin.implementation = updater

        let count = 64
        let manifest: [ManifestEntry] = (0..<count).map { index in
            ManifestEntry(
                file_name: "assets/file-\(index).js",
                file_hash: vector.raw,
                download_url: "https://example.com/assets/file-\(index).js"
            )
        }

        let lock = NSLock()
        var rsaDecryptCalls = 0
        CryptoCipher.onRsaChecksumDecryptForTesting = {
            lock.lock()
            rsaDecryptCalls += 1
            lock.unlock()
        }
        defer { CryptoCipher.onRsaChecksumDecryptForTesting = nil }

        XCTAssertThrowsError(
            try plugin.downloadBundleForTesting(
                urlString: "",
                version: "9.9.9-dedup-test",
                sessionKey: sessionKey,
                checksum: "",
                manifestEntries: manifest
            )
        ) { error in
            XCTAssertEqual((error as NSError).domain, "StopBeforeTransfer")
            XCTAssertEqual((error as NSError).code, 42)
        }

        // validateAndBuildDownloadDescriptor decrypted all 64 entries once and passed them into downloadManifest;
        // downloadManifestWithTransferHook must perform 0 additional RSA decryptions.
        XCTAssertEqual(updater.receivedManifest.count, count)
        XCTAssertEqual(rsaDecryptCalls, count, "Expected 1x RSA decryption per entry (no duplicate pass)")

        // Predecrypted checksums missing a ciphertext digest must NOT be trusted.
        let missingCiphertextSpoofed = ManifestEntry(
            file_name: "assets/spoofed.js",
            file_hash: "not-encrypted",
            download_url: "https://example.com/assets/spoofed.js",
            predecryptedChecksum: CryptoCipher.BundleChecksum(plain: vector.plain, ciphertext: nil),
            predecryptedForPublicKey: publicKey
        )
        XCTAssertThrowsError(
            try updater.downloadManifest(manifest: [missingCiphertextSpoofed], version: "9.9.9-spoofed", sessionKey: sessionKey)
        ) { error in
            XCTAssertNotEqual(
                (error as NSError).domain,
                "StopBeforeTransfer",
                "Missing ciphertext predecrypted checksum must fail validation before transfer"
            )
        }

        // Predecrypted checksums bound to a different publicKey must NOT be trusted, even with a non-nil ciphertext digest.
        let wrongKeySpoofed = ManifestEntry(
            file_name: "assets/wrong-key-spoofed.js",
            file_hash: "not-encrypted",
            download_url: "https://example.com/assets/wrong-key-spoofed.js",
            predecryptedChecksum: CryptoCipher.BundleChecksum(plain: vector.plain, ciphertext: vector.ciphertext),
            predecryptedForPublicKey: publicKey + "\n"
        )
        XCTAssertThrowsError(
            try updater.downloadManifest(manifest: [wrongKeySpoofed], version: "9.9.9-wrong-key", sessionKey: sessionKey)
        ) { error in
            XCTAssertNotEqual(
                (error as NSError).domain,
                "StopBeforeTransfer",
                "Wrong-key predecrypted checksum must fail validation before transfer"
            )
        }

        // Entry with both a bad checksum and a bad path must report the checksum error (matching serial order).
        let badChecksumAndBadPath = ManifestEntry(
            file_name: "../escape.js",
            file_hash: "not-valid-hex!",
            download_url: "https://example.com/escape.js"
        )
        XCTAssertThrowsError(
            try plugin.downloadBundleForTesting(
                urlString: "",
                version: "9.9.9-order-test",
                sessionKey: sessionKey,
                checksum: "",
                manifestEntries: [badChecksumAndBadPath]
            )
        ) { error in
            XCTAssertNotEqual((error as NSError).domain, "ManifestEntryError")
            XCTAssertNotEqual((error as NSError).domain, "StopBeforeTransfer")
            XCTAssertTrue(
                error.localizedDescription.localizedCaseInsensitiveContains("hex")
                    || error.localizedDescription.localizedCaseInsensitiveContains("checksum")
                    || error.localizedDescription.localizedCaseInsensitiveContains("decrypt"),
                "Expected checksum error before path error, got: \(error.localizedDescription)"
            )
        }
    }

    func testGetMissingBundleFilesEncryptedManifestParallel() throws {
        let publicKey = try fixturePublicKey()
        let vector = try XCTUnwrap(validFixtureChecksums().first)
        let sessionKey = try validFixtureSessionKey()

        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "RsaContractTests", options: Logger.Options(level: .silent)))
        updater.setPublicKey(publicKey)
        defer { updater.shutdown() }

        let count = 64
        let manifest: [ManifestEntry] = (0..<count).map { index in
            ManifestEntry(
                file_name: "assets/missing-\(index).js",
                file_hash: index == 40 ? "not-hex" : vector.raw,
                download_url: "https://example.com/assets/missing-\(index).js"
            )
        }

        let lock = NSLock()
        var rsaDecryptCalls = 0
        CryptoCipher.onRsaChecksumDecryptForTesting = {
            lock.lock()
            rsaDecryptCalls += 1
            lock.unlock()
        }
        defer { CryptoCipher.onRsaChecksumDecryptForTesting = nil }

        // Invalid sessionKey fails closed without doing any RSA work.
        let missingWithoutSession = updater.getMissingBundleFiles(manifest: manifest, sessionKey: "")
        XCTAssertEqual(missingWithoutSession.count, count)
        XCTAssertEqual(rsaDecryptCalls, 0)

        // Valid sessionKey decrypts valid entries once in parallel (63 RSA ops, slot 40 fails hex check before RSA).
        let missingWithSession = updater.getMissingBundleFiles(manifest: manifest, sessionKey: sessionKey)
        XCTAssertEqual(missingWithSession.count, count)
        XCTAssertEqual(rsaDecryptCalls, count - 1)
    }
    #else
    func testDecryptBundleChecksumsFailsClosedWhenEncryptionStripped() throws {
        let nonEmptyKey = "-----BEGIN RSA PUBLIC KEY-----\nTEST\n-----END RSA PUBLIC KEY-----"
        let plain = try CryptoCipher.decryptBundleChecksums(checksums: ["abc", "def"], publicKey: "")
        XCTAssertEqual(plain.map(\.plain), ["abc", "def"])
        XCTAssertTrue(plain.allSatisfy { $0.ciphertext == nil })

        XCTAssertThrowsError(try CryptoCipher.decryptBundleChecksums(checksums: ["abc"], publicKey: nonEmptyKey))

        let lenient = CryptoCipher.decryptBundleChecksumsLenient(checksums: ["abc", "", nil], publicKey: nonEmptyKey)
        XCTAssertEqual(lenient.count, 3)
        guard case .failure? = lenient[0] else {
            return XCTFail("Expected failure for encrypted entry when encryption is stripped")
        }
        XCTAssertNil(lenient[1])
        XCTAssertNil(lenient[2])
    }
    #endif
}
