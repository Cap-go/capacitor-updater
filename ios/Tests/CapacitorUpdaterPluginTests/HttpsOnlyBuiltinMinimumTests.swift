import XCTest
@testable import CapacitorUpdaterPlugin

/// `httpsOnly` and `builtinMinimum` download gates.
final class HttpsOnlyBuiltinMinimumTests: XCTestCase {
    private final class StatsTrackingCapgoUpdater: CapgoUpdater {
        var sentStatsActions: [String] = []

        override func sendStats(action: String, versionName: String? = nil, oldVersionName: String? = "") {
            sentStatsActions.append(action)
        }
    }

    private func makeUpdater() -> StatsTrackingCapgoUpdater {
        let updater = StatsTrackingCapgoUpdater()
        updater.setLogger(Logger(withTag: "HttpsOnlyBuiltinMinimumTests", options: Logger.Options(level: .silent)))
        return updater
    }

    func testDefaultsAreHttpsOnlyOnAndBuiltinMinimumOff() throws {
        let updater = makeUpdater()
        XCTAssertTrue(updater.httpsOnly)
        XCTAssertFalse(updater.builtinMinimum)
        XCTAssertTrue(RedirectPolicyDelegate().httpsOnly)
        updater.versionBuild = "2.0.0"
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("1.0.0"))
        XCTAssertNotNil(updater.checkAllowedScheme(try XCTUnwrap(URL(string: "http://example.com/a.zip"))))
        XCTAssertTrue(updater.sentStatsActions.isEmpty)
    }

    // MARK: - builtinMinimum

    func testLeadingPlusCannotBypassFloor() throws {
        let updater = makeUpdater()
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        for label in ["+1.2.0", "+1.2.0+build", "1.2.0+build"] {
            XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin(label), label) {
                XCTAssertEqual(($0 as NSError).code, 8)
            }
        }
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("2.0.0+build"))
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("+2.0.0"))
    }

    func testEmbeddedSpacesCannotRaiseFloorVersion() throws {
        let updater = makeUpdater()
        updater.versionBuild = "10.0.0"
        updater.builtinMinimum = true
        let previous = updater.captureResetState()
        defer { updater.restoreResetState(previous) }
        let url = try XCTUnwrap(URL(string: "http://example.invalid/update.zip"))
        for space in ["\u{2003}", "\u{00A0}", "\u{202F}"] {
            let version = "1\(space)2.0.0"
            XCTAssertEqual(CapgoSemanticVersion.compareNumericCore(version, "1.0.0"), .orderedSame)
            XCTAssertEqual(CapgoSemanticVersion.compareNumericCore("10.1\(space)2.0", "10.2.0"), .orderedAscending)
            XCTAssertThrowsError(try updater.downloadVerified(url: url, version: version, sessionKey: "", expectedChecksum: "abc")) {
                XCTAssertEqual(($0 as NSError).code, 8)
            }
            let id = String(UUID().uuidString.prefix(8)) + "03"
            let directory = try updater.getBundleDirectory(id: id)
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            defer {
                updater.saveBundleInfo(id: id, bundle: nil)
                try? FileManager.default.removeItem(at: directory)
            }
            try Data("bundle".utf8).write(to: directory.appendingPathComponent("index.html"))
            let bundle = BundleInfo(id: id, version: version, status: .SUCCESS, downloaded: Date(), checksum: "x")
            XCTAssertTrue(updater.saveBundleInfo(id: id, bundle: bundle))
            XCTAssertFalse(updater.set(id: id))
            XCTAssertEqual(updater.captureResetState().currentBundlePath, previous.currentBundlePath)
        }
    }

    func testFloorRejectsWhitespaceAroundVersionDelimiters() throws {
        let updater = makeUpdater()
        updater.versionBuild = "2.0.0"
        updater.builtinMinimum = true
        let previous = updater.captureResetState()
        defer { updater.restoreResetState(previous) }
        let url = try XCTUnwrap(URL(string: "http://example.invalid/update.zip"))
        let labels = [
            "1 .2.0", "1. 2.0", "1\u{2003}.2.0", "1.\u{00A0}2.0",
            "1.2.0\u{202F}-rc", "1.2.0-\u{2003}rc", "\u{00A0}1.2.0", "1.2.0\u{202F}", "1.2.0\u{2003}+build"
        ]
        for version in labels {
            XCTAssertThrowsError(try updater.downloadVerified(url: url, version: version, sessionKey: "", expectedChecksum: "abc")) {
                XCTAssertEqual(($0 as NSError).code, 8, version)
            }
            let id = String(UUID().uuidString.prefix(10))
            let directory = try updater.getBundleDirectory(id: id)
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            defer {
                updater.saveBundleInfo(id: id, bundle: nil)
                try? FileManager.default.removeItem(at: directory)
            }
            try Data("bundle".utf8).write(to: directory.appendingPathComponent("index.html"))
            let bundle = BundleInfo(id: id, version: version, status: .SUCCESS, downloaded: Date(), checksum: "x")
            XCTAssertTrue(updater.saveBundleInfo(id: id, bundle: bundle))
            XCTAssertFalse(updater.set(id: id), version)
            XCTAssertEqual(updater.captureResetState().currentBundlePath, previous.currentBundlePath, version)
        }
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("1 f2a9c1"))
    }

    func testStoredBundleBelowMinimumCannotBeStagedOrActivated() throws {
        let updater = makeUpdater()
        let previous = updater.captureResetState()
        let id = String(UUID().uuidString.prefix(8)) + "02"
        let directory = try updater.getBundleDirectory(id: id)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer {
            updater.restoreResetState(previous)
            updater.saveBundleInfo(id: id, bundle: nil)
            try? FileManager.default.removeItem(at: directory)
        }
        try Data("bundle".utf8).write(to: directory.appendingPathComponent("index.html"))
        let bundle = BundleInfo(id: id, version: "1.9.9", status: .SUCCESS, downloaded: Date(), checksum: "x")
        XCTAssertTrue(updater.saveBundleInfo(id: id, bundle: bundle))
        XCTAssertTrue(updater.setNextBundle(next: id))
        updater.versionBuild = "2.0.0"
        updater.builtinMinimum = true
        XCTAssertTrue(updater.setNextBundle(next: id))
        XCTAssertFalse(updater.stagePendingReload(bundle: bundle))
        XCTAssertFalse(updater.set(id: id))
        XCTAssertEqual(updater.captureResetState().nextBundleId, id)
        XCTAssertEqual(updater.captureResetState().currentBundlePath, previous.currentBundlePath)
    }

    func testBuiltinMinimumSkipsDigitPrefixedIdentifiers() {
        let updater = makeUpdater()
        updater.builtinMinimum = true
        updater.versionBuild = "10.0.0"
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("3f2a9c1"))
        XCTAssertTrue(updater.sentStatsActions.isEmpty)
    }

    func testLeadingPlusNativeVersionEnforcesFloor() {
        let updater = makeUpdater()
        updater.builtinMinimum = true
        for native in ["+2.0.0", "+2.0.0+build", "2.0.0+build"] {
            updater.versionBuild = native
            updater.sentStatsActions.removeAll()
            XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"), native) {
                XCTAssertEqual(($0 as NSError).code, 8)
            }
            XCTAssertEqual(updater.sentStatsActions, ["version_below_native"], native)
            XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("2.0.0+build"))
        }
    }

    func testBuiltinMinimumSkipsEmptyNumericCore() {
        let updater = makeUpdater()
        updater.builtinMinimum = true
        updater.versionBuild = "+"
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        XCTAssertTrue(updater.sentStatsActions.isEmpty)
    }

    func testBuiltinMinimumComparesComponentsBeyondIntRange() {
        let updater = makeUpdater()
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9223372036854775808.0")) { error in
            XCTAssertEqual(
                (error as NSError).localizedDescription,
                "Bundle version 1.9223372036854775808.0 is below native version 2.0.0 (builtinMinimum)"
            )
        }
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("9223372036854775808.0.0"))
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("002.0.0"))
        updater.versionBuild = "1.0.0"
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("1.9223372036854775808.0"))
        XCTAssertEqual(updater.sentStatsActions, ["version_below_native"])
    }

    func testBuiltinMinimumRejectsVersionBelowNative() throws {
        let updater = makeUpdater()
        updater.builtinMinimum = true
        updater.versionBuild = "2.0.0"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9")) { error in
            XCTAssertEqual((error as NSError).code, 8)
            XCTAssertEqual(
                (error as NSError).localizedDescription,
                "Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum)"
            )
        }
        XCTAssertEqual(updater.sentStatsActions, ["version_below_native"])
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("2.0.0"))
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("2.0.1"))
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("2.0.0-beta.1"))
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9-rc.1"))
        // Dotted build metadata must not disable the floor.
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9+build.42"))
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("2.0.0+build.42"))
        updater.versionBuild = "2.0.0+ci.7"
        XCTAssertThrowsError(try updater.requireVersionNotBelowBuiltin("1.9.9"))
        // Unparseable versions never block.
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("builtin"))
        updater.versionBuild = "not-a-version"
        XCTAssertNoThrow(try updater.requireVersionNotBelowBuiltin("0.0.1"))
    }

    func testBuiltinMinimumGatesDownloadBeforeNetwork() throws {
        let updater = makeUpdater()
        updater.builtinMinimum = true
        updater.versionBuild = "3.0.0"
        let url = try XCTUnwrap(URL(string: "https://example.com/update.zip"))
        XCTAssertThrowsError(
            try updater.downloadVerified(url: url, version: "2.0.0", sessionKey: "", expectedChecksum: "abc")
        ) { error in
            XCTAssertEqual((error as NSError).code, 8)
        }
        let manifest = [
            ManifestEntry(file_name: "index.html", file_hash: "00", download_url: "https://example.com/f")
        ]
        XCTAssertThrowsError(
            try updater.downloadManifest(manifest: manifest, version: "2.0.0", sessionKey: "")
        ) { error in
            XCTAssertEqual((error as NSError).code, 8)
        }
    }

    // MARK: - httpsOnly

    func testHttpsOnlyRejectsPlainHttpBeforeNetwork() throws {
        let updater = makeUpdater()
        updater.httpsOnly = true
        let httpUrl = try XCTUnwrap(URL(string: "http://example.com/update.zip"))
        XCTAssertThrowsError(
            try updater.downloadVerified(url: httpUrl, version: "1.0.0", sessionKey: "", expectedChecksum: "abc")
        ) { error in
            XCTAssertEqual(
                (error as NSError).localizedDescription,
                "httpsOnly is enabled and http://example.com/update.zip is not https"
            )
        }
        let manifest = [
            ManifestEntry(file_name: "index.html", file_hash: "00", download_url: "http://example.com/f")
        ]
        XCTAssertThrowsError(
            try updater.downloadManifest(manifest: manifest, version: "1.0.0", sessionKey: "")
        ) { error in
            XCTAssertEqual((error as NSError).code, 7)
        }

        let done = expectation(description: "raw task rejected")
        var request = URLRequest(url: try XCTUnwrap(URL(string: "http://127.0.0.1:1/updates")))
        request.timeoutInterval = 1
        updater.startRawDataTask(request) { data, _, error in
            XCTAssertNil(data)
            XCTAssertEqual((error as NSError?)?.code, 7)
            done.fulfill()
        }
        wait(for: [done], timeout: 5)

        updater.httpsOnly = false
        XCTAssertNil(updater.checkAllowedScheme(httpUrl))
    }

    func testHttpsOnlyBlocksRedirectToHttpEvenWhenDowngradeAllowed() throws {
        let delegate = RedirectPolicyDelegate()
        delegate.allowHttpsToHttpRedirect = true
        delegate.httpsOnly = true
        var blocked = false
        delegate.onBlockedRedirect = { _, _ in blocked = true }
        let session = URLSession(configuration: .ephemeral)
        let task = session.dataTask(with: try XCTUnwrap(URL(string: "https://example.com/a")))
        let sourceUrl = try XCTUnwrap(URL(string: "https://example.com/a"))
        let response = try XCTUnwrap(
            HTTPURLResponse(url: sourceUrl, statusCode: 302, httpVersion: nil, headerFields: nil)
        )
        let httpRequest = URLRequest(url: try XCTUnwrap(URL(string: "http://example.com/b")))
        let placeholder = try XCTUnwrap(URL(string: "https://placeholder"))
        var forwarded: URLRequest? = URLRequest(url: placeholder)
        delegate.urlSession(session, task: task, willPerformHTTPRedirection: response, newRequest: httpRequest) {
            forwarded = $0
        }
        XCTAssertNil(forwarded)
        XCTAssertTrue(blocked)

        delegate.httpsOnly = false
        blocked = false
        delegate.urlSession(session, task: task, willPerformHTTPRedirection: response, newRequest: httpRequest) {
            forwarded = $0
        }
        XCTAssertNotNil(forwarded)
        XCTAssertFalse(blocked)
    }
}
