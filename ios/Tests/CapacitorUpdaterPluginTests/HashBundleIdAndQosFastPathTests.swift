import Capacitor
import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

private final class AppStoreQoSInterceptingPlugin: CapacitorUpdaterPlugin {
    private(set) var capturedWorkCount = 0

    override func runAppStoreLookupWork(_ work: @escaping () -> Void) {
        capturedWorkCount += 1
    }
}

final class HashBundleIdAndQosFastPathTests: XCTestCase {
    private var savedServerPath: Any?
    private let serverPathKey = CapgoUpdater().CAP_SERVER_PATH

    override func setUp() {
        super.setUp()
        savedServerPath = UserDefaults.standard.object(forKey: serverPathKey)
        let silentLogger = Logger(
            withTag: "HashBundleIdAndQosFastPathTests",
            options: Logger.Options(level: .silent)
        )
        CryptoCipher.setLogger(silentLogger)
    }

    override func tearDown() {
        if let savedServerPath {
            UserDefaults.standard.set(savedServerPath, forKey: serverPathKey)
        } else {
            UserDefaults.standard.removeObject(forKey: serverPathKey)
        }
        CryptoCipher.setLogger(Logger.quietForTests())
        super.tearDown()
    }

    // Reference base implementations for exact parity assertions.
    private static func referenceIsSafeCacheHash(_ hash: String) -> Bool {
        let count = hash.count
        guard count == 64 || count == 8 else {
            return false
        }
        return hash.unicodeScalars.allSatisfy { scalar in
            (0x30...0x39).contains(scalar.value) ||
                (0x41...0x46).contains(scalar.value) ||
                (0x61...0x66).contains(scalar.value)
        }
    }

    private static func referenceExtractBundleId(_ bundlePath: String) -> String {
        if bundlePath.isEmpty {
            return BundleInfo.ID_BUILTIN
        }
        // Match production: split on the last UTF-8 `/` so a combining mark after `/` stays in the id.
        let utf8 = bundlePath.utf8
        if let lastSlash = utf8.lastIndex(of: 0x2F) {
            return String(bundlePath[utf8.index(after: lastSlash)...])
        }
        return bundlePath
    }

    private static func makeBridgedNSString(_ value: String) -> String {
        let utf16 = Array(value.utf16)
        return NSString(characters: utf16, length: utf16.count) as String
    }

    private func assertHashParity(_ samples: [String]) {
        for sample in samples {
            let expected = Self.referenceIsSafeCacheHash(sample)
            XCTAssertEqual(
                CapgoUpdater.isSafeCacheHash(sample),
                expected,
                "Mismatch for native sample: \(sample.debugDescription)"
            )
            let bridged = Self.makeBridgedNSString(sample)
            XCTAssertEqual(
                CapgoUpdater.isSafeCacheHash(bridged),
                expected,
                "Mismatch for bridged sample: \(sample.debugDescription)"
            )
        }
    }

    func testIsSafeCacheHashValidAndLengthMatrix() {
        let validLower64 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        let validUpper64 = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"
        let validMixed64 = "0123456789abcdef0123456789ABCDEF9876543210fedcba9876543210FEDCBA"
        let validLower8 = "0123abcd"
        let validUpper8 = "4567EFAB"
        let validMixed8 = "09aAfF5c"

        let samples: [String] = [
            "",
            "a",
            "0123456",
            "012345678",
            String(repeating: "a", count: 63),
            String(repeating: "a", count: 65),
            String(repeating: "f", count: 128),
            validLower64,
            validUpper64,
            validMixed64,
            validLower8,
            validUpper8,
            validMixed8,
            String(repeating: "a", count: 7) + "a\u{0301}",
            String(repeating: "a", count: 63) + "a\u{0301}",
            String(repeating: "a", count: 6) + "é",
            String(repeating: "a", count: 62) + "é",
            String(repeating: "a", count: 60) + "🔥",
            String(repeating: "é", count: 32),
            String(repeating: "٠", count: 64),
            String(repeating: "a", count: 63) + "٠",
            String(repeating: "a", count: 63) + "Ａ",
            String(repeating: "a", count: 7) + "٠",
            "../12345",
            "1234/678",
            "1234 678",
            "1234567\n",
            String(repeating: "a", count: 63) + "\n",
            String(repeating: "a", count: 63) + "\0"
        ]

        assertHashParity(samples)
        XCTAssertTrue(CapgoUpdater.isSafeCacheHash(validLower64))
        XCTAssertTrue(CapgoUpdater.isSafeCacheHash(validUpper64))
        XCTAssertTrue(CapgoUpdater.isSafeCacheHash(validMixed64))
        XCTAssertTrue(CapgoUpdater.isSafeCacheHash(validLower8))
        XCTAssertTrue(CapgoUpdater.isSafeCacheHash(validUpper8))
        XCTAssertTrue(CapgoUpdater.isSafeCacheHash(validMixed8))
    }

    func testIsSafeCacheHashBoundaryAndPositionParity() {
        var samples: [String] = []
        let boundaryChars: [Character] = [
            "\0", "/", ":", "@", "G", "`", "g", "z", "Z", " ", "\t", "\r", "\n", "\u{7F}"
        ]
        for char in boundaryChars {
            samples.append(String(char) + String(repeating: "a", count: 7))
            samples.append("aaa" + String(char) + "aaaa")
            samples.append(String(repeating: "a", count: 7) + String(char))
            samples.append(String(char) + String(repeating: "a", count: 63))
            samples.append(String(repeating: "a", count: 31) + String(char) + String(repeating: "b", count: 32))
            samples.append(String(repeating: "a", count: 63) + String(char))
        }

        for badChar in ["/", ":", "@", "G", "`", "g"] {
            for pos in 0..<64 {
                let prefix = String(repeating: "f", count: pos)
                let suffix = String(repeating: "0", count: 63 - pos)
                samples.append(prefix + badChar + suffix)
            }
            for pos in 0..<8 {
                let prefix = String(repeating: "A", count: pos)
                let suffix = String(repeating: "9", count: 7 - pos)
                samples.append(prefix + badChar + suffix)
            }
        }

        for byte in UInt8(0)...UInt8(127) {
            let scalar = String(UnicodeScalar(byte))
            samples.append(String(repeating: "a", count: 7) + scalar)
            samples.append(String(repeating: "a", count: 63) + scalar)
        }

        assertHashParity(samples)
    }

    private func assertBundleIdParity(_ samples: [String], updater: CapgoUpdater) {
        for sample in samples {
            XCTAssertEqual(
                CapgoUpdater.extractBundleId(fromPath: sample),
                Self.referenceExtractBundleId(sample),
                "Mismatch for native path: \(sample.debugDescription)"
            )
            let bridged = Self.makeBridgedNSString(sample)
            XCTAssertEqual(
                CapgoUpdater.extractBundleId(fromPath: bridged),
                Self.referenceExtractBundleId(bridged),
                "Mismatch for bridged path: \(sample.debugDescription)"
            )
            UserDefaults.standard.set(sample, forKey: updater.CAP_SERVER_PATH)
            let stored = UserDefaults.standard.string(forKey: updater.CAP_SERVER_PATH) ?? ""
            XCTAssertEqual(
                updater.getCurrentBundleId(),
                Self.referenceExtractBundleId(stored),
                "Mismatch via UserDefaults for path: \(sample.debugDescription)"
            )
        }
    }

    func testGetCurrentBundleIdParityMatrix() {
        let updater = CapgoUpdater()
        UserDefaults.standard.removeObject(forKey: updater.CAP_SERVER_PATH)
        XCTAssertEqual(updater.getCurrentBundleId(), BundleInfo.ID_BUILTIN)

        let deepPrefix = "/var/mobile/Containers/Data/Application/12345678-1234-1234-1234-1234567890AB"
            + "/Library/NoCloud/ionic_built_snapshots/"
        let pathSamples: [String] = [
            "", "builtin", "public", "a",
            "single-bundle-id-longer-than-fifteen-bytes",
            "/", "//", "///", "a/", "/a", "/a/",
            "versions/abc123", "versions/abc123/", "versions/abc123//",
            "///a//b///c",
            deepPrefix + "aB3dE6gH9j",
            deepPrefix + "very-long-bundle-identifier-0123456789abcdef",
            " ", " / ", "versions/ bundle with spaces ",
            "versions/日本語-🔥", "日本語/ascii-id", "versions/café",
            "/\u{0301}", "a/\u{0301}b",
            "x\u{0600}/ab", "\u{0600}/ab", "x\u{0600}/", "a/x\u{0600}/ab",
            "versions/id\0with\0nul"
        ]
        assertBundleIdParity(pathSamples, updater: updater)
    }

    func testExtractBundleIdExplicitExpectedValues() {
        let cases: [(String, String)] = [
            ("", BundleInfo.ID_BUILTIN),
            ("versions/abc123/", ""),
            ("a/\u{0301}b", "\u{0301}b"),
            ("x\u{0600}/ab", "ab"),
            ("/a", "a"),
            ("builtin", "builtin")
        ]
        for (path, expected) in cases {
            XCTAssertEqual(
                CapgoUpdater.extractBundleId(fromPath: path),
                expected,
                "Mismatch for path: \(path.debugDescription)"
            )
        }
    }

    func testGetCurrentBundleIdGeneratedPathShapes() {
        for segments in 1...6 {
            for idLen in [0, 1, 8, 15, 16, 32, 64] {
                let tail = String(repeating: "x", count: idLen)
                let path = (0..<segments).map { "seg\($0)" }.joined(separator: "/") + "/" + tail
                XCTAssertEqual(
                    CapgoUpdater.extractBundleId(fromPath: path),
                    Self.referenceExtractBundleId(path),
                    "Mismatch for generated path: \(path)"
                )
            }
        }
    }

    func testRunAppStoreLookupWorkUsesUserInitiatedQoS() {
        let basePlugin = CapacitorUpdaterPlugin()
        let executed = expectation(description: "runAppStoreLookupWork executed")
        var observedQoS: qos_class_t = QOS_CLASS_UNSPECIFIED

        basePlugin.runAppStoreLookupWork {
            observedQoS = qos_class_self()
            executed.fulfill()
        }

        wait(for: [executed], timeout: 5.0)
        XCTAssertGreaterThanOrEqual(observedQoS.rawValue, QOS_CLASS_USER_INITIATED.rawValue)
        XCTAssertNotEqual(observedQoS, QOS_CLASS_BACKGROUND)
    }

    func testAppStoreEntryPointsRouteThroughRunAppStoreLookupWork() throws {
        let plugin = AppStoreQoSInterceptingPlugin()
        let updater = CapgoUpdater()
        updater.appId = "com.example.app"
        plugin.implementation = updater

        plugin.openAppStoreFromNativeUpdatePrompt()
        XCTAssertEqual(plugin.capturedWorkCount, 1)

        let infoCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "app-update-info-qos",
            options: ["country": "US"],
            success: { _, _ in },
            error: { _ in }
        ))
        plugin.getAppUpdateInfo(infoCall)
        XCTAssertEqual(plugin.capturedWorkCount, 2)

        let openCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "open-app-store-qos",
            options: [:],
            success: { _, _ in },
            error: { _ in }
        ))
        plugin.openAppStore(openCall)
        XCTAssertEqual(plugin.capturedWorkCount, 3)
    }
}
