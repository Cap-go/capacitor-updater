/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation
import Darwin

/// The single daily retry rule for a bundle rolled back because it never called notifyAppReady.
///
/// The plugin cannot tell a broken bundle from a slow device, so the exact failed bundle (same version and checksum)
/// is skipped by automatic updates, but at most for `retryInterval`. Once that much time has passed, the next
/// automatic check downloads it again. Only a new install that rolls back again starts a new wait.
///
/// Time is measured on the monotonic clock (which keeps counting while the device sleeps) as long as the device has
/// not rebooted, so changing the wall clock has no effect. After a reboot the wall clock is used: if it reads earlier
/// than the recorded time (clock moved back, or the failure was recorded while the clock was set into the future), the
/// wait restarts from now. The wait is therefore never longer than `retryInterval` after the clock is correct, and
/// moving the clock back never grants a retry.
enum FailedActivationRetryPolicy {
    static let retryInterval: TimeInterval = 24 * 60 * 60
    /// Without a boot identifier, two readings belong to the same boot when their estimated boot times agree this
    /// closely. A wrong guess can shorten the wait by at most this much.
    static let bootTimeTolerance: TimeInterval = 5 * 60

    /// A point in time read from both clocks. `bootId` is nil when the platform does not expose one.
    struct Instant: Equatable {
        let wall: TimeInterval
        let monotonic: TimeInterval
        let bootId: String?

        init(wall: TimeInterval, monotonic: TimeInterval, bootId: String?) {
            self.wall = wall
            self.monotonic = monotonic
            self.bootId = (bootId?.isEmpty ?? true) ? nil : bootId
        }

        static func current() -> Instant {
            Instant(
                wall: Date().timeIntervalSince1970,
                monotonic: TimeInterval(clock_gettime_nsec_np(CLOCK_MONOTONIC)) / 1_000_000_000,
                bootId: Self.currentBootId
            )
        }

        private static let currentBootId: String? = {
            var size = 0
            guard sysctlbyname("kern.bootsessionuuid", nil, &size, nil, 0) == 0, size > 1 else {
                return nil
            }
            var buffer = [CChar](repeating: 0, count: size)
            guard sysctlbyname("kern.bootsessionuuid", &buffer, &size, nil, 0) == 0 else {
                return nil
            }
            return String(cString: buffer)
        }()
    }

    enum Decision: Equatable {
        /// Keep skipping the failed bundle.
        case wait
        /// Keep skipping, and store now as the new failure time: the wall clock reads earlier than the record.
        case waitRestartFromNow
        /// Download the failed bundle once more.
        case retry
    }

    static func decide(failedAt: Instant?, now: Instant) -> Decision {
        guard let failedAt = failedAt else {
            return .waitRestartFromNow
        }
        if isSameBoot(failedAt, now) {
            return now.monotonic - failedAt.monotonic >= retryInterval ? .retry : .wait
        }
        if now.wall < failedAt.wall {
            return .waitRestartFromNow
        }
        return now.wall - failedAt.wall >= retryInterval ? .retry : .wait
    }

    private static func isSameBoot(_ failedAt: Instant, _ now: Instant) -> Bool {
        guard now.monotonic >= failedAt.monotonic else {
            return false
        }
        if let failedBoot = failedAt.bootId, let nowBoot = now.bootId {
            return failedBoot == nowBoot
        }
        if failedAt.bootId != nil || now.bootId != nil {
            return false
        }
        let failedBootTime = failedAt.wall - failedAt.monotonic
        let nowBootTime = now.wall - now.monotonic
        return abs(failedBootTime - nowBootTime) <= bootTimeTolerance
    }
}
