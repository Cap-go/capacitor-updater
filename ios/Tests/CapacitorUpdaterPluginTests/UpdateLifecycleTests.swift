import XCTest
@testable import CapacitorUpdaterPlugin
import Capacitor
import UIKit

private final class LifecycleCapgoUpdater: CapgoUpdater {
    var currentBundleValue = BundleInfo(id: "current-id", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "abc")
    var nextBundleValue: BundleInfo?
    var fallbackBundleValue = BundleInfo(
        id: BundleInfo.ID_BUILTIN,
        version: "builtin",
        status: .SUCCESS,
        downloaded: BundleInfo.DOWNLOADED_BUILTIN,
        checksum: "builtin"
    )
    var downloadedBundleValue: BundleInfo?
    var downloadError: Error?
    var onDownloadTransfer: (() -> Void)?
    var latestResponse = AppVersion()
    var getLatestCalls = 0
    var downloadCalls = 0
    var setErrorCalls = 0
    var resetStatsBackoffCalls = 0
    var storedBundlesByVersion: [String: [BundleInfo]] = [:]
    var onDiskBundleIds: Set<String> = []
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

    var returnUnknownForEmptyNextBundle = false

    override func getNextBundle() -> BundleInfo? {
        if let nextBundleValue {
            return knownBundle(id: nextBundleValue.getId()) ?? nextBundleValue
        }
        if returnUnknownForEmptyNextBundle {
            return BundleInfo(
                id: BundleInfo.VERSION_UNKNOWN,
                version: BundleInfo.VERSION_UNKNOWN,
                status: .PENDING,
                downloaded: Date(),
                checksum: ""
            )
        }
        return nil
    }

    override func getFallbackBundle() -> BundleInfo {
        fallbackBundleValue
    }

    var setBundleCalls: [String] = []
    var bundlesById: [String: BundleInfo] = [:]
    var savedBundleInfoCalls: [(id: String, status: String?)] = []
    var deletedIds: [String] = []
    var restoreResetStateCalls = 0

    private func knownBundle(id: String) -> BundleInfo? {
        if id == BundleInfo.ID_BUILTIN {
            return BundleInfo(
                id: BundleInfo.ID_BUILTIN,
                version: "builtin",
                status: .SUCCESS,
                downloaded: BundleInfo.DOWNLOADED_BUILTIN,
                checksum: "builtin"
            )
        }
        if let known = bundlesById[id] {
            return known
        }
        if currentBundleValue.getId() == id {
            return currentBundleValue
        }
        if let nextBundleValue, nextBundleValue.getId() == id {
            return nextBundleValue
        }
        if let downloadedBundleValue, downloadedBundleValue.getId() == id {
            return downloadedBundleValue
        }
        if fallbackBundleValue.getId() == id {
            return fallbackBundleValue
        }
        return nil
    }

    override func canSet(bundle: BundleInfo) -> Bool {
        bundle.isBuiltin() || knownBundle(id: bundle.getId()) != nil
    }

    override func bundleExists(id: String) -> Bool {
        knownBundle(id: id) != nil
    }

    var onList: (() -> Void)?

    override func list(raw _: Bool = false) -> [BundleInfo] {
        onList?()
        var bundles = bundlesById
        if !currentBundleValue.isBuiltin() && bundles[currentBundleValue.getId()] == nil {
            bundles[currentBundleValue.getId()] = currentBundleValue
        }
        if let nextBundleValue, !nextBundleValue.isBuiltin() && bundles[nextBundleValue.getId()] == nil {
            bundles[nextBundleValue.getId()] = nextBundleValue
        }
        if let downloadedBundleValue, !downloadedBundleValue.isBuiltin() && bundles[downloadedBundleValue.getId()] == nil {
            bundles[downloadedBundleValue.getId()] = downloadedBundleValue
        }
        return Array(bundles.values)
    }

    override func stagePendingReload(bundle: BundleInfo) -> Bool {
        guard !bundle.isBuiltin(), bundleExists(id: bundle.getId()) else {
            return false
        }
        currentBundleValue = bundle
        return true
    }

    override func restoreCurrentBundle(_ bundle: BundleInfo) {
        currentBundleValue = bundle
    }

    override func finalizePendingReload(bundle: BundleInfo, previousBundleName _: String) {
        guard !bundle.isBuiltin() else {
            return
        }
        let staged = bundle.setStatus(status: BundleStatus.PENDING.storedValue)
        bundlesById[bundle.getId()] = staged
        currentBundleValue = staged
    }

    override func isBundleOnDisk(id: String) -> Bool {
        onDiskBundleIds.contains(id) || bundlesById[id] != nil
    }

    override func setNextBundle(next: String?) -> Bool {
        if let next {
            if let known = knownBundle(id: next) {
                let target: BundleInfo
                if known.isBuiltin() {
                    target = known
                    nextBundleValue = known
                } else {
                    let pending = known.setStatus(status: BundleStatus.PENDING.storedValue)
                    bundlesById[next] = pending
                    if currentBundleValue.getId() == next {
                        currentBundleValue = pending
                    }
                    nextBundleValue = pending
                    target = pending
                }
                self.sendStats(action: "set_next", versionName: target.getVersionName(), oldVersionName: currentBundleValue.getVersionName())
                self.notifyListeners("setNext", ["bundle": target.toJSON()])
            } else {
                return false
            }
        } else {
            nextBundleValue = nil
        }
        return true
    }

    override func preserveNextBundleId(_ nextId: String?) {
        if let nextId, !nextId.isEmpty {
            nextBundleValue = knownBundle(id: nextId)
        } else {
            nextBundleValue = nil
        }
    }

    override func restoreNextBundleSnapshotOutcome(previousNextBundleId: String?) -> (changed: Bool, notifiedBundle: BundleInfo?) {
        let restored = previousNextBundleId.flatMap { knownBundle(id: $0) }.flatMap { bundle in
            bundle.isErrorStatus() || isVersionBelowBuiltin(bundle.getVersionName()) ? nil : bundle
        }
        let changed = nextBundleValue?.getId() != restored?.getId()
        nextBundleValue = restored
        return (changed, changed ? restored : nil)
    }

    override func set(bundle: BundleInfo) -> Bool {
        setBundleCalls.append(bundle.getId())
        if bundle.isBuiltin() {
            currentBundleValue = bundle
            return true
        }
        let staged = bundle.setStatus(status: BundleStatus.PENDING.storedValue)
        bundlesById[bundle.getId()] = staged
        currentBundleValue = staged
        return true
    }

    override func set(id: String) -> Bool {
        if let bundle = knownBundle(id: id) {
            return set(bundle: bundle)
        }
        return false
    }

    override func getCurrentBundleId() -> String {
        currentBundleValue.getId()
    }

    override func prepareResetStateForTransition() {
        currentBundleValue = BundleInfo(
            id: BundleInfo.ID_BUILTIN,
            version: "builtin",
            status: .SUCCESS,
            downloaded: BundleInfo.DOWNLOADED_BUILTIN,
            checksum: "builtin"
        )
        fallbackBundleValue = currentBundleValue
        nextBundleValue = nil
    }

    override func finalizeResetTransition(previousBundleName _: String, isInternal _: Bool) {
        // No-op in lifecycle test double.
    }

    override func captureResetState() -> ResetState {
        if bundlesById[currentBundleValue.getId()] == nil && !currentBundleValue.isBuiltin() {
            bundlesById[currentBundleValue.getId()] = currentBundleValue
        }
        if let nextBundleValue, bundlesById[nextBundleValue.getId()] == nil && !nextBundleValue.isBuiltin() {
            bundlesById[nextBundleValue.getId()] = nextBundleValue
        }
        return ResetState(
            currentBundlePath: currentBundleValue.getId(),
            fallbackBundleId: fallbackBundleValue.getId(),
            nextBundleId: nextBundleValue?.getId()
        )
    }

    override func restoreResetState(_ state: ResetState) {
        restoreResetStateCalls += 1
        if let restoredCurrent = knownBundle(id: state.currentBundlePath) {
            currentBundleValue = restoredCurrent
        }
        if let restoredFallback = knownBundle(id: state.fallbackBundleId) {
            fallbackBundleValue = restoredFallback
        }
        if let nextId = state.nextBundleId {
            nextBundleValue = knownBundle(id: nextId)
        } else {
            nextBundleValue = nil
        }
    }

    override func getBundleInfo(id: String?) -> BundleInfo {
        if let id, let known = knownBundle(id: id) {
            return known
        }
        return currentBundleValue
    }

    override func getBundleInfoByVersionName(version: String) -> BundleInfo? {
        storedBundlesByVersion[version]?.first
    }

    override func getBundleInfosByVersionName(version: String) -> [BundleInfo] {
        storedBundlesByVersion[version] ?? []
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

    #if CAPGO_UPDATER_PREVIEW
    var usePreviewFallbackId = false
    var previewFallbackId: String?

    override func setPreviewFallbackBundle(fallback: String?) -> Bool {
        guard usePreviewFallbackId else { return super.setPreviewFallbackBundle(fallback: fallback) }
        previewFallbackId = fallback
        return true
    }

    override func getPreviewFallbackBundle() -> BundleInfo? {
        guard usePreviewFallbackId else { return super.getPreviewFallbackBundle() }
        return previewFallbackId.map { getBundleInfo(id: $0) }
    }
    #endif

    var receivedManifestFiles: [String] = []

    override func downloadManifest(
        manifest: [ManifestEntry], version: String, sessionKey: String, link: String? = nil, comment: String? = nil
    ) throws -> BundleInfo {
        guard let downloadedBundleValue else {
            return try super.downloadManifest(
                manifest: manifest, version: version, sessionKey: sessionKey, link: link, comment: comment
            )
        }
        receivedManifestFiles = manifest.compactMap { $0.file_name }
        return downloadedBundleValue
    }

    var rawDataTaskResponseData: Data?
    var simulateChannelCommit = false
    var onChannelBeforeCommit: ((String) -> Void)?

    override func startRawDataTask(_ request: URLRequest, completion: @escaping (Data?, URLResponse?, Error?) -> Void) -> URLSessionDataTask {
        let task = URLSession(configuration: .ephemeral).dataTask(with: request) { _, _, _ in
            // Dummy unresumed task for stubbed preview payload responses.
        }
        if let rawDataTaskResponseData, let url = request.url {
            let response = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)
            completion(rawDataTaskResponseData, response, nil)
        } else {
            completion(nil, nil, NSError(domain: "UpdateLifecycleTests", code: 2))
        }
        return task
    }

    override func setChannel(
        channel: String,
        defaultChannelKey: String,
        defaultChannelFromSetChannelKey: String,
        allowSetDefaultChannel: Bool,
        configDefaultChannel: String = "",
        requestAppId: (() -> String?)? = nil,
        persist: ((String?, String) -> Bool)? = nil
    ) -> SetChannel {
        guard simulateChannelCommit else {
            return super.setChannel(
                channel: channel,
                defaultChannelKey: defaultChannelKey,
                defaultChannelFromSetChannelKey: defaultChannelFromSetChannelKey,
                allowSetDefaultChannel: allowSetDefaultChannel,
                configDefaultChannel: configDefaultChannel,
                requestAppId: requestAppId,
                persist: persist
            )
        }
        onChannelBeforeCommit?(channel)
        let response = SetChannel()
        response.status = "ok"
        if persist?(channel, configDefaultChannel) == false {
            response.status = ""
            response.error = "persistence_failed"
        }
        return response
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
        onDownloadTransfer?()
        if let downloadError {
            throw downloadError
        }
        guard let downloadedBundleValue else {
            throw NSError(domain: "UpdateLifecycleTests", code: 1)
        }
        return downloadedBundleValue
    }

    override func resetStatsBackoff() {
        resetStatsBackoffCalls += 1
        super.resetStatsBackoff()
    }

    override func setError(bundle: BundleInfo) {
        setErrorCalls += 1
        let errored = bundle.setStatus(status: BundleStatus.ERROR.storedValue)
        bundlesById[bundle.getId()] = errored
        if currentBundleValue.getId() == bundle.getId() {
            currentBundleValue = errored
        }
    }

    override func saveBundleInfo(id: String, bundle: BundleInfo?) -> Bool {
        savedBundleInfoCalls.append((id: id, status: bundle?.getStatus()))
        if let bundle {
            bundlesById[id] = bundle
            if currentBundleValue.getId() == id {
                currentBundleValue = bundle
            }
        } else {
            bundlesById.removeValue(forKey: id)
        }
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
    var snapshotURL: URL?
    var stateURL: URL?
    var overridesChannelFiles = false
    override func defaultChannelPreviewSnapshotFile() -> URL? {
        overridesChannelFiles ? snapshotURL : super.defaultChannelPreviewSnapshotFile()
    }
    override func defaultChannelStateFile() -> URL? {
        overridesChannelFiles ? stateURL : super.defaultChannelStateFile()
    }

    private(set) var events: [String] = []
    private(set) var payloads: [String: [String: Any]] = [:]
    private(set) var readyMessages: [String] = []
    // Matches the real plugin without a bridge: reloads fail unless a test opts in.
    var reloadResult = false
    var onReload: ((Int) -> Bool)?
    var reloadCalls = 0
    var allowResetTransitionForTesting = false
    var usePlatformBackgroundTaskHooks = false
    var afterBeginDownloadBackgroundTask: (() -> Void)?
    var deferBackgroundWork = false
    private(set) var deferredBackgroundWork: [() -> Void] = []
    var nextPlatformBackgroundTaskId = 100
    private(set) var startedPlatformBackgroundTaskIds: [UIBackgroundTaskIdentifier] = []
    private(set) var endedPlatformBackgroundTaskIds: [UIBackgroundTaskIdentifier] = []

    override func canPerformResetTransition() -> Bool {
        allowResetTransitionForTesting || super.canPerformResetTransition()
    }

    override func reloadCurrentBundle() -> Bool {
        reloadCalls += 1
        if let onReload {
            return onReload(reloadCalls)
        }
        return reloadResult
    }

    override func reloadWithoutWaitingForAppReady() -> Bool {
        reloadCurrentBundle()
    }

    /// Records per-event notifications; the forwarded `updaterEvent` copy is not a second event.
    override func notifyListeners(_ eventName: String, data: [String: Any]?, retainUntilConsumed retain: Bool) {
        guard eventName != CapacitorUpdaterPlugin.updaterEvent else { return }
        events.append(eventName)
        if let payload = data {
            payloads[eventName] = payload
        }
    }

    override func beginPlatformBackgroundTask(
        withName _: String,
        expirationHandler _: @escaping () -> Void
    ) -> UIBackgroundTaskIdentifier {
        let taskId = UIBackgroundTaskIdentifier(rawValue: nextPlatformBackgroundTaskId)
        nextPlatformBackgroundTaskId += 1
        startedPlatformBackgroundTaskIds.append(taskId)
        return taskId
    }

    override func endPlatformBackgroundTask(_ taskID: UIBackgroundTaskIdentifier) {
        endedPlatformBackgroundTaskIds.append(taskID)
    }

    override func endBackGroundTask() {
        if usePlatformBackgroundTaskHooks {
            super.endBackGroundTask()
        }
    }

    override func beginDownloadBackgroundTask() {
        if usePlatformBackgroundTaskHooks {
            super.beginDownloadBackgroundTask()
        }
        afterBeginDownloadBackgroundTask?()
    }

    func takeNextDeferredBackgroundWork() -> (() -> Void)? {
        guard !deferredBackgroundWork.isEmpty else {
            return nil
        }
        return deferredBackgroundWork.removeFirst()
    }

    func clearDeferredBackgroundWork() {
        deferredBackgroundWork.removeAll()
    }

    override func runBackgroundDownloadWork(_ work: @escaping () -> Void) {
        if deferBackgroundWork {
            deferredBackgroundWork.append(work)
        } else {
            work()
        }
    }

    override func runGetLatestWork(_ work: @escaping () -> Void) {
        work()
    }

    var onReady: (() -> Void)?
    var onSplashscreen: ((_ visible: Bool) -> Void)?

    override func sendReadyToJs(current: BundleInfo, msg: String) {
        readyMessages.append(msg)
        onReady?()
    }

    override func performShowSplashscreen() {
        onSplashscreen?(true)
        super.performShowSplashscreen()
    }

    override func performHideSplashscreen() {
        onSplashscreen?(false)
        super.performHideSplashscreen()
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
        updater.notifyListeners = { [weak plugin] eventName, data in
            plugin?.notifyListenersOnMainForTesting(eventName, data: data, retainUntilConsumed: false)
        }
        plugin.setUpdateUrlForTesting(updateUrl.absoluteString)
        plugin.setDelayUpdateUtilsForTesting(
            DelayUpdateUtils(currentVersionNative: try CapgoSemanticVersion("1.0.0"), logger: Logger.quietForTests("UpdateLifecycleTests"))
        )
        UserDefaults.standard.removeObject(forKey: delayPreferencesKey)
        UserDefaults.standard.removeObject(forKey: delayConditionModeKey)
        resetRetryState()
    }

    override func tearDown() {
        plugin.clearDeferredBackgroundWork()
        plugin.onReload = nil
        updater.onDownloadTransfer = nil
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
        updater.clearFailedActivation()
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
                    XCTAssertTrue(error?.message.contains("missing a root index.html") == true)
                    finished.fulfill()
                }
            ))
            plugin.download(call)
            wait(for: [finished], timeout: 5)
            XCTAssertEqual(updater.receivedManifestFiles, [file])
            XCTAssertEqual(plugin.events.contains("updateAvailable"), file == "index.html")
        }
    }

    func testEmptyManifestCannotCreateAnEmptyBundle() {
        for url in [nil, updateUrl.absoluteString] {
            XCTAssertThrowsError(try plugin.downloadBundle(
                urlString: url, version: "2.0.0", sessionKey: "", checksum: "", manifestEntries: []
            )) { error in
                XCTAssertEqual(error.localizedDescription, "Manifest cannot be empty")
            }
        }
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
        plugin.overridesChannelFiles = true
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
        plugin.overridesChannelFiles = true
        updater.usePreviewFallbackId = true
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
    #endif

    #if !CAPGO_UPDATER_PREVIEW
    func testExplicitChannelChangeSupersedesPendingSnapshot() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(suite)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let snapshot = root.appendingPathComponent("snapshot")
        let state = root.appendingPathComponent("state")
        plugin.overridesChannelFiles = true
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
        updater.bundlesById[queued.getId()] = queued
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
        plugin.overridesChannelFiles = true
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
        updater.bundlesById[liveId] = live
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
        updater.previewSession = true
        plugin.previewSessionEnabled = true
        XCTAssertFalse(updater.previewSession)
        XCTAssertFalse(plugin.previewSessionEnabled)
        XCTAssertNil(updater.getPreviewFallbackBundle())
        XCTAssertFalse(updater.setPreviewFallbackBundle(fallback: "saved"))
    }
    #endif

    #if !CAPGO_UPDATER_SHAKE_MENU
    private final class GestureLogger: Logger {
        var warnings: [String] = []
        override func warn(_ message: String) {
            warnings.append(message)
        }
    }

    private func readGestureStatus(_ logger: GestureLogger) throws -> (enabled: Bool?, gesture: String?) {
        let warningCount = logger.warnings.count
        var enabled: Bool?
        var gesture: String?
        plugin.isShakeMenuEnabled(try XCTUnwrap(CAPPluginCall(
            callbackId: "status", options: [:],
            success: { result, _ in
                enabled = result?.data?["enabled"] as? Bool
                gesture = result?.data?["gesture"] as? String
            },
            error: { _ in XCTFail("Unexpected status rejection") }
        )))
        XCTAssertEqual(logger.warnings.count, warningCount + 1)
        return (enabled, gesture)
    }

    func testStrippedGesturesKeepDisabledPublicInterface() throws {
        let logger = GestureLogger(withTag: "Gestures")
        plugin.logger = logger
        for (name, setter) in [("setShakeMenu", plugin.setShakeMenu), ("setShakeChannelSelector", plugin.setShakeChannelSelector)] {
            XCTAssertTrue(plugin.pluginMethods.contains { $0.name == name })
            for enabled in [true, false] {
                let warningCount = logger.warnings.count
                var resolved = false
                setter(try XCTUnwrap(CAPPluginCall(
                    callbackId: name, options: ["enabled": enabled],
                    success: { _, _ in resolved = true },
                    error: { _ in XCTFail("Unexpected rejection from \(name)") }
                )))
                XCTAssertTrue(resolved)
                XCTAssertEqual(logger.warnings.count, warningCount + 1)
                XCTAssertFalse(plugin.shakeMenuEnabled)
                XCTAssertFalse(plugin.shakeChannelSelectorEnabled)
            }
            var rejection: String?
            setter(try XCTUnwrap(CAPPluginCall(
                callbackId: name, options: [:],
                success: { _, _ in XCTFail("Expected missing enabled to reject") },
                error: { rejection = $0?.message }
            )))
            XCTAssertEqual(rejection, "\(name) called without enabled parameter")
        }
        let (enabled, gesture) = try readGestureStatus(logger)
        XCTAssertEqual(enabled, false)
        XCTAssertEqual(gesture, "shake")

        plugin.shakeMenuEnabled = true
        plugin.shakeChannelSelectorEnabled = true
        plugin.shakeMenuGesture = "threeFingerPinch"
        XCTAssertFalse(plugin.shakeMenuEnabled)
        XCTAssertFalse(plugin.shakeChannelSelectorEnabled)
        XCTAssertEqual(plugin.shakeMenuGesture, "shake")

        let descriptor = InstanceDescriptor()
        descriptor.pluginConfigurations = [plugin.jsName: ["shakeMenuGesture": "threeFingerPinch"]]
        plugin.configureShakeMenu(InstanceConfiguration(with: descriptor, isDebug: true).getPluginConfig(plugin.jsName))
        let configured = try readGestureStatus(logger)
        XCTAssertEqual(configured.enabled, false)
        XCTAssertEqual(configured.gesture, "threeFingerPinch")
        for warning in logger.warnings {
            XCTAssertTrue(warning.contains("excluded at cap sync"))
            XCTAssertTrue(warning.contains("keepShakeMenu"))
        }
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

    func testReturningToTheForegroundResetsTheStatsBackoff() {
        plugin.appMovedToBackground()
        let before = updater.resetStatsBackoffCalls
        plugin.appMovedToForeground()
        XCTAssertEqual(updater.resetStatsBackoffCalls, before + 1)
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

    // MARK: - Splashscreen timeout

    /// Drives the real lifecycle callbacks on a virtual clock and checks the splashscreen after every event.
    private final class SplashDriver {
        let plugin: LifecyclePlugin
        let updater: LifecycleCapgoUpdater
        let limit: TimeInterval = 5
        private(set) var now: TimeInterval = 1000
        private(set) var inForeground = true
        /// Foreground seconds of the open cycle, nil when no splashscreen is up.
        private(set) var visibleFor: TimeInterval?
        private(set) var expiries = 0
        private(set) var hides = 0
        private(set) var shows = 0
        private(set) var lateReloads = 0
        private var expiriesAtStart: [Int] = []
        private var waitsForAppReady = false
        private var version = 1

        init(plugin: LifecyclePlugin, updater: LifecycleCapgoUpdater, mode: String) {
            self.plugin = plugin
            self.updater = updater
            plugin.setAutoUpdateModeForTesting(mode)
            plugin.setWasRecentlyInstalledOrUpdatedForTesting(true)
            plugin.configureAutoSplashscreenForTesting(enabled: true, timeoutMs: Int(limit * 1000))
            plugin.deferBackgroundWork = true
            plugin.reloadResult = true
            plugin.splashscreenUptime = { [weak self] in self?.now ?? 0 }
            plugin.onSplashscreen = { [weak self] visible in
                guard let self else { return }
                if visible {
                    self.shows += 1
                    self.visibleFor = self.visibleFor ?? 0
                } else {
                    self.hides += 1
                    self.visibleFor = nil
                }
            }
            plugin.onReady = { [weak self] in self?.waitsForAppReady = true }
        }

        deinit {
            // SwiftLint required_deinit; no owned resources to release.
        }

        var downloads: Int { expiriesAtStart.count }

        private func noteStartedDownload() {
            while expiriesAtStart.count < plugin.deferredBackgroundWork.count { expiriesAtStart.append(expiries) }
        }

        func foreground() {
            guard !inForeground || now == 1000 else { return }
            inForeground = true
            plugin.appMovedToForeground()
            if plugin.hasSplashscreenTimeoutScheduledForTesting(), visibleFor == nil { visibleFor = 0 }
            noteStartedDownload()
        }

        func background() {
            guard inForeground else { return }
            inForeground = false
            let overdue = (visibleFor ?? 0) >= limit
            let before = hides
            if overdue { expiries += 1 }
            plugin.appMovedToBackground()
            if overdue { XCTAssertEqual(hides, before + 1, "an overdue splashscreen hides once, right away") }
        }

        /// `stalled`: the main thread is busy, so a due timer does not run.
        func advance(_ seconds: TimeInterval, stalled: Bool = false) {
            guard inForeground, let visible = visibleFor else { return now += seconds }
            if stalled || visible + seconds < limit {
                now += seconds
                visibleFor = visible + seconds
                return
            }
            XCTAssertTrue(plugin.hasSplashscreenTimeoutScheduledForTesting(), "visible for \(limit) s without a timeout")
            now += limit - visible
            expiries += 1
            plugin.fireSplashscreenTimeoutForTesting()
            XCTAssertNil(visibleFor, "hidden at the limit")
            now += seconds - (limit - visible)
        }

        func finishDownload() {
            guard let work = plugin.takeNextDeferredBackgroundWork() else { return }
            let expired = expiriesAtStart.removeFirst() != expiries
            version += 1
            let latest = AppVersion()
            latest.version = "\(version).0.0"
            latest.url = "https://example.com/update.zip"
            latest.checksum = "abc"
            updater.latestResponse = latest
            updater.downloadedBundleValue = BundleInfo(
                id: "bundle-\(version)", version: latest.version, status: .PENDING, downloaded: Date(), checksum: "abc"
            )
            let reloads = plugin.reloadCalls
            work()
            // Not a late reload: the deferred install of a spent atInstall, which must run in the background.
            if plugin.readyMessages.last == "update downloaded and installed in background" {
                XCTAssertFalse(inForeground)
            } else if expired {
                lateReloads += plugin.reloadCalls - reloads
            }
        }

        func notifyAppReady() {
            guard waitsForAppReady else { return }
            waitsForAppReady = false
            plugin.triggerHideSplashscreenForTesting()
        }

        func checkBudget(_ context: String) {
            guard let visibleFor else { return }
            XCTAssertLessThan(visibleFor, limit, context)
            guard let left = plugin.splashscreenTimeoutRemainingForTesting else { return XCTFail("no timeout: \(context)") }
            XCTAssertEqual(plugin.hasSplashscreenTimeoutScheduledForTesting(), inForeground, context)
            // `left` is updated when the timer stops; while it runs it is the budget it was started with.
            if !inForeground { XCTAssertEqual(left, limit - visibleFor, accuracy: 0.0001, context) }
        }
    }

    func testOverdueSplashTimeoutExpiresWhenMovingToBackground() {
        let driver = SplashDriver(plugin: plugin, updater: updater, mode: "onLaunch")
        driver.foreground()
        XCTAssertEqual(driver.downloads, 1)

        driver.advance(5.1, stalled: true)
        driver.background()
        driver.foreground()
        driver.finishDownload()

        XCTAssertEqual(plugin.reloadCalls, 0, "the download outlived its splashscreen")
        XCTAssertEqual(updater.nextBundleValue?.getId(), "bundle-2")
        XCTAssertEqual(driver.hides, 1)
    }

    func testRepeatedBackgroundTripsShareOneSplashTimeout() {
        let driver = SplashDriver(plugin: plugin, updater: updater, mode: "always")
        driver.foreground()
        for _ in 0..<2 {
            driver.advance(2)
            driver.background()
            driver.advance(60)
            driver.foreground()
        }
        XCTAssertEqual(driver.shows, 2)
        XCTAssertEqual(plugin.splashscreenTimeoutRemainingForTesting ?? 0, 1, accuracy: 0.0001)

        driver.advance(1)
        driver.finishDownload()

        XCTAssertEqual(driver.expiries, 1)
        XCTAssertEqual(plugin.reloadCalls, 0)
    }

    func testSplashscreenShownAfterAHideGetsAFullTimeout() {
        let driver = SplashDriver(plugin: plugin, updater: updater, mode: "always")
        driver.foreground()
        driver.advance(3)
        driver.finishDownload()
        driver.notifyAppReady()
        XCTAssertEqual(plugin.reloadCalls, 1)

        driver.background()

        XCTAssertEqual(plugin.splashscreenTimeoutRemainingForTesting ?? 0, 5, accuracy: 0.0001)
    }

    /// Never visible for longer than the limit in the foreground, always hidden in the end, no reload from an expired download.
    func testSplashscreenInvariantsHoldForRandomEventSequences() {
        for seed in 0..<300 {
            let mode = ["always", "onLaunch", "atInstall"][seed % 3]
            plugin = LifecyclePlugin()
            updater = LifecycleCapgoUpdater()
            updater.setLogger(Logger.quietForTests("UpdateLifecycleTests"))
            plugin.implementation = updater
            plugin.setUpdateUrlForTesting(updateUrl.absoluteString)
            if let version = try? CapgoSemanticVersion("1.0.0") {
                plugin.setDelayUpdateUtilsForTesting(
                    DelayUpdateUtils(currentVersionNative: version, logger: Logger.quietForTests("UpdateLifecycleTests"))
                )
            }
            let driver = SplashDriver(plugin: plugin, updater: updater, mode: mode)
            var state = UInt64(seed + 1)
            func random(_ bound: UInt64) -> UInt64 {
                state = state &* 6364136223846793005 &+ 1442695040888963407
                return (state >> 33) % bound
            }
            driver.foreground()
            for step in 0..<40 {
                switch random(8) {
                case 0, 1: driver.background()
                case 2, 3: driver.foreground()
                case 4: driver.finishDownload()
                case 5: driver.notifyAppReady()
                case 6:
                    // A busy main thread, then the background callback ahead of the late timer.
                    driver.advance(Double(random(70)) / 10, stalled: true)
                    driver.background()
                default: driver.advance(Double(random(30)) / 10)
                }
                driver.checkBudget("seed \(seed) \(mode) step \(step)")
            }
            driver.foreground()
            driver.advance(driver.limit)
            XCTAssertNil(driver.visibleFor, "seed \(seed) \(mode): hidden in the end")
            XCTAssertEqual(driver.lateReloads, 0, "seed \(seed) \(mode)")
            plugin.clearDeferredBackgroundWork()
        }
    }

    // After its first-use direct update, atInstall is documented to behave as atBackground.
    func testSpentAtInstallInstallsRightAwayWhileInBackground() {
        plugin.setAutoUpdateModeForTesting("atInstall")
        plugin.setWasRecentlyInstalledOrUpdatedForTesting(false)
        updater.latestResponse = latest(version: "2.0.0")
        updater.downloadedBundleValue = pendingBundle()
        plugin.reloadResult = true
        plugin.appMovedToBackground()

        plugin.runPeriodicUpdateCheck(url: updateUrl)

        XCTAssertEqual(updater.currentBundleValue.getId(), "bundle-2")
        XCTAssertNil(updater.nextBundleValue)
        XCTAssertEqual(plugin.readyMessages.last, "update downloaded and installed in background")
    }

    func testSpentAtInstallNeverReloadsInForeground() {
        plugin.setAutoUpdateModeForTesting("atInstall")
        plugin.setWasRecentlyInstalledOrUpdatedForTesting(false)
        updater.latestResponse = latest(version: "2.0.0")
        updater.downloadedBundleValue = pendingBundle()
        plugin.reloadResult = true
        plugin.appMovedToBackground()
        plugin.appMovedToForeground()

        plugin.runPeriodicUpdateCheck(url: updateUrl)

        XCTAssertFalse(plugin.installNextIfInBackground())
        XCTAssertEqual(updater.setBundleCalls, [])
        XCTAssertEqual(updater.nextBundleValue?.getId(), "bundle-2")
    }

    func testUnspentAtInstallDoesNotInstallTheQueueInBackground() {
        plugin.setAutoUpdateModeForTesting("atInstall")
        plugin.setWasRecentlyInstalledOrUpdatedForTesting(true)
        plugin.reloadResult = true
        plugin.appMovedToBackground()
        updater.nextBundleValue = pendingBundle()

        XCTAssertFalse(plugin.installNextIfInBackground())
        XCTAssertEqual(updater.setBundleCalls, [])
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

    private static let pathSeparator = String(UnicodeScalar(UInt8(47)))

    private static func makeTestUrl(
        scheme: String = "https",
        host: String = "example.com",
        pathSegments: [String] = []
    ) -> URL {
        var components = URLComponents()
        components.scheme = scheme
        components.host = host
        if !pathSegments.isEmpty {
            components.path = pathSeparator + pathSegments.joined(separator: pathSeparator)
        }
        guard let url = components.url else {
            preconditionFailure("Invalid test URL components")
        }
        return url
    }

    private func testZipUrlString() -> String {
        Self.makeTestUrl(pathSegments: ["update.zip"]).absoluteString
    }

    func testEmptyManifestIsRejectedInDownloadBundleAndIgnoredInBackgroundDownloadWithZipUrl() {
        XCTAssertThrowsError(
            try plugin.downloadBundleForTesting(
                urlString: testZipUrlString(),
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
        plugin.allowResetTransitionForTesting = true
        plugin.reloadResult = false
        plugin.setAutoDeleteFailedForTesting(true)
        updater.currentBundleValue = pendingBundle()

        plugin.checkRevert()

        XCTAssertGreaterThanOrEqual(plugin.reloadCalls, 1)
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
        XCTAssertEqual(lookupComponents.path, Self.pathSeparator + "lookup")
        XCTAssertEqual(lookupComponents.queryItems?.first(where: { $0.name == "bundleId" })?.value, "com.example.app&bad=1")
        XCTAssertEqual(lookupComponents.queryItems?.first(where: { $0.name == "country" })?.value, "US & GB")

        let appStoreUrl = try XCTUnwrap(plugin.makeAppStoreAppURLForTesting(appId: "123/456"))
        let appStoreComponents = try XCTUnwrap(URLComponents(url: appStoreUrl, resolvingAgainstBaseURL: false))
        XCTAssertEqual(appStoreComponents.scheme, "https")
        XCTAssertEqual(appStoreComponents.host, "apps.apple.com")
        XCTAssertEqual(
            appStoreComponents.percentEncodedPath,
            Self.pathSeparator + ["app", "id123%2F456"].joined(separator: Self.pathSeparator)
        )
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

    func testEndBackGroundTaskWithNotifClearsActiveVersionName() {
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

    func testBackgroundDownloadTimeoutReclaimClearsActiveVersionBeforeWorkerRuns() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        plugin.deferBackgroundWork = true

        // Reclaiming a timed-out download clears the stale active version during admission,
        // before the new background worker executes or completes.
        plugin.setVersionDownloadInProgressForTesting(
            version: "stale-timed-out",
            startedAt: Date().addingTimeInterval(-601)
        )
        plugin.setUpdateUrlForTesting(updateUrl.absoluteString)
        updater.latestResponse = latest(version: "1.0.0")

        XCTAssertEqual(plugin.backgroundDownload(), .queued)
        XCTAssertEqual(plugin.deferredBackgroundWork.count, 1)
        XCTAssertTrue(plugin.isDownloadInProgressForTesting)
        XCTAssertNil(plugin.downloadActiveVersionNameForTesting)

        // Running the deferred worker now completes cleanly and releases it from the fixture.
        let work = plugin.takeNextDeferredBackgroundWork()
        XCTAssertNotNil(work)
        XCTAssertTrue(plugin.deferredBackgroundWork.isEmpty)
        work?()
        XCTAssertEqual(updater.getLatestCalls, 1)
        XCTAssertFalse(plugin.isDownloadInProgressForTesting)
        XCTAssertNil(plugin.downloadActiveVersionNameForTesting)
    }

    func testBackgroundDownloadInvalidUrlReleasesInProgressAndClearsActiveVersion() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        plugin.deferBackgroundWork = true

        // Early return on invalid update URL must release downloadInProgress without queuing work.
        plugin.setUpdateUrlForTesting("not-a-valid-endpoint")
        XCTAssertEqual(plugin.backgroundDownload(), .unavailable)
        XCTAssertTrue(plugin.deferredBackgroundWork.isEmpty)
        XCTAssertFalse(plugin.isDownloadInProgressForTesting)
        XCTAssertNil(plugin.downloadActiveVersionNameForTesting)

        // Subsequent valid call is not blocked by a leaked in-progress flag.
        plugin.setUpdateUrlForTesting(updateUrl.absoluteString)
        XCTAssertEqual(plugin.backgroundDownload(), .queued)
        XCTAssertEqual(plugin.deferredBackgroundWork.count, 1)
    }

    func testNormalizedConfiguredPublicKeyPreservesBlankValueForValidation() {
        XCTAssertEqual(CapacitorUpdaterPlugin.normalizedConfiguredPublicKey(nil), "")
        XCTAssertEqual(CapacitorUpdaterPlugin.normalizedConfiguredPublicKey(""), "")
        XCTAssertEqual(CapacitorUpdaterPlugin.normalizedConfiguredPublicKey("   \n\t  "), "   \n\t  ")
        XCTAssertEqual(
            CapacitorUpdaterPlugin.normalizedConfiguredPublicKey("  -----BEGIN PUBLIC KEY-----\nABC\n-----END PUBLIC KEY-----  \n"),
            "-----BEGIN PUBLIC KEY-----\nABC\n-----END PUBLIC KEY-----"
        )
    }

    func testDefaultChannelStateAndDefaultsNormalizeWhitespaceWhileDistinguishingMissingOverride() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("UpdateLifecycleTests.\(UUID().uuidString)", isDirectory: true)
        let stateFile = directory.appendingPathComponent("state")
        let defaultChannelKey = "CapacitorUpdater.defaultChannel"
        defer {
            try? FileManager.default.removeItem(at: directory)
            UserDefaults.standard.removeObject(forKey: defaultChannelKey)
        }

        try plugin.persistDefaultChannelState(channel: "  beta  \n", file: stateFile)
        let state = plugin.defaultChannelState(file: stateFile)
        XCTAssertTrue(state.exists)
        XCTAssertTrue(state.isReadable)
        XCTAssertEqual(state.channel, "beta")
        XCTAssertEqual(plugin.persistedDefaultChannel(stateFile: stateFile), "beta")

        try plugin.persistDefaultChannelState(channel: nil, file: stateFile)
        let clearedState = plugin.defaultChannelState(file: stateFile)
        XCTAssertTrue(clearedState.exists)
        XCTAssertNil(clearedState.channel)
        XCTAssertNil(plugin.persistedDefaultChannel(stateFile: stateFile))

        try FileManager.default.removeItem(at: stateFile)
        UserDefaults.standard.set("  staging  ", forKey: defaultChannelKey)
        XCTAssertEqual(plugin.persistedDefaultChannel(stateFile: stateFile), "staging")

        UserDefaults.standard.removeObject(forKey: defaultChannelKey)
        XCTAssertNil(plugin.persistedDefaultChannel(stateFile: stateFile))
    }

    func testEndpointValidatorRequiresHttpOrHttpsWithHostAndEnforcesHttpsOnly() throws {
        XCTAssertNil(CapacitorUpdaterPlugin.validatedHttpEndpointUrl(""))
        XCTAssertNil(CapacitorUpdaterPlugin.validatedHttpEndpointUrl("relative-path"))
        XCTAssertNil(CapacitorUpdaterPlugin.validatedHttpEndpointUrl("https:"))
        XCTAssertNil(CapacitorUpdaterPlugin.validatedHttpEndpointUrl(Self.makeTestUrl(scheme: "ftp", host: "example.com").absoluteString))

        let httpEndpoint = Self.makeTestUrl(scheme: "http", host: "example.com", pathSegments: ["updates"]).absoluteString
        let httpsEndpoint = Self.makeTestUrl(scheme: "https", host: "example.com", pathSegments: ["updates"]).absoluteString

        updater.httpsOnly = true
        if case .insecure = plugin.validateNetworkEndpointUrl(httpEndpoint) {
            // expected
        } else {
            XCTFail("Expected http endpoint to fail httpsOnly validation")
        }
        if case .valid = plugin.validateNetworkEndpointUrl(httpsEndpoint) {
            // expected
        } else {
            XCTFail("Expected https endpoint to pass validation")
        }

        updater.httpsOnly = false
        if case .valid = plugin.validateNetworkEndpointUrl(httpEndpoint) {
            // expected
        } else {
            XCTFail("Expected http endpoint to pass when httpsOnly is disabled")
        }
    }

    func testSetRestoresSuccessStatusAndKeepsAppQueueWhenReloadFails() throws {
        let alreadyGoodBundle = BundleInfo(id: "bundle-good", version: "2.0.0", status: .SUCCESS, downloaded: Date(), checksum: "abc")
        let queuedDuringReload = BundleInfo(id: "bundle-queued", version: "3.0.0", status: .PENDING, downloaded: Date(), checksum: "def")
        updater.bundlesById[alreadyGoodBundle.getId()] = alreadyGoodBundle
        updater.bundlesById[queuedDuringReload.getId()] = queuedDuringReload

        plugin.onReload = { _ in
            guard let nextCall = CAPPluginCall(
                callbackId: "next-during-reload",
                options: ["id": queuedDuringReload.getId()],
                success: { _, _ in /* Expected next() success */ },
                error: { error in XCTFail("Unexpected next error: \(error?.message ?? "unknown")") }
            ) else {
                XCTFail("Failed to construct CAPPluginCall")
                return false
            }
            self.plugin.next(nextCall)
            return false
        }

        var rejectedMessage: String?
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: "set-restore-status",
            options: ["id": alreadyGoodBundle.getId()],
            success: { _, _ in
                XCTFail("Expected set to reject when reload fails")
            },
            error: { error in
                rejectedMessage = error?.message
            }
        ))

        plugin.set(call)
        XCTAssertEqual(rejectedMessage, "Reload failed after setting bundle bundle-good")
        XCTAssertEqual(updater.currentBundleValue.getId(), "current-id")
        XCTAssertEqual(updater.getBundleInfo(id: alreadyGoodBundle.getId()).getStatus(), BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(updater.nextBundleValue?.getId(), queuedDuringReload.getId())
    }

    func testStaleChannelRollbackDoesNotOverwriteNewerCommittedChannel() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("UpdateLifecycleTests.\(UUID().uuidString)", isDirectory: true)
        let stateFile = directory.appendingPathComponent("state")
        let unwritableDir = directory.appendingPathComponent("readonly", isDirectory: true)
        let failingStateFile = unwritableDir.appendingPathComponent("state")
        let defaultChannelKey = "CapacitorUpdater.defaultChannel"
        let fromSetChannelKey = CapacitorUpdaterPlugin.defaultChannelFromSetChannelStorageKey
        defer {
            try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: unwritableDir.path)
            try? FileManager.default.removeItem(at: directory)
            UserDefaults.standard.removeObject(forKey: defaultChannelKey)
            UserDefaults.standard.removeObject(forKey: fromSetChannelKey)
        }

        updater.defaultChannel = "initial"
        UserDefaults.standard.set("initial", forKey: defaultChannelKey)
        UserDefaults.standard.set(true, forKey: fromSetChannelKey)

        let staleSnapshot = plugin.captureDefaultChannelStateSnapshot()

        // Newer writer commits "beta".
        updater.defaultChannel = "beta"
        UserDefaults.standard.set("beta", forKey: defaultChannelKey)
        UserDefaults.standard.set(true, forKey: fromSetChannelKey)
        XCTAssertTrue(plugin.commitDefaultChannelStateFromDefaults(previousState: staleSnapshot, stateFile: stateFile))

        // Stale writer's rollback attempt must not restore "initial" over "beta".
        XCTAssertFalse(plugin.restoreDefaultChannelStateSnapshot(staleSnapshot))
        XCTAssertEqual(updater.defaultChannel, "beta")
        XCTAssertEqual(UserDefaults.standard.string(forKey: defaultChannelKey), "beta")

        // Uncontested persistence failure via atomic locked commit rolls back to the latest committed state.
        try FileManager.default.createDirectory(at: unwritableDir, withIntermediateDirectories: true)
        try Data("beta".utf8).write(to: failingStateFile)
        try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: unwritableDir.path)

        let committed = plugin.performLockedDefaultChannelCommit({
            self.updater.defaultChannel = "gamma"
            UserDefaults.standard.set("gamma", forKey: defaultChannelKey)
            UserDefaults.standard.synchronize()
        }, stateFile: failingStateFile)
        XCTAssertFalse(committed)
        XCTAssertEqual(updater.defaultChannel, "beta")
        XCTAssertEqual(UserDefaults.standard.string(forKey: defaultChannelKey), "beta")
        XCTAssertEqual(plugin.defaultChannelState(file: failingStateFile).channel, "beta")
    }

    func testInternalResetKeepsQueueChangeMadeDuringFailedFallbackReloadAcrossBuiltinRetry() {
        let fallbackBundle = BundleInfo(id: "fallback-1", version: "1.5.0", status: .SUCCESS, downloaded: Date(), checksum: "fb")
        let appQueuedBundle = BundleInfo(id: "queued-during-fallback", version: "3.0.0", status: .PENDING, downloaded: Date(), checksum: "qd")
        updater.fallbackBundleValue = fallbackBundle
        updater.bundlesById[fallbackBundle.getId()] = fallbackBundle
        updater.bundlesById[appQueuedBundle.getId()] = appQueuedBundle
        plugin.allowResetTransitionForTesting = true

        plugin.onReload = { attempt in
            if attempt == 1 {
                // App queues Q while fallback reload is in progress; fallback reload then fails.
                if let nextCall = CAPPluginCall(
                    callbackId: "next-during-fallback-reset",
                    options: ["id": appQueuedBundle.getId()],
                    success: { _, _ in /* Expected next() success */ },
                    error: { error in XCTFail("Unexpected next error: \(error?.message ?? "unknown")") }
                ) {
                    self.plugin.next(nextCall)
                }
                return false
            }
            return true
        }

        let didReset = plugin.performReset(toLastSuccessful: true, usePendingBundle: false, isInternal: true)
        XCTAssertTrue(didReset)
        XCTAssertEqual(updater.currentBundleValue.getId(), BundleInfo.ID_BUILTIN)
        XCTAssertEqual(updater.nextBundleValue?.getId(), appQueuedBundle.getId())
        XCTAssertEqual(updater.getBundleInfo(id: fallbackBundle.getId()).getStatus(), BundleStatus.SUCCESS.storedValue)
        // Builtin retry must preserve Q without emitting a second setNext event/stat or rewriting Q's status.
        XCTAssertEqual(plugin.events.filter { $0 == "setNext" }.count, 1)
        XCTAssertEqual(updater.statCount("set_next"), 1)
        XCTAssertTrue(updater.savedBundleInfoCalls.filter { $0.id == appQueuedBundle.getId() }.isEmpty)
    }

    func testInternalResetDiscardsErroredAppQueuedBundleAcrossBuiltinRetry() {
        let fallbackBundle = BundleInfo(id: "fallback-2", version: "1.5.0", status: .SUCCESS, downloaded: Date(), checksum: "fb2")
        let erroredQueueBundle = BundleInfo(id: "errored-during-fallback", version: "3.0.0", status: .PENDING, downloaded: Date(), checksum: "eq")
        updater.fallbackBundleValue = fallbackBundle
        updater.bundlesById[fallbackBundle.getId()] = fallbackBundle
        updater.bundlesById[erroredQueueBundle.getId()] = erroredQueueBundle
        plugin.allowResetTransitionForTesting = true

        plugin.onReload = { attempt in
            if attempt == 1 {
                if let nextCall = CAPPluginCall(
                    callbackId: "next-then-error-during-fallback",
                    options: ["id": erroredQueueBundle.getId()],
                    success: { _, _ in /* Expected next() success */ },
                    error: { error in XCTFail("Unexpected next error: \(error?.message ?? "unknown")") }
                ) {
                    self.plugin.next(nextCall)
                }
                self.updater.setError(bundle: erroredQueueBundle)
                return false
            }
            return true
        }

        let didReset = plugin.performReset(toLastSuccessful: true, usePendingBundle: false, isInternal: true)
        XCTAssertTrue(didReset)
        XCTAssertEqual(updater.currentBundleValue.getId(), BundleInfo.ID_BUILTIN)
        XCTAssertNil(updater.nextBundleValue)
        XCTAssertEqual(updater.getBundleInfo(id: erroredQueueBundle.getId()).getStatus(), BundleStatus.ERROR.storedValue)
    }

    func testSetMultiDelayValidatesEntrySchemaWithoutWipingSavedConditions() throws {
        let savedConditions = #"[{"kind":"kill","value":""}]"#
        UserDefaults.standard.set(savedConditions, forKey: delayPreferencesKey)

        let invalidPayloads: [[Any]] = [
            [["value": "0"]],
            [["kind": "unknownKind", "value": "1"]],
            [["kind": "background", "value": 123]],
            [["kind": "background", "value": "abc"]],
            [["kind": "background", "value": "-5"]],
            [["kind": "date"]],
            [["kind": "date", "value": ""]],
            [["kind": "date", "value": "not-a-valid-date"]],
            [["kind": "nativeVersion"]],
            [["kind": "nativeVersion", "value": ""]],
            [["kind": "nativeVersion", "value": "not-a-semver"]]
        ]

        for payload in invalidPayloads {
            var rejectedMessage: String?
            let call = try XCTUnwrap(CAPPluginCall(
                callbackId: "set-multi-delay-schema-invalid",
                options: ["delayConditions": payload],
                success: { _, _ in XCTFail("Expected setMultiDelay to reject malformed entry") },
                error: { error in rejectedMessage = error?.message }
            ))
            plugin.setMultiDelay(call)
            XCTAssertNotNil(rejectedMessage)
            XCTAssertEqual(UserDefaults.standard.string(forKey: delayPreferencesKey), savedConditions)
        }

        // Valid background (absent, empty, 0, positive ms), kill, date, and nativeVersion values must be accepted.
        let validPayloads: [[String: String]] = [
            ["kind": "background"],
            ["kind": "background", "value": "0"],
            ["kind": "background", "value": "5000"],
            ["kind": "kill"],
            ["kind": "date", "value": "2030-01-01T00:00:00Z"],
            ["kind": "nativeVersion", "value": "2.0.0"]
        ]
        var resolved = false
        let validOptions = JSTypes.coerceDictionaryToJSObject(["delayConditions": validPayloads]) ?? [:]
        let validCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "set-multi-delay-valid-all",
            options: validOptions,
            success: { _, _ in resolved = true },
            error: { error in XCTFail("Unexpected error: \(error?.message ?? "unknown")") }
        ))
        plugin.setMultiDelay(validCall)
        XCTAssertTrue(resolved)
        let stored = try XCTUnwrap(UserDefaults.standard.string(forKey: delayPreferencesKey))
        XCTAssertEqual(
            DelayUpdateUtils.parseDelayConditions(json: stored).map { $0.getKind() },
            ["background", "background", "background", "kill", "date", "nativeVersion"]
        )
    }

    func testLateDownloadCompletionDoesNotEndNewerBackgroundTask() {
        plugin.usePlatformBackgroundTaskHooks = true

        let firstToken = plugin.startDownloadBackgroundTask()
        let secondToken = plugin.startDownloadBackgroundTask()
        XCTAssertEqual(plugin.startedPlatformBackgroundTaskIds.count, 2)
        // Starting the second task retired and ended the first task.
        XCTAssertEqual(plugin.endedPlatformBackgroundTaskIds, [plugin.startedPlatformBackgroundTaskIds[0]])

        // Late completion from worker 1 must NOT end worker 2's active background task.
        plugin.endBackGroundTask(token: firstToken)
        XCTAssertEqual(plugin.endedPlatformBackgroundTaskIds, [plugin.startedPlatformBackgroundTaskIds[0]])

        // Worker 2's own completion ends worker 2's background task.
        plugin.endBackGroundTask(token: secondToken)
        XCTAssertEqual(plugin.endedPlatformBackgroundTaskIds, plugin.startedPlatformBackgroundTaskIds)
    }

    func testBackgroundDownloadFetchesZipWhenStoredBundleChecksumDoesNotMatchOffer() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        let manifestStoredBundle = BundleInfo(id: "manifest-2.0.0", version: "2.0.0", status: .PENDING, downloaded: Date(), checksum: "")
        let freshZipBundle = BundleInfo(id: "zip-2.0.0", version: "2.0.0", status: .PENDING, downloaded: Date(), checksum: "zip-checksum")
        updater.storedBundlesByVersion["2.0.0"] = [manifestStoredBundle]
        updater.onDiskBundleIds.insert(manifestStoredBundle.getId())
        updater.downloadedBundleValue = freshZipBundle

        let offer = latest(version: "2.0.0")
        offer.checksum = "zip-checksum"
        updater.latestResponse = offer

        plugin.backgroundDownload()

        XCTAssertEqual(updater.downloadCalls, 1)
        XCTAssertEqual(updater.nextBundleValue?.getId(), freshZipBundle.getId())
        XCTAssertEqual(updater.statCount("checksum_fail"), 0)
        XCTAssertTrue(updater.deletedIds.isEmpty)

        // When a stored ZIP already matches the offered checksum, reuse it without downloading again.
        updater.storedBundlesByVersion["2.0.0"] = [freshZipBundle]
        updater.onDiskBundleIds.insert(freshZipBundle.getId())
        plugin.backgroundDownload()
        XCTAssertEqual(updater.downloadCalls, 1)
    }

    func testDelayedDirectUpdateKeepsAppQueuedBundleDuringDownload() {
        plugin.configureDirectUpdateModeForTesting("always")
        let appQueuedBundle = BundleInfo(id: "bundle-a", version: "2.1.0", status: .PENDING, downloaded: Date(), checksum: "aaa")
        let downloadedBundle = pendingBundle()
        updater.bundlesById[appQueuedBundle.getId()] = appQueuedBundle
        updater.latestResponse = latest(version: "2.0.0")
        updater.downloadedBundleValue = downloadedBundle
        UserDefaults.standard.set(#"[{"kind":"kill","value":""}]"#, forKey: delayPreferencesKey)

        updater.onDownloadTransfer = {
            if let nextCall = CAPPluginCall(
                callbackId: "next-during-delayed-download",
                options: ["id": appQueuedBundle.getId()],
                success: { _, _ in /* Expected next() success */ },
                error: { error in XCTFail("Unexpected next error: \(error?.message ?? "unknown")") }
            ) {
                self.plugin.next(nextCall)
            }
        }

        plugin.backgroundDownload()

        XCTAssertEqual(updater.downloadCalls, 1)
        XCTAssertEqual(updater.nextBundleValue?.getId(), appQueuedBundle.getId())
    }

    func testAtBackgroundAndEmptyUnknownQueueHandleAppQueueChangesDuringDownload() {
        plugin.setAutoUpdateModeForTesting("atBackground")
        let appQueuedBundle = BundleInfo(id: "bundle-bg-a", version: "2.1.0", status: .PENDING, downloaded: Date(), checksum: "aaa")
        let downloadedBundle1 = BundleInfo(id: "bundle-2", version: "2.0.0", status: .PENDING, downloaded: Date(), checksum: "abc")
        updater.bundlesById[appQueuedBundle.getId()] = appQueuedBundle
        updater.latestResponse = latest(version: "2.0.0")
        updater.downloadedBundleValue = downloadedBundle1

        // 1. In atBackground mode, a real bundle queued by the app during download is preserved.
        updater.onDownloadTransfer = {
            if let nextCall = CAPPluginCall(
                callbackId: "next-during-bg-download",
                options: ["id": appQueuedBundle.getId()],
                success: { _, _ in /* Expected next() success */ },
                error: { error in XCTFail("Unexpected next error: \(error?.message ?? "unknown")") }
            ) {
                self.plugin.next(nextCall)
            }
        }
        plugin.backgroundDownload()
        XCTAssertEqual(updater.downloadCalls, 1)
        XCTAssertEqual(updater.nextBundleValue?.getId(), appQueuedBundle.getId())

        // 2. If the app queues A and then clears the queue (so production getNextBundle returns an unknown bundle),
        // the newly downloaded bundle B must still be queued instead of treating unknown as an app selection.
        let downloadedBundle2 = BundleInfo(id: "bundle-2b", version: "2.0.1", status: .PENDING, downloaded: Date(), checksum: "abc")
        updater.latestResponse = latest(version: "2.0.1")
        updater.downloadedBundleValue = downloadedBundle2
        updater.nextBundleValue = nil
        updater.returnUnknownForEmptyNextBundle = true
        updater.onDownloadTransfer = {
            if let nextCall = CAPPluginCall(
                callbackId: "next-then-clear-during-bg-download",
                options: ["id": appQueuedBundle.getId()],
                success: { _, _ in /* Expected next() success */ },
                error: { error in XCTFail("Unexpected next error: \(error?.message ?? "unknown")") }
            ) {
                self.plugin.next(nextCall)
            }
            self.updater.nextBundleValue = nil
        }
        plugin.backgroundDownload()
        XCTAssertEqual(updater.downloadCalls, 2)
        XCTAssertEqual(updater.nextBundleValue?.getId(), downloadedBundle2.getId())

        // 3. If the app queues A and then marks A as ERROR while B downloads, B must be queued instead of keeping errored A.
        let downloadedBundle3 = BundleInfo(id: "bundle-2c", version: "2.0.2", status: .PENDING, downloaded: Date(), checksum: "abc")
        plugin.setAllowManualBundleErrorForTesting(true)
        updater.latestResponse = latest(version: "2.0.2")
        updater.downloadedBundleValue = downloadedBundle3
        updater.nextBundleValue = nil
        updater.returnUnknownForEmptyNextBundle = false
        updater.onDownloadTransfer = {
            if let nextCall = CAPPluginCall(
                callbackId: "next-then-error-during-bg-download",
                options: ["id": appQueuedBundle.getId()],
                success: { _, _ in /* Expected next() success */ },
                error: { error in XCTFail("Unexpected next error: \(error?.message ?? "unknown")") }
            ) {
                self.plugin.next(nextCall)
            }
            if let errorCall = CAPPluginCall(
                callbackId: "error-queued-during-bg-download",
                options: ["id": appQueuedBundle.getId()],
                success: { _, _ in /* Expected setBundleError() success */ },
                error: { error in XCTFail("Unexpected setBundleError error: \(error?.message ?? "unknown")") }
            ) {
                self.plugin.setBundleError(errorCall)
            }
        }
        plugin.backgroundDownload()
        XCTAssertEqual(updater.downloadCalls, 3)
        XCTAssertEqual(updater.getBundleInfo(id: appQueuedBundle.getId()).getStatus(), BundleStatus.ERROR.storedValue)
        XCTAssertEqual(updater.nextBundleValue?.getId(), downloadedBundle3.getId())

        // 4. Restore appQueuedBundle as healthy and verify failed direct reload reaches reloadCurrentBundle()
        // and preserves the app-queued bundle selected during transfer.
        let downloadedBundle4 = BundleInfo(id: "bundle-2d", version: "2.0.3", status: .PENDING, downloaded: Date(), checksum: "abc")
        updater.bundlesById[appQueuedBundle.getId()] = appQueuedBundle
        updater.latestResponse = latest(version: "2.0.3")
        updater.downloadedBundleValue = downloadedBundle4
        plugin.configureDirectUpdateModeForTesting("always")
        plugin.reloadResult = false
        updater.returnUnknownForEmptyNextBundle = false
        updater.nextBundleValue = nil
        updater.onDownloadTransfer = {
            if let nextCall = CAPPluginCall(
                callbackId: "next-during-failed-direct-download",
                options: ["id": appQueuedBundle.getId()],
                success: { _, _ in /* Expected next() success */ },
                error: { error in XCTFail("Unexpected next error: \(error?.message ?? "unknown")") }
            ) {
                self.plugin.next(nextCall)
            }
        }
        let reloadCallsBeforeDirect = plugin.reloadCalls
        plugin.backgroundDownload()
        XCTAssertEqual(updater.downloadCalls, 4)
        XCTAssertEqual(plugin.reloadCalls, reloadCallsBeforeDirect + 1)
        XCTAssertEqual(updater.nextBundleValue?.getId(), appQueuedBundle.getId())

        // 5. If the app selects a bundle below the native version floor while another bundle downloads,
        // do not preserve the unactivatable below-floor selection; queue the downloaded bundle instead.
        let belowFloorBundle = BundleInfo(id: "bundle-below-floor", version: "1.5.0", status: .PENDING, downloaded: Date(), checksum: "bf")
        let downloadedBundle5 = BundleInfo(id: "bundle-2e", version: "2.1.0", status: .PENDING, downloaded: Date(), checksum: "abc")
        updater.versionBuild = "2.0.0"
        updater.builtinMinimum = true
        updater.bundlesById[belowFloorBundle.getId()] = belowFloorBundle
        updater.latestResponse = latest(version: "2.1.0")
        updater.downloadedBundleValue = downloadedBundle5
        plugin.configureDirectUpdateModeForTesting("false")
        updater.nextBundleValue = nil
        updater.onDownloadTransfer = {
            if let nextCall = CAPPluginCall(
                callbackId: "next-below-floor-during-bg-download",
                options: ["id": belowFloorBundle.getId()],
                success: { _, _ in /* Expected next() success */ },
                error: { error in XCTFail("Unexpected next error: \(error?.message ?? "unknown")") }
            ) {
                self.plugin.next(nextCall)
            }
        }
        plugin.backgroundDownload()
        XCTAssertEqual(updater.downloadCalls, 5)
        XCTAssertEqual(updater.nextBundleValue?.getId(), downloadedBundle5.getId())
    }

    func testNativeUpdatePromptReleasesReservationAfterNonActionDismissal() throws {
        NativeUpdatePromptCoordinator.resetSessionStateForTesting()
        defer { NativeUpdatePromptCoordinator.resetSessionStateForTesting() }

        var simulatedAlertPresented = true
        NativeUpdatePromptCoordinator.isAlertPresentedCheck = { _ in simulatedAlertPresented }

        let host = UIViewController()
        let coordinator = NativeUpdatePromptCoordinator(plugin: nil, enabled: true)
        let alert = try XCTUnwrap(coordinator.presentDialogForTesting(on: host, nativeVersion: "300"))
        XCTAssertTrue(type(of: alert) == UIAlertController.self)
        XCTAssertTrue(NativeUpdatePromptCoordinator.isPresentationReservedForTesting)
        XCTAssertNil(coordinator.presentDialogForTesting(on: host, nativeVersion: "300"))

        // Non-action dismissal (without invoking any UIAlertAction) releases the reservation on reconciliation.
        simulatedAlertPresented = false
        XCTAssertFalse(NativeUpdatePromptCoordinator.isPresentationReservedForTesting)
        simulatedAlertPresented = true
        XCTAssertNotNil(coordinator.presentDialogForTesting(on: host, nativeVersion: "300"))
    }

    func testInsufficientDiskSpaceDoesNotSendDownloadFailStats() throws {
        // Auto-update path
        plugin.setAutoUpdateModeForTesting("atBackground")
        updater.latestResponse = latest(version: "2.0.0")
        updater.downloadError = CustomError.insufficientDiskSpace
        plugin.backgroundDownload()
        XCTAssertEqual(updater.statCount("download_fail"), 0)

        // Manual download path
        let rejected = expectation(description: "manual download rejected for insufficient disk space")
        let manualCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "manual-download-disk-space",
            options: [
                "url": testZipUrlString(),
                "version": "2.0.0",
                "checksum": "abc"
            ],
            success: { _, _ in
                XCTFail("Expected download to fail with insufficientDiskSpace")
            },
            error: { _ in
                rejected.fulfill()
            }
        ))
        plugin.download(manualCall)
        wait(for: [rejected], timeout: 5.0)
        XCTAssertEqual(updater.statCount("download_fail"), 0)

        // Non-disk-space error still sends download_fail
        updater.downloadError = NSError(domain: "UpdateLifecycleTests", code: 42)
        plugin.backgroundDownload()
        XCTAssertEqual(updater.statCount("download_fail"), 1)
    }

    #if CAPGO_UPDATER_PREVIEW
    func testPreviewListSkipsBundleScanWithoutValidSessions() {
        let defaults = UserDefaults.standard
        let key = plugin.previewSessionsDefaultsKey
        let previous = defaults.object(forKey: key)
        defer { defaults.set(previous, forKey: key) }

        for index in 0..<1000 {
            let id = "bundle-\(index)"
            updater.bundlesById[id] = BundleInfo(id: id, version: "1", status: .SUCCESS, checksum: "")
        }
        updater.onList = { XCTFail("No preview sessions require a bundle scan") }
        defaults.removeObject(forKey: key)
        XCTAssertTrue(plugin.previewMenuPreviews().isEmpty)
        defaults.set([String: String](), forKey: key)
        XCTAssertTrue(plugin.previewMenuPreviews().isEmpty)
        defaults.set(["invalid": 42], forKey: key)
        XCTAssertTrue(plugin.previewMenuPreviews().isEmpty)
        XCTAssertEqual(defaults.dictionary(forKey: key)?["invalid"] as? Int, 42)
    }

    func testPreviewListPreservesSessionsAddedDuringScanAndCleansStaleEntries() {
        let defaults = UserDefaults.standard
        let key = plugin.previewSessionsDefaultsKey
        let previous = defaults.object(forKey: key)
        defer { defaults.set(previous, forKey: key) }

        let current = updater.currentBundleValue.getId()
        let added = BundleInfo.ID_BUILTIN
        var sessions = [current: ["lastUsedAt": "2026-01-01"], "stale": ["lastUsedAt": "2025-01-01"]]
        defaults.set(sessions, forKey: key)
        updater.onList = {
            sessions[added] = ["lastUsedAt": "2026-02-01"]
            defaults.set(sessions, forKey: key)
        }

        XCTAssertEqual(plugin.previewMenuPreviews().compactMap { $0["id"] as? String }, [added, current])
        XCTAssertEqual(defaults.dictionary(forKey: key) as? [String: [String: String]], sessions.filter { $0.key != "stale" })
    }

    func testSupersededUpdatePreviewRejectsWhenActiveBundleHasNoPreviewRecord() throws {
        let previewSessionsKey = "CapacitorUpdater.previewSessions"
        let previousSessions = UserDefaults.standard.object(forKey: previewSessionsKey)
        defer {
            if let previousSessions {
                UserDefaults.standard.set(previousSessions, forKey: previewSessionsKey)
            } else {
                UserDefaults.standard.removeObject(forKey: previewSessionsKey)
            }
            UserDefaults.standard.synchronize()
        }

        let payloadUrl = Self.makeTestUrl(pathSegments: ["preview-payload.json"]).absoluteString
        let preview1 = BundleInfo(id: "preview-1", version: "1.0.0", status: .SUCCESS, downloaded: Date(), checksum: "p1")
        let preview2 = BundleInfo(id: "preview-2", version: "2.0.0", status: .PENDING, downloaded: Date(), checksum: "abc")
        let concurrentBundle = BundleInfo(id: "concurrent-no-preview", version: "3.0.0", status: .SUCCESS, downloaded: Date(), checksum: "c3")
        updater.currentBundleValue = preview1
        updater.downloadedBundleValue = preview2
        updater.bundlesById[preview1.getId()] = preview1
        updater.bundlesById[preview2.getId()] = preview2
        updater.bundlesById[concurrentBundle.getId()] = concurrentBundle

        let payloadDict: [String: Any] = ["version": "2.0.0", "url": testZipUrlString(), "checksum": "abc"]
        updater.rawDataTaskResponseData = try JSONSerialization.data(withJSONObject: payloadDict)

        let storedPreview: [String: [String: Any]] = [
            preview1.getId(): ["id": preview1.getId(), "version": "1.0.0", "payloadUrl": payloadUrl]
        ]
        UserDefaults.standard.set(storedPreview, forKey: previewSessionsKey)
        UserDefaults.standard.synchronize()
        plugin.setAllowPreviewForTesting(true)
        plugin.previewSessionEnabled = true

        // While updatePreview reloads preview-2, a concurrent set() activates concurrent-no-preview (no preview record).
        plugin.onReload = { attempt in
            if attempt == 1 {
                self.plugin.previewSessionEnabled = false
                if let setCall = CAPPluginCall(
                    callbackId: "concurrent-set-no-preview",
                    options: ["id": concurrentBundle.getId()],
                    success: { _, _ in /* Expected concurrent set() success */ },
                    error: { error in XCTFail("Unexpected set error: \(error?.message ?? "unknown")") }
                ) {
                    self.plugin.set(setCall)
                }
            }
            return true
        }

        let rejected = expectation(description: "superseded updatePreview rejected")
        var rejectedMessage: String?
        let supersededCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "update-preview-superseded",
            options: ["id": preview1.getId()],
            success: { _, _ in XCTFail("Expected superseded updatePreview to reject instead of returning mismatched data") },
            error: { error in
                rejectedMessage = error?.message
                rejected.fulfill()
            }
        ))
        plugin.updatePreview(supersededCall)
        wait(for: [rejected], timeout: 5.0)

        XCTAssertEqual(rejectedMessage, "Preview update was superseded by another activation")
        XCTAssertEqual(updater.currentBundleValue.getId(), concurrentBundle.getId())
        let sessionsAfter = UserDefaults.standard.dictionary(forKey: previewSessionsKey)
        XCTAssertNil(sessionsAfter?[preview2.getId()])

        // Uncontested active updatePreview still resolves with updated: true and matching bundle/preview IDs.
        updater.currentBundleValue = preview1
        plugin.previewSessionEnabled = true
        plugin.onReload = nil
        plugin.reloadResult = true
        let resolved = expectation(description: "uncontested updatePreview resolved")
        var resultData: [String: Any]?
        let uncontestedCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "update-preview-uncontested",
            options: ["id": preview1.getId()],
            success: { result, _ in
                resultData = result?.data
                resolved.fulfill()
            },
            error: { error in XCTFail("Unexpected updatePreview error: \(error?.message ?? "unknown")") }
        ))
        plugin.updatePreview(uncontestedCall)
        wait(for: [resolved], timeout: 5.0)
        XCTAssertEqual(resultData?["updated"] as? Bool, true)
        XCTAssertEqual((resultData?["bundle"] as? [String: Any])?["id"] as? String, preview2.getId())
        XCTAssertEqual((resultData?["preview"] as? [String: Any])?["id"] as? String, preview2.getId())
    }
    #endif

    #if CAPGO_UPDATER_SHAKE_MENU
    func testConcurrentJsAndShakeMenuChannelUpdatesStayConsistent() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("UpdateLifecycleTests.\(UUID().uuidString)", isDirectory: true)
        let stateFile = directory.appendingPathComponent("state")
        let unwritableDir = directory.appendingPathComponent("readonly", isDirectory: true)
        let failingStateFile = unwritableDir.appendingPathComponent("state")
        let defaultChannelKey = "CapacitorUpdater.defaultChannel"
        let fromSetChannelKey = CapacitorUpdaterPlugin.defaultChannelFromSetChannelStorageKey
        defer {
            plugin.defaultChannelStateFileOverrideForTesting = nil
            try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: unwritableDir.path)
            try? FileManager.default.removeItem(at: directory)
            UserDefaults.standard.removeObject(forKey: defaultChannelKey)
            UserDefaults.standard.removeObject(forKey: fromSetChannelKey)
        }

        updater.simulateChannelCommit = true
        plugin.defaultChannelStateFileOverrideForTesting = stateFile

        let allDone = expectation(description: "all concurrent JS and shake-menu channel updates finish")
        allDone.expectedFulfillmentCount = 40
        let queue = DispatchQueue.global(qos: .userInitiated)
        for index in 0..<20 {
            let jsChannel = "gamma-\(index)"
            let jsCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "js-channel-\(index)",
                options: ["channel": jsChannel],
                success: { _, _ in allDone.fulfill() },
                error: { error in
                    XCTFail("Unexpected JS setChannel error: \(error?.message ?? "unknown")")
                    allDone.fulfill()
                }
            ))
            plugin.setChannel(jsCall)

            queue.async {
                let (result, persisted) = UIWindow.commitShakeMenuChannelSelection(
                    name: "beta-\(index)",
                    plugin: self.plugin
                )
                XCTAssertTrue(result.error.isEmpty)
                XCTAssertTrue(persisted)
                allDone.fulfill()
            }
        }
        wait(for: [allDone], timeout: 10.0)

        let finalMemory = updater.defaultChannel
        let finalDefaults = UserDefaults.standard.string(forKey: defaultChannelKey)
        let finalState = plugin.defaultChannelState(file: stateFile).channel
        XCTAssertFalse(finalMemory.isEmpty)
        XCTAssertEqual(finalMemory, finalDefaults)
        XCTAssertEqual(finalMemory, finalState)

        // Shake menu channel selection trims whitespace before committing to memory, defaults, and state file.
        let (trimmedResult, trimmedPersisted) = UIWindow.commitShakeMenuChannelSelection(
            name: "  trimmed-beta  ",
            plugin: plugin,
            stateFile: stateFile
        )
        XCTAssertTrue(trimmedResult.error.isEmpty)
        XCTAssertTrue(trimmedPersisted)
        XCTAssertEqual(updater.defaultChannel, "trimmed-beta")
        XCTAssertEqual(UserDefaults.standard.string(forKey: defaultChannelKey), "trimmed-beta")
        XCTAssertEqual(plugin.defaultChannelState(file: stateFile).channel, "trimmed-beta")

        // Shake menu persistence failure rolls back atomically so memory, defaults, and state file still match.
        try FileManager.default.createDirectory(at: unwritableDir, withIntermediateDirectories: true)
        try Data("trimmed-beta".utf8).write(to: failingStateFile)
        try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: unwritableDir.path)

        let (_, persistedOnFailure) = UIWindow.commitShakeMenuChannelSelection(
            name: "should-rollback",
            plugin: plugin,
            stateFile: failingStateFile
        )
        XCTAssertFalse(persistedOnFailure)
        XCTAssertEqual(updater.defaultChannel, "trimmed-beta")
        XCTAssertEqual(UserDefaults.standard.string(forKey: defaultChannelKey), "trimmed-beta")
        XCTAssertEqual(plugin.defaultChannelState(file: failingStateFile).channel, "trimmed-beta")
    }
    #endif

    func testStaleDownloadAttemptDoesNotReplaceNewerBackgroundTask() {
        plugin.usePlatformBackgroundTaskHooks = true

        let staleAttemptId = plugin.claimDownloadAttemptForTesting()
        let currentAttemptId = plugin.claimDownloadAttemptForTesting()

        let currentToken = plugin.startDownloadBackgroundTask(forAttemptId: currentAttemptId)
        XCTAssertEqual(plugin.startedPlatformBackgroundTaskIds.count, 1)
        let currentTaskId = plugin.startedPlatformBackgroundTaskIds[0]

        let staleToken = plugin.startDownloadBackgroundTask(forAttemptId: staleAttemptId)
        XCTAssertTrue(staleToken.ended)
        XCTAssertEqual(plugin.startedPlatformBackgroundTaskIds, [currentTaskId])
        XCTAssertTrue(plugin.endedPlatformBackgroundTaskIds.isEmpty)

        plugin.endBackGroundTask(token: staleToken)
        XCTAssertTrue(plugin.endedPlatformBackgroundTaskIds.isEmpty)

        plugin.endBackGroundTask(token: currentToken)
        XCTAssertEqual(plugin.endedPlatformBackgroundTaskIds, [currentTaskId])

        // If another attempt reclaims admission right after beginDownloadBackgroundTask() registered
        // a platform task ID for attempt A, startDownloadBackgroundTask must retire and end A's
        // platform task ID before marking A's token ended (preventing a leaked background task).
        let supersededAttemptId = plugin.claimDownloadAttemptForTesting()
        plugin.afterBeginDownloadBackgroundTask = { [weak plugin] in
            _ = plugin?.claimDownloadAttemptForTesting()
        }
        let supersededToken = plugin.startDownloadBackgroundTask(forAttemptId: supersededAttemptId)
        plugin.afterBeginDownloadBackgroundTask = nil
        XCTAssertTrue(supersededToken.ended)
        XCTAssertEqual(plugin.startedPlatformBackgroundTaskIds.count, 2)
        let leakedCandidateTaskId = plugin.startedPlatformBackgroundTaskIds[1]
        XCTAssertEqual(
            plugin.endedPlatformBackgroundTaskIds,
            [currentTaskId, leakedCandidateTaskId],
            "Superseded attempt that already registered a platform background task must end it immediately"
        )
        plugin.endBackGroundTask(token: supersededToken)
        XCTAssertEqual(plugin.endedPlatformBackgroundTaskIds, [currentTaskId, leakedCandidateTaskId])
    }

    func testZipOfferWithEmptyManifestAndMissingChecksumDoesNotReuseStoredManifestBundle() {
        let existingManifestBundle = BundleInfo(
            id: "stored-manifest-v2",
            version: "2.0.0",
            status: .SUCCESS,
            downloaded: Date(),
            checksum: ""
        )
        updater.bundlesById[existingManifestBundle.getId()] = existingManifestBundle
        updater.onDiskBundleIds.insert(existingManifestBundle.getId())

        plugin.setAutoUpdateModeForTesting("atBackground")
        let offer = latest(version: "2.0.0")
        offer.manifest = []
        offer.checksum = ""
        updater.latestResponse = offer

        plugin.backgroundDownload()

        XCTAssertEqual(updater.downloadCalls, 0)
        XCTAssertNil(updater.nextBundleValue)
        XCTAssertEqual(updater.statCount("checksum_required"), 1)
        XCTAssertEqual(plugin.readyMessages.last, "Checksum required")
    }

    // MARK: - Failed activation (rollback re-download loop under default autoDeleteFailed)

    private static let bundleBytes = 5 * 1024 * 1024

    private func prepareAutoUpdateRollback() {
        plugin.allowResetTransitionForTesting = true
        plugin.reloadResult = true
        plugin.setAutoDeleteFailedForTesting(true)
        plugin.setAutoUpdateModeForTesting("atBackground")
    }

    /// One auto-update cycle: check, install what was queued, then roll it back at the next launch.
    @discardableResult
    private func brokenCycle(_ plugin: LifecyclePlugin, _ updater: LifecycleCapgoUpdater, id: String, checksum: String = "abc") -> Bool {
        let version = updater.latestResponse.version
        updater.downloadedBundleValue = BundleInfo(id: id, version: version, status: .PENDING, downloaded: Date(), checksum: checksum)
        plugin.backgroundDownload()
        guard let queued = updater.nextBundleValue, !queued.isBuiltin() else {
            return false
        }
        _ = updater.set(bundle: queued)
        updater.nextBundleValue = nil
        plugin.checkRevert()
        updater.currentBundleValue = updater.fallbackBundleValue
        return true
    }

    func testBrokenBundleIsDownloadedOnceAcrossTwentyCycles() {
        prepareAutoUpdateRollback()
        updater.latestResponse = latest(version: "2.0.0")
        var rollbacks = 0
        for cycle in 0..<20 where brokenCycle(plugin, updater, id: String(format: "brk%07d", cycle)) {
            rollbacks += 1
        }
        print("[10WH] ios broken bundle, 20 cycles: downloads=\(updater.downloadCalls) rollbacks=\(rollbacks) bytes=\(updater.downloadCalls * Self.bundleBytes)")
        XCTAssertEqual(updater.downloadCalls, 1)
        XCTAssertEqual(rollbacks, 1)
        XCTAssertEqual(plugin.readyMessages.last, "Latest version already failed to activate")
        XCTAssertEqual(updater.statCount("download_fail"), 0)
        XCTAssertEqual(updater.incompleteDownloadRetryCount(version: "2.0.0"), 0)
    }

    func testFailedActivationSurvivesRestart() {
        prepareAutoUpdateRollback()
        updater.latestResponse = latest(version: "2.0.0")
        XCTAssertTrue(brokenCycle(plugin, updater, id: "brk0000001"))

        let restartedUpdater = LifecycleCapgoUpdater()
        restartedUpdater.setLogger(Logger(withTag: "UpdateLifecycleTests", options: Logger.Options(level: .silent)))
        let restarted = LifecyclePlugin()
        restarted.implementation = restartedUpdater
        restarted.setUpdateUrlForTesting(updateUrl.absoluteString)
        restarted.setAutoUpdateModeForTesting("atBackground")
        restartedUpdater.currentBundleValue = restartedUpdater.fallbackBundleValue
        restartedUpdater.latestResponse = latest(version: "2.0.0")
        restartedUpdater.downloadedBundleValue = pendingBundle()
        restarted.backgroundDownload()
        XCTAssertEqual(restartedUpdater.downloadCalls, 0)
    }

    func testDifferentChecksumOrVersionClearsFailedActivationAndDownloads() {
        prepareAutoUpdateRollback()
        updater.latestResponse = latest(version: "2.0.0")
        XCTAssertTrue(brokenCycle(plugin, updater, id: "brk0000001"))

        // Same version id, new content.
        let reuploaded = latest(version: "2.0.0")
        reuploaded.checksum = "def"
        updater.latestResponse = reuploaded
        XCTAssertTrue(brokenCycle(plugin, updater, id: "brk0000002", checksum: "def"))
        XCTAssertEqual(updater.downloadCalls, 2)

        // A newer version.
        updater.latestResponse = latest(version: "2.0.1")
        updater.downloadedBundleValue = BundleInfo(id: "fix0000001", version: "2.0.1", status: .PENDING, downloaded: Date(), checksum: "abc")
        plugin.backgroundDownload()
        XCTAssertEqual(updater.downloadCalls, 3)
        XCTAssertEqual(updater.nextBundleValue?.getVersionName(), "2.0.1")
        XCTAssertNil(UserDefaults.standard.object(forKey: CapgoUpdater.failedActivationKey))
    }

    func testServerMovingToBuiltinClearsFailedActivation() {
        prepareAutoUpdateRollback()
        updater.latestResponse = latest(version: "2.0.0")
        XCTAssertTrue(brokenCycle(plugin, updater, id: "brk0000001"))

        let builtin = AppVersion()
        builtin.version = "builtin"
        updater.latestResponse = builtin
        plugin.backgroundDownload()
        XCTAssertNil(UserDefaults.standard.object(forKey: CapgoUpdater.failedActivationKey))

        updater.latestResponse = latest(version: "2.0.0")
        XCTAssertTrue(brokenCycle(plugin, updater, id: "brk0000002"))
        XCTAssertEqual(updater.downloadCalls, 2)
    }

    func testFailedActivationMatchingRules() {
        XCTAssertFalse(updater.isFailedActivationOffer(version: "2.0.0", offeredChecksum: "abc"))
        updater.markFailedActivation(bundle: BundleInfo(id: "bundle-1", version: "2.0.0", status: .ERROR, downloaded: Date(), checksum: "ABC"))
        XCTAssertTrue(updater.isFailedActivationOffer(version: "2.0.0", offeredChecksum: "abc"))
        XCTAssertTrue(updater.isFailedActivationOffer(version: "2.0.0", offeredChecksum: nil), "manifest offers match on version")
        updater.markFailedActivation(bundle: BundleInfo(id: "bundle-2", version: "3.0.0", status: .ERROR, downloaded: Date(), checksum: ""))
        XCTAssertTrue(updater.isFailedActivationOffer(version: "3.0.0", offeredChecksum: "anything"))
        XCTAssertFalse(updater.isFailedActivationOffer(version: "2.0.0", offeredChecksum: "abc"), "single bounded record")
    }

    func testExplicitSetOfFailedVersionClearsOnlyAfterSuccessfulReload() throws {
        let failed = pendingBundle()
        updater.bundlesById[failed.getId()] = failed
        updater.markFailedActivation(bundle: failed)

        plugin.reloadResult = false
        plugin.set(try XCTUnwrap(CAPPluginCall(callbackId: "set-fail", options: ["id": failed.getId()], success: { _, _ in }, error: { _ in })))
        XCTAssertTrue(updater.isFailedActivationOffer(version: "2.0.0", offeredChecksum: "abc"))

        plugin.reloadResult = true
        plugin.set(try XCTUnwrap(CAPPluginCall(callbackId: "set-ok", options: ["id": failed.getId()], success: { _, _ in }, error: { _ in })))
        XCTAssertNil(UserDefaults.standard.object(forKey: CapgoUpdater.failedActivationKey))
    }

    func testExplicitNextAndResetClearFailedActivation() throws {
        let failed = pendingBundle()
        updater.bundlesById[failed.getId()] = failed
        updater.markFailedActivation(bundle: failed)
        plugin.next(try XCTUnwrap(CAPPluginCall(callbackId: "next", options: ["id": failed.getId()], success: { _, _ in }, error: { _ in })))
        XCTAssertNil(UserDefaults.standard.object(forKey: CapgoUpdater.failedActivationKey))

        updater.nextBundleValue = nil
        updater.markFailedActivation(bundle: failed)
        plugin.allowResetTransitionForTesting = true
        plugin.reloadResult = true
        plugin.reset(try XCTUnwrap(CAPPluginCall(callbackId: "reset", options: [:], success: { _, _ in }, error: { _ in })))
        XCTAssertNil(UserDefaults.standard.object(forKey: CapgoUpdater.failedActivationKey))
    }

    func testNativeBuildChangeClearsFailedActivation() {
        updater.markFailedActivation(bundle: pendingBundle())
        _ = plugin.resetStartupBundleAndReportAppLaunchStartForTesting(resetWhenUpdate: false, nativeBuildVersionChanged: false)
        XCTAssertTrue(updater.isFailedActivationOffer(version: "2.0.0", offeredChecksum: "abc"))
        _ = plugin.resetStartupBundleAndReportAppLaunchStartForTesting(resetWhenUpdate: false, nativeBuildVersionChanged: true)
        XCTAssertNil(UserDefaults.standard.object(forKey: CapgoUpdater.failedActivationKey))
    }
}
