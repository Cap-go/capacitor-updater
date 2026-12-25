/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation
import Capacitor
import UIKit
import WebKit

/**
 * Please read the Capacitor iOS Plugin Development Guide
 * here: https://capacitorjs.com/docs/plugins/ios
 */
@objc(CapacitorUpdaterPlugin)
public class CapacitorUpdaterPlugin: CAPPlugin, CAPBridgedPlugin {
    lazy var logger: Logger = {
        // Default to true for OS logging. In test environments without a bridge,
        // this will default to true. In production, it reads from config.
        let osLogging: Bool
        if self.bridge != nil {
            osLogging = getConfig().getBoolean("osLogging", true)
        } else {
            osLogging = true
        }
        let options = Logger.Options(useSyslog: osLogging)
        return Logger(withTag: "✨  CapgoUpdater", options: options)
    }()

    public let identifier = "CapacitorUpdaterPlugin"
    public let jsName = "CapacitorUpdater"
    public let pluginMethods: [CAPPluginMethod] = {
        var methods: [CAPPluginMethod] = [
            CAPPluginMethod(name: "download", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setUpdateUrl", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setStatsUrl", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setChannelUrl", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "set", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "list", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "delete", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setBundleError", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "reset", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "current", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "reload", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "notifyAppReady", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setMultiDelay", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "cancelDelay", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "getLatest", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "getMissingBundleFiles", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "getBundleDownloadSize", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "triggerUpdateCheck", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setChannel", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "unsetChannel", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "reportWebViewError", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "getChannel", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "listChannels", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setCustomId", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "getDeviceId", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "getPluginVersion", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "next", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "isAutoUpdateEnabled", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "getBuiltinVersion", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "isAutoUpdateAvailable", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "getNextBundle", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "getFailedUpdate", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "isShakeMenuEnabled", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "isShakeChannelSelectorEnabled", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "resetPreview", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "getAppId", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setAppId", returnType: CAPPluginReturnPromise),
            // App Store update methods
            CAPPluginMethod(name: "getAppUpdateInfo", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "openAppStore", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "performImmediateUpdate", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "startFlexibleUpdate", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "completeFlexibleUpdate", returnType: CAPPluginReturnPromise)
        ]
        #if CAPGO_UPDATER_PREVIEW
        methods.append(contentsOf: [
            CAPPluginMethod(name: "startPreviewSession", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "listPreviews", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setPreview", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "deletePreview", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "checkPreviewUpdate", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "updatePreview", returnType: CAPPluginReturnPromise)
        ])
        #endif
        #if CAPGO_UPDATER_SHAKE_MENU
        methods.append(contentsOf: [
            CAPPluginMethod(name: "setShakeMenu", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setShakeChannelSelector", returnType: CAPPluginReturnPromise)
        ])
        #endif
        return methods
    }()
    public var implementation = CapgoUpdater()

    deinit {
        implementation.shutdown()
    }
    private let pluginVersion: String = "8.54.11"
    private let launchStartedAtMs = Int64(Date().timeIntervalSince1970 * 1000)
    static let updateUrlDefault = "https://plugin.capgo.app/updates"
    static let statsUrlDefault = "https://plugin.capgo.app/stats"
    static let channelUrlDefault = "https://plugin.capgo.app/channel_self"
    // Stats action for a failed update check (offline, timeout, unreadable response, 429 block).
    // Nothing was downloaded, so it is reported apart from download_fail.
    static let updateCheckErrorAction = "update_check_error"
    static let updaterEvent = "updaterEvent"
    // Deprecated alias emitted next to breakingAvailable; not forwarded to avoid duplicates.
    static let deprecatedMajorAvailableEvent = "majorAvailable"
    static let autoUpdateModeOff = "off"
    static let autoUpdateModeBackground = "atBackground"
    static let autoUpdateModeInstall = "atInstall"
    static let autoUpdateModeLaunch = "onLaunch"
    static let autoUpdateModeAlways = "always"
    static let autoUpdateModeOnlyDownload = "onlyDownload"
    static let shakeMenuGestureShake = "shake"
    static let shakeMenuGestureThreeFingerPinch = "threeFingerPinch"
    #if CAPGO_UPDATER_PREVIEW
    static let previewLoaderTimeoutMs = 60000
    #endif
    private let keepUrlPathFlagKey = "__capgo_keep_url_path_after_reload"
    private let customIdDefaultsKey = "CapacitorUpdater.customId"
    private let updateUrlDefaultsKey = "CapacitorUpdater.updateUrl"
    private let statsUrlDefaultsKey = "CapacitorUpdater.statsUrl"
    private let channelUrlDefaultsKey = "CapacitorUpdater.channelUrl"
    let defaultChannelDefaultsKey = "CapacitorUpdater.defaultChannel"
    static let defaultChannelFromSetChannelStorageKey = "CapacitorUpdater.defaultChannelFromSetChannel"
    let defaultChannelFromSetChannelDefaultsKey = CapacitorUpdaterPlugin.defaultChannelFromSetChannelStorageKey
    private let lastFailedBundleDefaultsKey = "CapacitorUpdater.lastFailedBundle"
    private let lastVersionOsDefaultsKey = "CapacitorUpdater.lastVersionOs"
    private let lastVersionBuildDefaultsKey = "CapacitorUpdater.lastVersionBuild"
    private let lastVersionCodeDefaultsKey = "CapacitorUpdater.lastVersionCode"
    private let osVersionChangedAction = "os_version_changed"
    private let nativeAppVersionChangedAction = "native_app_version_changed"
    let previewPreviousNextBundleDefaultsKey = "CapacitorUpdater.previewPreviousNextBundle"
    let previewPreviousAppIdDefaultsKey = "CapacitorUpdater.previewPreviousAppId"
    let previewPreviousDefaultChannelDefaultsKey = "CapacitorUpdater.previewPreviousDefaultChannel"
    let previewPreviousDefaultChannelWasSetDefaultsKey = "CapacitorUpdater.previewPreviousDefaultChannelWasSet"
    #if CAPGO_UPDATER_PREVIEW
    let previewSessionDefaultsKey = "CapacitorUpdater.previewSession"
    let previewPreviousShakeMenuDefaultsKey = "CapacitorUpdater.previewPreviousShakeMenu"
    let previewPreviousShakeChannelSelectorDefaultsKey = "CapacitorUpdater.previewPreviousShakeChannelSelector"
    let previewAppIdDefaultsKey = "CapacitorUpdater.previewAppId"
    let previewPayloadUrlDefaultsKey = "CapacitorUpdater.previewPayloadUrl"
    let previewNameDefaultsKey = "CapacitorUpdater.previewName"
    let previewSourceDefaultsKey = "CapacitorUpdater.previewSource"
    let previewSessionsDefaultsKey = "CapacitorUpdater.previewSessions"
    let previewSessionAlertPendingDefaultsKey = "CapacitorUpdater.previewSessionAlertPending"
    #endif
    private let defaultChannelInstallMarkerDefaultsKey = "CapacitorUpdater.defaultChannelInstallMarkerCreated"
    private let defaultChannelInstallMarkerFilename = "CapacitorUpdater.defaultChannelInstallMarker"
    private let defaultChannelStateFilename = "CapacitorUpdater.defaultChannelState"
    private let defaultChannelPreviewSnapshotFilename = "CapacitorUpdater.defaultChannelPreviewSnapshot"
    #if CAPGO_UPDATER_PREVIEW
    let previewDeepLinkScheme = "capgo"
    let previewDeepLinkRootComponent = "preview"
    let previewDeepLinkChannelComponent = "channel"
    let previewDeepLinkBundleComponent = "bundle"
    let previewPathSeparator = Character(UnicodeScalar(UInt8(47)))
    #endif
    // Note: DELAY_CONDITION_PREFERENCES is now defined in DelayUpdateUtils.DELAY_CONDITION_PREFERENCES
    var updateUrl = ""
    private var backgroundTasksByCheckGeneration: [UInt64: UIBackgroundTaskIdentifier] = [:]
    private let backgroundTaskRegistryLock = NSLock()
    private var currentVersionNative = CapgoSemanticVersion(major: 0, minor: 0, patch: 0)
    private var currentBuildVersion: String = "0"
    private var autoUpdate = false
    private var autoUpdateMode = CapacitorUpdaterPlugin.autoUpdateModeOff
    private var launchStartReported = false
    private var launchReadyReported = false
    private var launchTimeoutReported = false
    private let launchReportLock = NSLock()
    var appReadyTimeout = 10000
    private var appReadyCheck: DispatchWorkItem?
    // Between appMovedToBackground and appMovedToForeground (main thread). A suspended page cannot
    // call notifyAppReady, so the rollback check waits for the fresh one armed by the next foreground.
    private var appInBackground = false
    private var resetWhenUpdate = true
    private var directUpdate = false
    private var directUpdateMode: String = "false"
    private var wasRecentlyInstalledOrUpdated = false
    private var onLaunchDirectUpdateUsed = false
    private var autoSplashscreen = false
    private var autoSplashscreenLoader = false
    private var autoSplashscreenTimeout = 10000
    private var autoSplashscreenTimeoutWorkItem: DispatchWorkItem?
    private var splashscreenLoaderView: UIActivityIndicatorView?
    private var splashscreenLoaderContainer: UIView?
    #if CAPGO_UPDATER_PREVIEW
    var previewTransitionLoaderView: UIActivityIndicatorView?
    var previewTransitionLoaderContainer: UIView?
    var previewTransitionLoaderTimeoutWorkItem: DispatchWorkItem?
    var previewTransitionLoaderRequested = false
    #endif
    private let splashscreenPluginName = "SplashScreen"
    private let splashscreenRetryDelayMilliseconds = 100
    private let splashscreenMaxRetries = 20
    private let splashscreenTimeoutStateLock = NSLock()
    private var splashscreenTimeoutGeneration = 0
    private var splashscreenTimedOut = false
    private var autoSplashscreenTimedOut: Bool {
        get {
            splashscreenTimeoutStateLock.lock()
            defer { splashscreenTimeoutStateLock.unlock() }
            return splashscreenTimedOut
        }
        set {
            splashscreenTimeoutStateLock.lock()
            defer { splashscreenTimeoutStateLock.unlock() }
            splashscreenTimedOut = newValue
        }
    }
    private var splashscreenInvocationToken = 0
    private var autoDeleteFailed = false
    private var autoDeletePrevious = false
    var allowSetDefaultChannel = true
    var persistDefaultChannelOnReinstall = true
    private var keepUrlPathAfterReload = false
    private var backgroundWork: DispatchWorkItem?
    private var taskRunning = false
    private var periodCheckDelay = 0
    private struct ManifestFingerprintEntry: Equatable {
        let targetPath: String
        let fileHash: String
    }

    private enum VersionDownloadDescriptor: Equatable {
        case zip(expectedChecksum: String, sessionKey: String)
        case manifest(entries: [ManifestFingerprintEntry], sessionKey: String)
    }

    /// How a bundle completed by an in-process download was delivered, so reuse can require the same delivery.
    private enum CompletedDownloadFingerprint: Equatable {
        case zip
        case manifest([ManifestFingerprintEntry])
    }

    enum DirectUpdateResult {
        case applied
        case alreadyActive
        /// A newer background check finished before direct-update staging began.
        case supersededBeforeStaging
        /// A concurrent set() activated another bundle during the reload; it owns the active state.
        case superseded
        /// The bundle was marked ERROR before it could be committed.
        case rejectedError
        case failed
        /// The reload failed after the app queued its own next bundle; that queue is kept as-is.
        case failedKeepingAppQueue
    }

    private enum QueueNextBundleResult {
        case deferred
        case queued
        case alreadyActive
        /// The bundle was marked ERROR before it could be committed.
        case rejectedError
        case failed
        /// A newer background check superseded this one before the queue write.
        case superseded
    }

    private enum BuiltinNextQueueResult {
        case notQueued
        case queuedWhileActiveIsOTA
        case queuedWhileActiveIsBuiltin
        case alreadyActiveBuiltin
    }

    private final class InFlightVersionDownload {
        let version: String
        let descriptor: VersionDownloadDescriptor
        let sourceIdentity: String
        let group = DispatchGroup()
        var result: Result<BundleInfo, Error>?

        init(version: String, descriptor: VersionDownloadDescriptor, sourceIdentity: String) {
            self.version = version
            self.descriptor = descriptor
            self.sourceIdentity = sourceIdentity
        }
    }

    private let downloadLock = NSLock()
    let nextBundleLock = NSLock()
    /// Bumped under `nextBundleLock` whenever the active bundle actually changes (set() or a staged direct update),
    /// so a direct update that releases the lock to reload can tell whether another activation happened meanwhile.
    var activeBundleGeneration: UInt64 = 0
    /// Bumped under `nextBundleLock` whenever the queued next bundle is actually changed by next() or the queue path.
    private var queuedBundleGeneration: UInt64 = 0
    private var inFlightDownloadsByVersion: [String: InFlightVersionDownload] = [:]
    private var completedDownloadFingerprintsByBundleId: [String: CompletedDownloadFingerprint] = [:]
    internal var onCoalesceWaiterJoinedForTesting: ((String) -> Void)?
    internal var onDownloadSlotAcquireAttemptForTesting: ((String) -> Void)?
    private let onLaunchDirectUpdateStateLock = NSLock()
    private var downloadInProgress = false
    private var downloadActiveVersionName: String?
    private var downloadStartTime: Date?
    private let downloadTimeout: TimeInterval = 600 // 10 minute timeout
    private var downloadTimedOutAwaitingTakeover = false
    private var backgroundCheckGeneration: UInt64 = 0
    /// Verified bundle a superseded check could not queue; the owning check generation may flush it on failure or when idle.
    private var pendingVerifiedBundleHandoff: BundleInfo?
    private var pendingVerifiedBundleHandoffForGeneration: UInt64?
    /// Newest background check generation that queued or installed a distinct bundle selection.
    private var backgroundCheckLastCommittedInstallGeneration: UInt64?
    private var backgroundCheckLastCommittedInstallBundleId: String?
    /// Newest successful check that ruled out older handoffs with no offer or a delayed direct update.
    private var backgroundCheckLastSuccessfulNoOfferGeneration: UInt64?
    internal var directUpdateBeforeDownloadLockForTesting: (() -> Void)?
    internal var directUpdateBeforeStagingLockForTesting: (() -> Void)?

    // Lock to ensure cleanup completes before downloads start
    private let cleanupLock = NSLock()
    // Short lock for cleanupComplete/cleanupTimedOut only. Never hold across cleanupGroup.wait.
    private let cleanupStateLock = NSLock()
    let defaultChannelStateLock = NSRecursiveLock()
    private var channelGeneration = 0
    private var appIdentityGeneration: UInt64 = 0
    internal var backgroundCheckNotifyAdmissionCheckpointForTesting: ((_ eventName: String, _ admitted: UInt64) -> Void)?
    #if CAPGO_UPDATER_PREVIEW
    private var preparingPreviewChannel = false
    private var previewSelectionInProgress = false
    private let previewSelectionLock = NSLock()
    #endif
    private let cleanupGroup = DispatchGroup()
    private var cleanupComplete = false
    private var cleanupTimedOut = false
    private var cleanupThread: Thread?
    var defaultChannelCleanupMustRetry = false
    /// Readable snapshot channel applied to defaults while durable `defaultChannel` state restore is still pending.
    var pendingDurableDefaultChannelRestore = false
    /// When true, pending durable channel restore should route launches to the configured channel, not preview defaults.
    var pendingDurableDefaultChannelRestorePrefersConfiguredChannel = false
    private var persistCustomId = false
    private var persistModifyUrl = false

    static func persistedEndpoint(_ key: String, enabled: Bool, defaults: UserDefaults = .standard) -> String? {
        guard enabled else { return nil }
        return defaults.object(forKey: key) as? String
    }

    /// Read-only restoration of URLs saved when `persistModifyUrl` was enabled at setter time.
    static func resolvedModifyUrlsAtLoad(
        persistModifyUrl: Bool,
        defaults: UserDefaults,
        configuredUpdateUrl: String,
        configuredStatsUrl: String,
        configuredChannelUrl: String
    ) -> (updateUrl: String, statsUrl: String, channelUrl: String) {
        guard persistModifyUrl else {
            return (configuredUpdateUrl, configuredStatsUrl, configuredChannelUrl)
        }
        var updateUrl = configuredUpdateUrl
        var statsUrl = configuredStatsUrl
        var channelUrl = configuredChannelUrl
        if let storedUpdateUrl = persistedEndpoint("CapacitorUpdater.updateUrl", enabled: true, defaults: defaults) {
            updateUrl = storedUpdateUrl
        }
        if let storedStatsUrl = persistedEndpoint("CapacitorUpdater.statsUrl", enabled: true, defaults: defaults) {
            statsUrl = storedStatsUrl
        }
        if let storedChannelUrl = persistedEndpoint("CapacitorUpdater.channelUrl", enabled: true, defaults: defaults) {
            channelUrl = storedChannelUrl
        }
        return (updateUrl, statsUrl, channelUrl)
    }

    private var allowManualBundleError = false
    #if CAPGO_UPDATER_PREVIEW
    var allowPreview = false
    #endif
    private var keepUrlPathFlagLastValue: Bool?
    private var appHealthTracker: AppHealthTracker?
    private var webViewStatsReporter: WebViewStatsReporter?
    #if CAPGO_UPDATER_SHAKE_MENU
    public var shakeMenuEnabled = false
    public var shakeChannelSelectorEnabled = false
    public var shakeMenuGesture = CapacitorUpdaterPlugin.shakeMenuGestureShake
    var shakeMenuPinchGestureRecognizer: ThreeFingerPinchGestureRecognizer?
    var shakeMenuPinchGestureTriggered = false
    #else
    public var shakeMenuEnabled: Bool {
        get { false }
        set { /* Disabled at build time. */ }
    }
    public var shakeChannelSelectorEnabled: Bool {
        get { false }
        set { /* Disabled at build time. */ }
    }
    public var shakeMenuGesture: String {
        get { "shake" }
        set { /* Disabled at build time. */ }
    }
    #endif
    #if CAPGO_UPDATER_PREVIEW
    private var activePreview = false
    public var previewSessionEnabled: Bool {
        get {
            defaultChannelStateLock.lock()
            defer { defaultChannelStateLock.unlock() }
            return activePreview
        }
        set {
            defaultChannelStateLock.lock()
            defer { defaultChannelStateLock.unlock() }
            if activePreview != newValue { channelGeneration &+= 1 }
            activePreview = newValue
        }
    }
    var previewSessionAlertPending = false
    var isLeavingPreviewForIncomingLink = false
    var previewTransitionClearWorkItem: DispatchWorkItem?
    #else
    public var previewSessionEnabled: Bool {
        get { false }
        set { /* Disabled at build time. */ }
    }
    #endif
    let semaphoreReady = DispatchSemaphore(value: 0)
    // Best-effort flag: set before we expect notifyAppReady (load/reload).
    // No lock — never held across waits; a rare race only mis-times one wait.
    private var pendingNotifyAppReady = false
    // Armed only after a reload. The next document stamps this generation into notifyAppReady.
    // A call from the previous page has no matching generation and must not mark the new bundle successful.
    private var readyGuardArmed = false
    private var readyGeneration = 0
    private let semaphoreWaitTestingLock = NSLock()
    private var didEnterSemaphoreWaitForTesting = false

    private var delayUpdateUtils: DelayUpdateUtils!
    private var nativeUpdatePromptCoordinator: NativeUpdatePromptCoordinator?

    /// Reads the plugin config, applies its defaults and starts the updater.
    override public func load() {
        let disableJSLogging = getConfig().getBoolean("disableJSLogging", false)
        // Set webView for logging to JavaScript console
        if let webView = self.bridge?.webView, !disableJSLogging {
            logger.setWebView(webView: webView)
            logger.info("WebView set successfully for logging")
        } else {
            logger.error("Failed to get webView for logging")
        }
        let webViewStatsReporter = WebViewStatsReporter(implementation: implementation)
        self.webViewStatsReporter = webViewStatsReporter
        webViewStatsReporter.install(on: self.bridge?.webView)
        #if targetEnvironment(simulator)
        logger.info("::::: SIMULATOR :::::")
        logger.info("Application directory: \(NSHomeDirectory())")
        #endif

        self.semaphoreUp()
        // A silent push or background fetch launches the app straight into the background:
        // no didEnterBackground is posted, so read the state once. Otherwise the notifyAppReady
        // check would roll back a bundle whose page cannot run before the user opens the app.
        if Thread.isMainThread {
            self.appInBackground = UIApplication.shared.applicationState == .background
        } else {
            DispatchQueue.main.sync {
                self.appInBackground = UIApplication.shared.applicationState == .background
            }
        }
        // Use DeviceIdHelper to get or create device ID that persists across reinstalls
        self.implementation.deviceID = DeviceIdHelper.getOrCreateDeviceId()
        persistCustomId = getConfig().getBoolean("persistCustomId", false)
        allowSetDefaultChannel = getConfig().getBoolean("allowSetDefaultChannel", true)
        persistDefaultChannelOnReinstall = getConfig().getBoolean("persistDefaultChannelOnReinstall", true)
        if persistCustomId {
            let storedCustomId = UserDefaults.standard.string(forKey: customIdDefaultsKey) ?? ""
            if !storedCustomId.isEmpty {
                implementation.customId = storedCustomId
                logger.info("Loaded persisted customId")
            }
        }
        persistModifyUrl = getConfig().getBoolean("persistModifyUrl", false)
        allowManualBundleError = getConfig().getBoolean("allowManualBundleError", false)
        #if CAPGO_UPDATER_PREVIEW
        allowPreview = getConfig().getBoolean("allowPreview", false)
        #endif
        logger.info("init for device \(self.implementation.deviceID)")
        guard let versionName = getConfig().getString("version", Bundle.main.versionName) else {
            logger.error("Cannot get version name")
            // crash the app on purpose
            fatalError("Cannot get version name")
        }
        do {
            currentVersionNative = try CapgoSemanticVersion(versionName)
        } catch {
            logger.error("Cannot parse versionName \(versionName)")
        }
        currentBuildVersion = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "0"
        logger.info("version native \(self.currentVersionNative.description)")
        implementation.versionBuild = getConfig().getString("version", Bundle.main.versionName)!
        autoDeleteFailed = getConfig().getBoolean("autoDeleteFailed", true)
        autoDeletePrevious = getConfig().getBoolean("autoDeletePrevious", true)
        keepUrlPathAfterReload = getConfig().getBoolean("keepUrlPathAfterReload", false)
        syncKeepUrlPathFlag(enabled: keepUrlPathAfterReload)

        autoSplashscreen = getConfig().getBoolean("autoSplashscreen", false)
        autoSplashscreenLoader = getConfig().getBoolean("autoSplashscreenLoader", false)
        let splashscreenTimeoutValue = getConfig().getInt("autoSplashscreenTimeout", 10000)
        autoSplashscreenTimeout = max(0, splashscreenTimeoutValue)
        let configuredUpdateUrl = getConfig().getString("updateUrl", CapacitorUpdaterPlugin.updateUrlDefault)!
        updateUrl = configuredUpdateUrl
        if persistModifyUrl,
           let storedUpdateUrl = UserDefaults.standard.object(forKey: updateUrlDefaultsKey) as? String {
            updateUrl = storedUpdateUrl
            logger.info("Loaded persisted updateUrl")
        }
        configureAutoUpdateModeFromConfig()
        appReadyTimeout = max(1000, getConfig().getInt("appReadyTimeout", 10000))  // Minimum 1 second
        implementation.timeout = Double(getConfig().getInt("responseTimeout", 20))
        implementation.allowHttpsToHttpRedirect = getConfig().getBoolean("allowHttpsToHttpRedirect", false)
        implementation.http3Enabled = getConfig().getBoolean("http3", true)
        implementation.httpsOnly = getConfig().getBoolean("httpsOnly", true)
        implementation.builtinMinimum = getConfig().getBoolean("builtinMinimum", false)
        resetWhenUpdate = getConfig().getBoolean("resetWhenUpdate", true)
        let nativeBuildVersionChanged = self.hasNativeBuildVersionChanged()
        implementation.preserveSavedPreviews = !resetWhenUpdate
        #if CAPGO_UPDATER_SHAKE_MENU
        shakeMenuEnabled = getConfig().getBoolean("shakeMenu", false)
        shakeChannelSelectorEnabled = getConfig().getBoolean("allowShakeChannelSelector", false)
        shakeMenuGesture = Self.normalizedShakeMenuGesture(getConfig().getString("shakeMenuGesture", Self.shakeMenuGestureShake))
        #endif
        #if CAPGO_UPDATER_PREVIEW
        let storedPreviewSessionEnabled = UserDefaults.standard.bool(forKey: previewSessionDefaultsKey)
        let shouldClearPreviewSessionBecauseDisabled = !allowPreview && storedPreviewSessionEnabled
        previewSessionEnabled = allowPreview && storedPreviewSessionEnabled
        implementation.previewSession = previewSessionEnabled
        if previewSessionEnabled {
            previewSessionAlertPending = UserDefaults.standard.object(forKey: previewSessionAlertPendingDefaultsKey) as? Bool ?? true
            #if CAPGO_UPDATER_SHAKE_MENU
            shakeMenuEnabled = true
            shakeChannelSelectorEnabled = UserDefaults.standard.object(forKey: previewPreviousShakeChannelSelectorDefaultsKey) as? Bool
                ?? shakeChannelSelectorEnabled
            #endif
        }
        #endif
        #if CAPGO_UPDATER_SHAKE_MENU
        syncShakeMenuGestureRecognizer()
        #endif
        nativeUpdatePromptCoordinator = NativeUpdatePromptCoordinator(plugin: self)
        periodCheckDelay = Self.normalizedPeriodCheckDelaySeconds(getConfig().getInt("periodCheckDelay", 0))

        implementation.setPublicKey(getConfig().getString("publicKey") ?? "")
        implementation.notifyDownloadRaw = notifyDownload
        implementation.notifyListeners = { [weak self] eventName, data in
            self?.notifyListenersOnMain(eventName, data: data)
        }
        implementation.pluginVersion = self.pluginVersion

        // Set logger for shared classes
        implementation.setLogger(logger)
        CryptoCipher.setLogger(logger)

        // Log public key prefix if encryption is enabled
        if let keyId = implementation.getKeyId(), !keyId.isEmpty {
            logger.info("Public key prefix: \(keyId)")
        }

        // Initialize DelayUpdateUtils
        self.delayUpdateUtils = DelayUpdateUtils(currentVersionNative: currentVersionNative, logger: logger)
        let config = (self.bridge?.viewController as? CAPBridgeViewController)?.instanceDescriptor().legacyConfig
        implementation.appId = Bundle.main.infoDictionary?["CFBundleIdentifier"] as? String ?? ""
        implementation.appId = config?["appId"] as? String ?? implementation.appId
        implementation.appId = getConfig().getString("appId", implementation.appId)!
        if implementation.appId == "" {
            // crash the app on purpose it should not happen
            fatalError("appId is missing in capacitor.config.json or plugin config, and cannot be retrieved from the native app, please add it globally or in the plugin config")
        }
        #if CAPGO_UPDATER_PREVIEW
        if shouldClearPreviewSessionBecauseDisabled {
            clearPreviewSessionBecauseDisabled()
        }
        if previewSessionEnabled,
           let previewAppId = UserDefaults.standard.string(forKey: previewAppIdDefaultsKey),
           !previewAppId.isEmpty {
            implementation.appId = previewAppId
            logger.info("Using preview appId \(previewAppId)")
        }
        #else
        self.cleanupLegacySessionIfNeeded(
            nativeBuildVersionChanged: nativeBuildVersionChanged,
            resetOnUpdate: resetWhenUpdate
        )
        #endif
        logger.info("appId \(implementation.appId)")
        let configuredStatsUrl = getConfig().getString("statsUrl", CapacitorUpdaterPlugin.statsUrlDefault)!
        let configuredChannelUrl = getConfig().getString("channelUrl", CapacitorUpdaterPlugin.channelUrlDefault)!
        let resolvedModifyUrls = Self.resolvedModifyUrlsAtLoad(
            persistModifyUrl: persistModifyUrl,
            defaults: .standard,
            configuredUpdateUrl: updateUrl,
            configuredStatsUrl: configuredStatsUrl,
            configuredChannelUrl: configuredChannelUrl
        )
        updateUrl = resolvedModifyUrls.updateUrl
        implementation.statsUrl = resolvedModifyUrls.statsUrl
        implementation.channelUrl = resolvedModifyUrls.channelUrl
        if persistModifyUrl, implementation.statsUrl != configuredStatsUrl {
            logger.info("Loaded persisted statsUrl")
        }
        if persistModifyUrl, implementation.channelUrl != configuredChannelUrl {
            logger.info("Loaded persisted channelUrl")
        }
        if implementation.httpsOnly {
            for (label, value) in [("updateUrl", updateUrl), ("statsUrl", implementation.statsUrl), ("channelUrl", implementation.channelUrl)]
            where !value.isEmpty && !Self.isHttpsUrl(value) {
                logger.error("httpsOnly is enabled and \(label) \(value) is not https; requests to it will fail")
            }
        }
        implementation.restorePendingStats()

        let defaultChannelPersistenceDisabled = !persistDefaultChannelOnReinstall
        let restoredReinstall = defaultChannelPersistenceDisabled && self.isRestoredReinstall()
        var installMarkerCanBePrepared = true
        if shouldClearPersistedDefaultChannel(
            nativeBuildVersionChanged: nativeBuildVersionChanged,
            resetWhenUpdate: resetWhenUpdate,
            restoredReinstall: restoredReinstall
        ) {
            installMarkerCanBePrepared = clearPersistedDefaultChannel()
            if installMarkerCanBePrepared {
                logger.info("Cleared persisted defaultChannel because reinstall persistence is disabled")
            } else {
                logger.warn("Cannot durably clear persisted defaultChannel")
                self.defaultChannelCleanupMustRetry = true
                self.invalidateDefaultChannelInstallMarker()
            }
        }
        if defaultChannelPersistenceDisabled && installMarkerCanBePrepared {
            self.prepareDefaultChannelInstallMarker()
        }
        #if CAPGO_UPDATER_PREVIEW
        if !previewSessionEnabled,
           !defaultChannelCleanupMustRetry,
           self.hasPendingDefaultChannelPreviewSnapshot(),
           !self.restorePreviewPreviousDefaultChannel() {
            logger.warn("Default channel preview restore remains pending")
        }
        #else
        var pendingChannel = DefaultChannelPreviewSnapshot.missing
        if !defaultChannelCleanupMustRetry {
            pendingChannel = self.restoreLegacyChannelSnapshotIfNeeded()
        }
        #endif

        let configDefaultChannel = getConfig().getString("defaultChannel", "")!
        #if CAPGO_UPDATER_PREVIEW
        let storedDefaultChannel = UserDefaults.standard.string(forKey: defaultChannelDefaultsKey)
        let stateFile = self.defaultChannelStateFile()
        let state = stateFile.map { self.defaultChannelState(file: $0) }
        if defaultChannelCleanupMustRetry {
            implementation.defaultChannel = configDefaultChannel
            logger.warn("Using configured defaultChannel until persisted cleanup can retry")
        } else if self.pendingDurableDefaultChannelRestore {
            if self.pendingDurableDefaultChannelRestorePrefersConfiguredChannel {
                implementation.defaultChannel = configDefaultChannel
                logger.warn("Using configured defaultChannel while unreadable snapshot restore is pending")
            } else {
                let hadPreviousDefaultChannel = UserDefaults.standard.object(
                    forKey: self.previewPreviousDefaultChannelWasSetDefaultsKey
                ) as? Bool ?? false
                let recoveredLiveChannel = hadPreviousDefaultChannel
                    ? UserDefaults.standard.string(forKey: self.previewPreviousDefaultChannelDefaultsKey)
                    : nil
                implementation.defaultChannel = recoveredLiveChannel ?? storedDefaultChannel ?? configDefaultChannel
                logger.warn("Using recovered live defaultChannel while durable restore is pending")
            }
        } else if let state = state, state.exists, state.isReadable {
            self.reconcileDefaultChannelDefaults(with: state.channel)
            implementation.defaultChannel = state.channel ?? configDefaultChannel
            logger.info("Loaded persisted defaultChannel from local state")
        } else if defaultChannelPersistenceDisabled, state?.exists == true {
            implementation.defaultChannel = configDefaultChannel
            logger.warn("Ignoring unreadable persisted defaultChannel while reinstall persistence is disabled")
        } else if let storedDefaultChannel = storedDefaultChannel {
            implementation.defaultChannel = storedDefaultChannel
            logger.info("Loaded persisted defaultChannel from setChannel()")
        } else {
            implementation.defaultChannel = configDefaultChannel
        }
        if !defaultChannelCleanupMustRetry,
           state?.exists != true || (!defaultChannelPersistenceDisabled && state?.isReadable != true) {
            _ = self.persistDefaultChannelStateFromDefaults()
        }
        #else
        self.loadStartupChannel(configDefaultChannel: configDefaultChannel, pendingChannel: pendingChannel)
        #endif
        let didResetCurrentBundle = self.resetStartupBundleAndReportAppLaunchStart(
            resetWhenUpdate: resetWhenUpdate,
            nativeBuildVersionChanged: nativeBuildVersionChanged
        )

        // Downloads (including shake-menu / CapgoUpdater entry points) wait on this gate.
        self.implementation.beforeDownload = { [weak self] in
            try self?.waitForCleanupIfNeeded()
        }
        // Always run async cleanup: delete obsolete bundles on native update (when enabled)
        // and sweep orphan directories every launch. Must not block app startup.
        self.cleanupObsoleteVersions(
            resetWhenUpdate: resetWhenUpdate,
            didResetCurrentBundle: didResetCurrentBundle
        )
        self.reportNativeVersionStatsIfChanged()

        // Load the server
        // This is very much swift specific, android does not do that
        // In android we depend on the serverBasePath capacitor property
        // In IOS we do not. Instead during the plugin initialization we try to call setServerBasePath
        // The idea is to prevent having to store the bundle in 2 locations for hot reload and persistent storage
        // According to martin it is not possible to use serverBasePath on ios in a way that allows us to store the bundle once

        if !self.initialLoad() {
            logger.error("unable to force reload, the plugin might fallback to the builtin version")
        }

        self.registerNotificationObservers()

        // Check for 'kill' delay condition on app launch
        // This handles cases where the app was killed (willTerminateNotification is not reliable for system kills)
        self.delayUpdateUtils.checkCancelDelay(source: .killed)

        if !self.appInBackground {
            self.appMovedToForeground()
        }
        self.checkForUpdateAfterDelay()
        #if CAPGO_UPDATER_PREVIEW
        self.showPreviewSessionNoticeIfNeeded()
        #endif
    }

    private func registerNotificationObservers() {
        let notificationCenter = NotificationCenter.default
        notificationCenter.addObserver(
            self,
            selector: #selector(appMovedToBackground),
            name: UIApplication.didEnterBackgroundNotification,
            object: nil
        )
        notificationCenter.addObserver(
            self,
            selector: #selector(appMovedToForeground),
            name: UIApplication.willEnterForegroundNotification,
            object: nil
        )
        notificationCenter.addObserver(
            self,
            selector: #selector(appWillTerminate),
            name: UIApplication.willTerminateNotification,
            object: nil
        )
        notificationCenter.addObserver(
            self,
            selector: #selector(appDidReceiveMemoryWarning),
            name: UIApplication.didReceiveMemoryWarningNotification,
            object: nil
        )
        #if CAPGO_UPDATER_PREVIEW
        notificationCenter.addObserver(
            self,
            selector: #selector(handleOpenURLForPreviewSession(notification:)),
            name: Notification.Name.capacitorOpenURL,
            object: nil
        )
        notificationCenter.addObserver(
            self,
            selector: #selector(handleOpenURLForPreviewSession(notification:)),
            name: Notification.Name.capacitorOpenUniversalLink,
            object: nil
        )
        #endif
    }

    private func syncKeepUrlPathFlag(enabled: Bool) {
        let script: String
        if enabled {
            script = "(function(){ try { localStorage.setItem('\(keepUrlPathFlagKey)', '1'); } catch (err) {} window.__capgoKeepUrlPathAfterReload = true; var evt; try { evt = new CustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', { detail: { enabled: true } }); } catch (e) { evt = document.createEvent('CustomEvent'); evt.initCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', false, false, { enabled: true }); } window.dispatchEvent(evt); })();"
        } else {
            script = "(function(){ try { localStorage.removeItem('\(keepUrlPathFlagKey)'); } catch (err) {} delete window.__capgoKeepUrlPathAfterReload; var evt; try { evt = new CustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', { detail: { enabled: false } }); } catch (e) { evt = document.createEvent('CustomEvent'); evt.initCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', false, false, { enabled: false }); } window.dispatchEvent(evt); })();"
        }
        DispatchQueue.main.async { [weak self] in
            guard let self = self, let webView = self.bridge?.webView else {
                return
            }
            if self.keepUrlPathFlagLastValue != enabled {
                let userScript = WKUserScript(source: script, injectionTime: .atDocumentStart, forMainFrameOnly: true)
                webView.configuration.userContentController.addUserScript(userScript)
                self.keepUrlPathFlagLastValue = enabled
            }
            webView.evaluateJavaScript(script, completionHandler: nil)
        }
    }

    private func persistLastFailedBundle(_ bundle: BundleInfo?) {
        if let bundle = bundle {
            do {
                try UserDefaults.standard.setObj(bundle, forKey: lastFailedBundleDefaultsKey)
            } catch {
                logger.error("Failed to persist failed bundle info \(error.localizedDescription)")
            }
        } else {
            UserDefaults.standard.removeObject(forKey: lastFailedBundleDefaultsKey)
        }
        UserDefaults.standard.synchronize()
    }

    private func readLastFailedBundle() -> BundleInfo? {
        do {
            let bundle: BundleInfo = try UserDefaults.standard.getObj(forKey: lastFailedBundleDefaultsKey, castTo: BundleInfo.self)
            return bundle
        } catch ObjectSavableError.noValue {
            return nil
        } catch {
            logger.error("Failed to read failed bundle info \(error.localizedDescription)")
            UserDefaults.standard.removeObject(forKey: lastFailedBundleDefaultsKey)
            UserDefaults.standard.synchronize()
            return nil
        }
    }

    @objc private func appWillTerminate() {
        appHealthTracker?.markForeground(false)
    }

    @objc private func appDidReceiveMemoryWarning() {
        appHealthTracker?.reportMemoryWarning()
    }

    @objc func reportWebViewError(_ call: CAPPluginCall) {
        guard let webViewStatsReporter = webViewStatsReporter else {
            call.resolve()
            return
        }
        webViewStatsReporter.reportError(call)
    }

    private func initialLoad() -> Bool {
        guard let bridge = self.bridge else { return false }
        if keepUrlPathAfterReload {
            syncKeepUrlPathFlag(enabled: true)
        }

        let id = self.implementation.getCurrentBundleId()
        var dest: URL
        if BundleInfo.ID_BUILTIN == id {
            dest = Bundle.main.resourceURL!.appendingPathComponent("public")
        } else if let bundleDir = try? self.implementation.getBundleDirectory(id: id) {
            dest = bundleDir
        } else {
            dest = Bundle.main.resourceURL!.appendingPathComponent("public")
        }

        if !FileManager.default.fileExists(atPath: dest.path) {
            logger.error("Initial load fail - file at path \(dest.path) doesn't exist. Defaulting to buildin!! \(id)")
            dest = Bundle.main.resourceURL!.appendingPathComponent("public")
        }

        logger.info("Initial load \(id)")
        // We don't use the viewcontroller here as it does not work during the initial load state
        bridge.setServerBasePath(dest.path)
        return true
    }

    private func semaphoreWait(waitTime: Int) {
        // print("\\(CapgoUpdater.TAG) semaphoreWait \\(waitTime)")
        semaphoreWaitTestingLock.lock()
        didEnterSemaphoreWaitForTesting = true
        semaphoreWaitTestingLock.unlock()
        let result = semaphoreReady.wait(timeout: .now() + .milliseconds(waitTime))
        if result == .timedOut {
            logger.error("Semaphore wait timed out after \(waitTime)ms")
        }
    }

    private func semaphoreUp() {
        pendingNotifyAppReady = true
        DispatchQueue.global().async {
            self.semaphoreWait(waitTime: 0)
        }
    }

    private func semaphoreDown() {
        semaphoreReady.signal()
    }

    func storedNativeBuildVersion() -> String {
        UserDefaults.standard.string(forKey: "LatestNativeBuildVersion") ?? UserDefaults.standard.string(forKey: "LatestVersionNative") ?? "0"
    }

    func shouldClearPersistedDefaultChannel(
        nativeBuildVersionChanged: Bool,
        resetWhenUpdate: Bool,
        restoredReinstall: Bool
    ) -> Bool {
        !persistDefaultChannelOnReinstall && (restoredReinstall || (resetWhenUpdate && nativeBuildVersionChanged))
    }

    func clearPersistedDefaultChannel() -> Bool {
        #if CAPGO_UPDATER_PREVIEW
        guard let stateFile = self.defaultChannelStateFile(),
              let previewSnapshotFile = self.defaultChannelPreviewSnapshotFile() else {
            return false
        }
        return self.clearPersistedDefaultChannel(
            stateFile: stateFile,
            previewSnapshotFile: previewSnapshotFile
        )
        #else
        guard let stateFile = self.defaultChannelStateFile() else {
            return false
        }
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        do {
            try self.persistDefaultChannelStateWithoutLock(channel: nil, file: stateFile)
            if let snapshotFile = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
                .appendingPathComponent("CapacitorUpdater.defaultChannelPreviewSnapshot") {
                try self.persistBackupExcludedFile(file: snapshotFile, data: Data([0]), overwrite: true)
            }
            UserDefaults.standard.removeObject(forKey: defaultChannelDefaultsKey)
            UserDefaults.standard.removeObject(forKey: defaultChannelFromSetChannelDefaultsKey)
            UserDefaults.standard.removeObject(forKey: "CapacitorUpdater.previewPreviousDefaultChannel")
            UserDefaults.standard.removeObject(forKey: "CapacitorUpdater.previewPreviousDefaultChannelWasSet")
            return true
        } catch {
            logger.warn("Cannot persist cleared default channel state: \(error.localizedDescription)")
            return false
        }
        #endif
    }

    #if CAPGO_UPDATER_PREVIEW
    func clearPersistedDefaultChannel(stateFile: URL, previewSnapshotFile: URL) -> Bool {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        do {
            try self.persistDefaultChannelStateWithoutLock(channel: nil, file: stateFile)
            try self.persistDefaultChannelPreviewSnapshotWithoutLock(
                channel: nil,
                isValid: false,
                file: previewSnapshotFile
            )
            UserDefaults.standard.removeObject(forKey: defaultChannelDefaultsKey)
            UserDefaults.standard.removeObject(forKey: defaultChannelFromSetChannelDefaultsKey)
            UserDefaults.standard.removeObject(forKey: previewPreviousDefaultChannelDefaultsKey)
            UserDefaults.standard.removeObject(forKey: previewPreviousDefaultChannelWasSetDefaultsKey)
            return true
        } catch {
            logger.warn("Cannot persist cleared default channel state: \(error.localizedDescription)")
            return false
        }
    }
    #endif

    enum DefaultChannelPreviewSnapshot: Equatable {
        case missing
        case invalidated
        case snapshot(String?)
        case unreadable
    }

    func defaultChannelPreviewSnapshotFile() -> URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appendingPathComponent(defaultChannelPreviewSnapshotFilename)
    }

    func defaultChannelPreviewSnapshot(file: URL) -> DefaultChannelPreviewSnapshot {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        return self.defaultChannelPreviewSnapshotWithoutLock(file: file)
    }

    func defaultChannelPreviewSnapshotWithoutLock(file: URL) -> DefaultChannelPreviewSnapshot {
        guard FileManager.default.fileExists(atPath: file.path) else {
            return .missing
        }
        do {
            let data = try Data(contentsOf: file)
            guard let kind = data.first else {
                return .unreadable
            }
            switch kind {
            case 0 where data.count == 1:
                return .invalidated
            case 1 where data.count == 1:
                return .snapshot(nil)
            case 2:
                guard let channel = String(data: Data(data.dropFirst()), encoding: .utf8) else {
                    return .unreadable
                }
                return .snapshot(channel)
            default:
                return .unreadable
            }
        } catch {
            logger.warn("Cannot read default channel preview snapshot: \(error.localizedDescription)")
            return .unreadable
        }
    }

    func persistDefaultChannelPreviewSnapshot(channel: String?, file: URL) throws {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        try self.persistDefaultChannelPreviewSnapshotWithoutLock(
            channel: channel,
            isValid: true,
            file: file
        )
    }

    func invalidateDefaultChannelPreviewSnapshot(file: URL) throws {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        try self.persistDefaultChannelPreviewSnapshotWithoutLock(
            channel: nil,
            isValid: false,
            file: file
        )
    }

    func persistDefaultChannelPreviewSnapshotWithoutLock(
        channel: String?,
        isValid: Bool,
        file: URL
    ) throws {
        var data = Data()
        if !isValid {
            data.append(0)
        } else if let channel = channel {
            data.append(2)
            data.append(contentsOf: channel.utf8)
        } else {
            data.append(1)
        }
        try self.persistBackupExcludedFile(file: file, data: data, overwrite: true)
    }

    func persistDefaultChannelPreviewSnapshot(channel: String?) -> Bool {
        guard let file = self.defaultChannelPreviewSnapshotFile() else {
            return false
        }
        do {
            try self.persistDefaultChannelPreviewSnapshot(channel: channel, file: file)
            return true
        } catch {
            logger.warn("Cannot persist default channel preview snapshot: \(error.localizedDescription)")
            return false
        }
    }

    func hasPendingDefaultChannelPreviewSnapshot(defaults: UserDefaults = .standard) -> Bool {
        guard let file = self.defaultChannelPreviewSnapshotFile() else {
            return defaults.object(forKey: previewPreviousDefaultChannelWasSetDefaultsKey) != nil
        }
        switch self.defaultChannelPreviewSnapshot(file: file) {
        case .snapshot, .unreadable:
            return true
        case .missing:
            return defaults.object(forKey: previewPreviousDefaultChannelWasSetDefaultsKey) != nil
        case .invalidated:
            return false
        }
    }

    func defaultChannelStateFile() -> URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appendingPathComponent(defaultChannelStateFilename)
    }

    func defaultChannelState(file: URL) -> (exists: Bool, channel: String?, isReadable: Bool) {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        return self.defaultChannelStateWithoutLock(file: file)
    }

    func defaultChannelStateWithoutLock(file: URL) -> (exists: Bool, channel: String?, isReadable: Bool) {
        let fileManager = FileManager.default
        guard fileManager.fileExists(atPath: file.path) else {
            return (false, nil, true)
        }
        do {
            let data = try Data(contentsOf: file)
            guard !data.isEmpty else {
                return (true, nil, true)
            }
            guard let channel = String(data: data, encoding: .utf8) else {
                logger.warn("Cannot decode persisted default channel state")
                return (true, nil, false)
            }
            return (true, channel, true)
        } catch {
            logger.warn("Cannot read persisted default channel state: \(error.localizedDescription)")
            return (true, nil, false)
        }
    }

    func persistDefaultChannelState(channel: String?, file: URL) throws {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        try self.persistDefaultChannelStateWithoutLock(channel: channel, file: file)
    }

    func persistDefaultChannelStateWithoutLock(channel: String?, file: URL) throws {
        let data = channel.map { Data($0.utf8) } ?? Data()
        try self.persistBackupExcludedFile(file: file, data: data, overwrite: true)
    }

    @discardableResult
    func persistDefaultChannelStateFromDefaults() -> Bool {
        guard let file = self.defaultChannelStateFile() else {
            logger.warn("Cannot locate default channel state file")
            return false
        }
        return self.persistDefaultChannelStateFromDefaults(stateFile: file)
    }

    @discardableResult
    func persistDefaultChannelStateFromDefaults(stateFile: URL) -> Bool {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        do {
            try self.persistDefaultChannelStateWithoutLock(
                channel: UserDefaults.standard.string(forKey: defaultChannelDefaultsKey),
                file: stateFile
            )
            return true
        } catch {
            do {
                if FileManager.default.fileExists(atPath: stateFile.path) {
                    try FileManager.default.removeItem(at: stateFile)
                }
                logger.warn("Cannot persist default channel state; falling back to UserDefaults: \(error.localizedDescription)")
                return true
            } catch let invalidationError {
                logger.warn("Cannot persist or invalidate default channel state: \(invalidationError.localizedDescription)")
                return false
            }
        }
    }

    func persistedDefaultChannel() -> String? {
        guard let file = self.defaultChannelStateFile() else {
            return UserDefaults.standard.string(forKey: defaultChannelDefaultsKey)
        }
        return self.persistedDefaultChannel(stateFile: file)
    }

    func persistedDefaultChannel(stateFile: URL) -> String? {
        let state = self.defaultChannelState(file: stateFile)
        if state.exists {
            if state.isReadable {
                return state.channel
            }
            if !persistDefaultChannelOnReinstall {
                return nil
            }
        }
        return UserDefaults.standard.string(forKey: defaultChannelDefaultsKey)
    }

    func reconcileDefaultChannelDefaults(with channel: String?, defaults: UserDefaults = .standard) {
        if let channel = channel {
            defaults.set(channel, forKey: defaultChannelDefaultsKey)
        } else {
            defaults.removeObject(forKey: defaultChannelDefaultsKey)
            defaults.removeObject(forKey: defaultChannelFromSetChannelDefaultsKey)
        }
    }

    func loadStartupChannel(
        configDefaultChannel: String,
        pendingChannel: DefaultChannelPreviewSnapshot,
        defaults: UserDefaults = .standard
    ) {
        let defaultChannelPersistenceDisabled = !persistDefaultChannelOnReinstall
        let storedDefaultChannel = defaults.string(forKey: defaultChannelDefaultsKey)
        let stateFile = self.defaultChannelStateFile()
        let state = stateFile.map { self.defaultChannelState(file: $0) }
        if defaultChannelCleanupMustRetry {
            implementation.defaultChannel = configDefaultChannel
            logger.warn("Using configured defaultChannel until persisted cleanup can retry")
        } else if pendingChannel == .unreadable {
            implementation.defaultChannel = configDefaultChannel
            logger.warn("Using configured defaultChannel until the live snapshot can be read")
        } else if case let .snapshot(liveChannel) = pendingChannel {
            implementation.defaultChannel = liveChannel ?? configDefaultChannel
        } else if let state = state, state.exists, state.isReadable {
            self.reconcileDefaultChannelDefaults(with: state.channel, defaults: defaults)
            implementation.defaultChannel = state.channel ?? configDefaultChannel
            logger.info("Loaded persisted defaultChannel from local state")
        } else if defaultChannelPersistenceDisabled, state?.exists == true {
            implementation.defaultChannel = configDefaultChannel
            logger.warn("Ignoring unreadable persisted defaultChannel while reinstall persistence is disabled")
        } else if let storedDefaultChannel = storedDefaultChannel {
            implementation.defaultChannel = storedDefaultChannel
            logger.info("Loaded persisted defaultChannel from setChannel()")
        } else {
            implementation.defaultChannel = configDefaultChannel
        }
        if !defaultChannelCleanupMustRetry, pendingChannel == .missing,
           state?.exists != true || (!defaultChannelPersistenceDisabled && state?.isReadable != true) {
            _ = self.persistDefaultChannelStateFromDefaults()
        }
    }

    #if CAPGO_UPDATER_PREVIEW
    func beginPreviewChannelTransition() -> Bool {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        guard !preparingPreviewChannel else { return false }
        preparingPreviewChannel = true
        channelGeneration &+= 1
        return true
    }

    func finishPreviewChannelTransition() {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        preparingPreviewChannel = false
        channelGeneration &+= 1
    }

    func commitFailedPreviewSelectionChannelRollback(appId: String, stagedAppIdentityGeneration: UInt64) {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        if UInt64(appIdentityGeneration) == stagedAppIdentityGeneration,
           implementation.appId != appId {
            appIdentityGeneration &+= 1
            channelGeneration &+= 1
            implementation.appId = appId
        }
        preparingPreviewChannel = false
        channelGeneration &+= 1
    }

    func beginPreviewSelectionIfIdle() -> Bool {
        previewSelectionLock.lock()
        defer { previewSelectionLock.unlock() }
        guard !previewSelectionInProgress else { return false }
        previewSelectionInProgress = true
        return true
    }

    func endPreviewSelection() {
        previewSelectionLock.lock()
        previewSelectionInProgress = false
        previewSelectionLock.unlock()
    }
    #endif

    func replaceAppIdentity(_ appId: String) {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        guard implementation.appId != appId else { return }
        channelGeneration &+= 1
        appIdentityGeneration &+= 1
        implementation.appId = appId
    }

    func channelChangeWriter(defaults: UserDefaults = .standard) -> (String?, String) -> Bool {
        channelAssignment(defaults: defaults).persist
    }

    func channelAssignment(defaults: UserDefaults = .standard) -> (requestAppId: () -> String?, persist: (String?, String) -> Bool) {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        let appId = implementation.appId
        let generation = channelGeneration
        #if CAPGO_UPDATER_PREVIEW
        let preview = previewSessionEnabled
        let accepted = !preparingPreviewChannel && (preview || !implementation.previewSession)
        #else
        let preview = false
        let accepted = true
        #endif
        let requestAppId = { [weak self] () -> String? in
            guard let self else { return nil }
            self.defaultChannelStateLock.lock()
            defer { self.defaultChannelStateLock.unlock() }
            guard accepted, generation == self.channelGeneration, appId == self.implementation.appId else { return nil }
            #if CAPGO_UPDATER_PREVIEW
            guard !self.preparingPreviewChannel,
                  preview == (self.previewSessionEnabled || self.implementation.previewSession) else { return nil }
            #endif
            return appId
        }
        let persist = { [weak self] (channel: String?, configured: String) -> Bool in
            guard let self else { return false }
            self.defaultChannelStateLock.lock()
            defer { self.defaultChannelStateLock.unlock() }
            guard requestAppId() != nil,
                  self.persistExplicitChannelChange(channel, preview: preview, defaults: defaults) else { return false }
            self.reconcileDefaultChannelDefaults(with: channel, defaults: defaults)
            if channel != nil { defaults.set(true, forKey: self.defaultChannelFromSetChannelDefaultsKey) }
            self.implementation.defaultChannel = channel ?? configured
            return true
        }
        return (requestAppId, persist)
    }

    private func hasRecoverableChannelWithoutLock(_ snapshot: URL, defaults: UserDefaults) -> Bool {
        switch self.defaultChannelPreviewSnapshotWithoutLock(file: snapshot) {
        case .missing:
            return defaults.object(forKey: previewPreviousDefaultChannelWasSetDefaultsKey) != nil
        case .invalidated:
            return false
        case .snapshot, .unreadable:
            return true
        }
    }

    private func persistExplicitChannelChange(_ channel: String?, preview: Bool, defaults: UserDefaults) -> Bool {
        guard let stateFile = self.defaultChannelStateFile() else { return false }
        do {
            #if CAPGO_UPDATER_PREVIEW
            if preview {
                try self.persistDefaultChannelStateWithoutLock(channel: channel, file: stateFile)
                return true
            }
            #else
            _ = preview
            #endif
            guard let snapshot = self.defaultChannelPreviewSnapshotFile() else { return false }
            let pending = self.hasRecoverableChannelWithoutLock(snapshot, defaults: defaults)
            if pending {
                try self.persistDefaultChannelPreviewSnapshotWithoutLock(channel: channel, isValid: true, file: snapshot)
            }
            var statePersistedFully = true
            do {
                try self.persistDefaultChannelStateWithoutLock(channel: channel, file: stateFile)
                if pending {
                    try self.persistDefaultChannelPreviewSnapshotWithoutLock(channel: nil, isValid: false, file: snapshot)
                }
            } catch {
                guard pending, self.defaultChannelPreviewSnapshotWithoutLock(file: snapshot) == .snapshot(channel) else {
                    throw error
                }
                logger.warn("Live channel saved in recovery snapshot. State cleanup will retry on launch.")
                statePersistedFully = false
                self.pendingDurableDefaultChannelRestore = true
                self.pendingDurableDefaultChannelRestorePrefersConfiguredChannel = false
            }
            defaults.removeObject(forKey: previewPreviousDefaultChannelDefaultsKey)
            defaults.removeObject(forKey: previewPreviousDefaultChannelWasSetDefaultsKey)
            if statePersistedFully {
                self.pendingDurableDefaultChannelRestore = false
                self.pendingDurableDefaultChannelRestorePrefersConfiguredChannel = false
            }
            return true
        } catch {
            logger.warn("Cannot save channel choice: \(error.localizedDescription)")
            return false
        }
    }

    private func defaultChannelInstallMarker() -> URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appendingPathComponent(defaultChannelInstallMarkerFilename)
    }

    private func invalidateDefaultChannelInstallMarker() {
        guard let marker = self.defaultChannelInstallMarker() else {
            return
        }
        do {
            try self.invalidateDefaultChannelInstallMarker(marker: marker)
        } catch {
            logger.warn("Cannot invalidate default channel install marker for cleanup retry: \(error.localizedDescription)")
        }
    }

    func invalidateDefaultChannelInstallMarker(marker: URL) throws {
        let fileManager = FileManager.default
        if fileManager.fileExists(atPath: marker.path) {
            try fileManager.removeItem(at: marker)
        }
    }

    func isRestoredReinstall() -> Bool {
        guard let marker = self.defaultChannelInstallMarker() else {
            return false
        }
        return self.isRestoredReinstall(
            marker: marker,
            markerWasCreated: UserDefaults.standard.bool(forKey: defaultChannelInstallMarkerDefaultsKey)
        )
    }

    func isRestoredReinstall(marker: URL, markerWasCreated: Bool) -> Bool {
        markerWasCreated && !FileManager.default.fileExists(atPath: marker.path)
    }

    private func prepareDefaultChannelInstallMarker() {
        guard let marker = self.defaultChannelInstallMarker() else {
            return
        }
        self.prepareDefaultChannelInstallMarker(
            marker: marker,
            markerWasCreated: UserDefaults.standard.bool(forKey: defaultChannelInstallMarkerDefaultsKey)
        )
    }

    func prepareDefaultChannelInstallMarker(marker: URL, markerWasCreated: Bool) {
        do {
            try self.persistBackupExcludedFile(file: marker, data: Data())
            if !markerWasCreated {
                UserDefaults.standard.set(true, forKey: defaultChannelInstallMarkerDefaultsKey)
                UserDefaults.standard.synchronize()
            }
        } catch {
            try? FileManager.default.removeItem(at: marker)
            UserDefaults.standard.set(false, forKey: defaultChannelInstallMarkerDefaultsKey)
            UserDefaults.standard.synchronize()
            logger.warn("Cannot prepare default channel install marker: \(error.localizedDescription)")
        }
    }

    func persistBackupExcludedFile(file: URL, data: Data, overwrite: Bool = false) throws {
        let fileManager = FileManager.default
        if overwrite || !fileManager.fileExists(atPath: file.path) {
            try fileManager.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: file, options: .atomic)
        }
        let currentResourceValues = try file.resourceValues(forKeys: [.isExcludedFromBackupKey])
        if currentResourceValues.isExcludedFromBackup != true {
            var resourceValues = URLResourceValues()
            resourceValues.isExcludedFromBackup = true
            var mutableFile = file
            try mutableFile.setResourceValues(resourceValues)
        }
    }

    func hasNativeBuildVersionChanged() -> Bool {
        let previous = self.storedNativeBuildVersion()
        return previous != "0" && self.currentBuildVersion != previous
    }

    func reportNativeVersionStatsIfChanged() {
        self.reportNativeVersionStatsIfChanged(
            currentVersionBuild: self.implementation.versionBuild,
            currentVersionCode: self.currentBuildVersion,
            currentVersionOs: UIDevice.current.systemVersion
        )
    }

    func reportNativeVersionStatsIfChanged(currentVersionBuild: String?, currentVersionCode: String?, currentVersionOs: String?) {
        let normalizedVersionBuild = self.normalizedStatsValue(currentVersionBuild)
        let normalizedVersionCode = self.normalizedStatsValue(currentVersionCode)
        let normalizedVersionOs = self.normalizedStatsValue(currentVersionOs)
        let userDefaults = UserDefaults.standard
        let previousVersionOs = userDefaults.string(forKey: self.lastVersionOsDefaultsKey) ?? ""
        let previousVersionBuild = userDefaults.string(forKey: self.lastVersionBuildDefaultsKey) ?? ""
        let previousVersionCode = userDefaults.string(forKey: self.lastVersionCodeDefaultsKey) ?? ""
        let osVersionChanged = !normalizedVersionOs.isEmpty && !previousVersionOs.isEmpty && previousVersionOs != normalizedVersionOs

        if osVersionChanged {
            self.implementation.sendStats(
                action: self.osVersionChangedAction,
                versionName: self.implementation.getCurrentBundle().getVersionName(),
                oldVersionName: "",
                metadata: [
                    "previous_version_os": previousVersionOs,
                    "current_version_os": normalizedVersionOs
                ],
                onSent: { [weak self] in
                    self?.persistLastVersionOs(normalizedVersionOs)
                }
            )
        }

        let hasPreviousNativeVersion = !previousVersionBuild.isEmpty || !previousVersionCode.isEmpty
        let nativeVersionChanged = hasPreviousNativeVersion &&
            (previousVersionBuild != normalizedVersionBuild || previousVersionCode != normalizedVersionCode)
        if nativeVersionChanged {
            self.implementation.sendStats(
                action: self.nativeAppVersionChangedAction,
                versionName: self.implementation.getCurrentBundle().getVersionName(),
                oldVersionName: "",
                metadata: [
                    "previous_version_build": previousVersionBuild,
                    "current_version_build": normalizedVersionBuild,
                    "previous_version_code": previousVersionCode,
                    "current_version_code": normalizedVersionCode
                ],
                onSent: { [weak self] in
                    self?.persistLastNativeAppVersion(build: normalizedVersionBuild, code: normalizedVersionCode)
                }
            )
        }

        if !osVersionChanged || !nativeVersionChanged {
            if !osVersionChanged {
                userDefaults.set(normalizedVersionOs, forKey: self.lastVersionOsDefaultsKey)
            }
            if !nativeVersionChanged {
                userDefaults.set(normalizedVersionBuild, forKey: self.lastVersionBuildDefaultsKey)
                userDefaults.set(normalizedVersionCode, forKey: self.lastVersionCodeDefaultsKey)
            }
            userDefaults.synchronize()
        }
    }

    private func persistLastVersionOs(_ versionOs: String) {
        UserDefaults.standard.set(versionOs, forKey: self.lastVersionOsDefaultsKey)
        UserDefaults.standard.synchronize()
    }

    private func persistLastNativeAppVersion(build: String, code: String) {
        UserDefaults.standard.set(build, forKey: self.lastVersionBuildDefaultsKey)
        UserDefaults.standard.set(code, forKey: self.lastVersionCodeDefaultsKey)
        UserDefaults.standard.synchronize()
    }

    private func normalizedStatsValue(_ value: String?) -> String {
        value ?? ""
    }

    @discardableResult
    func resetCurrentBundleForNativeBuildChangeIfNeeded() -> Bool {
        let previous = self.storedNativeBuildVersion()
        guard previous != "0" && self.currentBuildVersion != previous else {
            return false
        }

        // Reset startup state synchronously so initialLoad() boots from the builtin bundle.
        self.logger.info("Native build version changed from \(previous) to \(self.currentBuildVersion). Resetting startup bundle to builtin.")
        self.trackActiveBundleChange { self.implementation.reset(isInternal: true) }
        return true
    }

    @discardableResult
    private func resetStartupBundleAndReportAppLaunchStart(
        resetWhenUpdate: Bool,
        nativeBuildVersionChanged: Bool
    ) -> Bool {
        self.trackActiveBundleChange { self.implementation.autoReset() }
        let appHealthTracker = AppHealthTracker(implementation: self.implementation)
        self.appHealthTracker = appHealthTracker
        appHealthTracker.reportPreviousUncleanForegroundExit()
        appHealthTracker.startSession()

        // Check if app was recently installed/updated BEFORE cleanup updates the stored native build version.
        self.wasRecentlyInstalledOrUpdated = self.checkIfRecentlyInstalledOrUpdated()
        #if CAPGO_UPDATER_PREVIEW
        // Teardown can leave the preview selected or replace it with a live fallback.
        let startupPreviewId = self.previewSessionEnabled ? self.implementation.getCurrentBundle().getId() : nil
        if nativeBuildVersionChanged {
            self.clearPreviewSessionForNativeBuildChange(resetOnUpdate: resetWhenUpdate)
        }
        self.leavePreviewSessionForLaunchURLIfNeeded()
        #else
        let startupPreviewId: String? = nil
        #endif

        if !resetWhenUpdate {
            UserDefaults.standard.set(self.currentBuildVersion, forKey: "LatestNativeBuildVersion")
            UserDefaults.standard.synchronize()
        }
        var didResetCurrentBundle = resetWhenUpdate ? self.resetCurrentBundleForNativeBuildChangeIfNeeded() : false
        // Preview restoration can change the stored current bundle too. Enforce the startup
        // floor after every selection, before reporting or loading the chosen bundle.
        let currentBundle = self.implementation.getCurrentBundle()
        if !currentBundle.isBuiltin() {
            do {
                #if CAPGO_UPDATER_PREVIEW
                let startupDeferredStatAppId = startupPreviewId == nil ? nil : self.deferredVersionFloorStatsAppId()
                #else
                let startupDeferredStatAppId: String? = nil
                #endif
                try self.implementation.requireVersionNotBelowBuiltin(
                    currentBundle.getVersionName(),
                    deferVersionBelowNativeStat: startupPreviewId != nil,
                    deferredStatAppId: startupDeferredStatAppId,
                    redactStatVersion: currentBundle.getId() == startupPreviewId
                )
            } catch {
                self.logger.warn("Stored bundle is below the native version. Resetting startup bundle to builtin.")
                #if CAPGO_UPDATER_PREVIEW
                if self.isPreviewSessionStateActive() {
                    self.endActivePreviewSessionForStartupFloorRejection()
                }
                #endif
                self.trackActiveBundleChange { self.implementation.resetRejectedStartupBundle() }
                didResetCurrentBundle = true
            }
        }
        self.reportAppLaunchStart()
        return didResetCurrentBundle
    }

    private func cleanupObsoleteVersions(resetWhenUpdate: Bool = true, didResetCurrentBundle: Bool = false) {
        // Enter before publishing incomplete state so waiters cannot hit an empty group.
        self.cleanupStateLock.lock()
        self.cleanupComplete = false
        self.cleanupTimedOut = false
        self.cleanupGroup.enter()
        self.cleanupStateLock.unlock()
        cleanupThread = Thread {
            let bgTaskLock = NSLock()
            var cleanupBackgroundTask = UIBackgroundTaskIdentifier.invalid
            let endCleanupBackgroundTask = {
                bgTaskLock.lock()
                defer { bgTaskLock.unlock() }
                if cleanupBackgroundTask != .invalid {
                    UIApplication.shared.endBackgroundTask(cleanupBackgroundTask)
                    cleanupBackgroundTask = .invalid
                }
            }
            cleanupBackgroundTask = UIApplication.shared.beginBackgroundTask(withName: "CapgoBundleCleanup") {
                endCleanupBackgroundTask()
            }
            self.cleanupLock.lock()
            defer {
                self.cleanupStateLock.lock()
                self.cleanupComplete = true
                self.cleanupStateLock.unlock()
                self.cleanupLock.unlock()
                self.cleanupGroup.leave()
                endCleanupBackgroundTask()
                self.logger.info("Cleanup complete")
            }

            // Michael (WcaleNieWolny) at 04.01.2026
            // The following line of code contains a bug. After having evaluated it, I have decided not to fix it.
            // The initial report: https://discord.com/channels/912707985829163099/1456985639345061969
            // The bug happens in a very specific scenario. Here is the reproduction steps, followed by the lackof busniess impact
            // Reproduction steps:
            // 1. Install iOS app via app store. Version: 10.13.0. Version v10 of the app uses Capacitor 6 (6.3.13) - a version where the key was still "LatestVersionNative"
            // 2. The plugin writes "10.13.0" to the key "LatestVersionNative"
            // 3. Update the app to version 10.17.0 via Capgo.
            // 4. Update the app via testflight to version 11.0.0. This version uses Capacitor 8 (8.41.3) - a version where the key was changed to "LatestNativeBuildVersion"
            // 5. During the initial load of then new native version, the plugin will read "LatestNativeBuildVersion", not find it, read "LatestVersionNative", find it and revert to builtin version sucessfully.
            // 6. The plugin writes "11.0.0" to the key "LatestNativeBuildVersion"
            // 7. The app is now in a state where it is using the builtin version, but the key "LatestNativeBuildVersion" is still set to "11.0.0" and "LatestVersionNative" is still set to "10.13.0".
            // 8. The user downgrades using app store back to version 10.13.0.
            // 9. The old plugin reads "LatestVersionNative", finds "10.13.0," so it doesn't revert to builtin version. // <--- THIS IS THE FIRST PART OF THE BUG
            // 10. "LatestVersionNative" is written to "10.13.0" but "LatestNativeBuildVersion" is not touched, and stays at "11.0.0"
            // 11. A capgo update happesn to version 10.17.0.
            // 12. The user updates again to version 11.0.0 via Testflight.
            // 13. The plugin reads "LatestNativeBuildVersion", finds "11.0.0", so it doesn't revert to builtin version. It is unaware of the native update that happended.
            // 14. Capgo loads the 10.13.0 version, while it should have loaded the builtin 11.0.0 version. // <--- THIS IS THE SECOND PART OF THE BUG
            // The business impact:
            // None - no one will ever be affected by this bug as reverting via app store should in practice never happen. You are not SUPPOSE to go from Capacitor v8 to v6.
            // Downgrading isn't supported.
            // Possible fixes:
            // 1. Write "LatestVersionNative" - this fixes the part 1 of this bug
            // 2. Compare both keys. If any is not equal to "currentBuildVersion", then revert to builtin version. This fixes the part 2 of this bug

            let previous = self.storedNativeBuildVersion()
            let nativeVersionChanged = previous != "0" && self.currentBuildVersion != previous
            if resetWhenUpdate && nativeVersionChanged {
                if !didResetCurrentBundle {
                    self.logger.info("Native build version changed from \(previous) to \(self.currentBuildVersion). Resetting current bundle to builtin.")
                    self.trackActiveBundleChange { self.implementation.reset(isInternal: true) }
                }
                let res = self.implementation.list()
                for version in res {
                    if Thread.current.isCancelled {
                        return
                    }
                    self.logger.info("Deleting obsolete bundle: \(version.getId())")
                    let deleted = self.implementation.delete(id: version.getId())
                    if !deleted {
                        self.logger.error("Delete failed, id \(version.getId()) doesn't exist")
                    }
                    Thread.sleep(forTimeInterval: 0.075)
                }
                self.implementation.cleanupDeltaCache(threadToCheck: Thread.current)
            }

            if Thread.current.isCancelled {
                return
            }

            // Resume any DELETING leftovers from prior kills, one-by-one.
            self.implementation.drainPendingDeletes()

            if Thread.current.isCancelled {
                return
            }

            // Always sweep orphan directories so incomplete prior cleanups (or failed deletes)
            // cannot leave hundreds of MB behind across launches.
            let allowedIds = self.implementation.allowedBundleIdsForCleanup()
            self.implementation.cleanupDownloadDirectories(allowedIds: allowedIds, threadToCheck: Thread.current)
            if Thread.current.isCancelled {
                return
            }
            self.implementation.cleanupOrphanedTempFolders(threadToCheck: Thread.current)

            self.implementation.reconcileInterruptedDownloadsOnLaunch()

            if self.defaultChannelCleanupMustRetry {
                self.logger.warn("Keeping the previous native build version so default channel cleanup retries")
            } else {
                UserDefaults.standard.set(self.currentBuildVersion, forKey: "LatestNativeBuildVersion")
                UserDefaults.standard.synchronize()
            }
        }
        cleanupThread?.start()
    }

    private func cleanupTimeoutError() -> NSError {
        NSError(
            domain: "CapacitorUpdater",
            code: 1,
            userInfo: [NSLocalizedDescriptionKey: "Cleanup did not finish before download"]
        )
    }

    private func waitForCleanupIfNeeded() throws {
        cleanupStateLock.lock()
        let alreadyDone = cleanupComplete
        let alreadyTimedOut = cleanupTimedOut
        cleanupStateLock.unlock()
        if alreadyDone {
            return  // Already done, no need to wait
        }
        if alreadyTimedOut {
            throw cleanupTimeoutError()
        }

        logger.info("Waiting for cleanup to complete before starting download...")
        let result = cleanupGroup.wait(timeout: .now() + .seconds(60))
        if result == .timedOut {
            logger.warn("Cleanup wait timed out after 60s, cancelling leftover cleanup")
            cleanupThread?.cancel()
            let cancelled = cleanupGroup.wait(timeout: .now() + .seconds(60))
            if cancelled == .timedOut {
                cleanupStateLock.lock()
                cleanupTimedOut = true
                cleanupStateLock.unlock()
                logger.error("Cleanup did not finish after cancel, aborting download")
                throw cleanupTimeoutError()
            }
            return
        }
        logger.info("Cleanup finished, proceeding with download")
    }

    func resolveCall(_ call: CAPPluginCall, data: PluginCallResultData? = nil) {
        let resolve = {
            let savedCall = self.bridge?.savedCall(withID: call.callbackId)
            let targetCall = savedCall ?? call
            targetCall.keepAlive = false

            if let data {
                targetCall.resolve(data)
            } else {
                targetCall.resolve()
            }

            if savedCall != nil {
                self.bridge?.releaseCall(withID: call.callbackId)
            }
        }

        if Thread.isMainThread {
            resolve()
        } else {
            DispatchQueue.main.async {
                resolve()
            }
        }
    }

    func rejectCall(_ call: CAPPluginCall, message: String, code: String? = nil, error: Error? = nil, data: PluginCallResultData? = nil) {
        let reject = {
            let savedCall = self.bridge?.savedCall(withID: call.callbackId)
            let targetCall = savedCall ?? call
            targetCall.keepAlive = false

            targetCall.reject(message, code, error, data)

            if savedCall != nil {
                self.bridge?.releaseCall(withID: call.callbackId)
            }
        }

        if Thread.isMainThread {
            reject()
        } else {
            DispatchQueue.main.async {
                reject()
            }
        }
    }

    func saveCallForAsyncHandling(_ call: CAPPluginCall) {
        call.keepAlive = true
    }

    static func updateCheckErrorMetadata(error: String, statusCode: Int) -> [String: String] {
        var metadata = ["error": error.isEmpty ? "unknown" : error]
        if statusCode > 0 {
            metadata["status_code"] = String(statusCode)
        }
        return metadata
    }

    static func updaterEventPayload(eventName: String, data: [String: Any]?) -> [String: Any] {
        return ["type": eventName, "data": data ?? [:]]
    }

    static func shouldForwardToUpdaterEvent(_ eventName: String) -> Bool {
        return eventName != updaterEvent && eventName != deprecatedMajorAvailableEvent
    }

    /// Capacitor retains payloads per event name. For noisy forwarded events, retain only on `updaterEvent`.
    /// Lifecycle events (`appReady`, `set`, …) still retain on the named channel for late subscribers.
    static func shouldRetainNamedEventWhenForwarding(
        _ eventName: String,
        retainUntilConsumed: Bool,
        periodicNoNeedUpdateRetentionBound: Bool = false
    ) -> Bool {
        if eventName == "noNeedUpdate" {
            if periodicNoNeedUpdateRetentionBound {
                return false
            }
            return retainUntilConsumed
        }
        if !retainUntilConsumed || !shouldForwardToUpdaterEvent(eventName) {
            return retainUntilConsumed
        }
        return true
    }

    static func shouldRetainUpdaterEventWhenForwarding(
        _ eventName: String,
        retainUntilConsumed: Bool,
        periodicNoNeedUpdateRetentionBound: Bool = false
    ) -> Bool {
        if !retainUntilConsumed || !shouldForwardToUpdaterEvent(eventName) {
            return retainUntilConsumed
        }
        if eventName == "noNeedUpdate" {
            return !periodicNoNeedUpdateRetentionBound
        }
        return true
    }

    static func retainedPayloadIsUpdaterEventType(_ payload: Any, type: String) -> Bool {
        guard let dict = payload as? [String: Any],
              let payloadType = dict["type"] as? String else {
            return false
        }
        return payloadType == type
    }

    static func retainedPayloadIsUpdaterEventNoNeedUpdate(_ payload: Any) -> Bool {
        retainedPayloadIsUpdaterEventType(payload, type: "noNeedUpdate")
    }

    static func retainedPayloadIsUpdaterEventUpdateCheckResult(_ payload: Any) -> Bool {
        retainedPayloadIsUpdaterEventType(payload, type: "updateCheckResult")
    }

    static func retainedUpdaterEventPayloadsRemovingTypes(_ payloads: [Any], types: Set<String>) -> [Any] {
        payloads.filter { payload in
            guard let dict = payload as? [String: Any],
                  let type = dict["type"] as? String else {
                return true
            }
            return !types.contains(type)
        }
    }

    static func retainedUpdaterEventPayloadsRemovingNoNeedUpdate(_ payloads: [Any]) -> [Any] {
        retainedUpdaterEventPayloadsRemovingTypes(payloads, types: ["noNeedUpdate"])
    }

    static func retainedUpdaterEventPayloadsRemovingUpdateCheckResult(_ payloads: [Any]) -> [Any] {
        retainedUpdaterEventPayloadsRemovingTypes(payloads, types: ["updateCheckResult"])
    }

    static func retainedUpdaterEventPayloads(from raw: Any) -> [Any]? {
        guard let array = raw as? NSArray else {
            return nil
        }
        var payloads: [Any] = []
        payloads.reserveCapacity(array.count)
        for index in 0..<array.count {
            payloads.append(array.object(at: index))
        }
        return payloads
    }

    private func applyRetainedUpdaterEventPayloads(_ payloads: [Any]) {
        if payloads.isEmpty {
            retainedEventArguments?.removeObject(forKey: Self.updaterEvent)
            return
        }
        retainedEventArguments?.setObject(NSMutableArray(array: payloads), forKey: Self.updaterEvent as NSString)
    }

    private func clearSupersededForwardedUpdaterEventTypes(_ types: Set<String>) {
        guard !types.isEmpty else {
            return
        }
        guard let raw = retainedEventArguments?.object(forKey: Self.updaterEvent) else {
            return
        }
        if let payloads = CapacitorUpdaterPlugin.retainedUpdaterEventPayloads(from: raw) {
            let filtered = CapacitorUpdaterPlugin.retainedUpdaterEventPayloadsRemovingTypes(payloads, types: types)
            if filtered.count == payloads.count {
                return
            }
            guard let stillRaw = retainedEventArguments?.object(forKey: Self.updaterEvent) as AnyObject?,
                  stillRaw === raw as AnyObject else {
                return
            }
            applyRetainedUpdaterEventPayloads(filtered)
            return
        }
        if let dict = raw as? [String: Any],
           let type = dict["type"] as? String,
           types.contains(type) {
            retainedEventArguments?.removeObject(forKey: Self.updaterEvent)
        }
    }

    private func hasDistinctPendingBundleUnderLock() -> Bool {
        guard let next = self.implementation.getNextBundle(), !next.isUnknown(), !next.isErrorStatus() else { return false }
        return next.getId() != self.implementation.getCurrentBundle().getId()
    }

    private func clearAllRetainedNoNeedUpdateReplay() {
        retainedEventArguments?.removeObject(forKey: "noNeedUpdate")
        clearSupersededForwardedUpdaterEventTypes(["noNeedUpdate"])
    }

    private func clearAllRetainedNoNeedUpdateReplayOnMain(ifPending selection: (id: String, generation: UInt64)? = nil) {
        let work = {
            if let selection {
                // A direct install can consume the queue without advancing its generation.
                self.nextBundleLock.lock()
                let pending = self.queuedBundleGeneration == selection.generation
                    && self.implementation.getNextBundle()?.getId() == selection.id
                self.nextBundleLock.unlock()
                guard pending else { return }
            }
            self.clearAllRetainedNoNeedUpdateReplay()
        }
        if Thread.isMainThread {
            work()
        } else {
            DispatchQueue.main.sync(execute: work)
        }
    }

    /// Clears the retained noNeedUpdate replay only while `replayToken` (the background check generation captured
    /// under downloadLock at the handoff queue commit) is still current, so a stale worker cannot erase a newer
    /// check's retained result.
    private func clearRetainedNoNeedUpdateReplayOnMainIfReplayTokenCurrent(_ replayToken: UInt64) {
        let work = {
            self.downloadLock.lock()
            let ownsReplay = self.backgroundCheckGenerationStillCurrentUnlocked(replayToken)
            self.downloadLock.unlock()
            guard ownsReplay else {
                return
            }
            self.clearAllRetainedNoNeedUpdateReplay()
        }
        if Thread.isMainThread {
            work()
        } else {
            DispatchQueue.main.sync(execute: work)
        }
    }

    private func clearSupersededRetainedCheckReplayOnMainIfCheckOwnsReplay(
        admittedBackgroundCheckGeneration: UInt64?
    ) {
        let work = {
            if let admitted = admittedBackgroundCheckGeneration {
                self.downloadLock.lock()
                let ownsReplay = self.backgroundCheckGenerationStillCurrentUnlocked(admitted)
                self.downloadLock.unlock()
                guard ownsReplay else {
                    return
                }
            }
            self.retainedEventArguments?.removeObject(forKey: "noNeedUpdate")
            self.retainedEventArguments?.removeObject(forKey: "updateCheckResult")
            self.clearSupersededForwardedUpdaterEventTypes(["noNeedUpdate", "updateCheckResult"])
        }
        if Thread.isMainThread {
            work()
        } else {
            DispatchQueue.main.sync(execute: work)
        }
    }

    @discardableResult
    private func performIfBackgroundCheckOwnsBundleCommit(
        admittedBackgroundCheckGeneration: UInt64?,
        skipBackgroundCheckGenerationGuard: Bool = false,
        commit: () -> Void
    ) -> Bool {
        self.downloadLock.lock()
        if !skipBackgroundCheckGenerationGuard,
           let admitted = admittedBackgroundCheckGeneration,
           !self.backgroundCheckGenerationStillCurrentUnlocked(admitted) {
            self.downloadLock.unlock()
            return false
        }
        self.nextBundleLock.lock()
        defer {
            self.nextBundleLock.unlock()
            self.downloadLock.unlock()
        }
        if !skipBackgroundCheckGenerationGuard,
           let admitted = admittedBackgroundCheckGeneration,
           !self.backgroundCheckGenerationStillCurrentUnlocked(admitted) {
            return false
        }
        commit()
        return true
    }

    /// CAPPlugin's listener storage is not thread-safe (ionic-team/capacitor#8157), so every
    /// event this plugin emits goes through the main thread. Calls already on main stay synchronous.
    /// Caller must hold `downloadLock`.
    private func backgroundCheckGenerationStillCurrentUnlocked(_ admitted: UInt64) -> Bool {
        admitted == backgroundCheckGeneration
    }

    private func backgroundCheckGenerationStillCurrent(_ admitted: UInt64) -> Bool {
        downloadLock.lock()
        defer { downloadLock.unlock() }
        return backgroundCheckGenerationStillCurrentUnlocked(admitted)
    }

    private func notifyListenersOnMain(
        _ eventName: String,
        data: [String: Any]?,
        retainUntilConsumed: Bool = false,
        clearRetainedEvents: [String] = [],
        admittedBackgroundCheckGeneration: UInt64? = nil,
        applyBackgroundCheckGenerationGuard: Bool = true,
        applyBackgroundCheckGenerationGuardToRetainedClears: Bool? = nil,
        applyBackgroundCheckGenerationGuardToRetainedRetention: Bool? = nil
    ) {
        let forwardToUpdaterEvent = CapacitorUpdaterPlugin.shouldForwardToUpdaterEvent(eventName)
        let periodicNoNeedUpdateRetentionBound = eventName == "noNeedUpdate" && periodCheckDelay > 0
        let retainNamedEvent = CapacitorUpdaterPlugin.shouldRetainNamedEventWhenForwarding(
            eventName,
            retainUntilConsumed: retainUntilConsumed,
            periodicNoNeedUpdateRetentionBound: periodicNoNeedUpdateRetentionBound
        )
        let retainUpdaterEvent = CapacitorUpdaterPlugin.shouldRetainUpdaterEventWhenForwarding(
            eventName,
            retainUntilConsumed: retainUntilConsumed,
            periodicNoNeedUpdateRetentionBound: periodicNoNeedUpdateRetentionBound
        )
        let guardRetainedClears = applyBackgroundCheckGenerationGuardToRetainedClears ?? applyBackgroundCheckGenerationGuard
        let guardRetainedRetention = applyBackgroundCheckGenerationGuardToRetainedRetention ?? false
        if let admitted = admittedBackgroundCheckGeneration, applyBackgroundCheckGenerationGuard {
            if !self.backgroundCheckGenerationStillCurrent(admitted) {
                return
            }
        }
        if let admitted = admittedBackgroundCheckGeneration,
           let checkpoint = self.backgroundCheckNotifyAdmissionCheckpointForTesting,
           eventName == "updateAvailable" || eventName == "noNeedUpdate" {
            checkpoint(eventName, admitted)
        }
        let notify = {
            let holdDownloadLockForRetentionOwnership = guardRetainedRetention
                && admittedBackgroundCheckGeneration != nil
                && (retainNamedEvent || retainUpdaterEvent)
                && (eventName == "noNeedUpdate" || eventName == "updateCheckResult" || eventName == "updateAvailable")
            if holdDownloadLockForRetentionOwnership {
                self.downloadLock.lock()
            }
            defer {
                if holdDownloadLockForRetentionOwnership {
                    self.downloadLock.unlock()
                }
            }
            let backgroundCheckStillOwnsGeneration: (UInt64) -> Bool = { admitted in
                if holdDownloadLockForRetentionOwnership {
                    return self.backgroundCheckGenerationStillCurrentUnlocked(admitted)
                }
                return self.backgroundCheckGenerationStillCurrent(admitted)
            }
            let retainedClearsAllowed = !(guardRetainedClears
                && admittedBackgroundCheckGeneration != nil
                && !backgroundCheckStillOwnsGeneration(admittedBackgroundCheckGeneration!))
            let retainedRetentionAllowed = !(guardRetainedRetention
                && admittedBackgroundCheckGeneration != nil
                && !backgroundCheckStillOwnsGeneration(admittedBackgroundCheckGeneration!))
            // An in-flight check can finish after next() or the channel selector queued a different bundle.
            let checkQueue = retainedRetentionAllowed && holdDownloadLockForRetentionOwnership && eventName == "noNeedUpdate"
            if checkQueue { self.nextBundleLock.lock() }
            defer { if checkQueue { self.nextBundleLock.unlock() } }
            let allowReplay = retainedRetentionAllowed && !(checkQueue && self.hasDistinctPendingBundleUnderLock())
            let effectiveRetainNamedEvent = retainNamedEvent && allowReplay
            let effectiveRetainUpdaterEvent = retainUpdaterEvent && allowReplay
            if retainedClearsAllowed {
                for retainedEventName in clearRetainedEvents {
                    self.retainedEventArguments?.removeObject(forKey: retainedEventName)
                }
                if clearRetainedEvents.contains("updateCheckResult") {
                    self.clearSupersededForwardedUpdaterEventTypes(["updateCheckResult"])
                }
                if clearRetainedEvents.contains("noNeedUpdate") {
                    self.clearAllRetainedNoNeedUpdateReplay()
                } else if eventName == "noNeedUpdate" && effectiveRetainNamedEvent {
                    self.clearAllRetainedNoNeedUpdateReplay()
                }
            }
            self.notifyListeners(eventName, data: data, retainUntilConsumed: effectiveRetainNamedEvent)
            if forwardToUpdaterEvent {
                self.notifyListeners(
                    CapacitorUpdaterPlugin.updaterEvent,
                    data: CapacitorUpdaterPlugin.updaterEventPayload(eventName: eventName, data: data),
                    retainUntilConsumed: effectiveRetainUpdaterEvent
                )
            }
        }

        if Thread.isMainThread {
            notify()
        } else {
            DispatchQueue.main.async {
                notify()
            }
        }
    }

    private func bundlePayload(_ bundleInfo: BundleInfo) -> JSObject {
        var payload: JSObject = [:]
        for (key, value) in bundleInfo.toJSON() {
            payload[key] = value
        }
        return payload
    }

    @objc func notifyDownload(id: String, percent: Int, ignoreMultipleOfTen: Bool = false, bundle: BundleInfo? = nil) {
        let bundleInfo = bundle ?? self.implementation.getBundleInfo(id: id)
        var downloadPayload: JSObject = [:]
        downloadPayload["percent"] = percent
        downloadPayload["bundle"] = bundlePayload(bundleInfo)
        self.notifyListenersOnMain("download", data: downloadPayload)
        if percent == 100 {
            var downloadCompletePayload: JSObject = [:]
            downloadCompletePayload["bundle"] = bundlePayload(bundleInfo)
            self.notifyListenersOnMain("downloadComplete", data: downloadCompletePayload)
            self.implementation.sendStats(
                action: "download_complete", versionName: bundleInfo.getVersionName(),
                oldVersionName: "", metadata: ["attempt_id": id]
            )
        } else if percent.isMultiple(of: 10) || ignoreMultipleOfTen {
            self.implementation.sendStats(
                action: "download_\(percent)", versionName: bundleInfo.getVersionName(),
                oldVersionName: "", metadata: ["attempt_id": id]
            )
        }
    }

    static func isHttpsUrl(_ value: String) -> Bool {
        return URL(string: value)?.scheme?.lowercased() == "https"
    }

    /// Rejects the call when `httpsOnly` is set and the URL is not https. Returns true when the URL is allowed.
    func allowUrlScheme(_ url: String, call: CAPPluginCall, method: String) -> Bool {
        if implementation.httpsOnly && !Self.isHttpsUrl(url) {
            logger.error("\(method): httpsOnly is enabled and \(url) is not https")
            call.reject("httpsOnly is enabled and \(url) is not https")
            return false
        }
        return true
    }

    @objc func setUpdateUrl(_ call: CAPPluginCall) {
        #if CAPGO_UPDATER_ALLOW_MODIFY_URL
        if !getConfig().getBoolean("allowModifyUrl", false) {
            logger.error("setUpdateUrl called without allowModifyUrl")
            call.reject("setUpdateUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it")
            return
        }
        guard let url = call.getString("url") else {
            logger.error("setUpdateUrl called without url")
            call.reject("setUpdateUrl called without url")
            return
        }
        guard allowUrlScheme(url, call: call, method: "setUpdateUrl") else {
            return
        }
        self.updateUrl = url
        if persistModifyUrl {
            UserDefaults.standard.set(url, forKey: updateUrlDefaultsKey)
            UserDefaults.standard.synchronize()
        }
        call.resolve()
        #else
        logger.error("setUpdateUrl called without allowModifyUrl")
        call.reject("setUpdateUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it")
        #endif
    }

    func getUpdateUrl() -> String {
        return updateUrl
    }

    @objc func setStatsUrl(_ call: CAPPluginCall) {
        #if CAPGO_UPDATER_ALLOW_MODIFY_URL
        if !getConfig().getBoolean("allowModifyUrl", false) {
            logger.error("setStatsUrl called without allowModifyUrl")
            call.reject("setStatsUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it")
            return
        }
        guard let url = call.getString("url") else {
            logger.error("setStatsUrl called without url")
            call.reject("setStatsUrl called without url")
            return
        }
        guard allowUrlScheme(url, call: call, method: "setStatsUrl") else {
            return
        }
        self.implementation.statsUrl = url
        if persistModifyUrl {
            UserDefaults.standard.set(url, forKey: statsUrlDefaultsKey)
            UserDefaults.standard.synchronize()
        }
        call.resolve()
        #else
        logger.error("setStatsUrl called without allowModifyUrl")
        call.reject("setStatsUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it")
        #endif
    }

    @objc func setChannelUrl(_ call: CAPPluginCall) {
        #if CAPGO_UPDATER_ALLOW_MODIFY_URL
        if !getConfig().getBoolean("allowModifyUrl", false) {
            logger.error("setChannelUrl called without allowModifyUrl")
            call.reject("setChannelUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it")
            return
        }
        guard let url = call.getString("url") else {
            logger.error("setChannelUrl called without url")
            call.reject("setChannelUrl called without url")
            return
        }
        guard allowUrlScheme(url, call: call, method: "setChannelUrl") else {
            return
        }
        self.implementation.channelUrl = url
        if persistModifyUrl {
            UserDefaults.standard.set(url, forKey: channelUrlDefaultsKey)
            UserDefaults.standard.synchronize()
        }
        call.resolve()
        #else
        logger.error("setChannelUrl called without allowModifyUrl")
        call.reject("setChannelUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it")
        #endif
    }

    @objc func getBuiltinVersion(_ call: CAPPluginCall) {
        call.resolve(["version": implementation.versionBuild])
    }

    @objc func getDeviceId(_ call: CAPPluginCall) {
        call.resolve(["deviceId": implementation.deviceID])
    }

    @objc func getPluginVersion(_ call: CAPPluginCall) {
        call.resolve(["version": self.pluginVersion])
    }

    func manifestOptions(_ call: CAPPluginCall) -> [Any]? {
        // Capacitor's JSArray cast can reject nested NSDictionary entries from the bridge.
        call.options["manifest"] as? [Any]
    }

    private func manifestDictionary(from item: Any) -> [String: Any]? {
        if let manifestDict = item as? [String: Any] {
            return manifestDict
        }
        if let manifestDict = item as? NSDictionary {
            var bridged: [String: Any] = [:]
            manifestDict.enumerateKeysAndObjects { key, value, _ in
                guard let stringKey = key as? String else { return }
                bridged[stringKey] = value
            }
            return bridged
        }
        return nil
    }

    func manifestEntries(from manifestArray: [Any]?) -> [ManifestEntry]? {
        guard let manifestArray = manifestArray else {
            return nil
        }
        var manifestEntries: [ManifestEntry] = []
        for item in manifestArray {
            if let manifestDict = manifestDictionary(from: item) {
                manifestEntries.append(ManifestEntry(
                    file_name: manifestDict["file_name"] as? String,
                    file_hash: manifestDict["file_hash"] as? String,
                    download_url: manifestDict["download_url"] as? String
                ))
            }
        }
        return manifestEntries
    }

    private func validateAndBuildDownloadDescriptor(
        url: URL?,
        version: String,
        sessionKey: String,
        expectedZipChecksum: String,
        manifestEntries: [ManifestEntry]?
    ) throws -> VersionDownloadDescriptor {
        try self.implementation.requireVersionNotBelowBuiltin(version)
        let normalizedSessionKey: String
        if !self.implementation.publicKey.isEmpty {
            try CryptoCipher.validateDecryptionKey(
                publicKey: self.implementation.publicKey,
                sessionKey: sessionKey
            )
            normalizedSessionKey = sessionKey
        } else {
            normalizedSessionKey = ""
        }

        if let manifestEntries = manifestEntries {
            if manifestEntries.isEmpty {
                throw NSError(
                    domain: "ManifestEntryError",
                    code: 4,
                    userInfo: [NSLocalizedDescriptionKey: "Manifest is empty"]
                )
            }
            for entry in manifestEntries {
                if let downloadUrl = entry.download_url, let entryUrl = URL(string: downloadUrl) {
                    try self.implementation.assertAllowedScheme(entryUrl)
                }
            }

            let syntheticRoot = URL(fileURLWithPath: "/capgo-manifest-root")
            var seenTargets = Set<String>()
            var entries: [ManifestFingerprintEntry] = []
            entries.reserveCapacity(manifestEntries.count)

            for entry in manifestEntries {
                guard let fileName = entry.file_name,
                      let downloadUrl = entry.download_url else {
                    throw NSError(
                        domain: "ManifestEntryError",
                        code: 1,
                        userInfo: [
                            NSLocalizedDescriptionKey: "Manifest entry is missing file_name or download_url"
                        ]
                    )
                }
                guard URL(string: downloadUrl) != nil else {
                    throw NSError(
                        domain: "ManifestDownloadError",
                        code: 1,
                        userInfo: [
                            NSLocalizedDescriptionKey: "Invalid manifest download URL for file \(fileName): \(downloadUrl)"
                        ]
                    )
                }
                guard let entryFileHash = entry.file_hash, !entryFileHash.isEmpty else {
                    throw NSError(
                        domain: "ManifestEntryError",
                        code: 2,
                        userInfo: [
                            NSLocalizedDescriptionKey: "Manifest entry is missing file_hash for \(fileName)"
                        ]
                    )
                }
                let finalFileHash: String
                if !self.implementation.publicKey.isEmpty {
                    finalFileHash = try CryptoCipher.decryptChecksum(
                        checksum: entryFileHash,
                        publicKey: self.implementation.publicKey
                    )
                } else {
                    finalFileHash = entryFileHash
                }
                let targetFile = try CapgoUpdater.resolveManifestTargetPath(
                    baseDirectory: syntheticRoot,
                    fileName: fileName
                )
                guard CapgoUpdater.rememberManifestTarget(&seenTargets, targetFile: targetFile) else {
                    throw NSError(
                        domain: "ManifestEntryError",
                        code: 3,
                        userInfo: [
                            NSLocalizedDescriptionKey: "Duplicate manifest target path for \(fileName)"
                        ]
                    )
                }
                entries.append(
                    ManifestFingerprintEntry(
                        targetPath: targetFile.standardizedFileURL.path,
                        fileHash: finalFileHash
                    )
                )
            }

            entries.sort {
                if $0.targetPath != $1.targetPath {
                    return $0.targetPath < $1.targetPath
                }
                return $0.fileHash < $1.fileHash
            }
            let indexPath = try CapgoUpdater.resolveManifestTargetPath(
                baseDirectory: syntheticRoot,
                fileName: "index.html"
            ).standardizedFileURL.path
            guard seenTargets.contains(indexPath) else {
                throw NSError(
                    domain: "ManifestEntryError",
                    code: 5,
                    userInfo: [NSLocalizedDescriptionKey: "Manifest must include index.html"]
                )
            }
            return .manifest(entries: entries, sessionKey: normalizedSessionKey)
        }

        guard let zipUrl = url else {
            throw makeUpdaterError("Invalid download URL")
        }
        try self.implementation.assertAllowedScheme(zipUrl)
        return .zip(expectedChecksum: expectedZipChecksum, sessionKey: normalizedSessionKey)
    }

    private static func downloadSourceIdentity(url: URL?, manifestEntries: [ManifestEntry]?) -> String {
        if let manifestEntries = manifestEntries {
            let urls = manifestEntries
                .map { "\($0.file_name ?? "")=\($0.download_url ?? "")" }
                .sorted()
            return "manifest:\(urls.joined(separator: "\n"))"
        }
        return "zip:\(url?.absoluteString ?? "")"
    }

    private func recordCompletedDownloadFingerprint(bundleId: String, fingerprint: CompletedDownloadFingerprint) {
        self.downloadLock.lock()
        self.completedDownloadFingerprintsByBundleId[bundleId] = fingerprint
        let candidateIds = self.completedDownloadFingerprintsByBundleId.count > 16
            ? Array(self.completedDownloadFingerprintsByBundleId.keys)
            : []
        self.downloadLock.unlock()

        guard !candidateIds.isEmpty else {
            return
        }
        let staleIds = candidateIds.filter { id in
            guard id != bundleId else {
                return false
            }
            // getBundleInfo(id:) returns a PENDING placeholder for a missing record, so check storage directly:
            // bundles removed by autoDeletePrevious/delete(id:) have no record or no folder any more.
            return !self.implementation.hasStoredDownloadedBundle(id: id)
        }
        guard !staleIds.isEmpty else {
            return
        }
        self.downloadLock.lock()
        for id in staleIds {
            self.completedDownloadFingerprintsByBundleId.removeValue(forKey: id)
        }
        self.downloadLock.unlock()
    }

    private func applyServerMetadataIfMissing(bundle: BundleInfo, link: String?, comment: String?) -> BundleInfo {
        let needsLink = link != nil && bundle.getLink() == nil
        let needsComment = comment != nil && bundle.getComment() == nil
        guard needsLink || needsComment else {
            return bundle
        }
        // Persist only into a record that still exists (ordered with delete() by deleteLock), and hold
        // nextBundleLock so the read-modify-write cannot overwrite a concurrent setBundleError/notifyAppReady status.
        self.nextBundleLock.lock()
        let stored = self.implementation.fillStoredBundleMetadataIfPresent(id: bundle.getId(), link: link, comment: comment)
        self.nextBundleLock.unlock()
        if let stored {
            return stored
        }
        var updated = bundle
        if let link, updated.getLink() == nil {
            updated = updated.setLink(link: link)
        }
        if let comment, updated.getComment() == nil {
            updated = updated.setComment(comment: comment)
        }
        return updated
    }

    private func deleteIncompleteBundle(_ existing: BundleInfo) {
        self.logger.info("Latest bundle already exists in incomplete state (\(existing.getStatus())) and will be deleted, download will overwrite it.")
        self.nextBundleLock.lock()
        if self.implementation.getNextBundle()?.getId() == existing.getId() {
            _ = self.implementation.setNextBundle(next: Optional<String>.none)
        }
        self.nextBundleLock.unlock()
        let deleted = self.implementation.delete(id: existing.getId(), removeInfo: true)
        if deleted {
            self.downloadLock.lock()
            self.completedDownloadFingerprintsByBundleId.removeValue(forKey: existing.getId())
            self.downloadLock.unlock()
            self.logger.info("Incomplete bundle deleted: \(existing.toString())")
        } else {
            self.logger.error("Failed to delete incomplete bundle: \(existing.toString())")
        }
    }

    private struct VersionDownloadSnapshot {
        let inFlight: Bool
        let existing: BundleInfo?
        let retainedErrorBundle: BundleInfo?
        let recordedFingerprint: CompletedDownloadFingerprint?
    }

    /// Reads the in-flight slot, the stored bundles for `version` and the recorded manifest fingerprint
    /// under `downloadLock`. A leader records its fingerprint before releasing its slot under the same lock,
    /// so a bundle seen here without an in-flight slot can never be a half-published in-process download.
    private func snapshotVersionDownloadState(
        version: String,
        requestedManifest: [ManifestFingerprintEntry]?
    ) -> VersionDownloadSnapshot {
        let key = version.trimmingCharacters(in: .whitespacesAndNewlines)
        self.downloadLock.lock()
        defer { self.downloadLock.unlock() }
        let inFlight = !key.isEmpty && self.inFlightDownloadsByVersion[key] != nil
        let matchingBundles = self.implementation.getBundleInfosByVersionName(version: version)
        // A retained ERROR copy of the version must block automatic updates wherever it is listed.
        let retainedErrorBundle = matchingBundles.first { $0.isErrorStatus() }
        // For a manifest request, prefer a complete copy delivered with that exact manifest over the first match.
        let matchingManifestCopy = requestedManifest.flatMap { requested in
            matchingBundles.first { bundle in
                !bundle.isErrorStatus()
                    && !Self.shouldRetryDownloadForExistingBundle(bundle)
                    && self.completedDownloadFingerprintsByBundleId[bundle.getId()] == .manifest(requested)
            }
        }
        let existing = matchingManifestCopy ?? matchingBundles.first
        let recordedFingerprint = existing.flatMap { self.completedDownloadFingerprintsByBundleId[$0.getId()] }
        return VersionDownloadSnapshot(
            inFlight: inFlight,
            existing: existing,
            retainedErrorBundle: retainedErrorBundle,
            recordedFingerprint: recordedFingerprint
        )
    }

    /// Called by the slot owner: returns a stored copy of `version` that already satisfies `descriptor`,
    /// deleting incomplete leftovers on the way. Copies are only reused on an exact in-process fingerprint
    /// (manifest) or checksum (ZIP) match.
    private func retainedErrorBlocksAutomaticUpdate(
        latestVersionName: String,
        current: BundleInfo,
        retainedError: BundleInfo? = nil
    ) -> Bool {
        let resolved = retainedError
            ?? self.implementation.getBundleInfosByVersionName(version: latestVersionName)
            .first(where: { $0.isErrorStatus() })
        guard let resolved else {
            return false
        }
        let interrupted = self.implementation.isInterruptedDownloadBundle(bundleId: resolved.getId())
        let retryable = self.shouldRetryDownloadForExistingBundle(
            resolved,
            latestVersionName: latestVersionName,
            current: current
        )
        return !(interrupted && retryable)
    }

    private func findReusableStoredBundle(
        version: String,
        descriptor: VersionDownloadDescriptor,
        expectedZipChecksum: String?,
        cleanupIncomplete: Bool = true
    ) -> BundleInfo? {
        for candidate in self.implementation.getBundleInfosByVersionName(version: version) {
            if Self.shouldRetryDownloadForExistingBundle(candidate) {
                if cleanupIncomplete {
                    self.deleteIncompleteBundle(candidate)
                }
                continue
            }
            if candidate.isErrorStatus() {
                continue
            }
            if let expectedZipChecksum {
                if !candidate.getChecksum().isEmpty && candidate.getChecksum() == expectedZipChecksum {
                    return candidate
                }
            } else if case let .manifest(requestedEntries, _) = descriptor {
                self.downloadLock.lock()
                let recorded = self.completedDownloadFingerprintsByBundleId[candidate.getId()]
                self.downloadLock.unlock()
                if recorded == .manifest(requestedEntries) {
                    return candidate
                }
            }
        }
        return nil
    }

    private func deleteStaleIncompleteBundleIfIdle(version: String) {
        let key = version.trimmingCharacters(in: .whitespacesAndNewlines)
        self.downloadLock.lock()
        let inFlight = !key.isEmpty && self.inFlightDownloadsByVersion[key] != nil
        let existing = inFlight ? nil : self.implementation.getBundleInfoByVersionName(version: version)
        self.downloadLock.unlock()
        guard let existing, Self.shouldRetryDownloadForExistingBundle(existing) else {
            return
        }
        self.deleteIncompleteBundle(existing)
    }

    private func coalesceVersionDownload(
        version: String,
        descriptor: VersionDownloadDescriptor,
        sourceIdentity: String,
        work: () throws -> BundleInfo
    ) throws -> (bundle: BundleInfo, coalesced: Bool) {
        let key = version.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !key.isEmpty else {
            return (try work(), false)
        }

        var retriedAfterDifferentSourceFailure = false
        while true {
            self.onDownloadSlotAcquireAttemptForTesting?(key)
            self.downloadLock.lock()
            if let existing = self.inFlightDownloadsByVersion[key] {
                let matchesFlight = existing.version == version && existing.descriptor == descriptor
                let matchesSource = existing.sourceIdentity == sourceIdentity
                self.downloadLock.unlock()
                if matchesFlight {
                    self.logger.info("Coalescing concurrent download for version \(key)")
                } else {
                    self.logger.info("Waiting for incompatible in-flight download for version \(key) before downloading")
                }
                self.onCoalesceWaiterJoinedForTesting?(key)
                existing.group.wait()
                if matchesFlight {
                    if let result = existing.result {
                        switch result {
                        case let .success(bundle):
                            return (bundle, true)
                        case let .failure(error):
                            if !matchesSource && !retriedAfterDifferentSourceFailure {
                                retriedAfterDifferentSourceFailure = true
                                continue
                            }
                            throw error
                        }
                    }
                    throw NSError(
                        domain: "CapacitorUpdater",
                        code: -1,
                        userInfo: [NSLocalizedDescriptionKey: "Concurrent download for \(key) completed without a result"]
                    )
                }
                continue
            }

            let entry = InFlightVersionDownload(
                version: version,
                descriptor: descriptor,
                sourceIdentity: sourceIdentity
            )
            entry.group.enter()
            self.inFlightDownloadsByVersion[key] = entry
            self.downloadLock.unlock()

            let result: Result<BundleInfo, Error>
            do {
                let bundle = try work()
                result = .success(bundle)
            } catch {
                result = .failure(error)
            }

            if case let .success(bundle) = result {
                let fingerprint: CompletedDownloadFingerprint
                switch descriptor {
                case .zip:
                    fingerprint = .zip
                case let .manifest(entries, _):
                    fingerprint = .manifest(entries)
                }
                self.recordCompletedDownloadFingerprint(bundleId: bundle.getId(), fingerprint: fingerprint)
            }

            self.downloadLock.lock()
            entry.result = result
            self.inFlightDownloadsByVersion.removeValue(forKey: key)
            self.downloadLock.unlock()
            entry.group.leave()

            return (try result.get(), false)
        }
    }

    func makeUpdaterError(_ message: String) -> NSError {
        NSError(domain: "CapacitorUpdater", code: 0, userInfo: [NSLocalizedDescriptionKey: message])
    }

    func deferredVersionFloorStatsAppId(defaults: UserDefaults = .standard) -> String {
        if let previous = defaults.string(forKey: self.previewPreviousAppIdDefaultsKey),
           !previous.isEmpty {
            return previous
        }
        return self.implementation.appId
    }

    func fallbackMeetsVersionFloor(
        _ fallback: BundleInfo,
        deferVersionBelowNativeStat: Bool = false,
        defaults: UserDefaults = .standard
    ) -> Bool {
        if fallback.isBuiltin() {
            return true
        }
        let deferredStatAppId = deferVersionBelowNativeStat
            ? self.deferredVersionFloorStatsAppId(defaults: defaults)
            : nil
        return (
            try? self.implementation.requireVersionNotBelowBuiltin(
                fallback.getVersionName(),
                deferVersionBelowNativeStat: deferVersionBelowNativeStat,
                deferredStatAppId: deferredStatAppId
            )
        ) != nil
    }

    func downloadBundle(urlString: String?, version: String, sessionKey: String, checksum rawChecksum: String, manifestEntries: [ManifestEntry]?) throws -> BundleInfo {
        let parsedUrl = urlString.flatMap { URL(string: $0) }
        if manifestEntries == nil && parsedUrl == nil {
            throw makeUpdaterError("Invalid download URL")
        }
        if let manifestEntries = manifestEntries, manifestEntries.isEmpty {
            throw makeUpdaterError("Manifest is empty")
        }

        if !self.implementation.publicKey.isEmpty && !CryptoCipher.isValidSessionKey(sessionKey) {
            self.logger.error("Public key present but no valid session key provided")
            self.implementation.sendStats(action: "session_key_required", versionName: version)
            throw makeUpdaterError("Session key required when public key is present")
        }

        if manifestEntries == nil && rawChecksum.isEmpty {
            self.logger.error("No checksum provided")
            self.implementation.sendStats(action: "checksum_required", versionName: version)
            throw makeUpdaterError("Checksum required")
        }

        let expectedChecksum: String
        if manifestEntries == nil {
            expectedChecksum = try CryptoCipher.decryptChecksum(checksum: rawChecksum, publicKey: self.implementation.publicKey)
        } else {
            expectedChecksum = ""
        }

        let descriptor = try self.validateAndBuildDownloadDescriptor(
            url: parsedUrl,
            version: version,
            sessionKey: sessionKey,
            expectedZipChecksum: expectedChecksum,
            manifestEntries: manifestEntries
        )
        let sourceIdentity = Self.downloadSourceIdentity(url: parsedUrl, manifestEntries: manifestEntries)

        let (next, coalesced) = try self.coalesceVersionDownload(
            version: version,
            descriptor: descriptor,
            sourceIdentity: sourceIdentity
        ) {
            if let manifestEntries = manifestEntries {
                return try self.implementation.downloadManifest(manifest: manifestEntries, version: version, sessionKey: sessionKey)
            }
            guard let zipUrl = parsedUrl else {
                throw self.makeUpdaterError("Invalid download URL")
            }
            return try self.implementation.downloadVerified(url: zipUrl, version: version, sessionKey: sessionKey, expectedChecksum: rawChecksum)
        }

        if manifestEntries == nil {
            CryptoCipher.logChecksumInfo(label: "Bundle checksum", hexChecksum: next.getChecksum())
            CryptoCipher.logChecksumInfo(label: "Expected checksum", hexChecksum: expectedChecksum)
            if next.getChecksum() != expectedChecksum {
                self.logger.error("Error checksum \(next.getChecksum()) \(expectedChecksum)")
                self.implementation.sendStats(action: "checksum_fail", versionName: next.getVersionName())
                if !coalesced {
                    let id = next.getId()
                    let resDel = self.implementation.delete(id: id)
                    if !resDel {
                        self.logger.error("Delete failed, id \(id) doesn't exist")
                    }
                }
                throw ObjectSavableError.checksum
            }
        }

        self.logger.info("Good checksum \(next.getChecksum()) \(expectedChecksum)")
        return next
    }

    @objc func download(_ call: CAPPluginCall) {
        guard let urlString = call.getString("url") else {
            logger.error("Download called without url")
            call.reject("Download called without url")
            return
        }
        guard let version = call.getString("version") else {
            logger.error("Download called without version")
            call.reject("Download called without version")
            return
        }

        let sessionKey = call.getString("sessionKey", "")
        let checksum = call.getString("checksum", "")
        let manifestArray = manifestOptions(call)
        logger.info("Downloading \(urlString)")
        self.saveCallForAsyncHandling(call)
        self.runBackgroundDownloadWork {
            do {
                let next = try self.downloadBundle(
                    urlString: urlString,
                    version: version,
                    sessionKey: sessionKey,
                    checksum: checksum,
                    manifestEntries: self.manifestEntries(from: manifestArray)
                )
                var updateAvailablePayload: JSObject = [:]
                updateAvailablePayload["bundle"] = self.bundlePayload(next)
                self.notifyListenersOnMain("updateAvailable", data: updateAvailablePayload)
                self.resolveCall(call, data: next.toJSON())
            } catch {
                self.logger.error("Failed to download from: \(urlString) \(error.localizedDescription)")
                var downloadFailedPayload: JSObject = [:]
                downloadFailedPayload["version"] = version
                self.notifyListenersOnMain("downloadFailed", data: downloadFailedPayload)
                self.implementation.sendStats(action: "download_fail")
                self.rejectCall(call, message: "Failed to download from: \(urlString) - \(error.localizedDescription)")
            }
        }
    }

    private func currentReloadDestination() -> URL {
        let id = self.implementation.getCurrentBundleId()
        if BundleInfo.ID_BUILTIN == id {
            return Bundle.main.resourceURL!.appendingPathComponent("public")
        } else if let bundleDir = try? self.implementation.getBundleDirectory(id: id) {
            return bundleDir
        } else {
            return Bundle.main.resourceURL!.appendingPathComponent("public")
        }
    }

    static func reloadServerBasePathAtomically(
        path: String,
        serverURL: URL,
        setServerBasePath: (String) -> Void,
        loadRequest: (URLRequest) -> Void
    ) {
        setServerBasePath(path)
        loadRequest(URLRequest(url: serverURL))
    }

    private func reloadServerBasePathAtomically(path: String, capBridge: CAPBridgeProtocol, webView: WKWebView?) {
        Self.reloadServerBasePathAtomically(
            path: path,
            serverURL: capBridge.config.serverURL,
            setServerBasePath: { capBridge.setServerBasePath($0) },
            loadRequest: { _ = webView?.load($0) }
        )
    }

    private func applyCurrentBundleToBridge(_ bridge: CAPBridgeProtocol) -> Bool {
        let id = self.implementation.getCurrentBundleId()
        let dest = self.currentReloadDestination()
        logger.info("Reloading \(id)")

        guard let vc = bridge.viewController as? CAPBridgeViewController else {
            self.logger.error("Cannot get viewController")
            return false
        }
        guard let capBridge = vc.bridge else {
            self.logger.error("Cannot get capBridge")
            return false
        }
        self.armReadyGuard(webView: vc.webView)
        if self.keepUrlPathAfterReload {
            if let currentURL = vc.webView?.url {
                capBridge.setServerBasePath(dest.path)
                var urlComponents = URLComponents(url: capBridge.config.serverURL, resolvingAgainstBaseURL: false)!
                urlComponents.path = currentURL.path
                urlComponents.query = currentURL.query
                urlComponents.fragment = currentURL.fragment
                if let finalUrl = urlComponents.url {
                    _ = vc.webView?.load(URLRequest(url: finalUrl))
                } else {
                    self.logger.error("Unable to build final URL when keeping path after reload; falling back to base path")
                    self.reloadServerBasePathAtomically(path: dest.path, capBridge: capBridge, webView: vc.webView)
                }
            } else {
                self.logger.error("vc.webView?.url is null? Falling back to base path reload.")
                self.reloadServerBasePathAtomically(path: dest.path, capBridge: capBridge, webView: vc.webView)
            }
        } else {
            self.reloadServerBasePathAtomically(path: dest.path, capBridge: capBridge, webView: vc.webView)
        }
        return true
    }

    func restoreLiveBundleStateAfterFailedReload() {
        guard let bridge = self.bridge else {
            return
        }

        let restoreLiveState = {
            _ = self.applyCurrentBundleToBridge(bridge)
        }

        if Thread.isMainThread {
            restoreLiveState()
        } else {
            DispatchQueue.main.sync {
                restoreLiveState()
            }
        }
    }

    public func _reload() -> Bool {
        guard let bridge = self.bridge else { return false }
        self.semaphoreUp()

        let performReload: () -> Bool = {
            guard self.applyCurrentBundleToBridge(bridge) else {
                self.clearPendingNotifyAppReady()
                return false
            }
            self.checkAppReady()
            self.notifyListenersOnMain("appReloaded", data: [:])
            return true
        }

        if Thread.isMainThread {
            return performReload()
        } else {
            var result = false
            DispatchQueue.main.sync {
                result = performReload()
            }
            return result
        }
    }

    func reloadWithoutWaitingForAppReady() -> Bool {
        guard let bridge = self.bridge else { return false }

        let performReload: () -> Bool = {
            guard self.applyCurrentBundleToBridge(bridge) else {
                return false
            }
            self.checkAppReady()
            self.notifyListenersOnMain("appReloaded", data: [:])
            return true
        }

        if Thread.isMainThread {
            return performReload()
        } else {
            var result = false
            DispatchQueue.main.sync {
                result = performReload()
            }
            return result
        }
    }

    /// Reloads the app, rejecting an incompatible pending bundle with VERSION_BELOW_NATIVE before changing state.
    @objc func reload(_ call: CAPPluginCall) {
        // Decide and stage under nextBundleLock, like set() and the direct update, so a concurrent direct update
        // sees this activation through activeBundleGeneration.
        self.nextBundleLock.lock()
        let current: BundleInfo = self.implementation.getCurrentBundle()
        let next: BundleInfo? = self.implementation.getNextBundle()

        #if CAPGO_UPDATER_PREVIEW
        let isPreviewActive = self.isPreviewSessionStateActive()
        #else
        let isPreviewActive = false
        #endif

        if !isPreviewActive,
           let next = next,
           !next.isErrorStatus(),
           next.getId() != current.getId() {
            if !next.isBuiltin() {
                do {
                    try self.implementation.requireVersionNotBelowBuiltin(next.getVersionName())
                } catch {
                    if self.implementation.clearNextBundleIfMatches(bundleId: next.getId()) {
                        self.queuedBundleGeneration &+= 1
                    }
                    self.nextBundleLock.unlock()
                    call.reject(error.localizedDescription, "VERSION_BELOW_NATIVE", error)
                    return
                }
            }
            let previousState = self.implementation.captureResetState()
            let previousBundleName = current.getVersionName()
            logger.info("Applying pending bundle before reload: \(next.toString())")
            let didApplyPendingBundle: Bool
            if next.isBuiltin() {
                self.implementation.prepareResetStateForTransition()
                didApplyPendingBundle = true
            } else {
                didApplyPendingBundle = self.implementation.stagePendingReload(bundle: next)
            }
            if didApplyPendingBundle {
                self.activeBundleGeneration &+= 1
            }
            let stagedActiveGeneration = self.activeBundleGeneration
            let stagedQueueGeneration = self.queuedBundleGeneration
            self.nextBundleLock.unlock()
            if didApplyPendingBundle && self._reload() {
                self.nextBundleLock.lock()
                guard self.activeBundleGeneration == stagedActiveGeneration else {
                    // A concurrent set()/installNext()/direct update activated another bundle during this reload;
                    // it owns the set event and the queue, so do not publish or clear anything for this one.
                    self.nextBundleLock.unlock()
                    logger.info("Reload of pending bundle \(next.getId()) was superseded by a concurrent activation.")
                    call.resolve()
                    return
                }
                self.notifyBundleSet(next)
                if self.queuedBundleGeneration == stagedQueueGeneration {
                    _ = self.implementation.setNextBundle(next: Optional<String>.none)
                }
                self.nextBundleLock.unlock()
                if next.isBuiltin() {
                    self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: false)
                } else {
                    self.implementation.finalizePendingReload(bundle: next, previousBundleName: previousBundleName)
                }
                #if CAPGO_UPDATER_PREVIEW
                self.showPreviewSessionNoticeIfNeeded()
                #endif
                call.resolve()
                return
            }
            self.nextBundleLock.lock()
            guard !didApplyPendingBundle || self.activeBundleGeneration == stagedActiveGeneration else {
                // A concurrent activation replaced this one during the reload; keep its newer state.
                self.nextBundleLock.unlock()
                logger.error("Reload failed after applying pending bundle: \(next.toString()); a concurrent activation replaced it")
                call.reject("Reload failed after applying pending bundle")
                return
            }
            self.restoreResetStateKeepingAppQueueUnderLock(
                previousState,
                stagedQueueGeneration: stagedQueueGeneration
            )
            self.nextBundleLock.unlock()
            self.restoreLiveBundleStateAfterFailedReload()
            logger.error("Reload failed after applying pending bundle: \(next.toString())")
            call.reject("Reload failed after applying pending bundle")
            return
        }
        self.nextBundleLock.unlock()

        if self._reload() {
            #if CAPGO_UPDATER_PREVIEW
            self.showPreviewSessionNoticeIfNeeded()
            #endif
            call.resolve()
        } else {
            logger.error("Reload failed")
            call.reject("Reload failed")
        }
    }

    /// Caller must hold `downloadLock` and `nextBundleLock`.
    private func queueNextBundleUnderLocks(_ next: BundleInfo, generation: UInt64?) -> QueueNextBundleResult {
        let currentBundle = self.implementation.getCurrentBundle()
        if currentBundle.getId() == next.getId() {
            return .alreadyActive
        }
        // setBundleError takes nextBundleLock, so this status check is ordered with manual error marks.
        if self.implementation.getBundleInfo(id: next.getId()).isErrorStatus() {
            return .rejectedError
        }
        #if CAPGO_UPDATER_PREVIEW
        // Serialize preview entry with the write, after downloadLock and nextBundleLock.
        self.defaultChannelStateLock.lock()
        defer { self.defaultChannelStateLock.unlock() }
        if self.isPreviewSessionStateActive() {
            self.deferVerifiedHandoffUnlocked(next, generation: generation ?? self.backgroundCheckGeneration)
            return .deferred
        }
        #endif
        if self.implementation.setNextBundle(next: next.getId()) {
            self.queuedBundleGeneration &+= 1
            return .queued
        }
        return .failed
    }

    var beforeBackgroundQueueCommitForTesting: (() -> Void)?

    private func queueBundleForNextBackgroundInstall(
        _ next: BundleInfo,
        admittedBackgroundCheckGeneration: UInt64? = nil
    ) -> QueueNextBundleResult {
        self.beforeBackgroundQueueCommitForTesting?()
        var queueResult: QueueNextBundleResult = .failed
        let ownsCommit = self.performIfBackgroundCheckOwnsBundleCommit(
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
        ) {
            queueResult = self.queueNextBundleUnderLocks(next, generation: admittedBackgroundCheckGeneration)
            switch queueResult {
            case .alreadyActive:
                self.logger.info("Downloaded bundle \(next.getId()) is already active; skipping next queue.")
            case .rejectedError:
                self.logger.error("Downloaded bundle \(next.getId()) was marked as error; not queuing it.")
            case .failed:
                self.logger.error("Failed to queue downloaded bundle as next: \(next.toString())")
            case .queued, .superseded, .deferred:
                break
            }
            if queueResult == .queued, let admitted = admittedBackgroundCheckGeneration {
                self.recordBackgroundCheckInstallSelectionCommittedUnlocked(
                    generation: admitted,
                    bundleId: next.getId()
                )
            }
        }
        if !ownsCommit {
            self.logger.info("Skipping next bundle queue because a newer background check superseded this one.")
            return .superseded
        }
        return queueResult
    }

    private func backgroundCheckGenerationForInstallMark() -> UInt64 {
        self.downloadLock.lock()
        defer { self.downloadLock.unlock() }
        return self.backgroundCheckGeneration
    }

    private func recordBackgroundCheckInstallSelectionCommittedUnlocked(
        generation: UInt64,
        bundleId: String
    ) {
        if generation >= (self.backgroundCheckLastCommittedInstallGeneration ?? 0) {
            self.backgroundCheckLastCommittedInstallGeneration = generation
            self.backgroundCheckLastCommittedInstallBundleId = bundleId
        }
        if let pending = self.pendingVerifiedBundleHandoff,
           let pendingGeneration = self.pendingVerifiedBundleHandoffForGeneration,
           pendingGeneration < generation,
           pending.getId() != bundleId {
            self.pendingVerifiedBundleHandoff = nil
            self.pendingVerifiedBundleHandoffForGeneration = nil
        }
    }

    private func recordBackgroundCheckInstallSelectionCommitted(generation: UInt64, bundleId: String) {
        self.downloadLock.lock()
        self.recordBackgroundCheckInstallSelectionCommittedUnlocked(generation: generation, bundleId: bundleId)
        self.downloadLock.unlock()
    }

    /// Publishes a successful install marker under downloadLock, then clears next under nextBundleLock.
    private func publishSuccessfulBackgroundInstallSelectionClearingNext(
        bundleId: String,
        admittedBackgroundCheckGeneration: UInt64?,
        stagedQueueGeneration: UInt64
    ) {
        self.downloadLock.lock()
        let generation = admittedBackgroundCheckGeneration ?? self.backgroundCheckGeneration
        self.recordBackgroundCheckInstallSelectionCommittedUnlocked(generation: generation, bundleId: bundleId)
        self.nextBundleLock.lock()
        if self.queuedBundleGeneration == stagedQueueGeneration {
            _ = self.implementation.setNextBundle(next: Optional<String>.none)
        }
        self.nextBundleLock.unlock()
        self.downloadLock.unlock()
    }

    /// Queues the builtin bundle under nextBundleLock and records it in queuedBundleGeneration, so a failed
    /// reload that rolls back concurrently keeps this queue instead of restoring its older snapshot.
    private func isCurrentBundleBuiltinUnderNextBundleLock() -> Bool {
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        return self.implementation.getCurrentBundle().isBuiltin()
    }

    private func queueBuiltinBundleAsNext(
        admittedBackgroundCheckGeneration: UInt64? = nil
    ) -> BuiltinNextQueueResult {
        var queueResult: BuiltinNextQueueResult = .notQueued
        let ownsCommit = self.performIfBackgroundCheckOwnsBundleCommit(
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
        ) {
            let activeIsBuiltin = self.implementation.getCurrentBundle().isBuiltin()
            if activeIsBuiltin {
                if let next = self.implementation.getNextBundle(),
                   next.getId() == BundleInfo.ID_BUILTIN,
                   !next.isErrorStatus() {
                    queueResult = .alreadyActiveBuiltin
                    return
                }
            }
            let didSetNext = self.implementation.setNextBundle(next: BundleInfo.ID_BUILTIN)
            if didSetNext {
                self.queuedBundleGeneration &+= 1
                queueResult = activeIsBuiltin ? .queuedWhileActiveIsBuiltin : .queuedWhileActiveIsOTA
                if !activeIsBuiltin {
                    let generation = admittedBackgroundCheckGeneration ?? self.backgroundCheckGeneration
                    self.recordBackgroundCheckInstallSelectionCommittedUnlocked(
                        generation: generation,
                        bundleId: BundleInfo.ID_BUILTIN
                    )
                }
            }
        }
        guard ownsCommit else {
            return .notQueued
        }
        return queueResult
    }

    private func bundleAllowsLiveUpdateAvailableNotification(_ bundle: BundleInfo) -> Bool {
        if bundle.isBuiltin() {
            return true
        }
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        let stored = self.implementation.getBundleInfo(id: bundle.getId())
        if stored.isErrorStatus() || stored.isDeleted() || stored.isDeleting() {
            return false
        }
        return self.implementation.hasStoredDownloadedBundle(id: bundle.getId())
    }

    private func verifiedStoredBundleMatchingLatestOffer(res: AppVersion, current: BundleInfo) -> BundleInfo? {
        let latestVersionName = res.version.isEmpty ? current.getVersionName() : res.version
        guard !latestVersionName.isEmpty, latestVersionName != "builtin" else {
            return nil
        }
        let sessionKey = res.sessionKey ?? ""
        if !self.implementation.publicKey.isEmpty, !CryptoCipher.isValidSessionKey(sessionKey) {
            return nil
        }
        do {
            let descriptor: VersionDownloadDescriptor
            if let manifest = res.manifest {
                guard let downloadUrl = URL(string: res.url) else {
                    return nil
                }
                descriptor = try self.validateAndBuildDownloadDescriptor(
                    url: downloadUrl,
                    version: latestVersionName,
                    sessionKey: sessionKey,
                    expectedZipChecksum: "",
                    manifestEntries: manifest
                )
            } else {
                let offeredZipChecksum = try? CryptoCipher.decryptChecksum(
                    checksum: res.checksum,
                    publicKey: self.implementation.publicKey
                )
                guard let expectedZipChecksum = offeredZipChecksum, !expectedZipChecksum.isEmpty else {
                    return nil
                }
                descriptor = try self.validateAndBuildDownloadDescriptor(
                    url: URL(string: res.url),
                    version: latestVersionName,
                    sessionKey: sessionKey,
                    expectedZipChecksum: expectedZipChecksum,
                    manifestEntries: nil
                )
            }
            let expectedZipChecksum: String?
            if res.manifest == nil {
                expectedZipChecksum = try? CryptoCipher.decryptChecksum(
                    checksum: res.checksum,
                    publicKey: self.implementation.publicKey
                )
            } else {
                expectedZipChecksum = nil
            }
            if self.retainedErrorBlocksAutomaticUpdate(
                latestVersionName: latestVersionName,
                current: current
            ) {
                return nil
            }
            return self.findReusableStoredBundle(
                version: latestVersionName,
                descriptor: descriptor,
                expectedZipChecksum: expectedZipChecksum,
                cleanupIncomplete: false
            )
        } catch {
            return nil
        }
    }

    private func attemptVerifiedDiskBundleHandoffAfterSupersededCheck(
        res: AppVersion,
        current: BundleInfo,
        admittedBackgroundCheckGeneration: UInt64
    ) {
        guard self.shouldAutoSetNextBundle() else {
            return
        }
        guard let stored = self.verifiedStoredBundleMatchingLatestOffer(res: res, current: current) else {
            return
        }
        _ = self.attemptQueueVerifiedHandoffBundle(
            stored,
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
            bypassBackgroundCheckGenerationGuard: true
        )
    }

    private func shouldDiscardVerifiedHandoffCommittedSelectionUnlocked(
        _ handoff: BundleInfo,
        handoffCheckGeneration: UInt64?
    ) -> Bool {
        let effectiveHandoffGeneration = handoffCheckGeneration ?? self.pendingVerifiedBundleHandoffForGeneration
        if let noOfferGeneration = self.backgroundCheckLastSuccessfulNoOfferGeneration,
           let handoffGeneration = effectiveHandoffGeneration,
           handoffGeneration < noOfferGeneration {
            return true
        }
        guard let committedGeneration = self.backgroundCheckLastCommittedInstallGeneration,
              let committedBundleId = self.backgroundCheckLastCommittedInstallBundleId,
              committedBundleId != handoff.getId() else {
            return false
        }
        if let handoffGeneration = effectiveHandoffGeneration {
            return handoffGeneration < committedGeneration
        }
        return false
    }

    private func deferVerifiedHandoffUnlocked(_ bundle: BundleInfo, generation: UInt64) {
        guard (self.pendingVerifiedBundleHandoffForGeneration ?? 0) <= generation else { return }
        self.pendingVerifiedBundleHandoff = bundle
        self.pendingVerifiedBundleHandoffForGeneration = generation
    }

    private func queueVerifiedHandoffBundleAtomically(
        _ bundle: BundleInfo,
        handoffCheckGeneration: UInt64?,
        bypassBackgroundCheckGenerationGuard: Bool,
        ownerGeneration: UInt64? = nil,
        replayClearToken: inout UInt64?
    ) -> HandoffResult {
        self.downloadLock.lock()
        self.nextBundleLock.lock()
        defer {
            self.nextBundleLock.unlock()
            self.downloadLock.unlock()
        }
        if self.shouldDiscardVerifiedHandoffCommittedSelectionUnlocked(bundle, handoffCheckGeneration: handoffCheckGeneration) {
            return .discarded
        }
        if let pending = self.pendingVerifiedBundleHandoffForGeneration,
           pending <= self.backgroundCheckGeneration, let admitted = handoffCheckGeneration, pending > admitted {
            return .discarded
        }
        if let queued = self.implementation.getNextBundle(), !queued.isErrorStatus() {
            return queued.getId() == bundle.getId() ? .alreadyQueued : .discarded
        }
        if !bypassBackgroundCheckGenerationGuard,
           let admitted = handoffCheckGeneration,
           !self.backgroundCheckGenerationStillCurrentUnlocked(admitted) {
            return .deferred
        }
        // A bypassed write must still lose to an admitted replacement check that has not decided yet: leave the
        // bundle in the pending slot so that check flushes it on failure or discards it on a no-offer result.
        if bypassBackgroundCheckGenerationGuard,
           self.hasUndecidedCurrentBackgroundCheckUnlocked(),
           let owner = ownerGeneration ?? handoffCheckGeneration,
           !self.backgroundCheckGenerationStillCurrentUnlocked(owner) {
            self.deferVerifiedHandoffUnlocked(bundle, generation: handoffCheckGeneration ?? owner)
            return .deferred
        }
        let queueResult = self.queueNextBundleUnderLocks(bundle, generation: handoffCheckGeneration)
        if queueResult == .deferred { return .deferred }
        if queueResult == .queued {
            replayClearToken = self.backgroundCheckGeneration
        }
        if queueResult == .queued,
           let admitted = handoffCheckGeneration {
            self.recordBackgroundCheckInstallSelectionCommittedUnlocked(
                generation: admitted,
                bundleId: bundle.getId()
            )
        }
        return queueResult == .queued ? .queued : .unqueued
    }

    @discardableResult
    private func attemptQueueVerifiedHandoffBundle(
        _ bundle: BundleInfo,
        admittedBackgroundCheckGeneration: UInt64?,
        bypassBackgroundCheckGenerationGuard: Bool = false,
        ownerGeneration: UInt64? = nil
    ) -> HandoffResult {
        guard self.shouldAutoSetNextBundle() else {
            return .unqueued
        }
        if self.implementation.getCurrentBundle().getId() == bundle.getId() {
            return .unqueued
        }
        do {
            try self.implementation.requireVersionNotBelowBuiltin(bundle.getVersionName())
        } catch {
            return .unqueued
        }
        var replayClearToken: UInt64?
        let result = self.queueVerifiedHandoffBundleAtomically(
            bundle,
            handoffCheckGeneration: admittedBackgroundCheckGeneration,
            bypassBackgroundCheckGenerationGuard: bypassBackgroundCheckGenerationGuard,
            ownerGeneration: ownerGeneration,
            replayClearToken: &replayClearToken
        )
        if result == .queued, let replayClearToken {
            self.clearRetainedNoNeedUpdateReplayOnMainIfReplayTokenCurrent(replayClearToken)
            if self.bundleAllowsLiveUpdateAvailableNotification(bundle) {
                self.notifyListenersOnMain(
                    "updateAvailable",
                    data: ["bundle": bundle.toJSON()],
                    clearRetainedEvents: ["noNeedUpdate", "updateCheckResult"],
                    admittedBackgroundCheckGeneration: replayClearToken,
                    applyBackgroundCheckGenerationGuard: false,
                    applyBackgroundCheckGenerationGuardToRetainedClears: true
                )
            }
            _ = self.installNextIfInBackground()
        }
        return result
    }

    private enum HandoffResult {
        case queued, deferred, alreadyQueued, discarded, unqueued
    }

    @discardableResult
    private func recordSupersededVerifiedBundleHandoff(
        _ bundle: BundleInfo,
        admittedBackgroundCheckGeneration: UInt64?
    ) -> HandoffResult {
        let handledGeneration = admittedBackgroundCheckGeneration ?? self.backgroundCheckGenerationForInstallMark()
        let result = self.attemptQueueVerifiedHandoffBundle(
            bundle,
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
        )
        if result == .queued {
            self.downloadLock.lock()
            if let pending = self.pendingVerifiedBundleHandoff,
               let pendingGeneration = self.pendingVerifiedBundleHandoffForGeneration,
               pending.getId() == bundle.getId(),
               pendingGeneration <= handledGeneration {
                self.pendingVerifiedBundleHandoff = nil
                self.pendingVerifiedBundleHandoffForGeneration = nil
            }
            self.downloadLock.unlock()
            return .queued
        }
        guard result == .deferred else { return result }
        self.downloadLock.lock()
        if self.shouldDiscardVerifiedHandoffCommittedSelectionUnlocked(
            bundle,
            handoffCheckGeneration: admittedBackgroundCheckGeneration
        ) {
            self.downloadLock.unlock()
            return .discarded
        }
        let candidateGeneration = admittedBackgroundCheckGeneration ?? self.backgroundCheckGeneration
        if let existingGeneration = self.pendingVerifiedBundleHandoffForGeneration,
           existingGeneration > candidateGeneration {
            self.downloadLock.unlock()
            return .discarded
        }
        self.pendingVerifiedBundleHandoff = bundle
        self.pendingVerifiedBundleHandoffForGeneration = candidateGeneration
        let flushIdleHandoff = !self.hasUndecidedCurrentBackgroundCheckUnlocked()
        self.downloadLock.unlock()
        if flushIdleHandoff {
            return self.flushPendingVerifiedBundleHandoff(
                admittedBackgroundCheckGeneration: nil,
                plannedDirectUpdate: false,
                consumeForOwningFailedCheck: false
            )
        }
        // The replacement check owns notification when it flushes this handoff.
        return .deferred
    }

    /// Queues a verified bundle left behind when a superseded check could not write next, or when a replacement check failed before it had an offer.
    @discardableResult
    private func flushPendingVerifiedBundleHandoff(
        admittedBackgroundCheckGeneration: UInt64?,
        plannedDirectUpdate: Bool,
        consumeForOwningFailedCheck: Bool
    ) -> HandoffResult {
        guard self.shouldAutoSetNextBundle(), !plannedDirectUpdate else {
            return .unqueued
        }
        #if CAPGO_UPDATER_PREVIEW
        guard !self.shouldBlockAutoUpdateForPreviewSession() else { return .deferred }
        #endif
        var handoff: BundleInfo?
        var handoffCheckGeneration: UInt64?
        self.downloadLock.lock()
        if let pending = self.pendingVerifiedBundleHandoff {
            if consumeForOwningFailedCheck {
                // Only the check that still owns recovery (the current generation) may detach the pending work;
                // a superseded failed check must leave it for the newer replacement check to decide.
                if let admitted = admittedBackgroundCheckGeneration,
                   self.backgroundCheckGenerationStillCurrentUnlocked(admitted),
                   let pendingGeneration = self.pendingVerifiedBundleHandoffForGeneration {
                    if pendingGeneration <= admitted {
                        handoff = pending
                        handoffCheckGeneration = pendingGeneration
                        self.pendingVerifiedBundleHandoff = nil
                        self.pendingVerifiedBundleHandoffForGeneration = nil
                    }
                }
            } else if !self.hasUndecidedCurrentBackgroundCheckUnlocked(), let pendingGeneration = self.pendingVerifiedBundleHandoffForGeneration {
                if pendingGeneration <= self.backgroundCheckGeneration {
                    handoff = pending
                    handoffCheckGeneration = pendingGeneration
                    self.pendingVerifiedBundleHandoff = nil
                    self.pendingVerifiedBundleHandoffForGeneration = nil
                } else {
                    self.pendingVerifiedBundleHandoff = nil
                    self.pendingVerifiedBundleHandoffForGeneration = nil
                }
            }
        }
        self.downloadLock.unlock()
        guard let bundle = handoff else {
            return .unqueued
        }
        return self.attemptQueueVerifiedHandoffBundle(
            bundle,
            admittedBackgroundCheckGeneration: handoffCheckGeneration ?? admittedBackgroundCheckGeneration,
            bypassBackgroundCheckGenerationGuard: true,
            ownerGeneration: consumeForOwningFailedCheck ? admittedBackgroundCheckGeneration : nil
        )
    }

    @discardableResult
    private func notifyOnlyDownloadUpdateAvailable(
        _ bundle: BundleInfo,
        admittedBackgroundCheckGeneration: UInt64?
    ) -> Bool {
        guard self.bundleAllowsLiveUpdateAvailableNotification(bundle) else {
            return false
        }
        self.notifyListenersOnMain(
            "updateAvailable",
            data: ["bundle": bundle.toJSON()],
            retainUntilConsumed: true,
            clearRetainedEvents: ["noNeedUpdate", "updateCheckResult"],
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
            applyBackgroundCheckGenerationGuard: !bundle.isBuiltin(),
            applyBackgroundCheckGenerationGuardToRetainedClears: true,
            applyBackgroundCheckGenerationGuardToRetainedRetention: true
        )
        return true
    }

    /// Rolls back a failed activation. When the app queued a bundle with next() during the reload, keeps that
    /// queue instead of restoring the snapshot's. Call with nextBundleLock held.
    func captureQueuedBundleGenerationForPreviewRollback() -> UInt64 {
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        return self.queuedBundleGeneration
    }

    func captureActiveBundleGenerationForPreviewRollback() -> UInt64 {
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        return self.activeBundleGeneration
    }

    func captureBundleGenerationsForPreviewRollbackUnderNextBundleLock() -> (queued: UInt64, active: UInt64) {
        (queued: self.queuedBundleGeneration, active: self.activeBundleGeneration)
    }

    func captureChannelGenerationForPreviewRollback() -> UInt64 {
        self.defaultChannelStateLock.lock()
        defer { self.defaultChannelStateLock.unlock() }
        return UInt64(self.channelGeneration)
    }

    func captureAppIdentityGenerationForPreviewRollback() -> UInt64 {
        self.defaultChannelStateLock.lock()
        defer { self.defaultChannelStateLock.unlock() }
        return self.appIdentityGeneration
    }

    internal func bumpActiveBundleGenerationForTesting() {
        self.nextBundleLock.lock()
        self.activeBundleGeneration &+= 1
        self.nextBundleLock.unlock()
    }

    func appChangedQueueSincePreviewRollback(_ stagedGeneration: UInt64) -> Bool {
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        return self.queuedBundleGeneration != stagedGeneration
    }

    func restoreResetStateKeepingAppQueue(
        _ previousState: CapgoUpdater.ResetState,
        stagedQueueGeneration: UInt64,
        stagedActiveGeneration: UInt64? = nil
    ) {
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        self.restoreResetStateKeepingAppQueueUnderLock(
            previousState,
            stagedQueueGeneration: stagedQueueGeneration,
            stagedActiveGeneration: stagedActiveGeneration
        )
    }

    func restoreBundleStatusIfActivationUnchanged(
        id: String,
        status: String,
        stagedActiveGeneration: UInt64
    ) {
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        self.restoreBundleStatusIfActivationUnchangedUnderLock(
            id: id,
            status: status,
            stagedActiveGeneration: stagedActiveGeneration
        )
    }

    func restoreBundleStatusIfActivationUnchangedUnderLock(
        id: String,
        status: String,
        stagedActiveGeneration: UInt64
    ) {
        if self.activeBundleGeneration == stagedActiveGeneration {
            self.implementation.restoreBundleStatusIfPresent(id: id, status: status)
        }
    }

    #if CAPGO_UPDATER_PREVIEW
    func stagePreviewFallbackReloadUnderNextBundleLock(bundle: BundleInfo) -> Bool {
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        return self.stagePreviewFallbackLocked(bundle)
    }

    func stagePreviewFallbackLocked(_ bundle: BundleInfo) -> Bool {
        guard self.implementation.stagePreviewFallbackReload(bundle: bundle) else {
            return false
        }
        self.activeBundleGeneration &+= 1
        return true
    }
    #endif

    func restoreResetStateKeepingAppQueueUnderLock(
        _ previousState: CapgoUpdater.ResetState,
        stagedQueueGeneration: UInt64,
        stagedActiveGeneration: UInt64? = nil
    ) {
        if let stagedActiveGeneration,
           self.activeBundleGeneration != stagedActiveGeneration {
            return
        }
        let appChangedQueue = self.queuedBundleGeneration != stagedQueueGeneration
        guard appChangedQueue else {
            self.implementation.restoreResetState(previousState)
            return
        }
        let appQueue = self.implementation.captureResetState().nextBundleId
        self.implementation.restoreResetState(CapgoUpdater.ResetState(
            currentBundlePath: previousState.currentBundlePath,
            fallbackBundleId: previousState.fallbackBundleId,
            nextBundleId: appQueue
        ))
    }

    private func applyDownloadedBundleForDirectUpdate(
        _ next: BundleInfo,
        admittedBackgroundCheckGeneration: UInt64?
    ) -> DirectUpdateResult {
        if let admitted = admittedBackgroundCheckGeneration,
           !self.backgroundCheckGenerationStillCurrent(admitted) {
            logger.info("Direct update of \(next.getId()) was superseded before staging.")
            return .supersededBeforeStaging
        }
        self.directUpdateBeforeDownloadLockForTesting?()
        self.downloadLock.lock()
        self.directUpdateBeforeStagingLockForTesting?()
        if let admitted = admittedBackgroundCheckGeneration,
           !self.backgroundCheckGenerationStillCurrentUnlocked(admitted) {
            self.downloadLock.unlock()
            logger.info("Direct update of \(next.getId()) was superseded before staging.")
            return .supersededBeforeStaging
        }
        // Hold downloadLock through staging (same order as performIfBackgroundCheckOwnsBundleCommit).
        self.nextBundleLock.lock()
        if let admitted = admittedBackgroundCheckGeneration,
           !self.backgroundCheckGenerationStillCurrentUnlocked(admitted) {
            self.nextBundleLock.unlock()
            self.downloadLock.unlock()
            logger.info("Direct update of \(next.getId()) was superseded before staging.")
            return .supersededBeforeStaging
        }
        let activeBundle = self.implementation.getCurrentBundle()
        if activeBundle.getId() == next.getId() {
            self.nextBundleLock.unlock()
            self.downloadLock.unlock()
            logger.info("Downloaded bundle \(next.getId()) is already active; skipping direct update.")
            return .alreadyActive
        }
        // setBundleError takes nextBundleLock, so this status check is ordered with manual error marks.
        if self.implementation.getBundleInfo(id: next.getId()).isErrorStatus() {
            self.nextBundleLock.unlock()
            self.downloadLock.unlock()
            logger.error("Downloaded bundle \(next.getId()) was marked as error; skipping direct update.")
            return .rejectedError
        }
        let previousState = self.implementation.captureResetState()
        let previousBundleName = activeBundle.getVersionName()
        guard self.implementation.stagePendingReload(bundle: next) else {
            self.implementation.restoreResetState(previousState)
            self.nextBundleLock.unlock()
            self.downloadLock.unlock()
            logger.error("Direct update failed to stage downloaded bundle: \(next.toString())")
            return .failed
        }
        self.activeBundleGeneration &+= 1
        let stagedActiveGeneration = self.activeBundleGeneration
        let stagedQueueGeneration = self.queuedBundleGeneration
        self.nextBundleLock.unlock()
        self.downloadLock.unlock()

        // The reload hops to the main thread, so it must not run under nextBundleLock.
        let reloaded = self._reload()

        self.nextBundleLock.lock()
        // A concurrent set() activated another bundle (and reloads it itself): it owns the active state.
        guard self.activeBundleGeneration == stagedActiveGeneration else {
            self.nextBundleLock.unlock()
            logger.info("Direct update of \(next.getId()) was superseded by a concurrent set() during reload.")
            return .superseded
        }
        // A concurrent next() only changed the queue: keep the app's choice, but still finish (or undo) activation.
        let appChangedQueue = self.queuedBundleGeneration != stagedQueueGeneration
        // setBundleError (ordered by nextBundleLock) may have failed this bundle during the reload: roll it back.
        let markedErrorDuringReload = self.implementation.getBundleInfo(id: next.getId()).isErrorStatus()
        if reloaded && !markedErrorDuringReload {
            // Publish while holding the lock so a later set() cannot emit its event before this one.
            self.notifyBundleSet(next)
            let installedBundleId = next.getId()
            self.nextBundleLock.unlock()
            if appChangedQueue {
                self.recordBackgroundCheckInstallSelectionCommitted(
                    generation: admittedBackgroundCheckGeneration ?? self.backgroundCheckGenerationForInstallMark(),
                    bundleId: installedBundleId
                )
            } else {
                self.publishSuccessfulBackgroundInstallSelectionClearingNext(
                    bundleId: installedBundleId,
                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
                    stagedQueueGeneration: stagedQueueGeneration
                )
            }
            self.implementation.finalizePendingReload(bundle: next, previousBundleName: previousBundleName)
            return .applied
        }
        self.restoreResetStateKeepingAppQueueUnderLock(
            previousState,
            stagedQueueGeneration: stagedQueueGeneration
        )
        self.nextBundleLock.unlock()
        self.restoreLiveBundleStateAfterFailedReload()
        if markedErrorDuringReload {
            logger.error("Bundle \(next.getId()) was marked as error during the direct update reload; restored the previous bundle.")
            return .rejectedError
        }
        logger.error("Direct update reload failed after staging bundle: \(next.toString())")
        return appChangedQueue ? .failedKeepingAppQueue : .failed
    }

    @objc func next(_ call: CAPPluginCall) {
        guard let id = call.getString("id") else {
            logger.error("Next called without id")
            call.reject("Next called without id")
            return
        }
        logger.info("Setting next active id \(id)")
        let bundle = self.implementation.getBundleInfo(id: id)
        if !bundle.isBuiltin() {
            do {
                try self.implementation.requireVersionNotBelowBuiltin(bundle.getVersionName())
            } catch {
                call.reject(error.localizedDescription, "VERSION_BELOW_NATIVE", error)
                return
            }
        }
        guard self.queueSelectedBundle(id: id) != nil else {
            logger.error("Set next version failed. id \(id) does not exist.")
            call.reject("Set next version failed. id \(id) does not exist.")
            return
        }
        call.resolve(self.implementation.getBundleInfo(id: id).toJSON())
    }

    func queueSelectedBundle(id: String) -> UInt64? {
        self.nextBundleLock.lock()
        guard self.implementation.setNextBundle(next: id) else {
            self.nextBundleLock.unlock()
            return nil
        }
        self.queuedBundleGeneration &+= 1
        let generation = self.queuedBundleGeneration
        self.nextBundleLock.unlock()
        self.clearAllRetainedNoNeedUpdateReplayOnMain(ifPending: (id, generation))
        return generation
    }

    /// Serialize activation and its ownership token. Never hold the lock across a web view reload.
    func trackActiveBundleChange<Result>(_ change: () -> Result) -> Result {
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        let previous = self.implementation.getCurrentBundle().getId()
        let result = change()
        if self.implementation.getCurrentBundle().getId() != previous {
            self.activeBundleGeneration &+= 1
        }
        return result
    }

    /// Even a same-ID manual activation supersedes an unfinished reload.
    private func trackManualActivation(_ activate: () -> Bool) -> Bool {
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        guard activate() else { return false }
        self.activeBundleGeneration &+= 1
        return true
    }

    @objc func set(_ call: CAPPluginCall) {
        guard let id = call.getString("id") else {
            logger.error("Set called without id")
            call.reject("Set called without id")
            return
        }
        let res = self.trackManualActivation {
            guard self.implementation.set(id: id) else { return false }
            self.implementation.clearNextBundleIfCurrent()
            return true
        }
        logger.info("Set active bundle: \(id)")
        if !res {
            let bundle = self.implementation.getBundleInfo(id: id)
            if !bundle.isBuiltin(), self.implementation.bundleExists(id: id) {
                do {
                    try self.implementation.requireVersionNotBelowBuiltin(bundle.getVersionName())
                } catch {
                    call.reject(error.localizedDescription, "VERSION_BELOW_NATIVE", error)
                    return
                }
            }
            logger.info("No such bundle: \(id)")
            call.reject("Update failed, id \(id) doesn't exist")
            return
        }
        #if CAPGO_UPDATER_PREVIEW
        if self.previewSessionEnabled {
            let bundle = self.implementation.getBundleInfo(id: id)
            _ = self.recordPreviewBundle(bundle)
            if !self.reloadWithoutWaitingForAppReady() {
                call.reject("Reload failed after setting preview bundle \(id)")
                return
            }
            self.notifyBundleSet(bundle)
            self.showPreviewSessionNoticeIfNeeded()
            call.resolve()
            return
        }
        #endif
        if !self._reload() {
            call.reject("Reload failed after setting bundle \(id)")
        } else {
            self.notifyBundleSet(self.implementation.getBundleInfo(id: id))
            #if CAPGO_UPDATER_PREVIEW
            self.showPreviewSessionNoticeIfNeeded()
            #endif
            call.resolve()
        }
    }

    @objc func delete(_ call: CAPPluginCall) {
        guard let id = call.getString("id") else {
            logger.error("Delete called without version")
            call.reject("Delete called without id")
            return
        }
        let res = implementation.delete(id: id)
        if res {
            self.downloadLock.lock()
            self.completedDownloadFingerprintsByBundleId.removeValue(forKey: id)
            self.downloadLock.unlock()
            call.resolve()
        } else {
            logger.error("Delete failed, id \(id) doesn't exist or it cannot be deleted (perhaps it is the 'next' bundle)")
            call.reject("Delete failed, id \(id) does not exist or it cannot be deleted (perhaps it is the 'next' bundle)")
        }
    }

    @objc func setBundleError(_ call: CAPPluginCall) {
        if !allowManualBundleError {
            logger.error("setBundleError called without allowManualBundleError")
            call.reject("setBundleError not allowed. Set allowManualBundleError to true in your config to enable it.")
            return
        }
        guard let id = call.getString("id") else {
            logger.error("setBundleError called without id")
            call.reject("setBundleError called without id")
            return
        }
        let bundle = implementation.getBundleInfo(id: id)
        if bundle.isUnknown() {
            logger.error("setBundleError called with unknown bundle \(id)")
            call.reject("Bundle \(id) does not exist")
            return
        }
        if bundle.isBuiltin() {
            logger.error("setBundleError called on builtin bundle")
            call.reject("Cannot set builtin bundle to error state")
            return
        }
        if self._isAutoUpdateEnabled() {
            logger.warn("setBundleError used while autoUpdate is enabled; this method is intended for manual mode")
        }
        // Ordered with automatic-update commits, which recheck ERROR status under nextBundleLock.
        self.nextBundleLock.lock()
        implementation.setError(bundle: bundle)
        self.nextBundleLock.unlock()
        let updated = implementation.getBundleInfo(id: id)
        call.resolve(["bundle": updated.toJSON()])
    }

    @objc func list(_ call: CAPPluginCall) {
        let raw = call.getBool("raw", false)
        let res = implementation.list(raw: raw)
        var resArr: [[String: String]] = []
        for v in res {
            resArr.append(v.toJSON())
        }
        call.resolve([
            "bundles": resArr
        ])
    }

    @objc func getLatest(_ call: CAPPluginCall) {
        let channel = call.getString("channel")
        let includeBundleSize = call.getBool("includeBundleSize", false)
        #if CAPGO_UPDATER_PREVIEW
        let appId = self.normalizedPreviewAppId(call.getString("appId"))
        if appId != nil && !self.allowPreview {
            logger.error("getLatest preview override called without allowPreview")
            call.reject("getLatest preview override not allowed. Set allowPreview to true in your config to enable it.")
            return
        }
        #else
        if let rawAppId = call.getString("appId")?.trimmingCharacters(in: .whitespacesAndNewlines),
           !rawAppId.isEmpty,
           rawAppId.lowercased() != "null",
           rawAppId.lowercased() != "undefined" {
            logger.error("getLatest preview override called without allowPreview")
            call.reject("getLatest preview override not allowed. Set allowPreview to true in your config to enable it.")
            return
        }
        let appId: String? = nil
        #endif
        self.saveCallForAsyncHandling(call)
        runGetLatestWork {
            let res = self.implementation.getLatest(
                url: URL(string: self.updateUrl)!,
                channel: channel,
                appIdOverride: appId
            )
            if includeBundleSize {
                self.attachBundleSize(to: res)
            }
            if let error = res.error, !error.isEmpty {
                let responseKind = self.updateResponseKind(kind: res.kind)
                res.kind = responseKind
                self.notifyBreakingEventsIfNeeded(response: res, version: res.version)
                if responseKind == "failed" {
                    self.rejectCall(call, message: error)
                } else {
                    if res.version.isEmpty {
                        res.version = self.implementation.getCurrentBundle().getVersionName()
                    }
                    self.resolveCall(call, data: res.toDict())
                }
            } else if let kind = res.kind, !kind.isEmpty {
                let responseKind = self.updateResponseKind(kind: kind)
                res.kind = responseKind
                self.notifyBreakingEventsIfNeeded(response: res, version: res.version)
                if responseKind != "failed" {
                    if res.version.isEmpty {
                        res.version = self.implementation.getCurrentBundle().getVersionName()
                    }
                    self.resolveCall(call, data: res.toDict())
                } else {
                    self.rejectCall(call, message: res.message ?? "server did not provide a message")
                }
            } else if let message = res.message, !message.isEmpty {
                self.notifyBreakingEventsIfNeeded(response: res, version: res.version)
                self.rejectCall(call, message: message)
            } else {
                self.resolveCall(call, data: res.toDict())
            }
        }
    }

    private func attachBundleSize(to res: AppVersion) {
        guard let manifest = res.manifest, !manifest.isEmpty, let updateUrl = URL(string: self.updateUrl) else {
            return
        }
        let missing = self.implementation.getMissingBundleFiles(manifest: manifest, sessionKey: res.sessionKey ?? "")
        res.missing = [
            "missing": missing.map { $0.toDict() },
            "total": manifest.count,
            "missingCount": missing.count,
            "reusableCount": manifest.count - missing.count
        ]
        res.downloadSize = self.implementation.getBundleDownloadSize(updateUrl: updateUrl, version: res.version, manifest: missing)
    }

    @objc func getMissingBundleFiles(_ call: CAPPluginCall) {
        guard let manifest = manifestEntries(from: manifestOptions(call)) else {
            call.reject("getMissingBundleFiles called without manifest")
            return
        }
        let sessionKey = call.getString("sessionKey", "")
        self.saveCallForAsyncHandling(call)
        DispatchQueue.global(qos: .utility).async {
            let res = self.implementation.missingBundleFilesResult(manifest: manifest, sessionKey: sessionKey)
            self.resolveCall(call, data: res)
        }
    }

    @objc func getBundleDownloadSize(_ call: CAPPluginCall) {
        guard let manifest = manifestEntries(from: manifestOptions(call)) else {
            call.reject("getBundleDownloadSize called without manifest")
            return
        }
        guard let updateUrl = URL(string: self.updateUrl) else {
            call.reject("getBundleDownloadSize called without valid updateUrl")
            return
        }
        let version = call.getString("version")
        self.saveCallForAsyncHandling(call)
        DispatchQueue.global(qos: .utility).async {
            let res = self.implementation.getBundleDownloadSize(updateUrl: updateUrl, version: version, manifest: manifest)
            self.resolveCall(call, data: res)
        }
    }

    public func triggerBackgroundUpdateCheck() -> String {
        guard !self.updateUrl.isEmpty, URL(string: self.updateUrl) != nil else {
            // Let admission retire a timed-out owner, but never start work for this trigger.
            _ = self.backgroundDownload(updateURL: nil)
            return "unavailable"
        }
        // The TS contract only knows queued / already_running / unavailable.
        #if CAPGO_UPDATER_PREVIEW
        if self.shouldBlockAutoUpdateForPreviewSession() {
            return "unavailable"
        }
        #endif
        if !self._isAutoUpdateEnabled() {
            logger.info("Auto update is disabled, update check not triggered")
            return "unavailable"
        }
        if self.isDownloadStuckOrTimedOut() {
            logger.info("Download already in progress, skipping duplicate download request")
            return "already_running"
        }
        switch self.backgroundDownload() {
        case .queued:
            return "queued"
        case .alreadyRunning:
            return "already_running"
        case .unavailable:
            return "unavailable"
        }
    }

    @objc func triggerUpdateCheck(_ call: CAPPluginCall) {
        let status = self.triggerBackgroundUpdateCheck()
        call.resolve([
            "status": status,
            "queued": status == "queued"
        ])
    }

    @objc func unsetChannel(_ call: CAPPluginCall) {
        let triggerAutoUpdate = call.getBool("triggerAutoUpdate", false)
        let persist = self.channelChangeWriter()
        self.saveCallForAsyncHandling(call)
        DispatchQueue.global(qos: .utility).async {
            let configDefaultChannel = self.getConfig().getString("defaultChannel", "")!
            let res = self.implementation.unsetChannel(
                defaultChannelKey: self.defaultChannelDefaultsKey,
                defaultChannelFromSetChannelKey: self.defaultChannelFromSetChannelDefaultsKey,
                configDefaultChannel: configDefaultChannel,
                allowSetDefaultChannel: self.allowSetDefaultChannel,
                persist: persist
            )
            if res.error == "persistence_failed" {
                self.rejectCall(call, message: "Could not persist channel for this session", code: "UNSETCHANNEL_PERSISTENCE_FAILED")
                return
            }
            if res.error != "" {
                let message = res.message.isEmpty ? res.error : res.message
                self.rejectCall(call, message: message, code: "UNSETCHANNEL_FAILED", data: [
                    "message": message,
                    "error": res.error
                ])
            } else {
                if self._isAutoUpdateEnabled() && triggerAutoUpdate {
                    self.logger.info("Calling autoupdater after channel change!")
                    // Check if download is already in progress (with timeout protection)
                    if !self.isDownloadStuckOrTimedOut() {
                        self.backgroundDownload()
                    } else {
                        self.logger.info("Download already in progress, skipping duplicate download request")
                    }
                }
                self.resolveCall(call, data: res.toDict())
            }
        }
    }

    @objc func setChannel(_ call: CAPPluginCall) {
        guard let channel = call.getString("channel") else {
            logger.error("setChannel called without channel")
            call.reject("setChannel called without channel", "SETCHANNEL_INVALID_PARAMS", nil, [
                "message": "setChannel called without channel",
                "error": "missing_parameter"
            ])
            return
        }
        let triggerAutoUpdate = call.getBool("triggerAutoUpdate") ?? false
        let assignment = self.channelAssignment()
        self.saveCallForAsyncHandling(call)
        DispatchQueue.global(qos: .utility).async {
            let configDefaultChannel = self.getConfig().getString("defaultChannel", "")!
            let res = self.implementation.setChannel(
                channel: channel,
                defaultChannelKey: self.defaultChannelDefaultsKey,
                defaultChannelFromSetChannelKey: self.defaultChannelFromSetChannelDefaultsKey,
                allowSetDefaultChannel: self.allowSetDefaultChannel,
                configDefaultChannel: configDefaultChannel,
                requestAppId: assignment.requestAppId,
                persist: assignment.persist
            )
            if res.error == "persistence_failed" {
                self.rejectCall(call, message: "Could not persist channel for this session", code: "SETCHANNEL_PERSISTENCE_FAILED")
                return
            }
            if res.error != "" {
                // Fire channelPrivate event if channel doesn't allow self-assignment
                if res.error.contains("cannot_update_via_private_channel") || res.error.contains("channel_self_set_not_allowed") {
                    self.notifyListenersOnMain("channelPrivate", data: [
                        "channel": channel,
                        "message": res.error
                    ])
                }
                let message = res.message.isEmpty ? res.error : res.message
                let errorCode: String
                if res.error == "disabled_by_config" {
                    errorCode = res.error
                } else if res.error.contains("cannot_update_via_private_channel") || res.error.contains("channel_self_set_not_allowed") {
                    errorCode = "channel_private"
                } else if res.error.contains("Channel URL") {
                    errorCode = "missing_config"
                } else {
                    errorCode = "request_failed"
                }
                self.rejectCall(call, message: message, code: "SETCHANNEL_FAILED", data: [
                    "message": message,
                    "error": errorCode
                ])
            } else {
                if self._isAutoUpdateEnabled() && triggerAutoUpdate {
                    self.logger.info("Calling autoupdater after channel change!")
                    // Check if download is already in progress (with timeout protection)
                    if !self.isDownloadStuckOrTimedOut() {
                        self.backgroundDownload()
                    } else {
                        self.logger.info("Download already in progress, skipping duplicate download request")
                    }
                }
                self.resolveCall(call, data: res.toDict())
            }
        }
    }

    @objc func getChannel(_ call: CAPPluginCall) {
        self.saveCallForAsyncHandling(call)
        DispatchQueue.global(qos: .utility).async {
            let configDefaultChannel = self.getConfig().getString("defaultChannel", "")!
            let res = self.implementation.getChannel(
                defaultChannelKey: self.defaultChannelDefaultsKey,
                defaultChannelFromSetChannelKey: self.defaultChannelFromSetChannelDefaultsKey,
                configDefaultChannel: configDefaultChannel
            )
            if res.error != "" {
                self.rejectCall(call, message: res.error, code: "GETCHANNEL_FAILED", data: [
                    "message": res.error,
                    "error": res.error.contains("Channel URL") ? "missing_config" : "request_failed"
                ])
            } else {
                guard self.persistDefaultChannelStateFromDefaults() else {
                    self.rejectCall(call, message: "Channel synchronized but local persistence failed", code: "GETCHANNEL_PERSISTENCE_FAILED")
                    return
                }
                self.resolveCall(call, data: res.toDict())
            }
        }
    }

    @objc func listChannels(_ call: CAPPluginCall) {
        self.saveCallForAsyncHandling(call)
        DispatchQueue.global(qos: .utility).async {
            let res = self.implementation.listChannels()
            if res.error != "" {
                self.rejectCall(call, message: res.error, code: "LISTCHANNELS_FAILED", data: [
                    "message": res.error,
                    "error": res.error.contains("Channel URL") ? "missing_config" : "request_failed"
                ])
            } else {
                var payload: JSObject = [:]
                payload["channels"] = res.channels
                self.resolveCall(call, data: payload)
            }
        }
    }

    @objc func setCustomId(_ call: CAPPluginCall) {
        guard let customId = call.getString("customId") else {
            logger.error("setCustomId called without customId")
            call.reject("setCustomId called without customId")
            return
        }
        self.implementation.customId = customId
        if customId.isEmpty {
            UserDefaults.standard.removeObject(forKey: customIdDefaultsKey)
            UserDefaults.standard.synchronize()
        } else if persistCustomId {
            UserDefaults.standard.set(customId, forKey: customIdDefaultsKey)
            UserDefaults.standard.synchronize()
        }
        call.resolve()
    }

    @objc func _reset(toLastSuccessful: Bool, usePendingBundle: Bool) -> Bool {
        self.performReset(toLastSuccessful: toLastSuccessful, usePendingBundle: usePendingBundle, isInternal: false)
    }

    // Capture and restore the bundle and both generations under nextBundleLock.
    struct ResetRollback {
        let state: CapgoUpdater.ResetState
        let active: UInt64
        let queued: UInt64

        init(_ plugin: CapacitorUpdaterPlugin) {
            state = plugin.implementation.captureResetState()
            active = plugin.activeBundleGeneration
            queued = plugin.queuedBundleGeneration
        }
    }

    func restoreFailedResetLocked(_ rollback: ResetRollback) {
        self.activeBundleGeneration = rollback.active
        self.restoreResetStateKeepingAppQueueUnderLock(rollback.state, stagedQueueGeneration: rollback.queued)
    }

    func performReset(toLastSuccessful: Bool, usePendingBundle: Bool, isInternal: Bool) -> Bool {
        guard self.canPerformResetTransition() else { return false }

        if usePendingBundle {
            self.nextBundleLock.lock()
            guard let pending = self.implementation.getNextBundle(), !pending.isErrorStatus() else {
                self.nextBundleLock.unlock()
                logger.error("No pending bundle available to reset to")
                return false
            }
            // Reject permanently ineligible bundles before taking a reversible reload snapshot.
            guard self.fallbackMeetsVersionFloor(pending) else {
                if self.implementation.clearNextBundleIfMatches(bundleId: pending.getId()) {
                    self.queuedBundleGeneration &+= 1
                }
                self.nextBundleLock.unlock()
                return false
            }
            guard self.implementation.canSet(bundle: pending) else {
                self.nextBundleLock.unlock()
                logger.error("Pending bundle is not installable")
                return false
            }
            let rollback = ResetRollback(self)
            let previousBundleName = self.implementation.getCurrentBundle().getVersionName()
            self.implementation.prepareResetStateForTransition()
            logger.info("Resetting to pending bundle: \(pending.toString())")
            let didApplyPendingBundle: Bool
            if pending.isBuiltin() {
                didApplyPendingBundle = true
            } else {
                didApplyPendingBundle = self.implementation.stageBundleActivation(id: pending.getId())
            }
            guard didApplyPendingBundle else {
                self.restoreFailedResetLocked(rollback)
                self.nextBundleLock.unlock()
                return false
            }
            self.activeBundleGeneration &+= 1
            let stagedActiveGeneration = self.activeBundleGeneration
            let stagedQueueGeneration = self.queuedBundleGeneration
            self.nextBundleLock.unlock()

            if self._reload() {
                self.nextBundleLock.lock()
                guard self.activeBundleGeneration == stagedActiveGeneration else {
                    self.nextBundleLock.unlock()
                    logger.info("Reset to pending bundle \(pending.getId()) was superseded by a concurrent activation.")
                    return true
                }
                self.notifyBundleSet(pending)
                if self.queuedBundleGeneration == stagedQueueGeneration {
                    _ = self.implementation.setNextBundle(next: Optional<String>.none)
                }
                self.nextBundleLock.unlock()
                if !pending.isBuiltin() {
                    self.implementation.finalizePendingReload(bundle: pending, previousBundleName: previousBundleName)
                }
                self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: isInternal)
                return true
            }
            self.nextBundleLock.lock()
            guard self.activeBundleGeneration == stagedActiveGeneration else {
                self.nextBundleLock.unlock()
                logger.info("Reset to pending bundle \(pending.getId()) failed after reload but a concurrent activation replaced it.")
                return false
            }
            self.restoreFailedResetLocked(rollback)
            self.nextBundleLock.unlock()
            self.restoreLiveBundleStateAfterFailedReload()
            return false
        }

        return self.resetToLiveBundle(toLastSuccessful: toLastSuccessful, isInternal: isInternal)
    }

    private func resetToLiveBundle(toLastSuccessful: Bool, isInternal: Bool) -> Bool {
        self.nextBundleLock.lock()
        let rollback = ResetRollback(self)
        let previousBundleName = self.implementation.getCurrentBundle().getVersionName()
        let fallback = self.implementation.getFallbackBundle()
        var useFallback = toLastSuccessful && !fallback.isBuiltin()
            && self.implementation.canSet(bundle: fallback) && self.fallbackMeetsVersionFloor(fallback)
        var retryQueue: (id: String, generation: UInt64)?
        while true {
            self.implementation.prepareResetStateForTransition()
            if let retryQueue, self.queuedBundleGeneration == retryQueue.generation {
                self.implementation.restoreNextBundleId(retryQueue.id)
            }
            let applied = !useFallback || self.implementation.set(bundle: fallback)
            self.activeBundleGeneration &+= 1
            let staged = self.captureBundleGenerationsForPreviewRollbackUnderNextBundleLock()
            self.nextBundleLock.unlock()

            let reloaded = applied && self._reload()
            self.nextBundleLock.lock()
            guard self.activeBundleGeneration == staged.active else {
                self.nextBundleLock.unlock()
                return false
            }
            if reloaded {
                self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: isInternal)
                self.nextBundleLock.unlock()
                if useFallback { self.notifyBundleSet(fallback) }
                return true
            }
            if !isInternal {
                self.restoreFailedResetLocked(rollback)
                self.nextBundleLock.unlock()
                self.restoreLiveBundleStateAfterFailedReload()
                return false
            }
            guard useFallback else {
                self.nextBundleLock.unlock()
                return false
            }
            // The builtin retry must not consume a next() accepted during the fallback reload.
            if self.queuedBundleGeneration != staged.queued,
               let id = self.implementation.captureResetState().nextBundleId {
                retryQueue = (id, self.queuedBundleGeneration)
            }
            useFallback = false
        }
    }

    func canPerformResetTransition() -> Bool {
        guard let bridge = self.bridge else { return false }
        return (bridge.viewController as? CAPBridgeViewController) != nil
    }

    @objc func reset(_ call: CAPPluginCall) {
        let toLastSuccessful = call.getBool("toLastSuccessful") ?? false
        let usePendingBundle = call.getBool("usePendingBundle") ?? false
        if self._reset(toLastSuccessful: toLastSuccessful, usePendingBundle: usePendingBundle) {
            call.resolve()
        } else {
            logger.error("Reset failed")
            call.reject("Reset failed")
        }
    }

    @objc func current(_ call: CAPPluginCall) {
        let bundle: BundleInfo = self.implementation.getCurrentBundle()
        call.resolve([
            "bundle": bundle.toJSON(),
            "native": self.currentVersionNative.description
        ])
    }

    private func reportAppLaunchStart() {
        guard !launchStartReported else {
            return
        }

        self.implementation.flushPendingVersionBelowNativeStat()

        guard !self.implementation.statsUrl.isEmpty else {
            return
        }

        launchStartReported = true
        let current = self.implementation.getCurrentBundle()
        self.implementation.sendStats(
            action: "app_launch_start",
            versionName: current.getVersionName(),
            oldVersionName: "",
            metadata: [
                "launch_started_at": String(launchStartedAtMs),
                "source": "plugin_load"
            ]
        )
    }

    private func reportAppLaunchReady(_ bundle: BundleInfo) {
        guard !self.implementation.statsUrl.isEmpty, self.claimLaunchReport(timeout: false) else {
            return
        }

        let duration = max(0, Int64(Date().timeIntervalSince1970 * 1000) - launchStartedAtMs)
        self.implementation.sendStats(
            action: "app_launch_ready",
            versionName: bundle.getVersionName(),
            oldVersionName: "",
            metadata: [
                "duration_ms": String(duration),
                "launch_started_at": String(launchStartedAtMs),
                "source": "notify_app_ready"
            ]
        )
    }

    /// The launch outcome is reported once: either ready or timeout, never both, never twice.
    private func claimLaunchReport(timeout: Bool) -> Bool {
        launchReportLock.lock()
        defer { launchReportLock.unlock() }
        if launchReadyReported || launchTimeoutReported {
            return false
        }
        if timeout {
            launchTimeoutReported = true
        } else {
            launchReadyReported = true
        }
        return true
    }

    private func reportAppLaunchTimeout(_ bundle: BundleInfo) {
        guard !self.implementation.statsUrl.isEmpty, self.claimLaunchReport(timeout: true) else {
            return
        }

        let duration = max(0, Int64(Date().timeIntervalSince1970 * 1000) - launchStartedAtMs)
        self.implementation.sendStats(
            action: "app_launch_timeout",
            versionName: bundle.getVersionName(),
            oldVersionName: "",
            metadata: [
                "duration_ms": String(duration),
                "launch_started_at": String(launchStartedAtMs),
                "timeout_ms": String(appReadyTimeout),
                "source": "app_ready_timeout"
            ]
        )
    }

    static func shouldAcceptReadyCall(guardArmed: Bool, expectedGeneration: Int, reportedGeneration: Int?) -> Bool {
        if !guardArmed {
            return true
        }
        guard let reportedGeneration else {
            return false
        }
        return reportedGeneration == expectedGeneration
    }

    static func readyGenerationScript(_ generation: Int) -> String {
        // Wrap Capacitor.nativePromise, not the plugin proxy. registerPlugin's get trap
        // ignores assignments to notifyAppReady. Each document keeps its own generation.
        return "(function(){window.__CAPGO_READY_GEN=\(generation);if(window.__capgoReadyBridge)return;function arm(){var cap=window.Capacitor;if(!cap||typeof cap.nativePromise!=='function'||cap.__capgoNativePromise)return false;var orig=cap.nativePromise.bind(cap);cap.nativePromise=function(pluginName,methodName,options){if(pluginName==='CapacitorUpdater'&&methodName==='notifyAppReady'){var next={};if(options&&typeof options==='object'){for(var k in options){if(Object.prototype.hasOwnProperty.call(options,k))next[k]=options[k];}}next.loadGeneration=window.__CAPGO_READY_GEN;options=next;}return orig(pluginName,methodName,options);};cap.__capgoNativePromise=true;window.__capgoReadyBridge=true;return true;}if(!arm()){var n=0;var t=setInterval(function(){if(arm()||++n>100)clearInterval(t);},20);}})();"
    }

    private func armReadyGuard(webView: WKWebView?) {
        let generation = self.readyGeneration + 1
        guard let webView else {
            logger.warn("Cannot stamp notifyAppReady generation without a webview")
            self.readyGuardArmed = false
            return
        }
        let userScript = WKUserScript(
            source: CapacitorUpdaterPlugin.readyGenerationScript(generation),
            injectionTime: .atDocumentStart,
            forMainFrameOnly: true
        )
        webView.configuration.userContentController.addUserScript(userScript)
        self.readyGeneration = generation
        self.readyGuardArmed = true
    }

    private func reportedReadyGeneration(_ call: CAPPluginCall) -> Int? {
        if let generation = call.getInt("loadGeneration") {
            return generation
        }
        // The bridge often boxes JS numbers as NSNumber, which getInt does not cast.
        if let number = call.getValue("loadGeneration") as? NSNumber {
            return number.intValue
        }
        return nil
    }

    private func acceptsReadyCall(_ call: CAPPluginCall) -> Bool {
        let reported = self.readyGuardArmed ? self.reportedReadyGeneration(call) : nil
        return CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: self.readyGuardArmed,
            expectedGeneration: self.readyGeneration,
            reportedGeneration: reported
        )
    }

    @objc func notifyAppReady(_ call: CAPPluginCall) {
        if !self.acceptsReadyCall(call) {
            logger.info("Ignoring notifyAppReady from a page that is no longer current")
            call.resolve(["bundle": self.implementation.getCurrentBundle().toJSON()])
            return
        }
        self.semaphoreDown()
        self.nextBundleLock.lock()
        let bundle = self.implementation.getCurrentBundle()
        self.implementation.setSuccess(bundle: bundle, autoDeletePrevious: self.autoDeletePrevious)
        self.nextBundleLock.unlock()
        self.reportAppLaunchReady(bundle)
        logger.info("Current bundle loaded successfully. [notifyAppReady was called] \(bundle.toString())")
        #if CAPGO_UPDATER_PREVIEW
        self.clearIncomingPreviewTransition()
        self.hidePreviewTransitionLoader(reason: "notify-app-ready")
        #endif

        call.resolve(["bundle": bundle.toJSON()])
    }

    @objc func setMultiDelay(_ call: CAPPluginCall) {
        guard let delayConditionList = call.getValue("delayConditions") else {
            logger.error("setMultiDelay called without delayCondition")
            call.reject("setMultiDelay called without delayCondition")
            return
        }

        var conditionsPayload: Any = delayConditionList
        if var modifiableList = delayConditionList as? [[String: Any]] {
            for i in 0..<modifiableList.count {
                if let kind = modifiableList[i]["kind"] as? String,
                   kind == "background",
                   let value = modifiableList[i]["value"] as? String,
                   value.isEmpty {
                    modifiableList[i]["value"] = "0"
                }
            }
            conditionsPayload = modifiableList
        }

        let delayConditions: String = toJson(object: conditionsPayload)
        let previousConditions = UserDefaults.standard.string(
            forKey: DelayUpdateUtils.DELAY_CONDITION_PREFERENCES
        ) ?? "[]"
        let previousMode = delayUpdateUtils.getConditionMode()
        guard delayUpdateUtils.setMultiDelay(delayConditions: delayConditions) else {
            if !delayUpdateUtils.setMultiDelay(delayConditions: previousConditions) {
                logger.error("Failed to restore previous delay conditions after setMultiDelay failure")
            }
            call.reject("Failed to delay update")
            return
        }
        let conditionMode = call.getString("conditionMode") ?? DelayUpdateUtils.DELAY_CONDITION_MODE_AND
        guard delayUpdateUtils.setConditionMode(conditionMode) else {
            if !delayUpdateUtils.setMultiDelay(delayConditions: previousConditions) {
                logger.error("Failed to restore previous delay conditions after setConditionMode failure")
            }
            if !delayUpdateUtils.setConditionMode(previousMode) {
                logger.error("Failed to restore previous delay condition mode after setConditionMode failure")
            }
            call.reject("Failed to delay update")
            return
        }
        call.resolve()
    }

    // Note: _setMultiDelay and _cancelDelay methods have been moved to DelayUpdateUtils class

    @objc func cancelDelay(_ call: CAPPluginCall) {
        if delayUpdateUtils.cancelDelay(source: "JS") {
            call.resolve()
        } else {
            call.reject("Failed to cancel delay")
        }
    }

    // Note: _checkCancelDelay method has been moved to DelayUpdateUtils class

    private func _isAutoUpdateEnabled() -> Bool {
        #if CAPGO_UPDATER_PREVIEW
        if self.isPreviewSessionStateActive() {
            return false
        }
        #endif
        let instanceDescriptor = (self.bridge?.viewController as? CAPBridgeViewController)?.instanceDescriptor()
        if instanceDescriptor?.serverURL != nil {
            logger.warn("AutoUpdate is automatic disabled when serverUrl is set.")
        }
        return self.autoUpdate && self.updateUrl != "" && instanceDescriptor?.serverURL == nil
    }

    @objc func isAutoUpdateEnabled(_ call: CAPPluginCall) {
        call.resolve([
            "enabled": self._isAutoUpdateEnabled()
        ])
    }

    @objc func isAutoUpdateAvailable(_ call: CAPPluginCall) {
        let instanceDescriptor = (self.bridge?.viewController as? CAPBridgeViewController)?.instanceDescriptor()
        let isAvailable = instanceDescriptor?.serverURL == nil
        call.resolve([
            "available": isAvailable
        ])
    }

    func checkAppReady() {
        self.appReadyCheck?.cancel()
        self.appReadyCheck = DispatchWorkItem(block: {
            self.DeferredNotifyAppReadyCheck()
        })
        logger.info("Wait for \(self.appReadyTimeout) ms, then check for notifyAppReady")
        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(self.appReadyTimeout), execute: self.appReadyCheck!)
    }

    func checkRevert() {
        // Automatically roll back to fallback version if notifyAppReady has not been called yet
        let current: BundleInfo = self.implementation.getCurrentBundle()
        if current.isBuiltin() {
            logger.info("Built-in bundle is active. We skip the check for notifyAppReady.")
            return
        }
        #if CAPGO_UPDATER_PREVIEW
        if self.isPreviewSessionStateActive() {
            logger.info("Preview session is active. We skip the check for notifyAppReady.")
            return
        }
        #endif

        logger.info("Current bundle is: \(current.toString())")

        if BundleStatus.SUCCESS.storedValue != current.getStatus() {
            logger.error("notifyAppReady was not called, roll back current bundle: \(current.toString())")
            logger.error("Did you forget to call 'notifyAppReady()' in your Capacitor App code?")
            self.notifyListenersOnMain("updateFailed", data: [
                "bundle": current.toJSON()
            ])
            self.persistLastFailedBundle(current)
            self.reportAppLaunchTimeout(current)
            self.implementation.sendStats(action: "update_fail", versionName: current.getVersionName())
            self.implementation.setError(bundle: current)
            _ = self.performReset(toLastSuccessful: true, usePendingBundle: false, isInternal: true)
            if self.autoDeleteFailed && !current.isBuiltin() {
                let failedId = current.getId()
                logger.info("Deleting failing bundle: \(current.toString())")
                // Mark before async work so kill/OOM still resumes via drainPendingDeletes.
                self.implementation.saveBundleInfo(
                    id: failedId,
                    bundle: current.setStatus(status: BundleStatus.DELETING.storedValue)
                )
                UserDefaults.standard.synchronize()
                DispatchQueue.global(qos: .utility).async {
                    let res = self.implementation.delete(id: failedId, removeInfo: false)
                    if res {
                        self.logger.info("Failed bundle deleted: \(failedId)")
                    } else {
                        self.logger.error("Failed to delete failed bundle: \(failedId)")
                    }
                }
            }
        } else {
            logger.info("notifyAppReady was called. This is fine: \(current.toString())")
        }
    }

    func DeferredNotifyAppReadyCheck() {
        self.appReadyCheck = nil
        // A suspended app can resume with this timer already expired, before willEnterForeground
        // re-arms it: its page could not run yet, so wait for the check of the next foreground.
        if self.appInBackground {
            logger.info("App is in background, notifyAppReady check deferred to the next foreground")
            return
        }
        self.checkRevert()
    }

    func endBackGroundTask(forCheckGeneration generation: UInt64? = nil) {
        guard let generation else {
            return
        }
        self.backgroundTaskRegistryLock.lock()
        let taskID = self.backgroundTasksByCheckGeneration.removeValue(forKey: generation) ?? .invalid
        self.backgroundTaskRegistryLock.unlock()
        guard taskID != .invalid else {
            return
        }
        UIApplication.shared.endBackgroundTask(taskID)
    }

    func notifyBundleSet(_ bundle: BundleInfo) {
        self.notifyListenersOnMain("set", data: ["bundle": bundle.toJSON()], retainUntilConsumed: true)
    }

    func sendReadyToJs(current: BundleInfo, msg: String) {
        logger.info("sendReadyToJs")
        DispatchQueue.global().async {
            // Only wait after load()/reload() armed the semaphore. Foreground resumes
            // with autoUpdate disabled call sendReadyToJs again without a fresh
            // notifyAppReady(), so waiting there always timed out after appReadyTimeout.
            if self.consumePendingNotifyAppReady() {
                self.semaphoreWait(waitTime: self.appReadyTimeout)
            }
            self.notifyListenersOnMain("appReady", data: ["bundle": current.toJSON(), "status": msg], retainUntilConsumed: true)

            // Auto hide splashscreen if enabled
            // We show it on background when conditions are met, so we should hide it on foreground regardless of update outcome
            if self.autoSplashscreen {
                self.hideSplashscreen()
            }
            #if CAPGO_UPDATER_PREVIEW
            self.hidePreviewTransitionLoader(reason: "app-ready")
            #endif
        }
    }

    private func consumePendingNotifyAppReady() -> Bool {
        let shouldWait = pendingNotifyAppReady
        pendingNotifyAppReady = false
        return shouldWait
    }

    private func clearPendingNotifyAppReady() {
        pendingNotifyAppReady = false
    }

    private func hideSplashscreen() {
        if Thread.isMainThread {
            self.performHideSplashscreen()
        } else {
            DispatchQueue.main.async {
                self.performHideSplashscreen()
            }
        }
    }

    private func performHideSplashscreen() {
        self.removeSplashscreenLoader()
        self.splashscreenInvocationToken += 1
        self.invokeSplashscreenAction(
            .hide,
            retriesRemaining: self.splashscreenMaxRetries,
            requestToken: self.splashscreenInvocationToken
        )
    }

    private func showSplashscreen() {
        if Thread.isMainThread {
            self.performShowSplashscreen()
        } else {
            DispatchQueue.main.async {
                self.performShowSplashscreen()
            }
        }
    }

    private func performShowSplashscreen() {
        self.cancelSplashscreenTimeout()
        self.autoSplashscreenTimedOut = false
        self.splashscreenInvocationToken += 1
        self.invokeSplashscreenAction(
            .show,
            retriesRemaining: self.splashscreenMaxRetries,
            requestToken: self.splashscreenInvocationToken
        )

        self.addSplashscreenLoaderIfNeeded()
        self.scheduleSplashscreenTimeout()
    }

    private func splashscreenOptions(methodName: String) -> [String: Any] {
        methodName == "show" ? ["autoHide": false, "fadeInDuration": 0] : [:]
    }

    private func splashscreenCompletedMessage(methodName: String) -> String {
        methodName == "show" ? "Splashscreen shown automatically" : "Splashscreen hidden automatically"
    }

    func splashscreenOptionsForTesting(methodName: String) -> [String: Any] {
        self.splashscreenOptions(methodName: methodName)
    }

    func isCurrentSplashscreenInvocationTokenForTesting(_ requestToken: Int) -> Bool {
        requestToken == self.splashscreenInvocationToken
    }

    func advanceSplashscreenInvocationTokenForTesting() {
        self.splashscreenInvocationToken += 1
    }

    private enum SplashscreenAction {
        case show
        case hide

        var methodName: String {
            switch self {
            case .show:
                return "show"
            case .hide:
                return "hide"
            }
        }

        var unavailableMessageVerb: String {
            switch self {
            case .show:
                return "showing"
            case .hide:
                return "hiding"
            }
        }
    }

    private func splashscreenOptionsJSON(methodName: String) -> String {
        let options = self.splashscreenOptions(methodName: methodName)
        guard !options.isEmpty,
              let data = try? JSONSerialization.data(withJSONObject: options),
              let json = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return json
    }

    private func splashscreenPluginExposesMethod(_ methodName: String, on plugin: CAPPlugin) -> Bool {
        guard let bridgedPlugin = plugin as? CAPBridgedPlugin else {
            return false
        }
        return bridgedPlugin.pluginMethods.contains { $0.name == methodName }
    }

    private func splashscreenBridgeScript(for action: SplashscreenAction) -> String {
        let optionsJSON = self.splashscreenOptionsJSON(methodName: action.methodName)
        return """
        var cap = window.Capacitor;
        if (!cap || typeof cap.nativePromise !== 'function') {
          throw new Error('Capacitor bridge not ready');
        }
        return await cap.nativePromise('\(self.splashscreenPluginName)', '\(action.methodName)', \(optionsJSON));
        """
    }

    // iOS < 14 fallback for v5/v6 LTS branches: evaluateJavaScript cannot await Promises,
    // so this path is intentionally fire-and-forget once the Capacitor bridge is available
    // (sync bridge-not-ready throws still trigger retry). Keeping cancelSplashscreenTimeout()
    // on .hide avoids falsely setting autoSplashscreenTimedOut and disabling direct updates.
    private func splashscreenLegacyBridgeScript(for action: SplashscreenAction) -> String {
        let optionsJSON = self.splashscreenOptionsJSON(methodName: action.methodName)
        return """
        (function() {
          var cap = window.Capacitor;
          if (!cap || typeof cap.nativePromise !== 'function') {
            throw new Error('Capacitor bridge not ready');
          }
          Promise.resolve(cap.nativePromise('\(self.splashscreenPluginName)', '\(action.methodName)', \(optionsJSON))).catch(function() {});
          return true;
        })();
        """
    }

    private func invokeSplashscreenAction(
        _ action: SplashscreenAction,
        retriesRemaining: Int,
        requestToken: Int
    ) {
        guard requestToken == self.splashscreenInvocationToken else {
            return
        }

        guard let bridge = self.bridge else {
            self.retrySplashscreenAction(
                action,
                retriesRemaining: retriesRemaining,
                requestToken: requestToken,
                message: "Bridge not available for \(action.unavailableMessageVerb) splashscreen with autoSplashscreen"
            )
            return
        }

        guard let splashScreenPlugin = bridge.plugin(withName: self.splashscreenPluginName) else {
            self.retrySplashscreenAction(
                action,
                retriesRemaining: retriesRemaining,
                requestToken: requestToken,
                message: "autoSplashscreen: SplashScreen plugin not found. Install @capacitor/splash-screen plugin."
            )
            return
        }

        guard self.splashscreenPluginExposesMethod(action.methodName, on: splashScreenPlugin) else {
            self.retrySplashscreenAction(
                action,
                retriesRemaining: retriesRemaining,
                requestToken: requestToken,
                message: "autoSplashscreen: SplashScreen plugin does not expose \(action.methodName)(). Make sure @capacitor/splash-screen plugin is properly installed."
            )
            return
        }

        guard let webView = bridge.webView else {
            self.retrySplashscreenAction(
                action,
                retriesRemaining: retriesRemaining,
                requestToken: requestToken,
                message: "WebView not available for \(action.unavailableMessageVerb) splashscreen with autoSplashscreen"
            )
            return
        }

        let handleCompletion: (Any?, Error?) -> Void = { [weak self] (_, error) in
            guard let self = self, requestToken == self.splashscreenInvocationToken else {
                return
            }
            if let error {
                self.retrySplashscreenAction(
                    action,
                    retriesRemaining: retriesRemaining,
                    requestToken: requestToken,
                    message: "Failed to invoke SplashScreen \(action.methodName) via Capacitor bridge: \(error.localizedDescription)"
                )
                return
            }
            if action == .hide {
                self.cancelSplashscreenTimeout()
            }
            self.logger.info("Called SplashScreen \(action.methodName) method")
            self.logger.info(self.splashscreenCompletedMessage(methodName: action.methodName))
        }
        let runInvocation = { [weak self] in
            guard let self = self, requestToken == self.splashscreenInvocationToken else {
                return
            }
            if #available(iOS 14.0, *) {
                let script = self.splashscreenBridgeScript(for: action)
                webView.capgo_callAsyncJavaScriptInPage(script, arguments: [:], completionHandler: handleCompletion)
            } else {
                let legacyScript = self.splashscreenLegacyBridgeScript(for: action)
                webView.evaluateJavaScript(legacyScript, completionHandler: handleCompletion)
            }
        }

        if Thread.isMainThread {
            runInvocation()
        } else {
            DispatchQueue.main.async(execute: runInvocation)
        }
    }

    private func retrySplashscreenAction(
        _ action: SplashscreenAction,
        retriesRemaining: Int,
        requestToken: Int,
        message: String
    ) {
        guard retriesRemaining > 0 else {
            if action == .show {
                self.logger.warn(message)
                return
            }

            self.logger.error("\(message). Scheduling another hide retry.")
            DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(self.splashscreenRetryDelayMilliseconds)) { [weak self] in
                guard let self = self, requestToken == self.splashscreenInvocationToken else {
                    return
                }
                self.invokeSplashscreenAction(
                    action,
                    retriesRemaining: self.splashscreenMaxRetries,
                    requestToken: requestToken
                )
            }
            return
        }

        self.logger.info("\(message). Retrying.")
        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(self.splashscreenRetryDelayMilliseconds)) { [weak self] in
            guard let self = self, requestToken == self.splashscreenInvocationToken else {
                return
            }
            self.invokeSplashscreenAction(
                action,
                retriesRemaining: retriesRemaining - 1,
                requestToken: requestToken
            )
        }
    }

    func createLoaderOverlay(
        backgroundColor: UIColor,
        isUserInteractionEnabled: Bool,
        indicatorColor: UIColor?
    ) -> (container: UIView, indicator: UIActivityIndicatorView) {
        let container = UIView()
        container.translatesAutoresizingMaskIntoConstraints = false
        container.backgroundColor = backgroundColor
        container.isUserInteractionEnabled = isUserInteractionEnabled

        let indicatorStyle: UIActivityIndicatorView.Style
        if #available(iOS 13.0, *) {
            indicatorStyle = .large
        } else {
            indicatorStyle = .whiteLarge
        }

        let indicator = UIActivityIndicatorView(style: indicatorStyle)
        indicator.translatesAutoresizingMaskIntoConstraints = false
        indicator.hidesWhenStopped = false
        if let indicatorColor = indicatorColor {
            indicator.color = indicatorColor
        }
        indicator.startAnimating()

        return (container, indicator)
    }

    func attachLoaderOverlay(
        _ overlay: (container: UIView, indicator: UIActivityIndicatorView),
        to rootView: UIView
    ) {
        overlay.container.addSubview(overlay.indicator)
        rootView.addSubview(overlay.container)

        NSLayoutConstraint.activate([
            overlay.container.leadingAnchor.constraint(equalTo: rootView.leadingAnchor),
            overlay.container.trailingAnchor.constraint(equalTo: rootView.trailingAnchor),
            overlay.container.topAnchor.constraint(equalTo: rootView.topAnchor),
            overlay.container.bottomAnchor.constraint(equalTo: rootView.bottomAnchor),
            overlay.indicator.centerXAnchor.constraint(equalTo: overlay.container.centerXAnchor),
            overlay.indicator.centerYAnchor.constraint(equalTo: overlay.container.centerYAnchor)
        ])
    }

    private func addSplashscreenLoaderIfNeeded() {
        guard self.autoSplashscreenLoader else {
            return
        }

        let addLoader = {
            guard self.splashscreenLoaderContainer == nil else {
                return
            }
            guard let rootView = self.bridge?.viewController?.view else {
                self.logger.warn("autoSplashscreen: Unable to access root view for loader overlay")
                return
            }

            let indicatorColor: UIColor?
            if #available(iOS 13.0, *) {
                indicatorColor = UIColor.label
            } else {
                indicatorColor = nil
            }
            let overlay = self.createLoaderOverlay(
                backgroundColor: UIColor.clear,
                isUserInteractionEnabled: false,
                indicatorColor: indicatorColor
            )
            self.attachLoaderOverlay(overlay, to: rootView)
            self.splashscreenLoaderContainer = overlay.container
            self.splashscreenLoaderView = overlay.indicator
        }

        if Thread.isMainThread {
            addLoader()
        } else {
            DispatchQueue.main.async {
                addLoader()
            }
        }
    }

    private func removeSplashscreenLoader() {
        let removeLoader = {
            self.splashscreenLoaderView?.stopAnimating()
            self.splashscreenLoaderContainer?.removeFromSuperview()
            self.splashscreenLoaderView = nil
            self.splashscreenLoaderContainer = nil
        }

        if Thread.isMainThread {
            removeLoader()
        } else {
            DispatchQueue.main.async {
                removeLoader()
            }
        }
    }

    private func isDirectUpdateEligibleForLaunchSplashTimeout() -> Bool {
        if !self.autoUpdate || self.autoUpdateMode == Self.autoUpdateModeOnlyDownload {
            return false
        }
        if self.autoSplashscreenTimedOut {
            return false
        }
        switch directUpdateMode {
        case "false":
            return false
        case "always":
            return true
        case "atInstall":
            return self.wasRecentlyInstalledOrUpdated
        case "onLaunch":
            return !self.getOnLaunchDirectUpdateUsed()
        default:
            return false
        }
    }

    private func scheduleLaunchSplashscreenTimeoutIfNeeded() {
        guard self.autoSplashscreen else {
            return
        }
        guard self.isDirectUpdateEligibleForLaunchSplashTimeout() else {
            return
        }
        self.scheduleSplashscreenTimeout()
    }

    func hasSplashscreenTimeoutScheduledForTesting() -> Bool {
        self.autoSplashscreenTimeoutWorkItem != nil
    }

    func scheduleLaunchSplashscreenTimeoutIfNeededForTesting() {
        self.scheduleLaunchSplashscreenTimeoutIfNeeded()
    }

    func fireSplashscreenTimeoutForTesting() {
        self.autoSplashscreenTimeoutWorkItem?.perform()
        self.cancelSplashscreenTimeout()
    }

    private func recordSplashscreenTimeout() {
        splashscreenTimeoutStateLock.lock()
        defer { splashscreenTimeoutStateLock.unlock() }
        splashscreenTimedOut = true
        splashscreenTimeoutGeneration += 1
    }

    private func getSplashscreenTimeoutGeneration() -> Int {
        splashscreenTimeoutStateLock.lock()
        defer { splashscreenTimeoutStateLock.unlock() }
        return splashscreenTimeoutGeneration
    }

    private func isDirectUpdateAllowedAfterDownload(timeoutGeneration: Int) -> Bool {
        splashscreenTimeoutStateLock.lock()
        defer { splashscreenTimeoutStateLock.unlock() }
        // A later lifecycle cycle may clear the flag, but cannot revive an expired download.
        return !splashscreenTimedOut && splashscreenTimeoutGeneration == timeoutGeneration
    }

    private func scheduleSplashscreenTimeout() {
        guard self.autoSplashscreenTimeout > 0 else {
            return
        }

        let scheduleTimeout = { [weak self] in
            guard let self = self else { return }
            self.autoSplashscreenTimeoutWorkItem?.cancel()

            let workItem = DispatchWorkItem { [weak self] in
                guard let self = self else { return }
                self.recordSplashscreenTimeout()
                self.logger.info("autoSplashscreen timeout reached, hiding splashscreen")
                self.hideSplashscreen()
            }
            self.autoSplashscreenTimeoutWorkItem = workItem
            DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(self.autoSplashscreenTimeout), execute: workItem)
        }

        if Thread.isMainThread {
            scheduleTimeout()
        } else {
            DispatchQueue.main.async {
                scheduleTimeout()
            }
        }
    }

    private func cancelSplashscreenTimeout() {
        let cancelTimeout = {
            self.autoSplashscreenTimeoutWorkItem?.cancel()
            self.autoSplashscreenTimeoutWorkItem = nil
        }

        if Thread.isMainThread {
            cancelTimeout()
        } else {
            DispatchQueue.main.async {
                cancelTimeout()
            }
        }
    }

    private func checkIfRecentlyInstalledOrUpdated() -> Bool {
        let userDefaults = UserDefaults.standard
        let currentVersion = self.currentBuildVersion
        let lastKnownVersion = userDefaults.string(forKey: "LatestNativeBuildVersion") ?? "0"

        if lastKnownVersion == "0" {
            // First time running, consider it as recently installed
            return true
        } else if lastKnownVersion != currentVersion {
            // Version changed, consider it as recently updated
            return true
        }

        return false
    }

    private func shouldUseDirectUpdate() -> Bool {
        if !self.autoUpdate || self.autoUpdateMode == Self.autoUpdateModeOnlyDownload {
            return false
        }
        if self.autoSplashscreenTimedOut {
            return false
        }
        switch directUpdateMode {
        case "false":
            return false
        case "always":
            return true
        case "atInstall":
            if self.wasRecentlyInstalledOrUpdated {
                // Reset the flag after first use to prevent subsequent foreground events from using direct update
                self.wasRecentlyInstalledOrUpdated = false
                return true
            }
            return false
        case "onLaunch":
            if !self.getOnLaunchDirectUpdateUsed() {
                return true
            }
            return false
        default:
            logger.error("Invalid directUpdateMode: \"\(self.directUpdateMode)\". Supported values are: \"false\", \"always\", \"atInstall\", \"onLaunch\". Defaulting to \"false\" behavior.")
            return false
        }
    }

    private func configureAutoUpdateModeFromConfig() {
        if let configuredMode = getConfig().getString("autoUpdate"),
           configuredMode != "",
           configuredMode != "true",
           configuredMode != "false" {
            autoUpdateMode = Self.normalizedAutoUpdateMode(configuredMode)
            if autoUpdateMode != configuredMode {
                logger.error(
                    "Invalid autoUpdate value: \"\(configuredMode)\". Supported values are: true, false, " +
                        "\"off\", \"atBackground\", \"atInstall\", \"onLaunch\", \"always\", \"onlyDownload\". Defaulting to \"atBackground\"."
                )
            }
        } else {
            let configuredMode = getConfig().getString("autoUpdate")
            let enabled = configuredMode != nil ? configuredMode == "true" : getConfig().getBoolean("autoUpdate", true)
            autoUpdateMode = enabled
                ? Self.autoUpdateModeForLegacyDirectUpdateMode(resolveLegacyDirectUpdateModeFromConfig())
                : Self.autoUpdateModeOff
        }

        autoUpdate = Self.isAutoUpdateModeEnabled(autoUpdateMode)
        directUpdateMode = Self.directUpdateModeForAutoUpdateMode(autoUpdateMode)
        directUpdate = Self.isDirectUpdateMode(directUpdateMode)
    }

    private func resolveLegacyDirectUpdateModeFromConfig() -> String {
        if let directUpdateString = getConfig().getString("directUpdate") {
            if directUpdateString == "true" {
                return Self.autoUpdateModeAlways
            }
            if directUpdateString == "false" || Self.isDirectUpdateMode(directUpdateString) {
                return directUpdateString
            }
            logger.error(
                "Invalid directUpdate value: \"\(directUpdateString)\". Supported values are: false, true, " +
                    "\"always\", \"atInstall\", \"onLaunch\". Defaulting to \"false\"."
            )
            return "false"
        }

        return getConfig().getBoolean("directUpdate", false) ? Self.autoUpdateModeAlways : "false"
    }

    static func normalizedAutoUpdateMode(_ value: String?) -> String {
        guard let value else {
            return autoUpdateModeBackground
        }
        switch value {
        case "false", autoUpdateModeOff:
            return autoUpdateModeOff
        case "true", autoUpdateModeBackground:
            return autoUpdateModeBackground
        case autoUpdateModeInstall, autoUpdateModeLaunch, autoUpdateModeAlways, autoUpdateModeOnlyDownload:
            return value
        default:
            return autoUpdateModeBackground
        }
    }

    static func normalizedShakeMenuGesture(_ value: String?) -> String {
        guard let value, !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            return shakeMenuGestureShake
        }
        let normalized = value.trimmingCharacters(in: .whitespacesAndNewlines)
        if normalized == shakeMenuGestureThreeFingerPinch {
            return shakeMenuGestureThreeFingerPinch
        }
        return shakeMenuGestureShake
    }

    #if CAPGO_UPDATER_SHAKE_MENU
    static func isSupportedShakeMenuGesture(_ value: String?) -> Bool {
        guard let value else {
            return true
        }
        let normalized = value.trimmingCharacters(in: .whitespacesAndNewlines)
        if normalized.isEmpty {
            return false
        }
        return normalized == shakeMenuGestureShake || normalized == shakeMenuGestureThreeFingerPinch
    }
    #endif

    static func autoUpdateModeForLegacyDirectUpdateMode(_ directUpdateMode: String) -> String {
        switch directUpdateMode {
        case autoUpdateModeInstall, autoUpdateModeLaunch, autoUpdateModeAlways:
            return directUpdateMode
        default:
            return autoUpdateModeBackground
        }
    }

    static func directUpdateModeForAutoUpdateMode(_ autoUpdateMode: String) -> String {
        switch autoUpdateMode {
        case autoUpdateModeInstall, autoUpdateModeLaunch, autoUpdateModeAlways:
            return autoUpdateMode
        default:
            return "false"
        }
    }

    static func isAutoUpdateModeEnabled(_ autoUpdateMode: String) -> Bool {
        autoUpdateMode != autoUpdateModeOff
    }

    static func shouldAutoUpdateModeSetNextBundle(_ autoUpdateMode: String) -> Bool {
        isAutoUpdateModeEnabled(autoUpdateMode) && autoUpdateMode != autoUpdateModeOnlyDownload
    }

    /// Incomplete leftovers that coalescing may delete when no in-process download owns the version.
    static func shouldRetryDownloadForExistingBundle(_ bundle: BundleInfo) -> Bool {
        bundle.isDeleted() || bundle.isDeleting() || bundle.isDownloading()
    }

    private func shouldRetryDownloadForExistingBundle(
        _ bundle: BundleInfo,
        latestVersionName: String,
        current: BundleInfo
    ) -> Bool {
        if bundle.isDownloaded() && !bundle.isDownloading() && !bundle.isErrorStatus()
            && self.implementation.isBundleOnDisk(id: bundle.getId()) {
            return false
        }
        if bundle.isDownloading() && self.isVersionDownloadInProgress(version: latestVersionName) {
            if !self.implementation.isInterruptedDownloadBundle(bundleId: bundle.getId()) {
                return false
            }
        }
        // A usable queued bundle of this version takes precedence over a tombstone; an unusable one must not veto it.
        if bundle.isDeleted() || bundle.isDeleting(),
           self.usableQueuedBundle(latestVersionName: latestVersionName, excluding: bundle.getId()) != nil {
            return false
        }
        let bundleOnDisk = self.implementation.isBundleOnDisk(id: bundle.getId())
        let retryCount = self.implementation.incompleteDownloadRetryCount(version: latestVersionName)
        let integrityBlocked = self.implementation.isIntegrityBlockedVersion(version: latestVersionName)
        let isCurrent = current.getId() == bundle.getId()
            && current.getVersionName() == latestVersionName
            && current.getStatus() == BundleStatus.SUCCESS.storedValue
        let isQueuedNext = self.implementation.getNextBundle()?.getId() == bundle.getId()
        let interrupted = self.implementation.isInterruptedDownloadBundle(bundleId: bundle.getId())
        return CapgoUpdater.shouldRetryDownloadForExistingBundle(
            bundle,
            bundleOnDisk: bundleOnDisk,
            incompleteRetryCount: retryCount,
            integrityBlocked: integrityBlocked,
            interruptedDownloadFailure: interrupted,
            isCurrentBundle: isCurrent,
            isQueuedNext: isQueuedNext
        )
    }

    private func shouldRetryDownloadForMissingBundle(latestVersionName: String) -> Bool {
        return self.implementation.incompleteDownloadRetryCount(version: latestVersionName) < CapgoUpdater.maxIncompleteDownloadRetries
    }

    /// The queued next bundle of this version when it is installable (stored, on disk, not failed or deleted).
    private func usableQueuedBundle(latestVersionName: String, excluding bundleId: String) -> BundleInfo? {
        guard let queued = self.implementation.getNextBundle(),
              latestVersionName == queued.getVersionName(),
              bundleId != queued.getId(),
              !queued.isDeleted(),
              !queued.isDeleting(),
              !queued.isErrorStatus(),
              !queued.isDownloading(),
              self.implementation.isBundleOnDisk(id: queued.getId()) else {
            return nil
        }
        return queued
    }

    private func preferredAutoUpdateBundle(existing: BundleInfo?, latestVersionName: String, offeredZipChecksum: String? = nil) -> BundleInfo? {
        guard let existing else {
            return nil
        }
        // A usable lookup result whose ZIP checksum matches the offer is the right bundle: a queued same-version
        // bundle with other content would only fail the checksum gate (which still runs before activation).
        if let offeredZipChecksum, !offeredZipChecksum.isEmpty,
           existing.getChecksum() == offeredZipChecksum,
           !existing.isErrorStatus(), !existing.isDeleted(), !existing.isDeleting(), !existing.isDownloading(),
           self.implementation.isBundleOnDisk(id: existing.getId()) {
            return existing
        }
        // Prefer the queued bundle only when it is usable; an errored or missing queued bundle must not
        // displace a usable lookup result.
        if let queued = self.usableQueuedBundle(latestVersionName: latestVersionName, excluding: existing.getId()) {
            return queued
        }
        if existing.isDeleted() || existing.isDeleting() {
            return nil
        }
        return existing
    }

    static func isDirectUpdateMode(_ directUpdateMode: String) -> Bool {
        directUpdateMode == autoUpdateModeInstall || directUpdateMode == autoUpdateModeLaunch || directUpdateMode == autoUpdateModeAlways
    }

    private func shouldAutoSetNextBundle() -> Bool {
        Self.shouldAutoUpdateModeSetNextBundle(autoUpdateMode)
    }

    static func shouldConsumeOnLaunchDirectUpdate(directUpdateMode: String, plannedDirectUpdate: Bool) -> Bool {
        plannedDirectUpdate && directUpdateMode == "onLaunch"
    }

    static func normalizedPeriodCheckDelaySeconds(_ value: Int) -> Int {
        guard value > 0 else {
            return 0
        }
        return max(600, value)
    }

    private func getOnLaunchDirectUpdateUsed() -> Bool {
        self.onLaunchDirectUpdateStateLock.lock()
        defer { self.onLaunchDirectUpdateStateLock.unlock() }
        return self.onLaunchDirectUpdateUsed
    }

    private func setOnLaunchDirectUpdateUsed(_ used: Bool) {
        self.onLaunchDirectUpdateStateLock.lock()
        self.onLaunchDirectUpdateUsed = used
        self.onLaunchDirectUpdateStateLock.unlock()
    }

    private func consumeOnLaunchDirectUpdateAttempt(plannedDirectUpdate: Bool) {
        guard Self.shouldConsumeOnLaunchDirectUpdate(directUpdateMode: self.directUpdateMode, plannedDirectUpdate: plannedDirectUpdate) else {
            return
        }

        self.setOnLaunchDirectUpdateUsed(true)
    }

    /// Test hook: sets an instant apply mode (`"false"`, `"always"`, `"atInstall"`, `"onLaunch"`) and the
    /// matching `autoUpdate` mode, as if it came from the config.
    func configureDirectUpdateModeForTesting(_ directUpdateMode: String, onLaunchDirectUpdateUsed: Bool = false) {
        self.directUpdateMode = directUpdateMode
        self.autoUpdateMode = Self.isDirectUpdateMode(directUpdateMode) ? directUpdateMode : Self.autoUpdateModeBackground
        self.autoUpdate = Self.isAutoUpdateModeEnabled(self.autoUpdateMode)
        self.directUpdate = Self.isDirectUpdateMode(self.directUpdateMode)
        self.setOnLaunchDirectUpdateUsed(onLaunchDirectUpdateUsed)
    }

    func configureAutoSplashscreenForTesting(enabled: Bool, timeoutMs: Int) {
        self.autoSplashscreen = enabled
        self.autoSplashscreenTimeout = max(0, timeoutMs)
    }

    func setWasRecentlyInstalledOrUpdatedForTesting(_ value: Bool) {
        self.wasRecentlyInstalledOrUpdated = value
    }

    func setUpdateUrlForTesting(_ updateUrl: String) {
        self.updateUrl = updateUrl
    }

    func notifyListenersOnMainForTesting(
        _ eventName: String,
        data: [String: Any]?,
        retainUntilConsumed: Bool,
        clearRetainedEvents: [String] = []
    ) {
        self.notifyListenersOnMain(
            eventName,
            data: data,
            retainUntilConsumed: retainUntilConsumed,
            clearRetainedEvents: clearRetainedEvents
        )
    }

    func seedRetainedUpdaterEventsForTesting(_ payloads: [Any]) {
        if retainedEventArguments == nil {
            retainedEventArguments = NSMutableDictionary()
        }
        retainedEventArguments?.setObject(NSMutableArray(array: payloads), forKey: Self.updaterEvent as NSString)
    }

    func retainedUpdaterEventPayloadTypesForTesting() -> [String] {
        guard let raw = retainedEventArguments?.object(forKey: Self.updaterEvent) else {
            return []
        }
        let payloads = CapacitorUpdaterPlugin.retainedUpdaterEventPayloads(from: raw) ?? [raw]
        return payloads.compactMap { payload in
            (payload as? [String: Any])?["type"] as? String
        }
    }

    func simulateTimedOutDownloadInProgressForTesting() {
        downloadLock.lock()
        downloadInProgress = true
        downloadStartTime = Date().addingTimeInterval(-(downloadTimeout + 1))
        downloadLock.unlock()
    }

    func simulateDownloadInProgressForTesting() {
        downloadLock.lock()
        downloadInProgress = true
        downloadActiveVersionName = nil
        downloadStartTime = Date()
        downloadLock.unlock()
    }

    /// Bumps `backgroundCheckGeneration` the same way a timed-out takeover does, without starting another check.
    func supersedeInFlightBackgroundCheckGenerationForTesting() {
        downloadLock.lock()
        backgroundCheckGeneration &+= 1
        downloadLock.unlock()
        clearAllRetainedNoNeedUpdateReplayOnMain()
    }

    func captureBackgroundCheckGenerationForTesting() -> UInt64 {
        self.downloadLock.lock()
        defer { self.downloadLock.unlock() }
        return self.backgroundCheckGeneration
    }

    @discardableResult
    func applyDownloadedBundleForDirectUpdateForTesting(
        _ next: BundleInfo,
        admittedBackgroundCheckGeneration: UInt64?
    ) -> DirectUpdateResult {
        self.applyDownloadedBundleForDirectUpdate(next, admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration)
    }

    func recordBackgroundCheckInstallSelectionCommittedForTesting(generation: UInt64, bundleId: String) {
        self.recordBackgroundCheckInstallSelectionCommitted(generation: generation, bundleId: bundleId)
    }

    func clearDownloadInProgressStateForTesting(
        forCheckGeneration generation: UInt64?,
        discardOlderPendingHandoffOnSuccessfulNoOffer: Bool
    ) {
        self.clearDownloadInProgressState(
            forCheckGeneration: generation,
            discardOlderPendingHandoffOnSuccessfulNoOffer: discardOlderPendingHandoffOnSuccessfulNoOffer
        )
    }

    @discardableResult
    func attemptQueueVerifiedHandoffBundleForTesting(
        _ bundle: BundleInfo,
        admittedBackgroundCheckGeneration: UInt64?,
        ownerGeneration: UInt64?
    ) -> Bool {
        return self.attemptQueueVerifiedHandoffBundle(
            bundle,
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
            bypassBackgroundCheckGenerationGuard: true,
            ownerGeneration: ownerGeneration
        ) == .queued
    }

    @discardableResult
    func attemptQueueVerifiedHandoffBundleForTesting(
        _ bundle: BundleInfo,
        admittedBackgroundCheckGeneration: UInt64?
    ) -> Bool {
        return self.attemptQueueVerifiedHandoffBundle(
            bundle,
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
            bypassBackgroundCheckGenerationGuard: true
        ) == .queued
    }

    func findReusableStoredBundleForTesting(
        version: String,
        expectedZipChecksum: String?,
        cleanupIncomplete: Bool
    ) -> BundleInfo? {
        let descriptor: VersionDownloadDescriptor
        if let expectedZipChecksum {
            descriptor = .zip(expectedChecksum: expectedZipChecksum, sessionKey: "")
        } else {
            descriptor = .manifest(entries: [], sessionKey: "")
        }
        return self.findReusableStoredBundle(
            version: version,
            descriptor: descriptor,
            expectedZipChecksum: expectedZipChecksum,
            cleanupIncomplete: cleanupIncomplete
        )
    }

    func seedPendingVerifiedBundleHandoffForTesting(bundle: BundleInfo, generation: UInt64) {
        self.downloadLock.lock()
        self.pendingVerifiedBundleHandoff = bundle
        self.pendingVerifiedBundleHandoffForGeneration = generation
        self.downloadLock.unlock()
    }

    func pendingVerifiedBundleHandoffGenerationForTesting() -> UInt64? {
        self.downloadLock.lock()
        defer { self.downloadLock.unlock() }
        return self.pendingVerifiedBundleHandoffForGeneration
    }

    @discardableResult
    func recordSupersededVerifiedBundleHandoffForTesting(
        _ bundle: BundleInfo,
        admittedBackgroundCheckGeneration: UInt64?
    ) -> Bool {
        return self.recordSupersededVerifiedBundleHandoff(
            bundle,
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
        ) == .queued
    }

    func recordAndNotifySupersededVerifiedBundleHandoffForTesting(
        _ bundle: BundleInfo,
        admittedBackgroundCheckGeneration: UInt64?
    ) {
        self.recordSupersededVerifiedBundleHandoff(
            bundle,
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
        )
    }

    func publishSuccessfulBackgroundInstallSelectionClearingNextForTesting(
        bundleId: String,
        admittedBackgroundCheckGeneration: UInt64?,
        stagedQueueGeneration: UInt64 = 0
    ) {
        self.publishSuccessfulBackgroundInstallSelectionClearingNext(
            bundleId: bundleId,
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
            stagedQueueGeneration: stagedQueueGeneration
        )
    }

    @discardableResult
    func flushPendingVerifiedBundleHandoffForOwningFailedCheckForTesting(admittedBackgroundCheckGeneration: UInt64) -> Bool {
        return self.flushPendingVerifiedBundleHandoff(
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
            plannedDirectUpdate: false,
            consumeForOwningFailedCheck: true
        ) == .queued
    }

    func clearRetainedNoNeedUpdateReplayIfReplayTokenCurrentForTesting(_ replayToken: UInt64) {
        self.clearRetainedNoNeedUpdateReplayOnMainIfReplayTokenCurrent(replayToken)
    }

    func simulateTimedOutAwaitingTakeoverForTesting() {
        downloadLock.lock()
        downloadInProgress = false
        downloadActiveVersionName = nil
        downloadStartTime = nil
        downloadTimedOutAwaitingTakeover = true
        downloadLock.unlock()
    }

    func selectionGenerationForQueuedInstallForTesting(bundleId: String) -> UInt64 {
        downloadLock.lock()
        defer { downloadLock.unlock() }
        return self.selectionGenerationForQueuedInstallUnlocked(bundleId: bundleId)
    }

    func flushPendingVerifiedBundleHandoffForTesting() {
        self.flushPendingVerifiedBundleHandoff(
            admittedBackgroundCheckGeneration: nil,
            plannedDirectUpdate: false,
            consumeForOwningFailedCheck: false
        )
    }

    func setPeriodCheckDelayForTesting(_ delay: Int) {
        self.periodCheckDelay = delay
    }

    func endBackGroundTaskWithNotifForTesting(
        msg: String,
        latestVersionName: String,
        current: BundleInfo,
        error: Bool,
        notifyNoNeedUpdate: Bool = true
    ) {
        self.endBackGroundTaskWithNotif(
            msg: msg,
            latestVersionName: latestVersionName,
            current: current,
            error: error,
            notifyNoNeedUpdate: notifyNoNeedUpdate
        )
    }

    func downloadBundleForTesting(
        urlString: String,
        version: String,
        sessionKey: String,
        checksum: String,
        manifestEntries: [ManifestEntry]?
    ) throws -> BundleInfo {
        try downloadBundle(
            urlString: urlString,
            version: version,
            sessionKey: sessionKey,
            checksum: checksum,
            manifestEntries: manifestEntries
        )
    }

    func recordCompletedZipDownloadForTesting(bundleId: String) {
        self.recordCompletedDownloadFingerprint(bundleId: bundleId, fingerprint: .zip)
    }

    var completedDownloadFingerprintIdsForTesting: Set<String> {
        self.downloadLock.lock()
        defer { self.downloadLock.unlock() }
        return Set(self.completedDownloadFingerprintsByBundleId.keys)
    }

    func queueBuiltinBundleAsNextForTesting() -> Bool {
        switch self.queueBuiltinBundleAsNext() {
        case .queuedWhileActiveIsBuiltin, .queuedWhileActiveIsOTA:
            return true
        default:
            return false
        }
    }

    func installNextForTesting() -> Bool {
        self.installNext()
    }

    func setAutoUpdateModeForTesting(_ autoUpdateMode: String) {
        self.autoUpdateMode = Self.normalizedAutoUpdateMode(autoUpdateMode)
        self.autoUpdate = Self.isAutoUpdateModeEnabled(self.autoUpdateMode)
        self.directUpdateMode = Self.directUpdateModeForAutoUpdateMode(self.autoUpdateMode)
        self.directUpdate = Self.isDirectUpdateMode(self.directUpdateMode)
    }

    func setCurrentBuildVersionForTesting(_ currentBuildVersion: String) {
        self.currentBuildVersion = currentBuildVersion
    }

    func resetStartupBundleAndReportAppLaunchStartForTesting(
        resetWhenUpdate: Bool,
        nativeBuildVersionChanged: Bool
    ) -> Bool {
        self.resetStartupBundleAndReportAppLaunchStart(
            resetWhenUpdate: resetWhenUpdate,
            nativeBuildVersionChanged: nativeBuildVersionChanged
        )
    }

    func reportAppLaunchStartForTesting() {
        self.reportAppLaunchStart()
    }

    func setAppReadyTimeoutForTesting(_ timeout: Int) {
        self.appReadyTimeout = timeout
    }

    func setDelayUpdateUtilsForTesting(_ delayUpdateUtils: DelayUpdateUtils) {
        self.delayUpdateUtils = delayUpdateUtils
    }

    func armPendingNotifyAppReadyForTesting() {
        pendingNotifyAppReady = true
    }

    func resetSemaphoreWaitTestingStateForTesting() {
        semaphoreWaitTestingLock.lock()
        didEnterSemaphoreWaitForTesting = false
        semaphoreWaitTestingLock.unlock()
    }

    var didEnterSemaphoreWaitForTestingState: Bool {
        semaphoreWaitTestingLock.lock()
        defer { semaphoreWaitTestingLock.unlock() }
        return didEnterSemaphoreWaitForTesting
    }

    func clearPendingNotifyAppReadyForTesting() {
        clearPendingNotifyAppReady()
    }

    var isPendingNotifyAppReadyForTesting: Bool {
        pendingNotifyAppReady
    }

    func shouldUseDirectUpdateForTesting() -> Bool {
        self.shouldUseDirectUpdate()
    }

    var hasConsumedOnLaunchDirectUpdateForTesting: Bool {
        self.getOnLaunchDirectUpdateUsed()
    }

    func setVersionDownloadInProgressForTesting(version: String) {
        downloadLock.lock()
        defer { downloadLock.unlock() }
        downloadInProgress = true
        downloadActiveVersionName = version
        downloadStartTime = Date()
    }

    func shouldRetryDownloadForExistingBundleForTesting(
        _ bundle: BundleInfo,
        latestVersionName: String,
        current: BundleInfo
    ) -> Bool {
        self.shouldRetryDownloadForExistingBundle(bundle, latestVersionName: latestVersionName, current: current)
    }

    /// Emits the `breakingAvailable` updater event for `version`. Empty versions are skipped.
    private func notifyBreakingEvents(version: String) {
        guard !version.isEmpty else {
            return
        }
        let payload: [String: Any] = ["version": version]
        self.notifyListenersOnMain("breakingAvailable", data: payload)
        self.notifyListenersOnMain("majorAvailable", data: payload)
    }

    private func shouldNotifyBreakingEvents(response: AppVersion) -> Bool {
        NativeUpdatePromptCoordinator.isNativeStoreUpdateBlock(response: response)
    }

    private func notifyBreakingEventsIfNeeded(response: AppVersion, version: String) {
        if self.shouldNotifyBreakingEvents(response: response) {
            let eventVersion = version.isEmpty ? self.implementation.getCurrentBundle().getVersionName() : version
            self.notifyBreakingEvents(version: eventVersion)
        }
        self.nativeUpdatePromptCoordinator?.maybeShowForUpdateBlock(response: response)
    }

    func currentBuildVersionForNativeUpdatePrompt() -> String {
        currentBuildVersion
    }

    func openAppStoreFromNativeUpdatePrompt() {
        let bundleId = implementation.appId
        let lookupUrl = "https://itunes.apple.com/lookup?bundleId=\(bundleId)"
        DispatchQueue.global(qos: .background).async {
            guard let url = URL(string: lookupUrl) else {
                self.logger.error("Invalid App Store lookup URL from native update prompt")
                return
            }

            let task = URLSession.shared.dataTask(with: url) { data, _, error in
                if let error = error {
                    self.logger.error("App Store lookup from native update prompt failed: \(error.localizedDescription)")
                    return
                }

                guard let data = data,
                      let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                      let results = json["results"] as? [[String: Any]],
                      let appInfo = results.first,
                      let trackId = appInfo["trackId"] as? Int else {
                    self.logger.error("App Store lookup from native update prompt did not return a trackId for bundleId \(bundleId)")
                    return
                }

                self.openAppStorePageFromNativeUpdatePrompt(urlString: "https://apps.apple.com/app/id\(trackId)")
            }
            task.resume()
        }
    }

    private func openAppStorePageFromNativeUpdatePrompt(urlString: String) {
        guard let url = URL(string: urlString) else {
            logger.error("Invalid App Store URL from native update prompt")
            return
        }
        DispatchQueue.main.async {
            UIApplication.shared.open(url, options: [:], completionHandler: nil)
        }
    }

    static func normalizedUpdateResponseKind(kind: String?) -> String {
        if let kind, ["up_to_date", "blocked", "failed"].contains(kind) {
            return kind
        }
        return "failed"
    }

    private func updateResponseKind(kind: String?) -> String {
        Self.normalizedUpdateResponseKind(kind: kind)
    }

    private func clearRetainedEventsForAutomaticNoNeedUpdate(preserveBlockedUpdateCheckResult: Bool) -> [String] {
        var events = ["noNeedUpdate"]
        if !preserveBlockedUpdateCheckResult {
            events.append("updateCheckResult")
        }
        return events
    }

    /// Emits `updateCheckResult` for an error / kind response and logs it.
    @discardableResult
    private func notifyUpdateCheckResult(
        backendError: String,
        res: AppVersion,
        current: BundleInfo,
        admittedBackgroundCheckGeneration: UInt64? = nil
    ) -> (kind: String, message: String, latestVersionName: String) {
        let responseKind = self.updateResponseKind(kind: res.kind)
        let responseMessage = res.message?.isEmpty == false ? res.message : nil
        let message = responseMessage ?? (backendError.isEmpty ? "server did not provide a message" : backendError)
        let latestVersionName = res.version.isEmpty ? current.getVersionName() : res.version
        let retainBlockedUpdateCheckResult = responseKind == "blocked" && periodCheckDelay == 0
        let clearBeforeResult = ["noNeedUpdate", "updateCheckResult"]
        let ownsBlockedResultAtSchedule: Bool
        if retainBlockedUpdateCheckResult, let admitted = admittedBackgroundCheckGeneration {
            ownsBlockedResultAtSchedule = self.backgroundCheckGenerationStillCurrent(admitted)
        } else {
            ownsBlockedResultAtSchedule = true
        }
        if ownsBlockedResultAtSchedule {
            self.notifyListenersOnMain("updateCheckResult", data: [
                "kind": responseKind,
                "error": backendError,
                "message": message,
                "statusCode": res.statusCode,
                "version": latestVersionName,
                "bundle": current.toJSON()
            ], retainUntilConsumed: retainBlockedUpdateCheckResult,
            clearRetainedEvents: clearBeforeResult,
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
            applyBackgroundCheckGenerationGuard: false,
            applyBackgroundCheckGenerationGuardToRetainedClears: true,
            applyBackgroundCheckGenerationGuardToRetainedRetention: retainBlockedUpdateCheckResult)
        }

        if responseKind == "up_to_date" {
            self.logger.info("No new version available")
        } else if responseKind == "blocked" {
            self.logger.info("Update check blocked with error: \(backendError)")
        } else {
            self.logger.error("getLatest failed with error: \(backendError)")
        }
        return (responseKind, message, latestVersionName)
    }

    private func endBackgroundDownloadAfterLatestError(
        res: AppVersion,
        current: BundleInfo,
        notifyLiveCompletion: Bool,
        plannedDirectUpdate: Bool,
        admittedBackgroundCheckGeneration: UInt64
    ) {
        let backendError = res.error ?? ""
        let (responseKind, message, latestVersionName) = self.notifyUpdateCheckResult(
            backendError: backendError,
            res: res,
            current: current,
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
        )
        self.notifyBreakingEventsIfNeeded(response: res, version: res.version)

        let isFailure = responseKind == "failed"
        let preserveBlockedUpdateCheckResult = responseKind == "blocked"
        if isFailure {
            // The check itself failed: nothing was downloaded, so report it apart from download_fail.
            self.implementation.sendStats(
                action: CapacitorUpdaterPlugin.updateCheckErrorAction,
                versionName: current.getVersionName(),
                oldVersionName: "",
                metadata: CapacitorUpdaterPlugin.updateCheckErrorMetadata(error: backendError, statusCode: res.statusCode)
            )
            self.flushPendingVerifiedBundleHandoff(
                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
                plannedDirectUpdate: plannedDirectUpdate,
                consumeForOwningFailedCheck: true
            )
        }
        self.endBackGroundTaskWithNotif(
            msg: message,
            latestVersionName: latestVersionName,
            current: current,
            error: isFailure,
            plannedDirectUpdate: plannedDirectUpdate,
            sendStats: false,
            notifyNoNeedUpdate: !isFailure || notifyLiveCompletion,
            preserveBlockedUpdateCheckResult: preserveBlockedUpdateCheckResult,
            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
        )
    }

    func endBackGroundTaskWithNotif(
        msg: String,
        latestVersionName: String,
        current: BundleInfo,
        error: Bool = true,
        plannedDirectUpdate: Bool = false,
        failureAction: String = "download_fail",
        failureEvent: String = "downloadFailed",
        sendStats: Bool = true,
        notifyNoNeedUpdate: Bool = true,
        retainNoNeedUpdate: Bool = true,
        directUpdateDelayed: Bool = false,
        preserveBlockedUpdateCheckResult: Bool = false,
        admittedBackgroundCheckGeneration: UInt64? = nil,
        clearSupersededRetainedReplay: Bool = false
    ) {
        self.consumeOnLaunchDirectUpdateAttempt(plannedDirectUpdate: plannedDirectUpdate)

        if clearSupersededRetainedReplay && !error {
            self.clearSupersededRetainedCheckReplayOnMainIfCheckOwnsReplay(
                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
            )
        }
        if error {
            if sendStats {
                self.implementation.sendStats(action: failureAction, versionName: current.getVersionName())
            }
            self.notifyListenersOnMain(
                failureEvent,
                data: ["version": latestVersionName],
                clearRetainedEvents: ["noNeedUpdate", "updateCheckResult"],
                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
            )
        }
        // v8 completion events for errors and queued updates must never replace a retained offer.
        let retainCompletion = !error && retainNoNeedUpdate
        if notifyNoNeedUpdate {
            let ownsCompletionAtSchedule: Bool
            if let admitted = admittedBackgroundCheckGeneration {
                ownsCompletionAtSchedule = self.backgroundCheckGenerationStillCurrent(admitted)
            } else {
                ownsCompletionAtSchedule = true
            }
            if ownsCompletionAtSchedule {
                self.notifyListenersOnMain(
                    "noNeedUpdate",
                    data: ["bundle": current.toJSON()],
                    retainUntilConsumed: retainCompletion,
                    clearRetainedEvents: retainCompletion ? self.clearRetainedEventsForAutomaticNoNeedUpdate(
                        preserveBlockedUpdateCheckResult: preserveBlockedUpdateCheckResult
                    ) : [],
                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
                    applyBackgroundCheckGenerationGuard: false,
                    applyBackgroundCheckGenerationGuardToRetainedClears: true,
                    applyBackgroundCheckGenerationGuardToRetainedRetention: true
                )
            }
        }
        self.sendReadyToJs(current: current, msg: msg)
        logger.info("endBackGroundTaskWithNotif \(msg) current: \(current.getVersionName()) latestVersionName: \(latestVersionName)")
        let discardOlderHandoffs = !error && ((notifyNoNeedUpdate && retainNoNeedUpdate) || directUpdateDelayed)
        self.clearDownloadInProgressState(
            forCheckGeneration: admittedBackgroundCheckGeneration,
            discardOlderPendingHandoffOnSuccessfulNoOffer: discardOlderHandoffs
        )
        self.endBackGroundTask(forCheckGeneration: admittedBackgroundCheckGeneration)
    }

    private func isDownloadStuckOrTimedOut() -> Bool {
        downloadLock.lock()
        defer { downloadLock.unlock() }

        guard downloadInProgress else {
            return false
        }

        // Check if download has timed out
        if let startTime = downloadStartTime {
            let elapsed = Date().timeIntervalSince(startTime)
            if elapsed > downloadTimeout {
                self.logger.warn("Download has been in progress for \(elapsed) seconds, exceeding timeout of \(downloadTimeout) seconds. Clearing stuck state.")
                downloadInProgress = false
                downloadActiveVersionName = nil
                downloadStartTime = nil
                downloadTimedOutAwaitingTakeover = true
                return false // Caller can admit a replacement check.
            }
        }

        return true
    }

    private func isVersionDownloadInProgress(version: String) -> Bool {
        downloadLock.lock()
        defer { downloadLock.unlock() }

        guard downloadInProgress, downloadActiveVersionName == version else {
            return false
        }

        if let startTime = downloadStartTime {
            let elapsed = Date().timeIntervalSince(startTime)
            if elapsed > downloadTimeout {
                self.logger.warn(
                    "Download for \(version) exceeded timeout of \(downloadTimeout) seconds. Clearing stuck state."
                )
                downloadInProgress = false
                downloadActiveVersionName = nil
                downloadStartTime = nil
                downloadTimedOutAwaitingTakeover = true
                return false
            }
        }

        return true
    }

    /// True while the current background check has been admitted and has not yet completed or been superseded,
    /// including after timeout clears `downloadInProgress` to allow a takeover. Caller must hold `downloadLock`.
    private func hasUndecidedCurrentBackgroundCheckUnlocked() -> Bool {
        self.downloadInProgress || self.downloadTimedOutAwaitingTakeover
    }

    /// Returns the background check generation that owns a queued bundle install, without blaming an
    /// undecided in-progress replacement check or a later check admitted during reload. Caller holds `downloadLock`.
    private func selectionGenerationForQueuedInstallUnlocked(bundleId: String) -> UInt64 {
        if self.backgroundCheckLastCommittedInstallBundleId == bundleId,
           let committedGeneration = self.backgroundCheckLastCommittedInstallGeneration {
            return committedGeneration
        }
        if self.hasUndecidedCurrentBackgroundCheckUnlocked(), self.backgroundCheckGeneration > 0 {
            return self.backgroundCheckGeneration - 1
        }
        return self.backgroundCheckGeneration
    }

    private func clearDownloadInProgressState(
        forCheckGeneration generation: UInt64? = nil,
        discardOlderPendingHandoffOnSuccessfulNoOffer: Bool = false
    ) {
        var didClear = false
        var recordedSuccessfulNoOffer = false
        downloadLock.lock()
        if let generation, generation != backgroundCheckGeneration {
            downloadLock.unlock()
            return
        }
        downloadInProgress = false
        downloadActiveVersionName = nil
        downloadStartTime = nil
        downloadTimedOutAwaitingTakeover = false
        if discardOlderPendingHandoffOnSuccessfulNoOffer, let generation {
            if generation >= (self.backgroundCheckLastSuccessfulNoOfferGeneration ?? 0) {
                self.backgroundCheckLastSuccessfulNoOfferGeneration = generation
            }
            self.discardPendingVerifiedBundleHandoffOlderThanCompletingCheckUnlocked(generation)
            recordedSuccessfulNoOffer = true
        }
        didClear = true
        downloadLock.unlock()
        if didClear, !recordedSuccessfulNoOffer {
            self.flushPendingVerifiedBundleHandoff(
                admittedBackgroundCheckGeneration: generation,
                plannedDirectUpdate: false,
                consumeForOwningFailedCheck: false
            )
        }
    }

    private func discardPendingVerifiedBundleHandoffOlderThanCompletingCheckUnlocked(_ completingGeneration: UInt64) {
        guard let pendingGeneration = self.pendingVerifiedBundleHandoffForGeneration else {
            return
        }
        if pendingGeneration < completingGeneration {
            self.pendingVerifiedBundleHandoff = nil
            self.pendingVerifiedBundleHandoffForGeneration = nil
        }
    }

    func runBackgroundDownloadWork(_ work: @escaping () -> Void) {
        // Live update checks/downloads are user-visible work. Using `.background`
        // lets the scheduler starve them for minutes while the app is active.
        DispatchQueue.global(qos: .userInitiated).async(execute: work)
    }

    func beginDownloadBackgroundTask(forCheckGeneration generation: UInt64) {
        let registerTask = {
            let taskID = UIApplication.shared.beginBackgroundTask(withName: "Finish Download Tasks \(generation)") {
                self.endBackGroundTask(forCheckGeneration: generation)
            }
            self.backgroundTaskRegistryLock.lock()
            self.backgroundTasksByCheckGeneration[generation] = taskID
            self.backgroundTaskRegistryLock.unlock()
        }

        if Thread.isMainThread {
            registerTask()
        } else {
            DispatchQueue.main.sync(execute: registerTask)
        }
    }

    func runGetLatestWork(_ work: @escaping () -> Void) {
        // Explicit getLatest() checks are user-visible cold-start / foreground work.
        // Using `.background` allows iOS QoS scheduling to starve them behind lower-priority tasks.
        DispatchQueue.global(qos: .userInitiated).async(execute: work)
    }

    enum BackgroundDownloadAdmission {
        case queued
        /// Another auto-update download already owns the in-progress flag.
        case alreadyRunning
        /// Nothing was scheduled (preview session, invalid update URL).
        case unavailable
    }

    @discardableResult
    func backgroundDownload() -> BackgroundDownloadAdmission {
        self.backgroundDownload(updateURL: URL(string: self.updateUrl))
    }

    private func backgroundDownload(updateURL: URL?) -> BackgroundDownloadAdmission {
        #if CAPGO_UPDATER_PREVIEW
        if self.shouldBlockAutoUpdateForPreviewSession() {
            return .unavailable
        }
        #endif
        // Test and set the in-progress flag in one lock section so two checks cannot both start
        // (and both charge a retry for) the same version.
        downloadLock.lock()
        var supersededTimedOutCheck = false
        if downloadTimedOutAwaitingTakeover {
            supersededTimedOutCheck = true
            downloadTimedOutAwaitingTakeover = false
        }
        if downloadInProgress {
            let timedOut = downloadStartTime.map { Date().timeIntervalSince($0) > downloadTimeout } ?? false
            if !timedOut {
                downloadLock.unlock()
                logger.info("Auto-update download already in progress, skipping this check")
                return .alreadyRunning
            }
            supersededTimedOutCheck = true
        }
        backgroundCheckGeneration &+= 1
        let admittedBackgroundCheckGeneration = backgroundCheckGeneration
        downloadInProgress = true
        downloadStartTime = Date()
        downloadLock.unlock()
        let notifyLiveCompletion = !supersededTimedOutCheck
        if supersededTimedOutCheck {
            clearAllRetainedNoNeedUpdateReplayOnMain()
        }

        guard let url = updateURL else {
            logger.error("Error no url or wrong format")
            self.clearDownloadInProgressState(forCheckGeneration: admittedBackgroundCheckGeneration)
            return .unavailable
        }
        let timeoutGeneration = self.getSplashscreenTimeoutGeneration()
        let plannedDirectUpdate = self.shouldUseDirectUpdate()
        let messageUpdate: String
        if plannedDirectUpdate {
            messageUpdate = "Update will occur now."
        } else if self.shouldAutoSetNextBundle() {
            messageUpdate = "Update will occur next time app moves to background."
        } else {
            messageUpdate = "Update will be downloaded and made available."
        }

        self.runBackgroundDownloadWork {
            #if CAPGO_UPDATER_PREVIEW
            if self.shouldBlockAutoUpdateForPreviewSession() {
                self.clearDownloadInProgressState(forCheckGeneration: admittedBackgroundCheckGeneration)
                return
            }
            #endif
            self.beginDownloadBackgroundTask(forCheckGeneration: admittedBackgroundCheckGeneration)
            self.logger.info("Check for update via \(self.updateUrl)")
            let res = self.implementation.getLatest(url: url, channel: nil)
            var current = self.implementation.getCurrentBundle()
            #if CAPGO_UPDATER_PREVIEW
            if self.shouldBlockAutoUpdateForPreviewSession() {
                self.clearDownloadInProgressState(forCheckGeneration: admittedBackgroundCheckGeneration)
                self.endBackGroundTask(forCheckGeneration: admittedBackgroundCheckGeneration)
                return
            }
            #endif

            // Handle network errors and other failures first
            let backendError = res.error ?? ""
            let backendKind = res.kind ?? ""
            if !backendError.isEmpty || !backendKind.isEmpty {
                self.endBackgroundDownloadAfterLatestError(
                    res: res,
                    current: current,
                    notifyLiveCompletion: notifyLiveCompletion,
                    plannedDirectUpdate: plannedDirectUpdate,
                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                )
                return
            }
            if !self.backgroundCheckGenerationStillCurrent(admittedBackgroundCheckGeneration) {
                self.attemptVerifiedDiskBundleHandoffAfterSupersededCheck(
                    res: res,
                    current: current,
                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                )
                self.clearDownloadInProgressState(forCheckGeneration: admittedBackgroundCheckGeneration)
                self.endBackGroundTask(forCheckGeneration: admittedBackgroundCheckGeneration)
                return
            }
            // File mutations wait here. getLatest already ran in parallel with cleanup.
            do {
                try self.waitForCleanupIfNeeded()
            } catch {
                self.logger.error("Cleanup still running, skipping download")
                self.flushPendingVerifiedBundleHandoff(
                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
                    plannedDirectUpdate: plannedDirectUpdate,
                    consumeForOwningFailedCheck: true
                )
                self.clearDownloadInProgressState(forCheckGeneration: admittedBackgroundCheckGeneration)
                self.endBackGroundTask(forCheckGeneration: admittedBackgroundCheckGeneration)
                return
            }
            current = self.implementation.getCurrentBundle()
            if res.version == "builtin" {
                self.logger.info("Latest version is builtin")
                let directUpdateAllowed = plannedDirectUpdate && self.isDirectUpdateAllowedAfterDownload(timeoutGeneration: timeoutGeneration)
                if directUpdateAllowed && !current.isBuiltin() {
                    self.logger.info("Direct update to builtin version")
                    var previousState: CapgoUpdater.ResetState?
                    var previousBundleName = ""
                    var stagedQueueGeneration: UInt64 = 0
                    var stagedActivationGeneration: UInt64 = 0
                    let stagedReset = self.performIfBackgroundCheckOwnsBundleCommit(
                        admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                    ) {
                        previousState = self.implementation.captureResetState()
                        previousBundleName = self.implementation.getCurrentBundle().getVersionName()
                        stagedQueueGeneration = self.queuedBundleGeneration
                        self.implementation.prepareResetStateForTransition()
                        self.activeBundleGeneration &+= 1
                        stagedActivationGeneration = self.activeBundleGeneration
                    }
                    var resetSucceeded = false
                    var completionCurrent = self.implementation.getCurrentBundle()
                    let reloaded = stagedReset && self._reload()
                    if stagedReset, let previousState, reloaded {
                        self.downloadLock.lock()
                        self.nextBundleLock.lock()
                        if self.activeBundleGeneration == stagedActivationGeneration {
                            self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: false)
                            completionCurrent = self.implementation.getCurrentBundle()
                            resetSucceeded = true
                            self.recordBackgroundCheckInstallSelectionCommittedUnlocked(
                                generation: admittedBackgroundCheckGeneration ?? self.backgroundCheckGeneration,
                                bundleId: BundleInfo.ID_BUILTIN
                            )
                        }
                        self.nextBundleLock.unlock()
                        self.downloadLock.unlock()
                    } else if stagedReset, let previousState {
                        self.nextBundleLock.lock()
                        if self.activeBundleGeneration == stagedActivationGeneration {
                            self.restoreResetStateKeepingAppQueueUnderLock(
                                previousState,
                                stagedQueueGeneration: stagedQueueGeneration,
                                stagedActiveGeneration: stagedActivationGeneration
                            )
                            self.nextBundleLock.unlock()
                            self.restoreLiveBundleStateAfterFailedReload()
                        } else {
                            self.nextBundleLock.unlock()
                        }
                    }
                    if resetSucceeded {
                        self.endBackGroundTaskWithNotif(
                            msg: "Updated to builtin version",
                            latestVersionName: res.version,
                            current: completionCurrent,
                            error: false,
                            plannedDirectUpdate: plannedDirectUpdate,
                            notifyNoNeedUpdate: completionCurrent.isBuiltin(),
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                    } else {
                        self.endBackGroundTaskWithNotif(
                            msg: "Failed to reset to builtin version",
                            latestVersionName: res.version,
                            current: self.implementation.getCurrentBundle(),
                            error: true,
                            plannedDirectUpdate: plannedDirectUpdate,
                            notifyNoNeedUpdate: notifyLiveCompletion,
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                    }
                } else if self.shouldAutoSetNextBundle() {
                    if plannedDirectUpdate && !directUpdateAllowed {
                        self.logger.info("Direct update skipped because splashscreen timeout occurred. Update will apply later.")
                    }
                    self.logger.info("Setting next bundle to builtin")
                    let builtinQueueResult = self.queueBuiltinBundleAsNext(
                        admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                    )
                    if builtinQueueResult == .queuedWhileActiveIsOTA {
                        let builtinBundle = self.implementation.getBundleInfo(id: BundleInfo.ID_BUILTIN)
                        self.notifyListenersOnMain(
                            "updateAvailable",
                            data: ["bundle": builtinBundle.toJSON()],
                            clearRetainedEvents: ["noNeedUpdate", "updateCheckResult"],
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
                            applyBackgroundCheckGenerationGuard: false,
                            applyBackgroundCheckGenerationGuardToRetainedClears: true
                        )
                    }
                    let notifyBuiltinNoNeed: Bool
                    switch builtinQueueResult {
                    case .alreadyActiveBuiltin, .queuedWhileActiveIsBuiltin:
                        notifyBuiltinNoNeed = true
                    case .queuedWhileActiveIsOTA:
                        notifyBuiltinNoNeed = false
                    case .notQueued:
                        notifyBuiltinNoNeed = self.isCurrentBundleBuiltinUnderNextBundleLock()
                    }
                    self.endBackGroundTaskWithNotif(
                        msg: "Next update will be to builtin version",
                        latestVersionName: res.version,
                        current: self.implementation.getCurrentBundle(),
                        error: false,
                        plannedDirectUpdate: plannedDirectUpdate,
                        notifyNoNeedUpdate: notifyBuiltinNoNeed || (builtinQueueResult == .queuedWhileActiveIsOTA && notifyLiveCompletion),
                        retainNoNeedUpdate: notifyBuiltinNoNeed,
                        admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                    )
                } else {
                    self.logger.info("autoUpdate is set to onlyDownload, builtin version will not be set as next bundle")
                    let activeIsBuiltin = self.isCurrentBundleBuiltinUnderNextBundleLock()
                    let builtinUpdateAvailable = !activeIsBuiltin
                    let offeredBuiltinUpdate = builtinUpdateAvailable
                        && self.notifyOnlyDownloadUpdateAvailable(
                            self.implementation.getBundleInfo(id: BundleInfo.ID_BUILTIN),
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                    self.endBackGroundTaskWithNotif(
                        msg: offeredBuiltinUpdate
                            ? "Latest version is builtin, autoUpdate onlyDownload"
                            : "Latest version is builtin, autoUpdate onlyDownload, offer not available",
                        latestVersionName: res.version,
                        current: self.implementation.getCurrentBundle(),
                        error: false,
                        plannedDirectUpdate: plannedDirectUpdate,
                        notifyNoNeedUpdate: !offeredBuiltinUpdate,
                        admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                    )
                }
                return
            }
            let sessionKey = res.sessionKey ?? ""
            let latestVersionName = res.version
            guard let downloadUrl = URL(string: res.url) else {
                self.notifyBreakingEventsIfNeeded(response: res, version: latestVersionName)
                self.logger.error("Error no url or wrong format")
                self.endBackGroundTaskWithNotif(
                    msg: "Error no url or wrong format",
                    latestVersionName: latestVersionName,
                    current: current,
                    plannedDirectUpdate: plannedDirectUpdate,
                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                )
                return
            }
            if latestVersionName != "" && current.getVersionName() != latestVersionName {
                do {
                    self.logger.info("New bundle: \(latestVersionName) found. Current is: \(current.getVersionName()). \(messageUpdate)")
                    if !self.implementation.publicKey.isEmpty && !CryptoCipher.isValidSessionKey(sessionKey) {
                        self.logger.error("Public key present but no valid session key provided")
                        self.implementation.sendStats(action: "session_key_required", versionName: latestVersionName)
                        self.endBackGroundTaskWithNotif(
                            msg: "Session key required when public key is present",
                            latestVersionName: latestVersionName,
                            current: current,
                            plannedDirectUpdate: plannedDirectUpdate,
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                        return
                    }
                    // builtinMinimum also covers an already-downloaded bundle reused without a new download.
                    do {
                        try self.implementation.requireVersionNotBelowBuiltin(latestVersionName)
                    } catch {
                        self.endBackGroundTaskWithNotif(
                            msg: error.localizedDescription,
                            latestVersionName: latestVersionName,
                            current: current,
                            plannedDirectUpdate: plannedDirectUpdate,
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                        return
                    }
                    var prebuiltManifestDescriptor: VersionDownloadDescriptor?
                    var requestedManifestEntries: [ManifestFingerprintEntry]?
                    if let manifest = res.manifest {
                        let descriptor = try self.validateAndBuildDownloadDescriptor(
                            url: downloadUrl,
                            version: latestVersionName,
                            sessionKey: sessionKey,
                            expectedZipChecksum: "",
                            manifestEntries: manifest
                        )
                        prebuiltManifestDescriptor = descriptor
                        if case let .manifest(entries, _) = descriptor {
                            requestedManifestEntries = entries
                        }
                    }
                    let versionSnapshot = self.snapshotVersionDownloadState(
                        version: latestVersionName,
                        requestedManifest: requestedManifestEntries
                    )
                    let inFlightDownload = versionSnapshot.inFlight
                    var didCoalesceDownload = false
                    var downloadedByThisCheck = false
                    var expectedZipChecksum: String?

                    let diskMatch = self.implementation.getBundleInfoByVersionName(version: latestVersionName)
                    var nextImpl = diskMatch ?? self.implementation.findRegistryBundleByVersionName(version: latestVersionName)
                    // A registry-only DOWNLOADING row (no bundle directory yet) may be a live manual download(), which
                    // the auto check does not track: only launch reconciliation's interruption marker proves it is
                    // abandoned, so leave it alone otherwise. An in-process slot is joined through coalescing instead.
                    if !inFlightDownload, diskMatch == nil, let registryRow = nextImpl, registryRow.isDownloading(),
                       !self.implementation.isInterruptedDownloadBundle(bundleId: registryRow.getId()) {
                        self.logger.info("Latest version has a download in progress, skipping this check.")
                        self.clearSupersededRetainedCheckReplayOnMainIfCheckOwnsReplay(
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                        self.endBackGroundTaskWithNotif(
                            msg: "Latest version is already downloading.",
                            latestVersionName: latestVersionName,
                            current: current,
                            error: false,
                            plannedDirectUpdate: plannedDirectUpdate,
                            sendStats: false,
                            notifyNoNeedUpdate: false,
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                        return
                    }
                    // The lookup returns the first same-version row: a usable queued bundle beats a failed or
                    // interrupted row, so no retry is charged when an installable bundle already exists.
                    if let found = nextImpl,
                       found.isErrorStatus() || found.isDeleted() || found.isDeleting() || found.isDownloading()
                        || !self.implementation.isBundleOnDisk(id: found.getId()),
                       let queued = self.usableQueuedBundle(latestVersionName: latestVersionName, excluding: found.getId()) {
                        nextImpl = queued
                    }
                    // A retained ERROR copy blocks automatic updates unless it is an interrupted-download retry
                    // that is still under the retry cap. Main's coalescing tests rely on that block, including when
                    // the ERROR copy is listed after a newer same-version bundle.
                    let retainedError = versionSnapshot.retainedErrorBundle
                    let retainedErrorBlocksAutoUpdate = self.retainedErrorBlocksAutomaticUpdate(
                        latestVersionName: latestVersionName,
                        current: current,
                        retainedError: retainedError
                    )
                    if retainedErrorBlocksAutoUpdate, let retainedError {
                        nextImpl = retainedError
                    } else if let requestedManifestEntries,
                              let snapshotExisting = versionSnapshot.existing,
                              versionSnapshot.recordedFingerprint == .manifest(requestedManifestEntries) {
                        // The snapshot prefers a complete copy whose recorded manifest matches this request,
                        // even when an earlier same-version row is a different complete manifest.
                        nextImpl = snapshotExisting
                    } else if nextImpl == nil {
                        nextImpl = versionSnapshot.existing
                    }
                    var prNeedsDownload = nextImpl.map {
                        self.shouldRetryDownloadForExistingBundle($0, latestVersionName: latestVersionName, current: current)
                    } ?? self.shouldRetryDownloadForMissingBundle(latestVersionName: latestVersionName)
                    // A copy whose recorded in-process manifest matches this request is complete, even when a
                    // disk lookup does not see that later same-version row. Do not take a download slot for it.
                    if let nextImpl,
                       let requestedManifestEntries,
                       !nextImpl.isErrorStatus(),
                       !Self.shouldRetryDownloadForExistingBundle(nextImpl) {
                        self.downloadLock.lock()
                        let nextImplRecordedFingerprint = self.completedDownloadFingerprintsByBundleId[nextImpl.getId()]
                        self.downloadLock.unlock()
                        if nextImplRecordedFingerprint == .manifest(requestedManifestEntries) {
                            prNeedsDownload = false
                        }
                    }
                    // A copy completed in this process for a manifest request must carry the same manifest; a ZIP
                    // or a different manifest is a mismatch. A copy with no record predates this process and keeps
                    // the legacy version-name reuse.
                    let hasMismatchedManifestFingerprint: Bool
                    if let existing = nextImpl,
                       !existing.isErrorStatus(),
                       !Self.shouldRetryDownloadForExistingBundle(existing),
                       let requestedManifestEntries,
                       let recorded = versionSnapshot.recordedFingerprint {
                        hasMismatchedManifestFingerprint = recorded != .manifest(requestedManifestEntries)
                    } else {
                        hasMismatchedManifestFingerprint = false
                    }
                    let needsDownload = !retainedErrorBlocksAutoUpdate
                        && (prNeedsDownload || inFlightDownload || hasMismatchedManifestFingerprint)
                    if !needsDownload, !retainedErrorBlocksAutoUpdate, let existing = nextImpl {
                        let offeredZipChecksum = res.manifest == nil
                            ? try? CryptoCipher.decryptChecksum(checksum: res.checksum, publicKey: self.implementation.publicKey)
                            : nil
                        nextImpl = self.preferredAutoUpdateBundle(
                            existing: existing,
                            latestVersionName: latestVersionName,
                            offeredZipChecksum: offeredZipChecksum
                        )
                    }
                    if !needsDownload, !inFlightDownload, let active = nextImpl, active.isDownloading() {
                        // Another download still owns this row: it is neither verified nor reusable yet.
                        self.logger.info("Latest bundle is still downloading elsewhere, skipping reuse.")
                        self.clearSupersededRetainedCheckReplayOnMainIfCheckOwnsReplay(
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                        self.endBackGroundTaskWithNotif(
                            msg: "Latest version is already downloading.",
                            latestVersionName: latestVersionName,
                            current: current,
                            error: false,
                            plannedDirectUpdate: plannedDirectUpdate,
                            sendStats: false,
                            notifyNoNeedUpdate: false,
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                        return
                    }
                    var retryDownloadSlot = false
                    if needsDownload {
                        if prNeedsDownload,
                           !inFlightDownload,
                           self.implementation.incompleteDownloadRetryCount(version: latestVersionName) >= CapgoUpdater.maxIncompleteDownloadRetries {
                            self.logger.error("Latest bundle exceeded incomplete download retries. Aborting update.")
                            self.endBackGroundTaskWithNotif(
                                msg: "Latest version is in error state. Aborting update.",
                                latestVersionName: latestVersionName,
                                current: current,
                                plannedDirectUpdate: plannedDirectUpdate,
                                sendStats: false,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                            return
                        }
                        if res.manifest == nil && res.checksum.isEmpty {
                            self.deleteStaleIncompleteBundleIfIdle(version: latestVersionName)
                            self.logger.error("No checksum provided")
                            self.implementation.sendStats(action: "checksum_required", versionName: latestVersionName)
                            self.endBackGroundTaskWithNotif(
                                msg: "Checksum required",
                                latestVersionName: latestVersionName,
                                current: current,
                                plannedDirectUpdate: plannedDirectUpdate,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                            return
                        }
                        if res.manifest == nil {
                            expectedZipChecksum = try CryptoCipher.decryptChecksum(
                                checksum: res.checksum,
                                publicKey: self.implementation.publicKey
                            )
                        }
                        let descriptor = try prebuiltManifestDescriptor ?? self.validateAndBuildDownloadDescriptor(
                            url: downloadUrl,
                            version: latestVersionName,
                            sessionKey: sessionKey,
                            expectedZipChecksum: expectedZipChecksum ?? "",
                            manifestEntries: res.manifest
                        )
                        let sourceIdentity = Self.downloadSourceIdentity(url: downloadUrl, manifestEntries: res.manifest)
                        let (resolvedBundle, coalesced) = try self.coalesceVersionDownload(
                            version: latestVersionName,
                            descriptor: descriptor,
                            sourceIdentity: sourceIdentity
                        ) {
                            let storedForVersion = self.implementation.getBundleInfosByVersionName(version: latestVersionName)
                            let hasReusableStoredBundle = storedForVersion.contains { candidate in
                                if Self.shouldRetryDownloadForExistingBundle(candidate) {
                                    return false
                                }
                                if candidate.isErrorStatus() {
                                    return false
                                }
                                if let expectedZipChecksum {
                                    return !candidate.getChecksum().isEmpty && candidate.getChecksum() == expectedZipChecksum
                                }
                                if case let .manifest(requestedEntries, _) = descriptor {
                                    self.downloadLock.lock()
                                    let recorded = self.completedDownloadFingerprintsByBundleId[candidate.getId()]
                                    self.downloadLock.unlock()
                                    return recorded == .manifest(requestedEntries)
                                }
                                return false
                            }
                            // Reserve before deleting the record that proves the retry, and only when this slot owner
                            // will replace an incomplete record rather than reuse a complete stored bundle.
                            if !hasReusableStoredBundle {
                                let replacesIncompleteRecord = storedForVersion.contains { candidate in
                                    self.shouldRetryDownloadForExistingBundle(
                                        candidate,
                                        latestVersionName: latestVersionName,
                                        current: current
                                    )
                                }
                                if replacesIncompleteRecord {
                                    retryDownloadSlot = true
                                    self.implementation.reserveIncompleteDownloadRetry(version: latestVersionName)
                                } else if storedForVersion.isEmpty
                                            && (self.implementation.incompleteDownloadRetryCount(version: latestVersionName) > 0
                                                    || self.implementation.isIntegrityBlockedVersion(version: latestVersionName)) {
                                    retryDownloadSlot = true
                                }
                            }
                            if let reusable = self.findReusableStoredBundle(
                                version: latestVersionName,
                                descriptor: descriptor,
                                expectedZipChecksum: expectedZipChecksum
                            ) {
                                return reusable
                            }
                            // Slot owner only: remove retryable incomplete leftovers, including interrupted ERROR rows,
                            // before the replacement transfer. Do this after the reusable check so an in-process
                            // download is not deleted by a coalesced waiter.
                            for candidate in self.implementation.getBundleInfosByVersionName(version: latestVersionName) {
                                guard self.shouldRetryDownloadForExistingBundle(
                                    candidate,
                                    latestVersionName: latestVersionName,
                                    current: current
                                ) else {
                                    continue
                                }
                                self.logger.info("Latest bundle already exists in incomplete state (\(candidate.getStatus())) and will be deleted, download will overwrite it.")
                                self.implementation.clearNextBundleIfMatches(bundleId: candidate.getId())
                                let deleted = self.implementation.delete(id: candidate.getId(), removeInfo: true)
                                if deleted {
                                    self.logger.info("Incomplete bundle deleted: \(candidate.toString())")
                                } else {
                                    self.logger.error("Failed to delete incomplete bundle: \(candidate.toString())")
                                    throw CapgoUpdater.IncompleteBundleDeletionPendingError()
                                }
                            }
                            self.downloadLock.lock()
                            self.downloadActiveVersionName = latestVersionName
                            self.downloadLock.unlock()
                            downloadedByThisCheck = true
                            self.consumeOnLaunchDirectUpdateAttempt(plannedDirectUpdate: plannedDirectUpdate)
                            // Charge the retry slot once every admission check (scheme, session key, checksum metadata,
                            // disk space) has passed and right before the synchronous transfer starts, so a refused offer
                            // costs nothing and a started attempt that throws still counts. The charge refuses at the cap.
                            let consumeRetrySlotOnStart = retryDownloadSlot
                            let chargeOnTransferStart: () throws -> Void = {
                                if !self.implementation.chargeIncompleteDownloadRetry(version: latestVersionName, admittedRetry: consumeRetrySlotOnStart) {
                                    throw CapgoUpdater.IncompleteRetryRefusedError()
                                }
                            }
                            if let manifest = res.manifest {
                                return try self.implementation.downloadManifestWithTransferHook(
                                    manifest: manifest,
                                    version: latestVersionName,
                                    sessionKey: sessionKey,
                                    link: res.link,
                                    comment: res.comment,
                                    beforeTransfer: chargeOnTransferStart
                                )
                            }
                            return try self.implementation.downloadVerifiedWithTransferHook(
                                url: downloadUrl,
                                version: latestVersionName,
                                sessionKey: sessionKey,
                                expectedChecksum: res.checksum,
                                link: res.link,
                                comment: res.comment,
                                beforeTransfer: chargeOnTransferStart
                            )
                        }
                        nextImpl = resolvedBundle
                        didCoalesceDownload = coalesced
                        // A copy of this version may have been marked ERROR while this check waited on the slot.
                        // An interrupted-download ERROR that is still a retry candidate must not override a
                        // replacement this check just produced.
                        if let retainedError = self.implementation.getBundleInfosByVersionName(version: latestVersionName)
                            .first(where: { $0.isErrorStatus() }),
                           self.retainedErrorBlocksAutomaticUpdate(
                               latestVersionName: latestVersionName,
                               current: current,
                               retainedError: retainedError
                           ) {
                            nextImpl = retainedError
                        }
                    }
                    if nextImpl == nil && !needsDownload {
                        self.logger.error("Latest bundle exceeded incomplete download retries. Aborting update.")
                        self.endBackGroundTaskWithNotif(
                            msg: "Latest version is in error state. Aborting update.",
                            latestVersionName: latestVersionName,
                            current: current,
                            plannedDirectUpdate: plannedDirectUpdate,
                            sendStats: false,
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                        return
                    }
                    guard let next = nextImpl else {
                        self.logger.error("Error downloading file")
                        self.endBackGroundTaskWithNotif(
                            msg: "Error downloading file",
                            latestVersionName: latestVersionName,
                            current: current,
                            plannedDirectUpdate: plannedDirectUpdate,
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                        return
                    }
                    if next.isErrorStatus() {
                        self.logger.error("Latest bundle is in error state after download and exceeded incomplete retries. Aborting update.")
                        self.endBackGroundTaskWithNotif(
                            msg: "Latest version is in error state. Aborting update.",
                            latestVersionName: latestVersionName,
                            current: current,
                            plannedDirectUpdate: plannedDirectUpdate,
                            sendStats: false,
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                        return
                    }
                    #if CAPGO_UPDATER_PREVIEW
                    if self.shouldBlockAutoUpdateForPreviewSession() {
                        self.clearDownloadInProgressState(forCheckGeneration: admittedBackgroundCheckGeneration)
                        self.endBackGroundTask(forCheckGeneration: admittedBackgroundCheckGeneration)
                        return
                    }
                    #endif
                    if res.manifest == nil {
                        res.checksum = try expectedZipChecksum ?? CryptoCipher.decryptChecksum(
                            checksum: res.checksum,
                            publicKey: self.implementation.publicKey
                        )
                        CryptoCipher.logChecksumInfo(label: "Bundle checksum", hexChecksum: next.getChecksum())
                        CryptoCipher.logChecksumInfo(label: "Expected checksum", hexChecksum: res.checksum)
                        if next.getChecksum() != res.checksum {
                            self.logger.error("Error checksum \(next.getChecksum()) \(res.checksum)")
                            self.implementation.sendStats(action: "checksum_fail", versionName: next.getVersionName())
                            self.implementation.markIntegrityBlockedVersion(version: latestVersionName)
                            if !didCoalesceDownload {
                                let id = next.getId()
                                let resDel = self.implementation.delete(id: id)
                                if !resDel {
                                    self.logger.error("Delete failed, id \(id) doesn't exist")
                                }
                            }
                            self.endBackGroundTaskWithNotif(
                                msg: "Error checksum",
                                latestVersionName: latestVersionName,
                                current: current,
                                plannedDirectUpdate: plannedDirectUpdate,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                            return
                        }
                    }
                    #if CAPGO_UPDATER_PREVIEW
                    if self.shouldBlockAutoUpdateForPreviewSession() {
                        self.clearDownloadInProgressState(forCheckGeneration: admittedBackgroundCheckGeneration)
                        self.endBackGroundTask(forCheckGeneration: admittedBackgroundCheckGeneration)
                        return
                    }
                    #endif
                    // Only a bundle downloaded by this check already carries this response's link/comment.
                    let resolvedNext = downloadedByThisCheck
                        ? next
                        : self.applyServerMetadataIfMissing(bundle: next, link: res.link, comment: res.comment)
                    let activeBundle = self.implementation.getCurrentBundle()
                    if activeBundle.getId() == resolvedNext.getId() {
                        self.logger.info("Downloaded bundle \(resolvedNext.getId()) is already active; skipping install/queue.")
                        self.endBackGroundTaskWithNotif(
                            msg: "No need to update",
                            latestVersionName: latestVersionName,
                            current: activeBundle,
                            error: false,
                            plannedDirectUpdate: plannedDirectUpdate,
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                        return
                    }
                    let directUpdateAllowed = plannedDirectUpdate && self.isDirectUpdateAllowedAfterDownload(timeoutGeneration: timeoutGeneration)
                    if directUpdateAllowed {
                        let delayUpdatePreferences = UserDefaults.standard.string(forKey: DelayUpdateUtils.DELAY_CONDITION_PREFERENCES) ?? "[]"
                        let delayConditionList = DelayUpdateUtils.parseDelayConditions(json: delayUpdatePreferences)
                        if !delayConditionList.isEmpty {
                            self.logger.info("Update delayed until delay conditions met")
                            self.endBackGroundTaskWithNotif(
                                msg: "Update delayed until delay conditions met",
                                latestVersionName: latestVersionName,
                                current: resolvedNext,
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                notifyNoNeedUpdate: notifyLiveCompletion,
                                retainNoNeedUpdate: false,
                                directUpdateDelayed: true,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
                                clearSupersededRetainedReplay: true
                            )
                            return
                        }
                        let directUpdateResult = self.applyDownloadedBundleForDirectUpdate(
                            resolvedNext,
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                        if directUpdateResult == .applied {
                            self.endBackGroundTaskWithNotif(
                                msg: "update installed",
                                latestVersionName: latestVersionName,
                                current: resolvedNext,
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                        } else if directUpdateResult == .supersededBeforeStaging {
                            self.recordSupersededVerifiedBundleHandoff(
                                resolvedNext,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                            self.endBackGroundTaskWithNotif(
                                msg: "Update downloaded, check superseded before direct update staging",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                notifyNoNeedUpdate: false,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
                                clearSupersededRetainedReplay: true
                            )
                        } else if directUpdateResult == .superseded {
                            self.endBackGroundTaskWithNotif(
                                msg: "Direct update superseded by a concurrent activation",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                notifyNoNeedUpdate: false,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
                                clearSupersededRetainedReplay: true
                            )
                        } else if directUpdateResult == .alreadyActive {
                            self.endBackGroundTaskWithNotif(
                                msg: "No need to update",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                        } else if directUpdateResult == .rejectedError {
                            self.endBackGroundTaskWithNotif(
                                msg: "Latest version is in error state. Aborting update.",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                plannedDirectUpdate: plannedDirectUpdate,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                        } else if directUpdateResult == .failedKeepingAppQueue {
                            self.endBackGroundTaskWithNotif(
                                msg: "Direct update reload failed; keeping the next bundle queued by the app",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                plannedDirectUpdate: plannedDirectUpdate,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                        } else {
                            switch self.queueBundleForNextBackgroundInstall(
                                resolvedNext,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            ) {
                            case .queued:
                                self.notifyListenersOnMain(
                                    "updateAvailable",
                                    data: ["bundle": resolvedNext.toJSON()],
                                    clearRetainedEvents: ["noNeedUpdate", "updateCheckResult"],
                                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
                                    applyBackgroundCheckGenerationGuard: false,
                                    applyBackgroundCheckGenerationGuardToRetainedClears: true
                                )
                                self.endBackGroundTaskWithNotif(
                                    msg: "Direct update reload failed, update will install next background",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    error: false,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    notifyNoNeedUpdate: notifyLiveCompletion,
                                    retainNoNeedUpdate: false,
                                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                                )
                            case .alreadyActive:
                                self.endBackGroundTaskWithNotif(
                                    msg: "No need to update",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    error: false,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                                )
                            case .rejectedError:
                                self.endBackGroundTaskWithNotif(
                                    msg: "Latest version is in error state. Aborting update.",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                                )
                            case .deferred:
                                self.clearDownloadInProgressState(forCheckGeneration: admittedBackgroundCheckGeneration)
                                self.endBackGroundTask(forCheckGeneration: admittedBackgroundCheckGeneration)
                            case .superseded:
                                self.recordSupersededVerifiedBundleHandoff(
                                    resolvedNext,
                                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                                )
                                self.endBackGroundTaskWithNotif(
                                    msg: "Direct update reload failed, update superseded before next bundle queue",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    error: false,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    notifyNoNeedUpdate: false,
                                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                                )
                            case .failed:
                                self.endBackGroundTaskWithNotif(
                                    msg: "Direct update reload failed, and next bundle could not be queued",
                                    latestVersionName: latestVersionName,
                                    current: current,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                                )
                            }
                        }
                    } else if self.shouldAutoSetNextBundle() {
                        if plannedDirectUpdate && !directUpdateAllowed {
                            self.logger.info("Direct update skipped because splashscreen timeout occurred. Update will install on next app background.")
                        }
                        switch self.queueBundleForNextBackgroundInstall(
                            resolvedNext,
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        ) {
                        case .queued:
                            if self.bundleAllowsLiveUpdateAvailableNotification(resolvedNext) {
                                self.notifyListenersOnMain(
                                    "updateAvailable",
                                    data: ["bundle": resolvedNext.toJSON()],
                                    clearRetainedEvents: ["noNeedUpdate", "updateCheckResult"],
                                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
                                    applyBackgroundCheckGenerationGuard: false,
                                    applyBackgroundCheckGenerationGuardToRetainedClears: true
                                )
                            }
                            let installed = self.installNextIfInBackground()
                            self.endBackGroundTaskWithNotif(
                                msg: installed ? "update downloaded and installed in background" : "update downloaded, will install next background",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                notifyNoNeedUpdate: notifyLiveCompletion,
                                retainNoNeedUpdate: false,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                        case .alreadyActive:
                            self.endBackGroundTaskWithNotif(
                                msg: "No need to update",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                        case .rejectedError:
                            self.endBackGroundTaskWithNotif(
                                msg: "Latest version is in error state. Aborting update.",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                plannedDirectUpdate: plannedDirectUpdate,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                        case .deferred:
                            self.clearDownloadInProgressState(forCheckGeneration: admittedBackgroundCheckGeneration)
                            self.endBackGroundTask(forCheckGeneration: admittedBackgroundCheckGeneration)
                        case .superseded:
                            self.recordSupersededVerifiedBundleHandoff(
                                resolvedNext,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                            self.endBackGroundTaskWithNotif(
                                msg: "Update downloaded, check superseded before next bundle queue",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                notifyNoNeedUpdate: false,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                        case .failed:
                            self.endBackGroundTaskWithNotif(
                                msg: "Update downloaded, but next bundle could not be queued",
                                latestVersionName: latestVersionName,
                                current: current,
                                plannedDirectUpdate: plannedDirectUpdate,
                                admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                            )
                        }
                    } else {
                        self.logger.info("autoUpdate is set to onlyDownload, downloaded update will not be set as next bundle")
                        let offeredDownload = self.notifyOnlyDownloadUpdateAvailable(
                            resolvedNext,
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                        )
                        self.endBackGroundTaskWithNotif(
                            msg: offeredDownload
                                ? "update downloaded, autoUpdate onlyDownload"
                                : "update downloaded, autoUpdate onlyDownload, offer not available",
                            latestVersionName: latestVersionName,
                            current: current,
                            error: false,
                            plannedDirectUpdate: plannedDirectUpdate,
                            notifyNoNeedUpdate: false,
                            admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration,
                            clearSupersededRetainedReplay: !offeredDownload
                        )
                    }
                    return
                } catch is CapgoUpdater.IncompleteBundleDeletionPendingError {
                    self.logger.error("Incomplete bundle deletion is still pending. Retrying later.")
                    self.endBackGroundTaskWithNotif(
                        msg: "Incomplete bundle deletion is still pending. Retrying later.",
                        latestVersionName: latestVersionName,
                        current: current,
                        plannedDirectUpdate: plannedDirectUpdate,
                        sendStats: false,
                        admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                    )
                    return
                } catch is CapgoUpdater.IncompleteRetryRefusedError {
                    // A concurrent check used the last slot: no transfer started, so no download_fail.
                    self.logger.error("Latest bundle exceeded incomplete download retries. Aborting update.")
                    self.endBackGroundTaskWithNotif(
                        msg: "Latest version is in error state. Aborting update.",
                        latestVersionName: latestVersionName,
                        current: self.implementation.getCurrentBundle(),
                        plannedDirectUpdate: plannedDirectUpdate,
                        sendStats: false,
                        admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                    )
                    return
                } catch {
                    self.logger.error("Error downloading file \(error.localizedDescription)")
                    let current: BundleInfo = self.implementation.getCurrentBundle()
                    self.endBackGroundTaskWithNotif(
                        msg: (error as? ObjectSavableError) == .checksum ? "Error checksum" : "Error downloading file",
                        latestVersionName: latestVersionName,
                        current: current,
                        plannedDirectUpdate: plannedDirectUpdate,
                        admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                    )
                    return
                }
            } else {
                self.logger.info("No need to update, \(current.getId()) is the latest bundle.")
                self.endBackGroundTaskWithNotif(
                    msg: "No need to update, \(current.getId()) is the latest bundle.",
                    latestVersionName: latestVersionName,
                    current: current,
                    error: false,
                    plannedDirectUpdate: plannedDirectUpdate,
                    admittedBackgroundCheckGeneration: admittedBackgroundCheckGeneration
                )
                return
            }
        }
        return .queued
    }

    /// A download that finishes while the app is in the background (silent push,
    /// background fetch, cold background launch) would otherwise wait for the next
    /// didEnterBackground, which a background launch never posts, so the user would
    /// open the old bundle. Install now; the notifyAppReady check stays deferred
    /// until the app reaches the foreground.
    @discardableResult
    func installNextIfInBackground() -> Bool {
        let install = {
            self.appInBackground && self.shouldInstallQueuedBundleWhileInBackground() && self.installNext()
        }
        if Thread.isMainThread {
            return install()
        }
        return DispatchQueue.main.sync(execute: install)
    }

    /// Immediate background install applies to deferred (`atBackground`) updates only.
    /// Direct-update modes retry from `appMovedToForeground` when a reload failed earlier.
    private func shouldInstallQueuedBundleWhileInBackground() -> Bool {
        autoUpdateMode == Self.autoUpdateModeBackground
    }

    /// Direct-update modes queue `next` when an immediate reload fails; retry once the app is active again.
    private func shouldInstallQueuedBundleOnForeground() -> Bool {
        switch directUpdateMode {
        case Self.autoUpdateModeAlways, Self.autoUpdateModeLaunch:
            return true
        default:
            return false
        }
    }

    private func installQueuedBundleOnForegroundIfNeeded() {
        guard shouldInstallQueuedBundleOnForeground() else {
            return
        }
        let current = self.implementation.getCurrentBundle()
        guard let next = self.implementation.getNextBundle(),
              self.shouldActivateQueuedBundle(next, current: current) else {
            return
        }
        _ = self.installNext()
    }

    private func shouldActivateQueuedBundle(_ next: BundleInfo, current: BundleInfo) -> Bool {
        if next.isErrorStatus() {
            return false
        }
        if next.getId() == current.getId() {
            return false
        }
        if next.getVersionName() != current.getVersionName() {
            return true
        }
        return next.isBuiltin() != current.isBuiltin()
    }

    /// Returns true when the next bundle became the active WebView bundle.
    @discardableResult
    private func installNext() -> Bool {
        #if CAPGO_UPDATER_PREVIEW
        if self.shouldBlockAutoUpdateForPreviewSession() {
            return false
        }
        #endif
        let delayUpdatePreferences = UserDefaults.standard.string(forKey: DelayUpdateUtils.DELAY_CONDITION_PREFERENCES) ?? "[]"
        let delayConditionList = DelayUpdateUtils.parseDelayConditions(json: delayUpdatePreferences)
        if !delayConditionList.isEmpty {
            logger.info("Update delayed until delay conditions met")
            return false
        }
        // Decide and activate under downloadLock -> nextBundleLock, like set(), so a concurrent direct update sees
        // this activation through activeBundleGeneration and we snapshot the owning selection generation before reload.
        self.downloadLock.lock()
        self.nextBundleLock.lock()
        let current: BundleInfo = self.implementation.getCurrentBundle()
        let next: BundleInfo? = self.implementation.getNextBundle()
        let stagedSelectionGeneration = next.map {
            self.selectionGenerationForQueuedInstallUnlocked(bundleId: $0.getId())
        }
        self.downloadLock.unlock()

        if let next, self.shouldActivateQueuedBundle(next, current: current) {
            logger.info("Next bundle is: \(next.toString())")
            let resetState = self.implementation.captureResetState()
            if !next.isBuiltin() {
                do {
                    try self.implementation.requireVersionNotBelowBuiltin(next.getVersionName())
                } catch {
                    if self.implementation.clearNextBundleIfMatches(bundleId: next.getId()) {
                        self.queuedBundleGeneration &+= 1
                    }
                    self.nextBundleLock.unlock()
                    logger.warn("Queued bundle below native floor; clearing from installNext")
                    return false
                }
            }
            guard self.implementation.set(bundle: next) else {
                self.nextBundleLock.unlock()
                logger.error("Update to bundle: \(next.toString()) Failed!")
                return false
            }
            // The generation stays bumped on failure: generations only need to change on every transition attempt.
            self.activeBundleGeneration &+= 1
            let stagedActiveGeneration = self.activeBundleGeneration
            let stagedQueueGeneration = self.queuedBundleGeneration
            self.nextBundleLock.unlock()
            guard self._reload() else {
                self.nextBundleLock.lock()
                guard self.activeBundleGeneration == stagedActiveGeneration else {
                    // A concurrent activation replaced this one during the reload; keep its newer state.
                    self.nextBundleLock.unlock()
                    logger.error("Update to bundle: \(next.toString()) Failed! Reload failed after a concurrent activation; keeping it")
                    return false
                }
                // Built-in `set` may reset fallback/next; restore the pre-install state for retry, but keep a
                // bundle the app queued with next() during the reload.
                self.restoreResetStateKeepingAppQueueUnderLock(
                    resetState,
                    stagedQueueGeneration: stagedQueueGeneration
                )
                self.nextBundleLock.unlock()
                logger.error("Update to bundle: \(next.toString()) Failed! Reload failed, keeping it as next")
                return false
            }
            self.nextBundleLock.lock()
            guard self.activeBundleGeneration == stagedActiveGeneration else {
                // A concurrent set()/reload()/direct update activated another bundle during this reload; it owns
                // the set event and the queue, so do not publish a stale set event or clear its next bundle.
                self.nextBundleLock.unlock()
                logger.info("Background install of \(next.getId()) was superseded by a concurrent activation.")
                return false
            }
            logger.info("Updated to bundle: \(next.toString())")
            self.notifyBundleSet(next)
            let installedBundleId = next.getId()
            self.nextBundleLock.unlock()
            self.publishSuccessfulBackgroundInstallSelectionClearingNext(
                bundleId: installedBundleId,
                admittedBackgroundCheckGeneration: stagedSelectionGeneration,
                stagedQueueGeneration: stagedQueueGeneration
            )
            return true
        }
        self.nextBundleLock.unlock()
        return false
    }

    @objc private func toJson(object: Any) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: object, options: []) else {
            return ""
        }
        return String(data: data, encoding: String.Encoding.utf8) ?? ""
    }

    @objc func appMovedToForeground() {
        self.appInBackground = false
        appHealthTracker?.markForeground(true)
        let current: BundleInfo = self.implementation.getCurrentBundle()
        self.implementation.sendStats(action: "app_moved_to_foreground", versionName: current.getVersionName())
        self.delayUpdateUtils.checkCancelDelay(source: .foreground)
        self.delayUpdateUtils.unsetBackgroundTimestamp()
        if backgroundWork != nil && taskRunning {
            backgroundWork!.cancel()
            logger.info("Background Timer Task canceled, Activity resumed before timer completes")
        }
        self.installQueuedBundleOnForegroundIfNeeded()
        if self._isAutoUpdateEnabled() {
            self.scheduleLaunchSplashscreenTimeoutIfNeeded()
            // Check if download is already in progress (with timeout protection)
            if !isDownloadStuckOrTimedOut() {
                self.backgroundDownload()
            } else {
                logger.info("Download already in progress, skipping duplicate download request")
            }
        } else {
            let instanceDescriptor = (self.bridge?.viewController as? CAPBridgeViewController)?.instanceDescriptor()
            if instanceDescriptor?.serverURL != nil {
                self.implementation.sendStats(action: "blocked_by_server_url", versionName: current.getVersionName())
            }
            logger.info("Auto update is disabled")
            self.sendReadyToJs(current: current, msg: "disabled")
        }
        self.checkAppReady()
    }

    private var periodicUpdateTimer: Timer?

    @objc func checkForUpdateAfterDelay() {
        if periodCheckDelay == 0 || !self._isAutoUpdateEnabled() {
            return
        }
        guard let url = URL(string: self.updateUrl) else {
            logger.error("Error no url or wrong format")
            return
        }

        // Clean up any existing timer
        periodicUpdateTimer?.invalidate()

        periodicUpdateTimer = Timer.scheduledTimer(withTimeInterval: TimeInterval(periodCheckDelay), repeats: true) { [weak self] timer in
            guard let self = self else {
                timer.invalidate()
                return
            }
            DispatchQueue.global(qos: .utility).async {
                self.runPeriodicUpdateCheck(url: url)
            }
        }
        RunLoop.current.add(periodicUpdateTimer!, forMode: .default)
    }

    func runPeriodicUpdateCheck(url: URL) {
        #if CAPGO_UPDATER_PREVIEW
        if self.shouldBlockAutoUpdateForPreviewSession() {
            return
        }
        #endif
        let res = self.implementation.getLatest(url: url, channel: nil)
        let current = self.implementation.getCurrentBundle()
        #if CAPGO_UPDATER_PREVIEW
        if self.shouldBlockAutoUpdateForPreviewSession() {
            return
        }
        #endif

        // Error / kind responses carry no downloadable bundle: report them, like Android.
        let backendError = res.error ?? ""
        let backendKind = res.kind ?? ""
        if !backendError.isEmpty || !backendKind.isEmpty {
            self.notifyUpdateCheckResult(backendError: backendError, res: res, current: current)
            return
        }

        if !res.version.isEmpty && res.version != current.getVersionName() {
            self.logger.info("New version found: \(res.version)")
            // Check if download is already in progress (with timeout protection)
            if !self.isDownloadStuckOrTimedOut() {
                self.backgroundDownload()
            } else {
                self.logger.info("Download already in progress, skipping duplicate download request")
            }
        }
    }

    @objc func appMovedToBackground() {
        self.appInBackground = true
        // Reset timeout flag at start of each background cycle
        self.autoSplashscreenTimedOut = false
        appHealthTracker?.markForeground(false)

        let current: BundleInfo = self.implementation.getCurrentBundle()
        self.implementation.sendStats(action: "app_moved_to_background", versionName: current.getVersionName())
        self.implementation.persistPendingStats()
        logger.info("Check for pending update")

        // Show splashscreen only if autoSplashscreen is enabled AND autoUpdate is enabled AND directUpdate would be used
        if self.autoSplashscreen {
            var canShowSplashscreen = true

            if !self._isAutoUpdateEnabled() {
                logger.warn("autoSplashscreen is enabled but autoUpdate is disabled. Splashscreen will not be shown. Enable autoUpdate or disable autoSplashscreen.")
                canShowSplashscreen = false
            }

            if !self.shouldUseDirectUpdate() {
                if self.directUpdateMode == "false" {
                    logger.warn("autoSplashscreen is enabled but autoUpdate is not configured for immediate updates. Set autoUpdate to 'always' or disable autoSplashscreen.")
                } else if self.directUpdateMode == "atInstall" || self.directUpdateMode == "onLaunch" {
                    logger.info("autoSplashscreen is enabled but autoUpdate is set to \"\(self.autoUpdateMode)\". This is normal. Skipping autoSplashscreen logic.")
                }
                canShowSplashscreen = false
            }

            if canShowSplashscreen {
                self.showSplashscreen()
            }
        }

        // Set background timestamp
        let backgroundTimestamp = Int64(Date().timeIntervalSince1970 * 1000) // Convert to milliseconds
        self.delayUpdateUtils.setBackgroundTimestamp(backgroundTimestamp)
        self.delayUpdateUtils.checkCancelDelay(source: .background)
        self.installNext()
    }

    @objc func getNextBundle(_ call: CAPPluginCall) {
        // Heals a next bundle left stored after it was activated (set() did not clear it before).
        self.implementation.clearNextBundleIfCurrent()
        let bundle = self.implementation.getNextBundle()
        if bundle == nil || bundle?.isUnknown() == true {
            call.resolve()
            return
        }

        call.resolve(bundle!.toJSON())
    }

    @objc func getFailedUpdate(_ call: CAPPluginCall) {
        let bundle = self.readLastFailedBundle()
        if bundle == nil || bundle?.isUnknown() == true {
            call.resolve()
            return
        }

        self.persistLastFailedBundle(nil)
        call.resolve([
            "bundle": bundle!.toJSON()
        ])
    }

    #if CAPGO_UPDATER_SHAKE_MENU
    @objc func setShakeMenu(_ call: CAPPluginCall) {
        guard let enabled = call.getBool("enabled") else {
            logger.error("setShakeMenu called without enabled parameter")
            call.reject("setShakeMenu called without enabled parameter")
            return
        }

        self.shakeMenuEnabled = enabled
        self.syncShakeMenuGestureRecognizer()
        logger.info("Shake menu \(enabled ? "enabled" : "disabled") with \(self.shakeMenuGesture) gesture")
        call.resolve()
    }

    @objc func isShakeMenuEnabled(_ call: CAPPluginCall) {
        call.resolve([
            "enabled": self.shakeMenuEnabled,
            "gesture": self.shakeMenuGesture
        ])
    }

    @objc func setShakeChannelSelector(_ call: CAPPluginCall) {
        guard let enabled = call.getBool("enabled") else {
            logger.error("setShakeChannelSelector called without enabled parameter")
            call.reject("setShakeChannelSelector called without enabled parameter")
            return
        }

        self.shakeChannelSelectorEnabled = enabled
        self.syncShakeMenuGestureRecognizer()
        logger.info("Shake channel selector \(enabled ? "enabled" : "disabled")")
        call.resolve()
    }

    @objc func isShakeChannelSelectorEnabled(_ call: CAPPluginCall) {
        call.resolve([
            "enabled": self.shakeChannelSelectorEnabled
        ])
    }
    #else
    @objc func isShakeMenuEnabled(_ call: CAPPluginCall) {
        let rawGesture = getConfig().getString("shakeMenuGesture", Self.shakeMenuGestureShake) ?? Self.shakeMenuGestureShake
        call.resolve([
            "enabled": false,
            "gesture": Self.normalizedShakeMenuGesture(rawGesture)
        ])
    }

    @objc func isShakeChannelSelectorEnabled(_ call: CAPPluginCall) {
        call.resolve([
            "enabled": false
        ])
    }
    #endif

    func restorePreviewPreviousNextBundle(
        defaults: UserDefaults = .standard,
        deferVersionBelowNativeStat: Bool = false
    ) {
        guard let previousNextBundleId = defaults.string(forKey: self.previewPreviousNextBundleDefaultsKey),
              !previousNextBundleId.isEmpty else {
            _ = self.implementation.setNextBundle(next: Optional<String>.none)
            return
        }
        let queued = self.implementation.getBundleInfo(id: previousNextBundleId)
        guard !queued.isErrorStatus(), !queued.isDeleted(), !queued.isDeleting() else {
            _ = self.implementation.setNextBundle(next: Optional<String>.none)
            return
        }
        if !queued.isBuiltin() {
            let deferredStatAppId = deferVersionBelowNativeStat
                ? self.deferredVersionFloorStatsAppId(defaults: defaults)
                : nil
            do {
                try self.implementation.requireVersionNotBelowBuiltin(
                    queued.getVersionName(),
                    deferVersionBelowNativeStat: deferVersionBelowNativeStat,
                    deferredStatAppId: deferredStatAppId
                )
            } catch {
                logger.warn("Pre-preview next bundle is below the native floor: \(previousNextBundleId)")
                _ = self.implementation.setNextBundle(next: Optional<String>.none)
                return
            }
        } else if !self.fallbackMeetsVersionFloor(
            queued,
            deferVersionBelowNativeStat: deferVersionBelowNativeStat,
            defaults: defaults
        ) {
            _ = self.implementation.setNextBundle(next: Optional<String>.none)
            return
        }
        if !self.implementation.setNextBundle(next: previousNextBundleId) {
            logger.warn("Could not restore pre-preview next bundle: \(previousNextBundleId)")
            _ = self.implementation.setNextBundle(next: Optional<String>.none)
        }
    }

    func restorePreviewPreviousAppId(defaults: UserDefaults = .standard) {
        guard let previousAppId = defaults.string(forKey: self.previewPreviousAppIdDefaultsKey),
              !previousAppId.isEmpty else {
            return
        }
        self.replaceAppIdentity(previousAppId)
        logger.info("Restored appId after preview: \(previousAppId)")
    }

    #if !CAPGO_UPDATER_PREVIEW
    @objc func resetPreview(_ call: CAPPluginCall) {
        call.resolve()
    }

    /// Restores the saved live bundle and channel state if an installed app upgrades
    /// from a preview-enabled build to a stripped build while a preview session was active.
    func cleanupLegacySessionIfNeededForTesting() {
        self.cleanupLegacySessionIfNeeded(nativeBuildVersionChanged: false)
    }

    func cleanupLegacySessionIfNeeded(nativeBuildVersionChanged: Bool, resetOnUpdate: Bool = true, defaults: UserDefaults = .standard) {
        let sessionActiveKey = "CapacitorUpdater.previewSession"
        let active = defaults.bool(forKey: sessionActiveKey)
        let fallbackKey = "previewFallbackVersion"
        // A retained catalog alone does not mean the live queue belongs to a preview.
        if nativeBuildVersionChanged && (active || defaults.string(forKey: fallbackKey) != nil) {
            _ = self.implementation.setNextBundle(next: Optional<String>.none)
            if !active {
                defaults.removeObject(forKey: fallbackKey)
            }
        }
        guard active else {
            return
        }

        logger.info("Clearing persisted legacy session after upgrade to build without preview support")
        self.restorePreviewPreviousAppId(defaults: defaults)
        self.restoreLegacyFallbackBundle(
            fallbackId: defaults.string(forKey: fallbackKey),
            deferVersionBelowNativeStat: true
        )

        if !nativeBuildVersionChanged || !resetOnUpdate {
            self.restorePreviewPreviousNextBundle(defaults: defaults, deferVersionBelowNativeStat: true)
        }

        // Restore the channel after the reinstall policy has had a chance to clear it.
        if defaults.object(forKey: previewPreviousDefaultChannelWasSetDefaultsKey) == nil {
            defaults.set(false, forKey: previewPreviousDefaultChannelWasSetDefaultsKey)
        }

        let legacyKeys = [
            fallbackKey,
            sessionActiveKey,
            "CapacitorUpdater.previewPreviousShakeMenu",
            "CapacitorUpdater.previewPreviousShakeChannelSelector",
            previewPreviousNextBundleDefaultsKey,
            previewPreviousAppIdDefaultsKey,
            "CapacitorUpdater.previewAppId",
            "CapacitorUpdater.previewPayloadUrl",
            "CapacitorUpdater.previewName",
            "CapacitorUpdater.previewSource",
            "CapacitorUpdater.previewSessionAlertPending"
        ]
        for key in legacyKeys {
            defaults.removeObject(forKey: key)
        }
        defaults.synchronize()
    }

    private func restoreLegacyFallbackBundle(fallbackId: String?, deferVersionBelowNativeStat: Bool = false) {
        let builtin = self.implementation.getBundleInfo(id: BundleInfo.ID_BUILTIN)
        guard let fallbackId, !fallbackId.isEmpty else {
            self.trackActiveBundleChange { self.implementation.restoreCurrentBundle(builtin) }
            return
        }
        let fallback = self.implementation.getBundleInfo(id: fallbackId)
        let canRestore = !fallback.isErrorStatus()
            && self.implementation.canSet(bundle: fallback)
            && self.fallbackMeetsVersionFloor(fallback, deferVersionBelowNativeStat: deferVersionBelowNativeStat)
        if canRestore, !fallback.isBuiltin(), self.implementation.isBundleOnDisk(id: fallback.getId()) {
            self.trackActiveBundleChange { self.implementation.restoreCurrentBundle(fallback) }
        } else {
            self.trackActiveBundleChange { self.implementation.restoreCurrentBundle(builtin) }
        }
    }

    // A pending snapshot takes precedence over stale channel state until both writes succeed.
    func restoreLegacyChannelSnapshotIfNeeded(defaults: UserDefaults = .standard) -> DefaultChannelPreviewSnapshot {
        guard let snapshotFile = self.defaultChannelPreviewSnapshotFile(),
              let stateFile = self.defaultChannelStateFile() else {
            return defaults.object(forKey: previewPreviousDefaultChannelWasSetDefaultsKey) == nil ? .missing : .unreadable
        }
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }

        var saved = self.defaultChannelPreviewSnapshotWithoutLock(file: snapshotFile)
        if saved == .missing, let hadChannel = defaults.object(forKey: previewPreviousDefaultChannelWasSetDefaultsKey) as? Bool {
            saved = .snapshot(hadChannel ? defaults.string(forKey: previewPreviousDefaultChannelDefaultsKey) : nil)
        }
        switch saved {
        case .unreadable:
            return .unreadable
        case let .snapshot(channel):
            self.reconcileDefaultChannelDefaults(with: channel, defaults: defaults)
            do {
                try self.persistDefaultChannelStateWithoutLock(channel: channel, file: stateFile)
                try self.persistDefaultChannelPreviewSnapshotWithoutLock(channel: nil, isValid: false, file: snapshotFile)
            } catch {
                logger.warn("Cannot restore legacy defaultChannel state: \(error.localizedDescription)")
                return saved
            }
        case .missing, .invalidated:
            break
        }
        defaults.removeObject(forKey: previewPreviousDefaultChannelDefaultsKey)
        defaults.removeObject(forKey: previewPreviousDefaultChannelWasSetDefaultsKey)
        return .missing
    }
    #endif

    @objc func getAppId(_ call: CAPPluginCall) {
        call.resolve([
            "appId": implementation.appId
        ])
    }

    @objc func setAppId(_ call: CAPPluginCall) {
        #if CAPGO_UPDATER_ALLOW_MODIFY_APP_ID
        if !getConfig().getBoolean("allowModifyAppId", false) {
            logger.error("setAppId called without allowModifyAppId")
            call.reject("setAppId called without allowModifyAppId set allowModifyAppId in your config to true to allow it")
            return
        }
        guard let appId = call.getString("appId") else {
            logger.error("setAppId called without appId")
            call.reject("setAppId called without appId")
            return
        }
        self.replaceAppIdentity(appId)
        call.resolve()
        #else
        logger.error("setAppId called without allowModifyAppId")
        call.reject("setAppId called without allowModifyAppId set allowModifyAppId in your config to true to allow it")
        #endif
    }

    // MARK: - App Store Update Methods

    /// AppUpdateAvailability enum values matching TypeScript definitions
    private enum AppUpdateAvailability: Int {
        case unknown = 0
        case updateNotAvailable = 1
        case updateAvailable = 2
        case updateInProgress = 3
    }

    @objc func getAppUpdateInfo(_ call: CAPPluginCall) {
        let country = call.getString("country", "US")
        let bundleId = implementation.appId

        logger.info("Getting App Store update info for \(bundleId) in country \(country)")

        self.saveCallForAsyncHandling(call)
        DispatchQueue.global(qos: .background).async {
            let urlString = "https://itunes.apple.com/lookup?bundleId=\(bundleId)&country=\(country)"
            guard let url = URL(string: urlString) else {
                self.rejectCall(call, message: "Invalid URL for App Store lookup")
                return
            }

            let task = URLSession.shared.dataTask(with: url) { data, _, error in
                if let error = error {
                    self.logger.error("App Store lookup failed: \(error.localizedDescription)")
                    self.rejectCall(call, message: "App Store lookup failed: \(error.localizedDescription)")
                    return
                }

                guard let data = data else {
                    self.rejectCall(call, message: "No data received from App Store")
                    return
                }

                do {
                    guard let json = try JSONSerialization.jsonObject(with: data) as? [String: Any],
                          let resultCount = json["resultCount"] as? Int else {
                        self.rejectCall(call, message: "Invalid response from App Store")
                        return
                    }

                    let currentVersionName = Bundle.main.versionName ?? "0.0.0"
                    let currentVersionCode = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "0"

                    var result: [String: Any] = [
                        "currentVersionName": currentVersionName,
                        "currentVersionCode": currentVersionCode,
                        "updateAvailability": AppUpdateAvailability.unknown.rawValue
                    ]

                    if resultCount > 0,
                       let results = json["results"] as? [[String: Any]],
                       let appInfo = results.first {

                        let availableVersion = appInfo["version"] as? String
                        let releaseDate = appInfo["currentVersionReleaseDate"] as? String
                        let minimumOsVersion = appInfo["minimumOsVersion"] as? String

                        result["availableVersionName"] = availableVersion
                        result["availableVersionCode"] = availableVersion // iOS doesn't have separate version code
                        result["availableVersionReleaseDate"] = releaseDate
                        result["minimumOsVersion"] = minimumOsVersion

                        // Determine update availability by comparing versions
                        if let availableVersion = availableVersion {
                            do {
                                let currentVer = try CapgoSemanticVersion(currentVersionName)
                                let availableVer = try CapgoSemanticVersion(availableVersion)
                                if availableVer > currentVer {
                                    result["updateAvailability"] = AppUpdateAvailability.updateAvailable.rawValue
                                } else {
                                    result["updateAvailability"] = AppUpdateAvailability.updateNotAvailable.rawValue
                                }
                            } catch {
                                // If version parsing fails, do string comparison
                                if availableVersion != currentVersionName {
                                    result["updateAvailability"] = AppUpdateAvailability.updateAvailable.rawValue
                                } else {
                                    result["updateAvailability"] = AppUpdateAvailability.updateNotAvailable.rawValue
                                }
                            }
                        } else {
                            result["updateAvailability"] = AppUpdateAvailability.updateNotAvailable.rawValue
                        }

                        // iOS doesn't support in-app updates like Android
                        result["immediateUpdateAllowed"] = false
                        result["flexibleUpdateAllowed"] = false
                    } else {
                        // App not found in App Store (maybe not published yet)
                        result["updateAvailability"] = AppUpdateAvailability.updateNotAvailable.rawValue
                        self.logger.info("App not found in App Store for bundleId: \(bundleId)")
                    }

                    self.resolveCall(call, data: result)
                    if let availability = result["updateAvailability"] as? Int,
                       availability == AppUpdateAvailability.updateAvailable.rawValue {
                        self.nativeUpdatePromptCoordinator?.maybeShowForStoreUpdateAvailable()
                    }
                } catch {
                    self.logger.error("Failed to parse App Store response: \(error.localizedDescription)")
                    self.rejectCall(call, message: "Failed to parse App Store response: \(error.localizedDescription)")
                }
            }
            task.resume()
        }
    }

    @objc func openAppStore(_ call: CAPPluginCall) {
        let appId = call.getString("appId")
        let bundleId = implementation.appId
        self.saveCallForAsyncHandling(call)

        func openAppStorePage(urlString: String, invalidMessage: String = "Invalid App Store URL", failureMessage: String = "Failed to open App Store") {
            guard let url = URL(string: urlString) else {
                self.rejectCall(call, message: invalidMessage)
                return
            }
            DispatchQueue.main.async {
                UIApplication.shared.open(url) { success in
                    if success {
                        self.resolveCall(call)
                    } else {
                        self.rejectCall(call, message: failureMessage)
                    }
                }
            }
        }

        func openFallbackAppStorePage() {
            guard let encodedBundleId = bundleId.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) else {
                self.rejectCall(call, message: "Failed to build App Store fallback URL")
                return
            }
            openAppStorePage(urlString: "https://apps.apple.com/app/\(encodedBundleId)")
        }

        if let appId = appId {
            openAppStorePage(urlString: "https://apps.apple.com/app/id\(appId)")
        } else {
            let lookupUrl = "https://itunes.apple.com/lookup?bundleId=\(bundleId)"

            DispatchQueue.global(qos: .background).async {
                guard let url = URL(string: lookupUrl) else {
                    openFallbackAppStorePage()
                    return
                }

                let task = URLSession.shared.dataTask(with: url) { data, _, error in
                    if let error = error {
                        self.logger.error("App Store lookup failed: \(error.localizedDescription)")
                        openFallbackAppStorePage()
                        return
                    }

                    guard let data = data,
                          let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                          let results = json["results"] as? [[String: Any]],
                          let appInfo = results.first,
                          let trackId = appInfo["trackId"] as? Int else {
                        openFallbackAppStorePage()
                        return
                    }

                    openAppStorePage(urlString: "https://apps.apple.com/app/id\(trackId)")
                }
                task.resume()
            }
        }
    }

    @objc func performImmediateUpdate(_ call: CAPPluginCall) {
        // iOS doesn't support in-app updates like Android's Play Store
        // Redirect users to the App Store instead
        logger.warn("performImmediateUpdate is not supported on iOS. Use openAppStore() instead.")
        call.reject("In-app updates are not supported on iOS. Use openAppStore() to direct users to the App Store.", "NOT_SUPPORTED")
    }

    @objc func startFlexibleUpdate(_ call: CAPPluginCall) {
        // iOS doesn't support flexible in-app updates
        logger.warn("startFlexibleUpdate is not supported on iOS. Use openAppStore() instead.")
        call.reject("Flexible updates are not supported on iOS. Use openAppStore() to direct users to the App Store.", "NOT_SUPPORTED")
    }

    @objc func completeFlexibleUpdate(_ call: CAPPluginCall) {
        // iOS doesn't support flexible in-app updates
        logger.warn("completeFlexibleUpdate is not supported on iOS.")
        call.reject("Flexible updates are not supported on iOS.", "NOT_SUPPORTED")
    }
}
