import Combine
import Foundation

/// One SnapBridge receiver found on the local network.
struct ReceiverInfo: Identifiable, Equatable {
    /// Stable id: the TXT `id` when present, or "name:<service name>".
    let id: String
    let name: String
    let host: String
    let port: Int
    /// "serviceName|domain", used to match the NetService that found it.
    let serviceKey: String

    var hostForURL: String {
        host.contains(":") && !host.hasPrefix("[") ? "[\(host)]" : host
    }

    var address: String {
        "\(hostForURL):\(port)"
    }
}

/// Finds `_snapbridge._tcp` receivers with Bonjour and resolves each one to a
/// host name and port. Works with the Mac, Windows, iOS and Android receivers.
final class ReceiverDiscovery: NSObject, ObservableObject, NetServiceBrowserDelegate, NetServiceDelegate {
    @Published private(set) var receivers: [ReceiverInfo] = []
    @Published private(set) var available = true

    private let browser = NetServiceBrowser()
    private var services: [String: NetService] = [:]
    private var searching = false

    func start() {
        guard !searching else { return }
        searching = true
        available = true
        receivers = []
        for service in services.values { service.stop() }
        services = [:]
        browser.delegate = self
        browser.searchForServices(ofType: "_snapbridge._tcp.", inDomain: "local.")
    }

    func stop() {
        guard searching else { return }
        searching = false
        browser.stop()
        for service in services.values { service.stop() }
        services = [:]
    }

    // MARK: - NetServiceBrowserDelegate

    func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        let key = "\(service.name)|\(service.domain)"
        if services[key] != nil { return }
        services[key] = service
        service.delegate = self
        service.resolve(withTimeout: 5)
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didRemove service: NetService, moreComing: Bool) {
        let key = "\(service.name)|\(service.domain)"
        if let existing = services.removeValue(forKey: key) {
            existing.stop()
        }
        DispatchQueue.main.async {
            self.receivers.removeAll { $0.serviceKey == key }
        }
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didNotSearch errorDict: [String: NSNumber]) {
        available = false
    }

    func netServiceBrowserDidStopSearch(_ browser: NetServiceBrowser) {
    }

    // MARK: - NetServiceDelegate

    func netServiceDidResolveAddress(_ sender: NetService) {
        let key = "\(sender.name)|\(sender.domain)"
        guard let rawHost = sender.hostName, sender.port > 0 else { return }
        var host = rawHost
        while host.hasSuffix(".") { host.removeLast() }
        if host.isEmpty { return }

        let txt = Self.parseTXT(sender.txtRecordData())
        let txtId = (txt["id"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let txtName = (txt["name"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let serviceName = sender.name.trimmingCharacters(in: .whitespaces)
        let fallbackName = serviceName.isEmpty ? "SnapBridge" : serviceName
        let id = txtId.isEmpty ? "name:\(fallbackName)" : txtId
        let name = txtName.isEmpty ? fallbackName : txtName

        let info = ReceiverInfo(id: id, name: name, host: host, port: sender.port, serviceKey: key)
        DispatchQueue.main.async {
            self.receivers.removeAll { $0.serviceKey == key || $0.id == id }
            self.receivers.append(info)
            self.receivers.sort { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
        }
    }

    func netService(_ sender: NetService, didNotResolve errorDict: [String: NSNumber]) {
        let key = "\(sender.name)|\(sender.domain)"
        services.removeValue(forKey: key)
        DispatchQueue.main.async {
            self.receivers.removeAll { $0.serviceKey == key }
        }
    }

    /// Reads the length-prefixed TXT entries into a dictionary.
    static func parseTXT(_ data: Data?) -> [String: String] {
        guard let data, !data.isEmpty else { return [:] }
        var result: [String: String] = [:]
        var index = data.startIndex
        while index < data.endIndex {
            let length = Int(data[index])
            index = data.index(after: index)
            guard length > 0, data.distance(from: index, to: data.endIndex) >= length else { break }
            let end = data.index(index, offsetBy: length)
            if let text = String(data: data[index..<end], encoding: .utf8),
               let equals = text.firstIndex(of: "=") {
                let key = String(text[..<equals]).trimmingCharacters(in: .whitespaces).lowercased()
                let value = String(text[text.index(after: equals)...])
                result[key] = value
            }
            index = end
        }
        return result
    }
}
