import Foundation

/// Stores the 6-digit pairing code and the tokens of paired phones.
/// Phones must send a valid token with `/upload` and `/select`.
enum PairingStore {
    private static let defaults = UserDefaults.standard
    private static let codeKey = "pairing_code"
    private static let tokensKey = "paired_tokens"

    /// The current 6-digit code shown in the SnapBridge window.
    static var code: String {
        if let saved = defaults.string(forKey: codeKey), saved.count == 6 {
            return saved
        }
        return newCode()
    }

    /// Makes a new 6-digit code. Phones that are already paired keep working.
    @discardableResult
    static func newCode() -> String {
        let value = String(format: "%06d", Int.random(in: 0...999_999))
        defaults.set(value, forKey: codeKey)
        return value
    }

    static func tokens() -> [String] {
        defaults.stringArray(forKey: tokensKey) ?? []
    }

    /// Returns a new token when the code is correct. Returns nil for a wrong code.
    static func pair(code candidate: String) -> String? {
        let trimmed = candidate.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed == code else { return nil }
        let token = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        var list = tokens()
        list.append(token)
        if list.count > 32 {
            list.removeFirst(list.count - 32)
        }
        defaults.set(list, forKey: tokensKey)
        return token
    }

    static func isPaired(token: String) -> Bool {
        !token.isEmpty && tokens().contains(token)
    }
}
