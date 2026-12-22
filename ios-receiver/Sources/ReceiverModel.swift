import Combine
import Darwin
import Foundation
import Photos
import UIKit

/// Receiver state: the listener, pairing code, senders and the last photo.
/// Photos are saved to Documents, copied to the clipboard and added to Photos.
final class ReceiverModel: ObservableObject {
    @Published private(set) var isRunning = false
    @Published private(set) var pairingCode: String
    @Published private(set) var senders: [SenderRecord]
    @Published private(set) var selectedSenderId: String?
    @Published private(set) var addresses: [String]
    @Published private(set) var lastPhoto: UIImage?
    @Published private(set) var lastPhotoFrom = ""
    @Published private(set) var lastPhotoTime = ""
    @Published private(set) var photoNotice = ""

    private let server: HTTPServer
    private var started = false
    private var addressTimer: Timer?
    private var noticeWork: DispatchWorkItem?

    private static let timeFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.dateFormat = "HH:mm:ss"
        return formatter
    }()

    init() {
        pairingCode = ReceiverStore.pairingCode
        senders = ReceiverStore.knownSenders
        selectedSenderId = ReceiverStore.selectedSenderId
        addresses = Self.localIPv4Addresses()
        ReceiverStore.clearRecent()

        let server = HTTPServer()
        self.server = server
        server.isPaired = { ReceiverStore.isPaired(token: $0) }
        server.onPair = { phone, code in
            guard phone.isValid else { return nil }
            return ReceiverStore.pair(code: code)
        }
        server.onJPEG = { [weak self] jpeg, phone in
            self?.accept(jpeg: jpeg, from: phone) ?? false
        }
        server.onSelect = { [weak self] phone in
            self?.acceptSelection(phone) ?? false
        }
    }

    // MARK: - Lifecycle

    func start() {
        if !started {
            started = true
            server.start()
            isRunning = true
        }
        UIApplication.shared.isIdleTimerDisabled = true
        refreshAddresses()
        if addressTimer == nil {
            let timer = Timer(timeInterval: 3, repeats: true) { [weak self] _ in
                self?.refreshAddresses()
            }
            RunLoop.main.add(timer, forMode: .common)
            addressTimer = timer
        }
    }

    func stop() {
        if started {
            started = false
            server.stop()
            isRunning = false
        }
        UIApplication.shared.isIdleTimerDisabled = false
        addressTimer?.invalidate()
        addressTimer = nil
    }

    // MARK: - Pairing and senders

    func newCode() {
        pairingCode = ReceiverStore.newCode()
    }

    func selectSender(_ record: SenderRecord) {
        ReceiverStore.selectSender(id: record.id)
        refreshSenders()
    }

    func clearSelectedSender() {
        ReceiverStore.selectSender(id: nil)
        refreshSenders()
    }

    /// Display name of the chosen sender, or nil when no sender is chosen.
    var selectedSenderName: String? {
        guard let id = selectedSenderId else { return nil }
        return senders.first { $0.id == id }?.displayName
    }

    private func refreshSenders() {
        senders = ReceiverStore.knownSenders
        selectedSenderId = ReceiverStore.selectedSenderId
    }

    // MARK: - Incoming photos and selections (called on the server queue)

    private func accept(jpeg: Data, from phone: PhoneIdentity) -> Bool {
        guard jpeg.count >= 3,
              jpeg[jpeg.startIndex] == 0xFF,
              jpeg[jpeg.startIndex + 1] == 0xD8,
              jpeg[jpeg.startIndex + 2] == 0xFF else {
            return false
        }
        guard ReceiverStore.saveJpeg(jpeg) != nil else { return false }
        ReceiverStore.rememberSender(phone, selectIfNone: true)
        let senderName = phone.isValid ? phone.displayName : "a sender"

        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            let image = UIImage(data: jpeg)
            if let image {
                self.lastPhoto = image
                UIPasteboard.general.image = image
            }
            self.lastPhotoFrom = senderName
            self.lastPhotoTime = Self.timeFormatter.string(from: Date())
            self.refreshSenders()
            self.photoNotice = "Photo received from \(senderName)"
            self.noticeWork?.cancel()
            let work = DispatchWorkItem { [weak self] in
                self?.photoNotice = ""
            }
            self.noticeWork = work
            DispatchQueue.main.asyncAfter(deadline: .now() + 3.2, execute: work)
            self.saveToPhotos(jpeg)
        }
        return true
    }

    private func acceptSelection(_ phone: PhoneIdentity) -> Bool {
        guard phone.isValid else { return false }
        ReceiverStore.selectSender(phone)
        DispatchQueue.main.async { [weak self] in
            self?.refreshSenders()
        }
        return true
    }

    private func saveToPhotos(_ jpeg: Data) {
        PHPhotoLibrary.requestAuthorization(for: .addOnly) { status in
            guard status == .authorized || status == .limited else { return }
            PHPhotoLibrary.shared().performChanges({
                let request = PHAssetCreationRequest.forAsset()
                request.addResource(with: .photo, data: jpeg, options: nil)
            }, completionHandler: nil)
        }
    }

    // MARK: - Network addresses

    private func refreshAddresses() {
        let current = Self.localIPv4Addresses()
        if current != addresses {
            addresses = current
        }
    }

    static func localIPv4Addresses() -> [String] {
        var results: [String] = []
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return results }
        defer { freeifaddrs(ifaddr) }

        var pointer: UnsafeMutablePointer<ifaddrs>? = first
        while let current = pointer {
            let flags = Int32(current.pointee.ifa_flags)
            if let addr = current.pointee.ifa_addr,
               (flags & IFF_UP) != 0,
               (flags & IFF_LOOPBACK) == 0,
               addr.pointee.sa_family == UInt8(AF_INET) {
                var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                if getnameinfo(addr, socklen_t(addr.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                    let text = String(cString: host)
                    if !text.isEmpty, !results.contains(text) {
                        results.append(text)
                    }
                }
            }
            pointer = current.pointee.ifa_next
        }
        return results
    }
}

