import Capacitor
import XCTest
@testable import CapacitorUpdaterPlugin

private final class ChangingController: CAPBridgeViewController {
    var reads = 0

    override func instanceDescriptor() -> InstanceDescriptor {
        reads += 1
        let descriptor = InstanceDescriptor()
        descriptor.warnings = []
        descriptor.serverURL = reads.isMultiple(of: 2) ? nil : "https://example.org"
        return descriptor
    }
}

final class BundledServerURLTests: XCTestCase {
    @MainActor
    func testRepeatedForegroundChecksPreserveRawPresenceUntilReload() {
        let snapshot = BundledServerURL()
        let bridge = NSObject()
        let controller = CAPBridgeViewController()
        let descriptor = InstanceDescriptor()
        descriptor.warnings = []
        for url in ["", "http://[", "https://example.org", nil] {
            descriptor.serverURL = url
            snapshot.record(bridge: bridge, controller: controller, descriptor: descriptor)
            descriptor.serverURL = url == nil ? "changed" : nil
            for _ in 0..<33 {
                XCTAssertEqual(snapshot.isConfigured(bridge: bridge, controller: controller), url != nil)
                XCTAssertEqual(snapshot.isConfigured(bridge: bridge, controller: controller), url != nil)
            }
        }
    }

    @MainActor
    func testSubclassReadsRemainLive() {
        let snapshot = BundledServerURL()
        let bridge = NSObject()
        let controller = ChangingController()
        snapshot.record(bridge: bridge, controller: controller, descriptor: controller.instanceDescriptor())
        XCTAssertFalse(snapshot.isConfigured(bridge: bridge, controller: controller))
        XCTAssertTrue(snapshot.isConfigured(bridge: bridge, controller: controller))
        XCTAssertEqual(controller.reads, 3)
    }

    @MainActor
    func testOnlySuccessfulLoadWithMatchingLiveOwnersCanHit() {
        let snapshot = BundledServerURL()
        weak var weakBridge: NSObject?
        weak var weakController: CAPBridgeViewController?
        autoreleasepool {
            let bridge = NSObject()
            let controller = CAPBridgeViewController()
            weakBridge = bridge
            weakController = controller
            let descriptor = controller.instanceDescriptor()
            let actual = descriptor.serverURL != nil
            descriptor.serverURL = actual ? nil : "https://example.org"
            descriptor.warnings = []
            snapshot.record(bridge: bridge, controller: controller, descriptor: descriptor)
            XCTAssertEqual(snapshot.isConfigured(bridge: bridge, controller: controller), !actual)
            XCTAssertFalse(snapshot.isConfigured(bridge: nil, controller: controller))
            XCTAssertFalse(snapshot.isConfigured(bridge: bridge, controller: nil))
            XCTAssertEqual(snapshot.isConfigured(bridge: NSObject(), controller: controller), actual)
            XCTAssertEqual(snapshot.isConfigured(bridge: bridge, controller: CAPBridgeViewController()), actual)
            for warning in [InstanceWarning.invalidFile, .missingFile] {
                descriptor.warnings = warning
                snapshot.record(bridge: bridge, controller: controller, descriptor: descriptor)
                XCTAssertEqual(snapshot.isConfigured(bridge: bridge, controller: controller), actual)
            }
            descriptor.warnings = []
            snapshot.record(bridge: bridge, controller: controller, descriptor: descriptor)
        }
        XCTAssertNil(weakBridge)
        XCTAssertNil(weakController)
    }
}
