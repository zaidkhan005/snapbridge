import AVFoundation
import SwiftUI
import UIKit

struct ContentView: View {
    @EnvironmentObject private var model: SenderModel
    @Environment(\.scenePhase) private var scenePhase
    @State private var flashOpacity: Double = 0

    private enum Palette {
        static let background = Color(red: 0.043, green: 0.078, blue: 0.102)
        static let card = Color(red: 0.075, green: 0.133, blue: 0.173)
        static let inset = Color(red: 0.059, green: 0.118, blue: 0.157)
        static let text = Color(red: 0.902, green: 0.945, blue: 0.961)
        static let muted = Color(red: 0.561, green: 0.651, blue: 0.698)
        static let accent = Color(red: 0.176, green: 0.831, blue: 0.749)
        static let accentDark = Color(red: 0.024, green: 0.137, blue: 0.122)
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            CameraPreview(session: model.camera.session)
                .ignoresSafeArea()
            LinearGradient(
                colors: [Color.black.opacity(0.55), Color.black.opacity(0.05), Color.black.opacity(0.65)],
                startPoint: .top,
                endPoint: .bottom
            )
            .ignoresSafeArea()

            VStack(spacing: 0) {
                topBar
                Spacer()
                bottomBar
            }

            if model.camera.needsPermission {
                permissionPanel
            }

            Color.white
                .opacity(flashOpacity)
                .ignoresSafeArea()
                .allowsHitTesting(false)
        }
        .background(Palette.background)
        .preferredColorScheme(.dark)
        .onAppear { model.start() }
        .onDisappear { model.stop() }
        .onChange(of: scenePhase) { phase in
            if phase == .active {
                model.start()
            } else if phase == .background {
                model.stop()
            }
        }
        .onChange(of: model.flashToken) { _ in
            flashOpacity = 0.78
            withAnimation(.easeOut(duration: 0.28)) {
                flashOpacity = 0
            }
        }
        .sheet(item: $model.sheet) { sheet in
            switch sheet {
            case .chooser:
                ReceiverChooserSheet()
                    .environmentObject(model)
            case .pairing(let request):
                PairingSheet(request: request)
                    .environmentObject(model)
            }
        }
    }

    // MARK: - Top bar

    private var topBar: some View {
        VStack(spacing: 10) {
            HStack(spacing: 8) {
                HStack(spacing: 8) {
                    Circle()
                        .fill(pillDotColor)
                        .frame(width: 9, height: 9)
                    Text(model.pillText)
                        .font(.system(size: 14, weight: .bold))
                        .foregroundColor(.white)
                        .lineLimit(1)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .background(pillBackground)
                .clipShape(Capsule())
                .onTapGesture { model.openChooser() }

                Button(action: { model.openChooser() }) {
                    Text("Devices")
                        .font(.system(size: 13, weight: .bold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 10)
                        .background(Color.white.opacity(0.16))
                        .clipShape(Capsule())
                }
            }

            HStack(spacing: 6) {
                TextField("Receiver IP:Port (port 8765)", text: $model.manualText)
                    .keyboardType(.numbersAndPunctuation)
                    .autocorrectionDisabled()
                    .textInputAutocapitalization(.never)
                    .font(.system(size: 14))
                    .foregroundColor(.white)
                    .padding(.horizontal, 12)
                    .frame(height: 40)
                    .background(Palette.inset)
                    .clipShape(RoundedRectangle(cornerRadius: 12))

                Button(action: { model.applyManual() }) {
                    Text("Use")
                        .font(.system(size: 13, weight: .bold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 14)
                        .frame(height: 40)
                        .background(Color.white.opacity(0.18))
                        .clipShape(RoundedRectangle(cornerRadius: 12))
                }
            }
            .padding(5)
            .background(Color.black.opacity(0.38))
            .clipShape(RoundedRectangle(cornerRadius: 16))
        }
        .padding(.horizontal, 16)
        .padding(.top, 8)
    }

    private var pillBackground: Color {
        switch model.pillKind {
        case .connected: return Color(red: 0.086, green: 0.478, blue: 0.227)
        case .manual: return Color(red: 0.082, green: 0.345, blue: 0.690)
        case .fallback: return Color(red: 0.478, green: 0.322, blue: 0.0)
        case .error: return Color(red: 0.702, green: 0.149, blue: 0.118)
        case .searching: return Color.black.opacity(0.45)
        }
    }

    private var pillDotColor: Color {
        switch model.pillKind {
        case .searching, .fallback: return Color(red: 1.0, green: 0.784, blue: 0.341)
        default: return .white
        }
    }

    // MARK: - Bottom bar

    private var bottomBar: some View {
        VStack(spacing: 16) {
            if model.indicatorVisible {
                Text((model.indicatorKind == .success ? "✓ " : "") + model.indicatorText)
                    .font(.system(size: 14, weight: .bold))
                    .foregroundColor(.white)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 18)
                    .padding(.vertical, 10)
                    .background(indicatorBackground)
                    .clipShape(Capsule())
                    .padding(.horizontal, 24)
            }

            HStack {
                Button(action: { model.camera.flip() }) {
                    Text("Flip")
                        .font(.system(size: 14, weight: .bold))
                        .foregroundColor(.white)
                        .frame(width: 76, height: 44)
                        .background(Color.white.opacity(model.camera.canFlip ? 0.2 : 0.08))
                        .clipShape(Capsule())
                }
                .disabled(!model.camera.canFlip)

                Spacer()

                Button(action: { model.shutterPressed() }) {
                    ZStack {
                        Circle()
                            .stroke(Color.white.opacity(0.75), lineWidth: 3)
                            .frame(width: 94, height: 94)
                        Circle()
                            .fill(Color.white)
                            .frame(width: 80, height: 80)
                    }
                }
                .disabled(model.isSending)
                .opacity(model.isSending ? 0.55 : 1)
                .accessibilityLabel("Capture and send photo")

                Spacer()

                Color.clear
                    .frame(width: 76, height: 44)
            }
            .padding(.horizontal, 24)
        }
        .padding(.bottom, 18)
    }

    private var indicatorBackground: Color {
        switch model.indicatorKind {
        case .success: return Color(red: 0.086, green: 0.478, blue: 0.227)
        case .error: return Color(red: 0.702, green: 0.149, blue: 0.118)
        case .neutral: return Color.black.opacity(0.62)
        }
    }

    // MARK: - Camera permission

    private var permissionPanel: some View {
        VStack(spacing: 10) {
            Text("Camera access")
                .font(.system(size: 20, weight: .bold))
                .foregroundColor(.white)
            Text("SnapBridge Shutter needs the camera to take photos for your receiver.")
                .font(.system(size: 14))
                .foregroundColor(Palette.muted)
                .multilineTextAlignment(.center)
            Button(action: { openCameraPermission() }) {
                Text(permissionButtonTitle)
                    .font(.system(size: 15, weight: .bold))
                    .foregroundColor(Palette.accentDark)
                    .padding(.horizontal, 22)
                    .padding(.vertical, 12)
                    .background(Palette.accent)
                    .clipShape(Capsule())
            }
            .padding(.top, 4)
        }
        .padding(24)
        .background(Palette.card)
        .clipShape(RoundedRectangle(cornerRadius: 22))
        .padding(.horizontal, 28)
    }

    private var permissionButtonTitle: String {
        AVCaptureDevice.authorizationStatus(for: .video) == .notDetermined ? "Allow camera" : "Open settings"
    }

    private func openCameraPermission() {
        let status = AVCaptureDevice.authorizationStatus(for: .video)
        if status == .notDetermined {
            model.camera.requestPermission()
        } else if let url = URL(string: UIApplication.openSettingsURLString) {
            UIApplication.shared.open(url)
        }
    }
}
