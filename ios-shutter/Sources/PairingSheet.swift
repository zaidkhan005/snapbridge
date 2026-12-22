import SwiftUI

/// Asks for the 6-digit code that the receiver shows in its window.
struct PairingSheet: View {
    let request: PairingRequest
    @EnvironmentObject private var model: SenderModel
    @State private var code = ""
    @FocusState private var codeFocused: Bool

    private let accent = Color(red: 0.176, green: 0.831, blue: 0.749)
    private let accentDark = Color(red: 0.024, green: 0.137, blue: 0.122)
    private let card = Color(red: 0.075, green: 0.133, blue: 0.173)

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("Pair with your receiver")
                .font(.system(size: 22, weight: .bold))
                .foregroundColor(.white)

            Text("Type the 6-digit code that SnapBridge shows in its window on \(request.name).")
                .font(.system(size: 14))
                .foregroundColor(Color(red: 0.561, green: 0.651, blue: 0.698))
                .fixedSize(horizontal: false, vertical: true)

            TextField("000000", text: $code)
                .keyboardType(.numberPad)
                .focused($codeFocused)
                .font(.system(size: 30, weight: .bold, design: .monospaced))
                .foregroundColor(.white)
                .padding(.horizontal, 14)
                .frame(height: 56)
                .background(Color.white.opacity(0.08))
                .clipShape(RoundedRectangle(cornerRadius: 12))
                .onChange(of: code) { value in
                    let digits = value.filter { $0.isNumber }
                    code = String(digits.prefix(6))
                }

            if !model.pairError.isEmpty {
                Text(model.pairError)
                    .font(.system(size: 13))
                    .foregroundColor(Color(red: 1.0, green: 0.54, blue: 0.5))
                    .fixedSize(horizontal: false, vertical: true)
            }

            Spacer(minLength: 0)

            HStack(spacing: 12) {
                Button(action: { model.sheet = nil }) {
                    Text("Cancel")
                        .font(.system(size: 15, weight: .bold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 20)
                        .frame(height: 46)
                        .background(Color.white.opacity(0.12))
                        .clipShape(Capsule())
                }

                Spacer()

                Button(action: { model.submitPairing(code: code, request: request) }) {
                    Text(model.isPairing ? "Pairing…" : "Pair")
                        .font(.system(size: 15, weight: .bold))
                        .foregroundColor(accentDark)
                        .padding(.horizontal, 28)
                        .frame(height: 46)
                        .background(accent)
                        .clipShape(Capsule())
                }
                .disabled(model.isPairing)
                .opacity(model.isPairing ? 0.6 : 1)
            }
        }
        .padding(22)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .background(card.ignoresSafeArea())
        .preferredColorScheme(.dark)
        .presentationDetents([.height(350)])
        .onAppear { codeFocused = true }
    }
}
