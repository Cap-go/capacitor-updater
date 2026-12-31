/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class DeviceIdHelperFastPathTests: XCTestCase {
    private func withIsolatedEnv(_ body: (UserDefaults, URL, String) throws -> Void) throws {
        let suiteName = "capgo-device-id-fastpath-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-device-id-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        let mirrorFile = tempDir.appendingPathComponent(DeviceIdHelper.mirrorFileName)
        defer {
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: tempDir)
        }
        try body(defaults, mirrorFile, suiteName)
    }

    private func isBackupExcluded(_ url: URL) throws -> Bool {
        var mutableUrl = url
        mutableUrl.removeAllCachedResourceValues()
        return try mutableUrl.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true
    }

    override func setUp() {
        super.setUp()
        DeviceIdHelper.resetCacheForTesting()
    }

    override func tearDown() {
        DeviceIdHelper.resetCacheForTesting()
        super.tearDown()
    }

    func testColdStartMirrorHitSkipsKeychainIPCAndMarksBackupExcluded() throws {
        try withIsolatedEnv { defaults, mirrorFile, _ in
            var readCalls = 0
            var saveCalls = 0
            let first = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                mirrorFile: mirrorFile,
                readKeychain: { readCalls += 1; return .found("ABCDEF01-2345-6789-ABCD-EF0123456789") },
                saveKeychain: { _ in saveCalls += 1; return true }
            )
            XCTAssertEqual(first, "abcdef01-2345-6789-abcd-ef0123456789")
            XCTAssertEqual(readCalls, 1)
            XCTAssertEqual(saveCalls, 0)
            XCTAssertNil(defaults.object(forKey: DeviceIdHelper.legacyDefaultsKey), "Keychain hit must not write ID to backed-up UserDefaults")
            XCTAssertTrue(FileManager.default.fileExists(atPath: mirrorFile.path))
            XCTAssertTrue(try isBackupExcluded(mirrorFile))

            // Simulate a fresh cold start (empty in-process cache, backup-excluded mirror present on disk).
            DeviceIdHelper.resetCacheForTesting()
            let coldStart = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                mirrorFile: mirrorFile,
                readKeychain: { readCalls += 1; return .found("SHOULD-NOT-BE-READ") },
                saveKeychain: { _ in saveCalls += 1; return true }
            )
            XCTAssertEqual(coldStart, first)
            XCTAssertEqual(readCalls, 1, "Cold-start hit must skip Keychain IPC completely")
            XCTAssertEqual(saveCalls, 0)
        }
    }

    func testBackupRestoreToNewDeviceGeneratesUniqueIdAndPopulatesNewKeychain() throws {
        try withIsolatedEnv { defaultsA, mirrorFileA, suiteA in
            try withIsolatedEnv { defaultsB, mirrorFileB, suiteB in
                var keychainA: String?
                let idA = DeviceIdHelper.getOrCreateDeviceId(
                    defaults: defaultsA,
                    mirrorFile: mirrorFileA,
                    readKeychain: { keychainA.map { .found($0) } ?? .notFound },
                    saveKeychain: { keychainA = $0; return true }
                )
                XCTAssertEqual(keychainA, idA)
                XCTAssertNil(defaultsA.object(forKey: DeviceIdHelper.legacyDefaultsKey))
                XCTAssertTrue(try isBackupExcluded(mirrorFileA))

                // Simulate restoring Device A's iCloud/Finder backup onto Device B:
                // UserDefaults domain travels in backup, while backup-excluded mirror and ThisDeviceOnly Keychain do not.
                if let backedUpDomain = defaultsA.persistentDomain(forName: suiteA) {
                    defaultsB.setPersistentDomain(backedUpDomain, forName: suiteB)
                }
                DeviceIdHelper.resetCacheForTesting()

                var keychainB: String?
                let idB = DeviceIdHelper.getOrCreateDeviceId(
                    defaults: defaultsB,
                    mirrorFile: mirrorFileB,
                    readKeychain: { keychainB.map { .found($0) } ?? .notFound },
                    saveKeychain: { keychainB = $0; return true }
                )
                XCTAssertNotEqual(idB, idA, "Backup restore onto a new device must not clone Device A's ID")
                XCTAssertEqual(keychainB, idB, "New device Keychain must be populated")
                XCTAssertTrue(try isBackupExcluded(mirrorFileB))

                // Uninstall/reinstall on Device B wipes UserDefaults and mirror file; Keychain preserves idB.
                defaultsB.removePersistentDomain(forName: suiteB)
                try FileManager.default.removeItem(at: mirrorFileB)
                DeviceIdHelper.resetCacheForTesting()
                let reinstalledB = DeviceIdHelper.getOrCreateDeviceId(
                    defaults: defaultsB,
                    mirrorFile: mirrorFileB,
                    readKeychain: { keychainB.map { .found($0) } ?? .notFound },
                    saveKeychain: { _ in XCTFail("Should reuse persisted Keychain ID"); return true }
                )
                XCTAssertEqual(reinstalledB, idB)
            }
        }
    }

    func testReinstallWipesMirrorFileAndRestoresPersistedKeychainId() throws {
        try withIsolatedEnv { defaults, mirrorFile, _ in
            let persistedKeychainId = "11223344-5566-7788-99aa-bbccddeeff00"
            var readCalls = 0
            let restored = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                mirrorFile: mirrorFile,
                readKeychain: { readCalls += 1; return .found(persistedKeychainId.uppercased()) },
                saveKeychain: { _ in XCTFail("Keychain save should not run when Keychain already holds ID"); return true }
            )
            XCTAssertEqual(restored, persistedKeychainId)
            XCTAssertEqual(readCalls, 1)
            XCTAssertTrue(try isBackupExcluded(mirrorFile))

            DeviceIdHelper.resetCacheForTesting()
            let next = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                mirrorFile: mirrorFile,
                readKeychain: { readCalls += 1; return .notFound },
                saveKeychain: { _ in true }
            )
            XCTAssertEqual(next, persistedKeychainId)
            XCTAssertEqual(readCalls, 1)
        }
    }

    func testLockedDeviceBeforeSyncDoesNotWriteMirrorAndAfterSyncReturnsRealId() throws {
        try withIsolatedEnv { defaults, mirrorFile, _ in
            var readCalls = 0
            var saveCalls = 0
            let lockedFallback = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                mirrorFile: mirrorFile,
                readKeychain: { readCalls += 1; return .interactionNotAllowed },
                saveKeychain: { _ in saveCalls += 1; return true }
            )
            XCTAssertFalse(lockedFallback.isEmpty)
            XCTAssertEqual(readCalls, 1)
            XCTAssertEqual(saveCalls, 0)
            XCTAssertFalse(FileManager.default.fileExists(atPath: mirrorFile.path))

            DeviceIdHelper.resetCacheForTesting()
            let realId = "deadbeef-0000-4000-8000-123456789abc"
            let unlocked = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                mirrorFile: mirrorFile,
                readKeychain: { readCalls += 1; return .found(realId) },
                saveKeychain: { _ in saveCalls += 1; return true }
            )
            XCTAssertEqual(unlocked, realId)
            XCTAssertEqual(readCalls, 2)
            XCTAssertTrue(try isBackupExcluded(mirrorFile))

            DeviceIdHelper.resetCacheForTesting()
            let lockedAfterSync = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                mirrorFile: mirrorFile,
                readKeychain: { readCalls += 1; return .interactionNotAllowed },
                saveKeychain: { _ in saveCalls += 1; return true }
            )
            XCTAssertEqual(lockedAfterSync, realId)
            XCTAssertEqual(readCalls, 2)
            XCTAssertEqual(saveCalls, 0)
        }
    }

    func testCorruptedEmptyOrUnexcludedMirrorFileFallsBackToKeychainAndRepairs() throws {
        let realId = "99887766-5544-3322-1100-aabbccddeeff"
        let corruptedPayloads: [(String, Bool)] = [
            ("", true), ("   ", true), ("UPPER-CASE-ID", true), ("  padded  ", true),
            (String(repeating: "a", count: 300), true), (realId, false)
        ]
        for (payload, excluded) in corruptedPayloads {
            try withIsolatedEnv { defaults, mirrorFile, _ in
                DeviceIdHelper.resetCacheForTesting()
                try Data(payload.utf8).write(to: mirrorFile, options: .atomic)
                var values = URLResourceValues()
                values.isExcludedFromBackup = excluded
                var mutableMirror = mirrorFile
                try mutableMirror.setResourceValues(values)

                var readCalls = 0
                let repaired = DeviceIdHelper.getOrCreateDeviceId(
                    defaults: defaults,
                    mirrorFile: mirrorFile,
                    readKeychain: { readCalls += 1; return .found(realId) },
                    saveKeychain: { _ in true }
                )
                XCTAssertEqual(repaired, realId)
                XCTAssertEqual(readCalls, 1)
                XCTAssertTrue(try isBackupExcluded(mirrorFile))

                DeviceIdHelper.resetCacheForTesting()
                let cached = DeviceIdHelper.getOrCreateDeviceId(
                    defaults: defaults,
                    mirrorFile: mirrorFile,
                    readKeychain: { readCalls += 1; return .found("wrong") },
                    saveKeychain: { _ in true }
                )
                XCTAssertEqual(cached, realId)
                XCTAssertEqual(readCalls, 1)
            }
        }
    }

    func testReentrantUserDefaultsObserverDoesNotDeadlock() throws {
        try withIsolatedEnv { defaults, mirrorFile, _ in
            var observerCalled = false
            var observerObservedId: String?
            let token = NotificationCenter.default.addObserver(
                forName: UserDefaults.didChangeNotification,
                object: defaults,
                queue: nil
            ) { _ in
                guard !observerCalled else { return }
                observerCalled = true
                observerObservedId = DeviceIdHelper.getOrCreateDeviceId(
                    defaults: defaults,
                    mirrorFile: mirrorFile,
                    readKeychain: { .interactionNotAllowed },
                    saveKeychain: { _ in false }
                )
            }
            defer { NotificationCenter.default.removeObserver(token) }

            let outerId = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                mirrorFile: mirrorFile,
                readKeychain: { .interactionNotAllowed },
                saveKeychain: { _ in false }
            )
            XCTAssertTrue(observerCalled, "Synchronous UserDefaults.didChangeNotification observer must fire")
            XCTAssertEqual(observerObservedId, outerId)
        }
    }
}

extension DeviceIdHelperFastPathTests {
    func testKeychainWriteFailureDoesNotWriteMirrorAndRetriesOnNextLaunch() throws {
        try withIsolatedEnv { defaults, mirrorFile, _ in
            var saveAttempts = 0
            let firstId = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                mirrorFile: mirrorFile,
                readKeychain: { .notFound },
                saveKeychain: { _ in saveAttempts += 1; return false }
            )
            XCTAssertEqual(saveAttempts, 1)
            XCTAssertEqual(defaults.string(forKey: DeviceIdHelper.legacyDefaultsKey), firstId)
            XCTAssertFalse(FileManager.default.fileExists(atPath: mirrorFile.path))

            DeviceIdHelper.resetCacheForTesting()
            var savedValue: String?
            let secondId = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                mirrorFile: mirrorFile,
                readKeychain: { .notFound },
                saveKeychain: { saveAttempts += 1; savedValue = $0; return true }
            )
            XCTAssertEqual(secondId, firstId)
            XCTAssertEqual(savedValue, firstId)
            XCTAssertTrue(try isBackupExcluded(mirrorFile))

            DeviceIdHelper.resetCacheForTesting()
            let thirdId = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                mirrorFile: mirrorFile,
                readKeychain: { XCTFail("Keychain read should be skipped once synced"); return .notFound },
                saveKeychain: { _ in XCTFail("Keychain save should be skipped once synced"); return true }
            )
            XCTAssertEqual(thirdId, firstId)
        }
    }

    func testConcurrentColdStartMirrorReadsSkipKeychainWithoutDataRaces() throws {
        try withIsolatedEnv { defaults, mirrorFile, _ in
            let expected = "cafebabe-1234-4567-89ab-cdef01234567"
            _ = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                mirrorFile: mirrorFile,
                readKeychain: { .found(expected) },
                saveKeychain: { _ in true }
            )
            DeviceIdHelper.resetCacheForTesting()

            let stateLock = NSLock()
            var readCalls = 0
            let workers = 8
            let group = DispatchGroup()
            let gate = DispatchSemaphore(value: 0)
            var results = [String](repeating: "", count: workers)

            for index in 0..<workers {
                DispatchQueue.global(qos: .userInitiated).async(group: group) {
                    gate.wait()
                    let resolved = DeviceIdHelper.getOrCreateDeviceId(
                        defaults: defaults,
                        mirrorFile: mirrorFile,
                        readKeychain: {
                            stateLock.lock()
                            readCalls += 1
                            stateLock.unlock()
                            return .found("unexpected")
                        },
                        saveKeychain: { _ in true }
                    )
                    stateLock.lock()
                    results[index] = resolved
                    stateLock.unlock()
                }
            }
            for _ in 0..<workers { gate.signal() }
            XCTAssertEqual(group.wait(timeout: .now() + 5), .success)
            XCTAssertEqual(Set(results), [expected])
            XCTAssertEqual(readCalls, 0)
        }
    }
}
