import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

/// Interrupted zip downloads continue from the bytes already on disk, on a real loopback transport.
final class ZipResumeTests: XCTestCase {
    private final class RecordingUpdater: CapgoUpdater {
        private let lock = NSLock()
        private var actions: [String] = []
        var freeSpace: (() -> Int64)?

        override func sendStats(action: String, versionName _: String? = nil, oldVersionName _: String? = "") {
            record(action)
        }

        override func sendStats(action: String, versionName _: String?, oldVersionName _: String?, metadata _: [String: String]) {
            record(action)
        }

        override func availableDiskSpaceBytes(for path: String) throws -> Int64? {
            try freeSpace?() ?? super.availableDiskSpaceBytes(for: path)
        }

        private func record(_ action: String) {
            lock.lock()
            actions.append(action)
            lock.unlock()
        }

        func count(_ action: String) -> Int {
            lock.lock()
            defer { lock.unlock() }
            return actions.filter { $0 == action }.count
        }
    }

    /// Serves `body`, honoring `Range`/`If-Range` like a CDN, and drops responses as told by `dropAt`.
    private final class FileServer {
        var body: Data
        var entityTag: String?
        var supportsRange = true
        /// Offsets in the file at which successive responses lose the connection.
        var dropAt: [Int] = []
        var chunkDelay: TimeInterval = 0.002
        private let lock = NSLock()

        init(body: Data) {
            self.body = body
        }

        func response(to request: LoopbackHTTPServer.RecordedRequest) -> LoopbackHTTPServer.Response {
            lock.lock()
            defer { lock.unlock() }
            var start = 0
            if supportsRange, let range = request.headers["range"], request.headers["if-range"].map({ $0 == entityTag }) ?? true {
                start = Int(range.dropFirst("bytes=".count).dropLast()) ?? 0
            }
            guard start < body.count else {
                return .init(status: 416, body: Data(), headers: ["Content-Range": "bytes */\(body.count)"])
            }
            var response = LoopbackHTTPServer.Response(status: start > 0 ? 206 : 200, body: Data(body.dropFirst(start)))
            response.headers["ETag"] = entityTag
            if start > 0 {
                response.headers["Content-Range"] = "bytes \(start)-\(body.count - 1)/\(body.count)"
            }
            response.chunkSize = 64 * 1024
            response.chunkDelay = chunkDelay
            if !dropAt.isEmpty {
                response.truncateBodyAt = max(0, dropAt.removeFirst() - start)
            }
            return response
        }
    }

    /// About 2 MB. The payload is incompressible, so byte offsets in the archive stay predictable.
    private static let archive: Data = {
        var writer = TestZipWriter()
        writer.addFile("index.html", Data("<html>zip-resume</html>".utf8))
        var state: UInt64 = 42
        writer.addFile("assets/bundle.bin", Data((0..<2_000_000).map { _ in
            state = state &* 6_364_136_223_846_793_005 &+ 1_442_695_040_888_963_407
            return UInt8(truncatingIfNeeded: state >> 33)
        }))
        return writer.build()
    }()

    // swiftlint:disable implicitly_unwrapped_optional
    private var server: LoopbackHTTPServer!
    private var updater: RecordingUpdater!
    private var files: FileServer!
    // swiftlint:enable implicitly_unwrapped_optional
    private var version = ""
    private var checksum = ""
    private var statsDir = FileManager.default.temporaryDirectory
    private let cacheFolder = (FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
                                ?? FileManager.default.temporaryDirectory).appendingPathComponent("capgo_downloads")

    override func setUpWithError() throws {
        try super.setUpWithError()
        if let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first {
            try FileManager.default.createDirectory(at: documents, withIntermediateDirectories: true)
        }
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        removePartials()
        CryptoCipher.setLogger(Logger(withTag: "zip-resume-tests", options: Logger.Options(level: .silent)))
        server = try LoopbackHTTPServer()
        statsDir = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-stats-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: statsDir, withIntermediateDirectories: true)
        updater = makeUpdater()
        version = UUID().uuidString

        serve(Self.archive)
    }

    override func tearDownWithError() throws {
        updater.resetIncompleteDownloadRetryCount(version: version)
        for info in updater.list(raw: true) where info.getVersionName() == version {
            _ = updater.delete(id: info.getId())
            _ = updater.saveBundleInfo(id: info.getId(), bundle: nil)
        }
        updater.shutdown()
        updater = nil
        server.drain(timeout: 0.25)
        server.stop()
        server = nil
        removePartials()
        try? FileManager.default.removeItem(at: statsDir)
        try super.tearDownWithError()
    }

    private func makeUpdater() -> RecordingUpdater {
        let updater = RecordingUpdater()
        updater.setLogger(Logger(withTag: "zip-resume-tests", options: Logger.Options(level: .silent)))
        updater.timeout = 5
        updater.httpsOnly = false
        updater.pendingStatsDirectoryOverride = statsDir
        return updater
    }

    private func serve(_ body: Data) {
        checksum = CryptoCipher.sha256Hex(body)
        let files = FileServer(body: body)
        self.files = files
        server.respond { files.response(to: $0) }
    }

    private func partials() -> [URL] {
        ((try? FileManager.default.contentsOfDirectory(at: cacheFolder, includingPropertiesForKeys: nil)) ?? [])
            .filter { $0.lastPathComponent.hasPrefix("partial_zip_") }
    }

    private func removePartials() {
        partials().forEach { try? FileManager.default.removeItem(at: $0) }
    }

    private func size(_ file: URL?) -> Int {
        file.flatMap { try? Data(contentsOf: $0).count } ?? -1
    }

    private var url: URL { server.baseURL.appendingPathComponent("bundle.zip") }

    private func download(_ updater: CapgoUpdater? = nil, url: URL? = nil) throws -> BundleInfo {
        try (updater ?? self.updater).downloadVerified(
            url: url ?? self.url, version: version, sessionKey: "", expectedChecksum: checksum
        )
    }

    /// Downloads off the main thread, like the plugin does, so progress events keep their order.
    private func downloadInBackground() throws -> BundleInfo {
        let done = expectation(description: "download finished")
        var result: Result<BundleInfo, Error>?
        DispatchQueue.global(qos: .userInitiated).async { [self] in
            let outcome = Result { try download() }
            DispatchQueue.main.async {
                result = outcome
                done.fulfill()
            }
        }
        wait(for: [done], timeout: 20)
        return try XCTUnwrap(result).get()
    }

    /// Puts bytes on disk like an attempt whose app was killed: nothing ran after the last write.
    private func plantPartial(_ data: Data, entityTag: String? = nil) throws {
        let partial = cacheFolder.appendingPathComponent(
            CapgoUpdater.zipPartialFileName(url: url, version: version, wireSha256: checksum)
        )
        try data.write(to: partial)
        CapgoUpdater.storeEntityTag(entityTag, at: partial)
    }

    private func sentRanges() -> [String?] {
        server.requests.map { $0.headers["range"] }
    }

    private func assertInstalled(_ bundle: BundleInfo, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertEqual(bundle.getChecksum(), checksum, file: file, line: line)
        XCTAssertEqual(bundle.getStatus(), BundleStatus.PENDING.storedValue, file: file, line: line)
        XCTAssertTrue(updater.isBundleOnDisk(id: bundle.getId()), file: file, line: line)
        XCTAssertTrue(partials().isEmpty, "a finished download leaves no partial", file: file, line: line)
        XCTAssertFalse(updater.isIntegrityBlockedVersion(version: version), file: file, line: line)
        XCTAssertEqual(updater.count("checksum_fail"), 0, file: file, line: line)
    }

    func testRepeatedDropsContinueWhereTheyStopped() throws {
        // Disable inline retries so this test explicitly verifies cross-attempt resume across separate calls.
        updater.zipInlineRetryMaxRetries = 0
        files.entityTag = "\"v1\""
        files.dropAt = [files.body.count / 2, files.body.count * 8 / 10]
        var offsets = [0]
        var percents: [[Int]] = [[]]
        // Events arrive on the main thread, where this test also runs.
        updater.notifyDownloadRaw = { _, percent, _, _ in percents[percents.count - 1].append(percent) }
        for attempt in 1...2 {
            XCTAssertThrowsError(try downloadInBackground()) { XCTAssertFalse($0 is ObjectSavableError, "\($0)") }
            XCTAssertEqual(partials().count, 1)
            offsets.append(size(partials().first))
            percents.append([])
            let errors = updater.list(raw: true).filter { $0.getVersionName() == version && $0.isErrorStatus() }
            XCTAssertEqual(errors.count, attempt, "each failed attempt keeps its ERROR record")
            XCTAssertTrue(errors.allSatisfy { updater.isInterruptedDownloadBundle(bundleId: $0.getId()) })
        }
        assertInstalled(try downloadInBackground())

        XCTAssertGreaterThan(offsets[1], files.body.count / 4)
        XCTAssertGreaterThan(offsets[2], offsets[1])
        XCTAssertEqual(sentRanges(), [nil, "bytes=\(offsets[1])-", "bytes=\(offsets[2])-"])
        XCTAssertEqual(server.requests.map { $0.headers["if-range"] }, [nil, "\"v1\"", "\"v1\""])
        XCTAssertEqual(updater.count("download_zip_start"), 3)
        XCTAssertEqual(updater.count("download_zip_complete"), 1)
        for attempt in percents {
            XCTAssertEqual(attempt.first, 0)
            XCTAssertEqual(attempt, attempt.sorted())
        }
        XCTAssertEqual(percents.last?.last, 100)
    }

    /// The overall limit ends every attempt early; the bytes it received must still count.
    func testOverallTimeoutOnSlowLinkCompletesOnALaterAttempt() throws {
        files.chunkDelay = 0.05 // about 1.6 s for the whole file
        updater.downloadOverallTimeoutOverride = 1
        XCTAssertThrowsError(try download()) { XCTAssertEqual(($0 as NSError).code, NSURLErrorTimedOut) }
        XCTAssertGreaterThan(size(partials().first), 0)
        var installed: BundleInfo?
        for _ in 0..<5 where installed == nil {
            installed = try? download()
        }
        assertInstalled(try XCTUnwrap(installed))
        XCTAssertEqual(sentRanges().compactMap { $0 }.count, server.requests.count - 1)
    }

    func testPartialOfAKilledAppIsResumedWithAnotherSignedURL() throws {
        try plantPartial(files.body.prefix(1_500_000))
        assertInstalled(try download(url: XCTUnwrap(URL(string: url.absoluteString + "?X-Signature=other"))))
        XCTAssertEqual(sentRanges(), ["bytes=1500000-"])
        XCTAssertNil(server.requests[0].headers["if-range"])
    }

    func testCompletePartialIsVerifiedWithoutDownloadingAgain() throws {
        try plantPartial(files.body)
        assertInstalled(try download())
        XCTAssertEqual(sentRanges(), ["bytes=\(files.body.count)-"])
    }

    func testServerWithoutRangeSupportRestartsInOneRequest() throws {
        files.supportsRange = false
        try plantPartial(files.body.prefix(1_500_000))
        assertInstalled(try download())
        XCTAssertEqual(server.requests.count, 1)
    }

    func testChangedEntityTagRestartsInOneRequest() throws {
        files.entityTag = "\"new\""
        try plantPartial(Data(repeating: 7, count: 1_500_000), entityTag: "\"old\"")
        assertInstalled(try download())
        XCTAssertEqual(server.requests.map { $0.headers["if-range"] }, ["\"old\""])
    }

    func testCorruptedPartialGetsOneCleanDownloadAndDoesNotBlockTheVersion() throws {
        try plantPartial(Data(repeating: 7, count: 1_500_000))
        assertInstalled(try download())
        XCTAssertEqual(sentRanges(), ["bytes=1500000-", nil])
        XCTAssertEqual(updater.count("download_zip_start"), 1)
    }

    func testWrongFileStillFailsTheChecksumAfterTheCleanDownload() throws {
        try plantPartial(files.body.prefix(1_500_000))
        files.body[1_900_000] ^= 1
        XCTAssertThrowsError(try download()) { XCTAssertEqual($0 as? ObjectSavableError, .checksum) }
        XCTAssertEqual(sentRanges(), ["bytes=1500000-", nil])
        XCTAssertEqual(updater.count("checksum_fail"), 1)
        XCTAssertTrue(updater.isIntegrityBlockedVersion(version: version))
        XCTAssertTrue(partials().isEmpty)

        // A fresh file that fails is judged at once, without a second download.
        updater.resetIncompleteDownloadRetryCount(version: version)
        XCTAssertThrowsError(try download()) { XCTAssertEqual($0 as? ObjectSavableError, .checksum) }
        XCTAssertEqual(server.requests.count, 3)
        XCTAssertEqual(updater.count("checksum_fail"), 2)
        XCTAssertTrue(updater.isIntegrityBlockedVersion(version: version))
    }

    func testUnusableRangeResponsesRestartOnce() throws {
        let body = files.body
        let rejected: [LoopbackHTTPServer.Response] = [
            .init(status: 206, body: Data(body.dropFirst(10)), headers: ["Content-Range": "bytes 10-\(body.count - 1)/\(body.count)"]),
            .init(status: 206, body: Data(body.dropFirst(1_500_000).prefix(10)), headers: ["Content-Range": "bytes 1500000-1500009/\(body.count)"]),
            .init(status: 206, body: Data(body.dropFirst(1_500_000))),
            .init(status: 416, body: Data(), headers: ["Content-Range": "bytes */1000"]),
            .init(status: 416, body: Data())
        ]
        for response in rejected {
            let before = server.requests.count
            server.respond { $0.headers["range"] == nil ? .init(status: 200, body: body) : response }
            try plantPartial(body.prefix(1_500_000))
            assertInstalled(try download())
            XCTAssertEqual(Array(sentRanges().dropFirst(before)), ["bytes=1500000-", nil])
        }
    }

    func testInterruptedRangeRejectionsRestartOnceFromZero() throws {
        updater.downloadInactivityTimeoutOverride = 1
        let body = files.body
        let headers = ["Content-Range": "bytes */1000", "Content-Type": "application/octet-stream"]
        let errorBody = Data(repeating: 1, count: 32_768)
        let responses: [LoopbackHTTPServer.Response] = [
            .init(status: 416, body: errorBody, headers: headers, truncateBodyAt: 16_384),
            .init(status: 416, body: errorBody, headers: headers, chunkSize: 16_384, chunkDelay: 3)
        ]
        for response in responses {
            let before = server.requests.count
            server.respond { $0.headers["range"] == nil ? .init(status: 200, body: body) : response }
            try plantPartial(body.prefix(1_500_000))
            assertInstalled(try download())
            XCTAssertEqual(Array(sentRanges().dropFirst(before)), ["bytes=1500000-", nil])
        }
    }

    func testInterruptedSecond416DiscardsPartialAndDefersCleanDownload() throws {
        updater.zipInlineRetryDelayOverride = { _ in 0 }
        let body = files.body
        try plantPartial(body.prefix(1_500_000))
        server.respond { request in
            guard let range = request.headers["range"] else {
                return .init(status: 200, body: body, truncateBodyAt: 524_288, chunkSize: 64 * 1024, chunkDelay: 0.002)
            }
            return .init(
                status: 416, body: Data(repeating: 1, count: 32_768),
                headers: ["Content-Range": "bytes */1000", "Content-Type": "application/octet-stream"],
                truncateBodyAt: range == "bytes=1500000-" ? nil : 16_384
            )
        }
        XCTAssertThrowsError(try download()) { XCTAssertEqual(($0 as NSError).code, 416) }
        XCTAssertEqual(sentRanges(), ["bytes=1500000-", nil, "bytes=524288-"])
        XCTAssertTrue(partials().isEmpty)
        XCTAssertFalse(updater.isIntegrityBlockedVersion(version: version))
        serve(body)
        assertInstalled(try download())
        XCTAssertNil(server.requests.last?.headers["range"])
    }

    func testShutdownAtBackoffStopsRetryAndKeepsPartial() throws {
        try plantPartial(files.body.prefix(1_000_000))
        server.respond { _ in .init(status: 503, body: Data("busy".utf8)) }
        var retries: [Int] = []
        updater.zipInlineRetryDelayOverride = { [weak updater] attempt in
            retries.append(attempt)
            updater?.shutdown()
            return 0.25
        }
        XCTAssertThrowsError(try download()) { XCTAssertEqual(($0 as NSError).code, 503) }
        XCTAssertEqual(retries, [1])
        XCTAssertEqual(sentRanges(), ["bytes=1000000-"])
        XCTAssertEqual(partials().map { size($0) }, [1_000_000])
    }

    func testTimeoutBeforeHeadersDefersRetryAndKeepsPartial() throws {
        updater.downloadInactivityTimeoutOverride = 1
        updater.zipInlineRetryDelayOverride = { _ in 0 }
        try plantPartial(files.body.prefix(1_000_000))
        server.respond { _ in
            .init(status: 416, body: Data(), waitBeforeResponse: { false }, waitBeforeResponseTimeout: 3)
        }
        XCTAssertThrowsError(try download()) { XCTAssertEqual(($0 as NSError).code, NSURLErrorTimedOut) }
        XCTAssertEqual(sentRanges(), ["bytes=1000000-"])
        XCTAssertEqual(partials().map { size($0) }, [1_000_000])
    }

    func testRejectedRangeWithRetryAfterDiscardsPartialWithoutRestart() throws {
        try plantPartial(files.body.prefix(1_500_000))
        server.respond { _ in .init(status: 416, body: Data(), headers: ["Retry-After": "120"]) }
        XCTAssertThrowsError(try download()) { XCTAssertEqual(($0 as NSError).code, 416) }
        XCTAssertEqual(sentRanges(), ["bytes=1500000-"])
        XCTAssertTrue(partials().isEmpty)
    }

    func testMalformedContentRangesRestartOnce() throws {
        let body = files.body
        let end = body.count - 1
        for header in [
            "bytes 1500000-\(end)/\(Int64.min)", "bytes 1500000-\(end)/+\(body.count)", "bytes 1500000-\(end)/unknown",
            "bytes 1500000-\(end)/0", "bytes +1500000-\(end)/\(body.count)", "bytes 1500000-\(end)/\(body.count)/\(body.count)"
        ] {
            let before = server.requests.count
            server.respond { request in
                request.headers["range"] == nil
                    ? .init(status: 200, body: body)
                    : .init(status: 206, body: Data(body.dropFirst(1_500_000)), headers: ["Content-Range": header])
            }
            try plantPartial(body.prefix(1_500_000))
            assertInstalled(try download())
            XCTAssertEqual(Array(sentRanges().dropFirst(before)), ["bytes=1500000-", nil], header)
        }
    }

    func testContinuationMustMatchTheResponseLength() throws {
        func continues(_ range: String, _ length: String?) throws -> Bool {
            var headers = ["Content-Range": range]
            headers["Content-Length"] = length
            let response = HTTPURLResponse(url: url, statusCode: 206, httpVersion: "HTTP/1.1", headerFields: headers)
            return CapgoUpdater.isContinuation(try XCTUnwrap(response), of: 5)
        }
        XCTAssertTrue(try continues("bytes 5-9/10", "5"))
        XCTAssertTrue(try continues("bytes 5-9/10", nil), "a chunked response has no length")
        XCTAssertTrue(try continues("bytes 5-9/*", "5"))
        XCTAssertFalse(try continues("bytes 5-9/10", "3"))
        XCTAssertFalse(try continues("bytes 5-9/*", "6"))
        XCTAssertFalse(try continues("bytes 5-9/10", "-5"))
        XCTAssertFalse(try continues("bytes 5-8/10", "4"))
        XCTAssertFalse(try continues("bytes 5-\(Int64.max)/*", "5"))
    }

    func testHttpErrorsKeepThePartialOnlyWhenTheyAreTemporary() throws {
        updater.zipInlineRetryDelayOverride = { _ in 0 }
        for (status, kept, expectedRequests) in [(404, false, 1), (410, false, 1), (403, false, 1), (429, true, 1), (503, true, 3)] {
            let before = server.requests.count
            try plantPartial(files.body.prefix(1_500_000))
            server.respond { _ in .init(status: status, body: Data("error".utf8)) }
            XCTAssertThrowsError(try download()) { XCTAssertEqual(($0 as NSError).code, status) }
            XCTAssertEqual(partials().map { size($0) }, kept ? [1_500_000] : [], "HTTP \(status)")
            XCTAssertEqual(server.requests.count - before, expectedRequests, "HTTP \(status)")
        }
    }

    func testDownloadWithoutChecksumNeverResumes() throws {
        files.dropAt = [files.body.count / 2]
        XCTAssertThrowsError(try updater.download(url: url, version: version, sessionKey: ""))
        XCTAssertTrue(partials().isEmpty)
        _ = try updater.download(url: url, version: version, sessionKey: "")
        XCTAssertEqual(sentRanges(), [nil, nil])
    }

    func testConcurrentDownloadsOfOneVersionDoNotShareThePartial() throws {
        files.chunkDelay = 0.02
        try plantPartial(files.body.prefix(500_000))
        let updaters = [makeUpdater(), makeUpdater(), makeUpdater()]
        defer { updaters.forEach { $0.shutdown() } }
        let lock = NSLock()
        var checksums: [String] = []
        DispatchQueue.concurrentPerform(iterations: updaters.count) { index in
            let bundle = try? download(updaters[index])
            lock.lock()
            checksums.append(bundle?.getChecksum() ?? "failed")
            lock.unlock()
        }
        XCTAssertEqual(checksums, Array(repeating: checksum, count: updaters.count))
        XCTAssertEqual(sentRanges().compactMap { $0 }, ["bytes=500000-"])
        XCTAssertTrue(partials().isEmpty)
    }

    func testPartialsExpireAndAreBounded() throws {
        func plant(_ name: String, age: TimeInterval) throws -> URL {
            let file = cacheFolder.appendingPathComponent("partial_zip_\(name).tmp")
            try Data([1]).write(to: file)
            try FileManager.default.setAttributes([.modificationDate: Date().addingTimeInterval(-age)], ofItemAtPath: file.path)
            return file
        }
        let expired = try plant("expired", age: CapgoUpdater.zipPartialMaxAge + 60)
        let recent = try plant("recent", age: 2 * 3600)
        updater.cleanupOrphanedTempFolders(threadToCheck: nil)
        XCTAssertFalse(FileManager.default.fileExists(atPath: expired.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: recent.path), "launch cleanup must not end a resume after one hour")

        for index in 0..<4 {
            _ = try plant("other\(index)", age: Double(index))
        }
        updater.zipInlineRetryDelayOverride = { _ in 0 }
        files.dropAt = [files.body.count / 2, files.body.count * 2 / 3, files.body.count * 3 / 4]
        XCTAssertThrowsError(try download())
        XCTAssertEqual(partials().count, CapgoUpdater.maxZipPartials)
    }

    func testExpiredPartialIsNotResumedByItsOwnRetry() throws {
        try plantPartial(files.body.prefix(1_500_000))
        let partial = try XCTUnwrap(partials().first)
        let old = Date().addingTimeInterval(-CapgoUpdater.zipPartialMaxAge - 3600)
        try FileManager.default.setAttributes([.modificationDate: old], ofItemAtPath: partial.path)
        assertInstalled(try download())
        XCTAssertEqual(sentRanges(), [nil])
    }

    func testOverlappingFailuresLeaveOnePartial() throws {
        let body = files.body
        let server = try XCTUnwrap(self.server)
        // Each connection drops only after both downloads own their partial.
        server.respond { _ in
            .init(
                status: 200, body: body, truncateBodyAt: 1_000_000, chunkSize: 500_000, chunkDelay: 0.05,
                waitBeforeContinuingBody: { server.requests.count >= 2 }, waitBeforeContinuingBodyTimeout: 10
            )
        }
        let versions = [version + "-a", version + "-b"]
        let updaters = [makeUpdater(), makeUpdater()]
        updaters.forEach { $0.zipInlineRetryMaxRetries = 0 }
        defer {
            for (updater, version) in zip(updaters, versions) {
                updater.resetIncompleteDownloadRetryCount(version: version)
                for info in updater.list(raw: true) where info.getVersionName() == version {
                    _ = updater.saveBundleInfo(id: info.getId(), bundle: nil)
                }
                updater.shutdown()
            }
        }
        DispatchQueue.concurrentPerform(iterations: 2) { index in
            let bundle = try? updaters[index].downloadVerified(
                url: url, version: versions[index], sessionKey: "", expectedChecksum: checksum
            )
            XCTAssertNil(bundle)
        }
        XCTAssertEqual(server.requests.count, 2)
        XCTAssertEqual(partials().count, CapgoUpdater.maxZipPartials)
        XCTAssertGreaterThan(size(partials().first), 0)
    }

    func testPartialsAreGivenUpBeforeAnUpdateIsRefusedForDiskSpace() throws {
        try plantPartial(files.body.prefix(1_500_000))
        updater.freeSpace = { [weak self] in self?.partials().isEmpty == false ? 0 : Int64.max }
        assertInstalled(try download())
        XCTAssertEqual(sentRanges(), [nil])
    }

    func testEncryptedBundleResumes() throws {
        for directory in try CliCryptoFixtureTests.fixtureDirectories() {
            let json = try JSONSerialization.jsonObject(with: Data(contentsOf: directory.appendingPathComponent("cli-crypto.json")))
            let fixture = try XCTUnwrap(json as? [String: Any])
            let entry = try XCTUnwrap((fixture["bundles"] as? [[String: Any]])?.first)
            let signedChecksum = try XCTUnwrap(entry["checksum"] as? String)
            let encrypted = try Data(contentsOf: directory.appendingPathComponent(try XCTUnwrap(entry["encrypted"] as? String)))
            updater.setPublicKey(try XCTUnwrap(fixture["publicKey"] as? String))
            serve(encrypted)
            let intact = Data(encrypted.prefix(encrypted.count / 2))
            var corrupted = intact
            corrupted[0] ^= 1
            let resume: String? = "bytes=\(intact.count)-"
            for (partial, ranges) in [(intact, [resume]), (corrupted, [resume, nil])] {
                let before = server.requests.count
                try plantPartial(partial)
                let bundle = try updater.downloadVerified(
                    url: url, version: version, sessionKey: try XCTUnwrap(entry["ivSessionKey"] as? String), expectedChecksum: signedChecksum
                )
                XCTAssertEqual(bundle.getChecksum(), entry["sha256"] as? String)
                XCTAssertEqual(Array(sentRanges().dropFirst(before)), ranges)
                XCTAssertFalse(updater.isIntegrityBlockedVersion(version: version))
                XCTAssertTrue(partials().isEmpty)
            }
        }
    }

    func testPartialIdentityAndContentRangeParsing() throws {
        func name(_ url: String, _ version: String = "1.0.0", _ sha: String = "aa") throws -> String {
            CapgoUpdater.zipPartialFileName(url: try XCTUnwrap(URL(string: url)), version: version, wireSha256: sha)
        }
        let base = try name("https://cdn.example.com/a.zip?sig=1")
        XCTAssertEqual(base, try name("https://cdn.example.com/a.zip?sig=2&expires=3", "1.0.0", "AA"))
        XCTAssertNotEqual(base, try name("https://cdn.example.com/b.zip?sig=1"))
        XCTAssertNotEqual(base, try name("https://cdn.example.com/a.zip?sig=1", "1.0.1"))
        XCTAssertNotEqual(base, try name("https://cdn.example.com/a.zip?sig=1", "1.0.0", "bb"))
        XCTAssertNil(try name("https://cdn.example.com/a.zip", "../../x").range(of: "/"))
        XCTAssertFalse(CapgoUpdater.isStaleUpdaterTempFileName(base), "partials have their own expiry")

        XCTAssertEqual(CapgoUpdater.parseContentRange("bytes 5-9/10"), .init(start: 5, end: 9, total: 10))
        XCTAssertEqual(CapgoUpdater.parseContentRange("bytes 5-9/*"), .init(start: 5, end: 9))
        XCTAssertEqual(CapgoUpdater.parseContentRange("bytes */10"), .init(total: 10))
        for malformed in [
            "items 5-9/10", "bytes 5-9", "bytes 5-9/", "bytes 5-9/-10", "bytes 5-9/+10", "bytes 5-9/ten", "bytes 5-9/0",
            "bytes 5-9/9", "bytes 9-5/10", "bytes -5-9/10", "bytes +5-9/10", "bytes 5-9-9/10", "bytes 5--9/10", "bytes /10",
            "bytes */*", "bytes */0", "bytes */-1", "bytes 5-9/99999999999999999999", "bytes 5-9/\(Int64.min)", "bytes 5-9/١٠"
        ] {
            XCTAssertNil(CapgoUpdater.parseContentRange(malformed), malformed)
        }
        XCTAssertNil(CapgoUpdater.parseContentRange(nil))
    }

    func testOnlyStrongEntityTagsAreKept() throws {
        let file = cacheFolder.appendingPathComponent("partial_zip_etag.tmp")
        try Data([1]).write(to: file)
        CapgoUpdater.storeEntityTag("\"strong\"", at: file)
        XCTAssertEqual(CapgoUpdater.loadEntityTag(at: file), "\"strong\"")
        for invalid in [
            "W/\"weak\"", "\"unterminated", "\"", "plain", "\"one\", \"two\"", "\"a\"b\"", "\"sp ace\"", "\"line\n\"", "\"é\"",
            "\"" + String(repeating: "a", count: 1024) + "\""
        ] {
            CapgoUpdater.storeEntityTag("\"strong\"", at: file)
            CapgoUpdater.storeEntityTag(invalid, at: file)
            XCTAssertNil(CapgoUpdater.loadEntityTag(at: file), invalid)
        }
        let damaged = Array("\"unterminated".utf8)
        XCTAssertEqual(setxattr(file.path, "app.capgo.etag", damaged, damaged.count, 0, 0), 0)
        XCTAssertNil(CapgoUpdater.loadEntityTag(at: file), "a damaged stored tag is never sent")
    }

    func testInlineRetryRecoversSingleAndDoubleDropsOnFirstCall() throws {
        updater.zipInlineRetryDelayOverride = { _ in 0 }
        files.entityTag = "\"v-inline\""
        files.dropAt = [files.body.count / 3, files.body.count * 4 / 5]

        assertInstalled(try downloadInBackground())
        XCTAssertEqual(server.requests.count, 3)
        XCTAssertNil(server.requests[0].headers["range"])
        XCTAssertNotNil(server.requests[1].headers["range"])
        XCTAssertEqual(server.requests[1].headers["if-range"], "\"v-inline\"")
        XCTAssertEqual(server.requests[1].headers["accept-encoding"], "identity")
        XCTAssertNotNil(server.requests[2].headers["range"])
        XCTAssertEqual(server.requests[2].headers["if-range"], "\"v-inline\"")
        XCTAssertEqual(updater.count("download_zip_start"), 1)
        XCTAssertEqual(updater.count("download_zip_complete"), 1)
        let errors = updater.list(raw: true).filter { $0.getVersionName() == version && $0.isErrorStatus() }
        XCTAssertTrue(errors.isEmpty, "inline recovery must not record an ERROR bundle")
    }

    func testInlineRetryExhaustionPreservesPartialForNextAttempt() throws {
        updater.zipInlineRetryDelayOverride = { _ in 0 }
        files.entityTag = "\"v-exhaust\""
        files.dropAt = [files.body.count / 3, files.body.count / 2, files.body.count * 4 / 5]

        XCTAssertThrowsError(try download()) { XCTAssertFalse($0 is ObjectSavableError, "\($0)") }
        XCTAssertEqual(server.requests.count, 3)
        XCTAssertEqual(partials().count, 1)
        let preserved = size(partials().first)
        XCTAssertGreaterThan(preserved, files.body.count / 2)

        assertInstalled(try download())
        XCTAssertEqual(server.requests.count, 4)
        XCTAssertEqual(server.requests[3].headers["range"], "bytes=\(preserved)-")
        XCTAssertEqual(server.requests[3].headers["if-range"], "\"v-exhaust\"")
    }

    func testInlineRetryRecoversTransient503() throws {
        updater.zipInlineRetryDelayOverride = { _ in 0 }
        let body = files.body
        let lock = NSLock()
        var attempts = 0
        server.respond { _ in
            lock.lock()
            attempts += 1
            let current = attempts
            lock.unlock()
            return current == 1 ? .init(status: 503, body: Data("busy".utf8)) : .init(status: 200, body: body)
        }
        assertInstalled(try download())
        XCTAssertEqual(server.requests.count, 2)
        XCTAssertEqual(updater.count("download_zip_start"), 1)
    }

    func testInlineRetrySkips503WithRetryAfterAndPreservesPartial() throws {
        let withSeconds = HTTPURLResponse(url: url, statusCode: 503, httpVersion: "HTTP/1.1", headerFields: ["Retry-After": "30"])
        let withDate = HTTPURLResponse(
            url: url,
            statusCode: 503,
            httpVersion: "HTTP/1.1",
            headerFields: ["Retry-After": "Wed, 21 Oct 2026 07:28:00 GMT"]
        )
        let withBlank = HTTPURLResponse(url: url, statusCode: 503, httpVersion: "HTTP/1.1", headerFields: ["Retry-After": "   "])
        let withoutHeader = HTTPURLResponse(url: url, statusCode: 503, httpVersion: "HTTP/1.1", headerFields: nil)
        XCTAssertTrue(CapgoUpdater.hasRetryAfterHeader(withSeconds))
        XCTAssertTrue(CapgoUpdater.hasRetryAfterHeader(withDate))
        XCTAssertFalse(CapgoUpdater.hasRetryAfterHeader(withBlank))
        XCTAssertFalse(CapgoUpdater.hasRetryAfterHeader(withoutHeader))
        XCTAssertFalse(CapgoUpdater.hasRetryAfterHeader(nil))

        updater.zipInlineRetryDelayOverride = { _ in 0 }
        try plantPartial(files.body.prefix(1_000_000))
        server.respond { _ in .init(status: 503, body: Data("busy".utf8), headers: ["Retry-After": "30"]) }

        XCTAssertThrowsError(try download()) { XCTAssertEqual(($0 as NSError).code, 503) }
        XCTAssertEqual(server.requests.count, 1, "503 with Retry-After must skip inline retries")
        XCTAssertEqual(partials().map { size($0) }, [1_000_000], "503 with Retry-After must preserve the partial")
    }

    func testInterruptedErrorBodiesRespectPartialRetentionAfterHeaders() throws {
        updater.downloadInactivityTimeoutOverride = 1
        updater.zipInlineRetryDelayOverride = { _ in 0 }
        let body = Data(repeating: 1, count: 32_768)
        for (status, stalled, keep) in [(404, true, false), (410, false, false), (429, true, true), (408, false, true), (503, false, true)] {
            let before = server.requests.count
            try plantPartial(files.body.prefix(1_000_000))
            server.respond { _ in
                .init(
                    status: status, body: body,
                    headers: ["Content-Type": "application/octet-stream", "Retry-After": "120"],
                    truncateBodyAt: stalled ? nil : 16_384, chunkSize: 16_384, chunkDelay: 3
                )
            }
            XCTAssertThrowsError(try download()) { error in
                if stalled {
                    XCTAssertEqual((error as NSError).code, NSURLErrorTimedOut)
                }
            }
            XCTAssertEqual(server.requests.count - before, 1, "HTTP \(status)")
            XCTAssertEqual(partials().map { size($0) }, keep ? [1_000_000] : [], "HTTP \(status)")
        }
    }

    func testStalledErrorBodiesRespectHTTPRetryExclusions() throws {
        try assertStalledErrorBodiesDoNotRetry(headers: [:])
    }

    func testStalledJSONErrorBodiesRespectHTTPRetryExclusions() throws {
        try assertStalledErrorBodiesDoNotRetry(headers: ["Content-Type": "application/json"])
    }

    private func assertStalledErrorBodiesDoNotRetry(headers: [String: String]) throws {
        updater.zipInlineRetryDelayOverride = { _ in 0 }
        updater.downloadInactivityTimeoutOverride = 1
        for status in [503, 429, 404] {
            let before = server.requests.count
            let fields = status == 503 ? headers.merging(["Retry-After": "120"]) { _, new in new } : headers
            server.respond { _ in
                .init(
                    status: status, body: Data("busy".utf8),
                    headers: fields,
                    chunkSize: 1, chunkDelay: 3
                )
            }
            XCTAssertThrowsError(try download()) { XCTAssertEqual(($0 as NSError).code, NSURLErrorTimedOut) }
            XCTAssertEqual(server.requests.count - before, 1, "Stalled HTTP \(status) must not retry inline")
        }
    }

    func testInlineRetryBackoffDelayAppliesBoundedJitter() {
        XCTAssertEqual(CapgoUpdater.computeZipInlineRetryDelay(baseDelay: 0, retryAttempt: 1), 0)
        XCTAssertEqual(CapgoUpdater.computeZipInlineRetryDelay(baseDelay: 0.25, retryAttempt: 0), 0)

        var attempt1Values = Set<Int>()
        var attempt2Values = Set<Int>()
        for _ in 0..<64 {
            let delay1 = CapgoUpdater.computeZipInlineRetryDelay(baseDelay: 0.25, retryAttempt: 1)
            XCTAssertGreaterThanOrEqual(delay1, 0.20)
            XCTAssertLessThanOrEqual(delay1, 0.30)
            attempt1Values.insert(Int((delay1 * 10_000).rounded()))

            let delay2 = CapgoUpdater.computeZipInlineRetryDelay(baseDelay: 0.25, retryAttempt: 2)
            XCTAssertGreaterThanOrEqual(delay2, 0.40)
            XCTAssertLessThanOrEqual(delay2, 0.60)
            attempt2Values.insert(Int((delay2 * 10_000).rounded()))
        }
        XCTAssertGreaterThan(attempt1Values.count, 1)
        XCTAssertGreaterThan(attempt2Values.count, 1)
    }

    func testInlineRetrySkipsWhenRemainingOverallTimeoutCannotFitBackoff() throws {
        files.dropAt = [files.body.count / 2]
        updater.downloadOverallTimeoutOverride = 1.0
        updater.zipInlineRetryDelayOverride = { _ in 2.0 }
        let started = ProcessInfo.processInfo.systemUptime
        XCTAssertThrowsError(try download())
        XCTAssertLessThan(ProcessInfo.processInfo.systemUptime - started, 1.5)
        XCTAssertEqual(server.requests.count, 1)
        XCTAssertEqual(partials().count, 1)
    }

    func testSecondBadResumeInOneAttemptDoesNotBlockTheVersion() throws {
        updater.zipInlineRetryDelayOverride = { _ in 0 }
        let body = files.body
        let half = body.count / 2
        let tail = Data(repeating: 9, count: body.count - half)
        let lock = NSLock()
        var count = 0
        server.respond { request in
            lock.lock()
            count += 1
            let current = count
            lock.unlock()
            switch current {
            case 1, 3:
                let start = Int(request.headers["range"]?.dropFirst(6).dropLast() ?? "0") ?? 0
                return .init(
                    status: 206, body: current == 1 ? Data(body.dropFirst(start)) : Data(tail.suffix(body.count - start)),
                    headers: ["Content-Range": "bytes \(start)-\(body.count - 1)/\(body.count)"]
                )
            case 2:
                return .init(status: 200, body: body, truncateBodyAt: half, chunkSize: 64 * 1024, chunkDelay: 0.002)
            default:
                return .init(status: 200, body: body)
            }
        }
        try plantPartial(Data(repeating: 1, count: half))
        XCTAssertThrowsError(try download()) { XCTAssertFalse($0 is ObjectSavableError, "\($0)") }
        XCTAssertEqual(server.requests.count, 3)
        XCTAssertFalse(updater.isIntegrityBlockedVersion(version: version))
        XCTAssertEqual(updater.count("checksum_fail"), 0)
        XCTAssertTrue(partials().isEmpty)
        assertInstalled(try download())
        XCTAssertNil(server.requests[3].headers["range"])
    }

    deinit {
        // SwiftLint required_deinit; no owned resources to release.
    }
}
