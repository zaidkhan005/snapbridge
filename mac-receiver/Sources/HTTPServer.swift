import Darwin
import Foundation
import Network

// MARK: - HTTP connection

/// Reads one HTTP/1.1 request, hands a JPEG body to `onJPEG`, and sends one response.
private final class HTTPConnection {
    private let connection: NWConnection
    private let queue: DispatchQueue
    private let onJPEG: (Data) -> Bool
    private let onFinish: () -> Void

    private var buffer = Data()
    private var headerEndOffset: Int?
    private var contentLength: Int?
    private var expectsContinue = false
    private var sentContinue = false
    private var finished = false

    init(
        connection: NWConnection,
        queue: DispatchQueue,
        onJPEG: @escaping (Data) -> Bool,
        onFinish: @escaping () -> Void
    ) {
        self.connection = connection
        self.queue = queue
        self.onJPEG = onJPEG
        self.onFinish = onFinish
    }

    func start() {
        connection.stateUpdateHandler = { [weak self] state in
            switch state {
            case .failed, .cancelled:
                self?.finish()
            default:
                break
            }
        }
        connection.start(queue: queue)
        receive()
    }

    /// Aborts the request. Safe to call more than once.
    func cancel() {
        finish()
    }

    private func receive() {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self] data, _, isComplete, error in
            guard let self, !self.finished else { return }

            if let data, !data.isEmpty {
                self.buffer.append(data)
                self.processBuffer()
                if self.finished { return }
            }

            if error != nil {
                self.finish()
                return
            }

            if isComplete {
                // The peer closed before sending a complete request.
                self.finish()
                return
            }

            self.receive()
        }
    }

    private func processBuffer() {
        while !finished {
            if headerEndOffset == nil {
                let separator = Data([13, 10, 13, 10])
                guard let range = buffer.range(of: separator) else {
                    if buffer.count > 64 * 1024 {
                        sendResponse(status: "431 Request Header Fields Too Large")
                    }
                    return
                }
                let offset = buffer.distance(from: buffer.startIndex, to: range.upperBound)
                let headerData = buffer.subdata(in: buffer.startIndex..<range.lowerBound)
                headerEndOffset = offset

                guard let headerText = String(data: headerData, encoding: .utf8) else {
                    sendResponse(status: "400 Bad Request")
                    return
                }
                guard parseHeaders(headerText) else { return }
            }

            guard let headerEndOffset, let contentLength else { return }
            let bodyBytes = buffer.count - headerEndOffset

            if bodyBytes < contentLength {
                if expectsContinue && !sentContinue {
                    sentContinue = true
                    connection.send(
                        content: Data("HTTP/1.1 100 Continue\r\n\r\n".utf8),
                        completion: .contentProcessed { _ in }
                    )
                }
                return
            }

            let bodyStart = buffer.index(buffer.startIndex, offsetBy: headerEndOffset)
            let bodyEnd = buffer.index(bodyStart, offsetBy: contentLength)
            let body = buffer.subdata(in: bodyStart..<bodyEnd)

            if onJPEG(body) {
                sendResponse(status: "200 OK", contentType: "text/plain", body: Data("OK".utf8))
            } else {
                sendResponse(status: "400 Bad Request", contentType: "text/plain", body: Data("Invalid JPEG".utf8))
            }
            return
        }
    }

    /// Returns true when the headers are valid and `contentLength` is set.
    private func parseHeaders(_ text: String) -> Bool {
        let lines = text.components(separatedBy: "\r\n")
        guard let requestLine = lines.first else {
            sendResponse(status: "400 Bad Request")
            return false
        }

        let parts = requestLine.split(separator: " ", maxSplits: 2, omittingEmptySubsequences: true).map(String.init)
        guard parts.count >= 2 else {
            sendResponse(status: "400 Bad Request")
            return false
        }

        let method = parts[0]
        let target = parts[1]
        let path = target.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: true).first.map(String.init) ?? target

        guard method == "POST" else {
            sendResponse(status: "405 Method Not Allowed", extraHeaders: ["Allow": "POST"])
            return false
        }
        guard path == "/upload" else {
            sendResponse(status: "404 Not Found")
            return false
        }

        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            guard let colon = line.firstIndex(of: ":") else { continue }
            let name = line[..<colon].trimmingCharacters(in: .whitespaces).lowercased()
            let value = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
            headers[name] = value
        }

        guard let lengthText = headers["content-length"], let length = Int(lengthText), length >= 0 else {
            sendResponse(status: "411 Length Required", contentType: "text/plain", body: Data("Content-Length is required".utf8))
            return false
        }
        guard length <= maxUploadBytes else {
            sendResponse(status: "413 Payload Too Large", contentType: "text/plain", body: Data("Image is too large".utf8))
            return false
        }
        if let contentType = headers["content-type"],
           !contentType.lowercased().hasPrefix("image/jpeg") {
            sendResponse(status: "415 Unsupported Media Type", contentType: "text/plain", body: Data("Use image/jpeg".utf8))
            return false
        }

        contentLength = length
        expectsContinue = headers["expect"]?.lowercased() == "100-continue"
        return true
    }

    private func sendResponse(
        status: String,
        contentType: String? = nil,
        extraHeaders: [String: String] = [:],
        body: Data = Data()
    ) {
        guard !finished else { return }
        finished = true

        var headers = extraHeaders
        headers["Content-Length"] = "\(body.count)"
        headers["Connection"] = "close"
        headers["Cache-Control"] = "no-store"
        if let contentType {
            headers["Content-Type"] = contentType
        }

        var head = "HTTP/1.1 \(status)\r\n"
        for key in headers.keys.sorted() {
            head += "\(key): \(headers[key] ?? "")\r\n"
        }
        head += "\r\n"

        var payload = Data(head.utf8)
        payload.append(body)

        // Clear the state handler first so cancel() cannot call finish() twice.
        connection.stateUpdateHandler = nil
        connection.send(content: payload, completion: .contentProcessed { [weak self] _ in
            guard let self else { return }
            self.connection.cancel()
            self.onFinish()
        })
    }

    private func finish() {
        guard !finished else { return }
        finished = true
        connection.stateUpdateHandler = nil
        connection.cancel()
        onFinish()
    }
}

// MARK: - HTTP server

/// Listens on 0.0.0.0:8765 and advertises `_snapbridge._tcp` with Bonjour.
final class HTTPServer {
    private let queue = DispatchQueue(label: "com.snapbridge.server", qos: .userInitiated)
    private let onJPEG: (Data) -> Bool
    private var listener: NWListener?
    private var connections: [ObjectIdentifier: HTTPConnection] = [:]

    init(onJPEG: @escaping (Data) -> Bool) {
        self.onJPEG = onJPEG
    }

    func start() {
        queue.async { [weak self] in
            self?.startLocked()
        }
    }

    func stop() {
        queue.async { [weak self] in
            self?.stopLocked()
        }
    }

    private func startLocked() {
        stopLocked()

        let parameters = NWParameters.tcp
        parameters.allowLocalEndpointReuse = true

        guard let port = NWEndpoint.Port(rawValue: serverPort) else { return }

        do {
            let newListener = try NWListener(using: parameters, on: port)
            newListener.service = NWListener.Service(name: bonjourServiceName, type: bonjourServiceType)

            newListener.stateUpdateHandler = { [weak self, weak newListener] state in
                guard let self, let newListener, self.listener === newListener else { return }

                switch state {
                case .ready:
                    NSLog("SnapBridge: listening on 0.0.0.0:\(serverPort) as \(bonjourServiceName)")
                case .failed(let error):
                    NSLog("SnapBridge: listener failed: %@", String(describing: error))
                    newListener.stateUpdateHandler = nil
                    newListener.newConnectionHandler = nil
                    newListener.cancel()
                    self.listener = nil
                    // Try again, for example after a Wi-Fi or hotspot transition.
                    self.queue.asyncAfter(deadline: .now() + 3) { [weak self] in
                        self?.startLocked()
                    }
                case .cancelled:
                    NSLog("SnapBridge: listener cancelled")
                default:
                    break
                }
            }

            newListener.newConnectionHandler = { [weak self] connection in
                guard let self else {
                    connection.cancel()
                    return
                }
                let id = ObjectIdentifier(connection)
                let handler = HTTPConnection(
                    connection: connection,
                    queue: self.queue,
                    onJPEG: self.onJPEG
                ) { [weak self] in
                    self?.connections.removeValue(forKey: id)
                }
                self.connections[id] = handler
                handler.start()
            }

            listener = newListener
            newListener.start(queue: queue)
        } catch {
            NSLog("SnapBridge: could not create listener: %@", String(describing: error))
            queue.asyncAfter(deadline: .now() + 3) { [weak self] in
                self?.startLocked()
            }
        }
    }

    private func stopLocked() {
        listener?.stateUpdateHandler = nil
        listener?.newConnectionHandler = nil
        listener?.cancel()
        listener = nil

        let activeConnections = Array(connections.values)
        connections.removeAll()
        for connection in activeConnections {
            connection.cancel()
        }
    }
}
