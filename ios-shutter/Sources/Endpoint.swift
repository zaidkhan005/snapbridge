import Foundation

/// One SnapBridge receiver address. IPv6 hosts are stored without brackets
/// and wrapped in brackets when used in a URL or shown as IP:Port.
struct Endpoint: Equatable {
    let host: String
    let port: Int

    var hostForURL: String {
        host.contains(":") ? "[\(host)]" : host
    }

    var display: String {
        "\(hostForURL):\(port)"
    }

    func url(_ path: String) -> URL? {
        URL(string: "http://\(hostForURL):\(port)\(path)")
    }
}

/// Parses "IP:Port", "[IPv6]:Port", or a pasted "http://IP:Port/..." value.
/// Returns nil when the text is not usable. Same rules as the Android app.
func parseEndpoint(_ raw: String) -> Endpoint? {
    var text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    if text.isEmpty { return nil }

    let lower = text.lowercased()
    if lower.hasPrefix("http://") {
        text.removeFirst("http://".count)
    } else if lower.hasPrefix("https://") {
        text.removeFirst("https://".count)
    }

    if let slash = text.firstIndex(of: "/") {
        text = String(text[..<slash])
    }
    if text.isEmpty { return nil }

    let host: String
    let portText: String

    if text.hasPrefix("[") {
        guard let end = text.firstIndex(of: "]") else { return nil }
        let afterEnd = text.index(after: end)
        guard end != text.startIndex, afterEnd < text.endIndex, text[afterEnd] == ":" else { return nil }
        let hostStart = text.index(after: text.startIndex)
        host = String(text[hostStart..<end])
        portText = String(text[text.index(after: afterEnd)...])
    } else {
        guard let colon = text.lastIndex(of: ":") else { return nil }
        guard text.firstIndex(of: ":") == colon, colon != text.startIndex else { return nil }
        host = String(text[..<colon])
        portText = String(text[text.index(after: colon)...])
    }

    if host.isEmpty { return nil }
    if host.contains(where: { $0.isWhitespace || $0 == "/" || $0 == "@" || $0 == "?" || $0 == "#" }) {
        return nil
    }

    if host.contains(":") {
        let valid = host.allSatisfy { ch in
            ch.isNumber || ch == ":" || ch == "." || "abcdefABCDEF".contains(ch)
        }
        if !valid { return nil }
    } else {
        let valid = host.allSatisfy { ch in
            ch.isLetter || ch.isNumber || ch == "." || ch == "-"
        }
        if !valid { return nil }
    }

    guard portText.count >= 1, portText.count <= 5,
          portText.allSatisfy({ $0 >= "0" && $0 <= "9" }),
          let port = Int(portText), (1...65535).contains(port) else {
        return nil
    }
    return Endpoint(host: host, port: port)
}
