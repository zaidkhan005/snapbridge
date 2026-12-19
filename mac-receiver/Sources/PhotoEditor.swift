import AppKit
import SwiftUI

/// The photo editor window. It opens when the user clicks the floating thumbnail.
struct PhotoEditorView: View {
    let image: NSImage
    let onClose: () -> Void

    /// Selected part of the image, relative to the image size (0...1).
    @State private var selection: CGRect?

    private let outputFileURL = URL(fileURLWithPath: "/tmp/snap_cropped.jpg")

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            header
            canvas
            footer
        }
        .padding(18)
        .frame(width: 780, height: 640)
        .background(Color(nsColor: .windowBackgroundColor))
    }

    private var header: some View {
        HStack(alignment: .firstTextBaseline) {
            VStack(alignment: .leading, spacing: 3) {
                Text("Brush the part you want to send")
                    .font(.system(size: 17, weight: .bold))
                Text("Drag on the photo to mark a part. The new picture below keeps only that part.")
                    .font(.system(size: 12))
                    .foregroundColor(.secondary)
            }
            Spacer()
            if selection != nil {
                Button("Use full picture") {
                    selection = nil
                }
                .controlSize(.small)
            }
        }
    }

    private var canvas: some View {
        GeometryReader { geo in
            let container = CGRect(origin: .zero, size: geo.size)
            let fitted = fitRect(imageSize: image.size, in: container)

            ZStack(alignment: .topLeading) {
                Color.black

                Image(nsImage: image)
                    .resizable()
                    .frame(width: fitted.width, height: fitted.height)
                    .position(x: fitted.midX, y: fitted.midY)

                if let selection, let marked = viewRect(for: selection, in: fitted) {
                    Path { path in
                        path.addRect(container)
                        path.addRect(marked)
                    }
                    .fill(Color.black.opacity(0.58), style: FillStyle(eoFill: true))

                    Rectangle()
                        .stroke(Color.white, lineWidth: 2)
                        .frame(width: marked.width, height: marked.height)
                        .position(x: marked.midX, y: marked.midY)
                }
            }
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 2, coordinateSpace: .local)
                    .onChanged { value in
                        let raw = CGRect(
                            x: min(value.startLocation.x, value.location.x),
                            y: min(value.startLocation.y, value.location.y),
                            width: abs(value.location.x - value.startLocation.x),
                            height: abs(value.location.y - value.startLocation.y)
                        ).intersection(fitted)

                        guard raw.width > 4, raw.height > 4, fitted.width > 0, fitted.height > 0 else {
                            selection = nil
                            return
                        }
                        selection = CGRect(
                            x: (raw.minX - fitted.minX) / fitted.width,
                            y: (raw.minY - fitted.minY) / fitted.height,
                            width: raw.width / fitted.width,
                            height: raw.height / fitted.height
                        )
                    }
            )
        }
        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .stroke(Color.primary.opacity(0.12), lineWidth: 1)
        )
    }

    private var footer: some View {
        HStack(alignment: .center, spacing: 16) {
            DragTile(
                image: outputImage,
                onCopy: { copyOutput(closeAfter: false) },
                onWillBeginDrag: { copyOutput(closeAfter: false) },
                onDragEnded: { onClose() }
            )
            .frame(width: 150, height: 110)

            VStack(alignment: .leading, spacing: 5) {
                Text("New picture")
                    .font(.system(size: 13, weight: .semibold))
                Text("\(outputPixelSize.width) × \(outputPixelSize.height) px")
                    .font(.system(size: 12).monospacedDigit())
                    .foregroundColor(.secondary)
                Text("Hold and drag the card into your chat. SnapBridge also copies the picture to the clipboard and closes this window.")
                    .font(.system(size: 12))
                    .foregroundColor(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }

            Spacer()

            VStack(spacing: 8) {
                Button("Copy") {
                    copyOutput(closeAfter: false)
                }
                Button("Close") {
                    onClose()
                }
            }
        }
        .padding(12)
        .background(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(Color(nsColor: .controlBackgroundColor))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .stroke(Color.primary.opacity(0.08), lineWidth: 1)
        )
    }

    // MARK: - Output

    private var outputImage: NSImage {
        guard let selection else { return image }
        return crop(image: image, normalized: selection)
    }

    private var outputPixelSize: (width: Int, height: Int) {
        let out = outputImage
        if let cg = out.cgImage(forProposedRect: nil, context: nil, hints: nil) {
            return (cg.width, cg.height)
        }
        return (Int(out.size.width), Int(out.size.height))
    }

    /// Writes the new picture to disk and to the clipboard. On failure it copies the full picture.
    private func copyOutput(closeAfter: Bool) {
        var out = outputImage
        var data = jpegData(from: out)
        if data == nil {
            out = image
            data = jpegData(from: out)
        }
        guard let data else { return }

        try? data.write(to: outputFileURL, options: .atomic)

        let pasteboard = NSPasteboard.general
        pasteboard.clearContents()
        pasteboard.writeObjects([out, outputFileURL as NSURL])

        if closeAfter {
            onClose()
        }
    }

    // MARK: - Geometry helpers

    private func fitRect(imageSize: CGSize, in container: CGRect) -> CGRect {
        guard imageSize.width > 0, imageSize.height > 0,
              container.width > 0, container.height > 0 else {
            return container
        }
        let scale = min(container.width / imageSize.width, container.height / imageSize.height)
        let size = CGSize(width: imageSize.width * scale, height: imageSize.height * scale)
        return CGRect(
            x: container.midX - size.width / 2,
            y: container.midY - size.height / 2,
            width: size.width,
            height: size.height
        )
    }

    private func viewRect(for normalized: CGRect, in fitted: CGRect) -> CGRect? {
        let rect = CGRect(
            x: fitted.minX + normalized.minX * fitted.width,
            y: fitted.minY + normalized.minY * fitted.height,
            width: normalized.width * fitted.width,
            height: normalized.height * fitted.height
        )
        guard rect.width > 2, rect.height > 2 else { return nil }
        return rect
    }
}

private func crop(image: NSImage, normalized: CGRect) -> NSImage {
    guard let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil) else {
        return image
    }
    let width = CGFloat(cg.width)
    let height = CGFloat(cg.height)
    let clamped = normalized.intersection(CGRect(x: 0, y: 0, width: 1, height: 1))
    let pixelRect = CGRect(
        x: (clamped.minX * width).rounded(.down),
        y: (clamped.minY * height).rounded(.down),
        width: (clamped.width * width).rounded(.down),
        height: (clamped.height * height).rounded(.down)
    ).intersection(CGRect(x: 0, y: 0, width: width, height: height))

    guard pixelRect.width >= 4, pixelRect.height >= 4,
          let cropped = cg.cropping(to: pixelRect) else {
        return image
    }
    return NSImage(cgImage: cropped, size: NSSize(width: pixelRect.width, height: pixelRect.height))
}

private func jpegData(from image: NSImage, quality: CGFloat = 0.9) -> Data? {
    guard let tiff = image.tiffRepresentation,
          let bitmap = NSBitmapImageRep(data: tiff) else {
        return nil
    }
    return bitmap.representation(using: .jpeg, properties: [.compressionFactor: quality])
}

// MARK: - Drag tile

/// A card that copies on click and starts a file drag when the user holds and drags it.
private struct DragTile: NSViewRepresentable {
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

private final class DragSourceView: NSView, NSDraggingSource {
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
            contentRect: NSRect(x: 0, y: 0, width: 780, height: 640),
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
        window.setContentSize(NSSize(width: 780, height: 640))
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
