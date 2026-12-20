import CoreGraphics
import Foundation

let serverPort: UInt16 = 8765
let bonjourServiceName = "SnapBridgeMac"
let bonjourServiceType = "_snapbridge._tcp"
let latestFileURL = URL(fileURLWithPath: "/tmp/snap_latest.jpg")
let testFileURL = URL(fileURLWithPath: "/tmp/snap_test.jpg")
let recentPhotoDirectory = URL(fileURLWithPath: "/tmp/snapbridge_recent", isDirectory: true)
let maxUploadBytes = 25 * 1024 * 1024
let thumbnailWidth: CGFloat = 220
let thumbnailHeight: CGFloat = 160
let thumbnailPadding: CGFloat = 20
let thumbnailLifetime: TimeInterval = 15
/// How many recent photos can stay in the thumbnail column.
let thumbnailStackMax = 5
/// Vertical distance between two stacked thumbnails. The top strip of each
/// older card, with its close button, stays visible.
let thumbnailStackStep: CGFloat = 46
