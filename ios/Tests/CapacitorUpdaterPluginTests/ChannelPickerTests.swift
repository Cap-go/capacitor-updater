#if CAPGO_UPDATER_SHAKE_MENU
import UIKit
import XCTest
@testable import CapacitorUpdaterPlugin

final class ChannelPickerTests: XCTestCase {
    @MainActor
    func testOnlyValidNamesCountTowardsMore() {
        let invalid: [[String: Any]] = [[:], ["name": NSNull()], ["name": 1], ["name": false], ["name": ["x"]]]
        for rows in [[], invalid] {
            let options = UIWindow.channelPickerOptions(rows)
            XCTAssertTrue(options.names.isEmpty)
            XCTAssertFalse(options.hasMore)
        }

        let names = ["beta", "beta", "", "alpha", "stable"]
        var rows = names.flatMap { invalid + [["name": $0]] } + invalid
        let five = UIWindow.channelPickerOptions(rows)
        XCTAssertEqual(five.names, names)
        XCTAssertFalse(five.hasMore)

        rows.append(["name": "sixth"])
        let six = UIWindow.channelPickerOptions(rows)
        XCTAssertEqual(six.names, names)
        XCTAssertTrue(six.hasMore)
    }

    @MainActor
    func testLargeAccountKeepsFirstFiveNamesInOrder() {
        let rows: [[String: Any]] = (0..<10_000).map { ["name": "channel-\($0)"] }
        let options = UIWindow.channelPickerOptions(rows)
        XCTAssertEqual(options.names, ["channel-0", "channel-1", "channel-2", "channel-3", "channel-4"])
        XCTAssertTrue(options.hasMore)
    }
}
#endif
