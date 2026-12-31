/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation
import Capacitor
import UIKit
import WebKit

protocol CapgoNavigationObservableWebView: AnyObject {
    var navigationDelegate: WKNavigationDelegate? { get set }
    func observeNavigationLoading(
        _ handler: @escaping (_ oldValue: Bool?, _ newValue: Bool?, _ estimatedProgress: Double) -> Void
    ) -> () -> Void
    func observeNavigationProgress(
        _ handler: @escaping (_ oldValue: Double?, _ newValue: Double?) -> Void
    ) -> () -> Void
}

extension WKWebView: CapgoNavigationObservableWebView {
    func observeNavigationLoading(
        _ handler: @escaping (_ oldValue: Bool?, _ newValue: Bool?, _ estimatedProgress: Double) -> Void
    ) -> () -> Void {
        let observation = observe(\.isLoading, options: [.old, .new]) { observedWebView, change in
            handler(change.oldValue, change.newValue, observedWebView.estimatedProgress)
        }
        return {
            observation.invalidate()
        }
    }

    func observeNavigationProgress(
        _ handler: @escaping (_ oldValue: Double?, _ newValue: Double?) -> Void
    ) -> () -> Void {
        let observation = observe(\.estimatedProgress, options: [.old, .new]) { _, change in
            handler(change.oldValue, change.newValue)
        }
        return {
            observation.invalidate()
        }
    }
}

// Wraps Capacitor's own navigation delegate to observe commits. The target is typed as a plain
// WKNavigationDelegate and every call is forwarded through the protocol, because the LTS branches
// cascaded from v8 build against Capacitor 5 (where WebViewDelegationHandler is internal) and
// Capacitor 6/7 (where it has no authentication-challenge handler).
final class CapgoNavigationCommitProxy: NSObject, WKNavigationDelegate {
    weak var target: (NSObject & WKNavigationDelegate)?
    var onDidCommit: ((WKNavigation?) -> Void)?
    var onDidFail: ((WKNavigation?) -> Void)?
    var onDidTerminate: (() -> Void)?

    init(
        target: (NSObject & WKNavigationDelegate)?,
        onDidCommit: @escaping (WKNavigation?) -> Void,
        onDidFail: @escaping (WKNavigation?) -> Void,
        onDidTerminate: (() -> Void)? = nil
    ) {
        self.target = target
        self.onDidCommit = onDidCommit
        self.onDidFail = onDidFail
        self.onDidTerminate = onDidTerminate
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        target?.webView?(webView, didStartProvisionalNavigation: navigation)
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        target?.webView?(webView, didCommit: navigation)
        onDidCommit?(navigation)
    }

    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
    ) {
        guard let target, navigationAction.request.url != nil else {
            decisionHandler(.cancel)
            return
        }
        let forward: ((WKWebView, WKNavigationAction, @escaping (WKNavigationActionPolicy) -> Void) -> Void)? =
            target.webView(_:decidePolicyFor:decisionHandler:)
        guard let forward else {
            decisionHandler(.allow)
            return
        }
        forward(webView, navigationAction, decisionHandler)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        target?.webView?(webView, didFinish: navigation)
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        onDidFail?(navigation)
        target?.webView?(webView, didFail: navigation, withError: error)
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        onDidFail?(navigation)
        target?.webView?(webView, didFailProvisionalNavigation: navigation, withError: error)
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        onDidTerminate?()
        target?.webViewWebContentProcessDidTerminate?(webView)
    }

    func webView(
        _ webView: WKWebView,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping @MainActor (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        guard let target else {
            completionHandler(.rejectProtectionSpace, nil)
            return
        }
        guard let forward = target.webView(_:didReceive:completionHandler:) else {
            // Capacitor 5-7 do not handle challenges: keep WebKit's default behavior.
            completionHandler(.performDefaultHandling, nil)
            return
        }
        forward(webView, challenge, completionHandler)
    }
}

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
            CAPPluginMethod(name: "getAppId", returnType: CAPPluginReturnPromise),
            // Read-only / no-op compatibility stubs stay registered even in stripped builds
            // so earlier-v9 OTA bundles awaiting them at startup do not abort before notifyAppReady().
            CAPPluginMethod(name: "resetPreview", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setShakeMenu", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "isShakeMenuEnabled", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setShakeChannelSelector", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "isShakeChannelSelectorEnabled", returnType: CAPPluginReturnPromise),
            // App Store update methods
            CAPPluginMethod(name: "getAppUpdateInfo", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "openAppStore", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "performImmediateUpdate", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "startFlexibleUpdate", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "completeFlexibleUpdate", returnType: CAPPluginReturnPromise)
        ]
        #if CAPGO_UPDATER_ALLOW_MODIFY_URL
        methods.append(contentsOf: [
            CAPPluginMethod(name: "setUpdateUrl", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setStatsUrl", returnType: CAPPluginReturnPromise),
            CAPPluginMethod(name: "setChannelUrl", returnType: CAPPluginReturnPromise)
        ])
        #endif
        #if CAPGO_UPDATER_ALLOW_MODIFY_APP_ID
        methods.append(CAPPluginMethod(name: "setAppId", returnType: CAPPluginReturnPromise))
        #endif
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
        return methods
    }()
    public var implementation = CapgoUpdater()

    deinit {
        NotificationCenter.default.removeObserver(self)
        if let timer = periodicUpdateTimer {
            periodicUpdateTimer = nil
            if Thread.isMainThread {
                timer.invalidate()
            } else {
                DispatchQueue.main.async {
                    timer.invalidate()
                }
            }
        }
        appReadyCheck?.cancel()
        appReadyCheck = nil
        autoSplashscreenTimeoutWorkItem?.cancel()
        autoSplashscreenTimeoutWorkItem = nil
        splashscreenRetryWorkItem?.cancel()
        splashscreenRetryWorkItem = nil
        #if CAPGO_UPDATER_PREVIEW
        previewTransitionClearWorkItem?.cancel()
        previewTransitionClearWorkItem = nil
        previewTransitionLoaderTimeoutWorkItem?.cancel()
        previewTransitionLoaderTimeoutWorkItem = nil
        #endif
        backgroundWork?.cancel()
        backgroundWork = nil
        kvoIsLoadingInvalidator?()
        kvoIsLoadingInvalidator = nil
        kvoEstimatedProgressInvalidator?()
        kvoEstimatedProgressInvalidator = nil
        kvoObservedWebView = nil
        if let proxy = navigationCommitProxy {
            let target = proxy.target
            let capturedWebView = self.webView
            if Thread.isMainThread {
                if capturedWebView?.navigationDelegate === proxy {
                    capturedWebView?.navigationDelegate = target
                }
            } else {
                DispatchQueue.main.async {
                    if capturedWebView?.navigationDelegate === proxy {
                        capturedWebView?.navigationDelegate = target
                    }
                }
            }
            navigationCommitProxy = nil
        }
        endBackGroundTask()
        implementation.shutdown()
    }
    private let pluginVersion: String = "5.54.23"
    private let launchStartedAtMs = Int64(Date().timeIntervalSince1970 * 1000)
    static let updateUrlDefault = "https://plugin.capgo.app/updates"
    static let statsUrlDefault = "https://plugin.capgo.app/stats"
    static let channelUrlDefault = "https://plugin.capgo.app/channel_self"
    // Stats action for a failed update check (offline, timeout, unreadable response, 429 block).
    // Nothing was downloaded, so it is reported apart from download_fail.
    static let updateCheckErrorAction = "update_check_error"
    // Single listener that receives every plugin event as { type, data }.
    static let updaterEvent = "updaterEvent"
    static let keepUrlPathInternalEvent = "__capgoKeepUrlPathAfterReload"
    static let jsLogInternalEvent = "__capgoJSLog"
    // Deprecated name of breakingAvailable, still emitted for apps that listen to it.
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
    let defaultChannelPreviewSnapshotFilename = "CapacitorUpdater.defaultChannelPreviewSnapshot"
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
    #if CAPGO_UPDATER_PREVIEW
    let previewDeepLinkScheme = "capgo"
    let previewDeepLinkRootComponent = "preview"
    let previewDeepLinkChannelComponent = "channel"
    let previewDeepLinkBundleComponent = "bundle"
    let previewPathSeparator = Character(UnicodeScalar(UInt8(47)))
    #endif
    final class BackgroundTaskToken {
        var id: UIBackgroundTaskIdentifier = .invalid
        var expired = false
        var ended = false
    }

    struct DefaultChannelStateSnapshot {
        let memoryChannel: String
        let defaultsChannel: Any?
        let defaultsFromSetChannel: Any?
        let generation: UInt64
    }

    // Note: DELAY_CONDITION_PREFERENCES is now defined in DelayUpdateUtils.DELAY_CONDITION_PREFERENCES
    private let updateUrlLock = NSLock()
    private var backingUpdateUrl = ""
    var updateUrl: String {
        get {
            updateUrlLock.lock()
            defer { updateUrlLock.unlock() }
            return backingUpdateUrl
        }
        set {
            updateUrlLock.lock()
            backingUpdateUrl = newValue
            updateUrlLock.unlock()
        }
    }
    private let backgroundTaskRegistrationLock = NSLock()
    private var pendingBackgroundTaskToken: BackgroundTaskToken?
    private var pendingBackgroundTaskAttemptId: UInt64?
    private let backgroundTaskLock = NSLock()
    private var backgroundTaskID: UIBackgroundTaskIdentifier = UIBackgroundTaskIdentifier.invalid
    private var backgroundTaskToken: BackgroundTaskToken?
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
    /// Foreground seconds left in the current splashscreen cycle, nil when none is open. Main thread only.
    /// A cycle opens with the first show (or launch timer) and closes when the splashscreen is told to hide or times out.
    private var splashscreenTimeoutRemaining: TimeInterval?
    private var splashscreenTimeoutArmedAt: TimeInterval = 0
    /// Same clock as the dispatch timer. Tests replace it.
    var splashscreenUptime: () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }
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
    private let splashscreenMaxHideRetries = 50
    private var splashscreenRetryWorkItem: DispatchWorkItem?
    private let splashscreenTimeoutStateLock = NSLock()
    private var splashscreenTimeoutGeneration = 0
    private var splashscreenTimedOut = false
    /// True while a shown splash still counts down to its timeout.
    private var splashscreenTimeoutPending = false
    /// Splash generation of each running update check that planned a direct update.
    private var launchCheckGenerations: [Int] = []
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
        /// The app explicitly changed the queued next bundle while this update was downloading.
        case keptAppQueue
        /// The bundle was marked ERROR before it could be committed.
        case rejectedError
        case failed
    }

    private final class InFlightVersionDownload {
        let version: String
        let descriptor: VersionDownloadDescriptor
        let sourceIdentity: DownloadSourceIdentity
        let group = DispatchGroup()
        var result: Result<BundleInfo, Error>?

        init(version: String, descriptor: VersionDownloadDescriptor, sourceIdentity: DownloadSourceIdentity) {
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
    /// Bumped under `nextBundleLock` whenever the queued next bundle is actually changed by next(), reload(), or the queue path.
    var queuedBundleGeneration: UInt64 = 0
    private var inFlightDownloadsByVersion: [String: InFlightVersionDownload] = [:]
    private var completedDownloadFingerprintsByBundleId: [String: CompletedDownloadFingerprint] = [:]
    internal var onCoalesceWaiterJoinedForTesting: ((String) -> Void)?
    internal var onDownloadSlotAcquireAttemptForTesting: ((String) -> Void)?
    private let onLaunchDirectUpdateStateLock = NSLock()
    private var downloadInProgress = false
    private var downloadActiveVersionName: String?
    private var downloadStartTime: Date?
    private var currentDownloadAttemptId: UInt64 = 0
    private let downloadTimeout: TimeInterval = 600 // 10 minute timeout

    // Lock to ensure cleanup completes before downloads start
    private let cleanupLock = NSLock()
    // Short lock for cleanupComplete/cleanupTimedOut only. Never hold across cleanupGroup.wait.
    private let cleanupStateLock = NSLock()
    let defaultChannelStateLock = NSRecursiveLock()
    private var channelIdentityGeneration = 0
    private var preparingPreviewChannel = false
    var defaultChannelStateGeneration: UInt64 = 0
    var latestCommittedDefaultChannelSnapshot: DefaultChannelStateSnapshot?
    var defaultChannelStateFileOverrideForTesting: URL?
    private let cleanupGroup = DispatchGroup()
    private var cleanupComplete = false
    private var cleanupTimedOut = false
    private var cleanupThread: Thread?
    var defaultChannelCleanupMustRetry = false
    var persistCustomId = false
    private var persistModifyUrl = false

    static func persistedEndpoint(_ key: String, enabled: Bool, defaults: UserDefaults = .standard) -> String? {
        guard enabled else { return nil }
        return defaults.object(forKey: key) as? String
    }
    private var allowManualBundleError = false
    #if CAPGO_UPDATER_PREVIEW
    var allowPreview = false
    #endif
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
    private var configuredShakeMenuGesture = CapacitorUpdaterPlugin.shakeMenuGestureShake
    public var shakeMenuGesture: String {
        get { configuredShakeMenuGesture }
        set { /* Disabled at build time. */ }
    }
    #endif
    #if CAPGO_UPDATER_PREVIEW
    let previewStateLock = NSLock()
    var backingPreviewSessionEnabled = false
    public var previewSessionEnabled: Bool {
        get {
            previewStateLock.lock()
            defer { previewStateLock.unlock() }
            return backingPreviewSessionEnabled
        }
        set {
            // Lock order: defaultChannelStateLock, then previewStateLock.
            defaultChannelStateLock.lock()
            defer { defaultChannelStateLock.unlock() }
            previewStateLock.lock()
            let changed = backingPreviewSessionEnabled != newValue
            backingPreviewSessionEnabled = newValue
            previewStateLock.unlock()
            if changed { channelIdentityGeneration &+= 1 }
        }
    }
    var backingPreviewSessionAlertPending = false
    var previewSessionAlertPending: Bool {
        get {
            previewStateLock.lock()
            defer { previewStateLock.unlock() }
            return backingPreviewSessionAlertPending
        }
        set {
            previewStateLock.lock()
            backingPreviewSessionAlertPending = newValue
            previewStateLock.unlock()
        }
    }
    var backingIsLeavingPreviewForIncomingLink = false
    var isLeavingPreviewForIncomingLink: Bool {
        get {
            previewStateLock.lock()
            defer { previewStateLock.unlock() }
            return backingIsLeavingPreviewForIncomingLink
        }
        set {
            previewStateLock.lock()
            backingIsLeavingPreviewForIncomingLink = newValue
            previewStateLock.unlock()
        }
    }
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
    private let readyGuardLock = NSLock()
    private var readyGuardArmed = false
    private var readyGeneration = 0
    enum NavigationTrackingMode {
        case none
        case delegate
        case kvo
    }

    private var readyNavigationTracked = false
    private var readyNavigationKvoTracked = false
    private var readyNavigationCommitted = false
    private var acceptNextCommitAfterTermination = false
    private var kvoSawReloadStart = false
    private var kvoIsLoadingInvalidator: (() -> Void)?
    private var kvoEstimatedProgressInvalidator: (() -> Void)?
    private weak var kvoObservedWebView: AnyObject?
    private weak var pendingReloadNavigation: AnyObject?
    private var navigationCommitProxy: CapgoNavigationCommitProxy?
    private var reloadStartedAtWallMs: Double = 0
    private var reloadStartedAtMonoMs: Double = 0
    private var lastAcceptedPageToken: String?
    private var stalePageTokens = Set<String>()
    private let semaphoreWaitTestingLock = NSLock()
    private var didEnterSemaphoreWaitForTesting = false

    private var delayUpdateUtils: DelayUpdateUtils!
    private var nativeUpdatePromptCoordinator: NativeUpdatePromptCoordinator?

    /// Reads the plugin config, applies its defaults (`httpsOnly` is on, `builtinMinimum` and `persistCustomId` are
    /// off unless the app sets them) and starts the updater.
    override public func load() {
        let disableJSLogging = getConfig().getBoolean("disableJSLogging", false)
        // Forward native logs to JavaScript console via plugin listener (with bounded pre-listener buffering).
        if !disableJSLogging {
            logger.setJSLogListenerReady(false)
            logger.setJSLogHandler { [weak self] level, message in
                self?.notifyInternalListenersOnMain(Self.jsLogInternalEvent, data: ["level": level, "message": message])
            }
        } else {
            logger.setJSLogHandler(nil)
        }
        self.webViewStatsReporter = WebViewStatsReporter(implementation: implementation)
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
            let storedCustomId = (UserDefaults.standard.string(forKey: customIdDefaultsKey) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if !storedCustomId.isEmpty {
                implementation.customId = storedCustomId
                logger.info("Loaded persisted customId")
            }
        }
        #if CAPGO_UPDATER_ALLOW_MODIFY_URL
        persistModifyUrl = getConfig().getBoolean("persistModifyUrl", false)
        #endif
        allowManualBundleError = getConfig().getBoolean("allowManualBundleError", false)
        #if CAPGO_UPDATER_PREVIEW
        allowPreview = getConfig().getBoolean("allowPreview", false)
        #endif
        logger.info("init for device \(self.implementation.deviceID)")
        guard let rawVersionName = getConfig().getString("version", Bundle.main.versionName),
              !rawVersionName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            logger.error("Cannot get version name")
            // crash the app on purpose
            fatalError("Cannot get version name")
        }
        let versionName = rawVersionName.trimmingCharacters(in: .whitespacesAndNewlines)
        do {
            currentVersionNative = try CapgoSemanticVersion(versionName)
        } catch {
            logger.error("Cannot parse versionName \(versionName)")
        }
        currentBuildVersion = (Bundle.main.infoDictionary?["CFBundleVersion"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? "0"
        logger.info("version native \(self.currentVersionNative.description)")
        implementation.versionBuild = versionName
        let nativeBuildVersionChanged = self.hasNativeBuildVersionChanged()
        autoDeleteFailed = getConfig().getBoolean("autoDeleteFailed", true)
        autoDeletePrevious = getConfig().getBoolean("autoDeletePrevious", true)
        keepUrlPathAfterReload = getConfig().getBoolean("keepUrlPathAfterReload", false)
        syncKeepUrlPathFlag(enabled: keepUrlPathAfterReload)

        autoSplashscreen = getConfig().getBoolean("autoSplashscreen", false)
        autoSplashscreenLoader = getConfig().getBoolean("autoSplashscreenLoader", false)
        let splashscreenTimeoutValue = getConfig().getInt("autoSplashscreenTimeout", 10000)
        autoSplashscreenTimeout = max(0, splashscreenTimeoutValue)
        updateUrl = (getConfig().getString("updateUrl", CapacitorUpdaterPlugin.updateUrlDefault)
                        ?? CapacitorUpdaterPlugin.updateUrlDefault)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if let storedUpdateUrl = Self.persistedEndpoint(updateUrlDefaultsKey, enabled: persistModifyUrl) {
            updateUrl = storedUpdateUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            logger.info("Loaded persisted updateUrl")
        }
        configureAutoUpdateModeFromConfig()
        appReadyTimeout = max(1000, getConfig().getInt("appReadyTimeout", 10000))  // Minimum 1 second
        let rawResponseTimeout = getConfig().getInt("responseTimeout", 20)
        implementation.timeout = Double(rawResponseTimeout > 0 ? rawResponseTimeout : 20)
        implementation.allowHttpsToHttpRedirect = getConfig().getBoolean("allowHttpsToHttpRedirect", false)
        implementation.http3Enabled = getConfig().getBoolean("http3", true)
        implementation.httpsOnly = getConfig().getBoolean("httpsOnly", true)
        implementation.builtinMinimum = Self.builtinMinimum(from: getConfig())
        resetWhenUpdate = getConfig().getBoolean("resetWhenUpdate", true)
        implementation.preserveSavedPreviews = !resetWhenUpdate
        configureShakeMenu(getConfig())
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

        // Install logger before setPublicKey so stripped builds log the warning without nil IUO dereference.
        implementation.setLogger(logger)
        CryptoCipher.setLogger(logger)

        implementation.setPublicKey(Self.normalizedConfiguredPublicKey(getConfig().getString("publicKey")))
        implementation.notifyDownloadRaw = { [weak self] id, percent, ignoreMultipleOfTen, bundle in
            self?.notifyDownload(
                id: id,
                percent: percent,
                ignoreMultipleOfTen: ignoreMultipleOfTen,
                bundle: bundle
            )
        }
        implementation.notifyListeners = { [weak self] eventName, data in
            self?.notifyListenersOnMain(eventName, data: data)
        }
        implementation.pluginVersion = self.pluginVersion

        // Log public key prefix if encryption is enabled
        if let keyId = implementation.getKeyId(), !keyId.isEmpty {
            logger.info("Public key prefix: \(keyId)")
        }

        // Initialize DelayUpdateUtils
        self.delayUpdateUtils = DelayUpdateUtils(currentVersionNative: currentVersionNative, logger: logger)
        let config = (self.bridge?.viewController as? CAPBridgeViewController)?.instanceDescriptor().legacyConfig
        let bundleAppId = (Bundle.main.infoDictionary?["CFBundleIdentifier"] as? String ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let legacyConfigAppId = (config?["appId"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedFallbackAppId = (legacyConfigAppId?.isEmpty == false ? legacyConfigAppId : nil) ?? bundleAppId
        implementation.appId = (getConfig().getString("appId", resolvedFallbackAppId) ?? resolvedFallbackAppId)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if implementation.appId == "" {
            // crash the app on purpose it should not happen
            fatalError("appId is missing in capacitor.config.json or plugin config, and cannot be retrieved from the native app, please add it globally or in the plugin config")
        }
        #if CAPGO_UPDATER_PREVIEW
        if shouldClearPreviewSessionBecauseDisabled {
            clearPreviewSessionBecauseDisabled()
        }
        if previewSessionEnabled,
           let previewAppId = UserDefaults.standard.string(forKey: previewAppIdDefaultsKey)?
            .trimmingCharacters(in: .whitespacesAndNewlines),
           !previewAppId.isEmpty {
            replaceAppIdentity(previewAppId)
            logger.info("Using preview appId \(previewAppId)")
        }
        #else
        self.cleanupLegacySessionIfNeeded(nativeBuildVersionChanged: nativeBuildVersionChanged, resetOnUpdate: resetWhenUpdate)
        #endif
        logger.info("appId \(implementation.appId)")
        implementation.statsUrl = (getConfig().getString("statsUrl", CapacitorUpdaterPlugin.statsUrlDefault)
                                    ?? CapacitorUpdaterPlugin.statsUrlDefault)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        implementation.channelUrl = (getConfig().getString("channelUrl", CapacitorUpdaterPlugin.channelUrlDefault)
                                        ?? CapacitorUpdaterPlugin.channelUrlDefault)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if let storedStatsUrl = Self.persistedEndpoint(statsUrlDefaultsKey, enabled: persistModifyUrl) {
            implementation.statsUrl = storedStatsUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            logger.info("Loaded persisted statsUrl")
        }
        if let storedChannelUrl = Self.persistedEndpoint(channelUrlDefaultsKey, enabled: persistModifyUrl) {
            implementation.channelUrl = storedChannelUrl.trimmingCharacters(in: .whitespacesAndNewlines)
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
        var pendingChannel = DefaultChannelPreviewSnapshot.missing
        #if CAPGO_UPDATER_PREVIEW
        if !previewSessionEnabled,
           !defaultChannelCleanupMustRetry,
           self.hasPendingDefaultChannelPreviewSnapshot(),
           !self.restorePreviewPreviousDefaultChannel() {
            logger.warn("Default channel preview restore remains pending")
        }
        #else
        if !defaultChannelCleanupMustRetry {
            pendingChannel = self.restoreLegacyChannelSnapshotIfNeeded()
        }
        #endif

        let configDefaultChannel = (getConfig().getString("defaultChannel", "") ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        self.loadStartupChannel(configDefaultChannel: configDefaultChannel, pendingChannel: pendingChannel)
        let didResetCurrentBundle = self.resetStartupBundleAndReportAppLaunchStart(
            resetWhenUpdate: resetWhenUpdate,
            nativeBuildVersionChanged: nativeBuildVersionChanged
        )

        self.shareLaunchStateWithDownloads()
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

    private func notifyInternalListenersOnMain(_ eventName: String, data: [String: Any]) {
        let notify = {
            self.notifyListeners(eventName, data: data, retainUntilConsumed: false)
        }
        if Thread.isMainThread {
            notify()
        } else {
            DispatchQueue.main.async {
                notify()
            }
        }
    }

    @objc override public func addListener(_ call: CAPPluginCall) {
        super.addListener(call)
        guard let eventName = call.getString("eventName") else {
            return
        }
        if eventName == Self.keepUrlPathInternalEvent {
            let enabled = self.keepUrlPathAfterReload
            DispatchQueue.main.async { [weak self] in
                self?.notifyInternalListenersOnMain(Self.keepUrlPathInternalEvent, data: ["enabled": enabled])
            }
        } else if eventName == Self.jsLogInternalEvent {
            DispatchQueue.main.async { [weak self] in
                self?.logger.flushBufferedJSLogsAndMarkReady()
            }
        }
    }

    @objc override public func removeAllListeners(_ call: CAPPluginCall?) {
        self.logger.setJSLogListenerReady(false)
        if let call {
            super.removeAllListeners(call)
        } else {
            self.eventListeners?.removeAllObjects()
        }
    }

    func emitWindowJSEvent(eventName: String, data: String) {
        self.bridge?.triggerWindowJSEvent(eventName: eventName, data: data)
    }

    func replayKeepUrlPathWindowEvent(enabled: Bool) {
        let data = enabled ? "{\"detail\":{\"enabled\":true}}" : "{\"detail\":{\"enabled\":false}}"
        if Thread.isMainThread {
            self.emitWindowJSEvent(eventName: "CapacitorUpdaterKeepUrlPathAfterReload", data: data)
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.emitWindowJSEvent(eventName: "CapacitorUpdaterKeepUrlPathAfterReload", data: data)
            }
        }
    }

    private func syncKeepUrlPathFlag(enabled: Bool) {
        let data = enabled ? "{\"detail\":{\"enabled\":true}}" : "{\"detail\":{\"enabled\":false}}"
        DispatchQueue.main.async { [weak self] in
            self?.notifyInternalListenersOnMain(Self.keepUrlPathInternalEvent, data: ["enabled": enabled])
            self?.emitWindowJSEvent(eventName: "CapacitorUpdaterKeepUrlPathAfterReload", data: data)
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

    func loadStartupChannel(
        configDefaultChannel: String,
        pendingChannel: DefaultChannelPreviewSnapshot,
        defaults: UserDefaults = .standard
    ) {
        let defaultChannelPersistenceDisabled = !persistDefaultChannelOnReinstall
        let storedDefaultChannel = defaults.string(forKey: defaultChannelDefaultsKey)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let stateFile = self.defaultChannelStateFile()
        let state = stateFile.map { self.defaultChannelState(file: $0) }
        if defaultChannelCleanupMustRetry {
            implementation.defaultChannel = configDefaultChannel
            logger.warn("Using configured defaultChannel until persisted cleanup can retry")
        } else if pendingChannel == .unreadable {
            implementation.defaultChannel = configDefaultChannel
            logger.warn("Using configured defaultChannel until the live snapshot can be read")
        } else if case let .snapshot(liveChannel) = pendingChannel {
            implementation.defaultChannel = liveChannel?.trimmingCharacters(in: .whitespacesAndNewlines) ?? configDefaultChannel
        } else if let state = state, state.exists, state.isReadable {
            let normalizedStateChannel = state.channel?.trimmingCharacters(in: .whitespacesAndNewlines)
            self.reconcileDefaultChannelDefaults(with: normalizedStateChannel, defaults: defaults)
            implementation.defaultChannel = normalizedStateChannel ?? configDefaultChannel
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
            self.defaultChannelStateGeneration &+= 1
            self.latestCommittedDefaultChannelSnapshot = self.captureDefaultChannelStateSnapshotWithoutLock()
            return true
        } catch {
            logger.warn("Cannot persist cleared default channel state: \(error.localizedDescription)")
            return false
        }
    }

    func defaultChannelStateFile() -> URL? {
        if let override = defaultChannelStateFileOverrideForTesting {
            return override
        }
        return FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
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
            guard let rawChannel = String(data: data, encoding: .utf8) else {
                logger.warn("Cannot decode persisted default channel state")
                return (true, nil, false)
            }
            return (true, rawChannel.trimmingCharacters(in: .whitespacesAndNewlines), true)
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
        return self.persistDefaultChannelStateFromDefaultsWithoutLock(stateFile: stateFile)
    }

    #if CAPGO_UPDATER_PREVIEW
    // Close the live write window before reading the channel for the preview snapshot.
    func beginPreviewChannelTransition() -> Bool {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        guard !preparingPreviewChannel else { return false }
        preparingPreviewChannel = true
        channelIdentityGeneration &+= 1
        return true
    }

    func finishPreviewChannelTransition() {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        preparingPreviewChannel = false
        channelIdentityGeneration &+= 1
    }
    #endif

    func replaceAppIdentity(_ appId: String) {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        guard implementation.appId != appId else { return }
        channelIdentityGeneration &+= 1
        implementation.appId = appId
    }

    func channelChangeWriter(defaults: UserDefaults = .standard) -> (String?, String) -> Bool {
        channelAssignment(defaults: defaults).persist
    }

    // Capture one identity for both the outgoing request and its eventual local commit.
    func channelAssignment(
        stateFile: URL? = nil,
        defaults: UserDefaults = .standard
    ) -> (requestAppId: () -> String?, persist: (String?, String) -> Bool) {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        let appId = implementation.appId
        let generation = channelIdentityGeneration
        let preview = previewSessionEnabled
        // The outgoing preview page may still be running while the live app reloads.
        let accepted = !preparingPreviewChannel && (preview || !implementation.previewSession)
        let requestAppId = { [weak self] () -> String? in
            guard let self else { return nil }
            self.defaultChannelStateLock.lock()
            defer { self.defaultChannelStateLock.unlock() }
            guard accepted, !self.preparingPreviewChannel, generation == self.channelIdentityGeneration,
                  appId == self.implementation.appId,
                  preview == (self.previewSessionEnabled || self.implementation.previewSession) else { return nil }
            return appId
        }
        let persist = { [weak self] (channel: String?, configured: String) -> Bool in
            guard let self else { return false }
            self.defaultChannelStateLock.lock()
            defer { self.defaultChannelStateLock.unlock() }
            guard requestAppId() != nil else {
                self.logger.warn("Skipping channel change because the app or preview session changed")
                return false
            }
            guard self.persistExplicitChannelChange(channel, preview: preview, stateFile: stateFile, defaults: defaults) else { return false }
            self.reconcileDefaultChannelDefaults(with: channel, defaults: defaults)
            if channel != nil { defaults.set(true, forKey: self.defaultChannelFromSetChannelDefaultsKey) }
            defaults.synchronize()
            self.implementation.defaultChannel = channel ?? configured
            self.defaultChannelStateGeneration &+= 1
            self.latestCommittedDefaultChannelSnapshot = self.captureDefaultChannelStateSnapshotWithoutLock()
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

    private func persistExplicitChannelChange(
        _ channel: String?,
        preview: Bool,
        stateFile: URL?,
        defaults: UserDefaults
    ) -> Bool {
        guard let stateFile = stateFile ?? self.defaultChannelStateFile() else { return false }
        do {
            if preview {
                try self.persistDefaultChannelStateWithoutLock(channel: channel, file: stateFile)
                return true
            }
            guard let snapshot = self.defaultChannelPreviewSnapshotFile() else { return false }
            // Replace pending recovery first so an interruption cannot restore a stale choice.
            let pending = self.hasRecoverableChannelWithoutLock(snapshot, defaults: defaults)
            if pending {
                try self.persistDefaultChannelPreviewSnapshotWithoutLock(channel: channel, isValid: true, file: snapshot)
            }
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
            }
            defaults.removeObject(forKey: previewPreviousDefaultChannelDefaultsKey)
            defaults.removeObject(forKey: previewPreviousDefaultChannelWasSetDefaultsKey)
            return true
        } catch {
            logger.warn("Cannot save channel choice: \(error.localizedDescription)")
            return false
        }
    }

    private func persistDefaultChannelStateFromDefaultsWithoutLock(stateFile: URL) -> Bool {
        let normalizedDefaultsChannel = UserDefaults.standard.string(forKey: defaultChannelDefaultsKey)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        do {
            try self.persistDefaultChannelStateWithoutLock(
                channel: normalizedDefaultsChannel,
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
            return UserDefaults.standard.string(forKey: defaultChannelDefaultsKey)?
                .trimmingCharacters(in: .whitespacesAndNewlines)
        }
        return self.persistedDefaultChannel(stateFile: file)
    }

    func persistedDefaultChannel(stateFile: URL) -> String? {
        let state = self.defaultChannelState(file: stateFile)
        if state.exists {
            if state.isReadable {
                return state.channel?.trimmingCharacters(in: .whitespacesAndNewlines)
            }
            if !persistDefaultChannelOnReinstall {
                return nil
            }
        }
        return UserDefaults.standard.string(forKey: defaultChannelDefaultsKey)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    func reconcileDefaultChannelDefaults(with channel: String?, defaults: UserDefaults = .standard) {
        if let channel = channel {
            defaults.set(channel, forKey: defaultChannelDefaultsKey)
        } else {
            defaults.removeObject(forKey: defaultChannelDefaultsKey)
            defaults.removeObject(forKey: defaultChannelFromSetChannelDefaultsKey)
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
            let directory = file.deletingLastPathComponent()
            try fileManager.createDirectory(at: directory, withIntermediateDirectories: true)
            var isDirectory: ObjCBool = false
            if fileManager.fileExists(atPath: file.path, isDirectory: &isDirectory), isDirectory.boolValue {
                throw NSError(
                    domain: NSCocoaErrorDomain,
                    code: NSFileWriteUnknownError,
                    userInfo: [NSLocalizedDescriptionKey: "Cannot overwrite directory at \(file.path)"]
                )
            }
            let tempFile = directory.appendingPathComponent(".\(file.lastPathComponent).\(UUID().uuidString).tmp")
            do {
                try data.write(to: tempFile, options: .atomic)
                var resourceValues = URLResourceValues()
                resourceValues.isExcludedFromBackup = true
                var mutableTempFile = tempFile
                try mutableTempFile.setResourceValues(resourceValues)
                if fileManager.fileExists(atPath: file.path) {
                    _ = try fileManager.replaceItemAt(file, withItemAt: tempFile)
                } else {
                    try fileManager.moveItem(at: tempFile, to: file)
                }
            } catch {
                try? fileManager.removeItem(at: tempFile)
                throw error
            }
            return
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
        appHealthTracker.startSession(isForeground: !self.appInBackground)

        // Check if app was recently installed/updated BEFORE cleanup updates the stored native build version.
        self.wasRecentlyInstalledOrUpdated = self.checkIfRecentlyInstalledOrUpdated()
        if nativeBuildVersionChanged {
            // A new native build may fix what made the bundle fail: let auto-update offer it again.
            self.implementation.clearFailedActivation()
        }
        #if CAPGO_UPDATER_PREVIEW
        if nativeBuildVersionChanged {
            self.clearPreviewSessionForNativeBuildChange(resetOnUpdate: resetWhenUpdate)
        }
        self.leavePreviewSessionForLaunchURLIfNeeded()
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
            var cleanupTaskExpired = false
            let endCleanupBackgroundTask = {
                bgTaskLock.lock()
                let taskToEnd = cleanupBackgroundTask
                cleanupBackgroundTask = .invalid
                bgTaskLock.unlock()
                if taskToEnd != .invalid {
                    UIApplication.shared.endBackgroundTask(taskToEnd)
                }
            }
            let startedTask = UIApplication.shared.beginBackgroundTask(withName: "CapgoBundleCleanup") {
                bgTaskLock.lock()
                cleanupTaskExpired = true
                let taskToEnd = cleanupBackgroundTask
                cleanupBackgroundTask = .invalid
                bgTaskLock.unlock()
                if taskToEnd != .invalid {
                    UIApplication.shared.endBackgroundTask(taskToEnd)
                }
            }
            bgTaskLock.lock()
            let expiredImmediately = cleanupTaskExpired
            if !expiredImmediately {
                cleanupBackgroundTask = startedTask
            }
            bgTaskLock.unlock()
            if expiredImmediately && startedTask != .invalid {
                UIApplication.shared.endBackgroundTask(startedTask)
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
                    autoreleasepool {
                        self.logger.info("Deleting obsolete bundle: \(version.getId())")
                        let deleted = self.implementation.delete(id: version.getId())
                        if !deleted {
                            self.logger.error("Delete failed, id \(version.getId()) doesn't exist")
                        }
                    }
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

    /// Delivers an event to its own listeners, then to `updaterEvent` listeners as `{ type, data }`.
    ///
    /// CAPPlugin's listener storage is not thread-safe (ionic-team/capacitor#8157), so every
    /// event this plugin emits goes through the main thread. Calls already on main stay synchronous.
    private func notifyListenersOnMain(_ eventName: String, data: [String: Any]?, retainUntilConsumed: Bool = false) {
        let notify = {
            self.notifyListeners(eventName, data: data, retainUntilConsumed: retainUntilConsumed)
            if CapacitorUpdaterPlugin.shouldForwardToUpdaterEvent(eventName) {
                self.notifyListeners(
                    CapacitorUpdaterPlugin.updaterEvent,
                    data: CapacitorUpdaterPlugin.updaterEventPayload(eventName: eventName, data: data),
                    retainUntilConsumed: retainUntilConsumed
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

    static func normalizedConfiguredPublicKey(_ rawPublicKey: String?) -> String {
        guard let rawPublicKey, !rawPublicKey.isEmpty else {
            return ""
        }
        let trimmed = rawPublicKey.trimmingCharacters(in: .whitespacesAndNewlines)
        // Preserve an explicitly configured blank value so setPublicKey rejects it instead of silently disabling encryption.
        return trimmed.isEmpty ? rawPublicKey : trimmed
    }

    static func validatedHttpEndpointUrl(_ rawValue: String) -> URL? {
        let trimmed = rawValue.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              let url = URL(string: trimmed),
              let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              let host = url.host,
              !host.isEmpty else {
            return nil
        }
        return url
    }

    static func isHttpsUrl(_ value: String) -> Bool {
        guard let url = validatedHttpEndpointUrl(value) else {
            return false
        }
        return url.scheme?.lowercased() == "https"
    }

    enum EndpointValidationResult {
        case valid(URL)
        case invalid
        case insecure(String)
    }

    func validateNetworkEndpointUrl(_ rawValue: String) -> EndpointValidationResult {
        let trimmed = rawValue.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = Self.validatedHttpEndpointUrl(trimmed) else {
            return .invalid
        }
        if implementation.httpsOnly && url.scheme?.lowercased() != "https" {
            return .insecure("httpsOnly is enabled and \(trimmed) is not https")
        }
        return .valid(url)
    }

    #if CAPGO_UPDATER_ALLOW_MODIFY_URL
    /// Validates a network endpoint URL passed to a runtime URL setter.
    private func validateModifiedEndpointUrl(
        _ rawUrl: String,
        allowEmpty: Bool = false,
        call: CAPPluginCall,
        method: String
    ) -> String? {
        let url = rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        if url.isEmpty {
            if allowEmpty {
                return ""
            }
            logger.error("\(method) called with invalid url")
            call.reject("Invalid url")
            return nil
        }
        switch validateNetworkEndpointUrl(url) {
        case .valid:
            return url
        case .invalid:
            logger.error("\(method) called with invalid url")
            call.reject("Invalid url")
            return nil
        case let .insecure(message):
            logger.error("\(method): \(message)")
            call.reject(message)
            return nil
        }
    }

    private func persistModifiedUrl(_ url: String, key: String, label: String, call: CAPPluginCall) -> Bool {
        guard persistModifyUrl else {
            return true
        }
        let previousValue = UserDefaults.standard.object(forKey: key)
        UserDefaults.standard.set(url, forKey: key)
        guard UserDefaults.standard.synchronize() else {
            if let previousValue {
                UserDefaults.standard.set(previousValue, forKey: key)
            } else {
                UserDefaults.standard.removeObject(forKey: key)
            }
            UserDefaults.standard.synchronize()
            logger.error("Failed to persist \(label)")
            call.reject("Failed to persist \(label)")
            return false
        }
        return true
    }
    #endif

    #if CAPGO_UPDATER_ALLOW_MODIFY_URL
    @objc func setUpdateUrl(_ call: CAPPluginCall) {
        if !getConfig().getBoolean("allowModifyUrl", false) {
            logger.error("setUpdateUrl called without allowModifyUrl")
            call.reject("setUpdateUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it")
            return
        }
        guard let rawUrl = call.getString("url") else {
            logger.error("setUpdateUrl called without url")
            call.reject("setUpdateUrl called without url")
            return
        }
        guard let url = validateModifiedEndpointUrl(rawUrl, allowEmpty: false, call: call, method: "setUpdateUrl") else {
            return
        }
        guard persistModifiedUrl(url, key: updateUrlDefaultsKey, label: "updateUrl", call: call) else {
            return
        }
        self.updateUrl = url
        self.checkForUpdateAfterDelay()
        call.resolve()
    }
    #endif

    func getUpdateUrl() -> String {
        return updateUrl
    }

    #if CAPGO_UPDATER_ALLOW_MODIFY_URL
    @objc func setStatsUrl(_ call: CAPPluginCall) {
        if !getConfig().getBoolean("allowModifyUrl", false) {
            logger.error("setStatsUrl called without allowModifyUrl")
            call.reject("setStatsUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it")
            return
        }
        guard let rawUrl = call.getString("url") else {
            logger.error("setStatsUrl called without url")
            call.reject("setStatsUrl called without url")
            return
        }
        guard let url = validateModifiedEndpointUrl(rawUrl, allowEmpty: true, call: call, method: "setStatsUrl") else {
            return
        }
        guard persistModifiedUrl(url, key: statsUrlDefaultsKey, label: "statsUrl", call: call) else {
            return
        }
        self.implementation.statsUrl = url
        call.resolve()
    }

    @objc func setChannelUrl(_ call: CAPPluginCall) {
        if !getConfig().getBoolean("allowModifyUrl", false) {
            logger.error("setChannelUrl called without allowModifyUrl")
            call.reject("setChannelUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it")
            return
        }
        guard let rawUrl = call.getString("url") else {
            logger.error("setChannelUrl called without url")
            call.reject("setChannelUrl called without url")
            return
        }
        guard let url = validateModifiedEndpointUrl(rawUrl, allowEmpty: false, call: call, method: "setChannelUrl") else {
            return
        }
        guard persistModifiedUrl(url, key: channelUrlDefaultsKey, label: "channelUrl", call: call) else {
            return
        }
        self.implementation.channelUrl = url
        call.resolve()
    }
    #endif

    @objc func getBuiltinVersion(_ call: CAPPluginCall) {
        call.resolve(["version": implementation.versionBuild])
    }

    @objc func getDeviceId(_ call: CAPPluginCall) {
        call.resolve(["deviceId": implementation.deviceID])
    }

    @objc func getPluginVersion(_ call: CAPPluginCall) {
        call.resolve(["version": self.pluginVersion])
    }

    private func manifestOptions(_ call: CAPPluginCall) -> [Any]? {
        // Capacitor's JSArray cast can reject nested NSDictionary entries from the bridge.
        call.options["manifest"] as? [Any]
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

    private struct ValidatedDownloadDescriptor {
        let descriptor: VersionDownloadDescriptor
        let validatedManifest: [ManifestEntry]?
    }

    private struct ValidatedManifestStructure {
        let resolvedTargets: [URL]
        let rawHashes: [String]
        let firstStructuralError: Error?
    }

    private func validateManifestEntryStructure(_ manifestEntries: [ManifestEntry]) -> ValidatedManifestStructure {
        let syntheticRoot = URL(fileURLWithPath: "/capgo-manifest-root")
        var seenTargets = Set<String>()
        var resolvedTargets: [URL] = []
        resolvedTargets.reserveCapacity(manifestEntries.count)
        var rawHashes: [String] = []
        rawHashes.reserveCapacity(manifestEntries.count)

        for entry in manifestEntries {
            guard let fileName = entry.file_name,
                  let downloadUrl = entry.download_url else {
                let error = NSError(
                    domain: "ManifestEntryError",
                    code: 1,
                    userInfo: [NSLocalizedDescriptionKey: "Manifest entry is missing file_name or download_url"]
                )
                return ValidatedManifestStructure(resolvedTargets: resolvedTargets, rawHashes: rawHashes, firstStructuralError: error)
            }
            guard URL(string: downloadUrl) != nil else {
                let error = NSError(
                    domain: "ManifestDownloadError",
                    code: 1,
                    userInfo: [NSLocalizedDescriptionKey: "Invalid manifest download URL for file \(fileName): \(downloadUrl)"]
                )
                return ValidatedManifestStructure(resolvedTargets: resolvedTargets, rawHashes: rawHashes, firstStructuralError: error)
            }
            guard let entryFileHash = entry.file_hash, !entryFileHash.isEmpty else {
                let error = NSError(
                    domain: "ManifestEntryError",
                    code: 2,
                    userInfo: [NSLocalizedDescriptionKey: "Manifest entry is missing file_hash for \(fileName)"]
                )
                return ValidatedManifestStructure(resolvedTargets: resolvedTargets, rawHashes: rawHashes, firstStructuralError: error)
            }
            // Append hash before path/duplicate checks so checksum validation preserves exact serial error order.
            rawHashes.append(entryFileHash)
            let targetFile: URL
            do {
                targetFile = try CapgoUpdater.resolveManifestTargetPath(baseDirectory: syntheticRoot, fileName: fileName)
            } catch {
                return ValidatedManifestStructure(resolvedTargets: resolvedTargets, rawHashes: rawHashes, firstStructuralError: error)
            }
            guard CapgoUpdater.rememberManifestTarget(&seenTargets, targetFile: targetFile) else {
                let error = NSError(
                    domain: "ManifestEntryError",
                    code: 3,
                    userInfo: [NSLocalizedDescriptionKey: "Duplicate manifest target path for \(fileName)"]
                )
                return ValidatedManifestStructure(resolvedTargets: resolvedTargets, rawHashes: rawHashes, firstStructuralError: error)
            }
            resolvedTargets.append(targetFile)
        }
        return ValidatedManifestStructure(resolvedTargets: resolvedTargets, rawHashes: rawHashes, firstStructuralError: nil)
    }

    private func validateAndBuildDownloadDescriptor(
        url: URL?,
        version: String,
        sessionKey: String,
        expectedZipChecksum: String,
        manifestEntries: [ManifestEntry]?
    ) throws -> ValidatedDownloadDescriptor {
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
            guard !manifestEntries.isEmpty else {
                throw NSError(
                    domain: "ManifestEntryError",
                    code: 4,
                    userInfo: [
                        NSLocalizedDescriptionKey: "Manifest cannot be empty"
                    ]
                )
            }
            for entry in manifestEntries {
                if let downloadUrl = entry.download_url, let entryUrl = URL(string: downloadUrl) {
                    try self.implementation.assertAllowedScheme(entryUrl)
                }
            }

            let structure = validateManifestEntryStructure(manifestEntries)
            let publicKey = self.implementation.publicKey
            let decryptedChecksums: [CryptoCipher.BundleChecksum]
            if !publicKey.isEmpty {
                // Decrypt all collected hashes (including the entry that hit a path/duplicate error) first
                // so earlier or same-entry checksum errors take precedence over path/duplicate errors,
                // matching serial validation order.
                decryptedChecksums = try CryptoCipher.decryptBundleChecksums(
                    checksums: structure.rawHashes,
                    publicKey: publicKey
                )
            } else {
                decryptedChecksums = structure.rawHashes.map { CryptoCipher.BundleChecksum(plain: $0, ciphertext: nil) }
            }

            if let firstStructuralError = structure.firstStructuralError {
                throw firstStructuralError
            }

            var entries: [ManifestFingerprintEntry] = []
            entries.reserveCapacity(manifestEntries.count)
            var validatedManifest: [ManifestEntry] = []
            validatedManifest.reserveCapacity(manifestEntries.count)

            for index in 0..<manifestEntries.count {
                let entry = manifestEntries[index]
                let signed = decryptedChecksums[index]
                entries.append(
                    ManifestFingerprintEntry(
                        targetPath: structure.resolvedTargets[index].standardizedFileURL.path,
                        fileHash: signed.plain
                    )
                )
                validatedManifest.append(
                    ManifestEntry(
                        file_name: entry.file_name,
                        file_hash: entry.file_hash,
                        download_url: entry.download_url,
                        predecryptedChecksum: signed,
                        predecryptedForPublicKey: publicKey
                    )
                )
            }

            entries.sort {
                if $0.targetPath != $1.targetPath {
                    return $0.targetPath < $1.targetPath
                }
                return $0.fileHash < $1.fileHash
            }
            return ValidatedDownloadDescriptor(
                descriptor: .manifest(entries: entries, sessionKey: normalizedSessionKey),
                validatedManifest: validatedManifest
            )
        }

        guard let zipUrl = url else {
            throw makeUpdaterError("Invalid download URL")
        }
        try self.implementation.assertAllowedScheme(zipUrl)
        return ValidatedDownloadDescriptor(
            descriptor: .zip(expectedChecksum: expectedZipChecksum, sessionKey: normalizedSessionKey),
            validatedManifest: nil
        )
    }

    /// Only matching waiters need the source after a failure. Share the leader's sorted
    /// identity across waiters without holding downloadLock or retaining the plugin.
    private final class DownloadSourceIdentity {
        private let lock = NSLock()
        private let compute: () -> String
        private var cached: String?

        init(compute: @escaping () -> String) {
            self.compute = compute
        }

        var value: String {
            lock.lock()
            defer { lock.unlock() }
            if let cached { return cached }
            let identity = compute()
            cached = identity
            return identity
        }
    }

    private static func downloadSourceIdentity(url: URL?, manifestEntries: [ManifestEntry]?) -> DownloadSourceIdentity {
        DownloadSourceIdentity {
            if let manifestEntries = manifestEntries {
                let urls = manifestEntries
                    .map { "\($0.file_name ?? "")=\($0.download_url ?? "")" }
                    .sorted()
                return "manifest:\(urls.joined(separator: "\n"))"
            }
            return "zip:\(url?.absoluteString ?? "")"
        }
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
        let matchingBundles: [BundleInfo]
        let diskMatch: BundleInfo?
        let registryMatch: BundleInfo?
        let existing: BundleInfo?
        let retainedErrorBundle: BundleInfo?
        let recordedFingerprint: CompletedDownloadFingerprint?
    }

    /// Reads the in-flight slot, the stored bundles for `version` (disk and registry fallback) and the recorded
    /// manifest fingerprint under `downloadLock`. A leader records its fingerprint before releasing its slot under
    /// the same lock, so a bundle seen here without an in-flight slot can never be a half-published in-process download.
    private func snapshotVersionDownloadState(
        version: String,
        requestedManifest: [ManifestFingerprintEntry]?
    ) -> VersionDownloadSnapshot {
        let key = version.trimmingCharacters(in: .whitespacesAndNewlines)
        self.downloadLock.lock()
        defer { self.downloadLock.unlock() }
        let inFlight = !key.isEmpty && self.inFlightDownloadsByVersion[key] != nil
        let matchingBundles = self.implementation.getBundleInfosByVersionName(version: version)
        let diskMatch = matchingBundles.first
        let registryMatch = diskMatch == nil
            ? self.implementation.findRegistryBundleByVersionName(version: version)
            : nil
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
        let existing = matchingManifestCopy ?? diskMatch
        let recordedFingerprint = existing.flatMap { self.completedDownloadFingerprintsByBundleId[$0.getId()] }
        return VersionDownloadSnapshot(
            inFlight: inFlight,
            matchingBundles: matchingBundles,
            diskMatch: diskMatch,
            registryMatch: registryMatch,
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
                if !candidate.getChecksum().isEmpty && candidate.getChecksum().lowercased() == expectedZipChecksum.lowercased() {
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
        sourceIdentity: DownloadSourceIdentity,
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
                            if !retriedAfterDifferentSourceFailure && existing.sourceIdentity.value != sourceIdentity.value {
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

    func fallbackMeetsVersionFloor(_ fallback: BundleInfo) -> Bool {
        if fallback.isBuiltin() {
            return true
        }
        return (try? self.implementation.requireVersionNotBelowBuiltin(fallback.getVersionName())) != nil
    }

    func downloadBundle(urlString: String?, version: String, sessionKey: String, checksum rawChecksum: String, manifestEntries: [ManifestEntry]?) throws -> BundleInfo {
        let parsedUrl = urlString.flatMap { URL(string: $0) }
        if manifestEntries == nil && parsedUrl == nil {
            throw makeUpdaterError("Invalid download URL")
        }

        if let manifestEntries = manifestEntries, manifestEntries.isEmpty {
            throw NSError(
                domain: "ManifestEntryError",
                code: 4,
                userInfo: [
                    NSLocalizedDescriptionKey: "Manifest cannot be empty"
                ]
            )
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

        let validated = try self.validateAndBuildDownloadDescriptor(
            url: parsedUrl,
            version: version,
            sessionKey: sessionKey,
            expectedZipChecksum: expectedChecksum,
            manifestEntries: manifestEntries
        )
        let descriptor = validated.descriptor
        let validatedManifest = validated.validatedManifest
        let sourceIdentity = Self.downloadSourceIdentity(url: parsedUrl, manifestEntries: manifestEntries)

        let (next, coalesced) = try self.coalesceVersionDownload(
            version: version,
            descriptor: descriptor,
            sourceIdentity: sourceIdentity
        ) {
            if let manifestEntries = validatedManifest ?? manifestEntries {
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
            if next.getChecksum().lowercased() != expectedChecksum.lowercased() {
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
                if !Self.isInsufficientDiskSpaceError(error) {
                    self.implementation.sendStats(action: "download_fail")
                }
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

    private func reloadServerBasePathAtomically(path: String, capBridge: CAPBridgeProtocol) -> WKNavigation? {
        var navigation: WKNavigation?
        Self.reloadServerBasePathAtomically(
            path: path,
            serverURL: capBridge.config.serverURL,
            setServerBasePath: { capBridge.setServerBasePath($0) },
            loadRequest: { navigation = capBridge.webView?.load($0) }
        )
        return navigation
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
        let trackingMode = self.installNavigationCommitProxyIfNeeded(webView: vc.webView)
        self.logger.setJSLogListenerReady(false)
        self.armReadyGuard(trackingMode: trackingMode)
        let pendingNavigation: WKNavigation?
        if self.keepUrlPathAfterReload {
            if let currentURL = vc.webView?.url {
                capBridge.setServerBasePath(dest.path)
                var urlComponents = URLComponents(url: capBridge.config.serverURL, resolvingAgainstBaseURL: false)!
                urlComponents.path = currentURL.path
                urlComponents.query = currentURL.query
                urlComponents.fragment = currentURL.fragment
                if let finalUrl = urlComponents.url {
                    pendingNavigation = vc.webView?.load(URLRequest(url: finalUrl))
                } else {
                    self.logger.error("Unable to build final URL when keeping path after reload; falling back to base path")
                    pendingNavigation = self.reloadServerBasePathAtomically(path: dest.path, capBridge: capBridge)
                }
            } else {
                self.logger.error("vc.webView?.url is null? Falling back to base path reload.")
                pendingNavigation = self.reloadServerBasePathAtomically(path: dest.path, capBridge: capBridge)
            }
        } else {
            pendingNavigation = self.reloadServerBasePathAtomically(path: dest.path, capBridge: capBridge)
        }
        self.recordPendingReloadNavigation(pendingNavigation)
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

    /// Kept for apps that call the native API. Use `reloadCurrentBundle()`.
    @available(*, deprecated, renamed: "reloadCurrentBundle")
    public func _reload() -> Bool {
        reloadCurrentBundle()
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

    /// Reloads the app, rejecting an incompatible pending bundle with VERSION_BELOW_NATIVE and clearing it from the queue.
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
                    if self.implementation.clearNextBundleIfMatches(bundleId: next.getId(), recordBelowFloorRejection: true) {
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
            self.restoreResetStateKeepingAppQueue(previousState, appChangedQueue: self.queuedBundleGeneration != stagedQueueGeneration)
            self.nextBundleLock.unlock()
            self.restoreLiveBundleStateAfterFailedReload()
            logger.error("Reload failed after applying pending bundle: \(next.toString())")
            call.reject("Reload failed after applying pending bundle")
            return
        }
        self.nextBundleLock.unlock()

        if self.reloadCurrentBundle() {
            #if CAPGO_UPDATER_PREVIEW
            self.showPreviewSessionNoticeIfNeeded()
            #endif
            call.resolve()
        } else {
            logger.error("Reload failed")
            call.reject("Reload failed")
        }
    }

    private func isQueuedBundleInstallable(_ bundle: BundleInfo) -> Bool {
        bundle.isBuiltin() || (
            !bundle.isUnknown()
                && !bundle.getId().isEmpty
                && !bundle.isErrorStatus()
                && !bundle.isDeleted()
                && !bundle.isDeleting()
                && self.implementation.canSet(bundle: bundle)
                && (try? self.implementation.requireVersionNotBelowBuiltin(bundle.getVersionName())) != nil
        )
    }

    private func queueBundleForNextBackgroundInstall(
        _ next: BundleInfo,
        preservingAppQueueSince expectedQueueGeneration: UInt64? = nil
    ) -> QueueNextBundleResult {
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
        if let expectedQueueGeneration,
           self.queuedBundleGeneration != expectedQueueGeneration,
           let queued = self.implementation.getNextBundle(),
           !queued.isUnknown(),
           !queued.getId().isEmpty,
           queued.getId() != next.getId() {
            let latestQueued = queued.isBuiltin() ? queued : self.implementation.getBundleInfo(id: queued.getId())
            if self.isQueuedBundleInstallable(latestQueued) {
                self.nextBundleLock.unlock()
                self.logger.info("Keeping next bundle \(latestQueued.getId()) queued by the app while \(next.getId()) was downloading.")
                return .keptAppQueue
            }
        }
        let didSetNext = self.implementation.setNextBundle(next: next.getId())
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
    func restoreResetStateKeepingAppQueue(_ previousState: CapgoUpdater.ResetState, appChangedQueue: Bool) {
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

    func applyDownloadedBundleForDirectUpdate(_ next: BundleInfo) -> DirectUpdateResult {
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
        guard self.implementation.stagePendingReload(bundle: next) else {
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
        let keptAppQueue: Bool
        if appChangedQueue,
           let queued = self.implementation.getNextBundle(),
           !queued.isUnknown(),
           !queued.getId().isEmpty {
            keptAppQueue = true
        } else {
            keptAppQueue = false
        }
        self.nextBundleLock.unlock()
        self.restoreLiveBundleStateAfterFailedReload()
        if markedErrorDuringReload {
            logger.error("Bundle \(next.getId()) was marked as error during the direct update reload; restored the previous bundle.")
            return .rejectedError
        }
        logger.error("Direct update reload failed after staging bundle: \(next.toString())")
        return keptAppQueue ? .failedKeepingAppQueue : .failed
    }

    @objc func next(_ call: CAPPluginCall) {
        guard let rawId = call.getString("id") else {
            logger.error("Next called without id")
            call.reject("Next called without id")
            return
        }
        let id = rawId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !id.isEmpty else {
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
            self.implementation.clearFailedActivation()
            call.resolve(self.implementation.getBundleInfo(id: id).toJSON())
        }
    }

    func queueDownloadedBundleFromShakeMenu(_ bundle: BundleInfo) -> Bool {
        self.nextBundleLock.lock()
        defer { self.nextBundleLock.unlock() }
        let didSetNext = self.implementation.setNextBundle(next: bundle.getId())
        if didSetNext {
            self.queuedBundleGeneration &+= 1
        }
        return didSetNext
    }

    /// Restores a bundle's previous status when an activation wrote PENDING and its reload failed.
    /// Leaves a concurrent ERROR mark untouched. Call with nextBundleLock held.
    func restoreBundleStatusAfterFailedActivation(id: String, previousStatus: String) {
        guard id != BundleInfo.ID_BUILTIN, previousStatus != BundleStatus.PENDING.storedValue else {
            return
        }
        let currentInfo = self.implementation.getBundleInfo(id: id)
        guard !currentInfo.isUnknown(), currentInfo.getStatus() == BundleStatus.PENDING.storedValue else {
            return
        }
        _ = self.implementation.saveBundleInfo(id: id, bundle: currentInfo.setStatus(status: previousStatus))
    }

    func activateAndReloadBundleFromShakeMenu(_ bundle: BundleInfo) -> Bool {
        self.nextBundleLock.lock()
        let previousState = self.implementation.captureResetState()
        let previousBundleStatus = self.implementation.getBundleInfo(id: bundle.getId()).getStatus()
        guard self.implementation.set(bundle: bundle) else {
            self.nextBundleLock.unlock()
            return false
        }
        self.activeBundleGeneration &+= 1
        let stagedActiveGeneration = self.activeBundleGeneration
        let stagedQueueGeneration = self.queuedBundleGeneration
        self.implementation.clearNextBundleIfCurrent()
        self.nextBundleLock.unlock()

        guard self.reloadCurrentBundle() else {
            self.nextBundleLock.lock()
            let shouldRestore = self.activeBundleGeneration == stagedActiveGeneration
            if shouldRestore {
                self.restoreResetStateKeepingAppQueue(previousState, appChangedQueue: self.queuedBundleGeneration != stagedQueueGeneration)
                self.restoreBundleStatusAfterFailedActivation(id: bundle.getId(), previousStatus: previousBundleStatus)
            }
            self.nextBundleLock.unlock()
            if shouldRestore {
                self.restoreLiveBundleStateAfterFailedReload()
            }
            return false
        }

        self.nextBundleLock.lock()
        if self.activeBundleGeneration == stagedActiveGeneration {
            self.notifyBundleSet(bundle)
        }
        self.nextBundleLock.unlock()
        return true
    }

    @objc func set(_ call: CAPPluginCall) {
        guard let rawId = call.getString("id") else {
            logger.error("Set called without id")
            call.reject("Set called without id")
            return
        }
        let id = rawId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !id.isEmpty else {
            logger.error("Set called without id")
            call.reject("Set called without id")
            return
        }
        self.nextBundleLock.lock()
        let previousState = self.implementation.captureResetState()
        let previousBundleStatus = self.implementation.getBundleInfo(id: id).getStatus()
        let res = implementation.set(id: id)
        var stagedActiveGeneration: UInt64 = 0
        var stagedQueueGeneration: UInt64 = 0
        if res {
            self.activeBundleGeneration &+= 1
            stagedActiveGeneration = self.activeBundleGeneration
            stagedQueueGeneration = self.queuedBundleGeneration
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
        #if CAPGO_UPDATER_PREVIEW
        let isPreview = self.previewSessionEnabled
        #else
        let isPreview = false
        #endif
        let bundle = self.implementation.getBundleInfo(id: id)
        let reloaded: Bool
        #if CAPGO_UPDATER_PREVIEW
        reloaded = isPreview ? self.reloadWithoutWaitingForAppReady() : self.reloadCurrentBundle()
        #else
        reloaded = self.reloadCurrentBundle()
        #endif
        if !reloaded {
            self.nextBundleLock.lock()
            let shouldRestore = self.activeBundleGeneration == stagedActiveGeneration
            if shouldRestore {
                self.restoreResetStateKeepingAppQueue(previousState, appChangedQueue: self.queuedBundleGeneration != stagedQueueGeneration)
                self.restoreBundleStatusAfterFailedActivation(id: id, previousStatus: previousBundleStatus)
            }
            self.nextBundleLock.unlock()
            if shouldRestore {
                self.restoreLiveBundleStateAfterFailedReload()
            }
            if isPreview {
                call.reject("Reload failed after setting preview bundle \(id)")
            } else {
                call.reject("Reload failed after setting bundle \(id)")
            }
            return
        }
        if !isPreview {
            self.implementation.clearFailedActivation()
        }
        self.nextBundleLock.lock()
        let isCurrentGeneration = self.activeBundleGeneration == stagedActiveGeneration
        if isCurrentGeneration {
            #if CAPGO_UPDATER_PREVIEW
            if isPreview {
                _ = self.recordPreviewBundle(bundle)
            }
            #endif
            self.notifyBundleSet(bundle)
        }
        self.nextBundleLock.unlock()
        #if CAPGO_UPDATER_PREVIEW
        self.showPreviewSessionNoticeIfNeeded()
        #endif
        call.resolve()
    }

    @objc func delete(_ call: CAPPluginCall) {
        guard let rawId = call.getString("id") else {
            logger.error("Delete called without id")
            call.reject("Delete called without id")
            return
        }
        let id = rawId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !id.isEmpty else {
            logger.error("Delete called without id")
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
        guard let rawId = call.getString("id") else {
            logger.error("setBundleError called without id")
            call.reject("setBundleError called without id")
            return
        }
        let id = rawId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !id.isEmpty else {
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
        let channel = call.getString("channel")?.trimmingCharacters(in: .whitespacesAndNewlines)
        let normalizedChannel = channel?.isEmpty == false ? channel : nil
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
            let url: URL
            switch self.validateNetworkEndpointUrl(self.getUpdateUrl()) {
            case let .valid(validUrl):
                url = validUrl
            case .invalid:
                self.rejectCall(call, message: "Invalid updateUrl")
                return
            case let .insecure(message):
                self.rejectCall(call, message: message)
                return
            }
            let res = self.implementation.getLatest(
                url: url,
                channel: normalizedChannel,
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
        guard let manifest = res.manifest, !manifest.isEmpty, let updateUrl = Self.validatedHttpEndpointUrl(self.getUpdateUrl()) else {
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
        DispatchQueue.global(qos: .userInitiated).async {
            let res = self.implementation.missingBundleFilesResult(manifest: manifest, sessionKey: sessionKey)
            self.resolveCall(call, data: res)
        }
    }

    @objc func getBundleDownloadSize(_ call: CAPPluginCall) {
        guard let manifest = manifestEntries(from: manifestOptions(call)) else {
            call.reject("getBundleDownloadSize called without manifest")
            return
        }
        let updateUrl: URL
        switch self.validateNetworkEndpointUrl(self.getUpdateUrl()) {
        case let .valid(validUrl):
            updateUrl = validUrl
        case .invalid:
            call.reject("getBundleDownloadSize called without valid updateUrl")
            return
        case let .insecure(message):
            call.reject(message)
            return
        }
        let version = call.getString("version")
        self.saveCallForAsyncHandling(call)
        DispatchQueue.global(qos: .userInitiated).async {
            let res = self.implementation.getBundleDownloadSize(updateUrl: updateUrl, version: version, manifest: manifest)
            self.resolveCall(call, data: res)
        }
    }

    public func triggerBackgroundUpdateCheck() -> String {
        guard Self.validatedHttpEndpointUrl(self.getUpdateUrl()) != nil else {
            logger.error("Error no url or wrong format")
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

    func captureDefaultChannelStateSnapshotWithoutLock() -> DefaultChannelStateSnapshot {
        DefaultChannelStateSnapshot(
            memoryChannel: self.implementation.defaultChannel,
            defaultsChannel: UserDefaults.standard.object(forKey: self.defaultChannelDefaultsKey),
            defaultsFromSetChannel: UserDefaults.standard.object(forKey: self.defaultChannelFromSetChannelDefaultsKey),
            generation: self.defaultChannelStateGeneration
        )
    }

    private func applyDefaultChannelStateSnapshotWithoutLock(_ snapshot: DefaultChannelStateSnapshot) {
        if let defaultsChannel = snapshot.defaultsChannel {
            UserDefaults.standard.set(defaultsChannel, forKey: self.defaultChannelDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.defaultChannelDefaultsKey)
        }
        if let defaultsFromSetChannel = snapshot.defaultsFromSetChannel {
            UserDefaults.standard.set(defaultsFromSetChannel, forKey: self.defaultChannelFromSetChannelDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: self.defaultChannelFromSetChannelDefaultsKey)
        }
        UserDefaults.standard.synchronize()
        self.implementation.defaultChannel = snapshot.memoryChannel
    }

    func captureDefaultChannelStateSnapshot() -> DefaultChannelStateSnapshot {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        return self.captureDefaultChannelStateSnapshotWithoutLock()
    }

    @discardableResult
    func restoreDefaultChannelStateSnapshot(_ snapshot: DefaultChannelStateSnapshot) -> Bool {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        guard self.defaultChannelStateGeneration == snapshot.generation else {
            logger.warn("Skipping stale default channel rollback because a newer channel update committed")
            return false
        }
        self.applyDefaultChannelStateSnapshotWithoutLock(snapshot)
        return true
    }

    /// Persists the local channel update under `defaultChannelStateLock`, bumping ownership on success.
    /// On persistence failure, rolls back to `previousState` only if this operation still owns the state;
    /// otherwise restores the latest committed channel state so a stale failure cannot overwrite a newer commit.
    func commitDefaultChannelStateFromDefaults(
        previousState: DefaultChannelStateSnapshot,
        stateFile: URL? = nil
    ) -> Bool {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        guard let targetFile = stateFile ?? self.defaultChannelStateFile() else {
            logger.warn("Cannot locate default channel state file")
            self.rollbackFailedDefaultChannelCommitWithoutLock(previousState: previousState)
            return false
        }
        guard self.persistDefaultChannelStateFromDefaultsWithoutLock(stateFile: targetFile) else {
            self.rollbackFailedDefaultChannelCommitWithoutLock(previousState: previousState)
            return false
        }
        self.defaultChannelStateGeneration &+= 1
        self.latestCommittedDefaultChannelSnapshot = self.captureDefaultChannelStateSnapshotWithoutLock()
        return true
    }

    private func rollbackFailedDefaultChannelCommitWithoutLock(previousState: DefaultChannelStateSnapshot) {
        if self.defaultChannelStateGeneration == previousState.generation {
            self.applyDefaultChannelStateSnapshotWithoutLock(previousState)
        } else if let latestCommitted = self.latestCommittedDefaultChannelSnapshot {
            logger.warn("Channel persistence failed after a newer channel change committed; keeping newer channel state")
            self.applyDefaultChannelStateSnapshotWithoutLock(latestCommitted)
        } else {
            logger.warn("Channel persistence failed after a newer channel change committed; skipping stale rollback")
        }
    }

    /// Atomically captures the pre-change snapshot, applies the in-memory and UserDefaults
    /// channel mutation, and persists the authoritative state file under `defaultChannelStateLock`.
    /// On persistence failure, rolls back to the snapshot captured inside the same critical section.
    @discardableResult
    func performLockedDefaultChannelCommit(
        _ applyLocalChange: () -> Void,
        stateFile: URL? = nil
    ) -> Bool {
        defaultChannelStateLock.lock()
        defer { defaultChannelStateLock.unlock() }
        let previousState = self.captureDefaultChannelStateSnapshotWithoutLock()
        applyLocalChange()
        guard let targetFile = stateFile ?? self.defaultChannelStateFile() else {
            logger.warn("Cannot locate default channel state file")
            self.applyDefaultChannelStateSnapshotWithoutLock(previousState)
            return false
        }
        guard self.persistDefaultChannelStateFromDefaultsWithoutLock(stateFile: targetFile) else {
            self.applyDefaultChannelStateSnapshotWithoutLock(previousState)
            return false
        }
        self.defaultChannelStateGeneration &+= 1
        self.latestCommittedDefaultChannelSnapshot = self.captureDefaultChannelStateSnapshotWithoutLock()
        return true
    }

    func getBooleanConfig(_ key: String, defaultValue: Bool) -> Bool {
        guard self.bridge != nil else {
            return defaultValue
        }
        return getConfig().getBoolean(key, defaultValue)
    }

    func getStringConfig(_ key: String, defaultValue: String) -> String {
        guard self.bridge != nil else {
            return defaultValue
        }
        return getConfig().getString(key, defaultValue) ?? defaultValue
    }

    func configuredDefaultChannel() -> String {
        self.getStringConfig("defaultChannel", defaultValue: "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    func setChannelWithLockedPersistence(
        channel: String,
        configDefaultChannel: String? = nil,
        stateFile: URL? = nil,
        assignment: (requestAppId: () -> String?, persist: (String?, String) -> Bool)? = nil
    ) -> (result: SetChannel, persisted: Bool) {
        let trimmedChannel = channel.trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedConfigDefault = (configDefaultChannel ?? self.configuredDefaultChannel())
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let assignment = assignment ?? self.channelAssignment(stateFile: stateFile)
        let result = self.implementation.setChannel(
            channel: trimmedChannel,
            defaultChannelKey: self.defaultChannelDefaultsKey,
            defaultChannelFromSetChannelKey: self.defaultChannelFromSetChannelDefaultsKey,
            allowSetDefaultChannel: self.allowSetDefaultChannel,
            configDefaultChannel: resolvedConfigDefault,
            requestAppId: assignment.requestAppId,
            persist: assignment.persist
        )
        return (result, result.error != "persistence_failed")
    }

    @objc func unsetChannel(_ call: CAPPluginCall) {
        let triggerAutoUpdate = call.getBool("triggerAutoUpdate", false)
        let persist = self.channelChangeWriter()
        self.saveCallForAsyncHandling(call)
        DispatchQueue.global(qos: .userInitiated).async {
            let configDefaultChannel = self.configuredDefaultChannel()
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
                return
            }
            self.implementation.clearFailedActivation()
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

    @objc func setChannel(_ call: CAPPluginCall) {
        guard let rawChannel = call.getString("channel") else {
            logger.error("setChannel called without channel")
            call.reject("setChannel called without channel", "SETCHANNEL_INVALID_PARAMS", nil, [
                "message": "setChannel called without channel",
                "error": "missing_parameter"
            ])
            return
        }
        let channel = rawChannel.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !channel.isEmpty else {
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
        DispatchQueue.global(qos: .userInitiated).async {
            let (res, persisted) = self.setChannelWithLockedPersistence(channel: channel, assignment: assignment)
            guard persisted else {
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
                self.implementation.clearFailedActivation()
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
        DispatchQueue.global(qos: .userInitiated).async {
            let configDefaultChannel = self.configuredDefaultChannel()
            var localPersistenceFailed = false
            let res = self.implementation.getChannel(
                defaultChannelKey: self.defaultChannelDefaultsKey,
                defaultChannelFromSetChannelKey: self.defaultChannelFromSetChannelDefaultsKey,
                configDefaultChannel: configDefaultChannel,
                commitLocalChange: { applyLocalChange in
                    let committed = self.performLockedDefaultChannelCommit(applyLocalChange)
                    if !committed {
                        localPersistenceFailed = true
                    }
                    return committed
                }
            )
            if res.error != "" {
                self.rejectCall(call, message: res.error, code: "GETCHANNEL_FAILED", data: [
                    "message": res.error,
                    "error": res.error.contains("Channel URL") ? "missing_config" : "request_failed"
                ])
            } else {
                guard !localPersistenceFailed else {
                    self.rejectCall(call, message: "Channel synchronized but local persistence failed", code: "GETCHANNEL_PERSISTENCE_FAILED")
                    return
                }
                self.resolveCall(call, data: res.toDict())
            }
        }
    }

    @objc func listChannels(_ call: CAPPluginCall) {
        self.saveCallForAsyncHandling(call)
        DispatchQueue.global(qos: .userInitiated).async {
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
        guard let rawCustomId = call.getString("customId") else {
            logger.error("setCustomId called without customId")
            call.reject("setCustomId called without customId")
            return
        }
        let customId = rawCustomId.trimmingCharacters(in: .whitespacesAndNewlines)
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
        self.nextBundleLock.lock()
        return self.performResetWithNextBundleLockHeld(
            toLastSuccessful: toLastSuccessful,
            usePendingBundle: usePendingBundle,
            isInternal: isInternal,
            beforeReload: nil
        )
    }

    /// Runs a reset transition with `nextBundleLock` already held by the caller.
    /// Always unlocks `nextBundleLock` before returning or calling `reloadCurrentBundle()`.
    private func performResetWithNextBundleLockHeld(
        toLastSuccessful: Bool,
        usePendingBundle: Bool,
        isInternal: Bool,
        beforeReload: (() -> Void)?
    ) -> Bool {
        let fallback: BundleInfo = self.implementation.getFallbackBundle()
        let pending: BundleInfo? = self.implementation.getNextBundle()
        let previousState = self.implementation.captureResetState()
        let previousBundleName = self.implementation.getCurrentBundle().getVersionName()
        var didRunBeforeReload = false
        let invokeBeforeReloadOnce = {
            guard !didRunBeforeReload else { return }
            didRunBeforeReload = true
            beforeReload?()
        }

        if usePendingBundle {
            guard let pending = pending, !pending.isErrorStatus() else {
                self.nextBundleLock.unlock()
                logger.error("No pending bundle available to reset to")
                return false
            }
            guard self.implementation.canSet(bundle: pending) else {
                self.nextBundleLock.unlock()
                logger.error("Pending bundle is not installable")
                return false
            }
            self.implementation.prepareResetStateForTransition()
            logger.info("Resetting to pending bundle: \(pending.toString())")
            let previousPendingStatus = self.implementation.getBundleInfo(id: pending.getId()).getStatus()
            let didApplyPendingBundle: Bool
            if pending.isBuiltin() {
                didApplyPendingBundle = true
            } else {
                didApplyPendingBundle = self.implementation.set(bundle: pending)
            }
            guard didApplyPendingBundle else {
                self.implementation.restoreResetState(previousState)
                self.nextBundleLock.unlock()
                self.restoreLiveBundleStateAfterFailedReload()
                return false
            }
            self.activeBundleGeneration &+= 1
            let stagedActiveGeneration = self.activeBundleGeneration
            let stagedQueueGeneration = self.queuedBundleGeneration
            self.nextBundleLock.unlock()

            invokeBeforeReloadOnce()
            let reloaded = self.reloadCurrentBundle()

            self.nextBundleLock.lock()
            guard self.activeBundleGeneration == stagedActiveGeneration else {
                self.nextBundleLock.unlock()
                return false
            }
            if reloaded {
                self.notifyBundleSet(pending)
                if self.queuedBundleGeneration == stagedQueueGeneration {
                    _ = self.implementation.setNextBundle(next: Optional<String>.none)
                }
                self.nextBundleLock.unlock()
                self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: isInternal)
                return true
            }
            self.restoreResetStateKeepingAppQueue(previousState, appChangedQueue: self.queuedBundleGeneration != stagedQueueGeneration)
            self.restoreBundleStatusAfterFailedActivation(id: pending.getId(), previousStatus: previousPendingStatus)
            self.nextBundleLock.unlock()
            self.restoreLiveBundleStateAfterFailedReload()
            return false
        }

        // If developer wants to reset to the last successful bundle, and that bundle is not
        // the built-in bundle, set it as the bundle to use and reload.
        var appChangedQueueDuringFallbackReload = false
        if toLastSuccessful && !fallback.isBuiltin() {
            // A last successful bundle below the native version floor cannot be activated: use builtin instead.
            if self.implementation.canSet(bundle: fallback) && self.fallbackMeetsVersionFloor(fallback) {
                self.implementation.prepareResetStateForTransition()
                logger.info("Resetting to: \(fallback.toString())")
                let previousFallbackStatus = self.implementation.getBundleInfo(id: fallback.getId()).getStatus()
                if self.implementation.set(bundle: fallback) {
                    self.activeBundleGeneration &+= 1
                    let stagedActiveGeneration = self.activeBundleGeneration
                    let stagedQueueGeneration = self.queuedBundleGeneration
                    self.nextBundleLock.unlock()

                    invokeBeforeReloadOnce()
                    let reloaded = self.reloadCurrentBundle()

                    self.nextBundleLock.lock()
                    guard self.activeBundleGeneration == stagedActiveGeneration else {
                        self.nextBundleLock.unlock()
                        return false
                    }
                    if reloaded {
                        self.notifyBundleSet(fallback)
                        self.nextBundleLock.unlock()
                        self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: isInternal)
                        return true
                    }
                    let queueChanged = self.queuedBundleGeneration != stagedQueueGeneration
                    if !isInternal {
                        self.restoreResetStateKeepingAppQueue(previousState, appChangedQueue: queueChanged)
                        self.restoreBundleStatusAfterFailedActivation(id: fallback.getId(), previousStatus: previousFallbackStatus)
                        self.nextBundleLock.unlock()
                        self.restoreLiveBundleStateAfterFailedReload()
                        return false
                    }
                    self.restoreBundleStatusAfterFailedActivation(id: fallback.getId(), previousStatus: previousFallbackStatus)
                    appChangedQueueDuringFallbackReload = queueChanged
                    logger.warn("Fallback reload failed during internal reset, resetting to builtin instead")
                } else {
                    if !isInternal {
                        self.implementation.restoreResetState(previousState)
                        self.nextBundleLock.unlock()
                        self.restoreLiveBundleStateAfterFailedReload()
                        return false
                    }
                    logger.warn("Fallback reload failed during internal reset, resetting to builtin instead")
                }
            } else {
                logger.warn("Fallback bundle is not installable, resetting to builtin instead")
            }
        }

        let preservedQueueId: String?
        if appChangedQueueDuringFallbackReload,
           let nextId = self.implementation.captureResetState().nextBundleId,
           !nextId.isEmpty {
            let candidate = self.implementation.getBundleInfo(id: nextId)
            preservedQueueId = self.isQueuedBundleInstallable(candidate) ? candidate.getId() : nil
        } else {
            preservedQueueId = nil
        }
        self.implementation.prepareResetStateForTransition()
        if let preservedQueueId {
            self.implementation.preserveNextBundleId(preservedQueueId)
        }
        self.activeBundleGeneration &+= 1
        let stagedActiveGeneration = self.activeBundleGeneration
        let stagedQueueGeneration = self.queuedBundleGeneration
        self.nextBundleLock.unlock()

        logger.info("Resetting to builtin version")
        invokeBeforeReloadOnce()
        let reloaded = self.reloadCurrentBundle()

        self.nextBundleLock.lock()
        guard self.activeBundleGeneration == stagedActiveGeneration else {
            self.nextBundleLock.unlock()
            return false
        }
        if reloaded {
            self.nextBundleLock.unlock()
            self.implementation.finalizeResetTransition(previousBundleName: previousBundleName, isInternal: isInternal)
            return true
        }
        if !isInternal {
            let appChangedQueue = appChangedQueueDuringFallbackReload || self.queuedBundleGeneration != stagedQueueGeneration
            self.restoreResetStateKeepingAppQueue(previousState, appChangedQueue: appChangedQueue)
            self.nextBundleLock.unlock()
            self.restoreLiveBundleStateAfterFailedReload()
        } else {
            self.nextBundleLock.unlock()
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
            self.implementation.clearFailedActivation()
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

    struct ReadyCallContext {
        var pageToken: String?
        var stalePage: Bool = false
        var pageOriginMs: Double?
        var reloadStartedAtWallMs: Double = 0
        var reloadStartedAtMonoMs: Double = 0
        var nowWallMs: Double = Date().timeIntervalSince1970 * 1000
        var nowMonoMs: Double = ProcessInfo.processInfo.systemUptime * 1000
        var stalePageTokens: Set<String> = []
        var navigationTracked: Bool = false
        var navigationCommitted: Bool = false
    }

    static func shouldAcceptReadyCall(
        guardArmed: Bool,
        expectedGeneration: Int,
        reportedGeneration: Int?,
        context: ReadyCallContext = ReadyCallContext()
    ) -> Bool {
        if !guardArmed {
            return true
        }
        if let reportedGeneration {
            return reportedGeneration == expectedGeneration
        }
        // When tracking WKNavigation commits, never let the outgoing page confirm the new bundle
        // before the replacement document has actually committed (prevents premature commit & wall-clock bypass).
        if context.navigationTracked && !context.navigationCommitted {
            return false
        }
        if context.stalePage {
            return false
        }
        if let pageToken = context.pageToken, !pageToken.isEmpty, context.stalePageTokens.contains(pageToken) {
            return false
        }
        if let pageOriginMs = context.pageOriginMs {
            let elapsedWall = context.nowWallMs - context.reloadStartedAtWallMs
            let elapsedMono = context.nowMonoMs - context.reloadStartedAtMonoMs
            if abs(elapsedWall - elapsedMono) <= 1000, pageOriginMs < context.reloadStartedAtWallMs - 10 {
                return false
            }
        }
        if let pageToken = context.pageToken, !pageToken.isEmpty {
            return true
        }
        // Backward-compatibility: once the replacement navigation commits (via delegate or KVO fallback),
        // allow earlier-v9 OTA bundles calling notifyAppReady() without pageToken/loadGeneration to confirm readiness.
        return context.navigationCommitted
    }

    private func invalidateKvoNavigationObservers() {
        kvoIsLoadingInvalidator?()
        kvoIsLoadingInvalidator = nil
        kvoEstimatedProgressInvalidator?()
        kvoEstimatedProgressInvalidator = nil
        kvoObservedWebView = nil
    }

    // Only Capacitor's own handler (not an app subclass) is wrapped. Matched by its Objective-C name
    // (@objc(CAPWebViewDelegationHandler) in Capacitor 5 through 8) so the same source compiles on
    // Capacitor 5, where WebViewDelegationHandler is internal.
    var wrappableNavigationDelegateClassName = "CAPWebViewDelegationHandler"

    func canWrapNavigationDelegate(_ delegate: WKNavigationDelegate?) -> Bool {
        guard let delegate = delegate as? NSObject else {
            return false
        }
        return NSStringFromClass(type(of: delegate)) == wrappableNavigationDelegateClassName
    }

    func installNavigationCommitProxyIfNeeded(webView: CapgoNavigationObservableWebView?) -> NavigationTrackingMode {
        guard let webView else {
            return .none
        }
        if let proxy = navigationCommitProxy, webView.navigationDelegate === proxy {
            invalidateKvoNavigationObservers()
            return .delegate
        }
        if canWrapNavigationDelegate(webView.navigationDelegate),
           let delegationHandler = webView.navigationDelegate as? (NSObject & WKNavigationDelegate) {
            invalidateKvoNavigationObservers()
            let proxy = CapgoNavigationCommitProxy(
                target: delegationHandler,
                onDidCommit: { [weak self] navigation in
                    self?.handleNavigationCommitted(navigation)
                },
                onDidFail: { [weak self] navigation in
                    self?.handleNavigationFailed(navigation)
                },
                onDidTerminate: { [weak self] in
                    self?.handleWebContentProcessDidTerminate()
                }
            )
            self.navigationCommitProxy = proxy
            webView.navigationDelegate = proxy
            return .delegate
        }
        if kvoObservedWebView !== webView || kvoIsLoadingInvalidator == nil || kvoEstimatedProgressInvalidator == nil {
            invalidateKvoNavigationObservers()
            kvoIsLoadingInvalidator = webView.observeNavigationLoading { [weak self] oldValue, newValue, estimatedProgress in
                self?.handleKvoIsLoadingChange(
                    oldValue: oldValue,
                    newValue: newValue,
                    estimatedProgress: estimatedProgress
                )
            }
            kvoEstimatedProgressInvalidator = webView.observeNavigationProgress { [weak self] oldValue, newValue in
                self?.handleKvoEstimatedProgressChange(
                    oldValue: oldValue,
                    newValue: newValue
                )
            }
            kvoObservedWebView = webView
        }
        return .kvo
    }

    func handleWebContentProcessDidTerminate() {
        readyGuardLock.lock()
        if readyGuardArmed && readyNavigationTracked && !readyNavigationCommitted {
            pendingReloadNavigation = nil
            acceptNextCommitAfterTermination = true
        }
        readyGuardLock.unlock()
    }

    func handleNavigationCommitted(_ navigation: WKNavigation?) {
        handleNavigationCommittedToken(navigation)
    }

    func handleNavigationCommittedToken(_ navigation: AnyObject?) {
        readyGuardLock.lock()
        if readyGuardArmed && readyNavigationTracked && !readyNavigationCommitted {
            if acceptNextCommitAfterTermination {
                readyNavigationCommitted = true
                pendingReloadNavigation = nil
                acceptNextCommitAfterTermination = false
            } else if let expectedNav = pendingReloadNavigation,
                      let navigation,
                      navigation === expectedNav {
                readyNavigationCommitted = true
                pendingReloadNavigation = nil
            }
        }
        readyGuardLock.unlock()
    }

    func handleKvoIsLoadingChange(oldValue: Bool?, newValue: Bool?, estimatedProgress: Double) {
        readyGuardLock.lock()
        defer { readyGuardLock.unlock() }
        guard readyGuardArmed && readyNavigationKvoTracked && !readyNavigationCommitted else {
            return
        }
        if newValue == true {
            kvoSawReloadStart = true
        } else if oldValue == true && newValue == false && estimatedProgress >= 1.0 {
            readyNavigationCommitted = true
        }
    }

    func handleKvoEstimatedProgressChange(oldValue: Double?, newValue: Double?) {
        readyGuardLock.lock()
        defer { readyGuardLock.unlock() }
        guard readyGuardArmed && readyNavigationKvoTracked && !readyNavigationCommitted,
              let newValue else {
            return
        }
        let dropped = oldValue.map { newValue < $0 } ?? false
        if dropped || newValue <= 0.1 {
            kvoSawReloadStart = true
        } else if kvoSawReloadStart && newValue > 0.1 {
            readyNavigationCommitted = true
        }
    }

    private func handleNavigationFailed(_ navigation: WKNavigation?) {
        readyGuardLock.lock()
        if let expectedNav = pendingReloadNavigation,
           let navigation,
           navigation === expectedNav {
            pendingReloadNavigation = nil
        }
        readyGuardLock.unlock()
    }

    private func recordPendingReloadNavigation(_ navigation: AnyObject?) {
        readyGuardLock.lock()
        pendingReloadNavigation = navigation
        readyGuardLock.unlock()
    }

    private func armReadyGuard(trackingMode: NavigationTrackingMode) {
        readyGuardLock.lock()
        let generation = self.readyGeneration + 1
        self.readyGeneration = generation
        self.readyGuardArmed = true
        self.readyNavigationTracked = (trackingMode == .delegate)
        self.readyNavigationKvoTracked = (trackingMode == .kvo)
        self.readyNavigationCommitted = false
        self.acceptNextCommitAfterTermination = false
        self.kvoSawReloadStart = false
        self.pendingReloadNavigation = nil
        self.reloadStartedAtWallMs = Date().timeIntervalSince1970 * 1000
        self.reloadStartedAtMonoMs = ProcessInfo.processInfo.systemUptime * 1000
        if let previousToken = self.lastAcceptedPageToken, !previousToken.isEmpty {
            if self.stalePageTokens.count >= 64 {
                self.stalePageTokens.removeAll(keepingCapacity: true)
            }
            self.stalePageTokens.insert(previousToken)
        }
        readyGuardLock.unlock()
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

    private func reportedPageOriginMs(_ call: CAPPluginCall) -> Double? {
        if let value = call.getDouble("pageOriginMs") {
            return value
        }
        if let number = call.getValue("pageOriginMs") as? NSNumber {
            return number.doubleValue
        }
        return nil
    }

    private func acceptsReadyCall(_ call: CAPPluginCall) -> Bool {
        let reported = self.reportedReadyGeneration(call)
        let pageToken = call.getString("pageToken")
        let stalePage = call.getBool("stalePage") ?? false
        let pageOriginMs = self.reportedPageOriginMs(call)
        let nowWallMs = Date().timeIntervalSince1970 * 1000
        let nowMonoMs = ProcessInfo.processInfo.systemUptime * 1000

        readyGuardLock.lock()
        let armed = self.readyGuardArmed
        let expected = self.readyGeneration
        let wallMs = self.reloadStartedAtWallMs
        let monoMs = self.reloadStartedAtMonoMs
        let staleTokens = self.stalePageTokens
        let navigationTracked = self.readyNavigationTracked
        let navigationCommitted = self.readyNavigationCommitted
        let context = ReadyCallContext(
            pageToken: pageToken,
            stalePage: stalePage,
            pageOriginMs: pageOriginMs,
            reloadStartedAtWallMs: wallMs,
            reloadStartedAtMonoMs: monoMs,
            nowWallMs: nowWallMs,
            nowMonoMs: nowMonoMs,
            stalePageTokens: staleTokens,
            navigationTracked: navigationTracked,
            navigationCommitted: navigationCommitted
        )
        let accepted = CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: armed,
            expectedGeneration: expected,
            reportedGeneration: reported,
            context: context
        )
        if accepted, let pageToken, !pageToken.isEmpty {
            self.lastAcceptedPageToken = pageToken
        }
        readyGuardLock.unlock()
        return accepted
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
        self.replayKeepUrlPathWindowEvent(enabled: self.keepUrlPathAfterReload)
        logger.info("Current bundle loaded successfully. [notifyAppReady was called] \(bundle.toString())")
        #if CAPGO_UPDATER_PREVIEW
        self.clearIncomingPreviewTransition()
        self.hidePreviewTransitionLoader(reason: "notify-app-ready")
        #endif

        call.resolve(["bundle": bundle.toJSON()])
    }

    @objc func setMultiDelay(_ call: CAPPluginCall) {
        guard let rawDelayConditions = call.getArray("delayConditions") ?? (call.getValue("delayConditions") as? [Any]) else {
            logger.error("setMultiDelay called without delayCondition")
            call.reject("setMultiDelay called without delayCondition")
            return
        }
        guard var modifiableList = rawDelayConditions as? [[String: Any]] else {
            logger.error("setMultiDelay called with invalid delayConditions")
            call.reject("setMultiDelay called with invalid delayConditions")
            return
        }

        let supportedKinds: Set<String> = ["background", "kill", "nativeVersion", "date"]
        for index in 0..<modifiableList.count {
            guard let kind = modifiableList[index]["kind"] as? String, supportedKinds.contains(kind) else {
                logger.error("setMultiDelay called with invalid delayConditions entry kind")
                call.reject("setMultiDelay called with invalid delayConditions")
                return
            }
            var normalizedValue: String?
            if let rawValue = modifiableList[index]["value"], !(rawValue is NSNull) {
                guard let value = rawValue as? String else {
                    logger.error("setMultiDelay called with non-string delayConditions value")
                    call.reject("setMultiDelay called with invalid delayConditions")
                    return
                }
                if kind == "background" && value.isEmpty {
                    modifiableList[index]["value"] = "0"
                    normalizedValue = "0"
                } else {
                    normalizedValue = value
                }
            } else if modifiableList[index]["value"] is NSNull {
                modifiableList[index].removeValue(forKey: "value")
            }
            guard DelayUpdateUtils.isValidDelayCondition(kind: kind, value: normalizedValue) else {
                logger.error("setMultiDelay called with invalid delayConditions value for kind \(kind)")
                call.reject("setMultiDelay called with invalid delayConditions")
                return
            }
        }

        guard JSONSerialization.isValidJSONObject(modifiableList) else {
            logger.error("setMultiDelay called with non-JSON delayConditions")
            call.reject("setMultiDelay called with invalid delayConditions")
            return
        }

        let delayConditions: String = toJson(object: modifiableList)
        guard !delayConditions.isEmpty,
              DelayUpdateUtils.parseDelayConditions(json: delayConditions).count == modifiableList.count else {
            logger.error("setMultiDelay failed to serialize delayConditions")
            call.reject("Failed to delay update")
            return
        }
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
        let workItem = DispatchWorkItem(block: { [weak self] in
            self?.DeferredNotifyAppReadyCheck()
        })
        self.appReadyCheck = workItem
        logger.info("Wait for \(self.appReadyTimeout) ms, then check for notifyAppReady")
        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(self.appReadyTimeout), execute: workItem)
    }

    func checkRevert() {
        // Automatically roll back to fallback version if notifyAppReady has not been called yet.
        // Hold nextBundleLock across status check + setError + transition staging so a concurrent
        // notifyAppReady() cannot race with rollback decisions.
        self.nextBundleLock.lock()
        let current: BundleInfo = self.implementation.getCurrentBundle()
        if current.isBuiltin() {
            self.nextBundleLock.unlock()
            logger.info("Built-in bundle is active. We skip the check for notifyAppReady.")
            return
        }
        #if CAPGO_UPDATER_PREVIEW
        if self.isPreviewSessionStateActive() {
            self.nextBundleLock.unlock()
            logger.info("Preview session is active. We skip the check for notifyAppReady.")
            return
        }
        #endif

        logger.info("Current bundle is: \(current.toString())")

        if BundleStatus.SUCCESS.storedValue != current.getStatus() {
            logger.error("notifyAppReady was not called, roll back current bundle: \(current.toString())")
            logger.error("Did you forget to call 'notifyAppReady()' in your Capacitor App code?")
            self.implementation.setError(bundle: current)
            // Remembered even when autoDeleteFailed removes the ERROR row, so auto-update does not loop on it.
            self.implementation.markFailedActivation(bundle: current)
            let reportRevertFailure = {
                self.notifyListenersOnMain("updateFailed", data: [
                    "bundle": current.toJSON()
                ])
                self.persistLastFailedBundle(current)
                self.reportAppLaunchTimeout(current)
                self.implementation.sendStats(action: "update_fail", versionName: current.getVersionName())
            }
            let resetSucceeded: Bool
            if self.canPerformResetTransition() {
                resetSucceeded = self.performResetWithNextBundleLockHeld(
                    toLastSuccessful: true,
                    usePendingBundle: false,
                    isInternal: true,
                    beforeReload: reportRevertFailure
                )
            } else {
                self.nextBundleLock.unlock()
                reportRevertFailure()
                resetSucceeded = false
            }

            if resetSucceeded && self.autoDeleteFailed && !current.isBuiltin() {
                let failedId = current.getId()
                self.nextBundleLock.lock()
                let stillActive = self.implementation.getCurrentBundleId() == failedId
                if !stillActive {
                    // Mark before async work so kill/OOM still resumes via drainPendingDeletes.
                    self.implementation.saveBundleInfo(
                        id: failedId,
                        bundle: current.setStatus(status: BundleStatus.DELETING.storedValue)
                    )
                    UserDefaults.standard.synchronize()
                }
                self.nextBundleLock.unlock()
                if !stillActive {
                    logger.info("Deleting failing bundle: \(current.toString())")
                    DispatchQueue.global(qos: .utility).async {
                        let res = self.implementation.delete(id: failedId, removeInfo: false)
                        if res {
                            self.logger.info("Failed bundle deleted: \(failedId)")
                        } else {
                            self.logger.error("Failed to delete failed bundle: \(failedId)")
                        }
                    }
                } else {
                    logger.warn("Skipping delete of failing bundle \(failedId) because it is still active")
                }
            }
        } else {
            self.nextBundleLock.unlock()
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

    func beginPlatformBackgroundTask(
        withName name: String,
        expirationHandler: @escaping () -> Void
    ) -> UIBackgroundTaskIdentifier {
        UIApplication.shared.beginBackgroundTask(withName: name, expirationHandler: expirationHandler)
    }

    func endPlatformBackgroundTask(_ taskID: UIBackgroundTaskIdentifier) {
        UIApplication.shared.endBackgroundTask(taskID)
    }

    func endBackGroundTask() {
        self.endBackGroundTask(token: nil)
    }

    func endBackGroundTask(token: BackgroundTaskToken?) {
        backgroundTaskLock.lock()
        if let token {
            guard !token.ended, self.backgroundTaskToken === token else {
                backgroundTaskLock.unlock()
                return
            }
        }
        let taskID = self.backgroundTaskID
        self.backgroundTaskID = UIBackgroundTaskIdentifier.invalid
        if let activeToken = self.backgroundTaskToken {
            activeToken.ended = true
            activeToken.id = .invalid
            self.backgroundTaskToken = nil
        }
        backgroundTaskLock.unlock()
        if taskID != UIBackgroundTaskIdentifier.invalid {
            self.endPlatformBackgroundTask(taskID)
        }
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

    func performHideSplashscreen() {
        self.splashscreenTimeoutRemaining = nil
        self.removeSplashscreenLoader()
        self.splashscreenRetryWorkItem?.cancel()
        self.splashscreenRetryWorkItem = nil
        self.splashscreenInvocationToken += 1
        self.invokeSplashscreenAction(
            .hide,
            retriesRemaining: self.splashscreenMaxHideRetries,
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

    func performShowSplashscreen() {
        // Showing it again while the same cycle is open keeps the time already spent.
        self.autoSplashscreenTimedOut = false
        self.splashscreenRetryWorkItem?.cancel()
        self.splashscreenRetryWorkItem = nil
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

    #if CAPGO_UPDATER_AUTO_SPLASHSCREEN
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

    // iOS < 14 fallback for v5/v6 LTS branches (deployment target 13.4), which have no awaitable JS API.
    // Capacitor's bridge runs it fire-and-forget, so the script waits for window.Capacitor itself
    // (up to 10 s) instead of relying on a native retry. Keeping cancelSplashscreenTimeout()
    // on .hide avoids falsely setting autoSplashscreenTimedOut and disabling direct updates.
    private func splashscreenLegacyBridgeScript(for action: SplashscreenAction) -> String {
        let optionsJSON = self.splashscreenOptionsJSON(methodName: action.methodName)
        return """
        (function() {
          var attempts = 0;
          function run() {
            var cap = window.Capacitor;
            if (cap && typeof cap.nativePromise === 'function') {
              Promise.resolve(cap.nativePromise('\(self.splashscreenPluginName)', '\(action.methodName)', \(optionsJSON))).catch(function() {});
              return;
            }
            if (++attempts < 100) {
              setTimeout(run, 100);
            }
          }
          run();
        })();
        """
    }
    #endif

    private func invokeSplashscreenAction(
        _ action: SplashscreenAction,
        retriesRemaining: Int,
        requestToken: Int
    ) {
        guard requestToken == self.splashscreenInvocationToken else {
            return
        }

        #if CAPGO_UPDATER_AUTO_SPLASHSCREEN
        guard let bridge = self.bridge else {
            self.stopSplashscreenAction(
                action,
                message: "Bridge not available for \(action.unavailableMessageVerb) splashscreen with autoSplashscreen"
            )
            return
        }

        guard let splashScreenPlugin = bridge.plugin(withName: self.splashscreenPluginName) else {
            self.stopSplashscreenAction(
                action,
                message: "autoSplashscreen: SplashScreen plugin not found. Install @capacitor/splash-screen plugin."
            )
            return
        }

        guard self.splashscreenPluginExposesMethod(action.methodName, on: splashScreenPlugin) else {
            self.stopSplashscreenAction(
                action,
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
            self.splashscreenRetryWorkItem?.cancel()
            self.splashscreenRetryWorkItem = nil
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
                bridge.eval(js: self.splashscreenLegacyBridgeScript(for: action))
                handleCompletion(nil, nil)
            }
        }

        if Thread.isMainThread {
            runInvocation()
        } else {
            DispatchQueue.main.async(execute: runInvocation)
        }
        #else
        _ = retriesRemaining
        self.stopSplashscreenAction(
            action,
            message: "autoSplashscreen requires autoSplashscreen: true in capacitor.config before running cap sync"
        )
        #endif
    }

    private func stopSplashscreenAction(_ action: SplashscreenAction, message: String) {
        self.splashscreenRetryWorkItem?.cancel()
        self.splashscreenRetryWorkItem = nil
        if action == .hide {
            self.cancelSplashscreenTimeout()
            self.logger.error(message)
        } else {
            self.logger.warn(message)
        }
    }

    private func retrySplashscreenAction(
        _ action: SplashscreenAction,
        retriesRemaining: Int,
        requestToken: Int,
        message: String
    ) {
        guard retriesRemaining > 0 else {
            self.stopSplashscreenAction(
                action,
                message: action == .hide ? "\(message). Giving up after max hide retries." : message
            )
            return
        }

        self.logger.info("\(message). Retrying.")
        self.splashscreenRetryWorkItem?.cancel()
        let workItem = DispatchWorkItem { [weak self] in
            guard let self = self, requestToken == self.splashscreenInvocationToken else {
                return
            }
            self.splashscreenRetryWorkItem = nil
            self.invokeSplashscreenAction(
                action,
                retriesRemaining: retriesRemaining - 1,
                requestToken: requestToken
            )
        }
        self.splashscreenRetryWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(self.splashscreenRetryDelayMilliseconds), execute: workItem)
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
        // A paused timeout always resumes: its splashscreen is still up.
        guard self.splashscreenTimeoutRemaining != nil || self.isDirectUpdateEligibleForLaunchSplashTimeout() else {
            return
        }
        self.scheduleSplashscreenTimeout()
    }

    func hasSplashscreenTimeoutScheduledForTesting() -> Bool {
        self.autoSplashscreenTimeoutWorkItem != nil
    }

    var splashscreenTimeoutRemainingForTesting: TimeInterval? { splashscreenTimeoutRemaining }

    func markForegroundForTesting() { appInBackground = false }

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
        splashscreenTimeoutPending = false
        splashscreenTimeoutGeneration += 1
    }

    private func setSplashscreenTimeoutPending(_ pending: Bool) {
        splashscreenTimeoutStateLock.lock()
        defer { splashscreenTimeoutStateLock.unlock() }
        splashscreenTimeoutPending = pending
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

    /// Records a check whose direct update holds the launch. Pair with `endLaunchCheck`.
    private func beginLaunchCheck(timeoutGeneration: Int) {
        splashscreenTimeoutStateLock.lock()
        defer { splashscreenTimeoutStateLock.unlock() }
        launchCheckGenerations.append(timeoutGeneration)
    }

    private func endLaunchCheck(timeoutGeneration: Int) {
        splashscreenTimeoutStateLock.lock()
        defer { splashscreenTimeoutStateLock.unlock() }
        if let index = launchCheckGenerations.firstIndex(of: timeoutGeneration) {
            launchCheckGenerations.remove(at: index)
        }
    }

    func shareLaunchStateWithDownloads() {
        self.implementation.isLaunchWaitingForUpdate = { [weak self] in self?.isLaunchWaitingForUpdate() ?? false }
    }

    /// True while a splash counts down, or a direct update that may still install waits on an update check, including
    /// one that joined another download. A splash shown again counts even if the running check started before it.
    /// Manifest retries read it to keep their waits short; it never changes launch state.
    func isLaunchWaitingForUpdate() -> Bool {
        splashscreenTimeoutStateLock.lock()
        defer { splashscreenTimeoutStateLock.unlock() }
        return splashscreenTimeoutPending
            || (!splashscreenTimedOut && launchCheckGenerations.contains(splashscreenTimeoutGeneration))
    }

    private func scheduleSplashscreenTimeout() {
        guard self.autoSplashscreenTimeout > 0 else {
            return
        }

        let scheduleTimeout = { [weak self] in
            guard let self = self else { return }
            guard !self.pauseSplashscreenTimeout() else { return }
            self.autoSplashscreenTimeoutWorkItem?.cancel()
            self.autoSplashscreenTimeoutWorkItem = nil
            // No timer is armed until the foreground branch below arms one.
            self.setSplashscreenTimeoutPending(false)
            let remaining = self.splashscreenTimeoutRemaining ?? Double(self.autoSplashscreenTimeout) / 1000
            self.splashscreenTimeoutRemaining = remaining
            // Time in the background does not count: the next foreground starts the timer.
            guard !self.appInBackground else { return }

            let workItem = DispatchWorkItem { [weak self] in
                self?.expireSplashscreenTimeout()
            }
            self.autoSplashscreenTimeoutWorkItem = workItem
            self.splashscreenTimeoutArmedAt = self.splashscreenUptime()
            self.setSplashscreenTimeoutPending(true)
            DispatchQueue.main.asyncAfter(deadline: .now() + remaining, execute: workItem)
        }

        if Thread.isMainThread {
            scheduleTimeout()
        } else {
            DispatchQueue.main.async {
                scheduleTimeout()
            }
        }
    }

    private func expireSplashscreenTimeout() {
        self.autoSplashscreenTimeoutWorkItem = nil
        self.recordSplashscreenTimeout()
        self.logger.info("autoSplashscreen timeout reached, hiding splashscreen")
        self.hideSplashscreen()
    }

    /// Stops the timer of an open cycle and keeps the time left. With none left the timer is only late (busy main thread):
    /// expires right here, so a download finishing next cannot reload, and returns true.
    @discardableResult
    private func pauseSplashscreenTimeout() -> Bool {
        guard let workItem = self.autoSplashscreenTimeoutWorkItem, let budget = self.splashscreenTimeoutRemaining else { return false }
        workItem.cancel()
        self.autoSplashscreenTimeoutWorkItem = nil
        // A paused timer does not count down: manifest retries may wait again until the next foreground re-arms it.
        self.setSplashscreenTimeoutPending(false)
        let remaining = budget - (self.splashscreenUptime() - self.splashscreenTimeoutArmedAt)
        self.splashscreenTimeoutRemaining = remaining
        guard remaining <= 0 else { return false }
        self.expireSplashscreenTimeout()
        return true
    }

    private func cancelSplashscreenTimeout() {
        let cancelTimeout = {
            self.splashscreenTimeoutRemaining = nil
            self.autoSplashscreenTimeoutWorkItem?.cancel()
            self.autoSplashscreenTimeoutWorkItem = nil
            self.setSplashscreenTimeoutPending(false)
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

    private func shouldUseDirectUpdate(consumeAtInstall: Bool = true) -> Bool {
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
                if consumeAtInstall {
                    // Reset the flag after first use to prevent subsequent foreground events from using direct update
                    self.wasRecentlyInstalledOrUpdated = false
                }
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
    /// The legacy `directUpdate` key is used when `autoUpdate` is a boolean or missing.
    private func configureAutoUpdateModeFromConfig() {
        let rawConfiguredMode = getConfig().getString("autoUpdate")?.trimmingCharacters(in: .whitespacesAndNewlines)
        if let configuredMode = rawConfiguredMode,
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
            let enabled = rawConfiguredMode != nil ? rawConfiguredMode == "true" : getConfig().getBoolean("autoUpdate", true)
            autoUpdateMode = enabled
                ? Self.autoUpdateModeForLegacyDirectUpdateMode(resolveLegacyDirectUpdateModeFromConfig())
                : Self.autoUpdateModeOff
        }

        autoUpdate = Self.isAutoUpdateModeEnabled(autoUpdateMode)
        directUpdateMode = Self.directUpdateModeForAutoUpdateMode(autoUpdateMode)
        directUpdate = Self.isDirectUpdateMode(directUpdateMode)
    }

    /// `builtinMinimum` is off by default on this release line and on by default from 9.0.0.
    static func builtinMinimum(from config: PluginConfig) -> Bool {
        config.getBoolean("builtinMinimum", false)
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

    func configureShakeMenu(_ config: PluginConfig) {
        let gesture = Self.normalizedShakeMenuGesture(config.getString("shakeMenuGesture"))
        #if CAPGO_UPDATER_SHAKE_MENU
        shakeMenuEnabled = config.getBoolean("shakeMenu", false)
        shakeChannelSelectorEnabled = config.getBoolean("allowShakeChannelSelector", false)
        shakeMenuGesture = gesture
        #else
        configuredShakeMenuGesture = gesture
        #endif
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

    private func recordedDownloadFingerprint(bundleId: String) -> CompletedDownloadFingerprint? {
        self.downloadLock.lock()
        defer { self.downloadLock.unlock() }
        return self.completedDownloadFingerprintsByBundleId[bundleId]
    }

    private func preferredAutoUpdateBundle(
        existing: BundleInfo?,
        latestVersionName: String,
        offeredZipChecksum: String? = nil,
        requestedManifest: [ManifestFingerprintEntry]? = nil
    ) -> BundleInfo? {
        guard let existing else {
            return nil
        }
        // A usable lookup result whose ZIP checksum matches the offer is the right bundle: a queued same-version
        // bundle with other content would only fail the checksum gate (which still runs before activation).
        if let offeredZipChecksum, !offeredZipChecksum.isEmpty,
           existing.getChecksum().lowercased() == offeredZipChecksum.lowercased(),
           !existing.isErrorStatus(), !existing.isDeleted(), !existing.isDeleting(), !existing.isDownloading(),
           self.implementation.isBundleOnDisk(id: existing.getId()) {
            return existing
        }
        // Same rule for a manifest offer: a usable lookup result recorded with that exact manifest is the right bundle.
        if let requestedManifest,
           self.recordedDownloadFingerprint(bundleId: existing.getId()) == .manifest(requestedManifest),
           !existing.isErrorStatus(), !existing.isDeleted(), !existing.isDeleting(), !existing.isDownloading(),
           self.implementation.isBundleOnDisk(id: existing.getId()) {
            return existing
        }
        // Prefer the queued bundle only when it is usable; an errored or missing queued bundle must not
        // displace a usable lookup result, nor may one recorded in this process with other content than the
        // requested manifest. A queued bundle with no record keeps the legacy version-name reuse.
        if let queued = self.usableQueuedBundle(latestVersionName: latestVersionName, excluding: existing.getId()) {
            let recorded = self.recordedDownloadFingerprint(bundleId: queued.getId())
            if requestedManifest == nil || recorded == nil || recorded == requestedManifest.map({ .manifest($0) }) {
                return queued
            }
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
        self.autoUpdateMode = Self.autoUpdateModeForLegacyDirectUpdateMode(directUpdateMode)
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

    func armReadyGuardForTesting(navigationTracked: Bool, kvoTracked: Bool = false) {
        if navigationTracked {
            armReadyGuard(trackingMode: .delegate)
        } else if kvoTracked {
            armReadyGuard(trackingMode: .kvo)
        } else {
            armReadyGuard(trackingMode: .none)
        }
    }

    func recordPendingReloadNavigationForTesting(_ navigation: WKNavigation?) {
        recordPendingReloadNavigation(navigation)
    }

    func recordPendingReloadNavigationTokenForTesting(_ navigation: AnyObject?) {
        recordPendingReloadNavigation(navigation)
    }

    var isReadyNavigationCommittedForTesting: Bool {
        readyGuardLock.lock()
        defer { readyGuardLock.unlock() }
        return readyNavigationCommitted
    }

    func acceptsReadyCallForTesting(pageToken: String? = nil, stalePage: Bool = false) -> Bool {
        readyGuardLock.lock()
        let armed = self.readyGuardArmed
        let expected = self.readyGeneration
        let wallMs = self.reloadStartedAtWallMs
        let monoMs = self.reloadStartedAtMonoMs
        let staleTokens = self.stalePageTokens
        let navigationTracked = self.readyNavigationTracked
        let navigationCommitted = self.readyNavigationCommitted
        readyGuardLock.unlock()
        let context = ReadyCallContext(
            pageToken: pageToken,
            stalePage: stalePage,
            reloadStartedAtWallMs: wallMs,
            reloadStartedAtMonoMs: monoMs,
            stalePageTokens: staleTokens,
            navigationTracked: navigationTracked,
            navigationCommitted: navigationCommitted
        )
        return CapacitorUpdaterPlugin.shouldAcceptReadyCall(
            guardArmed: armed,
            expectedGeneration: expected,
            reportedGeneration: nil,
            context: context
        )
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

    func shouldUseDirectUpdateForTesting(consumeAtInstall: Bool = true) -> Bool {
        self.shouldUseDirectUpdate(consumeAtInstall: consumeAtInstall)
    }

    func setKeepUrlPathAfterReloadForTesting(_ enabled: Bool) {
        self.keepUrlPathAfterReload = enabled
    }

    func setAutoDeleteFailedForTesting(_ enabled: Bool) {
        self.autoDeleteFailed = enabled
    }

    #if CAPGO_UPDATER_PREVIEW
    func setAllowPreviewForTesting(_ enabled: Bool) {
        self.allowPreview = enabled
    }
    #endif

    func setAllowManualBundleErrorForTesting(_ enabled: Bool) {
        self.allowManualBundleError = enabled
    }

    func hasSplashscreenRetryScheduledForTesting() -> Bool {
        self.splashscreenRetryWorkItem != nil
    }

    func triggerHideSplashscreenForTesting() {
        self.performHideSplashscreen()
    }

    func claimDownloadAttemptForTesting() -> UInt64 {
        downloadLock.lock()
        defer { downloadLock.unlock() }
        downloadInProgress = true
        downloadStartTime = Date()
        currentDownloadAttemptId &+= 1
        return currentDownloadAttemptId
    }

    func toJsonForTesting(object: Any) -> String {
        self.toJson(object: object)
    }

    func makeItunesLookupURLForTesting(bundleId: String, country: String? = nil) -> URL? {
        self.makeItunesLookupURL(bundleId: bundleId, country: country)
    }

    func makeAppStoreAppURLForTesting(appId: String) -> URL? {
        self.makeAppStoreAppURL(appId: appId)
    }

    func makeAppStoreFallbackURLForTesting(bundleId: String) -> URL? {
        self.makeAppStoreFallbackURL(bundleId: bundleId)
    }

    var downloadActiveVersionNameForTesting: String? {
        downloadLock.lock()
        defer { downloadLock.unlock() }
        return downloadActiveVersionName
    }

    func setPeriodCheckDelayForTesting(_ seconds: Int) {
        self.periodCheckDelay = Self.normalizedPeriodCheckDelaySeconds(seconds)
    }

    var hasPeriodicUpdateTimerForTesting: Bool {
        self.periodicUpdateTimer != nil
    }

    var hasConsumedOnLaunchDirectUpdateForTesting: Bool {
        self.getOnLaunchDirectUpdateUsed()
    }

    func setVersionDownloadInProgressForTesting(version: String, startedAt: Date = Date()) {
        downloadLock.lock()
        defer { downloadLock.unlock() }
        downloadInProgress = true
        downloadActiveVersionName = version
        downloadStartTime = startedAt
    }

    var isDownloadInProgressForTesting: Bool {
        downloadLock.lock()
        defer { downloadLock.unlock() }
        return downloadInProgress
    }

    func shouldRetryDownloadForExistingBundleForTesting(
        _ bundle: BundleInfo,
        latestVersionName: String,
        current: BundleInfo
    ) -> Bool {
        self.shouldRetryDownloadForExistingBundle(bundle, latestVersionName: latestVersionName, current: current)
    }

    /// Emits `breakingAvailable` and its deprecated alias `majorAvailable` for `version`. Empty versions are skipped.
    private func notifyBreakingEvents(version: String) {
        guard !version.isEmpty else {
            return
        }
        let payload: [String: Any] = ["version": version]
        self.notifyListenersOnMain("breakingAvailable", data: payload)
        self.notifyListenersOnMain(Self.deprecatedMajorAvailableEvent, data: payload)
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

    private static let appStorePathSeparatorScalar = UnicodeScalar(UInt8(47))
    private static let appStorePathSegmentAllowedCharacters = CharacterSet.urlPathAllowed.subtracting(
        CharacterSet(charactersIn: appStorePathSeparatorScalar...appStorePathSeparatorScalar)
    )

    private static func urlPath(segments: [String]) -> String {
        let separator = String(appStorePathSeparatorScalar)
        return separator + segments.joined(separator: separator)
    }

    static let manifestFallbackDownloadUrl: URL = {
        var components = URLComponents()
        components.scheme = "https"
        components.host = "404.capgo.app"
        components.path = urlPath(segments: ["no.zip"])
        guard let url = components.url else {
            preconditionFailure("Failed to construct manifest fallback URL")
        }
        return url
    }()

    private func makeItunesLookupURL(bundleId: String, country: String? = nil) -> URL? {
        let trimmedBundleId = bundleId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedBundleId.isEmpty else {
            return nil
        }
        var components = URLComponents()
        components.scheme = "https"
        components.host = "itunes.apple.com"
        components.path = Self.urlPath(segments: ["lookup"])
        var queryItems = [URLQueryItem(name: "bundleId", value: trimmedBundleId)]
        if let country {
            let trimmedCountry = country.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmedCountry.isEmpty {
                queryItems.append(URLQueryItem(name: "country", value: trimmedCountry))
            }
        }
        components.queryItems = queryItems
        return components.url
    }

    private func makeAppStoreAppURL(appId: String) -> URL? {
        let trimmedAppId = appId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedAppId.isEmpty,
              let encodedAppId = trimmedAppId.addingPercentEncoding(withAllowedCharacters: Self.appStorePathSegmentAllowedCharacters) else {
            return nil
        }
        var components = URLComponents()
        components.scheme = "https"
        components.host = "apps.apple.com"
        components.percentEncodedPath = Self.urlPath(segments: ["app", "id\(encodedAppId)"])
        return components.url
    }

    private func makeAppStoreFallbackURL(bundleId: String) -> URL? {
        let trimmedBundleId = bundleId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedBundleId.isEmpty,
              let encodedBundleId = trimmedBundleId.addingPercentEncoding(withAllowedCharacters: Self.appStorePathSegmentAllowedCharacters) else {
            return nil
        }
        var components = URLComponents()
        components.scheme = "https"
        components.host = "apps.apple.com"
        components.percentEncodedPath = Self.urlPath(segments: ["app", encodedBundleId])
        return components.url
    }

    func openAppStoreFromNativeUpdatePrompt() {
        let bundleId = implementation.appId
        DispatchQueue.global(qos: .background).async {
            guard let url = self.makeItunesLookupURL(bundleId: bundleId) else {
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

                guard let appStoreUrl = self.makeAppStoreAppURL(appId: String(trackId)) else {
                    self.logger.error("Invalid App Store URL from native update prompt")
                    return
                }
                self.openAppStorePageFromNativeUpdatePrompt(url: appStoreUrl)
            }
            task.resume()
        }
    }

    private func openAppStorePageFromNativeUpdatePrompt(url: URL) {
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
        taskToken: BackgroundTaskToken? = nil,
        downloadAttemptId: UInt64? = nil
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
            taskToken: taskToken,
            downloadAttemptId: downloadAttemptId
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
        taskToken: BackgroundTaskToken? = nil,
        downloadAttemptId: UInt64? = nil
    ) {
        // Clear download in progress flag only if a newer download attempt has not already taken over.
        downloadLock.lock()
        if downloadAttemptId == nil || self.currentDownloadAttemptId == downloadAttemptId {
            downloadInProgress = false
            downloadActiveVersionName = nil
            downloadStartTime = nil
        }
        downloadLock.unlock()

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
        self.endBackGroundTask(token: taskToken)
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

    private func clearDownloadInProgressState(downloadAttemptId: UInt64? = nil) {
        downloadLock.lock()
        defer { downloadLock.unlock() }
        if downloadAttemptId == nil || self.currentDownloadAttemptId == downloadAttemptId {
            downloadInProgress = false
            downloadActiveVersionName = nil
            downloadStartTime = nil
        }
    }

    func runBackgroundDownloadWork(_ work: @escaping () -> Void) {
        // Live update checks/downloads are user-visible work. Using `.background`
        // lets the scheduler starve them for minutes while the app is active.
        DispatchQueue.global(qos: .userInitiated).async(execute: work)
    }

    private func isCurrentDownloadAttempt(_ attemptId: UInt64) -> Bool {
        downloadLock.lock()
        defer { downloadLock.unlock() }
        return downloadInProgress && currentDownloadAttemptId == attemptId
    }

    @discardableResult
    func startDownloadBackgroundTask(forAttemptId attemptId: UInt64? = nil) -> BackgroundTaskToken {
        backgroundTaskRegistrationLock.lock()
        let token = BackgroundTaskToken()
        if let attemptId, !self.isCurrentDownloadAttempt(attemptId) {
            token.ended = true
            backgroundTaskRegistrationLock.unlock()
            return token
        }
        self.pendingBackgroundTaskToken = token
        self.pendingBackgroundTaskAttemptId = attemptId
        defer {
            self.pendingBackgroundTaskToken = nil
            self.pendingBackgroundTaskAttemptId = nil
            backgroundTaskRegistrationLock.unlock()
        }
        self.beginDownloadBackgroundTask()
        // If a test subclass overrides beginDownloadBackgroundTask() as a no-op,
        // still track token ownership so late completions cannot retire a newer worker's token.
        var staleTaskToEnd: UIBackgroundTaskIdentifier = .invalid
        self.backgroundTaskLock.lock()
        let isStillCurrent = attemptId.map { self.isCurrentDownloadAttempt($0) } ?? true
        if isStillCurrent && self.backgroundTaskToken !== token && !token.ended {
            if let previousToken = self.backgroundTaskToken {
                previousToken.ended = true
                previousToken.id = .invalid
            }
            self.backgroundTaskToken = token
        } else if !isStillCurrent && !token.ended {
            staleTaskToEnd = token.id
            token.ended = true
            token.id = .invalid
            if self.backgroundTaskToken === token {
                self.backgroundTaskID = .invalid
                self.backgroundTaskToken = nil
            }
        }
        self.backgroundTaskLock.unlock()
        if staleTaskToEnd != .invalid {
            self.endPlatformBackgroundTask(staleTaskToEnd)
        }
        return token
    }

    private static func isInsufficientDiskSpaceError(_ error: Error) -> Bool {
        if case CustomError.insufficientDiskSpace = error {
            return true
        }
        return false
    }

    private func handleDownloadBackgroundTaskExpiration(token: BackgroundTaskToken) {
        self.backgroundTaskLock.lock()
        token.expired = true
        let taskToEnd: UIBackgroundTaskIdentifier
        if !token.ended && token.id != .invalid {
            taskToEnd = token.id
            token.ended = true
            token.id = .invalid
            if self.backgroundTaskToken === token {
                self.backgroundTaskID = .invalid
                self.backgroundTaskToken = nil
            }
        } else {
            taskToEnd = .invalid
        }
        self.backgroundTaskLock.unlock()
        if taskToEnd != .invalid {
            self.endPlatformBackgroundTask(taskToEnd)
        }
    }

    func beginDownloadBackgroundTask() {
        let token = self.pendingBackgroundTaskToken ?? BackgroundTaskToken()
        let attemptId = self.pendingBackgroundTaskAttemptId
        let registerTask = { [weak self] in
            guard let self else {
                return
            }
            if let attemptId, !self.isCurrentDownloadAttempt(attemptId) {
                self.backgroundTaskLock.lock()
                token.ended = true
                self.backgroundTaskLock.unlock()
                return
            }
            let newTaskID = self.beginPlatformBackgroundTask(withName: "Finish Download Tasks") { [weak self] in
                self?.handleDownloadBackgroundTaskExpiration(token: token)
            }

            var previousTaskID: UIBackgroundTaskIdentifier = .invalid
            var staleOrExpiredTaskID: UIBackgroundTaskIdentifier = .invalid

            self.backgroundTaskLock.lock()
            let isStillCurrent = attemptId.map { self.isCurrentDownloadAttempt($0) } ?? true
            if token.expired || !isStillCurrent {
                token.ended = true
                staleOrExpiredTaskID = newTaskID
            } else {
                token.id = newTaskID
                previousTaskID = self.backgroundTaskID
                if let previousToken = self.backgroundTaskToken {
                    previousToken.ended = true
                    previousToken.id = .invalid
                }
                self.backgroundTaskID = newTaskID
                self.backgroundTaskToken = token
            }
            self.backgroundTaskLock.unlock()

            if staleOrExpiredTaskID != .invalid {
                self.endPlatformBackgroundTask(staleOrExpiredTaskID)
            }
            if previousTaskID != .invalid && previousTaskID != newTaskID {
                self.endPlatformBackgroundTask(previousTaskID)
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

    enum BackgroundDownloadAdmission {
        case queued
        /// Another auto-update download already owns the in-progress flag.
        case alreadyRunning
        /// Nothing was scheduled (preview session, invalid update URL).
        case unavailable
    }

    @discardableResult
    func backgroundDownload() -> BackgroundDownloadAdmission {
        #if CAPGO_UPDATER_PREVIEW
        if self.shouldBlockAutoUpdateForPreviewSession() {
            return .unavailable
        }
        #endif
        // Test and set the in-progress flag in one lock section so two checks cannot both start
        // (and both charge a retry for) the same version.
        downloadLock.lock()
        if downloadInProgress {
            let timedOut = downloadStartTime.map { Date().timeIntervalSince($0) > downloadTimeout } ?? false
            if !timedOut {
                downloadLock.unlock()
                logger.info("Auto-update download already in progress, skipping this check")
                return .alreadyRunning
            }
        }
        downloadInProgress = true
        downloadActiveVersionName = nil
        downloadStartTime = Date()
        currentDownloadAttemptId &+= 1
        let downloadAttemptId = currentDownloadAttemptId
        downloadLock.unlock()

        nextBundleLock.lock()
        let initialQueuedBundleGeneration = self.queuedBundleGeneration
        nextBundleLock.unlock()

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
        let currentUpdateUrl = self.getUpdateUrl().trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = Self.validatedHttpEndpointUrl(currentUpdateUrl) else {
            logger.error("Error no url or wrong format")
            // Clear the flag if we return early
            self.clearDownloadInProgressState(downloadAttemptId: downloadAttemptId)
            return .unavailable
        }

        if plannedDirectUpdate {
            self.beginLaunchCheck(timeoutGeneration: timeoutGeneration)
        }
        self.runBackgroundDownloadWork {
            defer {
                if plannedDirectUpdate {
                    self.endLaunchCheck(timeoutGeneration: timeoutGeneration)
                }
            }
            #if CAPGO_UPDATER_PREVIEW
            if self.shouldBlockAutoUpdateForPreviewSession() {
                self.clearDownloadInProgressState(downloadAttemptId: downloadAttemptId)
                return
            }
            #endif
            let taskToken = self.startDownloadBackgroundTask(forAttemptId: downloadAttemptId)
            self.logger.info("Check for update via \(currentUpdateUrl)")
            let res = self.implementation.getLatest(url: url, channel: nil)
            var current = self.implementation.getCurrentBundle()
            #if CAPGO_UPDATER_PREVIEW
            if self.shouldBlockAutoUpdateForPreviewSession() {
                self.clearDownloadInProgressState(downloadAttemptId: downloadAttemptId)
                self.endBackGroundTask(token: taskToken)
                return
            }
            #endif

            // Handle network errors and other failures first
            let backendError = res.error ?? ""
            let backendKind = res.kind ?? ""
            if !backendError.isEmpty || !backendKind.isEmpty {
                self.endBackgroundDownloadAfterLatestError(
                    backendError: backendError,
                    res: res,
                    current: current,
                    plannedDirectUpdate: plannedDirectUpdate,
                    taskToken: taskToken,
                    downloadAttemptId: downloadAttemptId
                )
                return
            }
            // File mutations wait here. getLatest already ran in parallel with cleanup.
            do {
                try self.waitForCleanupIfNeeded()
            } catch {
                self.logger.error("Cleanup still running, skipping download")
                self.clearDownloadInProgressState(downloadAttemptId: downloadAttemptId)
                self.endBackGroundTask(token: taskToken)
                return
            }
            current = self.implementation.getCurrentBundle()
            if res.version == "builtin" || (!res.version.isEmpty && res.version == current.getVersionName()) {
                // The server moved away from the failed bundle: a later re-promotion may download it again.
                self.implementation.clearFailedActivation()
            }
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
                        taskToken: taskToken,
                        downloadAttemptId: downloadAttemptId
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
                        taskToken: taskToken,
                        downloadAttemptId: downloadAttemptId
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
                        taskToken: taskToken,
                        downloadAttemptId: downloadAttemptId
                    )
                }
                return
            }
            let sessionKey = res.sessionKey ?? ""
            let latestVersionName = res.version
            let effectiveManifest: [ManifestEntry]? = {
                guard let manifest = res.manifest, !manifest.isEmpty else {
                    return nil
                }
                return manifest
            }()
            let trimmedResUrl = res.url.trimmingCharacters(in: .whitespacesAndNewlines)
            let downloadUrl: URL
            if !trimmedResUrl.isEmpty, let parsedDownloadUrl = URL(string: trimmedResUrl) {
                downloadUrl = parsedDownloadUrl
            } else if effectiveManifest != nil {
                downloadUrl = Self.manifestFallbackDownloadUrl
            } else {
                self.notifyBreakingEventsIfNeeded(response: res, version: latestVersionName)
                self.logger.error("Error no url or wrong format")
                self.endBackGroundTaskWithNotif(
                    msg: "Error no url or wrong format",
                    latestVersionName: latestVersionName,
                    current: current,
                    plannedDirectUpdate: plannedDirectUpdate,
                    taskToken: taskToken,
                    downloadAttemptId: downloadAttemptId
                )
                return
            }
            if latestVersionName != "" && current.getVersionName() != latestVersionName {
                let offeredChecksum = effectiveManifest == nil && !res.checksum.isEmpty
                    ? try? CryptoCipher.decryptChecksum(checksum: res.checksum, publicKey: self.implementation.publicKey)
                    : nil
                if self.implementation.isFailedActivationOffer(version: latestVersionName, offeredChecksum: offeredChecksum) {
                    self.logger.info("Latest bundle \(latestVersionName) already failed to activate, skipping automatic download")
                    self.endBackGroundTaskWithNotif(
                        msg: "Latest version already failed to activate",
                        latestVersionName: latestVersionName,
                        current: current,
                        error: false,
                        plannedDirectUpdate: plannedDirectUpdate,
                        taskToken: taskToken,
                        downloadAttemptId: downloadAttemptId
                    )
                    return
                }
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
                            taskToken: taskToken,
                            downloadAttemptId: downloadAttemptId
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
                            taskToken: taskToken,
                            downloadAttemptId: downloadAttemptId
                        )
                        return
                    }
                    var prebuiltManifestDescriptor: VersionDownloadDescriptor?
                    var prebuiltValidatedManifest: [ManifestEntry]?
                    var requestedManifestEntries: [ManifestFingerprintEntry]?
                    if let manifest = effectiveManifest {
                        let validated = try self.validateAndBuildDownloadDescriptor(
                            url: downloadUrl,
                            version: latestVersionName,
                            sessionKey: sessionKey,
                            expectedZipChecksum: "",
                            manifestEntries: manifest
                        )
                        prebuiltManifestDescriptor = validated.descriptor
                        prebuiltValidatedManifest = validated.validatedManifest
                        if case let .manifest(entries, _) = validated.descriptor {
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

                    let diskMatch = versionSnapshot.diskMatch
                    var nextImpl = diskMatch ?? versionSnapshot.registryMatch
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
                            taskToken: taskToken,
                            downloadAttemptId: downloadAttemptId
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
                    // The instance check also returns false once retries are exhausted, so incomplete rows are excluded
                    // explicitly: a mismatch on one must not start an uncharged download past the retry cap.
                    if let existing = nextImpl,
                       !existing.isErrorStatus(),
                       !Self.shouldRetryDownloadForExistingBundle(existing),
                       !self.shouldRetryDownloadForExistingBundle(
                        existing,
                        latestVersionName: latestVersionName,
                        current: current
                       ),
                       let requestedManifestEntries {
                        let recorded = self.recordedDownloadFingerprint(bundleId: existing.getId())
                            ?? versionSnapshot.recordedFingerprint
                        if let recorded {
                            hasMismatchedManifestFingerprint = recorded != .manifest(requestedManifestEntries)
                        } else {
                            hasMismatchedManifestFingerprint = false
                        }
                    } else {
                        hasMismatchedManifestFingerprint = false
                    }
                    if effectiveManifest == nil && res.checksum.isEmpty && !retainedErrorBlocksAutoUpdate {
                        self.deleteStaleIncompleteBundleIfIdle(version: latestVersionName)
                        self.logger.error("No checksum provided")
                        self.implementation.sendStats(action: "checksum_required", versionName: latestVersionName)
                        self.endBackGroundTaskWithNotif(
                            msg: "Checksum required",
                            latestVersionName: latestVersionName,
                            current: current,
                            plannedDirectUpdate: plannedDirectUpdate,
                            taskToken: taskToken,
                            downloadAttemptId: downloadAttemptId
                        )
                        return
                    }
                    let offeredZipChecksum: String?
                    if effectiveManifest == nil, !res.checksum.isEmpty {
                        offeredZipChecksum = try? CryptoCipher.decryptChecksum(
                            checksum: res.checksum,
                            publicKey: self.implementation.publicKey
                        )
                    } else {
                        offeredZipChecksum = nil
                    }
                    // When a server offers a ZIP update with a valid checksum, only reuse an already-stored
                    // bundle if its stored ZIP checksum matches `offeredZipChecksum`; otherwise fetch the ZIP.
                    var hasMismatchedZipChecksum = false
                    if !retainedErrorBlocksAutoUpdate,
                       !prNeedsDownload,
                       !inFlightDownload,
                       let offeredZipChecksum,
                       !offeredZipChecksum.isEmpty,
                       let existing = nextImpl {
                        let preferred = self.preferredAutoUpdateBundle(
                            existing: existing,
                            latestVersionName: latestVersionName,
                            offeredZipChecksum: offeredZipChecksum
                        )
                        if let preferred,
                           !preferred.isErrorStatus(),
                           !Self.shouldRetryDownloadForExistingBundle(preferred),
                           !preferred.getChecksum().isEmpty,
                           preferred.getChecksum() == offeredZipChecksum {
                            nextImpl = preferred
                        } else if let matchingZip = versionSnapshot.matchingBundles
                                    .first(where: { candidate in
                                        !candidate.isErrorStatus()
                                            && !Self.shouldRetryDownloadForExistingBundle(candidate)
                                            && !candidate.getChecksum().isEmpty
                                            && candidate.getChecksum() == offeredZipChecksum
                                            && self.implementation.isBundleOnDisk(id: candidate.getId())
                                    }) {
                            nextImpl = matchingZip
                        } else {
                            hasMismatchedZipChecksum = true
                        }
                    }
                    let needsDownload = !retainedErrorBlocksAutoUpdate
                        && (prNeedsDownload || inFlightDownload || hasMismatchedManifestFingerprint || hasMismatchedZipChecksum)
                    if !needsDownload, !retainedErrorBlocksAutoUpdate, let existing = nextImpl {
                        nextImpl = self.preferredAutoUpdateBundle(
                            existing: existing,
                            latestVersionName: latestVersionName,
                            offeredZipChecksum: offeredZipChecksum,
                            requestedManifest: requestedManifestEntries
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
                            taskToken: taskToken,
                            downloadAttemptId: downloadAttemptId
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
                                taskToken: taskToken,
                                downloadAttemptId: downloadAttemptId
                            )
                            return
                        }
                        if effectiveManifest == nil && res.checksum.isEmpty {
                            self.deleteStaleIncompleteBundleIfIdle(version: latestVersionName)
                            self.logger.error("No checksum provided")
                            self.implementation.sendStats(action: "checksum_required", versionName: latestVersionName)
                            self.endBackGroundTaskWithNotif(
                                msg: "Checksum required",
                                latestVersionName: latestVersionName,
                                current: current,
                                plannedDirectUpdate: plannedDirectUpdate,
                                taskToken: taskToken,
                                downloadAttemptId: downloadAttemptId
                            )
                            return
                        }
                        if effectiveManifest == nil {
                            expectedZipChecksum = try CryptoCipher.decryptChecksum(
                                checksum: res.checksum,
                                publicKey: self.implementation.publicKey
                            )
                        }
                        let descriptor: VersionDownloadDescriptor
                        if let prebuiltManifestDescriptor {
                            descriptor = prebuiltManifestDescriptor
                        } else {
                            let validated = try self.validateAndBuildDownloadDescriptor(
                                url: downloadUrl,
                                version: latestVersionName,
                                sessionKey: sessionKey,
                                expectedZipChecksum: expectedZipChecksum ?? "",
                                manifestEntries: effectiveManifest
                            )
                            descriptor = validated.descriptor
                            if prebuiltValidatedManifest == nil {
                                prebuiltValidatedManifest = validated.validatedManifest
                            }
                        }
                        let sourceIdentity = Self.downloadSourceIdentity(url: downloadUrl, manifestEntries: effectiveManifest)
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
                                    return !candidate.getChecksum().isEmpty && candidate.getChecksum().lowercased() == expectedZipChecksum.lowercased()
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
                            if let manifest = prebuiltValidatedManifest ?? effectiveManifest {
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
                            taskToken: taskToken,
                            downloadAttemptId: downloadAttemptId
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
                            taskToken: taskToken,
                            downloadAttemptId: downloadAttemptId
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
                            taskToken: taskToken,
                            downloadAttemptId: downloadAttemptId
                        )
                        return
                    }
                    #if CAPGO_UPDATER_PREVIEW
                    if self.shouldBlockAutoUpdateForPreviewSession() {
                        self.clearDownloadInProgressState(downloadAttemptId: downloadAttemptId)
                        self.endBackGroundTask(token: taskToken)
                        return
                    }
                    #endif
                    if effectiveManifest == nil {
                        res.checksum = try expectedZipChecksum ?? CryptoCipher.decryptChecksum(
                            checksum: res.checksum,
                            publicKey: self.implementation.publicKey
                        )
                        CryptoCipher.logChecksumInfo(label: "Bundle checksum", hexChecksum: next.getChecksum())
                        CryptoCipher.logChecksumInfo(label: "Expected checksum", hexChecksum: res.checksum)
                        if next.getChecksum().lowercased() != res.checksum.lowercased() {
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
                                taskToken: taskToken,
                                downloadAttemptId: downloadAttemptId
                            )
                            return
                        }
                    }
                    #if CAPGO_UPDATER_PREVIEW
                    if self.shouldBlockAutoUpdateForPreviewSession() {
                        self.clearDownloadInProgressState(downloadAttemptId: downloadAttemptId)
                        self.endBackGroundTask(token: taskToken)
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
                            taskToken: taskToken,
                            downloadAttemptId: downloadAttemptId
                        )
                        return
                    }
                    let directUpdateAllowed = plannedDirectUpdate && self.isDirectUpdateAllowedAfterDownload(timeoutGeneration: timeoutGeneration)
                    if directUpdateAllowed {
                        let delayUpdatePreferences = UserDefaults.standard.string(forKey: DelayUpdateUtils.DELAY_CONDITION_PREFERENCES) ?? "[]"
                        let delayConditionList = DelayUpdateUtils.parseDelayConditions(json: delayUpdatePreferences)
                        if !delayConditionList.isEmpty {
                            self.logger.info("Update delayed until delay conditions met")
                            switch self.queueBundleForNextBackgroundInstall(
                                resolvedNext,
                                preservingAppQueueSince: initialQueuedBundleGeneration
                            ) {
                            case .queued:
                                self.notifyListenersOnMain("updateAvailable", data: ["bundle": resolvedNext.toJSON()])
                                self.endBackGroundTaskWithNotif(
                                    msg: "Update delayed until delay conditions met",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    error: false,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    taskToken: taskToken,
                                    downloadAttemptId: downloadAttemptId
                                )
                            case .keptAppQueue:
                                self.notifyListenersOnMain("updateAvailable", data: ["bundle": resolvedNext.toJSON()])
                                self.endBackGroundTaskWithNotif(
                                    msg: "Update delayed; keeping the next bundle queued by the app",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    error: false,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    taskToken: taskToken,
                                    downloadAttemptId: downloadAttemptId
                                )
                            case .alreadyActive:
                                self.endBackGroundTaskWithNotif(
                                    msg: "No need to update",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    error: false,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    taskToken: taskToken,
                                    downloadAttemptId: downloadAttemptId
                                )
                            case .rejectedError:
                                self.endBackGroundTaskWithNotif(
                                    msg: "Latest version is in error state. Aborting update.",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    taskToken: taskToken,
                                    downloadAttemptId: downloadAttemptId
                                )
                            case .failed:
                                self.endBackGroundTaskWithNotif(
                                    msg: "Update delayed, but next bundle could not be queued",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    taskToken: taskToken,
                                    downloadAttemptId: downloadAttemptId
                                )
                            }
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
                                taskToken: taskToken,
                                downloadAttemptId: downloadAttemptId
                            )
                        } else if directUpdateResult == .alreadyActive || directUpdateResult == .superseded {
                            self.endBackGroundTaskWithNotif(
                                msg: "No need to update",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                taskToken: taskToken,
                                downloadAttemptId: downloadAttemptId
                            )
                        } else if directUpdateResult == .rejectedError {
                            self.endBackGroundTaskWithNotif(
                                msg: "Latest version is in error state. Aborting update.",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                plannedDirectUpdate: plannedDirectUpdate,
                                taskToken: taskToken,
                                downloadAttemptId: downloadAttemptId
                            )
                        } else if directUpdateResult == .failedKeepingAppQueue {
                            self.endBackGroundTaskWithNotif(
                                msg: "Direct update reload failed; keeping the next bundle queued by the app",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                plannedDirectUpdate: plannedDirectUpdate,
                                taskToken: taskToken,
                                downloadAttemptId: downloadAttemptId
                            )
                        } else {
                            switch self.queueBundleForNextBackgroundInstall(
                                resolvedNext,
                                preservingAppQueueSince: initialQueuedBundleGeneration
                            ) {
                            case .queued:
                                self.notifyListenersOnMain("updateAvailable", data: ["bundle": resolvedNext.toJSON()])
                                self.endBackGroundTaskWithNotif(
                                    msg: "Direct update reload failed, update will install next background",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    error: false,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    taskToken: taskToken,
                                    downloadAttemptId: downloadAttemptId
                                )
                            case .keptAppQueue:
                                self.notifyListenersOnMain("updateAvailable", data: ["bundle": resolvedNext.toJSON()])
                                self.endBackGroundTaskWithNotif(
                                    msg: "Direct update reload failed; keeping the next bundle queued by the app",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    error: false,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    taskToken: taskToken,
                                    downloadAttemptId: downloadAttemptId
                                )
                            case .alreadyActive:
                                self.endBackGroundTaskWithNotif(
                                    msg: "No need to update",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    error: false,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    taskToken: taskToken,
                                    downloadAttemptId: downloadAttemptId
                                )
                            case .rejectedError:
                                self.endBackGroundTaskWithNotif(
                                    msg: "Latest version is in error state. Aborting update.",
                                    latestVersionName: latestVersionName,
                                    current: self.implementation.getCurrentBundle(),
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    taskToken: taskToken,
                                    downloadAttemptId: downloadAttemptId
                                )
                            case .failed:
                                self.endBackGroundTaskWithNotif(
                                    msg: "Direct update reload failed, and next bundle could not be queued",
                                    latestVersionName: latestVersionName,
                                    current: current,
                                    plannedDirectUpdate: plannedDirectUpdate,
                                    taskToken: taskToken,
                                    downloadAttemptId: downloadAttemptId
                                )
                            }
                        }
                    } else if self.shouldAutoSetNextBundle() {
                        if plannedDirectUpdate && !directUpdateAllowed {
                            self.logger.info("Direct update skipped because splashscreen timeout occurred. Update will install on next app background.")
                        }
                        switch self.queueBundleForNextBackgroundInstall(
                            resolvedNext,
                            preservingAppQueueSince: initialQueuedBundleGeneration
                        ) {
                        case .queued:
                            self.notifyListenersOnMain("updateAvailable", data: ["bundle": resolvedNext.toJSON()])
                            // A direct update that missed its window waits for the next background.
                            let installed = !plannedDirectUpdate && self.installNextIfInBackground()
                            self.endBackGroundTaskWithNotif(
                                msg: installed ? "update downloaded and installed in background" : "update downloaded, will install next background",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                taskToken: taskToken,
                                downloadAttemptId: downloadAttemptId
                            )
                        case .keptAppQueue:
                            self.notifyListenersOnMain("updateAvailable", data: ["bundle": resolvedNext.toJSON()])
                            self.endBackGroundTaskWithNotif(
                                msg: "Update downloaded; keeping the next bundle queued by the app",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                taskToken: taskToken,
                                downloadAttemptId: downloadAttemptId
                            )
                        case .alreadyActive:
                            self.endBackGroundTaskWithNotif(
                                msg: "No need to update",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                error: false,
                                plannedDirectUpdate: plannedDirectUpdate,
                                taskToken: taskToken,
                                downloadAttemptId: downloadAttemptId
                            )
                        case .rejectedError:
                            self.endBackGroundTaskWithNotif(
                                msg: "Latest version is in error state. Aborting update.",
                                latestVersionName: latestVersionName,
                                current: self.implementation.getCurrentBundle(),
                                plannedDirectUpdate: plannedDirectUpdate,
                                taskToken: taskToken,
                                downloadAttemptId: downloadAttemptId
                            )
                        case .failed:
                            self.endBackGroundTaskWithNotif(
                                msg: "Update downloaded, but next bundle could not be queued",
                                latestVersionName: latestVersionName,
                                current: current,
                                plannedDirectUpdate: plannedDirectUpdate,
                                taskToken: taskToken,
                                downloadAttemptId: downloadAttemptId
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
                            taskToken: taskToken,
                            downloadAttemptId: downloadAttemptId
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
                        taskToken: taskToken,
                        downloadAttemptId: downloadAttemptId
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
                        taskToken: taskToken,
                        downloadAttemptId: downloadAttemptId
                    )
                    return
                } catch {
                    self.logger.error("Error downloading file \(error.localizedDescription)")
                    let current: BundleInfo = self.implementation.getCurrentBundle()
                    let isInsufficientDiskSpace = Self.isInsufficientDiskSpaceError(error)
                    self.endBackGroundTaskWithNotif(
                        msg: (error as? ObjectSavableError) == .checksum ? "Error checksum" : "Error downloading file",
                        latestVersionName: latestVersionName,
                        current: current,
                        plannedDirectUpdate: plannedDirectUpdate,
                        sendStats: !isInsufficientDiskSpace,
                        taskToken: taskToken,
                        downloadAttemptId: downloadAttemptId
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
                    taskToken: taskToken,
                    downloadAttemptId: downloadAttemptId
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

    /// Immediate background install applies to deferred updates only: `atBackground`, and `atInstall` once its
    /// first-use direct update is spent.
    /// Direct-update modes retry from `appMovedToForeground` when a reload failed earlier.
    private func shouldInstallQueuedBundleWhileInBackground() -> Bool {
        autoUpdateMode == Self.autoUpdateModeBackground
            || (autoUpdateMode == Self.autoUpdateModeInstall && !wasRecentlyInstalledOrUpdated)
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
        // Decide and activate under nextBundleLock, like set(), so a concurrent direct update sees this
        // activation through activeBundleGeneration. The reload runs after releasing the lock.
        self.nextBundleLock.lock()
        let current: BundleInfo = self.implementation.getCurrentBundle()
        let next: BundleInfo? = self.implementation.getNextBundle()

        if next != nil && !next!.isErrorStatus() && next!.getVersionName() != current.getVersionName() {
            logger.info("Next bundle is: \(next!.toString())")
            let resetState = self.implementation.captureResetState()
            let previousNextStatus = self.implementation.getBundleInfo(id: next!.getId()).getStatus()
            guard self.implementation.set(bundle: next!) else {
                self.nextBundleLock.unlock()
                logger.error("Update to bundle: \(next!.toString()) Failed!")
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
                self.restoreBundleStatusAfterFailedActivation(id: next!.getId(), previousStatus: previousNextStatus)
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
        guard JSONSerialization.isValidJSONObject(object),
              let data = try? JSONSerialization.data(withJSONObject: object, options: []) else {
            return ""
        }
        return String(data: data, encoding: String.Encoding.utf8) ?? ""
    }

    @objc func appMovedToForeground() {
        self.appInBackground = false
        appHealthTracker?.markForeground(true)
        let current: BundleInfo = self.implementation.getCurrentBundle()
        self.implementation.resetStatsBackoff()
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
            if self.splashscreenTimeoutRemaining != nil {
                self.scheduleSplashscreenTimeout()
            }
            self.sendReadyToJs(current: current, msg: "disabled")
        }
        self.checkAppReady()
    }

    private var periodicUpdateTimer: Timer?

    @objc func checkForUpdateAfterDelay() {
        if Thread.isMainThread {
            self.schedulePeriodicUpdateTimerOnMain()
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.schedulePeriodicUpdateTimerOnMain()
            }
        }
    }

    private func schedulePeriodicUpdateTimerOnMain() {
        // Clean up any existing timer first so disabling or changing updateUrl never leaves a stale timer.
        self.periodicUpdateTimer?.invalidate()
        self.periodicUpdateTimer = nil

        if self.periodCheckDelay == 0 || !self._isAutoUpdateEnabled() {
            return
        }
        guard Self.validatedHttpEndpointUrl(self.getUpdateUrl()) != nil else {
            self.logger.error("Error no url or wrong format")
            return
        }

        let timer = Timer(timeInterval: TimeInterval(self.periodCheckDelay), repeats: true) { [weak self] timer in
            guard let self else {
                timer.invalidate()
                return
            }
            self.dispatchPeriodicUpdateCheck()
        }
        self.periodicUpdateTimer = timer
        RunLoop.main.add(timer, forMode: .common)
    }

    private func dispatchPeriodicUpdateCheck() {
        guard let url = Self.validatedHttpEndpointUrl(self.getUpdateUrl()) else {
            self.logger.error("Error no url or wrong format")
            return
        }
        DispatchQueue.global(qos: .utility).async {
            self.runPeriodicUpdateCheck(url: url)
        }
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
        self.pauseSplashscreenTimeout()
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

            if !self.shouldUseDirectUpdate(consumeAtInstall: false) {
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

    #if !CAPGO_UPDATER_SHAKE_MENU
    private func warnShakeMenuExcluded() {
        logger.warn(
            "Native gesture code was excluded at cap sync. In plugins.CapacitorUpdater, set keepShakeMenu, shakeMenu, " +
                "allowShakeChannelSelector or allowPreview to true, or stripShakeMenu to false, then run cap sync and rebuild."
        )
    }
    #endif

    @objc func setShakeMenu(_ call: CAPPluginCall) {
        guard let enabled = call.getBool("enabled") else {
            logger.error("setShakeMenu called without enabled parameter")
            call.reject("setShakeMenu called without enabled parameter")
            return
        }

        self.shakeMenuEnabled = enabled
        #if CAPGO_UPDATER_SHAKE_MENU
        self.syncShakeMenuGestureRecognizer()
        logger.info("Shake menu \(enabled ? "enabled" : "disabled") with \(self.shakeMenuGesture) gesture")
        #else
        warnShakeMenuExcluded()
        #endif
        call.resolve()
    }

    @objc func isShakeMenuEnabled(_ call: CAPPluginCall) {
        #if !CAPGO_UPDATER_SHAKE_MENU
        warnShakeMenuExcluded()
        #endif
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
        #if CAPGO_UPDATER_SHAKE_MENU
        self.syncShakeMenuGestureRecognizer()
        logger.info("Shake channel selector \(enabled ? "enabled" : "disabled")")
        #else
        warnShakeMenuExcluded()
        #endif
        call.resolve()
    }

    @objc func isShakeChannelSelectorEnabled(_ call: CAPPluginCall) {
        call.resolve([
            "enabled": self.shakeChannelSelectorEnabled
        ])
    }

    #if !CAPGO_UPDATER_PREVIEW
    @objc func resetPreview(_ call: CAPPluginCall) {
        call.resolve()
    }
    #endif

    func restoreNextBundleSnapshotWithGeneration(previousNextBundleId: String?) {
        self.nextBundleLock.lock()
        let outcome = self.implementation.restoreNextBundleSnapshotOutcome(previousNextBundleId: previousNextBundleId)
        if outcome.changed {
            self.queuedBundleGeneration &+= 1
        }
        self.nextBundleLock.unlock()
        if let notifiedBundle = outcome.notifiedBundle {
            self.implementation.notifyListeners("setNext", ["bundle": notifiedBundle.toJSON()])
        }
    }

    func restorePreviewPreviousNextBundle(defaults: UserDefaults = .standard) {
        self.restoreNextBundleSnapshotWithGeneration(
            previousNextBundleId: defaults.string(forKey: self.previewPreviousNextBundleDefaultsKey)
        )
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
    /// Restores the saved live bundle and channel state if an installed app upgrades
    /// from a preview-enabled build to a stripped build while a preview session was active.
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
        self.restoreLegacyFallbackBundle(fallbackId: defaults.string(forKey: fallbackKey))

        if !nativeBuildVersionChanged || !resetOnUpdate {
            self.restorePreviewPreviousNextBundle(defaults: defaults)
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

    private func restoreLegacyFallbackBundle(fallbackId: String?) {
        let builtin = self.implementation.getBundleInfo(id: BundleInfo.ID_BUILTIN)
        guard let fallbackId, !fallbackId.isEmpty else {
            self.implementation.restoreCurrentBundle(builtin)
            return
        }
        let fallback = self.implementation.getBundleInfo(id: fallbackId)
        let canRestore = !fallback.isErrorStatus()
            && self.implementation.canSet(bundle: fallback)
            && self.fallbackMeetsVersionFloor(fallback)
        if canRestore, !fallback.isBuiltin(), self.implementation.bundleExists(id: fallback.getId()) {
            self.implementation.restoreCurrentBundle(fallback)
        } else {
            self.implementation.restoreCurrentBundle(builtin)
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

    #if CAPGO_UPDATER_ALLOW_MODIFY_APP_ID
    @objc func setAppId(_ call: CAPPluginCall) {
        if !getConfig().getBoolean("allowModifyAppId", false) {
            logger.error("setAppId called without allowModifyAppId")
            call.reject("setAppId called without allowModifyAppId set allowModifyAppId in your config to true to allow it")
            return
        }
        guard let rawAppId = call.getString("appId") else {
            logger.error("setAppId called without appId")
            call.reject("setAppId called without appId")
            return
        }
        let appId = rawAppId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !appId.isEmpty else {
            logger.error("setAppId called without appId")
            call.reject("setAppId called without appId")
            return
        }
        replaceAppIdentity(appId)
        call.resolve()
    }
    #endif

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
            guard let url = self.makeItunesLookupURL(bundleId: bundleId, country: country) else {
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
        let rawAppId = call.getString("appId")
        let trimmedAppId = rawAppId?.trimmingCharacters(in: .whitespacesAndNewlines)
        if rawAppId != nil && (trimmedAppId?.isEmpty ?? true) {
            call.reject("Invalid appId")
            return
        }
        let bundleId = implementation.appId
        self.saveCallForAsyncHandling(call)

        func openAppStorePage(url: URL?, invalidMessage: String = "Invalid App Store URL", failureMessage: String = "Failed to open App Store") {
            guard let url else {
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
            openAppStorePage(
                url: self.makeAppStoreFallbackURL(bundleId: bundleId),
                invalidMessage: "Failed to build App Store fallback URL"
            )
        }

        if let appId = trimmedAppId, !appId.isEmpty {
            openAppStorePage(url: self.makeAppStoreAppURL(appId: appId))
        } else {
            DispatchQueue.global(qos: .background).async {
                guard let url = self.makeItunesLookupURL(bundleId: bundleId) else {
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

                    openAppStorePage(url: self.makeAppStoreAppURL(appId: String(trackId)))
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
