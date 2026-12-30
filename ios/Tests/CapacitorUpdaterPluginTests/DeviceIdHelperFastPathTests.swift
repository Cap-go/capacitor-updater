/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class DeviceIdHelperFastPathTests: XCTestCase {
    private func withIsolatedDefaults(_ body: (UserDefaults) throws -> Void) throws {
        let suiteName = "capgo-device-id-fastpath-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }
        try body(defaults)
    }

    override func setUp() {
        super.setUp()
        DeviceIdHelper.resetCacheForTesting()
    }

    override func tearDown() {
        DeviceIdHelper.resetCacheForTesting()
        super.tearDown()
    }

    func testColdStartMirrorHitSkipsKeychainIPC() throws {
        try withIsolatedDefaults { defaults in
            var readCalls = 0
            var saveCalls = 0
            let first = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                readKeychain: { readCalls += 1; return .found("ABCDEF01-2345-6789-ABCD-EF0123456789") },
                saveKeychain: { _ in saveCalls += 1; return true }
            )
            XCTAssertEqual(first, "abcdef01-2345-6789-abcd-ef0123456789")
            XCTAssertEqual(readCalls, 1)
            XCTAssertEqual(saveCalls, 0)
            XCTAssertEqual(defaults.string(forKey: DeviceIdHelper.legacyDefaultsKey), first)
            XCTAssertTrue(defaults.bool(forKey: DeviceIdHelper.keychainSyncedDefaultsKey))

            // Simulate a fresh cold start (empty in-process cache, persisted UserDefaults still present).
            DeviceIdHelper.resetCacheForTesting()
            let coldStart = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                readKeychain: { readCalls += 1; return .found("SHOULD-NOT-BE-READ") },
                saveKeychain: { _ in saveCalls += 1; return true }
            )
            XCTAssertEqual(coldStart, first)
            XCTAssertEqual(readCalls, 1, "Cold-start hit must skip Keychain IPC completely")
            XCTAssertEqual(saveCalls, 0)
        }
    }

    func testFreshInstallPersistsToKeychainAndMirrorsForSubsequentColdStarts() throws {
        try withIsolatedDefaults { defaults in
            var readCalls = 0
            var savedId: String?
            let generated = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                readKeychain: { readCalls += 1; return .notFound },
                saveKeychain: { savedId = $0; return true }
            )
            XCTAssertFalse(generated.isEmpty)
            XCTAssertEqual(generated, generated.lowercased())
            XCTAssertEqual(readCalls, 1)
            XCTAssertEqual(savedId, generated)
            XCTAssertTrue(defaults.bool(forKey: DeviceIdHelper.keychainSyncedDefaultsKey))

            DeviceIdHelper.resetCacheForTesting()
            let second = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                readKeychain: { readCalls += 1; return .found("unexpected") },
                saveKeychain: { _ in XCTFail("Keychain save should not run on synced cold start"); return true }
            )
            XCTAssertEqual(second, generated)
            XCTAssertEqual(readCalls, 1)
        }
    }

    func testReinstallWipesDefaultsAndRestoresPersistedKeychainId() throws {
        try withIsolatedDefaults { defaults in
            let persistedKeychainId = "11223344-5566-7788-99aa-bbccddeeff00"
            var readCalls = 0
            let restored = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                readKeychain: { readCalls += 1; return .found(persistedKeychainId.uppercased()) },
                saveKeychain: { _ in XCTFail("Keychain save should not run when Keychain already holds ID"); return true }
            )
            XCTAssertEqual(restored, persistedKeychainId)
            XCTAssertEqual(readCalls, 1)
            XCTAssertTrue(defaults.bool(forKey: DeviceIdHelper.keychainSyncedDefaultsKey))

            DeviceIdHelper.resetCacheForTesting()
            let next = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                readKeychain: { readCalls += 1; return .notFound },
                saveKeychain: { _ in true }
            )
            XCTAssertEqual(next, persistedKeychainId)
            XCTAssertEqual(readCalls, 1)
        }
    }

    func testLockedDeviceBeforeSyncDoesNotMarkSyncedAndAfterSyncReturnsRealId() throws {
        try withIsolatedDefaults { defaults in
            var readCalls = 0
            var saveCalls = 0
            let lockedFallback = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                readKeychain: { readCalls += 1; return .interactionNotAllowed },
                saveKeychain: { _ in saveCalls += 1; return true }
            )
            XCTAssertFalse(lockedFallback.isEmpty)
            XCTAssertEqual(readCalls, 1)
            XCTAssertEqual(saveCalls, 0)
            XCTAssertFalse(defaults.bool(forKey: DeviceIdHelper.keychainSyncedDefaultsKey))

            DeviceIdHelper.resetCacheForTesting()
            let realId = "deadbeef-0000-4000-8000-123456789abc"
            let unlocked = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                readKeychain: { readCalls += 1; return .found(realId) },
                saveKeychain: { _ in saveCalls += 1; return true }
            )
            XCTAssertEqual(unlocked, realId)
            XCTAssertEqual(readCalls, 2)
            XCTAssertTrue(defaults.bool(forKey: DeviceIdHelper.keychainSyncedDefaultsKey))

            DeviceIdHelper.resetCacheForTesting()
            let lockedAfterSync = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                readKeychain: { readCalls += 1; return .interactionNotAllowed },
                saveKeychain: { _ in saveCalls += 1; return true }
            )
            XCTAssertEqual(lockedAfterSync, realId)
            XCTAssertEqual(readCalls, 2)
            XCTAssertEqual(saveCalls, 0)
        }
    }

    func testKeychainWriteFailureDoesNotMarkSyncedAndRetriesOnNextLaunch() throws {
        try withIsolatedDefaults { defaults in
            var saveAttempts = 0
            let firstId = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                readKeychain: { .notFound },
                saveKeychain: { _ in saveAttempts += 1; return false }
            )
            XCTAssertEqual(saveAttempts, 1)
            XCTAssertEqual(defaults.string(forKey: DeviceIdHelper.legacyDefaultsKey), firstId)
            XCTAssertFalse(defaults.bool(forKey: DeviceIdHelper.keychainSyncedDefaultsKey))

            DeviceIdHelper.resetCacheForTesting()
            var savedValue: String?
            let secondId = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                readKeychain: { .notFound },
                saveKeychain: { saveAttempts += 1; savedValue = $0; return true }
            )
            XCTAssertEqual(secondId, firstId)
            XCTAssertEqual(savedValue, firstId)
            XCTAssertTrue(defaults.bool(forKey: DeviceIdHelper.keychainSyncedDefaultsKey))

            DeviceIdHelper.resetCacheForTesting()
            let thirdId = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                readKeychain: { XCTFail("Keychain read should be skipped once synced"); return .notFound },
                saveKeychain: { _ in XCTFail("Keychain save should be skipped once synced"); return true }
            )
            XCTAssertEqual(thirdId, firstId)
        }
    }

    func testCorruptedOrEmptyMirrorFallsBackSafelyToKeychainAndRepairs() throws {
        let realId = "99887766-5544-3322-1100-aabbccddeeff"
        let corruptedMirrors: [Any?] = [nil, "", "   ", "UPPER-CASE-ID", "  padded-id  ", 12345]
        for corrupted in corruptedMirrors {
            try withIsolatedDefaults { defaults in
                DeviceIdHelper.resetCacheForTesting()
                defaults.set(true, forKey: DeviceIdHelper.keychainSyncedDefaultsKey)
                if let corrupted { defaults.set(corrupted, forKey: DeviceIdHelper.legacyDefaultsKey) }
                var readCalls = 0
                let repaired = DeviceIdHelper.getOrCreateDeviceId(
                    defaults: defaults,
                    readKeychain: { readCalls += 1; return .found(realId) },
                    saveKeychain: { _ in true }
                )
                XCTAssertEqual(repaired, realId)
                XCTAssertEqual(readCalls, 1)

                DeviceIdHelper.resetCacheForTesting()
                let cached = DeviceIdHelper.getOrCreateDeviceId(
                    defaults: defaults,
                    readKeychain: { readCalls += 1; return .found("wrong") },
                    saveKeychain: { _ in true }
                )
                XCTAssertEqual(cached, realId)
                XCTAssertEqual(readCalls, 1)
            }
        }
    }

    func testCorruptedSyncedFlagTypeFallsBackSafelyAndRepairs() throws {
        try withIsolatedDefaults { defaults in
            let realId = "99887766-5544-3322-1100-aabbccddeeff"
            defaults.set("true", forKey: DeviceIdHelper.keychainSyncedDefaultsKey)
            defaults.set(realId, forKey: DeviceIdHelper.legacyDefaultsKey)
            var readCalls = 0
            let repaired = DeviceIdHelper.getOrCreateDeviceId(
                defaults: defaults,
                readKeychain: { readCalls += 1; return .found(realId) },
                saveKeychain: { _ in true }
            )
            XCTAssertEqual(repaired, realId)
            XCTAssertEqual(readCalls, 1)
            XCTAssertEqual(defaults.object(forKey: DeviceIdHelper.keychainSyncedDefaultsKey) as? Bool, true)
        }
    }

    func testConcurrentAccessReturnsSingleConsistentIdAndHitsKeychainOnce() throws {
        try withIsolatedDefaults { defaults in
            let stateLock = NSLock()
            var readCalls = 0
            var saveCalls = 0
            var storedKeychainId: String?
            let workerCount = 8
            let group = DispatchGroup()
            let startGate = DispatchSemaphore(value: 0)
            var results = [String](repeating: "", count: workerCount)

            for index in 0..<workerCount {
                DispatchQueue.global(qos: .userInitiated).async(group: group) {
                    startGate.wait()
                    let resolved = DeviceIdHelper.getOrCreateDeviceId(
                        defaults: defaults,
                        readKeychain: {
                            stateLock.lock()
                            defer { stateLock.unlock() }
                            readCalls += 1
                            return storedKeychainId.map { .found($0) } ?? .notFound
                        },
                        saveKeychain: { id in
                            stateLock.lock()
                            defer { stateLock.unlock() }
                            saveCalls += 1
                            storedKeychainId = id
                            return true
                        }
                    )
                    stateLock.lock()
                    results[index] = resolved
                    stateLock.unlock()
                }
            }
            for _ in 0..<workerCount { startGate.signal() }
            XCTAssertEqual(group.wait(timeout: .now() + 5), .success)
            XCTAssertEqual(Set(results).count, 1)
            XCTAssertFalse(results[0].isEmpty)
            XCTAssertEqual(readCalls, 1)
            XCTAssertEqual(saveCalls, 1)
        }
    }
}
