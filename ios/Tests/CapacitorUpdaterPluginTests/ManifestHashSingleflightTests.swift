import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

private final class SingleflightRequestRecorder {
    private let lock = NSLock()
    private var paths: [String] = []
    private var currentInFlight = 0
    private var peakInFlight = 0

    var recordedPaths: [String] {
        lock.lock()
        defer { lock.unlock() }
        return paths
    }

    var maxConcurrent: Int {
        lock.lock()
        defer { lock.unlock() }
        return peakInFlight
    }

    func begin(_ path: String) {
        lock.lock()
        paths.append(path)
        currentInFlight += 1
        if currentInFlight > peakInFlight {
            peakInFlight = currentInFlight
        }
        lock.unlock()
    }

    func end() {
        lock.lock()
        currentInFlight -= 1
        lock.unlock()
    }

    deinit {
        // SwiftLint required_deinit; no owned resources to release.
    }
}

private enum SingleflightCryptoFixture {
    static let publicKeyPem: String = {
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
                if let data = try? Data(contentsOf: candidate),
                   let dict = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
                   let pem = dict["publicKeyPem"] as? String {
                    return pem
                }
                current.deleteLastPathComponent()
            }
        }
        XCTFail("Unable to load RSA contract fixture")
        return ""
    }()
}

private func makeSingleflightTask(fileName: String, hash: String, url: String) -> CapgoUpdater.ManifestDownloadTask {
    let dummy = URL(fileURLWithPath: "/tmp/\(fileName)")
    return CapgoUpdater.ManifestDownloadTask(
        fileName: fileName,
        downloadUrl: url,
        finalFileHash: hash,
        ciphertextHash: nil,
        isBrotli: false,
        destFileName: fileName,
        destFilePath: dummy,
        builtinFilePath: dummy,
        cacheFilePath: nil,
        legacyCacheFilePath: nil
    )
}

/// Unit tests for content-addressed manifest hash deduplication / singleflight coalescing.
final class ManifestHashSingleflightTests: XCTestCase {
    private let manager = FileManager.default
    private let cache = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("capgo_downloads")
    private let salt = UUID().uuidString
    private var hashes: Set<String> = []
    private var installedBundleIds: [String] = []
    // swiftlint:disable implicitly_unwrapped_optional
    private var server: LoopbackHTTPServer!
    private var updater: CapgoUpdater!
    // swiftlint:enable implicitly_unwrapped_optional

    override func setUpWithError() throws {
        try super.setUpWithError()
        server = try LoopbackHTTPServer()
        updater = CapgoUpdater()
        updater.httpsOnly = false
        updater.timeout = 5
        updater.setLogger(Logger(withTag: "manifest-singleflight", options: Logger.Options(level: .silent)))
    }

    override func tearDownWithError() throws {
        for id in installedBundleIds {
            _ = updater.delete(id: id, removeInfo: true)
        }
        updater.shutdown()
        server.stop()
        for name in (try? manager.contentsOfDirectory(atPath: cache.path)) ?? []
            where hashes.contains(String(name.prefix(64))) {
            try? manager.removeItem(at: cache.appendingPathComponent(name))
        }
        try super.tearDownWithError()
    }

    func testDuplicateHashesIssueSingleHTTPRequestMaterializeAllFilesAndReportProgress() throws {
        let payload = Data("shared-localized-asset-\(salt)".utf8)
        let hash = registerHash(CryptoCipher.sha256Hex(payload))
        let recorder = SingleflightRequestRecorder()
        server.respond { request in
            recorder.begin(request.path)
            defer { recorder.end() }
            guard request.path == "/blobs/shared-logo.png" else { return .init(status: 404, body: Data()) }
            return .init(status: 200, body: payload)
        }

        let sharedURL = server.baseURL.appendingPathComponent("blobs/shared-logo.png").absoluteString
        let duplicateCount = 20
        let manifest: [ManifestEntry] = (0..<duplicateCount).map { idx in
            let fileName = idx < 18 ? "locales/l\(idx)/logo.png" : "alt/alias_\(idx).png"
            let entryHash = idx.isMultiple(of: 2) ? hash : hash.uppercased()
            return ManifestEntry(file_name: fileName, file_hash: entryHash, download_url: sharedURL)
        }

        let progressLock = NSLock()
        var percents: [Int] = []
        let completionExpectation = expectation(description: "progress reaches 100")
        updater.notifyDownloadRaw = { _, percent, _, _ in
            progressLock.lock()
            percents.append(percent)
            let done = percent == 100
            progressLock.unlock()
            if done { completionExpectation.fulfill() }
        }

        let bundle = try updater.downloadManifest(manifest: manifest, version: "2.0.0", sessionKey: "")
        installedBundleIds.append(bundle.getId())
        wait(for: [completionExpectation], timeout: 5.0)
        // Per-file progress is delivered with DispatchQueue.main.async while 0% and 100% are emitted
        // synchronously on the main thread, so drain the main queue before inspecting the recorded percents.
        let mainQueueDrained = expectation(description: "queued progress callbacks delivered")
        DispatchQueue.main.async { mainQueueDrained.fulfill() }
        wait(for: [mainQueueDrained], timeout: 5.0)

        XCTAssertEqual(recorder.recordedPaths, ["/blobs/shared-logo.png"])
        let targetRoot = try updater.getBundleDirectory(id: bundle.getId())
        for idx in 0..<duplicateCount {
            let fileName = idx < 18 ? "locales/l\(idx)/logo.png" : "alt/alias_\(idx).png"
            let fileURL = targetRoot.appendingPathComponent(fileName)
            XCTAssertTrue(manager.fileExists(atPath: fileURL.path))
            XCTAssertEqual(try Data(contentsOf: fileURL), payload)
        }
        XCTAssertTrue(manager.fileExists(atPath: cache.appendingPathComponent("\(hash)_logo.png").path))
        XCTAssertTrue(manager.fileExists(atPath: cache.appendingPathComponent("\(hash)_alias_18.png").path))

        progressLock.lock()
        let recordedPercents = percents
        progressLock.unlock()
        XCTAssertTrue(recordedPercents.contains(100))
        XCTAssertTrue(recordedPercents.contains(70), "Expected all 20 files to count toward progress, got \(recordedPercents)")
    }

    func testDistinctHashesStillDownloadIndependentlyInParallel() throws {
        let count = 6
        let recorder = SingleflightRequestRecorder()
        var bodies: [String: Data] = [:]
        var manifest: [ManifestEntry] = []
        for idx in 0..<count {
            let body = Data("distinct-\(idx)-\(salt)".utf8)
            let path = "assets/f\(idx).js"
            bodies["/\(path)"] = body
            let hash = registerHash(CryptoCipher.sha256Hex(body))
            manifest.append(ManifestEntry(file_name: path, file_hash: hash, download_url: server.baseURL.appendingPathComponent(path).absoluteString))
        }

        let arrivedLock = NSLock()
        var arrived = 0
        let barrier = DispatchSemaphore(value: 0)
        server.respond { request in
            recorder.begin(request.path)
            defer { recorder.end() }
            arrivedLock.lock()
            arrived += 1
            let shouldRelease = arrived >= 2
            arrivedLock.unlock()
            if shouldRelease {
                for _ in 0..<count { barrier.signal() }
            } else {
                _ = barrier.wait(timeout: .now() + 2.0)
            }
            guard let body = bodies[request.path] else { return .init(status: 404, body: Data()) }
            return .init(status: 200, body: body)
        }

        let bundle = try updater.downloadManifest(manifest: manifest, version: "2.0.0", sessionKey: "")
        installedBundleIds.append(bundle.getId())

        XCTAssertEqual(recorder.recordedPaths.count, count)
        XCTAssertGreaterThanOrEqual(recorder.maxConcurrent, 2)
        let targetRoot = try updater.getBundleDirectory(id: bundle.getId())
        for idx in 0..<count {
            let path = "assets/f\(idx).js"
            XCTAssertEqual(try Data(contentsOf: targetRoot.appendingPathComponent(path)), bodies["/\(path)"])
        }
    }

    func testLeaderFailureCleanlyFailsFollowersWithoutDeadlock() throws {
        let missingHash = registerHash(CryptoCipher.sha256Hex(Data("missing-\(salt)".utf8)))
        let recorder = SingleflightRequestRecorder()
        server.respond { request in
            recorder.begin(request.path)
            defer { recorder.end() }
            return .init(status: 404, body: Data())
        }
        let missingURL = server.baseURL.appendingPathComponent("blobs/missing.bin").absoluteString
        let manifest = (0..<10).map { idx in
            ManifestEntry(file_name: "dup/file_\(idx).bin", file_hash: missingHash, download_url: missingURL)
        }

        XCTAssertThrowsError(try updater.downloadManifest(manifest: manifest, version: "2.0.0", sessionKey: ""))
        XCTAssertEqual(recorder.recordedPaths.count, 1)
    }

    func testEncryptedManifestWithMissingSessionKeyIsRejectedBeforeAnyRequest() throws {
        updater.setPublicKey(SingleflightCryptoFixture.publicKeyPem)
        let payload = Data("encrypted-payload-\(salt)".utf8)
        let hash = registerHash(CryptoCipher.sha256Hex(payload))
        let recorder = SingleflightRequestRecorder()
        server.respond { request in
            recorder.begin(request.path)
            defer { recorder.end() }
            return .init(status: 200, body: payload)
        }
        let url = server.baseURL.appendingPathComponent("enc/blob.bin").absoluteString
        let manifest = (0..<5).map { idx in
            ManifestEntry(file_name: "enc/f\(idx).bin", file_hash: hash, download_url: url)
        }

        XCTAssertThrowsError(try updater.downloadManifest(manifest: manifest, version: "2.0.0", sessionKey: "")) { error in
            XCTAssertEqual((error as NSError).domain, "CapgoUpdater")
            XCTAssertEqual((error as NSError).code, 1)
        }
        XCTAssertEqual(recorder.recordedPaths.count, 0)

        let dummyTask = makeSingleflightTask(fileName: "enc/f0.bin", hash: hash, url: url)
        XCTAssertNil(CapgoUpdater.ManifestSingleflightKey.make(task: dummyTask, sessionKey: "", isEncrypted: true))
        XCTAssertNil(CapgoUpdater.ManifestSingleflightKey.make(task: dummyTask, sessionKey: "invalid-key", isEncrypted: true))
    }

    func testDistinctDownloadURLsAreNotCoalesced() throws {
        let payload = Data("same-bytes-two-urls-\(salt)".utf8)
        let hash = registerHash(CryptoCipher.sha256Hex(payload))
        let recorder = SingleflightRequestRecorder()
        server.respond { request in
            recorder.begin(request.path)
            defer { recorder.end() }
            return .init(status: 200, body: payload)
        }
        let urlA = server.baseURL.appendingPathComponent("origin-a/asset.js").absoluteString
        let urlB = server.baseURL.appendingPathComponent("origin-b/asset.js").absoluteString
        // Use distinct basenames so delta-cache reuse cannot mask group separation.
        let manifest = [
            ManifestEntry(file_name: "a/asset-a.js", file_hash: hash, download_url: urlA),
            ManifestEntry(file_name: "b/asset-b.js", file_hash: hash, download_url: urlB)
        ]

        let bundle = try updater.downloadManifest(manifest: manifest, version: "2.0.0", sessionKey: "")
        installedBundleIds.append(bundle.getId())
        XCTAssertEqual(recorder.recordedPaths.count, 2)
        let targetRoot = try updater.getBundleDirectory(id: bundle.getId())
        XCTAssertEqual(try Data(contentsOf: targetRoot.appendingPathComponent("a/asset-a.js")), payload)
        XCTAssertEqual(try Data(contentsOf: targetRoot.appendingPathComponent("b/asset-b.js")), payload)
    }

    func testPathTraversalInFollowerIsRejectedEvenWhenLeaderIsValid() throws {
        let payload = Data("safe-leader-evil-follower-\(salt)".utf8)
        let hash = registerHash(CryptoCipher.sha256Hex(payload))
        let recorder = SingleflightRequestRecorder()
        server.respond { request in
            recorder.begin(request.path)
            defer { recorder.end() }
            return .init(status: 200, body: payload)
        }
        let sharedURL = server.baseURL.appendingPathComponent("blobs/logo.png").absoluteString
        let manifest = [
            ManifestEntry(file_name: "locales/en/logo.png", file_hash: hash, download_url: sharedURL),
            ManifestEntry(file_name: "../escape.png", file_hash: hash, download_url: sharedURL)
        ]

        XCTAssertThrowsError(try updater.downloadManifest(manifest: manifest, version: "2.0.0", sessionKey: ""))
        XCTAssertEqual(recorder.recordedPaths.count, 0)
    }

    private func registerHash(_ hash: String) -> String {
        hashes.insert(hash)
        return hash
    }
}

extension ManifestHashSingleflightTests {
    func testCanonicallyEquivalentUnicodeURLsAreNotCoalesced() {
        let hash = String(repeating: "b", count: 64)
        let nfcURL = "https://cdn.example.com/caf\u{e9}"
        let nfdURL = "https://cdn.example.com/cafe\u{301}"
        XCTAssertEqual(nfcURL, nfdURL, "Precondition: Swift String treats NFC and NFD as equal")
        XCTAssertNotEqual(Data(nfcURL.utf8), Data(nfdURL.utf8))

        let nfcTask = makeSingleflightTask(fileName: "a/nfc.txt", hash: hash, url: nfcURL)
        let nfdTask = makeSingleflightTask(fileName: "b/nfd.txt", hash: hash, url: nfdURL)
        let nfcKey = CapgoUpdater.ManifestSingleflightKey.make(task: nfcTask, sessionKey: "", isEncrypted: false)
        let nfdKey = CapgoUpdater.ManifestSingleflightKey.make(task: nfdTask, sessionKey: "", isEncrypted: false)

        XCTAssertNotNil(nfcKey)
        XCTAssertNotNil(nfdKey)
        XCTAssertNotEqual(nfcKey, nfdKey)

        let groups = CapgoUpdater.groupManifestTasks([nfcTask, nfdTask], sessionKey: "", isEncrypted: false)
        XCTAssertEqual(groups.count, 2)
        XCTAssertEqual(groups[0].map(\.fileName), ["a/nfc.txt"])
        XCTAssertEqual(groups[1].map(\.fileName), ["b/nfd.txt"])
    }

    func testSingleflightKeyDistinguishesSessionKeyURLCiphertextAndBrotli() {
        let hash = CryptoCipher.sha256Hex(Data("key-check-\(salt)".utf8))
        let otherCipher = CryptoCipher.sha256Hex(Data("other-cipher".utf8))
        let urlA = "https://cdn.example.com/a"
        let urlB = "https://cdn.example.com/b"
        let makeKey = CapgoUpdater.ManifestSingleflightKey.make(
            expectedHash:downloadUrl:sessionKey:ciphertextHash:isBrotli:
        )
        let baseKey = makeKey(hash, urlA, "ivA:keyA", hash, false)
        XCTAssertNotNil(baseKey)
        XCTAssertNotEqual(baseKey, makeKey(hash, urlA, "ivB:keyB", hash, false))
        XCTAssertNotEqual(baseKey, makeKey(hash, urlB, "ivA:keyA", hash, false))
        XCTAssertNotEqual(baseKey, makeKey(hash, urlA, "ivA:keyA", hash, true))
        XCTAssertNotEqual(baseKey, makeKey(hash, urlA, "ivA:keyA", otherCipher, false))
        XCTAssertNil(makeKey("deadbeef", urlA, "", nil, false))
    }

    func testGroupManifestTasksPreservesOrderAndNeverCoalescesNonSha256() {
        let hash = String(repeating: "a", count: 64)
        let url = "https://cdn.example.com/blob"
        let first = makeSingleflightTask(fileName: "a.js", hash: hash, url: url)
        let second = makeSingleflightTask(fileName: "b.js", hash: hash.uppercased(), url: url)
        let crcFirst = makeSingleflightTask(fileName: "c.js", hash: "1234abcd", url: url)
        let crcSecond = makeSingleflightTask(fileName: "d.js", hash: "1234abcd", url: url)

        let groups = CapgoUpdater.groupManifestTasks([first, crcFirst, second, crcSecond], sessionKey: "", isEncrypted: false)

        XCTAssertEqual(groups.count, 3)
        XCTAssertEqual(groups[0].map(\.fileName), ["a.js", "b.js"])
        XCTAssertEqual(groups[1].map(\.fileName), ["c.js"])
        XCTAssertEqual(groups[2].map(\.fileName), ["d.js"])
    }
}
