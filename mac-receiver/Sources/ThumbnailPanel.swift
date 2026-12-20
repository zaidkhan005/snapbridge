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

/// Owns the floating thumbnail panels. Several photos taken in a row stack in
/// a column in the bottom-right corner: the newest photo is at the bottom and
/// older photos peek out above it. Each card has its own timer, hover pause,
/// close button, drag gesture, and click-to-edit action.
final class ThumbnailPanelController {
    /// Called when the user clicks a thumbnail. Opens the photo editor.
    var onOpen: ((NSImage) -> Void)?

    private struct Card {
        let id: UUID
        let image: NSImage
        let dragURL: URL
        let panel: ThumbnailPanel
        let host: ThumbnailHostingView
        var dismissTimer: Timer?
        var dismissDeadline: Date?
        var remainingOnHoverStart: TimeInterval?
        var isHovered: Bool
    }

    /// Index 0 is the newest photo: at the bottom of the column and in front.
    private var cards: [Card] = []

    init() {}

    func show(image: NSImage, dragURL: URL) {
        let id = UUID()
        let panel = ThumbnailPanel(
            contentRect: NSRect(x: 0, y: 0, width: thumbnailWidth, height: thumbnailHeight),
            styleMask: [.borderless, .nonactivatingPanel],
            backing: .buffered,
            defer: false
        )
        configure(panel)

        let view = ThumbnailView(
            image: image,
            dragURL: dragURL,
            onClose: { [weak self] in self?.dismiss(id: id) },
            onOpen: { [weak self] in self?.onOpen?(image) }
        )
        let host = ThumbnailHostingView(rootView: view)
        host.frame = NSRect(x: 0, y: 0, width: thumbnailWidth, height: thumbnailHeight)
        host.autoresizingMask = [.width, .height]
        host.wantsLayer = true
        host.layer?.backgroundColor = NSColor.clear.cgColor
        host.onHoverChange = { [weak self] hovering in
            self?.setHovered(id: id, hovering: hovering)
        }
        panel.contentView = host

        cards.insert(
            Card(
                id: id,
                image: image,
                dragURL: dragURL,
                panel: panel,
                host: host,
                dismissTimer: nil,
                dismissDeadline: nil,
                remainingOnHoverStart: nil,
                isHovered: false
            ),
            at: 0
        )

        // Remove the oldest photos when the column is full.
        while cards.count > thumbnailStackMax {
            close(cards.removeLast())
        }

        layout()

        // A new capture can arrive while the pointer is already over the column.
        if panel.frame.contains(NSEvent.mouseLocation) {
            if let index = cards.firstIndex(where: { $0.id == id }) {
                cards[index].isHovered = true
                cards[index].remainingOnHoverStart = thumbnailLifetime
            }
        } else {
            scheduleDismiss(id: id, after: thumbnailLifetime)
        }
    }

    /// Hides all thumbnails right away, for example when an update is required.
    func hide() {
        let all = cards
        cards.removeAll()
        for card in all {
            close(card)
        }
    }

    private func configure(_ panel: ThumbnailPanel) {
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

    /// Places the cards in a column at the bottom-right corner of the main
    /// screen. Each older card sits one step higher than the card below it.
    private func layout() {
        guard let screen = NSScreen.main ?? NSScreen.screens.first else { return }
        let visible = screen.visibleFrame

        for (index, card) in cards.enumerated() {
            let origin = NSPoint(
                x: visible.maxX - thumbnailWidth - thumbnailPadding,
                y: visible.minY + thumbnailPadding + CGFloat(index) * thumbnailStackStep
            )
            card.panel.setFrameOrigin(origin)
        }

        // Order the oldest card first, so the newest card stays in front.
        for card in cards.reversed() {
            card.panel.orderFrontRegardless()
        }
    }

    private func close(_ card: Card) {
        card.dismissTimer?.invalidate()
        card.panel.orderOut(nil)
        card.panel.contentView = nil
    }

    private func dismiss(id: UUID) {
        guard let index = cards.firstIndex(where: { $0.id == id }) else { return }
        let card = cards.remove(at: index)
        close(card)
        layout()
    }

    private func setHovered(id: UUID, hovering: Bool) {
        guard let index = cards.firstIndex(where: { $0.id == id }) else { return }
        guard cards[index].isHovered != hovering else { return }
        cards[index].isHovered = hovering

        if hovering {
            // Remember how much time was left, then stop the clock.
            if let deadline = cards[index].dismissDeadline {
                cards[index].remainingOnHoverStart = max(0, deadline.timeIntervalSinceNow)
            } else if cards[index].remainingOnHoverStart == nil {
                cards[index].remainingOnHoverStart = thumbnailLifetime
            }
            cards[index].dismissTimer?.invalidate()
            cards[index].dismissTimer = nil
            cards[index].dismissDeadline = nil
        } else {
            let remaining = cards[index].remainingOnHoverStart ?? thumbnailLifetime
            cards[index].remainingOnHoverStart = nil
            scheduleDismiss(id: id, after: max(0.1, remaining))
        }
    }

    private func scheduleDismiss(id: UUID, after interval: TimeInterval) {
        guard let index = cards.firstIndex(where: { $0.id == id }) else { return }
        cards[index].dismissTimer?.invalidate()
        cards[index].dismissDeadline = Date().addingTimeInterval(interval)
        let timer = Timer(timeInterval: interval, repeats: false) { [weak self] _ in
            self?.dismiss(id: id)
        }
        cards[index].dismissTimer = timer
        RunLoop.main.add(timer, forMode: .common)
    }
}
