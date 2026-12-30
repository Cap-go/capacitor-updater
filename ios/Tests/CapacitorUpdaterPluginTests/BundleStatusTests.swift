import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class BundleStatusTests: XCTestCase {
    private func makeLocalizedBundle(strings: [String: String]) throws -> (URL, Bundle) {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("BundleStatusTests-\(UUID().uuidString).bundle")
        let lproj = dir.appendingPathComponent("en.lproj")
        try FileManager.default.createDirectory(at: lproj, withIntermediateDirectories: true)
        let plistData = try PropertyListSerialization.data(
            fromPropertyList: strings,
            format: .xml,
            options: 0
        )
        try plistData.write(to: lproj.appendingPathComponent("Localizable.strings"))
        let bundle = try XCTUnwrap(Bundle(url: dir))
        return (dir, bundle)
    }

    func testFromStoredValueMatchesAllCanonicalValues() {
        let expected: [(String, BundleStatus)] = [
            ("success", .SUCCESS),
            ("error", .ERROR),
            ("pending", .PENDING),
            ("deleted", .DELETED),
            ("deleting", .DELETING),
            ("downloading", .DOWNLOADING)
        ]
        for (raw, status) in expected {
            XCTAssertEqual(BundleStatus(storedValue: raw), status)
            XCTAssertEqual(BundleStatus.fromStoredValue(raw), status)
        }
    }

    func testFromStoredValueHandlesMixedCaseAndWhitespace() {
        XCTAssertEqual(BundleStatus(storedValue: "SUCCESS"), .SUCCESS)
        XCTAssertEqual(BundleStatus(storedValue: "  Pending \n\t"), .PENDING)
        XCTAssertEqual(BundleStatus(storedValue: "\tDeLeTiNg "), .DELETING)
        XCTAssertEqual(BundleStatus(storedValue: " DOWNLOADING\r\n"), .DOWNLOADING)
    }

    func testFromStoredValueRejectsUnknownStrings() {
        for invalid in ["", "   ", "\n\t", "unknown", "success!", "pending_extra"] {
            XCTAssertNil(BundleStatus(storedValue: invalid), "Expected nil for \(invalid)")
        }
    }

    func testFromStoredValueFallsBackToLegacyLocalizedStrings() throws {
        let (bundleURL, bundle) = try makeLocalizedBundle(strings: [
            "success": "succes_legacy",
            "pending": "en_attente_legacy",
            "error": "success"
        ])
        defer { try? FileManager.default.removeItem(at: bundleURL) }

        XCTAssertEqual(BundleStatus.fromStoredValue("succes_legacy", bundle: bundle), .SUCCESS)
        XCTAssertEqual(BundleStatus.fromStoredValue("  en_attente_legacy\n", bundle: bundle), .PENDING)
        // Canonical stored English keys always take precedence over localization collisions.
        XCTAssertEqual(BundleStatus.fromStoredValue("success", bundle: bundle), .SUCCESS)
        XCTAssertNil(BundleStatus.fromStoredValue("unrecognized_legacy", bundle: bundle))
    }

    func testBundleInfoDecodesCanonicalMixedCaseAndLegacyObjectStatuses() throws {
        let decoder = JSONDecoder()
        let cases: [(String, String)] = [
            ("\"success\"", "success"),
            ("\"  ERROR \"", "error"),
            ("\"Downloading\"", "downloading"),
            ("{\"PENDING\":{}}", "pending")
        ]
        for (statusJSON, expectedStatus) in cases {
            let payload = """
            {"downloaded":"2026-01-01T00:00:00.000Z","id":"b1","version":"1.2.3","checksum":"abc","status":\(statusJSON)}
            """
            let info = try decoder.decode(BundleInfo.self, from: Data(payload.utf8))
            XCTAssertEqual(info.getStatus(), expectedStatus)
        }
    }
}
