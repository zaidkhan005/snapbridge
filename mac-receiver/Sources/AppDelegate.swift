import AppKit
import Combine
import Foundation

final class AppDelegate: NSObject, NSApplicationDelegate, NSMenuDelegate {
    let model = AppModel()
    let updates = UpdateManager()
    private var cancellables = Set<AnyCancellable>()
    private var windowController: SnapBridgeWindowController?
    private var editorController: PhotoEditorWindowController?
    private var statusItem: NSStatusItem?
    private let menu = NSMenu()
    private let addressItem = NSMenuItem(title: "Mac IP (en0): checking...", action: nil, keyEquivalent: "")
    private let pairingItem = NSMenuItem(title: "Pairing code: ......", action: nil, keyEquivalent: "")
    private let thumbnailController = ThumbnailPanelController()
    private var server: HTTPServer?
    private var addressTimer: Timer?

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.accessory)
        setupMenuBar()

        // Photos from earlier runs are not needed. The column only shows new ones.
        try? FileManager.default.removeItem(at: recentPhotoDirectory)

        // Clicking the floating thumbnail opens the photo editor.
        thumbnailController.onOpen = { [weak self] image in
            self?.openEditor(image: image)
        }

        server = HTTPServer(
            onJPEG: { [weak self] jpeg, phone in
                self?.acceptIncomingJPEG(jpeg, from: phone) ?? false
            },
            onSelect: { [weak self] phone in
                self?.acceptPhoneSelection(phone) ?? false
            },
            onPair: { phone, code in
                guard phone.isValid else { return nil }
                return PairingStore.pair(code: code)
            }
        )

        // Block the app and show the update prompt when GitHub has a new package.
        updates.$updateRequired
            .receive(on: RunLoop.main)
            .sink { [weak self] required in
                guard let self, required else { return }
                self.blockForUpdate()
            }
            .store(in: &cancellables)

        // Start the receiver only after the first update check, so an old app
        // does not accept photos.
        updates.start { [weak self] allowed in
            guard let self else { return }
            if allowed {
                self.server?.start()
            } else {
                self.blockForUpdate()
            }
        }

        refreshAddress()
        let timer = Timer(timeInterval: 3, repeats: true) { [weak self] _ in
            self?.refreshAddress()
        }
        RunLoop.main.add(timer, forMode: .common)
        addressTimer = timer

        // Start silently in the menu bar. The window opens only from the
        // menu bar icon, or when an update is required.
    }

    /// Opens the window when the user clicks the app icon again.
    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        if !flag {
            openWindow()
        }
        return true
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

        let openItem = NSMenuItem(title: "Open SnapBridge", action: #selector(openWindow), keyEquivalent: "o")
        openItem.target = self
        menu.addItem(openItem)

        let editItem = NSMenuItem(title: "Edit Last Photo", action: #selector(editLastPhoto), keyEquivalent: "e")
        editItem.target = self
        menu.addItem(editItem)
        menu.addItem(.separator())

        addressItem.isEnabled = false
        menu.addItem(addressItem)
        pairingItem.isEnabled = false
        menu.addItem(pairingItem)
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
        pairingItem.title = "Pairing code: \(model.pairingCode)"
        if let address = en0IPv4Address() {
            addressItem.title = "Mac IP (en0): \(address):\(serverPort)"
            model.addressText = "\(address):\(serverPort)"
        } else {
            addressItem.title = "Mac IP (en0): not available"
            model.addressText = "Not available"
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

    /// Stops the receiver and shows the update prompt. The app does not work
    /// again until the user installs the new package.
    private func blockForUpdate() {
        server?.stop()
        thumbnailController.hide()
        editorController?.closeEditor()
        editorController = nil
        openWindow()
        NSApp.activate(ignoringOtherApps: true)
    }

    /// Called on the server queue when a phone selects this Mac. The phone
    /// also becomes the chosen phone on this Mac, so the user does not select it again.
    private func acceptPhoneSelection(_ phone: PhoneIdentity) -> Bool {
        guard phone.isValid else { return false }
        DispatchQueue.main.async { [weak self] in
            self?.model.selectPhone(phone)
        }
        return true
    }

    /// Called on the server queue. Saves the JPEG, then updates the UI on main.
    private func acceptIncomingJPEG(_ jpeg: Data, from phone: PhoneIdentity) -> Bool {
        guard !updates.updateRequired else { return false }
        guard jpeg.count >= 3,
              jpeg[jpeg.startIndex] == 0xFF,
              jpeg[jpeg.startIndex + 1] == 0xD8,
              jpeg[jpeg.startIndex + 2] == 0xFF else {
            return false
        }

        // Each photo gets its own temp file, so older cards in the column keep
        // a valid file to drag. The newest photo is also saved as snap_latest.jpg
        // for the photo editor menu item.
        let recentURL = Self.newRecentPhotoURL()
        do {
            try jpeg.write(to: recentURL, options: .atomic)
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

            if phone.isValid {
                self.model.rememberPhone(phone, selectIfNone: true)
            }

            let pasteboard = NSPasteboard.general
            pasteboard.clearContents()
            let wrotePasteboard = pasteboard.writeObjects([image, latestFileURL as NSURL])
            if !wrotePasteboard {
                NSLog("SnapBridge: could not write the image and file URL to the pasteboard")
            }

            self.thumbnailController.show(image: image, dragURL: recentURL)
        }

        return true
    }

    /// Returns a new file URL in the recent photo folder for one incoming photo.
    private static func newRecentPhotoURL() -> URL {
        try? FileManager.default.createDirectory(at: recentPhotoDirectory, withIntermediateDirectories: true)
        let stamp = Int(Date().timeIntervalSince1970 * 1000)
        let suffix = UUID().uuidString.prefix(6).lowercased()
        return recentPhotoDirectory.appendingPathComponent("snap_\(stamp)_\(suffix).jpg")
    }

    @objc private func showTestThumbnail() {
        guard !updates.updateRequired else {
            openWindow()
            return
        }
        let image = makeTestImage()
        var dragURL = testFileURL

        if let data = jpegData(from: image, quality: 0.85),
           (try? data.write(to: testFileURL, options: .atomic)) != nil {
            dragURL = testFileURL
        } else if FileManager.default.fileExists(atPath: latestFileURL.path) {
            dragURL = latestFileURL
        }

        // The test card replaces the column with one sample photo.
        thumbnailController.hide()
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

    @objc private func openWindow() {
        if windowController == nil {
            windowController = SnapBridgeWindowController(model: model, updates: updates)
        }
        windowController?.show()
    }

    @objc private func editLastPhoto() {
        guard !updates.updateRequired else {
            openWindow()
            return
        }
        guard let image = NSImage(contentsOf: latestFileURL) else {
            NSSound.beep()
            return
        }
        openEditor(image: image)
    }

    private func openEditor(image: NSImage) {
        editorController?.closeEditor()

        let controller = PhotoEditorWindowController(image: image)
        controller.onClosed = { [weak self, weak controller] in
            guard let self, let controller, self.editorController === controller else { return }
            self.editorController = nil
        }
        editorController = controller
        controller.show()
    }

    @objc private func quit() {
        NSApp.terminate(nil)
    }
}
