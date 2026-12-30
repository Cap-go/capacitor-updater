import Capacitor
import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

/// Delayed tasks run only when the test says so.
private final class FakeScheduler {
    private(set) var delays: [TimeInterval] = []
    private var tasks: [(id: Int, run: () -> Void)] = []

    var waitingCount: Int { tasks.count }

    func schedule(_ delay: TimeInterval, _ task: @escaping () -> Void) -> () -> Void {
        delays.append(delay)
        let id = delays.count
        tasks.append((id, task))
        return { [weak self] in self?.tasks.removeAll { $0.id == id } }
    }

    func runNext() {
        tasks.removeFirst().run()
    }

    deinit {
        // SwiftLint required_deinit; no owned resources to release.
    }
}

private final class RetryUpdater: CapgoUpdater {
    let chosen = BundleInfo(id: "chosen-id", version: "3.0.0", status: .PENDING, downloaded: Date(), checksum: "abc123")
    var current = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "abc123")
    let downloaded = BundleInfo(id: "downloaded-id", version: "2.0.0", status: .PENDING, downloaded: Date(), checksum: "abc123")
    var responses: [AppVersion] = []
    var stats: [String] = []
    var queued: String?
    var checks = 0
    var retries = 0
    var downloads = 0
    var beforeTransfer: () -> Void = {}
    var onTransfer: () -> Void = {}
    var transferError: Error?
    var onRetry: ((RequestCancellation) -> Void)?

    override func getLatest(url _: URL, channel _: String?, appIdOverride _: String? = nil) -> AppVersion {
        checks += 1
        return responses.removeFirst()
    }

    override func getLatestCancellable(url _: URL, cancellation: RequestCancellation) -> AppVersion {
        retries += 1
        let response = responses.removeFirst()
        onRetry?(cancellation)
        return response
    }

    override func getCurrentBundle() -> BundleInfo { current }

    override func getBundleInfo(id: String?) -> BundleInfo {
        [downloaded, chosen].first { $0.getId() == id } ?? current
    }

    override func getNextBundle() -> BundleInfo? { queued.map { getBundleInfo(id: $0) } }

    override func requireVersionNotBelowBuiltin(_: String) throws { beforeTransfer() }

    override func getBundleInfoByVersionName(version _: String) -> BundleInfo? { nil }

    override func getBundleInfosByVersionName(version _: String) -> [BundleInfo] { [] }

    override func canSet(bundle _: BundleInfo) -> Bool { true }

    override func setNextBundle(next: String?) -> Bool {
        queued = next
        return true
    }

    override func downloadVerifiedWithTransferHook(
        url _: URL,
        version _: String,
        sessionKey _: String,
        expectedChecksum _: String,
        link _: String?,
        comment _: String?,
        beforeTransfer: (() throws -> Void)?
    ) throws -> BundleInfo {
        try beforeTransfer?()
        downloads += 1
        onTransfer()
        if let transferError { throw transferError }
        return downloaded
    }

    override func setChannel(
        channel _: String,
        defaultChannelKey _: String,
        defaultChannelFromSetChannelKey _: String,
        allowSetDefaultChannel _: Bool,
        configDefaultChannel _: String = "",
        commitLocalChange _: ((() -> Void) -> Bool)? = nil
    ) -> SetChannel { SetChannel() }

    override func unsetChannel(
        defaultChannelKey _: String,
        defaultChannelFromSetChannelKey _: String,
        configDefaultChannel _: String,
        allowSetDefaultChannel _: Bool,
        commitLocalChange _: ((() -> Void) -> Bool)? = nil
    ) -> SetChannel { SetChannel() }

    override func persistPendingStats() {}

    override func sendStats(action: String, versionName _: String? = nil, oldVersionName _: String? = "") {
        stats.append(action)
    }

    override func sendStats(action: String, versionName _: String?, oldVersionName _: String?, metadata _: [String: String]) {
        stats.append(action)
    }

    deinit {
        // SwiftLint required_deinit; no owned resources to release.
    }
}

private final class RetryPlugin: CapacitorUpdaterPlugin {
    var events: [String] = []
    var readyMessages: [String] = []
    var reloads = 0
    var onEvent: (String) -> Void = { _ in }
    var holdWork = false
    var realReady = false
    var heldWork: [() -> Void] = []

    override func notifyListeners(_ eventName: String, data: [String: Any]?, retainUntilConsumed _: Bool) {
        let name = decodeUpdaterEvent(eventName, data: data).name
        events.append(name)
        onEvent(name)
    }

    override func reloadCurrentBundle() -> Bool {
        reloads += 1
        return true
    }

    override func canPerformResetTransition() -> Bool { true }

    override func runGetLatestWork(_ work: @escaping () -> Void) { work() }

    override func endBackGroundTask() {}

    override func beginDownloadBackgroundTask() {}

    override func runBackgroundDownloadWork(_ work: @escaping () -> Void) {
        if holdWork {
            heldWork.append(work)
        } else {
            work()
        }
    }

    override func sendReadyToJs(current: BundleInfo, msg: String) {
        readyMessages.append(msg)
        if realReady {
            super.sendReadyToJs(current: current, msg: msg)
        }
    }

    func count(_ event: String) -> Int { events.filter { $0 == event }.count }

    deinit {
        // SwiftLint required_deinit; no owned resources to release.
    }
}

private func noResponse() -> AppVersion {
    let response = refused("response_error", status: 0)
    response.noHttpResponse = true
    return response
}

private func refused(_ error: String, status: Int, kind: String = "failed") -> AppVersion {
    let response = AppVersion()
    response.error = error
    response.message = error
    response.kind = kind
    response.statusCode = status
    return response
}

private func update() -> AppVersion {
    let response = AppVersion()
    response.version = "2.0.0"
    response.url = "https://example.com/update.zip"
    response.checksum = "abc123"
    return response
}

private func builtin() -> AppVersion {
    let response = AppVersion()
    response.version = "builtin"
    return response
}

class UpdateCheckRetryTestCase: XCTestCase {
    fileprivate var scheduler = FakeScheduler()
    fileprivate var updater = RetryUpdater()
    fileprivate var plugin = RetryPlugin()

    override func setUpWithError() throws {
        try super.setUpWithError()
        scheduler = FakeScheduler()
        updater = RetryUpdater()
        updater.setLogger(Logger.quietForTests("UpdateCheckRetryTests"))
        plugin = makePlugin()
        updater.resetIncompleteDownloadRetryCount(version: "2.0.0")
    }

    fileprivate func makePlugin() -> RetryPlugin {
        let plugin = RetryPlugin()
        plugin.useQuietTestLogger()
        plugin.implementation = updater
        plugin.setUpdateUrlForTesting("https://example.com/updates")
        if let version = try? CapgoSemanticVersion("1.0.0") {
            plugin.setDelayUpdateUtilsForTesting(
                DelayUpdateUtils(currentVersionNative: version, logger: Logger.quietForTests("UpdateCheckRetryTests"))
            )
        }
        plugin.configureDirectUpdateModeForTesting("false")
        let scheduler = self.scheduler
        plugin.updateCheckRetry = UpdateCheckRetry(scheduler: { scheduler.schedule($0, $1) }, random: { 0 })
        return plugin
    }

    fileprivate func makeCall(_ options: [String: Any]) -> CAPPluginCall {
        CAPPluginCall(callbackId: "test", methodName: "test", options: options, success: { _, _ in }, error: { _ in })
    }

    fileprivate func foreground(_ responses: AppVersion...) {
        updater.responses.append(contentsOf: responses)
        plugin.appMovedToForeground()
    }

    deinit {
        // SwiftLint required_deinit; no owned resources to release.
    }
}

/// Silent retries of the automatic foreground update check.
final class UpdateCheckRetryTests: UpdateCheckRetryTestCase {
    func testDelaysSpreadOutWithUpToHalfJitter() {
        XCTAssertEqual((0..<3).map { UpdateCheckRetry.delay(attempt: $0, random: 0) }, [2, 8, 30])
        XCTAssertEqual((0..<3).map { UpdateCheckRetry.delay(attempt: $0, random: 1) }, [3, 12, 45])
    }

    func testRecoversAfterAnOutageAndUsesTheRetryResponse() {
        foreground(noResponse(), noResponse(), update())
        XCTAssertEqual(plugin.count("downloadFailed"), 1)
        scheduler.runNext()
        XCTAssertEqual(updater.downloads, 0)
        scheduler.runNext()

        XCTAssertEqual(updater.downloads, 1)
        XCTAssertEqual(updater.queued, "downloaded-id")
        XCTAssertEqual(scheduler.delays, [2, 8])
        XCTAssertEqual(updater.checks, 1, "The retry answer is used without a second request")
        XCTAssertEqual(updater.retries, 2)
        XCTAssertEqual(plugin.count("updateAvailable"), 1)
        XCTAssertEqual(scheduler.waitingCount, 0)
    }

    func testStopsAfterThreeSilentRetries() {
        foreground(noResponse(), noResponse(), noResponse(), noResponse())
        let events = plugin.events
        let stats = updater.stats
        XCTAssertEqual(plugin.count("updateCheckResult"), 1)
        XCTAssertEqual(plugin.count("downloadFailed"), 1)
        while scheduler.waitingCount > 0 {
            scheduler.runNext()
        }
        XCTAssertEqual(scheduler.delays, [2, 8, 30])
        XCTAssertEqual(updater.retries, 3)
        XCTAssertEqual(plugin.events, events, "Failed retries are silent")
        XCTAssertEqual(updater.stats, stats, "Failed retries send no stats")
    }

    func testNeverRetriesOnceTheServerAnswered() {
        for answer in [
            refused("response_error", status: 500),
            refused("too_many_requests", status: 429),
            refused("decode_error", status: 200),
            refused("request_error", status: 0),
            refused("disable_auto_update", status: 200, kind: "blocked"),
            refused("no_new_version_available", status: 200, kind: "up_to_date")
        ] {
            foreground(answer)
            XCTAssertEqual(scheduler.delays, [], answer.error ?? "")
        }
    }

    func testARefusedRetryStopsSilently() {
        for status in [500, 429] {
            foreground(noResponse(), refused("response_error", status: status))
            let events = plugin.events
            scheduler.runNext()
            XCTAssertEqual(plugin.events, events)
            XCTAssertEqual(scheduler.waitingCount, 0)
        }
    }

    func testAnUpToDateRetryReportsANormalResult() {
        foreground(noResponse(), refused("no_new_version_available", status: 200, kind: "up_to_date"))
        scheduler.runNext()
        XCTAssertEqual(plugin.count("updateCheckResult"), 2)
        XCTAssertEqual(plugin.count("downloadFailed"), 1)
        XCTAssertEqual(plugin.count("noNeedUpdate"), 2)
        XCTAssertEqual(plugin.readyMessages.count, 1, "appReady stays with the failed check")
    }

    func testOnlyTheForegroundCheckIsRetried() {
        updater.responses = [noResponse()]
        XCTAssertEqual(plugin.triggerBackgroundUpdateCheck(), "queued")
        XCTAssertEqual(scheduler.delays, [])
    }

    func testEveryCancellationCauseDropsAWaitingRetry() throws {
        let url = try XCTUnwrap(URL(string: "https://example.com/updates"))
        let causes: [(String, () -> Void)] = [
            ("background", { self.plugin.appMovedToBackground() }),
            ("user check", {
                self.updater.responses = [refused("response_error", status: 500)]
                _ = self.plugin.triggerBackgroundUpdateCheck()
            }),
            ("periodic check", {
                self.updater.responses = [refused("response_error", status: 500)]
                self.plugin.runPeriodicUpdateCheck(url: url)
            }),
            ("getLatest", {
                self.updater.responses = [refused("response_error", status: 500)]
                self.plugin.getLatest(self.makeCall([:]))
            }),
            ("download", {
                self.plugin.download(self.makeCall(["url": "https://example.com/a.zip", "version": "3.0.0"]))
            }),
            ("customId", { self.plugin.setCustomId(self.makeCall(["customId": "user-2"])) }),
            ("next", { self.plugin.next(self.makeCall(["id": "chosen-id"])) }),
            ("set", { self.plugin.set(self.makeCall(["id": "chosen-id"])) }),
            ("reload", { self.plugin.reload(self.makeCall([:])) }),
            ("reset", { _ = self.plugin._reset(toLastSuccessful: false, usePendingBundle: true) })
        ]
        for (name, cause) in causes {
            foreground(noResponse())
            XCTAssertEqual(scheduler.waitingCount, 1, name)
            cause()
            XCTAssertEqual(scheduler.waitingCount, 0, name)
        }
        XCTAssertEqual(updater.retries, 0)

        foreground(noResponse())
        plugin = makePlugin()
        XCTAssertEqual(scheduler.waitingCount, 0, "deinit")
    }

    func testChangingTheChannelDropsAWaitingRetry() {
        let changes: [(String, (CAPPluginCall) -> Void)] = [
            ("setChannel", { self.plugin.setChannel($0) }),
            ("unsetChannel", { self.plugin.unsetChannel($0) })
        ]
        for (name, change) in changes {
            foreground(noResponse())
            XCTAssertEqual(scheduler.waitingCount, 1, name)
            let resolved = expectation(description: name)
            let call: CAPPluginCall = CAPPluginCall(
                callbackId: "test",
                methodName: name,
                options: ["channel": "beta"],
                success: { _, _ in resolved.fulfill() },
                error: { _ in XCTFail(name) }
            )
            change(call)
            wait(for: [resolved], timeout: 10)
            XCTAssertEqual(scheduler.waitingCount, 0, name)
        }
    }

    func testManualModeNeverRetries() {
        foreground(noResponse())
        plugin.setAutoUpdateModeForTesting("off")
        scheduler.runNext()
        plugin.appMovedToForeground()
        XCTAssertEqual(updater.checks, 1)
        XCTAssertEqual(updater.retries, 0)
        XCTAssertEqual(scheduler.waitingCount, 0)
    }

    func testOnlyDownloadModeNeverQueues() {
        plugin.setAutoUpdateModeForTesting("onlyDownload")
        foreground(noResponse(), update())
        scheduler.runNext()
        XCTAssertEqual(updater.downloads, 1)
        XCTAssertNil(updater.queued)
        XCTAssertEqual(plugin.reloads, 0)
        XCTAssertEqual(plugin.count("updateAvailable"), 1)
    }

    func testChangedServerAppOrChannelStopsTheRetryBeforeItsRequest() {
        let changes: [() -> Void] = [
            { self.plugin.setUpdateUrlForTesting("https://example.com/other") },
            { self.updater.appId = "com.example.other" },
            { self.updater.defaultChannel = "beta" }
        ]
        for change in changes {
            foreground(noResponse())
            change()
            scheduler.runNext()
        }
        XCTAssertEqual(updater.retries, 0)
    }

    func testARecoveryKeepsABundleQueuedAfterTheOriginalFailure() {
        // The app calls next() while the recovered transfer runs.
        foreground(noResponse(), update())
        updater.onTransfer = { [plugin] in plugin.next(CAPPluginCall(
            callbackId: "test", methodName: "next", options: ["id": "chosen-id"], success: { _, _ in }, error: { _ in }
        )) }
        scheduler.runNext()
        XCTAssertEqual(updater.downloads, 1)
        XCTAssertEqual(updater.queued, "chosen-id")

        // Queued between the failure and the retry by a path that does not end the session.
        updater.onTransfer = {}
        for response in [update(), builtin()] {
            updater.queued = nil
            foreground(noResponse(), response)
            updater.queued = "chosen-id"
            plugin.queuedBundleGeneration &+= 1
            scheduler.runNext()
            XCTAssertEqual(updater.queued, "chosen-id", response.version)
        }

        // A bundle that was already waiting when the check failed is replaced, like by any other check.
        foreground(noResponse(), update())
        scheduler.runNext()
        XCTAssertEqual(updater.queued, "downloaded-id")
    }

    func testAnAnswerForAnotherUserOrBundleIsIgnored() {
        let other = BundleInfo(id: "other-id", version: "1.5.0", status: .SUCCESS, downloaded: Date(), checksum: "abc123")
        let changes: [() -> Void] = [
            { self.updater.customId = "user-2" },
            { self.updater.current = other }
        ]
        for change in changes {
            foreground(noResponse(), update())
            updater.onRetry = { _ in change() }
            scheduler.runNext()
            XCTAssertEqual(updater.downloads, 0)
        }
    }

    func testCancellationAfterTheAnswerStillStopsTheTransfer() {
        // Paused before the recovered check runs.
        foreground(noResponse(), update())
        var events = plugin.events
        plugin.holdWork = true
        scheduler.runNext()
        plugin.heldWork.removeFirst()() // The retry request: its answer starts the recovered check.
        plugin.appMovedToBackground()
        plugin.holdWork = false
        plugin.heldWork.removeFirst()()
        XCTAssertEqual(updater.downloads, 0, "background")
        XCTAssertEqual(plugin.events, events)
        plugin.heldWork = []

        // Cancelled at the last moment.
        let causes: [(String, () -> Void)] = [
            ("background", { self.plugin.appMovedToBackground() }),
            ("customId", { self.updater.customId = "user-2" }),
            ("close", { self.plugin.updateCheckRetry.close() })
        ]
        for (name, cause) in causes {
            foreground(noResponse(), update())
            events = plugin.events
            updater.beforeTransfer = cause
            scheduler.runNext()
            updater.beforeTransfer = {}
            XCTAssertEqual(updater.downloads, 0, name)
            XCTAssertNil(updater.queued, name)
            XCTAssertEqual(plugin.events, events, "dropped silently")
        }

        let checks = updater.checks
        foreground(refused("no_new_version_available", status: 200, kind: "up_to_date"))
        XCTAssertEqual(updater.checks, checks + 1, "The download state was released")
    }

    func testACheckStartedWhileARecoveryEndsDoesNotDuplicateReadiness() {
        let upToDate = refused("no_new_version_available", status: 200, kind: "up_to_date")
        foreground(noResponse(), upToDate, upToDate)
        XCTAssertEqual(plugin.readyMessages.count, 1)
        plugin.onEvent = { [plugin] name in
            if name == "noNeedUpdate" {
                plugin.onEvent = { _ in }
                _ = plugin.triggerBackgroundUpdateCheck()
            }
        }
        scheduler.runNext()
        XCTAssertEqual(updater.checks, 2)
        XCTAssertEqual(plugin.readyMessages.count, 2, "One per ordinary check, none for the recovery")
    }

    func testARecoveryReplacedAfterTheDownloadTimeoutDoesNotReportReadiness() {
        foreground(noResponse(), update())
        updater.onTransfer = { [plugin, updater] in
            plugin.setVersionDownloadInProgressForTesting(version: "2.0.0", startedAt: Date(timeIntervalSinceNow: -601))
            updater.responses = [refused("no_new_version_available", status: 200, kind: "up_to_date")]
            _ = plugin.triggerBackgroundUpdateCheck()
        }
        scheduler.runNext()
        XCTAssertEqual(updater.checks, 2)
        XCTAssertEqual(updater.downloads, 1)
        XCTAssertEqual(plugin.readyMessages.count, 2, "One per ordinary check, none for the late recovery")
    }

    func testBackgroundDuringARunningRetryAbortsItAndIgnoresItsAnswer() {
        foreground(noResponse(), update())
        updater.onRetry = { [plugin] _ in plugin.appMovedToBackground() }
        scheduler.runNext()
        XCTAssertEqual(updater.retries, 1)
        XCTAssertEqual(updater.downloads, 0)
        XCTAssertNil(updater.queued)
        XCTAssertEqual(scheduler.waitingCount, 0)
    }

    func testARecoveredCheckOnlyQueuesInEveryDirectMode() {
        for mode in ["always", "atInstall", "onLaunch"] {
            foreground(noResponse(), update())
            updater.queued = nil
            // Whatever is left of the one-time onLaunch install must survive the retry.
            plugin.configureDirectUpdateModeForTesting(mode)
            plugin.readyMessages = []
            scheduler.runNext()
            XCTAssertEqual(updater.queued, "downloaded-id", mode)
            XCTAssertEqual(plugin.reloads, 0, mode)
            XCTAssertFalse(plugin.hasConsumedOnLaunchDirectUpdateForTesting, mode)
            XCTAssertEqual(plugin.readyMessages, [], "A retry must not touch appReady or the splash screen")
            plugin.configureDirectUpdateModeForTesting("false")
        }
    }

    // MARK: - Classification of real transport failures

    private func makeRealUpdater() -> CapgoUpdater {
        let real = CapgoUpdater()
        real.setLogger(Logger.quietForTests("UpdateCheckRetryTests"))
        real.httpsOnly = false
        return real
    }

    func testOnlyFailuresWithoutAnHttpResponseAreRetryable() throws {
        let server = try LoopbackHTTPServer()
        let real = makeRealUpdater()
        let url = server.baseURL.appendingPathComponent("updates")

        server.respond { _ in .init(status: 200, body: Data(), dropConnection: true) }
        XCTAssertTrue(real.getLatest(url: url, channel: nil).noHttpResponse, "dropped")

        let body = Data(#"{"version":"2.0.0"}"#.utf8)
        // Without a content type URLSession waits for more bytes to guess one, and never reports the response.
        let json = ["Content-Type": "application/json"]
        server.respond { _ in .init(status: 200, body: body, headers: json, truncateBodyAt: 5) }
        XCTAssertFalse(real.getLatest(url: url, channel: nil).noHttpResponse, "headers were received")

        for status in [429, 500] {
            server.respond { _ in .init(status: status, body: body) }
            XCTAssertFalse(real.getLatest(url: url, channel: nil).noHttpResponse)
        }

        server.respond { request in
            request.path == "/updates"
                ? .init(status: 302, body: Data(), headers: ["Location": "/moved"])
                : .init(status: 200, body: Data(), dropConnection: true)
        }
        XCTAssertFalse(real.getLatest(url: url, channel: nil).noHttpResponse, "a redirect is an answer")

        server.stop()
        XCTAssertTrue(makeRealUpdater().getLatest(url: url, channel: nil).noHttpResponse, "refused")

        for code in [NSURLErrorServerCertificateUntrusted, NSURLErrorSecureConnectionFailed, NSURLErrorUnknown, NSURLErrorAppTransportSecurityRequiresSecureConnection, NSURLErrorCancelled] {
            XCTAssertFalse(CapgoUpdater.isTransientNetworkFailure(NSError(domain: NSURLErrorDomain, code: code)))
        }
    }

    func testCancellationAbortsTheRunningRequest() throws {
        let server = try LoopbackHTTPServer()
        server.respond { _ in
            .init(status: 200, body: Data("{}".utf8), waitBeforeResponse: { false }, waitBeforeResponseTimeout: 8)
        }
        let cancellation = RequestCancellation()
        DispatchQueue.global().asyncAfter(deadline: .now() + 0.2) { cancellation.cancel() }
        let start = Date()
        let res = makeRealUpdater().getLatestCancellable(url: server.baseURL, cancellation: cancellation)
        XCTAssertLessThan(Date().timeIntervalSince(start), 6)
        XCTAssertFalse(res.noHttpResponse)
        server.stop()
    }

    deinit {
        // SwiftLint required_deinit; no owned resources to release.
    }
}

/// A foreground that finds a recovered check running relies on it for its appReady.
final class UpdateCheckRetryReadinessTests: UpdateCheckRetryTestCase {
    private func backgroundThenForeground() {
        plugin.appMovedToBackground()
        plugin.appMovedToForeground()
    }

    private func waitUntil(_ condition: () -> Bool) {
        let limit = Date(timeIntervalSinceNow: 5)
        while !condition() && Date() < limit {
            RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.01))
        }
    }

    func testAForegroundDuringARecoveredDownloadGetsOneAppReady() {
        for mode in ["false", "always", "atInstall", "onLaunch"] {
            foreground(noResponse(), update())
            plugin.configureDirectUpdateModeForTesting(mode)
            updater.queued = nil
            updater.onTransfer = { self.backgroundThenForeground() }
            plugin.readyMessages = []
            scheduler.runNext()
            XCTAssertEqual(plugin.readyMessages.count, 1, mode)
            XCTAssertEqual(updater.queued, "downloaded-id", mode)
            XCTAssertEqual(plugin.reloads, 0, mode)
            plugin.configureDirectUpdateModeForTesting("false")
        }
    }

    func testAForegroundDuringARecoveredDownloadHidesTheSplash() {
        for failure in [nil, URLError(.networkConnectionLost)] {
            plugin.realReady = true
            foreground(noResponse(), update())
            waitUntil { plugin.count("appReady") == 1 }
            plugin.configureDirectUpdateModeForTesting("always")
            plugin.configureAutoSplashscreenForTesting(enabled: true, timeoutMs: 60_000)
            updater.transferError = failure
            updater.onTransfer = {
                self.backgroundThenForeground()
                XCTAssertTrue(self.plugin.hasSplashscreenTimeoutScheduledForTesting(), "The splash is up")
            }
            scheduler.runNext()
            waitUntil { !plugin.hasSplashscreenTimeoutScheduledForTesting() }
            XCTAssertFalse(plugin.hasSplashscreenTimeoutScheduledForTesting(), "The splash was hidden")
            XCTAssertEqual(plugin.count("appReady"), 2, "The failed check, then the foreground")
            XCTAssertEqual(plugin.reloads, 0)
            updater.resetIncompleteDownloadRetryCount(version: "2.0.0")
            plugin = makePlugin()
        }
    }

    func testAForegroundDuringAFailingRecoveredDownloadGetsOneAppReady() {
        foreground(noResponse(), update())
        updater.transferError = URLError(.networkConnectionLost)
        updater.onTransfer = { self.backgroundThenForeground() }
        plugin.readyMessages = []
        scheduler.runNext()
        XCTAssertEqual(updater.downloads, 1)
        XCTAssertEqual(plugin.readyMessages.count, 1)
        XCTAssertNil(updater.queued)
    }

    func testAForegroundBeforeADroppedTransferGetsOneAppReady() {
        foreground(noResponse(), update())
        updater.beforeTransfer = { self.backgroundThenForeground() }
        plugin.readyMessages = []
        scheduler.runNext()
        XCTAssertEqual(updater.downloads, 0)
        XCTAssertEqual(plugin.readyMessages.count, 1)
    }

    func testARecoveredDownloadStaysSilentWithoutANewForeground() {
        for failure in [nil, URLError(.networkConnectionLost)] {
            foreground(noResponse(), update())
            updater.transferError = failure
            plugin.readyMessages = []
            scheduler.runNext()
            XCTAssertEqual(plugin.readyMessages, [])
        }
        XCTAssertEqual(updater.downloads, 2)
    }

    func testTwoForegroundsDuringOneDownloadBehaveLikeWithANormalCheck() {
        updater.onTransfer = {
            self.backgroundThenForeground()
            self.backgroundThenForeground()
        }
        foreground(update())
        XCTAssertEqual(plugin.readyMessages.count, 1, "normal check")

        foreground(noResponse(), update())
        plugin.readyMessages = []
        scheduler.runNext()
        XCTAssertEqual(plugin.readyMessages.count, 1, "recovered check")
        XCTAssertEqual(updater.downloads, 2)
    }

    deinit {
        // SwiftLint required_deinit; no owned resources to release.
    }
}
