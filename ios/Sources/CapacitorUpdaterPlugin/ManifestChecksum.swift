import Foundation

enum ManifestChecksumError: Error {
    case invalid
}

extension CapgoUpdater {
    func verifyManifest(_ entries: [ManifestEntry]?, version: String?, checksum: Any?) throws {
        if (checksum == nil || checksum is NSNull) && (!requireManifestChecksum || entries?.isEmpty != false) {
            return
        }
        guard let expected = checksum as? String, let entries, !entries.isEmpty, let version else {
            throw ManifestChecksumError.invalid
        }
        func digest(_ value: String) -> String {
            CryptoCipher.sha256Hex(Data(value.utf8))
        }
        // Fixed-width UTF-8 digests preserve path/hash pairs and duplicates across database reordering.
        let leaves = try entries.map { entry -> String in
            guard let path = entry.file_name, let hash = entry.file_hash else {
                throw ManifestChecksumError.invalid
            }
            return digest(path) + digest(hash)
        }
        let message = "capgo-manifest-v1\n" + digest(version) + leaves.sorted().joined()
        if publicKey.isEmpty {
            guard digest(message) == expected else {
                throw ManifestChecksumError.invalid
            }
            return
        }
        #if CAPGO_UPDATER_ENCRYPTION
        guard let key = RSAPublicKey.load(rsaPublicKey: publicKey),
              let signature = Data(base64Encoded: expected),
              key.verifiesManifest(Data(message.utf8), signature: signature) else {
            throw ManifestChecksumError.invalid
        }
        #else
        throw ManifestChecksumError.invalid
        #endif
    }
}
