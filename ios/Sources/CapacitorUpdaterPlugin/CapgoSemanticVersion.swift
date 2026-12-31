/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation

/// Minimal version value used for native version comparisons.
///
/// Parsing and ordering intentionally mirror the lenient parser of the `Version` package
/// (mrackwitz/Version 0.8.0) that this type replaces, so existing comparisons keep the same results:
/// - `MAJOR[.MINOR[.PATCH]][-PRERELEASE][+BUILD]`, numeric components are ASCII digits (leading zeros allowed).
/// - Missing minor/patch compare as `0`.
/// - A version with a prerelease is lower than the same version without one.
/// - Prerelease identifiers are compared dot by dot: numerically when both are digits, lexically otherwise.
/// - Build metadata is ignored for equality and ordering.
public struct CapgoSemanticVersion: Comparable, Hashable, CustomStringConvertible {
    public enum ParseError: Error {
        case invalidComponents
        case invalidMajorComponent
        case invalidMinorComponent
        case invalidPatchComponent
    }

    public let major: Int
    public let minor: Int?
    public let patch: Int?
    public let prerelease: String?
    public let build: String?

    public var canonicalMinor: Int { minor ?? 0 }
    public var canonicalPatch: Int { patch ?? 0 }

    // Same pattern as the lenient `Version` parser (including its build group quirk: no dots in build metadata).
    private static let versionPattern =
        "\\A([0-9]+)(?:\\.([0-9]+))?(?:\\.([0-9]+))?(?:-([0-9A-Za-z-.]+))?(?:\\+([0-9A-Za-z-]+))??\\z"
    private static let versionRegex = try? NSRegularExpression(pattern: versionPattern)

    public init(major: Int, minor: Int? = nil, patch: Int? = nil, prerelease: String? = nil, build: String? = nil) {
        self.major = max(0, major)
        self.minor = minor.map { max(0, $0) }
        self.patch = patch.map { max(0, $0) }
        self.prerelease = prerelease
        self.build = build
    }

    public init(_ string: String) throws {
        if let parsed = try Self.parseAsciiVersion(string) {
            self = parsed
            return
        }
        self = try Self.parseVersionWithRegex(string)
    }

    /// Compares only `MAJOR.MINOR.PATCH` of two version strings, with numeric components of any length
    /// (no `Int` limit). Prerelease and build parts are ignored, missing minor/patch count as `0`, and extra
    /// components (a `2.0.0.4` native version) are ignored, like Android's floor parser.
    /// Returns nil when either string does not start with an ASCII digit after whitespace is removed.
    static func compareNumericCore(_ lhs: String, _ rhs: String) -> ComparisonResult? {
        let leftParsed = parseAsciiNumericCore(lhs)
        if case .invalid = leftParsed {
            return nil
        }
        let rightParsed = parseAsciiNumericCore(rhs)
        if case .invalid = rightParsed {
            return nil
        }
        if case let (.small(leftCore), .small(rightCore)) = (leftParsed, rightParsed) {
            return compareSmallCores(leftCore, rightCore)
        }
        guard let left = resolveCoreStrings(leftParsed, raw: lhs),
              let right = resolveCoreStrings(rightParsed, raw: rhs) else {
            return nil
        }
        for (leftComponent, rightComponent) in zip(left, right) where leftComponent != rightComponent {
            if leftComponent.count != rightComponent.count {
                return leftComponent.count < rightComponent.count ? .orderedAscending : .orderedDescending
            }
            return leftComponent < rightComponent ? .orderedAscending : .orderedDescending
        }
        return .orderedSame
    }

    public var description: String {
        var result = "\(major)"
        if let minor { result += ".\(minor)" }
        if let patch { result += ".\(patch)" }
        if let prerelease { result += "-\(prerelease)" }
        if let build { result += "+\(build)" }
        return result
    }

    public static func == (lhs: CapgoSemanticVersion, rhs: CapgoSemanticVersion) -> Bool {
        lhs.major == rhs.major
            && lhs.canonicalMinor == rhs.canonicalMinor
            && lhs.canonicalPatch == rhs.canonicalPatch
            && lhs.prerelease == rhs.prerelease
    }

    public func hash(into hasher: inout Hasher) {
        hasher.combine(major)
        hasher.combine(canonicalMinor)
        hasher.combine(canonicalPatch)
        hasher.combine(prerelease)
    }

    public static func < (lhs: CapgoSemanticVersion, rhs: CapgoSemanticVersion) -> Bool {
        if lhs.major != rhs.major { return lhs.major < rhs.major }
        if lhs.canonicalMinor != rhs.canonicalMinor { return lhs.canonicalMinor < rhs.canonicalMinor }
        if lhs.canonicalPatch != rhs.canonicalPatch { return lhs.canonicalPatch < rhs.canonicalPatch }
        switch (lhs.prerelease, rhs.prerelease) {
        case (.some, .none): return true
        case (.none, .some), (.none, .none): return false
        case let (.some(lpre), .some(rpre)): return comparePrerelease(lpre, rpre) == .orderedAscending
        }
    }

    private static func isNumericIdentifier(_ value: String) -> Bool {
        !value.isEmpty && value.utf8.allSatisfy { $0 >= 0x30 && $0 <= 0x39 }
    }

    private static func comparePrerelease(_ lhs: String, _ rhs: String) -> ComparisonResult {
        let lhsComponents = lhs.components(separatedBy: ".")
        let rhsComponents = rhs.components(separatedBy: ".")
        if let (left, right) = zip(lhsComponents, rhsComponents).first(where: { $0.0 != $0.1 }) {
            if isNumericIdentifier(left) && isNumericIdentifier(right) {
                let leftValue = Int(left) ?? 0
                let rightValue = Int(right) ?? 0
                if leftValue == rightValue { return .orderedSame }
                return leftValue < rightValue ? .orderedAscending : .orderedDescending
            }
            return left < right ? .orderedAscending : .orderedDescending
        }
        if lhsComponents.count != rhsComponents.count {
            return lhsComponents.count < rhsComponents.count ? .orderedAscending : .orderedDescending
        }
        return .orderedSame
    }
}

private extension CapgoSemanticVersion {
    struct SmallCore {
        var major: UInt64 = 0
        var minor: UInt64 = 0
        var patch: UInt64 = 0

        subscript(component: Int) -> UInt64 {
            get {
                if component == 0 { return major }
                if component == 1 { return minor }
                return patch
            }
            set {
                if component == 0 {
                    major = newValue
                } else if component == 1 {
                    minor = newValue
                } else {
                    patch = newValue
                }
            }
        }
    }

    enum AsciiCoreResult {
        case small(SmallCore)
        case large([String])
        case invalid
        case fallback
    }

    struct IntScan {
        let value: Int
        let overflow: Bool
        let digits: Int
    }

    static func parseVersionWithRegex(_ string: String) throws -> CapgoSemanticVersion {
        guard let regex = Self.versionRegex else { throw ParseError.invalidComponents }
        let nsString = string as NSString
        let range = NSRange(location: 0, length: nsString.length)
        guard let match = regex.firstMatch(in: string, options: [], range: range),
              match.numberOfRanges == 6 else { throw ParseError.invalidComponents }
        func group(_ index: Int) -> String? {
            let matchRange = match.range(at: index)
            return matchRange.location == NSNotFound ? nil : nsString.substring(with: matchRange)
        }
        guard let major = group(1).flatMap({ Int($0) }) else { throw ParseError.invalidMajorComponent }
        let minorComponent = group(2)
        let minor = minorComponent.flatMap { Int($0) }
        if minorComponent != nil && minor == nil { throw ParseError.invalidMinorComponent }
        let patchComponent = group(3)
        let patch = patchComponent.flatMap { Int($0) }
        if patchComponent != nil && patch == nil { throw ParseError.invalidPatchComponent }
        return CapgoSemanticVersion(major: major, minor: minor, patch: patch, prerelease: group(4), build: group(5))
    }

    static func isAsciiDigit(_ byte: UInt8) -> Bool { byte >= 0x30 && byte <= 0x39 }

    static func isAsciiWhitespace(_ byte: UInt8) -> Bool { byte == 0x20 || (byte >= 0x09 && byte <= 0x0D) }

    static func isBuildByte(_ byte: UInt8) -> Bool {
        isAsciiDigit(byte) || (byte >= 0x41 && byte <= 0x5A) || (byte >= 0x61 && byte <= 0x7A) || byte == 0x2D
    }

    static func isPrereleaseByte(_ byte: UInt8) -> Bool { isBuildByte(byte) || byte == 0x2E }

    static func scanAsciiInt(_ buf: UnsafeBufferPointer<UInt8>, index: inout Int) -> IntScan {
        var value = 0
        var overflow = false
        var digits = 0
        while index < buf.count, isAsciiDigit(buf[index]) {
            digits += 1
            if !overflow {
                let (mul, mulOverflow) = value.multipliedReportingOverflow(by: 10)
                let (sum, addOverflow) = mul.addingReportingOverflow(Int(buf[index] - 0x30))
                if mulOverflow || addOverflow { overflow = true } else { value = sum }
            }
            index += 1
        }
        return IntScan(value: value, overflow: overflow, digits: digits)
    }

    static func scanOptionalSegment(
        _ buf: UnsafeBufferPointer<UInt8>,
        index: inout Int,
        delimiter: UInt8,
        predicate: (UInt8) -> Bool
    ) throws -> String? {
        guard index < buf.count, buf[index] == delimiter else { return nil }
        index += 1
        let start = index
        while index < buf.count, predicate(buf[index]) {
            index += 1
        }
        guard index > start else { throw ParseError.invalidComponents }
        return String(decoding: buf[start..<index], as: Unicode.UTF8.self)
    }

    static func scanDottedComponent(
        _ buf: UnsafeBufferPointer<UInt8>,
        index: inout Int
    ) throws -> IntScan? {
        guard index < buf.count, buf[index] == 0x2E else { return nil }
        index += 1
        let scanned = scanAsciiInt(buf, index: &index)
        guard scanned.digits > 0 else { throw ParseError.invalidComponents }
        return scanned
    }

    static func parseAsciiBuffer(_ buf: UnsafeBufferPointer<UInt8>) throws -> CapgoSemanticVersion? {
        // Bail out to the reference regex parser on any non-ASCII byte.
        guard buf.allSatisfy({ $0 < 0x80 }) else { return nil }
        guard !buf.isEmpty else { throw ParseError.invalidComponents }
        var index = 0
        let majorScan = scanAsciiInt(buf, index: &index)
        guard majorScan.digits > 0 else { throw ParseError.invalidComponents }

        let minorScan = try scanDottedComponent(buf, index: &index)
        let patchScan = minorScan != nil ? try scanDottedComponent(buf, index: &index) : nil
        let prerelease = try scanOptionalSegment(buf, index: &index, delimiter: 0x2D, predicate: isPrereleaseByte)
        let build = try scanOptionalSegment(buf, index: &index, delimiter: 0x2B, predicate: isBuildByte)
        guard index == buf.count else { throw ParseError.invalidComponents }

        if majorScan.overflow { throw ParseError.invalidMajorComponent }
        if minorScan?.overflow == true { throw ParseError.invalidMinorComponent }
        if patchScan?.overflow == true { throw ParseError.invalidPatchComponent }
        return CapgoSemanticVersion(
            major: majorScan.value,
            minor: minorScan?.value,
            patch: patchScan?.value,
            prerelease: prerelease,
            build: build
        )
    }

    static func parseAsciiVersion(_ string: String) throws -> CapgoSemanticVersion? {
        try string.utf8.withContiguousStorageIfAvailable { try parseAsciiBuffer($0) } ?? nil
    }

    static func compareSmallCores(_ lhs: SmallCore, _ rhs: SmallCore) -> ComparisonResult {
        if lhs.major != rhs.major { return lhs.major < rhs.major ? .orderedAscending : .orderedDescending }
        if lhs.minor != rhs.minor { return lhs.minor < rhs.minor ? .orderedAscending : .orderedDescending }
        if lhs.patch != rhs.patch { return lhs.patch < rhs.patch ? .orderedAscending : .orderedDescending }
        return .orderedSame
    }

    static func appendDigit(_ current: UInt64, byte: UInt8) -> UInt64? {
        let (mul, mulOverflow) = current.multipliedReportingOverflow(by: 10)
        let (sum, addOverflow) = mul.addingReportingOverflow(UInt64(byte - 0x30))
        return (mulOverflow || addOverflow) ? nil : sum
    }

    static func parseAsciiLargeCore(_ buf: UnsafeBufferPointer<UInt8>) -> AsciiCoreResult {
        var components: [String] = []
        components.reserveCapacity(3)
        var current: [UInt8] = []
        var hasFirst = false
        var inDigits = true
        func flush() {
            components.append(current.isEmpty ? "0" : String(decoding: current, as: Unicode.UTF8.self))
            current.removeAll(keepingCapacity: true)
            inDigits = true
        }
        for byte in buf where !isAsciiWhitespace(byte) {
            if byte == 0x2B || byte == 0x2D { break }
            if !hasFirst {
                hasFirst = true
                if !isAsciiDigit(byte) { return .invalid }
            }
            if byte == 0x2E {
                flush()
                if components.count == 3 { return .large(components) }
            } else if inDigits && isAsciiDigit(byte) {
                if !current.isEmpty || byte != 0x30 { current.append(byte) }
            } else {
                inDigits = false
            }
        }
        guard hasFirst else { return .invalid }
        flush()
        while components.count < 3 { components.append("0") }
        return .large(components)
    }

    static func parseAsciiNumericCore(_ string: String) -> AsciiCoreResult {
        string.utf8.withContiguousStorageIfAvailable { buf -> AsciiCoreResult in
            guard buf.allSatisfy({ $0 < 0x80 }) else { return .fallback }
            var core = SmallCore()
            var comp = 0
            var hasFirst = false
            var inDigits = true
            for byte in buf where !isAsciiWhitespace(byte) {
                if byte == 0x2B || byte == 0x2D { break }
                if !hasFirst {
                    hasFirst = true
                    if !isAsciiDigit(byte) { return .invalid }
                }
                if byte == 0x2E {
                    comp += 1
                    if comp == 3 { return .small(core) }
                    inDigits = true
                } else if inDigits && isAsciiDigit(byte) {
                    guard let next = appendDigit(core[comp], byte: byte) else { return parseAsciiLargeCore(buf) }
                    core[comp] = next
                } else {
                    inDigits = false
                }
            }
            return hasFirst ? .small(core) : .invalid
        } ?? .fallback
    }

    static func resolveCoreStrings(_ result: AsciiCoreResult, raw: String) -> [String]? {
        switch result {
        case let .small(core): return [String(core.major), String(core.minor), String(core.patch)]
        case let .large(components): return components
        case .invalid: return nil
        case .fallback: return numericCore(raw)
        }
    }

    /// Reference scalar-based floor parser used whenever non-ASCII bytes are present.
    /// Returns major, minor and patch digit strings without leading zeros (missing components are "0"). Mirrors
    /// Android's `parseCoreVersionComponents`: drop build metadata and whitespace, cut the prerelease at the first
    /// `-`, then read the leading ASCII digits of the first three dot-separated tokens. Non-ASCII decimal digits are
    /// not counted. This is deliberately looser than the public version grammar, so native overrides such as
    /// `2.0.0.4` still get a floor instead of skipping it.
    static func numericCore(_ string: String) -> [String]? {
        let compactScalars: [Unicode.Scalar] = string.unicodeScalars.filter { !Character($0).isWhitespace }
        guard let firstScalar = compactScalars.first, firstScalar.value >= 48 && firstScalar.value <= 57 else {
            return nil
        }
        let withoutBuild = compactScalars.firstIndex(where: { $0.value == 0x2B })
            .map { Array(compactScalars[..<$0]) } ?? compactScalars
        let numericScalars = withoutBuild.firstIndex(where: { $0.value == 0x2D })
            .map { Array(withoutBuild[..<$0]) } ?? withoutBuild
        var tokens: [String] = []
        var current = ""
        for scalar in numericScalars {
            if scalar.value == 0x2E {
                tokens.append(current)
                current = ""
            } else {
                current.unicodeScalars.append(scalar)
            }
        }
        tokens.append(current)
        return (0..<3).map { index in
            guard index < tokens.count else { return "0" }
            var digits = ""
            for scalar in tokens[index].unicodeScalars {
                if scalar.value >= 48 && scalar.value <= 57 { digits.unicodeScalars.append(scalar) } else { break }
            }
            let trimmed = digits.drop { $0 == "0" }
            return trimmed.isEmpty ? "0" : String(trimmed)
        }
    }
}
