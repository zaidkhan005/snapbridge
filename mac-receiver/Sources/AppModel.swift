import AppKit
import Combine
import Foundation
import Network
import ServiceManagement

/// Result of the Local Network permission check.
enum LocalNetworkPermission: Equatable {
    case checking
    case allowed
    case denied
    case unknown
}

/// One phone shown in the window's device list.
struct PhoneOption: Identifiable, Equatable {
    let id: String
    let name: String
}

/// Shared state between the receiver and the main window.
final class AppModel: ObservableObject {
    @Published var addressText: String = "Checking..."
    @Published var permission: LocalNetworkPermission = .checking
    @Published var launchAtLogin: Bool = false
    @Published var launchAtLoginNote: String?
    @Published var macName: String = DeviceStore.macName
    @Published var phones: [PhoneOption] = DeviceStore.knownPhones.map { PhoneOption(id: $0.id, name: $0.name) }
    @Published var selectedPhoneId: String? = DeviceStore.selectedPhoneId
    @Published var pairingCode: String = PairingStore.code

    var selectedPhoneName: String? {
        phones.first { $0.id == selectedPhoneId }?.name
    }

    private var browser: NWBrowser?
    private let browserQueue = DispatchQueue(label: "com.snapbridge.permission")

    init() {
        refreshLaunchAtLoginStatus()
        refreshPermission(showChecking: true)

        // Re-check when the user comes back from System Settings.
        NotificationCenter.default.addObserver(
            forName: NSApplication.didBecomeActiveNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            self?.refreshPermission(showChecking: false)
            self?.refreshLaunchAtLoginStatus()
        }
    }

    // MARK: - Local Network permission

    /// Browsing Bonjour needs Local Network access. If macOS blocks it, the
    /// browser reports a permission error instead of becoming ready.
    func refreshPermission(showChecking: Bool) {
        if showChecking {
            permission = .checking
        }

        browser?.cancel()
        browser = nil

        let parameters = NWParameters()
        parameters.includePeerToPeer = false
        let newBrowser = NWBrowser(
            for: .bonjour(type: bonjourServiceType, domain: nil),
            using: parameters
        )
        browser = newBrowser

        newBrowser.stateUpdateHandler = { [weak self, weak newBrowser] state in
            guard let self, let newBrowser, self.browser === newBrowser else { return }

            switch state {
            case .ready:
                self.finishPermission(.allowed, browser: newBrowser)
            case .failed(let error):
                self.finishPermission(Self.result(for: error), browser: newBrowser)
            case .waiting(let error):
                if Self.result(for: error) == .denied {
                    self.finishPermission(.denied, browser: newBrowser)
                }
            default:
                break
            }
        }
        newBrowser.start(queue: browserQueue)

        // If macOS gives no clear answer in time, fall back to "unknown".
        browserQueue.asyncAfter(deadline: .now() + 4) { [weak self, weak newBrowser] in
            guard let self, let newBrowser, self.browser === newBrowser else { return }
            self.finishPermission(.unknown, browser: newBrowser)
        }
    }

    private static func result(for error: NWError) -> LocalNetworkPermission {
        switch error {
        case .posix(let code):
            if code == .EACCES || code == .EPERM { return .denied }
            return .unknown
        case .dns(let code):
            // kDNSServiceErr_PolicyDenied: the system blocked the request.
            if Int(code) == -65570 { return .denied }
            return .unknown
        default:
            return .unknown
        }
    }

    private func finishPermission(_ result: LocalNetworkPermission, browser finished: NWBrowser) {
        guard browser === finished else { return }
        browser = nil
        finished.stateUpdateHandler = nil
        finished.cancel()

        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if result == .unknown && self.permission != .checking {
                return
            }
            self.permission = result
        }
    }

    // MARK: - Devices

    /// Remembers a phone that sent a photo. If no phone is chosen yet, this
    /// phone becomes the chosen one.
    func rememberPhone(_ phone: PhoneIdentity, selectIfNone: Bool) {
        guard phone.isValid else { return }
        let list = DeviceStore.rememberPhone(phone)
        phones = list.map { PhoneOption(id: $0.id, name: $0.name) }
        if selectedPhoneId == nil && selectIfNone {
            DeviceStore.saveSelectedPhoneId(phone.id)
            selectedPhoneId = phone.id
        }
    }

    /// Chooses a phone and saves it. Also used when the phone selects this Mac
    /// on its own screen, so the choice is shared between both apps.
    func selectPhone(_ phone: PhoneIdentity) {
        guard phone.isValid else { return }
        let list = DeviceStore.rememberPhone(phone)
        phones = list.map { PhoneOption(id: $0.id, name: $0.name) }
        DeviceStore.saveSelectedPhoneId(phone.id)
        selectedPhoneId = phone.id
    }

    /// Chooses a phone by id from the window, or clears the choice with nil.
    func selectPhone(id: String?) {
        DeviceStore.saveSelectedPhoneId(id)
        selectedPhoneId = id
    }

    // MARK: - Pairing

    /// Makes a new 6-digit pairing code. Phones that are already paired keep working.
    func newPairingCode() {
        pairingCode = PairingStore.newCode()
    }

    // MARK: - Open at login

    func setLaunchAtLogin(_ enabled: Bool) {
        do {
            if enabled {
                try SMAppService.mainApp.register()
            } else {
                try SMAppService.mainApp.unregister()
            }
            launchAtLoginNote = nil
        } catch {
            launchAtLoginNote = "Could not change this setting: \(error.localizedDescription)"
        }

        launchAtLogin = (SMAppService.mainApp.status == .enabled)
        if launchAtLoginNote == nil {
            refreshLaunchAtLoginStatus()
        }
    }

    func refreshLaunchAtLoginStatus() {
        let status = SMAppService.mainApp.status
        launchAtLogin = (status == .enabled)

        switch status {
        case .requiresApproval:
            launchAtLoginNote = "Allow SnapBridge in System Settings > General > Login Items."
        case .notFound:
            launchAtLoginNote = "Open-at-login needs SnapBridge.app. Move it to Applications and open it from there."
        default:
            launchAtLoginNote = nil
        }
    }
}
