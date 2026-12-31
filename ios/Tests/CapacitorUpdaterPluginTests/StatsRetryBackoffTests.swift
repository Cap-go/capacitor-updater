import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

/// Drives the stats queue one simulated second at a time against the real URLSession transport.
final class StatsRetryBackoffTests: XCTestCase {
    private var server: LoopbackHTTPServer!
    internal var statsDirectory: URL!
    private var updaters: [CapgoUpdater] = []
    private let clockLock = NSLock()
    private var now: TimeInterval = 1_000

    override func setUpWithError() throws {
        try super.setUpWithError()
        CapgoUpdater.resetRateLimitStateForTesting()
        server = try LoopbackHTTPServer()
        statsDirectory = FileManager.default.temporaryDirectory
            .appendingPathComponent("capgo-stats-backoff-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: statsDirectory, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        updaters.forEach { $0.shutdown() }
        updaters = []
        server.drain(timeout: 0.25)
        server.stop()
        server = nil
        CapgoUpdater.resetRateLimitStateForTesting()
        try? FileManager.default.removeItem(at: statsDirectory)
        try super.tearDownWithError()
    }

    internal func makeUpdater() -> CapgoUpdater {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "stats-backoff-tests", options: Logger.Options(level: .silent)))
        updater.timeout = 5
        updater.httpsOnly = false
        updater.pendingStatsDirectoryOverride = statsDirectory
        updater.statsUrl = server.baseURL.appendingPathComponent("stats").absoluteString
        updater.statsBackoffClock = { [clockLock, weak self] in
            clockLock.lock()
            defer { clockLock.unlock() }
            return self?.now ?? 0
        }
        updaters.append(updater)
        return updater
    }

    internal func respond(_ status: Int, body: String = "{}", headers: [String: String] = [:]) {
        server.respond { _ in .init(status: status, body: Data(body.utf8), headers: headers) }
    }

    /// One periodic flush, one second after the previous one, including the response when it sends.
    /// The main run loop never spins here, so the updater's own timer cannot add a flush.
    internal func tick(_ updater: CapgoUpdater, _ count: Int = 1) {
        for _ in 0..<count {
            clockLock.lock()
            now += 1
            clockLock.unlock()
            updater.flushStatsQueue()
            updater.waitForStatsIdleForTesting()
        }
    }

    /// Batches only: the one-off rate_limit_reached event is a JSON object.
    private func batches() -> [[String?]] {
        server.requests.compactMap { try? JSONDecoder().decode([StatsEvent].self, from: $0.body).map(\.action) }
    }

    internal var statsFile: URL {
        statsDirectory.appendingPathComponent("capgo_pending_stats.json")
    }

    internal func persistedActions() throws -> [String?] {
        try JSONDecoder().decode([StatsEvent].self, from: Data(contentsOf: statsFile)).map(\.action)
    }

    private func assertOutageBacksOff(_ updater: CapgoUpdater) throws {
        updater.sendStats(action: "a", versionName: "1.0.0")
        updater.sendStats(action: "b", versionName: "1.0.0")
        tick(updater, 60)
        XCTAssertGreaterThanOrEqual(batches().count, 5)
        XCTAssertLessThanOrEqual(batches().count, 9)
        XCTAssertTrue(batches().allSatisfy { $0 == ["a", "b"] })
        XCTAssertEqual(try persistedActions(), ["a", "b"])
    }

    func testServerErrorsBackOff() throws {
        respond(500)
        try assertOutageBacksOff(makeUpdater())
    }

    func testRequestTimeoutStatusBacksOff() throws {
        respond(408)
        try assertOutageBacksOff(makeUpdater())
    }

    func test429WithoutHintBacksOff() throws {
        respond(429, body: "{\"error\":\"busy\"}")
        try assertOutageBacksOff(makeUpdater())
    }

    func testDroppedConnectionsBackOff() throws {
        server.respond { _ in
            var dropped = LoopbackHTTPServer.Response(status: 200, body: Data())
            dropped.dropConnection = true
            return dropped
        }
        let updater = makeUpdater()
        updater.sendStats(action: "a", versionName: "1.0.0")
        tick(updater, 60)
        // URLSession may repeat a dropped request once by itself.
        XCTAssertLessThanOrEqual(batches().count, 18)
        XCTAssertEqual(try persistedActions(), ["a"])
    }

    func testRefusedConnectionKeepsEventsAndDeliversOnceAfterRecovery() throws {
        let updater = makeUpdater()
        let deliverableURL = updater.statsUrl
        let refused = try LoopbackHTTPServer()
        updater.statsUrl = refused.baseURL.absoluteString
        refused.stop()
        updater.sendStats(action: "a", versionName: "1.0.0")
        tick(updater, 60)
        XCTAssertEqual(try persistedActions(), ["a"])

        respond(200)
        updater.statsUrl = deliverableURL
        tick(updater, 61)
        XCTAssertEqual(batches(), [["a"]])
        XCTAssertEqual(try persistedActions(), [])
    }

    func testBackoffIsCappedAndRecoveryDeliversEveryEventOnceInOrder() throws {
        respond(503)
        let updater = makeUpdater()
        let callbacks = expectation(description: "each event reported sent once")
        callbacks.expectedFulfillmentCount = 2
        callbacks.assertForOverFulfill = true
        updater.sendStats(action: "first", versionName: "1.0.0", oldVersionName: "", metadata: [:]) { callbacks.fulfill() }
        tick(updater, 1_200)
        updater.sendStats(action: "second", versionName: "1.0.0", oldVersionName: "", metadata: [:]) { callbacks.fulfill() }

        let failed = batches().count
        respond(200)
        tick(updater, 61)
        XCTAssertEqual(Array(batches().dropFirst(failed)), [["first", "second"]])
        wait(for: [callbacks], timeout: 2)
        XCTAssertEqual(try persistedActions(), [])

        // Success ends the backoff: the next event leaves on the next tick.
        updater.sendStats(action: "third", versionName: "1.0.0")
        tick(updater)
        XCTAssertEqual(batches().last, ["third"])
    }

    func testPermanentRejectionEndsTheBackoff() throws {
        respond(500)
        let updater = makeUpdater()
        updater.sendStats(action: "dropped", versionName: "1.0.0")
        tick(updater, 60)
        respond(400)
        tick(updater, 64)
        XCTAssertEqual(try persistedActions(), [])

        respond(200)
        updater.sendStats(action: "next", versionName: "1.0.0")
        tick(updater)
        XCTAssertEqual(batches().last, ["next"])
    }

    func testResetSendsOnTheNextTickAndRestartsTheBackoff() {
        respond(500)
        let updater = makeUpdater()
        updater.sendStats(action: "a", versionName: "1.0.0")
        tick(updater, 600)
        let before = batches().count
        updater.resetStatsBackoff()
        tick(updater)
        XCTAssertEqual(batches().count, before + 1)
        tick(updater)
        XCTAssertEqual(batches().count, before + 2, "the first delay after a reset is at most 1 s")
    }

    func testResetDoesNotBypassRetryAfter() {
        respond(429, headers: ["Retry-After": "60"])
        let updater = makeUpdater()
        updater.sendStats(action: "a", versionName: "1.0.0")
        tick(updater, 600)
        updater.resetStatsBackoff()
        tick(updater)
        XCTAssertEqual(batches().count, 1)

        CapgoUpdater.resetRateLimitStateForTesting()
        respond(200)
        tick(updater)
        XCTAssertEqual(batches(), [["a"], ["a"]])
    }

    func testEventsQueuedDuringBackoffSurviveAnAppKill() throws {
        respond(500)
        let updater = makeUpdater()
        updater.sendStats(action: "old", versionName: "1.0.0")
        tick(updater, 600)
        let failed = batches().count
        for _ in 0...60 where batches().count == failed {
            tick(updater)
        }
        let before = batches().count
        updater.sendStats(action: "new1", versionName: "1.0.0")
        updater.sendStats(action: "new2", versionName: "1.0.0")
        tick(updater)
        XCTAssertEqual(batches().count, before, "saving must not send")
        XCTAssertEqual(try persistedActions(), ["old", "new1", "new2"])

        // No shutdown: the process just dies. The next launch starts without a backoff.
        respond(200)
        let restarted = makeUpdater()
        restarted.restorePendingStats()
        tick(restarted)
        XCTAssertEqual(batches().last, ["old", "new1", "new2"])
    }

    func testFullQueueKeepsTheNewestEventsDuringBackoff() throws {
        respond(500)
        let updater = makeUpdater()
        for index in 0..<205 {
            updater.sendStats(action: "event\(index)", versionName: "1.0.0")
            if index % 50 == 0 {
                tick(updater)
            }
        }
        tick(updater, 30)
        XCTAssertEqual(try persistedActions(), (5..<205).map { "event\($0)" })
    }

    func testStatsRequestTimeoutBacksOff() throws {
        server.respond { _ in
            var stalled = LoopbackHTTPServer.Response(status: 200, body: Data("ok".utf8))
            stalled.waitBeforeResponseTimeout = 2
            stalled.waitBeforeResponse = { false }
            return stalled
        }
        let updater = makeUpdater()
        updater.statsRequestWaitTimeoutOverride = 0.3
        updater.sendStats(action: "a", versionName: "1.0.0")
        tick(updater, 30)
        XCTAssertGreaterThanOrEqual(batches().count, 1)
        XCTAssertLessThanOrEqual(batches().count, 7)
        XCTAssertEqual(try persistedActions(), ["a"])
    }

    func testShutdownDuringBackoffPersistsUnsavedEvents() throws {
        respond(500)
        let updater = makeUpdater()
        updater.sendStats(action: "old", versionName: "1.0.0")
        tick(updater, 60)
        updater.sendStats(action: "new", versionName: "1.0.0")
        updater.shutdown()
        XCTAssertEqual(try persistedActions(), ["old", "new"])
    }

    /// `setStatsUrl` assigns `statsUrl`, and the assignment itself resets the backoff.
    func testChangingTheStatsUrlEndsTheBackoff() {
        respond(500)
        let updater = makeUpdater()
        updater.sendStats(action: "a", versionName: "1.0.0")
        tick(updater, 300)
        waitForBackoffStart(updater)
        let before = batches().count
        updater.statsUrl = server.baseURL.appendingPathComponent("new-stats").absoluteString
        tick(updater)
        XCTAssertEqual(batches().count, before + 1)
        XCTAssertEqual(server.requests.last?.path, "/new-stats")
    }

    func testReapplyingTheSameStatsUrlKeepsTheBackoff() {
        respond(500)
        let updater = makeUpdater()
        updater.sendStats(action: "a", versionName: "1.0.0")
        let url = updater.statsUrl
        for _ in 0..<60 {
            updater.statsUrl = url
            tick(updater)
        }
        XCTAssertGreaterThanOrEqual(batches().count, 5)
        XCTAssertLessThanOrEqual(batches().count, 9)
    }

    func testEventsQueuedDuringRetryAfterAreSaved() throws {
        respond(429, headers: ["Retry-After": "60"])
        let updater = makeUpdater()
        updater.sendStats(action: "old", versionName: "1.0.0")
        tick(updater)
        updater.sendStats(action: "new", versionName: "1.0.0")
        tick(updater)
        XCTAssertEqual(batches(), [["old"]], "saving must not send")
        XCTAssertEqual(try persistedActions(), ["old", "new"])
    }

    func testSuccessfulUpdatePollingDoesNotDefeatTheBackoff() {
        server.respond { request in
            .init(status: request.path.hasSuffix("stats") ? 500 : 200, body: Data("{}".utf8))
        }
        let updater = makeUpdater()
        updater.sendStats(action: "a", versionName: "1.0.0")
        let request = URLRequest(url: server.baseURL.appendingPathComponent("updates"))
        for _ in 0..<60 {
            XCTAssertEqual(updater.performRequest(request, label: "getLatest").response?.statusCode, 200)
            tick(updater)
        }
        let sent = server.requests.filter { $0.path == "/stats" }.count
        XCTAssertGreaterThanOrEqual(sent, 5)
        XCTAssertLessThanOrEqual(sent, 9)
    }

    /// Ticks until an attempt has just failed, so the following ticks are inside a long backoff.
    private func waitForBackoffStart(_ updater: CapgoUpdater) {
        let before = batches().count
        for _ in 0...60 where batches().count == before {
            tick(updater)
        }
        XCTAssertEqual(batches().count, before + 1)
    }

    internal func modificationDate() throws -> Date? {
        try FileManager.default.attributesOfItem(atPath: statsFile.path)[.modificationDate] as? Date
    }

    func testWaitingTicksDoNotRewriteTheUnchangedFile() throws {
        let marker = Date(timeIntervalSince1970: 1_000_000)
        respond(500)
        let updater = makeUpdater()
        updater.sendStats(action: "a", versionName: "1.0.0")
        tick(updater, 600)
        waitForBackoffStart(updater)
        let before = batches().count
        try FileManager.default.setAttributes([.modificationDate: marker], ofItemAtPath: statsFile.path)
        tick(updater, 20)
        XCTAssertEqual(batches().count, before, "nothing may be sent while waiting")
        XCTAssertEqual(try modificationDate(), marker, "nothing new to save while waiting")

        updater.sendStats(action: "b", versionName: "1.0.0")
        tick(updater)
        XCTAssertNotEqual(try modificationDate(), marker)
        XCTAssertEqual(try persistedActions(), ["a", "b"])

        try Data("[]".utf8).write(to: statsFile)
        updater.persistPendingStats()
        XCTAssertEqual(try persistedActions(), ["a", "b"], "a file changed by another writer must be rewritten")
        try FileManager.default.removeItem(at: statsFile)
        updater.persistPendingStats()
        XCTAssertEqual(try persistedActions(), ["a", "b"], "a missing file must be rewritten")
    }

    func testBatchSurvivesAnotherWriterDuringAFailedSendAndAnAppKill() throws {
        let updater = makeUpdater()
        let older = makeUpdater()
        let path = statsFile
        var replaced: Data?
        server.respond { _ in
            older.shutdown()
            replaced = try? Data(contentsOf: path)
            return .init(status: 500, body: Data())
        }
        updater.sendStats(action: "a", versionName: "1.0.0")
        tick(updater)
        XCTAssertEqual(replaced, Data("[]".utf8), "the other writer must have erased the batch")

        // No shutdown: the process just dies before the retry.
        respond(200)
        let restarted = makeUpdater()
        restarted.restorePendingStats()
        tick(restarted)
        XCTAssertEqual(batches(), [["a"], ["a"]])
    }

    func testDeleteBurstPreservesInFlightFailureAcrossRetry() throws {
        let updater = makeUpdater()
        updater.sendStats(action: "download_fail", versionName: "previous")
        for index in 0..<198 {
            updater.sendStats(action: "delete", versionName: "obsolete-\(index)")
        }
        let firstBatch: [String?] = ["download_fail"] + Array(repeating: "delete", count: 198)
        let versions: [String?] = ["previous"] + (0..<198).map { "obsolete-\($0)" }
        let expectedVersions = versions + ["last-slot"]
        func eventVersions(_ data: Data) throws -> [String?] {
            try JSONDecoder().decode([StatsEvent].self, from: data).map(\.version_name)
        }

        server.respond { [weak updater] _ in
            updater?.sendStats(action: "delete", versionName: "last-slot")
            updater?.sendStats(action: "delete", versionName: "overflow")
            return .init(status: 503, body: Data())
        }
        tick(updater)
        XCTAssertEqual(batches(), [firstBatch])
        XCTAssertEqual(try eventVersions(XCTUnwrap(server.requests.first).body), versions)
        XCTAssertEqual(try eventVersions(Data(contentsOf: statsFile)), expectedVersions)
        let expected = firstBatch + ["delete"]
        XCTAssertEqual(try persistedActions(), expected)

        respond(200)
        tick(updater, 61)
        XCTAssertEqual(batches(), [firstBatch, expected])
        XCTAssertEqual(try eventVersions(XCTUnwrap(server.requests.last).body), expectedVersions)
        XCTAssertEqual(try persistedActions(), [])
    }

    func testEventQueuedWhileASendFailsIsSaved() throws {
        let updater = makeUpdater()
        server.respond { [weak updater] _ in
            updater?.sendStats(action: "during", versionName: "1.0.0")
            return .init(status: 500, body: Data())
        }
        updater.sendStats(action: "a", versionName: "1.0.0")
        tick(updater)
        XCTAssertEqual(batches().count, 1)
        XCTAssertEqual(try persistedActions(), ["a", "during"])
    }

    func testFailedWriteIsRetriedDuringBackoff() throws {
        respond(500)
        let updater = makeUpdater()
        updater.sendStats(action: "a", versionName: "1.0.0")
        tick(updater, 60)
        waitForBackoffStart(updater)
        // A file cannot be a parent directory, so writes fail.
        updater.pendingStatsDirectoryOverride = statsFile.appendingPathComponent("child")
        updater.sendStats(action: "b", versionName: "1.0.0")
        tick(updater)
        XCTAssertEqual(try persistedActions(), ["a"])
        let before = batches().count
        updater.pendingStatsDirectoryOverride = statsDirectory
        tick(updater)
        XCTAssertEqual(batches().count, before, "the retry of the write must not need a send")
        XCTAssertEqual(try persistedActions(), ["a", "b"])
    }
}
