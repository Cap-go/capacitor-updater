import Foundation

struct PendingDeleteStore {
    // All updater instances share the same defaults key. Never acquire a bundle lock here.
    private static let lock = NSRecursiveLock()
    private static let key = "pendingDeleteIds"
    let defaults: UserDefaults

    func ids() -> Set<String> {
        let raw = defaults.string(forKey: Self.key) ?? ""
        return Set(raw.split(separator: ",").map(String.init))
    }

    func insert(_ id: String) {
        guard !id.isEmpty else { return }
        update { $0.insert(id).inserted }
    }

    func remove(_ id: String) {
        remove(id, synchronize: true)
    }

    // Bulk deletion flushes once after the loop. Each mutation still holds the shared lock.
    func remove(_ id: String, synchronize: Bool) {
        guard !id.isEmpty else { return }
        update(synchronize: synchronize) { $0.remove(id) != nil }
    }

    private func update(synchronize: Bool = true, _ change: (inout Set<String>) -> Bool) {
        Self.lock.lock()
        defer { Self.lock.unlock() }
        var pending = ids()
        guard change(&pending) else { return }
        if pending.isEmpty {
            defaults.removeObject(forKey: Self.key)
        } else {
            defaults.set(pending.sorted().joined(separator: ","), forKey: Self.key)
        }
        if synchronize {
            defaults.synchronize()
        }
    }
}
