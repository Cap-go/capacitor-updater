import Capacitor
import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

/// Plugin delete() removes files off Capacitor's bridge queue; calls that depend on stored bundles keep their order.
extension BundleHardeningTests {
    /// Real deletion that waits for the test before it touches anything.
    private final class HeldDeleteCapgoUpdater: CapgoUpdater {
        let deleteStarted = DispatchSemaphore(value: 0)
        let releaseDeletes = DispatchSemaphore(value: 0)

        override func delete(id: String, removeInfo: Bool) -> Bool {
            deleteStarted.signal()
            _ = releaseDeletes.wait(timeout: .now() + 20)
            // Later deletes pass straight through.
            releaseDeletes.signal()
            return super.delete(id: id, removeInfo: removeInfo)
        }

        override func sendStats(action _: String, versionName _: String? = nil, oldVersionName _: String? = "") {
            // No network in tests.
        }

        override func sendStats(action _: String, versionName _: String?, oldVersionName _: String?, metadata _: [String: String]) {
            // No network in tests.
        }
    }

    /// Answers of plugin calls, in no particular order. "" is a resolve, anything else the reject message.
    private final class PluginAnswers {
        private let lock = NSLock()
        private var messages: [String: String] = [:]
        private var payloads: [String: [String: Any]] = [:]

        func record(_ name: String, message: String, data: [String: Any]? = nil) {
            lock.lock()
            messages[name] = message
            payloads[name] = data
            lock.unlock()
        }

        func message(_ name: String) -> String? {
            lock.lock()
            defer { lock.unlock() }
            return messages[name]
        }

        func data(_ name: String) -> [String: Any]? {
            lock.lock()
            defer { lock.unlock() }
            return payloads[name]
        }
    }

    private struct DeleteFixture {
        let plugin = CapacitorUpdaterPlugin()
        let updater = HeldDeleteCapgoUpdater()
        let answers = PluginAnswers()
        // Capacitor runs every plugin's methods on one serial queue.
        let bridgeQueue = DispatchQueue(label: "test.bridge")
    }

    private func makeDeleteFixture(bundleIds: [String]) throws -> DeleteFixture {
        let fixture = DeleteFixture()
        fixture.updater.setLogger(Logger(withTag: "hardening-tests", options: Logger.Options(level: .silent)))
        fixture.plugin.implementation = fixture.updater
        for id in bundleIds {
            let assets = try fixture.updater.getBundleDirectory(id: id).appendingPathComponent("assets")
            try FileManager.default.createDirectory(at: assets, withIntermediateDirectories: true)
            try Data("<html></html>".utf8).write(to: assets.deletingLastPathComponent().appendingPathComponent("index.html"))
            try Data("x".utf8).write(to: assets.appendingPathComponent("app.js"))
            let info = BundleInfo(id: id, version: "9.0.0", status: .PENDING, downloaded: Date(), checksum: "abc")
            XCTAssertTrue(fixture.updater.saveBundleInfo(id: id, bundle: info))
        }
        addTeardownBlock {
            fixture.updater.releaseDeletes.signal()
            fixture.plugin.waitForRequestedDeletes()
            _ = fixture.updater.setNextBundle(next: nil)
            for id in bundleIds {
                _ = fixture.updater.saveBundleInfo(id: id, bundle: nil)
                if let directory = try? fixture.updater.getBundleDirectory(id: id) {
                    try? FileManager.default.removeItem(at: directory)
                }
            }
            fixture.updater.shutdown()
        }
        return fixture
    }

    /// Posts a plugin call like Capacitor does, without waiting for its answer.
    private func post(
        _ name: String,
        id: String? = nil,
        on fixture: DeleteFixture,
        method: @escaping (CapacitorUpdaterPlugin) -> (CAPPluginCall) -> Void
    ) throws -> XCTestExpectation {
        let answered = expectation(description: name)
        let options: [String: Any] = id.map { ["id": $0] } ?? [:]
        let call = try XCTUnwrap(CAPPluginCall(
            callbackId: name,
            options: options,
            success: { result, _ in
                fixture.answers.record(name, message: "", data: result?.data)
                answered.fulfill()
            },
            error: { error in
                fixture.answers.record(name, message: error?.message ?? "unknown error")
                answered.fulfill()
            }
        ))
        fixture.bridgeQueue.async { method(fixture.plugin)(call) }
        return answered
    }

    private func newBundleId() -> String {
        String(UUID().uuidString.filter { $0.isLetter || $0.isNumber }.prefix(10))
    }

    func testOtherPluginCallsDoNotWaitForAPluginDelete() throws {
        let id = newBundleId()
        let fixture = try makeDeleteFixture(bundleIds: [id])
        let deleted = try post("delete", id: id, on: fixture) { $0.delete }
        XCTAssertEqual(fixture.updater.deleteStarted.wait(timeout: .now() + 20), .success)

        let otherPlugin = expectation(description: "another plugin's call")
        fixture.bridgeQueue.async { otherPlugin.fulfill() }
        let current = try post("current", on: fixture) { $0.current }
        wait(for: [otherPlugin, current], timeout: 10)
        XCTAssertNil(fixture.answers.message("delete"), "delete() answers only once the files are gone")

        fixture.updater.releaseDeletes.signal()
        wait(for: [deleted], timeout: 20)
        XCTAssertEqual(fixture.answers.message("delete"), "")
        XCTAssertFalse(FileManager.default.fileExists(atPath: try fixture.updater.getBundleDirectory(id: id).path))
    }

    func testUnawaitedPluginDeleteKeepsTheResultsOfTheCallsBehindIt() throws {
        let (first, second) = (newBundleId(), newBundleId())
        let fixture = try makeDeleteFixture(bundleIds: [first, second])
        let answered = [
            try post("delete", id: first, on: fixture) { $0.delete },
            try post("next deleted", id: first, on: fixture) { $0.next },
            try post("list", on: fixture) { $0.list },
            try post("delete again", id: first, on: fixture) { $0.delete },
            try post("next other", id: second, on: fixture) { $0.next },
            try post("delete next", id: second, on: fixture) { $0.delete }
        ]
        XCTAssertEqual(fixture.updater.deleteStarted.wait(timeout: .now() + 20), .success)
        fixture.updater.releaseDeletes.signal()
        wait(for: answered, timeout: 20)

        let refused = "does not exist or it cannot be deleted (perhaps it is the 'next' bundle)"
        XCTAssertEqual(fixture.answers.message("delete"), "")
        XCTAssertEqual(fixture.answers.message("next deleted"), "Set next version failed. id \(first) does not exist.")
        let listed = try XCTUnwrap(fixture.answers.data("list")?["bundles"] as? [[String: String]]).compactMap { $0["id"] }
        XCTAssertFalse(listed.contains(first))
        XCTAssertTrue(listed.contains(second))
        XCTAssertEqual(fixture.answers.message("delete again"), "Delete failed, id \(first) \(refused)")
        XCTAssertEqual(fixture.answers.message("next other"), "")
        XCTAssertEqual(fixture.answers.message("delete next"), "Delete failed, id \(second) \(refused)")
        XCTAssertEqual(fixture.updater.getNextBundle()?.getId(), second)
    }

    func testPluginDeleteCutShortRejectsAndResumesOnTheNextLaunch() throws {
        let id = newBundleId()
        let fixture = try makeDeleteFixture(bundleIds: [id])
        let directory = try fixture.updater.getBundleDirectory(id: id)
        let assets = directory.appendingPathComponent("assets")
        // Files in a read-only folder cannot be removed, so the removal stops part-way.
        try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: assets.path)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: assets.path) }

        fixture.updater.releaseDeletes.signal()
        let deleted = try post("delete", id: id, on: fixture) { $0.delete }
        let next = try post("next", id: id, on: fixture) { $0.next }
        wait(for: [deleted, next], timeout: 20)
        XCTAssertEqual(
            fixture.answers.message("delete"),
            "Delete failed, id \(id) does not exist or it cannot be deleted (perhaps it is the 'next' bundle)"
        )
        XCTAssertEqual(fixture.answers.message("next"), "Set next version failed. id \(id) does not exist.")
        XCTAssertTrue(fixture.updater.getBundleInfo(id: id).isDeleting())

        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: assets.path)
        let relaunched = CapgoUpdater()
        relaunched.setLogger(Logger(withTag: "hardening-tests", options: Logger.Options(level: .silent)))
        defer { relaunched.shutdown() }
        relaunched.drainPendingDeletes()
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path))
        XCTAssertFalse(relaunched.list(raw: true).contains { $0.getId() == id })
    }
}
