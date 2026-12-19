import AppKit
import Darwin
import Network
import SwiftUI

// MARK: - Shared constants

private let serverPort: UInt16 = 8765
private let bonjourServiceName = "SnapBridgeMac"
private let bonjourServiceType = "_snapbridge._tcp"
private let latestFileURL = URL(fileURLWithPath: "/tmp/snap_latest.jpg")
private let testFileURL = URL(fileURLWithPath: "/tmp/snap_test.jpg")
private let maxUploadBytes = 25 * 1024 * 1024
private let thumbnailWidth: CGFloat = 220
private let thumbnailHeight: CGFloat = 160
private let thumbnailPadding: CGFloat = 20
private let thumbnailLifetime: TimeInterval = 15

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
private final class HTTPServer {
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

// MARK: - Thumbnail window

private struct ThumbnailView: View {
    let image: NSImage
    let dragURL: URL
    let onClose: () -> Void

    var body: some View {
        ZStack(alignment: .topLeading) {
            Color.black

            Image(nsImage: image)
                .resizable()
                .aspectRatio(contentMode: .fill)
                .frame(width: thumbnailWidth, height: thumbnailHeight)
                .clipped()

            Button(action: onClose) {
                Image(systemName: "xmark")
                    .font(.system(size: 11, weight: .bold))
                    .foregroundColor(.white)
                    .frame(width: 26, height: 26)
                    .background(Circle().fill(Color.black.opacity(0.64)))
                    .overlay(Circle().stroke(Color.white.opacity(0.32), lineWidth: 1))
            }
            .buttonStyle(.plain)
            .padding(8)
            .help("Close")
            .accessibilityLabel("Close thumbnail")
        }
        .frame(width: thumbnailWidth, height: thumbnailHeight)
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .stroke(Color.white.opacity(0.18), lineWidth: 1)
        )
        .contentShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        .onDrag {
            // Dragging exposes a real JPEG file URL, so browsers and chat apps
            // treat it like a file dropped from Finder.
            NSItemProvider(contentsOf: dragURL) ?? NSItemProvider()
        }
    }
}

/// Borderless panels cannot become key by default. A non-activating panel may
/// become key without activating the app, which lets the close button and drag
/// gesture work on the first click while another app stays in front.
private final class ThumbnailPanel: NSPanel {
    override var canBecomeKey: Bool { true }
    override var canBecomeMain: Bool { false }
}

/// An always-active tracking area makes hover pausing work even when SnapBridge
/// is not the active app.
private final class ThumbnailHostingView: NSHostingView<ThumbnailView> {
    var onHoverChange: ((Bool) -> Void)?
    private var hoverTrackingArea: NSTrackingArea?

    override func updateTrackingAreas() {
        super.updateTrackingAreas()
        if let hoverTrackingArea {
            removeTrackingArea(hoverTrackingArea)
        }
        let area = NSTrackingArea(
            rect: .zero,
            options: [.mouseEnteredAndExited, .activeAlways, .inVisibleRect],
            owner: self,
            userInfo: nil
        )
        addTrackingArea(area)
        hoverTrackingArea = area
    }

    override func mouseEntered(with event: NSEvent) {
        super.mouseEntered(with: event)
        onHoverChange?(true)
    }

    override func mouseExited(with event: NSEvent) {
        super.mouseExited(with: event)
        onHoverChange?(false)
    }
}

/// Owns the floating thumbnail panel, its hover-aware timer, and its placement.
private final class ThumbnailPanelController {
    private let panel: ThumbnailPanel
    private var hostingView: ThumbnailHostingView?
    private var dismissTimer: Timer?
    private var dismissDeadline: Date?
    private var remainingOnHoverStart: TimeInterval?
    private var isHovered = false

    init() {
        panel = ThumbnailPanel(
            contentRect: NSRect(x: 0, y: 0, width: thumbnailWidth, height: thumbnailHeight),
            styleMask: [.borderless, .nonactivatingPanel],
            backing: .buffered,
            defer: false
        )

        panel.level = .floating
        panel.isFloatingPanel = true
        panel.isOpaque = false
        panel.backgroundColor = .clear
        panel.hasShadow = true
        panel.hidesOnDeactivate = false
        panel.becomesKeyOnlyIfNeeded = true
        panel.isMovableByWindowBackground = false
        panel.isReleasedWhenClosed = false
        panel.animationBehavior = .utilityWindow
        panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .stationary, .ignoresCycle]
    }

    func show(image: NSImage, dragURL: URL) {
        let view = ThumbnailView(
            image: image,
            dragURL: dragURL,
            onClose: { [weak self] in self?.dismiss() }
        )

        if let hostingView {
            hostingView.rootView = view
        } else {
            let host = ThumbnailHostingView(rootView: view)
            host.onHoverChange = { [weak self] hovering in self?.setHovered(hovering) }
            host.frame = NSRect(x: 0, y: 0, width: thumbnailWidth, height: thumbnailHeight)
            host.autoresizingMask = [.width, .height]
            host.wantsLayer = true
            host.layer?.backgroundColor = NSColor.clear.cgColor
            panel.contentView = host
            hostingView = host
        }

        positionOnMainScreen()
        clearTimer()
        isHovered = false
        remainingOnHoverStart = nil

        panel.orderFrontRegardless()

        // A new capture can arrive while the pointer is already over the panel.
        if panel.frame.contains(NSEvent.mouseLocation) {
            isHovered = true
            remainingOnHoverStart = thumbnailLifetime
        } else {
            scheduleDismiss(after: thumbnailLifetime)
        }
    }

    private func positionOnMainScreen() {
        guard let screen = NSScreen.main ?? NSScreen.screens.first else { return }
        let visible = screen.visibleFrame
        let origin = NSPoint(
            x: visible.maxX - thumbnailWidth - thumbnailPadding,
            y: visible.minY + thumbnailPadding
        )
        panel.setFrameOrigin(origin)
    }

    private func setHovered(_ hovering: Bool) {
        guard hovering != isHovered else { return }
        isHovered = hovering

        if hovering {
            // Remember how much time was left, then stop the clock.
            if let deadline = dismissDeadline {
                remainingOnHoverStart = max(0, deadline.timeIntervalSinceNow)
            } else if remainingOnHoverStart == nil {
                remainingOnHoverStart = thumbnailLifetime
            }
            dismissTimer?.invalidate()
            dismissTimer = nil
            dismissDeadline = nil
        } else {
            let remaining = remainingOnHoverStart ?? thumbnailLifetime
            remainingOnHoverStart = nil
            scheduleDismiss(after: max(0.1, remaining))
        }
    }

    private func scheduleDismiss(after interval: TimeInterval) {
        dismissTimer?.invalidate()
        dismissDeadline = Date().addingTimeInterval(interval)
        let timer = Timer(timeInterval: interval, repeats: false) { [weak self] _ in
            self?.dismiss()
        }
        dismissTimer = timer
        RunLoop.main.add(timer, forMode: .common)
    }

    private func clearTimer() {
        dismissTimer?.invalidate()
        dismissTimer = nil
        dismissDeadline = nil
    }

    private func dismiss() {
        clearTimer()
        remainingOnHoverStart = nil
        isHovered = false
        panel.orderOut(nil)
    }
}

// MARK: - App delegate

private final class AppDelegate: NSObject, NSApplicationDelegate, NSMenuDelegate {
    private var statusItem: NSStatusItem?
    private let menu = NSMenu()
    private let addressItem = NSMenuItem(title: "Mac IP (en0): checking...", action: nil, keyEquivalent: "")
    private let thumbnailController = ThumbnailPanelController()
    private var server: HTTPServer?
    private var addressTimer: Timer?

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.accessory)
        setupMenuBar()

        server = HTTPServer { [weak self] jpeg in
            self?.acceptIncomingJPEG(jpeg) ?? false
        }
        server?.start()

        refreshAddress()
        let timer = Timer(timeInterval: 3, repeats: true) { [weak self] _ in
            self?.refreshAddress()
        }
        RunLoop.main.add(timer, forMode: .common)
        addressTimer = timer
    }

    func applicationWillTerminate(_ notification: Notification) {
        addressTimer?.invalidate()
        addressTimer = nil
        server?.stop()
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        false
    }

    private func setupMenuBar() {
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        if let button = item.button {
            let icon = NSImage(systemSymbolName: "camera.fill", accessibilityDescription: "SnapBridge")
            icon?.isTemplate = true
            button.image = icon
            button.toolTip = "SnapBridge photo receiver"
        }

        addressItem.isEnabled = false
        menu.addItem(addressItem)
        menu.addItem(.separator())

        let testItem = NSMenuItem(title: "Test Thumbnail", action: #selector(showTestThumbnail), keyEquivalent: "")
        testItem.target = self
        menu.addItem(testItem)

        menu.addItem(.separator())
        let quitItem = NSMenuItem(title: "Quit", action: #selector(quit), keyEquivalent: "q")
        quitItem.target = self
        menu.addItem(quitItem)

        menu.delegate = self
        item.menu = menu
        statusItem = item
    }

    func menuWillOpen(_ menu: NSMenu) {
        refreshAddress()
    }

    private func refreshAddress() {
        if let address = en0IPv4Address() {
            addressItem.title = "Mac IP (en0): \(address):\(serverPort)"
        } else {
            addressItem.title = "Mac IP (en0): not available"
        }
    }

    /// Returns the current IPv4 address of en0, or nil when en0 has none.
    private func en0IPv4Address() -> String? {
        var addressList: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&addressList) == 0, let first = addressList else { return nil }
        defer { freeifaddrs(first) }

        var cursor: UnsafeMutablePointer<ifaddrs>? = first
        while let current = cursor {
            let entry = current.pointee
            cursor = entry.ifa_next

            guard let socketAddress = entry.ifa_addr,
                  socketAddress.pointee.sa_family == UInt8(AF_INET),
                  String(cString: entry.ifa_name) == "en0" else {
                continue
            }

            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let result = getnameinfo(
                socketAddress,
                socklen_t(socketAddress.pointee.sa_len),
                &host,
                socklen_t(host.count),
                nil,
                0,
                NI_NUMERICHOST
            )
            if result == 0 {
                return String(cString: host)
            }
        }
        return nil
    }

    /// Called on the server queue. Saves the JPEG, then updates the UI on main.
    private func acceptIncomingJPEG(_ jpeg: Data) -> Bool {
        guard jpeg.count >= 3,
              jpeg[jpeg.startIndex] == 0xFF,
              jpeg[jpeg.startIndex + 1] == 0xD8,
              jpeg[jpeg.startIndex + 2] == 0xFF else {
            return false
        }

        do {
            try jpeg.write(to: latestFileURL, options: .atomic)
        } catch {
            NSLog("SnapBridge: could not save JPEG: %@", String(describing: error))
            return false
        }

        DispatchQueue.main.async { [weak self] in
            guard let self, let image = NSImage(data: jpeg) else {
                NSLog("SnapBridge: saved JPEG could not be decoded as an image")
                return
            }

            let pasteboard = NSPasteboard.general
            pasteboard.clearContents()
            let wrotePasteboard = pasteboard.writeObjects([image, latestFileURL as NSURL])
            if !wrotePasteboard {
                NSLog("SnapBridge: could not write the image and file URL to the pasteboard")
            }

            self.thumbnailController.show(image: image, dragURL: latestFileURL)
        }

        return true
    }

    @objc private func showTestThumbnail() {
        let image = makeTestImage()
        var dragURL = testFileURL

        if let data = jpegData(from: image, quality: 0.85),
           (try? data.write(to: testFileURL, options: .atomic)) != nil {
            dragURL = testFileURL
        } else if FileManager.default.fileExists(atPath: latestFileURL.path) {
            dragURL = latestFileURL
        }

        thumbnailController.show(image: image, dragURL: dragURL)
    }

    private func makeTestImage() -> NSImage {
        let size = NSSize(width: 880, height: 640)
        return NSImage(size: size, flipped: false) { rect in
            let gradient = NSGradient(colors: [
                NSColor(calibratedRed: 0.05, green: 0.37, blue: 0.33, alpha: 1),
                NSColor(calibratedRed: 0.03, green: 0.11, blue: 0.19, alpha: 1)
            ])
            gradient?.draw(in: rect, angle: -35)

            // Simple camera shape in the middle of the card.
            let body = NSRect(x: 240, y: 200, width: 400, height: 250)
            NSColor.white.withAlphaComponent(0.95).setFill()
            NSBezierPath(roundedRect: body, xRadius: 42, yRadius: 42).fill()

            let bump = NSRect(x: 365, y: 432, width: 150, height: 52)
            NSBezierPath(roundedRect: bump, xRadius: 20, yRadius: 20).fill()

            let lensCenter = NSPoint(x: 440, y: 325)
            NSColor(calibratedRed: 0.05, green: 0.33, blue: 0.30, alpha: 1).setFill()
            NSBezierPath(ovalIn: NSRect(x: lensCenter.x - 92, y: lensCenter.y - 92, width: 184, height: 184)).fill()

            NSColor.white.setFill()
            NSBezierPath(ovalIn: NSRect(x: lensCenter.x - 64, y: lensCenter.y - 64, width: 128, height: 128)).fill()

            NSColor(calibratedRed: 0.05, green: 0.33, blue: 0.30, alpha: 1).setFill()
            NSBezierPath(ovalIn: NSRect(x: lensCenter.x - 42, y: lensCenter.y - 42, width: 84, height: 84)).fill()

            NSColor.white.withAlphaComponent(0.8).setFill()
            NSBezierPath(ovalIn: NSRect(x: lensCenter.x - 30, y: lensCenter.y + 12, width: 24, height: 24)).fill()

            let paragraph = NSMutableParagraphStyle()
            paragraph.alignment = .center
            let title = "SnapBridge test capture" as NSString
            title.draw(
                in: NSRect(x: 0, y: 92, width: rect.width, height: 58),
                withAttributes: [
                    .font: NSFont.systemFont(ofSize: 40, weight: .semibold),
                    .foregroundColor: NSColor.white.withAlphaComponent(0.92),
                    .paragraphStyle: paragraph
                ]
            )
            return true
        }
    }

    private func jpegData(from image: NSImage, quality: CGFloat) -> Data? {
        guard let tiff = image.tiffRepresentation,
              let bitmap = NSBitmapImageRep(data: tiff) else {
            return nil
        }
        return bitmap.representation(using: .jpeg, properties: [.compressionFactor: quality])
    }

    @objc private func quit() {
        NSApp.terminate(nil)
    }
}

// MARK: - Entry point

private let application = NSApplication.shared
private let appDelegate = AppDelegate()
application.delegate = appDelegate
application.setActivationPolicy(.accessory)
application.run()
