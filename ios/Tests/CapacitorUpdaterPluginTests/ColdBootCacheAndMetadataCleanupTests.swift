import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class ColdBootCacheAndMetadataCleanupTests: XCTestCase {
    private func makeUpdater() -> CapgoUpdater {
        let updater = CapgoUpdater()
        updater.setLogger(Logger(withTag: "coldboot-tests", options: Logger.Options(level: .silent)))
        updater.statsUrl = ""
        return updater
    }

    private func randomBundleId() -> String {
        String(UUID().uuidString.filter { $0.isLetter || $0.isNumber }.prefix(10))
    }

    func testIsBundleInfoKeyMatchesExactTenCharAlnumGrammar() {
        XCTAssertTrue(CapgoUpdater.isBundleInfoKey("Ab01234567_info"))
        XCTAssertTrue(CapgoUpdater.isBundleInfoKey("0123456789_info"))
        XCTAssertFalse(CapgoUpdater.isBundleInfoKey("short_info"))
        XCTAssertFalse(CapgoUpdater.isBundleInfoKey("toolong1234_info"))
        XCTAssertFalse(CapgoUpdater.isBundleInfoKey("Ab0123456-_info"))
        XCTAssertFalse(CapgoUpdater.isBundleInfoKey("Ab0123456é_info"))
        XCTAssertFalse(CapgoUpdater.isBundleInfoKey("Ab01234567_INFO"))
        XCTAssertFalse(CapgoUpdater.isBundleInfoKey("Ab01234567_info2"))
    }

    func testRemoveManifestPartialsSinglePassRemovesOnlyCappedOwners() throws {
        let fileManager = FileManager.default
        let cache = fileManager.temporaryDirectory.appendingPathComponent("capgo-partials-\(UUID().uuidString)", isDirectory: true)
        try fileManager.createDirectory(at: cache, withIntermediateDirectories: true)
        defer { try? fileManager.removeItem(at: cache) }

        let ownerA = CryptoCipher.shortPathKey("cap0000001")
        let ownerB = CryptoCipher.shortPathKey("cap0000002")
        let otherOwner = CryptoCipher.shortPathKey("keep000003")

        let toRemove = [
            "partial_\(ownerA)_aaaa_app.js.tmp",
            "partial_\(ownerA)_bbbb_style.css.tmp",
            "partial_\(ownerB)_cccc_index.html.tmp"
        ]
        let toPreserve = [
            "partial_\(otherOwner)_dddd_app.js.tmp",
            "partial_zip_\(String(repeating: "a", count: 64)).tmp",
            "\(String(repeating: "f", count: 64))_cached.js",
            "partial_\(ownerA)_no_tmp_suffix.bak"
        ]

        for name in toRemove + toPreserve {
            try Data("x".utf8).write(to: cache.appendingPathComponent(name))
        }

        // Symlink and directory with matching prefix must also be preserved.
        let nestedDir = cache.appendingPathComponent("partial_\(ownerA)_dir.tmp", isDirectory: true)
        try fileManager.createDirectory(at: nestedDir, withIntermediateDirectories: true)
        let targetFile = nestedDir.appendingPathComponent("keep.txt")
        try Data("keep".utf8).write(to: targetFile)
        let symlink = cache.appendingPathComponent("partial_\(ownerA)_link.tmp")
        try fileManager.createSymbolicLink(at: symlink, withDestinationURL: targetFile)

        CapgoUpdater.removeManifestPartials(in: cache, ownedByKeys: [ownerA, ownerB])

        for name in toRemove {
            XCTAssertFalse(fileManager.fileExists(atPath: cache.appendingPathComponent(name).path), "Should remove \(name)")
        }
        for name in toPreserve {
            XCTAssertTrue(fileManager.fileExists(atPath: cache.appendingPathComponent(name).path), "Should preserve \(name)")
        }
        XCTAssertTrue(fileManager.fileExists(atPath: targetFile.path))
        XCTAssertEqual(try fileManager.destinationOfSymbolicLink(atPath: symlink.path), targetFile.path)
    }

    func testCleanupOrphanedTempFoldersStreamsStaleFilesAndPrunesZipPartialsInOnePass() throws {
        let fileManager = FileManager.default
        let cacheFolder = try XCTUnwrap(fileManager.urls(for: .cachesDirectory, in: .userDomainMask).first)
            .appendingPathComponent("capgo_downloads", isDirectory: true)
        try fileManager.createDirectory(at: cacheFolder, withIntermediateDirectories: true)

        let token = String(UUID().uuidString.prefix(8))
        let oldDate = Date(timeIntervalSinceNow: -7200)
        let staleNames = [
            "package_old_\(token).tmp",
            "update_old_\(token).dat",
            "partial_old_\(token).tmp",
            "capgo-aes-old-\(token).tmp",
            "capgo-br-old-\(token).tmp",
            "capgo-link-old-\(token).tmp",
            "work_old_\(token).js"
        ]
        var createdURLs: [URL] = []
        defer {
            for url in createdURLs {
                try? fileManager.removeItem(at: url)
            }
        }

        for name in staleNames {
            let url = cacheFolder.appendingPathComponent(name)
            try Data("old".utf8).write(to: url)
            try fileManager.setAttributes([.modificationDate: oldDate], ofItemAtPath: url.path)
            createdURLs.append(url)
        }

        let freshFile = cacheFolder.appendingPathComponent("package_fresh_\(token).tmp")
        try Data("fresh".utf8).write(to: freshFile)
        createdURLs.append(freshFile)

        var hiddenFile = cacheFolder.appendingPathComponent("partial_hidden_\(token).tmp")
        try Data("hidden".utf8).write(to: hiddenFile)
        var resourceValues = URLResourceValues()
        resourceValues.isHidden = true
        try hiddenFile.setResourceValues(resourceValues)
        try fileManager.setAttributes([.modificationDate: oldDate], ofItemAtPath: hiddenFile.path)
        createdURLs.append(hiddenFile)

        let verifiedAsset = cacheFolder.appendingPathComponent(String(repeating: "a", count: 64) + "_\(token).js")
        try Data("asset".utf8).write(to: verifiedAsset)
        try fileManager.setAttributes([.modificationDate: oldDate], ofItemAtPath: verifiedAsset.path)
        createdURLs.append(verifiedAsset)

        // Create 3 idle zip partials: newest should be kept (maxZipPartials = 1), 2 older should be pruned.
        let zipNewest = cacheFolder.appendingPathComponent("partial_zip_\(token)_1.tmp")
        let zipOlder1 = cacheFolder.appendingPathComponent("partial_zip_\(token)_2.tmp")
        let zipOlder2 = cacheFolder.appendingPathComponent("partial_zip_\(token)_3.tmp")
        for url in [zipNewest, zipOlder1, zipOlder2] {
            try Data("z".utf8).write(to: url)
            createdURLs.append(url)
        }
        try fileManager.setAttributes([.modificationDate: Date(timeIntervalSinceNow: -5)], ofItemAtPath: zipNewest.path)
        try fileManager.setAttributes([.modificationDate: Date(timeIntervalSinceNow: -600)], ofItemAtPath: zipOlder1.path)
        try fileManager.setAttributes([.modificationDate: Date(timeIntervalSinceNow: -1200)], ofItemAtPath: zipOlder2.path)

        let updater = makeUpdater()
        defer { updater.shutdown() }
        updater.cleanupOrphanedTempFolders(threadToCheck: nil)

        for name in staleNames {
            XCTAssertFalse(
                fileManager.fileExists(atPath: cacheFolder.appendingPathComponent(name).path),
                "Stale \(name) should be removed"
            )
        }
        XCTAssertTrue(fileManager.fileExists(atPath: freshFile.path), "Fresh temp file must be preserved")
        XCTAssertTrue(fileManager.fileExists(atPath: hiddenFile.path), "Hidden temp file must be preserved")
        XCTAssertTrue(fileManager.fileExists(atPath: verifiedAsset.path), "Verified delta-cache asset must be preserved")
        XCTAssertTrue(fileManager.fileExists(atPath: zipNewest.path), "Newest zip partial must be kept")
        XCTAssertFalse(fileManager.fileExists(atPath: zipOlder1.path), "Older zip partial must be pruned")
        XCTAssertFalse(fileManager.fileExists(atPath: zipOlder2.path), "Oldest zip partial must be pruned")
    }

    func testReconcileInterruptedDownloadsBatchesCappedManifestPartialSweep() throws {
        let fileManager = FileManager.default
        let cacheFolder = try XCTUnwrap(fileManager.urls(for: .cachesDirectory, in: .userDomainMask).first)
            .appendingPathComponent("capgo_downloads", isDirectory: true)
        try fileManager.createDirectory(at: cacheFolder, withIntermediateDirectories: true)

        let updater = makeUpdater()
        let cappedId1 = randomBundleId()
        let cappedId2 = randomBundleId()
        let uncappedId = randomBundleId()
        let ver1 = "5.0.1-\(cappedId1)"
        let ver2 = "5.0.2-\(cappedId2)"
        let ver3 = "5.0.3-\(uncappedId)"

        let capPartial1 = CapgoUpdater.manifestPartialURL(
            cacheFolder: cacheFolder,
            downloadId: cappedId1,
            hash: String(repeating: "a", count: 64),
            fileName: "app.js"
        )
        let capPartial2 = CapgoUpdater.manifestPartialURL(
            cacheFolder: cacheFolder,
            downloadId: cappedId2,
            hash: String(repeating: "b", count: 64),
            fileName: "app.js"
        )
        let keepOwnerPartial = CapgoUpdater.manifestPartialURL(
            cacheFolder: cacheFolder,
            downloadId: uncappedId,
            hash: String(repeating: "c", count: 64),
            fileName: "app.js"
        )
        try Data("1".utf8).write(to: capPartial1)
        try Data("2".utf8).write(to: capPartial2)
        try Data("3".utf8).write(to: keepOwnerPartial)

        _ = updater.saveBundleInfo(id: cappedId1, bundle: BundleInfo(id: cappedId1, version: ver1, status: .ERROR, checksum: ""))
        _ = updater.saveBundleInfo(id: cappedId2, bundle: BundleInfo(id: cappedId2, version: ver2, status: .ERROR, checksum: ""))
        _ = updater.saveBundleInfo(id: uncappedId, bundle: BundleInfo(id: uncappedId, version: ver3, status: .ERROR, checksum: ""))
        updater.markInterruptedDownloadBundle(bundleId: cappedId1)
        updater.markInterruptedDownloadBundle(bundleId: cappedId2)
        updater.markInterruptedDownloadBundle(bundleId: uncappedId)
        for _ in 0..<CapgoUpdater.maxIncompleteDownloadRetries {
            updater.incrementIncompleteDownloadRetryCount(version: ver1)
            updater.incrementIncompleteDownloadRetryCount(version: ver2)
        }
        updater.incrementIncompleteDownloadRetryCount(version: ver3)

        defer {
            _ = updater.delete(id: cappedId1)
            _ = updater.delete(id: cappedId2)
            _ = updater.delete(id: uncappedId)
            updater.clearInterruptedDownloadBundle(bundleId: cappedId1)
            updater.clearInterruptedDownloadBundle(bundleId: cappedId2)
            updater.clearInterruptedDownloadBundle(bundleId: uncappedId)
            updater.resetIncompleteDownloadRetryCount(version: ver1)
            updater.resetIncompleteDownloadRetryCount(version: ver2)
            updater.resetIncompleteDownloadRetryCount(version: ver3)
            try? fileManager.removeItem(at: capPartial1)
            try? fileManager.removeItem(at: capPartial2)
            try? fileManager.removeItem(at: keepOwnerPartial)
            updater.shutdown()
        }

        let rawBundles = updater.list(raw: true)
        updater.reconcileInterruptedDownloadsOnLaunch(rawBundles: rawBundles)

        XCTAssertFalse(fileManager.fileExists(atPath: capPartial1.path))
        XCTAssertFalse(fileManager.fileExists(atPath: capPartial2.path))
        XCTAssertTrue(fileManager.fileExists(atPath: keepOwnerPartial.path))
    }

    func testReconcileKeepsCurrentCappedInterruptedErrorDirectory() throws {
        let fileManager = FileManager.default
        let updater = makeUpdater()
        let currentId = randomBundleId()
        let version = "5.1.0-\(currentId)"
        let currentDir = try updater.getBundleDirectory(id: currentId)
        try fileManager.createDirectory(at: currentDir, withIntermediateDirectories: true)
        try Data("<html>ok</html>".utf8).write(to: currentDir.appendingPathComponent("index.html"))
        _ = updater.saveBundleInfo(id: currentId, bundle: BundleInfo(id: currentId, version: version, status: .ERROR, checksum: ""))
        updater.markInterruptedDownloadBundle(bundleId: currentId)
        for _ in 0..<CapgoUpdater.maxIncompleteDownloadRetries {
            updater.incrementIncompleteDownloadRetryCount(version: version)
        }
        let previousPath = UserDefaults.standard.string(forKey: updater.CAP_SERVER_PATH)
        UserDefaults.standard.set(currentDir.path, forKey: updater.CAP_SERVER_PATH)
        defer {
            if let previousPath {
                UserDefaults.standard.set(previousPath, forKey: updater.CAP_SERVER_PATH)
            } else {
                UserDefaults.standard.removeObject(forKey: updater.CAP_SERVER_PATH)
            }
            _ = updater.delete(id: currentId)
            updater.clearInterruptedDownloadBundle(bundleId: currentId)
            updater.resetIncompleteDownloadRetryCount(version: version)
            updater.shutdown()
        }

        updater.reconcileInterruptedDownloadsOnLaunch(rawBundles: updater.list(raw: true))

        XCTAssertTrue(fileManager.fileExists(atPath: currentDir.path))

        UserDefaults.standard.set("", forKey: updater.CAP_SERVER_PATH)
        updater.removeCappedInterruptedBundleFilesForTesting(id: currentId, version: version)
        XCTAssertFalse(fileManager.fileExists(atPath: currentDir.path))
        try fileManager.createDirectory(at: currentDir, withIntermediateDirectories: true)
        try Data("<html>ok</html>".utf8).write(to: currentDir.appendingPathComponent("index.html"))
        UserDefaults.standard.set(currentDir.path, forKey: updater.CAP_SERVER_PATH)
        updater.removeCappedInterruptedBundleFilesForTesting(id: currentId, version: version)
        XCTAssertTrue(fileManager.fileExists(atPath: currentDir.path))
    }

    func testSharedSnapshotDrainsPendingDeletesAndExcludesFromAllowedIds() throws {
        let fileManager = FileManager.default
        let updater = makeUpdater()
        let deletingId = randomBundleId()
        let activeId = randomBundleId()
        let deletingDir = try updater.getBundleDirectory(id: deletingId)
        let activeDir = try updater.getBundleDirectory(id: activeId)
        try fileManager.createDirectory(at: deletingDir, withIntermediateDirectories: true)
        try fileManager.createDirectory(at: activeDir, withIntermediateDirectories: true)
        try Data("x".utf8).write(to: deletingDir.appendingPathComponent("index.html"))
        try Data("y".utf8).write(to: activeDir.appendingPathComponent("index.html"))
        _ = updater.saveBundleInfo(id: deletingId, bundle: BundleInfo(id: deletingId, version: "1.0.0", status: .DELETING, checksum: ""))
        _ = updater.saveBundleInfo(id: activeId, bundle: BundleInfo(id: activeId, version: "1.0.1", status: .SUCCESS, checksum: ""))

        defer {
            _ = updater.delete(id: deletingId)
            _ = updater.delete(id: activeId)
            try? fileManager.removeItem(at: deletingDir)
            try? fileManager.removeItem(at: activeDir)
            updater.shutdown()
        }

        let rawBundles = updater.list(raw: true)
        let drainedIds = updater.drainPendingDeletes(rawBundles: rawBundles)
        // Register a bundle after rawBundles snapshot was taken to prove live allowedBundleIdsForCleanup protects it.
        let lateId = randomBundleId()
        _ = updater.saveBundleInfo(id: lateId, bundle: BundleInfo(id: lateId, version: "1.0.2", status: .SUCCESS, checksum: ""))
        defer { _ = updater.delete(id: lateId) }
        let allowedIds = updater.allowedBundleIdsForCleanup()

        XCTAssertTrue(drainedIds.contains(deletingId))
        XCTAssertFalse(allowedIds.contains(deletingId))
        XCTAssertTrue(allowedIds.contains(activeId))
        XCTAssertTrue(allowedIds.contains(lateId))
        XCTAssertFalse(fileManager.fileExists(atPath: deletingDir.path))
        XCTAssertTrue(fileManager.fileExists(atPath: activeDir.path))
    }

    func testTempFilenamePrefilterMatchesCanonicalMatchers() {
        let samples = [
            "package_abc123.tmp",
            "update_abc123.dat",
            "partial_owner_hash_tok.tmp",
            "partial_zip_\(String(repeating: "a", count: 64)).tmp",
            "capgo-aes-1234.tmp",
            "capgo-br-1234.tmp",
            "capgo-link-1234.tmp",
            "work_1234_index.html",
            "work_",
            "\(String(repeating: "c", count: 64))_index.html",
            "\(String(repeating: "a", count: 64))_app.js",
            "capgo_other.tmp",
            "other.tmp",
            ""
        ]
        for name in samples {
            let prefilterHit = name.utf8.withContiguousStorageIfAvailable { buf -> Bool in
                CapgoUpdater.couldBeUpdaterTempFileName(UnsafeRawBufferPointer(buf), length: buf.count)
            } ?? false
            if CapgoUpdater.isStaleUpdaterTempFileName(name) || CapgoUpdater.isZipPartialFileName(name) {
                XCTAssertTrue(prefilterHit, "Prefilter must never reject canonical match: \(name)")
            }
        }
        let hexAsset = "\(String(repeating: "c", count: 64))_index.html"
        let hexPrefilter = hexAsset.utf8.withContiguousStorageIfAvailable { buf -> Bool in
            CapgoUpdater.couldBeUpdaterTempFileName(UnsafeRawBufferPointer(buf), length: buf.count)
        } ?? true
        XCTAssertFalse(hexPrefilter, "64-hex cached assets starting with 'c' should be skipped without String allocation")
    }

    func testMarkBundlesDeletingForBulkDeleteMarksEligibleAndSkipsProtected() throws {
        let fileManager = FileManager.default
        let updater = makeUpdater()
        let eligibleId = randomBundleId()
        let protectedId = randomBundleId()
        let eligibleDir = try updater.getBundleDirectory(id: eligibleId)
        let protectedDir = try updater.getBundleDirectory(id: protectedId)
        try fileManager.createDirectory(at: eligibleDir, withIntermediateDirectories: true)
        try fileManager.createDirectory(at: protectedDir, withIntermediateDirectories: true)
        _ = updater.saveBundleInfo(id: eligibleId, bundle: BundleInfo(id: eligibleId, version: "1.0.0", status: .SUCCESS, checksum: ""))
        _ = updater.saveBundleInfo(id: protectedId, bundle: BundleInfo(id: protectedId, version: "1.0.1", status: .PENDING, checksum: ""))

        defer {
            _ = updater.setNextBundle(next: nil)
            _ = updater.delete(id: eligibleId)
            _ = updater.delete(id: protectedId)
            try? fileManager.removeItem(at: eligibleDir)
            try? fileManager.removeItem(at: protectedDir)
            updater.shutdown()
        }

        try Data("protected".utf8).write(to: protectedDir.appendingPathComponent("index.html"))
        XCTAssertTrue(updater.setNextBundle(next: protectedId))
        updater.markBundlesDeletingForBulkDelete(ids: [eligibleId, protectedId, BundleInfo.ID_BUILTIN])

        XCTAssertTrue(updater.getBundleInfo(id: eligibleId).isDeleting())
        XCTAssertFalse(updater.getBundleInfo(id: protectedId).isDeleting())
    }

    func testDrainPendingDeletesRetiresEachIdImmediatelyInsideDeleteLockNotDeferred() throws {
        final class ReenqueuingCapgoUpdater: CapgoUpdater {
            var reenqueuedId: String?
            override func sendStats(action: String, versionName: String? = nil, oldVersionName _: String? = "") {
                guard action == "delete", reenqueuedId == nil, let deletedId = versionName, !deletedId.isEmpty else { return }
                reenqueuedId = deletedId
                // Simulate a concurrent re-enqueue of deletedId after delete() has already
                // retired it from pendingDeleteIds, while drainPendingDeletes() is still running.
                let existing = UserDefaults.standard.string(forKey: "pendingDeleteIds") ?? ""
                var ids = Set(existing.split(separator: ",").map(String.init).filter { !$0.isEmpty })
                ids.insert(deletedId)
                UserDefaults.standard.set(ids.sorted().joined(separator: ","), forKey: "pendingDeleteIds")
            }
        }

        let fileManager = FileManager.default
        let updater = ReenqueuingCapgoUpdater()
        updater.setLogger(Logger(withTag: "coldboot-tests", options: Logger.Options(level: .silent)))
        updater.statsUrl = ""
        let firstId = randomBundleId()
        let secondId = randomBundleId()
        let firstDir = try updater.getBundleDirectory(id: firstId)
        let secondDir = try updater.getBundleDirectory(id: secondId)
        try fileManager.createDirectory(at: firstDir, withIntermediateDirectories: true)
        try fileManager.createDirectory(at: secondDir, withIntermediateDirectories: true)
        try Data("1".utf8).write(to: firstDir.appendingPathComponent("index.html"))
        try Data("2".utf8).write(to: secondDir.appendingPathComponent("index.html"))
        _ = updater.saveBundleInfo(id: firstId, bundle: BundleInfo(id: firstId, version: firstId, status: .DELETING, checksum: ""))
        _ = updater.saveBundleInfo(id: secondId, bundle: BundleInfo(id: secondId, version: secondId, status: .DELETING, checksum: ""))
        let savedPending = UserDefaults.standard.string(forKey: "pendingDeleteIds")
        UserDefaults.standard.set([firstId, secondId].sorted().joined(separator: ","), forKey: "pendingDeleteIds")

        defer {
            if let savedPending {
                UserDefaults.standard.set(savedPending, forKey: "pendingDeleteIds")
            } else {
                UserDefaults.standard.removeObject(forKey: "pendingDeleteIds")
            }
            _ = updater.delete(id: firstId)
            _ = updater.delete(id: secondId)
            try? fileManager.removeItem(at: firstDir)
            try? fileManager.removeItem(at: secondDir)
            updater.shutdown()
        }

        let rawBundles = updater.list(raw: true)
        _ = updater.drainPendingDeletes(rawBundles: rawBundles)

        let reenqueuedId = try XCTUnwrap(updater.reenqueuedId)
        let otherId = reenqueuedId == firstId ? secondId : firstId
        let remainingPending = Set(
            (UserDefaults.standard.string(forKey: "pendingDeleteIds") ?? "")
                .split(separator: ",")
                .map(String.init)
        )
        XCTAssertTrue(
            remainingPending.contains(reenqueuedId),
            "A re-enqueued ID must not be silently retired by a deferred end-of-loop batch dequeue"
        )
        XCTAssertFalse(remainingPending.contains(otherId))
    }
}
