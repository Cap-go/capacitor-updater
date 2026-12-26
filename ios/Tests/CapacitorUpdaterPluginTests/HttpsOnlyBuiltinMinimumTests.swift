import XCTest
@testable import Capacitor
@testable import CapacitorUpdaterPlugin

/// `httpsOnly` download gates and `builtinMinimum` download and activation gates.
final class HttpsOnlyBuiltinMinimumTests: XCTestCase {
    private final class StatsTrackingCapgoUpdater: CapgoUpdater {
        var sentStatsActions: [String] = []
        var sentStatsVersions: [String?] = []
        #if CAPGO_UPDATER_PREVIEW
        var onSetPreviewFallback: (() -> Void)?
        #endif

        override func sendStats(action: String, versionName: String? = nil, oldVersionName _: String? = "") {
            sentStatsActions.append(action)
            sentStatsVersions.append(versionName)
        }

        override func sendStats(action: String, versionName: String?, oldVersionName _: String?, metadata _: [String: String]) {
            sentStatsActions.append(action)
            sentStatsVersions.append(versionName)
        }

        #if CAPGO_UPDATER_PREVIEW
        override func setPreviewFallbackBundle(fallback: String?) -> Bool {
            let result = super.setPreviewFallbackBundle(fallback: fallback)
            if fallback != nil, let callback = onSetPreviewFallback {
                onSetPreviewFallback = nil
                callback()
            }
            return result
        }
        #endif
    }

    private func makeUpdater(statsUrl: String = "captured-by-test-double") -> StatsTrackingCapgoUpdater {
        let updater = StatsTrackingCapgoUpdater()
        // Stats are captured by the overrides above; a configured URL lets the floor queue its stat.
        updater.statsUrl = statsUrl
        isolatePendingStats(updater)
        updater.setLogger(Logger(withTag: "HttpsOnlyBuiltinMinimumTests", options: Logger.Options(level: .silent)))
        return updater
    }

    /// shutdown() (also run from deinit) persists the stats queue: keep it away from the real capgo_pending_stats.json.
    private func isolatePendingStats(_ updater: CapgoUpdater) {
        let statsDirectory = FileManager.default.temporaryDirectory
            .appendingPathComponent("HttpsOnlyBuiltinMinimumTests-\(UUID().uuidString)", isDirectory: true)
        updater.pendingStatsDirectoryOverride = statsDirectory
        addTeardownBlock {
            try? FileManager.default.removeItem(at: statsDirectory)
        }
    }

    /// The plugin creates its own updater; isolate it before replacing it, since its deinit shuts it down.
    private func install(_ updater: CapgoUpdater, into plugin: CapacitorUpdaterPlugin) {
        isolatePendingStats(plugin.implementation)
        plugin.implementation = updater
    }

    /// Builds fixture URLs from the endpoint or launch-intent components required by each test.
    private func makeFixtureURL(scheme: String, host: String, pathComponent: String) throws -> URL {
        var components = URLComponents()
        components.scheme = scheme
        components.host = host
        components.path = "/" + pathComponent
        return try XCTUnwrap(components.url)
    }

    private final class ReloadTrackingPlugin: CapacitorUpdaterPlugin {
        var reloadCalls = 0
        var allowResetTransitions = false
        var onReloadCurrentBundle: (() -> Bool)?

        override init() {
            super.init()
            useQuietTestLogger()
        }

        override func notifyListeners(_: String, data _: [String: Any]?, retainUntilConsumed _: Bool) {
            // This test has no WebView bridge to receive plugin events.
        }

        /// Simulates a WebView reload and records whether activation reached that step.
        override func reloadCurrentBundle() -> Bool {
            reloadCalls += 1
            return onReloadCurrentBundle?() ?? true
        }

        override func canPerformResetTransition() -> Bool {
            allowResetTransitions
        }

        override func reloadWithoutWaitingForAppReady() -> Bool {
            reloadCurrentBundle()
        }

        override func restoreLiveBundleStateAfterFailedReload() {
            // This test has no WebView bridge to restore; it verifies the persisted bundle state instead.
        }
    }

    /// Persists a real downloaded bundle and restores the active, fallback and pending state after the test.
    private func withStoredBundle(
        version: String,
        _ body: (StatsTrackingCapgoUpdater, BundleInfo) throws -> Void
    ) throws {
        let updater = makeUpdater()
        let previousState = updater.captureResetState()
        let bundle = BundleInfo(id: UUID().uuidString, version: version, status: .SUCCESS, downloaded: Date(), checksum: "abc")
        let directory = try updater.getBundleDirectory(id: bundle.getId())
        defer {
            updater.restoreResetState(previousState)
            updater.saveBundleInfo(id: bundle.getId(), bundle: nil)
            try? FileManager.default.removeItem(at: directory)
            updater.shutdown()
        }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try "<html>retained bundle</html>".write(to: directory.appendingPathComponent("index.html"), atomically: true, encoding: .utf8)
        XCTAssertTrue(updater.saveBundleInfo(id: bundle.getId(), bundle: bundle))
        updater.prepareResetStateForTransition()
        updater.versionBuild = "2.0.0"
        try body(updater, bundle)
    }

    func testDefaultsAreHttpsOnlyOnAndBuiltinMinimumOn() throws {
        let updater = makeUpdater()
        XCTAssertTrue(updater.httpsOnly)
        XCTAssertTrue(updater.builtinMinimum)
        XCTAssertTrue(RedirectPolicyDelegate().httpsOnly)
        updater.versionBuild = "2.0.0"
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("2.0.0"))
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.0.0"))
        XCTAssertNotNil(updater.checkAllowedScheme(try XCTUnwrap(URL(string: "http://example.com/a.zip"))))
        XCTAssertEqual(updater.sentStatsActions, ["version_below_native"])
    }

    // MARK: - builtinMinimum

    /// Preview container apps (`allowPreview`, like the Capgo app) load other apps' bundles, so the floor defaults
    /// off for them: a container at native 28.0.0 must accept a customer's 1.3.290 preview. An explicit value wins.
    func testBuiltinMinimumDefaultsOffForPreviewContainerApps() throws {
        let unset = PluginConfig(config: [:])
        XCTAssertTrue(CapacitorUpdaterPlugin.builtinMinimum(from: unset, allowPreview: false))
        XCTAssertFalse(CapacitorUpdaterPlugin.builtinMinimum(from: unset, allowPreview: true))
        XCTAssertTrue(CapacitorUpdaterPlugin.builtinMinimum(from: PluginConfig(config: ["builtinMinimum": true]), allowPreview: true))
        XCTAssertFalse(CapacitorUpdaterPlugin.builtinMinimum(from: PluginConfig(config: ["builtinMinimum": false]), allowPreview: false))

        let updater = makeUpdater()
        updater.versionBuild = "28.0.0"
        updater.builtinMinimum = CapacitorUpdaterPlugin.builtinMinimum(from: unset, allowPreview: true)
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("1.3.290"))
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("1.3.299"))
        // The download gate lets the preview through: it fails on the next (https) gate, before any network IO.
        let httpUrl = try XCTUnwrap(URL(string: "http://example.com/preview.zip"))
        XCTAssertThrowsError(
            try updater.downloadVerified(url: httpUrl, version: "1.3.290", sessionKey: "", expectedChecksum: "abc")
        ) { error in
            XCTAssertNotEqual((error as NSError).code, 8)
            XCTAssertFalse(error.localizedDescription.contains("builtinMinimum"))
        }
        XCTAssertTrue(updater.sentStatsActions.isEmpty)

        // A regular app on the same native version still refuses the old bundle.
        updater.builtinMinimum = CapacitorUpdaterPlugin.builtinMinimum(from: unset, allowPreview: false)
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.3.290")) { error in
            XCTAssertEqual(
                error.localizedDescription,
                "Bundle version 1.3.290 is below native version 28.0.0 (builtinMinimum)"
            )
        }
    }

    /// A native upgrade during preview must not let leaving preview reactivate a fallback below the new floor.
    func testPreviewFallbackBelowNativeFloorIsNotReactivated() {
        let updater = makeUpdater()
        updater.versionBuild = "2.0.0"
        let plugin = CapacitorUpdaterPlugin()
        install(updater, into: plugin)
        let fallback = { (version: String) in
            BundleInfo(id: UUID().uuidString, version: version, status: .SUCCESS, downloaded: Date(), checksum: "abc")
        }
        XCTAssertFalse(plugin.fallbackMeetsVersionFloor(fallback("1.9.9")))
        XCTAssertTrue(plugin.fallbackMeetsVersionFloor(fallback("2.0.0")))
        XCTAssertTrue(plugin.fallbackMeetsVersionFloor(updater.getBundleInfo(id: BundleInfo.ID_BUILTIN)))
        updater.builtinMinimum = false
        XCTAssertTrue(plugin.fallbackMeetsVersionFloor(fallback("1.9.9")))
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
        // Same numeric-core reading as Android: the prerelease never supplies a patch, extra components are ignored.
        updater.versionBuild = "1.2.5"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.2-rc.7"))
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("1.2.5-rc.7"))
        updater.versionBuild = "2.0.0.4"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("2.0.0"))
        // Whitespace is dropped before the digit check, like Android: padded and plain versions decide the same way.
        for nativeVersion in ["2.0.0", " 2.0.0"] {
            updater.versionBuild = nativeVersion
            XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
            XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin(" 1.9.9"))
            XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("2.0.0"))
            XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin(" 2.0.0"))
        }
        // Unparseable versions never block.
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("builtin"))
        updater.versionBuild = "not-a-version"
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("0.0.1"))
    }

    /// Numeric components larger than Int still take part in the floor, matching Android.
    func testBuiltinMinimumSkipsEmptyNumericCore() {
        let updater = makeUpdater()
        updater.versionBuild = "+2.0.0"
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertTrue(updater.sentStatsActions.isEmpty)
    }

    func testBuiltinMinimumComparesComponentsBeyondIntRange() {
        let updater = makeUpdater()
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
        updater.versionBuild = "2.0.0"
        #if CAPGO_UPDATER_PREVIEW
        updater.previewSession = true
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(updater.sentStatsActions, [])
        updater.previewSession = false
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(updater.sentStatsActions, ["version_below_native"])
        #endif

        let withoutStatsUrl = makeUpdater(statsUrl: "")
        withoutStatsUrl.versionBuild = "2.0.0"
        XCTAssertThrowsError(try withoutStatsUrl.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(withoutStatsUrl.sentStatsActions, [])
        withoutStatsUrl.statsUrl = updater.statsUrl
        XCTAssertThrowsError(try withoutStatsUrl.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertEqual(withoutStatsUrl.sentStatsActions, ["version_below_native"])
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

    /// Runs real startup preparation while preserving prior session markers between cases.
    private func startRetainedBundle(
        _ updater: StatsTrackingCapgoUpdater,
        plugin: CapacitorUpdaterPlugin = CapacitorUpdaterPlugin(),
        nativeBuildVersionChanged: Bool = true
    ) throws -> Bool {
        let defaults = UserDefaults.standard
        let sessionKeys = [
            "LatestNativeBuildVersion",
            "CapacitorUpdater.appSessionId",
            "CapacitorUpdater.appSessionForeground",
            "CapacitorUpdater.appSessionStartedAt",
            "CapacitorUpdater.lastReportedUncleanSessionId"
        ]
        let previousValues = sessionKeys.map { defaults.object(forKey: $0) }
        defer {
            for (key, value) in zip(sessionKeys, previousValues) {
                if let value {
                    defaults.set(value, forKey: key)
                } else {
                    defaults.removeObject(forKey: key)
                }
            }
            defaults.synchronize()
        }
        sessionKeys.forEach { defaults.removeObject(forKey: $0) }
        defaults.set(nativeBuildVersionChanged ? "1" : "2", forKey: "LatestNativeBuildVersion")
        updater.statsUrl = try makeFixtureURL(scheme: "https", host: "example.com", pathComponent: "stats").absoluteString
        install(updater, into: plugin)
        plugin.setCurrentBuildVersionForTesting("2")
        return plugin.resetStartupBundleAndReportAppLaunchStartForTesting(
            resetWhenUpdate: false,
            nativeBuildVersionChanged: nativeBuildVersionChanged
        )
    }

    /// A native upgrade must boot builtin even when the app preserves downloaded bundles across upgrades.
    func testStartupRejectsRetainedBundleBelowNativeWithoutDeletingIt() throws {
        try withStoredBundle(version: "1.9.9") { updater, bundle in
            let directory = try updater.getBundleDirectory(id: bundle.getId())
            updater.restoreResetState(.init(
                currentBundlePath: directory.path,
                fallbackBundleId: bundle.getId(),
                nextBundleId: bundle.getId()
            ))

            XCTAssertTrue(try startRetainedBundle(updater))

            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertTrue(updater.getFallbackBundle().isBuiltin())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
            XCTAssertTrue(updater.bundleExists(id: bundle.getId()))
            XCTAssertEqual(updater.getBundleInfo(id: bundle.getId()).getStatus(), BundleStatus.SUCCESS.storedValue)
            XCTAssertEqual(updater.sentStatsActions, ["version_below_native", "app_launch_start"])
            XCTAssertEqual(updater.sentStatsVersions, ["1.9.9", "2.0.0"])
        }
    }

    /// The startup fallback keeps a distinct compatible queued update; its activation runs its own floor check.
    func testStartupRejectsRetainedBundleBelowNativeAndKeepsDistinctPendingUpdate() throws {
        try withStoredBundle(version: "1.9.9") { updater, bundle in
            let queued = BundleInfo(id: UUID().uuidString, version: "2.2.0", status: .SUCCESS, downloaded: Date(), checksum: "abc")
            let queuedDirectory = try updater.getBundleDirectory(id: queued.getId())
            defer {
                updater.saveBundleInfo(id: queued.getId(), bundle: nil)
                try? FileManager.default.removeItem(at: queuedDirectory)
            }
            try FileManager.default.createDirectory(at: queuedDirectory, withIntermediateDirectories: true)
            try "<html>queued bundle</html>".write(to: queuedDirectory.appendingPathComponent("index.html"), atomically: true, encoding: .utf8)
            XCTAssertTrue(updater.saveBundleInfo(id: queued.getId(), bundle: queued))
            let directory = try updater.getBundleDirectory(id: bundle.getId())
            updater.restoreResetState(.init(
                currentBundlePath: directory.path,
                fallbackBundleId: bundle.getId(),
                nextBundleId: queued.getId()
            ))

            XCTAssertTrue(try startRetainedBundle(updater))

            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertTrue(updater.getFallbackBundle().isBuiltin())
            XCTAssertEqual(updater.getNextBundle()?.getId(), queued.getId())
            XCTAssertTrue(updater.bundleExists(id: bundle.getId()))
            XCTAssertEqual(updater.sentStatsActions, ["version_below_native", "app_launch_start"])
        }
    }

    /// Startup preserves compatible or unparseable retained bundles and reports the version it will load.
    func testStartupKeepsRetainedBundleAllowedByNativeFloor() throws {
        for version in ["2.0.0", "2.0.1", "2.0.0-beta.1", "release-label"] {
            try withStoredBundle(version: version) { updater, bundle in
                let directory = try updater.getBundleDirectory(id: bundle.getId())
                updater.restoreResetState(.init(
                    currentBundlePath: directory.path,
                    fallbackBundleId: bundle.getId(),
                    nextBundleId: bundle.getId()
                ))

                XCTAssertFalse(try startRetainedBundle(updater))

                XCTAssertEqual(updater.getCurrentBundleId(), bundle.getId())
                XCTAssertEqual(updater.getFallbackBundle().getId(), bundle.getId())
                XCTAssertEqual(updater.getNextBundle()?.getId(), bundle.getId())
                XCTAssertEqual(updater.getBundleInfo(id: bundle.getId()).getStatus(), BundleStatus.SUCCESS.storedValue)
                XCTAssertEqual(updater.sentStatsActions, ["app_launch_start"])
                XCTAssertEqual(updater.sentStatsVersions, [version])
            }
        }
    }

    private func isolatePreviewDefaultsAndSnapshot() throws -> URL {
        let defaults = UserDefaults.standard
        let previousPreviewValues = defaults.dictionaryRepresentation().filter {
            $0.key.hasPrefix("CapacitorUpdater.preview") || $0.key == "previewFallbackVersion"
        }
        let supportDirectory = try XCTUnwrap(FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first)
        let snapshotFile = supportDirectory.appendingPathComponent("CapacitorUpdater.defaultChannelPreviewSnapshot")
        let previousSnapshot = try FileManager.default.fileExists(atPath: snapshotFile.path) ? Data(contentsOf: snapshotFile) : nil
        addTeardownBlock {
            for key in defaults.dictionaryRepresentation().keys where key.hasPrefix("CapacitorUpdater.preview") || key == "previewFallbackVersion" {
                defaults.removeObject(forKey: key)
            }
            previousPreviewValues.forEach { defaults.set($0.value, forKey: $0.key) }
            if let previousSnapshot {
                try? previousSnapshot.write(to: snapshotFile, options: .atomic)
            } else {
                try? FileManager.default.removeItem(at: snapshotFile)
            }
            defaults.synchronize()
        }
        previousPreviewValues.keys.forEach { defaults.removeObject(forKey: $0) }
        return snapshotFile
    }

    #if CAPGO_UPDATER_PREVIEW

    /// Preview launch restoration must not select an older fallback after the startup floor has been checked.
    func testStartupRejectsBelowNativeFallbackRestoredByPreviewLaunch() throws {
        try withStoredBundle(version: "1.9.9") { updater, bundle in
            let snapshotFile = try isolatePreviewDefaultsAndSnapshot()
            let proxy = ApplicationDelegateProxy.shared
            let previousLaunchURL = proxy.lastURL
            defer {
                proxy.lastURL = previousLaunchURL
            }
            let plugin = CapacitorUpdaterPlugin()
            isolatePendingStats(plugin.implementation)
            try plugin.invalidateDefaultChannelPreviewSnapshot(file: snapshotFile)
            plugin.previewSessionEnabled = true
            updater.previewSession = true
            XCTAssertTrue(updater.setPreviewFallbackBundle(fallback: bundle.getId()))
            proxy.lastURL = try makeFixtureURL(scheme: "capgo", host: "preview", pathComponent: "bundle")

            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertTrue(try startRetainedBundle(updater, plugin: plugin, nativeBuildVersionChanged: false))

            XCTAssertFalse(plugin.previewSessionEnabled)
            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertTrue(updater.getFallbackBundle().isBuiltin())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
            XCTAssertTrue(updater.bundleExists(id: bundle.getId()))
            XCTAssertEqual(updater.getBundleInfo(id: bundle.getId()).getStatus(), BundleStatus.SUCCESS.storedValue)
            XCTAssertEqual(updater.sentStatsActions, ["version_below_native", "app_launch_start"])
            XCTAssertEqual(updater.sentStatsVersions, ["1.9.9", "2.0.0"])
        }
    }
    #endif

    /// Explicit opt-out preserves an older stored current bundle at startup.
    func testStartupAllowsRetainedBundleBelowNativeWhenMinimumDisabled() throws {
        try withStoredBundle(version: "1.9.9") { updater, bundle in
            let directory = try updater.getBundleDirectory(id: bundle.getId())
            updater.restoreResetState(.init(
                currentBundlePath: directory.path,
                fallbackBundleId: bundle.getId(),
                nextBundleId: bundle.getId()
            ))
            updater.builtinMinimum = false

            XCTAssertFalse(try startRetainedBundle(updater))

            XCTAssertEqual(updater.getCurrentBundleId(), bundle.getId())
            XCTAssertEqual(updater.getFallbackBundle().getId(), bundle.getId())
            XCTAssertEqual(updater.getNextBundle()?.getId(), bundle.getId())
            XCTAssertTrue(updater.bundleExists(id: bundle.getId()))
            XCTAssertEqual(updater.sentStatsActions, ["app_launch_start"])
            XCTAssertEqual(updater.sentStatsVersions, ["1.9.9"])
        }
    }

    /// A native upgrade must not let manual set reactivate an older stored bundle or mark it corrupt.
    func testManualSetRejectsRetainedBundleWithoutChangingState() throws {
        try withStoredBundle(version: "1.9.9") { updater, bundle in
            let previousState = updater.captureResetState()

            XCTAssertFalse(updater.set(id: bundle.getId()))

            XCTAssertEqual(updater.captureResetState().currentBundlePath, previousState.currentBundlePath)
            XCTAssertEqual(updater.getBundleInfo(id: bundle.getId()).getStatus(), BundleStatus.SUCCESS.storedValue)
            XCTAssertEqual(updater.sentStatsActions, ["version_below_native"])
        }
    }

    /// Explicit reload rejects a below-floor pending bundle, clears it from the queue, and lets the next reload succeed.
    func testReloadRejectsBelowFloorBundleClearsQueueAndAllowsSubsequentReload() throws {
        try withStoredBundle(version: "1.9.9") { updater, bundle in
            XCTAssertTrue(updater.setNextBundle(next: bundle.getId()))
            let previousState = updater.captureResetState()
            let plugin = ReloadTrackingPlugin()
            install(updater, into: plugin)
            let previousQueueGeneration = plugin.queuedBundleGeneration
            var rejectionMessages: [String] = []
            var rejectionCodes: [String?] = []
            let firstCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-version-floor-first",
                methodName: "reload",
                options: [:],
                success: { _, _ in XCTFail("First reload must reject the below-floor bundle") },
                error: { error in
                    rejectionMessages.append(error?.message ?? "")
                    rejectionCodes.append(error?.code)
                }
            ))

            plugin.reload(firstCall)

            XCTAssertEqual(rejectionMessages, ["Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum)"])
            XCTAssertEqual(rejectionCodes, ["VERSION_BELOW_NATIVE"])
            XCTAssertEqual(plugin.reloadCalls, 0)
            XCTAssertEqual(updater.captureResetState().currentBundlePath, previousState.currentBundlePath)
            XCTAssertEqual(updater.captureResetState().fallbackBundleId, previousState.fallbackBundleId)
            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
            XCTAssertEqual(plugin.queuedBundleGeneration, previousQueueGeneration + 1)
            XCTAssertTrue(updater.bundleExists(id: bundle.getId()))
            XCTAssertEqual(updater.getBundleInfo(id: bundle.getId()).getStatus(), BundleStatus.PENDING.storedValue)
            XCTAssertEqual(updater.sentStatsActions, ["set_next", "version_below_native"])

            var secondResolved = false
            let secondCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-version-floor-second",
                methodName: "reload",
                options: [:],
                success: { _, _ in secondResolved = true },
                error: { error in XCTFail("Second reload must succeed cleanly, got: \(error?.message ?? "")") }
            ))

            plugin.reload(secondCall)

            XCTAssertTrue(secondResolved)
            XCTAssertEqual(plugin.reloadCalls, 1)
            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
            XCTAssertEqual(updater.sentStatsActions, ["set_next", "version_below_native"])
        }
    }

    /// Clearing a below-floor queued bundle keeps the active bundle and does not break valid pending or builtin reloads.
    func testReloadBelowFloorClearPreservesActiveBundleValidPendingAndBuiltinReload() throws {
        try withStoredBundle(version: "1.9.9") { updater, belowFloor in
            let active = BundleInfo(id: UUID().uuidString, version: "2.1.0", status: .SUCCESS, downloaded: Date(), checksum: "active")
            let validNext = BundleInfo(id: UUID().uuidString, version: "2.2.0", status: .SUCCESS, downloaded: Date(), checksum: "valid")
            try saveFixtureBundles([active, validNext], in: updater)

            let plugin = ReloadTrackingPlugin()
            install(updater, into: plugin)
            XCTAssertTrue(updater.set(id: active.getId()))
            XCTAssertTrue(updater.setNextBundle(next: belowFloor.getId()))

            var rejectionCodes: [String?] = []
            let rejectCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-below-floor-active",
                methodName: "reload",
                options: [:],
                success: { _, _ in XCTFail("Reload must reject the below-floor bundle") },
                error: { error in rejectionCodes.append(error?.code) }
            ))
            plugin.reload(rejectCall)

            XCTAssertEqual(rejectionCodes, ["VERSION_BELOW_NATIVE"])
            XCTAssertEqual(plugin.reloadCalls, 0)
            XCTAssertEqual(updater.getCurrentBundleId(), active.getId())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

            var activeReloadResolved = false
            let activeReloadCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-keep-active",
                methodName: "reload",
                options: [:],
                success: { _, _ in activeReloadResolved = true },
                error: { error in XCTFail("Subsequent reload must succeed cleanly, got: \(error?.message ?? "")") }
            ))
            plugin.reload(activeReloadCall)

            XCTAssertTrue(activeReloadResolved)
            XCTAssertEqual(plugin.reloadCalls, 1)
            XCTAssertEqual(updater.getCurrentBundleId(), active.getId())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

            XCTAssertTrue(updater.setNextBundle(next: validNext.getId()))
            var validReloadResolved = false
            let validReloadCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-valid-next",
                methodName: "reload",
                options: [:],
                success: { _, _ in validReloadResolved = true },
                error: { error in XCTFail("Valid pending reload must succeed, got: \(error?.message ?? "")") }
            ))
            plugin.reload(validReloadCall)

            XCTAssertTrue(validReloadResolved)
            XCTAssertEqual(plugin.reloadCalls, 2)
            XCTAssertEqual(updater.getCurrentBundleId(), validNext.getId())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

            XCTAssertTrue(updater.setNextBundle(next: BundleInfo.ID_BUILTIN))
            var builtinReloadResolved = false
            let builtinReloadCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-builtin-next",
                methodName: "reload",
                options: [:],
                success: { _, _ in builtinReloadResolved = true },
                error: { error in XCTFail("Builtin pending reload must succeed, got: \(error?.message ?? "")") }
            ))
            plugin.reload(builtinReloadCall)

            XCTAssertTrue(builtinReloadResolved)
            XCTAssertEqual(plugin.reloadCalls, 3)
            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        }
    }

    /// Clearing a below-floor queue entry during a failing direct update must not suppress requeueing the download,
    /// whereas a replacement queued by next() must still be kept.
    func testDirectUpdateFailureStillRequeuesWhenReloadClearedBelowFloorQueue() throws {
        try withStoredBundle(version: "1.9.9") { updater, belowFloor in
            let validDownload = BundleInfo(
                id: UUID().uuidString,
                version: "2.2.0",
                status: .SUCCESS,
                downloaded: Date(),
                checksum: "download"
            )
            let appReplacement = BundleInfo(
                id: UUID().uuidString,
                version: "2.3.0",
                status: .SUCCESS,
                downloaded: Date(),
                checksum: "replacement"
            )
            try saveFixtureBundles([validDownload, appReplacement], in: updater)

            let plugin = ReloadTrackingPlugin()
            install(updater, into: plugin)
            XCTAssertTrue(updater.setNextBundle(next: belowFloor.getId()))

            var rejectionCodes: [String?] = []
            let rejectCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "reload-during-direct-update",
                methodName: "reload",
                options: [:],
                success: { _, _ in XCTFail("Reload must reject the below-floor bundle") },
                error: { error in rejectionCodes.append(error?.code) }
            ))
            plugin.onReloadCurrentBundle = {
                plugin.onReloadCurrentBundle = nil
                plugin.reload(rejectCall)
                return false
            }

            let clearedResult = plugin.applyDownloadedBundleForDirectUpdate(validDownload)

            XCTAssertEqual(clearedResult, .failed)
            XCTAssertEqual(rejectionCodes, ["VERSION_BELOW_NATIVE"])
            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

            var nextResolved = false
            let nextCall = try XCTUnwrap(CAPPluginCall(
                callbackId: "next-during-direct-update",
                methodName: "next",
                options: ["id": appReplacement.getId()],
                success: { _, _ in nextResolved = true },
                error: { error in XCTFail("next() must succeed, got: \(error?.message ?? "")") }
            ))
            plugin.onReloadCurrentBundle = {
                plugin.onReloadCurrentBundle = nil
                plugin.next(nextCall)
                return false
            }

            let replacementResult = plugin.applyDownloadedBundleForDirectUpdate(validDownload)

            XCTAssertEqual(replacementResult, .failedKeepingAppQueue)
            XCTAssertTrue(nextResolved)
            XCTAssertEqual(updater.getNextBundle()?.getId(), appReplacement.getId())
        }
    }

    private struct VersionFloorBundleFixture {
        let updater: StatsTrackingCapgoUpdater
        let belowFloor: BundleInfo
        let validA: BundleInfo
        let validB: BundleInfo
    }

    private func saveFixtureBundles(_ bundles: [BundleInfo], in updater: CapgoUpdater) throws {
        let dirs = try bundles.map { try updater.getBundleDirectory(id: $0.getId()) }
        addTeardownBlock {
            for (info, dir) in zip(bundles, dirs) {
                updater.saveBundleInfo(id: info.getId(), bundle: nil)
                try? FileManager.default.removeItem(at: dir)
            }
        }
        for (info, dir) in zip(bundles, dirs) {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try "<html>\(info.getVersionName())</html>".write(
                to: dir.appendingPathComponent("index.html"),
                atomically: true,
                encoding: .utf8
            )
            XCTAssertTrue(updater.saveBundleInfo(id: info.getId(), bundle: info))
        }
    }

    private func makeVersionFloorBundleFixture() throws -> VersionFloorBundleFixture {
        let updater = makeUpdater()
        updater.versionBuild = "2.0.0"
        updater.builtinMinimum = true
        let previousState = updater.captureResetState()
        let belowFloor = BundleInfo(id: UUID().uuidString, version: "1.9.9", status: .SUCCESS, downloaded: Date(), checksum: "old")
        let validA = BundleInfo(id: UUID().uuidString, version: "2.2.0", status: .SUCCESS, downloaded: Date(), checksum: "a")
        let validB = BundleInfo(id: UUID().uuidString, version: "2.3.0", status: .SUCCESS, downloaded: Date(), checksum: "b")
        try saveFixtureBundles([belowFloor, validA, validB], in: updater)
        addTeardownBlock {
            updater.restoreResetState(previousState)
        }
        return VersionFloorBundleFixture(updater: updater, belowFloor: belowFloor, validA: validA, validB: validB)
    }

    private func assertReloadRejectsBelowFloor(_ plugin: ReloadTrackingPlugin, callbackId: String) throws {
        var rejectionCodes: [String?] = []
        let rejectCall = try XCTUnwrap(CAPPluginCall(
            callbackId: callbackId,
            methodName: "reload",
            options: [:],
            success: { _, _ in XCTFail("Reload must reject below-floor bundle") },
            error: { error in rejectionCodes.append(error?.code) }
        ))
        plugin.reload(rejectCall)
        XCTAssertEqual(rejectionCodes, ["VERSION_BELOW_NATIVE"])
    }

    private func assertReloadSucceeds(_ plugin: ReloadTrackingPlugin, callbackId: String) throws {
        var resolved = false
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: callbackId,
            methodName: "reload",
            options: [:],
            success: { _, _ in resolved = true },
            error: { error in XCTFail("Reload must succeed, got: \(error?.message ?? "")") }
        ))
        plugin.reload(call)
        XCTAssertTrue(resolved)
    }

    private func assertNextSucceeds(_ plugin: ReloadTrackingPlugin, id: String, callbackId: String) throws {
        var resolved = false
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: callbackId,
            methodName: "next",
            options: ["id": id],
            success: { _, _ in resolved = true },
            error: { error in XCTFail("next(\(id)) must succeed, got: \(error?.message ?? "")") }
        ))
        plugin.next(call)
        XCTAssertTrue(resolved)
    }

    /// Snapshot restore discards preview-queued bundles, never revives a below-floor bundle cleared by reload,
    /// clears an ineligible below-floor snapshot, keeps an unchanged compatible snapshot, and restores an
    /// eligible snapshot emptied by reset.
    func testRestoreNextBundleSnapshotRespectsMutationsAndVersionFloor() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater

        // (A) Snapshot below-floor bundle, clear via reload(), then restore: stays cleared.
        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        XCTAssertTrue(updater.setNextBundle(next: fixture.belowFloor.getId()))
        let clearedSnapshot = updater.captureNextBundleId()
        XCTAssertEqual(clearedSnapshot, fixture.belowFloor.getId())

        try assertReloadRejectsBelowFloor(plugin, callbackId: "snapshot-reject-reload")
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        XCTAssertFalse(updater.restoreNextBundleSnapshot(previousNextBundleId: clearedSnapshot))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (B) Preview-queued validB over saved validA is discarded and validA is restored.
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        let validASnapshot = updater.captureNextBundleId()
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: validASnapshot))
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        // (C) Preview-queued validB with empty or absent snapshot is cleared.
        _ = updater.setNextBundle(next: Optional<String>.none)
        let emptySnapshot = updater.captureNextBundleId()
        XCTAssertNil(emptySnapshot)
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: emptySnapshot))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (D) Below-floor snapshot with no intervening mutation is cleared.
        XCTAssertTrue(updater.setNextBundle(next: fixture.belowFloor.getId()))
        let belowFloorSnapshot = updater.captureNextBundleId()
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: belowFloorSnapshot))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (E) Unchanged compatible snapshot stays queued.
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        let unchangedSnapshot = updater.captureNextBundleId()
        XCTAssertFalse(updater.restoreNextBundleSnapshot(previousNextBundleId: unchangedSnapshot))
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        // (F) reset() clearing the queue restores eligible validA.
        updater.prepareResetStateForTransition()
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: unchangedSnapshot))
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        // (G) Below-floor bundle rejected by reload() stays cleared even if builtinMinimum is later disabled.
        XCTAssertTrue(updater.setNextBundle(next: fixture.belowFloor.getId()))
        let rejectedSnapshot = updater.captureNextBundleId()
        try assertReloadRejectsBelowFloor(plugin, callbackId: "snapshot-reject-persist")
        updater.builtinMinimum = false
        XCTAssertFalse(updater.restoreNextBundleSnapshot(previousNextBundleId: rejectedSnapshot))
        updater.builtinMinimum = true
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (H) Pre-preview ERROR bundle is captured by raw ID and cleared on restore.
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.ERROR.storedValue)
        ))
        let erroredSnapshot = updater.captureNextBundleId()
        XCTAssertEqual(erroredSnapshot, fixture.validA.getId())
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: erroredSnapshot))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
    }

    /// Restoring a pre-preview snapshot normalizes non-current bundles to PENDING and emits setNext
    /// only when an eligible non-current bundle actually changes the queue slot.
    func testRestoreNextBundleSnapshotNormalizesPendingStatusAndEmitsSetNext() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        _ = try isolatePreviewDefaultsAndSnapshot()

        var setNextEvents: [String] = []
        updater.notifyListeners = { event, data in
            if event == "setNext",
               let bundle = data["bundle"] as? [String: Any],
               let id = bundle["id"] as? String {
                setNextEvents.append(id)
            }
        }

        // (a) Restoring a SUCCESS bundle over preview-queued validB resets status to PENDING and emits setNext.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.SUCCESS.storedValue)
        ))
        let snapshotA = updater.captureNextBundleId()
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        setNextEvents.removeAll()
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: snapshotA))
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        XCTAssertEqual(updater.getBundleInfo(id: fixture.validA.getId()).getStatus(), BundleStatus.PENDING.storedValue)
        XCTAssertEqual(setNextEvents, [fixture.validA.getId()])

        // (b) Unchanged slot whose status became SUCCESS during preview resets to PENDING without emitting setNext.
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.SUCCESS.storedValue)
        ))
        setNextEvents.removeAll()
        XCTAssertFalse(updater.restoreNextBundleSnapshot(previousNextBundleId: snapshotA))
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        XCTAssertEqual(updater.getBundleInfo(id: fixture.validA.getId()).getStatus(), BundleStatus.PENDING.storedValue)
        XCTAssertTrue(setNextEvents.isEmpty)

        // (c) Unchanged current running SUCCESS bundle is never demoted to PENDING and does not emit setNext.
        XCTAssertTrue(updater.set(id: fixture.validA.getId()))
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.SUCCESS.storedValue)
        ))
        UserDefaults.standard.set(fixture.validA.getId(), forKey: "nextVersion")
        setNextEvents.removeAll()
        XCTAssertFalse(updater.restoreNextBundleSnapshot(previousNextBundleId: snapshotA))
        XCTAssertEqual(updater.getBundleInfo(id: fixture.validA.getId()).getStatus(), BundleStatus.SUCCESS.storedValue)
        XCTAssertTrue(setNextEvents.isEmpty)

        // (d) Clearing an ineligible (below-floor) snapshot does not emit setNext.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        XCTAssertTrue(updater.setNextBundle(next: fixture.belowFloor.getId()))
        let belowFloorSnapshot = updater.captureNextBundleId()
        setNextEvents.removeAll()
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: belowFloorSnapshot))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        XCTAssertTrue(setNextEvents.isEmpty)

        // (e) Restoring builtin over preview-queued validB emits setNext even while builtin is current SUCCESS.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        UserDefaults.standard.set(BundleInfo.ID_BUILTIN, forKey: "nextVersion")
        let builtinSnapshot = updater.captureNextBundleId()
        XCTAssertEqual(builtinSnapshot, BundleInfo.ID_BUILTIN)
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        setNextEvents.removeAll()
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: builtinSnapshot))
        XCTAssertTrue(updater.getNextBundle()?.isBuiltin() ?? false)
        XCTAssertEqual(setNextEvents, [BundleInfo.ID_BUILTIN])

        // (f) Restoring current running SUCCESS bundle over preview-queued validB keeps SUCCESS and emits setNext.
        XCTAssertTrue(updater.set(id: fixture.validA.getId()))
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.SUCCESS.storedValue)
        ))
        UserDefaults.standard.set(fixture.validA.getId(), forKey: "nextVersion")
        let currentSuccessSnapshot = updater.captureNextBundleId()
        XCTAssertEqual(currentSuccessSnapshot, fixture.validA.getId())
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        setNextEvents.removeAll()
        XCTAssertTrue(updater.restoreNextBundleSnapshot(previousNextBundleId: currentSuccessSnapshot))
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        XCTAssertEqual(updater.getBundleInfo(id: fixture.validA.getId()).getStatus(), BundleStatus.SUCCESS.storedValue)
        XCTAssertEqual(setNextEvents, [fixture.validA.getId()])
    }

    #if CAPGO_UPDATER_PREVIEW
    private func beginPreviewForTest(
        _ plugin: ReloadTrackingPlugin,
        updater: StatsTrackingCapgoUpdater,
        queuedBundleId: String?
    ) {
        plugin.previewSessionEnabled = false
        updater.previewSession = false
        _ = updater.setNextBundle(next: queuedBundleId)
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        plugin.activatePreviewSessionState()
    }

    /// Exercises real preview entry and exit paths for startup rejection, preview-queued discard,
    /// pre-activation live changes, ineligible snapshots, reset, and shake-menu switch.
    func testPreviewExitDoesNotReviveBelowFloorBundleClearedByReloadOrOverwriteQueuedReplacement() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        _ = try isolatePreviewDefaultsAndSnapshot()
        let validC = BundleInfo(id: UUID().uuidString, version: "2.4.0", status: .SUCCESS, downloaded: Date(), checksum: "c")
        try saveFixtureBundles([validC], in: updater)

        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        plugin.allowPreview = true
        plugin.allowResetTransitions = true

        // (A) Startup race: preview snapshots below-floor bundle before activation, reload() rejects and clears it,
        // then preview activates and exits without reviving it (even if builtinMinimum is later disabled).
        XCTAssertTrue(updater.setNextBundle(next: fixture.belowFloor.getId()))
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        try assertReloadRejectsBelowFloor(plugin, callbackId: "preview-startup-reject")
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        plugin.activatePreviewSessionState()
        updater.builtinMinimum = false
        plugin.clearPreviewSessionBecauseDisabled()
        updater.builtinMinimum = true
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (B) Preview next(validB) with validA saved is discarded on exit and live reload activates validA.
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        try assertNextSucceeds(plugin, id: fixture.validB.getId(), callbackId: "preview-next-b")
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        updater.previewSession = false
        try assertReloadSucceeds(plugin, callbackId: "live-reload-a")
        XCTAssertEqual(updater.getCurrentBundleId(), fixture.validA.getId())

        // (C) Preview next(validB) with empty queue is cleared on exit and live reload stays builtin.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: nil)
        try assertNextSucceeds(plugin, id: fixture.validB.getId(), callbackId: "preview-next-b-empty")
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        updater.previewSession = false
        try assertReloadSucceeds(plugin, callbackId: "live-reload-builtin")
        XCTAssertTrue(updater.getCurrentBundle().isBuiltin())

        // (D) Live next(validB) in startup window before activation survives preview next(validC).
        plugin.previewSessionEnabled = false
        updater.previewSession = false
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        try assertNextSucceeds(plugin, id: fixture.validB.getId(), callbackId: "live-next-b-pre-activation")
        plugin.activatePreviewSessionState()
        try assertNextSucceeds(plugin, id: validC.getId(), callbackId: "preview-next-c")
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validB.getId())

        // (E) Second activation while already active must not adopt preview-queued validB.
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        try assertNextSucceeds(plugin, id: fixture.validB.getId(), callbackId: "preview-switch-next-b")
        plugin.activatePreviewSessionState()
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        // (F) Below-floor and pre-preview ERROR snapshots are cleared on exit.
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.belowFloor.getId())
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.ERROR.storedValue)
        ))
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (G) reset() and shake-menu channel switch restore validA, while reset() after below-floor stays empty.
        XCTAssertTrue(updater.saveBundleInfo(
            id: fixture.validA.getId(),
            bundle: fixture.validA.setStatus(status: BundleStatus.SUCCESS.storedValue)
        ))
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        XCTAssertTrue(plugin._reset(toLastSuccessful: false, usePendingBundle: false))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        XCTAssertTrue(plugin.queueDownloadedBundleFromShakeMenu(fixture.validB))
        XCTAssertTrue(plugin.activateAndReloadBundleFromShakeMenu(fixture.validB))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.belowFloor.getId())
        XCTAssertTrue(plugin._reset(toLastSuccessful: false, usePendingBundle: false))
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
    }

    /// setPreview and setPreviewFromShakeMenu must capture the queue before reload so a next() call
    /// issued while the preview page loads cannot overwrite the live snapshot.
    func testSetPreviewAndShakeMenuIgnoreNextBundleQueuedDuringReload() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        _ = try isolatePreviewDefaultsAndSnapshot()
        let previewBundle = BundleInfo(id: UUID().uuidString, version: "2.5.0", status: .SUCCESS, downloaded: Date(), checksum: "p")
        try saveFixtureBundles([previewBundle], in: updater)

        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        plugin.allowPreview = true
        plugin.allowResetTransitions = true
        _ = plugin.recordPreviewBundle(previewBundle)

        let injectNextB: () -> Void = {
            plugin.onReloadCurrentBundle = {
                plugin.onReloadCurrentBundle = nil
                var resolved = false
                if let nextCall = CAPPluginCall(
                    callbackId: "preview-reload-next-b",
                    methodName: "next",
                    options: ["id": fixture.validB.getId()],
                    success: { _, _ in resolved = true },
                    error: { error in XCTFail("next(validB) must succeed, got: \(error?.message ?? "")") }
                ) {
                    plugin.next(nextCall)
                }
                XCTAssertTrue(resolved)
                return true
            }
        }

        let runSetPreview: (String, String?) throws -> Void = { callbackId, savedId in
            XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
            _ = updater.setNextBundle(next: savedId)
            updater.previewSession = false
            injectNextB()
            let done = self.expectation(description: callbackId)
            let call = try XCTUnwrap(CAPPluginCall(
                callbackId: callbackId,
                methodName: "setPreview",
                options: ["id": previewBundle.getId()],
                success: { _, _ in done.fulfill() },
                error: { error in
                    XCTFail("setPreview must succeed, got: \(error?.message ?? "")")
                    done.fulfill()
                }
            ))
            plugin.setPreview(call)
            self.wait(for: [done], timeout: 5)
            XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        }

        try runSetPreview("set-preview-saved-a", fixture.validA.getId())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        try runSetPreview("set-preview-empty", nil)
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        updater.previewSession = false
        injectNextB()
        XCTAssertTrue(plugin.setPreviewFromShakeMenu(id: previewBundle.getId()))
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        _ = updater.setNextBundle(next: Optional<String>.none)
        updater.previewSession = false
        injectNextB()
        XCTAssertTrue(plugin.setPreviewFromShakeMenu(id: previewBundle.getId()))
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
    }

    private func verifyThreeWayExitRace(
        callbackId: String,
        trigger: (ReloadTrackingPlugin, BundleInfo) throws -> Void
    ) throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        _ = try isolatePreviewDefaultsAndSnapshot()
        let previewBundle = BundleInfo(id: UUID().uuidString, version: "2.5.0", status: .SUCCESS, downloaded: Date(), checksum: "p")
        try saveFixtureBundles([previewBundle], in: updater)

        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        plugin.allowPreview = true
        plugin.allowResetTransitions = true
        _ = plugin.recordPreviewBundle(previewBundle)

        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        plugin.onReloadCurrentBundle = {
            plugin.onReloadCurrentBundle = nil
            XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
            XCTAssertFalse(plugin.previewSessionEnabled)
            XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
            XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
            XCTAssertEqual(
                UserDefaults.standard.string(forKey: "CapacitorUpdater.previewPreviousNextBundle"),
                fixture.validA.getId()
            )
            return true
        }

        try trigger(plugin, previewBundle)

        XCTAssertEqual(
            UserDefaults.standard.string(forKey: "CapacitorUpdater.previewPreviousNextBundle"),
            fixture.validA.getId()
        )
        plugin.activatePreviewSessionState()
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        updater.previewSession = false
        try assertReloadSucceeds(plugin, callbackId: "\(callbackId)-live-reload")
        XCTAssertEqual(updater.getCurrentBundleId(), fixture.validA.getId())
    }

    /// If an active preview session exits while setPreview or setPreviewFromShakeMenu is reloading,
    /// activation must recapture the queue instead of wiping a newer session's saved live queue.
    func testSetPreviewAndShakeMenuRecaptureQueueWhenActiveSessionExitsDuringReload() throws {
        try verifyThreeWayExitRace(callbackId: "set-preview-three-way-exit") { plugin, previewBundle in
            let done = self.expectation(description: "set-preview-three-way-exit")
            let call = try XCTUnwrap(CAPPluginCall(
                callbackId: "set-preview-three-way-exit",
                methodName: "setPreview",
                options: ["id": previewBundle.getId()],
                success: { _, _ in done.fulfill() },
                error: { error in
                    XCTFail("setPreview must succeed, got: \(error?.message ?? "")")
                    done.fulfill()
                }
            ))
            plugin.setPreview(call)
            self.wait(for: [done], timeout: 5)
        }

        try verifyThreeWayExitRace(callbackId: "shake-menu-three-way-exit") { plugin, previewBundle in
            XCTAssertTrue(plugin.setPreviewFromShakeMenu(id: previewBundle.getId()))
        }
    }

    /// Preview exit must emit setNext when restoring builtin over a preview-queued bundle
    /// and must release plugin.nextBundleLock before notifying listeners.
    func testPreviewExitEmitsSetNextForRestoredBuiltinOutsideNextBundleLock() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        _ = try isolatePreviewDefaultsAndSnapshot()

        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        plugin.allowPreview = true
        plugin.allowResetTransitions = true

        var setNextEvents: [String] = []
        var lockAvailableStates: [Bool] = []
        updater.notifyListeners = { event, data in
            guard event == "setNext",
                  let bundle = data["bundle"] as? [String: Any],
                  let id = bundle["id"] as? String else {
                return
            }
            let acquired = plugin.nextBundleLock.try()
            if acquired {
                plugin.nextBundleLock.unlock()
            }
            setNextEvents.append(id)
            lockAvailableStates.append(acquired)
        }

        // (1) leavePreviewSessionFromShakeMenu restores builtin over preview-queued validB.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: BundleInfo.ID_BUILTIN)
        try assertNextSucceeds(plugin, id: fixture.validB.getId(), callbackId: "preview-builtin-next-b")
        setNextEvents.removeAll()
        lockAvailableStates.removeAll()
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertTrue(updater.getNextBundle()?.isBuiltin() ?? false)
        XCTAssertEqual(setNextEvents, [BundleInfo.ID_BUILTIN])
        XCTAssertEqual(lockAvailableStates, [true])

        // (2) clearPreviewSessionBecauseDisabled restores validA over preview-queued validB outside nextBundleLock.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        beginPreviewForTest(plugin, updater: updater, queuedBundleId: fixture.validA.getId())
        try assertNextSucceeds(plugin, id: fixture.validB.getId(), callbackId: "preview-disabled-next-b")
        setNextEvents.removeAll()
        lockAvailableStates.removeAll()
        plugin.clearPreviewSessionBecauseDisabled()
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        XCTAssertEqual(setNextEvents, [fixture.validA.getId()])
        XCTAssertEqual(lockAvailableStates, [true])
    }

    /// Overlapping preparePreviewFallbackIfNeeded() must neither clear nor overwrite an active
    /// session's saved next bundle ID when channel snapshot persistence fails or succeeds late.
    func testOverlappingPrepareFailureDoesNotClearActivePreviewSavedNextBundle() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        let snapshotFile = try isolatePreviewDefaultsAndSnapshot()
        let fileManager = FileManager.default
        let defaults = UserDefaults.standard

        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        plugin.allowPreview = true
        plugin.allowResetTransitions = true

        // (1) Session B's channel snapshot write fails after Session A activates: keep A's saved ID.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        let savedChannelSnapshotData = fileManager.fileExists(atPath: snapshotFile.path)
            ? try Data(contentsOf: snapshotFile)
            : nil
        defer {
            try? fileManager.removeItem(at: snapshotFile)
            if let savedChannelSnapshotData {
                try? savedChannelSnapshotData.write(to: snapshotFile, options: .atomic)
            }
        }
        updater.onSetPreviewFallback = {
            plugin.activatePreviewSessionState()
            try? fileManager.removeItem(at: snapshotFile)
            try? fileManager.createDirectory(at: snapshotFile, withIntermediateDirectories: true)
        }
        XCTAssertFalse(plugin.preparePreviewFallbackIfNeeded())
        XCTAssertEqual(
            defaults.string(forKey: "CapacitorUpdater.previewPreviousNextBundle"),
            fixture.validA.getId()
        )
        try? fileManager.removeItem(at: snapshotFile)
        if let savedChannelSnapshotData {
            try savedChannelSnapshotData.write(to: snapshotFile, options: .atomic)
        }
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        // (2) Session B overlaps Session A activation and succeeds: do not overwrite A's saved ID.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        updater.onSetPreviewFallback = {
            plugin.activatePreviewSessionState()
            XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        }
        XCTAssertTrue(plugin.preparePreviewFallbackIfNeeded())
        XCTAssertEqual(
            defaults.string(forKey: "CapacitorUpdater.previewPreviousNextBundle"),
            fixture.validA.getId()
        )
        XCTAssertTrue(plugin.leavePreviewSessionFromShakeMenu())
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())

        // (3) With no active session, failing channel snapshot write leaves no saved next bundle ID.
        plugin.previewSessionEnabled = false
        updater.previewSession = false
        defaults.removeObject(forKey: "CapacitorUpdater.previewPreviousNextBundle")
        XCTAssertTrue(updater.setNextBundle(next: fixture.validA.getId()))
        try? fileManager.removeItem(at: snapshotFile)
        try fileManager.createDirectory(at: snapshotFile, withIntermediateDirectories: true)
        XCTAssertFalse(plugin.preparePreviewFallbackIfNeeded())
        XCTAssertNil(defaults.string(forKey: "CapacitorUpdater.previewPreviousNextBundle"))
    }
    #endif

    /// Upgrading from a preview-enabled build to a stripped build must discard a preview-queued bundle
    /// and restore an eligible saved live bundle (or clear the queue when none or below-floor).
    func testLegacyPreviewCleanupDiscardsPreviewQueuedBundleAndRestoresSavedLiveBundle() throws {
        let fixture = try makeVersionFloorBundleFixture()
        let updater = fixture.updater
        _ = try isolatePreviewDefaultsAndSnapshot()
        let plugin = ReloadTrackingPlugin()
        install(updater, into: plugin)
        let defaults = UserDefaults.standard

        var setNextEvents: [String] = []
        var lockAvailableStates: [Bool] = []
        updater.notifyListeners = { event, data in
            guard event == "setNext",
                  let bundle = data["bundle"] as? [String: Any],
                  let id = bundle["id"] as? String else {
                return
            }
            let acquired = plugin.nextBundleLock.try()
            if acquired {
                plugin.nextBundleLock.unlock()
            }
            setNextEvents.append(id)
            lockAvailableStates.append(acquired)
        }

        // (1) Eligible saved live bundle validA replaces preview-queued validB and session keys are removed.
        defaults.set(true, forKey: "CapacitorUpdater.previewSession")
        defaults.set(BundleInfo.ID_BUILTIN, forKey: "previewFallbackVersion")
        defaults.set(fixture.validA.getId(), forKey: "CapacitorUpdater.previewPreviousNextBundle")
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        setNextEvents.removeAll()
        lockAvailableStates.removeAll()
        plugin.cleanupLegacySessionIfNeeded()
        XCTAssertEqual(updater.getNextBundle()?.getId(), fixture.validA.getId())
        XCTAssertEqual(setNextEvents, [fixture.validA.getId()])
        XCTAssertEqual(lockAvailableStates, [true])
        XCTAssertFalse(defaults.bool(forKey: "CapacitorUpdater.previewSession"))
        XCTAssertNil(defaults.string(forKey: "CapacitorUpdater.previewPreviousNextBundle"))

        // (2) Absent saved live bundle clears preview-queued validB.
        defaults.set(true, forKey: "CapacitorUpdater.previewSession")
        defaults.set(BundleInfo.ID_BUILTIN, forKey: "previewFallbackVersion")
        defaults.removeObject(forKey: "CapacitorUpdater.previewPreviousNextBundle")
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        plugin.cleanupLegacySessionIfNeeded()
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (3) Below-floor saved live bundle clears preview-queued validB without reviving the old bundle.
        defaults.set(true, forKey: "CapacitorUpdater.previewSession")
        defaults.set(BundleInfo.ID_BUILTIN, forKey: "previewFallbackVersion")
        defaults.set(fixture.belowFloor.getId(), forKey: "CapacitorUpdater.previewPreviousNextBundle")
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        plugin.cleanupLegacySessionIfNeeded()
        XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)

        // (4) Saved builtin bundle replaces preview-queued validB, emits setNext, and notifies outside nextBundleLock.
        XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))
        defaults.set(true, forKey: "CapacitorUpdater.previewSession")
        defaults.set(BundleInfo.ID_BUILTIN, forKey: "previewFallbackVersion")
        defaults.set(BundleInfo.ID_BUILTIN, forKey: "CapacitorUpdater.previewPreviousNextBundle")
        XCTAssertTrue(updater.setNextBundle(next: fixture.validB.getId()))
        setNextEvents.removeAll()
        lockAvailableStates.removeAll()
        plugin.cleanupLegacySessionIfNeeded()
        XCTAssertTrue(updater.getNextBundle()?.isBuiltin() ?? false)
        XCTAssertEqual(setNextEvents, [BundleInfo.ID_BUILTIN])
        XCTAssertEqual(lockAvailableStates, [true])
    }

    /// Manual set reports its policy rejection without reloading or reporting duplicate telemetry.
    func testManualSetReportsVersionFloorRejection() throws {
        try withStoredBundle(version: "1.9.9") { updater, bundle in
            let previousState = updater.captureResetState()
            let plugin = ReloadTrackingPlugin()
            install(updater, into: plugin)
            var messages: [String] = []
            var codes: [String?] = []
            let call = try XCTUnwrap(CAPPluginCall(
                callbackId: "set-version-floor",
                methodName: "set",
                options: ["id": bundle.getId()],
                success: { _, _ in XCTFail("Set must reject the old bundle") },
                error: { error in
                    messages.append(error?.message ?? "")
                    codes.append(error?.code)
                }
            ))

            for status in [BundleStatus.SUCCESS, BundleStatus.ERROR] {
                XCTAssertTrue(updater.saveBundleInfo(id: bundle.getId(), bundle: bundle.setStatus(status: status.storedValue)))
                plugin.set(call)
                XCTAssertEqual(updater.getBundleInfo(id: bundle.getId()).getStatus(), status.storedValue)
            }

            XCTAssertEqual(messages, Array(repeating: "Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum)", count: 2))
            XCTAssertEqual(codes, ["VERSION_BELOW_NATIVE", "VERSION_BELOW_NATIVE"])
            XCTAssertEqual(plugin.reloadCalls, 0)
            XCTAssertEqual(updater.captureResetState().currentBundlePath, previousState.currentBundlePath)
            XCTAssertEqual(updater.sentStatsActions, ["version_below_native"])
        }
    }

    /// Below-native metadata cannot hide a genuinely missing bundle behind a version-floor error.
    func testManualSetReportsMissingBundleInsteadOfVersionFloor() throws {
        try withStoredBundle(version: "1.9.9") { updater, bundle in
            try FileManager.default.removeItem(at: updater.getBundleDirectory(id: bundle.getId()).appendingPathComponent("index.html"))
            let plugin = ReloadTrackingPlugin()
            install(updater, into: plugin)
            var messages: [String] = []
            var codes: [String?] = []
            let call = try XCTUnwrap(CAPPluginCall(
                callbackId: "set-missing-bundle",
                methodName: "set",
                options: ["id": bundle.getId()],
                success: { _, _ in XCTFail("Set must reject the missing bundle") },
                error: { error in
                    messages.append(error?.message ?? "")
                    codes.append(error?.code)
                }
            ))

            plugin.set(call)

            XCTAssertEqual(messages, ["Update failed, id \(bundle.getId()) doesn't exist"])
            XCTAssertEqual(codes, [nil])
            XCTAssertEqual(plugin.reloadCalls, 0)
            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertEqual(updater.sentStatsActions, ["set_fail"])
        }
    }

    /// Duplicate reporting is suppressed without caching validation or hiding changes to the native floor or opt-out.
    func testVersionFloorStatsFollowPolicyChanges() throws {
        let updater = makeUpdater()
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

    /// Both activation entry points accept stored bundles at or above the native version.
    func testStoredBundleActivationAcceptsEqualOrNewerVersions() throws {
        for version in ["2.0.0", "2.0.1"] {
            try withStoredBundle(version: version) { updater, bundle in
                XCTAssertTrue(updater.set(id: bundle.getId()))
                XCTAssertEqual(updater.getCurrentBundleId(), bundle.getId())
                updater.prepareResetStateForTransition()
                XCTAssertTrue(updater.stagePendingReload(bundle: bundle))
                XCTAssertEqual(updater.getCurrentBundleId(), bundle.getId())
            }
        }
    }

    /// Independent web versioning still works when the app explicitly disables the version floor.
    func testStoredBundleActivationAllowsExplicitOptOut() throws {
        try withStoredBundle(version: "1.9.9") { updater, bundle in
            updater.builtinMinimum = false
            XCTAssertTrue(updater.set(id: bundle.getId()))
            XCTAssertEqual(updater.getCurrentBundleId(), bundle.getId())
            updater.prepareResetStateForTransition()
            XCTAssertTrue(updater.stagePendingReload(bundle: bundle))
            XCTAssertEqual(updater.getCurrentBundleId(), bundle.getId())
        }
    }

    /// A rejected pending update must not prevent the app from resetting to its builtin bundle.
    func testBuiltinResetClearsRejectedPendingBundle() throws {
        try withStoredBundle(version: "1.9.9") { updater, bundle in
            XCTAssertTrue(updater.setNextBundle(next: bundle.getId()))
            XCTAssertFalse(updater.stagePendingReload(bundle: bundle))

            XCTAssertTrue(updater.set(id: BundleInfo.ID_BUILTIN))

            XCTAssertTrue(updater.getCurrentBundle().isBuiltin())
            XCTAssertTrue(updater.getNextBundle()?.isUnknown() ?? true)
        }
    }

    /// Restoring a WebView's previous bundle after a failed transition is not a new activation.
    func testFailedReloadCanRestoreAnExistingOlderBundle() throws {
        try withStoredBundle(version: "1.9.9") { updater, bundle in
            updater.restoreCurrentBundle(bundle)

            XCTAssertEqual(updater.getCurrentBundleId(), bundle.getId())
            XCTAssertTrue(updater.sentStatsActions.isEmpty)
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
