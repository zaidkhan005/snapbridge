import Combine
import Foundation
import Network
import SwiftUI
import UIKit

struct PairingRequest: Identifiable {
    let id = UUID()
    let key: String
    let endpoint: Endpoint
    let name: String
}

enum ActiveSheet: Identifiable {
    case chooser
    case pairing(PairingRequest)

    var id: String {
        switch self {
        case .chooser: return "chooser"
        case .pairing(let request): return "pairing-\(request.id.uuidString)"
        }
    }
}

enum PillKind {
    case searching
    case connected
    case manual
    case fallback
    case error
}

enum IndicatorKind {
    case success
    case error
    case neutral
}

/// Sender state: discovery, receiver choice, pairing tokens and uploads.
/// The HTTP headers, paths and status codes match SnapBridge Shutter on Android,
/// so every SnapBridge receiver (Mac, Windows, iOS, Android) accepts them.
final class SenderModel: ObservableObject {
    let discovery = ReceiverDiscovery()
    let camera = CameraController()

    @Published private(set) var receivers: [ReceiverInfo] = []
    @Published private(set) var activeReceiver: ReceiverInfo?
    @Published var manualText: String {
        didSet { manualTextChanged() }
    }
    @Published var usingManual = false
    @Published private(set) var discoveryAvailable = true
    @Published var selectedReceiverId: String?
    @Published var sheet: ActiveSheet?
    @Published private(set) var isSending = false
    @Published private(set) var indicatorText = ""
    @Published private(set) var indicatorKind: IndicatorKind = .neutral
    @Published private(set) var indicatorVisible = false
    @Published private(set) var flashToken = 0
    @Published var pairError = ""
    @Published private(set) var isPairing = false

    let deviceId: String
    let deviceName: String

    private let defaults = UserDefaults.standard
    private var cancellables = Set<AnyCancellable>()
    private var tokens: [String: String] = [:]
    private var indicatorHideWork: DispatchWorkItem?
    private var pairingPromptedKey: String?
    private var chooserShown = false
    private var lastNotifiedKey: String?
    private var started = false
    private var manualWatcherReady = false
    private var pathMonitor: NWPathMonitor?
    private let pathQueue = DispatchQueue(label: "snapbridge.shutter.path")
    private var pathRestartWork: DispatchWorkItem?
    private var lastPathSignature = ""

    private enum Keys {
        static let deviceId = "sender_device_id"
        static let tokens = "sender_tokens"
        static let selected = "selected_receiver_id"
        static let manual = "manual_endpoint"
    }

    init() {
        let savedDeviceId = defaults.string(forKey: Keys.deviceId) ?? ""
        if !savedDeviceId.isEmpty {
            deviceId = savedDeviceId
        } else {
            let generated = String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(12)).lowercased()
            defaults.set(generated, forKey: Keys.deviceId)
            deviceId = generated
        }

        let rawName = UIDevice.current.name.trimmingCharacters(in: .whitespacesAndNewlines)
        deviceName = rawName.isEmpty ? "iPhone" : rawName

        manualText = defaults.string(forKey: Keys.manual) ?? ""
        if let data = defaults.data(forKey: Keys.tokens),
           let decoded = try? JSONDecoder().decode([String: String].self, from: data) {
            tokens = decoded
        }
        let savedSelected = defaults.string(forKey: Keys.selected) ?? ""
        selectedReceiverId = savedSelected.isEmpty ? nil : savedSelected
        usingManual = parseEndpoint(manualText) != nil
        manualWatcherReady = true

        discovery.$receivers
            .receive(on: RunLoop.main)
            .sink { [weak self] list in
                self?.receiversUpdated(list)
            }
            .store(in: &cancellables)

        discovery.$available
            .receive(on: RunLoop.main)
            .sink { [weak self] value in
                self?.discoveryAvailable = value
            }
            .store(in: &cancellables)

        // The view reads camera state through this model.
        camera.objectWillChange
            .sink { [weak self] _ in
                self?.objectWillChange.send()
            }
            .store(in: &cancellables)
    }

    // MARK: - Lifecycle

    func start() {
        camera.refreshAuthorization()
        camera.start()
        startPathMonitor()
        if !started {
            started = true
            chooserShown = false
            discovery.start()
            if !usingManual {
                pickActiveReceiver()
            }
        }
    }

    func stop() {
        if !started { return }
        started = false
        stopPathMonitor()
        discovery.stop()
        camera.stop()
    }

    // MARK: - Network changes

    private func startPathMonitor() {
        guard pathMonitor == nil else { return }
        let monitor = NWPathMonitor()
        pathMonitor = monitor
        lastPathSignature = ""
        monitor.pathUpdateHandler = { [weak self] path in
            let signature = Self.pathSignature(path)
            DispatchQueue.main.async {
                guard let self else { return }
                if self.lastPathSignature.isEmpty {
                    self.lastPathSignature = signature
                    return
                }
                if signature == self.lastPathSignature { return }
                self.lastPathSignature = signature
                // The network changed, for example Wi-Fi to the phone hotspot.
                // The receiver has a new address, so find it again.
                self.pathRestartWork?.cancel()
                let work = DispatchWorkItem { [weak self] in
                    guard let self, self.started else { return }
                    self.usingManual = false
                    self.activeReceiver = nil
                    self.discovery.stop()
                    self.discovery.start()
                }
                self.pathRestartWork = work
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.9, execute: work)
            }
        }
        monitor.start(queue: pathQueue)
    }

    private func stopPathMonitor() {
        pathRestartWork?.cancel()
        pathRestartWork = nil
        pathMonitor?.cancel()
        pathMonitor = nil
    }

    private static func pathSignature(_ path: NWPath) -> String {
        let interfaces = path.availableInterfaces
            .map { "\(Self.interfaceName($0.type)):\($0.name)" }
            .sorted()
            .joined(separator: ",")
        return "\(path.status)|\(interfaces)"
    }

    private static func interfaceName(_ type: NWInterface.InterfaceType) -> String {
        switch type {
        case .wifi: return "wifi"
        case .cellular: return "cellular"
        case .wiredEthernet: return "wired"
        case .loopback: return "loopback"
        case .other: return "other"
        @unknown default: return "unknown"
        }
    }

    // MARK: - Status text

    var manualEndpoint: Endpoint? {
        parseEndpoint(manualText)
    }

    var targetEndpoint: Endpoint? {
        if usingManual { return manualEndpoint }
        if let active = activeReceiver {
            return Endpoint(host: active.host, port: active.port)
        }
        return manualEndpoint
    }

    var pillText: String {
        if usingManual {
            if let manual = manualEndpoint { return "Manual: \(manual.display)" }
            return "Enter a valid IP:Port"
        }
        if let active = activeReceiver { return "Connected: \(active.name)" }
        if receivers.count > 1 { return "Choose your receiver (\(receivers.count) found)" }
        if let manual = manualEndpoint { return "Manual fallback: \(manual.display)" }
        let raw = manualText.trimmingCharacters(in: .whitespacesAndNewlines)
        if !raw.isEmpty { return "Enter a valid IP:Port" }
        if !discoveryAvailable { return "Discovery unavailable — enter IP:Port" }
        return "Searching for SnapBridge receivers…"
    }

    var pillKind: PillKind {
        if usingManual { return manualEndpoint != nil ? .manual : .error }
        if activeReceiver != nil { return .connected }
        if receivers.count > 1 { return .fallback }
        if manualEndpoint != nil { return .fallback }
        if !manualText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return .error }
        return .searching
    }

    // MARK: - Discovery and receiver choice

    private func receiversUpdated(_ list: [ReceiverInfo]) {
        receivers = list
        if !list.isEmpty && usingManual {
            // A receiver is visible now. Follow it automatically, for example
            // after switching to the phone hotspot.
            usingManual = false
        }
        if !usingManual {
            pickActiveReceiver()
        } else {
            refreshPairingPrompt()
        }
    }

    private func pickActiveReceiver() {
        if usingManual {
            activeReceiver = nil
            return
        }
        if let id = selectedReceiverId, let saved = receivers.first(where: { $0.id == id }) {
            setActive(saved, notify: true)
        } else if receivers.count == 1 {
            let only = receivers[0]
            setActive(only, notify: selectedReceiverId == only.id)
        } else {
            activeReceiver = nil
            if receivers.count > 1 && !chooserShown && sheet == nil {
                chooserShown = true
                sheet = .chooser
            }
        }
    }

    private func setActive(_ receiver: ReceiverInfo, notify: Bool) {
        let changed = activeReceiver?.id != receiver.id
            || activeReceiver?.host != receiver.host
            || activeReceiver?.port != receiver.port
        activeReceiver = receiver
        if changed {
            pairingPromptedKey = nil
            lastNotifiedKey = nil
        }
        if notify {
            notifySelected(receiver)
        }
        refreshPairingPrompt()
    }

    func selectReceiver(_ receiver: ReceiverInfo) {
        selectedReceiverId = receiver.id
        defaults.set(receiver.id, forKey: Keys.selected)
        usingManual = false
        chooserShown = true
        activeReceiver = receiver
        pairingPromptedKey = nil
        lastNotifiedKey = nil
        sheet = nil
        notifySelected(receiver)
        showIndicator("Selected \(receiver.name)", .neutral)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { [weak self] in
            self?.refreshPairingPrompt()
        }
    }

    func openChooser() {
        if receivers.isEmpty {
            showIndicator("No receivers found yet", .neutral)
            return
        }
        pairError = ""
        sheet = .chooser
    }

    private func manualTextChanged() {
        guard manualWatcherReady else { return }
        defaults.set(manualText, forKey: Keys.manual)
        let parsed = parseEndpoint(manualText)
        usingManual = parsed != nil
        if usingManual {
            activeReceiver = nil
        } else {
            pickActiveReceiver()
        }
    }

    func applyManual() {
        let raw = manualText.trimmingCharacters(in: .whitespacesAndNewlines)
        defaults.set(raw, forKey: Keys.manual)
        let parsed = parseEndpoint(raw)
        usingManual = true
        activeReceiver = nil
        chooserShown = true
        hideKeyboard()
        if let parsed {
            showIndicator("Using manual address \(parsed.display)", .neutral)
        } else {
            showIndicator("Enter IP:Port, for example 192.168.1.5:8765", .error)
        }
    }

    // MARK: - Pairing

    private func token(for key: String) -> String? {
        let value = tokens[key] ?? ""
        return value.isEmpty ? nil : value
    }

    /// Tokens are saved per receiver id. A token that was saved for a typed
    /// address moves to the receiver id when discovery finds the receiver at
    /// the same address.
    private func tokenForReceiver(_ receiver: ReceiverInfo) -> String? {
        if let token = token(for: receiver.id) { return token }
        let endpoint = Endpoint(host: receiver.host, port: receiver.port)
        let manualKey = "manual:\(endpoint.display)"
        guard let token = token(for: manualKey) else { return nil }
        saveToken(receiver.id, token)
        return token
    }

    private func saveToken(_ key: String, _ token: String) {
        tokens[key] = token
        persistTokens()
    }

    private func clearToken(_ key: String) {
        tokens.removeValue(forKey: key)
        persistTokens()
    }

    private func persistTokens() {
        if let data = try? JSONEncoder().encode(tokens) {
            defaults.set(data, forKey: Keys.tokens)
        }
    }

    private func receiverName(for endpoint: Endpoint, key: String) -> String {
        if let active = activeReceiver, active.id == key { return active.name }
        if let found = receivers.first(where: { $0.id == key }) { return found.name }
        return endpoint.display
    }

    private func refreshPairingPrompt() {
        guard sheet == nil, !usingManual, let active = activeReceiver else { return }
        guard tokenForReceiver(active) == nil else { return }
        guard pairingPromptedKey != active.id else { return }
        pairingPromptedKey = active.id
        sheet = .pairing(PairingRequest(
            key: active.id,
            endpoint: Endpoint(host: active.host, port: active.port),
            name: active.name
        ))
    }

    func showPairing(key: String, endpoint: Endpoint, name: String) {
        let request = PairingRequest(key: key, endpoint: endpoint, name: name)
        pairError = ""
        isPairing = false
        if sheet != nil {
            sheet = nil
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { [weak self] in
                self?.sheet = .pairing(request)
            }
        } else {
            sheet = .pairing(request)
        }
    }

    func submitPairing(code: String, request: PairingRequest) {
        let trimmed = code.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count == 6 else {
            pairError = "Type all 6 digits."
            return
        }
        guard !isPairing else { return }
        guard let url = request.endpoint.url("/pair") else {
            pairError = "Invalid receiver address"
            return
        }
        isPairing = true
        pairError = ""
        var req = makeRequest(
            url: url,
            body: Data(),
            contentType: nil,
            extraHeaders: ["X-SnapBridge-Pair-Code": trimmed]
        )
        req.timeoutInterval = 8
        URLSession.shared.dataTask(with: req) { [weak self] data, response, error in
            DispatchQueue.main.async {
                guard let self else { return }
                self.isPairing = false
                if let error {
                    self.pairError = "Send failed: \(Self.shortError(error))"
                    return
                }
                let status = (response as? HTTPURLResponse)?.statusCode ?? 0
                let token = data.flatMap { String(data: $0, encoding: .utf8) }?
                    .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                if status == 200 && !token.isEmpty {
                    self.saveToken(request.key, token)
                    self.pairingPromptedKey = nil
                    self.lastNotifiedKey = nil
                    self.sheet = nil
                    self.showIndicator("Paired with receiver", .success)
                    if let receiver = self.receivers.first(where: { $0.id == request.key }) {
                        self.notifySelected(receiver)
                    }
                } else if status == 401 {
                    self.pairError = "Wrong code. Check the code in the SnapBridge window on your receiver."
                } else {
                    self.pairError = "Send failed: receiver returned HTTP \(status)."
                }
            }
        }.resume()
    }

    private func notifySelected(_ receiver: ReceiverInfo) {
        guard lastNotifiedKey != receiver.id else { return }
        guard let token = tokenForReceiver(receiver) else { return }
        let endpoint = Endpoint(host: receiver.host, port: receiver.port)
        guard let url = endpoint.url("/select") else { return }
        lastNotifiedKey = receiver.id
        let req = makeRequest(
            url: url,
            body: Data(),
            contentType: nil,
            extraHeaders: ["X-SnapBridge-Token": token]
        )
        URLSession.shared.dataTask(with: req) { _, _, _ in }.resume()
    }

    // MARK: - Capture and upload

    func shutterPressed() {
        guard !isSending else { return }
        guard let endpoint = targetEndpoint else {
            let raw = manualText.trimmingCharacters(in: .whitespacesAndNewlines)
            showIndicator(
                raw.isEmpty ? "No receiver found. Enter IP:Port above." : "Enter IP:Port, for example 192.168.1.5:8765",
                .error
            )
            return
        }
        guard camera.authorized else {
            showIndicator("Camera permission is needed", .error)
            return
        }
        let key = receiverKey(for: endpoint)
        let resolvedToken: String?
        if !usingManual, let active = activeReceiver,
           active.host == endpoint.host, active.port == endpoint.port {
            resolvedToken = tokenForReceiver(active)
        } else {
            resolvedToken = token(for: key)
        }
        guard let token = resolvedToken else {
            showPairing(key: key, endpoint: endpoint, name: receiverName(for: endpoint, key: key))
            return
        }
        captureAndUpload(endpoint: endpoint, token: token, key: key)
    }

    private func receiverKey(for endpoint: Endpoint) -> String {
        if !usingManual, let active = activeReceiver,
           active.host == endpoint.host, active.port == endpoint.port {
            return active.id
        }
        return "manual:\(endpoint.display)"
    }

    private func captureAndUpload(endpoint: Endpoint, token: String, key: String) {
        isSending = true
        flashToken += 1
        hideKeyboard()
        showIndicator("Sending to \(endpoint.display)…", .neutral, autoHide: false)
        camera.capture { [weak self] data in
            guard let self else { return }
            guard let data, let jpeg = Self.encodeForUpload(data) else {
                self.isSending = false
                self.showIndicator("Could not process the photo", .error)
                return
            }
            self.upload(jpeg, endpoint: endpoint, token: token, key: key)
        }
    }

    private func upload(_ jpeg: Data, endpoint: Endpoint, token: String, key: String) {
        guard let url = endpoint.url("/upload") else {
            isSending = false
            showIndicator("Invalid receiver address", .error)
            return
        }
        let req = makeRequest(
            url: url,
            body: jpeg,
            contentType: "image/jpeg",
            extraHeaders: ["X-SnapBridge-Token": token]
        )
        URLSession.shared.dataTask(with: req) { [weak self] _, response, error in
            DispatchQueue.main.async {
                guard let self else { return }
                self.isSending = false
                if let error {
                    self.showIndicator("Send failed: \(Self.shortError(error))", .error)
                    return
                }
                let status = (response as? HTTPURLResponse)?.statusCode ?? 0
                if status == 200 {
                    self.showIndicator("Sent to receiver", .success)
                } else if status == 401 {
                    self.clearToken(key)
                    self.pairingPromptedKey = nil
                    self.showIndicator("Pair this device with the receiver first", .error)
                    if self.targetEndpoint == endpoint {
                        self.showPairing(
                            key: key,
                            endpoint: endpoint,
                            name: self.receiverName(for: endpoint, key: key)
                        )
                    }
                } else {
                    self.showIndicator("Send failed: receiver returned HTTP \(status)", .error)
                }
            }
        }.resume()
    }

    private func makeRequest(
        url: URL,
        body: Data,
        contentType: String?,
        extraHeaders: [String: String]
    ) -> URLRequest {
        var request = URLRequest(
            url: url,
            cachePolicy: .reloadIgnoringLocalAndRemoteCacheData,
            timeoutInterval: 8
        )
        request.httpMethod = "POST"
        request.httpBody = body
        request.setValue(deviceId, forHTTPHeaderField: "X-SnapBridge-Device-Id")
        request.setValue(encodedDeviceName, forHTTPHeaderField: "X-SnapBridge-Device-Name")
        if let contentType {
            request.setValue(contentType, forHTTPHeaderField: "Content-Type")
        }
        if body.isEmpty {
            request.setValue("0", forHTTPHeaderField: "Content-Length")
        }
        for (key, value) in extraHeaders {
            request.setValue(value, forHTTPHeaderField: key)
        }
        return request
    }

    private var encodedDeviceName: String {
        deviceName.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? "iPhone"
    }

    /// Rotates the photo pixels, caps the width at 1600 px and compresses to 85%.
    static func encodeForUpload(_ data: Data) -> Data? {
        guard let image = UIImage(data: data) else { return nil }
        let maxWidth: CGFloat = 1600
        let size = image.size
        guard size.width > 0, size.height > 0 else { return nil }
        let scale = min(1, maxWidth / size.width)
        let target = CGSize(
            width: max(1, (size.width * scale).rounded()),
            height: max(1, (size.height * scale).rounded())
        )
        let format = UIGraphicsImageRendererFormat.default()
        format.scale = 1
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(size: target, format: format)
        let normalized = renderer.image { context in
            UIColor.black.setFill()
            context.fill(CGRect(origin: .zero, size: target))
            image.draw(in: CGRect(origin: .zero, size: target))
        }
        return normalized.jpegData(compressionQuality: 0.85)
    }

    private static func shortError(_ error: Error) -> String {
        if let urlError = error as? URLError {
            switch urlError.code {
            case .timedOut: return "timeout"
            case .cannotConnectToHost: return "cannot reach receiver"
            case .cannotFindHost, .dnsLookupFailed: return "unknown host"
            case .notConnectedToInternet: return "no network"
            default: break
            }
        }
        let text = error.localizedDescription
        return text.count > 48 ? String(text.prefix(48)) : text
    }

    // MARK: - Messages

    func showIndicator(_ message: String, _ kind: IndicatorKind, autoHide: Bool = true) {
        indicatorHideWork?.cancel()
        indicatorText = message
        indicatorKind = kind
        indicatorVisible = true
        if autoHide {
            let work = DispatchWorkItem { [weak self] in
                self?.indicatorVisible = false
            }
            indicatorHideWork = work
            DispatchQueue.main.asyncAfter(deadline: .now() + 3.2, execute: work)
        }
    }

    private func hideKeyboard() {
        UIApplication.shared.sendAction(
            #selector(UIResponder.resignFirstResponder),
            to: nil,
            from: nil,
            for: nil
        )
    }
}
