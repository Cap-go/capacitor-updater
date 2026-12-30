import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

extension StatsRetryBackoffTests {
    private func fileInode() throws -> UInt64? {
        try FileManager.default.attributesOfItem(atPath: statsFile.path)[.systemFileNumber] as? UInt64
    }

    func testPersistPendingStatsSkipsRedundantWritesAndRetriesFailures() throws {
        respond(200)
        let updater = makeUpdater()
        updater.restorePendingStats()

        // 1. Clean/empty queue performs 0 disk writes and leaves file absent.
        for _ in 0..<20 {
            updater.persistPendingStats()
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: statsFile.path))

        // 2. Enqueue marks dirty and writes once; immediate repeat skips disk write (same inode & mtime).
        updater.sendStats(action: "queued", versionName: "1.0.0")
        updater.persistPendingStats()
        XCTAssertEqual(try persistedActions(), ["queued"])
        let savedInode = try fileInode()
        let savedDate = try modificationDate()
        for _ in 0..<20 {
            updater.persistPendingStats()
        }
        XCTAssertEqual(try fileInode(), savedInode, "unchanged non-empty persist must not replace file")
        XCTAssertEqual(try modificationDate(), savedDate, "unchanged non-empty persist must not rewrite file")

        // 3. Flushing to empty writes [] once, and subsequent persists perform 0 disk writes.
        tick(updater)
        XCTAssertEqual(try persistedActions(), [])
        let emptyInode = try fileInode()
        let emptyDate = try modificationDate()
        for _ in 0..<20 {
            updater.persistPendingStats()
        }
        XCTAssertEqual(try fileInode(), emptyInode, "clean empty persist after flush must not replace file")
        XCTAssertEqual(try modificationDate(), emptyDate, "clean empty persist after flush must not rewrite file")

        // 4. Failed persist keeps dirty flag set so the next persistPendingStats retries and succeeds.
        updater.sendStats(action: "retried", versionName: "1.0.0")
        updater.pendingStatsDirectoryOverride = statsFile.appendingPathComponent("child")
        updater.persistPendingStats()
        XCTAssertEqual(try persistedActions(), [], "failed persist must leave previous file intact")
        updater.pendingStatsDirectoryOverride = statsDirectory
        updater.persistPendingStats()
        XCTAssertEqual(try persistedActions(), ["retried"], "next persist must retry and persist dirty event")

        // 5. Restoring a clean non-empty file immediately skips redundant persists,
        //    and external modification or deletion invalidates the clean-skip.
        let restored = makeUpdater()
        restored.restorePendingStats()
        let restoredInode = try fileInode()
        let restoredDate = try modificationDate()
        for _ in 0..<10 {
            restored.persistPendingStats()
        }
        XCTAssertEqual(try fileInode(), restoredInode, "persist after clean restore must not replace file")
        XCTAssertEqual(try modificationDate(), restoredDate, "persist after clean restore must not rewrite file")

        try Data("[]".utf8).write(to: statsFile)
        restored.persistPendingStats()
        XCTAssertEqual(try persistedActions(), ["retried"], "external file modification must invalidate clean-skip")

        try FileManager.default.removeItem(at: statsFile)
        restored.persistPendingStats()
        XCTAssertEqual(try persistedActions(), ["retried"], "external file deletion must invalidate clean-skip")
    }
}
