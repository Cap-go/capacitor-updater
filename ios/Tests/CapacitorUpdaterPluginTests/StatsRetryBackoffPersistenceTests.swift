import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

extension StatsRetryBackoffTests {
    private func fileInode() throws -> UInt64? {
        try FileManager.default.attributesOfItem(atPath: statsFile.path)[.systemFileNumber] as? UInt64
    }

    private struct StatStamp: Equatable {
        let inode: UInt64
        let size: Int64
        let mtimeSec: Int
        let mtimeNsec: Int
    }

    private func statStamp() throws -> StatStamp {
        var info = stat()
        guard stat(statsFile.path, &info) == 0 else {
            throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno))
        }
        return StatStamp(
            inode: UInt64(info.st_ino),
            size: Int64(info.st_size),
            mtimeSec: Int(info.st_mtimespec.tv_sec),
            mtimeNsec: Int(info.st_mtimespec.tv_nsec)
        )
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

    func testCachedEmptyOverwrittenExternallyIsCleared() throws {
        respond(200)
        let updater = makeUpdater()
        updater.restorePendingStats()
        updater.persistPendingStats()
        XCTAssertFalse(FileManager.default.fileExists(atPath: statsFile.path))

        // External write after clean-absent empty state must be overwritten with [].
        let stalePayload = Data("[{\"action\":\"stale_absent\",\"timestamp\":1}]".utf8)
        try stalePayload.write(to: statsFile)
        updater.persistPendingStats()
        XCTAssertEqual(try persistedActions(), [])

        // External overwrite after flush-to-empty must invalidate cached empty stamp and rewrite [].
        updater.sendStats(action: "live", versionName: "1.0.0")
        tick(updater)
        XCTAssertEqual(try persistedActions(), [])
        try Data("[{\"action\":\"already_sent\",\"timestamp\":2}]".utf8).write(to: statsFile)
        updater.persistPendingStats()
        XCTAssertEqual(try persistedActions(), [])
    }

    func testInPlaceEditPreservingSizeAndModificationTimeIsPersisted() throws {
        respond(200)
        try Data("[{\"action\":\"aaa\",\"timestamp\":1}]".utf8).write(to: statsFile)
        // A whole-second mtime survives the Date round trip exactly, so the stamp still matches after the
        // edit and only the content comparison can detect it.
        let savedDate = Date(timeIntervalSince1970: 1_000_000)
        try FileManager.default.setAttributes([.modificationDate: savedDate], ofItemAtPath: statsFile.path)
        let updater = makeUpdater()
        updater.restorePendingStats()
        let before = try statStamp()

        // Same inode, size and modification time: only the bytes differ.
        let handle = try FileHandle(forWritingTo: statsFile)
        try handle.write(contentsOf: Data("[{\"action\":\"bbb\",\"timestamp\":1}]".utf8))
        try handle.close()
        try FileManager.default.setAttributes([.modificationDate: savedDate], ofItemAtPath: statsFile.path)
        XCTAssertEqual(try statStamp(), before)

        updater.persistPendingStats()
        XCTAssertEqual(try persistedActions(), ["aaa"])
    }

    func testRestoreDoesNotCacheAStampForAFileReplacedDuringTheRead() throws {
        respond(200)
        try Data("[{\"action\":\"aaa\",\"timestamp\":1}]".utf8).write(to: statsFile)
        let updater = makeUpdater()
        let replacement = statsDirectory.appendingPathComponent("replacement.json")
        try Data("[{\"action\":\"bbb\",\"timestamp\":1}]".utf8).write(to: replacement)
        updater.afterPendingStatsReadForTests = { [statsFile] in
            _ = rename(replacement.path, statsFile.path)
        }
        updater.restorePendingStats()
        updater.afterPendingStatsReadForTests = nil

        updater.persistPendingStats()
        XCTAssertEqual(try persistedActions(), ["aaa"])
    }

    func testMultiInstancePersistDoesNotCacheOtherInstanceStamp() throws {
        respond(500)
        let first = makeUpdater()
        let second = makeUpdater()
        first.sendStats(action: "from_first", versionName: "1.0.0")
        second.sendStats(action: "from_second", versionName: "1.0.0")

        let group = DispatchGroup()
        for _ in 0..<20 {
            group.enter()
            DispatchQueue.global(qos: .userInitiated).async {
                first.persistPendingStats()
                group.leave()
            }
            group.enter()
            DispatchQueue.global(qos: .userInitiated).async {
                second.persistPendingStats()
                group.leave()
            }
        }
        group.wait()

        // Regardless of interleaving, each instance must rewrite the shared file when it persists last.
        first.persistPendingStats()
        XCTAssertEqual(try persistedActions(), ["from_first"])
        second.persistPendingStats()
        XCTAssertEqual(try persistedActions(), ["from_second"])
    }
}
