import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

/// Guards around resumable zip downloads: the fresh path stays as it was before resuming existed, and no mix of
/// faults can install wrong bytes or block a version because of a bad resume.
final class ZipResumeFaultTests: XCTestCase {
    private final class TracingUpdater: CapgoUpdater {
        private let lock = NSLock()
        private var recorded: [String] = []
        var extractionFreeSpace: () -> Int64 = { Int64.max }

        var stats: [String] {
            lock.lock()
            defer { lock.unlock() }
            return recorded
        }

        override func sendStats(action: String, versionName _: String? = nil, oldVersionName _: String? = "") {
            record(action)
        }

        override func sendStats(action: String, versionName _: String?, oldVersionName _: String?, metadata: [String: String]) {
            record(action + "[" + metadata.keys.sorted().joined(separator: ",") + "]")
        }

        override func availableDiskSpaceBytes(for path: String) throws -> Int64? {
            stats.contains("transfer") ? extractionFreeSpace() : Int64.max
        }

        func record(_ event: String) {
            lock.lock()
            recorded.append(event)
            lock.unlock()
        }
    }

    /// SplitMix64: the same seed replays the same faults.
    private struct SeededGenerator: RandomNumberGenerator {
        var state: UInt64

        mutating func next() -> UInt64 {
            state = state &+ 0x9E37_79B9_7F4A_7C15
            var mixed = state
            mixed = (mixed ^ (mixed >> 30)) &* 0xBF58_476D_1CE4_E5B9
            mixed = (mixed ^ (mixed >> 27)) &* 0x94D0_49BB_1331_11EB
            return mixed ^ (mixed >> 31)
        }
    }

    // swiftlint:disable:next implicitly_unwrapped_optional
    private var server: LoopbackHTTPServer!
    private var updaters: [TracingUpdater] = []
    private var statsDir = FileManager.default.temporaryDirectory
    private let cacheFolder = (FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
                                ?? FileManager.default.temporaryDirectory).appendingPathComponent("capgo_downloads")
    private var url: URL { server.baseURL.appendingPathComponent("bundle.zip") }

    override func setUpWithError() throws {
        try super.setUpWithError()
        if let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first {
            try FileManager.default.createDirectory(at: documents, withIntermediateDirectories: true)
        }
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        temporaryFiles().forEach { try? FileManager.default.removeItem(at: $0) }
        CryptoCipher.setLogger(Logger(withTag: "zip-fault-tests", options: Logger.Options(level: .silent)))
        server = try LoopbackHTTPServer()
        statsDir = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-stats-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: statsDir, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        updaters.forEach { $0.shutdown() }
        updaters = []
        server.drain(timeout: 0.25)
        server.stop()
        server = nil
        temporaryFiles().forEach { try? FileManager.default.removeItem(at: $0) }
        try? FileManager.default.removeItem(at: statsDir)
        try super.tearDownWithError()
    }

    private func makeUpdater() -> TracingUpdater {
        let updater = TracingUpdater()
        updater.setLogger(Logger(withTag: "zip-fault-tests", options: Logger.Options(level: .silent)))
        updater.timeout = 5
        updater.httpsOnly = false
        updater.pendingStatsDirectoryOverride = statsDir
        updaters.append(updater)
        return updater
    }

    private func temporaryFiles() -> [URL] {
        ((try? FileManager.default.contentsOfDirectory(at: cacheFolder, includingPropertiesForKeys: nil)) ?? []).filter { file in
            ["package_", "update_", "partial_zip_"].contains { file.lastPathComponent.hasPrefix($0) }
        }
    }

    private func partials() -> [URL] {
        temporaryFiles().filter { $0.lastPathComponent.hasPrefix("partial_zip_") }
    }

    private func forget(_ version: String, _ updater: CapgoUpdater) {
        updater.resetIncompleteDownloadRetryCount(version: version)
        for info in updater.list(raw: true) where info.getVersionName() == version {
            _ = updater.delete(id: info.getId())
            _ = updater.saveBundleInfo(id: info.getId(), bundle: nil)
        }
    }

    deinit {
        // SwiftLint required_deinit; no owned resources to release.
    }
}

// MARK: - Fresh path

extension ZipResumeFaultTests {

    /// Everything a fresh attempt shows to the server, the app and the retry accounting, as one line.
    private func traceFreshAttempt(
        checksum: String,
        configure: (TracingUpdater) -> Void = { _ in },
        response: @escaping (LoopbackHTTPServer.RecordedRequest) -> LoopbackHTTPServer.Response
    ) throws -> String {
        let updater = makeUpdater()
        configure(updater)
        let version = UUID().uuidString
        defer { forget(version, updater) }
        server.respond(response)
        let requestsBefore = server.requests.count
        var percents: [Int] = []
        updater.notifyDownloadRaw = { _, percent, _, _ in percents.append(percent) }
        updater.reserveIncompleteDownloadRetry(version: version)

        // Off the main thread like the plugin, so progress events keep their order.
        let done = expectation(description: "attempt finished")
        var outcome = "installed"
        let bundleURL = url
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                _ = try updater.downloadVerifiedWithTransferHook(
                    url: bundleURL, version: version, sessionKey: "", expectedChecksum: checksum, link: nil, comment: nil,
                    beforeTransfer: {
                        updater.record("transfer")
                        updater.chargeIncompleteDownloadRetry(version: version, admittedRetry: false)
                    }
                )
            } catch let error as CapgoUpdater.NetworkError {
                outcome = "\(error)".hasPrefix("sessionTaskFailed") ? "network error" : "\(error)"
            } catch let error as NSError {
                outcome = "\(error.domain) \(error.code)"
            }
            DispatchQueue.main.async { done.fulfill() }
        }
        wait(for: [done], timeout: 20)

        let records = updater.list(raw: true).filter { $0.getVersionName() == version }.map {
            $0.getStatus() + (updater.isInterruptedDownloadBundle(bundleId: $0.getId()) ? "+interrupted" : "")
        }
        let requests = server.requests.dropFirst(requestsBefore)
        let own = requests.filter { $0.headers["range"] != nil || $0.headers["if-range"] != nil }
        return [
            outcome,
            "requests \(requests.count) ranged \(own.count)",
            "percents \(percents)",
            "stats \(updater.stats.joined(separator: " "))",
            "records \(records.joined(separator: " "))",
            "charged \(updater.incompleteDownloadRetryCount(version: version))",
            "blocked \(updater.isIntegrityBlockedVersion(version: version))"
        ].joined(separator: "; ")
    }

    /// The expected lines were recorded on the version before downloads could resume, where this test also passes.
    /// The body is tiny so each response arrives as one progress step.
    func testAttemptWithoutPartialBehavesAsBeforeResuming() throws {
        var writer = TestZipWriter()
        writer.addFile("index.html", Data("<html>fresh</html>".utf8))
        let body = writer.build()
        let checksum = CryptoCipher.sha256Hex(body)

        let started = "stats transfer download_zip_start[attempt_id]"
        let failed = "\(started); records error+interrupted; charged 1; blocked false"
        // The connection drops one byte after a pause, at a point where that byte does not change the percentage.
        // URLSession holds back the first bytes of a body to sniff its type, so this one is larger.
        let large = Data(repeating: 1, count: 8000)
        let cut = 4010
        let cutPercent = 40

        XCTAssertEqual(
            try traceFreshAttempt(checksum: checksum) { _ in .init(status: 200, body: body) },
            "installed; requests 1 ranged 0; percents [0, 70, 75, 81, 90, 100]; "
                + "\(started) download_zip_complete[attempt_id]; records pending; charged 1; blocked false"
        )
        XCTAssertEqual(
            try traceFreshAttempt(checksum: checksum, configure: { $0.zipInlineRetryMaxRetries = 0 }, response: { _ in
                .init(status: 200, body: large, truncateBodyAt: cut, chunkSize: cut - 1, chunkDelay: 0.5)
            }),
            "network error; requests 1 ranged 0; percents [0, \(cutPercent)]; \(failed)"
        )
        for status in [404, 416, 503] {
            XCTAssertEqual(
                try traceFreshAttempt(checksum: checksum, configure: { $0.zipInlineRetryMaxRetries = 0 }, response: { _ in
                    .init(status: status, body: Data("no".utf8))
                }),
                "DownloadError \(status); requests 1 ranged 0; percents [0]; \(failed)"
            )
        }
        XCTAssertEqual(
            try traceFreshAttempt(checksum: String(repeating: "a", count: 64)) { _ in .init(status: 200, body: body) },
            "CapacitorUpdaterPlugin.ObjectSavableError 3; requests 1 ranged 0; percents [0, 70]; "
                + "\(started) checksum_fail delete; records ; charged 1; blocked true"
        )
        XCTAssertEqual(
            try traceFreshAttempt(checksum: checksum, configure: {
                $0.downloadInactivityTimeoutOverride = 0.3
                $0.zipInlineRetryMaxRetries = 0
            }, response: { _ in
                .init(status: 200, body: body, waitBeforeResponse: { false }, waitBeforeResponseTimeout: 1)
            }),
            "NSURLErrorDomain -1001; requests 1 ranged 0; percents [0]; \(failed)"
        )
    }

    func testExtractionDiskSpaceRecheckRefundsOnlyWhenStillFull() throws {
        var writer = TestZipWriter()
        writer.addFile("index.html", Data("<html>fresh</html>".utf8))
        let body = writer.build()
        let checksum = CryptoCipher.sha256Hex(body)
        let started = "stats transfer download_zip_start[attempt_id]"

        for reclaimsEnough in [false, true] {
            // Plant an idle partial during transfer so extraction always rechecks space, even with no pending deletes.
            let idle = cacheFolder.appendingPathComponent("partial_zip_\(UUID().uuidString).tmp")
            let trace = try traceFreshAttempt(checksum: checksum, configure: { updater in
                updater.extractionFreeSpace = {
                    reclaimsEnough && !FileManager.default.fileExists(atPath: idle.path) ? Int64.max : 0
                }
            }, response: { _ in
                XCTAssertTrue(FileManager.default.createFile(atPath: idle.path, contents: body))
                return .init(status: 200, body: body)
            })
            XCTAssertFalse(FileManager.default.fileExists(atPath: idle.path))
            if reclaimsEnough {
                XCTAssertEqual(
                    trace,
                    "installed; requests 1 ranged 0; percents [0, 70, 75, 81, 90, 100]; "
                        + "\(started) download_zip_complete[attempt_id]; records pending; charged 1; blocked false"
                )
            } else {
                XCTAssertEqual(
                    trace,
                    "CapacitorUpdaterPlugin.CustomError 9; requests 1 ranged 0; percents [0, 70, 75]; "
                        + "\(started); records ; charged 0; blocked false"
                )
            }
        }
    }

    /// The request carries what the session sends for any plain GET, and nothing else.
    func testAttemptWithoutPartialSendsPlainRequestHeaders() throws {
        let updater = makeUpdater()
        server.respond { _ in .init(status: 404, body: Data("no".utf8)) }
        let done = expectation(description: "control request")
        var control = URLRequest(url: url)
        control.httpMethod = "GET"
        updater.startRawDataTask(control) { _, _, _ in done.fulfill() }
        wait(for: [done], timeout: 10)
        let version = UUID().uuidString
        defer { forget(version, updater) }
        XCTAssertThrowsError(
            try updater.downloadVerified(url: url, version: version, sessionKey: "", expectedChecksum: String(repeating: "a", count: 64))
        )
        XCTAssertEqual(server.requests.count, 2)
        XCTAssertEqual(server.requests.last?.headers, server.requests.first?.headers)
        XCTAssertEqual(server.requests.last?.path, "/bundle.zip")
    }
}

// MARK: - Random faults

extension ZipResumeFaultTests {

    /// One random way to answer a request. `complete` is true when the client got a whole file from byte 0.
    private struct Fault {
        var response: LoopbackHTTPServer.Response
        var completeFreshBody: Data?
        var name: String
    }

    // swiftlint:disable:next function_body_length
    private func randomFault(
        _ request: LoopbackHTTPServer.RecordedRequest, archive: Data, entityTag: String?, using generator: inout SeededGenerator
    ) -> Fault {
        var start = 0
        if let range = request.headers["range"] {
            start = Int(range.dropFirst("bytes=".count).dropLast()) ?? 0
        }
        let ranged = start > 0 && (request.headers["if-range"].map { $0 == entityTag } ?? true)
        var body = archive
        var headers: [String: String] = [:]
        headers["ETag"] = entityTag
        let kind = Int.random(in: 0..<16, using: &generator)
        switch kind {
        case 0:
            return Fault(response: .init(status: 200, body: Data(), dropConnection: true), name: "no response")
        case 1:
            let status = [403, 404, 408, 429, 500, 503].randomElement(using: &generator) ?? 500
            return Fault(response: .init(status: status, body: Data("error".utf8)), name: "HTTP \(status)")
        case 2:
            let total = [start, archive.count, 1].randomElement(using: &generator) ?? 1
            return Fault(response: .init(status: 416, body: Data(), headers: ["Content-Range": "bytes */\(total)"]), name: "416 */\(total)")
        case 3, 4:
            // Other content of a random length, with or without a new tag.
            body = Data(archive.reversed().prefix(Int.random(in: 1...archive.count, using: &generator)))
            headers["ETag"] = Bool.random(using: &generator) ? "\"changed\"" : entityTag
        case 5:
            // The right length with one wrong byte.
            body[Int.random(in: 0..<body.count, using: &generator)] ^= 0x10
        default:
            break
        }
        let honorsRange = ranged && start < body.count && Int.random(in: 0..<5, using: &generator) != 0
        let offset = honorsRange ? start : 0
        if honorsRange {
            headers["Content-Range"] = "bytes \(offset)-\(body.count - 1)/\(body.count)"
            switch Int.random(in: 0..<8, using: &generator) {
            case 0: headers["Content-Range"] = nil
            case 1: headers["Content-Range"] = "bytes \(max(0, offset - 7))-\(body.count - 1)/\(body.count)"
            case 2: headers["Content-Range"] = "bytes \(offset)-\(body.count - 2)/\(body.count)"
            case 3: headers["Content-Range"] = "bytes \(offset)-\(body.count - 1)/\(Int64.min)"
            default: break
            }
        }
        let payload = Data(body.dropFirst(offset))
        var response = LoopbackHTTPServer.Response(status: honorsRange ? 206 : 200, body: payload, headers: headers)
        // Paced, so the bytes before a drop reach the client instead of being thrown away with the connection.
        response.chunkSize = 64 * 1024
        response.chunkDelay = 0.002
        if Int.random(in: 0..<3, using: &generator) != 0 {
            response.truncateBodyAt = Int.random(in: 0..<payload.count, using: &generator)
        }
        return Fault(
            response: response,
            completeFreshBody: !honorsRange && response.truncateBodyAt == nil ? body : nil,
            name: "\(response.status) kind \(kind) from \(offset) cut \(response.truncateBodyAt ?? -1) of \(payload.count)"
        )
    }

    /// The state a killed app leaves: a shorter partial (blocks never written), sometimes damaged or without its tag.
    private func killApp(using generator: inout SeededGenerator) throws {
        for partial in partials() {
            var bytes = try Data(contentsOf: partial)
            bytes = Data(bytes.prefix(Int.random(in: 0...bytes.count, using: &generator)))
            if !bytes.isEmpty && Int.random(in: 0..<4, using: &generator) == 0 {
                bytes[Int.random(in: 0..<bytes.count, using: &generator)] ^= 1
            }
            let entityTag = CapgoUpdater.loadEntityTag(at: partial)
            try bytes.write(to: partial)
            CapgoUpdater.storeEntityTag(Bool.random(using: &generator) ? entityTag : nil, at: partial)
        }
    }

    func testRandomFaultsNeverInstallWrongBytesOrBlockAGoodVersion() throws {
        // 600 KB of noise: more than two write blocks, so a drop can fall inside or between them.
        var noise = SeededGenerator(state: 7)
        let content = Data((0..<75_000).flatMap { _ in withUnsafeBytes(of: noise.next()) { Array($0) } })
        var writer = TestZipWriter()
        writer.addFile("index.html", Data("<html>faults</html>".utf8))
        writer.addFile("assets/bundle.bin", content)
        let archive = writer.build()
        let checksum = CryptoCipher.sha256Hex(archive)
        let bundles = try XCTUnwrap(FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask).first)
            .appendingPathComponent("NoCloud/ionic_built_snapshots")
        let deadline = Date().addingTimeInterval(25)
        var scenarios = 0
        var resumedInstalls = 0

        for seed in UInt64(1)...40 where Date() < deadline {
            scenarios += 1
            var generator = SeededGenerator(state: seed)
            let entityTag = ["\"v1\"", "W/\"v1\"", nil].randomElement(using: &generator) ?? nil
            let version = "fault-\(seed)-\(UUID().uuidString)"
            var updater = makeUpdater()
            updater.zipInlineRetryDelayOverride = { _ in 0 }
            var installed = false
            if Bool.random(using: &generator) {
                // Half of the scenarios start with what an earlier launch left behind.
                let name = CapgoUpdater.zipPartialFileName(url: url, version: version, wireSha256: checksum)
                try archive.write(to: cacheFolder.appendingPathComponent(name))
                try killApp(using: &generator)
            }
            for attempt in 1...8 where !installed {
                let context = { (log: [Fault]) in "seed \(seed) attempt \(attempt): \(log.map(\.name))" }
                // From the seventh attempt on the server is healthy: nothing may be left that prevents an install.
                let healthy = attempt >= 7
                let lock = NSLock()
                var log: [Fault] = []
                var faults = SeededGenerator(state: generator.next())
                server.respond { request in
                    lock.lock()
                    defer { lock.unlock() }
                    var fault: Fault
                    if healthy {
                        let start = request.headers["range"].flatMap { Int($0.dropFirst("bytes=".count).dropLast()) } ?? 0
                        let matches = request.headers["if-range"].map { $0 == entityTag } ?? true
                        if start > 0 && start < archive.count && matches {
                            let range = "bytes \(start)-\(archive.count - 1)/\(archive.count)"
                            fault = Fault(
                                response: .init(status: 206, body: Data(archive.dropFirst(start)), headers: ["Content-Range": range]),
                                name: "healthy from \(start)"
                            )
                        } else {
                            fault = Fault(response: .init(status: 200, body: archive), completeFreshBody: archive, name: "healthy")
                        }
                    } else {
                        fault = self.randomFault(request, archive: archive, entityTag: entityTag, using: &faults)
                    }
                    log.append(fault)
                    return fault.response
                }
                let result = Result {
                    try updater.downloadVerified(url: self.url, version: version, sessionKey: "", expectedChecksum: checksum)
                }
                lock.lock()
                let served = log
                lock.unlock()
                // URLSession itself repeats a GET that got no response.
                let maxRequestsPerAttempt = 1 + updater.zipInlineRetryMaxRetries + 1
                XCTAssertLessThanOrEqual(
                    served.filter { $0.name != "no response" }.count,
                    maxRequestsPerAttempt,
                    "at most bounded inline retries plus one clean restart, " + context(served)
                )
                switch result {
                case let .success(bundle):
                    installed = true
                    resumedInstalls += served.last?.completeFreshBody == nil ? 1 : 0
                    let file = bundles.appendingPathComponent(bundle.getId()).appendingPathComponent("assets/bundle.bin")
                    XCTAssertEqual(try? Data(contentsOf: file), content, context(served))
                    XCTAssertEqual(bundle.getChecksum(), checksum, context(served))
                    XCTAssertFalse(updater.isIntegrityBlockedVersion(version: version), context(served))
                    XCTAssertTrue(partials().isEmpty, context(served))
                case let .failure(error):
                    XCTAssertFalse(healthy, "a healthy server must always end in an install: \(error), " + context(served))
                    // Only a whole file from one response is evidence against the version.
                    let freshFileWasWrong = served.last?.completeFreshBody.map { $0 != archive } ?? false
                    XCTAssertEqual(updater.isIntegrityBlockedVersion(version: version), freshFileWasWrong, "\(error), " + context(served))
                }
                updater.resetIncompleteDownloadRetryCount(version: version)
                if !installed && Int.random(in: 0..<2, using: &generator) == 0 {
                    try killApp(using: &generator)
                    updater.shutdown()
                    updater = makeUpdater()
                    updater.zipInlineRetryDelayOverride = { _ in 0 }
                }
            }
            XCTAssertTrue(installed, "seed \(seed)")
            forget(version, updater)
        }
        XCTAssertGreaterThanOrEqual(scenarios, 5, "the time limit must leave room for a meaningful run")
        XCTAssertGreaterThan(resumedInstalls, scenarios / 10, "the faults must exercise resumed installs")
        print("random zip faults: \(scenarios) scenarios, \(server.requests.count) requests, \(resumedInstalls) resumed installs")
    }

    /// A wrong resume and its clean download share one attempt's time limit.
    func testCleanDownloadAfterABadResumeSharesTheTimeLimit() throws {
        let archive = Data(repeating: 3, count: 600_000)
        let version = UUID().uuidString
        let checksum = CryptoCipher.sha256Hex(archive)
        let partial = cacheFolder.appendingPathComponent(CapgoUpdater.zipPartialFileName(url: url, version: version, wireSha256: checksum))
        try Data(repeating: 9, count: 300_000).write(to: partial)
        // The resumed half takes about 1.2 s, then the clean download is slower than the 0.8 s left.
        server.respond { request in
            let start = request.headers["range"] == nil ? 0 : 300_000
            let headers = start == 0 ? [:] : ["Content-Range": "bytes 300000-599999/600000"]
            return .init(
                status: start == 0 ? 200 : 206, body: Data(archive.dropFirst(start)), headers: headers,
                chunkSize: 25_000, chunkDelay: 0.1
            )
        }
        let updater = makeUpdater()
        defer { forget(version, updater) }
        updater.downloadOverallTimeoutOverride = 2
        let started = ProcessInfo.processInfo.systemUptime
        XCTAssertThrowsError(try updater.downloadVerified(url: url, version: version, sessionKey: "", expectedChecksum: checksum)) {
            XCTAssertEqual(($0 as NSError).code, NSURLErrorTimedOut)
        }
        // Two separate limits would take at least 1.2 + 2 s.
        XCTAssertLessThan(ProcessInfo.processInfo.systemUptime - started, 3.1)
        XCTAssertEqual(server.requests.map { $0.headers["range"] }, ["bytes=300000-", nil])
        XCTAssertFalse(updater.isIntegrityBlockedVersion(version: version))
        let kept = try Data(contentsOf: XCTUnwrap(partials().first))
        XCTAssertFalse(kept.isEmpty)
        XCTAssertEqual(kept, Data(archive.prefix(kept.count)), "only clean bytes are left for the next attempt")
    }

    /// A 416 that arrives as the overall limit expires must not start a clean GET on a zero budget.
    func testRejectedResumeDoesNotStartCleanGetAfterOverallTimeout() throws {
        let archive = Data(repeating: 3, count: 200_000)
        let version = UUID().uuidString
        let checksum = CryptoCipher.sha256Hex(archive)
        let partial = cacheFolder.appendingPathComponent(CapgoUpdater.zipPartialFileName(url: url, version: version, wireSha256: checksum))
        try Data(repeating: 9, count: 80_000).write(to: partial)
        server.respond { request in
            if request.headers["range"] != nil {
                // Empty bodies finish at once; stall a chunked 416 so the 1 s budget expires first.
                return .init(
                    status: 416, body: Data(repeating: 1, count: 32_768),
                    headers: ["Content-Range": "bytes */200000", "Content-Type": "application/octet-stream"],
                    chunkSize: 16_384, waitBeforeContinuingBody: { false }, waitBeforeContinuingBodyTimeout: 5
                )
            }
            return .init(status: 200, body: archive)
        }
        let updater = makeUpdater()
        defer { forget(version, updater) }
        updater.downloadOverallTimeoutOverride = 1
        XCTAssertThrowsError(try updater.downloadVerified(url: url, version: version, sessionKey: "", expectedChecksum: checksum)) {
            XCTAssertEqual(($0 as NSError).code, NSURLErrorTimedOut)
        }
        XCTAssertEqual(server.requests.map { $0.headers["range"] }, ["bytes=80000-"])
        XCTAssertTrue(partials().isEmpty, "the rejected partial must be dropped for the next attempt")
        XCTAssertFalse(updater.isIntegrityBlockedVersion(version: version))
    }

    /// Manifest transfers share the streaming code but still drop the unwritten block when a timeout cuts them off.
    func testOnlyZipPartialsFlushPendingBytesOnTimeout() throws {
        let sent = 300_000
        server.respond { _ in
            .init(
                status: 200, body: Data(repeating: 1, count: 600_000), chunkSize: sent,
                waitBeforeContinuingBody: { false }, waitBeforeContinuingBodyTimeout: 5
            )
        }
        let planKey = "com.capgo.streamingTransferPlan"
        for (isZipPartial, expected) in [(false, CapgoUpdater.streamBlockBytes), (true, sent)] {
            let file = cacheFolder.appendingPathComponent("partial_zip_flush.tmp")
            let plan = CapgoUpdater.StreamingTransferPlan(directFileURL: file, inlineMaxBytes: 0, hashWireBytes: true)
            plan.isZipPartial = isZipPartial
            let updater = makeUpdater()
            updater.downloadOverallTimeoutOverride = 1
            // Holding the session's callback queue makes the timeout close the file itself.
            let release = DispatchSemaphore(value: 0)
            Thread.current.threadDictionary[planKey] = plan
            let result = updater.performDownloadRequest(URLRequest(url: url), label: "flush") { received, _ in
                if received == Int64(sent) {
                    release.wait()
                }
            }
            Thread.current.threadDictionary.removeObject(forKey: planKey)
            let size = try Data(contentsOf: file).count
            release.signal()
            XCTAssertTrue(result.timedOut)
            XCTAssertEqual(size, expected, "isZipPartial \(isZipPartial)")
        }
    }
}
