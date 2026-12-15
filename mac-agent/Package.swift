// swift-tools-version: 6.0
import PackageDescription

// No third-party packages. The library holds all logic (no AppKit); the executable only wires macOS events to it.
let package = Package(
    name: "play-tracker-agent",
    platforms: [.macOS(.v14)],
    products: [.executable(name: "play-tracker-agent", targets: ["play-tracker-agent"])],
    targets: [
        .target(name: "PlayTrackerAgentCore"),
        .executableTarget(name: "play-tracker-agent", dependencies: ["PlayTrackerAgentCore"]),
        .testTarget(name: "PlayTrackerAgentCoreTests", dependencies: ["PlayTrackerAgentCore"]),
    ]
)
