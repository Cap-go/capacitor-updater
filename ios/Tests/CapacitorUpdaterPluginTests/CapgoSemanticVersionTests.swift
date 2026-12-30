import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class CapgoSemanticVersionTests: XCTestCase {
    private func version(_ string: String) throws -> CapgoSemanticVersion {
        return try CapgoSemanticVersion(string)
    }

    func testParsesComponents() throws {
        let full = try version("1.2.3-beta.1+build5")
        XCTAssertEqual(full.major, 1)
        XCTAssertEqual(full.minor, 2)
        XCTAssertEqual(full.patch, 3)
        XCTAssertEqual(full.prerelease, "beta.1")
        XCTAssertEqual(full.build, "build5")
        XCTAssertEqual(full.description, "1.2.3-beta.1+build5")

        // Lenient parsing like the previous Version package: minor/patch optional, leading zeros allowed.
        XCTAssertEqual(try version("7").description, "7")
        XCTAssertEqual(try version("7.1").description, "7.1")
        XCTAssertEqual(try version("01.002.0003").description, "1.2.3")
        XCTAssertEqual(try version("1.0.0-rc-1.x-y").prerelease, "rc-1.x-y")
    }

    func testRejectsInvalidStrings() {
        let invalid = [
            "", " 1.0.0", "1.0.0 ", "v1.0.0", "1.0.0.0", "1..0", "1.0.", "a.b.c", "1.0.0-", "1.0.0+", "1.0.0+build.1",
            "1.0.0-be ta", "1.0.0-β", "99999999999999999999.0.0", "1.99999999999999999999.0", "1.0.99999999999999999999"
        ]
        for string in invalid {
            XCTAssertThrowsError(try version(string), "\(string) must not parse")
        }
    }

    func testOrdering() throws {
        XCTAssertTrue(try version("1.0.0") < version("1.0.1"))
        XCTAssertTrue(try version("1.0.9") < version("1.0.10"))
        XCTAssertTrue(try version("1.9.0") < version("1.10.0"))
        XCTAssertTrue(try version("1.99.99") < version("2.0.0"))
        XCTAssertTrue(try version("1.0.0-alpha") < version("1.0.0"))
        XCTAssertTrue(try version("1.0.0-alpha") < version("1.0.0-alpha.1"))
        XCTAssertTrue(try version("1.0.0-alpha.1") < version("1.0.0-beta"))
        XCTAssertTrue(try version("1.0.0-beta.2") < version("1.0.0-beta.11"))
        XCTAssertTrue(try version("1.0.0-rc.1") < version("1.0.0"))
        XCTAssertFalse(try version("1.0.0") < version("1.0.0-rc.1"))
        XCTAssertTrue(try version("2.1.0") > version("2.0.9"))
        XCTAssertTrue(try version("1.0.0+a") >= version("1.0.0+b"))
        XCTAssertTrue(try version("1") <= version("1.0.0"))
    }

    func testMissingComponentsCompareAsZeroAndBuildIsIgnored() throws {
        XCTAssertEqual(try version("1"), try version("1.0.0"))
        XCTAssertEqual(try version("1.2"), try version("1.2.0"))
        XCTAssertEqual(try version("1.0.0+a"), try version("1.0.0+b"))
        XCTAssertFalse(try version("1.0.0+a") < version("1.0.0+b"))
        XCTAssertEqual(Set([try version("1.0"), try version("1.0.0+x")]).count, 1)
        XCTAssertNotEqual(try version("1.0.0-a"), try version("1.0.0"))
    }

    func testDefaultVersionDescription() {
        XCTAssertEqual(CapgoSemanticVersion(major: 0, minor: 0, patch: 0).description, "0.0.0")
    }

    /// builtinMinimum floor: later components use ASCII digits only, matching Android parseCoreVersionComponents.
    func testCompareNumericCoreIgnoresNonAsciiDigitsInLaterComponents() {
        XCTAssertNil(CapgoSemanticVersion.compareNumericCore("\u{FF11}.0.0", "1.0.0"))
        XCTAssertEqual(
            CapgoSemanticVersion.compareNumericCore("1.\u{FF12}.0", "1.2.0"),
            .orderedAscending
        )
        XCTAssertEqual(
            CapgoSemanticVersion.compareNumericCore("1.2\u{FF10}.0", "1.2.0"),
            .orderedSame
        )
        XCTAssertEqual(
            CapgoSemanticVersion.compareNumericCore("1.\u{FF11}\u{FF10}.0", "1.10.0"),
            .orderedAscending
        )
        XCTAssertEqual(
            CapgoSemanticVersion.compareNumericCore("1.2\u{0301}-\u{0301}rc.7", "1.2.5"),
            .orderedAscending
        )
    }

    private enum ReferenceInitResult: Equatable {
        case parsed(Int, Int?, Int?, String?, String?)
        case failed(String)
    }

    private static let referenceRegex = try? NSRegularExpression(
        pattern: "\\A([0-9]+)(?:\\.([0-9]+))?(?:\\.([0-9]+))?(?:-([0-9A-Za-z-.]+))?(?:\\+([0-9A-Za-z-]+))??\\z"
    )

    private static func referenceInit(_ string: String) -> ReferenceInitResult {
        let nsString = string as NSString
        let fullRange = NSRange(location: 0, length: nsString.length)
        guard let regex = referenceRegex,
              let match = regex.firstMatch(in: string, options: [], range: fullRange),
              match.numberOfRanges == 6 else {
            return .failed("invalidComponents")
        }
        func group(_ idx: Int) -> String? {
            let range = match.range(at: idx)
            return range.location == NSNotFound ? nil : nsString.substring(with: range)
        }
        guard let major = group(1).flatMap({ Int($0) }) else { return .failed("invalidMajorComponent") }
        let minorComp = group(2)
        let minor = minorComp.flatMap { Int($0) }
        if minorComp != nil && minor == nil { return .failed("invalidMinorComponent") }
        let patchComp = group(3)
        let patch = patchComp.flatMap { Int($0) }
        if patchComp != nil && patch == nil { return .failed("invalidPatchComponent") }
        return .parsed(major, minor, patch, group(4), group(5))
    }

    private static func referenceNumericCore(_ string: String) -> [String]? {
        let compact: [Unicode.Scalar] = string.unicodeScalars.filter { !Character($0).isWhitespace }
        guard let first = compact.first, first.value >= 48 && first.value <= 57 else { return nil }
        let noBuild = compact.firstIndex(where: { $0.value == 0x2B }).map { Array(compact[..<$0]) } ?? compact
        let noPre = noBuild.firstIndex(where: { $0.value == 0x2D }).map { Array(noBuild[..<$0]) } ?? noBuild
        var tokens: [String] = []
        var cur = ""
        for scalar in noPre {
            if scalar.value == 0x2E {
                tokens.append(cur)
                cur = ""
            } else {
                cur.unicodeScalars.append(scalar)
            }
        }
        tokens.append(cur)
        return (0..<3).map { idx in
            guard idx < tokens.count else { return "0" }
            var digits = ""
            for scalar in tokens[idx].unicodeScalars {
                if scalar.value >= 48 && scalar.value <= 57 { digits.unicodeScalars.append(scalar) } else { break }
            }
            let trimmed = digits.drop { $0 == "0" }
            return trimmed.isEmpty ? "0" : String(trimmed)
        }
    }

    private static func referenceCompareNumericCore(_ lhs: String, _ rhs: String) -> ComparisonResult? {
        guard let left = referenceNumericCore(lhs), let right = referenceNumericCore(rhs) else { return nil }
        for (leftPart, rightPart) in zip(left, right) where leftPart != rightPart {
            if leftPart.count != rightPart.count {
                return leftPart.count < rightPart.count ? .orderedAscending : .orderedDescending
            }
            return leftPart < rightPart ? .orderedAscending : .orderedDescending
        }
        return .orderedSame
    }

    func testAsciiFastPathInitMatchesReferenceParser() {
        let cores = [
            "", "0", "1", "01", "00000000000000000000001", "1.2", "1.02", "1.2.3", "01.002.0003",
            "1.2.3" + ".4", "1..2", ".1", "1.", "1.2.", "v1.2.3", " 1.2.3", "1.2.3 ", "1.2.3\n",
            "\(Int.max).0.0", "9223372036854775808.0.0", "1.9223372036854775808.0", "1.0.9223372036854775808",
            "99999999999999999999.99999999999999999999.99999999999999999999",
            "1.\u{FF12}.3", "\u{FF11}.2.3", "1.2.3\u{0301}"
        ]
        let suffixes = [
            "", "-", "+", "-alpha", "-0.3.7", "-rc-1.x-y", "-..", "-a+b", "+build1", "+build-1",
            "+build.1", "-alpha+build-1", "-alpha+build.1", "-be ta", "-β", "+β", "-a+b+c", "-\n", "+\n"
        ]
        for core in cores {
            for suffix in suffixes {
                let candidate = core + suffix
                let expected = Self.referenceInit(candidate)
                let actual: ReferenceInitResult
                do {
                    let parsed = try CapgoSemanticVersion(candidate)
                    actual = .parsed(parsed.major, parsed.minor, parsed.patch, parsed.prerelease, parsed.build)
                } catch let err as CapgoSemanticVersion.ParseError {
                    actual = .failed("\(err)")
                } catch {
                    actual = .failed("other:\(error)")
                }
                XCTAssertEqual(actual, expected, "Mismatch for \(candidate.debugDescription)")
            }
        }
    }

    func testCompareNumericCoreMatchesReferenceAcrossAsciiHugeAndUnicodeInputs() {
        let samples = [
            "", "   ", "\t\n\r\u{0B}\u{0C} 1.2.3 \t", "1 . 2 . 3", "1 2.3.4",
            "0", "000", "1", "1.2", "1.2.3", "01.002.0003", "2.0.0" + ".4", "2.0.0" + ".99",
            "1..3", "1.2a9.3", "1.a.3", "1.2.3-alpha+meta", "1.2.3+meta-beta",
            "-1.2.3", "+1.2.3", "v1.2.3", ".1.2",
            "18446744073709551615.0.0", "18446744073709551616.0.0",
            "0000000000000000000000001.2.3",
            "999999999999999999999999999.1.2", "999999999999999999999999999.1.3",
            "1.999999999999999999999999999.0", "1.0.999999999999999999999999999",
            "\u{FF11}.0.0", "1.\u{FF12}.0", "1.2\u{FF10}.0", "1\u{00A0}2.0.0",
            "1.2\u{0301}-\u{0301}rc.7", "1.2.3\u{00A0}4", "\u{00A0}1.2.3", "1.2.3+β"
        ]
        for lhs in samples {
            for rhs in samples {
                XCTAssertEqual(
                    CapgoSemanticVersion.compareNumericCore(lhs, rhs),
                    Self.referenceCompareNumericCore(lhs, rhs),
                    "Mismatch comparing \(lhs.debugDescription) vs \(rhs.debugDescription)"
                )
            }
        }
    }
}
