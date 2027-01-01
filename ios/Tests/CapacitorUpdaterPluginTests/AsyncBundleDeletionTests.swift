import Foundation
import UIKit
import XCTest
@testable import CapacitorUpdaterPlugin

final class AsyncBundleDeletionTests: XCTestCase {
    private let fileManager = FileManager.default
    private var cachesDir = URL(fileURLWithPath: NSTemporaryDirectory())
    private var tempRoot = URL(fileURLWithPath: NSTemporaryDirectory())

    override func setUpWithError() throws {
        CapgoUpdater.asyncDeleteRenameOverrideForTesting = nil
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = nil
        CapgoUpdater.asyncDeleteReserveHookForTesting = nil
        CapgoUpdater.asyncDeleteBackgroundTaskBegin = nil
        CapgoUpdater.asyncDeleteBackgroundTaskEnd = nil
        _ = CapgoUpdater.drainPendingBundleDeletions(timeout: 10)
        cachesDir = try XCTUnwrap(fileManager.urls(for: .cachesDirectory, in: .userDomainMask).first)
        tempRoot = fileManager.temporaryDirectory.appendingPathComponent("capgo-async-del-\(UUID().uuidString)")
        try fileManager.createDirectory(at: tempRoot, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        CapgoUpdater.asyncDeleteRenameOverrideForTesting = nil
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = nil
        CapgoUpdater.asyncDeleteReserveHookForTesting = nil
        CapgoUpdater.asyncDeleteBackgroundTaskBegin = nil
        CapgoUpdater.asyncDeleteBackgroundTaskEnd = nil
        _ = CapgoUpdater.drainPendingBundleDeletions(timeout: 10)
        try? fileManager.removeItem(at: tempRoot)
    }

    private func makeUpdater() -> CapgoUpdater {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "async-del-tests", options: Logger.Options(level: .silent)))
        return updater
    }

    private func uniqueBundleId() -> String {
        String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(10))
    }

    private func createBundle(_ updater: CapgoUpdater, id: String, fileCount: Int = 20) throws -> URL {
        let bundleDir = try updater.getBundleDirectory(id: id)
        let assetsDir = bundleDir.appendingPathComponent("assets", isDirectory: true)
        try fileManager.createDirectory(at: assetsDir, withIntermediateDirectories: true)
        try Data("<html>bundle</html>".utf8).write(to: bundleDir.appendingPathComponent("index.html"))
        for index in 0..<fileCount {
            try Data("var x=\(index);".utf8).write(to: assetsDir.appendingPathComponent("chunk_\(index).js"))
        }
        let info = BundleInfo(id: id, version: "1.0.\(fileCount)", status: .PENDING, downloaded: Date(), checksum: "")
        XCTAssertTrue(updater.saveBundleInfo(id: id, bundle: info))
        return bundleDir
    }

    private final class UnlinkGate {
        let started = DispatchSemaphore(value: 0)
        let allow = DispatchSemaphore(value: 0)
        private let lock = NSLock()
        private var captured: URL?
        private var signaled = false

        var trashURL: URL? {
            lock.lock()
            defer { lock.unlock() }
            return captured
        }

        func install(onAfterWait: (() -> Void)? = nil) {
            CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = { [weak self] url in
                guard let self else { return }
                self.lock.lock()
                if self.captured == nil { self.captured = url }
                let shouldSignal = !self.signaled
                self.signaled = true
                self.lock.unlock()
                if shouldSignal { self.started.signal() }
                _ = self.allow.wait(timeout: .now() + 10)
                onAfterWait?()
            }
        }

        func release(times: Int = 1) {
            for _ in 0..<times { allow.signal() }
        }

        deinit {
            // SwiftLint requires a deinitializer. Tests release the gate explicitly before teardown.
        }
    }

    private final class BackgroundTaskProbe {
        let lock = NSLock()
        var beginCount = 0
        var endedTaskIds: [Int] = []
        var expirationHandler: (() -> Void)?
        private let fixedTaskId: Int?

        init(fixedTaskId: Int? = nil) {
            self.fixedTaskId = fixedTaskId
        }

        func install() {
            CapgoUpdater.asyncDeleteBackgroundTaskBegin = { [weak self] _, onExpire in
                guard let self else { return .invalid }
                self.lock.lock()
                self.beginCount += 1
                let assigned = self.fixedTaskId ?? self.beginCount
                self.expirationHandler = onExpire
                self.lock.unlock()
                return UIBackgroundTaskIdentifier(rawValue: assigned)
            }
            CapgoUpdater.asyncDeleteBackgroundTaskEnd = { [weak self] taskID in
                guard let self else { return }
                self.lock.lock()
                self.endedTaskIds.append(taskID.rawValue)
                self.lock.unlock()
            }
        }

        func snapshot() -> (begins: Int, ends: [Int], expire: (() -> Void)?) {
            lock.lock()
            defer { lock.unlock() }
            return (beginCount, endedTaskIds, expirationHandler)
        }
    }

    func testDeleteReturnsImmediatelyAfterRenameWhileBackgroundUnlinks() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let id = uniqueBundleId()
        let bundleDir = try createBundle(updater, id: id, fileCount: 35)
        defer { try? fileManager.removeItem(at: bundleDir) }

        let pending = PendingDeleteStore(defaults: .standard)
        let otherId = uniqueBundleId()
        pending.insert(id)
        pending.insert(otherId)
        defer {
            pending.remove(id)
            pending.remove(otherId)
        }

        let gate = UnlinkGate()
        gate.install()
        defer { gate.release() }

        XCTAssertTrue(updater.delete(id: id))
        XCTAssertFalse(pending.ids().contains(id))
        XCTAssertTrue(pending.ids().contains(otherId))
        XCTAssertFalse(fileManager.fileExists(atPath: bundleDir.path))
        XCTAssertNil(UserDefaults.standard.object(forKey: "\(id)_info"))
        XCTAssertNil(updater.getBundleInfoByVersionName(version: "1.0.35"))
        XCTAssertFalse(updater.list(raw: false).contains(where: { $0.getId() == id }))
        XCTAssertFalse(updater.list(raw: true).contains(where: { $0.getId() == id }))
        XCTAssertTrue(CapgoUpdater.hasPendingBundleDeletions())

        XCTAssertEqual(gate.started.wait(timeout: .now() + 5), .success)
        let trashURL = try XCTUnwrap(gate.trashURL)
        XCTAssertEqual(trashURL.deletingLastPathComponent().lastPathComponent, CapgoUpdater.trashDirectoryName)
        XCTAssertTrue(CapgoUpdater.isUpdaterTrashFolderName(trashURL.lastPathComponent))
        XCTAssertTrue(fileManager.fileExists(atPath: trashURL.appendingPathComponent("index.html").path))
        XCTAssertTrue(CapgoUpdater.isTrashPathInFlight(trashURL))
        for listed in updater.list(raw: false) {
            XCTAssertNotEqual(listed.getId(), CapgoUpdater.trashDirectoryName)
        }

        gate.release()
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertFalse(CapgoUpdater.hasPendingBundleDeletions())
        XCTAssertFalse(fileManager.fileExists(atPath: trashURL.path))
        XCTAssertFalse(CapgoUpdater.isTrashPathInFlight(trashURL))
        XCTAssertTrue(pending.ids().contains(otherId))
    }

    func testCleanupDeltaCacheRenamesAsideAndAllowsImmediateRecreate() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let deltaCache = cachesDir.appendingPathComponent("capgo_downloads", isDirectory: true)
        try fileManager.createDirectory(at: deltaCache, withIntermediateDirectories: true)
        for index in 0..<20 {
            try Data("cached-\(index)".utf8).write(to: deltaCache.appendingPathComponent("hash_\(index)_file.js"))
        }

        let gate = UnlinkGate()
        gate.install()
        defer { gate.release() }

        updater.cleanupDeltaCache()
        XCTAssertFalse(fileManager.fileExists(atPath: deltaCache.path))
        XCTAssertEqual(gate.started.wait(timeout: .now() + 5), .success)
        let trashURL = try XCTUnwrap(gate.trashURL)
        XCTAssertTrue(fileManager.fileExists(atPath: trashURL.path))

        try fileManager.createDirectory(at: deltaCache, withIntermediateDirectories: true)
        let freshFile = deltaCache.appendingPathComponent("fresh.js")
        try Data("fresh".utf8).write(to: freshFile)
        defer { try? fileManager.removeItem(at: freshFile) }

        gate.release()
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertFalse(fileManager.fileExists(atPath: trashURL.path))
        XCTAssertTrue(fileManager.fileExists(atPath: freshFile.path))
    }

    func testStartupSweepRemovesOrphanedTrashAndSkipsInFlightTrash() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let id = uniqueBundleId()
        _ = try createBundle(updater, id: id, fileCount: 10)

        let noCloudDir = updater.bundleTrashParentDirectory()
        try fileManager.createDirectory(at: noCloudDir, withIntermediateDirectories: true)
        let orphanBundleTrash = try XCTUnwrap(CapgoUpdater.ownedTrashRoot(in: noCloudDir, createIfNeeded: true)).appendingPathComponent(UUID().uuidString)
        let orphanCacheTrash = try XCTUnwrap(CapgoUpdater.ownedTrashRoot(in: cachesDir, createIfNeeded: true)).appendingPathComponent(UUID().uuidString)
        // App-owned neighbors outside the dedicated trash directory must survive, even when same-shaped.
        let appOwnedNeighbor = noCloudDir.appendingPathComponent("capgo_trash_\(UUID().uuidString)")
        let appOwnedUUIDNeighbor = noCloudDir.appendingPathComponent(UUID().uuidString)
        try fileManager.createDirectory(at: appOwnedNeighbor, withIntermediateDirectories: true)
        try fileManager.createDirectory(at: appOwnedUUIDNeighbor, withIntermediateDirectories: true)
        defer {
            try? fileManager.removeItem(at: appOwnedNeighbor)
            try? fileManager.removeItem(at: appOwnedUUIDNeighbor)
        }
        try fileManager.createDirectory(at: orphanBundleTrash, withIntermediateDirectories: true)
        try fileManager.createDirectory(at: orphanCacheTrash, withIntermediateDirectories: true)
        try Data("stale".utf8).write(to: orphanBundleTrash.appendingPathComponent("stale.js"))
        try Data("stale".utf8).write(to: orphanCacheTrash.appendingPathComponent("stale.js"))
        defer {
            try? fileManager.removeItem(at: orphanBundleTrash)
            try? fileManager.removeItem(at: orphanCacheTrash)
        }

        let gate = UnlinkGate()
        gate.install()
        defer { gate.release() }

        XCTAssertTrue(updater.delete(id: id))
        XCTAssertEqual(gate.started.wait(timeout: .now() + 5), .success)
        let activeTrash = try XCTUnwrap(gate.trashURL)
        XCTAssertTrue(fileManager.fileExists(atPath: activeTrash.path))

        updater.cleanupOrphanedTempFolders(threadToCheck: nil)
        XCTAssertFalse(fileManager.fileExists(atPath: orphanBundleTrash.path))
        XCTAssertFalse(fileManager.fileExists(atPath: orphanCacheTrash.path))
        XCTAssertTrue(fileManager.fileExists(atPath: appOwnedNeighbor.path))
        XCTAssertTrue(fileManager.fileExists(atPath: appOwnedUUIDNeighbor.path))
        XCTAssertTrue(fileManager.fileExists(atPath: activeTrash.path))

        gate.release()
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertFalse(fileManager.fileExists(atPath: activeTrash.path))
    }

    func testRenameFailureFallsBackToSynchronousDelete() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let id = uniqueBundleId()
        let bundleDir = try createBundle(updater, id: id, fileCount: 15)
        defer { try? fileManager.removeItem(at: bundleDir) }

        var renameAttempts = 0
        CapgoUpdater.asyncDeleteRenameOverrideForTesting = { _, _ in
            renameAttempts += 1
            errno = EXDEV
            return -1
        }

        XCTAssertTrue(updater.delete(id: id))
        XCTAssertEqual(renameAttempts, 1)
        XCTAssertFalse(fileManager.fileExists(atPath: bundleDir.path))
        XCTAssertNil(UserDefaults.standard.object(forKey: "\(id)_info"))
        XCTAssertFalse(CapgoUpdater.hasPendingBundleDeletions())
    }
}

extension AsyncBundleDeletionTests {
    private final class LowDiskCapgoUpdater: CapgoUpdater {
        let lock = NSLock()
        let lowCapacityObserved = DispatchSemaphore(value: 0)
        var freed = false

        override func availableDiskSpaceBytes(for _: String) throws -> Int64? {
            lock.lock()
            let isFreed = freed
            lock.unlock()
            if !isFreed {
                lowCapacityObserved.signal()
            }
            return isFreed ? 500 * 1024 * 1024 : 1 * 1024 * 1024
        }
    }

    func testLowDiskSpaceCheckDrainsPendingDeletionsBeforeFailing() throws {
        let updater = LowDiskCapgoUpdater()
        updater.setLogger(Logger(withTag: "async-del-lowdisk", options: Logger.Options(level: .silent)))
        defer { updater.shutdown() }
        let id = uniqueBundleId()
        _ = try createBundle(updater, id: id, fileCount: 10)

        let gate = UnlinkGate()
        gate.install {
            updater.lock.lock()
            updater.freed = true
            updater.lock.unlock()
        }
        defer { gate.release() }

        XCTAssertTrue(updater.delete(id: id))
        XCTAssertEqual(gate.started.wait(timeout: .now() + 5), .success)
        XCTAssertTrue(CapgoUpdater.hasPendingBundleDeletions())
        XCTAssertFalse(CapgoUpdater.drainPendingBundleDeletions(timeout: 0.02))

        let checkFinished = DispatchSemaphore(value: 0)
        var checkError: Error?
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                try updater.checkDiskSpace(estimatedSize: 50 * 1024 * 1024)
            } catch {
                checkError = error
            }
            checkFinished.signal()
        }
        XCTAssertEqual(updater.lowCapacityObserved.wait(timeout: .now() + 5), .success)
        XCTAssertTrue(CapgoUpdater.hasPendingBundleDeletions())
        XCTAssertEqual(checkFinished.wait(timeout: .now() + 0.05), .timedOut)
        gate.release()
        XCTAssertEqual(checkFinished.wait(timeout: .now() + 10), .success)
        XCTAssertNil(checkError)
        XCTAssertFalse(CapgoUpdater.hasPendingBundleDeletions())
    }

    func testPathTraversalAndSymlinkSandboxInvariantsRemainIntact() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }

        let outsideDir = tempRoot.appendingPathComponent("outside", isDirectory: true)
        try fileManager.createDirectory(at: outsideDir, withIntermediateDirectories: true)
        let sentinel = outsideDir.appendingPathComponent("sentinel.txt")
        try Data("keep".utf8).write(to: sentinel)

        for badId in ["", ".", "..", "../outside", "a/b", "a\\b", "a\0b", outsideDir.path] {
            XCTAssertFalse(updater.delete(id: badId), "Invalid bundle id must be rejected: \(badId)")
        }
        XCTAssertTrue(fileManager.fileExists(atPath: sentinel.path))

        let id = uniqueBundleId()
        let bundleDir = try createBundle(updater, id: id, fileCount: 3)
        try fileManager.createSymbolicLink(at: bundleDir.appendingPathComponent("escape-link"), withDestinationURL: outsideDir)

        XCTAssertTrue(updater.delete(id: id))
        XCTAssertFalse(fileManager.fileExists(atPath: bundleDir.path))
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertTrue(fileManager.fileExists(atPath: sentinel.path))
    }

    func testBackgroundTaskAssertionHeldUntilAsyncUnlinksFinish() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }

        let probe = BackgroundTaskProbe()
        probe.install()

        let id1 = uniqueBundleId()
        let id2 = uniqueBundleId()
        _ = try createBundle(updater, id: id1, fileCount: 5)
        _ = try createBundle(updater, id: id2, fileCount: 5)

        let gate = UnlinkGate()
        gate.install()
        defer { gate.release(times: 2) }

        XCTAssertTrue(updater.delete(id: id1))
        XCTAssertEqual(gate.started.wait(timeout: .now() + 5), .success)
        XCTAssertTrue(updater.delete(id: id2))

        let duringBatch = probe.snapshot()
        XCTAssertEqual(duringBatch.begins, 1)
        XCTAssertTrue(duringBatch.ends.isEmpty)

        gate.release(times: 2)
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertEqual(probe.snapshot().ends, [1])
    }

    func testBackgroundTaskAssertionHandlesExpirationWithoutDoubleEnd() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }

        let probe = BackgroundTaskProbe(fixedTaskId: 7)
        probe.install()

        let id = uniqueBundleId()
        _ = try createBundle(updater, id: id, fileCount: 5)
        let gate = UnlinkGate()
        gate.install()
        defer { gate.release() }

        XCTAssertTrue(updater.delete(id: id))
        XCTAssertEqual(gate.started.wait(timeout: .now() + 5), .success)

        try XCTUnwrap(probe.snapshot().expire)()

        // The expiration callback itself must end the assertion while the unlink is still blocked.
        XCTAssertEqual(probe.snapshot().ends, [7])

        gate.release()
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertEqual(probe.snapshot().ends, [7])
    }

    func testForegroundReturnReacquiresAssertionWhilePendingUnlinkRemainsBlocked() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }

        let probe = BackgroundTaskProbe()
        probe.install()

        let id1 = uniqueBundleId()
        let id2 = uniqueBundleId()
        _ = try createBundle(updater, id: id1, fileCount: 5)
        _ = try createBundle(updater, id: id2, fileCount: 5)
        let gate = UnlinkGate()
        gate.install()
        defer { gate.release(times: 2) }

        XCTAssertTrue(updater.delete(id: id1))
        XCTAssertEqual(gate.started.wait(timeout: .now() + 5), .success)

        try XCTUnwrap(probe.snapshot().expire)()

        CapgoUpdater.reacquireAsyncDeleteBackgroundTaskForPendingWork()
        XCTAssertTrue(updater.delete(id: id2))

        let afterForeground = probe.snapshot()
        XCTAssertEqual(afterForeground.begins, 2)
        XCTAssertEqual(afterForeground.ends, [1])

        gate.release(times: 2)
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertEqual(probe.snapshot().ends, [1, 2])
    }

    func testMissingFileErrorClassificationHandlesCocoaAndPosixEnoent() {
        let cocoaNoSuchFile = NSError(domain: NSCocoaErrorDomain, code: NSFileNoSuchFileError, userInfo: nil)
        let posixEnoent = NSError(domain: NSPOSIXErrorDomain, code: Int(ENOENT), userInfo: nil)
        let wrapped = NSError(domain: "Test", code: 1, userInfo: [NSUnderlyingErrorKey: posixEnoent])
        let permissionDenied = NSError(domain: NSPOSIXErrorDomain, code: Int(EACCES), userInfo: nil)

        XCTAssertTrue(CapgoUpdater.isMissingFileError(cocoaNoSuchFile))
        XCTAssertTrue(CapgoUpdater.isMissingFileError(posixEnoent))
        XCTAssertTrue(CapgoUpdater.isMissingFileError(wrapped))
        XCTAssertFalse(CapgoUpdater.isMissingFileError(permissionDenied))
    }
}

extension AsyncBundleDeletionTests {
    func testRelaunchSweepRecoversPartialTrashLeftByKillDuringUnlinkIdempotently() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let noCloudDir = updater.bundleTrashParentDirectory()
        try fileManager.createDirectory(at: noCloudDir, withIntermediateDirectories: true)

        // Simulate a process kill mid-unlink: a renamed-aside trash folder with a partially deleted tree.
        let partialTrash = try XCTUnwrap(CapgoUpdater.ownedTrashRoot(in: noCloudDir, createIfNeeded: true)).appendingPathComponent(UUID().uuidString)
        try fileManager.createDirectory(at: partialTrash.appendingPathComponent("assets/js"), withIntermediateDirectories: true)
        try fileManager.createDirectory(at: partialTrash.appendingPathComponent("assets/empty-dir"), withIntermediateDirectories: true)
        try Data("left".utf8).write(to: partialTrash.appendingPathComponent("assets/js/left.js"))
        let outsideDir = tempRoot.appendingPathComponent("outside-kill", isDirectory: true)
        try fileManager.createDirectory(at: outsideDir, withIntermediateDirectories: true)
        let outsideFile = outsideDir.appendingPathComponent("keep.txt")
        try Data("keep".utf8).write(to: outsideFile)
        try fileManager.createSymbolicLink(at: partialTrash.appendingPathComponent("link-out"), withDestinationURL: outsideDir)
        defer { try? fileManager.removeItem(at: partialTrash) }

        for listed in updater.list(raw: true) {
            XCTAssertNotEqual(listed.getId(), CapgoUpdater.trashDirectoryName)
        }
        updater.cleanupOrphanedTempFolders(threadToCheck: nil)
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertFalse(fileManager.fileExists(atPath: partialTrash.path))
        XCTAssertTrue(fileManager.fileExists(atPath: outsideFile.path), "symlink targets outside the sandbox must survive")

        // Idempotent second sweep (another relaunch).
        updater.cleanupOrphanedTempFolders(threadToCheck: nil)
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertTrue(fileManager.fileExists(atPath: outsideFile.path))
    }

    func testDrainReservationIsPublishedBeforeRenameAndReleasedOnFailure() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let id = uniqueBundleId()
        _ = try createBundle(updater, id: id, fileCount: 5)
        var pendingDuringRename = false
        CapgoUpdater.asyncDeleteRenameOverrideForTesting = { _, _ in
            pendingDuringRename = CapgoUpdater.hasPendingBundleDeletions()
            errno = EXDEV
            return -1
        }
        XCTAssertTrue(updater.delete(id: id))
        XCTAssertTrue(pendingDuringRename, "low-space checks must see the reservation while the tree is moved")
        XCTAssertFalse(CapgoUpdater.hasPendingBundleDeletions(), "a failed rename must release the reservation")
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 1))
    }

    func testUnownedPreexistingTrashNamedDirectoryIsNeverAdoptedOrSwept() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let noCloudDir = updater.bundleTrashParentDirectory()
        let appRoot = noCloudDir.appendingPathComponent(CapgoUpdater.trashDirectoryName, isDirectory: true)
        // Other tests may have left an updater-owned root here; start from a directory the updater never created.
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        try? fileManager.removeItem(at: appRoot)
        let appChild = appRoot.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try fileManager.createDirectory(at: appChild, withIntermediateDirectories: true)
        try Data("data".utf8).write(to: appChild.appendingPathComponent("user.db"))
        defer { try? fileManager.removeItem(at: appRoot) }
        XCTAssertNil(CapgoUpdater.ownedTrashRoot(in: noCloudDir, createIfNeeded: true))

        let id = uniqueBundleId()
        _ = try createBundle(updater, id: id, fileCount: 5)
        XCTAssertTrue(updater.delete(id: id))
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        updater.cleanupOrphanedTempFolders(threadToCheck: nil)
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertTrue(fileManager.fileExists(atPath: appChild.appendingPathComponent("user.db").path))
        XCTAssertFalse(fileManager.fileExists(atPath: appRoot.appendingPathComponent(CapgoUpdater.trashOwnerMarkerName).path))
    }

    func testEmptyPreexistingTrashNamedDirectoryIsNotAdopted() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let noCloudDir = updater.bundleTrashParentDirectory()
        let appRoot = noCloudDir.appendingPathComponent(CapgoUpdater.trashDirectoryName, isDirectory: true)
        try? fileManager.removeItem(at: appRoot)
        try fileManager.createDirectory(at: appRoot, withIntermediateDirectories: true)
        defer { try? fileManager.removeItem(at: appRoot) }
        // Empty now, but an app could populate it later: it must never become sweepable updater trash.
        XCTAssertNil(CapgoUpdater.ownedTrashRoot(in: noCloudDir, createIfNeeded: true))

        let id = uniqueBundleId()
        let bundleDir = try createBundle(updater, id: id, fileCount: 3)
        XCTAssertTrue(updater.delete(id: id))
        XCTAssertFalse(fileManager.fileExists(atPath: bundleDir.path))
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        let appChild = appRoot.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try fileManager.createDirectory(at: appChild, withIntermediateDirectories: true)
        updater.cleanupOrphanedTempFolders(threadToCheck: nil)
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertTrue(fileManager.fileExists(atPath: appChild.path))
        XCTAssertFalse(fileManager.fileExists(atPath: appRoot.appendingPathComponent(CapgoUpdater.trashOwnerMarkerName).path))
    }

    func testNoUnlinkRunsBeforeBackgroundAssertionIsAcquired() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let beginEntered = DispatchSemaphore(value: 0)
        let allowBegin = DispatchSemaphore(value: 0)
        let unlinkStarted = DispatchSemaphore(value: 0)
        let secondReserved = DispatchSemaphore(value: 0)
        let lock = NSLock()
        var beginCount = 0
        var reserveCount = 0
        CapgoUpdater.asyncDeleteReserveHookForTesting = {
            lock.lock()
            reserveCount += 1
            let current = reserveCount
            lock.unlock()
            if current >= 2 {
                secondReserved.signal()
            }
        }
        CapgoUpdater.asyncDeleteBackgroundTaskBegin = { _, _ in
            lock.lock()
            beginCount += 1
            let current = beginCount
            lock.unlock()
            if current == 1 {
                beginEntered.signal()
                _ = allowBegin.wait(timeout: .now() + 10)
            }
            return UIBackgroundTaskIdentifier(rawValue: current)
        }
        CapgoUpdater.asyncDeleteBackgroundTaskEnd = { _ in }
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = { _ in unlinkStarted.signal() }

        let id1 = uniqueBundleId()
        _ = try createBundle(updater, id: id1, fileCount: 3)
        let done = DispatchGroup()
        let resultLock = NSLock()
        var firstDeleted = false
        var scratchError: Error?
        done.enter()
        DispatchQueue.global().async {
            let deleted = updater.delete(id: id1)
            resultLock.lock()
            firstDeleted = deleted
            resultLock.unlock()
            done.leave()
        }
        XCTAssertEqual(beginEntered.wait(timeout: .now() + 5), .success)
        let trashParent = updater.bundleTrashParentDirectory()
        let scratch = trashParent.appendingPathComponent("capgo-gate-\(UUID().uuidString)", isDirectory: true)
        try fileManager.createDirectory(at: scratch, withIntermediateDirectories: true)
        done.enter()
        DispatchQueue.global().async {
            // Exercises the cache/orphan entry point, which does not share the bundle-delete lock.
            do {
                try updater.removeDirectoryAsync(scratch)
            } catch {
                resultLock.lock()
                scratchError = error
                resultLock.unlock()
            }
            done.leave()
        }
        XCTAssertEqual(secondReserved.wait(timeout: .now() + 5), .success)
        // While the first assertion is still being acquired, no unlink worker may start.
        XCTAssertEqual(unlinkStarted.wait(timeout: .now() + 0.5), .timedOut)
        allowBegin.signal()
        XCTAssertEqual(done.wait(timeout: .now() + 10), .success)
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        resultLock.lock()
        XCTAssertTrue(firstDeleted)
        XCTAssertNil(scratchError)
        resultLock.unlock()
        XCTAssertFalse(fileManager.fileExists(atPath: scratch.path))
        lock.lock()
        XCTAssertGreaterThanOrEqual(beginCount, 1)
        lock.unlock()
    }

    func testTrashRootIsPublishedAtomicallyAndStaleStagingIsSweptSafely() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let parent = tempRoot.appendingPathComponent("staging-parent", isDirectory: true)
        try fileManager.createDirectory(at: parent, withIntermediateDirectories: true)
        let root = try XCTUnwrap(CapgoUpdater.ownedTrashRoot(in: parent, createIfNeeded: true))
        let rootMarker = root.appendingPathComponent(CapgoUpdater.trashOwnerMarkerName)
        XCTAssertTrue(fileManager.fileExists(atPath: rootMarker.path))
        let afterPublish = try fileManager.contentsOfDirectory(atPath: parent.path)
        XCTAssertFalse(afterPublish.contains { $0.hasPrefix(CapgoUpdater.trashStagingPrefix) })

        // A crash between building and publishing leaves only a marker-only staging directory.
        let stale = parent.appendingPathComponent(CapgoUpdater.trashStagingPrefix + UUID().uuidString, isDirectory: true)
        try fileManager.createDirectory(at: stale, withIntermediateDirectories: true)
        let staleMarker = stale.appendingPathComponent(CapgoUpdater.trashOwnerMarkerName)
        XCTAssertTrue(fileManager.createFile(atPath: staleMarker.path, contents: Data()))
        // Same prefix with other content, or a non-UUID suffix: never touched.
        let withData = parent.appendingPathComponent(CapgoUpdater.trashStagingPrefix + UUID().uuidString, isDirectory: true)
        try fileManager.createDirectory(at: withData, withIntermediateDirectories: true)
        try Data("data".utf8).write(to: withData.appendingPathComponent("user.db"))
        let notUUID = parent.appendingPathComponent(CapgoUpdater.trashStagingPrefix + "app", isDirectory: true)
        try fileManager.createDirectory(at: notUUID, withIntermediateDirectories: true)

        CapgoUpdater.removeStaleTrashStaging(in: parent)
        XCTAssertFalse(fileManager.fileExists(atPath: stale.path))
        XCTAssertTrue(fileManager.fileExists(atPath: withData.appendingPathComponent("user.db").path))
        XCTAssertTrue(fileManager.fileExists(atPath: notUUID.path))
        XCTAssertEqual(CapgoUpdater.ownedTrashRoot(in: parent, createIfNeeded: false)?.path, root.path)
    }

    func testTrashMarkerStaysNewerThanTrashSoOldestFirstEvictionCannotOrphanIt() throws {
        let parent = tempRoot.appendingPathComponent("cache-marker-age", isDirectory: true)
        try fileManager.createDirectory(at: parent, withIntermediateDirectories: true)
        let root = try XCTUnwrap(CapgoUpdater.ownedTrashRoot(in: parent, createIfNeeded: true))
        let marker = root.appendingPathComponent(CapgoUpdater.trashOwnerMarkerName)
        let old = Date().addingTimeInterval(-30 * 24 * 60 * 60)
        try fileManager.setAttributes([.modificationDate: old], ofItemAtPath: marker.path)
        XCTAssertEqual(CapgoUpdater.ownedTrashRoot(in: parent, createIfNeeded: true)?.path, root.path)
        let refreshed = try XCTUnwrap(fileManager.attributesOfItem(atPath: marker.path)[.modificationDate] as? Date)
        XCTAssertGreaterThan(refreshed.timeIntervalSince1970, old.timeIntervalSince1970 + 29 * 24 * 60 * 60)
    }

    func testUpdaterTrashFolderNameRequiresUUID() {
        XCTAssertTrue(CapgoUpdater.isUpdaterTrashFolderName(UUID().uuidString))
        XCTAssertTrue(CapgoUpdater.isUpdaterTrashFolderName(UUID().uuidString.lowercased()))
        XCTAssertFalse(CapgoUpdater.isUpdaterTrashFolderName("app-owned"))
        XCTAssertFalse(CapgoUpdater.isUpdaterTrashFolderName("capgo_trash_\(UUID().uuidString)"))
        XCTAssertFalse(CapgoUpdater.isUpdaterTrashFolderName("other_\(UUID().uuidString)"))
    }
}
