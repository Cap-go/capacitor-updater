/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation

/// Retry pacing shared by all files of one manifest download.
///
/// Each file gets `quickAttempts` tries. Up to `maxAttempts` are allowed to ride out a short network drop, but only
/// while the whole download has spent less than `outageBudget` in outages, so a dead server or a flapping link costs
/// one bounded window instead of one per file.
final class ManifestRetries {
    static let quickAttempts = 3
    static let maxAttempts = 6
    static let outageBudget: TimeInterval = 15
    private static let firstDelay: TimeInterval = 0.25
    private static let step: TimeInterval = 0.05

    private let clock: () -> TimeInterval
    private let pause: (TimeInterval) -> Void
    private let shouldStop: () -> Bool
    private let launchWaiting: () -> Bool
    private let lock = NSLock()
    private var outageStartedAt: TimeInterval?
    private var spent: TimeInterval = 0

    /// - Parameters:
    ///   - shouldStop: true once the download failed or was cancelled.
    ///   - launchWaiting: read before each wait longer than the quick ones; true keeps a waiting launch from waiting longer.
    init(
        clock: @escaping () -> TimeInterval,
        pause: @escaping (TimeInterval) -> Void,
        shouldStop: @escaping () -> Bool,
        launchWaiting: @escaping () -> Bool
    ) {
        self.clock = clock
        self.pause = pause
        self.shouldStop = shouldStop
        self.launchWaiting = launchWaiting
    }

    /// Waits before the next try of a file whose try number `attempt` failed. False means give up.
    func wait(afterAttempt attempt: Int, cleanGetFallback: Bool) -> Bool {
        let base = Self.firstDelay * (cleanGetFallback ? 3 : pow(2, Double(attempt - 1)))
        // Jitter only lengthens the wait, so the shortest file still covers the whole window.
        let delay = base + Double.random(in: 0...(base / 4))
        let withinBudget = enterOutage(delay: delay)
        if attempt >= Self.quickAttempts && !cleanGetFallback {
            guard attempt < Self.maxAttempts, withinBudget, !launchWaiting() else {
                return false
            }
        }
        var left = delay
        while left > 0 {
            if shouldStop() { return false }
            pause(min(left, Self.step))
            left -= Self.step
        }
        return true
    }

    private func enterOutage(delay: TimeInterval) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let now = clock()
        let startedAt = outageStartedAt ?? now
        outageStartedAt = startedAt
        return spent + (now - startedAt) + delay <= Self.outageBudget
    }

    /// A file arrived: the network is back.
    func onFileDownloaded() {
        lock.lock()
        defer { lock.unlock() }
        if let startedAt = outageStartedAt {
            spent += clock() - startedAt
            outageStartedAt = nil
        }
    }

    deinit {
        // SwiftLint required_deinit; no owned resources to release.
    }
}
