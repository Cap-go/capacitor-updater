/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation

/// Retry pacing shared by all files of one manifest download.
///
/// Every file keeps the `quickAttempts` tries and the 250 ms and 500 ms waits it had before. Only when a file used them
/// all on a network drop (timeout, lost connection, offline, host not found) is the download riding out an outage: then
/// a single file, the probe, retries after 1, 2 and 4 s, and every other file waits for its answer instead of sending
/// requests. The first answer from the server ends the outage and the files go on. A server that answers with an
/// error, a launch that waits for the download, or a probe that runs out of `maxProbes` tries or of the
/// `longWaitWindow` fails the download as before. So a dead network costs at most `maxProbes` more requests than
/// before, and a server that answers with errors costs none.
final class ManifestRetries {
    static let quickAttempts = 3
    static let maxAttempts = 6
    static let maxProbes = 3
    static let longWaitWindow: TimeInterval = 15
    static let networkOutageErrorDomain = "ManifestNetworkOutage"
    private static let quickDelay: TimeInterval = 0.25
    private static let probeDelay: TimeInterval = 1
    private static let step: TimeInterval = 0.05
    /// How long a held file waits for the probe to report its own error first.
    private static let lostReportSteps = 20

    private let clock: () -> TimeInterval
    private let pause: (TimeInterval) -> Void
    private let rideOutDrops: Bool
    private let shouldStop: () -> Bool
    private let launchWaiting: () -> Bool
    private let lock = NSLock()
    // Guarded by lock.
    private var probe: Thread?
    private var probes = 0
    private var outageLost = false
    private var windowOpenedAt: TimeInterval?

    /// - Parameters:
    ///   - rideOutDrops: false keeps the quick tries only, as before.
    ///   - shouldStop: true once the download failed or was cancelled.
    ///   - launchWaiting: read only during an outage; true ends it, so a launch never waits for it.
    init(
        clock: @escaping () -> TimeInterval,
        pause: @escaping (TimeInterval) -> Void,
        rideOutDrops: Bool = true,
        shouldStop: @escaping () -> Bool,
        launchWaiting: @escaping () -> Bool
    ) {
        self.clock = clock
        self.pause = pause
        self.rideOutDrops = rideOutDrops
        self.shouldStop = shouldStop
        self.launchWaiting = launchWaiting
    }

    /// True when a request got no answer from the server at all. HTTP status errors are answers, not drops.
    static func isNetworkDrop(_ failure: NSError) -> Bool {
        // A resumed request that lost its connection is wrapped as a resume failure; its cause decides.
        if failure.domain == CapgoUpdater.manifestResumeErrorDomain,
           let underlying = failure.userInfo[NSUnderlyingErrorKey] as? Error {
            return isNetworkDrop(CapgoUpdater.manifestFailureCause(underlying))
        }
        return failure.domain == NSURLErrorDomain && [
            NSURLErrorTimedOut, NSURLErrorNetworkConnectionLost, NSURLErrorNotConnectedToInternet,
            NSURLErrorCannotConnectToHost, NSURLErrorCannotFindHost, NSURLErrorDNSLookupFailed
        ].contains(failure.code)
    }

    /// Called before every request. Holds the file while another file probes an outage. False means give up.
    func beforeRequest() -> Bool {
        let current = Thread.current
        var lostSteps = 0
        while !shouldStop() {
            lock.lock()
            let expired = remainingLocked() == 0
            let lost = outageLost
            let free = probe == nil || probe === current
            lock.unlock()
            if expired { return false }
            if lost {
                // Give the probe a moment to record its own error as the failure of the download.
                lostSteps += 1
                if lostSteps > Self.lostReportSteps { return false }
            } else if free {
                return true
            } else if launchWaiting() {
                loseOutageWhileProbing()
                continue
            }
            pause(Self.step)
        }
        return false
    }

    func requireAdmission(lastError: Error?) throws {
        guard !beforeRequest() else { return }
        if shouldStop() { throw URLError(.cancelled) }
        throw lastError ?? NSError(
            domain: Self.networkOutageErrorDomain,
            code: 1,
            userInfo: [NSLocalizedDescriptionKey: "Manifest download stopped after a network outage"]
        )
    }

    private func remainingLocked() -> TimeInterval? {
        guard probe != nil, let windowOpenedAt else { return nil }
        let remaining = Self.longWaitWindow - (clock() - windowOpenedAt)
        if remaining <= 0 { outageLost = true }
        return max(0, remaining)
    }

    func remainingProbeTime() -> TimeInterval? {
        lock.lock()
        defer { lock.unlock() }
        return probe === Thread.current ? remainingLocked() : nil
    }

    /// Release siblings before local processing, unless the shared window already expired.
    @discardableResult
    func succeeded() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard remainingLocked() != 0, !outageLost else { return false }
        probe = nil
        return true
    }

    /// Waits after try number `attempt` of a file failed. True means try again (after `beforeRequest`).
    /// - Parameters:
    ///   - retryable: the failure may pass on a new try (as before this class).
    ///   - networkDrop: the request got no answer from the server at all.
    ///   - cleanGetFallback: the extra try without a resume after the quick tries, as before.
    func wait(afterAttempt attempt: Int, retryable: Bool, networkDrop: Bool, cleanGetFallback: Bool = false) -> Bool {
        let current = Thread.current
        if !networkDrop && (cleanGetFallback || (retryable && attempt < Self.quickAttempts)) && !succeeded() {
            return false
        }
        if cleanGetFallback {
            return sleep(Self.quickDelay * Double(Self.quickAttempts), probing: false)
        }
        if attempt < Self.quickAttempts {
            guard retryable else {
                endProbe(of: current)
                return false
            }
            return sleep(Self.quickDelay * Double(attempt), probing: false)
        }
        guard retryable, networkDrop, rideOutDrops, attempt < Self.maxAttempts, !launchWaiting() else {
            endProbe(of: current)
            return false
        }
        lock.lock()
        if outageLost {
            lock.unlock()
            return false
        }
        // Another file probes: wait in beforeRequest for its answer, without a request of our own.
        if let other = probe, other !== current {
            lock.unlock()
            return true
        }
        if probes >= Self.maxProbes {
            outageLost = true
            lock.unlock()
            return false
        }
        probe = current
        let base = Self.probeDelay * pow(2, Double(probes))
        probes += 1
        lock.unlock()
        // Jitter only lengthens the wait.
        return sleep(base + Double.random(in: 0...(base / 4)), probing: true)
    }

    private func sleep(_ delay: TimeInterval, probing: Bool) -> Bool {
        let current = Thread.current
        var left = delay
        while !shouldStop() {
            // Checked after the last step too, so no request starts once the download stopped or failed, once a
            // launch joined, or when a stalled process wakes up past the window.
            if probing {
                lock.lock()
                let lost = outageLost
                let stillProbe = probe === current
                lock.unlock()
                if lost { return false }
                // Another request got an answer (or another file took over): try again, held if another file probes.
                if !stillProbe { return true }
                if launchWaiting() || !fitsWindow(left: max(left, 0)) {
                    endProbe(of: current)
                    return false
                }
            }
            if left <= 1e-9 { return true }
            pause(min(left, Self.step))
            left -= Self.step
        }
        return false
    }

    private func endProbe(of thread: Thread) {
        lock.lock()
        defer { lock.unlock() }
        // A probe that got an error answer or cannot go on ends the outage as lost.
        if probe === thread { outageLost = true }
    }

    private func loseOutageWhileProbing() {
        lock.lock()
        defer { lock.unlock() }
        // Only an outage still in progress: once a request got an answer, files go on.
        if probe != nil { outageLost = true }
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
