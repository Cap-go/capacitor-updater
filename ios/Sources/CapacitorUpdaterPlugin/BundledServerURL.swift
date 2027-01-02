import Capacitor
import Foundation

// Capacitor 9's stock controller builds a fresh descriptor from Bundle.main.
// Preserve raw server.url presence, before normalize() or local URL synthesis.
final class BundledServerURL {
    private let lock = NSLock()
    private weak var bridge: AnyObject?
    private weak var controller: CAPBridgeViewController?
    private var configured = false

    func record(bridge: AnyObject?, controller: CAPBridgeViewController?, descriptor: InstanceDescriptor?) {
        lock.withLock {
            self.bridge = nil
            self.controller = nil
            guard let bridge, let controller, type(of: controller) == CAPBridgeViewController.self,
                  let descriptor, !descriptor.warnings.contains(.missingFile), !descriptor.warnings.contains(.invalidFile) else {
                return
            }
            self.bridge = bridge
            self.controller = controller
            configured = descriptor.serverURL != nil
        }
    }

    func isConfigured(bridge: AnyObject?, controller: CAPBridgeViewController?) -> Bool {
        guard let bridge, let controller else { return false }
        let cached: Bool? = lock.withLock {
            self.bridge === bridge && self.controller === controller ? configured : nil
        }
        // Subclasses may change the descriptor on every call. Never invoke them under the lock.
        return cached ?? (controller.instanceDescriptor().serverURL != nil)
    }
}
