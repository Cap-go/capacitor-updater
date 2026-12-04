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
    enum DefaultChannelPreviewSnapshot: Equatable {
        case missing
        case invalidated
        case snapshot(String?)
        case unreadable
    }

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
    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "download", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "setUpdateUrl", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "setStatsUrl", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "setChannelUrl", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "set", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "startPreviewSession", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "listPreviews", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "setPreview", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "resetPreview", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "deletePreview", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "checkPreviewUpdate", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "updatePreview", returnType: CAPPluginReturnPromise),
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
        CAPPluginMethod(name: "setShakeMenu", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "isShakeMenuEnabled", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "setShakeChannelSelector", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "isShakeChannelSelectorEnabled", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "getAppId", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "setAppId", returnType: CAPPluginReturnPromise),
        // App Store update methods
        CAPPluginMethod(name: "getAppUpdateInfo", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "openAppStore", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "performImmediateUpdate", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "startFlexibleUpdate", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "completeFlexibleUpdate", returnType: CAPPluginReturnPromise)
    ]
    public var implementation = CapgoUpdater()

    deinit {
        websiteLoadingObservation?.invalidate()
        // The session retains its delegate until invalidated; never create one just to tear it down.
        websiteSessionLock.lock()
        let websiteSession = websiteSessionStorage
        websiteSessionStorage = nil
        websiteSessionLock.unlock()
        websiteSession?.invalidateAndCancel()
        implementation.shutdown()
    }
    private let pluginVersion: String = "9.0.0"
    private let launchStartedAtMs = Int64(Date().timeIntervalSince1970 * 1000)
    static let updateUrlDefault = "https://plugin.capgo.app/updates"
    static let statsUrlDefault = "https://plugin.capgo.app/stats"
    static let channelUrlDefault = "https://plugin.capgo.app/channel_self"
    // Stats action for a failed update check (offline, timeout, unreadable response, 429 block).
    // Nothing was downloaded, so it is reported apart from download_fail.
    static let updateCheckErrorAction = "update_check_error"
    // Single listener that receives every plugin event as { type, data }.
    static let updaterEvent = "updaterEvent"
    // Config key removed in 9.0.0. Still read once at load to warn apps that kept it.
    static let removedDirectUpdateConfigKey = "directUpdate"
    static let autoUpdateModeOff = "off"
    static let autoUpdateModeBackground = "atBackground"
    static let autoUpdateModeInstall = "atInstall"
    static let autoUpdateModeLaunch = "onLaunch"
    static let autoUpdateModeAlways = "always"
    static let autoUpdateModeOnlyDownload = "onlyDownload"
    static let shakeMenuGestureShake = "shake"
    static let shakeMenuGestureThreeFingerPinch = "threeFingerPinch"
    private static let previewLoaderTimeoutMs = 60000
    private let keepUrlPathFlagKey = "__capgo_keep_url_path_after_reload"
    private let customIdDefaultsKey = "CapacitorUpdater.customId"
    private let updateUrlDefaultsKey = "CapacitorUpdater.updateUrl"
    private let statsUrlDefaultsKey = "CapacitorUpdater.statsUrl"
    private let channelUrlDefaultsKey = "CapacitorUpdater.channelUrl"
    private let defaultChannelDefaultsKey = "CapacitorUpdater.defaultChannel"
    static let defaultChannelFromSetChannelStorageKey = "CapacitorUpdater.defaultChannelFromSetChannel"
    private let defaultChannelFromSetChannelDefaultsKey = CapacitorUpdaterPlugin.defaultChannelFromSetChannelStorageKey
    private let lastFailedBundleDefaultsKey = "CapacitorUpdater.lastFailedBundle"
    private let lastVersionOsDefaultsKey = "CapacitorUpdater.lastVersionOs"
    private let lastVersionBuildDefaultsKey = "CapacitorUpdater.lastVersionBuild"
    private let lastVersionCodeDefaultsKey = "CapacitorUpdater.lastVersionCode"
    private let osVersionChangedAction = "os_version_changed"
    private let nativeAppVersionChangedAction = "native_app_version_changed"
    private let previewSessionDefaultsKey = "CapacitorUpdater.previewSession"
    private let previewPreviousShakeMenuDefaultsKey = "CapacitorUpdater.previewPreviousShakeMenu"
    private let previewPreviousShakeChannelSelectorDefaultsKey = "CapacitorUpdater.previewPreviousShakeChannelSelector"
    private let previewPreviousNextBundleDefaultsKey = "CapacitorUpdater.previewPreviousNextBundle"
    /// App ID a Website Live queue entry saved above was bound to; absent for any other queue.
    private let previewPreviousNextWebsiteAppIdDefaultsKey = "CapacitorUpdater.previewPreviousNextWebsiteAppId"
    private let previewPreviousAppIdDefaultsKey = "CapacitorUpdater.previewPreviousAppId"
    private let previewPreviousDefaultChannelDefaultsKey = "CapacitorUpdater.previewPreviousDefaultChannel"
    private let previewPreviousDefaultChannelWasSetDefaultsKey = "CapacitorUpdater.previewPreviousDefaultChannelWasSet"
    private let previewAppIdDefaultsKey = "CapacitorUpdater.previewAppId"
    private let previewPayloadUrlDefaultsKey = "CapacitorUpdater.previewPayloadUrl"
    private let previewNameDefaultsKey = "CapacitorUpdater.previewName"
    private let previewSourceDefaultsKey = "CapacitorUpdater.previewSource"
    private let previewSessionsDefaultsKey = "CapacitorUpdater.previewSessions"
    private let previewSessionAlertPendingDefaultsKey = "CapacitorUpdater.previewSessionAlertPending"
    private let defaultChannelInstallMarkerDefaultsKey = "CapacitorUpdater.defaultChannelInstallMarkerCreated"
    private let defaultChannelInstallMarkerFilename = "CapacitorUpdater.defaultChannelInstallMarker"
    private let defaultChannelStateFilename = "CapacitorUpdater.defaultChannelState"
    private let defaultChannelPreviewSnapshotFilename = "CapacitorUpdater.defaultChannelPreviewSnapshot"
    private let previewDeepLinkScheme = "capgo"
    private let previewDeepLinkRootComponent = "preview"
    private let previewDeepLinkChannelComponent = "channel"
    private let previewDeepLinkBundleComponent = "bundle"
    private let previewPathSeparator = Character(UnicodeScalar(UInt8(47)))
    // Note: DELAY_CONDITION_PREFERENCES is now defined in DelayUpdateUtils.DELAY_CONDITION_PREFERENCES
    private var updateUrl = ""
    private var backgroundTaskID: UIBackgroundTaskIdentifier = UIBackgroundTaskIdentifier.invalid
    private var currentVersionNative = CapgoSemanticVersion(major: 0, minor: 0, patch: 0)
    private var currentBuildVersion: String = "0"
    private var autoUpdate = false
    private var autoUpdateMode = CapacitorUpdaterPlugin.autoUpdateModeOff
    private var launchStartReported = false
    private var launchReadyReported = false
    private var launchTimeoutReported = false
    private let launchReportLock = NSLock()
    private var appReadyTimeout = 10000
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
    private var previewTransitionLoaderView: UIActivityIndicatorView?
    private var previewTransitionLoaderContainer: UIView?
    private var previewTransitionLoaderTimeoutWorkItem: DispatchWorkItem?
    private var previewTransitionLoaderRequested = false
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
    // Website mode (Capgo Website Live plan): the deployed website is the source of truth.
    private var websiteMode = false
    private var websiteModeUpdater: WebsiteModeUpdater?
    private var websiteAutoNotifyReady = true
    private var websiteLoadingObservation: NSKeyValueObservation?
    private var configuredStatsUrl = ""
    private var configuredChannelUrl = ""
    var allowSetDefaultChannel = true
    var persistDefaultChannelOnReinstall = true
    private var keepUrlPathAfterReload = false
    /// Set while the notifyAppReady rollback reloads the fallback: the failed bundle's page may not exist there.
    private var rollbackReloadInProgress = false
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

    private enum DirectUpdateResult {
        case applied
        case alreadyActive
        /// A concurrent set() activated another bundle during the reload; it owns the active state.
        case superseded
        /// The bundle was marked ERROR before it could be committed.
        case rejectedError
        case failed
        /// The reload failed after the app queued its own next bundle; that queue is kept as-is.
        case failedKeepingAppQueue
    }

    private enum QueueNextBundleResult {
        case queued
        case alreadyActive
        /// The bundle was marked ERROR before it could be committed.
        case rejectedError
        case failed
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
    /// Serializes preview starts (setPreview, shake menu) with the website install-or-queue decision.
    /// Only worker queues take it: holders may wait for the main thread in reloadCurrentBundle(), so the main
    /// thread must never wait for this lock.
    private let previewTransitionLock = NSLock()
    private let nextBundleLock = NSLock()
    /// Bumped under `nextBundleLock` whenever the active bundle actually changes (set() or a staged direct update),
    /// so a direct update that releases the lock to reload can tell whether another activation happened meanwhile.
    private var activeBundleGeneration: UInt64 = 0
    /// Bumped under `nextBundleLock` whenever the queued next bundle is actually changed by next() or the queue path.
    private var queuedBundleGeneration: UInt64 = 0
    private var inFlightDownloadsByVersion: [String: InFlightVersionDownload] = [:]
    private var completedDownloadFingerprintsByBundleId: [String: CompletedDownloadFingerprint] = [:]
    internal var onCoalesceWaiterJoinedForTesting: ((String) -> Void)?
    internal var onDownloadSlotAcquireAttemptForTesting: ((String) -> Void)?
    private let onLaunchDirectUpdateStateLock = NSLock()
    private var downloadInProgress = false
    private var downloadActiveVersionName: String?
    /// Identifies the website check that owns `downloadInProgress`; guarded by `downloadLock`.
    private var downloadAttempt: UInt64 = 0
    private var downloadStartTime: Date?
    private let downloadTimeout: TimeInterval = 600 // 10 minute timeout

    // Lock to ensure cleanup completes before downloads start
    private let cleanupLock = NSLock()
    // Short lock for cleanupComplete/cleanupTimedOut only. Never hold across cleanupGroup.wait.
    private let cleanupStateLock = NSLock()
    private let defaultChannelStateLock = NSLock()
    private let cleanupGroup = DispatchGroup()
    private var cleanupComplete = false
    private var cleanupTimedOut = false
    private var cleanupThread: Thread?
    private var defaultChannelCleanupMustRetry = false
    var persistCustomId = true
    private var persistModifyUrl = false
    private var allowManualBundleError = false
    private var allowPreview = false
    private var keepUrlPathFlagLastValue: Bool?
    private var appHealthTracker: AppHealthTracker?
    private var webViewStatsReporter: WebViewStatsReporter?
    public var shakeMenuEnabled = false
    public var shakeChannelSelectorEnabled = false
    public var shakeMenuGesture = CapacitorUpdaterPlugin.shakeMenuGestureShake
    var shakeMenuPinchGestureRecognizer: ThreeFingerPinchGestureRecognizer?
    var shakeMenuPinchGestureTriggered = false
    public var previewSessionEnabled = false
    private var previewSessionAlertPending = false
    private var isLeavingPreviewForIncomingLink = false
    private var previewTransitionClearWorkItem: DispatchWorkItem?
    let semaphoreReady = DispatchSemaphore(value: 0)
    // Best-effort flag: set before we expect notifyAppReady (load/reload).
    // No lock — never held across waits; a rare race only mis-times one wait.
    private var pendingNotifyAppReady = false
    // Armed only after a reload. The next document stamps this generation into notifyAppReady.
    // A call from the previous page has no matching generation and must not mark the new bundle successful.
    private var readyGuardArmed = false
    private var readyGeneration = 0
    /// Guards `readyGuardArmed` / `readyGeneration`, and makes a notifyAppReady acceptance and its setSuccess atomic
    /// against `stageBundleForReload`. Held only briefly, never across a main-thread wait.
    private let readyGuardLock = NSLock()
    /// Generation invalidated by the last `stageBundleForReload`, with the state to restore if its reload never
    /// dispatched a document. Guarded by `readyGuardLock`.
    private var undispatchedReadyGuard: (invalidated: Int, previous: Int, previousArmed: Bool)?
    private let semaphoreWaitTestingLock = NSLock()
    private var didEnterSemaphoreWaitForTesting = false

    private var delayUpdateUtils: DelayUpdateUtils!
    private var nativeUpdatePromptCoordinator: NativeUpdatePromptCoordinator?

    /// Reads the plugin config, applies its defaults (`httpsOnly`, `builtinMinimum` and `persistCustomId` are on
    /// unless the app opts out) and starts the updater.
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
        persistCustomId = getConfig().getBoolean("persistCustomId", true)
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
        allowPreview = getConfig().getBoolean("allowPreview", false)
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
        keepUrlPathAfterReload = getConfig().getBoolean(
            "keepUrlPathAfterReload",
            WebsiteModeUpdater.defaultKeepUrlPathAfterReload(websiteMode: getConfig().getBoolean("websiteMode", false))
        )
        syncKeepUrlPathFlag(enabled: keepUrlPathAfterReload)

        autoSplashscreen = getConfig().getBoolean("autoSplashscreen", false)
        autoSplashscreenLoader = getConfig().getBoolean("autoSplashscreenLoader", false)
        let splashscreenTimeoutValue = getConfig().getInt("autoSplashscreenTimeout", 10000)
        autoSplashscreenTimeout = max(0, splashscreenTimeoutValue)
        updateUrl = getConfig().getString("updateUrl", CapacitorUpdaterPlugin.updateUrlDefault)!
        if persistModifyUrl, let storedUpdateUrl = UserDefaults.standard.object(forKey: updateUrlDefaultsKey) as? String {
            updateUrl = storedUpdateUrl
            logger.info("Loaded persisted updateUrl")
        }
        configureAutoUpdateModeFromConfig()
        appReadyTimeout = max(1000, getConfig().getInt("appReadyTimeout", 10000))  // Minimum 1 second
        implementation.timeout = Double(getConfig().getInt("responseTimeout", 20))
        implementation.allowHttpsToHttpRedirect = getConfig().getBoolean("allowHttpsToHttpRedirect", false)
        implementation.http3Enabled = getConfig().getBoolean("http3", true)
        implementation.httpsOnly = getConfig().getBoolean("httpsOnly", true)
        implementation.builtinMinimum = getConfig().getBoolean("builtinMinimum", true)
        resetWhenUpdate = getConfig().getBoolean("resetWhenUpdate", true)
        shakeMenuEnabled = getConfig().getBoolean("shakeMenu", false)
        shakeChannelSelectorEnabled = getConfig().getBoolean("allowShakeChannelSelector", false)
        shakeMenuGesture = Self.normalizedShakeMenuGesture(getConfig().getString("shakeMenuGesture", Self.shakeMenuGestureShake))
        let storedPreviewSessionEnabled = UserDefaults.standard.bool(forKey: previewSessionDefaultsKey)
        let shouldClearPreviewSessionBecauseDisabled = !allowPreview && storedPreviewSessionEnabled
        previewSessionEnabled = allowPreview && storedPreviewSessionEnabled
        implementation.previewSession = previewSessionEnabled
        if previewSessionEnabled {
            previewSessionAlertPending = UserDefaults.standard.object(forKey: previewSessionAlertPendingDefaultsKey) as? Bool ?? true
            shakeMenuEnabled = true
            shakeChannelSelectorEnabled = UserDefaults.standard.object(forKey: previewPreviousShakeChannelSelectorDefaultsKey) as? Bool
                ?? shakeChannelSelectorEnabled
        }
        syncShakeMenuGestureRecognizer()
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
        if shouldClearPreviewSessionBecauseDisabled {
            clearPreviewSessionBecauseDisabled()
        }
        if previewSessionEnabled,
           let previewAppId = UserDefaults.standard.string(forKey: previewAppIdDefaultsKey),
           !previewAppId.isEmpty {
            implementation.appId = previewAppId
            logger.info("Using preview appId \(previewAppId)")
        }
        logger.info("appId \(implementation.appId)")
        implementation.statsUrl = getConfig().getString("statsUrl", CapacitorUpdaterPlugin.statsUrlDefault)!
        implementation.channelUrl = getConfig().getString("channelUrl", CapacitorUpdaterPlugin.channelUrlDefault)!
        if persistModifyUrl {
            if let storedStatsUrl = UserDefaults.standard.object(forKey: statsUrlDefaultsKey) as? String {
                implementation.statsUrl = storedStatsUrl
                logger.info("Loaded persisted statsUrl")
            }
            if let storedChannelUrl = UserDefaults.standard.object(forKey: channelUrlDefaultsKey) as? String {
                implementation.channelUrl = storedChannelUrl
                logger.info("Loaded persisted channelUrl")
            }
        }
        if implementation.httpsOnly {
            for (label, value) in [("updateUrl", updateUrl), ("statsUrl", implementation.statsUrl), ("channelUrl", implementation.channelUrl)]
            where !value.isEmpty && !Self.isHttpsUrl(value) {
                logger.error("httpsOnly is enabled and \(label) \(value) is not https; requests to it will fail")
            }
        }
        self.configureWebsiteMode()
        self.installWebsiteAutoReadyObserver()
        implementation.restorePendingStats()

        let nativeBuildVersionChanged = self.hasNativeBuildVersionChanged()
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
        if !previewSessionEnabled,
           !defaultChannelCleanupMustRetry,
           self.hasPendingDefaultChannelPreviewSnapshot(),
           !self.restorePreviewPreviousDefaultChannel() {
            logger.warn("Default channel preview restore remains pending")
        }

        let configDefaultChannel = getConfig().getString("defaultChannel", "")!
        let storedDefaultChannel = UserDefaults.standard.string(forKey: defaultChannelDefaultsKey)
        let stateFile = self.defaultChannelStateFile()
        let state = stateFile.map { self.defaultChannelState(file: $0) }
        if defaultChannelCleanupMustRetry {
            implementation.defaultChannel = configDefaultChannel
            logger.warn("Using configured defaultChannel until persisted cleanup can retry")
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
        self.showPreviewSessionNoticeIfNeeded()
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
        guard let stateFile = self.defaultChannelStateFile(),
              let previewSnapshotFile = self.defaultChannelPreviewSnapshotFile() else {
            return false
        }
        return self.clearPersistedDefaultChannel(
            stateFile: stateFile,
            previewSnapshotFile: previewSnapshotFile
        )
    }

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

    private func defaultChannelStateFile() -> URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appendingPathComponent(defaultChannelStateFilename)
    }

    private func defaultChannelPreviewSnapshotFile() -> URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appendingPathComponent(defaultChannelPreviewSnapshotFilename)
    }

    func defaultChannelState(file: URL) -> (exists: Bool, channel: String?, isReadable: Bool) {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        return self.defaultChannelStateWithoutLock(file: file)
    }

    private func defaultChannelStateWithoutLock(file: URL) -> (exists: Bool, channel: String?, isReadable: Bool) {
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

    private func persistDefaultChannelStateWithoutLock(channel: String?, file: URL) throws {
        let data = channel.map { Data($0.utf8) } ?? Data()
        try self.persistBackupExcludedFile(file: file, data: data, overwrite: true)
    }

    func defaultChannelPreviewSnapshot(file: URL) -> DefaultChannelPreviewSnapshot {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        return self.defaultChannelPreviewSnapshotWithoutLock(file: file)
    }

    private func defaultChannelPreviewSnapshotWithoutLock(file: URL) -> DefaultChannelPreviewSnapshot {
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

    private func persistDefaultChannelPreviewSnapshotWithoutLock(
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

    private func persistDefaultChannelPreviewSnapshot(channel: String?) -> Bool {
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

    private func hasPendingDefaultChannelPreviewSnapshot() -> Bool {
        guard let file = self.defaultChannelPreviewSnapshotFile() else {
            return false
        }
        switch self.defaultChannelPreviewSnapshot(file: file) {
        case .snapshot, .unreadable:
            return true
        case .missing, .invalidated:
            return false
        }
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

    private func persistedDefaultChannel() -> String? {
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

    private func reconcileDefaultChannelDefaults(with channel: String?) {
        if let channel = channel {
            UserDefaults.standard.set(channel, forKey: defaultChannelDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: defaultChannelDefaultsKey)
            UserDefaults.standard.removeObject(forKey: defaultChannelFromSetChannelDefaultsKey)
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

    private func persistBackupExcludedFile(file: URL, data: Data, overwrite: Bool = false) throws {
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
        self.implementation.reset(isInternal: true)
        return true
    }

    @discardableResult
    private func resetStartupBundleAndReportAppLaunchStart(
        resetWhenUpdate: Bool,
        nativeBuildVersionChanged: Bool
    ) -> Bool {
        self.implementation.autoReset()
        let appHealthTracker = AppHealthTracker(implementation: self.implementation)
        self.appHealthTracker = appHealthTracker
        appHealthTracker.reportPreviousUncleanForegroundExit()
        appHealthTracker.startSession()

        // Check if app was recently installed/updated BEFORE cleanup updates the stored native build version.
        self.wasRecentlyInstalledOrUpdated = self.checkIfRecentlyInstalledOrUpdated()
        if nativeBuildVersionChanged {
            self.clearPreviewSessionForNativeBuildChange()
        }
        self.leavePreviewSessionForLaunchURLIfNeeded()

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
                try self.implementation.requireVersionNotBelowBuiltin(currentBundle.getVersionName())
            } catch {
                self.logger.warn("Stored bundle is below the native version. Resetting startup bundle to builtin.")
                self.implementation.resetRejectedStartupBundle()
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
                    self.implementation.reset(isInternal: true)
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

    private func resolveCall(_ call: CAPPluginCall, data: PluginCallResultData? = nil) {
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

    private func rejectCall(_ call: CAPPluginCall, message: String, code: String? = nil, error: Error? = nil, data: PluginCallResultData? = nil) {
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

    private func saveCallForAsyncHandling(_ call: CAPPluginCall) {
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

    /// Every plugin event is delivered to JavaScript as a single `updaterEvent` with `{ type, data }`.
    /// `eventName` is the event type (`download`, `appReady`, ...). The per-event listeners were removed in 9.0.0.
    ///
    /// CAPPlugin's listener storage is not thread-safe (ionic-team/capacitor#8157), so every
    /// event this plugin emits goes through the main thread. Calls already on main stay synchronous.
    private func notifyListenersOnMain(_ eventName: String, data: [String: Any]?, retainUntilConsumed: Bool = false) {
        let notify = {
            self.notifyListeners(
                CapacitorUpdaterPlugin.updaterEvent,
                data: CapacitorUpdaterPlugin.updaterEventPayload(eventName: eventName, data: data),
                retainUntilConsumed: retainUntilConsumed
            )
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
    private func allowUrlScheme(_ url: String, call: CAPPluginCall, method: String) -> Bool {
        if implementation.httpsOnly && !Self.isHttpsUrl(url) {
            logger.error("\(method): httpsOnly is enabled and \(url) is not https")
            call.reject("httpsOnly is enabled and \(url) is not https")
            return false
        }
        return true
    }

    @objc func setUpdateUrl(_ call: CAPPluginCall) {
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
    }

    func getUpdateUrl() -> String {
        return updateUrl
    }

    @objc func setStatsUrl(_ call: CAPPluginCall) {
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
        // Same lock as the website live-response commit, so the mode read and the endpoint write cannot
        // interleave with a switch to website mode that blanks the endpoint.
        downloadLock.lock()
        self.configuredStatsUrl = url
        self.implementation.statsUrl = self.effectiveTelemetryUrl(url)
        downloadLock.unlock()
        if persistModifyUrl {
            UserDefaults.standard.set(url, forKey: statsUrlDefaultsKey)
            UserDefaults.standard.synchronize()
        }
        call.resolve()
    }

    @objc func setChannelUrl(_ call: CAPPluginCall) {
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
        downloadLock.lock()
        self.configuredChannelUrl = url
        self.implementation.channelUrl = self.effectiveTelemetryUrl(url)
        downloadLock.unlock()
        if persistModifyUrl {
            UserDefaults.standard.set(url, forKey: channelUrlDefaultsKey)
            UserDefaults.standard.synchronize()
        }
        call.resolve()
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

    private func manifestEntries(from manifestArray: [Any]?) -> [ManifestEntry]? {
        guard let manifestArray = manifestArray else {
            return nil
        }
        var manifestEntries: [ManifestEntry] = []
        for item in manifestArray {
            if let manifestDict = item as? [String: Any] {
                manifestEntries.append(ManifestEntry(
                    file_name: manifestDict["file_name"] as? String,
                    file_hash: manifestDict["file_hash"] as? String,
                    download_url: manifestDict["download_url"] as? String
                ))
            }
        }
        return manifestEntries
    }

    private struct PreviewPayload: Decodable {
        let version: String?
        let url: String?
        let checksum: String?
        let sessionKey: String?
        let manifest: [ManifestEntry]?
        let message: String?
        let error: String?
    }

    private func normalizedPreviewMetadataValue(_ rawValue: String?) -> String? {
        guard let rawValue else {
            return nil
        }

        let value = rawValue.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty else {
            return nil
        }

        let lowercased = value.lowercased()
        guard lowercased != "undefined", lowercased != "null" else {
            return nil
        }

        return value
    }

    private func previewSessions() -> [String: [String: Any]] {
        guard let rawSessions = UserDefaults.standard.dictionary(forKey: self.previewSessionsDefaultsKey) else {
            return [:]
        }

        var sessions: [String: [String: Any]] = [:]
        for (id, rawValue) in rawSessions {
            if let session = rawValue as? [String: Any] {
                sessions[id] = session
            }
        }
        return sessions
    }

    private func savePreviewSessions(_ sessions: [String: [String: Any]]) {
        UserDefaults.standard.set(sessions, forKey: self.previewSessionsDefaultsKey)
        UserDefaults.standard.synchronize()
    }

    private func metadataString(_ metadata: [String: Any], _ key: String) -> String? {
        self.normalizedPreviewMetadataValue(metadata[key] as? String)
    }

    private func currentPreviewMetadataValue(forKey key: String) -> String? {
        self.normalizedPreviewMetadataValue(UserDefaults.standard.string(forKey: key))
    }

    private func previewInfo(
        id: String,
        metadata: [String: Any],
        availableBundleIds: Set<String>,
        currentBundleId: String
    ) -> [String: Any]? {
        let bundle = self.implementation.getBundleInfo(id: id)
        if !bundle.isBuiltin() && !availableBundleIds.contains(id) {
            return nil
        }
        if bundle.isDeleted() || bundle.isErrorStatus() {
            return nil
        }

        var info: [String: Any] = [
            "id": id,
            "bundle": bundle.toJSON(),
            "createdAt": self.metadataString(metadata, "createdAt") ?? Date().iso8601withFractionalSeconds,
            "updatedAt": self.metadataString(metadata, "updatedAt") ?? Date().iso8601withFractionalSeconds,
            "lastUsedAt": self.metadataString(metadata, "lastUsedAt") ?? Date().iso8601withFractionalSeconds,
            "isActive": self.previewSessionEnabled && currentBundleId == id
        ]

        for key in ["name", "source", "appId", "payloadUrl"] {
            if let value = self.metadataString(metadata, key) {
                info[key] = value
            }
        }

        return info
    }

    private func listPreviewInfos(cleanup: Bool = true) -> [[String: Any]] {
        let availableBundleIds = Set(self.implementation.list().map { $0.getId() })
        let currentBundleId = self.implementation.getCurrentBundleId()
        var sessions = self.previewSessions()
        var previews: [[String: Any]] = []
        var staleIds: [String] = []

        for (id, metadata) in sessions {
            if let info = self.previewInfo(
                id: id,
                metadata: metadata,
                availableBundleIds: availableBundleIds,
                currentBundleId: currentBundleId
            ) {
                previews.append(info)
            } else {
                staleIds.append(id)
            }
        }

        if cleanup && !staleIds.isEmpty {
            for id in staleIds {
                sessions.removeValue(forKey: id)
            }
            self.savePreviewSessions(sessions)
        }

        return previews.sorted { first, second in
            let firstUsed = first["lastUsedAt"] as? String ?? ""
            let secondUsed = second["lastUsedAt"] as? String ?? ""
            return firstUsed > secondUsed
        }
    }

    private func storedPreviewInfo(id: String) -> [String: Any]? {
        let sessions = self.previewSessions()
        guard let metadata = sessions[id] else {
            return nil
        }
        let availableBundleIds = Set(self.implementation.list().map { $0.getId() })
        return self.previewInfo(
            id: id,
            metadata: metadata,
            availableBundleIds: availableBundleIds,
            currentBundleId: self.implementation.getCurrentBundleId()
        )
    }

    @discardableResult
    private func recordPreviewBundle(_ bundle: BundleInfo, replacing oldId: String? = nil) -> [String: Any] {
        let now = Date().iso8601withFractionalSeconds
        var sessions = self.previewSessions()
        let id = bundle.getId()
        let replacingPreview = oldId.map { $0 != id } ?? false
        var metadata = sessions[id] ?? (replacingPreview ? sessions[oldId ?? ""] ?? [:] : [:])

        if metadata["createdAt"] == nil {
            metadata["createdAt"] = now
        }
        metadata["updatedAt"] = now
        if metadata["lastUsedAt"] == nil || self.implementation.getCurrentBundleId() == id {
            metadata["lastUsedAt"] = now
        }
        metadata["version"] = bundle.getVersionName()

        if !replacingPreview {
            if let appId = self.currentPreviewMetadataValue(forKey: self.previewAppIdDefaultsKey) {
                metadata["appId"] = appId
            } else {
                metadata.removeValue(forKey: "appId")
            }

            if let payloadUrl = self.currentPreviewMetadataValue(forKey: self.previewPayloadUrlDefaultsKey) {
                metadata["payloadUrl"] = payloadUrl
            } else {
                metadata.removeValue(forKey: "payloadUrl")
            }
        }

        if !replacingPreview {
            if let name = self.currentPreviewMetadataValue(forKey: self.previewNameDefaultsKey) {
                metadata["name"] = name
            } else {
                metadata.removeValue(forKey: "name")
            }
        }
        if self.metadataString(metadata, "name") == nil {
            metadata["name"] = bundle.getVersionName()
        }

        if !replacingPreview {
            if let source = self.currentPreviewMetadataValue(forKey: self.previewSourceDefaultsKey) {
                metadata["source"] = source
            } else {
                metadata.removeValue(forKey: "source")
            }
        }

        if let oldId, oldId != id {
            sessions.removeValue(forKey: oldId)
        }
        sessions[id] = metadata
        self.savePreviewSessions(sessions)

        return self.storedPreviewInfo(id: id) ?? [
            "id": id,
            "bundle": bundle.toJSON(),
            "createdAt": now,
            "updatedAt": now,
            "lastUsedAt": now,
            "isActive": self.previewSessionEnabled && self.implementation.getCurrentBundleId() == id
        ]
    }

    private func updateCurrentPreviewSessionMetadata(from preview: [String: Any]) {
        if let appId = self.metadataString(preview, "appId") {
            self.implementation.appId = appId
            UserDefaults.standard.set(appId, forKey: self.previewAppIdDefaultsKey)
        } else {
            self.restorePreviewPreviousAppId()
            UserDefaults.standard.removeObject(forKey: self.previewAppIdDefaultsKey)
        }

        if let payloadUrl = self.metadataString(preview, "payloadUrl") {
            UserDefaults.standard.set(payloadUrl, forKey: self.previewPayloadUrlDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewPayloadUrlDefaultsKey)
        }

        if let name = self.metadataString(preview, "name") {
            UserDefaults.standard.set(name, forKey: self.previewNameDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewNameDefaultsKey)
        }

        if let source = self.metadataString(preview, "source") {
            UserDefaults.standard.set(source, forKey: self.previewSourceDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewSourceDefaultsKey)
        }
        UserDefaults.standard.synchronize()
    }

    private func makePreviewError(_ message: String) -> NSError {
        NSError(domain: "CapacitorUpdaterPreview", code: 0, userInfo: [NSLocalizedDescriptionKey: message])
    }

    private func validateAndBuildDownloadDescriptor(
        url: URL,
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
            return .manifest(entries: entries, sessionKey: normalizedSessionKey)
        }

        try self.implementation.assertAllowedScheme(url)
        return .zip(expectedChecksum: expectedZipChecksum, sessionKey: normalizedSessionKey)
    }

    private static func downloadSourceIdentity(url: URL, manifestEntries: [ManifestEntry]?) -> String {
        if let manifestEntries = manifestEntries {
            let urls = manifestEntries
                .map { "\($0.file_name ?? "")=\($0.download_url ?? "")" }
                .sorted()
            return "manifest:\(urls.joined(separator: "\n"))"
        }
        return "zip:\(url.absoluteString)"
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
    private func findReusableStoredBundle(
        version: String,
        descriptor: VersionDownloadDescriptor,
        expectedZipChecksum: String?
    ) -> BundleInfo? {
        for candidate in self.implementation.getBundleInfosByVersionName(version: version) {
            if Self.shouldRetryDownloadForExistingBundle(candidate) {
                self.deleteIncompleteBundle(candidate)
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

    private func downloadBundle(urlString: String, version: String, sessionKey: String, checksum rawChecksum: String, manifestEntries: [ManifestEntry]?) throws -> BundleInfo {
        guard let url = URL(string: urlString) else {
            throw makePreviewError("Invalid download URL")
        }

        if !self.implementation.publicKey.isEmpty && !CryptoCipher.isValidSessionKey(sessionKey) {
            self.logger.error("Public key present but no valid session key provided")
            self.implementation.sendStats(action: "session_key_required", versionName: version)
            throw makePreviewError("Session key required when public key is present")
        }

        if manifestEntries == nil && rawChecksum.isEmpty {
            self.logger.error("No checksum provided")
            self.implementation.sendStats(action: "checksum_required", versionName: version)
            throw makePreviewError("Checksum required")
        }

        let expectedChecksum: String
        if manifestEntries == nil {
            expectedChecksum = try CryptoCipher.decryptChecksum(checksum: rawChecksum, publicKey: self.implementation.publicKey)
        } else {
            expectedChecksum = ""
        }

        let descriptor = try self.validateAndBuildDownloadDescriptor(
            url: url,
            version: version,
            sessionKey: sessionKey,
            expectedZipChecksum: expectedChecksum,
            manifestEntries: manifestEntries
        )
        let sourceIdentity = Self.downloadSourceIdentity(url: url, manifestEntries: manifestEntries)

        let (next, coalesced) = try self.coalesceVersionDownload(
            version: version,
            descriptor: descriptor,
            sourceIdentity: sourceIdentity
        ) {
            if let manifestEntries = manifestEntries {
                return try self.implementation.downloadManifest(manifest: manifestEntries, version: version, sessionKey: sessionKey)
            }
            return try self.implementation.downloadVerified(url: url, version: version, sessionKey: sessionKey, expectedChecksum: rawChecksum)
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
        let manifestArray = call.getArray("manifest")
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
        if self.keepUrlPathAfterReload,
           self.rollbackReloadInProgress,
           let currentURL = vc.webView?.url,
           !Self.pagePathExists(currentURL.path, in: dest) {
            // Rolling back from a failed bundle: open the fallback's entry page instead of a page it does not have.
            logger.info("Rollback target has no \(currentURL.path), reloading its entry page")
            self.reloadServerBasePathAtomically(path: dest.path, capBridge: capBridge, webView: vc.webView)
        } else if self.keepUrlPathAfterReload {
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

    /// Whether a preserved URL path names a page of the bundle at `root`: the root, a file, or a folder with an
    /// index.html. Paths that escape the bundle never exist.
    static func pagePathExists(_ urlPath: String, in root: URL) -> Bool {
        let relative = urlPath.drop(while: { $0 == "/" })
        if relative.isEmpty {
            return true
        }
        if relative.split(separator: "/").contains("..") {
            return false
        }
        let fileManager = FileManager.default
        var isDirectory: ObjCBool = false
        let candidate = root.appendingPathComponent(String(relative))
        if fileManager.fileExists(atPath: candidate.path, isDirectory: &isDirectory) {
            return !isDirectory.boolValue || fileManager.fileExists(atPath: candidate.appendingPathComponent("index.html").path)
        }
        return false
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

    /// Reloads the current bundle on the main thread and starts its app-ready timeout.
    public func reloadCurrentBundle() -> Bool {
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
        // A Website Live bundle queued for another app ID (setAppId changed it since) must not activate.
        self.implementation.discardForeignWebsiteNextBundle(appId: self.implementation.appId)
        let next: BundleInfo? = self.implementation.getNextBundle()

        if !self.isPreviewSessionStateActive(),
           let next = next,
           !next.isErrorStatus(),
           next.getId() != current.getId() {
            if !next.isBuiltin() {
                do {
                    try self.implementation.requireVersionNotBelowBuiltin(next.getVersionName())
                } catch {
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
                // setAppId writes the app ID under nextBundleLock (held here), so the Website Live provenance check and
                // the staging see the same app ID, and the bundle must still be the queued one.
                didApplyPendingBundle = self.stageBundleForReload {
                    self.implementation.stageQueuedBundle(id: next.getId(), appId: self.implementation.appId) {
                        self.implementation.stagePendingReload(bundle: next)
                    }
                }
            }
            if didApplyPendingBundle {
                self.activeBundleGeneration &+= 1
            }
            let stagedActiveGeneration = self.activeBundleGeneration
            let stagedQueueGeneration = self.queuedBundleGeneration
            self.nextBundleLock.unlock()
            if didApplyPendingBundle && self.reloadCurrentBundle() {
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
                _ = self.implementation.setNextBundle(next: Optional<String>.none)
                self.nextBundleLock.unlock()
                if next.isBuiltin() {
                    self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: false)
                } else {
                    self.implementation.finalizePendingReload(bundle: next, previousBundleName: previousBundleName)
                }
                self.showPreviewSessionNoticeIfNeeded()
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
            self.restoreResetStateKeepingAppQueue(previousState, appChangedQueue: self.queuedBundleGeneration != stagedQueueGeneration)
            self.restoreUndispatchedReadyGuard()
            self.nextBundleLock.unlock()
            self.restoreLiveBundleStateAfterFailedReload()
            logger.error("Reload failed after applying pending bundle: \(next.toString())")
            call.reject("Reload failed after applying pending bundle")
            return
        }
        self.nextBundleLock.unlock()

        if self.reloadCurrentBundle() {
            self.showPreviewSessionNoticeIfNeeded()
            call.resolve()
        } else {
            logger.error("Reload failed")
            call.reject("Reload failed")
        }
    }

    /// `websiteAppId`: app ID whose website live check allowed `next`; nil for classic updates. A website queue is
    /// bound to it, so it never installs after `setAppId` moved to another app.
    private func queueBundleForNextBackgroundInstall(_ next: BundleInfo, websiteAppId: String? = nil) -> QueueNextBundleResult {
        self.nextBundleLock.lock()
        let currentBundle = self.implementation.getCurrentBundle()
        if currentBundle.getId() == next.getId() {
            self.nextBundleLock.unlock()
            self.logger.info("Downloaded bundle \(next.getId()) is already active; skipping next queue.")
            return .alreadyActive
        }
        // setBundleError takes nextBundleLock, so this status check is ordered with manual error marks.
        if self.implementation.getBundleInfo(id: next.getId()).isErrorStatus() {
            self.nextBundleLock.unlock()
            self.logger.error("Downloaded bundle \(next.getId()) was marked as error; not queuing it.")
            return .rejectedError
        }
        let didSetNext = websiteAppId.map { self.implementation.setWebsiteNextBundle(next: next.getId(), appId: $0) }
            ?? self.implementation.setNextBundle(next: next.getId())
        if didSetNext {
            self.queuedBundleGeneration &+= 1
        }
        self.nextBundleLock.unlock()
        guard didSetNext else {
            self.logger.error("Failed to queue downloaded bundle as next: \(next.toString())")
            return .failed
        }
        return .queued
    }

    /// Queues the builtin bundle under nextBundleLock and records it in queuedBundleGeneration, so a failed
    /// reload that rolls back concurrently keeps this queue instead of restoring its older snapshot.
    private func queueBuiltinBundleAsNext() -> Bool {
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        let didSetNext = self.implementation.setNextBundle(next: BundleInfo.ID_BUILTIN)
        if didSetNext {
            self.queuedBundleGeneration &+= 1
        }
        return didSetNext
    }

    /// Rolls back a failed activation. When the app queued a bundle with next() during the reload, keeps that
    /// queue instead of restoring the snapshot's. Call with nextBundleLock held.
    private func restoreResetStateKeepingAppQueue(_ previousState: CapgoUpdater.ResetState, appChangedQueue: Bool) {
        guard appChangedQueue else {
            self.implementation.restoreResetState(previousState)
            return
        }
        // The app's queue keeps its own Website Live provenance (none for next()).
        let appQueue = self.implementation.captureResetState()
        self.implementation.restoreResetState(CapgoUpdater.ResetState(
            currentBundlePath: previousState.currentBundlePath,
            fallbackBundleId: previousState.fallbackBundleId,
            nextBundleId: appQueue.nextBundleId,
            nextWebsiteAppId: appQueue.nextWebsiteAppId
        ))
    }

    private func applyDownloadedBundleForDirectUpdate(_ next: BundleInfo) -> DirectUpdateResult {
        // Recheck the active bundle and stage under nextBundleLock (like queueBundleForNextBackgroundInstall),
        // so a concurrent JS set() of the same bundle is not staged and reloaded a second time.
        self.nextBundleLock.lock()
        let activeBundle = self.implementation.getCurrentBundle()
        if activeBundle.getId() == next.getId() {
            self.nextBundleLock.unlock()
            logger.info("Downloaded bundle \(next.getId()) is already active; skipping direct update.")
            return .alreadyActive
        }
        // setBundleError takes nextBundleLock, so this status check is ordered with manual error marks.
        if self.implementation.getBundleInfo(id: next.getId()).isErrorStatus() {
            self.nextBundleLock.unlock()
            logger.error("Downloaded bundle \(next.getId()) was marked as error; skipping direct update.")
            return .rejectedError
        }
        let previousState = self.implementation.captureResetState()
        let previousBundleName = activeBundle.getVersionName()
        guard self.stageBundleForReload({ self.implementation.stagePendingReload(bundle: next) }) else {
            self.implementation.restoreResetState(previousState)
            self.nextBundleLock.unlock()
            logger.error("Direct update failed to stage downloaded bundle: \(next.toString())")
            return .failed
        }
        self.activeBundleGeneration &+= 1
        let stagedActiveGeneration = self.activeBundleGeneration
        let stagedQueueGeneration = self.queuedBundleGeneration
        self.nextBundleLock.unlock()

        // The reload hops to the main thread, so it must not run under nextBundleLock.
        let reloaded = self.reloadCurrentBundle()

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
            if !appChangedQueue {
                _ = self.implementation.setNextBundle(next: Optional<String>.none)
            }
            // Publish while holding the lock so a later set() cannot emit its event before this one.
            self.notifyBundleSet(next)
            self.nextBundleLock.unlock()
            self.implementation.finalizePendingReload(bundle: next, previousBundleName: previousBundleName)
            return .applied
        }
        self.restoreResetStateKeepingAppQueue(previousState, appChangedQueue: appChangedQueue)
        self.restoreUndispatchedReadyGuard()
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
        self.nextBundleLock.lock()
        let didSetNext = self.implementation.setNextBundle(next: id)
        if didSetNext {
            self.queuedBundleGeneration &+= 1
        }
        self.nextBundleLock.unlock()
        if !didSetNext {
            logger.error("Set next version failed. id \(id) does not exist.")
            call.reject("Set next version failed. id \(id) does not exist.")
        } else {
            call.resolve(self.implementation.getBundleInfo(id: id).toJSON())
        }
    }

    @objc func set(_ call: CAPPluginCall) {
        guard let id = call.getString("id") else {
            logger.error("Set called without id")
            call.reject("Set called without id")
            return
        }
        self.nextBundleLock.lock()
        let res = self.stageBundleForReload { implementation.set(id: id) }
        if res {
            self.activeBundleGeneration &+= 1
            // The bundle is now active: it must not stay reported as the pending next bundle.
            self.implementation.clearNextBundleIfCurrent()
        }
        self.nextBundleLock.unlock()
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
        } else if !self.reloadCurrentBundle() {
            call.reject("Reload failed after setting bundle \(id)")
        } else {
            self.notifyBundleSet(self.implementation.getBundleInfo(id: id))
            self.showPreviewSessionNoticeIfNeeded()
            call.resolve()
        }
    }

    private func isPreviewSessionStateActive() -> Bool {
        self.previewSessionEnabled || self.isLeavingPreviewForIncomingLink || self.implementation.previewSession
    }

    /// Runs `body` while holding `previewTransitionLock`. On the main thread it runs without the lock
    /// (callers are expected on worker queues) so the main thread can never block on it.
    @discardableResult
    private func withPreviewTransitionLock<T>(_ body: () -> T) -> T {
        if Thread.isMainThread {
            logger.warn("Preview transition started on the main thread; running without the transition lock")
            return body()
        }
        previewTransitionLock.lock()
        defer { previewTransitionLock.unlock() }
        return body()
    }

    private func shouldBlockAutoUpdateForPreviewSession() -> Bool {
        guard self.isPreviewSessionStateActive() else {
            return false
        }

        logger.info("Preview session is active. Skipping normal auto-update work.")
        return true
    }

    private func clearIncomingPreviewTransition() {
        self.previewTransitionClearWorkItem?.cancel()
        self.previewTransitionClearWorkItem = nil
        self.isLeavingPreviewForIncomingLink = false
        if !self.previewSessionEnabled {
            self.implementation.previewSession = false
        }
    }

    private func scheduleIncomingPreviewTransitionFallbackClear() {
        self.previewTransitionClearWorkItem?.cancel()
        let workItem = DispatchWorkItem { [weak self] in
            self?.clearIncomingPreviewTransition()
        }
        self.previewTransitionClearWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(self.appReadyTimeout), execute: workItem)
    }

    private func preparePreviewFallbackIfNeeded() -> Bool {
        if self.previewSessionEnabled {
            return true
        }

        let current = self.implementation.getCurrentBundle()
        guard self.implementation.setPreviewFallbackBundle(fallback: current.getId()) else {
            logger.error("Could not save current bundle as preview fallback")
            return false
        }

        UserDefaults.standard.removeObject(forKey: self.previewPreviousNextWebsiteAppIdDefaultsKey)
        // The bundle and its Website Live provenance are read together, so a concurrent next() cannot pair them wrongly.
        let queuedNext = self.implementation.getQueuedNextBundle()
        if let previousNext = queuedNext.bundle,
           !previousNext.isDeleted(),
           !previousNext.isErrorStatus() {
            UserDefaults.standard.set(previousNext.getId(), forKey: self.previewPreviousNextBundleDefaultsKey)
            // Keep a Website Live queue bound to its app ID across the preview session.
            if let websiteAppId = queuedNext.websiteAppId {
                UserDefaults.standard.set(websiteAppId, forKey: self.previewPreviousNextWebsiteAppIdDefaultsKey)
            }
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewPreviousNextBundleDefaultsKey)
        }

        let previousDefaultChannel = self.persistedDefaultChannel()
        guard self.persistDefaultChannelPreviewSnapshot(channel: previousDefaultChannel) else {
            logger.error("Could not durably save the default channel preview snapshot")
            return false
        }
        UserDefaults.standard.set(self.implementation.appId, forKey: self.previewPreviousAppIdDefaultsKey)
        if let previousDefaultChannel = previousDefaultChannel {
            UserDefaults.standard.set(previousDefaultChannel, forKey: self.previewPreviousDefaultChannelDefaultsKey)
            UserDefaults.standard.set(true, forKey: self.previewPreviousDefaultChannelWasSetDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewPreviousDefaultChannelDefaultsKey)
            UserDefaults.standard.set(false, forKey: self.previewPreviousDefaultChannelWasSetDefaultsKey)
        }
        UserDefaults.standard.set(self.shakeMenuEnabled, forKey: self.previewPreviousShakeMenuDefaultsKey)
        UserDefaults.standard.set(self.shakeChannelSelectorEnabled, forKey: self.previewPreviousShakeChannelSelectorDefaultsKey)
        logger.info("Preview session started with fallback bundle: \(current.toString())")
        return true
    }

    private func activatePreviewSessionState() {
        self.clearIncomingPreviewTransition()
        self.hidePreviewTransitionLoader(reason: "preview-session-started")
        self.previewSessionEnabled = true
        self.previewSessionAlertPending = true
        self.implementation.previewSession = true
        self.shakeMenuEnabled = true
        self.syncShakeMenuGestureRecognizer()
        UserDefaults.standard.set(true, forKey: self.previewSessionDefaultsKey)
        UserDefaults.standard.set(true, forKey: self.previewSessionAlertPendingDefaultsKey)
        UserDefaults.standard.synchronize()
    }

    @objc func startPreviewSession(_ call: CAPPluginCall) {
        guard self.allowPreview else {
            self.hidePreviewTransitionLoader(reason: "preview-session-not-allowed")
            logger.error("startPreviewSession called without allowPreview")
            call.reject("startPreviewSession not allowed. Set allowPreview to true in your config to enable it.")
            return
        }
        let previewAppId = self.normalizedPreviewAppId(call.getString("appId"))
        let rawPayloadUrl = call.getString("payloadUrl")
        let previewPayloadUrl = self.normalizedPreviewPayloadUrl(rawPayloadUrl)
        if let rawPayloadUrl = rawPayloadUrl, !rawPayloadUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, previewPayloadUrl == nil {
            self.hidePreviewTransitionLoader(reason: "preview-session-invalid-payload")
            logger.error("startPreviewSession called with invalid payloadUrl")
            call.reject("Invalid preview payloadUrl")
            return
        }

        guard self.preparePreviewFallbackIfNeeded() else {
            self.hidePreviewTransitionLoader(reason: "preview-session-fallback-failed")
            call.reject("Could not save current bundle as preview fallback")
            return
        }

        if let previewAppId = previewAppId, !previewAppId.isEmpty {
            self.implementation.appId = previewAppId
            UserDefaults.standard.set(previewAppId, forKey: self.previewAppIdDefaultsKey)
            logger.info("Preview session using appId: \(previewAppId)")
        }

        if let previewPayloadUrl = previewPayloadUrl {
            UserDefaults.standard.set(previewPayloadUrl.absoluteString, forKey: self.previewPayloadUrlDefaultsKey)
            logger.info("Preview session using payload URL")
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewPayloadUrlDefaultsKey)
        }

        if let previewName = self.normalizedPreviewMetadataValue(call.getString("name")) {
            UserDefaults.standard.set(previewName, forKey: self.previewNameDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewNameDefaultsKey)
        }

        if let previewSource = self.normalizedPreviewMetadataValue(call.getString("source")) {
            UserDefaults.standard.set(previewSource, forKey: self.previewSourceDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.previewSourceDefaultsKey)
        }

        self.activatePreviewSessionState()
        call.resolve()
    }

    @objc func listPreviews(_ call: CAPPluginCall) {
        guard self.allowPreview else {
            call.reject("listPreviews not allowed. Set allowPreview to true in your config to enable it.")
            return
        }

        let previews = self.listPreviewInfos()
        var result: [String: Any] = [
            "previews": previews,
            "currentBundle": self.implementation.getCurrentBundle().toJSON()
        ]
        if let currentPreview = previews.first(where: { ($0["isActive"] as? Bool) == true }) {
            result["current"] = currentPreview
        }
        if let liveBundle = self.implementation.getPreviewFallbackBundle() {
            result["liveBundle"] = liveBundle.toJSON()
        }
        call.resolve(result)
    }

    @objc func setPreview(_ call: CAPPluginCall) {
        guard self.allowPreview else {
            call.reject("setPreview not allowed. Set allowPreview to true in your config to enable it.")
            return
        }
        guard let id = call.getString("id"), !id.isEmpty else {
            call.reject("setPreview called without id")
            return
        }
        guard let preview = self.storedPreviewInfo(id: id) else {
            call.reject("Preview \(id) is not available locally")
            return
        }

        self.showPreviewTransitionLoader(reason: "set-preview")
        DispatchQueue.global(qos: .userInitiated).async {
            self.withPreviewTransitionLock {
                guard self.preparePreviewFallbackIfNeeded() else {
                    self.hidePreviewTransitionLoader(reason: "set-preview-fallback-failed")
                    call.reject("Could not save current bundle as preview fallback")
                    return
                }

                guard self.implementation.set(id: id) else {
                    self.hidePreviewTransitionLoader(reason: "set-preview-failed")
                    call.reject("Preview \(id) cannot be applied")
                    return
                }

                let bundle = self.implementation.getBundleInfo(id: id)
                self.updateCurrentPreviewSessionMetadata(from: preview)
                self.activatePreviewSessionState()
                _ = self.recordPreviewBundle(bundle)
                guard self.reloadWithoutWaitingForAppReady() else {
                    self.hidePreviewTransitionLoader(reason: "set-preview-reload-failed")
                    call.reject("Reload failed after setting preview \(id)")
                    return
                }

                self.notifyBundleSet(bundle)
                self.showPreviewSessionNoticeIfNeeded()
                call.resolve()
            }
        }
    }

    func previewMenuPreviews() -> [[String: Any]] {
        self.listPreviewInfos()
    }

    func setPreviewFromShakeMenu(id: String) -> Bool {
        self.withPreviewTransitionLock {
            self.setPreviewFromShakeMenuLocked(id: id)
        }
    }

    private func setPreviewFromShakeMenuLocked(id: String) -> Bool {
        guard self.allowPreview, let preview = self.storedPreviewInfo(id: id) else {
            return false
        }

        self.showPreviewTransitionLoader(reason: "set-preview-menu")
        guard self.preparePreviewFallbackIfNeeded() else {
            self.hidePreviewTransitionLoader(reason: "set-preview-menu-fallback-failed")
            return false
        }

        guard self.implementation.set(id: id) else {
            self.hidePreviewTransitionLoader(reason: "set-preview-menu-failed")
            return false
        }

        let bundle = self.implementation.getBundleInfo(id: id)
        self.updateCurrentPreviewSessionMetadata(from: preview)
        self.activatePreviewSessionState()
        _ = self.recordPreviewBundle(bundle)
        guard self.reloadWithoutWaitingForAppReady() else {
            self.hidePreviewTransitionLoader(reason: "set-preview-menu-reload-failed")
            return false
        }

        self.notifyBundleSet(bundle)
        self.showPreviewSessionNoticeIfNeeded()
        return true
    }

    @objc func resetPreview(_ call: CAPPluginCall) {
        guard self.previewSessionEnabled else {
            call.resolve()
            return
        }
        DispatchQueue.global(qos: .userInitiated).async {
            if self.leavePreviewSessionFromShakeMenu() {
                call.resolve()
            } else {
                call.reject("Could not leave preview session")
            }
        }
    }

    @objc func deletePreview(_ call: CAPPluginCall) {
        guard self.allowPreview else {
            call.reject("deletePreview not allowed. Set allowPreview to true in your config to enable it.")
            return
        }
        guard let id = call.getString("id"), !id.isEmpty else {
            call.reject("deletePreview called without id")
            return
        }
        if self.previewSessionEnabled && self.implementation.getCurrentBundleId() == id {
            call.reject("Cannot delete the active preview")
            return
        }

        var sessions = self.previewSessions()
        let removed = sessions.removeValue(forKey: id) != nil
        self.savePreviewSessions(sessions)

        var deleted = false
        let fallbackId = self.implementation.getPreviewFallbackBundle()?.getId()
        let nextId = self.implementation.getNextBundle()?.getId()
        if removed, id != fallbackId, id != nextId, id != BundleInfo.ID_BUILTIN {
            deleted = self.implementation.delete(id: id, removeInfo: false)
        }

        call.resolve(["removed": removed, "deleted": deleted])
    }

    @objc func checkPreviewUpdate(_ call: CAPPluginCall) {
        self.handlePreviewUpdate(call, shouldDownload: false)
    }

    @objc func updatePreview(_ call: CAPPluginCall) {
        self.handlePreviewUpdate(call, shouldDownload: true)
    }

    private func handlePreviewUpdate(_ call: CAPPluginCall, shouldDownload: Bool) {
        guard self.allowPreview else {
            call.reject("Preview updates not allowed. Set allowPreview to true in your config to enable it.")
            return
        }
        guard let id = call.getString("id"), !id.isEmpty else {
            call.reject("Preview update called without id")
            return
        }
        guard let preview = self.storedPreviewInfo(id: id),
              let payloadUrlString = preview["payloadUrl"] as? String,
              let payloadUrl = self.normalizedPreviewPayloadUrl(payloadUrlString) else {
            call.reject("Preview \(id) has no payloadUrl to update from")
            return
        }

        DispatchQueue.global(qos: .userInitiated).async {
            do {
                let payload = try self.fetchPreviewPayload(payloadUrl)
                guard let version = payload.version, !version.isEmpty else {
                    throw self.makePreviewError("Preview payload is missing a version")
                }

                let currentPreviewBundle = self.implementation.getBundleInfo(id: id)
                let upToDate = currentPreviewBundle.getVersionName() == version
                if upToDate || !shouldDownload {
                    call.resolve([
                        "preview": preview,
                        "latestVersion": version,
                        "upToDate": upToDate,
                        "updated": false,
                        "bundle": currentPreviewBundle.toJSON()
                    ])
                    return
                }

                guard payload.url != nil || payload.manifest?.isEmpty == false else {
                    throw self.makePreviewError("Preview payload is missing download information")
                }

                let next = try self.downloadBundle(
                    // Fallback URL is only provided when payload.url is missing; when manifestEntries is present,
                    // downloadBundle routes through downloadManifest and ignores urlString.
                    urlString: payload.url ?? "https://404.capgo.app/no.zip",
                    version: version,
                    sessionKey: payload.sessionKey ?? "",
                    checksum: payload.checksum ?? "",
                    manifestEntries: payload.manifest
                )

                let wasActive = self.previewSessionEnabled && self.implementation.getCurrentBundleId() == id
                if wasActive {
                    guard self.implementation.set(id: next.getId()) else {
                        throw self.makePreviewError("Downloaded preview bundle cannot be applied")
                    }
                }

                let savedPreview = self.recordPreviewBundle(next, replacing: id)
                if wasActive {
                    guard self.reloadWithoutWaitingForAppReady() else {
                        throw self.makePreviewError("Reload failed after updating preview")
                    }
                    self.notifyBundleSet(next)
                    self.showPreviewSessionNoticeIfNeeded()
                }

                call.resolve([
                    "preview": savedPreview,
                    "latestVersion": version,
                    "upToDate": false,
                    "updated": true,
                    "bundle": next.toJSON()
                ])
            } catch {
                self.logger.error("Could not update preview: \(error.localizedDescription)")
                call.reject("Could not update preview: \(error.localizedDescription)")
            }
        }
    }

    func leavePreviewSessionFromShakeMenu() -> Bool {
        self.showPreviewTransitionLoader(reason: "leave-preview-session")
        let didReset = self.resetToPreviewFallbackBundle()
        guard didReset else {
            self.hidePreviewTransitionLoader(reason: "leave-preview-session-failed")
            return false
        }

        self.endPreviewSession(keepPreviewGuard: true)
        return true
    }

    private func leavePreviewSessionForLaunchURLIfNeeded() {
        guard self.previewSessionEnabled,
              !self.isLeavingPreviewForIncomingLink,
              let launchUrl = ApplicationDelegateProxy.shared.lastURL,
              self.isPreviewDeepLink(launchUrl) else {
            return
        }

        self.isLeavingPreviewForIncomingLink = true
        self.showPreviewTransitionLoader(reason: "preview-launch-deeplink")
        logger.info("Preview deeplink launch detected while preview session is active; restoring fallback before initial load")
        if !self.leavePreviewSessionWithoutReload() {
            logger.error("Could not leave preview session before initial preview deeplink routing")
            self.isLeavingPreviewForIncomingLink = false
            self.hidePreviewTransitionLoader(reason: "preview-launch-deeplink-failed")
        }
    }

    private func leavePreviewSessionWithoutReload(keepPreviewGuard: Bool = false) -> Bool {
        // Launch-time routing: the startup version floor runs afterwards and reports a below-native fallback.
        guard let previewFallbackBundle = self.resolvePreviewFallbackBundle(
            reason: "preview deeplink launch",
            enforceVersionFloor: false
        ) else {
            return false
        }
        guard self.implementation.stagePreviewFallbackReload(bundle: previewFallbackBundle) else {
            logger.error("Could not stage preview fallback bundle")
            return false
        }

        self.endPreviewSession(keepPreviewGuard: keepPreviewGuard)
        return true
    }

    private func leavePreviewSessionForIncomingPreviewLink() -> Bool {
        self.showPreviewTransitionLoader(reason: "incoming-preview-deeplink")
        guard let previewFallbackBundle = self.resolvePreviewFallbackBundle(reason: "incoming preview deeplink") else {
            self.clearIncomingPreviewTransition()
            self.hidePreviewTransitionLoader(reason: "incoming-preview-deeplink-failed")
            return false
        }

        let previousState = self.implementation.captureResetState()
        guard self.implementation.stagePreviewFallbackReload(bundle: previewFallbackBundle) else {
            logger.error("Could not stage preview fallback bundle")
            self.clearIncomingPreviewTransition()
            self.hidePreviewTransitionLoader(reason: "incoming-preview-deeplink-failed")
            return false
        }

        let didReload = self.reloadWithoutWaitingForAppReady()
        if didReload {
            self.endPreviewSession(keepPreviewGuard: true)
            self.scheduleIncomingPreviewTransitionFallbackClear()
        } else {
            self.implementation.restoreResetState(previousState)
            self.restoreLiveBundleStateAfterFailedReload()
            self.clearIncomingPreviewTransition()
            self.hidePreviewTransitionLoader(reason: "incoming-preview-deeplink-reload-failed")
        }
        return didReload
    }

    func reloadPreviewSessionFromShakeMenu() -> Bool {
        self.showPreviewTransitionLoader(reason: "reload-preview-session")
        let didReload: Bool
        if let payloadUrl = self.storedPreviewPayloadUrl() {
            didReload = self.refreshPreviewSessionFromPayloadUrl(payloadUrl)
        } else {
            didReload = self.reloadWithoutWaitingForAppReady()
        }

        if !didReload {
            self.hidePreviewTransitionLoader(reason: "reload-preview-session-failed")
        }
        return didReload
    }

    func hasActivePreviewSession() -> Bool {
        self.previewSessionEnabled
    }

    func resetToPreviewFallbackBundle() -> Bool {
        guard self.canPerformResetTransition() else { return false }
        guard let fallback = self.resolvePreviewFallbackBundle(reason: "leave preview") else {
            return false
        }

        let previousState = self.implementation.captureResetState()
        let previousBundleName = self.implementation.getCurrentBundle().getVersionName()
        logger.info("Resetting to preview fallback bundle: \(fallback.toString())")
        if self.implementation.stagePreviewFallbackReload(bundle: fallback) && self.reloadWithoutWaitingForAppReady() {
            self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: false)
            self.notifyBundleSet(fallback)
            return true
        }
        self.implementation.restoreResetState(previousState)
        self.restoreLiveBundleStateAfterFailedReload()
        return false
    }

    private func resolvePreviewFallbackBundle(reason: String, enforceVersionFloor: Bool = true) -> BundleInfo? {
        let fallback = self.implementation.getPreviewFallbackBundle()
        let usable = fallback.map { !$0.isErrorStatus() && self.implementation.canSet(bundle: $0) } ?? false
        // A native upgrade during preview can leave the fallback below the version floor; never reactivate it.
        if let fallback, usable, !enforceVersionFloor || self.fallbackMeetsVersionFloor(fallback) {
            return fallback
        }

        if let fallback {
            if fallback.isErrorStatus() {
                logger.warn("Preview fallback bundle is in error state for \(reason). Falling back to builtin bundle.")
            } else if usable {
                logger.warn("Preview fallback bundle is below the native version for \(reason). Falling back to builtin bundle.")
            } else {
                logger.warn("Preview fallback bundle is not installable for \(reason). Falling back to builtin bundle.")
            }
        } else {
            logger.warn("No preview fallback bundle available for \(reason). Falling back to builtin bundle.")
        }

        let builtin = self.implementation.getBundleInfo(id: BundleInfo.ID_BUILTIN)
        if !builtin.isErrorStatus(), self.implementation.canSet(bundle: builtin) {
            return builtin
        }

        logger.error("Builtin bundle is not available to leave preview for \(reason)")
        return nil
    }

    func fallbackMeetsVersionFloor(_ fallback: BundleInfo) -> Bool {
        if fallback.isBuiltin() {
            return true
        }
        return (try? self.implementation.requireVersionNotBelowBuiltin(fallback.getVersionName())) != nil
    }

    private func endPreviewSession(keepPreviewGuard: Bool = false) {
        let previousShakeMenuEnabled = UserDefaults.standard.object(forKey: self.previewPreviousShakeMenuDefaultsKey) as? Bool
            ?? self.getBooleanConfig("shakeMenu", defaultValue: false)
        let previousShakeChannelSelectorEnabled = UserDefaults.standard.object(forKey: self.previewPreviousShakeChannelSelectorDefaultsKey) as? Bool
            ?? self.getBooleanConfig("allowShakeChannelSelector", defaultValue: false)
        self.restorePreviewPreviousNextBundle()
        self.restorePreviewPreviousAppId()
        if !self.restorePreviewPreviousDefaultChannel() {
            logger.warn("Default channel preview restore will retry on next launch")
        }

        self.previewSessionEnabled = false
        self.previewSessionAlertPending = false
        if keepPreviewGuard {
            self.implementation.previewSession = true
        } else {
            self.clearIncomingPreviewTransition()
        }
        self.shakeMenuEnabled = previousShakeMenuEnabled
        self.shakeChannelSelectorEnabled = previousShakeChannelSelectorEnabled
        self.syncShakeMenuGestureRecognizer()
        _ = self.implementation.setPreviewFallbackBundle(fallback: nil)
        self.clearPreviewSessionPreferences()
        logger.info("Preview session ended")
    }

    private func clearPreviewSessionBecauseDisabled() {
        logger.info("Preview session disabled by config; restoring preview fallback")
        if let bundleToRestore = self.resolvePreviewFallbackBundle(reason: "preview disabled") {
            _ = self.implementation.stagePreviewFallbackReload(bundle: bundleToRestore)
        } else {
            logger.warn("Could not restore preview fallback while disabling preview")
        }

        self.restorePreviewPreviousNextBundle()
        self.restorePreviewPreviousAppId()
        if !self.restorePreviewPreviousDefaultChannel() {
            logger.warn("Default channel preview restore will retry on next launch")
        }
        self.previewSessionEnabled = false
        self.previewSessionAlertPending = false
        self.isLeavingPreviewForIncomingLink = false
        self.implementation.previewSession = false
        self.hidePreviewTransitionLoader(reason: "preview-session-disabled")
        self.shakeMenuEnabled = self.getBooleanConfig("shakeMenu", defaultValue: false)
        self.shakeChannelSelectorEnabled = self.getBooleanConfig("allowShakeChannelSelector", defaultValue: false)
        self.shakeMenuGesture = Self.normalizedShakeMenuGesture(self.getStringConfig("shakeMenuGesture", defaultValue: Self.shakeMenuGestureShake))
        self.syncShakeMenuGestureRecognizer()
        self.clearPreviewSessionPreferences()
    }

    private func getBooleanConfig(_ key: String, defaultValue: Bool) -> Bool {
        guard self.bridge != nil else {
            return defaultValue
        }
        return getConfig().getBoolean(key, defaultValue)
    }

    private func getStringConfig(_ key: String, defaultValue: String) -> String {
        guard self.bridge != nil else {
            return defaultValue
        }
        return getConfig().getString(key, defaultValue) ?? defaultValue
    }

    private func clearPreviewSessionPreferences() {
        let keepDefaultChannelSnapshotFallback = self.hasPendingDefaultChannelPreviewSnapshot()
        _ = self.implementation.setPreviewFallbackBundle(fallback: nil)
        UserDefaults.standard.removeObject(forKey: self.previewSessionDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewPreviousShakeMenuDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewPreviousShakeChannelSelectorDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewPreviousNextBundleDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewPreviousNextWebsiteAppIdDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewPreviousAppIdDefaultsKey)
        if !keepDefaultChannelSnapshotFallback {
            UserDefaults.standard.removeObject(forKey: self.previewPreviousDefaultChannelDefaultsKey)
            UserDefaults.standard.removeObject(forKey: self.previewPreviousDefaultChannelWasSetDefaultsKey)
        }
        UserDefaults.standard.removeObject(forKey: self.previewAppIdDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewPayloadUrlDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewNameDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewSourceDefaultsKey)
        UserDefaults.standard.removeObject(forKey: self.previewSessionAlertPendingDefaultsKey)
        UserDefaults.standard.synchronize()
    }

    private func restorePreviewPreviousAppId() {
        guard let previousAppId = UserDefaults.standard.string(forKey: self.previewPreviousAppIdDefaultsKey),
              !previousAppId.isEmpty else {
            return
        }
        self.implementation.appId = previousAppId
        logger.info("Restored appId after preview: \(previousAppId)")
    }

    private func restorePreviewPreviousDefaultChannel() -> Bool {
        guard !defaultChannelCleanupMustRetry else {
            logger.warn("Skipping default channel preview restore until cleanup retries")
            return false
        }
        guard let stateFile = self.defaultChannelStateFile(),
              let previewSnapshotFile = self.defaultChannelPreviewSnapshotFile() else {
            return false
        }

        let previousDefaultChannel: String?
        switch self.defaultChannelPreviewSnapshot(file: previewSnapshotFile) {
        case .invalidated:
            return true
        case let .snapshot(channel):
            previousDefaultChannel = channel
        case .missing:
            let hadPreviousDefaultChannel = UserDefaults.standard.object(
                forKey: self.previewPreviousDefaultChannelWasSetDefaultsKey
            ) as? Bool ?? false
            previousDefaultChannel = hadPreviousDefaultChannel
                ? UserDefaults.standard.string(forKey: self.previewPreviousDefaultChannelDefaultsKey)
                : nil
            do {
                try self.persistDefaultChannelPreviewSnapshot(
                    channel: previousDefaultChannel,
                    file: previewSnapshotFile
                )
            } catch {
                logger.warn("Cannot migrate default channel preview snapshot: \(error.localizedDescription)")
                return false
            }
        case .unreadable:
            logger.warn("Cannot restore default channel from an unreadable preview snapshot")
            return false
        }

        return self.persistRestoredDefaultChannelFromPreview(
            channel: previousDefaultChannel,
            stateFile: stateFile,
            previewSnapshotFile: previewSnapshotFile
        )
    }

    private func applyRestoredDefaultChannelFromPreview(_ channel: String?) {
        let configDefaultChannel = self.getStringConfig("defaultChannel", defaultValue: "")
        if let channel = channel {
            UserDefaults.standard.set(channel, forKey: self.defaultChannelDefaultsKey)
            self.implementation.defaultChannel = channel
            logger.info("Restored defaultChannel after preview")
        } else {
            UserDefaults.standard.removeObject(forKey: self.defaultChannelDefaultsKey)
            UserDefaults.standard.removeObject(forKey: self.defaultChannelFromSetChannelDefaultsKey)
            self.implementation.defaultChannel = configDefaultChannel
            logger.info("Restored defaultChannel after preview to config value")
        }
    }

    private func persistRestoredDefaultChannelFromPreview(
        channel: String?,
        stateFile: URL,
        previewSnapshotFile: URL
    ) -> Bool {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        let didPersist: Bool
        do {
            try self.persistDefaultChannelStateWithoutLock(channel: channel, file: stateFile)
            try self.persistDefaultChannelPreviewSnapshotWithoutLock(
                channel: nil,
                isValid: false,
                file: previewSnapshotFile
            )
            didPersist = true
        } catch {
            let persistedState = self.defaultChannelStateWithoutLock(file: stateFile)
            let persistedSnapshot = self.defaultChannelPreviewSnapshotWithoutLock(file: previewSnapshotFile)
            if persistedState.exists,
               persistedState.isReadable,
               persistedState.channel == channel,
               persistedSnapshot == .invalidated {
                logger.warn("Default channel preview restore committed before metadata update failed")
                didPersist = true
            } else {
                logger.warn("Cannot durably restore default channel after preview: \(error.localizedDescription)")
                didPersist = false
            }
        }
        self.applyRestoredDefaultChannelFromPreview(channel)
        return didPersist
    }

    private func normalizedPreviewAppId(_ rawAppId: String?) -> String? {
        guard let rawAppId else {
            return nil
        }

        let appId = rawAppId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !appId.isEmpty else {
            return nil
        }

        let lowercasedAppId = appId.lowercased()
        if lowercasedAppId == "undefined" || lowercasedAppId == "null" {
            return nil
        }

        return appId
    }

    private func normalizedPreviewPayloadUrl(_ rawPayloadUrl: String?) -> URL? {
        guard let rawPayloadUrl else {
            return nil
        }

        let payloadUrl = rawPayloadUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !payloadUrl.isEmpty,
              let url = URL(string: payloadUrl),
              url.scheme == "https" || url.scheme == "http" else {
            return nil
        }

        return url
    }

    private func storedPreviewPayloadUrl() -> URL? {
        normalizedPreviewPayloadUrl(UserDefaults.standard.string(forKey: self.previewPayloadUrlDefaultsKey))
    }

    private func previewPath(from url: URL) -> String {
        if url.scheme == self.previewDeepLinkScheme {
            var components: [String] = []
            if let host = url.host, !host.isEmpty {
                components.append(host)
            }
            components.append(contentsOf: url.path.split(separator: self.previewPathSeparator).map(String.init))
            return self.normalizedPreviewPath(components)
        }

        return url.path
    }

    private func normalizedPreviewPath(_ components: [String]) -> String {
        let separator = String(self.previewPathSeparator)
        return separator + components.filter { !$0.isEmpty }.joined(separator: separator)
    }

    private func previewDeepLinkPath(_ leafComponent: String) -> String {
        self.normalizedPreviewPath([self.previewDeepLinkRootComponent, leafComponent])
    }

    private func isPreviewDeepLink(_ url: URL) -> Bool {
        let path = self.previewPath(from: url)
        return path == self.previewDeepLinkPath(self.previewDeepLinkChannelComponent) ||
            path == self.previewDeepLinkPath(self.previewDeepLinkBundleComponent)
    }

    @objc private func handleOpenURLForPreviewSession(notification: NSNotification) {
        let rawUrl = (notification.object as? [String: Any])?["url"]
        let url = rawUrl as? URL ?? (rawUrl as? NSURL).map { $0 as URL }
        guard self.previewSessionEnabled,
              !self.isLeavingPreviewForIncomingLink,
              let url,
              self.isPreviewDeepLink(url) else {
            return
        }

        self.isLeavingPreviewForIncomingLink = true
        self.showPreviewTransitionLoader(reason: "incoming-preview-deeplink")
        logger.info("Preview deeplink received while preview session is active; restoring fallback before routing")
        DispatchQueue.global(qos: .userInitiated).async {
            let didLeave = self.leavePreviewSessionForIncomingPreviewLink()
            if !didLeave {
                self.logger.error("Could not leave preview session before routing incoming preview deeplink")
                self.isLeavingPreviewForIncomingLink = false
                self.hidePreviewTransitionLoader(reason: "incoming-preview-deeplink-failed")
            }
        }
    }

    private func fetchPreviewPayload(_ payloadUrl: URL) throws -> PreviewPayload {
        var request = URLRequest(url: payloadUrl)
        request.setValue("application/json", forHTTPHeaderField: "Accept")

        let semaphore = DispatchSemaphore(value: 0)
        var responseData: Data?
        var response: URLResponse?
        var responseError: Error?

        self.implementation.startRawDataTask(request) { data, urlResponse, error in
            responseData = data
            response = urlResponse
            responseError = error
            semaphore.signal()
        }

        if semaphore.wait(timeout: .now() + 60) == .timedOut {
            throw makePreviewError("Preview payload request timed out")
        }

        if let responseError = responseError {
            throw responseError
        }

        let data = responseData ?? Data()
        if let httpResponse = response as? HTTPURLResponse, !(200...299).contains(httpResponse.statusCode) {
            if let payload = try? JSONDecoder().decode(PreviewPayload.self, from: data) {
                throw makePreviewError(payload.message ?? payload.error ?? "Preview payload request failed with HTTP \(httpResponse.statusCode)")
            }
            let message = String(data: data, encoding: .utf8) ?? "Preview payload request failed with HTTP \(httpResponse.statusCode)"
            throw makePreviewError(message)
        }

        return try JSONDecoder().decode(PreviewPayload.self, from: data)
    }

    private func refreshPreviewSessionFromPayloadUrl(_ payloadUrl: URL) -> Bool {
        do {
            let payload = try self.fetchPreviewPayload(payloadUrl)
            guard let version = payload.version, !version.isEmpty else {
                throw makePreviewError("Preview payload is missing a version")
            }
            guard payload.url != nil || payload.manifest?.isEmpty == false else {
                throw makePreviewError("Preview payload is missing download information")
            }

            let current = self.implementation.getCurrentBundle()
            if current.getVersionName() == version {
                self.logger.info("Preview payload unchanged, reloading current bundle")
                return self.reloadWithoutWaitingForAppReady()
            }

            let next = try self.downloadBundle(
                // Fallback URL is only provided when payload.url is missing; when manifestEntries is present,
                // downloadBundle routes through downloadManifest and ignores urlString.
                urlString: payload.url ?? "https://404.capgo.app/no.zip",
                version: version,
                sessionKey: payload.sessionKey ?? "",
                checksum: payload.checksum ?? "",
                manifestEntries: payload.manifest
            )

            guard self.implementation.set(id: next.getId()) else {
                throw makePreviewError("Downloaded preview bundle cannot be applied")
            }

            _ = self.recordPreviewBundle(next, replacing: current.getId())
            self.notifyBundleSet(next)
            return self.reloadWithoutWaitingForAppReady()
        } catch {
            self.logger.error("Could not refresh preview session: \(error.localizedDescription)")
            return false
        }
    }

    private func clearPreviewSessionForNativeBuildChange() {
        guard self.previewSessionEnabled || self.implementation.getPreviewFallbackBundle() != nil || !self.previewSessions().isEmpty else {
            return
        }
        logger.info("Native build changed; clearing preview session state")
        self.previewSessionEnabled = false
        self.previewSessionAlertPending = false
        self.isLeavingPreviewForIncomingLink = false
        self.implementation.previewSession = false
        self.shakeMenuEnabled = self.getBooleanConfig("shakeMenu", defaultValue: false)
        self.shakeChannelSelectorEnabled = self.getBooleanConfig("allowShakeChannelSelector", defaultValue: false)
        self.shakeMenuGesture = Self.normalizedShakeMenuGesture(self.getStringConfig("shakeMenuGesture", defaultValue: Self.shakeMenuGestureShake))
        self.syncShakeMenuGestureRecognizer()
        self.restorePreviewPreviousAppId()
        if !self.restorePreviewPreviousDefaultChannel() {
            logger.warn("Default channel preview restore will retry on next launch")
        }
        _ = self.implementation.setPreviewFallbackBundle(fallback: nil)
        _ = self.implementation.setNextBundle(next: Optional<String>.none)
        self.clearPreviewSessionPreferences()
        UserDefaults.standard.removeObject(forKey: self.previewSessionsDefaultsKey)
        UserDefaults.standard.synchronize()
    }

    private func restorePreviewPreviousNextBundle() {
        guard let previousNextBundleId = UserDefaults.standard.string(forKey: self.previewPreviousNextBundleDefaultsKey),
              !previousNextBundleId.isEmpty else {
            _ = self.implementation.setNextBundle(next: Optional<String>.none)
            return
        }
        let restored: Bool
        if let websiteAppId = UserDefaults.standard.string(forKey: self.previewPreviousNextWebsiteAppIdDefaultsKey) {
            restored = self.implementation.setWebsiteNextBundle(next: previousNextBundleId, appId: websiteAppId)
        } else {
            restored = self.implementation.setNextBundle(next: previousNextBundleId)
        }
        if !restored {
            logger.warn("Could not restore pre-preview next bundle: \(previousNextBundleId)")
            _ = self.implementation.setNextBundle(next: Optional<String>.none)
        }
    }

    private func showPreviewSessionNoticeIfNeeded() {
        guard self.previewSessionEnabled && self.previewSessionAlertPending else {
            return
        }
        self.previewSessionAlertPending = false
        UserDefaults.standard.set(false, forKey: self.previewSessionAlertPendingDefaultsKey)
        UserDefaults.standard.synchronize()

        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(600)) {
            guard self.previewSessionEnabled else {
                return
            }
            if let topVC = UIApplication.topViewController(self.bridge?.viewController),
               topVC.isKind(of: UIAlertController.self) {
                self.previewSessionAlertPending = true
                UserDefaults.standard.set(true, forKey: self.previewSessionAlertPendingDefaultsKey)
                UserDefaults.standard.synchronize()
                return
            }

            let alert = UIAlertController(
                title: "Preview started",
                message: self.shakeMenuGesture == Self.shakeMenuGestureThreeFingerPinch ? "Three-finger pinch to open menu." : "Shake to open menu.",
                preferredStyle: .alert
            )
            alert.addAction(UIAlertAction(title: "Got it", style: .default))
            if let topVC = UIApplication.topViewController(self.bridge?.viewController) {
                topVC.present(alert, animated: true)
            } else {
                self.previewSessionAlertPending = true
                UserDefaults.standard.set(true, forKey: self.previewSessionAlertPendingDefaultsKey)
                UserDefaults.standard.synchronize()
            }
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
        let appId = self.normalizedPreviewAppId(call.getString("appId"))
        if appId != nil && !self.allowPreview {
            logger.error("getLatest preview override called without allowPreview")
            call.reject("getLatest preview override not allowed. Set allowPreview to true in your config to enable it.")
            return
        }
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
        guard let manifest = manifestEntries(from: call.getArray("manifest")) else {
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
        guard let manifest = manifestEntries(from: call.getArray("manifest")) else {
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
        // Website mode checks websiteLiveUrl, so the classic updateUrl is not required.
        guard self.websiteMode || (!self.updateUrl.isEmpty && URL(string: self.updateUrl) != nil) else {
            logger.error("Error no url or wrong format")
            return "unavailable"
        }
        // The TS contract only knows queued / already_running / unavailable.
        if self.shouldBlockAutoUpdateForPreviewSession() {
            return "unavailable"
        }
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
        self.saveCallForAsyncHandling(call)
        DispatchQueue.global(qos: .utility).async {
            let configDefaultChannel = self.getConfig().getString("defaultChannel", "")!
            let res = self.implementation.unsetChannel(
                defaultChannelKey: self.defaultChannelDefaultsKey,
                defaultChannelFromSetChannelKey: self.defaultChannelFromSetChannelDefaultsKey,
                configDefaultChannel: configDefaultChannel,
                allowSetDefaultChannel: self.allowSetDefaultChannel
            )
            if res.error != "" {
                let message = res.message.isEmpty ? res.error : res.message
                self.rejectCall(call, message: message, code: "UNSETCHANNEL_FAILED", data: [
                    "message": message,
                    "error": res.error
                ])
            } else {
                guard self.persistDefaultChannelStateFromDefaults() else {
                    self.rejectCall(call, message: "Channel override removed but local persistence failed", code: "UNSETCHANNEL_PERSISTENCE_FAILED")
                    return
                }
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
        self.saveCallForAsyncHandling(call)
        DispatchQueue.global(qos: .utility).async {
            let configDefaultChannel = self.getConfig().getString("defaultChannel", "")!
            let res = self.implementation.setChannel(
                channel: channel,
                defaultChannelKey: self.defaultChannelDefaultsKey,
                defaultChannelFromSetChannelKey: self.defaultChannelFromSetChannelDefaultsKey,
                allowSetDefaultChannel: self.allowSetDefaultChannel,
                configDefaultChannel: configDefaultChannel
            )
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
                guard self.persistDefaultChannelStateFromDefaults() else {
                    self.rejectCall(call, message: "Channel changed but local persistence failed", code: "SETCHANNEL_PERSISTENCE_FAILED")
                    return
                }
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

    func performReset(toLastSuccessful: Bool, usePendingBundle: Bool, isInternal: Bool) -> Bool {
        guard self.canPerformResetTransition() else { return false }

        let fallback: BundleInfo = self.implementation.getFallbackBundle()
        if usePendingBundle {
            // A Website Live bundle queued for another app ID (setAppId changed it since) must not activate.
            self.implementation.discardForeignWebsiteNextBundle(appId: self.implementation.appId)
        }
        let pending: BundleInfo? = self.implementation.getNextBundle()
        let previousState = self.implementation.captureResetState()
        let previousBundleName = self.implementation.getCurrentBundle().getVersionName()

        if usePendingBundle {
            guard let pending = pending, !pending.isErrorStatus() else {
                logger.error("No pending bundle available to reset to")
                return false
            }
            guard self.implementation.canSet(bundle: pending) else {
                logger.error("Pending bundle is not installable")
                return false
            }
            // setAppId writes the app ID under nextBundleLock: the Website Live provenance check and the staging see
            // the same app ID, and the pending bundle must still be the queued one.
            self.nextBundleLock.lock()
            var stillQueued = false
            let didApplyPendingBundle = self.implementation.stageQueuedBundle(id: pending.getId(), appId: self.implementation.appId) {
                stillQueued = true
                self.implementation.prepareResetStateForTransition()
                return pending.isBuiltin() || self.implementation.set(bundle: pending)
            }
            if didApplyPendingBundle {
                self.activeBundleGeneration &+= 1
            }
            self.nextBundleLock.unlock()
            guard stillQueued else {
                logger.error("Pending bundle is no longer queued for this app ID")
                return false
            }
            logger.info("Resetting to pending bundle: \(pending.toString())")
            if didApplyPendingBundle && self.reloadCurrentBundle() {
                self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: isInternal)
                self.notifyBundleSet(pending)
                _ = self.implementation.setNextBundle(next: Optional<String>.none)
                return true
            }
            self.implementation.restoreResetState(previousState)
            self.restoreLiveBundleStateAfterFailedReload()
            return false
        }

        // If developer wants to reset to the last successful bundle, and that bundle is not
        // the built-in bundle, set it as the bundle to use and reload.
        if toLastSuccessful && !fallback.isBuiltin() {
            // Never roll back onto a failed bundle: a reused website bundle can be both the current bundle that
            // just failed readiness and the saved fallback. canSet only checks files, so reject ERROR explicitly.
            // A last successful bundle below the native version floor cannot be activated: use builtin instead.
            if self.implementation.canSet(bundle: fallback) && !fallback.isErrorStatus() && self.fallbackMeetsVersionFloor(fallback) {
                self.implementation.prepareResetStateForTransition()
                logger.info("Resetting to: \(fallback.toString())")
                if self.implementation.set(bundle: fallback) && self.reloadCurrentBundle() {
                    self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: isInternal)
                    self.notifyBundleSet(fallback)
                    return true
                }
                if !isInternal {
                    self.implementation.restoreResetState(previousState)
                    self.restoreLiveBundleStateAfterFailedReload()
                    return false
                }
                logger.warn("Fallback reload failed during internal reset, resetting to builtin instead")
            } else {
                logger.warn("Fallback bundle is not installable or failed, resetting to builtin instead")
            }
        }

        self.implementation.prepareResetStateForTransition()
        logger.info("Resetting to builtin version")
        if self.reloadCurrentBundle() {
            self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: isInternal)
            return true
        }
        if !isInternal {
            self.implementation.restoreResetState(previousState)
            self.restoreLiveBundleStateAfterFailedReload()
        }
        return false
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
        guard !self.implementation.statsUrl.isEmpty, !launchStartReported else {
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
        readyGuardLock.lock()
        defer { readyGuardLock.unlock() }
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

    /// Runs `stage`, which changes the stored current bundle before a reload, after invalidating the readiness
    /// generation: a notifyAppReady from a document loaded before the change (even one that was never stamped) can no
    /// longer mark the staged bundle successful. When staging fails no document was dispatched, so the previous
    /// generation is restored and the live page can still report ready. Same as Android `stageBundleForReload`.
    ///
    /// `readyGuardLock` stays held while `stage` runs, so a notifyAppReady accepted before the invalidation finishes its
    /// setSuccess first, and none is accepted while the stored bundle changes. `stage` must therefore stay short and
    /// never take `readyGuardLock`, wait on the main thread or call `reloadCurrentBundle()` (stage closures only update stored
    /// bundle state; the reload runs after this returns).
    func stageBundleForReload(_ stage: () -> Bool) -> Bool {
        readyGuardLock.lock()
        defer { readyGuardLock.unlock() }
        let previousGeneration = self.readyGeneration
        let previousGuardArmed = self.readyGuardArmed
        let invalidatedGeneration = previousGeneration + 1
        self.readyGeneration = invalidatedGeneration
        self.readyGuardArmed = true
        self.undispatchedReadyGuard = (invalidatedGeneration, previousGeneration, previousGuardArmed)
        let staged = stage()
        if !staged {
            self.restoreUndispatchedReadyGuardLocked()
        }
        return staged
    }

    /// After a staging whose reload never dispatched a document (staging or `reloadCurrentBundle()` failed), puts the previous
    /// readiness generation back so the live page, which keeps running its bundle, can still report ready. A no-op
    /// once a reload armed a newer generation. Same as Android `restoreUndispatchedReadyGuard`.
    func restoreUndispatchedReadyGuard() {
        readyGuardLock.lock()
        defer { readyGuardLock.unlock() }
        self.restoreUndispatchedReadyGuardLocked()
    }

    /// Callers hold `readyGuardLock`.
    private func restoreUndispatchedReadyGuardLocked() {
        guard let pending = self.undispatchedReadyGuard else {
            return
        }
        self.undispatchedReadyGuard = nil
        if self.readyGeneration == pending.invalidated {
            self.readyGeneration = pending.previous
            self.readyGuardArmed = pending.previousArmed
        }
    }

    /// Test hook: whether a notifyAppReady carrying `reportedGeneration` would be accepted now.
    func acceptsReadyGenerationForTesting(_ reportedGeneration: Int?) -> Bool {
        readyGuardLock.lock()
        defer { readyGuardLock.unlock() }
        return CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: self.readyGuardArmed,
            expectedGeneration: self.readyGeneration,
            reportedGeneration: reportedGeneration
        )
    }

    /// Test hook for code running inside a `stageBundleForReload` closure, which already holds `readyGuardLock`
    /// (NSLock is not recursive, so `acceptsReadyGenerationForTesting` would deadlock there).
    func acceptsReadyGenerationWhileStagingForTesting(_ reportedGeneration: Int?) -> Bool {
        CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: self.readyGuardArmed,
            expectedGeneration: self.readyGeneration,
            reportedGeneration: reportedGeneration
        )
    }

    var readyGenerationForTesting: Int {
        readyGuardLock.lock()
        defer { readyGuardLock.unlock() }
        return self.readyGeneration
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

    /// Callers hold `readyGuardLock`.
    private func acceptsReadyCall(_ call: CAPPluginCall) -> Bool {
        let reported = self.readyGuardArmed ? self.reportedReadyGeneration(call) : nil
        return CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: self.readyGuardArmed,
            expectedGeneration: self.readyGeneration,
            reportedGeneration: reported
        )
    }

    @objc func notifyAppReady(_ call: CAPPluginCall) {
        // Acceptance and setSuccess are atomic against staging: the bundle marked ready is the one the
        // accepted document was loaded for. Lock order everywhere: nextBundleLock, then readyGuardLock.
        self.nextBundleLock.lock()
        readyGuardLock.lock()
        if !self.acceptsReadyCall(call) {
            readyGuardLock.unlock()
            self.nextBundleLock.unlock()
            logger.info("Ignoring notifyAppReady from a page that is no longer current")
            call.resolve(["bundle": self.implementation.getCurrentBundle().toJSON()])
            return
        }
        self.semaphoreDown()
        let bundle = self.implementation.getCurrentBundle()
        self.implementation.setSuccess(bundle: bundle, autoDeletePrevious: self.autoDeletePrevious)
        readyGuardLock.unlock()
        self.nextBundleLock.unlock()
        self.reportAppLaunchReady(bundle)
        logger.info("Current bundle loaded successfully. [notifyAppReady was called] \(bundle.toString())")
        self.clearIncomingPreviewTransition()
        self.hidePreviewTransitionLoader(reason: "notify-app-ready")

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
        if self.isPreviewSessionStateActive() {
            return false
        }
        let instanceDescriptor = (self.bridge?.viewController as? CAPBridgeViewController)?.instanceDescriptor()
        if instanceDescriptor?.serverURL != nil {
            logger.warn("AutoUpdate is automatic disabled when serverUrl is set.")
        }
        return self.autoUpdate && (self.websiteMode || self.updateUrl != "") && instanceDescriptor?.serverURL == nil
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
        if self.isPreviewSessionStateActive() {
            logger.info("Preview session is active. We skip the check for notifyAppReady.")
            return
        }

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
            self.markWebsiteVersionFailed(current.getVersionName())
            // Only website pages may be missing from the fallback; classic SPA routes keep their path as before.
            self.rollbackReloadInProgress = current.getVersionName().hasPrefix(WebsiteModeUpdater.versionPrefix)
            _ = self.performReset(toLastSuccessful: true, usePendingBundle: false, isInternal: true)
            self.rollbackReloadInProgress = false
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

    func endBackGroundTask() {
        // Website mode never registers the shared assertion (each attempt owns one): nothing to end then.
        guard self.backgroundTaskID != UIBackgroundTaskIdentifier.invalid else {
            return
        }
        UIApplication.shared.endBackgroundTask(self.backgroundTaskID)
        self.backgroundTaskID = UIBackgroundTaskIdentifier.invalid
    }

    private func notifyBundleSet(_ bundle: BundleInfo) {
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
            self.hidePreviewTransitionLoader(reason: "app-ready")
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

        let script = self.splashscreenBridgeScript(for: action)
        let runInvocation = { [weak self] in
            guard let self = self, requestToken == self.splashscreenInvocationToken else {
                return
            }
            webView.capgo_callAsyncJavaScriptInPage(script, arguments: [:]) { [weak self] (_, error) in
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

    private func createLoaderOverlay(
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

    private func attachLoaderOverlay(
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

    private func showPreviewTransitionLoader(reason: String) {
        self.previewTransitionLoaderRequested = true
        let showLoader = {
            guard self.previewTransitionLoaderRequested else {
                return
            }

            if let container = self.previewTransitionLoaderContainer {
                self.previewTransitionLoaderTimeoutWorkItem?.cancel()
                self.schedulePreviewTransitionLoaderTimeout()
                container.superview?.bringSubviewToFront(container)
                return
            }

            guard let rootView = self.bridge?.viewController?.view else {
                self.logger.warn("Preview transition loader unavailable: root view missing for \(reason)")
                self.previewTransitionLoaderRequested = false
                return
            }

            self.previewTransitionLoaderTimeoutWorkItem?.cancel()
            self.schedulePreviewTransitionLoaderTimeout()

            let indicatorColor: UIColor?
            if #available(iOS 13.0, *) {
                indicatorColor = UIColor.white
            } else {
                indicatorColor = nil
            }
            let overlay = self.createLoaderOverlay(
                backgroundColor: UIColor.black.withAlphaComponent(0.18),
                isUserInteractionEnabled: true,
                indicatorColor: indicatorColor
            )
            self.attachLoaderOverlay(overlay, to: rootView)
            self.previewTransitionLoaderContainer = overlay.container
            self.previewTransitionLoaderView = overlay.indicator
            self.logger.info("Preview transition loader shown: \(reason)")
        }

        if Thread.isMainThread {
            showLoader()
        } else {
            DispatchQueue.main.async {
                showLoader()
            }
        }
    }

    private func hidePreviewTransitionLoader(reason: String) {
        if !self.previewTransitionLoaderRequested &&
            self.previewTransitionLoaderContainer == nil &&
            self.previewTransitionLoaderTimeoutWorkItem == nil {
            return
        }

        let hideLoader = {
            self.previewTransitionLoaderRequested = false
            self.previewTransitionLoaderTimeoutWorkItem?.cancel()
            self.previewTransitionLoaderTimeoutWorkItem = nil
            guard self.previewTransitionLoaderContainer != nil else {
                return
            }
            self.previewTransitionLoaderView?.stopAnimating()
            self.previewTransitionLoaderContainer?.removeFromSuperview()
            self.previewTransitionLoaderView = nil
            self.previewTransitionLoaderContainer = nil
            self.logger.info("Preview transition loader hidden: \(reason)")
        }

        if Thread.isMainThread {
            hideLoader()
        } else {
            DispatchQueue.main.async {
                hideLoader()
            }
        }
    }

    private func schedulePreviewTransitionLoaderTimeout() {
        self.previewTransitionLoaderTimeoutWorkItem?.cancel()
        let workItem = DispatchWorkItem { [weak self] in
            self?.hidePreviewTransitionLoader(reason: "preview-transition-timeout")
        }
        self.previewTransitionLoaderTimeoutWorkItem = workItem
        DispatchQueue.main.asyncAfter(
            deadline: .now() + .milliseconds(Self.previewLoaderTimeoutMs),
            execute: workItem
        )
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

    /// Resolves `autoUpdate` (boolean or string mode) into the auto update and instant apply state.
    /// The `directUpdate` key removed in 9.0.0 is ignored and only logged.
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
            autoUpdateMode = enabled ? Self.autoUpdateModeBackground : Self.autoUpdateModeOff
        }

        if getConfig().getConfigJSON()[Self.removedDirectUpdateConfigKey] != nil {
            logger.error(Self.removedDirectUpdateConfigMessage)
        }

        autoUpdate = Self.isAutoUpdateModeEnabled(autoUpdateMode)
        directUpdateMode = Self.directUpdateModeForAutoUpdateMode(autoUpdateMode)
        directUpdate = Self.isDirectUpdateMode(directUpdateMode)
    }

    static let removedDirectUpdateConfigMessage =
        "The directUpdate config option was removed in 9.0.0 and is ignored. " +
        "Use autoUpdate: \"atInstall\", \"onLaunch\" or \"always\" instead."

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

    func notifyListenersOnMainForTesting(_ eventName: String, data: [String: Any]?, retainUntilConsumed: Bool) {
        self.notifyListenersOnMain(eventName, data: data, retainUntilConsumed: retainUntilConsumed)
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
        self.queueBuiltinBundleAsNext()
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
        self.notifyListenersOnMain("breakingAvailable", data: ["version": version])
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

    /// Emits `updateCheckResult` for an error / kind response and logs it.
    @discardableResult
    private func notifyUpdateCheckResult(
        backendError: String,
        res: AppVersion,
        current: BundleInfo
    ) -> (kind: String, message: String, latestVersionName: String) {
        let responseKind = self.updateResponseKind(kind: res.kind)
        let responseMessage = res.message?.isEmpty == false ? res.message : nil
        let message = responseMessage ?? (backendError.isEmpty ? "server did not provide a message" : backendError)
        let latestVersionName = res.version.isEmpty ? current.getVersionName() : res.version
        self.notifyListenersOnMain("updateCheckResult", data: [
            "kind": responseKind,
            "error": backendError,
            "message": message,
            "statusCode": res.statusCode,
            "version": latestVersionName,
            "bundle": current.toJSON()
        ])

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
        backendError: String,
        res: AppVersion,
        current: BundleInfo,
        plannedDirectUpdate: Bool,
        ownerAttempt: UInt64? = nil
    ) {
        let (responseKind, message, latestVersionName) = self.notifyUpdateCheckResult(
            backendError: backendError,
            res: res,
            current: current
        )
        self.notifyBreakingEventsIfNeeded(response: res, version: res.version)

        let isFailure = responseKind == "failed"
        if isFailure {
            // The check itself failed: nothing was downloaded, so report it apart from download_fail.
            self.implementation.sendStats(
                action: CapacitorUpdaterPlugin.updateCheckErrorAction,
                versionName: current.getVersionName(),
                oldVersionName: "",
                metadata: CapacitorUpdaterPlugin.updateCheckErrorMetadata(error: backendError, statusCode: res.statusCode)
            )
        }
        self.endBackGroundTaskWithNotif(
            msg: message,
            latestVersionName: latestVersionName,
            current: current,
            error: isFailure,
            plannedDirectUpdate: plannedDirectUpdate,
            sendStats: false,
            ownerAttempt: ownerAttempt
        )
    }

    @discardableResult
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
        ownerAttempt: UInt64? = nil,
        endSharedBackgroundTask: Bool = true
    ) -> Bool {
        // Clear download in progress flag - this is called at the end of every download attempt
        // whether it succeeds, fails, or is skipped (e.g., already up to date)
        downloadLock.lock()
        defer { downloadLock.unlock() }
        // Website checks pass their attempt: ownership is checked and the slot cleared under the same lock,
        // so a check that lost the slot can neither clear nor report over the newer attempt.
        if let ownerAttempt, !(downloadInProgress && downloadAttempt == ownerAttempt) {
            return false
        }
        downloadInProgress = false
        downloadActiveVersionName = nil
        downloadStartTime = nil

        self.consumeOnLaunchDirectUpdateAttempt(plannedDirectUpdate: plannedDirectUpdate)

        if error {
            if sendStats {
                self.implementation.sendStats(action: failureAction, versionName: current.getVersionName())
            }
            self.notifyListenersOnMain(failureEvent, data: ["version": latestVersionName])
        }
        if notifyNoNeedUpdate {
            // Retained like updateAvailable/appReady: the check can finish before the JS listener attaches.
            self.notifyListenersOnMain("noNeedUpdate", data: ["bundle": current.toJSON()], retainUntilConsumed: true)
        }
        self.sendReadyToJs(current: current, msg: msg)
        logger.info("endBackGroundTaskWithNotif \(msg) current: \(current.getVersionName()) latestVersionName: \(latestVersionName)")
        if endSharedBackgroundTask {
            self.endBackGroundTask()
        }
        return true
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
                downloadStartTime = nil
                return false // Now it's not stuck anymore, caller can proceed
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
                return false
            }
        }

        return true
    }

    /// Whether the classic attempt `ownerAttempt` still owns the download slot; always true without an owner
    /// (classic-only apps, where no website check can take the slot over).
    private func classicAttemptOwnsSlot(_ ownerAttempt: UInt64?) -> Bool {
        guard let ownerAttempt else {
            return true
        }
        downloadLock.lock()
        defer { downloadLock.unlock() }
        return downloadInProgress && downloadAttempt == ownerAttempt
    }

    /// With `ownerAttempt`, clears the slot only while that attempt still owns it.
    private func clearDownloadInProgressState(ownerAttempt: UInt64? = nil) {
        downloadLock.lock()
        defer { downloadLock.unlock() }
        if let ownerAttempt, downloadAttempt != ownerAttempt {
            return
        }
        downloadInProgress = false
        downloadActiveVersionName = nil
        downloadStartTime = nil
    }

    func runBackgroundDownloadWork(_ work: @escaping () -> Void) {
        // Live update checks/downloads are user-visible work. Using `.background`
        // lets the scheduler starve them for minutes while the app is active.
        DispatchQueue.global(qos: .userInitiated).async(execute: work)
    }

    func beginDownloadBackgroundTask() {
        let registerTask = {
            self.backgroundTaskID = UIApplication.shared.beginBackgroundTask(withName: "Finish Download Tasks") {
                self.endBackGroundTask()
            }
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

    // MARK: - Website mode

    private func configureWebsiteMode() {
        self.configuredStatsUrl = implementation.statsUrl
        self.configuredChannelUrl = implementation.channelUrl
        self.websiteMode = getConfig().getBoolean("websiteMode", false)
        self.websiteAutoNotifyReady = getConfig().getBoolean("websiteAutoNotifyReady", true)
        guard self.websiteMode else {
            return
        }
        let liveUrl = getConfig().getString("websiteLiveUrl", WebsiteModeUpdater.defaultWebsiteLiveUrl)
        let updater = WebsiteModeUpdater(websiteLiveUrl: liveUrl, limitedFetcher: { [weak self] url, bypassCache, maxBytes in
            guard let self else {
                throw WebsiteModeUpdater.WebsiteModeError.failed("Plugin released")
            }
            return try self.websiteFetch(url, bypassCache: bypassCache, maxBytes: maxBytes)
        })
        updater.log = { [weak self] message in self?.logger.info(message) }
        self.websiteModeUpdater = updater
        logger.info("Website mode enabled, live check via: \(updater.websiteLiveUrl)")
        self.applyWebsiteModeTelemetry(capgoMode: updater.isLastKnownModeCapgo(appId: implementation.appId))
    }

    /// A website bundle is the customer's plain website and never calls notifyAppReady(). Observe the
    /// WebView loading state (Capacitor keeps its own navigation delegate) and, when the main frame
    /// finished loading a web-* bundle from the app origin (not the Capacitor error page), run a script
    /// that calls notifyAppReady() once the document shows content. Failed or blank loads never call it,
    /// so the appReadyTimeout rollback still protects users.
    private func installWebsiteAutoReadyObserver() {
        guard self.websiteMode, self.websiteAutoNotifyReady, self.websiteLoadingObservation == nil,
              let webView = self.bridge?.webView else {
            return
        }
        self.websiteLoadingObservation = webView.observe(\.isLoading, options: [.new]) { [weak self] webView, change in
            guard change.newValue == false else {
                return
            }
            DispatchQueue.main.async {
                self?.maybeAutoNotifyWebsiteReady(webView)
            }
        }
    }

    private func maybeAutoNotifyWebsiteReady(_ webView: WKWebView) {
        guard !webView.isLoading else {
            return
        }
        let config = self.bridge?.config
        let appUrl = config?.serverURL
        var errorUrl: URL?
        if let errorPath = config?.errorPath, let appUrl {
            errorUrl = appUrl.appendingPathComponent(errorPath)
        }
        let versionName = self.implementation.getCurrentBundle().getVersionName()
        guard WebsiteModeUpdater.shouldAutoNotifyReady(
            websiteMode: self.websiteMode,
            autoNotifyReady: self.websiteAutoNotifyReady,
            currentVersion: versionName,
            pageUrl: webView.url,
            appUrl: appUrl,
            errorUrl: errorUrl
        ) else {
            return
        }
        logger.info("Website bundle loaded, notifyAppReady will be called automatically: \(versionName)")
        webView.evaluateJavaScript(WebsiteModeUpdater.autoReadyScript, completionHandler: nil)
    }

    /// Stats / channel URL actually used: blank in website mode unless the backend switched the app to full Capgo.
    static func websiteTelemetryUrl(_ configured: String, websiteMode: Bool, capgoMode: Bool) -> String {
        (!websiteMode || capgoMode) ? configured : ""
    }

    /// Runtime setStatsUrl / setChannelUrl keep the website-mode gate and survive a later switch to Capgo mode.
    private func effectiveTelemetryUrl(_ url: String) -> String {
        Self.websiteTelemetryUrl(
            url,
            websiteMode: self.websiteMode,
            capgoMode: self.websiteModeUpdater?.isLastKnownModeCapgo(appId: implementation.appId) ?? false
        )
    }

    /// Website mode never talks to stats or channel endpoints, unless the backend switched the app to full Capgo.
    private func applyWebsiteModeTelemetry(capgoMode: Bool) {
        guard self.websiteMode else {
            return
        }
        implementation.statsUrl = Self.websiteTelemetryUrl(configuredStatsUrl, websiteMode: true, capgoMode: capgoMode)
        implementation.channelUrl = Self.websiteTelemetryUrl(configuredChannelUrl, websiteMode: true, capgoMode: capgoMode)
    }

    private func markWebsiteVersionFailed(_ versionName: String) {
        guard let updater = websiteModeUpdater, WebsiteModeUpdater.isWebsiteVersion(versionName) else {
            return
        }
        logger.info("Website version marked as failed and will be skipped for 24 hours: \(versionName)")
        updater.markFailedVersion(versionName)
    }

    /// Dedicated session: every redirect hop must stay on the requested origin.
    /// The shared updater session and its redirect policy are left untouched.
    /// No URL cache: the live check always reaches the network (the edge may cache it),
    /// and website files are always fetched fresh. Cache headers are set per request in `websiteFetch`.
    private var websiteSessionStorage: URLSession?
    private let websiteSessionLock = NSLock()
    private var websiteSession: URLSession {
        websiteSessionLock.lock()
        defer { websiteSessionLock.unlock() }
        if let session = websiteSessionStorage {
            return session
        }
        let configuration = URLSessionConfiguration.ephemeral
        configuration.urlCache = nil
        configuration.requestCachePolicy = .useProtocolCachePolicy
        configuration.httpCookieAcceptPolicy = .never
        configuration.httpShouldSetCookies = false
        configuration.timeoutIntervalForRequest = implementation.timeout
        let session = URLSession(configuration: configuration, delegate: websiteFetchDelegate, delegateQueue: nil)
        websiteSessionStorage = session
        return session
    }
    private let websiteFetchDelegate = WebsiteFetchDelegate(maxBytes: WebsiteModeUpdater.maxAssetBytes)

    /// Plain GET (no cookies, same-origin redirects only). Website files send no-cache; the live check
    /// sends no cache header so its device independent answer can be served from the edge cache.
    /// `maxBytes` caps this body (e.g. the remaining crawl budget): a larger one fails with `assetTooLarge`.
    private func websiteFetch(_ url: URL, bypassCache: Bool, maxBytes: Int) throws -> WebsiteModeUpdater.FetchResponse {
        // Same rule as every other updater request: with httpsOnly (default) plain http is refused,
        // including a loopback websiteLiveUrl. Redirects stay same-origin, so they keep the https scheme.
        if let schemeError = implementation.checkAllowedScheme(url) {
            throw schemeError
        }
        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        request.timeoutInterval = implementation.timeout
        request.setValue("*/*", forHTTPHeaderField: "Accept")
        if bypassCache {
            request.cachePolicy = .reloadIgnoringLocalCacheData
            request.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
        } else {
            request.cachePolicy = .useProtocolCachePolicy
        }
        let semaphore = DispatchSemaphore(value: 0)
        var responseData: Data?
        var urlResponse: URLResponse?
        var responseError: Error?
        let task = websiteSession.dataTask(with: request)
        websiteFetchDelegate.register(task, maxBytes: maxBytes) { data, response, error in
            responseData = data
            urlResponse = response
            responseError = error
            semaphore.signal()
        }
        task.resume()
        if semaphore.wait(timeout: .now() + implementation.timeout + 5) == .timedOut {
            task.cancel()
            throw WebsiteModeUpdater.WebsiteModeError.failed("Request timed out")
        }
        if let responseError {
            throw responseError
        }
        guard let http = urlResponse as? HTTPURLResponse else {
            throw WebsiteModeUpdater.WebsiteModeError.failed("Missing HTTP response")
        }
        // Files are saved under the requested path, so a redirect must not
        // let another origin supply code for the bundle.
        if let finalUrl = http.url, !WebsiteModeUpdater.isSameOrigin(url, finalUrl) {
            throw WebsiteModeUpdater.WebsiteModeError.failed("Cross-origin redirect to \(finalUrl.host ?? "unknown host")")
        }
        let data = responseData ?? Data()
        if data.count > maxBytes {
            throw WebsiteModeUpdater.WebsiteModeError.assetTooLarge(receivedBytes: data.count)
        }
        return WebsiteModeUpdater.FetchResponse(
            statusCode: http.statusCode,
            data: data,
            contentType: (http.value(forHTTPHeaderField: "Content-Type") ?? "").lowercased(),
            finalUrl: http.url
        )
    }

    enum BackgroundDownloadAdmission {
        case queued
        /// Another auto-update download already owns the in-progress flag.
        case alreadyRunning
        /// Nothing was scheduled (preview session, invalid update URL).
        case unavailable
    }

    @discardableResult
    func websiteBackgroundCheck() -> BackgroundDownloadAdmission {
        if self.shouldBlockAutoUpdateForPreviewSession() {
            return .unavailable
        }
        // Check and claim the in-progress flag atomically so concurrent triggers start one check only.
        downloadLock.lock()
        let stillRunning = downloadStartTime.map { Date().timeIntervalSince($0) <= downloadTimeout } ?? true
        if downloadInProgress && stillRunning {
            downloadLock.unlock()
            logger.info("Website check already in progress, skipping duplicate request")
            return .alreadyRunning
        }
        downloadInProgress = true
        downloadStartTime = Date()
        downloadAttempt &+= 1
        // The splashscreen timeout generation is captured at admission, so a crawl that outlives
        // the timeout stays deferred even if a later lifecycle event resets the timeout flag.
        let check = WebsiteCheck(
            attempt: downloadAttempt,
            timeoutGeneration: self.getSplashscreenTimeoutGeneration(),
            appId: implementation.appId
        )
        downloadLock.unlock()
        self.runBackgroundDownloadWork {
            check.beginBackgroundTask()
            self.runWebsiteCheck(check)
        }
        return .queued
    }

    /// A UIKit background assertion owned by one update attempt, so an attempt that outlived the download timeout
    /// still ends its own assertion (on completion or expiration) when a newer attempt took over the download slot.
    final class AttemptBackgroundTask {
        private let name: String
        private let taskLock = NSLock()
        private var taskID = UIBackgroundTaskIdentifier.invalid

        init(name: String) {
            self.name = name
        }

        func begin() {
            let register = {
                let id = UIApplication.shared.beginBackgroundTask(withName: self.name) { [weak self] in
                    self?.end()
                }
                self.taskLock.lock()
                self.taskID = id
                self.taskLock.unlock()
            }
            if Thread.isMainThread {
                register()
            } else {
                DispatchQueue.main.sync(execute: register)
            }
        }

        /// Idempotent: completion and expiration both call it, the assertion is ended once.
        func end() {
            taskLock.lock()
            let id = taskID
            taskID = .invalid
            taskLock.unlock()
            if id != .invalid {
                UIApplication.shared.endBackgroundTask(id)
            }
        }
    }

    /// One website check attempt. It owns its UIKit background task, so a check that outlived the
    /// download timeout still ends its own assertion when a newer check took over the download slot.
    private final class WebsiteCheck {
        let attempt: UInt64
        let timeoutGeneration: Int
        /// App ID the live check asks about: its throttle state, mode and crawl all belong to it.
        let appId: String
        private let backgroundTask = AttemptBackgroundTask(name: "Website update check")

        init(attempt: UInt64, timeoutGeneration: Int, appId: String) {
            self.attempt = attempt
            self.timeoutGeneration = timeoutGeneration
            self.appId = appId
        }

        func beginBackgroundTask() {
            backgroundTask.begin()
        }

        func endBackgroundTask() {
            backgroundTask.end()
        }
    }

    /// Runs `body` only while `check` owns the download slot, holding the slot lock so ownership cannot
    /// change before the body's effects (telemetry, bundle promotion) are committed.
    private func withWebsiteCheckOwnership(_ check: WebsiteCheck, _ body: () throws -> Void) rethrows -> Bool {
        downloadLock.lock()
        defer { downloadLock.unlock() }
        guard downloadInProgress && downloadAttempt == check.attempt else {
            return false
        }
        try body()
        return true
    }

    /// Hands the download slot from a website check to the classic update flow without releasing it,
    /// so no other check can claim it in between.
    private func handOffWebsiteCheckToClassic(_ check: WebsiteCheck) {
        downloadLock.lock()
        let owns = downloadInProgress && downloadAttempt == check.attempt
        if owns {
            downloadStartTime = Date()
        }
        downloadLock.unlock()
        check.endBackgroundTask()
        guard owns else {
            logger.info("Website check lost the download slot before the classic update check")
            return
        }
        self.classicBackgroundDownload(slotAlreadyClaimed: true, authorizedAppId: check.appId)
    }

    /// True while `check` still owns the in-progress state. A crawl that outlived the download timeout
    /// was replaced by a newer check and must not clear or report over that check's state.
    private func ownsWebsiteCheck(_ check: WebsiteCheck) -> Bool {
        downloadLock.lock()
        defer { downloadLock.unlock() }
        return downloadInProgress && downloadAttempt == check.attempt
    }

    private func endWebsiteCheck(
        _ check: WebsiteCheck,
        msg: String,
        latestVersionName: String,
        current: BundleInfo,
        error: Bool,
        notifyNoNeedUpdate: Bool = true
    ) {
        let published = self.endBackGroundTaskWithNotif(
            msg: msg,
            latestVersionName: latestVersionName,
            current: current,
            error: error,
            plannedDirectUpdate: true,
            notifyNoNeedUpdate: notifyNoNeedUpdate,
            ownerAttempt: check.attempt,
            endSharedBackgroundTask: false
        )
        if !published {
            logger.info("Website check result ignored, a newer check owns the update state: \(msg)")
        }
        check.endBackgroundTask()
    }

    private func releaseWebsiteCheck(_ check: WebsiteCheck) {
        downloadLock.lock()
        if downloadInProgress && downloadAttempt == check.attempt {
            downloadInProgress = false
            downloadStartTime = nil
        }
        downloadLock.unlock()
        check.endBackgroundTask()
    }

    private func runWebsiteCheck(_ check: WebsiteCheck) {
        let current = self.implementation.getCurrentBundle()
        guard let updater = self.websiteModeUpdater, !self.shouldBlockAutoUpdateForPreviewSession() else {
            self.releaseWebsiteCheck(check)
            return
        }
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        if updater.isThrottled(nowMs: nowMs, appId: check.appId) {
            // Apps moved to full Capgo keep their classic checks between live checks.
            if updater.isLastKnownModeCapgo(appId: check.appId) {
                self.handOffWebsiteCheckToClassic(check)
                return
            }
            logger.info("Website check skipped: check_interval_seconds not elapsed")
            self.endWebsiteCheck(
                check,
                msg: "Website check throttled",
                latestVersionName: current.getVersionName(),
                current: current,
                error: false
            )
            return
        }

        let live: WebsiteModeUpdater.LiveResponse
        do {
            live = try updater.fetchLiveResponse(appId: check.appId)
        } catch {
            logger.error("Website live check failed: \(error.localizedDescription)")
            self.endWebsiteCheck(
                check,
                msg: "Website live check failed",
                latestVersionName: current.getVersionName(),
                current: current,
                error: false
            )
            return
        }
        // A check superseded while waiting on the live endpoint must not record its answer or flip the
        // telemetry endpoints over the newer check's result.
        var appIdChanged = false
        let committed = self.withWebsiteCheckOwnership(check) {
            updater.recordCheck(nowMs: nowMs, response: live, appId: check.appId)
            appIdChanged = self.websiteCheckAppIdChanged(check)
            if !appIdChanged {
                self.applyWebsiteModeTelemetry(capgoMode: live.isCapgoMode)
            }
        }
        guard committed else {
            logger.info("Website live response ignored, a newer check owns the update state")
            check.endBackgroundTask()
            return
        }
        if appIdChanged {
            logger.info("Website live response ignored, the app ID changed during the check")
            self.endWebsiteCheck(
                check,
                msg: "Website check app ID changed",
                latestVersionName: current.getVersionName(),
                current: current,
                error: false
            )
            return
        }

        if live.isCapgoMode {
            logger.info("Website live check: app uses full Capgo, running classic update check")
            self.handOffWebsiteCheckToClassic(check)
            return
        }
        // Like the classic path after getLatest(): a preview that started during the live request stops the crawl.
        if self.shouldBlockAutoUpdateForPreviewSession() {
            self.releaseWebsiteCheck(check)
            return
        }

        if live.isWebsiteUpdateAllowed,
           let candidate = WebsiteModeUpdater.parseHttpsUrl(live.websiteUrl),
           !WebsiteModeUpdater.isRootWebsiteUrl(candidate) {
            logger.error("Website mode needs a website served from its root, got: \(candidate.absoluteString)")
            self.endWebsiteCheck(
                check,
                msg: "Website URL must be served from its root",
                latestVersionName: current.getVersionName(),
                current: current,
                error: false
            )
            return
        }
        guard live.isWebsiteUpdateAllowed, let websiteUrl = WebsiteModeUpdater.parseHttpsUrl(live.websiteUrl) else {
            logger.info("Website update not allowed: \(live.reason.isEmpty ? "no reason" : live.reason)")
            self.endWebsiteCheck(
                check,
                msg: "Website update not allowed",
                latestVersionName: current.getVersionName(),
                current: current,
                error: false
            )
            return
        }
        var downloadBase: URL?
        if !live.downloadBaseUrl.isEmpty {
            guard let base = WebsiteModeUpdater.parseHttpsUrl(live.downloadBaseUrl) else {
                logger.error("Website live check returned an invalid download_base_url")
                self.endWebsiteCheck(
                    check,
                    msg: "Invalid download_base_url",
                    latestVersionName: current.getVersionName(),
                    current: current,
                    error: false
                )
                return
            }
            downloadBase = base
        }
        self.downloadAndApplyWebsite(check, updater: updater, websiteUrl: websiteUrl, downloadBase: downloadBase, current: current)
    }

    private func downloadAndApplyWebsite(_ check: WebsiteCheck, updater: WebsiteModeUpdater, websiteUrl: URL, downloadBase: URL?, current: BundleInfo) {
        var version = current.getVersionName()
        var tempDir: URL?
        // Stops a crawl before its next fetch once a newer check took the download slot or the app ID changed.
        let isCancelled: () -> Bool = { [weak self] in
            guard let self else {
                return true
            }
            return !self.ownsWebsiteCheck(check) || self.websiteCheckAppIdChanged(check)
        }
        do {
            let entryHtml = try updater.fetchEntryHtml(websiteUrl: websiteUrl, downloadBase: downloadBase, isCancelled: isCancelled)
            // The launch cleanup sweeps capgo_unzip_* folders: never create one before it finishes.
            try self.waitForCleanupIfNeeded()
            let temp = try self.implementation.createWebsiteTempDir()
            tempDir = temp
            // Version needs crawl digests. Reserve the install id and emit progress under it
            // with an empty version so listeners do not show the active bundle's version.
            let reservedId = self.implementation.newWebsiteBundleId()
            let downloading = BundleInfo(
                id: reservedId,
                version: "",
                status: BundleStatus.DOWNLOADING,
                downloaded: Date(),
                checksum: ""
            )
            // Progress goes through the ownership-guarded dispatch: a superseded crawl reports nothing.
            self.notifyWebsiteDownload(check, downloading, percent: 0)
            let crawl = try updater.downloadWebsite(
                entryHtml: entryHtml,
                websiteUrl: websiteUrl,
                downloadBase: downloadBase,
                targetDir: temp,
                progress: { [weak self] percent in
                    self?.notifyWebsiteDownload(check, downloading, percent: percent)
                },
                isCancelled: isCancelled
            )
            version = WebsiteModeUpdater.versionForWebsite(websiteUrl, entryHtml: entryHtml, fileDigests: crawl.fileDigests)
            if updater.isFailedVersion(version) {
                logger.info("Website version previously failed, skipping: \(version)")
                self.implementation.discardWebsiteTempDir(temp)
                tempDir = nil
                // The progress stream under the reserved id still ends at 100; no downloadComplete, nothing installable.
                self.notifyWebsiteDownload(check, downloading, percent: 100)
                self.endWebsiteCheck(
                    check,
                    msg: "Website version previously failed",
                    latestVersionName: version,
                    current: current,
                    error: false
                )
                return
            }
            // Cleanup can change the active bundle: compare and apply against the bundle that runs now.
            let active = self.implementation.getCurrentBundle()
            if version == active.getVersionName() {
                logger.info("Website is up to date: \(version)")
                self.implementation.discardWebsiteTempDir(temp)
                tempDir = nil
                _ = self.withWebsiteCheckOwnership(check) {
                    // An older website bundle queued behind a delay condition must not install over the version
                    // the website serves now. Manually queued bundles are kept.
                    if !self.websiteCheckAppIdChanged(check) {
                        self.implementation.clearQueuedWebsiteBundle(except: active.getId())
                    }
                }
                self.notifyWebsiteDownload(check, downloading, percent: 100)
                self.endWebsiteCheck(
                    check,
                    msg: "No need to update",
                    latestVersionName: version,
                    current: active,
                    error: false
                )
                return
            }

            // A preview that started during the crawl keeps the crawl unpublished.
            if self.shouldBlockAutoUpdateForPreviewSession() {
                self.implementation.discardWebsiteTempDir(temp)
                tempDir = nil
                self.releaseWebsiteCheck(check)
                return
            }
            var target: BundleInfo?
            var appIdChanged = false
            // Promotion and its downloadComplete event are committed only while this check owns the slot:
            // a superseded crawl discards its staging folder instead of publishing a bundle.
            let promoted = try self.withWebsiteCheckOwnership(check) {
                // The live response that allowed this crawl was for another app ID: never install it.
                appIdChanged = self.websiteCheckAppIdChanged(check)
                if appIdChanged {
                    return
                }
                target = self.implementation.getBundleInfoByVersionName(version: version)
                if target == nil || target!.isErrorStatus() || !self.implementation.canSet(bundle: target!) {
                    logger.info("New website version found: \(version). Installing from website crawl.")
                    let installed = try self.implementation.installWebsiteBundle(tempDir: temp, version: version, id: reservedId)
                    target = installed
                    tempDir = nil
                    self.notifyListenersOnMain("download", data: ["percent": 100, "bundle": installed.toJSON()])
                    logger.info("Website version \(version) downloaded (\(crawl.fileCount) files)")
                } else {
                    logger.info("Website version already downloaded: \(version)")
                    self.implementation.discardWebsiteTempDir(temp)
                    tempDir = nil
                    // Finish the progress stream reported under the reserved id; downloadComplete then names
                    // the cached bundle, which is the one that can be installed.
                    self.notifyListenersOnMain("download", data: ["percent": 100, "bundle": downloading.toJSON()])
                }
                if let bundle = target {
                    self.notifyListenersOnMain("downloadComplete", data: ["bundle": bundle.toJSON()])
                }
            }
            guard promoted else {
                logger.info("Website crawl discarded, a newer check owns the update state: \(version)")
                self.implementation.discardWebsiteTempDir(temp)
                tempDir = nil
                check.endBackgroundTask()
                return
            }
            if appIdChanged {
                logger.info("Website crawl discarded, the app ID changed during the check: \(version)")
                self.implementation.discardWebsiteTempDir(temp)
                tempDir = nil
                self.endWebsiteCheck(
                    check,
                    msg: "Website check app ID changed",
                    latestVersionName: version,
                    current: current,
                    error: false
                )
                return
            }
            guard let bundle = target else {
                throw WebsiteModeUpdater.WebsiteModeError.failed("Website bundle missing after download")
            }
            self.applyWebsiteBundle(check, bundle, current: active)
        } catch WebsiteModeUpdater.WebsiteModeError.cancelled {
            // Superseded (or the app ID changed): drop this attempt's staging folder. The owner-guarded end emits
            // nothing for a superseded crawl and only ends this attempt's own background task.
            logger.info("Website crawl cancelled")
            if let tempDir {
                self.implementation.discardWebsiteTempDir(tempDir)
            }
            self.endWebsiteCheck(
                check,
                msg: "Website check cancelled",
                latestVersionName: version,
                current: current,
                error: false
            )
        } catch {
            logger.error("Website download failed: \(error.localizedDescription)")
            if let tempDir {
                self.implementation.discardWebsiteTempDir(tempDir)
            }
            self.endWebsiteCheck(
                check,
                msg: "Website download failed",
                latestVersionName: version,
                current: current,
                error: true
            )
        }
    }

    /// Owner-guarded: a crawl superseded by a newer check emits no progress.
    private func notifyWebsiteDownload(_ check: WebsiteCheck, _ bundle: BundleInfo, percent: Int) {
        _ = self.withWebsiteCheckOwnership(check) {
            self.notifyListenersOnMain("download", data: ["percent": percent, "bundle": bundle.toJSON()])
        }
    }

    /// `setAppId` writes the app ID under `downloadLock`.
    private func currentAppIdUnderDownloadLock() -> String {
        downloadLock.lock()
        defer { downloadLock.unlock() }
        return implementation.appId
    }

    /// True once `setAppId` moved away from the app ID this check's live response was for.
    private func websiteCheckAppIdChanged(_ check: WebsiteCheck) -> Bool {
        implementation.appId != check.appId
    }

    /// Website mode applies updates directly through the regular set/reload path, with the classic
    /// post-download rules: preview sessions, delay conditions, the splashscreen timeout captured when the
    /// check started, and `autoUpdate: "onlyDownload"`.
    private func applyWebsiteBundle(_ check: WebsiteCheck, _ target: BundleInfo, current: BundleInfo) {
        let version = target.getVersionName()
        if self.websiteCheckWasSuperseded(check, version) {
            return
        }
        // The preview check and the install-or-queue decision run under the preview transition lock, so a
        // preview that starts now either wins before this check or waits until the website bundle is applied.
        self.withPreviewTransitionLock {
            self.applyWebsiteBundleLocked(check, target, current: current)
        }
    }

    /// True (after ending the check's background task) when a newer check took the download slot. Checked again
    /// right before every install, queue or announcement, since the slot can change while waiting for a lock.
    private func websiteCheckWasSuperseded(_ check: WebsiteCheck, _ version: String) -> Bool {
        guard !self.ownsWebsiteCheck(check) else {
            return false
        }
        logger.info("Website update not applied, a newer check owns the update state: \(version)")
        check.endBackgroundTask()
        return true
    }

    private func applyWebsiteBundleLocked(_ check: WebsiteCheck, _ target: BundleInfo, current: BundleInfo) {
        let version = target.getVersionName()
        if self.websiteCheckWasSuperseded(check, version) {
            return
        }
        if self.websiteCheckAppIdChanged(check) {
            // The bundle stays cached; it is only not applied for an app ID it was not checked for.
            logger.info("Website update not applied, the app ID changed during the check: \(version)")
            self.endWebsiteCheck(check, msg: "Website check app ID changed", latestVersionName: version, current: current, error: false)
            return
        }
        if self.shouldBlockAutoUpdateForPreviewSession() {
            logger.info("Website update not applied while preview session state is active")
            self.releaseWebsiteCheck(check)
            return
        }
        if !self.shouldAutoSetNextBundle() {
            // onlyDownload: keep the downloaded bundle and let the app decide when to set it.
            logger.info("Website update downloaded, autoUpdate onlyDownload leaves it to the app: \(version)")
            if self.websiteCheckWasSuperseded(check, version) {
                return
            }
            self.notifyListenersOnMain("updateAvailable", data: ["bundle": target.toJSON()])
            self.endWebsiteCheck(
                check,
                msg: "Website update downloaded and made available",
                latestVersionName: version,
                current: current,
                error: false,
                notifyNoNeedUpdate: false
            )
            return
        }
        let delayUpdatePreferences = UserDefaults.standard.string(forKey: DelayUpdateUtils.DELAY_CONDITION_PREFERENCES) ?? "[]"
        let delayConditionList = DelayUpdateUtils.parseDelayConditions(json: delayUpdatePreferences)
        if !delayConditionList.isEmpty || !self.isDirectUpdateAllowedAfterDownload(timeoutGeneration: check.timeoutGeneration) {
            logger.info("Website update cannot be applied now, it will install on next background")
            self.queueWebsiteBundle(check, target, current: current)
            return
        }
        if self.websiteCheckWasSuperseded(check, version) {
            return
        }
        // A cached website bundle (autoDeletePrevious: false) may already be SUCCESS from an earlier run, and
        // the stored status may have changed since `target` was read. Always re-arm it from the stored state and
        // activate that PENDING snapshot so the appReady rollback still applies.
        guard let activation = self.implementation.markWebsiteBundlePending(id: target.getId()) else {
            // Deleted, being deleted or failed since the crawl: never activate (or re-arm) it.
            logger.info("Website bundle is no longer available, update not applied: \(version)")
            self.endWebsiteCheck(
                check,
                msg: "Website update could not be applied",
                latestVersionName: version,
                current: self.implementation.getCurrentBundle(),
                error: false
            )
            return
        }
        switch self.applyDownloadedBundleForDirectUpdate(activation) {
        case .applied:
            // The set event was already published, ordered with concurrent activations.
            self.endWebsiteCheck(
                check,
                msg: "Update installed",
                latestVersionName: version,
                current: activation,
                error: false
            )
        case .alreadyActive, .superseded:
            self.endWebsiteCheck(
                check,
                msg: "No need to update",
                latestVersionName: version,
                current: self.implementation.getCurrentBundle(),
                error: false
            )
        case .rejectedError:
            logger.info("Website bundle was marked as failed before it could be applied: \(version)")
            self.endWebsiteCheck(
                check,
                msg: "Website update could not be applied",
                latestVersionName: version,
                current: self.implementation.getCurrentBundle(),
                error: false
            )
        case .failedKeepingAppQueue:
            // The app queued its own next bundle during the reload: keep it instead of queuing this one.
            self.endWebsiteCheck(
                check,
                msg: "Direct update reload failed; keeping the next bundle queued by the app",
                latestVersionName: version,
                current: self.implementation.getCurrentBundle(),
                error: true
            )
        case .failed:
            // Staging or reload failed before the bundle ran: retry it at the next
            // background instead of blacklisting it. notifyAppReady failures are
            // handled (and marked failed) by checkRevert.
            self.queueWebsiteBundle(check, target, current: self.implementation.getCurrentBundle())
        }
    }

    private func queueWebsiteBundle(_ check: WebsiteCheck, _ target: BundleInfo, current: BundleInfo) {
        let version = target.getVersionName()
        if self.websiteCheckWasSuperseded(check, version) {
            return
        }
        switch self.queueBundleForNextBackgroundInstall(target, websiteAppId: check.appId) {
        case .queued:
            break
        case .alreadyActive:
            self.endWebsiteCheck(
                check,
                msg: "No need to update",
                latestVersionName: version,
                current: self.implementation.getCurrentBundle(),
                error: false
            )
            return
        case .rejectedError:
            logger.info("Website bundle was marked as failed before it could be queued: \(version)")
            self.endWebsiteCheck(
                check,
                msg: "Website update could not be applied",
                latestVersionName: version,
                current: self.implementation.getCurrentBundle(),
                error: false
            )
            return
        case .failed:
            self.endWebsiteCheck(
                check,
                msg: "Website update downloaded, but next bundle could not be queued",
                latestVersionName: version,
                current: current,
                error: true
            )
            return
        }
        if self.websiteCheckWasSuperseded(check, version) {
            return
        }
        self.notifyListenersOnMain("updateAvailable", data: ["bundle": target.toJSON()])
        // An update was found and queued: like onlyDownload, this is not a "no need to update" outcome.
        self.endWebsiteCheck(
            check,
            msg: "Website update will install next background",
            latestVersionName: version,
            current: current,
            error: false,
            notifyNoNeedUpdate: false
        )
    }

    @discardableResult
    func backgroundDownload() -> BackgroundDownloadAdmission {
        if self.websiteMode {
            return self.websiteBackgroundCheck()
        }
        return self.classicBackgroundDownload()
    }

    /// `slotAlreadyClaimed`: a website check handed its download slot over (see `handOffWebsiteCheckToClassic`).
    /// `authorizedAppId`: the app ID whose live response chose Capgo mode for that handoff. When `setAppId` changed it
    /// since, the handoff ends before a request is built for the other app.
    @discardableResult
    func classicBackgroundDownload(slotAlreadyClaimed: Bool = false, authorizedAppId: String? = nil) -> BackgroundDownloadAdmission {
        if self.shouldBlockAutoUpdateForPreviewSession() {
            if slotAlreadyClaimed {
                self.clearDownloadInProgressState()
            }
            return .unavailable
        }
        // Test and set the in-progress flag in one lock section so two checks cannot both start
        // (and both charge a retry for) the same version. A website check that handed its slot over already
        // owns it: the new attempt id below makes any stale website check that still runs lose ownership.
        downloadLock.lock()
        if downloadInProgress && !slotAlreadyClaimed {
            let timedOut = downloadStartTime.map { Date().timeIntervalSince($0) > downloadTimeout } ?? false
            if !timedOut {
                downloadLock.unlock()
                logger.info("Auto-update download already in progress, skipping this check")
                return .alreadyRunning
            }
        }
        downloadInProgress = true
        downloadStartTime = Date()
        downloadAttempt &+= 1
        // In website mode the classic flow only runs after a website check handed its slot over. Its
        // completions then carry this attempt id, so a request that outlives the slot timeout cannot clear
        // or report over a newer website check. Classic-only apps keep the existing behavior.
        let classicOwner: UInt64? = self.websiteMode ? downloadAttempt : nil
        downloadLock.unlock()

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
        guard let url = URL(string: self.updateUrl) else {
            logger.error("Error no url or wrong format")
            // Clear the flag if we return early
            downloadLock.lock()
            defer { downloadLock.unlock() }
            downloadInProgress = false
            downloadStartTime = nil
            return .unavailable
        }

        // A classic attempt handed off by a website check holds its own UIKit assertion: an attempt that outlives the
        // slot timeout must neither lose its assertion to, nor end, the one of a newer handed-off attempt. It is
        // ended when this attempt finishes or expires, whether or not it still owns the slot. Classic-only apps keep
        // the shared assertion.
        let attemptTask: AttemptBackgroundTask? = classicOwner == nil ? nil : AttemptBackgroundTask(name: "Finish Download Tasks")
        self.runBackgroundDownloadWork {
            defer { attemptTask?.end() }
            if self.shouldBlockAutoUpdateForPreviewSession() {
                self.clearDownloadInProgressState(ownerAttempt: classicOwner)
                return
            }
            if let attemptTask {
                attemptTask.begin()
            } else {
                self.beginDownloadBackgroundTask()
            }
            if let authorizedAppId, self.currentAppIdUnderDownloadLock() != authorizedAppId {
                self.logger.info("Classic check handed over by Website Live ignored, the app ID changed")
                let current = self.implementation.getCurrentBundle()
                _ = self.endBackGroundTaskWithNotif(
                    msg: "Website check app ID changed",
                    latestVersionName: current.getVersionName(),
                    current: current,
                    error: false,
                    plannedDirectUpdate: plannedDirectUpdate,
                    ownerAttempt: classicOwner
                )
                return
            }
            self.logger.info("Check for update via \(self.updateUrl)")
            let res = self.implementation.getLatest(url: url, channel: nil)
            var current = self.implementation.getCurrentBundle()
            if self.shouldBlockAutoUpdateForPreviewSession() {
                self.clearDownloadInProgressState(ownerAttempt: classicOwner)
                self.endBackGroundTask()
                return
            }

            // Handle network errors and other failures first
            let backendError = res.error ?? ""
            let backendKind = res.kind ?? ""
            if !backendError.isEmpty || !backendKind.isEmpty {
                self.endBackgroundDownloadAfterLatestError(
                    backendError: backendError,
                    res: res,
                    current: current,
                    plannedDirectUpdate: plannedDirectUpdate,
                    ownerAttempt: classicOwner
                )
                return
            }
            // File mutations wait here. getLatest already ran in parallel with cleanup.
            do {
                try self.waitForCleanupIfNeeded()
            } catch {
                self.logger.error("Cleanup still running, skipping download")
                self.clearDownloadInProgressState(ownerAttempt: classicOwner)
                self.endBackGroundTask()
                return
            }
            current = self.implementation.getCurrentBundle()
            if res.version == "builtin" {
                self.logger.info("Latest version is builtin")
                let directUpdateAllowed = plannedDirectUpdate && self.isDirectUpdateAllowedAfterDownload(timeoutGeneration: timeoutGeneration)
                if directUpdateAllowed {
                    self.logger.info("Direct update to builtin version")
                    _ = self._reset(toLastSuccessful: false, usePendingBundle: false)
                    self.endBackGroundTaskWithNotif(
                        msg: "Updated to builtin version",
                        latestVersionName: res.version,
                        current: self.implementation.getCurrentBundle(),
                        error: false,
                        plannedDirectUpdate: plannedDirectUpdate,
                        ownerAttempt: classicOwner
                    )
                } else if self.shouldAutoSetNextBundle() {
                    if plannedDirectUpdate && !directUpdateAllowed {
                        self.logger.info("Direct update skipped because splashscreen timeout occurred. Update will apply later.")
                    }
                    self.logger.info("Setting next bundle to builtin")
                    _ = self.queueBuiltinBundleAsNext()
                    self.endBackGroundTaskWithNotif(
                        msg: "Next update will be to builtin version",
                        latestVersionName: res.version,
                        current: current,
                        error: false,
                        plannedDirectUpdate: plannedDirectUpdate,
                        ownerAttempt: classicOwner
                    )
                } else {
                    self.logger.info("autoUpdate is set to onlyDownload, builtin version will not be set as next bundle")
                    let builtinUpdateAvailable = !current.isBuiltin()
                    if builtinUpdateAvailable {
                        let builtinBundle = self.implementation.getBundleInfo(id: BundleInfo.ID_BUILTIN)
                        self.notifyListenersOnMain("updateAvailable", data: ["bundle": builtinBundle.toJSON()], retainUntilConsumed: true)
                    }
                    self.endBackGroundTaskWithNotif(
                        msg: "Latest version is builtin, autoUpdate onlyDownload",
                        latestVersionName: res.version,
                        current: current,
                        error: false,
                        plannedDirectUpdate: plannedDirectUpdate,
                        notifyNoNeedUpdate: !builtinUpdateAvailable,
                        ownerAttempt: classicOwner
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
                    ownerAttempt: classicOwner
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
                            ownerAttempt: classicOwner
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
                            ownerAttempt: classicOwner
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
                        self.endBackGroundTaskWithNotif(
                            msg: "Latest version is already downloading.",
                            latestVersionName: latestVersionName,
                            current: current,
                            error: false,
                            plannedDirectUpdate: plannedDirectUpdate,
                            sendStats: false,
                            notifyNoNeedUpdate: false,
                            ownerAttempt: classicOwner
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
                    let retainedErrorBlocksAutoUpdate: Bool
                    if let retainedError {
                        let interrupted = self.implementation.isInterruptedDownloadBundle(bundleId: retainedError.getId())
                        let retryable = self.shouldRetryDownloadForExistingBundle(
                            retainedError,
                            latestVersionName: latestVersionName,
                            current: current
                        )
                        retainedErrorBlocksAutoUpdate = !(interrupted && retryable)
                    } else {
                        retainedErrorBlocksAutoUpdate = false
                    }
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
                        self.endBackGroundTaskWithNotif(
                            msg: "Latest version is already downloading.",
                            latestVersionName: latestVersionName,
                            current: current,
                            error: false,
                            plannedDirectUpdate: plannedDirectUpdate,
                            sendStats: false,
                            notifyNoNeedUpdate: false,
                            ownerAttempt: classicOwner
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
                                ownerAttempt: classicOwner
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
                                ownerAttempt: classicOwner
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
                            .first(where: { $0.isErrorStatus() }) {
                            let interrupted = self.implementation.isInterruptedDownloadBundle(bundleId: retainedError.getId())
                            let retryable = self.shouldRetryDownloadForExistingBundle(
                                retainedError,
                                latestVersionName: latestVersionName,
                                current: current
                            )
                            if !(interrupted && retryable) {
                                nextImpl = retainedError
                            }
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
                            ownerAttempt: classicOwner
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
                            ownerAttempt: classicOwner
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
                            ownerAttempt: classicOwner
                        )
                        return
                    }
                    if self.shouldBlockAutoUpdateForPreviewSession() {
                        self.clearDownloadInProgressState(ownerAttempt: classicOwner)
                        self.endBackGroundTask()
                        return
                    }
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
                                ownerAttempt: classicOwner
                            )
                            return
                        }
                    }
                    if self.shouldBlockAutoUpdateForPreviewSession() {
                        self.clearDownloadInProgressState(ownerAttempt: classicOwner)
                        self.endBackGroundTask()
                        return
                    }
                    // A request that outlived the slot timeout must not install, queue or announce its bundle
                    // over the newer check that now owns the slot (and the shared background task).
                    if !self.classicAttemptOwnsSlot(classicOwner) {
                        self.logger.info("Update check was superseded by a newer check, \(next.getVersionName()) not applied")
                        return
                    }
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
                            ownerAttempt: classicOwner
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
                                ownerAttempt: classicOwner
                            )
                            return
                        }
                        let directUpdateResult = self.applyDownloadedBundleForDirectUpdate(resolvedNext)
                        if directUpdateResult == .applied {
                            self.endBackGroundTaskWithNotif(
                                msg: "update installed",
                                latestVersionName: latestVersionName,
                                current: resolvedNext,
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                ownerAttempt: classicOwner
                            )
                        } else if directUpdateResult == .alreadyActive || directUpdateResult == .superseded {
                            self.endBackGroundTaskWithNotif(
                                msg: "No need to update",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                ownerAttempt: classicOwner
                            )
                        } else if directUpdateResult == .rejectedError {
                            self.endBackGroundTaskWithNotif(
                                msg: "Latest version is in error state. Aborting update.",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                plannedDirectUpdate: plannedDirectUpdate,
                                ownerAttempt: classicOwner
                            )
                        } else if directUpdateResult == .failedKeepingAppQueue {
                            self.endBackGroundTaskWithNotif(
                                msg: "Direct update reload failed; keeping the next bundle queued by the app",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                plannedDirectUpdate: plannedDirectUpdate,
                                ownerAttempt: classicOwner
                            )
                        } else {
                            switch self.queueBundleForNextBackgroundInstall(resolvedNext) {
                            case .queued:
                                self.notifyListenersOnMain("updateAvailable", data: ["bundle": resolvedNext.toJSON()])
                                self.endBackGroundTaskWithNotif(
                                    msg: "Direct update reload failed, update will install next background",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    error: false,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    ownerAttempt: classicOwner
                                )
                            case .alreadyActive:
                                self.endBackGroundTaskWithNotif(
                                    msg: "No need to update",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    error: false,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    ownerAttempt: classicOwner
                                )
                            case .rejectedError:
                                self.endBackGroundTaskWithNotif(
                                    msg: "Latest version is in error state. Aborting update.",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    ownerAttempt: classicOwner
                                )
                            case .failed:
                                self.endBackGroundTaskWithNotif(
                                    msg: "Direct update reload failed, and next bundle could not be queued",
                                    latestVersionName: latestVersionName,
                                    current: current,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    ownerAttempt: classicOwner
                                )
                            }
                        }
                    } else if self.shouldAutoSetNextBundle() {
                        if plannedDirectUpdate && !directUpdateAllowed {
                            self.logger.info("Direct update skipped because splashscreen timeout occurred. Update will install on next app background.")
                        }
                        switch self.queueBundleForNextBackgroundInstall(resolvedNext) {
                        case .queued:
                            self.notifyListenersOnMain("updateAvailable", data: ["bundle": resolvedNext.toJSON()])
                            let installed = self.installNextIfInBackground()
                            self.endBackGroundTaskWithNotif(
                                msg: installed ? "update downloaded and installed in background" : "update downloaded, will install next background",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                ownerAttempt: classicOwner
                            )
                        case .alreadyActive:
                            self.endBackGroundTaskWithNotif(
                                msg: "No need to update",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                ownerAttempt: classicOwner
                            )
                        case .rejectedError:
                            self.endBackGroundTaskWithNotif(
                                msg: "Latest version is in error state. Aborting update.",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                plannedDirectUpdate: plannedDirectUpdate,
                                ownerAttempt: classicOwner
                            )
                        case .failed:
                            self.endBackGroundTaskWithNotif(
                                msg: "Update downloaded, but next bundle could not be queued",
                                latestVersionName: latestVersionName,
                                current: current,
                                plannedDirectUpdate: plannedDirectUpdate,
                                ownerAttempt: classicOwner
                            )
                        }
                    } else {
                        self.logger.info("autoUpdate is set to onlyDownload, downloaded update will not be set as next bundle")
                        self.notifyListenersOnMain("updateAvailable", data: ["bundle": resolvedNext.toJSON()], retainUntilConsumed: true)
                        self.endBackGroundTaskWithNotif(
                            msg: "update downloaded, autoUpdate onlyDownload",
                            latestVersionName: latestVersionName,
                            current: current,
                            error: false,
                            plannedDirectUpdate: plannedDirectUpdate,
                            notifyNoNeedUpdate: false,
                            ownerAttempt: classicOwner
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
                        ownerAttempt: classicOwner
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
                        ownerAttempt: classicOwner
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
                        ownerAttempt: classicOwner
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
                    ownerAttempt: classicOwner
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
              !next.isErrorStatus(),
              next.getVersionName() != current.getVersionName() else {
            return
        }
        _ = self.installNext()
    }

    /// Returns true when the next bundle became the active WebView bundle.
    @discardableResult
    private func installNext() -> Bool {
        if self.shouldBlockAutoUpdateForPreviewSession() {
            return false
        }
        let delayUpdatePreferences = UserDefaults.standard.string(forKey: DelayUpdateUtils.DELAY_CONDITION_PREFERENCES) ?? "[]"
        let delayConditionList = DelayUpdateUtils.parseDelayConditions(json: delayUpdatePreferences)
        if !delayConditionList.isEmpty {
            logger.info("Update delayed until delay conditions met")
            return false
        }
        // Decide and activate under nextBundleLock, like set(), so a concurrent direct update sees this
        // activation through activeBundleGeneration. The reload runs after releasing the lock.
        self.nextBundleLock.lock()
        // A bundle Website Live queued for another app ID (setAppId changed it since) must not install.
        self.implementation.discardForeignWebsiteNextBundle(appId: self.implementation.appId)
        let current: BundleInfo = self.implementation.getCurrentBundle()
        let next: BundleInfo? = self.implementation.getNextBundle()

        if next != nil && !next!.isErrorStatus() && next!.getVersionName() != current.getVersionName() {
            logger.info("Next bundle is: \(next!.toString())")
            let resetState = self.implementation.captureResetState()
            let appId = self.implementation.appId
            var stillQueued = false
            // The website up-to-date path may drop the bundle from the queue after it was read: stage it only while it
            // is still queued (atomically with that cleanup) and authorized for the current app ID.
            guard let nextBundle = next, self.stageBundleForReload({
                self.implementation.stageQueuedBundle(id: nextBundle.getId(), appId: appId) {
                    stillQueued = true
                    return self.implementation.set(bundle: nextBundle)
                }
            }) else {
                self.nextBundleLock.unlock()
                let description = next?.toString() ?? ""
                if stillQueued {
                    logger.error("Update to bundle: \(description) Failed!")
                } else {
                    logger.info("Next bundle \(description) is no longer queued, skipping install")
                }
                return false
            }
            // The generation stays bumped on failure: generations only need to change on every transition attempt.
            self.activeBundleGeneration &+= 1
            let stagedActiveGeneration = self.activeBundleGeneration
            let stagedQueueGeneration = self.queuedBundleGeneration
            self.nextBundleLock.unlock()
            guard self.reloadCurrentBundle() else {
                self.nextBundleLock.lock()
                guard self.activeBundleGeneration == stagedActiveGeneration else {
                    // A concurrent activation replaced this one during the reload; keep its newer state.
                    self.nextBundleLock.unlock()
                    logger.error("Update to bundle: \(next!.toString()) Failed! Reload failed after a concurrent activation; keeping it")
                    return false
                }
                // Built-in `set` may reset fallback/next; restore the pre-install state for retry, but keep a
                // bundle the app queued with next() during the reload.
                self.restoreResetStateKeepingAppQueue(resetState, appChangedQueue: self.queuedBundleGeneration != stagedQueueGeneration)
                self.restoreUndispatchedReadyGuard()
                self.nextBundleLock.unlock()
                logger.error("Update to bundle: \(next!.toString()) Failed! Reload failed, keeping it as next")
                return false
            }
            self.nextBundleLock.lock()
            guard self.activeBundleGeneration == stagedActiveGeneration else {
                // A concurrent set()/reload()/direct update activated another bundle during this reload; it owns
                // the set event and the queue, so do not publish a stale set event or clear its next bundle.
                self.nextBundleLock.unlock()
                logger.info("Background install of \(next!.getId()) was superseded by a concurrent activation.")
                return false
            }
            logger.info("Updated to bundle: \(next!.toString())")
            self.notifyBundleSet(next!)
            _ = self.implementation.setNextBundle(next: Optional<String>.none)
            self.nextBundleLock.unlock()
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
        // Website checks use websiteLiveUrl: only the classic path needs a valid updateUrl.
        let url = URL(string: self.updateUrl)
        if url == nil && !self.websiteMode {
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

    func runPeriodicUpdateCheck(url: URL?) {
        if self.shouldBlockAutoUpdateForPreviewSession() {
            return
        }
        if self.websiteMode {
            if !self.isDownloadStuckOrTimedOut() {
                self.backgroundDownload()
            }
            return
        }
        guard let url else {
            logger.error("Error no url or wrong format")
            return
        }
        let res = self.implementation.getLatest(url: url, channel: nil)
        let current = self.implementation.getCurrentBundle()
        if self.shouldBlockAutoUpdateForPreviewSession() {
            return
        }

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

    @objc func getAppId(_ call: CAPPluginCall) {
        call.resolve([
            "appId": implementation.appId
        ])
    }

    @objc func setAppId(_ call: CAPPluginCall) {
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
        // nextBundleLock first: reload() and reset() check a queued bundle's Website Live provenance and stage it under
        // that lock, so the app ID cannot change between the check and the staging.
        // Same downloadLock as the website live-response commit: a check for the previous app ID either applies its
        // telemetry decision before this change (and it is replaced below) or sees the new app ID and skips it.
        // applyWebsiteModeTelemetry and isLastKnownModeCapgo never take downloadLock.
        self.nextBundleLock.lock()
        downloadLock.lock()
        implementation.appId = appId
        if let updater = self.websiteModeUpdater {
            // The remembered website/capgo mode belongs to the previous app ID.
            self.applyWebsiteModeTelemetry(capgoMode: updater.isLastKnownModeCapgo(appId: appId))
        }
        downloadLock.unlock()
        self.nextBundleLock.unlock()
        call.resolve()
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
