import Foundation
import UIKit

/// One sender that has contacted this receiver.
struct SenderRecord: Codable, Identifiable, Equatable {
    let id: String
    var name: String

    var displayName: String {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? "Phone" : trimmed
    }
}

/// A sender identity sent in the X-SnapBridge HTTP headers.
struct PhoneIdentity: Equatable {
    let id: String
    let name: String

    var isValid: Bool { !id.trimmingCharacters(in: .whitespaces).isEmpty }
    var displayName: String {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? "Phone" : trimmed
    }
}

/// Pairing code, paired tokens, known senders and photo files. Saved in
/// UserDefaults (and Documents) and kept in the same format as the other
/// SnapBridge receivers.
enum ReceiverStore {
    private static let defaults = UserDefaults.standard
    private static let lock = NSRecursiveLock()

    private static let deviceIdKey = "receiver_device_id"
    private static let codeKey = "pairing_code"
    private static let tokensKey = "paired_tokens"
    private static let sendersKey = "known_senders"
    private static let selectedKey = "selected_sender_id"
    private static let backgroundKey = "background_listening"
    private static let maxTokens = 32
    private static let maxSenders = 12

    // MARK: - Background listening

    /// True when the receiver stays on while the user is in other apps.
    static var backgroundListening: Bool {
        if defaults.object(forKey: backgroundKey) == nil { return true }
        return defaults.bool(forKey: backgroundKey)
    }

    static func setBackgroundListening(_ enabled: Bool) {
        defaults.set(enabled, forKey: backgroundKey)
    }

    // MARK: - Identity

    /// A short stable id for this device, sent in the Bonjour TXT record.
    static var deviceId: String {
        lock.lock()
        defer { lock.unlock() }
        if let saved = defaults.string(forKey: deviceIdKey), !saved.isEmpty {
            return saved
        }
        let generated = hex(6)
        defaults.set(generated, forKey: deviceIdKey)
        return generated
    }

    /// The name this device shows to senders, for example "Zaid's iPhone".
    static var deviceName: String {
        let name = UIDevice.current.name.trimmingCharacters(in: .whitespacesAndNewlines)
        return name.isEmpty ? "SnapBridge iPhone" : name
    }

    /// Bonjour TXT record with the receiver identity and name.
    static func bonjourTXTRecord() -> Data {
        txtRecord(["app": "snapbridge", "id": deviceId, "name": deviceName])
    }

    /// Encodes key=value entries in the DNS-SD TXT record format.
    static func txtRecord(_ entries: [String: String]) -> Data {
        var data = Data()
        for key in entries.keys.sorted() {
            let item = Data("\(key)=\(entries[key] ?? "")".utf8)
            guard !item.isEmpty, item.count < 255 else { continue }
            data.append(UInt8(item.count))
            data.append(item)
        }
        return data
    }

    // MARK: - Pairing

    /// The current 6-digit code shown on the screen.
    static var pairingCode: String {
        lock.lock()
        defer { lock.unlock() }
        if let saved = defaults.string(forKey: codeKey), saved.count == 6 {
            return saved
        }
        return newCodeLocked()
    }

    /// Makes a new 6-digit code. Senders that are already paired keep working.
    @discardableResult
    static func newCode() -> String {
        lock.lock()
        defer { lock.unlock() }
        return newCodeLocked()
    }

    private static func newCodeLocked() -> String {
        let value = String(format: "%06d", Int.random(in: 0...999_999))
        defaults.set(value, forKey: codeKey)
        return value
    }

    static func tokens() -> [String] {
        defaults.stringArray(forKey: tokensKey) ?? []
    }

    /// Returns a new token when the code is correct. Returns nil for a wrong code.
    static func pair(code candidate: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        let trimmed = candidate.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed == pairingCode else { return nil }
        let token = hex(16)
        var list = tokens()
        list.append(token)
        if list.count > maxTokens {
            list.removeFirst(list.count - maxTokens)
        }
        defaults.set(list, forKey: tokensKey)
        return token
    }

    static func isPaired(token: String) -> Bool {
        let trimmed = token.trimmingCharacters(in: .whitespaces)
        guard !trimmed.isEmpty else { return false }
        lock.lock()
        defer { lock.unlock() }
        return tokens().contains(trimmed)
    }

    // MARK: - Senders

    static var knownSenders: [SenderRecord] {
        lock.lock()
        defer { lock.unlock() }
        return loadSendersLocked()
    }

    private static func loadSendersLocked() -> [SenderRecord] {
        guard let data = defaults.data(forKey: sendersKey),
              let list = try? JSONDecoder().decode([SenderRecord].self, from: data) else {
            return []
        }
        return list
    }

    private static func saveSendersLocked(_ list: [SenderRecord]) {
        if let data = try? JSONEncoder().encode(list) {
            defaults.set(data, forKey: sendersKey)
        }
    }

    static var selectedSenderId: String? {
        lock.lock()
        defer { lock.unlock() }
        let value = defaults.string(forKey: selectedKey) ?? ""
        return value.isEmpty ? nil : value
    }

    static var selectedSenderName: String? {
        lock.lock()
        defer { lock.unlock() }
        let id = defaults.string(forKey: selectedKey) ?? ""
        if id.isEmpty { return nil }
        return loadSendersLocked().first { $0.id == id }?.displayName
    }

    /// Remembers a sender and moves it to the front of the list.
    static func rememberSender(_ phone: PhoneIdentity, selectIfNone: Bool) {
        guard phone.isValid else { return }
        let id = phone.id.trimmingCharacters(in: .whitespaces)
        lock.lock()
        defer { lock.unlock() }
        var list = loadSendersLocked().filter { $0.id != id }
        list.insert(SenderRecord(id: id, name: phone.displayName), at: 0)
        if list.count > maxSenders {
            list = Array(list.prefix(maxSenders))
        }
        saveSendersLocked(list)
        let selected = defaults.string(forKey: selectedKey) ?? ""
        if selectIfNone && selected.isEmpty {
            defaults.set(id, forKey: selectedKey)
        }
    }

    /// Selects a sender. The sender also sends /select so both sides agree.
    static func selectSender(_ phone: PhoneIdentity) {
        guard phone.isValid else { return }
        let id = phone.id.trimmingCharacters(in: .whitespaces)
        lock.lock()
        defer { lock.unlock() }
        var list = loadSendersLocked().filter { $0.id != id }
        list.insert(SenderRecord(id: id, name: phone.displayName), at: 0)
        if list.count > maxSenders {
            list = Array(list.prefix(maxSenders))
        }
        saveSendersLocked(list)
        defaults.set(id, forKey: selectedKey)
    }

    static func selectSender(id: String?) {
        lock.lock()
        defer { lock.unlock() }
        if let id, !id.isEmpty {
            defaults.set(id, forKey: selectedKey)
        } else {
            defaults.removeObject(forKey: selectedKey)
        }
    }

    // MARK: - Photos

    static var documentsDirectory: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
    }

    static var recentDirectory: URL {
        documentsDirectory.appendingPathComponent("snapbridge_recent", isDirectory: true)
    }

    static var latestPhotoURL: URL {
        documentsDirectory.appendingPathComponent("snap_latest.jpg")
    }

    /// Writes the photo to its own recent file and to snap_latest.jpg.
    static func saveJpeg(_ jpeg: Data) -> URL? {
        let manager = FileManager.default
        let directory = recentDirectory
        try? manager.createDirectory(at: directory, withIntermediateDirectories: true)
        let stamp = Int(Date().timeIntervalSince1970 * 1000)
        let suffix = String(UUID().uuidString.prefix(6)).lowercased()
        let recent = directory.appendingPathComponent("snap_\(stamp)_\(suffix).jpg")
        do {
            try jpeg.write(to: recent, options: .atomic)
            try jpeg.write(to: latestPhotoURL, options: .atomic)
        } catch {
            NSLog("SnapBridge: could not save JPEG: %@", String(describing: error))
            return nil
        }
        return recent
    }

    /// Removes photos from earlier runs. The screen only shows new ones.
    static func clearRecent() {
        try? FileManager.default.removeItem(at: recentDirectory)
        try? FileManager.default.removeItem(at: latestPhotoURL)
    }

    // MARK: - Helpers

    private static func hex(_ bytes: Int) -> String {
        var data = Data(count: bytes)
        _ = data.withUnsafeMutableBytes { buffer in
            SecRandomCopyBytes(kSecRandomDefault, bytes, buffer.baseAddress!)
        }
        return data.map { String(format: "%02x", $0) }.joined()
    }
}
