/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation

/// Retry pacing shared by all files of one manifest download.
///
/// Each file gets `quickAttempts` tries. Up to `maxAttempts` are allowed to ride out a short network drop, but only
/// inside one `longWaitWindow` per download. It opens at the first longer wait and never moves, so a dead server or a
/// flapping link costs one bounded window instead of one per file.
final class ManifestRetries {
    static let quickAttempts = 3
    static let maxAttempts = 6
    static let longWaitWindow: TimeInterval = 15
    private static let firstDelay: TimeInterval = 0.25
    private static let step: TimeInterval = 0.05

    private let clock: () -> TimeInterval
    private let pause: (TimeInterval) -> Void
    private let shouldStop: () -> Bool
    private let launchWaiting: () -> Bool
    private let lock = NSLock()
    private var windowOpenedAt: TimeInterval?

    /// - Parameters:
    ///   - shouldStop: true once the download failed or was cancelled.
    ///   - launchWaiting: read at every step of a wait longer than the quick ones; true ends it, so a launch never
    ///     waits for it.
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
        let isLongWait = attempt >= Self.quickAttempts && !cleanGetFallback
        if isLongWait && attempt >= Self.maxAttempts { return false }
        var left = delay
        while !shouldStop() {
            // Checked after the last step too, so no request starts once the download stopped or failed, once a
            // launch joined, or when a stalled process wakes up past the window.
            if isLongWait && (launchWaiting() || !fitsWindow(left: max(left, 0))) { return false }
            if left <= 0 { return true }
            pause(min(left, Self.step))
            left -= Self.step
        }
        return false
    }

    private func fitsWindow(left: TimeInterval) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let now = clock()
        let openedAt = windowOpenedAt ?? now
        windowOpenedAt = openedAt
        return now - openedAt + left <= Self.longWaitWindow
    }

    deinit {
        // SwiftLint required_deinit; no owned resources to release.
    }
}
