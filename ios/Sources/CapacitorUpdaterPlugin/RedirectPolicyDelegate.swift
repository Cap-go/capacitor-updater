/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation

/// URLSession delegate that refuses redirects from HTTPS to plain HTTP unless explicitly allowed.
/// A refused redirect cancels the task, so callers see a transport error instead of the 3xx body.
class RedirectPolicyDelegate: NSObject, URLSessionTaskDelegate {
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

/// Session delegate used before iOS 15, where `URLSessionTask.delegate` does not exist: forwards the callbacks of each
/// registered data task to its own delegate and keeps the redirect policy of the parent class for every task.
final class TaskRoutingSessionDelegate: RedirectPolicyDelegate, URLSessionDataDelegate {
    private let routesLock = NSLock()
    private var routes: [Int: URLSessionDataDelegate] = [:]

    func register(_ delegate: URLSessionDataDelegate, for task: URLSessionTask) {
        routesLock.lock()
        routes[task.taskIdentifier] = delegate
        routesLock.unlock()
    }

    private func route(for task: URLSessionTask) -> URLSessionDataDelegate? {
        routesLock.lock()
        defer { routesLock.unlock() }
        return routes[task.taskIdentifier]
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard let forward = route(for: dataTask)?.urlSession(_:dataTask:didReceive:completionHandler:) else {
            completionHandler(.allow)
            return
        }
        forward(session, dataTask, response, completionHandler)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        route(for: dataTask)?.urlSession?(session, dataTask: dataTask, didReceive: data)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didFinishCollecting metrics: URLSessionTaskMetrics) {
        route(for: task)?.urlSession?(session, task: task, didFinishCollecting: metrics)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        routesLock.lock()
        let delegate = routes.removeValue(forKey: task.taskIdentifier)
        routesLock.unlock()
        delegate?.urlSession?(session, task: task, didCompleteWithError: error)
    }
}
