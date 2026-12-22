import SwiftUI

@main
struct SnapBridgeShutterApp: App {
    @StateObject private var model = SenderModel()

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(model)
                .preferredColorScheme(.dark)
        }
    }
}
