import XCTest
@testable import CapacitorUpdaterPlugin
import Capacitor
import WebKit

/// Real updater: stored state, files and status rules. Only statistics are silenced.
private final class StoredStateUpdater: CapgoUpdater {
    @discardableResult
    func install(_ id: String, _ version: String, _ status: BundleStatus) throws -> BundleInfo {
        let dir = try getBundleDirectory(id: id)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try "<html></html>".write(to: dir.appendingPathComponent("index.html"), atomically: true, encoding: .utf8)
        let info = BundleInfo(id: id, version: version, status: status, downloaded: Date(), checksum: "abc")
        _ = saveBundleInfo(id: id, bundle: info)
        return info
    }
    override func persistPendingStats() {}
    override func sendStats(action _: String, versionName _: String? = nil, oldVersionName _: String? = "") {}
    override func sendStats(action _: String, versionName _: String?, oldVersionName _: String?, metadata _: [String: String]) {}
    override func sendStats(
        action _: String, versionName _: String?, oldVersionName _: String?, metadata _: [String: String], onSent _: @escaping () -> Void
    ) {}
}

private final class StubWebView: CapgoNavigationObservableWebView {
    var navigationDelegate: WKNavigationDelegate?
    var loading: ((Bool?, Bool?, Double) -> Void)?
    func observeNavigationLoading(_ handler: @escaping (Bool?, Bool?, Double) -> Void) -> () -> Void {
        loading = handler
        return {}
    }
    func observeNavigationProgress(_: @escaping (Double?, Double?) -> Void) -> () -> Void { {} }
}

private final class CustomDelegationHandler: WebViewDelegationHandler {}

/// Real plugin. Only the WebView load is replaced: each page load is recorded with the status stored at that moment,
/// and a page never reports ready by itself.
private final class RecordedPagePlugin: CapacitorUpdaterPlugin {
    var loads: [String] = []
    var loadSucceeds = true
    var duringLoad: (() -> Void)?
    var trackingRequests = 0
    let stubWebView = StubWebView()
    var rolledBack: [String] = []

    override func canPerformResetTransition() -> Bool { true }
    override func reloadCurrentBundle() -> Bool {
        duringLoad?()
        if loadSucceeds { recordLoad() }
        return loadSucceeds
    }
    override func reloadWithoutWaitingForAppReady() -> Bool { reloadCurrentBundle() }
    override func restoreLiveBundleStateAfterFailedReload() { recordLoad() }
    override func installNavigationCommitProxyIfNeeded(webView _: CapgoNavigationObservableWebView?) -> NavigationTrackingMode {
        trackingRequests += 1
        return super.installNavigationCommitProxyIfNeeded(webView: stubWebView)
    }
    private func recordLoad() {
        let page = implementation.getCurrentBundle()
        loads.append("\(page.getVersionName()) \(page.getStatus())")
    }
    override func notifyListeners(_ eventName: String, data: [String: Any]?, retainUntilConsumed _: Bool) {
        let event = decodeUpdaterEvent(eventName, data: data)
        if event.name == "updateFailed", let bundle = event.data?["bundle"] as? [String: Any] {
            rolledBack.append(bundle["version"] as? String ?? "?")
        }
    }
    override func beginPlatformBackgroundTask(withName _: String, expirationHandler _: @escaping () -> Void) -> UIBackgroundTaskIdentifier {
        .invalid
    }
    override func endPlatformBackgroundTask(_: UIBackgroundTaskIdentifier) {}
    override func sendReadyToJs(current _: BundleInfo, msg _: String) {}
}

/// `next()` with the running bundle: https://github.com/Cap-go/capacitor-updater/issues/927 on iOS.
final class NextRunningBundleTests: XCTestCase {
    private let ids = ["next-running-A", "next-running-B", "next-running-C"]
    private let keys = ["serverBasePath", "pastVersion", "nextVersion", "DELAY_CONDITION_PREFERENCES_CAPGO", "CapacitorUpdater.lastFailedBundle"]
    private var saved: [String: Any] = [:]
    private var updater = StoredStateUpdater()
    private var plugin = RecordedPagePlugin()

    override func setUpWithError() throws {
        for key in keys {
            saved[key] = UserDefaults.standard.object(forKey: key)
            UserDefaults.standard.removeObject(forKey: key)
        }
        try launch()
    }

    override func tearDown() {
        plugin.setAppReadyTimeoutForTesting(Int(Int32.max))
        plugin.checkAppReady()
        for id in ids {
            if let dir = try? updater.getBundleDirectory(id: id) {
                try? FileManager.default.removeItem(at: dir)
            }
            UserDefaults.standard.removeObject(forKey: "\(id)_info")
        }
        for key in keys {
            UserDefaults.standard.set(saved[key], forKey: key)
        }
        saved = [:]
    }

    /// A cold start over the stored state.
    private func launch() throws {
        let logger = Logger(withTag: "CapgoTest", options: Logger.Options(level: .silent))
        updater = StoredStateUpdater()
        updater.setLogger(logger)
        plugin = RecordedPagePlugin()
        plugin.implementation = updater
        plugin.setDelayUpdateUtilsForTesting(DelayUpdateUtils(currentVersionNative: try CapgoSemanticVersion("1.0.0"), logger: logger))
        plugin.setAutoDeleteFailedForTesting(false)
    }

    private func run(_ current: String, fallback: String) throws {
        UserDefaults.standard.set(try updater.getBundleDirectory(id: current).path, forKey: "serverBasePath")
        UserDefaults.standard.set(fallback, forKey: "pastVersion")
    }

    private func status(_ id: String) -> String { updater.getBundleInfo(id: id).getStatus() }

    private func callNext(_ id: String) throws {
        XCTAssertTrue(try invoke(plugin.next, ["id": id]))
    }

    /// A (2.0.0) runs and is confirmed, B (1.0.0) is installed and confirmed, then the app calls `next(A)`.
    private func queueRunningBundle() throws {
        try updater.install(ids[0], "2.0.0", .SUCCESS)
        try updater.install(ids[1], "1.0.0", .SUCCESS)
        try run(ids[0], fallback: ids[0])
        try callNext(ids[0])
    }

    private func invoke(_ method: (CAPPluginCall) -> Void, _ options: [String: Any] = [:]) throws -> Bool {
        var resolved = false
        let call = try XCTUnwrap(CAPPluginCall(callbackId: "call", options: options, success: { _, _ in resolved = true }, error: { _ in }))
        method(call)
        return resolved
    }

    /// The page that was just loaded never calls `notifyAppReady()`.
    private func assertRollsBack(_ version: String, line: UInt = #line) {
        plugin.rolledBack = []
        plugin.checkRevert()
        XCTAssertEqual(plugin.rolledBack, [version], line: line)
    }

    /// With the failed reload below, the only case that differs from main.
    func testNextOnTheConfirmedRunningBundleDoesNotRollItBack() throws {
        try queueRunningBundle()
        XCTAssertEqual(updater.getNextBundle()?.getId(), ids[0])
        XCTAssertEqual(status(ids[0]), BundleStatus.PENDING.storedValue)

        try callNext(ids[0])
        plugin.checkRevert()
        plugin.checkRevert()
        XCTAssertEqual(plugin.rolledBack, [])
        XCTAssertEqual(plugin.loads, [])
        XCTAssertEqual(updater.getCurrentBundleId(), ids[0])
    }

    func testAFailedReloadKeepsTheConfirmedPage() throws {
        try queueRunningBundle()
        plugin.loadSucceeds = false
        XCTAssertFalse(try invoke(plugin.reload))
        plugin.checkRevert()
        XCTAssertEqual(plugin.rolledBack, [])
        XCTAssertEqual(updater.getCurrentBundleId(), ids[0])
    }
}

// MARK: Every page load and activation behaves as on main

extension NextRunningBundleTests {
    func testNextOnAnUnconfirmedRunningBundleStillRollsBack() throws {
        try updater.install(ids[0], "1.0.0", .SUCCESS)
        try updater.install(ids[1], "2.0.0", .PENDING)
        try run(ids[1], fallback: ids[0])

        try callNext(ids[1])
        XCTAssertEqual(status(ids[1]), BundleStatus.PENDING.storedValue)
        let start = Date()
        plugin.setAppReadyTimeoutForTesting(200)
        plugin.checkAppReady()
        while plugin.loads.isEmpty, Date().timeIntervalSince(start) < 10 {
            RunLoop.main.run(mode: .default, before: Date().addingTimeInterval(0.01))
        }
        XCTAssertGreaterThanOrEqual(Date().timeIntervalSince(start), 0.19)
        XCTAssertEqual(plugin.rolledBack, ["2.0.0"])
        XCTAssertEqual(updater.getCurrentBundleId(), ids[0])
    }

    func testNextOnARunningBundleInErrorStillRollsBack() throws {
        try updater.install(ids[0], "1.0.0", .SUCCESS)
        try updater.install(ids[1], "2.0.0", .ERROR)
        try run(ids[1], fallback: ids[0])

        try callNext(ids[1])
        XCTAssertEqual(status(ids[1]), BundleStatus.PENDING.storedValue)
        plugin.checkRevert()
        XCTAssertEqual(plugin.rolledBack, ["2.0.0"])
        XCTAssertEqual(updater.getCurrentBundleId(), ids[0])
    }

    func testNextOnAnotherConfirmedBundleStillRequiresConfirmation() throws {
        try updater.install(ids[0], "1.0.0", .SUCCESS)
        try updater.install(ids[1], "2.0.0", .SUCCESS)
        try run(ids[0], fallback: ids[0])

        try callNext(ids[1])
        XCTAssertEqual(status(ids[1]), BundleStatus.PENDING.storedValue)
    }

    func testMarkingTheConfirmedRunningBundleAsErrorStillRollsBack() throws {
        try queueRunningBundle()
        updater.setError(bundle: updater.getCurrentBundle())
        assertRollsBack("2.0.0")
    }

    func testReloadOfTheSameBundleMustConfirmAgain() throws {
        try queueRunningBundle()
        XCTAssertTrue(try invoke(plugin.reload))
        XCTAssertEqual(plugin.loads, ["2.0.0 pending"])
        assertRollsBack("2.0.0")
    }

    func testReloadOfTheSameBundleIsConfirmedByItsNewPage() throws {
        try queueRunningBundle()
        XCTAssertTrue(try invoke(plugin.reload))
        XCTAssertTrue(try invoke(plugin.notifyAppReady))
        plugin.checkRevert()
        XCTAssertEqual(plugin.rolledBack, [])
        XCTAssertEqual(status(ids[0]), BundleStatus.SUCCESS.storedValue)
    }

    /// JavaScript `location.reload()`, the shake menu reload and WebKit's own reload never go through the plugin.
    func testReloadOutsideThePluginMustConfirmAgain() throws {
        let handler = WebViewDelegationHandler()
        defer { handler.cleanUp() }
        let events: [(CapgoNavigationCommitProxy) -> Void] = [{ $0.onDidCommit?(nil) }, { $0.onDidTerminate?() }]
        for event in events {
            try launch()
            plugin.stubWebView.navigationDelegate = handler
            try queueRunningBundle()
            RunLoop.main.run(mode: .default, before: Date().addingTimeInterval(0.05))
            _ = plugin.installNavigationCommitProxyIfNeeded(webView: nil)
            event(try XCTUnwrap(plugin.stubWebView.navigationDelegate as? CapgoNavigationCommitProxy))
            XCTAssertEqual(status(ids[0]), BundleStatus.PENDING.storedValue)
            assertRollsBack("2.0.0")
        }
    }

    func testReloadOutsideThePluginWithACustomNavigationDelegateMustConfirmAgain() throws {
        let handler = CustomDelegationHandler()
        defer { handler.cleanUp() }
        plugin.stubWebView.navigationDelegate = handler
        try queueRunningBundle()
        _ = plugin.installNavigationCommitProxyIfNeeded(webView: nil)
        plugin.stubWebView.loading?(false, true, 0.1)
        assertRollsBack("2.0.0")
    }

    func testColdStartMustConfirmAgain() throws {
        try queueRunningBundle()
        try launch()
        XCTAssertEqual(updater.getCurrentBundleId(), ids[0])
        XCTAssertEqual(status(ids[0]), BundleStatus.PENDING.storedValue)
        assertRollsBack("2.0.0")
    }

    func testSetMustConfirm() throws {
        try queueRunningBundle()
        XCTAssertTrue(try invoke(plugin.set, ["id": ids[0]]))
        XCTAssertTrue(try invoke(plugin.set, ["id": ids[1]]))
        XCTAssertEqual(plugin.loads, ["2.0.0 pending", "1.0.0 pending"])
        assertRollsBack("1.0.0")
    }

    func testAFailedSetThatLoadsTheOldPageAgainMustConfirm() throws {
        try queueRunningBundle()
        plugin.loadSucceeds = false
        XCTAssertFalse(try invoke(plugin.set, ["id": ids[1]]))
        XCTAssertEqual(plugin.loads, ["2.0.0 pending"])
        XCTAssertEqual(status(ids[1]), BundleStatus.SUCCESS.storedValue)
        assertRollsBack("2.0.0")
    }

    func testReloadIntoAnotherQueuedBundleMustConfirm() throws {
        try queueRunningBundle()
        try callNext(ids[1])
        XCTAssertTrue(try invoke(plugin.reload))
        XCTAssertEqual(plugin.loads, ["1.0.0 pending"])
        assertRollsBack("1.0.0")
    }

    /// The queue entry outlives a switch to another bundle: coming back to it loads a new page that must confirm.
    func testReloadIntoABundleQueuedWhileItWasRunningMustConfirm() throws {
        try queueRunningBundle()
        try run(ids[1], fallback: ids[1])
        XCTAssertTrue(try invoke(plugin.reload))
        XCTAssertEqual(plugin.loads, ["2.0.0 pending"])
        assertRollsBack("2.0.0")
    }

    func testBackgroundInstallMustConfirm() throws {
        try queueRunningBundle()
        try run(ids[1], fallback: ids[1])
        XCTAssertTrue(plugin.installNextForTesting())
        XCTAssertEqual(plugin.loads, ["2.0.0 pending"])
        assertRollsBack("2.0.0")
    }

    func testShakeMenuActivationMustConfirm() throws {
        try queueRunningBundle()
        XCTAssertTrue(plugin.activateAndReloadBundleFromShakeMenu(updater.getCurrentBundle()))
        XCTAssertEqual(plugin.loads, ["2.0.0 pending"])
        assertRollsBack("2.0.0")
    }

    func testDirectUpdateKeepsTheStatusItHasOnMain() throws {
        try queueRunningBundle()
        // B was confirmed earlier: main activates it without asking again.
        XCTAssertEqual(plugin.applyDownloadedBundleForDirectUpdate(updater.getBundleInfo(id: ids[1])), .applied)
        XCTAssertEqual(plugin.applyDownloadedBundleForDirectUpdate(updater.getBundleInfo(id: ids[0])), .applied)
        XCTAssertEqual(plugin.loads, ["1.0.0 success", "2.0.0 pending"])
        assertRollsBack("2.0.0")
    }

    func testAFailedDirectUpdateRestoresTheStatusAndKeepsTheAppQueue() throws {
        try updater.install(ids[0], "2.0.0", .SUCCESS)
        try updater.install(ids[1], "1.0.0", .SUCCESS)
        try updater.install(ids[2], "3.0.0", .PENDING)
        try run(ids[1], fallback: ids[1])
        plugin.loadSucceeds = false
        plugin.duringLoad = { _ = try? self.callNext(self.ids[2]) }
        XCTAssertEqual(plugin.applyDownloadedBundleForDirectUpdate(updater.getBundleInfo(id: ids[0])), .failedKeepingAppQueue)
        XCTAssertEqual(status(ids[0]), BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(updater.getCurrentBundleId(), ids[1])
        XCTAssertEqual(updater.getNextBundle()?.getId(), ids[2])
    }

    func testResetToThePendingBundleMustConfirm() throws {
        try queueRunningBundle()
        XCTAssertTrue(try invoke(plugin.reset, ["usePendingBundle": true]))
        XCTAssertEqual(plugin.loads, ["2.0.0 pending"])
        assertRollsBack("2.0.0")
    }

    func testResetToTheLastSuccessfulBundleMustConfirm() throws {
        try queueRunningBundle()
        XCTAssertTrue(try invoke(plugin.reset, ["toLastSuccessful": true]))
        XCTAssertEqual(plugin.loads, ["2.0.0 pending"])
        assertRollsBack("2.0.0")
    }

    func testAutomaticRollbackIntoTheQueuedBundleMustConfirm() throws {
        try queueRunningBundle()
        XCTAssertTrue(try invoke(plugin.set, ["id": ids[1]]))
        assertRollsBack("1.0.0")
        XCTAssertEqual(plugin.loads, ["1.0.0 pending", "2.0.0 pending"])
        assertRollsBack("2.0.0")
    }

    func testBuiltinActivationsNeedNoConfirmation() throws {
        try queueRunningBundle()
        XCTAssertTrue(try invoke(plugin.reset))
        try queueRunningBundle()
        try callNext(BundleInfo.ID_BUILTIN)
        XCTAssertTrue(try invoke(plugin.reload))
        XCTAssertEqual(plugin.loads.map { $0.components(separatedBy: " ").last }, ["success", "success"])
        plugin.checkRevert()
        XCTAssertEqual(plugin.rolledBack, [])
    }

    #if CAPGO_UPDATER_PREVIEW
    func testPreviewReloadsKeepTheStatusTheyHaveOnMain() throws {
        try queueRunningBundle()
        XCTAssertTrue(plugin.reloadPreviewSessionFromShakeMenu())
        XCTAssertTrue(updater.setPreviewFallbackBundle(fallback: ids[0]))
        defer { _ = updater.setPreviewFallbackBundle(fallback: nil) }
        XCTAssertTrue(updater.set(id: ids[1]))
        XCTAssertTrue(plugin.resetToPreviewFallbackBundle())
        XCTAssertEqual(plugin.loads, ["2.0.0 pending", "2.0.0 pending"])
        assertRollsBack("2.0.0")
    }

    func testEnteringAndLeavingAPreviewKeepTheStatusTheyHaveOnMain() throws {
        try queueRunningBundle()
        plugin.allowPreview = true
        _ = plugin.recordPreviewBundle(updater.getBundleInfo(id: ids[1]))
        defer { UserDefaults.standard.removeObject(forKey: "CapacitorUpdater.previewSessions") }
        XCTAssertTrue(plugin.setPreviewFromShakeMenu(id: ids[1]))
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(plugin.loads, ["1.0.0 pending", "2.0.0 pending"])
    }
    #endif
}
