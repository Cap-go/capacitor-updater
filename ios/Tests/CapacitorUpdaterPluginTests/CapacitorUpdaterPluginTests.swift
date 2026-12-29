import XCTest
@testable import CapacitorUpdaterPlugin
import Capacitor

/// Glue tests: the updater logic itself is tested in `core/tests` (Rust).
/// These cover what the iOS host adds: storage conversions, the engine binding,
/// method forwarding, hooks and events, and the WebView / splash helpers.
class CapacitorUpdaterTests: XCTestCase {
    private var plugin: CapacitorUpdaterPlugin!
    private var implementation: CapgoUpdater!
    private var noBackupDir: URL!
    private let silentLogger = Logger(withTag: "CapacitorUpdaterTests", options: Logger.Options(level: .silent))

    override func setUp() {
        super.setUp()
        plugin = CapacitorUpdaterPlugin()
        implementation = CapgoUpdater()
        implementation.setLogger(silentLogger)
        implementation.appId = "com.capgo.ios.tests"
        implementation.deviceID = "ios-tests-device"
        implementation.versionBuild = "1.0.0"
        noBackupDir = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-tests-\(UUID().uuidString)")
    }

    override func tearDown() {
        implementation?.shutdown()
        plugin = nil
        implementation = nil
        if let noBackupDir {
            try? FileManager.default.removeItem(at: noBackupDir)
        }
        super.tearDown()
    }

    /// Loads the plugin layer with every endpoint disabled (no network in tests).
    @discardableResult
    private func loadEngine(config extra: [String: Any] = [:]) throws -> [String: Any] {
        var config: [String: Any] = [
            "autoUpdate": false,
            "updateUrl": "",
            "statsUrl": "",
            "channelUrl": ""
        ]
        config.merge(extra) { $1 }
        let engine = try XCTUnwrap(implementation.engine())
        return try engine.call("pluginLoad", [
            "config": config,
            "native": [
                "versionName": "1.0.0",
                "versionCode": "1",
                "noBackupDir": noBackupDir.path,
                "trackUncleanExits": false
            ]
        ])
    }

    // MARK: - Storage

    func testKvGetConvertsLegacyUserDefaultsValues() throws {
        XCTAssertEqual(CapgoUpdater.storedString("beta"), "beta")
        XCTAssertEqual(CapgoUpdater.storedString(true), "true")
        XCTAssertEqual(CapgoUpdater.storedString(false), "false")
        XCTAssertEqual(CapgoUpdater.storedString(NSNumber(value: 1_700_000_000_000 as Int64)), "1700000000000")
        XCTAssertEqual(CapgoUpdater.storedString(NSNumber(value: 1)), "1")
        XCTAssertEqual(CapgoUpdater.storedString(Data("{\"id\":\"abc\"}".utf8)), "{\"id\":\"abc\"}")

        let sessions = try XCTUnwrap(CapgoUpdater.storedString(["abc": ["name": "PR 1"]]))
        let decoded = try JSONSerialization.jsonObject(with: Data(sessions.utf8)) as? [String: [String: String]]
        XCTAssertEqual(decoded?["abc"]?["name"], "PR 1")
        XCTAssertEqual(CapgoUpdater.storedString(["a", "b"]), "[\"a\",\"b\"]")
    }

    func testKvSetKeepsTheTypesEarlierVersionsRead() throws {
        XCTAssertEqual(CapgoUpdater.legacyTypedValue("CapacitorUpdater.previewSession", "true") as? Bool, true)
        XCTAssertEqual(CapgoUpdater.legacyTypedValue("CapacitorUpdater.appSessionForeground", "false") as? Bool, false)
        XCTAssertEqual((CapgoUpdater.legacyTypedValue("BACKGROUND_TIMESTAMP_KEY_CAPGO", "1700000000000") as? NSNumber)?.int64Value, 1_700_000_000_000)
        XCTAssertEqual(CapgoUpdater.legacyTypedValue("abcdefghij_info", "{}") as? Data, Data("{}".utf8))
        XCTAssertEqual(CapgoUpdater.legacyTypedValue("CapacitorUpdater.lastFailedBundle", "{}") as? Data, Data("{}".utf8))
        let sessions = CapgoUpdater.legacyTypedValue("CapacitorUpdater.previewSessions", "{\"abc\":{\"name\":\"PR 1\"}}") as? [String: Any]
        XCTAssertEqual((sessions?["abc"] as? [String: String])?["name"], "PR 1")
        XCTAssertEqual(CapgoUpdater.legacyTypedValue("CapacitorUpdater.defaultChannel", "beta") as? String, "beta")
    }

    func testLegacyDownloadTempFilesAreRemoved() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        for name in ["package_abc.tmp", "update_abc.dat", "keep.tmp", "package_notes.txt"] {
            FileManager.default.createFile(atPath: dir.appendingPathComponent(name).path, contents: Data("x".utf8))
        }
        CapgoUpdater.removeLegacyDownloadTempFiles(in: dir)
        let left = try FileManager.default.contentsOfDirectory(atPath: dir.path).sorted()
        XCTAssertEqual(left, ["keep.tmp", "package_notes.txt"])
    }

    func testLegacyKeyedBundleStatusIsMigratedForTheEngine() throws {
        let legacy = """
        {"downloaded":"1970-01-01T00:00:00.000Z","id":"test-id","version":"1.0.0","checksum":"abc123","status":{"SUCCESS":{}}}
        """
        let migrated = CapgoUpdater.migratedBundleRecord(legacy)
        let record = try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(migrated.utf8)) as? [String: Any])
        XCTAssertEqual(record["status"] as? String, "success")
        XCTAssertEqual(record["id"] as? String, "test-id")
        let current = "{\"id\":\"x\",\"status\":\"pending\"}"
        XCTAssertEqual(CapgoUpdater.migratedBundleRecord(current), current)
    }

    func testKvRoundTripKeepsBundleRecordsAsData() {
        let key = "capgo-tests-\(UUID().uuidString)"
        defer {
            UserDefaults.standard.removeObject(forKey: key)
            UserDefaults.standard.removeObject(forKey: key + "_info")
        }
        implementation.engineKvSet(key, "value")
        XCTAssertEqual(UserDefaults.standard.string(forKey: key), "value")
        XCTAssertEqual(implementation.engineKvGet(key), "value")

        implementation.engineKvSet(key + "_info", "{\"id\":\"x\"}")
        XCTAssertNotNil(UserDefaults.standard.data(forKey: key + "_info"))
        XCTAssertEqual(implementation.engineKvGet(key + "_info"), "{\"id\":\"x\"}")

        UserDefaults.standard.set(true, forKey: key)
        XCTAssertEqual(implementation.engineKvGet(key), "true")
        implementation.engineKvSet(key, nil)
        XCTAssertNil(implementation.engineKvGet(key))
    }

    // MARK: - Bundle folders

    func testBundleDirectoryStaysInsideBundleRoot() throws {
        let root = implementation.libraryDir.appendingPathComponent(CapgoUpdater.bundleDirectory).standardizedFileURL.path
        let folder = try implementation.bundleDirectory(id: "abcdefghij")
        XCTAssertEqual(folder.standardizedFileURL.path, root + "/abcdefghij")
        XCTAssertThrowsError(try implementation.bundleDirectory(id: "../escape"))
        XCTAssertThrowsError(try implementation.bundleDirectory(id: "/etc"))
        XCTAssertThrowsError(try implementation.bundleDirectory(id: "."))
        XCTAssertThrowsError(try implementation.bundleDirectory(id: ""))
    }

    // MARK: - Engine binding

    func testPluginLoadReportsCurrentBundleAndPushesHostHooks() throws {
        var hooks: [String: [String: Any]] = [:]
        let lock = NSLock()
        implementation.onHook = { name, payload in
            lock.lock()
            hooks[name] = payload
            lock.unlock()
            return nil
        }
        let loaded = try loadEngine(config: ["shakeMenu": true, "shakeMenuGesture": "threeFingerPinch", "keepUrlPathAfterReload": true])

        XCTAssertEqual(loaded["appId"] as? String, "com.capgo.ios.tests")
        XCTAssertEqual(loaded["isBuiltin"] as? Bool, true)
        XCTAssertEqual((loaded["bundle"] as? [String: Any])?["id"] as? String, "builtin")
        XCTAssertEqual(loaded["autoUpdate"] as? String, "off")
        lock.lock()
        defer { lock.unlock() }
        XCTAssertEqual(hooks["keepUrlPath"]?["enabled"] as? Bool, true)
        XCTAssertEqual(hooks["shakeMenu"]?["enabled"] as? Bool, true)
        XCTAssertEqual(hooks["shakeMenu"]?["gesture"] as? String, "threeFingerPinch")
    }

    func testPluginLoadRejectsInvalidPublicKey() throws {
        let engine = try XCTUnwrap(implementation.engine())
        XCTAssertThrowsError(try engine.call("pluginLoad", [
            "config": ["publicKey": "not a key", "statsUrl": "", "updateUrl": ""],
            "native": ["versionName": "1.0.0", "versionCode": "1", "noBackupDir": noBackupDir.path]
        ]))
    }

    func testMethodsResolveAndRejectThroughTheEngine() throws {
        plugin.implementation = implementation
        try loadEngine()

        guard case .resolved(let current) = plugin.runEngineMethod("current", [:]) else {
            return XCTFail("current rejected")
        }
        let currentObject = try XCTUnwrap(current as? [String: Any])
        XCTAssertEqual((currentObject["bundle"] as? [String: Any])?["id"] as? String, "builtin")
        XCTAssertEqual(currentObject["native"] as? String, "1.0.0")

        guard case .resolved(let next) = plugin.runEngineMethod("getNextBundle", [:]) else {
            return XCTFail("getNextBundle rejected")
        }
        XCTAssertNil(next, "null resolves without data")

        guard case .rejected(let message, _, _) = plugin.runEngineMethod("setUpdateUrl", ["url": "https://example.com"]) else {
            return XCTFail("setUpdateUrl must be gated by allowModifyUrl")
        }
        XCTAssertTrue(message.contains("allowModifyUrl"))

        guard case .rejected(_, let code, let data) = plugin.runEngineMethod("setChannel", [:]) else {
            return XCTFail("setChannel without channel must reject")
        }
        XCTAssertEqual(code, "SETCHANNEL_INVALID_PARAMS")
        XCTAssertNotNil(data?["message"])
    }

    func testEngineMethodsCoverEveryRegisteredMethod() throws {
        let engine = try XCTUnwrap(implementation.engine())
        var engineMethods = Set(try XCTUnwrap(engine.callValue("pluginMethods") as? [String]))
        #if !CAPGO_UPDATER_ALLOW_MODIFY_URL
        engineMethods.subtract(["setUpdateUrl", "setStatsUrl", "setChannelUrl"])
        #endif
        #if !CAPGO_UPDATER_ALLOW_MODIFY_APP_ID
        engineMethods.remove("setAppId")
        #endif
        #if !CAPGO_UPDATER_PREVIEW
        engineMethods.subtract(["startPreviewSession", "listPreviews", "setPreview", "deletePreview", "checkPreviewUpdate", "updatePreview"])
        #endif
        #if !CAPGO_UPDATER_SHAKE_MENU
        engineMethods.subtract(["setShakeMenu", "setShakeChannelSelector"])
        #endif
        let native: Set<String> = [
            "getAppUpdateInfo", "openAppStore", "performImmediateUpdate", "startFlexibleUpdate", "completeFlexibleUpdate"
        ]
        let registered = Set(plugin.pluginMethods.map(\.name))
        XCTAssertEqual(registered.subtracting(native), engineMethods)
        for name in engineMethods {
            XCTAssertTrue(plugin.responds(to: Selector("\(name):")), "\(name) is not exposed to Capacitor")
        }
    }

    func testUpdaterEventWrapsPayloadAndPreservesRetention() {
        let wrapped = CapacitorUpdaterPlugin.updaterEventPayload(eventName: "appReady", data: ["status": "ok"])
        XCTAssertEqual(wrapped["type"] as? String, "appReady")
        XCTAssertEqual((wrapped["data"] as? [String: Any])?["status"] as? String, "ok")
        let empty = CapacitorUpdaterPlugin.updaterEventPayload(eventName: "appReloaded", data: nil)
        XCTAssertEqual(empty["type"] as? String, "appReloaded")
        XCTAssertNotNil(empty["data"] as? [String: Any])
    }

    func testShakeMenuSettersReachTheHostHook() throws {
        plugin.implementation = implementation
        var shakeMenuHooks: [[String: Any]] = []
        let lock = NSLock()
        implementation.onHook = { name, payload in
            if name == "shakeMenu" {
                lock.lock()
                shakeMenuHooks.append(payload)
                lock.unlock()
            }
            return nil
        }
        try loadEngine()
        guard case .resolved = plugin.runEngineMethod("setShakeChannelSelector", ["enabled": true]) else {
            return XCTFail("setShakeChannelSelector rejected")
        }
        guard case .resolved(let state) = plugin.runEngineMethod("isShakeChannelSelectorEnabled", [:]) else {
            return XCTFail("isShakeChannelSelectorEnabled rejected")
        }
        XCTAssertEqual((state as? [String: Any])?["enabled"] as? Bool, true)
        lock.lock()
        defer { lock.unlock() }
        XCTAssertEqual(shakeMenuHooks.last?["channelSelector"] as? Bool, true)
    }

    func testEngineEventsAreForwarded() throws {
        var events: [String] = []
        var retained: [String: Bool] = [:]
        var payloads: [String: [String: Any]] = [:]
        let lock = NSLock()
        implementation.onEvent = { name, payload, retain in
            lock.lock()
            events.append(name)
            retained[name] = retain
            payloads[name] = payload
            lock.unlock()
        }
        try loadEngine()
        let engine = try XCTUnwrap(implementation.engine())
        // The first appReady waits for the initial page to confirm itself.
        _ = try engine.call("pluginMethod", ["name": "notifyAppReady", "args": [:]])
        _ = try engine.call("appForeground")
        let deadline = Date().addingTimeInterval(5)
        while Date() < deadline {
            lock.lock()
            let ready = events.contains("appReady")
            lock.unlock()
            if ready {
                break
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.05))
        }
        lock.lock()
        defer { lock.unlock() }
        XCTAssertTrue(events.contains("appReady"), "\(events)")
        // The engine flags appReady as retained; the flag never reaches JavaScript.
        XCTAssertEqual(retained["appReady"], true)
        XCTAssertNil(payloads["appReady"]?[CapgoUpdater.retainEventKey])
        XCTAssertNotNil(payloads["appReady"]?["bundle"])
    }

    // MARK: - WebView stats

    func testMapsWebViewErrorTypesToStatsActions() {
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "javascript_error"), "webview_javascript_error")
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "unhandled_rejection"), "webview_unhandled_rejection")
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "resource_error"), "webview_resource_error")
        XCTAssertEqual(
            WebViewStatsReporter.statsAction(for: "security_policy_violation"),
            "webview_security_policy_violation"
        )
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "webview_unclean_restart"), "webview_unclean_restart")
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "render_process_gone"), "webview_render_process_gone")
        XCTAssertEqual(
            WebViewStatsReporter.statsAction(for: "web_content_process_terminated"),
            "webview_content_process_terminated"
        )
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "webview_dom_content_loaded"), "webview_dom_content_loaded")
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "webview_page_loaded"), "webview_page_loaded")
        XCTAssertEqual(WebViewStatsReporter.statsAction(for: "unknown"), "webview_javascript_error")
    }

    func testBuildWebViewErrorMetadataKeepsUsefulFields() {
        let metadata = WebViewStatsReporter.buildMetadata([
            "type": "javascript_error",
            "message": "boom",
            "source": "app.js?token=secret",
            "line": "10",
            "column": "20",
            "stack": String(repeating: "x", count: 3_000),
            "href": "capacitor://localhost/path/123456789?foo=bar",
            "session_id": "session-1",
            "duration_ms": "123",
            "page_started_at": "456"
        ])

        XCTAssertEqual(metadata["error_type"], "javascript_error")
        XCTAssertEqual(metadata["message"], "boom")
        XCTAssertEqual(metadata["source"], "app.js")
        XCTAssertEqual(metadata["line"], "10")
        XCTAssertEqual(metadata["column"], "20")
        XCTAssertEqual(metadata["href"], "capacitor://localhost/path/redacted")
        XCTAssertEqual(metadata["session_id"], "session-1")
        XCTAssertEqual(metadata["duration_ms"], "123")
        XCTAssertEqual(metadata["page_started_at"], "456")
        XCTAssertEqual(metadata["stack"]?.count, 2_048)
        XCTAssertNil(metadata["tag_name"])
    }

    // MARK: - Splash screen

    func testShowSplashscreenOptionsDisableAutoHide() {
        let options = plugin.splashscreenOptionsForTesting(methodName: "show")

        XCTAssertEqual(options["autoHide"] as? Bool, false)
        XCTAssertEqual(options["fadeInDuration"] as? Int, 0)
    }

    func testHideSplashscreenOptionsStayEmpty() {
        XCTAssertTrue(plugin.splashscreenOptionsForTesting(methodName: "hide").isEmpty)
    }

    func testSplashscreenInvocationTokenRejectsStaleRequests() {
        XCTAssertTrue(plugin.isCurrentSplashscreenInvocationTokenForTesting(0))

        plugin.advanceSplashscreenInvocationTokenForTesting()

        XCTAssertFalse(plugin.isCurrentSplashscreenInvocationTokenForTesting(0))
    }

    // MARK: - Logger

    func testLoggerInitialization() {
        let logger = Logger(withTag: "TestTag")
        logger.debug("Debug message")
        logger.info("Info message")
        logger.error("Error message")
    }
}

extension CapacitorUpdaterTests {
    // MARK: - Native Update Prompt

    func testNativeStoreUpdateBlockDetection() {
        let underNative: [String: Any] = ["error": "disable_auto_update_under_native"]
        XCTAssertTrue(NativeUpdatePromptCoordinator.isNativeStoreUpdateBlock(response: underNative))
        let patch: [String: Any] = ["error": "disable_auto_update_to_patch"]
        XCTAssertTrue(NativeUpdatePromptCoordinator.isNativeStoreUpdateBlock(response: patch))
        let unrelated: [String: Any] = ["error": "response_error"]
        XCTAssertFalse(NativeUpdatePromptCoordinator.isNativeStoreUpdateBlock(response: unrelated))
    }

    func testNativeUpdatePromptCooldownAndSession() {
        NativeUpdatePromptCoordinator.resetSessionStateForTesting()
        let coordinator = NativeUpdatePromptCoordinator(plugin: nil, cooldownHours: 24)
        UserDefaults.standard.removeObject(forKey: NativeUpdatePromptCoordinator.lastNativeVersionDefaultsKey)
        UserDefaults.standard.removeObject(forKey: NativeUpdatePromptCoordinator.lastShownMsDefaultsKey)
        defer {
            NativeUpdatePromptCoordinator.resetSessionStateForTesting()
            UserDefaults.standard.removeObject(forKey: NativeUpdatePromptCoordinator.lastNativeVersionDefaultsKey)
            UserDefaults.standard.removeObject(forKey: NativeUpdatePromptCoordinator.lastShownMsDefaultsKey)
        }

        XCTAssertTrue(coordinator.shouldShowForNativeVersion("100"))
        coordinator.recordShown(nativeVersion: "100")
        XCTAssertFalse(coordinator.shouldShowForNativeVersion("100"))
        XCTAssertTrue(coordinator.shouldShowForNativeVersion("101"))
    }

    func testCurrentBuildVersionForNativeUpdatePromptUsesBundleVersion() {
        plugin.implementation = implementation
        implementation.versionBuild = "9.9.9-marketing"
        let expected = (Bundle.main.infoDictionary?["CFBundleVersion"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? "0"
        XCTAssertEqual(plugin.currentBuildVersionForNativeUpdatePrompt(), expected)
        XCTAssertNotEqual(plugin.currentBuildVersionForNativeUpdatePrompt(), "9.9.9-marketing")
    }

    func testCompleteAppUpdateInfoLookupTriggersNativePromptOnlyWhenUpdateAvailable() throws {
        NativeUpdatePromptCoordinator.resetSessionStateForTesting()
        UserDefaults.standard.removeObject(forKey: NativeUpdatePromptCoordinator.lastNativeVersionDefaultsKey)
        UserDefaults.standard.removeObject(forKey: NativeUpdatePromptCoordinator.lastShownMsDefaultsKey)
        let coordinator = NativeUpdatePromptCoordinator(
            plugin: plugin,
            enabled: true,
            onStoreCheck: true,
            cooldownHours: 24
        )
        plugin.nativeUpdatePromptCoordinator = coordinator
        defer {
            plugin.nativeUpdatePromptCoordinator = nil
            NativeUpdatePromptCoordinator.resetSessionStateForTesting()
            UserDefaults.standard.removeObject(forKey: NativeUpdatePromptCoordinator.lastNativeVersionDefaultsKey)
            UserDefaults.standard.removeObject(forKey: NativeUpdatePromptCoordinator.lastShownMsDefaultsKey)
        }

        var resolvedCount = 0
        let notAvailableCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "store-check-none",
            methodName: "getAppUpdateInfo",
            options: [:],
            success: { _, _ in resolvedCount += 1 },
            error: { err in XCTFail("Unexpected error: \(String(describing: err))") }
        ))
        plugin.completeAppUpdateInfoLookup(
            result: ["updateAvailability": CapacitorUpdaterPlugin.AppUpdateAvailability.updateNotAvailable.rawValue],
            call: notAvailableCall
        )
        XCTAssertEqual(resolvedCount, 1)
        XCTAssertFalse(NativeUpdatePromptCoordinator.isPresentationReservedForTesting)

        let availableCall = try XCTUnwrap(CAPPluginCall(
            callbackId: "store-check-avail",
            methodName: "getAppUpdateInfo",
            options: [:],
            success: { _, _ in resolvedCount += 1 },
            error: { err in XCTFail("Unexpected error: \(String(describing: err))") }
        ))
        plugin.completeAppUpdateInfoLookup(
            result: ["updateAvailability": CapacitorUpdaterPlugin.AppUpdateAvailability.updateAvailable.rawValue],
            call: availableCall
        )
        XCTAssertEqual(resolvedCount, 2)
        XCTAssertTrue(NativeUpdatePromptCoordinator.isPresentationReservedForTesting)
    }
}

final class CleartextPolicyTests: XCTestCase {
    func testAtsDecidesPlainHttpForTheEngineClient() {
        XCTAssertFalse(CapgoUpdater.atsAllowsCleartext(host: "127.0.0.1", ats: nil))
        XCTAssertFalse(CapgoUpdater.atsAllowsCleartext(host: "1.2.3.4", ats: ["NSExceptionDomains": ["1.2.3.4": ["NSExceptionAllowsInsecureHTTPLoads": true]]]))
        XCTAssertTrue(CapgoUpdater.atsAllowsCleartext(host: "127.0.0.1", ats: ["NSAllowsLocalNetworking": true]))
        XCTAssertTrue(CapgoUpdater.atsAllowsCleartext(host: "[::1]", ats: ["NSAllowsLocalNetworking": true]))
        XCTAssertTrue(CapgoUpdater.atsAllowsCleartext(host: "localhost", ats: nil))
        XCTAssertFalse(CapgoUpdater.atsAllowsCleartext(host: "updates.example.com", ats: nil))
        XCTAssertTrue(CapgoUpdater.atsAllowsCleartext(host: "updates.example.com", ats: ["NSAllowsArbitraryLoads": true]))
        XCTAssertTrue(CapgoUpdater.atsAllowsCleartext(host: "mac.local", ats: ["NSAllowsLocalNetworking": true]))
        XCTAssertFalse(CapgoUpdater.atsAllowsCleartext(host: "updates.example.com", ats: ["NSAllowsLocalNetworking": true]))
        let exceptions: [String: Any] = [
            "NSExceptionDomains": [
                "example.com": ["NSExceptionAllowsInsecureHTTPLoads": true, "NSIncludesSubdomains": true]
            ]
        ]
        XCTAssertTrue(CapgoUpdater.atsAllowsCleartext(host: "updates.example.com", ats: exceptions))
        XCTAssertFalse(CapgoUpdater.atsAllowsCleartext(host: "example.org", ats: exceptions))
    }

    /// Apple's precedence: fine-grained keys disable NSAllowsArbitraryLoads, exception domains override it.
    func testAtsPrecedenceWithMixedSettings() {
        for key in ["NSAllowsArbitraryLoadsInWebContent", "NSAllowsArbitraryLoadsForMedia", "NSAllowsLocalNetworking"] {
            for value in [true, false] {
                let ats: [String: Any] = ["NSAllowsArbitraryLoads": true, key: value]
                XCTAssertFalse(CapgoUpdater.atsAllowsCleartext(host: "updates.example.com", ats: ats), "\(key)=\(value)")
            }
        }
        // An exception domain without insecure HTTP keeps TLS required under arbitrary loads.
        let strictDomain: [String: Any] = [
            "NSAllowsArbitraryLoads": true,
            "NSExceptionDomains": ["example.com": ["NSIncludesSubdomains": true, "NSExceptionRequiresForwardSecrecy": false]]
        ]
        XCTAssertFalse(CapgoUpdater.atsAllowsCleartext(host: "updates.example.com", ats: strictDomain))
        XCTAssertTrue(CapgoUpdater.atsAllowsCleartext(host: "updates.example.org", ats: strictDomain))
        // The most specific exception domain wins.
        let nested: [String: Any] = [
            "NSExceptionDomains": [
                "example.com": ["NSIncludesSubdomains": true, "NSExceptionAllowsInsecureHTTPLoads": true],
                "secure.example.com": ["NSIncludesSubdomains": true]
            ]
        ]
        XCTAssertTrue(CapgoUpdater.atsAllowsCleartext(host: "cdn.example.com", ats: nested))
        XCTAssertFalse(CapgoUpdater.atsAllowsCleartext(host: "api.secure.example.com", ats: nested))
        // An exact domain entry applies without NSIncludesSubdomains; subdomains do not.
        let exact: [String: Any] = ["NSExceptionDomains": ["example.com": ["NSExceptionAllowsInsecureHTTPLoads": true]]]
        XCTAssertTrue(CapgoUpdater.atsAllowsCleartext(host: "example.com", ats: exact))
        XCTAssertFalse(CapgoUpdater.atsAllowsCleartext(host: "updates.example.com", ats: exact))
        // IPs: arbitrary loads only when no fine-grained key is present.
        XCTAssertTrue(CapgoUpdater.atsAllowsCleartext(host: "1.2.3.4", ats: ["NSAllowsArbitraryLoads": true]))
        XCTAssertFalse(CapgoUpdater.atsAllowsCleartext(host: "1.2.3.4", ats: ["NSAllowsArbitraryLoads": true, "NSAllowsArbitraryLoadsForMedia": true]))
    }
}
