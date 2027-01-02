import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class PendingDeleteStoreTests: XCTestCase {
    func testConcurrentCompletionsAndEnqueuesSurviveReopeningDefaults() throws {
        try checkConcurrentDeletes(batch: false)
    }

    func testBatchedDeletesPreserveConcurrentEnqueues() throws {
        try checkConcurrentDeletes(batch: true)
    }

    private func checkConcurrentDeletes(batch: Bool) throws {
        let suite = "pending-deletes-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let cleanup = PendingDeleteStore(defaults: defaults)
        let fallback = PendingDeleteStore(defaults: try XCTUnwrap(UserDefaults(suiteName: suite)))
        let old = (0..<32).map { "old\($0)" }
        let new = (0..<32).map { "new\($0)" }
        defaults.set(old.joined(separator: ","), forKey: "pendingDeleteIds")

        DispatchQueue.concurrentPerform(iterations: old.count * 2) { index in
            if index.isMultiple(of: 2) {
                cleanup.remove(old[index / 2], synchronize: !batch)
            } else {
                fallback.insert(new[index / 2])
            }
        }

        if batch { defaults.synchronize() }
        let reopened = PendingDeleteStore(defaults: try XCTUnwrap(UserDefaults(suiteName: suite)))
        XCTAssertEqual(reopened.ids(), Set(new))
        new.forEach(reopened.remove)
        XCTAssertNil(defaults.string(forKey: "pendingDeleteIds"))
    }
}
