import XCTest
@testable import CapacitorUpdaterPlugin
import Capacitor

private class LifecycleCapgoUpdater: CapgoUpdater {
    var currentBundleValue = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "abc")
    var nextBundleValue: BundleInfo?
    var downloadedBundleValue: BundleInfo?
    var latestResponse = AppVersion()
    var getLatestCalls = 0
    var downloadCalls = 0
    var setErrorCalls = 0
    private let statsLock = NSLock()
    private var sentStats: [String] = []
    private(set) var sentStatsAppIdOverrides: [String?] = []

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

    override func setNextBundle(next: String?) -> Bool {
        if next == nil {
            nextBundleValue = nil
        } else if let downloadedBundleValue, downloadedBundleValue.getId() == next {
            nextBundleValue = downloadedBundleValue
        }
        return true
    }

    override func set(bundle: BundleInfo) -> Bool {
        setBundleCalls.append(bundle.getId())
        currentBundleValue = bundle
        return true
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
        if let previous = storedBundles[state.currentBundlePath] ?? savedCurrentForReset {
            currentBundleValue = previous
        }
        nextBundleValue = state.nextBundleId.flatMap { storedBundles[$0] ?? savedNextForReset }
    }

    override func restoreCurrentBundle(_ bundle: BundleInfo) {
        currentBundleValue = bundle
    }

    #if CAPGO_UPDATER_PREVIEW
    override func prepareResetStateForTransition() {
        currentBundleValue = getBundleInfo(id: BundleInfo.ID_BUILTIN)
        nextBundleValue = nil
    }

    override func stagePreviewFallbackReload(bundle: BundleInfo) -> Bool {
        currentBundleValue = bundle
        return true
    }

    override func startRawDataTask(
        _ request: URLRequest, completion: @escaping (Data?, URLResponse?, Error?) -> Void
    ) -> URLSessionDataTask {
        let payload = #"{"version":"3.0.0","url":"https://example.com/refresh.zip","checksum":"abc"}"#
        completion(Data(payload.utf8), nil, nil)
        return URLSession.shared.dataTask(with: request)
    }

    var previewFallbackId: String?
    private(set) var finalizeBundleActivationCalls = 0

    override func finalizeBundleActivation(bundle: BundleInfo, previousBundleName: String) {
        finalizeBundleActivationCalls += 1
        super.finalizeBundleActivation(bundle: bundle, previousBundleName: previousBundleName)
    }

    override func setPreviewFallbackBundle(fallback: String?) -> Bool {
        previewFallbackId = fallback
        return true
    }

    override func getPreviewFallbackBundle() -> BundleInfo? {
        previewFallbackId.map { getBundleInfo(id: $0) }
    }
    #endif

    var storedBundles: [String: BundleInfo] = [:]

    override func stageBundleActivation(id: String) -> Bool {
        let bundle = getBundleInfo(id: id)
        guard canSet(bundle: bundle) else {
            return false
        }
        let pending = bundle.setStatus(status: BundleStatus.PENDING.storedValue)
        storedBundles[id] = pending
        currentBundleValue = pending
        return true
    }

    override func restoreBundleStatusIfPresent(id: String, status: String) {
        guard var bundle = storedBundles[id],
              bundle.getStatus() == BundleStatus.PENDING.storedValue else {
            return
        }
        bundle = bundle.setStatus(status: status)
        storedBundles[id] = bundle
        if currentBundleValue.getId() == id {
            currentBundleValue = bundle
        }
    }

    var onStagedBundleRead: (() -> Void)?

    override func getBundleInfo(id: String?) -> BundleInfo {
        if id == currentBundleValue.getId(), let onStagedBundleRead {
            self.onStagedBundleRead = nil
            onStagedBundleRead()
        }
        return storedBundles[id ?? ""] ?? currentBundleValue
    }

    override func canSet(bundle: BundleInfo) -> Bool {
        let id = bundle.getId()
        if storedBundles[id] != nil {
            if bundle.isBuiltin() {
                return true
            }
            let status = bundle.getStatus()
            return status == BundleStatus.PENDING.storedValue
                || status == BundleStatus.SUCCESS.storedValue
        }
        if let downloadedBundleValue, downloadedBundleValue.getId() == id {
            let status = downloadedBundleValue.getStatus()
            return status == BundleStatus.PENDING.storedValue
                || status == BundleStatus.SUCCESS.storedValue
        }
        return super.canSet(bundle: bundle)
    }

    override func hasStoredDownloadedBundle(id: String) -> Bool {
        if id == BundleInfo.ID_BUILTIN {
            return true
        }
        let stored = getBundleInfo(id: id)
        if stored.isErrorStatus() || stored.isDeleted() || stored.isDeleting() {
            return false
        }
        if storedBundles[id] != nil {
            return canSet(bundle: stored)
        }
        if let downloadedBundleValue, downloadedBundleValue.getId() == id {
            return canSet(bundle: downloadedBundleValue)
        }
        return super.hasStoredDownloadedBundle(id: id)
    }

    override func stagePendingReload(bundle: BundleInfo) -> Bool {
        guard canSet(bundle: bundle) else {
            return false
        }
        storedBundles[bundle.getId()] = bundle
        currentBundleValue = bundle
        return true
    }

    override func list(raw: Bool = false) -> [BundleInfo] {
        let ids = Set(storedBundles.keys)
        var bundles = storedBundles.values.filter { ids.contains($0.getId()) }
        if !ids.contains(currentBundleValue.getId()) {
            bundles.append(currentBundleValue)
        }
        return bundles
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

    var receivedManifestFiles: [String] = []

    override func downloadManifest(
        manifest: [ManifestEntry], version _: String, sessionKey _: String, link _: String? = nil, comment _: String? = nil
    ) throws -> BundleInfo {
        receivedManifestFiles = manifest.compactMap { $0.file_name }
        guard let downloadedBundleValue else { throw NSError(domain: "UpdateLifecycleTests", code: 2) }
        return downloadedBundleValue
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
        if let bundle {
            storedBundles[id] = bundle
        }
        return true
    }

    override func delete(id: String, removeInfo: Bool) -> Bool {
        true
    }

    override func persistPendingStats() {}

    @discardableResult
    override func sendStats(
        action: String,
        versionName: String? = nil,
        oldVersionName: String? = "",
        appIdOverride: String? = nil
    ) -> Bool {
        record(action)
        statsLock.lock()
        sentStatsAppIdOverrides.append(appIdOverride)
        statsLock.unlock()
        return true
    }

    @discardableResult
    override func sendStats(action: String, versionName: String?, oldVersionName: String?, metadata: [String: String]) -> Bool {
        record(action)
        return true
    }

    @discardableResult
    override func sendStats(action: String, versionName: String?, oldVersionName: String?, metadata: [String: String], onSent: @escaping () -> Void) -> Bool {
        record(action)
        return true
    }
}

private final class FallbackRecoveryUpdater: LifecycleCapgoUpdater {
    override func restoreNextBundleId(_ id: String?) {
        nextBundleValue = id.flatMap { storedBundles[$0] }
    }

    override func getFallbackBundle() -> BundleInfo {
        getBundleInfo(id: "fallback")
    }
}

private final class ResetReloadLifecyclePlugin: LifecyclePlugin {
    override func canPerformResetTransition() -> Bool {
        true
    }
}

private class LifecyclePlugin: CapacitorUpdaterPlugin {
    var snapshotURL: URL?
    var stateURL: URL?
    override func defaultChannelPreviewSnapshotFile() -> URL? { snapshotURL }
    override func defaultChannelStateFile() -> URL? { stateURL }

    private(set) var events: [String] = []
    private(set) var payloads: [String: [String: Any]] = [:]
    private(set) var readyMessages: [String] = []
    // Matches the real plugin without a bridge: reloads fail unless a test opts in.
    var reloadResult = false

    var duringReload: (() -> Void)?

    override func _reload() -> Bool {
        duringReload?()
        return reloadResult
    }

    override func reloadWithoutWaitingForAppReady() -> Bool {
        duringReload?()
        return reloadResult
    }

    override func runBackgroundDownloadWork(_ work: @escaping () -> Void) {
        work()
    }

    override func notifyListeners(_ eventName: String, data: [String: Any]?, retainUntilConsumed retain: Bool) {
        events.append(eventName)
        if let data {
            payloads[eventName] = data
        }
    }

    override func endBackGroundTask(forCheckGeneration generation: UInt64? = nil) {}

    override func beginDownloadBackgroundTask(forCheckGeneration generation: UInt64) {}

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
        UserDefaults.standard.removeObject(forKey: "CapacitorUpdater.previewSession")
        UserDefaults.standard.removeObject(forKey: "CapacitorUpdater.previewSessionAlertPending")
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

    func testPersistedModifyUrlsRestoreWhenPersistEnabledRegardlessOfAllowModifyUrl() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let configuredBase = "https://config.example.com"
        defaults.set("https://stored.example.com/update", forKey: "CapacitorUpdater.updateUrl")
        defaults.set("https://stored.example.com/stats", forKey: "CapacitorUpdater.statsUrl")
        defaults.set("https://stored.example.com/channel", forKey: "CapacitorUpdater.channelUrl")

        let restored = CapacitorUpdaterPlugin.resolvedModifyUrlsAtLoad(
            persistModifyUrl: true,
            defaults: defaults,
            configuredUpdateUrl: configuredBase + "/update",
            configuredStatsUrl: configuredBase + "/stats",
            configuredChannelUrl: configuredBase + "/channel"
        )
        XCTAssertEqual(restored.updateUrl, "https://stored.example.com/update")
        XCTAssertEqual(restored.statsUrl, "https://stored.example.com/stats")
        XCTAssertEqual(restored.channelUrl, "https://stored.example.com/channel")

        let configuredOnly = CapacitorUpdaterPlugin.resolvedModifyUrlsAtLoad(
            persistModifyUrl: false,
            defaults: defaults,
            configuredUpdateUrl: configuredBase + "/update",
            configuredStatsUrl: configuredBase + "/stats",
            configuredChannelUrl: configuredBase + "/channel"
        )
        XCTAssertEqual(configuredOnly.updateUrl, configuredBase + "/update")
        XCTAssertEqual(configuredOnly.statsUrl, configuredBase + "/stats")
        XCTAssertEqual(configuredOnly.channelUrl, configuredBase + "/channel")
    }

    func testPersistedEndpointsAndLiveAppIdSurviveFeatureChanges() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        for name in ["updateUrl", "statsUrl", "channelUrl"] {
            let key = "CapacitorUpdater." + name
            let value = updateUrl.appendingPathComponent(name).absoluteString
            defaults.set(value, forKey: key)
            XCTAssertNil(CapacitorUpdaterPlugin.persistedEndpoint(key, enabled: false, defaults: defaults))
            XCTAssertEqual(CapacitorUpdaterPlugin.persistedEndpoint(key, enabled: true, defaults: defaults), value)
        }
        defaults.set("", forKey: "CapacitorUpdater.statsUrl")
        XCTAssertEqual(CapacitorUpdaterPlugin.persistedEndpoint("CapacitorUpdater.statsUrl", enabled: true, defaults: defaults), "")
        updater.appId = "configured"
        plugin.restorePreviewPreviousAppId(defaults: defaults)
        XCTAssertEqual(updater.appId, "configured")
        defaults.set("", forKey: plugin.previewPreviousAppIdDefaultsKey)
        plugin.restorePreviewPreviousAppId(defaults: defaults)
        XCTAssertEqual(updater.appId, "configured")
        defaults.set("live", forKey: plugin.previewPreviousAppIdDefaultsKey)
        plugin.restorePreviewPreviousAppId(defaults: defaults)
        XCTAssertEqual(updater.appId, "live")
    }

    func testManifestDownloadOnlyReportsSuccessWithRootIndex() throws {
        let malformedURL = try XCTUnwrap(updateUrl.scheme) + "://["
        XCTAssertNil(URL(string: malformedURL))
        for file in ["style.css", "index.html"] {
            let id = UUID().uuidString
            let directory = try updater.getBundleDirectory(id: id)
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            defer { try? FileManager.default.removeItem(at: directory) }
            try Data("fixture".utf8).write(to: directory.appendingPathComponent(file))
            updater.downloadedBundleValue = BundleInfo(id: id, version: "2.0.0", status: .PENDING, downloaded: Date(), checksum: "")
            let finished = expectation(description: file)
            let call = try XCTUnwrap(CAPPluginCall(
                callbackId: id,
                options: [
                    "url": malformedURL,
                    "version": "2.0.0",
                    "manifest": [["file_name": file, "file_hash": "hash", "download_url": updateUrl.absoluteString]]
                ],
                success: { _, _ in
                    XCTAssertEqual(file, "index.html")
                    finished.fulfill()
                },
                error: { error in
                    XCTAssertEqual(file, "style.css")
                    let message = error?.message ?? ""
                    XCTAssertTrue(
                        message.contains("missing a root index.html")
                            || message.contains("Manifest must include index.html")
                    )
                    finished.fulfill()
                }
            ))
            plugin.download(call)
            wait(for: [finished], timeout: 5)
            if file == "style.css" {
                XCTAssertTrue(updater.receivedManifestFiles.isEmpty)
            } else {
                XCTAssertEqual(updater.receivedManifestFiles, [file])
            }
            XCTAssertEqual(plugin.events.contains("updateAvailable"), file == "index.html")
        }
    }

    func testEmptyManifestCannotCreateAnEmptyBundle() {
        for url in [nil, updateUrl.absoluteString] {
            XCTAssertThrowsError(try plugin.downloadBundle(
                urlString: url, version: "2.0.0", sessionKey: "", checksum: "", manifestEntries: []
            )) { error in
                XCTAssertEqual(error.localizedDescription, "Manifest is empty")
            }
        }
    }

    func testRestoringQueuedBundleDeferredFloorStatUsesLiveAppId() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let queued = BundleInfo(id: "bundle-low", version: "1.9.9", status: .PENDING, downloaded: Date(), checksum: "abc")
        updater.currentBundleValue = queued
        updater.downloadedBundleValue = queued
        defaults.set(queued.getId(), forKey: plugin.previewPreviousNextBundleDefaultsKey)
        defaults.set("live.app", forKey: plugin.previewPreviousAppIdDefaultsKey)
        updater.statsUrl = ""
        updater.appId = "preview.app"
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        plugin.restorePreviewPreviousNextBundle(defaults: defaults, deferVersionBelowNativeStat: true)
        XCTAssertNil(updater.nextBundleValue)
        XCTAssertEqual(updater.statCount("version_below_native"), 0)
        updater.statsUrl = "https://example.com/stats"
        updater.flushPendingVersionBelowNativeStat()
        XCTAssertEqual(updater.statCount("version_below_native"), 1)
        XCTAssertEqual(updater.sentStatsAppIdOverrides.last ?? updater.appId, "live.app")
    }

    func testRestoringQueuedBundleHonorsNativeMinimum() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let queued = pendingBundle()
        updater.currentBundleValue = queued
        updater.downloadedBundleValue = queued
        defaults.set(queued.getId(), forKey: plugin.previewPreviousNextBundleDefaultsKey)
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        plugin.restorePreviewPreviousNextBundle(defaults: defaults)
        XCTAssertEqual(updater.nextBundleValue?.getId(), queued.getId())
        updater.currentBundleValue = queued.setStatus(status: BundleStatus.ERROR.storedValue)
        plugin.restorePreviewPreviousNextBundle(defaults: defaults)
        XCTAssertNil(updater.nextBundleValue)
        updater.currentBundleValue = pendingBundle()
        updater.nextBundleValue = pendingBundle()
        updater.versionBuild = "3.0.0"
        plugin.restorePreviewPreviousNextBundle(defaults: defaults)
        XCTAssertNil(updater.nextBundleValue)
    }

    #if CAPGO_UPDATER_PREVIEW
    func testLatePreviewChannelWriterCannotOverwriteLiveState() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(suite)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let snapshot = root.appendingPathComponent("snapshot")
        let state = root.appendingPathComponent("state")
        plugin.snapshotURL = snapshot
        plugin.stateURL = state
        let liveWriter = plugin.channelChangeWriter(defaults: defaults)
        XCTAssertTrue(liveWriter("live", "configured"))
        XCTAssertTrue(plugin.beginPreviewChannelTransition())
        XCTAssertFalse(plugin.beginPreviewChannelTransition())
        try plugin.persistDefaultChannelPreviewSnapshot(channel: "live", file: snapshot)
        let duringEntry = plugin.channelChangeWriter(defaults: defaults)
        XCTAssertFalse(liveWriter("late", "configured"))
        XCTAssertFalse(duringEntry(nil, "configured"))
        XCTAssertEqual(plugin.defaultChannelState(file: state).channel, "live")
        plugin.previewSessionEnabled = true
        plugin.finishPreviewChannelTransition()
        XCTAssertFalse(duringEntry("late", "configured"))
        let writer = plugin.channelChangeWriter(defaults: defaults)
        XCTAssertTrue(writer("preview", "configured"))
        XCTAssertEqual(plugin.defaultChannelPreviewSnapshot(file: snapshot), .snapshot("live"))
        plugin.previewSessionEnabled = false
        defaults.set("live", forKey: plugin.defaultChannelDefaultsKey)
        updater.defaultChannel = "live"
        try plugin.persistDefaultChannelState(channel: "live", file: state)
        XCTAssertFalse(writer("beta", "configured"))
        XCTAssertFalse(writer(nil, "configured"))
        XCTAssertEqual(updater.defaultChannel, "live")
        XCTAssertEqual(defaults.string(forKey: plugin.defaultChannelDefaultsKey), "live")
        XCTAssertEqual(plugin.defaultChannelState(file: state).channel, "live")
        XCTAssertEqual(plugin.defaultChannelPreviewSnapshot(file: snapshot), .snapshot("live"))
    }

    func testDelayedChannelAssignmentRejectsChangedAppBeforeSending() {
        updater.appId = "live"
        let assignment = plugin.channelAssignment()
        XCTAssertEqual(assignment.requestAppId(), "live")
        updater.appId = "preview"
        XCTAssertNil(assignment.requestAppId())
        XCTAssertFalse(assignment.persist("late", "configured"))
        updater.appId = "live"
        XCTAssertTrue(plugin.beginPreviewChannelTransition())
        plugin.finishPreviewChannelTransition()
        XCTAssertNil(assignment.requestAppId())
    }

    func testChannelAssignmentDoesNotSurviveAppIdRoundTrip() {
        plugin.replaceAppIdentity("first")
        let assignment = plugin.channelAssignment()
        plugin.replaceAppIdentity("first")
        XCTAssertEqual(assignment.requestAppId(), "first")
        plugin.replaceAppIdentity("second")
        plugin.replaceAppIdentity("first")
        XCTAssertNil(assignment.requestAppId())
        XCTAssertFalse(assignment.persist("late", "configured"))
    }

    func testOutgoingPreviewCannotAssignChannelsDuringLiveReload() {
        updater.appId = "live"
        updater.previewSession = true
        plugin.previewSessionEnabled = false
        let outgoing = plugin.channelAssignment()
        XCTAssertNil(outgoing.requestAppId())
        plugin.clearIncomingPreviewTransition()
        XCTAssertNil(outgoing.requestAppId())
        XCTAssertFalse(outgoing.persist("late", "configured"))
        XCTAssertEqual(plugin.channelAssignment().requestAppId(), "live")
    }

    func testCancelledFirstPreviewDoesNotRecoverAnObsoleteQueue() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        plugin.stateURL = root.appendingPathComponent("state")
        updater.nextBundleValue = pendingBundle()
        XCTAssertFalse(plugin.preparePreviewFallbackIfNeeded())
        XCTAssertNil(updater.previewFallbackId)
        plugin.snapshotURL = root.appendingPathComponent("snapshot")
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        XCTAssertNotNil(updater.previewFallbackId)
        plugin.cancelPreviewEntry()
        XCTAssertNil(updater.previewFallbackId)
        XCTAssertNil(UserDefaults.standard.object(forKey: plugin.previewPreviousNextBundleDefaultsKey))
        let newer = BundleInfo(id: "newer", version: "3.0.0", status: .PENDING, downloaded: Date(), checksum: "")
        updater.nextBundleValue = newer
        plugin.clearPreviewSessionForNativeBuildChange(resetOnUpdate: false)
        XCTAssertEqual(updater.nextBundleValue?.getId(), newer.getId())

        plugin.previewSessionEnabled = true
        updater.previewFallbackId = "live"
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        plugin.cancelPreviewEntry()
        XCTAssertEqual(updater.previewFallbackId, "live")
    }

    func testReenabledPreviewCatalogAlonePreservesLiveQueue() {
        let key = plugin.previewSessionsDefaultsKey
        let saved = UserDefaults.standard.object(forKey: key)
        defer { UserDefaults.standard.set(saved, forKey: key) }
        UserDefaults.standard.set(["saved": ["name": "Preview"]], forKey: key)
        let live = pendingBundle()
        updater.nextBundleValue = live
        plugin.clearPreviewSessionForNativeBuildChange(resetOnUpdate: false)
        XCTAssertEqual(updater.nextBundleValue?.getId(), live.getId())
        XCTAssertNotNil(UserDefaults.standard.dictionary(forKey: key)?["saved"])
    }

    func testPreviewChannelRestoreAppliesChannelWhenSnapshotMigrationFails() throws {
        let suite = UUID().uuidString
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(suite)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let parentFile = root.appendingPathComponent("parent")
        try Data("x".utf8).write(to: parentFile)
        let snapshot = parentFile.appendingPathComponent("snapshot")
        plugin.snapshotURL = snapshot
        plugin.stateURL = root.appendingPathComponent("state")

        let wasSetKey = plugin.previewPreviousDefaultChannelWasSetDefaultsKey
        let channelKey = plugin.previewPreviousDefaultChannelDefaultsKey
        let savedWasSet = UserDefaults.standard.object(forKey: wasSetKey)
        let savedChannel = UserDefaults.standard.string(forKey: channelKey)
        defer {
            if let savedWasSet {
                UserDefaults.standard.set(savedWasSet, forKey: wasSetKey)
            } else {
                UserDefaults.standard.removeObject(forKey: wasSetKey)
            }
            if let savedChannel {
                UserDefaults.standard.set(savedChannel, forKey: channelKey)
            } else {
                UserDefaults.standard.removeObject(forKey: channelKey)
            }
        }
        UserDefaults.standard.set(true, forKey: wasSetKey)
        UserDefaults.standard.set("live-channel", forKey: channelKey)
        updater.defaultChannel = "preview-channel"
        XCTAssertFalse(plugin.restorePreviewPreviousDefaultChannel())
        XCTAssertEqual(updater.defaultChannel, "live-channel")
        XCTAssertEqual(UserDefaults.standard.string(forKey: channelKey), "live-channel")
        XCTAssertNotNil(UserDefaults.standard.object(forKey: wasSetKey))
    }

    func testRepeatedStartPreviewSessionAllowsChannelAssignment() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        plugin.snapshotURL = root.appendingPathComponent("snapshot")
        plugin.stateURL = root.appendingPathComponent("state")
        plugin.allowPreview = true
        updater.appId = "live.app"

        var firstResolved = false
        let firstCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "start-preview-first",
            options: [:],
            success: { _, _ in firstResolved = true },
            error: { _ in XCTFail("first startPreviewSession should resolve") }
        ))
        plugin.startPreviewSession(firstCall)
        XCTAssertTrue(firstResolved)
        XCTAssertTrue(plugin.previewSessionEnabled)
        XCTAssertTrue(plugin.beginPreviewChannelTransition())
        plugin.finishPreviewChannelTransition()

        let assignment = plugin.channelAssignment()
        XCTAssertEqual(assignment.requestAppId(), "live.app")
        XCTAssertTrue(assignment.persist("post-session-channel", "configured"))

        #if CAPGO_UPDATER_PREVIEW
        let previewId = "session-preview-bundle"
        let previewBundle = BundleInfo(
            id: previewId,
            version: "2.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "preview"
        )
        updater.storedBundles[previewId] = previewBundle
        UserDefaults.standard.set(
            [previewId: ["name": "Session preview"]],
            forKey: plugin.previewSessionsDefaultsKey
        )
        plugin.reloadResult = true
        let setPreviewResolved = expectation(description: "setPreview after startPreviewSession")
        let setPreviewCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "set-preview-after-session",
            options: ["id": previewId],
            success: { _, _ in setPreviewResolved.fulfill() },
            error: { _ in XCTFail("setPreview should resolve after startPreviewSession") }
        ))
        plugin.setPreview(setPreviewCall)
        wait(for: [setPreviewResolved], timeout: 5.0)
        XCTAssertEqual(updater.statCount("set"), 1)
        XCTAssertEqual(updater.finalizeBundleActivationCalls, 1)
        #endif

        var secondResolved = false
        let secondCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "start-preview-second",
            options: [:],
            success: { _, _ in secondResolved = true },
            error: { _ in XCTFail("second startPreviewSession should resolve") }
        ))
        plugin.startPreviewSession(secondCall)
        XCTAssertTrue(secondResolved)
    }

    private func prepareSavedPreview() -> String {
        let target = pendingBundle().setStatus(status: BundleStatus.SUCCESS.storedValue)
        updater.storedBundles[target.getId()] = target
        plugin.allowPreview = true
        plugin.previewSessionEnabled = true
        updater.previewSession = true
        plugin.reloadResult = true
        let key = plugin.previewSessionsDefaultsKey
        for name in [key, plugin.previewAppIdDefaultsKey, plugin.previewPayloadUrlDefaultsKey,
                     plugin.previewNameDefaultsKey, plugin.previewSourceDefaultsKey] {
            let saved = UserDefaults.standard.object(forKey: name)
            addTeardownBlock { UserDefaults.standard.set(saved, forKey: name) }
        }
        UserDefaults.standard.set([target.getId(): ["name": "Saved"]], forKey: key)
        return target.getId()
    }

    func testSavedPreviewAdvancesGenerationAndRollsBackOnFailure() {
        let id = prepareSavedPreview()
        let previous = updater.currentBundleValue.getId()
        plugin.bumpActiveBundleGenerationForTesting()
        plugin.reloadResult = false
        plugin.duringReload = { [weak plugin, updater] in
            XCTAssertEqual(plugin?.captureActiveBundleGenerationForPreviewRollback(), 2)
            XCTAssertEqual(updater.currentBundleValue.getId(), id)
        }
        XCTAssertFalse(plugin.setPreviewFromShakeMenu(id: id))
        XCTAssertEqual(plugin.captureActiveBundleGenerationForPreviewRollback(), 1)
        XCTAssertEqual(updater.currentBundleValue.getId(), previous)
        XCTAssertEqual(updater.storedBundles[id]?.getStatus(), BundleStatus.SUCCESS.storedValue)
        plugin.duringReload = nil
        plugin.reloadResult = true
        XCTAssertTrue(plugin.setPreviewFromShakeMenu(id: id))
        XCTAssertEqual(plugin.captureActiveBundleGenerationForPreviewRollback(), 2)
        XCTAssertEqual(updater.finalizeBundleActivationCalls, 1)
        plugin.previewSessionEnabled = false
    }

    private func preparePreviewRace() -> String {
        plugin = ResetReloadLifecyclePlugin()
        plugin.implementation = updater
        updater.storedBundles[BundleInfo.ID_BUILTIN] = BundleInfo(
            id: BundleInfo.ID_BUILTIN, version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: ""
        )
        updater.previewFallbackId = BundleInfo.ID_BUILTIN
        return prepareSavedPreview()
    }

    private func assertPreviewResetWinsDuringSelection(reload: Bool) {
        let id = preparePreviewRace()
        let defaults = UserDefaults.standard
        defaults.set("live.app", forKey: plugin.previewPreviousAppIdDefaultsKey)
        defaults.set([id: ["name": "Saved", "appId": "saved.app", "payloadUrl": "https://example.com/saved"]],
                     forKey: plugin.previewSessionsDefaultsKey)
        updater.appId = "old.preview"
        updater.defaultChannel = "old-channel"
        updater.onStagedBundleRead = { [weak self] in
            guard let self else { return }
            XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
            updater.defaultChannel = "live-channel"
            plugin.reloadResult = reload
        }

        XCTAssertFalse(plugin.setPreviewFromShakeMenu(id: id))
        XCTAssertNil(updater.onStagedBundleRead)
        XCTAssertTrue(updater.currentBundleValue.isBuiltin())
        XCTAssertFalse(plugin.previewSessionEnabled)
        XCTAssertFalse(defaults.bool(forKey: plugin.previewSessionDefaultsKey))
        XCTAssertNil(defaults.string(forKey: plugin.previewPayloadUrlDefaultsKey))
        XCTAssertEqual(updater.appId, "live.app")
        XCTAssertEqual(updater.defaultChannel, "live-channel")
        XCTAssertEqual(updater.finalizeBundleActivationCalls, 0)
    }

    func testPreviewResetWinsBeforeSelectionReload() {
        assertPreviewResetWinsDuringSelection(reload: true)
    }

    func testPreviewResetWinsBeforeFailedSelectionReload() {
        assertPreviewResetWinsDuringSelection(reload: false)
    }

    func testInternalFallbackFailureKeepsNextDuringBuiltinRecovery() throws {
        updater = FallbackRecoveryUpdater()
        updater.setLogger(Logger(withTag: "UpdateLifecycleTests", options: Logger.Options(level: .silent)))
        plugin = ResetReloadLifecyclePlugin()
        plugin.implementation = updater
        updater.storedBundles[BundleInfo.ID_BUILTIN] = BundleInfo(
            id: BundleInfo.ID_BUILTIN, version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: ""
        )
        let fallback = BundleInfo(id: "fallback", version: "1.5.0", status: .SUCCESS, downloaded: Date(), checksum: "abc")
        updater.storedBundles[fallback.getId()] = fallback
        let queued = pendingBundle()
        updater.storedBundles[queued.getId()] = queued
        updater.downloadedBundleValue = queued
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "queue", methodName: "next", options: ["id": queued.getId()],
            success: { _, _ in }, error: { _ in XCTFail("next failed") }
        ))
        var loads: [String] = []
        plugin.duringReload = { [weak self] in
            guard let self else { return }
            loads.append(updater.currentBundleValue.getId())
            if loads.count == 1 {
                plugin.next(call)
                plugin.reloadResult = false
            } else {
                XCTAssertEqual(updater.getNextBundle()?.getId(), queued.getId())
                plugin.reloadResult = true
            }
        }
        XCTAssertTrue(plugin.performReset(toLastSuccessful: true, usePendingBundle: false, isInternal: true))
        XCTAssertEqual(loads, [fallback.getId(), BundleInfo.ID_BUILTIN])
        XCTAssertTrue(updater.currentBundleValue.isBuiltin())
        XCTAssertEqual(updater.getNextBundle()?.getId(), queued.getId())
        XCTAssertEqual(updater.statCount("reset"), 0)
    }

    private func prepareOverlappingPreview() -> String {
        let id = preparePreviewRace()
        updater.storedBundles[updater.currentBundleValue.getId()] = updater.currentBundleValue
        updater.appId = "original.app"
        let defaults = UserDefaults.standard
        defaults.set("Original", forKey: plugin.previewNameDefaultsKey)
        defaults.set("original.app", forKey: plugin.previewAppIdDefaultsKey)
        defaults.set([id: ["name": "Saved", "appId": "saved.app"]], forKey: plugin.previewSessionsDefaultsKey)
        return id
    }

    private func assertOriginalPreviewRestored(_ id: String) {
        XCTAssertEqual(updater.currentBundleValue.getId(), "current-id")
        XCTAssertEqual(updater.appId, "original.app")
        XCTAssertEqual(UserDefaults.standard.string(forKey: plugin.previewNameDefaultsKey), "Original")
        XCTAssertEqual(UserDefaults.standard.string(forKey: plugin.previewAppIdDefaultsKey), "original.app")
        XCTAssertEqual(updater.storedBundles[id]?.getStatus(), BundleStatus.SUCCESS.storedValue)
        XCTAssertTrue(plugin.previewSessionEnabled)
        XCTAssertTrue(updater.previewSession)
        XCTAssertEqual(plugin.captureActiveBundleGenerationForPreviewRollback(), 0)
        XCTAssertEqual(updater.finalizeBundleActivationCalls, 0)
        XCTAssertEqual(updater.statCount("reset"), 0)
    }

    func testFailedMenuSelectionAfterFailedExitRestoresOriginalPreview() throws {
        try assertFailedSelectionAfterFailedExit(fromJS: false)
    }

    func testFailedJSSelectionAfterFailedExitRestoresOriginalPreview() throws {
        try assertFailedSelectionAfterFailedExit(fromJS: true)
    }

    private func assertFailedSelectionAfterFailedExit(fromJS: Bool) throws {
        let id = prepareOverlappingPreview()
        let staged = expectation(description: "selection staged over fallback")
        let exited = expectation(description: "exit returned while selection owns activation")
        let rejected = expectation(description: "selection rejected")
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "switch", methodName: "setPreview", options: ["id": id],
            success: { _, _ in XCTFail("selection succeeded") }, error: { _ in rejected.fulfill() }
        ))
        plugin.reloadResult = false
        plugin.duringReload = { [weak self] in
            guard let self else { return }
            if updater.currentBundleValue.isBuiltin() {
                if fromJS {
                    plugin.setPreview(call)
                } else {
                    DispatchQueue.global().async { [plugin] in
                        XCTAssertFalse(plugin.setPreviewFromShakeMenu(id: id))
                        rejected.fulfill()
                    }
                }
                self.wait(for: [staged], timeout: 5)
            } else {
                XCTAssertEqual(updater.currentBundleValue.getId(), id)
                staged.fulfill()
                XCTAssertEqual(XCTWaiter.wait(for: [exited], timeout: 5), .completed)
            }
        }
        XCTAssertFalse(plugin.leavePreviewSessionFromShakeMenu())
        exited.fulfill()
        wait(for: [rejected], timeout: 5)
        assertOriginalPreviewRestored(id)
    }

    func testFailedPendingResetUndoesSupersededPreviewSelection() {
        assertFailedResetUndoesSupersededPreviewSelection(usePending: true)
    }

    func testFailedLiveResetUndoesSupersededPreviewSelection() {
        assertFailedResetUndoesSupersededPreviewSelection(usePending: false)
    }

    private func assertFailedResetUndoesSupersededPreviewSelection(usePending: Bool) {
        let id = prepareOverlappingPreview()
        let queued = BundleInfo(id: "queued", version: "3.0.0", status: .SUCCESS, downloaded: Date(), checksum: "abc")
        updater.storedBundles[queued.getId()] = queued
        updater.nextBundleValue = queued
        let staged = expectation(description: "reset staged")
        let rejected = expectation(description: "selection lost ownership")
        let finished = expectation(description: "reset failed")
        plugin.duringReload = { [weak self] in
            guard let self else { return }
            if updater.currentBundleValue.getId() == id {
                DispatchQueue.global().async { [plugin] in
                    XCTAssertFalse(plugin._reset(toLastSuccessful: false, usePendingBundle: usePending))
                    finished.fulfill()
                }
                self.wait(for: [staged], timeout: 5)
            } else {
                XCTAssertEqual(updater.currentBundleValue.getId(), usePending ? queued.getId() : BundleInfo.ID_BUILTIN)
                staged.fulfill()
                XCTAssertEqual(XCTWaiter.wait(for: [rejected], timeout: 5), .completed)
                plugin.reloadResult = false
            }
        }
        XCTAssertFalse(plugin.setPreviewFromShakeMenu(id: id))
        rejected.fulfill()
        wait(for: [finished], timeout: 5)
        assertOriginalPreviewRestored(id)
        XCTAssertEqual(updater.getNextBundle()?.getId(), queued.getId())
        XCTAssertEqual(updater.storedBundles[queued.getId()]?.getStatus(), BundleStatus.SUCCESS.storedValue)
    }

    func testSameIDPreviewRefreshOwnsActivation() {
        let id = preparePreviewRace()
        updater.downloadedBundleValue = BundleInfo(id: id, version: "3.0.0", status: .SUCCESS, downloaded: Date(), checksum: "abc")
        plugin.duringReload = { [weak self] in
            guard let self else { return }
            plugin.duringReload = nil
            UserDefaults.standard.set("https://example.com/preview", forKey: plugin.previewPayloadUrlDefaultsKey)
            XCTAssertTrue(plugin.reloadPreviewSessionFromShakeMenu())
            plugin.reloadResult = false
        }
        XCTAssertFalse(plugin.setPreviewFromShakeMenu(id: id))
        XCTAssertEqual(updater.currentBundleValue.getId(), id)
        XCTAssertEqual(plugin.captureActiveBundleGenerationForPreviewRollback(), 2)
    }

    func testFailedSwitchDuringFailedExitRestoresOriginalPreview() {
        assertFailedSwitchDuringExit(exitSucceeds: false, switchReloads: false)
    }

    func testSupersededSwitchDuringFailedExitRestoresOriginalPreview() {
        assertFailedSwitchDuringExit(exitSucceeds: false, switchReloads: true)
    }

    func testFailedSwitchDuringSuccessfulExitKeepsLiveBundle() {
        assertFailedSwitchDuringExit(exitSucceeds: true, switchReloads: false)
        XCTAssertTrue(updater.currentBundleValue.isBuiltin())
        XCTAssertFalse(plugin.previewSessionEnabled)
        XCTAssertEqual(updater.statCount("reset"), 1)
    }

    private func assertFailedSwitchDuringExit(exitSucceeds: Bool, switchReloads: Bool) {
        let id = preparePreviewRace()
        let defaults = UserDefaults.standard
        let savedChannel = defaults.object(forKey: plugin.defaultChannelDefaultsKey)
        defer { defaults.set(savedChannel, forKey: plugin.defaultChannelDefaultsKey) }
        let original = updater.currentBundleValue
        updater.storedBundles[original.getId()] = original
        defaults.set("Original", forKey: plugin.previewNameDefaultsKey)
        defaults.set("https://example.com/old", forKey: plugin.previewPayloadUrlDefaultsKey)
        defaults.set([id: ["name": "Saved", "appId": "saved.app", "payloadUrl": "https://example.com/saved"]],
                     forKey: plugin.previewSessionsDefaultsKey)
        updater.appId = "old.app"
        updater.defaultChannel = "old-channel"
        plugin.reloadResult = switchReloads
        let exitStaged = expectation(description: "exit staged the fallback")
        let switchFailed = expectation(description: "switch rolled back while exit owns activation")
        let exitFinished = expectation(description: "exit completed")
        plugin.duringReload = { [weak self] in
            guard let self else { return }
            if updater.currentBundleValue.isBuiltin() {
                exitStaged.fulfill()
                XCTAssertEqual(XCTWaiter.wait(for: [switchFailed], timeout: 5), .completed)
                plugin.reloadResult = exitSucceeds
                return
            }
            updater.defaultChannel = "saved-channel"
            DispatchQueue.global().async { [plugin] in
                XCTAssertEqual(plugin.leavePreviewSessionFromShakeMenu(), exitSucceeds)
                exitFinished.fulfill()
            }
            self.wait(for: [exitStaged], timeout: 5)
        }

        XCTAssertFalse(plugin.setPreviewFromShakeMenu(id: id))
        switchFailed.fulfill()
        wait(for: [exitFinished], timeout: 5)
        XCTAssertEqual(updater.finalizeBundleActivationCalls, 0)
        XCTAssertEqual(updater.statCount("set"), 0)
        if exitSucceeds { return }
        XCTAssertEqual(updater.currentBundleValue.getId(), original.getId())
        XCTAssertEqual(updater.storedBundles[id]?.getStatus(), BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(plugin.captureActiveBundleGenerationForPreviewRollback(), 0)
        XCTAssertTrue(plugin.previewSessionEnabled)
        XCTAssertTrue(updater.previewSession)
        XCTAssertEqual(updater.statCount("reset"), 0)
        XCTAssertEqual(updater.appId, "old.app")
        XCTAssertEqual(updater.defaultChannel, "old-channel")
        XCTAssertEqual(defaults.string(forKey: plugin.previewPayloadUrlDefaultsKey), "https://example.com/old")
        XCTAssertEqual(defaults.string(forKey: plugin.previewNameDefaultsKey), "Original")
    }

    #if CAPGO_UPDATER_SHAKE_MENU
    private func assertGestureOwnershipAfterFailedSwitch(fromJS: Bool, setMenu: Bool) throws {
        let id = preparePreviewRace()
        plugin.reloadResult = false
        let menu = try XCTUnwrap(CAPPluginCall(
            callbackId: "menu", methodName: "setShakeMenu", options: ["enabled": true],
            success: { _, _ in }, error: { _ in XCTFail("menu setter failed") }
        ))
        let selector = try XCTUnwrap(CAPPluginCall(
            callbackId: "selector", methodName: "setShakeChannelSelector", options: ["enabled": true],
            success: { _, _ in }, error: { _ in XCTFail("selector setter failed") }
        ))
        plugin.duringReload = { [weak plugin] in
            XCTAssertEqual(plugin?.shakeMenuEnabled, true)
            if setMenu { plugin?.setShakeMenu(menu) }
            plugin?.setShakeChannelSelector(selector)
        }
        if fromJS {
            let rejected = expectation(description: "failed JS switch")
            let call = try XCTUnwrap(CAPPluginCall(
                callbackId: "switch", methodName: "setPreview", options: ["id": id],
                success: { _, _ in XCTFail("switch unexpectedly succeeded") }, error: { _ in rejected.fulfill() }
            ))
            plugin.setPreview(call)
            wait(for: [rejected], timeout: 5)
        } else {
            XCTAssertFalse(plugin.setPreviewFromShakeMenu(id: id))
        }
        XCTAssertEqual(plugin.shakeMenuEnabled, setMenu)
        XCTAssertTrue(plugin.shakeChannelSelectorEnabled)
    }

    func testFailedMenuSwitchPreservesRuntimeGestures() throws {
        try assertGestureOwnershipAfterFailedSwitch(fromJS: false, setMenu: true)
    }

    func testFailedJSSwitchPreservesRuntimeGestures() throws {
        try assertGestureOwnershipAfterFailedSwitch(fromJS: true, setMenu: true)
    }

    func testFailedSwitchRestoresOnlyUntouchedMenu() throws {
        try assertGestureOwnershipAfterFailedSwitch(fromJS: false, setMenu: false)
    }
    #endif

    func testFailedPreviewExitRestoresActivationOwner() {
        _ = preparePreviewRace()
        plugin.bumpActiveBundleGenerationForTesting()
        plugin.reloadResult = false
        XCTAssertFalse(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(plugin.captureActiveBundleGenerationForPreviewRollback(), 1)
    }

    func testFailedLiveResetRestoresActivationOwner() {
        _ = preparePreviewRace()
        plugin.previewSessionEnabled = false
        updater.previewSession = false
        plugin.bumpActiveBundleGenerationForTesting()
        plugin.reloadResult = false
        XCTAssertFalse(plugin._reset(toLastSuccessful: false, usePendingBundle: false))
        XCTAssertEqual(plugin.captureActiveBundleGenerationForPreviewRollback(), 1)
    }

    func testManualSetOfStagedPreviewOwnsActivation() throws {
        let id = preparePreviewRace()
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "same-id", methodName: "set", options: ["id": id],
            success: { _, _ in }, error: { _ in XCTFail("same-ID set failed") }
        ))
        plugin.duringReload = { [weak self] in
            guard let self else { return }
            plugin.duringReload = nil
            plugin.set(call)
            plugin.reloadResult = false
        }
        XCTAssertFalse(plugin.setPreviewFromShakeMenu(id: id))
        XCTAssertEqual(updater.currentBundleValue.getId(), id)
        XCTAssertEqual(plugin.captureActiveBundleGenerationForPreviewRollback(), 2)
    }

    func testFailedSelectionCannotUndoSuccessfulLiveReset() {
        let id = preparePreviewRace()
        updater.storedBundles[updater.currentBundleValue.getId()] = updater.currentBundleValue
        plugin.duringReload = { [weak self] in
            guard let self else { return }
            plugin.duringReload = nil
            XCTAssertTrue(plugin._reset(toLastSuccessful: false, usePendingBundle: false))
            plugin.reloadResult = false
        }
        XCTAssertFalse(plugin.setPreviewFromShakeMenu(id: id))
        XCTAssertTrue(updater.currentBundleValue.isBuiltin())
        XCTAssertEqual(plugin.captureActiveBundleGenerationForPreviewRollback(), 2)
        XCTAssertEqual(updater.finalizeBundleActivationCalls, 0)
    }

    func testResetSupersedesSavedPreview() {
        let id = preparePreviewRace()
        plugin.duringReload = { [weak self] in
            guard let self else { return }
            plugin.duringReload = nil
            XCTAssertTrue(plugin._reset(toLastSuccessful: false, usePendingBundle: false))
        }
        XCTAssertFalse(plugin.setPreviewFromShakeMenu(id: id))
        XCTAssertTrue(updater.currentBundleValue.isBuiltin())
        XCTAssertEqual(updater.finalizeBundleActivationCalls, 0)
    }

    func testRefreshSupersedesSavedPreview() {
        let id = preparePreviewRace()
        let newer = BundleInfo(id: "refresh", version: "3.0.0", status: .SUCCESS, downloaded: Date(), checksum: "abc")
        updater.storedBundles[newer.getId()] = newer
        updater.downloadedBundleValue = newer
        plugin.duringReload = { [weak self] in
            guard let self else { return }
            plugin.duringReload = nil
            UserDefaults.standard.set("https://example.com/preview", forKey: plugin.previewPayloadUrlDefaultsKey)
            XCTAssertTrue(plugin.reloadPreviewSessionFromShakeMenu())
        }
        XCTAssertFalse(plugin.setPreviewFromShakeMenu(id: id))
        XCTAssertEqual(updater.currentBundleValue.getId(), newer.getId())
        XCTAssertEqual(updater.finalizeBundleActivationCalls, 0)
    }

    private func assertPreviewExitSuperseded(incoming: Bool, reload: Bool) {
        let id = preparePreviewRace()
        plugin.duringReload = { [weak self] in
            guard let self else { return }
            plugin.duringReload = nil
            XCTAssertTrue(updater.currentBundleValue.isBuiltin())
            XCTAssertTrue(plugin.setPreviewFromShakeMenu(id: id))
            plugin.reloadResult = reload
        }
        XCTAssertFalse(incoming ? plugin.leavePreviewSessionForIncomingPreviewLink() : plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.currentBundleValue.getId(), id)
        XCTAssertTrue(plugin.previewSessionEnabled)
        XCTAssertEqual(updater.previewFallbackId, BundleInfo.ID_BUILTIN)
        XCTAssertEqual(updater.statCount("reset"), 0)
    }

    private func assertPreviewExitKeepsQueue(reload: Bool) throws {
        _ = preparePreviewRace()
        let previous = updater.currentBundleValue
        updater.storedBundles[previous.getId()] = previous
        let newer = pendingBundle()
        updater.downloadedBundleValue = newer
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "next-during-exit", methodName: "next", options: ["id": newer.getId()],
            success: { _, _ in }, error: { _ in XCTFail("next failed") }
        ))
        plugin.reloadResult = reload
        plugin.duringReload = { [weak plugin] in plugin?.next(call) }
        XCTAssertEqual(plugin.leavePreviewSessionFromShakeMenu(), reload)
        XCTAssertEqual(updater.currentBundleValue.getId(), reload ? BundleInfo.ID_BUILTIN : previous.getId())
        XCTAssertEqual(updater.nextBundleValue?.getId(), newer.getId())
    }

    func testFailedPreviewExitKeepsNewQueue() throws {
        try assertPreviewExitKeepsQueue(reload: false)
    }

    func testSuccessfulPreviewExitKeepsNewQueue() throws {
        try assertPreviewExitKeepsQueue(reload: true)
    }

    func testFailedPreviewExitKeepsNewSelection() {
        assertPreviewExitSuperseded(incoming: false, reload: false)
    }

    func testSuccessfulPreviewExitKeepsNewSelection() {
        assertPreviewExitSuperseded(incoming: false, reload: true)
    }

    func testFailedIncomingLinkKeepsNewSelection() {
        assertPreviewExitSuperseded(incoming: true, reload: false)
    }

    func testSuccessfulIncomingLinkKeepsNewSelection() {
        assertPreviewExitSuperseded(incoming: true, reload: true)
    }

    func testSupersededSavedPreviewDoesNotFinalizeFromMenu() {
        let id = prepareSavedPreview()
        plugin.duringReload = { [weak plugin] in plugin?.bumpActiveBundleGenerationForTesting() }
        XCTAssertFalse(plugin.setPreviewFromShakeMenu(id: id))
        XCTAssertEqual(plugin.captureActiveBundleGenerationForPreviewRollback(), 2)
        XCTAssertEqual(updater.finalizeBundleActivationCalls, 0)
        XCTAssertFalse(plugin.events.contains("set"))
    }

    func testSupersededSavedPreviewDoesNotFinalizeFromJS() throws {
        let id = prepareSavedPreview()
        plugin.duringReload = { [weak plugin] in plugin?.bumpActiveBundleGenerationForTesting() }
        let done = expectation(description: "setPreview completed")
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "superseded-preview", methodName: "setPreview", options: ["id": id],
            success: { _, _ in
                XCTFail("Stale selection resolved")
                done.fulfill()
            },
            error: { _ in done.fulfill() }
        ))
        plugin.setPreview(call)
        wait(for: [done], timeout: 5)
        XCTAssertEqual(plugin.captureActiveBundleGenerationForPreviewRollback(), 2)
        XCTAssertEqual(updater.finalizeBundleActivationCalls, 0)
        XCTAssertFalse(plugin.events.contains("set"))
    }

    func testSwitchingPreviewReloadFailureKeepsSessionAndBundle() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let snapshot = root.appendingPathComponent("snapshot")
        plugin.snapshotURL = snapshot
        plugin.stateURL = root.appendingPathComponent("state")
        try plugin.persistDefaultChannelPreviewSnapshot(channel: "live-channel", file: snapshot)

        let key = plugin.previewSessionsDefaultsKey
        let wasSetKey = plugin.previewPreviousDefaultChannelWasSetDefaultsKey
        let channelKey = plugin.previewPreviousDefaultChannelDefaultsKey
        let defaultChannelKey = plugin.defaultChannelDefaultsKey
        let savedCatalog = UserDefaults.standard.object(forKey: key)
        let savedWasSet = UserDefaults.standard.object(forKey: wasSetKey)
        let savedChannel = UserDefaults.standard.string(forKey: channelKey)
        let savedDefaultChannel = UserDefaults.standard.string(forKey: defaultChannelKey)
        defer {
            UserDefaults.standard.set(savedCatalog, forKey: key)
            if let savedWasSet {
                UserDefaults.standard.set(savedWasSet, forKey: wasSetKey)
            } else {
                UserDefaults.standard.removeObject(forKey: wasSetKey)
            }
            if let savedChannel {
                UserDefaults.standard.set(savedChannel, forKey: channelKey)
            } else {
                UserDefaults.standard.removeObject(forKey: channelKey)
            }
            if let savedDefaultChannel {
                UserDefaults.standard.set(savedDefaultChannel, forKey: defaultChannelKey)
            } else {
                UserDefaults.standard.removeObject(forKey: defaultChannelKey)
            }
        }
        UserDefaults.standard.set(true, forKey: wasSetKey)
        UserDefaults.standard.set("live-channel", forKey: channelKey)
        UserDefaults.standard.set("preview-active-channel", forKey: defaultChannelKey)
        updater.defaultChannel = "preview-active-channel"

        let active = BundleInfo(id: "preview-current", version: "2.0.0", status: .SUCCESS, downloaded: Date(), checksum: "a")
        let target = BundleInfo(id: "preview-next", version: "2.1.0", status: .SUCCESS, downloaded: Date(), checksum: "b")
        updater.storedBundles = [
            active.getId(): active,
            target.getId(): target
        ]
        updater.currentBundleValue = active
        _ = updater.setPreviewFallbackBundle(fallback: active.getId())
        plugin.allowPreview = true
        plugin.previewSessionEnabled = true
        updater.previewSession = true
        plugin.reloadResult = false
        UserDefaults.standard.set([
            "preview-next": ["name": "Next preview"]
        ], forKey: key)

        XCTAssertFalse(plugin.setPreviewFromShakeMenu(id: "preview-next"))
        XCTAssertEqual(updater.statCount("set"), 0)
        XCTAssertEqual(updater.finalizeBundleActivationCalls, 0)
        XCTAssertTrue(plugin.previewSessionEnabled)
        XCTAssertTrue(updater.previewSession)
        XCTAssertEqual(updater.currentBundleValue.getId(), "preview-current")
        XCTAssertEqual(updater.previewFallbackId, "preview-current")
        XCTAssertEqual(updater.storedBundles["preview-next"]?.getStatus(), BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(updater.defaultChannel, "preview-active-channel")
        XCTAssertEqual(UserDefaults.standard.string(forKey: defaultChannelKey), "preview-active-channel")
        XCTAssertEqual(plugin.defaultChannelPreviewSnapshot(file: snapshot), .snapshot("live-channel"))
        XCTAssertTrue(plugin.restorePreviewPreviousDefaultChannel())
        XCTAssertEqual(updater.defaultChannel, "live-channel")
    }

    func testPendingDurableRestoreRejectsUnreadableSnapshotBeforePreviewReentry() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(suite)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let snapshot = root.appendingPathComponent("snapshot")
        let state = root.appendingPathComponent("state")
        plugin.snapshotURL = snapshot
        plugin.stateURL = state
        try Data("not-valid-channel-state".utf8).write(to: snapshot)

        plugin.pendingDurableDefaultChannelRestore = true
        defaults.set(true, forKey: plugin.previewPreviousDefaultChannelWasSetDefaultsKey)
        defaults.set("legacy-live", forKey: plugin.previewPreviousDefaultChannelDefaultsKey)
        UserDefaults.standard.set(true, forKey: plugin.previewPreviousDefaultChannelWasSetDefaultsKey)
        UserDefaults.standard.set("legacy-live", forKey: plugin.previewPreviousDefaultChannelDefaultsKey)
        defer {
            UserDefaults.standard.removeObject(forKey: plugin.previewPreviousDefaultChannelWasSetDefaultsKey)
            UserDefaults.standard.removeObject(forKey: plugin.previewPreviousDefaultChannelDefaultsKey)
        }
        updater.defaultChannel = "legacy-live"

        XCTAssertFalse(plugin.preparePreviewFallbackIfNeeded())
        XCTAssertTrue(plugin.pendingDurableDefaultChannelRestore)
        XCTAssertEqual(updater.defaultChannel, "legacy-live")
        XCTAssertTrue(FileManager.default.fileExists(atPath: snapshot.path))
    }

    func testExplicitSetChannelClearsPendingDurableRestoreBeforePreviewReentry() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(suite)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let snapshot = root.appendingPathComponent("snapshot")
        let state = root.appendingPathComponent("state")
        plugin.snapshotURL = snapshot
        plugin.stateURL = state
        try Data("stale-snapshot".utf8).write(to: snapshot)

        plugin.pendingDurableDefaultChannelRestore = true
        defaults.set(true, forKey: plugin.previewPreviousDefaultChannelWasSetDefaultsKey)
        defaults.set("stale-live", forKey: plugin.previewPreviousDefaultChannelDefaultsKey)
        updater.defaultChannel = "stale-live"

        let writer = plugin.channelChangeWriter(defaults: defaults)
        XCTAssertTrue(writer("user-selected", "configured"))
        XCTAssertFalse(plugin.pendingDurableDefaultChannelRestore)
        XCTAssertNil(defaults.object(forKey: plugin.previewPreviousDefaultChannelWasSetDefaultsKey))
        XCTAssertEqual(updater.defaultChannel, "user-selected")
        XCTAssertEqual(plugin.defaultChannelState(file: state).channel, "user-selected")

        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        XCTAssertEqual(updater.defaultChannel, "user-selected")
        XCTAssertEqual(plugin.defaultChannelPreviewSnapshot(file: snapshot), .snapshot("user-selected"))
    }

    func testUnreadableChannelSnapshotUsesConfiguredChannelWithoutClearingSnapshot() throws {
        let suite = UUID().uuidString
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(suite)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let snapshot = root.appendingPathComponent("snapshot")
        try Data("not-valid-channel-state".utf8).write(to: snapshot)
        plugin.snapshotURL = snapshot
        plugin.stateURL = root.appendingPathComponent("state")
        updater.defaultChannel = "preview-channel"
        XCTAssertTrue(plugin.restorePreviewPreviousDefaultChannel())
        XCTAssertEqual(updater.defaultChannel, "")
        XCTAssertTrue(plugin.pendingDurableDefaultChannelRestore)
        XCTAssertTrue(plugin.pendingDurableDefaultChannelRestorePrefersConfiguredChannel)
        XCTAssertTrue(FileManager.default.fileExists(atPath: snapshot.path))
    }
    #endif

    #if !CAPGO_UPDATER_PREVIEW
    func testPreviewFallbackBundleStubsWhenPreviewDisabled() {
        let updater = CapgoUpdater()
        XCTAssertNil(updater.getPreviewFallbackBundle())
        XCTAssertFalse(updater.setPreviewFallbackBundle(fallback: "any-id"))
        XCTAssertFalse(updater.setPreviewFallbackBundle(fallback: nil))
    }

    func testPreviewSessionPropertyAvailableWhenPreviewDisabled() {
        plugin.previewSessionEnabled = true
        XCTAssertFalse(plugin.previewSessionEnabled)
        let updater = CapgoUpdater()
        XCTAssertFalse(updater.previewSession)
        updater.previewSession = true
        XCTAssertFalse(updater.previewSession)
    }

    func testExplicitChannelChangeSupersedesPendingSnapshot() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(suite)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let snapshot = root.appendingPathComponent("snapshot")
        let state = root.appendingPathComponent("state")
        plugin.snapshotURL = snapshot
        plugin.stateURL = state
        for choice in ["beta", nil] {
            if choice == nil {
                try plugin.persistDefaultChannelPreviewSnapshot(channel: "old", file: snapshot)
            } else {
                try Data().write(to: snapshot)
            }
            defaults.set(true, forKey: plugin.previewPreviousDefaultChannelWasSetDefaultsKey)
            defaults.set("old", forKey: plugin.previewPreviousDefaultChannelDefaultsKey)
            let persist = plugin.channelChangeWriter(defaults: defaults)
            XCTAssertTrue(persist(choice, "configured"))
            XCTAssertEqual(plugin.defaultChannelPreviewSnapshot(file: snapshot), .invalidated)
            XCTAssertNil(defaults.object(forKey: plugin.previewPreviousDefaultChannelWasSetDefaultsKey))
            let pending = plugin.restoreLegacyChannelSnapshotIfNeeded(defaults: defaults)
            plugin.loadStartupChannel(configDefaultChannel: "configured", pendingChannel: pending, defaults: defaults)
            XCTAssertEqual(updater.defaultChannel, choice ?? "configured")
        }

        plugin.snapshotURL = root
        let writer = plugin.channelChangeWriter(defaults: defaults)
        XCTAssertFalse(writer("uncommitted", "configured"))
        XCTAssertNil(defaults.string(forKey: plugin.defaultChannelDefaultsKey))
        XCTAssertNil(plugin.defaultChannelState(file: state).channel)
        XCTAssertEqual(updater.defaultChannel, "configured")

        plugin.snapshotURL = snapshot
        try plugin.persistDefaultChannelPreviewSnapshot(channel: "older", file: snapshot)
        plugin.stateURL = root
        XCTAssertTrue(writer("new", "configured"))
        XCTAssertEqual(plugin.defaultChannelPreviewSnapshot(file: snapshot), .snapshot("new"))
        plugin.stateURL = state
        XCTAssertEqual(plugin.restoreLegacyChannelSnapshotIfNeeded(defaults: defaults), .missing)
        XCTAssertEqual(plugin.defaultChannelState(file: state).channel, "new")
    }

    func testStrippedNativeChangeInvalidatesPreviewQueue() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let queued = pendingBundle()
        updater.nextBundleValue = queued
        updater.downloadedBundleValue = queued
        defaults.set(true, forKey: "CapacitorUpdater.previewSession")
        defaults.set(queued.getId(), forKey: plugin.previewPreviousNextBundleDefaultsKey)
        let catalog = ["saved": ["version": "1.1.0"]]
        defaults.set(catalog, forKey: "CapacitorUpdater.previewSessions")
        plugin.cleanupLegacySessionIfNeeded(nativeBuildVersionChanged: true, defaults: defaults)
        XCTAssertNil(updater.nextBundleValue)
        XCTAssertNil(defaults.object(forKey: plugin.previewPreviousNextBundleDefaultsKey))
        XCTAssertEqual(defaults.dictionary(forKey: "CapacitorUpdater.previewSessions") as? [String: [String: String]], catalog)

        let live = pendingBundle()
        updater.nextBundleValue = live
        plugin.cleanupLegacySessionIfNeeded(nativeBuildVersionChanged: true, defaults: defaults)
        XCTAssertEqual(updater.nextBundleValue?.getId(), live.getId())
    }

    func testStrippedNativeUpgradeKeepsSavedLiveQueueWithoutReset() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let queued = pendingBundle()
        updater.storedBundles[queued.getId()] = queued
        updater.downloadedBundleValue = queued
        defaults.set(true, forKey: "CapacitorUpdater.previewSession")
        defaults.set(queued.getId(), forKey: plugin.previewPreviousNextBundleDefaultsKey)
        plugin.cleanupLegacySessionIfNeeded(nativeBuildVersionChanged: true, resetOnUpdate: false, defaults: defaults)
        XCTAssertEqual(updater.nextBundleValue?.getId(), queued.getId())
        defaults.set(["saved": ["name": "Preview"]], forKey: "CapacitorUpdater.previewSessions")
        updater.preserveSavedPreviews = true
        XCTAssertTrue(updater.isProtectedPreview("saved", defaults: defaults))
        XCTAssertFalse(updater.isProtectedPreview("ordinary", defaults: defaults))
        updater.preserveSavedPreviews = false
        XCTAssertFalse(updater.isProtectedPreview("saved", defaults: defaults))
    }

    func testStrippedChannelWriteFailureKeepsLiveChannelUntilRetry() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(suite)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let snapshot = root.appendingPathComponent("snapshot")
        plugin.snapshotURL = snapshot
        let state = root.appendingPathComponent("state")
        plugin.stateURL = state
        defaults.set("preview", forKey: plugin.defaultChannelDefaultsKey)
        try plugin.persistDefaultChannelState(channel: "preview", file: state)
        try Data().write(to: snapshot)
        let unreadable = plugin.restoreLegacyChannelSnapshotIfNeeded(defaults: defaults)
        XCTAssertEqual(unreadable, .unreadable)
        plugin.loadStartupChannel(configDefaultChannel: "configured", pendingChannel: unreadable, defaults: defaults)
        XCTAssertEqual(updater.defaultChannel, "configured")
        XCTAssertEqual(plugin.defaultChannelPreviewSnapshot(file: snapshot), .unreadable)
        XCTAssertEqual(plugin.defaultChannelState(file: state).channel, "preview")

        plugin.stateURL = root
        try plugin.persistDefaultChannelPreviewSnapshot(channel: "live", file: snapshot)
        let pending = plugin.restoreLegacyChannelSnapshotIfNeeded(defaults: defaults)
        XCTAssertEqual(pending, .snapshot("live"))
        XCTAssertEqual(defaults.string(forKey: plugin.defaultChannelDefaultsKey), "live")
        XCTAssertEqual(plugin.defaultChannelPreviewSnapshot(file: snapshot), .snapshot("live"))
        plugin.stateURL = state
        plugin.loadStartupChannel(configDefaultChannel: "configured", pendingChannel: pending, defaults: defaults)
        XCTAssertEqual(updater.defaultChannel, "live")
        XCTAssertEqual(plugin.restoreLegacyChannelSnapshotIfNeeded(defaults: defaults), .missing)
        XCTAssertEqual(plugin.defaultChannelState(file: state).channel, "live")
        XCTAssertEqual(plugin.defaultChannelPreviewSnapshot(file: snapshot), .invalidated)
    }

    func testStrippedUpgradeRestoresLiveIdAndKeepsCatalog() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: "CapacitorUpdater.previewSession")
        defaults.set("live", forKey: plugin.previewPreviousAppIdDefaultsKey)
        defaults.set("preview", forKey: "CapacitorUpdater.previewAppId")
        let catalog = ["saved": ["version": "1.1.0", "appId": "preview", "name": "Preview"]]
        defaults.set(catalog, forKey: "CapacitorUpdater.previewSessions")
        updater.appId = "configured"
        let liveId = UUID().uuidString
        let live = BundleInfo(id: liveId, version: "2.0.0", status: .SUCCESS, downloaded: Date(), checksum: "live")
        updater.storedBundles[liveId] = live
        let folder = try updater.getBundleDirectory(id: liveId)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        try Data("live".utf8).write(to: folder.appendingPathComponent("index.html"))
        defaults.set(liveId, forKey: "previewFallbackVersion")
        XCTAssertNotEqual(updater.currentBundleValue.getId(), liveId)
        plugin.cleanupLegacySessionIfNeeded(nativeBuildVersionChanged: false, defaults: defaults)
        XCTAssertEqual(updater.currentBundleValue.getId(), liveId)
        XCTAssertEqual(updater.appId, "live")
        XCTAssertNil(defaults.object(forKey: "CapacitorUpdater.previewSession"))
        XCTAssertNil(defaults.object(forKey: plugin.previewPreviousAppIdDefaultsKey))
        XCTAssertNil(defaults.object(forKey: "CapacitorUpdater.previewAppId"))
        XCTAssertEqual(defaults.dictionary(forKey: "CapacitorUpdater.previewSessions") as? [String: [String: String]], catalog)
        plugin.cleanupLegacySessionIfNeeded(nativeBuildVersionChanged: false, defaults: defaults)
        XCTAssertEqual(updater.appId, "live")
    }
    #endif

    #if !CAPGO_UPDATER_SHAKE_MENU
    func testStrippedGesturesKeepDisabledPublicInterface() {
        plugin.shakeMenuEnabled = true
        plugin.shakeChannelSelectorEnabled = true
        plugin.shakeMenuGesture = "threeFingerPinch"
        XCTAssertFalse(plugin.shakeMenuEnabled)
        XCTAssertFalse(plugin.shakeChannelSelectorEnabled)
        XCTAssertEqual(plugin.shakeMenuGesture, "shake")
    }
    #endif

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
        XCTAssertNil(plugin.payloads["noNeedUpdate"])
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
        XCTAssertNil(plugin.payloads["noNeedUpdate"])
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

    #if CAPGO_UPDATER_PREVIEW
    func testTriggerUpdateCheckIsUnavailableDuringAPreviewSession() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        plugin.previewSessionEnabled = true

        XCTAssertEqual(plugin.triggerBackgroundUpdateCheck(), "unavailable")
        XCTAssertEqual(updater.getLatestCalls, 0)
    }
    #endif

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

    func testSuccessfulNoOfferCompletionDiscardsOlderPendingHandoff() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        let handoff = BundleInfo(
            id: "handoff-id",
            version: "2.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "handoff"
        )
        updater.storedBundles[handoff.getId()] = handoff
        updater.downloadedBundleValue = handoff
        plugin.seedPendingVerifiedBundleHandoffForTesting(bundle: handoff, generation: 1)
        plugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        plugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        XCTAssertEqual(plugin.captureBackgroundCheckGenerationForTesting(), 2)

        plugin.simulateDownloadInProgressForTesting()
        let current = updater.getCurrentBundle()
        plugin.endBackGroundTaskWithNotif(
            msg: "No need to update",
            latestVersionName: "1.0.0",
            current: current,
            error: false,
            notifyNoNeedUpdate: true,
            admittedBackgroundCheckGeneration: 2
        )

        XCTAssertNil(plugin.pendingVerifiedBundleHandoffGenerationForTesting())
        XCTAssertNil(updater.nextBundleValue)
        XCTAssertFalse(plugin.events.contains("updateAvailable"))
        XCTAssertTrue(plugin.events.contains("noNeedUpdate"))
    }

    private func stagePendingWithConcurrentNext() throws {
        plugin = ResetReloadLifecyclePlugin()
        plugin.implementation = updater
        plugin.reloadResult = true
        let pending = pendingBundle()
        let newer = BundleInfo(id: "newer", version: "3.0.0", status: .SUCCESS, downloaded: Date(), checksum: "new")
        updater.storedBundles = [pending.getId(): pending, newer.getId(): newer]
        updater.nextBundleValue = pending
        updater.downloadedBundleValue = newer
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "next-during-reload", methodName: "next", options: ["id": newer.getId()],
            success: { _, _ in }, error: { _ in XCTFail("next failed") }
        ))
        plugin.duringReload = { [weak plugin] in plugin?.next(call) }
    }

    func testSuccessfulPendingReloadKeepsNewerNext() throws {
        try stagePendingWithConcurrentNext()
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "reload", methodName: "reload", options: [:],
            success: { _, _ in }, error: { _ in XCTFail("reload failed") }
        ))
        plugin.reload(call)
        XCTAssertEqual(updater.currentBundleValue.getId(), pendingBundle().getId())
        XCTAssertEqual(updater.nextBundleValue?.getId(), "newer")
    }

    func testSuccessfulPendingResetKeepsNewerNext() throws {
        try stagePendingWithConcurrentNext()
        XCTAssertTrue(plugin._reset(toLastSuccessful: false, usePendingBundle: true))
        XCTAssertEqual(updater.currentBundleValue.getId(), pendingBundle().getId())
        XCTAssertEqual(updater.nextBundleValue?.getId(), "newer")
    }

    private func replaceBeforeQueueCommit(noOffer: Bool) {
        plugin.setAutoUpdateModeForTesting("atBackground")
        let handoff = pendingBundle()
        updater.downloadedBundleValue = handoff
        updater.latestResponse = latest(version: handoff.getVersionName())
        plugin.beforeBackgroundQueueCommitForTesting = { [weak self] in
            guard let self else { return }
            plugin.beforeBackgroundQueueCommitForTesting = nil
            XCTAssertEqual(updater.downloadCalls, 1)
            XCTAssertNil(updater.nextBundleValue)
            plugin.simulateTimedOutDownloadInProgressForTesting()
            if noOffer {
                updater.latestResponse = latest(version: updater.currentBundleValue.getVersionName())
            }
            plugin.backgroundDownload()
            XCTAssertEqual(updater.getLatestCalls, 2)
            XCTAssertEqual(plugin.events.filter { $0 == "updateAvailable" }.count, noOffer ? 0 : 1)
        }
        plugin.backgroundDownload()
        XCTAssertNil(plugin.beforeBackgroundQueueCommitForTesting)
        XCTAssertEqual(updater.nextBundleValue?.getId(), noOffer ? nil : handoff.getId())
    }

    func testMalformedPublicTriggerRecoversTimedOutHandoffOnly() {
        let handoff = pendingBundle()
        updater.storedBundles[handoff.getId()] = handoff
        updater.downloadedBundleValue = handoff
        plugin.setAutoUpdateModeForTesting("atBackground")
        plugin.setUpdateUrlForTesting("http://invalid host with spaces")
        plugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        plugin.simulateDownloadInProgressForTesting()
        plugin.seedPendingVerifiedBundleHandoffForTesting(bundle: handoff, generation: 0)
        XCTAssertEqual(plugin.triggerBackgroundUpdateCheck(), "unavailable")
        XCTAssertEqual(plugin.pendingVerifiedBundleHandoffGenerationForTesting(), 0)
        XCTAssertNil(updater.getNextBundle())
        plugin.simulateTimedOutDownloadInProgressForTesting()
        XCTAssertEqual(plugin.triggerBackgroundUpdateCheck(), "unavailable")
        XCTAssertEqual(updater.getLatestCalls, 0)
        XCTAssertEqual(plugin.captureBackgroundCheckGenerationForTesting(), 2)
        XCTAssertEqual(updater.getNextBundle()?.getId(), handoff.getId())
        XCTAssertNil(plugin.pendingVerifiedBundleHandoffGenerationForTesting())
        XCTAssertEqual(plugin.events.filter { $0 == "updateAvailable" }.count, 1)
    }

    func testHandoffSupersededBeforeEventDelivery() {
        let bundle = pendingBundle()
        updater.downloadedBundleValue = bundle
        plugin.setAutoUpdateModeForTesting("atBackground")
        plugin.backgroundCheckNotifyAdmissionCheckpointForTesting = { [weak plugin] _, _ in
            guard let plugin else { return XCTFail("Missing plugin") }
            plugin.supersedeInFlightBackgroundCheckGenerationForTesting()
            plugin.seedRetainedUpdaterEventsForTesting([["type": "noNeedUpdate", "data": ["bundle": [:]]]])
            XCTAssertFalse(plugin.events.contains("updateAvailable"))
        }
        XCTAssertTrue(plugin.attemptQueueVerifiedHandoffBundleForTesting(bundle, admittedBackgroundCheckGeneration: 0))
        XCTAssertEqual(plugin.captureBackgroundCheckGenerationForTesting(), 1)
        XCTAssertEqual(updater.getNextBundle()?.getId(), bundle.getId())
        XCTAssertEqual(plugin.events.filter { $0 == "updateAvailable" }.count, 1)
        XCTAssertEqual(plugin.retainedUpdaterEventPayloadTypesForTesting(), ["noNeedUpdate"])
        XCTAssertFalse(plugin.attemptQueueVerifiedHandoffBundleForTesting(bundle, admittedBackgroundCheckGeneration: 1))
        XCTAssertEqual(plugin.events.filter { $0 == "updateAvailable" }.count, 1)
    }

    func testReplacementQueuesSameDownloadBeforeCommit() {
        replaceBeforeQueueCommit(noOffer: false)
        XCTAssertEqual(plugin.events.filter { $0 == "updateAvailable" }.count, 1)
    }

    func testNoOfferDiscardsDownloadBeforeCommit() {
        replaceBeforeQueueCommit(noOffer: true)
        XCTAssertFalse(plugin.events.contains("updateAvailable"))
    }

    func testSupersededDownloadNotifiesOnceAfterReplacementFails() {
        let handoff = pendingBundle()
        updater.storedBundles[handoff.getId()] = handoff
        updater.downloadedBundleValue = handoff
        plugin.setAutoUpdateModeForTesting("atBackground")
        plugin.simulateDownloadInProgressForTesting()
        plugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        plugin.recordAndNotifySupersededVerifiedBundleHandoffForTesting(handoff, admittedBackgroundCheckGeneration: 0)
        XCTAssertEqual(plugin.pendingVerifiedBundleHandoffGenerationForTesting(), 0)
        XCTAssertNil(updater.nextBundleValue)
        XCTAssertFalse(plugin.events.contains("updateAvailable"))
        XCTAssertTrue(plugin.flushPendingVerifiedBundleHandoffForOwningFailedCheckForTesting(admittedBackgroundCheckGeneration: 1))
        XCTAssertEqual(updater.nextBundleValue?.getId(), handoff.getId())
        XCTAssertEqual(plugin.events.filter { $0 == "updateAvailable" }.count, 1)
    }

    func testPendingOTAResetReportsOnlyCompletedTransitions() {
        for (isInternal, succeeds) in [(false, true), (true, true), (false, false)] {
            let resetPlugin = ResetReloadLifecyclePlugin()
            let tracker = LifecycleCapgoUpdater()
            tracker.setLogger(Logger(withTag: "UpdateLifecycleTests", options: Logger.Options(level: .silent)))
            resetPlugin.implementation = tracker
            let queued = pendingBundle()
            tracker.storedBundles[queued.getId()] = queued
            tracker.nextBundleValue = queued
            resetPlugin.reloadResult = succeeds
            resetPlugin.duringReload = {
                XCTAssertEqual(tracker.statCount("set"), 0)
                XCTAssertEqual(tracker.statCount("reset"), 0)
            }
            let result = resetPlugin.performReset(
                toLastSuccessful: false, usePendingBundle: true, isInternal: isInternal
            )
            XCTAssertEqual(result, succeeds)
            XCTAssertEqual(tracker.statCount("set"), succeeds ? 1 : 0)
            XCTAssertEqual(tracker.statCount("reset"), succeeds && !isInternal ? 1 : 0)
        }
    }

    func testResetToPendingQueuedSuccessBundleMarksPendingForRevert() {
        let resetPlugin = ResetReloadLifecyclePlugin()
        let resetUpdater = LifecycleCapgoUpdater()
        resetUpdater.setLogger(Logger(withTag: "UpdateLifecycleTests", options: Logger.Options(level: .silent)))
        resetPlugin.implementation = resetUpdater
        resetPlugin.reloadResult = true
        let queued = BundleInfo(
            id: "queued-success",
            version: "2.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "queued"
        )
        resetUpdater.storedBundles[queued.getId()] = queued
        resetUpdater.nextBundleValue = queued

        XCTAssertTrue(resetPlugin._reset(toLastSuccessful: false, usePendingBundle: true))
        XCTAssertEqual(resetUpdater.getCurrentBundle().getStatus(), BundleStatus.PENDING.storedValue)
        resetPlugin.checkRevert()
        XCTAssertTrue(resetPlugin.events.contains("updateFailed"))
        XCTAssertEqual(resetUpdater.setErrorCalls, 1)
    }

    func testResetToPendingQueuedSuccessBundleRestoresStatusWhenReloadFails() {
        let resetPlugin = ResetReloadLifecyclePlugin()
        let resetUpdater = LifecycleCapgoUpdater()
        resetUpdater.setLogger(Logger(withTag: "UpdateLifecycleTests", options: Logger.Options(level: .silent)))
        resetPlugin.implementation = resetUpdater
        resetPlugin.reloadResult = false
        let live = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "live")
        resetUpdater.currentBundleValue = live
        let queued = BundleInfo(
            id: "queued-success",
            version: "2.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "queued"
        )
        resetUpdater.storedBundles[queued.getId()] = queued
        resetUpdater.nextBundleValue = queued

        XCTAssertFalse(resetPlugin._reset(toLastSuccessful: false, usePendingBundle: true))
        XCTAssertEqual(resetUpdater.getBundleInfo(id: queued.getId()).getStatus(), BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(resetUpdater.getCurrentBundle().getId(), live.getId())
    }

    func testHandoffQueueClearsRetainedNoNeedUpdateWhenOlderGenerationQueues() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        let handoff = BundleInfo(
            id: "handoff-id",
            version: "2.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: "handoff"
        )
        updater.storedBundles[handoff.getId()] = handoff
        updater.downloadedBundleValue = handoff

        let olderGeneration = plugin.captureBackgroundCheckGenerationForTesting()
        plugin.supersedeInFlightBackgroundCheckGenerationForTesting()
        plugin.seedRetainedUpdaterEventsForTesting([
            ["type": "noNeedUpdate", "data": ["bundle": [:]]],
            ["type": "appReady", "data": ["status": "ok"]]
        ])
        plugin.notifyListeners(
            "noNeedUpdate",
            data: ["bundle": updater.getCurrentBundle().toJSON()],
            retainUntilConsumed: true
        )

        XCTAssertTrue(
            plugin.attemptQueueVerifiedHandoffBundleForTesting(
                handoff,
                admittedBackgroundCheckGeneration: olderGeneration
            )
        )
        XCTAssertEqual(updater.nextBundleValue?.getId(), handoff.getId())
        XCTAssertFalse(plugin.retainedUpdaterEventPayloadTypesForTesting().contains("noNeedUpdate"))
        XCTAssertEqual(plugin.retainedUpdaterEventPayloadTypesForTesting(), ["appReady"])
        XCTAssertEqual(plugin.events.filter { $0 == "updateAvailable" }.count, 1)
    }
}
