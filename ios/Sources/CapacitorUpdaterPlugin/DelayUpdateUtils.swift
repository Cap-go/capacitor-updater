/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

//
//  DelayUpdateUtils.swift
//  Plugin
//
//  Created by Auto-generated based on Android implementation
//  Copyright © 2024 Capgo. All rights reserved.
//

import Foundation

public class DelayUpdateUtils {

    // swiftlint:disable identifier_name
    static let DELAY_CONDITION_PREFERENCES = "DELAY_CONDITION_PREFERENCES_CAPGO"
    static let DELAY_CONDITION_MODE_PREFERENCES = "DELAY_CONDITION_MODE_PREFERENCES_CAPGO"
    static let DELAY_CONDITION_MODE_AND = "and"
    static let DELAY_CONDITION_MODE_OR = "or"
    static let BACKGROUND_TIMESTAMP_KEY = "BACKGROUND_TIMESTAMP_KEY_CAPGO"
    // swiftlint:enable identifier_name
    private let logger: Logger

    private let currentVersionNative: CapgoSemanticVersion

    public enum CancelDelaySource {
        case killed
        case background
        case foreground

        var description: String {
            switch self {
            case .killed: return "KILLED"
            case .background: return "BACKGROUND"
            case .foreground: return "FOREGROUND"
            }
        }
    }

    public init(currentVersionNative: CapgoSemanticVersion, logger: Logger) {
        self.currentVersionNative = currentVersionNative
        self.logger = logger
    }

    public func checkCancelDelay(source: CancelDelaySource) {
        let delayUpdatePreferences = UserDefaults.standard.string(
            forKey: DelayUpdateUtils.DELAY_CONDITION_PREFERENCES) ?? "[]"
        let delayConditionList = DelayUpdateUtils.parseDelayConditions(json: delayUpdatePreferences)
        if delayConditionList.isEmpty {
            return
        }

        let useOrMode = isOrConditionMode()
        var delayConditionListToKeep: [DelayCondition] = []
        var index = 0
        var anyConditionMet = false

        for condition in delayConditionList {
            let result = evaluateCondition(condition, source: source, index: index)
            if result.met {
                anyConditionMet = true
                if !useOrMode, let logMessage = result.logMessage {
                    logger.info(logMessage)
                }
            } else {
                if result.keep {
                    delayConditionListToKeep.append(condition)
                }
                if let logMessage = result.logMessage, !useOrMode || result.error {
                    if result.error {
                        logger.error(logMessage)
                    } else if !useOrMode {
                        logger.info(logMessage)
                    }
                }
            }
            index += 1
        }

        if useOrMode {
            if anyConditionMet {
                logger.info("Delay condition met in OR mode (source: \(source.description)), canceling delay")
                _ = cancelDelay(source: "checkCancelDelay")
            } else if delayConditionListToKeep.isEmpty {
                _ = cancelDelay(source: "checkCancelDelay")
            } else if delayConditionListToKeep.count != delayConditionList.count {
                let json = toJson(object: delayConditionListToKeep.map { $0.toJSON() })
                _ = setMultiDelay(delayConditions: json)
            }
            return
        }

        if delayConditionListToKeep.isEmpty {
            _ = cancelDelay(source: "checkCancelDelay")
        } else if delayConditionListToKeep.count != delayConditionList.count {
            let json = toJson(object: delayConditionListToKeep.map { $0.toJSON() })
            _ = setMultiDelay(delayConditions: json)
        }
    }

    private struct ConditionCheckResult {
        let met: Bool
        let keep: Bool
        let error: Bool
        let logMessage: String?
    }

    private func evaluateBackgroundCondition(value: String?, source: CancelDelaySource, index: Int) -> ConditionCheckResult {
        guard source == .foreground else {
            return ConditionCheckResult(
                met: false,
                keep: true,
                error: false,
                logMessage: "Background delay (value: \(value ?? "")) condition kept at index \(index) (source: \(source.description))"
            )
        }
        var longValue: Int64 = 0
        if let value = value, !value.isEmpty {
            guard let parsedValue = Int64(value), parsedValue >= 0 else {
                return ConditionCheckResult(
                    met: false,
                    keep: false,
                    error: true,
                    logMessage: "Background condition (value: \(value)) had an invalid value at index \(index). Removing it."
                )
            }
            longValue = parsedValue
        }

        let backgroundedAt = getBackgroundTimestamp()
        guard backgroundedAt > 0 else {
            return ConditionCheckResult(
                met: false,
                keep: true,
                error: false,
                logMessage: "Background delay (value: \(value ?? "")) condition kept at index \(index) (missing background timestamp)"
            )
        }

        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let delta = max(0, now - backgroundedAt)
        if delta > longValue {
            return ConditionCheckResult(
                met: true,
                keep: false,
                error: false,
                logMessage: "Background condition (value: \(value ?? "")) deleted at index \(index). Delta: \(delta), longValue: \(longValue)"
            )
        }
        return ConditionCheckResult(
            met: false,
            keep: true,
            error: false,
            logMessage: "Background delay (value: \(value ?? "")) condition kept at index \(index) (source: \(source.description))"
        )
    }

    private func evaluateCondition(_ condition: DelayCondition, source: CancelDelaySource, index: Int) -> ConditionCheckResult {
        let kind = condition.getKind()
        let value = condition.getValue()

        switch kind {
        case "background":
            return evaluateBackgroundCondition(value: value, source: source, index: index)

        case "kill":
            if source == .killed {
                return ConditionCheckResult(
                    met: true,
                    keep: false,
                    error: false,
                    logMessage: "Kill delay (value: \(value ?? "")) removed at index \(index) after app kill"
                )
            }
            return ConditionCheckResult(
                met: false,
                keep: true,
                error: false,
                logMessage: "Kill delay (value: \(value ?? "")) condition kept at index \(index) (source: \(source.description))"
            )

        case "date":
            if let value = value, !value.isEmpty {
                if let date = Self.parseDateCondition(value) {
                    if Date() > date {
                        return ConditionCheckResult(
                            met: true,
                            keep: false,
                            error: false,
                            logMessage: "Date delay (value: \(value)) condition removed due to expired date at index \(index)"
                        )
                    }
                    return ConditionCheckResult(met: false, keep: true, error: false, logMessage: "Date delay (value: \(value)) kept at index \(index)")
                }
                return ConditionCheckResult(
                    met: false,
                    keep: false,
                    error: true,
                    logMessage: "Date delay (value: \(value)) condition removed due to parsing issue at index \(index)"
                )
            }
            return ConditionCheckResult(
                met: false,
                keep: false,
                error: true,
                logMessage: "Date delay (value: \(value ?? "")) condition removed due to empty value at index \(index)"
            )

        case "nativeVersion":
            if let value = value, !value.isEmpty {
                do {
                    let versionLimit = try CapgoSemanticVersion(value)
                    if currentVersionNative >= versionLimit {
                        return ConditionCheckResult(
                            met: true,
                            keep: false,
                            error: false,
                            logMessage: "Native version delay (value: \(value)) condition removed due to above limit at index \(index)"
                        )
                    }
                    return ConditionCheckResult(met: false, keep: true, error: false, logMessage: "Native version delay (value: \(value)) kept at index \(index)")
                } catch {
                    return ConditionCheckResult(
                        met: false,
                        keep: false,
                        error: true,
                        logMessage: "Native version delay (value: \(value)) condition removed due to parsing issue at index \(index): \(error)"
                    )
                }
            }
            return ConditionCheckResult(
                met: false,
                keep: false,
                error: true,
                logMessage: "Native version delay (value: \(value ?? "")) condition removed due to empty value at index \(index)"
            )

        default:
            return ConditionCheckResult(met: false, keep: false, error: true, logMessage: "Unknown delay condition kind: \(kind) at index \(index)")
        }
    }

    public func isOrConditionMode() -> Bool {
        return getConditionMode() == DelayUpdateUtils.DELAY_CONDITION_MODE_OR
    }

    public func getConditionMode() -> String {
        let mode = UserDefaults.standard.string(forKey: DelayUpdateUtils.DELAY_CONDITION_MODE_PREFERENCES)
            ?? DelayUpdateUtils.DELAY_CONDITION_MODE_AND
        return mode == DelayUpdateUtils.DELAY_CONDITION_MODE_OR
            ? DelayUpdateUtils.DELAY_CONDITION_MODE_OR
            : DelayUpdateUtils.DELAY_CONDITION_MODE_AND
    }

    public func setConditionMode(_ conditionMode: String) -> Bool {
        let normalized = conditionMode == DelayUpdateUtils.DELAY_CONDITION_MODE_OR
            ? DelayUpdateUtils.DELAY_CONDITION_MODE_OR
            : DelayUpdateUtils.DELAY_CONDITION_MODE_AND
        if conditionMode != DelayUpdateUtils.DELAY_CONDITION_MODE_AND
            && conditionMode != DelayUpdateUtils.DELAY_CONDITION_MODE_OR {
            logger.warn("Unknown delay condition mode '\(conditionMode)', defaulting to '\(DelayUpdateUtils.DELAY_CONDITION_MODE_AND)'")
        }
        UserDefaults.standard.set(normalized, forKey: DelayUpdateUtils.DELAY_CONDITION_MODE_PREFERENCES)
        logger.info("Delay condition mode saved: \(normalized)")
        return true
    }

    public func setMultiDelay(delayConditions: String) -> Bool {
        UserDefaults.standard.set(delayConditions, forKey: DelayUpdateUtils.DELAY_CONDITION_PREFERENCES)
        logger.info("Delay update saved")
        return true
    }

    public func setBackgroundTimestamp(_ backgroundTimestamp: Int64) {
        UserDefaults.standard.set(backgroundTimestamp, forKey: DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY)
        logger.info("Background timestamp saved")
    }

    public func unsetBackgroundTimestamp() {
        guard UserDefaults.standard.object(forKey: DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY) != nil else {
            return
        }
        UserDefaults.standard.removeObject(forKey: DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY)
        logger.info("Background timestamp removed")
    }

    private func getBackgroundTimestamp() -> Int64 {
        let key = DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY
        return UserDefaults.standard.object(forKey: key) as? Int64 ?? 0
    }

    public func cancelDelay(source: String) -> Bool {
        UserDefaults.standard.removeObject(forKey: DelayUpdateUtils.DELAY_CONDITION_PREFERENCES)
        UserDefaults.standard.removeObject(forKey: DelayUpdateUtils.DELAY_CONDITION_MODE_PREFERENCES)
        logger.info("All delays canceled from \(source)")
        return true
    }

    // MARK: - Helper methods

    static func parseDateCondition(_ value: String, timeZone: TimeZone = .current) -> Date? {
        let fastResult = value.utf8.withContiguousStorageIfAvailable {
            parseDateConditionBytes($0, timeZone: timeZone)
        } ?? Array(value.utf8).withUnsafeBufferPointer {
            parseDateConditionBytes($0, timeZone: timeZone)
        }
        switch fastResult {
        case .parsed(let date):
            return date
        case .rejected:
            return nil
        case .fallback:
            return parseDateConditionLegacy(value, timeZone: timeZone)
        }
    }

    static func isValidDelayCondition(kind: String, value: String?) -> Bool {
        switch kind {
        case "kill":
            return true
        case "background":
            guard let value, !value.isEmpty else {
                return true
            }
            guard let milliseconds = Int64(value) else {
                return false
            }
            return milliseconds >= 0
        case "date":
            guard let value, !value.isEmpty else {
                return false
            }
            return parseDateCondition(value) != nil
        case "nativeVersion":
            guard let value, !value.isEmpty else {
                return false
            }
            return (try? CapgoSemanticVersion(value)) != nil
        default:
            return false
        }
    }

    private func toJson(object: Any) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: object, options: []) else {
            return ""
        }
        return String(data: data, encoding: String.Encoding.utf8) ?? ""
    }

    /// Parses stored delay conditions. Malformed JSON and entries with missing or unknown `kind` are dropped.
    static func parseDelayConditions(json: String) -> [DelayCondition] {
        guard let jsonData = json.data(using: .utf8),
              let entries = (try? JSONSerialization.jsonObject(with: jsonData)) as? [Any] else {
            return []
        }
        return entries.compactMap { entry in
            guard let object = entry as? [String: Any], let kind = object["kind"] as? String else {
                return nil
            }
            return DelayCondition(validatedKind: kind, value: object["value"] as? String)
        }
    }
}

private enum FastDateParseResult {
    case parsed(Date)
    case rejected
    case fallback
}

private extension DelayUpdateUtils {
    static let laterDstProbeSeconds: Int64 = 3 * 3_600

    static func parseDateConditionBytes(_ bytes: UnsafeBufferPointer<UInt8>, timeZone: TimeZone = .current) -> FastDateParseResult {
        let count = bytes.count
        guard count >= 10 else {
            return .rejected
        }
        guard count >= 19,
              bytes[4] == 0x2D, // '-'
              bytes[7] == 0x2D, // '-'
              bytes[10] == 0x54, // 'T'
              bytes[13] == 0x3A, // ':'
              bytes[16] == 0x3A, // ':'
              let year = parse4Digits(bytes, at: 0),
              let month = parse2Digits(bytes, at: 5),
              let day = parse2Digits(bytes, at: 8),
              let hour = parse2Digits(bytes, at: 11),
              let minute = parse2Digits(bytes, at: 14),
              let second = parse2Digits(bytes, at: 17),
              (1...12).contains(month),
              (1...daysInMonth(year: year, month: month)).contains(day),
              (0...23).contains(hour),
              (0...59).contains(minute),
              (0...59).contains(second) else {
            return isPlausibleLegacyDateBytes(bytes) ? .fallback : .rejected
        }

        var idx = 19
        guard let millis = parseFractionalMillis(bytes, index: &idx) else {
            return isPlausibleLegacyDateBytes(bytes) ? .fallback : .rejected
        }

        let utcSeconds = daysFromCivil(year: year, month: month, day: day) * 86_400
            + Int64(hour * 3_600 + minute * 60 + second)

        if idx == count {
            if let localDate = dateFromLocalCivil(utcSeconds: utcSeconds, millis: millis, timeZone: timeZone) {
                return .parsed(localDate)
            }
            return .rejected
        }

        guard let offsetSeconds = parseTimezoneOffsetSeconds(bytes, from: idx) else {
            return isPlausibleLegacyDateBytes(bytes) ? .fallback : .rejected
        }
        return .parsed(Date(timeIntervalSince1970: Double(utcSeconds - offsetSeconds) + Double(millis) / 1000.0))
    }

    static func isPlausibleLegacyDateBytes(_ bytes: UnsafeBufferPointer<UInt8>) -> Bool {
        let count = bytes.count
        var start = 0
        while start < count && (bytes[start] == 0x20 || bytes[start] == 0x09 || bytes[start] == 0x0A || bytes[start] == 0x0D) {
            start += 1
        }
        if start < count && (bytes[start] == 0x2D || bytes[start] == 0x2B) { // '-' or '+'
            start += 1
        }
        guard count - start >= 10, bytes[start] >= 0x30 && bytes[start] <= 0x39 else {
            return false
        }
        var hasDash = false
        var hasT = false
        var hasColon = false
        for idx in (start + 1)..<count {
            let byte = bytes[idx]
            if byte == 0x2D {
                hasDash = true
            } else if byte == 0x54 {
                hasT = true
            } else if byte == 0x3A {
                hasColon = true
            }
            if hasDash && hasT && hasColon {
                return true
            }
        }
        return false
    }

    static func parseDateConditionLegacy(_ value: String, timeZone: TimeZone) -> Date? {
        let withFractionalSeconds = ISO8601DateFormatter()
        withFractionalSeconds.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let date = withFractionalSeconds.date(from: value) {
            return date
        }

        let withoutFractionalSeconds = ISO8601DateFormatter()
        withoutFractionalSeconds.formatOptions = [.withInternetDateTime]
        if let date = withoutFractionalSeconds.date(from: value) {
            return date
        }

        for format in ["yyyy-MM-dd'T'HH:mm:ss.SSS", "yyyy-MM-dd'T'HH:mm:ss"] {
            let formatter = DateFormatter()
            formatter.locale = Locale(identifier: "en_US_POSIX")
            formatter.calendar = Calendar(identifier: .gregorian)
            formatter.timeZone = timeZone
            formatter.isLenient = false
            formatter.dateFormat = format
            if let date = formatter.date(from: value) {
                return date
            }
        }

        return nil
    }

    static func parseFractionalMillis(_ bytes: UnsafeBufferPointer<UInt8>, index: inout Int) -> Int? {
        let count = bytes.count
        guard index < count && bytes[index] == 0x2E else { // '.'
            return 0
        }
        index += 1
        let fracStart = index
        var millis = 0
        var digitIndex = 0
        while index < count {
            let byte = bytes[index]
            guard byte >= 0x30 && byte <= 0x39 else { break }
            let digit = Int(byte - 0x30)
            if digitIndex == 0 {
                millis += digit * 100
            } else if digitIndex == 1 {
                millis += digit * 10
            } else if digitIndex == 2 {
                millis += digit
            }
            digitIndex += 1
            index += 1
        }
        return index > fracStart ? millis : nil
    }

    static func parseTimezoneOffsetSeconds(_ bytes: UnsafeBufferPointer<UInt8>, from idx: Int) -> Int64? {
        let count = bytes.count
        let first = bytes[idx]
        if first == 0x5A || first == 0x7A { // 'Z' or 'z'
            return idx + 1 == count ? 0 : nil
        }
        guard first == 0x2B || first == 0x2D else { // '+' or '-'
            return nil
        }
        let sign: Int64 = first == 0x2B ? 1 : -1
        let remaining = count - (idx + 1)
        let tzHour: Int
        let tzMinute: Int
        if remaining == 2 {
            guard let parsedHour = parse2Digits(bytes, at: idx + 1) else { return nil }
            tzHour = parsedHour
            tzMinute = 0
        } else if remaining == 4 {
            guard let parsedHour = parse2Digits(bytes, at: idx + 1),
                  let parsedMinute = parse2Digits(bytes, at: idx + 3) else { return nil }
            tzHour = parsedHour
            tzMinute = parsedMinute
        } else if remaining == 5 && bytes[idx + 3] == 0x3A { // ':'
            guard let parsedHour = parse2Digits(bytes, at: idx + 1),
                  let parsedMinute = parse2Digits(bytes, at: idx + 4) else { return nil }
            tzHour = parsedHour
            tzMinute = parsedMinute
        } else {
            return nil
        }
        guard tzHour <= 23 && tzMinute <= 59 else {
            return nil
        }
        return sign * Int64(tzHour * 3_600 + tzMinute * 60)
    }

    static func parse2Digits(_ bytes: UnsafeBufferPointer<UInt8>, at idx: Int) -> Int? {
        let tens = bytes[idx]
        let ones = bytes[idx + 1]
        guard tens >= 0x30 && tens <= 0x39 && ones >= 0x30 && ones <= 0x39 else {
            return nil
        }
        return Int(tens - 0x30) * 10 + Int(ones - 0x30)
    }

    static func parse4Digits(_ bytes: UnsafeBufferPointer<UInt8>, at idx: Int) -> Int? {
        guard let highPart = parse2Digits(bytes, at: idx),
              let lowPart = parse2Digits(bytes, at: idx + 2) else {
            return nil
        }
        return highPart * 100 + lowPart
    }

    static func daysInMonth(year: Int, month: Int) -> Int {
        switch month {
        case 1, 3, 5, 7, 8, 10, 12:
            return 31
        case 4, 6, 9, 11:
            return 30
        case 2:
            let isLeap = (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)
            return isLeap ? 29 : 28
        default:
            return 0
        }
    }

    /// Days since 1970-01-01 in the proleptic Gregorian calendar (Howard Hinnant's algorithm).
    static func daysFromCivil(year: Int, month: Int, day: Int) -> Int64 {
        let adjustedYear = Int64(year - (month <= 2 ? 1 : 0))
        let era = (adjustedYear >= 0 ? adjustedYear : adjustedYear - 399) / 400
        let yoe = adjustedYear - era * 400
        let doy = (153 * Int64(month + (month > 2 ? -3 : 9)) + 2) / 5 + Int64(day) - 1
        let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    static func dateFromLocalCivil(utcSeconds: Int64, millis: Int, timeZone: TimeZone = .current) -> Date? {
        let offset1 = Int64(timeZone.secondsFromGMT(for: Date(timeIntervalSince1970: Double(utcSeconds))))
        var candidate = utcSeconds - offset1
        let resolvedOffset = Int64(timeZone.secondsFromGMT(for: Date(timeIntervalSince1970: Double(candidate))))
        if resolvedOffset != offset1 {
            candidate = utcSeconds - resolvedOffset
            if Int64(timeZone.secondsFromGMT(for: Date(timeIntervalSince1970: Double(candidate)))) != resolvedOffset {
                return nil
            }
        }
        let laterOffset = Int64(
            timeZone.secondsFromGMT(for: Date(timeIntervalSince1970: Double(candidate + laterDstProbeSeconds)))
        )
        if laterOffset < resolvedOffset {
            let laterCandidate = utcSeconds - laterOffset
            if Int64(timeZone.secondsFromGMT(for: Date(timeIntervalSince1970: Double(laterCandidate)))) == laterOffset {
                candidate = laterCandidate
            }
        }
        return Date(timeIntervalSince1970: Double(candidate) + Double(millis) / 1000.0)
    }
}
