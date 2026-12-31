import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class DownloadDirectoryCleanupTests: XCTestCase {
    func testPreflightRequiresEveryNameToBeAllowed() throws {
        let manager = FileManager.default
        let root = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        let names: Set<String> = ["first", "café", "last"]
        func allowed(_ ids: Set<String>, thread: Thread? = nil) -> Bool {
            CapgoUpdater.allDownloadNamesAllowed(in: root, allowedIds: ids, threadToCheck: thread)
        }

        XCTAssertFalse(allowed(names))
        try manager.createDirectory(at: root, withIntermediateDirectories: false)
        defer { try? manager.removeItem(at: root) }
        XCTAssertTrue(allowed([]))
        for name in names {
            try manager.createDirectory(at: root.appendingPathComponent(name), withIntermediateDirectories: false)
        }
        XCTAssertTrue(allowed(["first", "cafe\u{301}", "last"]))
        XCTAssertTrue(allowed(names.union([BundleInfo.ID_BUILTIN])))
        for name in names {
            let missing = names.subtracting([name])
            XCTAssertFalse(allowed(missing))
            XCTAssertFalse(allowed(missing.union([BundleInfo.ID_BUILTIN])))
            XCTAssertFalse(allowed(missing.union(["absent"])))
        }
        let cancelled = Thread {
            // The test only reads the cancellation flag and never starts this thread.
        }
        cancelled.cancel()
        XCTAssertFalse(allowed(names, thread: cancelled))
        XCTAssertEqual(Set(try manager.contentsOfDirectory(atPath: root.path)), names)
    }

    func testUnknownEntriesDeferToFoundationWithoutTouchingTargets() throws {
        let manager = FileManager.default
        let root = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try manager.createDirectory(at: root, withIntermediateDirectories: false)
        defer { try? manager.removeItem(at: root) }
        let target = root.appendingPathComponent("protected")
        try manager.createDirectory(at: target, withIntermediateDirectories: false)
        let link = root.appendingPathComponent("alias")
        try manager.createSymbolicLink(at: link, withDestinationURL: target)
        XCTAssertFalse(CapgoUpdater.allDownloadNamesAllowed(in: root, allowedIds: ["protected"], threadToCheck: nil))
        XCTAssertTrue(CapgoUpdater.allDownloadNamesAllowed(in: root, allowedIds: ["protected", "alias"], threadToCheck: nil))

        try Data().write(to: root.appendingPathComponent(".hidden"))
        XCTAssertFalse(CapgoUpdater.allDownloadNamesAllowed(in: root, allowedIds: ["protected", "alias"], threadToCheck: nil))
        XCTAssertEqual(try manager.destinationOfSymbolicLink(atPath: link.path), target.path)
        XCTAssertTrue(manager.fileExists(atPath: target.path))
    }
}
