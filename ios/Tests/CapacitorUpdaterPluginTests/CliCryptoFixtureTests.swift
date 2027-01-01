import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

/// Decrypts bundles encrypted by the real Capgo CLI (native-contract-tests/cli, written by
/// scripts/generate-cli-crypto-fixtures.mjs) through the plugin's own download path.
/// CI also writes a fresh set into native-contract-tests/cli-fresh before the run, so the committed
/// fixtures and a fresh encryption by the latest CLI are both checked in one xcodebuild invocation.
final class CliCryptoFixtureTests: XCTestCase {
    private struct InstalledFile {
        let path: String
        let sha256: String
    }

    private struct Bundle {
        let id: String
        let zip: Data
        let encrypted: Data
        let sha256: String
        let checksum: String
        let ivSessionKey: String
        let files: [InstalledFile]
    }

    private var root = URL(fileURLWithPath: NSTemporaryDirectory())
    private let libraryDir = FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask).first
        ?? URL(fileURLWithPath: NSHomeDirectory()).appendingPathComponent("Library")

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-cli-fixtures-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        // Zip downloads are staged in Documents, which a fresh simulator without a host app may not have yet.
        if let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first {
            try FileManager.default.createDirectory(at: documents, withIntermediateDirectories: true)
        }
        CryptoCipher.setLogger(Logger(withTag: "cli-fixture-tests", options: Logger.Options(level: .silent)))
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: root)
    }

    private struct Fixture {
        let label: String
        let publicKey: String
        let bundles: [Bundle]
    }

    private static let fixtureFolders = ["native-contract-tests/cli", "native-contract-tests/cli-fresh"]

    static func fixtureDirectories() throws -> [URL] {
        let fileManager = FileManager.default
        for start in [URL(fileURLWithPath: fileManager.currentDirectoryPath), URL(fileURLWithPath: #filePath)] {
            var current = start
            while current.path != "/" {
                let found = fixtureFolders
                    .map { current.appendingPathComponent($0) }
                    .filter { fileManager.fileExists(atPath: $0.appendingPathComponent("cli-crypto.json").path) }
                if found.first?.lastPathComponent == "cli" {
                    return found
                }
                current.deleteLastPathComponent()
            }
        }
        throw NSError(domain: "CliCryptoFixtureTests", code: 1, userInfo: [NSLocalizedDescriptionKey: "native-contract-tests/cli not found"])
    }

    private func loadFixtures() throws -> [Fixture] {
        try Self.fixtureDirectories().map { try loadFixture(from: $0) }
    }

    private func loadFixture(from dir: URL) throws -> Fixture {
        let label = dir.lastPathComponent
        let json = try JSONSerialization.jsonObject(with: Data(contentsOf: dir.appendingPathComponent("cli-crypto.json")))
        let fixture = try XCTUnwrap(json as? [String: Any])
        let publicKey = try XCTUnwrap(fixture["publicKey"] as? String)
        let entries = try XCTUnwrap(fixture["bundles"] as? [[String: Any]])
        let bundles = try entries.map { entry -> Bundle in
            let files = try XCTUnwrap(entry["files"] as? [[String: Any]]).map { file in
                InstalledFile(path: try XCTUnwrap(file["path"] as? String), sha256: try XCTUnwrap(file["sha256"] as? String))
            }
            let rawId = try XCTUnwrap(entry["id"] as? String)
            return Bundle(
                id: "\(label)-\(rawId)",
                zip: try Data(contentsOf: dir.appendingPathComponent(try XCTUnwrap(entry["zip"] as? String))),
                encrypted: try Data(contentsOf: dir.appendingPathComponent(try XCTUnwrap(entry["encrypted"] as? String))),
                sha256: try XCTUnwrap(entry["sha256"] as? String),
                checksum: try XCTUnwrap(entry["checksum"] as? String),
                ivSessionKey: try XCTUnwrap(entry["ivSessionKey"] as? String),
                files: files
            )
        }
        XCTAssertFalse(bundles.isEmpty, "\(label): fixture has bundles")
        return Fixture(label: label, publicKey: publicKey, bundles: bundles)
    }

    func testEveryCliEncryptedBundleDecryptsToItsZip() throws {
        for fixture in try loadFixtures() {
            for bundle in fixture.bundles {
                let file = root.appendingPathComponent("\(bundle.id).zip")
                try bundle.encrypted.write(to: file)

                XCTAssertTrue(CryptoCipher.isValidSessionKey(bundle.ivSessionKey), bundle.id)
                let signed = try CryptoCipher.decryptBundleChecksum(checksum: bundle.checksum, publicKey: fixture.publicKey)
                // V3 checksums sign only the zip and carry no ciphertext digest.
                if let ciphertext = signed.ciphertext {
                    XCTAssertEqual(ciphertext, CryptoCipher.calcChecksum(filePath: file), "\(bundle.id): signed ciphertext checksum")
                }
                try CryptoCipher.decryptFile(
                    filePath: file,
                    publicKey: fixture.publicKey,
                    sessionKey: bundle.ivSessionKey,
                    version: "1.0.0",
                    expectedCiphertextSha256: signed.ciphertext
                )
                let expectedChecksum = signed.plain

                XCTAssertEqual(try Data(contentsOf: file), bundle.zip, "\(bundle.id): decrypted bytes")
                XCTAssertEqual(expectedChecksum, bundle.sha256, "\(bundle.id): decrypted checksum")
                XCTAssertEqual(CryptoCipher.calcChecksum(filePath: file), expectedChecksum, "\(bundle.id): file checksum")
            }
        }
    }

    /// Serves the CLI-encrypted payload instead of fetching the URL.
    private final class FixtureDownloadCapgoUpdater: CapgoUpdater {
        var payload = Data()
        var downloadRequests = 0
        var sentStatsActions: [String] = []

        override func sendStats(action: String, versionName _: String? = nil, oldVersionName _: String? = "") {
            sentStatsActions.append(action)
        }

        override func performDownloadRequest(
            _ request: URLRequest,
            label _: String,
            resumeData _: Data? = nil,
            onProgress _: ((Int64, Int64) -> Void)? = nil
        ) -> DownloadRequestResult {
            downloadRequests += 1
            let fileURL = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-cli-fixture-\(UUID().uuidString).zip")
            do {
                try payload.write(to: fileURL)
            } catch {
                return DownloadRequestResult(fileURL: nil, response: nil, error: error, timedOut: false)
            }
            let response = HTTPURLResponse(url: request.url ?? fileURL, statusCode: 200, httpVersion: "HTTP/1.1", headerFields: nil)
            return DownloadRequestResult(fileURL: fileURL, response: response, error: nil, timedOut: false)
        }
    }

    func testDownloadVerifiedInstallsEveryCliEncryptedBundle() throws {
        for fixture in try loadFixtures() {
            for bundle in fixture.bundles {
                let updater = FixtureDownloadCapgoUpdater()
                updater.setLogger(Logger(withTag: "cli-fixture-tests", options: Logger.Options(level: .silent)))
                // Payloads are served from file:// URLs.
                updater.httpsOnly = false
                updater.setPublicKey(fixture.publicKey)
                updater.payload = bundle.encrypted
                defer { updater.shutdown() }

                // The raw update response values: encrypted checksum and ivSessionKey from the CLI.
                let installed = try updater.downloadVerified(
                    url: root.appendingPathComponent("\(bundle.id).zip"),
                    version: "9.9.9-cli-\(bundle.id)",
                    sessionKey: bundle.ivSessionKey,
                    expectedChecksum: bundle.checksum
                )
                defer { _ = updater.delete(id: installed.getId()) }

                XCTAssertEqual(installed.getChecksum(), bundle.sha256, bundle.id)
                let bundleDir = libraryDir.appendingPathComponent("NoCloud/ionic_built_snapshots").appendingPathComponent(installed.getId())
                for file in bundle.files {
                    let path = bundleDir.appendingPathComponent(file.path)
                    XCTAssertEqual(CryptoCipher.calcChecksum(filePath: path), file.sha256, "\(bundle.id): \(file.path)")
                }
            }
        }
    }

    private func makeUpdater(publicKey: String, payload: Data) -> FixtureDownloadCapgoUpdater {
        let updater = FixtureDownloadCapgoUpdater()
        updater.setLogger(Logger(withTag: "cli-fixture-tests", options: Logger.Options(level: .silent)))
        // Payloads are served from file:// URLs.
        updater.httpsOnly = false
        updater.setPublicKey(publicKey)
        updater.payload = payload
        return updater
    }

    /// Bundle records live in the shared UserDefaults, so tests drop the ones of their version.
    private func forgetRecords(of version: String, in updater: CapgoUpdater) {
        for record in updater.list(raw: true) where record.getVersionName() == version {
            _ = updater.saveBundleInfo(id: record.getId(), bundle: nil)
        }
    }

    /// Tampered bytes surface the same checksum error whether the signature covers the encrypted bytes (V4) or only
    /// the decrypted zip (V3).
    func testDownloadVerifiedMapsTamperedBundleToChecksumError() throws {
        for fixture in try loadFixtures() {
            let bundle = try XCTUnwrap(fixture.bundles.first)
            let signed = try CryptoCipher.decryptBundleChecksum(checksum: bundle.checksum, publicKey: fixture.publicKey)
            var tampered = bundle.encrypted
            // The V4 digest catches even a change that only breaks the padding. V3 needs bytes that still decrypt.
            tampered[signed.ciphertext == nil ? 0 : tampered.count - 17] ^= 1
            let updater = makeUpdater(publicKey: fixture.publicKey, payload: tampered)
            defer { updater.shutdown() }
            let tamperedVersion = "9.9.9-cli-tampered-\(bundle.id)"
            forgetRecords(of: tamperedVersion, in: updater)

            XCTAssertThrowsError(
                try updater.downloadVerified(
                    url: root.appendingPathComponent("\(bundle.id)-tampered.zip"),
                    version: tamperedVersion,
                    sessionKey: bundle.ivSessionKey,
                    expectedChecksum: bundle.checksum
                )
            ) { error in
                XCTAssertEqual(error as? ObjectSavableError, .checksum, "\(fixture.label): \(error)")
            }
            XCTAssertTrue(updater.sentStatsActions.contains("checksum_fail"), fixture.label)
            // No ERROR record may stay behind, or the next automatic check would not download this version again.
            let leftover = updater.list(raw: true).filter { $0.getVersionName() == tamperedVersion && $0.isErrorStatus() }
            XCTAssertTrue(leftover.isEmpty, "\(fixture.label): \(leftover)")
        }
    }

    /// Whatever the checksum format, a bundle whose padding was tampered with is never installed.
    func testDownloadVerifiedNeverInstallsABundleWithTamperedPadding() throws {
        for fixture in try loadFixtures() {
            let bundle = try XCTUnwrap(fixture.bundles.first)
            var tampered = bundle.encrypted
            tampered[tampered.count - 17] ^= 1
            let updater = makeUpdater(publicKey: fixture.publicKey, payload: tampered)
            defer { updater.shutdown() }
            let tamperedVersion = "9.9.9-cli-padding-\(bundle.id)"
            forgetRecords(of: tamperedVersion, in: updater)
            defer { forgetRecords(of: tamperedVersion, in: updater) }

            XCTAssertThrowsError(
                try updater.downloadVerified(
                    url: root.appendingPathComponent("\(bundle.id)-padding.zip"),
                    version: tamperedVersion,
                    sessionKey: bundle.ivSessionKey,
                    expectedChecksum: bundle.checksum
                ),
                fixture.label
            )
            for record in updater.list(raw: true) where record.getVersionName() == tamperedVersion {
                XCTAssertTrue(record.isErrorStatus(), "\(fixture.label): \(record)")
                XCTAssertFalse(updater.isBundleOnDisk(id: record.getId()), fixture.label)
            }
        }
    }

    /// The unchecked entry point keeps installing encrypted bundles on the LTS lines. It returns the checksum of the
    /// decrypted zip, which the caller must verify.
    func testUncheckedDownloadReturnsTheChecksumOfAnEncryptedBundle() throws {
        for fixture in try loadFixtures() {
            let bundle = try XCTUnwrap(fixture.bundles.first)
            let updater = makeUpdater(publicKey: fixture.publicKey, payload: bundle.encrypted)
            defer { updater.shutdown() }

            let installed = try updater.download(
                url: root.appendingPathComponent("\(bundle.id).zip"),
                version: "9.9.9-cli-unchecked-\(bundle.id)",
                sessionKey: bundle.ivSessionKey
            )
            defer { _ = updater.delete(id: installed.getId()) }
            XCTAssertEqual(installed.getChecksum(), bundle.sha256, fixture.label)
            XCTAssertEqual(updater.downloadRequests, 1, fixture.label)
        }
    }

    func testConcurrentManifestSessionsResetCipherAndKeepKeysSeparate() throws {
        for fixture in try loadFixtures() {
            let (publicKey, bundles) = (fixture.publicKey, fixture.bundles)
            let sessions = bundles.map { CryptoCipher.DecryptionSession(publicKey: publicKey, sessionKey: $0.ivSessionKey) }
            let lock = NSLock()
            var failures: [String] = []
            DispatchQueue.concurrentPerform(iterations: 24) { index in
                do {
                    let selected = index % bundles.count
                    let file = root.appendingPathComponent("session-file-\(index)")
                    try bundles[selected].encrypted.write(to: file)
                    try sessions[selected].decryptFile(filePath: file, expectedCiphertextSha256: CryptoCipher.calcChecksum(filePath: file))
                    let actual = try Data(contentsOf: file)
                    if actual != bundles[selected].zip {
                        throw NSError(domain: "SessionTest", code: 1)
                    }
                } catch {
                    lock.lock()
                    failures.append(error.localizedDescription)
                    lock.unlock()
                }
            }
            XCTAssertTrue(failures.isEmpty, "\(fixture.label): " + failures.joined(separator: "; "))
        }
    }

    func testInvalidSessionDoesNotModifyFilesOrPoisonAnotherSession() throws {
        for fixture in try loadFixtures() {
            let (publicKey, bundles) = (fixture.publicKey, fixture.bundles)
            let bundle = try XCTUnwrap(bundles.first)
            let file = root.appendingPathComponent("invalid-session")
            try bundle.encrypted.write(to: file)
            let encryptedSha256 = CryptoCipher.calcChecksum(filePath: file)
            XCTAssertThrowsError(
                try CryptoCipher.DecryptionSession(publicKey: publicKey, sessionKey: "")
                    .decryptFile(filePath: file, expectedCiphertextSha256: encryptedSha256)
            )
            XCTAssertEqual(try Data(contentsOf: file), bundle.encrypted)
            let invalid = CryptoCipher.DecryptionSession(publicKey: publicKey, sessionKey: "AAAA:AAAA")
            for _ in 0..<2 {
                XCTAssertThrowsError(try invalid.decryptFile(filePath: file, expectedCiphertextSha256: encryptedSha256))
                XCTAssertEqual(try Data(contentsOf: file), bundle.encrypted)
            }
            try CryptoCipher.DecryptionSession(publicKey: publicKey, sessionKey: bundle.ivSessionKey)
                .decryptFile(filePath: file, expectedCiphertextSha256: encryptedSha256)
            XCTAssertEqual(try Data(contentsOf: file), bundle.zip)
        }
    }

    func testTamperedCiphertextIsRejectedBeforeAnyDecryption() throws {
        for fixture in try loadFixtures() {
            let bundle = try XCTUnwrap(fixture.bundles.first)
            // Flip a bit in the second to last block: in CBC this only changes the final padding byte.
            var tampered = bundle.encrypted
            tampered[tampered.count - 17] ^= 1
            let file = root.appendingPathComponent("tampered")
            try bundle.encrypted.write(to: file)
            let encryptedSha256 = CryptoCipher.calcChecksum(filePath: file)
            try tampered.write(to: file)
            // An invalid session key would fail the moment the key is unwrapped: the mismatch error proves the
            // encrypted bytes were rejected first.
            let session = CryptoCipher.DecryptionSession(publicKey: fixture.publicKey, sessionKey: bundle.ivSessionKey)
            XCTAssertThrowsError(try session.decryptFile(filePath: file, expectedCiphertextSha256: encryptedSha256)) { error in
                guard case CryptoCipher.CiphertextChecksumError.mismatch = error else {
                    return XCTFail("\(fixture.label): expected a ciphertext checksum mismatch, got \(error)")
                }
            }
            XCTAssertEqual(try Data(contentsOf: file), tampered)
        }
    }

    func testBundlesWithoutASignedCiphertextChecksumStillDecrypt() throws {
        for fixture in try loadFixtures() {
            let bundle = try XCTUnwrap(fixture.bundles.first)
            let file = root.appendingPathComponent("plaintext-only")
            try bundle.encrypted.write(to: file)
            try CryptoCipher.DecryptionSession(publicKey: fixture.publicKey, sessionKey: bundle.ivSessionKey)
                .decryptFile(filePath: file, expectedCiphertextSha256: nil)
            XCTAssertEqual(try Data(contentsOf: file), bundle.zip)
        }
    }
}
