/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation

/// URLSession delegate that refuses redirects from HTTPS to plain HTTP unless explicitly allowed.
/// A refused redirect cancels the task, so callers see a transport error instead of the 3xx body.
final class RedirectPolicyDelegate: NSObject, URLSessionTaskDelegate {
    private let lock = NSLock()
    private var allowDowngrade = false
    private var httpsOnlyEnabled = true
    /// When true every redirect target must be https, whatever `allowHttpsToHttpRedirect` says.
    var httpsOnly: Bool {
        get {
            lock.lock()
            defer { lock.unlock() }
            return httpsOnlyEnabled
        }
        set {
            lock.lock()
            httpsOnlyEnabled = newValue
            lock.unlock()
        }
    }
    /// Called when a downgrade redirect is refused. Must not retain the updater strongly.
    var onBlockedRedirect: ((URL?, URL?) -> Void)?

    var allowHttpsToHttpRedirect: Bool {
        get {
            lock.lock()
            defer { lock.unlock() }
            return allowDowngrade
        }
        set {
            lock.lock()
            allowDowngrade = newValue
            lock.unlock()
        }
    }

    static func isHttpsToHttpDowngrade(from source: URL?, to target: URL?) -> Bool {
        guard let sourceScheme = source?.scheme?.lowercased(), let targetScheme = target?.scheme?.lowercased() else {
            return false
        }
        return sourceScheme == "https" && targetScheme == "http"
    }

    func urlSession(
        _: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        let source = response.url ?? task.currentRequest?.url
        if httpsOnly && request.url?.scheme?.lowercased() != "https" {
            onBlockedRedirect?(source, request.url)
            completionHandler(nil)
            task.cancel()
            return
        }
        if !allowHttpsToHttpRedirect && Self.isHttpsToHttpDowngrade(from: source, to: request.url) {
            onBlockedRedirect?(source, request.url)
            completionHandler(nil)
            task.cancel()
            return
        }
        completionHandler(request)
    }
}

/// Task delegate for HTTPS bundles and manifest downloads over either HTTP or HTTPS.
/// The session delegate (`RedirectPolicyDelegate`) does not collect metrics, so plain HTTP ZIPs and API calls
/// keep the exact same delegate setup as before. Redirects still reach the session delegate, because this one does not
/// implement them. Must not retain the updater strongly.
final class DownloadMetricsDelegate: NSObject, URLSessionTaskDelegate {
    /// Set once when the updater session is created, before any task runs.
    var onMetrics: ((URLSessionTask, URLSessionTaskMetrics) -> Void)?

    func urlSession(_: URLSession, task: URLSessionTask, didFinishCollecting metrics: URLSessionTaskMetrics) {
        onMetrics?(task, metrics)
    }
}

extension CapgoUpdater {
    /// Prefer any serial hop over the final negotiated protocol. Ignore cache-only transactions.
    static func networkProtocol(of metrics: URLSessionTaskMetrics) -> String? {
        let transactions = metrics.transactionMetrics
        let network = transactions.filter { $0.resourceFetchType != .localCache }
        return networkProtocol(of: network.map { $0.networkProtocolName }, redirectCount: metrics.redirectCount)
    }

    static func networkProtocol(of names: [String?], redirectCount: Int = 0) -> String? {
        // A missing network hop or ALPN cannot prove that the entire chain was multiplexed.
        if redirectCount > 0 && names.count <= redirectCount { return "unknown" }
        for name in names {
            guard let name, !name.isEmpty else { return "unknown" }
            if !ManifestConcurrencyPolicy.isMultiplexed(name) { return name }
        }
        return names.last ?? nil
    }
}
