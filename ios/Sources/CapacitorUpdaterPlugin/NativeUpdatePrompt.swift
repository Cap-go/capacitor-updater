import Foundation
import UIKit

final class NativeUpdatePromptCoordinator {
    static let lastNativeVersionDefaultsKey = "CapacitorUpdater.nativeUpdatePromptLastNativeVersion"
    static let lastShownMsDefaultsKey = "CapacitorUpdater.nativeUpdatePromptLastShownMs"

    private static let stateLock = NSLock()
    private static var sessionShownNativeVersions = Set<String>()
    private static var activePresentationToken: UUID?
    private static var isAwaitingPresentation = false
    private static weak var activeAlertController: UIAlertController?

    static var isAlertPresentedCheck: (UIAlertController) -> Bool = { alert in
        alert.presentingViewController != nil || alert.isBeingPresented
    }

    static func resetSessionStateForTesting() {
        stateLock.lock()
        sessionShownNativeVersions.removeAll()
        clearPresentationLocked()
        isAlertPresentedCheck = { alert in
            alert.presentingViewController != nil || alert.isBeingPresented
        }
        stateLock.unlock()
    }

    static var isPresentationReservedForTesting: Bool {
        if Thread.isMainThread {
            reconcileActiveAlertOnMain()
        }
        stateLock.lock()
        defer { stateLock.unlock() }
        return isPresentationActiveLocked()
    }

    private static func clearPresentationLocked(matching token: UUID? = nil) {
        guard token == nil || activePresentationToken == token else {
            return
        }
        activePresentationToken = nil
        isAwaitingPresentation = false
        activeAlertController = nil
    }

    private static func clearPresentationInFlight(matching token: UUID? = nil) {
        stateLock.lock()
        clearPresentationLocked(matching: token)
        stateLock.unlock()
    }

    private static func reconcileActiveAlertOnMain() {
        dispatchPrecondition(condition: .onQueue(.main))
        stateLock.lock()
        let token = activePresentationToken
        let awaiting = isAwaitingPresentation
        let alert = activeAlertController
        stateLock.unlock()

        guard let token, !awaiting else {
            return
        }
        guard let alert else {
            clearPresentationInFlight(matching: token)
            return
        }
        if !isAlertPresentedCheck(alert) {
            clearPresentationInFlight(matching: token)
        }
    }

    private static func isPresentationActiveLocked() -> Bool {
        guard activePresentationToken != nil else {
            return false
        }
        if isAwaitingPresentation {
            return true
        }
        if activeAlertController != nil {
            return true
        }
        clearPresentationLocked()
        return false
    }

    private let enabled: Bool
    private let onStoreCheck: Bool
    private let title: String?
    private let message: String?
    private let updateButton: String?
    private let laterButton: String?
    private let countryFilter: String?
    private let cooldownMs: TimeInterval
    private weak var plugin: CapacitorUpdaterPlugin?

    convenience init(plugin: CapacitorUpdaterPlugin) {
        let config = plugin.getConfig()
        self.init(
            plugin: plugin,
            enabled: config.getBoolean("nativeUpdatePrompt", false),
            onStoreCheck: config.getBoolean("nativeUpdatePromptOnStoreCheck", false),
            title: config.getString("nativeUpdatePromptTitle"),
            message: config.getString("nativeUpdatePromptMessage"),
            updateButton: config.getString("nativeUpdatePromptUpdateButton"),
            laterButton: config.getString("nativeUpdatePromptLaterButton"),
            countryFilter: config.getString("nativeUpdatePromptCountry"),
            cooldownHours: config.getInt("nativeUpdatePromptCooldownHours", 24)
        )
    }

    init(
        plugin: CapacitorUpdaterPlugin?,
        enabled: Bool = false,
        onStoreCheck: Bool = false,
        title: String? = nil,
        message: String? = nil,
        updateButton: String? = nil,
        laterButton: String? = nil,
        countryFilter: String? = nil,
        cooldownHours: Int = 24
    ) {
        self.plugin = plugin
        self.enabled = enabled
        self.onStoreCheck = onStoreCheck
        self.title = title
        self.message = message
        self.updateButton = updateButton
        self.laterButton = laterButton
        self.countryFilter = countryFilter
        let normalizedCooldownHours = max(1, cooldownHours)
        self.cooldownMs = TimeInterval(normalizedCooldownHours) * 60 * 60
    }

    var isOnStoreCheckEnabled: Bool {
        enabled && onStoreCheck
    }

    static func isNativeStoreUpdateBlock(response: [String: Any]) -> Bool {
        if response["breaking"] as? Bool == true {
            return true
        }
        if response["message"] as? String == "store_update_required" {
            return true
        }
        let error = response["error"] as? String ?? ""
        return error.hasPrefix("disable_auto_update")
    }

    func maybeShowForUpdateBlock(response: [String: Any]) {
        guard enabled, Self.isNativeStoreUpdateBlock(response: response) else {
            return
        }
        scheduleShow()
    }

    func maybeShowForStoreUpdateAvailable() {
        guard isOnStoreCheckEnabled else {
            return
        }
        scheduleShow()
    }

    private func scheduleShow() {
        guard matchesCountryFilter() else {
            return
        }
        guard let plugin = plugin else {
            return
        }
        let nativeVersion = plugin.currentBuildVersionForNativeUpdatePrompt()
        guard !nativeVersion.isEmpty else {
            return
        }
        let reserveAndSchedule: () -> Void = { [weak self] in
            self?.reserveAndScheduleOnMain(nativeVersion: nativeVersion)
        }
        if Thread.isMainThread {
            reserveAndSchedule()
        } else {
            DispatchQueue.main.async(execute: reserveAndSchedule)
        }
    }

    private func reserveAndScheduleOnMain(nativeVersion: String) {
        dispatchPrecondition(condition: .onQueue(.main))
        Self.reconcileActiveAlertOnMain()

        let presentationToken = UUID()
        Self.stateLock.lock()
        let canSchedule = !Self.isPresentationActiveLocked() && shouldShowForNativeVersionLocked(nativeVersion)
        if canSchedule {
            Self.activePresentationToken = presentationToken
            Self.isAwaitingPresentation = true
            Self.activeAlertController = nil
        }
        Self.stateLock.unlock()
        guard canSchedule else {
            return
        }

        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(600)) { [weak self] in
            guard let self else {
                Self.clearPresentationInFlight(matching: presentationToken)
                return
            }
            self.showDialog(nativeVersion: nativeVersion, presentationToken: presentationToken)
        }
    }

    func shouldShowForNativeVersion(_ nativeVersion: String) -> Bool {
        Self.stateLock.lock()
        defer { Self.stateLock.unlock() }
        return shouldShowForNativeVersionLocked(nativeVersion)
    }

    private func shouldShowForNativeVersionLocked(_ nativeVersion: String) -> Bool {
        if Self.sessionShownNativeVersions.contains(nativeVersion) {
            return false
        }
        let lastVersion = UserDefaults.standard.string(forKey: Self.lastNativeVersionDefaultsKey) ?? ""
        let lastShown = UserDefaults.standard.double(forKey: Self.lastShownMsDefaultsKey)
        if nativeVersion == lastVersion, lastShown > 0 {
            let elapsed = Date().timeIntervalSince1970 - lastShown
            if elapsed >= 0 && elapsed < cooldownMs {
                return false
            }
        }
        return true
    }

    func matchesCountryFilter() -> Bool {
        guard let filter = countryFilter?.trimmingCharacters(in: .whitespacesAndNewlines), !filter.isEmpty else {
            return true
        }
        let deviceCountry = Self.currentDeviceRegionCode()
        if deviceCountry.isEmpty {
            return false
        }
        let normalizedDevice = deviceCountry.uppercased()
        return filter
            .split(separator: ",")
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() }
            .contains(normalizedDevice)
    }

    struct DialogCopy: Equatable {
        let title: String
        let message: String
        let updateButton: String
        let laterButton: String
    }

    func resolvedDialogCopy() -> DialogCopy {
        let dialogTitle = Self.trimmedNonEmpty(title) ?? "Update available"
        let dialogMessage = Self.trimmedNonEmpty(message)
            ?? "A new version of this app is available in the store. Update now to continue receiving live updates."
        let positive = Self.trimmedNonEmpty(updateButton) ?? "Update"
        let negative = Self.trimmedNonEmpty(laterButton) ?? "Not now"
        return DialogCopy(
            title: dialogTitle,
            message: dialogMessage,
            updateButton: positive,
            laterButton: negative
        )
    }

    private static func trimmedNonEmpty(_ value: String?) -> String? {
        guard let trimmed = value?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty else {
            return nil
        }
        return trimmed
    }

    private func showDialog(nativeVersion: String, presentationToken: UUID) {
        guard shouldShowForNativeVersion(nativeVersion),
              let plugin = plugin else {
            Self.clearPresentationInFlight(matching: presentationToken)
            return
        }
        guard let topVC = UIApplication.topViewController(plugin.bridge?.viewController),
              !topVC.isKind(of: UIAlertController.self) else {
            Self.clearPresentationInFlight(matching: presentationToken)
            return
        }

        _ = presentDialog(
            on: topVC,
            nativeVersion: nativeVersion,
            presentationToken: presentationToken,
            animated: true
        ) {
            plugin.openAppStoreFromNativeUpdatePrompt()
        }
    }

    @discardableResult
    func presentDialogForTesting(on host: UIViewController, nativeVersion: String) -> UIAlertController? {
        dispatchPrecondition(condition: .onQueue(.main))
        Self.reconcileActiveAlertOnMain()

        let presentationToken = UUID()
        Self.stateLock.lock()
        let canReserve = !Self.isPresentationActiveLocked() && shouldShowForNativeVersionLocked(nativeVersion)
        if canReserve {
            Self.activePresentationToken = presentationToken
            Self.isAwaitingPresentation = true
            Self.activeAlertController = nil
        }
        Self.stateLock.unlock()
        guard canReserve else {
            return nil
        }
        return presentDialog(
            on: host,
            nativeVersion: nativeVersion,
            presentationToken: presentationToken,
            animated: false,
            onUpdate: { /* Test helper omits store redirect */ }
        )
    }

    @discardableResult
    private func presentDialog(
        on host: UIViewController,
        nativeVersion: String,
        presentationToken: UUID,
        animated: Bool,
        onUpdate: @escaping () -> Void
    ) -> UIAlertController {
        let copy = resolvedDialogCopy()
        let alert = UIAlertController(title: copy.title, message: copy.message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: copy.laterButton, style: .cancel) { [weak self] _ in
            Self.clearPresentationInFlight(matching: presentationToken)
            self?.recordShown(nativeVersion: nativeVersion)
        })
        alert.addAction(UIAlertAction(title: copy.updateButton, style: .default) { [weak self] _ in
            Self.clearPresentationInFlight(matching: presentationToken)
            self?.recordShown(nativeVersion: nativeVersion)
            onUpdate()
        })

        Self.stateLock.lock()
        if Self.activePresentationToken == presentationToken {
            Self.activeAlertController = alert
            Self.isAwaitingPresentation = false
        }
        Self.stateLock.unlock()

        host.present(alert, animated: animated) {
            if !Self.isAlertPresentedCheck(alert) {
                Self.clearPresentationInFlight(matching: presentationToken)
            }
        }
        return alert
    }

    func recordShown(nativeVersion: String) {
        Self.stateLock.lock()
        Self.sessionShownNativeVersions.insert(nativeVersion)
        Self.stateLock.unlock()
        UserDefaults.standard.set(nativeVersion, forKey: Self.lastNativeVersionDefaultsKey)
        UserDefaults.standard.set(Date().timeIntervalSince1970, forKey: Self.lastShownMsDefaultsKey)
        UserDefaults.standard.synchronize()
    }

    private static func currentDeviceRegionCode() -> String {
        if #available(iOS 16, *) {
            return Locale.current.region?.identifier ?? ""
        }
        return Locale.current.regionCode ?? ""
    }
}

extension UIApplication {
    public class func topViewController(_ base: UIViewController? = nil) -> UIViewController? {
        let resolvedBase = base ?? keyWindowRootViewController
        if let nav = resolvedBase as? UINavigationController, let visible = nav.visibleViewController {
            return topViewController(visible)
        }
        if let tab = resolvedBase as? UITabBarController, let selected = tab.selectedViewController {
            return topViewController(selected)
        }
        if let presented = resolvedBase?.presentedViewController {
            return topViewController(presented)
        }
        return resolvedBase
    }

    private static var keyWindowRootViewController: UIViewController? {
        let scenes = shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let foregroundScenes = scenes.filter { $0.activationState == .foregroundActive }
        let candidates = foregroundScenes.isEmpty ? scenes : foregroundScenes
        let window = candidates.flatMap(\.windows).first(where: \.isKeyWindow) ?? candidates.first?.windows.first
        return window?.rootViewController
    }
}
