import AppKit
import SwiftUI

/// One freehand brush stroke. Points are relative to the full photo (0...1).
struct BrushStroke: Identifiable {
    let id = UUID()
    var points: [CGPoint]
    var color: NSColor
    /// Line width as a fraction of the full photo width.
    var widthFraction: CGFloat
}

private struct BrushColor: Identifiable {
    let id: Int
    let name: String
    let color: NSColor
}

private let brushColors: [BrushColor] = [
    BrushColor(id: 0, name: "Red", color: NSColor(calibratedRed: 1.00, green: 0.23, blue: 0.19, alpha: 1)),
    BrushColor(id: 1, name: "Yellow", color: NSColor(calibratedRed: 1.00, green: 0.84, blue: 0.05, alpha: 1)),
    BrushColor(id: 2, name: "Green", color: NSColor(calibratedRed: 0.20, green: 0.85, blue: 0.35, alpha: 1)),
    BrushColor(id: 3, name: "Blue", color: NSColor(calibratedRed: 0.15, green: 0.55, blue: 1.00, alpha: 1)),
    BrushColor(id: 4, name: "White", color: NSColor(calibratedWhite: 1.00, alpha: 1)),
    BrushColor(id: 5, name: "Black", color: NSColor(calibratedWhite: 0.05, alpha: 1))
]

private enum EditorTool {
    case brush, crop
}

/// Caches the rendered pictures. The preview for the drag card is small.
/// The full-size picture is made only when the user copies or drags it.
private final class EditorOutputCache: ObservableObject {
    private var previewKey = ""
    private var previewImage: NSImage?
    private var fullKey = ""
    private var fullImage: NSImage?

    private func key(strokes: [BrushStroke], crop: CGRect?) -> String {
        let cropPart = crop.map { "\($0.minX),\($0.minY),\($0.width),\($0.height)" } ?? "full"
        let last = strokes.last.map { "\($0.id.uuidString):\($0.points.count)" } ?? "none"
        return "\(strokes.count):\(last):\(cropPart)"
    }

    func preview(image: NSImage, crop: CGRect?, strokes: [BrushStroke]) -> NSImage {
        let k = key(strokes: strokes, crop: crop)
        if k == previewKey, let previewImage {
            return previewImage
        }
        let rendered = renderOutput(image: image, crop: crop, strokes: strokes, maxDimension: 480)
        previewKey = k
        previewImage = rendered
        return rendered
    }

    func full(image: NSImage, crop: CGRect?, strokes: [BrushStroke]) -> NSImage {
        let k = key(strokes: strokes, crop: crop)
        if k == fullKey, let fullImage {
            return fullImage
        }
        let rendered = renderOutput(image: image, crop: crop, strokes: strokes, maxDimension: nil)
        fullKey = k
        fullImage = rendered
        return rendered
    }
}

/// The photo editor window. It opens when the user clicks the floating thumbnail.
struct PhotoEditorView: View {
    let image: NSImage
    let onClose: () -> Void

    @State private var tool: EditorTool = .brush
    @State private var brushColorIndex = 0
    @State private var brushSizeIndex = 1
    @State private var strokes: [BrushStroke] = []
    @State private var cropRect: CGRect?
    @State private var arrowShift = false
    @StateObject private var outputCache = EditorOutputCache()

    private let outputFileURL = URL(fileURLWithPath: "/tmp/snap_cropped.jpg")
    private let brushSizes: [CGFloat] = [0.005, 0.010, 0.018]

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            header
            toolbar
            canvas
            footer
        }
        .padding(18)
        .frame(width: 820, height: 680)
        .background(Color(nsColor: .windowBackgroundColor))
    }

    // MARK: - Header and toolbar

    private var header: some View {
        VStack(alignment: .leading, spacing: 3) {
            Text("Brush or cut the part you want to send")
                .font(.system(size: 17, weight: .bold))
            Text("Draw on the photo with the color brush. Use Cut to keep only one part. The new picture below shows the result.")
                .font(.system(size: 12))
                .foregroundColor(.secondary)
        }
    }

    private var toolbar: some View {
        HStack(spacing: 10) {
            toolButton("Brush", systemName: "paintbrush.pointed.fill", selected: tool == .brush) {
                tool = .brush
            }
            toolButton("Cut", systemName: "crop", selected: tool == .crop) {
                tool = .crop
            }

            Divider().frame(height: 22)

            if tool == .brush {
                HStack(spacing: 6) {
                    ForEach(brushColors) { item in
                        Button {
                            brushColorIndex = item.id
                        } label: {
                            Circle()
                                .fill(Color(nsColor: item.color))
                                .frame(width: 20, height: 20)
                                .overlay(
                                    Circle().stroke(
                                        brushColorIndex == item.id ? Color.accentColor : Color.primary.opacity(0.25),
                                        lineWidth: brushColorIndex == item.id ? 3 : 1
                                    )
                                )
                        }
                        .buttonStyle(.plain)
                        .help(item.name)
                        .accessibilityLabel("\(item.name) brush")
                    }
                }

                Divider().frame(height: 22)

                HStack(spacing: 6) {
                    ForEach(0..<brushSizes.count, id: \.self) { index in
                        Button {
                            brushSizeIndex = index
                        } label: {
                            Circle()
                                .fill(Color.primary.opacity(brushSizeIndex == index ? 0.9 : 0.45))
                                .frame(width: 10 + CGFloat(index) * 5, height: 10 + CGFloat(index) * 5)
                                .frame(width: 28, height: 28)
                                .overlay(
                                    Circle().stroke(
                                        brushSizeIndex == index ? Color.accentColor : Color.clear,
                                        lineWidth: 2
                                    )
                                )
                        }
                        .buttonStyle(.plain)
                        .help(index == 0 ? "Thin brush" : (index == 1 ? "Medium brush" : "Thick brush"))
                        .accessibilityLabel(index == 0 ? "Thin brush" : (index == 1 ? "Medium brush" : "Thick brush"))
                    }
                }
            } else {
                Text("Drag on the photo to keep only that part.")
                    .font(.system(size: 12))
                    .foregroundColor(.secondary)
            }

            Spacer()

            Button("Undo") {
                if !strokes.isEmpty {
                    strokes.removeLast()
                }
            }
            .disabled(strokes.isEmpty)
            .controlSize(.small)

            Button("Clear") {
                strokes.removeAll()
                cropRect = nil
            }
            .disabled(strokes.isEmpty && cropRect == nil)
            .controlSize(.small)

            if cropRect != nil {
                Button("Use full picture") {
                    cropRect = nil
                }
                .controlSize(.small)
            }
        }
    }

    private func toolButton(_ title: String, systemName: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 5) {
                Image(systemName: systemName)
                Text(title)
            }
            .font(.system(size: 12, weight: .semibold))
            .padding(.horizontal, 10)
            .padding(.vertical, 5)
            .background(
                RoundedRectangle(cornerRadius: 7, style: .continuous)
                    .fill(selected ? Color.accentColor : Color.primary.opacity(0.08))
            )
            .foregroundColor(selected ? Color.white : Color.primary)
        }
        .buttonStyle(.plain)
    }

    // MARK: - Canvas

    private var canvas: some View {
        DrawCanvas(
            image: image,
            tool: tool,
            strokeColor: brushColors.indices.contains(brushColorIndex)
                ? brushColors[brushColorIndex].color
                : brushColors[0].color,
            strokeWidth: brushSizes.indices.contains(brushSizeIndex)
                ? brushSizes[brushSizeIndex]
                : brushSizes[0],
            strokes: $strokes,
            cropRect: $cropRect
        )
    }

    // MARK: - Footer with the drag card

    private var footer: some View {
        HStack(alignment: .center, spacing: 14) {
            DragCard(
                image: outputCache.preview(image: image, crop: cropRect, strokes: strokes),
                onCopy: { copyOutput() },
                onWillBeginDrag: { copyOutput() },
                onDragEnded: { onClose() }
            )

            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 6) {
                    Image(systemName: "arrow.right.circle.fill")
                        .font(.system(size: 40, weight: .bold))
                        .foregroundColor(.orange)
                        .offset(x: arrowShift ? 6 : -2)
                    VStack(alignment: .leading, spacing: 1) {
                        Text("INTO YOUR CHAT")
                            .font(.system(size: 13, weight: .heavy))
                            .foregroundColor(.orange)
                        Text("Hold and drag the card this way")
                            .font(.system(size: 12, weight: .semibold))
                    }
                }
                Text("New picture: \(outputPixelSize.width) × \(outputPixelSize.height) px. The app also copies it to the clipboard and closes this window when the drag ends.")
                    .font(.system(size: 11))
                    .foregroundColor(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }

            Spacer(minLength: 8)

            VStack(spacing: 8) {
                Button("Copy") {
                    copyOutput()
                }
                Button("Close") {
                    onClose()
                }
            }
        }
        .padding(12)
        .background(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .fill(Color.orange.opacity(0.10))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .stroke(Color.orange.opacity(0.55), lineWidth: 1.5)
        )
        .onAppear {
            withAnimation(.easeInOut(duration: 0.7).repeatForever(autoreverses: true)) {
                arrowShift = true
            }
        }
    }

    // MARK: - Output

    /// Size of the full-size output picture, without drawing it.
    private var outputPixelSize: (width: Int, height: Int) {
        guard let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil) else {
            return (Int(image.size.width), Int(image.size.height))
        }
        if let crop = cropRect?.intersection(CGRect(x: 0, y: 0, width: 1, height: 1)) {
            let width = Int((crop.width * CGFloat(cg.width)).rounded(.down))
            let height = Int((crop.height * CGFloat(cg.height)).rounded(.down))
            if width >= 8, height >= 8 {
                return (width, height)
            }
        }
        return (cg.width, cg.height)
    }

    /// Writes the new picture to disk and to the clipboard. On failure it copies the full picture.
    private func copyOutput() {
        var out = outputCache.full(image: image, crop: cropRect, strokes: strokes)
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
    }
}

// MARK: - Drawing canvas

/// The canvas owns the stroke in progress. Drag updates redraw only this view,
/// so the toolbar and the output picture do not change for each mouse move.
private struct DrawCanvas: View {
    let image: NSImage
    let tool: EditorTool
    let strokeColor: NSColor
    let strokeWidth: CGFloat
    @Binding var strokes: [BrushStroke]
    @Binding var cropRect: CGRect?

    @State private var currentStroke: BrushStroke?

    var body: some View {
        GeometryReader { geo in
            let container = CGRect(origin: .zero, size: geo.size)
            let fitted = fittedRect(imageSize: image.size, in: container)

            ZStack(alignment: .topLeading) {
                Color.black

                Image(nsImage: image)
                    .resizable()
                    .frame(width: fitted.width, height: fitted.height)
                    .position(x: fitted.midX, y: fitted.midY)

                if let cropRect, let marked = viewRect(for: cropRect, in: fitted) {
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

                Canvas { context, _ in
                    let all = strokes + (currentStroke.map { [$0] } ?? [])
                    for stroke in all {
                        guard let first = stroke.points.first else { continue }
                        var path = Path()
                        let start = viewPoint(first, in: fitted)
                        path.move(to: start)
                        if stroke.points.count == 1 {
                            path.addLine(to: CGPoint(x: start.x + 0.5, y: start.y))
                        } else {
                            for point in stroke.points.dropFirst() {
                                path.addLine(to: viewPoint(point, in: fitted))
                            }
                        }
                        context.stroke(
                            path,
                            with: .color(Color(nsColor: stroke.color)),
                            style: StrokeStyle(
                                lineWidth: max(2, stroke.widthFraction * fitted.width),
                                lineCap: .round,
                                lineJoin: .round
                            )
                        )
                    }
                }
                .allowsHitTesting(false)
            }
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0, coordinateSpace: .local)
                    .onChanged { value in
                        if tool == .brush {
                            handleBrushDrag(value.location, fitted: fitted)
                        } else {
                            handleCropDrag(value.startLocation, value.location, fitted: fitted)
                        }
                    }
                    .onEnded { value in
                        if tool == .brush {
                            handleBrushDrag(value.location, fitted: fitted)
                            finishStroke()
                        } else {
                            handleCropDrag(value.startLocation, value.location, fitted: fitted)
                        }
                    }
            )
            .onHover { hovering in
                if hovering {
                    NSCursor.crosshair.push()
                } else {
                    NSCursor.pop()
                }
            }
        }
        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .stroke(Color.primary.opacity(0.12), lineWidth: 1)
        )
        .onChange(of: tool) { _ in
            finishStroke()
        }
        .onDisappear {
            finishStroke()
        }
    }

    private func handleBrushDrag(_ location: CGPoint, fitted: CGRect) {
        guard fitted.width > 0, fitted.height > 0 else { return }
        let clampedX = min(max(location.x, fitted.minX), fitted.maxX)
        let clampedY = min(max(location.y, fitted.minY), fitted.maxY)
        let normalized = CGPoint(
            x: (clampedX - fitted.minX) / fitted.width,
            y: (clampedY - fitted.minY) / fitted.height
        )

        if var stroke = currentStroke {
            if let last = stroke.points.last {
                let dx = normalized.x - last.x
                let dy = normalized.y - last.y
                if dx * dx + dy * dy < 0.000004 {
                    return
                }
            }
            stroke.points.append(normalized)
            currentStroke = stroke
        } else {
            currentStroke = BrushStroke(points: [normalized], color: strokeColor, widthFraction: strokeWidth)
        }
    }

    private func finishStroke() {
        if let stroke = currentStroke {
            strokes.append(stroke)
        }
        currentStroke = nil
    }

    private func handleCropDrag(_ start: CGPoint, _ end: CGPoint, fitted: CGRect) {
        let raw = CGRect(
            x: min(start.x, end.x),
            y: min(start.y, end.y),
            width: abs(end.x - start.x),
            height: abs(end.y - start.y)
        ).intersection(fitted)

        guard raw.width > 4, raw.height > 4, fitted.width > 0, fitted.height > 0 else {
            cropRect = nil
            return
        }
        cropRect = CGRect(
            x: (raw.minX - fitted.minX) / fitted.width,
            y: (raw.minY - fitted.minY) / fitted.height,
            width: raw.width / fitted.width,
            height: raw.height / fitted.height
        )
    }
}

// MARK: - Geometry helpers

private func fittedRect(imageSize: CGSize, in container: CGRect) -> CGRect {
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

private func viewPoint(_ normalized: CGPoint, in fitted: CGRect) -> CGPoint {
    CGPoint(
        x: fitted.minX + normalized.x * fitted.width,
        y: fitted.minY + normalized.y * fitted.height
    )
}
