// swift-tools-version: 5.9
import Foundation
import PackageDescription

let packageRoot = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
let infoPlistPath = packageRoot.appendingPathComponent("Sources/Info.plist").path

let package = Package(
    name: "SnapBridgeMac",
    platforms: [
        .macOS(.v13)
    ],
    products: [
        .executable(name: "SnapBridgeMac", targets: ["SnapBridgeMac"])
    ],
    targets: [
        .executableTarget(
            name: "SnapBridgeMac",
            path: "Sources",
            exclude: ["Info.plist"],
            linkerSettings: [
                // Embed Info.plist so macOS can show the Local Network prompt
                // and allow Bonjour advertising for a plain SwiftPM executable.
                .unsafeFlags(
                    [
                        "-Xlinker", "-sectcreate",
                        "-Xlinker", "__TEXT",
                        "-Xlinker", "__info_plist",
                        "-Xlinker", infoPlistPath
                    ],
                    .when(platforms: [.macOS])
                )
            ]
        )
    ]
)
