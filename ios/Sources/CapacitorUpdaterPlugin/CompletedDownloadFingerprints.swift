struct ManifestFingerprintEntry: Equatable {
    let targetPath: String
    let fileHash: String
}

/// How a bundle completed by an in-process download was delivered, so reuse can require the same delivery.
enum CompletedDownloadFingerprint: Equatable {
    case zip
    case manifest([ManifestFingerprintEntry])
}

/// Access under the plugin's downloadLock. Bulk storage scans run outside it.
struct CompletedDownloadFingerprints {
    struct Candidate {
        let id: String
        let generation: UInt64
    }

    private static let threshold = 16
    private var records: [String: (fingerprint: CompletedDownloadFingerprint, generation: UInt64)] = [:]
    private var generation: UInt64 = 0
    private var manifestCount = 0
    private var skipsRemaining = 0
    private var deferredGeneration: UInt64?

    subscript(id: String) -> CompletedDownloadFingerprint? {
        records[id]?.fingerprint
    }

    var ids: Set<String> { Set(records.keys) }

    mutating func removeValue(forKey id: String) {
        if case .manifest? = records.removeValue(forKey: id)?.fingerprint {
            manifestCount -= 1
        }
        if records.count <= Self.threshold {
            skipsRemaining = 0
        }
    }

    mutating func record(id: String, fingerprint: CompletedDownloadFingerprint) -> [Candidate] {
        generation &+= 1
        let previous = records.updateValue((fingerprint, generation), forKey: id)
        if case .manifest? = previous?.fingerprint {
            manifestCount -= 1
        }
        if case .manifest = fingerprint {
            manifestCount += 1
        }
        guard records.count > Self.threshold else { return [] }

        // ZIP markers cannot authorize reuse (ZIPs require a checksum match). Sweep on crossing
        // the threshold and every 16 completions thereafter, even for repeated IDs. Keep eager
        // cleanup whenever a potentially large, reuse-authorizing manifest is present.
        if manifestCount == 0 && skipsRemaining > 0 {
            skipsRemaining -= 1
            deferredGeneration = generation
            return []
        }
        deferredGeneration = nil
        skipsRemaining = Self.threshold - 1
        return records.compactMap { key, record in
            key == id ? nil : Candidate(id: key, generation: record.generation)
        }
    }

    // A ZIP marker can veto legacy manifest reuse, even if a queued copy replaces
    // the lookup result. Recheck only the row that can supply this fallback. The
    // most recent completion was exempt from the deferred sweep.
    func needsStorageCheckBeforeManifest(id: String) -> Bool {
        guard let deferredGeneration, let record = records[id] else { return false }
        return record.generation < deferredGeneration && record.fingerprint == .zip
    }

    mutating func removeIfUnchanged(_ candidate: Candidate) {
        // A storage miss may predate another completion for the same ID, even with identical content.
        if records[candidate.id]?.generation == candidate.generation {
            removeValue(forKey: candidate.id)
        }
    }
}
