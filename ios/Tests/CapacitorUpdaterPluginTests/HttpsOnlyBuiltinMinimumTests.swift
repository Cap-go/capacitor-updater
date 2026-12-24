import XCTest
@testable import CapacitorUpdaterPlugin

/// `httpsOnly` and `builtinMinimum` download gates.
final class HttpsOnlyBuiltinMinimumTests: XCTestCase {
    private final class StatsTrackingCapgoUpdater: CapgoUpdater {
        var sentStatsActions: [String] = []

        @discardableResult
        override func sendStats(
            action: String,
            versionName: String? = nil,
            oldVersionName: String? = "",
            appIdOverride: String? = nil
        ) -> Bool {
            sentStatsActions.append(action)
            return true
        }
    }

    private final class RejectingSendStatsCapgoUpdater: CapgoUpdater {
        var sentStatsActions: [String] = []
        var sendStatsAttemptCount = 0

        @discardableResult
        override func sendStats(
            action: String,
            versionName: String? = nil,
            oldVersionName: String? = "",
            appIdOverride: String? = nil
        ) -> Bool {
            sendStatsAttemptCount += 1
            return false
        }
    }

    private final class FlakySendStatsCapgoUpdater: CapgoUpdater {
        var sentStatsActions: [String] = []
        var sendStatsAttemptCount = 0

        @discardableResult
        override func sendStats(
            action: String,
            versionName: String? = nil,
            oldVersionName: String? = "",
            appIdOverride: String? = nil
        ) -> Bool {
            sendStatsAttemptCount += 1
            if sendStatsAttemptCount == 1 {
                return false
            }
            sentStatsActions.append(action)
            return true
        }
    }

    private func makeUpdater(statsUrl: String = "https://example.com/stats") -> StatsTrackingCapgoUpdater {
        let updater = StatsTrackingCapgoUpdater()
        updater.setLogger(Logger(withTag: "HttpsOnlyBuiltinMinimumTests", options: Logger.Options(level: .silent)))
        updater.statsUrl = statsUrl
        return updater
    }

    func testDefaultsAreHttpsOnlyOnAndBuiltinMinimumOff() throws {
        let updater = makeUpdater()
        XCTAssertTrue(updater.httpsOnly)
        XCTAssertFalse(updater.builtinMinimum)
        XCTAssertTrue(RedirectPolicyDelegate().httpsOnly)
        updater.versionBuild = "2.0.0"
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("1.0.0"))
        XCTAssertNotNil(updater.checkAllowedScheme(try XCTUnwrap(URL(string: "http://example.com/a.zip"))))
        XCTAssertTrue(updater.sentStatsActions.isEmpty)
    }

    // MARK: - builtinMinimum

    func testStartupFloorRejectionPreservesDifferentFallback() {
        let updater = StatsTrackingCapgoUpdater()
        updater.setLogger(Logger(withTag: "StartupFloor", options: Logger.Options(level: .silent)))
        let previous = updater.captureResetState()
        defer { updater.restoreResetState(previous) }
        updater.restoreResetState(CapgoUpdater.ResetState(
            currentBundlePath: "/bundles/rejected", fallbackBundleId: "last-good", nextBundleId: nil
        ))

        updater.resetRejectedStartupBundle()

        XCTAssertTrue(updater.isUsingBuiltin())
        XCTAssertEqual(updater.captureResetState().fallbackBundleId, "last-good")
    }

    func testBuiltinMinimumRejectsVersionBelowNative() throws {
        let updater = makeUpdater()
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9")) { error in
            XCTAssertEqual((error as NSError).code, 8)
            XCTAssertEqual(
                (error as NSError).localizedDescription,
                "Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum)"
            )
        }
        XCTAssertEqual(updater.sentStatsActions, ["version_below_native"])
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("2.0.0"))
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("2.0.1"))
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("2.0.0-beta.1"))
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9-rc.1"))
        // Dotted build metadata must not disable the floor.
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9+build.42"))
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("2.0.0+build.42"))
        updater.versionBuild = "2.0.0+ci.7"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        // Unparseable versions never block.
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("builtin"))
        updater.versionBuild = "not-a-version"
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("0.0.1"))
    }

    /// Build metadata before the numeric core does not bypass the builtin minimum floor.
    func testBuiltinMinimumSkipsEmptyNumericCore() {
        let updater = makeUpdater()
        updater.builtinMinimum = true
        updater.versionBuild = "+2.0.0"
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertTrue(updater.sentStatsActions.isEmpty)
    }

    func testBuiltinMinimumComparesComponentsBeyondIntRange() {
        let updater = makeUpdater()
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9223372036854775808.0")) { error in
            XCTAssertEqual(
                (error as NSError).localizedDescription,
                "Bundle version 1.9223372036854775808.0 is below native version 2.0.0 (builtinMinimum)"
            )
        }
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("9223372036854775808.0.0"))
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("002.0.0"))
        updater.versionBuild = "1.0.0"
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("1.9223372036854775808.0"))
        XCTAssertEqual(updater.sentStatsActions, ["version_below_native"])
    }

    /// A rejection whose stat is dropped must not suppress the first report once stats can be queued.
    func testBuiltinMinimumReportsRejectionDroppedByPreviewOrMissingStatsUrl() {
        let updater = makeUpdater()
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        #if CAPGO_UPDATER_PREVIEW
        let previewDeferred = makeUpdater(statsUrl: "https://example.com/stats")
        previewDeferred.builtinMinimum = true
        previewDeferred.versionBuild = "2.0.0"
        previewDeferred.previewSession = true
        XCTAssertThrowsError(try previewDeferred.requireVersionNotBelowBuiltin("1.9.9", deferVersionBelowNativeStat: true))
        XCTAssertEqual(previewDeferred.sentStatsActions, [])
        previewDeferred.previewSession = false
        previewDeferred.flushPendingVersionBelowNativeStat()
        XCTAssertEqual(previewDeferred.sentStatsActions, ["version_below_native"])

        updater.previewSession = true
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(updater.sentStatsActions, [])
        updater.previewSession = false
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(updater.sentStatsActions, ["version_below_native"])
        #endif

        let withoutStatsUrl = makeUpdater(statsUrl: "")
        withoutStatsUrl.builtinMinimum = true
        withoutStatsUrl.versionBuild = "2.0.0"
        XCTAssertThrowsError(try withoutStatsUrl.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(withoutStatsUrl.sentStatsActions, [])
        withoutStatsUrl.statsUrl = "https://example.com/stats"
        XCTAssertThrowsError(try withoutStatsUrl.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(withoutStatsUrl.sentStatsActions, ["version_below_native"])

        let startupRecovery = makeUpdater(statsUrl: "")
        startupRecovery.builtinMinimum = true
        startupRecovery.versionBuild = "2.0.0"
        XCTAssertThrowsError(try startupRecovery.requireVersionNotBelowBuiltin("1.9.9", deferVersionBelowNativeStat: true))
        XCTAssertEqual(startupRecovery.sentStatsActions, [])
        startupRecovery.statsUrl = "https://example.com/stats"
        startupRecovery.flushPendingVersionBelowNativeStat()
        XCTAssertEqual(startupRecovery.sentStatsActions, ["version_below_native"])
    }

    func testPreviewFloorRejectionDoesNotLatchWithoutExplicitDeferral() throws {
        #if CAPGO_UPDATER_PREVIEW
        let updater = makeUpdater(statsUrl: "https://example.com/stats")
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        updater.previewSession = true
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(updater.sentStatsActions, [])
        updater.previewSession = false
        updater.flushPendingVersionBelowNativeStat()
        XCTAssertEqual(updater.sentStatsActions, [])
        #endif
    }

    func testBuiltinMinimumDiscardsDeferredRejectionsWhenStatsUrlExplicitlyEmpty() throws {
        let updater = makeUpdater(statsUrl: "")
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9", deferVersionBelowNativeStat: true))
        XCTAssertEqual(updater.sentStatsActions, [])
        updater.flushPendingVersionBelowNativeStat()
        XCTAssertEqual(updater.sentStatsActions, [])
        updater.statsUrl = "https://example.com/stats"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.8"))
        updater.flushPendingVersionBelowNativeStat()
        XCTAssertEqual(updater.sentStatsActions, ["version_below_native"])
    }

    func testBuiltinMinimumFlushesDistinctDeferredRejections() throws {
        let updater = makeUpdater(statsUrl: "")
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9", deferVersionBelowNativeStat: true))
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.8", deferVersionBelowNativeStat: true))
        XCTAssertEqual(updater.sentStatsActions, [])
        updater.statsUrl = "https://example.com/stats"
        updater.flushPendingVersionBelowNativeStat()
        XCTAssertEqual(updater.sentStatsActions, ["version_below_native", "version_below_native"])
    }

    func testBuiltinMinimumDefersWhenImmediateStatSendFails() throws {
        let updater = FlakySendStatsCapgoUpdater()
        updater.setLogger(Logger(withTag: "HttpsOnlyBuiltinMinimumTests", options: Logger.Options(level: .silent)))
        updater.statsUrl = "https://example.com/stats"
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9", deferVersionBelowNativeStat: true))
        XCTAssertEqual(updater.sentStatsActions, [])
        updater.flushPendingVersionBelowNativeStat()
        XCTAssertEqual(updater.sentStatsActions, ["version_below_native"])
    }

    func testVersionFloorRejectionMarkerOnlyAfterQueuedStat() throws {
        let flakyUpdater = FlakySendStatsCapgoUpdater()
        flakyUpdater.setLogger(Logger(withTag: "HttpsOnlyBuiltinMinimumTests", options: Logger.Options(level: .silent)))
        flakyUpdater.statsUrl = "https://example.com/stats"
        flakyUpdater.builtinMinimum = true
        flakyUpdater.versionBuild = "2.0.0"
        XCTAssertThrowsError(try flakyUpdater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(flakyUpdater.sentStatsActions, [])
        XCTAssertEqual(flakyUpdater.sendStatsAttemptCount, 1)
        XCTAssertThrowsError(try flakyUpdater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(flakyUpdater.sentStatsActions, ["version_below_native"])
        XCTAssertEqual(flakyUpdater.sendStatsAttemptCount, 2)

        let rejectingUpdater = RejectingSendStatsCapgoUpdater()
        rejectingUpdater.setLogger(Logger(withTag: "HttpsOnlyBuiltinMinimumTests", options: Logger.Options(level: .silent)))
        rejectingUpdater.statsUrl = "https://example.com/stats"
        rejectingUpdater.builtinMinimum = true
        rejectingUpdater.versionBuild = "2.0.0"
        XCTAssertThrowsError(try rejectingUpdater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(rejectingUpdater.sentStatsActions, [])
        XCTAssertEqual(rejectingUpdater.sendStatsAttemptCount, 1)
        XCTAssertThrowsError(try rejectingUpdater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(rejectingUpdater.sentStatsActions, [])
        XCTAssertEqual(rejectingUpdater.sendStatsAttemptCount, 2)
    }

    /// Duplicate reporting is suppressed without caching validation or hiding changes to the native floor or opt-out.
    func testVersionFloorStatsFollowPolicyChanges() throws {
        let updater = makeUpdater()
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(updater.sentStatsActions.count, 1)
        updater.versionBuild = "3.0.0"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(updater.sentStatsActions.count, 2)
        updater.builtinMinimum = false
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        updater.builtinMinimum = true
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(updater.sentStatsActions.count, 3)
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("3.0.0"))
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(updater.sentStatsActions.count, 4)
    }

    func testBuiltinMinimumGatesDownloadBeforeNetwork() throws {
        let updater = makeUpdater()
        updater.builtinMinimum = true
        updater.versionBuild = "3.0.0"
        let url = try XCTUnwrap(URL(string: "https://example.com/update.zip"))
        XCTAssertThrowsError(
            try updater.downloadVerified(url: url, version: "2.0.0", sessionKey: "", expectedChecksum: "abc")
        ) { error in
            XCTAssertEqual((error as NSError).code, 8)
        }
        let manifest = [
            ManifestEntry(file_name: "index.html", file_hash: "00", download_url: "https://example.com/f")
        ]
        XCTAssertThrowsError(
            try updater.downloadManifest(manifest: manifest, version: "2.0.0", sessionKey: "")
        ) { error in
            XCTAssertEqual((error as NSError).code, 8)
        }
    }

    // MARK: - httpsOnly

    func testHttpsOnlyRejectsPlainHttpBeforeNetwork() throws {
        let updater = makeUpdater()
        updater.httpsOnly = true
        let httpUrl = try XCTUnwrap(URL(string: "http://example.com/update.zip"))
        XCTAssertThrowsError(
            try updater.downloadVerified(url: httpUrl, version: "1.0.0", sessionKey: "", expectedChecksum: "abc")
        ) { error in
            XCTAssertEqual(
                (error as NSError).localizedDescription,
                "httpsOnly is enabled and http://example.com/update.zip is not https"
            )
        }
        let manifest = [
            ManifestEntry(file_name: "index.html", file_hash: "00", download_url: "http://example.com/f")
        ]
        XCTAssertThrowsError(
            try updater.downloadManifest(manifest: manifest, version: "1.0.0", sessionKey: "")
        ) { error in
            XCTAssertEqual((error as NSError).code, 7)
        }

        let done = expectation(description: "raw task rejected")
        var request = URLRequest(url: try XCTUnwrap(URL(string: "http://127.0.0.1:1/updates")))
        request.timeoutInterval = 1
        updater.startRawDataTask(request) { data, _, error in
            XCTAssertNil(data)
            XCTAssertEqual((error as NSError?)?.code, 7)
            done.fulfill()
        }
        wait(for: [done], timeout: 5)

        updater.httpsOnly = false
        XCTAssertNil(updater.checkAllowedScheme(httpUrl))
    }

    func testHttpsOnlyBlocksRedirectToHttpEvenWhenDowngradeAllowed() throws {
        let delegate = RedirectPolicyDelegate()
        delegate.allowHttpsToHttpRedirect = true
        delegate.httpsOnly = true
        var blocked = false
        delegate.onBlockedRedirect = { _, _ in blocked = true }
        let session = URLSession(configuration: .ephemeral)
        let task = session.dataTask(with: try XCTUnwrap(URL(string: "https://example.com/a")))
        let sourceUrl = try XCTUnwrap(URL(string: "https://example.com/a"))
        let response = try XCTUnwrap(
            HTTPURLResponse(url: sourceUrl, statusCode: 302, httpVersion: nil, headerFields: nil)
        )
        let httpRequest = URLRequest(url: try XCTUnwrap(URL(string: "http://example.com/b")))
        let placeholder = try XCTUnwrap(URL(string: "https://placeholder"))
        var forwarded: URLRequest? = URLRequest(url: placeholder)
        delegate.urlSession(session, task: task, willPerformHTTPRedirection: response, newRequest: httpRequest) {
            forwarded = $0
        }
        XCTAssertNil(forwarded)
        XCTAssertTrue(blocked)

        delegate.httpsOnly = false
        blocked = false
        delegate.urlSession(session, task: task, willPerformHTTPRedirection: response, newRequest: httpRequest) {
            forwarded = $0
        }
        XCTAssertNotNil(forwarded)
        XCTAssertFalse(blocked)
    }
}