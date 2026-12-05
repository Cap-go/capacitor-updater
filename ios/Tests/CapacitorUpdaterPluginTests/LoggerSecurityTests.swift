import XCTest
import WebKit
@testable import CapacitorUpdaterPlugin

private final class RecordingWebView: WKWebView {
    private(set) var lastScript: String?

    override func evaluateJavaScript(_ javaScriptString: String, completionHandler: ((Any?, Error?) -> Void)? = nil) {
        lastScript = javaScriptString
        completionHandler?(nil, nil)
    }
}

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

    func testToJSStringLiteralEscapesQuotesNewlinesBackslashesAndLineSeparators() throws {
        let logger = Logger(withTag: "LoggerSecurityTests")

        for payload in injectionPayloads {
            try assertRoundTripJSStringLiteral(logger: logger, value: payload)
        }
    }

    func testBuildWebViewConsoleScriptUsesAllowlistedConsoleMethodsOnly() {
        let logger = Logger(withTag: "CapgoUpdater")

        XCTAssertEqual(
            "console.error(\(logger.toJSStringLiteral("🟢 CapgoUpdater : test")))",
            logger.buildWebViewConsoleScript(level: .error, label: "🟢", tag: "CapgoUpdater", message: "test")
        )
        XCTAssertEqual(
            "console.warn(\(logger.toJSStringLiteral("🟠 CapgoUpdater : test")))",
            logger.buildWebViewConsoleScript(level: .warn, label: "🟠", tag: "CapgoUpdater", message: "test")
        )
        XCTAssertEqual(
            "console.info(\(logger.toJSStringLiteral("🟢 CapgoUpdater : test")))",
            logger.buildWebViewConsoleScript(level: .info, label: "🟢", tag: "CapgoUpdater", message: "test")
        )
        XCTAssertEqual(
            "console.debug(\(logger.toJSStringLiteral("🔎 CapgoUpdater : test")))",
            logger.buildWebViewConsoleScript(level: .debug, label: "🔎", tag: "CapgoUpdater", message: "test")
        )
        XCTAssertNil(logger.buildWebViewConsoleScript(level: .silent, label: "", tag: "CapgoUpdater", message: "test"))
    }

    func testBuildWebViewConsoleScriptEscapesTagAndMessagePayloads() throws {
        let logger = Logger(withTag: "LoggerSecurityTests")

        for payload in injectionPayloads {
            let script = logger.buildWebViewConsoleScript(
                level: .error,
                label: "🔴",
                tag: "tag\");alert(1)//",
                message: payload
            )
            XCTAssertNotNil(script)
            try assertSafeConsoleScript(
                script!,
                consoleMethod: "error",
                expectedPayload: "🔴 tag\");alert(1)// : \(payload)",
                logger: logger
            )
        }
    }

    func testLogAtLevelForwardsEscapedScriptToEvaluateJavaScript() throws {
        let logger = Logger(withTag: "CapgoUpdater")
        let webView = RecordingWebView(frame: .zero, configuration: WKWebViewConfiguration())
        logger.setWebView(webView: webView)

        let maliciousMessage = "hello\");alert(1)//"
        logger.log(atLevel: .error, message: maliciousMessage)

        let expectation = expectation(description: "evaluateJavaScript dispatched")
        DispatchQueue.main.async {
            expectation.fulfill()
        }
        wait(for: [expectation], timeout: 1.0)

        try assertSafeConsoleScript(
            XCTUnwrap(webView.lastScript),
            consoleMethod: "error",
            expectedPayload: "🔴 CapgoUpdater : \(maliciousMessage)",
            logger: logger
        )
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

    func testWebViewReferenceIsWeakAndDoesNotRetainWebView() {
        let logger = Logger(withTag: "LoggerSecurityTests")
        weak var weakWebView: RecordingWebView?
        autoreleasepool {
            let webView = RecordingWebView(frame: .zero, configuration: WKWebViewConfiguration())
            weakWebView = webView
            logger.setWebView(webView: webView)
            XCTAssertNotNil(logger.webView)
        }
        // WKWebView defers final teardown across main RunLoop turns.
        let deadline = Date().addingTimeInterval(2.0)
        while weakWebView != nil && Date() < deadline {
            autoreleasepool {
                RunLoop.current.run(until: Date().addingTimeInterval(0.05))
            }
        }
        XCTAssertNil(weakWebView, "Logger must hold webView weakly")
        XCTAssertNil(logger.webView)
    }

    func testLogAtLevelRespectsCanLogBeforeEvaluatingWebViewScript() {
        let logger = Logger(withTag: "CapgoUpdater", options: Logger.Options(level: .error))
        let webView = RecordingWebView(frame: .zero, configuration: WKWebViewConfiguration())
        logger.setWebView(webView: webView)

        logger.log(atLevel: .info, message: "should-be-filtered")
        logger.log(atLevel: .debug, message: "also-filtered")

        let flushFiltered = expectation(description: "filtered main queue drained")
        DispatchQueue.main.async {
            flushFiltered.fulfill()
        }
        wait(for: [flushFiltered], timeout: 1.0)
        XCTAssertNil(webView.lastScript, "Filtered log levels must not evaluate JavaScript in webView")

        logger.log(atLevel: .error, message: "allowed-error")
        let flushAllowed = expectation(description: "allowed main queue drained")
        DispatchQueue.main.async {
            flushAllowed.fulfill()
        }
        wait(for: [flushAllowed], timeout: 1.0)
        XCTAssertNotNil(webView.lastScript)
    }

    func testLoggerMutableStateIsThreadSafeUnderConcurrentAccess() {
        let logger = Logger(withTag: "ConcurrencyTests", options: Logger.Options(level: .silent))
        DispatchQueue.concurrentPerform(iterations: 64) { index in
            logger.level = index.isMultiple(of: 2) ? .silent : .error
            logger.labels = ["info": "I\(index)"]
            _ = logger.labels
            logger.time("t-\(index % 4)")
            logger.timeLog("t-\(index % 4)")
            logger.timeEnd("t-\(index % 4)")
            logger.log(atLevel: .info, message: "msg-\(index)")
        }
    }

    private func assertSafeConsoleScript(
        _ script: String,
        consoleMethod: String,
        expectedPayload: String,
        logger: Logger
    ) throws {
        let expectedScript = "console.\(consoleMethod)(\(logger.toJSStringLiteral(expectedPayload)))"
        XCTAssertEqual(expectedScript, script)

        let prefix = "console.\(consoleMethod)("
        let quotedArg = String(script.dropFirst(prefix.count).dropLast())
        let data = Data(("[" + quotedArg + "]").utf8)
        let decodedPayloads = try JSONDecoder().decode([String].self, from: data)
        XCTAssertEqual(expectedPayload, decodedPayloads[0])
    }

    private func assertRoundTripJSStringLiteral(logger: Logger, value: String) throws {
        let quoted = logger.toJSStringLiteral(value)
        XCTAssertTrue(quoted.hasPrefix("\""))
        XCTAssertTrue(quoted.hasSuffix("\""))

        let data = Data(("[" + quoted + "]").utf8)
        let decodedPayloads = try JSONDecoder().decode([String].self, from: data)
        XCTAssertEqual(value, decodedPayloads[0])
    }
}
