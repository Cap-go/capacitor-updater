import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class NativeContractTests: XCTestCase {
    private static let contract: [String: Any] = {
        do {
            let data = try Data(contentsOf: contractFileURL())
            let value = try JSONSerialization.jsonObject(with: data)
            guard let contract = value as? [String: Any] else {
                throw ContractError.invalidRoot
            }
            return contract
        } catch {
            XCTFail("Unable to load native contract fixture: \(error)")
            return [:]
        }
    }()

    private enum ContractError: Error {
        case missingFixture
        case invalidRoot
        case invalidCases(String)
        case invalidCase(String)
    }

    private static func contractFileURL() throws -> URL {
        let fileManager = FileManager.default
        let roots = [
            URL(fileURLWithPath: fileManager.currentDirectoryPath),
            URL(fileURLWithPath: #filePath)
        ]

        for root in roots {
            var current = root
            while current.path != "/" {
                let candidate = current
                    .appendingPathComponent("native-contract-tests")
                    .appendingPathComponent("core.json")
                if fileManager.fileExists(atPath: candidate.path) {
                    return candidate
                }
                current.deleteLastPathComponent()
            }
        }
        throw ContractError.missingFixture
    }

    private func contractCases(_ key: String) throws -> [[String: Any]] {
        guard let cases = Self.contract[key] as? [[String: Any]] else {
            throw ContractError.invalidCases(key)
        }
        return cases
    }

    private func dictionary(_ source: [String: Any], _ key: String, id: String) throws -> [String: Any] {
        guard let value = source[key] as? [String: Any] else {
            throw ContractError.invalidCase("\(id).\(key)")
        }
        return value
    }

    private func int(_ source: [String: Any], _ key: String, id: String) throws -> Int {
        guard let value = source[key] as? NSNumber else {
            throw ContractError.invalidCase("\(id).\(key)")
        }
        return value.intValue
    }

    private func bool(_ source: [String: Any], _ key: String, id: String) throws -> Bool {
        guard let value = source[key] as? Bool else {
            throw ContractError.invalidCase("\(id).\(key)")
        }
        return value
    }

    private func string(_ source: [String: Any], _ key: String, id: String) throws -> String {
        guard let value = source[key] as? String else {
            throw ContractError.invalidCase("\(id).\(key)")
        }
        return value
    }

    private func optionalString(_ source: [String: Any], _ key: String, id: String) throws -> String? {
        guard let value = source[key], !(value is NSNull) else {
            return nil
        }
        guard let stringValue = value as? String else {
            throw ContractError.invalidCase("\(id).\(key) expected String or null")
        }
        return stringValue
    }

    func testPeriodCheckDelayMatchesNativeContract() throws {
        for testCase in try contractCases("periodCheckDelay") {
            let id = try string(testCase, "id", id: "periodCheckDelay")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)

            XCTAssertEqual(
                CapacitorUpdaterPlugin.normalizedPeriodCheckDelaySeconds(try int(input, "seconds", id: id)),
                try int(expect, "normalizedSeconds", id: id),
                id
            )
        }
    }

    func testAutoUpdateModeMatchesNativeContract() throws {
        for testCase in try contractCases("autoUpdateMode") {
            let id = try string(testCase, "id", id: "autoUpdateMode")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)
            let normalizedMode = CapacitorUpdaterPlugin.normalizedAutoUpdateMode(try string(input, "mode", id: id))

            XCTAssertEqual(normalizedMode, try string(expect, "mode", id: id), id)
            XCTAssertEqual(CapacitorUpdaterPlugin.isAutoUpdateModeEnabled(normalizedMode), try bool(expect, "enabled", id: id), id)
            XCTAssertEqual(
                CapacitorUpdaterPlugin.directUpdateModeForAutoUpdateMode(normalizedMode),
                try string(expect, "directUpdateMode", id: id),
                id
            )
            XCTAssertEqual(
                CapacitorUpdaterPlugin.shouldAutoUpdateModeSetNextBundle(normalizedMode),
                try bool(expect, "setNextBundle", id: id),
                id
            )
        }
    }

    func testOnLaunchDirectUpdateConsumptionMatchesNativeContract() throws {
        for testCase in try contractCases("onLaunchDirectUpdateConsumption") {
            let id = try string(testCase, "id", id: "onLaunchDirectUpdateConsumption")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)

            XCTAssertEqual(
                CapacitorUpdaterPlugin.shouldConsumeOnLaunchDirectUpdate(
                    directUpdateMode: try string(input, "mode", id: id),
                    plannedDirectUpdate: try bool(input, "plannedDirectUpdate", id: id)
                ),
                try bool(expect, "consume", id: id),
                id
            )
        }
    }

    func testUpdateResponseKindMatchesNativeContract() throws {
        for testCase in try contractCases("updateResponseKind") {
            let id = try string(testCase, "id", id: "updateResponseKind")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)

            XCTAssertEqual(
                CapacitorUpdaterPlugin.normalizedUpdateResponseKind(kind: try optionalString(input, "kind", id: id)),
                try string(expect, "kind", id: id),
                id
            )
        }
    }

    /// A silent updater whose pending stats stay out of the real capgo_pending_stats.json.
    private func makeUpdater() -> CapgoUpdater {
        let updater = CapgoUpdater()
        let statsDirectory = FileManager.default.temporaryDirectory
            .appendingPathComponent("NativeContractTests-\(UUID().uuidString)", isDirectory: true)
        updater.pendingStatsDirectoryOverride = statsDirectory
        addTeardownBlock {
            try? FileManager.default.removeItem(at: statsDirectory)
        }
        updater.setLogger(Logger(withTag: "NativeContractTests", options: Logger.Options(level: .silent)))
        return updater
    }

    private func orderName(_ order: ComparisonResult?) -> String {
        guard let order else {
            return "unparseable"
        }
        if order == .orderedAscending {
            return "below"
        }
        return order == .orderedSame ? "same" : "above"
    }

    func testBuiltinMinimumMatchesNativeContract() throws {
        for testCase in try contractCases("builtinMinimum") {
            let id = try string(testCase, "id", id: "builtinMinimum")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)
            let order = orderName(
                CapgoSemanticVersion.compareNumericCore(
                    try string(input, "bundleVersion", id: id),
                    try string(input, "nativeVersion", id: id)
                )
            )
            let blocked = try bool(input, "builtinMinimum", id: id) && order == "below"

            XCTAssertEqual(order, try string(expect, "order", id: id), id)
            XCTAssertEqual(blocked, try bool(expect, "blocked", id: id), id)
        }
    }

    func testHttpsOnlyMatchesNativeContract() throws {
        for testCase in try contractCases("httpsOnly") {
            let id = try string(testCase, "id", id: "httpsOnly")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)
            let url = try XCTUnwrap(URL(string: try string(input, "url", id: id)), id)
            let updater = makeUpdater()
            updater.httpsOnly = try bool(input, "httpsOnly", id: id)

            XCTAssertEqual(updater.checkAllowedScheme(url) == nil, try bool(expect, "allowed", id: id), id)
        }
    }

    func testSessionKeyRequiredMatchesNativeContract() throws {
        for testCase in try contractCases("sessionKeyRequired") {
            let id = try string(testCase, "id", id: "sessionKeyRequired")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)
            let valid = CryptoCipher.isValidSessionKey(try string(input, "sessionKey", id: id))

            XCTAssertEqual(valid, try bool(expect, "sessionKeyValid", id: id), id)
            XCTAssertEqual(
                try bool(input, "publicKeyPresent", id: id) && !valid,
                try bool(expect, "required", id: id),
                id
            )
        }
    }

    func testChecksumDigestMatchesNativeContract() throws {
        for testCase in try contractCases("checksumDigest") {
            let id = try string(testCase, "id", id: "checksumDigest")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)
            let file = FileManager.default.temporaryDirectory
                .appendingPathComponent("native-contract-checksum-\(UUID().uuidString).bin")
            defer { try? FileManager.default.removeItem(at: file) }
            try Data(try string(input, "content", id: id).utf8).write(to: file)

            XCTAssertEqual(try CryptoCipher.calcChecksumOrThrow(filePath: file), try string(expect, "sha256", id: id), id)
        }
    }

    func testCiphertextChecksumMatchesNativeContract() throws {
        for testCase in try contractCases("ciphertextChecksum") {
            let id = try string(testCase, "id", id: "ciphertextChecksum")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)
            let file = FileManager.default.temporaryDirectory
                .appendingPathComponent("native-contract-checksum-\(UUID().uuidString).bin")
            defer { try? FileManager.default.removeItem(at: file) }
            try Data(try string(input, "content", id: id).utf8).write(to: file)

            let result: String
            do {
                try CryptoCipher.verifyCiphertextChecksum(
                    filePath: file,
                    expectedCiphertextSha256: try optionalString(input, "expectedSha256", id: id)
                )
                result = "ok"
            } catch CryptoCipher.CiphertextChecksumError.mismatch {
                result = "mismatch"
            } catch CryptoCipher.CiphertextChecksumError.missing {
                result = "missing"
            }

            XCTAssertEqual(result, try string(expect, "result", id: id), id)
        }
    }

    func testAllowSetDefaultChannelMatchesNativeContract() throws {
        for testCase in try contractCases("allowSetDefaultChannel") {
            let id = try string(testCase, "id", id: "allowSetDefaultChannel")
            let input = try dictionary(testCase, "input", id: id)
            let expect = try dictionary(testCase, "expect", id: id)
            let updater = makeUpdater()
            let allow = try bool(input, "allowSetDefaultChannel", id: id)
            let defaultsKey = "NativeContractTests.defaultChannel.\(UUID().uuidString)"
            let operation = try string(input, "operation", id: id)

            let response: SetChannel
            switch operation {
            case "set":
                response = updater.setChannel(
                    channel: try string(input, "channel", id: id),
                    defaultChannelKey: defaultsKey,
                    defaultChannelFromSetChannelKey: "\(defaultsKey).fromSet",
                    allowSetDefaultChannel: allow
                )
            case "unset":
                response = updater.unsetChannel(
                    defaultChannelKey: defaultsKey,
                    defaultChannelFromSetChannelKey: "\(defaultsKey).fromSet",
                    configDefaultChannel: "",
                    allowSetDefaultChannel: allow
                )
            default:
                throw ContractError.invalidCase("\(id).operation \(operation)")
            }

            XCTAssertEqual(response.error, try string(expect, "error", id: id), id)
            XCTAssertEqual(response.message, try string(expect, "message", id: id), id)
        }
    }
}
