import XCTest
@testable import CapacitorUpdaterPlugin
import Capacitor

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

/// Real plugin. Only the WebView load is replaced: each page load is recorded, and a page never reports ready by itself.
private final class RecordedPagePlugin: CapacitorUpdaterPlugin {
    var loads: [String] = []
    var rolledBack: [String] = []

    override func canPerformResetTransition() -> Bool { true }
    override func reloadCurrentBundle() -> Bool {
        loads.append(implementation.getCurrentBundle().getVersionName())
        return true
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

    private func waitForRollback(timeout: Int) -> TimeInterval {
        let start = Date()
        plugin.setAppReadyTimeoutForTesting(timeout)
        plugin.checkAppReady()
        while plugin.loads.isEmpty, Date().timeIntervalSince(start) < 10 {
            RunLoop.main.run(mode: .default, before: Date().addingTimeInterval(0.01))
        }
        return Date().timeIntervalSince(start)
    }

    @discardableResult
    private func callNext(_ id: String) throws -> [String: Any]? {
        var result: [String: Any]?
        var rejected = false
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "next", options: ["id": id], success: { value, _ in result = value?.data }, error: { _ in rejected = true }
        ))
        plugin.next(call)
        XCTAssertFalse(rejected)
        return result
    }

    func testNextOnTheConfirmedRunningBundleDoesNotRollItBack() throws {
        try updater.install(ids[0], "2.0.0", .SUCCESS)
        try run(ids[0], fallback: ids[0])

        let result = try callNext(ids[0])
        XCTAssertEqual(result?["id"] as? String, ids[0])
        XCTAssertEqual(updater.getNextBundle()?.getId(), ids[0])
        XCTAssertEqual(status(ids[0]), BundleStatus.SUCCESS.storedValue)

        plugin.checkRevert()
        XCTAssertEqual(plugin.rolledBack, [])
        XCTAssertEqual(plugin.loads, [])
        XCTAssertEqual(updater.getCurrentBundleId(), ids[0])
        XCTAssertEqual(status(ids[0]), BundleStatus.SUCCESS.storedValue)
    }

    func testNextOnAnUnconfirmedRunningBundleStillRollsBack() throws {
        try updater.install(ids[0], "1.0.0", .SUCCESS)
        try updater.install(ids[1], "2.0.0", .PENDING)
        try run(ids[1], fallback: ids[0])

        try callNext(ids[1])
        XCTAssertEqual(status(ids[1]), BundleStatus.PENDING.storedValue)
        let elapsed = waitForRollback(timeout: 200)
        XCTAssertGreaterThanOrEqual(elapsed, 0.19)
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

    /// The queue entry outlives a switch to another bundle: coming back to it loads a new page that must confirm.
    func testReloadIntoABundleQueuedWhileItWasRunningIsStillProtected() throws {
        try updater.install(ids[0], "2.0.0", .SUCCESS)
        try updater.install(ids[1], "1.0.0", .SUCCESS)
        try run(ids[0], fallback: ids[0])
        try callNext(ids[0])
        try run(ids[1], fallback: ids[1])

        let call = try XCTUnwrap(CAPPluginCall(callbackId: "reload", options: [:], success: { _, _ in }, error: { _ in }))
        plugin.reload(call)
        XCTAssertEqual(updater.getCurrentBundleId(), ids[0])
        XCTAssertEqual(status(ids[0]), BundleStatus.PENDING.storedValue)
        plugin.checkRevert()
        XCTAssertEqual(plugin.rolledBack, ["2.0.0"])
        XCTAssertNotEqual(updater.getCurrentBundleId(), ids[0])
    }
}
