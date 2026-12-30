/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation
import Security

/**
 * Helper class to manage device ID persistence across app installations.
 * Uses iOS Keychain to persist the device ID, paired with a backup-excluded
 * local mirror file so subsequent cold starts skip synchronous Keychain XPC IPC
 * without ever cloning the ID across device backups.
 */
class DeviceIdHelper {
    private static let keychainService = "app.capgo.updater"
    private static let keychainAccount = "deviceId"
    static let legacyDefaultsKey = "appUUID"
    static let mirrorFileName = "CapacitorUpdater.deviceIdMirror"
    private static let maxMirrorBytes = 256

    // Strictly protects cachedMirroredIdsByPath only — never held across UserDefaults, Keychain, or file I/O.
    private static let cacheLock = NSLock()
    private static var cachedMirroredIdsByPath: [String: String] = [:]

    enum KeychainReadResult: Equatable {
        case found(String)
        case notFound
        case interactionNotAllowed
        case error(OSStatus)
    }

    static func defaultMirrorFileURL() -> URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appendingPathComponent(mirrorFileName)
    }

    static func resetCacheForTesting() {
        cacheLock.lock()
        cachedMirroredIdsByPath.removeAll()
        cacheLock.unlock()
    }

    /**
     * Gets or creates a device ID that persists across reinstalls.
     *
     * This method:
     * 1. Returns the backup-excluded local mirror (or process RAM cache) when previously confirmed
     *    persisted in Keychain, skipping synchronous SecItemCopyMatching XPC IPC to securityd on cold start
     * 2. Otherwise checks for an existing ID in Keychain (persists across reinstalls, device-only)
     * 3. On `errSecInteractionNotAllowed` (device locked before sync), falls back to UserDefaults without deleting or overwriting Keychain
     * 4. Falls back to UserDefaults (for migration from older versions)
     * 5. Generates a new UUID if neither exists
     * 6. Stores the ID in Keychain for future use and persists the backup-excluded local mirror on success
     *    (without writing to UserDefaults so iCloud/Finder backups never clone the ID onto another device),
     *    or persists fallback UUID to UserDefaults if Keychain write fails
     *
     * @return Device ID as a lowercase UUID string
     */
    static func getOrCreateDeviceId() -> String {
        return getOrCreateDeviceId(
            defaults: UserDefaults.standard,
            mirrorFile: defaultMirrorFileURL(),
            readKeychain: { readDeviceIdFromKeychain() },
            saveKeychain: { saveDeviceIdToKeychain(deviceId: $0) }
        )
    }

    static func getOrCreateDeviceId(
        defaults: UserDefaults,
        mirrorFile: URL? = nil,
        readKeychain: () -> KeychainReadResult,
        saveKeychain: (String) -> Bool
    ) -> String {
        let mirrorPath = mirrorFile?.standardized.path

        // Fast path: once a device ID is confirmed persisted in Keychain on this device/install,
        // read the process cache or the backup-excluded local mirror file to avoid synchronous
        // SecItemCopyMatching XPC IPC to securityd on every cold start.
        if let mirrorPath, let mirrorFile {
            if let cached = readCachedMirror(forPath: mirrorPath) {
                return cached
            }
            if let mirroredId = readBackupExcludedMirror(from: mirrorFile) {
                writeCachedMirror(mirroredId, forPath: mirrorPath)
                return mirroredId
            }
        }

        let keychainResult = readKeychain()
        switch keychainResult {
        case let .found(keychainDeviceId):
            if let normalizedId = normalizeDeviceId(keychainDeviceId) {
                saveMirrorIfAvailable(normalizedId, to: mirrorFile, path: mirrorPath)
                return normalizedId
            }
        case .interactionNotAllowed:
            // Device is locked / Keychain unavailable: never delete or overwrite the existing Keychain item,
            // and never write the synced mirror so the next unlocked launch still reconciles with Keychain.
            clearMirrorIfPresent(at: mirrorFile, path: mirrorPath)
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

        // Save to Keychain for persistence across reinstalls; write backup-excluded local mirror on success,
        // or fall back to UserDefaults if Keychain write fails.
        if saveKeychain(normalizedId) {
            saveMirrorIfAvailable(normalizedId, to: mirrorFile, path: mirrorPath)
        } else {
            clearMirrorIfPresent(at: mirrorFile, path: mirrorPath)
            defaults.set(normalizedId, forKey: legacyDefaultsKey)
        }

        return normalizedId
    }

    private static func readCachedMirror(forPath path: String) -> String? {
        cacheLock.lock()
        let cached = cachedMirroredIdsByPath[path]
        cacheLock.unlock()
        return cached
    }

    private static func writeCachedMirror(_ deviceId: String, forPath path: String) {
        cacheLock.lock()
        cachedMirroredIdsByPath[path] = deviceId
        cacheLock.unlock()
    }

    private static func removeCachedMirror(forPath path: String) {
        cacheLock.lock()
        cachedMirroredIdsByPath.removeValue(forKey: path)
        cacheLock.unlock()
    }

    private static func normalizeDeviceId(_ raw: String?) -> String? {
        guard let raw else {
            return nil
        }
        let normalized = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return normalized.isEmpty ? nil : normalized
    }

    private static func readBackupExcludedMirror(from file: URL) -> String? {
        var mutableFile = file
        mutableFile.removeAllCachedResourceValues()
        guard let values = try? mutableFile.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey, .isExcludedFromBackupKey]),
              values.isRegularFile == true,
              values.isExcludedFromBackup == true,
              let fileSize = values.fileSize,
              fileSize > 0,
              fileSize <= maxMirrorBytes,
              let data = try? Data(contentsOf: mutableFile),
              data.count <= maxMirrorBytes,
              let raw = String(data: data, encoding: .utf8),
              let normalized = normalizeDeviceId(raw),
              raw == normalized else {
            return nil
        }
        return normalized
    }

    private static func saveMirrorIfAvailable(_ deviceId: String, to file: URL?, path: String?) {
        guard let file, let path else {
            return
        }
        if persistBackupExcludedMirror(deviceId, to: file) {
            writeCachedMirror(deviceId, forPath: path)
        }
    }

    private static func clearMirrorIfPresent(at file: URL?, path: String?) {
        if let path {
            removeCachedMirror(forPath: path)
        }
        if let file {
            try? FileManager.default.removeItem(at: file)
        }
    }

    @discardableResult
    private static func persistBackupExcludedMirror(_ deviceId: String, to file: URL) -> Bool {
        guard let data = deviceId.data(using: .utf8) else {
            return false
        }
        let fileManager = FileManager.default
        let directory = file.deletingLastPathComponent()
        let tempFile = directory.appendingPathComponent(".\(file.lastPathComponent).\(UUID().uuidString).tmp")
        do {
            try fileManager.createDirectory(at: directory, withIntermediateDirectories: true)
            var isDirectory: ObjCBool = false
            if fileManager.fileExists(atPath: file.path, isDirectory: &isDirectory), isDirectory.boolValue {
                return false
            }
            try data.write(to: tempFile, options: .atomic)
            var resourceValues = URLResourceValues()
            resourceValues.isExcludedFromBackup = true
            var mutableTempFile = tempFile
            try mutableTempFile.setResourceValues(resourceValues)
            let tempCheck = try mutableTempFile.resourceValues(forKeys: [.isExcludedFromBackupKey])
            guard tempCheck.isExcludedFromBackup == true else {
                try? fileManager.removeItem(at: tempFile)
                return false
            }
            do {
                if fileManager.fileExists(atPath: file.path) {
                    _ = try fileManager.replaceItemAt(file, withItemAt: tempFile)
                } else {
                    try fileManager.moveItem(at: tempFile, to: file)
                }
            } catch CocoaError.fileWriteFileExists {
                _ = try fileManager.replaceItemAt(file, withItemAt: tempFile)
            }
            var mutableFinalFile = file
            mutableFinalFile.removeAllCachedResourceValues()
            let finalValues = try mutableFinalFile.resourceValues(forKeys: [.isExcludedFromBackupKey])
            if finalValues.isExcludedFromBackup != true {
                try mutableFinalFile.setResourceValues(resourceValues)
                mutableFinalFile.removeAllCachedResourceValues()
                let recheck = try mutableFinalFile.resourceValues(forKeys: [.isExcludedFromBackupKey])
                guard recheck.isExcludedFromBackup == true else {
                    try? fileManager.removeItem(at: file)
                    return false
                }
            }
            return true
        } catch {
            try? fileManager.removeItem(at: tempFile)
            return false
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
