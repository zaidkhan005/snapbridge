import AppKit
import Foundation

/// Identity of one phone that has contacted this Mac.
struct PhoneRecord: Codable, Identifiable, Equatable {
    let id: String
    var name: String
}

/// A phone identity sent by the Android app in HTTP headers.
struct PhoneIdentity {
    let id: String
    let name: String

    var isValid: Bool { !id.isEmpty }
    var displayName: String { name.isEmpty ? "Android phone" : name }
}

/// Stores this Mac's identity and the remembered phones in UserDefaults.
/// Both survive app restarts.
enum DeviceStore {
    private static let defaults = UserDefaults.standard
    private static let macIdKey = "mac_device_id"
    private static let phonesKey = "known_phones"
    private static let selectedKey = "selected_phone_id"

    /// A short stable id for this Mac, sent in the Bonjour TXT record.
    static let macId: String = {
        if let saved = defaults.string(forKey: macIdKey), !saved.isEmpty {
            return saved
        }
        let generated = String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(12).lowercased())
        defaults.set(generated, forKey: macIdKey)
        return generated
    }()

    /// The name this Mac shows to phones, for example the Mac's computer name.
    static var macName: String {
        let host = (Host.current().localizedName ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return host.isEmpty ? "SnapBridgeMac" : host
    }

    static var knownPhones: [PhoneRecord] {
        guard let data = defaults.data(forKey: phonesKey),
              let list = try? JSONDecoder().decode([PhoneRecord].self, from: data) else {
            return []
        }
        return list
    }

    static var selectedPhoneId: String? {
        let value = defaults.string(forKey: selectedKey) ?? ""
        return value.isEmpty ? nil : value
    }

    static func savePhones(_ phones: [PhoneRecord]) {
        if let data = try? JSONEncoder().encode(phones) {
            defaults.set(data, forKey: phonesKey)
        }
    }

    static func saveSelectedPhoneId(_ id: String?) {
        if let id, !id.isEmpty {
            defaults.set(id, forKey: selectedKey)
        } else {
            defaults.removeObject(forKey: selectedKey)
        }
    }

    /// Remembers a phone and moves it to the front of the list.
    static func rememberPhone(_ phone: PhoneIdentity) -> [PhoneRecord] {
        guard phone.isValid else { return knownPhones }
        var list = knownPhones.filter { $0.id != phone.id }
        list.insert(PhoneRecord(id: phone.id, name: phone.displayName), at: 0)
        if list.count > 12 {
            list = Array(list.prefix(12))
        }
        savePhones(list)
        return list
    }

    /// Bonjour TXT record with the Mac identity and name.
    static var bonjourTXTRecord: Data {
        txtRecord(["app": "snapbridge", "id": macId, "name": macName])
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
}
