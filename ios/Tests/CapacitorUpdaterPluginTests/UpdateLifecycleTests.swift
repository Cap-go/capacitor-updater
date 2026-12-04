import XCTest
@testable import CapacitorUpdaterPlugin
import Capacitor
import UIKit

private final class LifecycleCapgoUpdater: CapgoUpdater {
    var currentBundleValue = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "abc")
    var nextBundleValue: BundleInfo?
    var downloadedBundleValue: BundleInfo?
    var latestResponse = AppVersion()
    var getLatestCalls = 0
    var downloadCalls = 0
    var setErrorCalls = 0
    private let statsLock = NSLock()
    private var sentStats: [String] = []

    func statCount(_ action: String) -> Int {
        statsLock.lock()
        defer { statsLock.unlock() }
        return sentStats.filter { $0 == action }.count
    }

    private func record(_ action: String) {
        statsLock.lock()
        sentStats.append(action)
        statsLock.unlock()
    }

    override func getLatest(url: URL, channel: String?, appIdOverride: String? = nil) -> AppVersion {
        getLatestCalls += 1
        return latestResponse
    }

    override func getCurrentBundle() -> BundleInfo {
        currentBundleValue
    }

    override func getNextBundle() -> BundleInfo? {
        nextBundleValue
    }

    var setBundleCalls: [String] = []
    var bundlesById: [String: BundleInfo] = [:]
    var savedBundleInfoCalls: [(id: String, status: String?)] = []
    var deletedIds: [String] = []
    var restoreResetStateCalls = 0

    override func setNextBundle(next: String?) -> Bool {
        if next == nil {
            nextBundleValue = nil
        } else if let downloadedBundleValue, downloadedBundleValue.getId() == next {
            nextBundleValue = downloadedBundleValue
        } else if let next, let known = bundlesById[next] {
            nextBundleValue = known
        }
        return true
    }

    override func set(bundle: BundleInfo) -> Bool {
        setBundleCalls.append(bundle.getId())
        currentBundleValue = bundle
        return true
    }

    override func set(id: String) -> Bool {
        if let bundle = bundlesById[id] {
            return set(bundle: bundle)
        }
        return false
    }

    override func getCurrentBundleId() -> String {
        currentBundleValue.getId()
    }

    private var savedCurrentForReset: BundleInfo?
    private var savedNextForReset: BundleInfo?

    override func captureResetState() -> ResetState {
        savedCurrentForReset = currentBundleValue
        savedNextForReset = nextBundleValue
        return ResetState(
            currentBundlePath: currentBundleValue.getId(),
            fallbackBundleId: BundleInfo.ID_BUILTIN,
            nextBundleId: nextBundleValue?.getId()
        )
    }

    override func restoreResetState(_ state: ResetState) {
        restoreResetStateCalls += 1
        if let savedCurrentForReset {
            currentBundleValue = savedCurrentForReset
        }
        nextBundleValue = savedNextForReset
    }

    override func getBundleInfo(id: String?) -> BundleInfo {
        if let id, let known = bundlesById[id] {
            return known
        }
        return currentBundleValue
    }

    override func getBundleInfoByVersionName(version: String) -> BundleInfo? {
        nil
    }

    override func getBundleInfosByVersionName(version: String) -> [BundleInfo] {
        []
    }

    override func download(url: URL, version: String, sessionKey: String, link: String? = nil, comment: String? = nil) throws -> BundleInfo {
        try downloadVerified(
            url: url,
            version: version,
            sessionKey: sessionKey,
            expectedChecksum: "",
            link: link,
            comment: comment
        )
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
        downloadCalls += 1
        guard let downloadedBundleValue else {
            throw NSError(domain: "UpdateLifecycleTests", code: 1)
        }
        return downloadedBundleValue
    }

    override func setError(bundle: BundleInfo) {
        setErrorCalls += 1
        currentBundleValue = bundle.setStatus(status: BundleStatus.ERROR.storedValue)
    }

    override func saveBundleInfo(id: String, bundle: BundleInfo?) -> Bool {
        savedBundleInfoCalls.append((id: id, status: bundle?.getStatus()))
        return true
    }

    override func delete(id: String, removeInfo: Bool) -> Bool {
        deletedIds.append(id)
        return true
    }

    override func persistPendingStats() {}

    override func sendStats(action: String, versionName: String? = nil, oldVersionName: String? = "") {
        record(action)
    }

    override func sendStats(action: String, versionName: String?, oldVersionName: String?, metadata: [String: String]) {
        record(action)
    }

    override func sendStats(action: String, versionName: String?, oldVersionName: String?, metadata: [String: String], onSent: @escaping () -> Void) {
        record(action)
    }
}

private final class LifecyclePlugin: CapacitorUpdaterPlugin {
    private(set) var events: [String] = []
    private(set) var payloads: [String: [String: Any]] = [:]
    private(set) var readyMessages: [String] = []
    // Matches the real plugin without a bridge: reloads fail unless a test opts in.
    var reloadResult = false

    override func reloadCurrentBundle() -> Bool {
        reloadResult
    }

    /// Records the decoded updaterEvent type and payload.
    override func notifyListeners(_ eventName: String, data: [String: Any]?, retainUntilConsumed retain: Bool) {
        let event = decodeUpdaterEvent(eventName, data: data)
        events.append(event.name)
        if let payload = event.data {
            payloads[event.name] = payload
        }
    }

    override func endBackGroundTask() {}

    override func beginDownloadBackgroundTask() {}

    override func runBackgroundDownloadWork(_ work: @escaping () -> Void) {
        work()
    }

    override func runGetLatestWork(_ work: @escaping () -> Void) {
        work()
    }

    override func sendReadyToJs(current: BundleInfo, msg: String) {
        readyMessages.append(msg)
    }
}

final class UpdateLifecycleTests: XCTestCase {
    private var plugin = LifecyclePlugin()
    private var updater = LifecycleCapgoUpdater()
    private let delayPreferencesKey = DelayUpdateUtils.DELAY_CONDITION_PREFERENCES
    private let delayConditionModeKey = DelayUpdateUtils.DELAY_CONDITION_MODE_PREFERENCES
    private let updateUrl = URL(string: "https://example.com/updates")!
    private let lastFailedBundleKey = "CapacitorUpdater.lastFailedBundle"

    override func setUpWithError() throws {
        try super.setUpWithError()
        let testLogger = Logger(withTag: "UpdateLifecycleTests", options: Logger.Options(level: .silent))
        CryptoCipher.setLogger(testLogger)
        updater = LifecycleCapgoUpdater()
        updater.setLogger(testLogger)
        plugin = LifecyclePlugin()
        plugin.implementation = updater
        plugin.setUpdateUrlForTesting(updateUrl.absoluteString)
        plugin.setDelayUpdateUtilsForTesting(
            DelayUpdateUtils(currentVersionNative: try CapgoSemanticVersion("1.0.0"), logger: Logger(withTag: "UpdateLifecycleTests"))
        )
        UserDefaults.standard.removeObject(forKey: delayPreferencesKey)
        UserDefaults.standard.removeObject(forKey: delayConditionModeKey)
        resetRetryState()
    }

    override func tearDown() {
        UserDefaults.standard.removeObject(forKey: delayPreferencesKey)
        UserDefaults.standard.removeObject(forKey: delayConditionModeKey)
        UserDefaults.standard.removeObject(forKey: lastFailedBundleKey)
        resetRetryState()
        super.tearDown()
    }

    /// Retry budgets and integrity blocks persist in UserDefaults until a successful install; other suites
    /// (checksum failures, invalid manifests) use the same versions, so start each test from a clean budget.
    private func resetRetryState() {
        for version in ["1.0.0", "2.0.0", "3.0.0"] {
            updater.resetIncompleteDownloadRetryCount(version: version)
        }
    }

    private func pendingBundle() -> BundleInfo {
        BundleInfo(id: "bundle-2", version: "2.0.0", status: .PENDING, downloaded: Date(), checksum: "abc")
    }

    private func latest(version: String) -> AppVersion {
        let latest = AppVersion()
        latest.version = version
        latest.url = "https://example.com/update.zip"
        latest.checksum = "abc"
        return latest
    }

    private func spinMainRunLoop(seconds: TimeInterval) {
        let done = expectation(description: "main run loop")
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds) {
            done.fulfill()
        }
        wait(for: [done], timeout: max(seconds + 5, 10))
    }

    // set() activated the pending next bundle but left it stored, so getNextBundle() kept
    // returning the bundle that was already running.
    func testClearNextBundleIfCurrentDropsTheRunningBundle() {
        updater.currentBundleValue = pendingBundle()
        updater.nextBundleValue = pendingBundle()

        XCTAssertTrue(updater.clearNextBundleIfCurrent())
        XCTAssertNil(updater.nextBundleValue)
    }

    func testClearNextBundleIfCurrentKeepsADifferentNextBundle() {
        updater.nextBundleValue = pendingBundle()

        XCTAssertFalse(updater.clearNextBundleIfCurrent())
        XCTAssertEqual(updater.nextBundleValue?.getId(), "bundle-2")
    }

    // A suspended app can resume with the rollback timer already expired, before
    // willEnterForeground re-arms it: the bundle must not be rolled back in background.
    func testRollbackCheckWaitsForTheNextForegroundWhileInBackground() {
        updater.currentBundleValue = pendingBundle()
        plugin.setAppReadyTimeoutForTesting(10)

        plugin.appMovedToBackground()
        plugin.DeferredNotifyAppReadyCheck()

        XCTAssertFalse(plugin.events.contains("updateFailed"))
        XCTAssertEqual(updater.setErrorCalls, 0)

        // The next foreground arms a fresh check, which rolls back a page that never confirmed.
        plugin.appMovedToForeground()
        spinMainRunLoop(seconds: 0.5)

        XCTAssertTrue(plugin.events.contains("updateFailed"))
        XCTAssertEqual(updater.setErrorCalls, 1)
    }

    func testRollbackCheckStillRunsInForeground() {
        updater.currentBundleValue = pendingBundle()

        plugin.DeferredNotifyAppReadyCheck()

        XCTAssertTrue(plugin.events.contains("updateFailed"))
        XCTAssertEqual(updater.setErrorCalls, 1)
    }

    // app_launch_timeout used to be sent on every rollback of the launch.
    func testLaunchTimeoutIsReportedOncePerLaunch() {
        updater.statsUrl = "https://stats.example.com"
        updater.currentBundleValue = pendingBundle()
        plugin.checkRevert()
        updater.currentBundleValue = BundleInfo(id: "bundle-3", version: "3.0.0", status: .PENDING, downloaded: Date(), checksum: "abc")
        plugin.checkRevert()

        XCTAssertEqual(updater.statCount("update_fail"), 2)
        XCTAssertEqual(updater.statCount("app_launch_timeout"), 1)
    }

    // The periodic check used to download on error responses (empty version != current).
    func testPeriodicCheckReportsErrorResponsesWithoutDownloading() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        let response = AppVersion()
        response.error = "no_new_version_available"
        response.kind = "up_to_date"
        response.message = "No new version available"
        updater.latestResponse = response

        plugin.runPeriodicUpdateCheck(url: updateUrl)

        XCTAssertEqual(updater.getLatestCalls, 1)
        XCTAssertEqual(plugin.payloads["updateCheckResult"]?["kind"] as? String, "up_to_date")
        XCTAssertFalse(plugin.events.contains("downloadFailed"))
    }

    func testPeriodicCheckDoesNotDownloadTheCurrentVersion() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        updater.latestResponse = latest(version: "1.0.0")

        plugin.runPeriodicUpdateCheck(url: updateUrl)

        XCTAssertEqual(updater.getLatestCalls, 1)
        XCTAssertFalse(plugin.events.contains("updateCheckResult"))
    }

    func testPeriodicCheckDownloadsANewVersion() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        updater.latestResponse = latest(version: "2.0.0")
        updater.downloadedBundleValue = pendingBundle()

        plugin.runPeriodicUpdateCheck(url: updateUrl)

        XCTAssertEqual(updater.getLatestCalls, 2)
        XCTAssertEqual(updater.downloadCalls, 1)
    }

    // A silent push downloaded the update in the background but only queued it, so the
    // user opened the old bundle: the install waited for a didEnterBackground that a
    // background launch never posts.
    func testBackgroundDownloadInstallsRightAwayWhileInBackground() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        updater.latestResponse = latest(version: "2.0.0")
        updater.downloadedBundleValue = pendingBundle()
        plugin.reloadResult = true
        plugin.appMovedToBackground()

        plugin.runPeriodicUpdateCheck(url: updateUrl)

        XCTAssertEqual(updater.setBundleCalls, ["bundle-2"])
        XCTAssertEqual(updater.currentBundleValue.getId(), "bundle-2")
        XCTAssertNil(updater.nextBundleValue)
        let reported = plugin.payloads["noNeedUpdate"]?["bundle"] as? [String: Any]
        XCTAssertEqual(reported?["id"] as? String, "bundle-2")
        XCTAssertEqual(plugin.readyMessages.last, "update downloaded and installed in background")
    }

    func testFailedBackgroundReloadKeepsThePreviousBundleActive() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        updater.latestResponse = latest(version: "2.0.0")
        updater.downloadedBundleValue = pendingBundle()
        plugin.appMovedToBackground()

        plugin.runPeriodicUpdateCheck(url: updateUrl)

        XCTAssertEqual(updater.setBundleCalls, ["bundle-2"])
        XCTAssertEqual(updater.currentBundleValue.getId(), "current-id")
        XCTAssertEqual(updater.nextBundleValue?.getId(), "bundle-2")
        let reported = plugin.payloads["noNeedUpdate"]?["bundle"] as? [String: Any]
        XCTAssertEqual(reported?["id"] as? String, "current-id")
        XCTAssertEqual(plugin.readyMessages.last, "update downloaded, will install next background")
    }

    func testForegroundDownloadWaitsForTheNextBackground() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        updater.latestResponse = latest(version: "2.0.0")
        updater.downloadedBundleValue = pendingBundle()

        plugin.runPeriodicUpdateCheck(url: updateUrl)

        XCTAssertEqual(updater.setBundleCalls, [])
        XCTAssertEqual(updater.nextBundleValue?.getId(), "bundle-2")
    }

    func testAlwaysModeDoesNotInstallQueuedBundleWhileInBackground() {
        plugin.setAutoUpdateModeForTesting("always")
        updater.latestResponse = latest(version: "2.0.0")
        updater.downloadedBundleValue = pendingBundle()
        plugin.appMovedToBackground()

        plugin.runPeriodicUpdateCheck(url: updateUrl)

        XCTAssertEqual(updater.setBundleCalls, [])
        XCTAssertEqual(updater.nextBundleValue?.getId(), "bundle-2")
    }

    func testOnLaunchRetriesQueuedBundleOnForegroundAfterFailedDirectReload() {
        plugin.setAutoUpdateModeForTesting("onLaunch")
        updater.latestResponse = latest(version: "2.0.0")
        updater.downloadedBundleValue = pendingBundle()
        plugin.reloadResult = false

        plugin.runPeriodicUpdateCheck(url: updateUrl)

        XCTAssertEqual(updater.currentBundleValue.getId(), "current-id")
        XCTAssertEqual(updater.nextBundleValue?.getId(), "bundle-2")

        plugin.reloadResult = true
        plugin.appMovedToForeground()

        XCTAssertEqual(updater.setBundleCalls, ["bundle-2"])
        XCTAssertEqual(updater.currentBundleValue.getId(), "bundle-2")
        XCTAssertNil(updater.nextBundleValue)
    }

    // triggerUpdateCheck returned "preview_session" (not in the TS union) and never "unavailable".
    func testTriggerUpdateCheckIsUnavailableWhenAutoUpdateIsDisabled() {
        XCTAssertEqual(plugin.triggerBackgroundUpdateCheck(), "unavailable")
        XCTAssertEqual(updater.getLatestCalls, 0)
    }

    func testTriggerUpdateCheckIsUnavailableDuringAPreviewSession() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        plugin.previewSessionEnabled = true

        XCTAssertEqual(plugin.triggerBackgroundUpdateCheck(), "unavailable")
        XCTAssertEqual(updater.getLatestCalls, 0)
    }

    func testTriggerUpdateCheckQueuesWhenAutoUpdateIsEnabled() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        updater.latestResponse = latest(version: "1.0.0")

        XCTAssertEqual(plugin.triggerBackgroundUpdateCheck(), "queued")
        XCTAssertEqual(updater.getLatestCalls, 1)
    }

    // Malformed stored delay conditions used to crash on `kind as! String`.
    func testParseDelayConditionsDropsMalformedEntries() {
        let json = #"[{"value":"1"},{"kind":1},"text",3,{"kind":"kill","value":""},{"kind":"background"}]"#

        let conditions = DelayUpdateUtils.parseDelayConditions(json: json)

        XCTAssertEqual(conditions.map { $0.getKind() }, ["kill", "background"])
        XCTAssertTrue(DelayUpdateUtils.parseDelayConditions(json: "not json").isEmpty)
        XCTAssertTrue(DelayUpdateUtils.parseDelayConditions(json: #"{"kind":"kill"}"#).isEmpty)
    }

    func testCheckCancelDelaySurvivesMalformedStoredConditions() throws {
        UserDefaults.standard.set(#"[1,{"value":"1"},{"kind":"kill","value":""}]"#, forKey: delayPreferencesKey)

        plugin.appMovedToBackground()

        let stored = try XCTUnwrap(UserDefaults.standard.string(forKey: delayPreferencesKey))
        XCTAssertEqual(DelayUpdateUtils.parseDelayConditions(json: stored).map { $0.getKind() }, ["kill"])
    }

    func testDirectUpdateSurvivesMalformedStoredConditions() {
        plugin.configureDirectUpdateModeForTesting("always")
        updater.latestResponse = latest(version: "2.0.0")
        updater.downloadedBundleValue = pendingBundle()
        UserDefaults.standard.set(#"[{"value":"1"},{"kind":"kill","value":""}]"#, forKey: delayPreferencesKey)

        plugin.backgroundDownload()

        XCTAssertEqual(updater.downloadCalls, 1)
        XCTAssertEqual(plugin.readyMessages, ["Update delayed until delay conditions met"])
    }

    func testGetLatestRejectsEmptyAndInvalidUpdateUrlWithoutCrashing() throws {
        for invalidUrl in ["", "   \n\t  ", "ht tp://invalid url"] {
            plugin.setUpdateUrlForTesting(invalidUrl)
            let rejected = expectation(description: "getLatest rejected for '\(invalidUrl)'")
            var errorMessage: String?

            let call = try XCTUnwrap(CAPPluginCall(
                callbackId: "get-latest-invalid",
                options: [:],
                success: { _, _ in
                    XCTFail("Expected getLatest to reject for invalid URL '\(invalidUrl)'")
                },
                error: { error in
                    errorMessage = error?.message
                    rejected.fulfill()
                }
            ))

            plugin.getLatest(call)
            wait(for: [rejected], timeout: 2.0)
            XCTAssertEqual(errorMessage, "Invalid updateUrl")
            XCTAssertEqual(updater.getLatestCalls, 0)
        }
    }

    func testSetMultiDelayRejectsInvalidAndNonJsonPayloadsWithoutThrowing() throws {
        let invalidInputs: [Any] = [
            "not-an-array",
            [NSNull()],
            ["primitive"],
            [["kind": "date", "value": Date()]]
        ]

        for input in invalidInputs {
            var rejectedMessage: String?
            let call = try XCTUnwrap(CAPPluginCall(
                callbackId: "set-multi-delay-invalid",
                options: ["delayConditions": input],
                success: { _, _ in
                    XCTFail("Expected setMultiDelay to reject invalid payload")
                },
                error: { error in
                    rejectedMessage = error?.message
                }
            ))

            plugin.setMultiDelay(call)
            XCTAssertNotNil(rejectedMessage)
        }

        XCTAssertEqual(plugin.toJsonForTesting(object: Date()), "")
        XCTAssertEqual(plugin.toJsonForTesting(object: [["kind": "kill"]]), #"[{"kind":"kill"}]"#)

        var resolved = false
        let jsOptions = JSTypes.coerceDictionaryToJSObject(["delayConditions": [["kind": "background", "value": ""]]]) ?? [:]
        let validCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "set-multi-delay-valid",
            options: jsOptions,
            success: { _, _ in
                resolved = true
            },
            error: { error in
                XCTFail("Unexpected error: \(error?.message ?? "unknown")")
            }
        ))

        plugin.setMultiDelay(validCall)
        XCTAssertTrue(resolved)
    }

    func testDirectUpdateWithDelayConditionsQueuesNextAndReportsCurrentBundle() {
        plugin.configureDirectUpdateModeForTesting("always")
        updater.latestResponse = latest(version: "2.0.0")
        updater.downloadedBundleValue = pendingBundle()
        UserDefaults.standard.set(#"[{"kind":"kill","value":""}]"#, forKey: delayPreferencesKey)

        plugin.backgroundDownload()

        XCTAssertEqual(updater.downloadCalls, 1)
        XCTAssertEqual(updater.nextBundleValue?.getId(), "bundle-2")
        XCTAssertEqual(updater.currentBundleValue.getId(), "current-id")
        XCTAssertTrue(plugin.events.contains("updateAvailable"))
        let reported = plugin.payloads["noNeedUpdate"]?["bundle"] as? [String: Any]
        XCTAssertEqual(reported?["id"] as? String, "current-id")
        XCTAssertEqual(plugin.readyMessages, ["Update delayed until delay conditions met"])
    }

    func testEmptyManifestIsRejectedInDownloadBundleAndIgnoredInBackgroundDownloadWithZipUrl() {
        XCTAssertThrowsError(
            try plugin.downloadBundleForTesting(
                urlString: "https://example.com/update.zip",
                version: "2.0.0",
                sessionKey: "",
                checksum: "abc",
                manifestEntries: []
            )
        ) { error in
            XCTAssertTrue(error.localizedDescription.contains("Manifest cannot be empty"))
        }

        plugin.setAutoUpdateModeForTesting("atBackground")
        let responseWithEmptyManifestAndZip = latest(version: "2.0.0")
        responseWithEmptyManifestAndZip.manifest = []
        updater.latestResponse = responseWithEmptyManifestAndZip
        updater.downloadedBundleValue = pendingBundle()

        plugin.backgroundDownload()
        XCTAssertEqual(updater.downloadCalls, 1)
        XCTAssertEqual(updater.nextBundleValue?.getId(), "bundle-2")

        let responseWithEmptyManifestAndNoZip = AppVersion()
        responseWithEmptyManifestAndNoZip.version = "3.0.0"
        responseWithEmptyManifestAndNoZip.url = ""
        responseWithEmptyManifestAndNoZip.manifest = []
        updater.latestResponse = responseWithEmptyManifestAndNoZip

        plugin.backgroundDownload()
        XCTAssertEqual(updater.downloadCalls, 1)
        XCTAssertEqual(plugin.readyMessages.last, "Error no url or wrong format")
    }

    func testCheckRevertDoesNotMarkOrDeleteBundleWhenResetFails() {
        plugin.setAutoDeleteFailedForTesting(true)
        updater.currentBundleValue = pendingBundle()

        plugin.checkRevert()

        XCTAssertEqual(updater.setErrorCalls, 1)
        XCTAssertTrue(updater.savedBundleInfoCalls.isEmpty)
        XCTAssertTrue(updater.deletedIds.isEmpty)
    }

    func testSetRestoresPreviousStateAndSkipsNotifyBundleSetWhenReloadFails() throws {
        let nextBundle = pendingBundle()
        updater.bundlesById[nextBundle.getId()] = nextBundle
        plugin.reloadResult = false

        var rejectedMessage: String?
        let failedCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "set-fail",
            options: ["id": "  \(nextBundle.getId())  "],
            success: { _, _ in
                XCTFail("Expected set to reject when reload fails")
            },
            error: { error in
                rejectedMessage = error?.message
            }
        ))

        plugin.set(failedCall)
        XCTAssertEqual(rejectedMessage, "Reload failed after setting bundle bundle-2")
        XCTAssertEqual(updater.restoreResetStateCalls, 1)
        XCTAssertEqual(updater.currentBundleValue.getId(), "current-id")
        XCTAssertFalse(plugin.events.contains("set"))

        plugin.reloadResult = true
        var resolved = false
        let successCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "set-success",
            options: ["id": "  \(nextBundle.getId())  "],
            success: { _, _ in
                resolved = true
            },
            error: { error in
                XCTFail("Unexpected error: \(error?.message ?? "unknown")")
            }
        ))

        plugin.set(successCall)
        XCTAssertTrue(resolved)
        XCTAssertEqual(updater.currentBundleValue.getId(), "bundle-2")
        XCTAssertTrue(plugin.events.contains("set"))
    }

    func testAppMovedToBackgroundDoesNotConsumeAtInstallDirectUpdateFlag() {
        plugin.configureDirectUpdateModeForTesting("atInstall")
        plugin.configureAutoSplashscreenForTesting(enabled: true, timeoutMs: 5000)
        plugin.setWasRecentlyInstalledOrUpdatedForTesting(true)

        plugin.appMovedToBackground()

        XCTAssertTrue(plugin.shouldUseDirectUpdateForTesting(consumeAtInstall: false))
        XCTAssertTrue(plugin.shouldUseDirectUpdateForTesting(consumeAtInstall: true))
        XCTAssertFalse(plugin.shouldUseDirectUpdateForTesting(consumeAtInstall: false))
    }

    func testHideSplashscreenDoesNotScheduleRetryWhenBridgeIsMissing() {
        plugin.triggerHideSplashscreenForTesting()

        XCTAssertFalse(plugin.hasSplashscreenRetryScheduledForTesting())
    }

    func testAppHealthTrackerColdBackgroundLaunchDoesNotReportCrash() {
        let defaults = UserDefaults.standard
        let keys = [
            "CapacitorUpdater.appSessionId",
            "CapacitorUpdater.appSessionForeground",
            "CapacitorUpdater.appSessionStartedAt",
            "CapacitorUpdater.lastReportedUncleanSessionId"
        ]
        keys.forEach { defaults.removeObject(forKey: $0) }
        defer { keys.forEach { defaults.removeObject(forKey: $0) } }

        let tracker = AppHealthTracker(implementation: updater)
        tracker.startSession(isForeground: false)
        tracker.reportPreviousUncleanForegroundExit()
        XCTAssertEqual(updater.statCount("app_crash"), 0)

        tracker.startSession(isForeground: true)
        tracker.reportPreviousUncleanForegroundExit()
        XCTAssertEqual(updater.statCount("app_crash"), 1)
    }

    func testNativeUpdatePromptConcurrencyClockJumpAndWhitespaceDefaults() {
        NativeUpdatePromptCoordinator.resetSessionStateForTesting()
        let defaults = UserDefaults.standard
        defaults.removeObject(forKey: NativeUpdatePromptCoordinator.lastNativeVersionDefaultsKey)
        defaults.removeObject(forKey: NativeUpdatePromptCoordinator.lastShownMsDefaultsKey)
        defer {
            NativeUpdatePromptCoordinator.resetSessionStateForTesting()
            defaults.removeObject(forKey: NativeUpdatePromptCoordinator.lastNativeVersionDefaultsKey)
            defaults.removeObject(forKey: NativeUpdatePromptCoordinator.lastShownMsDefaultsKey)
        }

        let coordinator = NativeUpdatePromptCoordinator(
            plugin: nil,
            enabled: true,
            title: "   ",
            message: "\n\t  ",
            updateButton: "  Install Now  ",
            laterButton: "   ",
            cooldownHours: 24
        )

        let copy = coordinator.resolvedDialogCopy()
        XCTAssertEqual(copy.title, "Update available")
        XCTAssertEqual(
            copy.message,
            "A new version of this app is available in the store. Update now to continue receiving live updates."
        )
        XCTAssertEqual(copy.updateButton, "Install Now")
        XCTAssertEqual(copy.laterButton, "Not now")

        // Backward clock jump (lastShown in the future) must not suppress the prompt.
        defaults.set("200", forKey: NativeUpdatePromptCoordinator.lastNativeVersionDefaultsKey)
        defaults.set(Date().timeIntervalSince1970 + 3600, forKey: NativeUpdatePromptCoordinator.lastShownMsDefaultsKey)
        XCTAssertTrue(coordinator.shouldShowForNativeVersion("200"))

        // Concurrent reads and writes across threads must not crash under NSLock.
        DispatchQueue.concurrentPerform(iterations: 100) { idx in
            let version = "v-\(idx % 10)"
            _ = coordinator.shouldShowForNativeVersion(version)
            coordinator.recordShown(nativeVersion: version)
            XCTAssertFalse(coordinator.shouldShowForNativeVersion(version))
        }
    }

    func testTopViewControllerDoesNotRecurseInfinitelyOnEmptyNavigationController() {
        let emptyNav = UINavigationController()
        let top = UIApplication.topViewController(emptyNav)
        XCTAssertTrue(top === emptyNav)
    }

    func testAppStoreUrlBuildersEncodeSpecialCharactersAndOpenAppStoreRejectsEmptyAppId() throws {
        let lookupUrl = try XCTUnwrap(
            plugin.makeItunesLookupURLForTesting(bundleId: "com.example.app&bad=1", country: "US & GB")
        )
        let lookupComponents = try XCTUnwrap(URLComponents(url: lookupUrl, resolvingAgainstBaseURL: false))
        XCTAssertEqual(lookupComponents.scheme, "https")
        XCTAssertEqual(lookupComponents.host, "itunes.apple.com")
        XCTAssertEqual(lookupComponents.path, "/lookup")
        XCTAssertEqual(lookupComponents.queryItems?.first(where: { $0.name == "bundleId" })?.value, "com.example.app&bad=1")
        XCTAssertEqual(lookupComponents.queryItems?.first(where: { $0.name == "country" })?.value, "US & GB")

        let appStoreUrl = try XCTUnwrap(plugin.makeAppStoreAppURLForTesting(appId: "123/456"))
        XCTAssertEqual(appStoreUrl.absoluteString, "https://apps.apple.com/app/id123%2F456")
        XCTAssertNil(plugin.makeAppStoreAppURLForTesting(appId: "   "))

        var rejectedMessage: String?
        let emptyAppIdCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "open-app-store-empty",
            options: ["appId": "   "],
            success: { _, _ in
                XCTFail("Expected openAppStore to reject whitespace-only appId")
            },
            error: { error in
                rejectedMessage = error?.message
            }
        ))

        plugin.openAppStore(emptyAppIdCall)
        XCTAssertEqual(rejectedMessage, "Invalid appId")
    }

    func testBackgroundDownloadClearsActiveVersionNameWhenInvalidUrlOrReclaimed() {
        plugin.setVersionDownloadInProgressForTesting(version: "stale-version")
        XCTAssertEqual(plugin.downloadActiveVersionNameForTesting, "stale-version")

        plugin.endBackGroundTaskWithNotif(
            msg: "done",
            latestVersionName: "stale-version",
            current: updater.currentBundleValue,
            error: false
        )
        XCTAssertNil(plugin.downloadActiveVersionNameForTesting)
    }
}
