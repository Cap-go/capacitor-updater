/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation

protocol ObjectSavable {
    func setObj<Object>(_ object: Object, forKey: String) throws where Object: Encodable
    func getObj<Object>(forKey: String, castTo type: Object.Type) throws -> Object where Object: Decodable
}

enum ObjectSavableError: String, LocalizedError {
    case unableToEncode = "Unable to encode object into data"
    case noValue = "No data object found for the given key"
    case unableToDecode = "Unable to decode object into given type"
    case checksum = "Checksum failed"

    var errorDescription: String? {
        rawValue
    }
}

extension UserDefaults: ObjectSavable {
    func setObj<Object>(_ object: Object, forKey: String) throws where Object: Encodable {
        let encoder: JSONEncoder = JSONEncoder()
        do {
            let data: Data = try encoder.encode(object)
            set(data, forKey: forKey)
        } catch {
            throw ObjectSavableError.unableToEncode
        }
    }

    func getObj<Object>(forKey: String, castTo type: Object.Type) throws -> Object where Object: Decodable {
        try getObj(forKey: forKey, castTo: type, decoder: JSONDecoder())
    }

    func getObj<Object>(forKey: String, castTo type: Object.Type, decoder: JSONDecoder) throws -> Object where Object: Decodable {
        guard let data: Data = data(forKey: forKey) else { throw ObjectSavableError.noValue }
        return try decodeObj(from: data, castTo: type, decoder: decoder)
    }

    func decodeObj<Object>(from data: Data, castTo type: Object.Type, decoder: JSONDecoder) throws -> Object where Object: Decodable {
        do {
            let object: Object = try decoder.decode(type, from: data)
            return object
        } catch {
            throw ObjectSavableError.unableToDecode
        }
    }
}

/// Lock-protected, bounded cache of decoded `BundleInfo` entries validated against raw `UserDefaults` bytes.
///
/// Every lookup compares the cached `Data` against the current `UserDefaults.data(forKey:)` value, so direct
/// external writes or removals remain 100% coherent without notification lag while avoiding per-lookup
/// `JSONDecoder` allocation and JSON parsing.
final class BundleInfoCache {
    static let defaultCapacity = 128

    private struct Entry {
        let raw: Data
        let info: BundleInfo
    }

    private let lock = NSLock()
    private let capacity: Int
    private var entries: [String: Entry] = [:]
    // JSONDecoder and JSONEncoder are not thread-safe across concurrent calls; only accessed under `lock`.
    private let decoder = JSONDecoder()
    private let encoder = JSONEncoder()

    init(capacity: Int = BundleInfoCache.defaultCapacity) {
        self.capacity = max(1, capacity)
    }

    deinit {
        // Explicit deinit for SwiftLint required_deinit compliance.
    }

    var cachedCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return entries.count
    }

    func get(id: String, key: String, defaults: UserDefaults = .standard) throws -> BundleInfo {
        guard let rawData = defaults.data(forKey: key) else {
            lock.lock()
            entries.removeValue(forKey: id)
            lock.unlock()
            throw ObjectSavableError.noValue
        }

        return try decode(id: id, raw: rawData)
    }

    /// Decodes `raw` from a prefs snapshot, reusing a cache hit when the stored bytes are unchanged.
    func decode(id: String, raw rawData: Data) throws -> BundleInfo {
        lock.lock()
        defer { lock.unlock() }

        if let cached = entries[id], cached.raw == rawData {
            return cached.info
        }

        do {
            let decoded = try decoder.decode(BundleInfo.self, from: rawData)
            storeLocked(id: id, raw: rawData, info: decoded)
            return decoded
        } catch {
            entries.removeValue(forKey: id)
            throw ObjectSavableError.unableToDecode
        }
    }

    func save(id: String, key: String, bundle: BundleInfo, defaults: UserDefaults = .standard) throws {
        let data: Data
        lock.lock()
        do {
            data = try encoder.encode(bundle)
        } catch {
            lock.unlock()
            throw ObjectSavableError.unableToEncode
        }
        lock.unlock()

        // Never hold `lock` across defaults.set: it synchronously delivers KVO and
        // UserDefaults.didChangeNotification callbacks on the calling thread.
        defaults.set(data, forKey: key)

        lock.lock()
        storeLocked(id: id, raw: data, info: bundle)
        lock.unlock()
    }

    func remove(id: String, key: String, defaults: UserDefaults = .standard) {
        defaults.removeObject(forKey: key)
        lock.lock()
        entries.removeValue(forKey: id)
        lock.unlock()
    }

    private func storeLocked(id: String, raw: Data, info: BundleInfo) {
        if entries[id] == nil && entries.count >= capacity, let victim = entries.keys.first {
            entries.removeValue(forKey: victim)
        }
        entries[id] = Entry(raw: raw, info: info)
    }
}
