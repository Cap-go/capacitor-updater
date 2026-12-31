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
    private var dataDelegates: [Int: URLSessionDataDelegate] = [:]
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

/// Per-task delegates need iOS 15. Before that the session delegate hands the callbacks of a streaming download to the
/// delegate registered for its task. Tasks without one (completion handlers, or iOS 15+) are not affected.
extension RedirectPolicyDelegate: URLSessionDataDelegate {
    /// Must be called before the task is resumed. The entry is dropped when the task completes.
    func setDataDelegate(_ delegate: URLSessionDataDelegate, for task: URLSessionTask) {
        lock.lock()
        dataDelegates[task.taskIdentifier] = delegate
        lock.unlock()
    }

    private func dataDelegate(for task: URLSessionTask, remove: Bool = false) -> URLSessionDataDelegate? {
        lock.lock()
        defer { lock.unlock() }
        return remove ? dataDelegates.removeValue(forKey: task.taskIdentifier) : dataDelegates[task.taskIdentifier]
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard let delegate = dataDelegate(for: dataTask) else {
            completionHandler(.allow)
            return
        }
        delegate.urlSession?(session, dataTask: dataTask, didReceive: response, completionHandler: completionHandler)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        dataDelegate(for: dataTask)?.urlSession?(session, dataTask: dataTask, didReceive: data)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didFinishCollecting metrics: URLSessionTaskMetrics) {
        dataDelegate(for: task)?.urlSession?(session, task: task, didFinishCollecting: metrics)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        dataDelegate(for: task, remove: true)?.urlSession?(session, task: task, didCompleteWithError: error)
    }
}

/// Task delegate attached only to https bundle and manifest download tasks, to log the negotiated protocol.
/// The session delegate (`RedirectPolicyDelegate`) does not collect metrics, so plain http downloads and API calls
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
    /// ALPN name of the last transaction that hit the network ("h3", "h2", "http/1.1"), nil when none did.
    static func networkProtocol(of metrics: URLSessionTaskMetrics) -> String? {
        return networkProtocol(of: metrics.transactionMetrics.map { $0.networkProtocolName })
    }

    static func networkProtocol(of names: [String?]) -> String? {
        return names.last(where: { !($0 ?? "").isEmpty }) ?? nil
    }
}
