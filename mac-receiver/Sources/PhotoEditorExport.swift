import AppKit
import SwiftUI

// MARK: - Image output

/// Crops the photo (when a crop is set) and draws all brush strokes on top.
/// When `maxDimension` is set, the result is a smaller preview with the same aspect.
func renderOutput(image: NSImage, crop: CGRect?, strokes: [BrushStroke], maxDimension: CGFloat? = nil) -> NSImage {
    guard let sourceCG = image.cgImage(forProposedRect: nil, context: nil, hints: nil) else {
        return image
    }
    let fullWidth = CGFloat(sourceCG.width)
    let fullHeight = CGFloat(sourceCG.height)

    var baseCG = sourceCG
    var cropOrigin = CGPoint.zero
    var cropWidth = fullWidth
    var cropHeight = fullHeight

    if let crop {
        let clamped = crop.intersection(CGRect(x: 0, y: 0, width: 1, height: 1))
        let pixelRect = CGRect(
            x: (clamped.minX * fullWidth).rounded(.down),
            y: (clamped.minY * fullHeight).rounded(.down),
            width: (clamped.width * fullWidth).rounded(.down),
            height: (clamped.height * fullHeight).rounded(.down)
        ).intersection(CGRect(x: 0, y: 0, width: fullWidth, height: fullHeight))

        if pixelRect.width >= 8, pixelRect.height >= 8, let cropped = sourceCG.cropping(to: pixelRect) {
            baseCG = cropped
            cropOrigin = CGPoint(x: pixelRect.minX, y: pixelRect.minY)
            cropWidth = pixelRect.width
            cropHeight = pixelRect.height
        }
    }

    var scale: CGFloat = 1
    if let maxDimension, maxDimension > 0 {
        let longest = max(cropWidth, cropHeight)
        if longest > maxDimension {
            scale = maxDimension / longest
        }
    }
    let outWidth = max(1, (cropWidth * scale).rounded())
    let outHeight = max(1, (cropHeight * scale).rounded())

    let output = NSImage(size: NSSize(width: outWidth, height: outHeight))
    output.lockFocus()
    defer { output.unlockFocus() }

    if scale != 1 {
        NSGraphicsContext.current?.cgContext.scaleBy(x: outWidth / cropWidth, y: outHeight / cropHeight)
    }

    NSImage(cgImage: baseCG, size: NSSize(width: cropWidth, height: cropHeight))
        .draw(
            in: NSRect(x: 0, y: 0, width: cropWidth, height: cropHeight),
            from: .zero,
            operation: .copy,
            fraction: 1
        )

    for stroke in strokes {
        guard let first = stroke.points.first else { continue }
        let path = NSBezierPath()
        path.lineWidth = max(1, stroke.widthFraction * fullWidth)
        path.lineCapStyle = .round
        path.lineJoinStyle = .round

        // Stroke points use top-left origin; the image focus context uses bottom-left.
        let start = NSPoint(
            x: first.x * fullWidth - cropOrigin.x,
            y: cropHeight - (first.y * fullHeight - cropOrigin.y)
        )
        path.move(to: start)
        if stroke.points.count == 1 {
            path.line(to: NSPoint(x: start.x + 0.1, y: start.y))
        } else {
            for point in stroke.points.dropFirst() {
                path.line(to: NSPoint(
                    x: point.x * fullWidth - cropOrigin.x,
                    y: cropHeight - (point.y * fullHeight - cropOrigin.y)
                ))
            }
        }
        stroke.color.setStroke()
        path.stroke()
    }

    return output
}

func jpegData(from image: NSImage, quality: CGFloat = 0.9) -> Data? {
    guard let tiff = image.tiffRepresentation,
          let bitmap = NSBitmapImageRep(data: tiff) else {
        return nil
    }
    return bitmap.representation(using: .jpeg, properties: [.compressionFactor: quality])
}

// MARK: - Drag card

/// A bright, pulsing card that copies on click and starts a file drag when held and dragged.
struct DragCard: View {
    let image: NSImage
    let onCopy: () -> Void
    let onWillBeginDrag: () -> Void
    let onDragEnded: () -> Void

    @State private var pulse = false

    var body: some View {
        ZStack {
            DragTile(
                image: image,
                onCopy: onCopy,
                onWillBeginDrag: onWillBeginDrag,
                onDragEnded: onDragEnded
            )

            VStack {
                Spacer()
                HStack(spacing: 4) {
                    Image(systemName: "hand.draw.fill")
                    Text("HOLD + DRAG")
                }
                .font(.system(size: 11, weight: .heavy))
                .foregroundColor(.white)
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(Capsule().fill(Color.orange))
                .padding(.bottom, 7)
            }
            .allowsHitTesting(false)
        }
        .frame(width: 168, height: 124)
        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .stroke(Color.orange, lineWidth: pulse ? 4 : 2)
        )
        .shadow(color: Color.orange.opacity(pulse ? 0.8 : 0.35), radius: pulse ? 12 : 6)
        .onAppear {
            withAnimation(.easeInOut(duration: 0.75).repeatForever(autoreverses: true)) {
                pulse = true
            }
        }
        .help("Hold and drag into your chat")
    }
}

/// A card that copies on click and starts a file drag when the user holds and drags it.
struct DragTile: NSViewRepresentable {
    let image: NSImage
    let onCopy: () -> Void
    let onWillBeginDrag: () -> Void
    let onDragEnded: () -> Void

    func makeNSView(context: Context) -> DragSourceView {
        let view = DragSourceView()
        view.previewImage = image
        view.fileURL = URL(fileURLWithPath: "/tmp/snap_cropped.jpg")
        view.onCopy = onCopy
        view.onWillBeginDrag = onWillBeginDrag
        view.onDragEnded = onDragEnded
        return view
    }

    func updateNSView(_ nsView: DragSourceView, context: Context) {
        nsView.previewImage = image
        nsView.onCopy = onCopy
        nsView.onWillBeginDrag = onWillBeginDrag
        nsView.onDragEnded = onDragEnded
        nsView.needsDisplay = true
    }
}

final class DragSourceView: NSView, NSDraggingSource {
    var previewImage: NSImage?
    var fileURL = URL(fileURLWithPath: "/tmp/snap_cropped.jpg")
    var onCopy: (() -> Void)?
    var onWillBeginDrag: (() -> Void)?
    var onDragEnded: (() -> Void)?

    private var mouseDownEvent: NSEvent?
    private var dragStarted = false
    private var dragEndedReported = false

    override var acceptsFirstResponder: Bool { true }

    override func draw(_ dirtyRect: NSRect) {
        super.draw(dirtyRect)
        guard let image = previewImage else { return }

        NSGraphicsContext.current?.saveGraphicsState()
        NSBezierPath(roundedRect: bounds, xRadius: 10, yRadius: 10).addClip()

        let imageAspect = image.size.width / max(image.size.height, 1)
        let boundsAspect = bounds.width / max(bounds.height, 1)
        var drawRect = bounds
        if imageAspect > boundsAspect {
            let width = bounds.height * imageAspect
            drawRect = NSRect(x: (bounds.width - width) / 2, y: 0, width: width, height: bounds.height)
        } else {
            let height = bounds.width / imageAspect
            drawRect = NSRect(x: 0, y: (bounds.height - height) / 2, width: bounds.width, height: height)
        }
        image.draw(in: drawRect, from: .zero, operation: .sourceOver, fraction: 1)
        NSGraphicsContext.current?.restoreGraphicsState()
    }

    override func mouseDown(with event: NSEvent) {
        mouseDownEvent = event
        dragStarted = false
    }

    override func mouseDragged(with event: NSEvent) {
        guard !dragStarted, let start = mouseDownEvent else { return }
        let dx = event.locationInWindow.x - start.locationInWindow.x
        let dy = event.locationInWindow.y - start.locationInWindow.y
        guard abs(dx) + abs(dy) > 3 else { return }
        dragStarted = true
        startDrag(with: start)
    }

    override func mouseUp(with event: NSEvent) {
        if !dragStarted, mouseDownEvent != nil {
            onCopy?()
        }
        mouseDownEvent = nil
    }

    private func startDrag(with event: NSEvent) {
        onWillBeginDrag?()
        guard FileManager.default.fileExists(atPath: fileURL.path) else { return }

        let item = NSDraggingItem(pasteboardWriter: fileURL as NSURL)
        let dragImage = previewImage ?? NSImage(contentsOf: fileURL)
        item.setDraggingFrame(bounds, contents: dragImage)

        let session = beginDraggingSession(with: [item], event: event, source: self)
        session.animatesToStartingPositionsOnCancelOrFail = true

        // Close the editor even if macOS drops the end callback.
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.0) { [weak self] in
            self?.reportDragEnded()
        }
    }

    func draggingSession(_ session: NSDraggingSession, sourceOperationMaskFor context: NSDraggingContext) -> NSDragOperation {
        .copy
    }

    func draggingSession(_ session: NSDraggingSession, endedAt screenPoint: NSPoint, operation: NSDragOperation) {
        reportDragEnded()
    }

    private func reportDragEnded() {
        guard !dragEndedReported else { return }
        dragEndedReported = true
        onDragEnded?()
    }
}

// MARK: - Window controller

/// Owns the editor window.
final class PhotoEditorWindowController: NSWindowController, NSWindowDelegate {
    var onClosed: (() -> Void)?
    private var closeReported = false

    init(image: NSImage) {
        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 820, height: 680),
            styleMask: [.titled, .closable, .miniaturizable],
            backing: .buffered,
            defer: false
        )
        window.title = "Edit Photo"
        window.isReleasedWhenClosed = false
        window.center()
        super.init(window: window)
        window.delegate = self

        let view = PhotoEditorView(image: image, onClose: { [weak self] in
            self?.closeEditor()
        })
        window.contentView = NSHostingView(rootView: view)
        window.setContentSize(NSSize(width: 820, height: 680))
        window.center()
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func show() {
        showWindow(nil)
        window?.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    func closeEditor() {
        window?.delegate = nil
        close()
        reportClosed()
    }

    func windowWillClose(_ notification: Notification) {
        close()
        reportClosed()
    }

    private func reportClosed() {
        guard !closeReported else { return }
        closeReported = true
        onClosed?()
    }
}
