import XCTest
@testable import CapacitorUpdaterPlugin

final class ManifestChecksumTests: XCTestCase {
    func testUpdateResponseKeys() throws {
        let data = Data(#"{"session_key":"session","manifest_checksum":"global","checksum":"zip"}"#.utf8)
        let response = try JSONDecoder().decode(AppVersionDec.self, from: data)
        XCTAssertEqual(response.sessionKey, "session")
        XCTAssertEqual(response.manifestChecksum, "global")
        XCTAssertEqual(response.checksum, "zip")
        let legacy = try JSONDecoder().decode(AppVersionDec.self, from: Data("{}".utf8))
        XCTAssertNil(legacy.manifestChecksum)
    }

    func testCliVectorsAndLegacyPolicy() throws {
        let updater = CapgoUpdater()
        let entries = [
            ManifestEntry(file_name: "index.html", file_hash: "def", download_url: nil),
            ManifestEntry(file_name: "é/a.js", file_hash: "abc", download_url: nil)
        ]
        let digest = "14e626e3afa798346fbdb0d303f51e301e1a2ad167fda6be3bbcdbd5998962e1"
        try updater.verifyManifest(entries, version: "1.2.3", checksum: nil)
        try updater.verifyManifest(entries, version: "1.2.3", checksum: NSNull())
        updater.requireManifestChecksum = true
        try updater.verifyManifest(nil, version: "1.2.3", checksum: NSNull())
        XCTAssertThrowsError(try updater.verifyManifest(entries, version: "1.2.3", checksum: NSNull()))
        try updater.verifyManifest(nil, version: "1.2.3", checksum: nil)
        XCTAssertThrowsError(try updater.verifyManifest(entries, version: "1.2.3", checksum: nil))
        try updater.verifyManifest(entries, version: "1.2.3", checksum: digest)
        XCTAssertThrowsError(try updater.verifyManifest(entries, version: "1.2.4", checksum: digest))
        XCTAssertThrowsError(try updater.verifyManifest([entries[0]], version: "1.2.3", checksum: digest))
        updater.publicKey = """
        -----BEGIN RSA PUBLIC KEY-----
        MIIBCgKCAQEApeIksvLiCHRlEOxfkQ1HQ9ooU9Mr7rpMs2sRWtGoeMCwSL5NUjbo
        NXsIgHRGTfUlq0QDXdejLX6Qr1c84x4T86+uijoqHMRShFxap/WVcVLNrMWgAoQP
        k/g30q58EGY4v5dfQ4pVfMMJtKt0LUoWKjGUtXQ5gUgT0RwwfiB65e7+sdaQFdk9
        70GDNvzbqt8MdgGycLuE2+Qn3MO3EV5fN3ZR8dM21ED2P+5emWRzVLi0l41PORZc
        8FAX4SZEHmD5+zaH+VaboF6fTy0LD8msNpAXBu7Z2a6RSitHL+8ByanhKbe+Ud+b
        Tbx9SLxO3S63C1DM74PRjavG87qUnNz+pQIDAQAB
        -----END RSA PUBLIC KEY-----
        """
        XCTAssertThrowsError(try updater.verifyManifest(entries, version: "1.2.3", checksum: digest))
        #if CAPGO_UPDATER_ENCRYPTION
        let signed = [
            "lLeXuzKbC4Gz+YKnt2ocUz4JZ7Y8IG6VsAdqkHWe6s8rTsfVohH9xQTQ4GJZKr+T3n884ri1NiRXydil",
            "845m/VQ0s5dq+F4FCpRlBj4H0I7/XUr3An39geUhDFMk/7gnJAMqqDRXcoY+MGtUdDLMsmuDCvRG9aq+",
            "e1j2Yxn0TpW0qH4JZAJJ/vWMMTFQJ+m5CafAilJPerjz9oOSaDyoqFZ00N7iATd3xm2UL3vWaunlvmAX",
            "pj6WNCtURz1Dej2G/FWFxcO53PjYMd78tJAMXS1l8ypQ8rNWisVjaCJ9wMs2iNEvVWXSpbH/bX7IejzK",
            "OHPv2M+PnxYDrLjefSoawA=="
        ].joined()
        try updater.verifyManifest(entries, version: "1.2.3", checksum: signed)
        XCTAssertThrowsError(try updater.verifyManifest(entries, version: "1.2.4", checksum: signed))
        #endif
    }
}
