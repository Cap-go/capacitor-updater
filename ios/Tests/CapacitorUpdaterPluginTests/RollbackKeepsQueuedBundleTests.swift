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
    var failNextReloads = 0

    override func canPerformResetTransition() -> Bool { true }
    override func reloadCurrentBundle() -> Bool {
        if failNextReloads > 0 {
            failNextReloads -= 1
            return false
        }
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

/// An automatic rollback of a broken bundle keeps the next update that is already downloaded and queued.
final class RollbackKeepsQueuedBundleTests: XCTestCase {
    private let ids = ["rollback-queue-A", "rollback-queue-B", "rollback-queue-C"]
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

    /// Broken B runs over the good bundle A while C waits in the queue.
    private func seed(fallback: String? = nil) throws {
        try updater.install(ids[0], "1.0.1", .SUCCESS)
        try updater.install(ids[1], "2.0.0", .PENDING)
        try updater.install(ids[2], "3.0.0", .PENDING)
        try run(ids[1], fallback: fallback ?? ids[0])
        UserDefaults.standard.set(ids[2], forKey: "nextVersion")
    }

    private var queuedId: String? { UserDefaults.standard.string(forKey: "nextVersion") }

    func testRollbackKeepsTheQueuedHotfixAndTheNextInstallAppliesIt() throws {
        try seed()
        let elapsed = waitForRollback(timeout: 200)
        XCTAssertGreaterThanOrEqual(elapsed, 0.19)
        XCTAssertEqual(plugin.rolledBack, ["2.0.0"])
        XCTAssertEqual(updater.getCurrentBundleId(), ids[0])
        XCTAssertEqual(queuedId, ids[2])

        try launch()
        XCTAssertTrue(plugin.installNextForTesting())
        XCTAssertEqual(updater.getCurrentBundleId(), ids[2])
        XCTAssertNil(queuedId)
    }

    func testRollbackToBuiltinKeepsTheQueuedHotfix() throws {
        try seed(fallback: BundleInfo.ID_BUILTIN)
        plugin.checkRevert()
        XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
        XCTAssertEqual(queuedId, ids[2])
    }

    func testFailedFallbackReloadKeepsTheQueuedHotfix() throws {
        try seed()
        plugin.failNextReloads = 1
        plugin.checkRevert()
        XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
        XCTAssertEqual(queuedId, ids[2])
    }

    func testBrokenHotfixRollsBackWithoutReturningToTheFirstBrokenBundle() throws {
        try seed()
        plugin.checkRevert()
        updater.setSuccess(bundle: updater.getCurrentBundle(), autoDeletePrevious: false)
        XCTAssertTrue(plugin.installNextForTesting())
        XCTAssertEqual(updater.getCurrentBundleId(), ids[2])

        // C's page throws or crashes at load, then the app restarts: it never reports ready either way.
        try launch()
        let elapsed = waitForRollback(timeout: 200)
        XCTAssertGreaterThanOrEqual(elapsed, 0.19)
        XCTAssertEqual(plugin.rolledBack, ["3.0.0"])
        XCTAssertEqual(updater.getCurrentBundleId(), ids[0])
        XCTAssertNil(queuedId)
        XCTAssertFalse(plugin.installNextForTesting())
        XCTAssertEqual(status(ids[1]), BundleStatus.ERROR.storedValue)
        XCTAssertEqual(status(ids[2]), BundleStatus.ERROR.storedValue)
    }

    func testRollbackDropsAQueueThatMustNotBeInstalled() throws {
        let cases: [(String, () throws -> Void)] = [
            ("the failed bundle", { UserDefaults.standard.set(self.ids[1], forKey: "nextVersion") }),
            ("the fallback", { UserDefaults.standard.set(self.ids[0], forKey: "nextVersion") }),
            ("builtin", { UserDefaults.standard.set(BundleInfo.ID_BUILTIN, forKey: "nextVersion") }),
            ("the failed version under another id", { try self.updater.install(self.ids[2], "2.0.0", .PENDING) }),
            ("a bundle in error", { try self.updater.install(self.ids[2], "3.0.0", .ERROR) }),
            ("a deleted bundle", { try self.updater.install(self.ids[2], "3.0.0", .DELETED) }),
            ("a bundle being deleted", { try self.updater.install(self.ids[2], "3.0.0", .DELETING) }),
            ("missing files", { try FileManager.default.removeItem(at: self.updater.getBundleDirectory(id: self.ids[2])) }),
            ("a version below the native floor", {
                self.updater.versionBuild = "1.0.0"
                try self.updater.install(self.ids[2], "0.9.0", .PENDING)
            })
        ]
        for (name, arrange) in cases {
            try launch()
            try seed()
            try arrange()
            plugin.checkRevert()
            XCTAssertEqual(plugin.rolledBack, ["2.0.0"], name)
            XCTAssertEqual(updater.getCurrentBundleId(), ids[0], name)
            XCTAssertNil(queuedId, name)
        }
    }

    func testUserResetStillClearsTheQueue() throws {
        for toLastSuccessful in [true, false] {
            try launch()
            try seed()
            XCTAssertTrue(plugin._reset(toLastSuccessful: toLastSuccessful, usePendingBundle: false))
            XCTAssertNil(queuedId)
        }
    }
}
