import AppKit
import SwiftUI

/// The main SnapBridge window.
struct AppWindowView: View {
    @ObservedObject var model: AppModel
    @ObservedObject var updates: UpdateManager

    var body: some View {
        ZStack(alignment: .topLeading) {
            VStack(alignment: .leading, spacing: 14) {
                header
                statusCard
                deviceCard
                pairingCard
                permissionCard
                startupCard
                Spacer(minLength: 0)
                footer
            }
            .padding(22)
            .frame(width: 430, height: 800, alignment: .topLeading)
            .background(Color(nsColor: .windowBackgroundColor))

            if updates.updateRequired {
                UpdateOverlayView(updates: updates)
                    .frame(width: 430, height: 800)
            }
        }
        .frame(width: 430, height: 800)
    }

    private var header: some View {
        HStack(spacing: 12) {
            ZStack {
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .fill(
                        LinearGradient(
                            colors: [
                                Color(red: 0.05, green: 0.45, blue: 0.40),
                                Color(red: 0.03, green: 0.16, blue: 0.22)
                            ],
                            startPoint: .topLeading,
                            endPoint: .bottomTrailing
                        )
                    )
                    .frame(width: 46, height: 46)
                Image(systemName: "camera.fill")
                    .font(.system(size: 20, weight: .semibold))
                    .foregroundColor(.white)
            }
            VStack(alignment: .leading, spacing: 2) {
                Text("SnapBridge")
                    .font(.system(size: 20, weight: .bold))
                Text("Photo receiver for your Android phone")
                    .font(.system(size: 12))
                    .foregroundColor(.secondary)
            }
            Spacer()
        }
    }

    private var statusCard: some View {
        card("RECEIVER") {
            HStack(spacing: 8) {
                Circle()
                    .fill(Color.green)
                    .frame(width: 9, height: 9)
                Text("Receiver is on")
                    .font(.system(size: 14, weight: .semibold))
                Spacer()
                Text("Port \(Int(serverPort))")
                    .font(.system(size: 12).monospacedDigit())
                    .foregroundColor(.secondary)
            }
            HStack(spacing: 6) {
                Text("Mac address")
                    .font(.system(size: 13))
                    .foregroundColor(.secondary)
                Text(model.addressText)
                    .font(.system(size: 13, weight: .medium))
                    .textSelection(.enabled)
                Spacer()
            }
            Text("Open SnapBridge Shutter on your phone. It finds this Mac on Wi-Fi or on your phone's hotspot.")
                .font(.system(size: 12))
                .foregroundColor(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    private var deviceCard: some View {
        card("YOUR DEVICES") {
            HStack(spacing: 8) {
                Image(systemName: "iphone")
                    .foregroundColor(.accentColor)
                if let name = model.selectedPhoneName {
                    Text("Your phone: \(name)")
                        .font(.system(size: 13, weight: .semibold))
                } else {
                    Text("No phone selected yet")
                        .font(.system(size: 13))
                        .foregroundColor(.secondary)
                }
                Spacer()
                if model.selectedPhoneId != nil {
                    Button("Clear") {
                        model.selectPhone(id: nil)
                    }
                    .controlSize(.small)
                }
            }
            Text("This Mac: \(model.macName)")
                .font(.system(size: 12))
                .foregroundColor(.secondary)

            if model.phones.isEmpty {
                Text("Open SnapBridge Shutter on your phone and choose this Mac there. The phone shows up here by itself.")
                    .font(.system(size: 11))
                    .foregroundColor(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                ForEach(model.phones.prefix(4)) { phone in
                    Button {
                        model.selectPhone(id: phone.id)
                    } label: {
                        HStack(spacing: 6) {
                            Image(systemName: phone.id == model.selectedPhoneId ? "checkmark.circle.fill" : "circle")
                                .foregroundColor(phone.id == model.selectedPhoneId ? .accentColor : .secondary)
                            Text(phone.name)
                                .font(.system(size: 12))
                            Spacer()
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }
            }
            Text("The choice is saved and shared with the phone app. Photos from any phone still arrive.")
                .font(.system(size: 11))
                .foregroundColor(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    private var pairingCard: some View {
        card("PAIRING") {
            HStack(spacing: 10) {
                Text(model.pairingCode)
                    .font(.system(size: 24, weight: .bold).monospacedDigit())
                    .tracking(3)
                    .textSelection(.enabled)
                Spacer()
                Button("New code") {
                    model.newPairingCode()
                }
                .controlSize(.small)
            }
            Text("Type this 6-digit code in SnapBridge Shutter on your phone one time. Phones without the code cannot send photos.")
                .font(.system(size: 11))
                .foregroundColor(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    private var permissionCard: some View {
        card("LOCAL NETWORK ACCESS") {
            switch model.permission {
            case .checking:
                HStack(spacing: 8) {
                    ProgressView()
                        .controlSize(.small)
                    Text("Checking Local Network access...")
                        .font(.system(size: 13))
                }
            case .allowed:
                HStack(spacing: 8) {
                    Image(systemName: "checkmark.circle.fill")
                        .foregroundColor(.green)
                    Text("Allowed. Your phone can find this Mac.")
                        .font(.system(size: 13))
                    Spacer()
                    Button("Check again") {
                        model.refreshPermission(showChecking: true)
                    }
                    .controlSize(.small)
                }
            case .denied:
                permissionProblem(
                    title: "Blocked. Your phone cannot find this Mac.",
                    detail: "macOS did not get the Allow click. Open System Settings, go to Privacy & Security > Local Network, and turn on SnapBridge. Then quit SnapBridge from the menu bar and open it again."
                )
            case .unknown:
                permissionProblem(
                    title: "Could not check Local Network access.",
                    detail: "If your phone cannot find this Mac, open System Settings, go to Privacy & Security > Local Network, and turn on SnapBridge."
                )
            }
        }
    }

    private func permissionProblem(title: String, detail: String) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Image(systemName: "exclamationmark.triangle.fill")
                    .foregroundColor(.orange)
                Text(title)
                    .font(.system(size: 13, weight: .semibold))
                    .fixedSize(horizontal: false, vertical: true)
            }
            Text(detail)
                .font(.system(size: 12))
                .foregroundColor(.secondary)
                .fixedSize(horizontal: false, vertical: true)
            HStack(spacing: 8) {
                Button("Open Local Network Settings") {
                    openLocalNetworkSettings()
                }
                .buttonStyle(.borderedProminent)
                Button("Check again") {
                    model.refreshPermission(showChecking: true)
                }
            }
        }
    }

    private var startupCard: some View {
        card("STARTUP") {
            Toggle(isOn: Binding(
                get: { model.launchAtLogin },
                set: { model.setLaunchAtLogin($0) }
            )) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Open SnapBridge at login")
                        .font(.system(size: 13))
                    Text("Start the receiver by itself when you sign in to this Mac.")
                        .font(.system(size: 11))
                        .foregroundColor(.secondary)
                }
            }
            .toggleStyle(.switch)

            if let note = model.launchAtLoginNote {
                Text(note)
                    .font(.system(size: 11))
                    .foregroundColor(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private var footer: some View {
        VStack(alignment: .leading, spacing: 8) {
            Divider()
            Text("SnapBridge keeps running in the menu bar when you close this window. Use the camera icon there to open this window again or to quit.")
                .font(.system(size: 11))
                .foregroundColor(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    private func card<Content: View>(_ title: String, @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(title)
                .font(.system(size: 11, weight: .semibold))
                .foregroundColor(.secondary)
                .tracking(0.8)
            content()
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(Color(nsColor: .controlBackgroundColor))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .stroke(Color.primary.opacity(0.08), lineWidth: 1)
        )
    }

    private func openLocalNetworkSettings() {
        if let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_LocalNetwork") {
            NSWorkspace.shared.open(url)
        }
    }
}

/// Full-window prompt shown when GitHub has a newer Mac package.
/// It covers the window, so the app cannot be used until it is updated.
struct UpdateOverlayView: View {
    @ObservedObject var updates: UpdateManager

    var body: some View {
        ZStack {
            Color.black.opacity(0.62)
            VStack(spacing: 12) {
                Image(systemName: "arrow.down.circle.fill")
                    .font(.system(size: 40, weight: .semibold))
                    .foregroundColor(.orange)
                Text("Update required")
                    .font(.system(size: 20, weight: .bold))
                Text(updates.latestVersion.isEmpty
                     ? "A new version of SnapBridge for Mac is on GitHub. Update now to keep using SnapBridge."
                     : "Version \(updates.latestVersion) of SnapBridge for Mac is on GitHub. Update now to keep using SnapBridge.")
                    .font(.system(size: 13))
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
                    .foregroundColor(.secondary)

                if !updates.latestNotes.isEmpty {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("What is new")
                            .font(.system(size: 12, weight: .semibold))
                        ForEach(updates.latestNotes, id: \.self) { note in
                            Text("• \(note)")
                                .font(.system(size: 11))
                                .foregroundColor(.secondary)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }

                progressArea

                if case .failed(let message) = updates.phase {
                    Text(message)
                        .font(.system(size: 11))
                        .foregroundColor(.red)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                }

                Button(action: { updates.startUpdate() }) {
                    Text(buttonTitle)
                        .font(.system(size: 14, weight: .semibold))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 6)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .disabled(isBusy)

                Button("Open release page on GitHub") {
                    NSWorkspace.shared.open(UpdateManager.releasePageURL)
                }
                .buttonStyle(.link)
                .font(.system(size: 11))
            }
            .padding(22)
            .frame(width: 350)
            .background(
                RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .fill(Color(nsColor: .windowBackgroundColor))
            )
            .overlay(
                RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .stroke(Color.primary.opacity(0.12), lineWidth: 1)
            )
            .shadow(color: .black.opacity(0.3), radius: 18, y: 8)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .contentShape(Rectangle())
    }

    private var isBusy: Bool {
        switch updates.phase {
        case .downloading(_), .preparing:
            return true
        case .idle, .failed(_):
            return false
        }
    }

    private var buttonTitle: String {
        switch updates.phase {
        case .idle:
            return "Update now"
        case .downloading(_):
            return "Downloading update..."
        case .preparing:
            return "Installing update..."
        case .failed(_):
            return "Try again"
        }
    }

    @ViewBuilder
    private var progressArea: some View {
        switch updates.phase {
        case .downloading(let progress):
            ProgressView(value: progress)
                .frame(width: 240)
            Text("\(Int(progress * 100))%")
                .font(.system(size: 11).monospacedDigit())
                .foregroundColor(.secondary)
        case .preparing:
            ProgressView()
                .controlSize(.small)
            Text("SnapBridge will restart by itself.")
                .font(.system(size: 11))
                .foregroundColor(.secondary)
        case .idle, .failed(_):
            EmptyView()
        }
    }
}

/// Owns the main window.
final class SnapBridgeWindowController: NSWindowController {
    init(model: AppModel, updates: UpdateManager) {
        let hosting = NSHostingController(rootView: AppWindowView(model: model, updates: updates))
        let window = NSWindow(contentViewController: hosting)
        window.title = "SnapBridge"
        window.styleMask = [.titled, .closable, .miniaturizable]
        window.isReleasedWhenClosed = false
        window.setContentSize(NSSize(width: 430, height: 800))
        window.center()
        super.init(window: window)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func show() {
        showWindow(nil)
        window?.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }
}
