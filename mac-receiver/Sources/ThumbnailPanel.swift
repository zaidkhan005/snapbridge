import AppKit
import SwiftUI

// MARK: - Thumbnail window

private struct ThumbnailView: View {
    let image: NSImage
    let dragURL: URL
    let onClose: () -> Void
    let onOpen: () -> Void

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
        .onTapGesture {
            onOpen()
        }
        .onDrag {
            // Dragging exposes a real JPEG file URL, so browsers and chat apps
            // treat it like a file dropped from Finder.
            NSItemProvider(contentsOf: dragURL) ?? NSItemProvider()
        }
        .help("Click to edit, or drag to send the photo")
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
final class ThumbnailPanelController {
    /// Called when the user clicks the thumbnail. Opens the photo editor.
    var onOpen: ((NSImage) -> Void)?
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
            onClose: { [weak self] in self?.dismiss() },
            onOpen: { [weak self] in self?.onOpen?(image) }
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

    /// Hides the panel right away, for example when an update is required.
    func hide() {
        dismiss()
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
