import CommonCrypto
import CryptoKit
import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

/// Regression tests for the bundle install gates: checksum before extraction, zip symlinks, strict AES.
final class BundleHardeningTests: XCTestCase {
    private var root = URL(fileURLWithPath: NSTemporaryDirectory())
    private let libraryDir = FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask).first!

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-hardening-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        // Zip downloads are staged in Documents, which a fresh simulator without a host app may not have yet.
        if let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first {
            try FileManager.default.createDirectory(at: documents, withIntermediateDirectories: true)
        }
        CryptoCipher.setLogger(Logger(withTag: "hardening-tests", options: Logger.Options(level: .silent)))
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: root)
    }

    // MARK: - Checksum before extraction

    /// Serves `payload` for every download and records whether extraction ran.
    private final class LocalDownloadCapgoUpdater: CapgoUpdater {
        var payload = Data()
        var downloadRequests = 0
        var extractionCalls = 0
        var sentStatsActions: [String] = []
        var freeDiskSpaceOverride: Int64?

        override func availableDiskSpaceBytes(for path: String) throws -> Int64? {
            if let freeDiskSpaceOverride {
                return freeDiskSpaceOverride
            }
            return try super.availableDiskSpaceBytes(for: path)
        }

        override func sendStats(action: String, versionName _: String? = nil, oldVersionName _: String? = "") {
            sentStatsActions.append(action)
        }

        override func sendStats(action: String, versionName _: String?, oldVersionName _: String?, metadata _: [String: String]) {
            sentStatsActions.append(action)
        }

        override func performDownloadRequest(
            _ request: URLRequest,
            label _: String,
            resumeData _: Data? = nil,
            onProgress _: ((Int64, Int64) -> Void)? = nil
        ) -> DownloadRequestResult {
            downloadRequests += 1
            let fileURL = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-hardening-\(UUID().uuidString).zip")
            do {
                try payload.write(to: fileURL)
            } catch {
                return DownloadRequestResult(fileURL: nil, response: nil, error: error, timedOut: false)
            }
            let response = HTTPURLResponse(url: request.url ?? fileURL, statusCode: 200, httpVersion: "HTTP/1.1", headerFields: nil)
            return DownloadRequestResult(fileURL: fileURL, response: response, error: nil, timedOut: false)
        }

        override func saveDownloaded(sourceZip: URL, id: String, base: URL, notify: Bool, bufferSize: Int = CryptoCipher.ioBufferBytes()) throws {
            extractionCalls += 1
            try super.saveDownloaded(sourceZip: sourceZip, id: id, base: base, notify: notify, bufferSize: bufferSize)
        }
    }

    private func makeDownloadUpdater(payload: Data) -> LocalDownloadCapgoUpdater {
        let updater = LocalDownloadCapgoUpdater()
        updater.setLogger(Logger(withTag: "hardening-tests", options: Logger.Options(level: .silent)))
        // Payloads are served from file:// URLs.
        updater.httpsOnly = false
        updater.payload = payload
        return updater
    }

    private func bundleZipData() throws -> Data {
        var writer = TestZipWriter()
        writer.addFile("index.html", Data("<html>hardening</html>".utf8))
        return writer.build()
    }

    private func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    private func bundleDirectory(_ id: String) -> URL {
        libraryDir.appendingPathComponent("NoCloud/ionic_built_snapshots").appendingPathComponent(id)
    }

    func testDownloadRejectsChecksumMismatchBeforeExtraction() throws {
        let updater = makeDownloadUpdater(payload: try bundleZipData())
        defer { updater.shutdown() }
        // Never fetched: LocalDownloadCapgoUpdater serves the payload.
        let url = root.appendingPathComponent("update.zip")

        XCTAssertThrowsError(
            try updater.downloadVerified(url: url, version: "9.9.9-mismatch", sessionKey: "", expectedChecksum: String(repeating: "a", count: 64))
        ) { error in
            XCTAssertEqual(error as? ObjectSavableError, .checksum)
        }
        XCTAssertEqual(updater.downloadRequests, 1)
        XCTAssertEqual(updater.extractionCalls, 0, "an archive that fails verification must never be extracted")
        XCTAssertTrue(updater.sentStatsActions.contains("checksum_fail"))
        XCTAssertNil(updater.getBundleInfoByVersionName(version: "9.9.9-mismatch"), "the rejected bundle is dropped so it can be downloaded again")
        let leftovers = try FileManager.default.contentsOfDirectory(atPath: libraryDir.path).filter { $0.hasPrefix("capgo_unzip_") }
        XCTAssertTrue(leftovers.isEmpty)
    }

    func testDownloadExtractsWhenChecksumMatches() throws {
        let zip = try bundleZipData()
        let updater = makeDownloadUpdater(payload: zip)
        defer { updater.shutdown() }
        // Never fetched: LocalDownloadCapgoUpdater serves the payload.
        let url = root.appendingPathComponent("update.zip")

        let bundle = try updater.downloadVerified(url: url, version: "9.9.9-match", sessionKey: "", expectedChecksum: sha256Hex(zip))
        defer { _ = updater.delete(id: bundle.getId()) }

        XCTAssertEqual(updater.extractionCalls, 1)
        XCTAssertEqual(bundle.getChecksum(), sha256Hex(zip))
        XCTAssertFalse(updater.sentStatsActions.contains("checksum_fail"))
        XCTAssertTrue(FileManager.default.fileExists(atPath: bundleDirectory(bundle.getId()).appendingPathComponent("index.html").path))
    }

    func testDownloadRequiresChecksumWhenExpectedChecksumIsEmpty() throws {
        // The shake menu passes the update response checksum; an empty one must stop before any download.
        let updater = makeDownloadUpdater(payload: try bundleZipData())
        defer { updater.shutdown() }
        // Never fetched: LocalDownloadCapgoUpdater serves the payload.
        let url = root.appendingPathComponent("update.zip")

        XCTAssertThrowsError(try updater.downloadVerified(url: url, version: "9.9.9-empty", sessionKey: "", expectedChecksum: ""))
        XCTAssertEqual(updater.downloadRequests, 0)
        XCTAssertEqual(updater.extractionCalls, 0)
        XCTAssertTrue(updater.sentStatsActions.contains("checksum_required"))
    }

    // MARK: - Zip symlinks

    private func makeUpdater() -> CapgoUpdater {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "hardening-tests", options: Logger.Options(level: .silent)))
        return updater
    }

    func testSaveDownloadedRejectsSymlinkChainEscape() throws {
        // m -> "." is harmless alone, but "l -> m/.." normalizes to the folder while physically pointing at its parent.
        let escapeName = "capgo-escape-\(UUID().uuidString)"
        var writer = TestZipWriter()
        writer.addFile("index.html", Data("<html></html>".utf8))
        writer.addSymlink("m", target: ".")
        writer.addSymlink("l", target: "m/..")
        writer.addFile("l/\(escapeName)", Data("owned".utf8))
        let zipURL = root.appendingPathComponent("chain.zip")
        try writer.write(to: zipURL)
        let base = root.appendingPathComponent("bundles")

        XCTAssertThrowsError(try makeUpdater().saveDownloaded(sourceZip: zipURL, id: "evil", base: base, notify: false))

        XCTAssertFalse(FileManager.default.fileExists(atPath: libraryDir.appendingPathComponent(escapeName).path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: base.appendingPathComponent("evil").path))
        let leftovers = try FileManager.default.contentsOfDirectory(atPath: libraryDir.path).filter { $0.hasPrefix("capgo_unzip_") }
        XCTAssertTrue(leftovers.isEmpty, "the temp unzip folder is removed on failure")
    }

    func testSaveDownloadedRejectsSymlinkTargetsWithParentSegmentsOrAbsolutePaths() throws {
        let targets = ["../index.html", "a/../b", "..", "/", "/tmp", "//etc"]
        for (index, target) in targets.enumerated() {
            var writer = TestZipWriter()
            writer.addFile("index.html", Data("<html></html>".utf8))
            writer.addSymlink("assets/link", target: target)
            let zipURL = root.appendingPathComponent("target-\(index).zip")
            try writer.write(to: zipURL)
            let base = root.appendingPathComponent("target-bundles-\(index)")
            XCTAssertThrowsError(
                try makeUpdater().saveDownloaded(sourceZip: zipURL, id: "evil", base: base, notify: false),
                "symlink target \(target) must be rejected"
            )
            XCTAssertFalse(FileManager.default.fileExists(atPath: base.appendingPathComponent("evil").path))
        }
    }

    func testSaveDownloadedKeepsSafeRelativeSymlinks() throws {
        var writer = TestZipWriter()
        writer.addFile("index.html", Data("<html></html>".utf8))
        writer.addSymlink("m", target: ".")
        writer.addFile("assets/app.js", Data("app".utf8))
        writer.addSymlink("alias", target: "assets/app.js")
        let zipURL = root.appendingPathComponent("safe.zip")
        try writer.write(to: zipURL)
        let base = root.appendingPathComponent("safe-bundles")

        try makeUpdater().saveDownloaded(sourceZip: zipURL, id: "ok", base: base, notify: false)

        let bundle = base.appendingPathComponent("ok")
        XCTAssertEqual(try FileManager.default.destinationOfSymbolicLink(atPath: bundle.appendingPathComponent("alias").path), "assets/app.js")
        XCTAssertEqual(try Data(contentsOf: bundle.appendingPathComponent("alias")), Data("app".utf8))
    }

    func testPhysicalContainmentCheckFollowsSymlinks() throws {
        let inside = root.appendingPathComponent("inside")
        try FileManager.default.createDirectory(at: inside, withIntermediateDirectories: true)
        try FileManager.default.createSymbolicLink(atPath: inside.appendingPathComponent("up").path, withDestinationPath: "..")

        XCTAssertNoThrow(try CapgoUpdater.assertPhysicallyInsideDirectory(inside.appendingPathComponent("a/b"), root: inside))
        XCTAssertThrowsError(try CapgoUpdater.assertPhysicallyInsideDirectory(inside.appendingPathComponent("up/x"), root: inside))
        XCTAssertThrowsError(try CapgoUpdater.assertPhysicallyInsideDirectory(inside.appendingPathComponent("up"), root: inside))
    }

    #if CAPGO_UPDATER_ENCRYPTION
    // MARK: - AES strictness

    private let key = Data((0..<16).map { UInt8($0 * 7 & 0xff) })
    private let iv = Data((0..<16).map { UInt8($0 + 3) })

    private var aesKey: AES128Key {
        AES128Key(iv: iv, aes128Key: key, logger: Logger(withTag: "hardening-tests", options: Logger.Options(level: .silent)))
    }

    /// Reference AES-128-CBC decryption without any padding handling.
    private func rawCbcDecrypt(_ ciphertext: Data, iv chainingValue: Data) -> Data {
        let reference = AES128Key(iv: chainingValue, aes128Key: key, logger: Logger(withTag: "hardening-tests", options: Logger.Options(level: .silent)))
        guard let plain = reference.decryptBlocks(ciphertext) else {
            XCTFail("reference AES decryption failed")
            return Data()
        }
        return plain
    }

    /// Builds a `blocks`-long CBC ciphertext whose last block decrypts to `lastPlainBlock`, by choosing the
    /// previous ciphertext block (CBC: P[n] = D(C[n]) xor C[n-1]). No encryption is involved.
    private func makeCiphertext(blocks: Int, lastPlainBlock: [UInt8]) -> Data {
        precondition(blocks >= 2 && lastPlainBlock.count == kCCBlockSizeAES128)
        let blockSize = kCCBlockSizeAES128
        var bytes = (0..<(blocks * blockSize)).map { UInt8(($0 * 37 + 11) & 0xff) }
        let lastBlock = Data(bytes.suffix(blockSize))
        let decryptedLast = [UInt8](rawCbcDecrypt(lastBlock, iv: Data(count: blockSize)))
        for index in 0..<blockSize {
            bytes[(blocks - 2) * blockSize + index] = decryptedLast[index] ^ lastPlainBlock[index]
        }
        return Data(bytes)
    }

    private func block(filler: UInt8 = 0x41, tail: [UInt8]) -> [UInt8] {
        [UInt8](repeating: filler, count: kCCBlockSizeAES128 - tail.count) + tail
    }

    func testAesFileDecryptionRoundTripsAcrossChunks() throws {
        // Larger than two I/O buffers so the held-back padding block crosses chunk boundaries.
        let blocks = (CryptoCipher.ioBufferBytes() * 2) / kCCBlockSizeAES128 + 3
        let ciphertext = makeCiphertext(blocks: blocks, lastPlainBlock: block(tail: [UInt8](repeating: 5, count: 5)))
        let expected = rawCbcDecrypt(ciphertext, iv: iv).dropLast(5)
        let file = root.appendingPathComponent("round-trip.bin")
        try ciphertext.write(to: file)

        let checksum = CryptoCipher.RunningChecksum()
        try aesKey.decrypt(from: file, to: file, checksum: checksum)
        XCTAssertEqual(checksum.hex(), CryptoCipher.calcChecksum(filePath: file))

        XCTAssertEqual(try Data(contentsOf: file), Data(expected))
        let fullPadding = makeCiphertext(blocks: 2, lastPlainBlock: [UInt8](repeating: 16, count: 16))
        XCTAssertEqual(aesKey.decrypt(data: fullPadding), rawCbcDecrypt(fullPadding, iv: iv).prefix(16))
    }

    func testAesFileDecryptionRejectsCorruptedCiphertext() throws {
        let valid = makeCiphertext(blocks: 2, lastPlainBlock: block(tail: [3, 3, 3]))
        let cases: [(String, Data)] = [
            ("bad padding", makeCiphertext(blocks: 2, lastPlainBlock: block(tail: [1, 4, 4, 4]))),
            ("zero padding", makeCiphertext(blocks: 2, lastPlainBlock: block(tail: [0]))),
            ("padding > block", makeCiphertext(blocks: 2, lastPlainBlock: block(tail: [17]))),
            ("not block aligned", valid + Data([1, 2, 3])),
            ("truncated", valid.prefix(10))
        ]
        XCTAssertNotNil(aesKey.decrypt(data: valid), "the reference ciphertext is valid")
        for (name, ciphertext) in cases {
            let file = root.appendingPathComponent("corrupt-\(UUID().uuidString).bin")
            try ciphertext.write(to: file)
            XCTAssertThrowsError(try aesKey.decrypt(from: file, to: file), name)
            XCTAssertEqual(try Data(contentsOf: file), ciphertext, "\(name): the source is left untouched")
            XCTAssertNil(aesKey.decrypt(data: ciphertext), name)
        }
    }

    func testDecryptFileFailsWhenPublicKeyIsUnusable() throws {
        let file = root.appendingPathComponent("encrypted.bin")
        let ciphertext = makeCiphertext(blocks: 2, lastPlainBlock: block(tail: [1]))
        try ciphertext.write(to: file)

        XCTAssertThrowsError(
            try CryptoCipher.decryptFile(
                filePath: file,
                publicKey: "not-a-public-key",
                sessionKey: "aXY=:c2Vzc2lvbg==",
                version: "1.0.0",
                expectedCiphertextSha256: CryptoCipher.calcChecksum(filePath: file)
            )
        )
        XCTAssertEqual(try Data(contentsOf: file), ciphertext)
    }
    #endif
}

extension BundleHardeningTests {
    // MARK: - Bundle ID path-component bypass & APFS duplicate checks

    func testResolveBundleDirectoryRejectsNestedPathComponentsAndSpecialNames() throws {
        let invalidIds = [
            "",
            ".",
            "..",
            "bundle-1/index.html",
            "a/b",
            "a\\b",
            "a\0b",
            root.appendingPathComponent("bundle").path
        ]
        for invalidId in invalidIds {
            XCTAssertThrowsError(
                try CapgoUpdater.resolveBundleDirectory(libraryDir: root, bundleId: invalidId),
                "bundleId '\(invalidId)' must be rejected"
            )
        }
    }

    func testDeleteRejectsPathComponentInsideActiveBundle() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let bundleId = "active-\(UUID().uuidString)"
        let bundleDir = try updater.getBundleDirectory(id: bundleId)
        try FileManager.default.createDirectory(at: bundleDir, withIntermediateDirectories: true)
        let indexFile = bundleDir.appendingPathComponent("index.html")
        try Data("<html>active</html>".utf8).write(to: indexFile)
        defer { try? FileManager.default.removeItem(at: bundleDir) }

        let deleted = updater.delete(id: "\(bundleId)/index.html")
        XCTAssertFalse(deleted)
        XCTAssertTrue(FileManager.default.fileExists(atPath: indexFile.path))
    }

    func testRememberManifestTargetIsCaseInsensitiveForAPFS() {
        var seen = Set<String>()
        let first = root.appendingPathComponent("Index.html")
        let second = root.appendingPathComponent("index.html")
        XCTAssertTrue(CapgoUpdater.rememberManifestTarget(&seen, targetFile: first))
        XCTAssertFalse(CapgoUpdater.rememberManifestTarget(&seen, targetFile: second))
    }

    // MARK: - Crypto hardening: uppercase checksum, 0-byte AES file, nil logger, SPKI

    func testDownloadAcceptsUppercaseExpectedZipChecksum() throws {
        let zip = try bundleZipData()
        let updater = makeDownloadUpdater(payload: zip)
        defer { updater.shutdown() }
        let url = root.appendingPathComponent("upper.zip")

        let bundle = try updater.downloadVerified(
            url: url,
            version: "9.9.9-upper",
            sessionKey: "",
            expectedChecksum: sha256Hex(zip).uppercased()
        )
        defer { _ = updater.delete(id: bundle.getId()) }

        XCTAssertEqual(updater.extractionCalls, 1)
    }

    #if CAPGO_UPDATER_ENCRYPTION
    func testAesFileDecryptionSupportsZeroBytePlaintext() throws {
        // Precomputed AES-128-CBC + PKCS#7 ciphertext of 0-byte plaintext for test `key` and `iv`.
        let encrypted: [UInt8] = [
            0xa4, 0x46, 0x81, 0xd6, 0x21, 0x95, 0x98, 0x14,
            0x66, 0xe0, 0x3c, 0x0a, 0xc8, 0x9c, 0xe1, 0x56
        ]

        let file = root.appendingPathComponent("empty-encrypted.bin")
        try Data(encrypted).write(to: file)

        let checksum = CryptoCipher.RunningChecksum()
        try aesKey.decrypt(from: file, to: file, checksum: checksum)
        XCTAssertEqual(checksum.hex(), CryptoCipher.calcChecksum(filePath: file))

        let decrypted = try Data(contentsOf: file)
        XCTAssertTrue(decrypted.isEmpty, "0-byte encrypted file must decrypt cleanly to 0 bytes")
    }
    #endif

    func testCryptoCipherWorksSafelyWhenLoggerIsNil() throws {
        CryptoCipher.setLoggerForTesting(nil)
        defer { CryptoCipher.setLogger(Logger(withTag: "hardening-tests", options: Logger.Options(level: .silent))) }

        let plain = try CryptoCipher.decryptBundleChecksum(checksum: "abc", publicKey: "")
        XCTAssertEqual(plain.plain, "abc")
        XCTAssertNil(plain.ciphertext)

        CryptoCipher.logChecksumInfo(label: "test", hexChecksum: "short")
        let missing = root.appendingPathComponent("does-not-exist.bin")
        XCTAssertEqual(CryptoCipher.calcChecksum(filePath: missing), "")
    }

    #if CAPGO_UPDATER_ENCRYPTION
    func testCryptoCipherSupportsX509SpkiPublicKey() throws {
        // Load RSA-2048 fixture PKCS#1 key and wrap it in an X.509 SPKI envelope.
        var current = URL(fileURLWithPath: #filePath)
        var contractURL: URL?
        while current.path != "/" {
            let candidate = current.appendingPathComponent("native-contract-tests/crypto-rsa.json")
            if FileManager.default.fileExists(atPath: candidate.path) {
                contractURL = candidate
                break
            }
            current.deleteLastPathComponent()
        }
        let data = try Data(contentsOf: try XCTUnwrap(contractURL))
        let contract = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        let pkcs1Pem = try XCTUnwrap(contract["publicKeyPem"] as? String)
        let pkcs1Base64 = pkcs1Pem
            .replacingOccurrences(of: "-----BEGIN RSA PUBLIC KEY-----", with: "")
            .replacingOccurrences(of: "-----END RSA PUBLIC KEY-----", with: "")
            .components(separatedBy: .whitespacesAndNewlines).joined()
        let pkcs1Der = try XCTUnwrap(Data(base64Encoded: pkcs1Base64))

        // Standard ASN.1 X.509 SubjectPublicKeyInfo header for 2048-bit RSA (270-byte PKCS#1 DER).
        let spkiPrefix: [UInt8] = [
            0x30, 0x82, 0x01, 0x22,
            0x30, 0x0d,
            0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x01,
            0x05, 0x00,
            0x03, 0x82, 0x01, 0x0f, 0x00
        ]
        var spkiDer = Data(spkiPrefix)
        spkiDer.append(pkcs1Der)
        let spkiPem = "-----BEGIN PUBLIC KEY-----\n\(spkiDer.base64EncodedString())\n-----END PUBLIC KEY-----"

        let keyId = CryptoCipher.calcKeyId(publicKey: spkiPem)
        XCTAssertEqual(keyId.count, 20)
        XCTAssertFalse(keyId.contains("BEGIN"))
        XCTAssertTrue(keyId.hasPrefix("MIIBIjANBgkq"))

        let loaded = RSAPublicKey.load(rsaPublicKey: spkiPem)
        XCTAssertNotNil(loaded, "SPKI RSA public key must load")

        let cases = try XCTUnwrap(contract["decryptChecksum"] as? [[String: Any]])
        let firstCase = try XCTUnwrap(cases.first)
        let input = try XCTUnwrap(firstCase["input"] as? [String: Any])
        let expect = try XCTUnwrap(firstCase["expect"] as? [String: Any])
        let checksumHex = try XCTUnwrap(input["checksumHex"] as? String)
        let decryptedHex = try XCTUnwrap(expect["decryptedHex"] as? String)
        let ciphertextHex = try XCTUnwrap(expect["ciphertextHex"] as? String)

        let signed = try CryptoCipher.decryptBundleChecksum(checksum: checksumHex, publicKey: spkiPem)
        XCTAssertEqual(signed.plain, decryptedHex)
        XCTAssertEqual(signed.ciphertext, ciphertextHex)

        // Also validate that prepareDecryptionKey accepts SPKI without rejecting the PEM header.
        let rsaCases = try XCTUnwrap(contract["rsaPublicDecrypt"] as? [[String: Any]])
        let sessionCase = try XCTUnwrap(rsaCases.first)
        let sessionInput = try XCTUnwrap(sessionCase["input"] as? [String: Any])
        let sessionCipherHex = try XCTUnwrap(sessionInput["ciphertextHex"] as? String)
        var sessionCipherBytes = Data()
        var idx = sessionCipherHex.startIndex
        while idx < sessionCipherHex.endIndex {
            let next = sessionCipherHex.index(idx, offsetBy: 2)
            sessionCipherBytes.append(try XCTUnwrap(UInt8(sessionCipherHex[idx..<next], radix: 16)))
            idx = next
        }
        let sessionKey = "\(Data(repeating: 0x01, count: 16).base64EncodedString()):\(sessionCipherBytes.base64EncodedString())"
        XCTAssertNoThrow(try CryptoCipher.validateDecryptionKey(publicKey: spkiPem, sessionKey: sessionKey))
    }
    #else
    func testEncryptionFailsClosedWhenCompiledOut() throws {
        let nonEmptyKey = "-----BEGIN RSA PUBLIC KEY-----\nTEST\n-----END RSA PUBLIC KEY-----"
        let file = root.appendingPathComponent("compiled-out.bin")
        try Data("ciphertext".utf8).write(to: file)

        XCTAssertThrowsError(try CryptoCipher.validateDecryptionKey(publicKey: nonEmptyKey, sessionKey: "aXY=:c2Vzc2lvbg=="))
        XCTAssertThrowsError(try CryptoCipher.decryptBundleChecksum(checksum: "abc", publicKey: nonEmptyKey))
        XCTAssertThrowsError(
            try CryptoCipher.decryptFile(
                filePath: file,
                publicKey: nonEmptyKey,
                sessionKey: "aXY=:c2Vzc2lvbg==",
                version: "1.0.0",
                expectedCiphertextSha256: CryptoCipher.calcChecksum(filePath: file)
            )
        )
    }

    func testSetPublicKeyDoesNotCrashWithoutLoggerWhenEncryptionStripped() {
        let nonEmptyKey = "-----BEGIN RSA PUBLIC KEY-----\nTEST\n-----END RSA PUBLIC KEY-----"
        let updater = CapgoUpdater()
        updater.setPublicKey(nonEmptyKey)
        XCTAssertEqual(updater.publicKey, nonEmptyKey)
        XCTAssertThrowsError(try CryptoCipher.decryptChecksum(checksum: "abc", publicKey: updater.publicKey))
    }
    #endif

    // MARK: - Helper reliability: BundleInfo, DeviceIdHelper, DelayCondition/DelayUpdateUtils

    func testBundleInfoSetStatusIgnoresInvalidStatusWithoutCrashing() {
        let bundle = BundleInfo(id: "b1", version: "1.0.0", status: .PENDING, downloaded: Date(), checksum: "abc")
        let unchanged = bundle.setStatus(status: "not-a-valid-status")
        XCTAssertEqual(unchanged.getStatus(), BundleStatus.PENDING.storedValue)
    }

    func testDeviceIdHelperHandlesLockedKeychainAndFallbackPersistence() throws {
        let suiteName = "capgo-device-id-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }

        // 1. Keychain locked (errSecInteractionNotAllowed): never write to Keychain, fall back to UserDefaults.
        defaults.set("EXISTING-LEGACY-ID", forKey: DeviceIdHelper.legacyDefaultsKey)
        var saveCalled = false
        let lockedExisting = DeviceIdHelper.getOrCreateDeviceId(
            defaults: defaults,
            readKeychain: { .interactionNotAllowed },
            saveKeychain: { _ in
                saveCalled = true
                return true
            }
        )
        XCTAssertEqual(lockedExisting, "existing-legacy-id")
        XCTAssertFalse(saveCalled, "Keychain must not be overwritten when errSecInteractionNotAllowed")

        // 2. Keychain locked with no legacy ID: generates and persists fallback in UserDefaults without writing Keychain.
        defaults.removeObject(forKey: DeviceIdHelper.legacyDefaultsKey)
        let lockedGenerated = DeviceIdHelper.getOrCreateDeviceId(
            defaults: defaults,
            readKeychain: { .interactionNotAllowed },
            saveKeychain: { _ in
                saveCalled = true
                return true
            }
        )
        XCTAssertFalse(lockedGenerated.isEmpty)
        XCTAssertFalse(saveCalled)
        XCTAssertEqual(defaults.string(forKey: DeviceIdHelper.legacyDefaultsKey), lockedGenerated)

        // 3. Keychain not found and Keychain write fails: persists fallback UUID to UserDefaults.
        defaults.removeObject(forKey: DeviceIdHelper.legacyDefaultsKey)
        let writeFailedId = DeviceIdHelper.getOrCreateDeviceId(
            defaults: defaults,
            readKeychain: { .notFound },
            saveKeychain: { _ in false }
        )
        XCTAssertFalse(writeFailedId.isEmpty)
        XCTAssertEqual(defaults.string(forKey: DeviceIdHelper.legacyDefaultsKey), writeFailedId)
    }

    func testDelayConditionAndDelayUpdateUtilsHardenBackgroundAndUnknownKinds() throws {
        XCTAssertNil(DelayCondition(validatedKind: "unknown_kind", value: "1"))
        let rawUnknown = DelayCondition(kind: "unknown_kind", value: "1")
        XCTAssertEqual(rawUnknown.getKind(), "unknown_kind", "unknown kind must not coerce to background")

        let parsed = DelayUpdateUtils.parseDelayConditions(json: #"[{"kind":"bogus","value":"1"},{"kind":"kill","value":""}]"#)
        XCTAssertEqual(parsed.map { $0.getKind() }, ["kill"])

        let utils = DelayUpdateUtils(
            currentVersionNative: try CapgoSemanticVersion("1.0.0"),
            logger: Logger(withTag: "hardening-tests", options: Logger.Options(level: .silent))
        )
        defer {
            _ = utils.cancelDelay(source: "test-cleanup")
            utils.unsetBackgroundTimestamp()
        }

        // Missing background timestamp (<= 0) must keep the background condition instead of treating ~55 years as elapsed.
        utils.unsetBackgroundTimestamp()
        _ = utils.setMultiDelay(delayConditions: #"[{"kind":"background","value":"5000"}]"#)
        utils.checkCancelDelay(source: .foreground)
        let keptJson = try XCTUnwrap(UserDefaults.standard.string(forKey: DelayUpdateUtils.DELAY_CONDITION_PREFERENCES))
        XCTAssertEqual(DelayUpdateUtils.parseDelayConditions(json: keptJson).map { $0.getKind() }, ["background"])

        // Invalid non-numeric background value in OR mode must be rejected (not coerced to 0 / met) so valid kill remains.
        utils.setBackgroundTimestamp(Int64(Date().timeIntervalSince1970 * 1000) - 10_000)
        _ = utils.setConditionMode(DelayUpdateUtils.DELAY_CONDITION_MODE_OR)
        _ = utils.setMultiDelay(delayConditions: #"[{"kind":"background","value":"not-a-number"},{"kind":"kill","value":""}]"#)
        utils.checkCancelDelay(source: .foreground)
        let remainingAfterInvalid = try XCTUnwrap(UserDefaults.standard.string(forKey: DelayUpdateUtils.DELAY_CONDITION_PREFERENCES))
        XCTAssertEqual(DelayUpdateUtils.parseDelayConditions(json: remainingAfterInvalid).map { $0.getKind() }, ["kill"])
    }

    func testDelayConditionCodableRoundTripsKnownUnknownAndLegacyFormats() throws {
        let encoder = JSONEncoder()
        let decoder = JSONDecoder()

        let known = DelayCondition(kind: .background, value: "5000")
        let knownData = try encoder.encode(known)
        let decodedKnown = try decoder.decode(DelayCondition.self, from: knownData)
        XCTAssertEqual(decodedKnown.getKind(), "background")
        XCTAssertEqual(decodedKnown.getValue(), "5000")
        XCTAssertTrue(decodedKnown == known)

        let unknown = DelayCondition(kind: "future_custom_kind", value: "42")
        let unknownData = try encoder.encode(unknown)
        let decodedUnknown = try decoder.decode(DelayCondition.self, from: unknownData)
        XCTAssertEqual(decodedUnknown.getKind(), "future_custom_kind")
        XCTAssertEqual(decodedUnknown.getValue(), "42")
        XCTAssertTrue(decodedUnknown == unknown)

        let nilValue = DelayCondition(kind: .kill, value: nil)
        let nilValueData = try encoder.encode(nilValue)
        let decodedNilValue = try decoder.decode(DelayCondition.self, from: nilValueData)
        XCTAssertEqual(decodedNilValue.getKind(), "kill")
        XCTAssertNil(decodedNilValue.getValue())

        // Legacy keyed-enum JSON written by older synthesized DelayUntilNext Codable representation.
        let legacyJSON = Data(#"{"kind":{"background":{}},"value":"3000"}"#.utf8)
        let decodedLegacy = try decoder.decode(DelayCondition.self, from: legacyJSON)
        XCTAssertEqual(decodedLegacy.getKind(), "background")
        XCTAssertEqual(decodedLegacy.getValue(), "3000")
    }

    func testCleanupOldDownloadTempFilesPreservesAppWorkDirectoryInDocuments() throws {
        let fileManager = FileManager.default
        let documentsDir = try XCTUnwrap(fileManager.urls(for: .documentDirectory, in: .userDomainMask).first)
        try fileManager.createDirectory(at: documentsDir, withIntermediateDirectories: true)

        let appWorkDir = documentsDir.appendingPathComponent("work_projects")
        let legacyTmp = documentsDir.appendingPathComponent("package_legacy_cleanup_\(UUID().uuidString).tmp")
        try fileManager.createDirectory(at: appWorkDir, withIntermediateDirectories: true)
        try Data("stale".utf8).write(to: legacyTmp)
        defer {
            try? fileManager.removeItem(at: appWorkDir)
            try? fileManager.removeItem(at: legacyTmp)
        }

        let twoHoursAgo = Date().addingTimeInterval(-7200)
        try fileManager.setAttributes([.modificationDate: twoHoursAgo], ofItemAtPath: appWorkDir.path)
        try fileManager.setAttributes([.modificationDate: twoHoursAgo], ofItemAtPath: legacyTmp.path)

        let updater = makeUpdater()
        defer { updater.shutdown() }
        updater.cleanupOrphanedTempFolders(threadToCheck: nil)

        XCTAssertTrue(
            fileManager.fileExists(atPath: appWorkDir.path),
            "Documents/work_projects older than 1 hour must NOT be deleted by updater cleanup"
        )
        XCTAssertFalse(
            fileManager.fileExists(atPath: legacyTmp.path),
            "legacy Documents/package_*.tmp older than 1 hour should still be cleaned up"
        )
    }

    func testReconcileInterruptedDownloadsRemovesLegacyDocumentsAndCachesStagedZips() throws {
        let fileManager = FileManager.default
        let documentsDir = try XCTUnwrap(fileManager.urls(for: .documentDirectory, in: .userDomainMask).first)
        let cachesDir = try XCTUnwrap(fileManager.urls(for: .cachesDirectory, in: .userDomainMask).first)
            .appendingPathComponent("capgo_downloads")
        try fileManager.createDirectory(at: documentsDir, withIntermediateDirectories: true)
        try fileManager.createDirectory(at: cachesDir, withIntermediateDirectories: true)

        let bundleId = String(UUID().uuidString.filter { $0.isLetter || $0.isNumber }.prefix(10))
        let legacyStagedZip = documentsDir.appendingPathComponent(bundleId)
        let cachesStagedZip = cachesDir.appendingPathComponent(bundleId)
        try Data("legacy-zip".utf8).write(to: legacyStagedZip)
        try Data("caches-zip".utf8).write(to: cachesStagedZip)

        let updater = makeUpdater()
        let bundle = BundleInfo(
            id: bundleId,
            version: "9.9.9-\(UUID().uuidString)",
            status: .DOWNLOADING,
            downloaded: Date(),
            checksum: ""
        )
        updater.saveBundleInfo(id: bundleId, bundle: bundle)
        defer {
            _ = updater.delete(id: bundleId)
            try? fileManager.removeItem(at: legacyStagedZip)
            try? fileManager.removeItem(at: cachesStagedZip)
            updater.shutdown()
        }

        updater.reconcileInterruptedDownloadsOnLaunch()

        XCTAssertFalse(
            fileManager.fileExists(atPath: legacyStagedZip.path),
            "reconcileInterruptedDownloadsOnLaunch must clean up legacy Documents/<id> staged zip"
        )
        XCTAssertFalse(
            fileManager.fileExists(atPath: cachesStagedZip.path),
            "reconcileInterruptedDownloadsOnLaunch must clean up Caches/capgo_downloads/<id> staged zip"
        )
    }

    func testInsufficientDiskSpaceDoesNotSendOffDeviceStatsForZipOrManifest() throws {
        let updater = makeDownloadUpdater(payload: try bundleZipData())
        defer { updater.shutdown() }
        updater.freeDiskSpaceOverride = 0

        let zipUrl = root.appendingPathComponent("low-disk.zip")
        XCTAssertThrowsError(
            try updater.downloadVerified(url: zipUrl, version: "9.9.9-low-disk-zip", sessionKey: "", expectedChecksum: String(repeating: "a", count: 64))
        ) { error in
            if case CustomError.insufficientDiskSpace = error {
                // Expected local insufficient disk space error.
            } else {
                XCTFail("Expected CustomError.insufficientDiskSpace, got \(error)")
            }
        }

        let manifestEntry = ManifestEntry(
            file_name: "index.html",
            file_hash: String(repeating: "b", count: 64),
            download_url: root.appendingPathComponent("index.html").absoluteString
        )
        XCTAssertThrowsError(
            try updater.downloadManifest(manifest: [manifestEntry], version: "9.9.9-low-disk-manifest", sessionKey: "", link: nil, comment: nil)
        ) { error in
            if case CustomError.insufficientDiskSpace = error {
                // Expected local insufficient disk space error.
            } else {
                XCTFail("Expected CustomError.insufficientDiskSpace, got \(error)")
            }
        }

        XCTAssertTrue(
            updater.sentStatsActions.isEmpty,
            "E174.1 prohibits sending disk-space-derived telemetry off-device; saw \(updater.sentStatsActions)"
        )
    }

    func testExtractionDiskSpaceRefusalRefundsRetryAndDropsDownloadingRecord() throws {
        let version = "9.9.9-extract-low-disk-\(UUID().uuidString.prefix(8))"
        var writer = TestZipWriter()
        // Highly compressible payload: tiny ZIP that expands well past the 150 MiB initial headroom check when free space is tight.
        let expandedPayload = Data(repeating: 0x41, count: 8 * 1024 * 1024)
        writer.addFile("index.html", expandedPayload, method: .deflate)
        let zipData = writer.build()
        let zipFile = root.appendingPathComponent("extract-low-disk.zip")
        try zipData.write(to: zipFile)
        let expectedChecksum = CryptoCipher.calcChecksum(filePath: zipFile)

        let updater = makeDownloadUpdater(payload: zipData)
        defer {
            updater.resetIncompleteDownloadRetryCount(version: version)
            updater.shutdown()
        }
        // Pass initial checkDiskSpace(default 50 MiB -> requires 100 MiB), then fail extraction check after beforeTransfer reduces free space.
        updater.freeDiskSpaceOverride = 200 * 1024 * 1024
        XCTAssertTrue(updater.chargeIncompleteDownloadRetry(version: version, admittedRetry: true))
        XCTAssertTrue(updater.chargeIncompleteDownloadRetry(version: version, admittedRetry: true))
        XCTAssertEqual(updater.incompleteDownloadRetryCount(version: version), 2)

        let chargeHook: () throws -> Void = {
            XCTAssertTrue(updater.chargeIncompleteDownloadRetry(version: version, admittedRetry: true))
            // Simulate low free space right before extraction (only 1 MiB available vs 8 MiB uncompressed payload).
            updater.freeDiskSpaceOverride = 1024 * 1024
        }

        XCTAssertThrowsError(
            try updater.downloadVerifiedWithTransferHook(
                url: URL(string: "https://example.com/bundle.zip")!,
                version: version,
                sessionKey: "",
                expectedChecksum: expectedChecksum.uppercased(),
                link: nil,
                comment: nil,
                beforeTransfer: chargeHook
            )
        ) { error in
            if case CustomError.insufficientDiskSpace = error {
                // Expected local extraction disk-space refusal.
            } else {
                XCTFail("Expected CustomError.insufficientDiskSpace, got \(error)")
            }
        }

        XCTAssertEqual(
            updater.incompleteDownloadRetryCount(version: version),
            2,
            "Extraction disk-space refusal must refund the retry charge so automatic updates recover once space is freed"
        )
        XCTAssertTrue(
            updater.getBundleInfosByVersionName(version: version).isEmpty,
            "Extraction disk-space refusal must not leave a DOWNLOADING or interrupted ERROR record behind"
        )
        XCTAssertFalse(
            updater.sentStatsActions.contains("delete"),
            "Extraction disk-space cleanup must not emit deletion telemetry; saw \(updater.sentStatsActions)"
        )

        // An uncharged concurrent download (e.g. channel selector without beforeTransfer charge) must NOT refund
        // another attempt's retry charge if a separate thread charges the version while the uncharged download runs.
        updater.freeDiskSpaceOverride = 200 * 1024 * 1024
        var crossAttemptCharged = false
        let unchargedHook: () throws -> Void = {
            let charged = DispatchSemaphore(value: 0)
            DispatchQueue.global(qos: .userInitiated).async {
                crossAttemptCharged = updater.chargeIncompleteDownloadRetry(version: version, admittedRetry: true)
                charged.signal()
            }
            XCTAssertEqual(charged.wait(timeout: .now() + 5), .success)
            XCTAssertTrue(crossAttemptCharged)
            XCTAssertEqual(updater.incompleteDownloadRetryCount(version: version), 3)
            updater.freeDiskSpaceOverride = 1024 * 1024
        }
        XCTAssertThrowsError(
            try updater.downloadVerifiedWithTransferHook(
                url: URL(string: "https://example.com/bundle.zip")!,
                version: version,
                sessionKey: "",
                expectedChecksum: expectedChecksum,
                link: nil,
                comment: nil,
                beforeTransfer: unchargedHook
            )
        )
        XCTAssertEqual(
            updater.incompleteDownloadRetryCount(version: version),
            3,
            "An uncharged download failing extraction disk space must not refund another attempt's retry charge"
        )
        XCTAssertFalse(
            updater.sentStatsActions.contains("delete"),
            "Extraction disk-space cleanup must never emit delete telemetry; saw \(updater.sentStatsActions)"
        )
    }

    func testDelayUpdateUtilsDateParsingParityAndInvalidInputs() throws {
        XCTAssertEqual(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56Z")?.timeIntervalSince1970, 1_777_638_896.0)
        XCTAssertEqual(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56z")?.timeIntervalSince1970, 1_777_638_896.0)
        XCTAssertEqual(
            try XCTUnwrap(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56.789Z")).timeIntervalSince1970,
            1_777_638_896.789,
            accuracy: 0.0005
        )
        XCTAssertEqual(
            try XCTUnwrap(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56.7Z")).timeIntervalSince1970,
            1_777_638_896.7,
            accuracy: 0.0005
        )
        XCTAssertEqual(
            try XCTUnwrap(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56.78Z")).timeIntervalSince1970,
            1_777_638_896.78,
            accuracy: 0.0005
        )
        XCTAssertEqual(
            try XCTUnwrap(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56.123456Z")).timeIntervalSince1970,
            1_777_638_896.123,
            accuracy: 0.0005
        )
        XCTAssertEqual(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56+02:00")?.timeIntervalSince1970, 1_777_631_696.0)
        XCTAssertEqual(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56-05:30")?.timeIntervalSince1970, 1_777_658_696.0)
        XCTAssertEqual(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56+0000")?.timeIntervalSince1970, 1_777_638_896.0)
        XCTAssertEqual(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56-0530")?.timeIntervalSince1970, 1_777_658_696.0)
        XCTAssertEqual(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56+02")?.timeIntervalSince1970, 1_777_631_696.0)
        XCTAssertEqual(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56-00:00")?.timeIntervalSince1970, 1_777_638_896.0)
        XCTAssertEqual(DelayUpdateUtils.parseDateCondition("2024-02-29T23:59:59Z")?.timeIntervalSince1970, 1_709_251_199.0)
        XCTAssertEqual(DelayUpdateUtils.parseDateCondition("2000-02-29T00:00:00Z")?.timeIntervalSince1970, 951_782_400.0)

        // Legacy local-time fallback matches Calendar in current time zone.
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .current
        let expectedLocal = try XCTUnwrap(calendar.date(from: DateComponents(
            year: 2026,
            month: 5,
            day: 1,
            hour: 12,
            minute: 34,
            second: 56
        )))
        XCTAssertEqual(
            try XCTUnwrap(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56")).timeIntervalSince1970,
            expectedLocal.timeIntervalSince1970,
            accuracy: 0.001
        )
        XCTAssertEqual(
            try XCTUnwrap(DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56.321")).timeIntervalSince1970,
            expectedLocal.timeIntervalSince1970 + 0.321,
            accuracy: 0.001
        )

        // Non-canonical legacy inputs accepted by ISO8601DateFormatter / DateFormatter:
        XCTAssertEqual(
            DelayUpdateUtils.parseDateCondition("2026-5-1T1:2:3Z"),
            DelayUpdateUtils.parseDateCondition("2026-05-01T01:02:03Z")
        )
        XCTAssertEqual(
            try XCTUnwrap(DelayUpdateUtils.parseDateCondition("2026-5-1T1:2:3.456Z")).timeIntervalSince1970,
            try XCTUnwrap(DelayUpdateUtils.parseDateCondition("2026-05-01T01:02:03.456Z")).timeIntervalSince1970,
            accuracy: 0.0005
        )
        XCTAssertEqual(
            DelayUpdateUtils.parseDateCondition("2026-05-01T24:00:00Z"),
            DelayUpdateUtils.parseDateCondition("2026-05-02T00:00:00Z")
        )
        XCTAssertEqual(
            DelayUpdateUtils.parseDateCondition("2026-02-30T00:00:00Z"),
            DelayUpdateUtils.parseDateCondition("2026-03-02T00:00:00Z")
        )
        let newYork = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        XCTAssertEqual(
            DelayUpdateUtils.parseDateCondition("2026-5-1T1:2:3", timeZone: newYork),
            DelayUpdateUtils.parseDateCondition("2026-05-01T01:02:03", timeZone: newYork)
        )
        XCTAssertNil(DelayUpdateUtils.parseDateCondition("2026-3-8T2:30:00", timeZone: newYork))

        let invalidInputs = [
            "",
            "not-a-date",
            "2026-13-01T00:00:00Z",
            "2026-00-01T00:00:00Z",
            "2026-05-32T00:00:00Z",
            "2026-05-01T12:34:60Z",
            "2026-05-01 12:34:56Z",
            "2026-05-01T12:34:56.Z",
            "2026-05-01t12:34:56Z"
        ]
        for input in invalidInputs {
            XCTAssertNil(DelayUpdateUtils.parseDateCondition(input), "Expected nil for invalid date \(input)")
        }
    }

    func testDelayUpdateUtilsDstOverlapAndGapResolution() throws {
        let newYork = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        XCTAssertEqual(
            DelayUpdateUtils.parseDateCondition("2027-11-07T00:30:00", timeZone: newYork),
            DelayUpdateUtils.parseDateCondition("2027-11-07T04:30:00Z")
        )
        XCTAssertEqual(
            DelayUpdateUtils.parseDateCondition("2027-11-07T01:30:00", timeZone: newYork),
            DelayUpdateUtils.parseDateCondition("2027-11-07T06:30:00Z")
        )
        XCTAssertEqual(
            try XCTUnwrap(DelayUpdateUtils.parseDateCondition("2027-11-07T01:30:00.456", timeZone: newYork)).timeIntervalSince1970,
            try XCTUnwrap(DelayUpdateUtils.parseDateCondition("2027-11-07T06:30:00.456Z")).timeIntervalSince1970,
            accuracy: 0.0005
        )
        XCTAssertEqual(
            DelayUpdateUtils.parseDateCondition("2027-11-07T02:30:00", timeZone: newYork),
            DelayUpdateUtils.parseDateCondition("2027-11-07T07:30:00Z")
        )
        XCTAssertNil(DelayUpdateUtils.parseDateCondition("2026-03-08T02:30:00", timeZone: newYork))
        XCTAssertEqual(
            DelayUpdateUtils.parseDateCondition("2026-03-08T03:30:00", timeZone: newYork),
            DelayUpdateUtils.parseDateCondition("2026-03-08T07:30:00Z")
        )

        let berlin = try XCTUnwrap(TimeZone(identifier: "Europe/Berlin"))
        XCTAssertEqual(
            DelayUpdateUtils.parseDateCondition("2027-10-31T01:30:00", timeZone: berlin),
            DelayUpdateUtils.parseDateCondition("2027-10-30T23:30:00Z")
        )
        XCTAssertEqual(
            DelayUpdateUtils.parseDateCondition("2027-10-31T02:30:00", timeZone: berlin),
            DelayUpdateUtils.parseDateCondition("2027-10-31T01:30:00Z")
        )
        XCTAssertEqual(
            DelayUpdateUtils.parseDateCondition("2027-10-31T03:30:00", timeZone: berlin),
            DelayUpdateUtils.parseDateCondition("2027-10-31T02:30:00Z")
        )
        XCTAssertNil(DelayUpdateUtils.parseDateCondition("2027-03-28T02:30:00", timeZone: berlin))
        XCTAssertEqual(
            DelayUpdateUtils.parseDateCondition("2027-03-28T03:30:00", timeZone: berlin),
            DelayUpdateUtils.parseDateCondition("2027-03-28T01:30:00Z")
        )
    }

    func testDelayUpdateUtilsSkipsRedundantWritesWhenUnchangedAndAbsent() throws {
        let utils = DelayUpdateUtils(
            currentVersionNative: try CapgoSemanticVersion("1.0.0"),
            logger: Logger(withTag: "delay-noop-tests", options: Logger.Options(level: .silent))
        )
        defer {
            _ = utils.cancelDelay(source: "test-cleanup")
            utils.unsetBackgroundTimestamp()
        }

        // Preserve exact JSON spacing when AND-mode check keeps all conditions unchanged (proving setMultiDelay was skipped).
        let uncompactedJson = #"[ { "kind" : "date", "value" : "2099-12-31T23:59:59Z" }, { "kind" : "kill", "value" : "" } ]"#
        _ = utils.setMultiDelay(delayConditions: uncompactedJson)
        _ = utils.setConditionMode(DelayUpdateUtils.DELAY_CONDITION_MODE_AND)

        utils.checkCancelDelay(source: .foreground)
        XCTAssertEqual(
            UserDefaults.standard.string(forKey: DelayUpdateUtils.DELAY_CONDITION_PREFERENCES),
            uncompactedJson,
            "Unchanged AND-mode conditions must not re-serialize and rewrite UserDefaults"
        )

        // unsetBackgroundTimestamp when absent must be a safe no-op and remove when present.
        UserDefaults.standard.removeObject(forKey: DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY)
        utils.unsetBackgroundTimestamp()
        XCTAssertNil(UserDefaults.standard.object(forKey: DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY))

        utils.setBackgroundTimestamp(123_456)
        XCTAssertEqual(UserDefaults.standard.object(forKey: DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY) as? Int64, 123_456)
        utils.unsetBackgroundTimestamp()
        XCTAssertNil(UserDefaults.standard.object(forKey: DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY))
    }
}
