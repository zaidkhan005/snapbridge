import AppKit

// Entry point. The app has no Dock icon (LSUIElement) and lives in the menu bar.
private let application = NSApplication.shared
private let appDelegate = AppDelegate()
application.delegate = appDelegate
application.setActivationPolicy(.accessory)
application.run()
