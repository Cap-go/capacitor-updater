import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class ManifestCacheCleanupTests: XCTestCase {
    func testCleanupRemovesOnlyVisibleStaleMatchesAtCacheRoot() throws {
        let manager = FileManager.default
        let cache = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        let nested = cache.appendingPathComponent("nested", isDirectory: true)
        try manager.createDirectory(at: nested, withIntermediateDirectories: true)
        defer { try? manager.removeItem(at: cache) }

        let cutoff = Date(timeIntervalSince1970: 1_700_000_000)
        let stale = ["partial_old.tmp", "work_é.js", "capgo-br-old.tmp", "package_old.tmp", "update_old.dat"]
        let preserved = ["partial_old.tmp.bak", ".partial_old.tmp", "nested/partial_old.tmp",
                         "partial_hidden.tmp", String(repeating: "a", count: 64) + "_app.js"]
        for name in stale + preserved + ["partial_boundary.tmp", "partial_fresh.tmp"] {
            var url = cache.appendingPathComponent(name)
            try Data().write(to: url)
            if name == "partial_hidden.tmp" {
                var values = URLResourceValues()
                values.isHidden = true
                try url.setResourceValues(values)
            }
            if name != "partial_fresh.tmp" {
                let date = name == "partial_boundary.tmp" ? cutoff : cutoff.addingTimeInterval(-1)
                try manager.setAttributes([.modificationDate: date], ofItemAtPath: url.path)
            }
        }

        CapgoUpdater.cleanupOldManifestPartials(in: cache, cutoff: cutoff)

        for name in stale {
            XCTAssertFalse(manager.fileExists(atPath: cache.appendingPathComponent(name).path), name)
        }
        for name in preserved + ["partial_boundary.tmp", "partial_fresh.tmp"] {
            XCTAssertTrue(manager.fileExists(atPath: cache.appendingPathComponent(name).path), name)
        }
    }

    func testCleanupPreservesMatchingDirectoriesAndSymlinks() throws {
        let manager = FileManager.default
        let cache = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        let directory = cache.appendingPathComponent("work_assets", isDirectory: true)
        try manager.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? manager.removeItem(at: cache) }

        let child = directory.appendingPathComponent("index.html")
        let link = cache.appendingPathComponent("partial_link.tmp")
        try Data().write(to: child)
        try manager.createSymbolicLink(at: link, withDestinationURL: child)

        // All entries predate this cutoff, including the link itself.
        CapgoUpdater.cleanupOldManifestPartials(in: cache, cutoff: .distantFuture)

        XCTAssertTrue(manager.fileExists(atPath: child.path))
        XCTAssertEqual(try manager.destinationOfSymbolicLink(atPath: link.path), child.path)
    }
}
