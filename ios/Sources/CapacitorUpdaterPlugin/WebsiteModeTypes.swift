/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation

extension WebsiteModeUpdater {
    enum WebsiteModeError: LocalizedError {
        case failed(String)
        /// A transfer that failed after part of the body was received (too large while streaming,
        /// connection lost). The crawl charges `receivedBytes` to its byte budget even though the asset is skipped.
        case transferFailed(String, receivedBytes: Int)
        /// The body was larger than the requested limit (declared Content-Length, or while streaming).
        /// `receivedBytes` (0 for a declared size) is charged to the crawl budget like `transferFailed`.
        case assetTooLarge(receivedBytes: Int)
        /// The attempt-scoped cancellation check of a download returned true.
        case cancelled

        var errorDescription: String? {
            switch self {
            case .failed(let message), .transferFailed(let message, _):
                return message
            case .assetTooLarge:
                return "Asset too large"
            case .cancelled:
                return "Website download cancelled"
            }
        }
    }

    /// Parsed body of `GET website_live?app_id=`. Unknown fields are ignored.
    struct LiveResponse: Equatable {
        let allowed: Bool
        let mode: String
        let websiteUrl: String
        let downloadBaseUrl: String
        let checkIntervalSeconds: Int
        let reason: String

        var isCapgoMode: Bool {
            mode == WebsiteModeUpdater.modeCapgo
        }

        /// True only when the website may be downloaded and its URL is usable.
        var isWebsiteUpdateAllowed: Bool {
            allowed && mode == WebsiteModeUpdater.modeWebsite && WebsiteModeUpdater.parseHttpsUrl(websiteUrl) != nil
        }

        static func parse(_ data: Data?) -> LiveResponse? {
            guard let data, !data.isEmpty,
                  let object = try? JSONSerialization.jsonObject(with: data),
                  let json = object as? [String: Any] else {
                return nil
            }
            let interval: Int
            if let number = json["check_interval_seconds"] as? NSNumber {
                interval = min(
                    max(WebsiteModeUpdater.minCheckIntervalSeconds, number.intValue),
                    WebsiteModeUpdater.maxCheckIntervalSeconds
                )
            } else {
                interval = WebsiteModeUpdater.minCheckIntervalSeconds
            }
            return LiveResponse(
                allowed: (json["allowed"] as? Bool) ?? false,
                mode: (json["mode"] as? String) ?? "",
                websiteUrl: (json["website_url"] as? String) ?? "",
                downloadBaseUrl: (json["download_base_url"] as? String) ?? "",
                checkIntervalSeconds: interval,
                reason: (json["reason"] as? String) ?? ""
            )
        }
    }

    struct FetchResponse {
        let statusCode: Int
        let data: Data
        let contentType: String
        /// URL that answered after same-origin redirects (the transport URL, so under download_base_url when one is
        /// used), or nil when unknown / not redirected. Relative refs inside the body resolve against it.
        var finalUrl: URL?

        var isSuccess: Bool {
            (200..<300).contains(statusCode)
        }
    }

    struct Asset: Equatable {
        let url: URL
        let required: Bool
        /// For JS code chunk references: every candidate URL of the reference. The update fails
        /// unless at least one of them downloads; each single candidate may still 404.
        var requiredCandidates: [URL] = []
    }

    /// Result of crawling a website into a bundle directory.
    struct WebsiteDownloadResult: Equatable {
        let fileCount: Int
        /// One record per written file (including `index.html` and every written path case variant):
        /// `fileRecord(path:sha256:)` (relative path + NUL + SHA-256 hex of the fetched bytes), sorted by UTF-8 bytes.
        /// Digests are taken before any rewrite; on-disk bytes differ only when a successful UTF-8 rewrite changes the file.
        let fileDigests: [String]
    }
}

/// Session delegate for website-mode fetches:
/// - every redirect hop must stay on the requested origin, because files are
///   saved under the requested path and another origin must never supply code;
/// - bodies are capped while they stream in, so an oversized response is
///   cancelled before it is fully buffered in memory.
final class WebsiteFetchDelegate: NSObject, URLSessionDataDelegate {
    typealias Completion = (Data?, URLResponse?, Error?) -> Void

    private struct TaskState {
        var data = Data()
        /// Body bytes received so far, including any dropped once the body was too large.
        var receivedBytes = 0
        var response: URLResponse?
        var tooLarge = false
        var crossOriginRejected = false
        /// A non-2xx response: its body is never read, like Android, so an error page cannot hit the size cap.
        var unsuccessful = false
        let maxBytes: Int
        let completion: Completion
    }

    private let maxBytes: Int
    private let lock = NSLock()
    private var states: [Int: TaskState] = [:]

    init(maxBytes: Int) {
        self.maxBytes = maxBytes
    }

    /// - Parameter maxBytes: body cap for this task (e.g. the remaining crawl budget), never above the delegate cap.
    func register(_ task: URLSessionTask, maxBytes: Int? = nil, completion: @escaping Completion) {
        lock.lock()
        states[task.taskIdentifier] = TaskState(maxBytes: min(maxBytes ?? self.maxBytes, self.maxBytes), completion: completion)
        lock.unlock()
    }

    private func limit(for task: URLSessionTask) -> Int {
        lock.lock()
        defer { lock.unlock() }
        return states[task.taskIdentifier]?.maxBytes ?? maxBytes
    }

    private func update(_ task: URLSessionTask, _ change: (inout TaskState) -> Void) {
        lock.lock()
        // Removed first so the accumulated Data has a single owner and appends happen in place.
        if var state = states.removeValue(forKey: task.taskIdentifier) {
            change(&state)
            states[task.taskIdentifier] = state
        }
        lock.unlock()
    }

    func urlSession(
        _: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection _: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        guard let original = task.originalRequest?.url,
              let target = request.url,
              WebsiteModeUpdater.isSameOrigin(original, target) else {
            update(task) { state in
                state.crossOriginRejected = true
            }
            completionHandler(nil)
            task.cancel()
            return
        }
        completionHandler(request)
    }

    func urlSession(
        _: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        if let http = response as? HTTPURLResponse, !(200..<300).contains(http.statusCode) {
            update(dataTask) { state in
                state.response = response
                state.unsuccessful = true
            }
            completionHandler(.cancel)
            return
        }
        let declaredTooLarge = response.expectedContentLength > Int64(limit(for: dataTask))
        update(dataTask) { state in
            state.response = response
            state.tooLarge = declaredTooLarge
        }
        completionHandler(declaredTooLarge ? .cancel : .allow)
    }

    func urlSession(_: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        var exceeded = false
        update(dataTask) { state in
            guard !state.tooLarge else {
                return
            }
            state.receivedBytes += data.count
            if state.data.count + data.count > state.maxBytes {
                state.tooLarge = true
                state.data = Data()
                exceeded = true
            } else {
                state.data.append(data)
            }
        }
        if exceeded {
            dataTask.cancel()
        }
    }

    func urlSession(_: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock()
        let state = states.removeValue(forKey: task.taskIdentifier)
        lock.unlock()
        guard let state else {
            return
        }
        // Failures report the body bytes already received so the crawl can charge them to its budget.
        // A declared-size rejection cancels before any body arrives, so it reports 0 bytes.
        if state.tooLarge {
            let error = WebsiteModeUpdater.WebsiteModeError.assetTooLarge(receivedBytes: state.receivedBytes)
            state.completion(nil, state.response, error)
            return
        }
        if state.crossOriginRejected {
            state.completion(nil, state.response, WebsiteModeUpdater.WebsiteModeError.failed("Cross-origin redirect"))
            return
        }
        if state.unsuccessful {
            state.completion(Data(), state.response, nil)
            return
        }
        if let error, state.receivedBytes > 0 {
            let failure = WebsiteModeUpdater.WebsiteModeError.transferFailed(
                error.localizedDescription,
                receivedBytes: state.receivedBytes
            )
            state.completion(nil, state.response ?? task.response, failure)
            return
        }
        state.completion(error == nil ? state.data : nil, state.response ?? task.response, error)
    }
}
