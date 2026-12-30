/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation
import Security

/**
 * Helper class to manage device ID persistence across app installations.
 * Uses iOS Keychain to persist the device ID.
 */
class DeviceIdHelper {
    private static let keychainService = "app.capgo.updater"
    private static let keychainAccount = "deviceId"
    static let legacyDefaultsKey = "appUUID"
    static let keychainSyncedDefaultsKey = "appUUIDKeychainSynced"

    private static let cacheLock = NSLock()
    private static var cachedKeychainSyncedDeviceId: String?

    enum KeychainReadResult: Equatable {
        case found(String)
        case notFound
        case interactionNotAllowed
        case error(OSStatus)
    }

    static func resetCacheForTesting() {
        cacheLock.lock()
        cachedKeychainSyncedDeviceId = nil
        cacheLock.unlock()
    }

    /**
     * Gets or creates a device ID that persists across reinstalls.
     *
     * This method:
     * 1. Returns the UserDefaults mirror immediately when previously confirmed synced with Keychain,
     *    skipping synchronous SecItemCopyMatching XPC IPC to securityd on cold start
     * 2. Otherwise checks for an existing ID in Keychain (persists across reinstalls)
     * 3. On `errSecInteractionNotAllowed` (device locked before sync), falls back to UserDefaults without deleting or overwriting Keychain
     * 4. Falls back to UserDefaults (for migration from older versions)
     * 5. Generates a new UUID if neither exists
     * 6. Stores the ID in Keychain for future use and mirrors it into UserDefaults on success,
     *    or persists fallback UUID to UserDefaults without setting the synced marker if Keychain write fails
     *
     * @return Device ID as a lowercase UUID string
     */
    static func getOrCreateDeviceId() -> String {
        return getOrCreateDeviceId(
            defaults: UserDefaults.standard,
            readKeychain: { readDeviceIdFromKeychain() },
            saveKeychain: { saveDeviceIdToKeychain(deviceId: $0) }
        )
    }

    static func getOrCreateDeviceId(
        defaults: UserDefaults,
        readKeychain: () -> KeychainReadResult,
        saveKeychain: (String) -> Bool
    ) -> String {
        cacheLock.lock()
        defer { cacheLock.unlock() }

        // Fast path: once a device ID is confirmed persisted in Keychain, read the mirror
        // directly from UserDefaults (already cached in process memory) to avoid synchronous
        // SecItemCopyMatching XPC IPC to securityd on every cold start.
        if let mirroredId = readKeychainSyncedMirror(from: defaults) {
            return mirroredId
        }

        let keychainResult = readKeychain()
        switch keychainResult {
        case let .found(keychainDeviceId):
            if let normalizedId = normalizeDeviceId(keychainDeviceId) {
                saveKeychainSyncedMirror(normalizedId, to: defaults)
                return normalizedId
            }
        case .interactionNotAllowed:
            // Device is locked / Keychain unavailable: never delete or overwrite the existing Keychain item,
            // and never mark as Keychain-synced so the next unlocked launch still reconciles with Keychain.
            clearStaleKeychainSyncedFlag(in: defaults)
            if let legacyId = normalizeDeviceId(defaults.string(forKey: legacyDefaultsKey)) {
                return legacyId
            }
            let fallbackId = UUID().uuidString.lowercased()
            defaults.set(fallbackId, forKey: legacyDefaultsKey)
            return fallbackId
        case .notFound, .error:
            break
        }

        // Migration: Check UserDefaults for existing device ID
        let normalizedId = normalizeDeviceId(defaults.string(forKey: legacyDefaultsKey)) ?? UUID().uuidString.lowercased()

        // Save to Keychain for persistence across reinstalls; mirror into UserDefaults on success,
        // or fall back to UserDefaults without setting the synced marker if Keychain write fails.
        if saveKeychain(normalizedId) {
            saveKeychainSyncedMirror(normalizedId, to: defaults)
        } else {
            clearStaleKeychainSyncedFlag(in: defaults)
            defaults.set(normalizedId, forKey: legacyDefaultsKey)
        }

        return normalizedId
    }

    private static func normalizeDeviceId(_ raw: String?) -> String? {
        guard let raw else {
            return nil
        }
        let normalized = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return normalized.isEmpty ? nil : normalized
    }

    private static func readKeychainSyncedMirror(from defaults: UserDefaults) -> String? {
        guard (defaults.object(forKey: keychainSyncedDefaultsKey) as? Bool) == true,
              let mirrored = defaults.string(forKey: legacyDefaultsKey) else {
            return nil
        }
        if let cached = cachedKeychainSyncedDeviceId, cached == mirrored {
            return cached
        }
        guard let normalized = normalizeDeviceId(mirrored), mirrored == normalized else {
            return nil
        }
        cachedKeychainSyncedDeviceId = normalized
        return normalized
    }

    private static func saveKeychainSyncedMirror(_ deviceId: String, to defaults: UserDefaults) {
        if defaults.string(forKey: legacyDefaultsKey) != deviceId {
            defaults.set(deviceId, forKey: legacyDefaultsKey)
        }
        if (defaults.object(forKey: keychainSyncedDefaultsKey) as? Bool) != true {
            defaults.set(true, forKey: keychainSyncedDefaultsKey)
        }
        cachedKeychainSyncedDeviceId = deviceId
    }

    private static func clearStaleKeychainSyncedFlag(in defaults: UserDefaults) {
        if defaults.object(forKey: keychainSyncedDefaultsKey) != nil {
            defaults.removeObject(forKey: keychainSyncedDefaultsKey)
        }
    }

    /**
     * Retrieves the device ID from iOS Keychain, distinguishing not-found from locked/error states.
     */
    private static func readDeviceIdFromKeychain() -> KeychainReadResult {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: keychainAccount,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]

        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)

        switch status {
        case errSecSuccess:
            guard let data = result as? Data,
                  let deviceId = String(data: data, encoding: .utf8),
                  !deviceId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
                return .notFound
            }
            return .found(deviceId)
        case errSecItemNotFound:
            return .notFound
        case errSecInteractionNotAllowed:
            return .interactionNotAllowed
        default:
            return .error(status)
        }
    }

    /**
     * Saves the device ID to iOS Keychain with appropriate accessibility settings.
     *
     * Uses kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly:
     * - Data persists across reinstalls
     * - Data is NOT synced to iCloud
     * - Data is accessible after first device unlock
     * - Data stays on this device only (privacy-friendly)
     *
     * @param deviceId The device ID to save
     * @return true if saved to Keychain, false otherwise
     */
    @discardableResult
    private static func saveDeviceIdToKeychain(deviceId: String) -> Bool {
        guard let data = deviceId.data(using: .utf8) else {
            return false
        }

        // Delete any existing entry first
        let deleteQuery: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: keychainAccount
        ]
        SecItemDelete(deleteQuery as CFDictionary)

        // Add new entry with appropriate accessibility
        let addQuery: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: keychainAccount,
            kSecValueData as String: data,
            // This ensures data persists across reinstalls but stays on device (not synced)
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        ]

        let status = SecItemAdd(addQuery as CFDictionary, nil)

        if status != errSecSuccess {
            // Log error but don't crash - caller persists fallback UUID to UserDefaults
            print("Failed to save device ID to Keychain: \(status)")
            return false
        }
        return true
    }
}
