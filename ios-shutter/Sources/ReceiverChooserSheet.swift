import SwiftUI

/// Lists the SnapBridge receivers found on the local network.
struct ReceiverChooserSheet: View {
    @EnvironmentObject private var model: SenderModel

    private let accent = Color(red: 0.176, green: 0.831, blue: 0.749)
    private let muted = Color(red: 0.561, green: 0.651, blue: 0.698)
    private let card = Color(red: 0.075, green: 0.133, blue: 0.173)

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("Choose your receiver")
                .font(.system(size: 22, weight: .bold))
                .foregroundColor(.white)

            if model.receivers.isEmpty {
                Text("No receivers found yet. Keep both devices on the same network and open SnapBridge on the receiver.")
                    .font(.system(size: 14))
                    .foregroundColor(muted)
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                ScrollView {
                    VStack(spacing: 8) {
                        ForEach(model.receivers) { receiver in
                            Button(action: { model.selectReceiver(receiver) }) {
                                HStack(spacing: 10) {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(receiver.name)
                                            .font(.system(size: 15, weight: .bold))
                                            .foregroundColor(.white)
                                            .lineLimit(1)
                                        Text(receiver.address)
                                            .font(.system(size: 12))
                                            .foregroundColor(muted)
                                            .lineLimit(1)
                                    }
                                    Spacer()
                                    if model.selectedReceiverId == receiver.id {
                                        Text("✓")
                                            .font(.system(size: 16, weight: .bold))
                                            .foregroundColor(accent)
                                    }
                                }
                                .padding(14)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .background(Color.white.opacity(0.07))
                                .clipShape(RoundedRectangle(cornerRadius: 14))
                            }
                        }
                    }
                }
            }

            Spacer(minLength: 0)

            Button(action: { model.sheet = nil }) {
                Text("Close")
                    .font(.system(size: 15, weight: .bold))
                    .foregroundColor(.white)
                    .frame(maxWidth: .infinity)
                    .frame(height: 46)
                    .background(Color.white.opacity(0.12))
                    .clipShape(Capsule())
            }
        }
        .padding(22)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .background(card.ignoresSafeArea())
        .preferredColorScheme(.dark)
        .presentationDetents([.medium, .large])
    }
}
