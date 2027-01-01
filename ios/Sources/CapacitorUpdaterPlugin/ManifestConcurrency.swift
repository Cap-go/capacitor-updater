/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation

/// Concurrency of manifest file downloads.
///
/// Every run starts at the base cap. HTTP/2 and HTTP/3 multiplex requests on one connection, so per-request latency,
/// not sockets, bounds a delta update: the cap rises only after the host answered several requests over a multiplexed
/// protocol and none over HTTP/1.x. One HTTP/1.x response returns to the base cap until every run ends.
///
/// Each file still parks one operation thread while it waits for its response. Past about 90 parked threads GCD's
/// global queues were measured to stall for 300+ ms, so the raised cap stays at 64.
final class ManifestConcurrencyPolicy {
    static let multiplexedProbeResponses = 4

    let baseLimit: Int
    let rampLimit: Int
    /// Runs one operation per manifest file. Only this policy changes its width.
    let queue: OperationQueue
    private let lock = NSLock()
    private var activeRuns = Set<String>()
    private var multiplexedResponses = 0
    private var serialSeen = false
    private var currentLimit: Int

    init(baseLimit: Int, rampLimit: Int, queueName: String = "com.capgo.manifestDownload") {
        self.baseLimit = baseLimit
        self.rampLimit = max(baseLimit, rampLimit)
        self.currentLimit = baseLimit
        let queue = OperationQueue()
        queue.name = queueName
        queue.qualityOfService = .userInitiated
        queue.maxConcurrentOperationCount = baseLimit
        self.queue = queue
    }

    var limit: Int {
        lock.lock()
        defer { lock.unlock() }
        return currentLimit
    }

    /// ALPN names reported by URLSession metrics: "h2", "h3" (and draft "h3-29"), or "http/1.1".
    static func isMultiplexed(_ protocolName: String) -> Bool {
        let name = protocolName.lowercased()
        if name == "h2" || name == "h3" || name == "quic" || name == "quic/1+spdy/3" { return true }
        return name.hasPrefix("h3-") && name.count > 3 && name.utf8.dropFirst(3).allSatisfy { (48...57).contains($0) }
    }

    func beginRun(_ id: String) {
        lock.lock()
        defer { lock.unlock() }
        activeRuns.insert(id)
        if activeRuns.count == 1 {
            multiplexedResponses = 0
            serialSeen = false
            setLimit(baseLimit)
        }
    }

    func endRun(_ id: String) {
        lock.lock()
        defer { lock.unlock() }
        activeRuns.remove(id)
        if activeRuns.isEmpty {
            setLimit(baseLimit)
        }
    }

    /// `protocolName` is nil when the task never reached the network; that says nothing about the host.
    func observe(protocolName: String?, runID: String?) {
        guard let protocolName, !protocolName.isEmpty else { return }
        lock.lock()
        defer { lock.unlock() }
        guard let runID, activeRuns.contains(runID), !serialSeen else { return }
        if !Self.isMultiplexed(protocolName) {
            serialSeen = true
            setLimit(baseLimit)
            return
        }
        multiplexedResponses += 1
        if multiplexedResponses >= Self.multiplexedProbeResponses {
            setLimit(rampLimit)
        }
    }

    private func setLimit(_ next: Int) {
        guard next != currentLimit else { return }
        currentLimit = next
        queue.maxConcurrentOperationCount = next
    }
}

/// Bytes that manifest response bodies hold in memory, shared by every file of every run.
///
/// The capacity is the base cap times the largest per-transfer buffer, the worst case the base cap already allowed, so
/// a ramped run never buffers more. A transfer that cannot reserve its buffer streams to disk through small blocks.
final class ManifestMemoryBudget {
    let capacity: Int
    private let lock = NSLock()
    private var available: Int

    init(capacity: Int) {
        self.capacity = capacity
        self.available = capacity
    }

    var availableBytes: Int {
        lock.lock()
        defer { lock.unlock() }
        return available
    }

    func tryReserve(_ bytes: Int) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard bytes <= available else { return false }
        available -= bytes
        return true
    }

    func release(_ bytes: Int) {
        guard bytes > 0 else { return }
        lock.lock()
        available = min(capacity, available + bytes)
        lock.unlock()
    }
}
