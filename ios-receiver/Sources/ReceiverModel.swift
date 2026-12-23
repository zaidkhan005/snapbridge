import Combine
import Darwin
import Foundation
import Photos
import UIKit
import UserNotifications

/// Receiver state: the listener, pairing code, senders and the last photo.
/// Photos are saved to Documents, copied to the clipboard and added to Photos.
/// With background listening on, the receiver stays on while the user is in
/// other apps. New photos then arrive as a silent notification with the image.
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
    @Published private(set) var backgroundListening: Bool
    @Published private(set) var notificationsAllowed = false

    private let server: HTTPServer
    private let audioKeeper = SilentAudioKeeper()
    private var started = false
    private var inForeground = true
    private var askedNotifications = false
    private var addressTimer: Timer?
    private var noticeWork: DispatchWorkItem?

    private static let listeningNoticeId = "snapbridge.listening"
    private static let photoNoticeId = "snapbridge.photo"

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
        backgroundListening = ReceiverStore.backgroundListening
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
            if backgroundListening {
                prepareNotifications()
            }
        }
        UIApplication.shared.isIdleTimerDisabled = inForeground
        refreshAddresses()
        if addressTimer == nil {
            let timer = Timer(timeInterval: 3, repeats: true) { [weak self] _ in
                guard let self, self.inForeground else { return }
                self.refreshAddresses()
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
        audioKeeper.stop()
        addressTimer?.invalidate()
        addressTimer = nil
    }

    /// The app is on screen again. Stop the silence and clear the notices.
    func enterForeground() {
        inForeground = true
        audioKeeper.stop()
        clearBackgroundNotices()
        if isRunning {
            UIApplication.shared.isIdleTimerDisabled = true
        }
    }

    /// The app left the screen. With background listening on, the receiver
    /// stays on and a silent notice says that it is listening.
    func enterBackground() {
        inForeground = false
        UIApplication.shared.isIdleTimerDisabled = false
        guard backgroundListening else {
            stop()
            return
        }
        if !started {
            start()
            inForeground = false
            UIApplication.shared.isIdleTimerDisabled = false
        }
        prepareNotifications()
        audioKeeper.start()
        postListeningNotice()
    }

    /// Turns background listening on or off. On: the receiver stays on in the
    /// background. Off: the receiver stops when the app leaves the screen.
    func setBackgroundListening(_ enabled: Bool) {
        guard enabled != backgroundListening else { return }
        backgroundListening = enabled
        ReceiverStore.setBackgroundListening(enabled)
        if enabled {
            prepareNotifications()
            if !inForeground {
                if !started {
                    start()
                    inForeground = false
                    UIApplication.shared.isIdleTimerDisabled = false
                }
                audioKeeper.start()
                postListeningNotice()
            }
        } else {
            audioKeeper.stop()
            clearBackgroundNotices()
            if !inForeground {
                stop()
            }
        }
    }

    // MARK: - Pairing and senders

    func newCode() {
        pairingCode = ReceiverStore.newCode()
        if !inForeground && backgroundListening {
            postListeningNotice()
        }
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
        guard let savedURL = ReceiverStore.saveJpeg(jpeg) else { return false }
        ReceiverStore.rememberSender(phone, selectIfNone: true)
        let senderName = phone.isValid ? phone.displayName : "a sender"

        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            let image = UIImage(data: jpeg)
            if let image {
                self.lastPhoto = image
                if self.inForeground {
                    UIPasteboard.general.image = image
                }
            }
            self.lastPhotoFrom = senderName
            self.lastPhotoTime = Self.timeFormatter.string(from: Date())
            self.refreshSenders()
            if self.inForeground {
                self.photoNotice = "Photo received from \(senderName)"
                self.noticeWork?.cancel()
                let work = DispatchWorkItem { [weak self] in
                    self?.photoNotice = ""
                }
                self.noticeWork = work
                DispatchQueue.main.asyncAfter(deadline: .now() + 3.2, execute: work)
            } else {
                self.postPhotoNotice(from: senderName, file: savedURL)
            }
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

    // MARK: - Notifications (silent)

    private func prepareNotifications() {
        let center = UNUserNotificationCenter.current()
        center.getNotificationSettings { [weak self] settings in
            let allowed = settings.authorizationStatus == .authorized || settings.authorizationStatus == .provisional
            DispatchQueue.main.async {
                self?.notificationsAllowed = allowed
            }
        }
        guard !askedNotifications else { return }
        askedNotifications = true
        center.requestAuthorization(options: [.alert, .badge]) { [weak self] granted, _ in
            DispatchQueue.main.async {
                self?.notificationsAllowed = granted
            }
        }
    }

    /// A silent notice that says the receiver is still listening.
    private func postListeningNotice() {
        let content = UNMutableNotificationContent()
        content.title = "SnapBridge Receiver is listening"
        content.body = "Photos from your other apps arrive here. Pair code: \(pairingCode)"
        content.sound = nil
        content.threadIdentifier = "snapbridge"
        let request = UNNotificationRequest(identifier: Self.listeningNoticeId, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request)
    }

    /// A silent notice with the photo, shown while another app is on screen.
    private func postPhotoNotice(from sender: String, file: URL) {
        let content = UNMutableNotificationContent()
        content.title = "Photo received"
        content.body = "From \(sender) — tap to open SnapBridge Receiver"
        content.sound = nil
        content.threadIdentifier = "snapbridge"
        do {
            let attachment = try UNNotificationAttachment(identifier: "photo", url: file, options: nil)
            content.attachments = [attachment]
        } catch {
            NSLog("SnapBridge: could not attach the photo to the notice: %@", String(describing: error))
        }
        let request = UNNotificationRequest(identifier: Self.photoNoticeId, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request)
    }

    private func clearBackgroundNotices() {
        let center = UNUserNotificationCenter.current()
        let ids = [Self.listeningNoticeId, Self.photoNoticeId]
        center.removeDeliveredNotifications(withIdentifiers: ids)
        center.removePendingNotificationRequests(withIdentifiers: ids)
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
