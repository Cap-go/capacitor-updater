import XCTest
@testable import CapacitorUpdaterPlugin

final class LoggerSecurityTests: XCTestCase {
    private let injectionPayloads = [
        "hello\");alert(1)//",
        "line\nbreak",
        "`backtick`",
        "</script><script>alert(1)</script>",
        "back\\slash",
        "line\u{2028}separator",
        "para\u{2029}graph",
        "{\"error\":\"Internal Server Error\",\"detail\":\"');fetch('https://evil.test')//\"}",
        "HTTP/1.1 500\r\n\r\n<script>alert(1)</script>"
    ]

    func testEncodeJSLogEventJSONEscapesQuotesNewlinesBackslashesAndLineSeparators() throws {
        for payload in injectionPayloads {
            try assertRoundTripJSONEvent(level: "error", message: payload)
        }
    }

    func testBuildWebViewLogEntryUsesAllowlistedConsoleMethodsOnly() {
        let logger = Logger(withTag: "CapgoUpdater")

        let errorEntry = logger.buildWebViewLogEntry(level: .error, label: "🟢", tag: "CapgoUpdater", message: "test")
        XCTAssertEqual("error", errorEntry?.level)
        XCTAssertEqual("🟢 CapgoUpdater : test", errorEntry?.message)

        let warnEntry = logger.buildWebViewLogEntry(level: .warn, label: "🟠", tag: "CapgoUpdater", message: "test")
        XCTAssertEqual("warn", warnEntry?.level)
        XCTAssertEqual("🟠 CapgoUpdater : test", warnEntry?.message)

        let infoEntry = logger.buildWebViewLogEntry(level: .info, label: "🟢", tag: "CapgoUpdater", message: "test")
        XCTAssertEqual("info", infoEntry?.level)
        XCTAssertEqual("🟢 CapgoUpdater : test", infoEntry?.message)

        let debugEntry = logger.buildWebViewLogEntry(level: .debug, label: "🔎", tag: "CapgoUpdater", message: "test")
        XCTAssertEqual("debug", debugEntry?.level)
        XCTAssertEqual("🔎 CapgoUpdater : test", debugEntry?.message)

        XCTAssertNil(logger.buildWebViewLogEntry(level: .silent, label: "", tag: "CapgoUpdater", message: "test"))
    }

    func testBuildWebViewLogEntryAndJSONEncodingPreserveArbitraryPayloads() throws {
        let logger = Logger(withTag: "LoggerSecurityTests")

        for payload in injectionPayloads {
            let entry = try XCTUnwrap(
                logger.buildWebViewLogEntry(
                    level: .error,
                    label: "🔴",
                    tag: "tag\");alert(1)//",
                    message: payload
                )
            )
            XCTAssertEqual("error", entry.level)
            XCTAssertEqual("🔴 tag\");alert(1)// : \(payload)", entry.message)
            try assertRoundTripJSONEvent(level: entry.level, message: entry.message)
        }
    }

    func testLogAtLevelForwardsEntryToJSLogHandler() throws {
        let logger = Logger(withTag: "CapgoUpdater")
        var captured: (level: String, message: String)?
        logger.setJSLogHandler { level, message in
            captured = (level, message)
        }

        let maliciousMessage = "hello\");alert(1)//"
        logger.log(atLevel: .error, message: maliciousMessage)

        let entry = try XCTUnwrap(captured)
        XCTAssertEqual("error", entry.level)
        XCTAssertEqual("🔴 CapgoUpdater : \(maliciousMessage)", entry.message)
        try assertRoundTripJSONEvent(level: entry.level, message: entry.message)
    }

    func testCapWebViewLogPayloadTruncatesOversizedMessages() {
        let logger = Logger(withTag: "LoggerSecurityTests")
        let oversized = String(repeating: "x", count: Logger.maxWebViewLogPayloadChars + 10)
        let capped = logger.capWebViewLogPayload(oversized)

        XCTAssertTrue(capped.hasSuffix("..."))
        XCTAssertLessThanOrEqual(capped.utf8.count, Logger.maxWebViewLogPayloadChars + 3)
    }

    func testCapWebViewLogPayloadPreservesValidUtf8Boundaries() {
        let logger = Logger(withTag: "LoggerSecurityTests")
        let prefix = String(repeating: "x", count: Logger.maxWebViewLogPayloadChars - 1)
        let capped = logger.capWebViewLogPayload(prefix + "💡")

        XCTAssertEqual(prefix + "...", capped)
    }

    func testCapWebViewLogPayloadPreservesCompleteScalarsAtByteLimit() {
        let logger = Logger(withTag: "LoggerSecurityTests")
        let prefix = String(repeating: "x", count: Logger.maxWebViewLogPayloadChars - 2)
        let capped = logger.capWebViewLogPayload(prefix + "éoverflow")

        XCTAssertEqual(prefix + "é...", capped)
    }

    func testCapWebViewLogPayloadFastPathForShortAndExactBoundaryPayloads() {
        let logger = Logger(withTag: "LoggerSecurityTests")
        XCTAssertEqual("", logger.capWebViewLogPayload(""))
        XCTAssertEqual("short message", logger.capWebViewLogPayload("short message"))

        let exactAscii = String(repeating: "a", count: Logger.maxWebViewLogPayloadChars)
        XCTAssertEqual(exactAscii, logger.capWebViewLogPayload(exactAscii))

        let exactMultibyte = String(repeating: "x", count: Logger.maxWebViewLogPayloadChars - 4) + "💡"
        XCTAssertEqual(Logger.maxWebViewLogPayloadChars, exactMultibyte.utf8.count)
        XCTAssertEqual(exactMultibyte, logger.capWebViewLogPayload(exactMultibyte))

        let overByOne = exactAscii + "z"
        XCTAssertEqual(exactAscii + "...", logger.capWebViewLogPayload(overByOne))
    }

    func testPublicLogMethodsPreserveFunctionReferenceSourceCompatibility() {
        let logger = Logger(withTag: "CompatTests", options: Logger.Options(level: .debug))
        var captured: [(level: String, message: String)] = []
        logger.setJSLogHandler { level, message in
            captured.append((level, message))
        }

        let debugSink: (String) -> Void = logger.debug
        let infoSink: (String) -> Void = logger.info
        let warnSink: (String) -> Void = logger.warn
        let errorSink: (String) -> Void = logger.error
        let logSink: (String) -> Void = logger.log

        debugSink("d")
        infoSink("i")
        warnSink("w")
        errorSink("e")
        logSink("l")

        XCTAssertEqual(captured.map(\.level), ["debug", "info", "warn", "error", "info"])
    }

    func testAutoclosureDoesNotEvaluateMessageWhenBelowLogLevel() {
        let logger = Logger(withTag: "AutoclosureTests", options: Logger.Options(level: .info))
        var evaluations = 0
        func buildMessage(_ label: String) -> String {
            evaluations += 1
            return label
        }

        logger.debugLazy(buildMessage("debug-skipped"))
        logger.logLazy(atLevel: .debug, message: buildMessage("log-debug-skipped"))
        logger.logLazy(atLevel: .debug, label: "D", tag: "Tag", message: buildMessage("custom-debug-skipped"))
        XCTAssertEqual(0, evaluations, "Disabled debug logs must never evaluate their autoclosure")

        logger.level = .silent
        logger.errorLazy(buildMessage("error-skipped"))
        logger.warnLazy(buildMessage("warn-skipped"))
        logger.infoLazy(buildMessage("info-skipped"))
        XCTAssertEqual(0, evaluations, "Silent logger must never evaluate any log autoclosure")

        logger.level = .warn
        logger.infoLazy(buildMessage("info-still-skipped"))
        XCTAssertEqual(0, evaluations)

        logger.warnLazy(buildMessage("warn-evaluated"))
        logger.errorLazy(buildMessage("error-evaluated"))
        XCTAssertEqual(2, evaluations)

        logger.level = .debug
        logger.debugLazy(buildMessage("debug-evaluated"))
        XCTAssertEqual(3, evaluations)
    }

    func testSetJSLogHandlerCanBeCleared() {
        let logger = Logger(withTag: "LoggerSecurityTests")
        var callCount = 0
        logger.setJSLogHandler { _, _ in
            callCount += 1
        }
        logger.log(atLevel: .error, message: "first")
        XCTAssertEqual(1, callCount)

        logger.setJSLogHandler(nil)
        logger.log(atLevel: .error, message: "second")
        XCTAssertEqual(1, callCount)
    }

    func testLogAtLevelRespectsCanLogBeforeCallingJSLogHandler() {
        let logger = Logger(withTag: "CapgoUpdater", options: Logger.Options(level: .error))
        var captured: [(level: String, message: String)] = []
        logger.setJSLogHandler { level, message in
            captured.append((level, message))
        }

        logger.log(atLevel: .info, message: "should-be-filtered")
        logger.log(atLevel: .debug, message: "also-filtered")
        XCTAssertTrue(captured.isEmpty, "Filtered log levels must not forward to JS log handler")

        logger.log(atLevel: .error, message: "allowed-error")
        XCTAssertEqual(1, captured.count)
        XCTAssertEqual("error", captured[0].level)
        XCTAssertEqual("🔴 CapgoUpdater : allowed-error", captured[0].message)
    }

    func testLoggerMutableStateIsThreadSafeUnderConcurrentAccess() {
        let logger = Logger(withTag: "ConcurrencyTests", options: Logger.Options(level: .silent))
        DispatchQueue.concurrentPerform(iterations: 64) { index in
            logger.level = index.isMultiple(of: 2) ? .silent : .error
            logger.labels = ["info": "I\(index)"]
            _ = logger.labels
            logger.setJSLogHandler(index.isMultiple(of: 3) ? nil : { _, _ in /* no-op handler for concurrency stress test */ })
            logger.time("t-\(index % 4)")
            logger.timeLog("t-\(index % 4)")
            logger.timeEnd("t-\(index % 4)")
            logger.log(atLevel: .info, message: "msg-\(index)")
        }
    }

    func testPreListenerLogBufferingFlushesInOrderAndCapsAtLimit() {
        let logger = Logger(withTag: "CapgoUpdater")
        var captured: [(level: String, message: String)] = []
        logger.setJSLogListenerReady(false)
        logger.setJSLogHandler { level, message in
            captured.append((level, message))
        }

        let total = Logger.maxBufferedJSLogs + 5
        for idx in 0..<total {
            logger.log(atLevel: .info, message: "msg-\(idx)")
        }
        XCTAssertTrue(captured.isEmpty, "Logs emitted before listener ready must stay buffered")

        logger.flushBufferedJSLogsAndMarkReady()
        XCTAssertEqual(captured.count, Logger.maxBufferedJSLogs)
        XCTAssertEqual(captured.first?.message, "🟢 CapgoUpdater : msg-5")
        XCTAssertEqual(captured.last?.message, "🟢 CapgoUpdater : msg-\(total - 1)")

        logger.log(atLevel: .warn, message: "live")
        XCTAssertEqual(captured.count, Logger.maxBufferedJSLogs + 1)
        XCTAssertEqual(captured.last?.level, "warn")
    }

    private func assertRoundTripJSONEvent(level: String, message: String) throws {
        let json = try XCTUnwrap(Logger.encodeJSLogEventJSON(level: level, message: message))
        XCTAssertFalse(json.contains("\u{2028}"))
        XCTAssertFalse(json.contains("\u{2029}"))
        if message.contains("\u{2028}") {
            XCTAssertTrue(json.contains("\\u2028"))
        }
        if message.contains("\u{2029}") {
            XCTAssertTrue(json.contains("\\u2029"))
        }
        let object = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
        let detail = try XCTUnwrap(object["detail"] as? [String: String])
        XCTAssertEqual(level, detail["level"])
        XCTAssertEqual(message, detail["message"])
    }
}
