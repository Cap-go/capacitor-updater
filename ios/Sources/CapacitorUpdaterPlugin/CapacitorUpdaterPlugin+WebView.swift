/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation
import Capacitor
import UIKit
import WebKit

/// Forwards `WKNavigationDelegate` callbacks to Capacitor's handler while letting the
/// updater observe navigation commits without injecting scripts (App Store Guideline 2.5.2).
final class CapgoNavigationCommitProxy: NSObject, WKNavigationDelegate {
    weak var target: WebViewDelegationHandler?
    var onDidCommit: ((WKNavigation?) -> Void)?
    var onDidFail: ((WKNavigation?) -> Void)?
    var onDidTerminate: (() -> Void)?

    init(
        target: WebViewDelegationHandler?,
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
        target?.webView(webView, didStartProvisionalNavigation: navigation)
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        let delegate: WKNavigationDelegate? = target
        delegate?.webView?(webView, didCommit: navigation)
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
        target.webView(webView, decidePolicyFor: navigationAction, decisionHandler: decisionHandler)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        target?.webView(webView, didFinish: navigation)
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        onDidFail?(navigation)
        target?.webView(webView, didFail: navigation, withError: error)
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        onDidFail?(navigation)
        target?.webView(webView, didFailProvisionalNavigation: navigation, withError: error)
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        onDidTerminate?()
        target?.webViewWebContentProcessDidTerminate(webView)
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
        target.webView(webView, didReceive: challenge, completionHandler: completionHandler)
    }
}

/// WebView side of the engine hooks: serving bundles, navigation-commit readiness validation
/// (App Store Guideline 2.5.2 compliant — no script injection), keep-URL-path events, and alerts.
extension CapacitorUpdaterPlugin {
    var builtinFolder: URL {
        (Bundle.main.resourceURL ?? Bundle.main.bundleURL).appendingPathComponent("public")
    }

    /// Folder served for the engine's current bundle path. The id is re-resolved
    /// under the bundle root: the app container path changes across installs.
    func bundleFolder(path: String, isBuiltin: Bool) -> URL {
        if isBuiltin || path.isEmpty {
            return builtinFolder
        }
        let id = URL(fileURLWithPath: path).lastPathComponent
        return (try? implementation.bundleDirectory(id: id)) ?? builtinFolder
    }

    func initialLoad(_ loaded: [String: Any]) -> Bool {
        guard let bridge = self.bridge else { return false }
        let id = (loaded["bundle"] as? [String: Any])?["id"] as? String ?? "builtin"
        var dest = bundleFolder(path: loaded["path"] as? String ?? "", isBuiltin: loaded["isBuiltin"] as? Bool ?? true)
        if !FileManager.default.fileExists(atPath: dest.path) {
            logger.error("Initial load fail - file at path \(dest.path) doesn't exist. Defaulting to buildin!! \(id)")
            dest = builtinFolder
        }
        logger.info("Initial load \(id)")
        bridge.setServerBasePath(dest.path)
        return true
    }

    enum NavigationTrackingMode {
        case none
        case delegate
        case kvo
    }

    func installNavigationTrackingIfNeeded(webView: WKWebView?) -> NavigationTrackingMode {
        guard let webView else { return .none }
        if let proxy = navigationCommitProxy, webView.navigationDelegate === proxy {
            invalidateNavigationKvoObservers()
            return .delegate
        }
        if let handler = webView.navigationDelegate as? WebViewDelegationHandler,
           type(of: handler) == WebViewDelegationHandler.self {
            invalidateNavigationKvoObservers()
            let proxy = CapgoNavigationCommitProxy(
                target: handler,
                onDidCommit: { [weak self] navigation in
                    self?.markNavigationCommitted(navigation)
                },
                onDidFail: { [weak self] navigation in
                    self?.markNavigationFailed(navigation)
                },
                onDidTerminate: { [weak self] in
                    guard let self else { return }
                    self.markWebContentProcessDidTerminate()
                    self.webViewStatsReporter?.reportWebViewContentProcessTerminated(using: self)
                }
            )
            navigationCommitProxy = proxy
            webView.navigationDelegate = proxy
            return .delegate
        }
        if observedWebView !== webView || kvoIsLoadingObservation == nil || kvoEstimatedProgressObservation == nil {
            invalidateNavigationKvoObservers()
            observedWebView = webView
            kvoIsLoadingObservation = webView.observe(\.isLoading, options: [.old, .new]) { [weak self] view, change in
                guard let self else { return }
                self.handleKvoIsLoadingChange(
                    oldValue: change.oldValue,
                    newValue: change.newValue,
                    estimatedProgress: view.estimatedProgress
                )
            }
            kvoEstimatedProgressObservation = webView.observe(
                \.estimatedProgress,
                options: [.old, .new]
            ) { [weak self] view, change in
                guard let self else { return }
                self.handleKvoEstimatedProgressChange(
                    oldValue: change.oldValue,
                    newValue: change.newValue,
                    isLoading: view.isLoading
                )
            }
        }
        return .kvo
    }

    func invalidateNavigationKvoObservers() {
        kvoIsLoadingObservation?.invalidate()
        kvoIsLoadingObservation = nil
        kvoEstimatedProgressObservation?.invalidate()
        kvoEstimatedProgressObservation = nil
        observedWebView = nil
    }

    func markReloadStarted(trackingMode: NavigationTrackingMode = .delegate) {
        readyStateLock.lock()
        awaitingReloadCommit = (trackingMode != .none)
        readyNavigationTracked = (trackingMode == .delegate)
        pendingReloadNavigation = nil
        acceptNextCommitAfterTermination = false
        kvoSawReloadStart = false
        reloadStartedAtWallMs = Date().timeIntervalSince1970 * 1000.0
        reloadStartedAtMonoMs = ProcessInfo.processInfo.systemUptime * 1000.0
        readyStateLock.unlock()
    }

    func recordPendingReloadNavigation(_ navigation: AnyObject?) {
        readyStateLock.lock()
        pendingReloadNavigation = navigation
        readyStateLock.unlock()
    }

    func markWebContentProcessDidTerminate() {
        readyStateLock.lock()
        if awaitingReloadCommit && readyNavigationTracked {
            pendingReloadNavigation = nil
            acceptNextCommitAfterTermination = true
        }
        readyStateLock.unlock()
    }

    func markNavigationCommitted(_ navigation: AnyObject?) {
        readyStateLock.lock()
        if awaitingReloadCommit && readyNavigationTracked {
            if acceptNextCommitAfterTermination {
                acceptNextCommitAfterTermination = false
                pendingReloadNavigation = nil
                awaitingReloadCommit = false
            } else if let expectedNav = pendingReloadNavigation,
                      let navigation,
                      navigation === expectedNav {
                pendingReloadNavigation = nil
                awaitingReloadCommit = false
            }
        }
        readyStateLock.unlock()
    }

    func handleKvoIsLoadingChange(oldValue: Bool?, newValue: Bool?, estimatedProgress: Double) {
        readyStateLock.lock()
        defer { readyStateLock.unlock() }
        guard awaitingReloadCommit && !readyNavigationTracked else { return }
        if newValue == true {
            kvoSawReloadStart = true
        } else if oldValue == true && newValue == false {
            if estimatedProgress >= 1.0 {
                awaitingReloadCommit = false
            } else {
                kvoSawReloadStart = false
            }
        }
    }

    func handleKvoEstimatedProgressChange(oldValue: Double?, newValue: Double?, isLoading: Bool) {
        readyStateLock.lock()
        defer { readyStateLock.unlock() }
        guard awaitingReloadCommit && !readyNavigationTracked, let newValue else { return }
        let dropped = oldValue.map { newValue < $0 } ?? false
        if dropped || newValue <= 0.1 {
            kvoSawReloadStart = true
        } else if kvoSawReloadStart && isLoading && newValue > 0.1 {
            // In KVO mode, if an outgoing page is still loading when load() starts, WebKit may
            // briefly restore its progress while isLoading is true; acceptsHostReadyCall relies
            // on pageOriginMs to reject stale calls in that window (matching main).
            awaitingReloadCommit = false
        }
    }

    func markNavigationFailed(_ navigation: AnyObject?) {
        readyStateLock.lock()
        if let expectedNav = pendingReloadNavigation,
           let navigation,
           navigation === expectedNav {
            pendingReloadNavigation = nil
        }
        readyStateLock.unlock()
    }

    static func isPageOriginBeforeReload(
        pageOriginMs: Double,
        reloadStartedAtWallMs: Double,
        reloadStartedAtMonoMs: Double,
        nowWallMs: Double,
        nowMonoMs: Double
    ) -> Bool {
        if reloadStartedAtWallMs <= 0 {
            return false
        }
        let elapsedWall = nowWallMs - reloadStartedAtWallMs
        let elapsedMono = nowMonoMs - reloadStartedAtMonoMs
        if abs(elapsedWall - elapsedMono) > 1000.0 {
            return false
        }
        return pageOriginMs < reloadStartedAtWallMs - 10.0
    }

    /// Rejects `notifyAppReady` from a page loaded before the latest reload commit (using
    /// `pageToken` / `pageOriginMs` and commit tracking instead of injected scripts).
    func acceptsHostReadyCall(_ call: CAPPluginCall) -> Bool {
        readyStateLock.lock()
        defer { readyStateLock.unlock() }
        if awaitingReloadCommit {
            return false
        }
        let token = call.getString("pageToken")
        if let token, !token.isEmpty, stalePageTokens.contains(token) {
            return false
        }
        if let pageOriginMs = call.getDouble("pageOriginMs") {
            let nowWallMs = Date().timeIntervalSince1970 * 1000.0
            let nowMonoMs = ProcessInfo.processInfo.systemUptime * 1000.0
            if Self.isPageOriginBeforeReload(
                pageOriginMs: pageOriginMs,
                reloadStartedAtWallMs: reloadStartedAtWallMs,
                reloadStartedAtMonoMs: reloadStartedAtMonoMs,
                nowWallMs: nowWallMs,
                nowMonoMs: nowMonoMs
            ) {
                if let token, !token.isEmpty {
                    stalePageTokens.insert(token)
                }
                return false
            }
        }
        return true
    }

    private func reloadServerBasePathAtomically(path: String, capBridge: CAPBridgeProtocol) -> WKNavigation? {
        capBridge.setServerBasePath(path)
        return capBridge.webView?.load(URLRequest(url: capBridge.config.serverURL))
    }

    /// `applyBundle` hook: starts navigation tracking and points the WebView at the bundle.
    func applyBundle(_ payload: [String: Any]) -> [String: Any] {
        guard let viewController = self.bridge?.viewController as? CAPBridgeViewController else {
            logger.error("Cannot get viewController")
            return ["ok": false]
        }
        guard let capBridge = viewController.bridge else {
            logger.error("Cannot get capBridge")
            return ["ok": false]
        }
        let trackingMode = installNavigationTrackingIfNeeded(webView: viewController.webView)
        markReloadStarted(trackingMode: trackingMode)
        let dest = bundleFolder(path: payload["path"] as? String ?? "", isBuiltin: payload["isBuiltin"] as? Bool ?? false)
        let pendingNavigation: WKNavigation?
        if keepUrlPathAfterReload {
            if let currentURL = viewController.webView?.url {
                capBridge.setServerBasePath(dest.path)
                var urlComponents = URLComponents(url: capBridge.config.serverURL, resolvingAgainstBaseURL: false)
                urlComponents?.path = currentURL.path
                urlComponents?.query = currentURL.query
                urlComponents?.fragment = currentURL.fragment
                if let finalUrl = urlComponents?.url {
                    pendingNavigation = viewController.webView?.load(URLRequest(url: finalUrl))
                } else {
                    logger.error("Unable to build final URL when keeping path after reload; falling back to base path")
                    pendingNavigation = reloadServerBasePathAtomically(path: dest.path, capBridge: capBridge)
                }
            } else {
                logger.error("vc.webView?.url is null? Falling back to base path reload.")
                pendingNavigation = reloadServerBasePathAtomically(path: dest.path, capBridge: capBridge)
            }
        } else {
            pendingNavigation = reloadServerBasePathAtomically(path: dest.path, capBridge: capBridge)
        }
        recordPendingReloadNavigation(pendingNavigation)
        return ["ok": true, "guard": false]
    }

    func syncKeepUrlPathFlag(enabled: Bool) {
        let data = enabled ? "{\"detail\":{\"enabled\":true}}" : "{\"detail\":{\"enabled\":false}}"
        DispatchQueue.main.async { [weak self] in
            self?.notifyInternalListenersOnMain(Self.keepUrlPathInternalEvent, data: ["enabled": enabled])
            self?.bridge?.triggerWindowJSEvent(eventName: "CapacitorUpdaterKeepUrlPathAfterReload", data: data)
        }
    }

    // MARK: - Preview notice

    /// "Preview started" alert; false when it cannot be shown now (the engine retries later).
    func showPreviewNotice(gesture: String) -> Bool {
        guard let topVC = UIApplication.topViewController(self.bridge?.viewController),
              !topVC.isKind(of: UIAlertController.self) else {
            return false
        }
        let alert = UIAlertController(
            title: "Preview started",
            message: gesture == Self.shakeMenuGestureThreeFingerPinch ? "Three-finger pinch to open menu." : "Shake to open menu.",
            preferredStyle: .alert
        )
        alert.addAction(UIAlertAction(title: "Got it", style: .default))
        topVC.present(alert, animated: true)
        return true
    }
}
