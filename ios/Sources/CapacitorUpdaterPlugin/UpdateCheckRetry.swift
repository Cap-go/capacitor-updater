/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation

/// Aborts one blocking request from another thread.
final class RequestCancellation {
    private let lock = NSLock()
    private var cancelled = false
    private var task: URLSessionTask?

    func attach(_ task: URLSessionTask) {
        lock.lock()
        self.task = task
        let cancelNow = cancelled
        lock.unlock()
        if cancelNow {
            task.cancel()
        }
    }

    func cancel() {
        lock.lock()
        cancelled = true
        let task = self.task
        lock.unlock()
        task?.cancel()
    }

    deinit {
        // SwiftLint required_deinit; no owned resources to release.
    }
}

/// Retry budget and cancellation of the automatic foreground update check (same rules as UpdateCheckRetry.java).
///
/// A session opens with a foreground check and closes for good on the first cancellation cause, so nothing can
/// retry again before the next foreground. While waiting, only a delayed work item exists: no thread and no
/// background task.
final class UpdateCheckRetry {
    /// Answer of a silent retry, with what it needs to stay cancellable and to respect the app's own queue.
    struct Recovery {
        let response: AppVersion
        let token: UInt64
        /// `queuedBundleGeneration` when the original check failed.
        let queueGeneration: UInt64
    }

    /// Runs a task after a delay in seconds and returns what cancels it.
    typealias Scheduler = (_ delay: TimeInterval, _ task: @escaping () -> Void) -> () -> Void

    static let baseDelays: [TimeInterval] = [2, 8, 30]
    private static let maxJitter = 0.5

    static let defaultScheduler: Scheduler = { delay, task in
        let item = DispatchWorkItem(block: task)
        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + delay, execute: item)
        return { item.cancel() }
    }

    private let scheduler: Scheduler
    private let random: () -> Double
    private let lock = NSLock()
    private var isOpen = false
    private var attempts = 0
    /// Identifies one scheduled retry: any later transition makes older tokens stale.
    private var token: UInt64 = 0
    private var identity: String?
    private var cancelPending: (() -> Void)?
    private var cancelRequest: (() -> Void)?

    init(
        scheduler: @escaping Scheduler = UpdateCheckRetry.defaultScheduler,
        random: @escaping () -> Double = { Double.random(in: 0...1) }
    ) {
        self.scheduler = scheduler
        self.random = random
    }

    deinit {
        cancelPending?()
        cancelRequest?()
    }

    static func delay(attempt: Int, random: Double) -> TimeInterval {
        let base = baseDelays[attempt]
        return base + base * maxJitter * min(1, max(0, random))
    }

    /// A foreground check starts: drop the previous session and get a fresh budget.
    func openSession() {
        close()
        lock.lock()
        isOpen = true
        attempts = 0
        lock.unlock()
    }

    /// Cancels the waiting or running retry and refuses new ones until the next session.
    func close() {
        lock.lock()
        isOpen = false
        token &+= 1
        let pending = cancelPending
        let request = cancelRequest
        cancelPending = nil
        cancelRequest = nil
        lock.unlock()
        pending?()
        request?()
    }

    /// Schedules the next retry of a check that got no HTTP response. `identity` is what the check
    /// asked for. Returns the delay, or nil when the session is closed or its budget is spent.
    @discardableResult
    func schedule(identity: String, retry: @escaping (UInt64) -> Void) -> TimeInterval? {
        lock.lock()
        defer { lock.unlock() }
        guard isOpen, attempts < Self.baseDelays.count else {
            return nil
        }
        let delay = Self.delay(attempt: attempts, random: random())
        attempts += 1
        token &+= 1
        let retryToken = token
        self.identity = identity
        cancelRequest = nil
        cancelPending = scheduler(delay) { retry(retryToken) }
        return delay
    }

    /// False once the retry was cancelled or replaced, or when it would now ask for something else.
    func isCurrent(_ retryToken: UInt64, identity currentIdentity: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return isOpen && token == retryToken && identity == currentIdentity
    }

    /// Attaches what aborts the running request, or aborts it at once when the retry was cancelled meanwhile.
    func attachRequest(_ retryToken: UInt64, cancel: @escaping () -> Void) {
        lock.lock()
        let isCurrent = isOpen && token == retryToken
        if isCurrent {
            cancelRequest = cancel
        }
        lock.unlock()
        if !isCurrent {
            cancel()
        }
    }

    /// Takes a retry whose response is about to be used: no more retries in this session, and only one caller can
    /// win. Returns a new token that `close` still cancels, or nil when the retry is stale.
    func claim(_ retryToken: UInt64, identity currentIdentity: String) -> UInt64? {
        lock.lock()
        defer { lock.unlock() }
        guard isOpen, token == retryToken, identity == currentIdentity else {
            return nil
        }
        attempts = Self.baseDelays.count
        token &+= 1
        cancelPending = nil
        cancelRequest = nil
        return token
    }
}
