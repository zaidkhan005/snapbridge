import SwiftUI
import UIKit

struct ContentView: View {
    @EnvironmentObject private var model: ReceiverModel
    @Environment(\.scenePhase) private var scenePhase

    private enum Palette {
        static let background = Color(red: 0.043, green: 0.078, blue: 0.102)
        static let card = Color(red: 0.075, green: 0.133, blue: 0.173)
        static let inset = Color(red: 0.059, green: 0.118, blue: 0.157)
        static let text = Color(red: 0.902, green: 0.945, blue: 0.961)
        static let muted = Color(red: 0.561, green: 0.651, blue: 0.698)
        static let accent = Color(red: 0.176, green: 0.831, blue: 0.749)
        static let accentDark = Color(red: 0.024, green: 0.137, blue: 0.122)
        static let button = Color(red: 0.118, green: 0.204, blue: 0.259)
        static let good = Color(red: 0.204, green: 0.827, blue: 0.6)
        static let bad = Color(red: 0.973, green: 0.443, blue: 0.443)
    }

    var body: some View {
        ZStack {
            Palette.background.ignoresSafeArea()
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    header
                    statusCard
                    pairingCard
                    sendersCard
                    photoCard
                    Text("Photos are saved to your photo library. With background listening on, SnapBridge Receiver keeps running when you switch apps.")
                        .font(.system(size: 12))
                        .foregroundColor(Palette.muted)
                        .multilineTextAlignment(.center)
                        .frame(maxWidth: .infinity)
                        .padding(.top, 2)
                }
                .padding(.horizontal, 20)
                .padding(.top, 16)
                .padding(.bottom, 28)
            }
        }
        .preferredColorScheme(.dark)
        .onAppear {
            model.start()
            model.enterForeground()
        }
        .onDisappear { model.stop() }
        .onChange(of: scenePhase) { phase in
            if phase == .active {
                model.start()
                model.enterForeground()
            } else if phase == .background {
                model.enterBackground()
            }
        }
    }

    // MARK: - Header

    private var header: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("SnapBridge Receiver")
                .font(.system(size: 26, weight: .bold))
                .foregroundColor(Palette.text)
            Text("Receive photos from SnapBridge shutter and receiver apps on the same network.")
                .font(.system(size: 13))
                .foregroundColor(Palette.muted)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    // MARK: - Status card

    private var statusCard: some View {
        Card {
            HStack(alignment: .center, spacing: 12) {
                Circle()
                    .fill(model.isRunning ? Palette.good : Palette.bad)
                    .frame(width: 10, height: 10)
                VStack(alignment: .leading, spacing: 2) {
                    Text(model.isRunning ? "Receiver is on" : "Receiver is off")
                        .font(.system(size: 16, weight: .bold))
                        .foregroundColor(Palette.text)
                    Text(statusDetail)
                        .font(.system(size: 13))
                        .foregroundColor(Palette.muted)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 0)
            }
            backgroundRow
        }
    }

    // MARK: - Background listening

    private var backgroundRow: some View {
        VStack(alignment: .leading, spacing: 8) {
            Divider()
                .background(Palette.muted.opacity(0.25))
                .padding(.top, 12)
            Toggle(isOn: Binding(
                get: { model.backgroundListening },
                set: { model.setBackgroundListening($0) }
            )) {
                Text("Keep listening in the background")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundColor(Palette.text)
            }
            .tint(Palette.accent)
            if model.backgroundListening {
                Text("Listening notice is on. When you use other apps, SnapBridge stays on and new photos pop up as silent notifications with the picture.")
                    .font(.system(size: 12))
                    .foregroundColor(Palette.muted)
                    .fixedSize(horizontal: false, vertical: true)
                if !model.notificationsAllowed {
                    Text("Notifications are off for SnapBridge. Allow them in Settings so photos can pop up. The receiver still saves every photo.")
                        .font(.system(size: 12))
                        .foregroundColor(Palette.bad)
                        .fixedSize(horizontal: false, vertical: true)
                }
            } else {
                Text("Background listening is off. The receiver stops when SnapBridge leaves the screen.")
                    .font(.system(size: 12))
                    .foregroundColor(Palette.muted)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private var statusDetail: String {
        let addressText = model.addresses.isEmpty ? "no network address yet" : model.addresses.joined(separator: ", ")
        return "Port 8765  •  \(addressText)"
    }

    // MARK: - Pairing card

    private var pairingCard: some View {
        Card {
            SectionTitle(text: "PAIRING")
            HStack(alignment: .center, spacing: 10) {
                Text(model.pairingCode)
                    .font(.system(size: 38, weight: .bold, design: .monospaced))
                    .foregroundColor(Palette.text)
                    .lineLimit(1)
                    .minimumScaleFactor(0.6)
                Spacer(minLength: 0)
                Button(action: { model.newCode() }) {
                    Text("New code")
                        .font(.system(size: 14, weight: .bold))
                        .foregroundColor(Palette.accentDark)
                        .padding(.horizontal, 16)
                        .frame(height: 40)
                        .background(Palette.accent)
                        .clipShape(RoundedRectangle(cornerRadius: 12))
                }
            }
            .padding(.top, 6)
            Text("Type this 6-digit code in the sender app. Paired senders stay paired after a new code.")
                .font(.system(size: 12))
                .foregroundColor(Palette.muted)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.top, 4)
        }
    }

    // MARK: - Senders card

    private var sendersCard: some View {
        Card {
            SectionTitle(text: "YOUR SENDERS")
            Text(chosenText)
                .font(.system(size: 14))
                .foregroundColor(Palette.text)
                .lineLimit(1)
                .padding(.top, 8)

            if model.senders.isEmpty {
                Text("No senders yet. Senders appear here after they pair.")
                    .font(.system(size: 13))
                    .foregroundColor(Palette.muted)
                    .padding(.top, 8)
            } else {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(model.senders) { sender in
                        Button(action: { model.selectSender(sender) }) {
                            Text(senderRow(sender))
                                .font(.system(size: 14, weight: model.selectedSenderId == sender.id ? .bold : .regular))
                                .foregroundColor(model.selectedSenderId == sender.id ? Palette.accent : Palette.text)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .padding(.vertical, 9)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.top, 2)
            }

            Button(action: { model.clearSelectedSender() }) {
                Text("Clear")
                    .font(.system(size: 13, weight: .bold))
                    .foregroundColor(Palette.text)
                    .padding(.horizontal, 16)
                    .frame(height: 38)
                    .background(Palette.button)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
            }
            .disabled(model.selectedSenderId == nil)
            .opacity(model.selectedSenderId == nil ? 0.45 : 1)
            .padding(.top, 6)
        }
    }

    private var chosenText: String {
        if let name = model.selectedSenderName {
            return "Chosen sender: \(name)"
        }
        return "Chosen sender: none"
    }

    private func senderRow(_ sender: SenderRecord) -> String {
        let mark = model.selectedSenderId == sender.id ? "✓ " : ""
        return "\(mark)\(sender.displayName)  (\(sender.id))"
    }

    // MARK: - Photo card

    private var photoCard: some View {
        Card {
            SectionTitle(text: "LAST PHOTO")
            Group {
                if let image = model.lastPhoto {
                    Image(uiImage: image)
                        .resizable()
                        .scaledToFit()
                        .frame(maxWidth: .infinity)
                        .frame(height: 190)
                        .background(Palette.inset)
                        .clipShape(RoundedRectangle(cornerRadius: 14))
                } else {
                    ZStack {
                        RoundedRectangle(cornerRadius: 14).fill(Palette.inset)
                        Text("No photo yet")
                            .font(.system(size: 14))
                            .foregroundColor(Palette.muted)
                    }
                    .frame(height: 190)
                }
            }
            .padding(.top, 10)

            Text(model.lastPhoto == nil ? "No photo yet" : "From \(model.lastPhotoFrom)")
                .font(.system(size: 15, weight: .bold))
                .foregroundColor(Palette.text)
                .lineLimit(1)
                .padding(.top, 10)

            Text(model.lastPhoto == nil
                ? "New photos appear here and are saved to Pictures in your photo library."
                : "Received at \(model.lastPhotoTime)")
                .font(.system(size: 13))
                .foregroundColor(Palette.muted)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.top, 2)

            if !model.photoNotice.isEmpty {
                Text("✓ \(model.photoNotice)")
                    .font(.system(size: 13, weight: .bold))
                    .foregroundColor(Palette.accent)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(Palette.accentDark)
                    .clipShape(Capsule())
                    .padding(.top, 10)
            }
        }
    }
}

// MARK: - Shared pieces

private struct Card<Content: View>: View {
    let content: Content

    init(@ViewBuilder content: () -> Content) {
        self.content = content()
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            content
        }
        .padding(18)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(red: 0.075, green: 0.133, blue: 0.173))
        .clipShape(RoundedRectangle(cornerRadius: 20, style: .continuous))
    }
}

private struct SectionTitle: View {
    let text: String

    var body: some View {
        Text(text)
            .font(.system(size: 11, weight: .bold))
            .kerning(1.2)
            .foregroundColor(Color(red: 0.176, green: 0.831, blue: 0.749))
    }
}
