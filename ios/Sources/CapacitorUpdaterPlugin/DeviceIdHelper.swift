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

    enum KeychainReadResult: Equatable {
        case found(String)
        case notFound
        case interactionNotAllowed
        case error(OSStatus)
    }

    /**
     * Gets or creates a device ID that persists across reinstalls.
     *
     * This method:
     * 1. First checks for an existing ID in Keychain (persists across reinstalls)
     * 2. On `errSecInteractionNotAllowed` (device locked), falls back to UserDefaults without deleting or overwriting Keychain
     * 3. Falls back to UserDefaults (for migration from older versions)
     * 4. Generates a new UUID if neither exists
     * 5. Stores the ID in Keychain for future use, or persists fallback UUID to UserDefaults if Keychain write fails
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
        let keychainResult = readKeychain()
        switch keychainResult {
        case let .found(keychainDeviceId):
            return keychainDeviceId.lowercased()
        case .interactionNotAllowed:
            // Device is locked / Keychain unavailable: never delete or overwrite the existing Keychain item.
            if let legacyId = defaults.string(forKey: legacyDefaultsKey),
               !legacyId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                return legacyId.lowercased()
            }
            let fallbackId = UUID().uuidString.lowercased()
            defaults.set(fallbackId, forKey: legacyDefaultsKey)
            return fallbackId
        case .notFound, .error:
            break
        }

        // Migration: Check UserDefaults for existing device ID
        let existingId = defaults.string(forKey: legacyDefaultsKey)
        let rawDeviceId: String
        if let existingId, !existingId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            rawDeviceId = existingId
        } else {
            // Generate new device ID if none exists
            rawDeviceId = UUID().uuidString
        }

        // Ensure lowercase for consistency
        let normalizedId = rawDeviceId.lowercased()

        // Save to Keychain for persistence across reinstalls; fall back to UserDefaults if Keychain write fails
        if !saveKeychain(normalizedId) {
            defaults.set(normalizedId, forKey: legacyDefaultsKey)
        }

        return normalizedId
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
