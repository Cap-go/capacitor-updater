import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class AsyncBundleDeletionTests: XCTestCase {
    private let fileManager = FileManager.default
    private var cachesDir = URL(fileURLWithPath: NSTemporaryDirectory())
    private var tempRoot = URL(fileURLWithPath: NSTemporaryDirectory())

    override func setUpWithError() throws {
        CapgoUpdater.asyncDeleteRenameOverrideForTesting = nil
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = nil
        _ = CapgoUpdater.drainPendingBundleDeletions(timeout: 10)
        cachesDir = try XCTUnwrap(fileManager.urls(for: .cachesDirectory, in: .userDomainMask).first)
        tempRoot = fileManager.temporaryDirectory.appendingPathComponent("capgo-async-del-\(UUID().uuidString)")
        try fileManager.createDirectory(at: tempRoot, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        CapgoUpdater.asyncDeleteRenameOverrideForTesting = nil
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = nil
        _ = CapgoUpdater.drainPendingBundleDeletions(timeout: 10)
        try? fileManager.removeItem(at: tempRoot)
    }

    private func makeUpdater() -> CapgoUpdater {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "async-del-tests", options: Logger.Options(level: .silent)))
        return updater
    }

    private func uniqueBundleId() -> String {
        let hex = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        return String(hex.prefix(10))
    }

    private func createBundle(_ updater: CapgoUpdater, id: String, fileCount: Int = 30) throws -> URL {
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

    func testDeleteReturnsImmediatelyAfterRenameWhileBackgroundUnlinks() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let id = uniqueBundleId()
        let bundleDir = try createBundle(updater, id: id, fileCount: 35)
        defer { try? fileManager.removeItem(at: bundleDir) }

        let unlinkStarted = DispatchSemaphore(value: 0)
        let allowUnlink = DispatchSemaphore(value: 0)
        let stateLock = NSLock()
        var capturedTrashURL: URL?

        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = { trashURL in
            stateLock.lock()
            capturedTrashURL = trashURL
            stateLock.unlock()
            unlinkStarted.signal()
            _ = allowUnlink.wait(timeout: .now() + 10)
        }
        defer { allowUnlink.signal() }

        XCTAssertTrue(updater.delete(id: id))
        // Immediately absent from disk and registry while background thread is paused.
        XCTAssertFalse(fileManager.fileExists(atPath: bundleDir.path))
        XCTAssertNil(UserDefaults.standard.object(forKey: "\(id)_info"))
        XCTAssertNil(updater.getBundleInfoByVersionName(version: "1.0.35"))
        XCTAssertFalse(updater.list(raw: false).contains(where: { $0.getId() == id }))
        XCTAssertFalse(updater.list(raw: true).contains(where: { $0.getId() == id }))
        XCTAssertTrue(CapgoUpdater.hasPendingBundleDeletions())

        XCTAssertEqual(unlinkStarted.wait(timeout: .now() + 5), .success)
        stateLock.lock()
        let trashURL = capturedTrashURL
        stateLock.unlock()
        let unwrappedTrash = try XCTUnwrap(trashURL)
        XCTAssertTrue(unwrappedTrash.lastPathComponent.hasPrefix(CapgoUpdater.trashPrefix))
        XCTAssertTrue(fileManager.fileExists(atPath: unwrappedTrash.appendingPathComponent("index.html").path))
        XCTAssertTrue(CapgoUpdater.isTrashPathInFlight(unwrappedTrash))
        for listed in updater.list(raw: false) {
            XCTAssertFalse(listed.getId().hasPrefix(CapgoUpdater.trashPrefix))
        }

        allowUnlink.signal()
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertFalse(CapgoUpdater.hasPendingBundleDeletions())
        XCTAssertFalse(fileManager.fileExists(atPath: unwrappedTrash.path))
        XCTAssertFalse(CapgoUpdater.isTrashPathInFlight(unwrappedTrash))
    }

    func testCleanupDeltaCacheRenamesAsideAndAllowsImmediateRecreate() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let deltaCache = cachesDir.appendingPathComponent("capgo_downloads", isDirectory: true)
        try fileManager.createDirectory(at: deltaCache, withIntermediateDirectories: true)
        for index in 0..<20 {
            try Data("cached-\(index)".utf8).write(to: deltaCache.appendingPathComponent("hash_\(index)_file.js"))
        }

        let unlinkStarted = DispatchSemaphore(value: 0)
        let allowUnlink = DispatchSemaphore(value: 0)
        let stateLock = NSLock()
        var capturedTrashURL: URL?

        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = { trashURL in
            stateLock.lock()
            capturedTrashURL = trashURL
            stateLock.unlock()
            unlinkStarted.signal()
            _ = allowUnlink.wait(timeout: .now() + 10)
        }
        defer { allowUnlink.signal() }

        updater.cleanupDeltaCache()
        XCTAssertFalse(fileManager.fileExists(atPath: deltaCache.path))
        XCTAssertEqual(unlinkStarted.wait(timeout: .now() + 5), .success)

        stateLock.lock()
        let trashURL = capturedTrashURL
        stateLock.unlock()
        let unwrappedTrash = try XCTUnwrap(trashURL)
        XCTAssertTrue(fileManager.fileExists(atPath: unwrappedTrash.path))

        // Recreating capgo_downloads immediately must not collide with background unlink.
        try fileManager.createDirectory(at: deltaCache, withIntermediateDirectories: true)
        let freshFile = deltaCache.appendingPathComponent("fresh.js")
        try Data("fresh".utf8).write(to: freshFile)
        defer { try? fileManager.removeItem(at: freshFile) }

        allowUnlink.signal()
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertFalse(fileManager.fileExists(atPath: unwrappedTrash.path))
        XCTAssertTrue(fileManager.fileExists(atPath: freshFile.path))
    }

    func testStartupSweepRemovesOrphanedTrashAndSkipsInFlightTrash() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }
        let id = uniqueBundleId()
        _ = try createBundle(updater, id: id, fileCount: 10)

        let noCloudDir = updater.bundleTrashParentDirectory()
        try fileManager.createDirectory(at: noCloudDir, withIntermediateDirectories: true)
        let orphanBundleTrash = noCloudDir.appendingPathComponent("\(CapgoUpdater.trashPrefix)orphan-bundle-\(UUID().uuidString)")
        let orphanCacheTrash = cachesDir.appendingPathComponent("\(CapgoUpdater.trashPrefix)orphan-cache-\(UUID().uuidString)")
        try fileManager.createDirectory(at: orphanBundleTrash, withIntermediateDirectories: true)
        try fileManager.createDirectory(at: orphanCacheTrash, withIntermediateDirectories: true)
        try Data("stale".utf8).write(to: orphanBundleTrash.appendingPathComponent("stale.js"))
        try Data("stale".utf8).write(to: orphanCacheTrash.appendingPathComponent("stale.js"))
        defer {
            try? fileManager.removeItem(at: orphanBundleTrash)
            try? fileManager.removeItem(at: orphanCacheTrash)
        }

        let unlinkStarted = DispatchSemaphore(value: 0)
        let allowUnlink = DispatchSemaphore(value: 0)
        let stateLock = NSLock()
        var inFlightTrash: URL?

        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = { trashURL in
            stateLock.lock()
            inFlightTrash = trashURL
            stateLock.unlock()
            unlinkStarted.signal()
            _ = allowUnlink.wait(timeout: .now() + 10)
        }
        defer { allowUnlink.signal() }

        XCTAssertTrue(updater.delete(id: id))
        XCTAssertEqual(unlinkStarted.wait(timeout: .now() + 5), .success)
        stateLock.lock()
        let activeTrash = inFlightTrash
        stateLock.unlock()
        let unwrappedActive = try XCTUnwrap(activeTrash)
        XCTAssertTrue(fileManager.fileExists(atPath: unwrappedActive.path))

        updater.cleanupOrphanedTempFolders(threadToCheck: nil)
        XCTAssertFalse(fileManager.fileExists(atPath: orphanBundleTrash.path))
        XCTAssertFalse(fileManager.fileExists(atPath: orphanCacheTrash.path))
        XCTAssertTrue(fileManager.fileExists(atPath: unwrappedActive.path))

        allowUnlink.signal()
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertFalse(fileManager.fileExists(atPath: unwrappedActive.path))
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

    private final class LowDiskCapgoUpdater: CapgoUpdater {
        let lock = NSLock()
        var freed = false

        override func availableDiskSpaceBytes(for _: String) throws -> Int64? {
            lock.lock()
            let isFreed = freed
            lock.unlock()
            return isFreed ? 500 * 1024 * 1024 : 1 * 1024 * 1024
        }
    }

    func testLowDiskSpaceCheckDrainsPendingDeletionsBeforeFailing() throws {
        let updater = LowDiskCapgoUpdater()
        updater.setLogger(Logger(withTag: "async-del-lowdisk", options: Logger.Options(level: .silent)))
        defer { updater.shutdown() }
        let id = uniqueBundleId()
        _ = try createBundle(updater, id: id, fileCount: 10)

        let unlinkStarted = DispatchSemaphore(value: 0)
        let allowUnlink = DispatchSemaphore(value: 0)
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = { _ in
            unlinkStarted.signal()
            _ = allowUnlink.wait(timeout: .now() + 10)
            updater.lock.lock()
            updater.freed = true
            updater.lock.unlock()
        }
        defer { allowUnlink.signal() }

        XCTAssertTrue(updater.delete(id: id))
        XCTAssertEqual(unlinkStarted.wait(timeout: .now() + 5), .success)
        XCTAssertTrue(CapgoUpdater.hasPendingBundleDeletions())
        XCTAssertFalse(CapgoUpdater.drainPendingBundleDeletions(timeout: 0.02))

        DispatchQueue.global(qos: .userInitiated).asyncAfter(deadline: .now() + 0.06) {
            allowUnlink.signal()
        }

        XCTAssertNoThrow(try updater.checkDiskSpace(estimatedSize: 50 * 1024 * 1024))
        XCTAssertFalse(CapgoUpdater.hasPendingBundleDeletions())
    }

    func testPathTraversalAndSymlinkSandboxInvariantsRemainIntact() throws {
        let updater = makeUpdater()
        defer { updater.shutdown() }

        let outsideDir = tempRoot.appendingPathComponent("outside", isDirectory: true)
        try fileManager.createDirectory(at: outsideDir, withIntermediateDirectories: true)
        let sentinel = outsideDir.appendingPathComponent("sentinel.txt")
        try Data("keep".utf8).write(to: sentinel)

        let invalidIds = ["", ".", "..", "../outside", "a/b", "a\\b", "a\0b", outsideDir.path]
        for badId in invalidIds {
            XCTAssertFalse(updater.delete(id: badId), "Invalid bundle id must be rejected: \(badId)")
        }
        XCTAssertTrue(fileManager.fileExists(atPath: sentinel.path))

        let id = uniqueBundleId()
        let bundleDir = try createBundle(updater, id: id, fileCount: 3)
        let link = bundleDir.appendingPathComponent("escape-link")
        try fileManager.createSymbolicLink(at: link, withDestinationURL: outsideDir)

        XCTAssertTrue(updater.delete(id: id))
        XCTAssertFalse(fileManager.fileExists(atPath: bundleDir.path))
        XCTAssertTrue(CapgoUpdater.drainPendingBundleDeletions(timeout: 10))
        XCTAssertTrue(fileManager.fileExists(atPath: sentinel.path))
    }
}
