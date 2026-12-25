// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "QuestMac",
    platforms: [.macOS(.v14)],
    targets: [
        // The ONLY code that touches Apple's private CGVirtualDisplay classes.
        .target(name: "CVirtualDisplay", linkerSettings: [.linkedFramework("CoreGraphics")]),
        // Runs each virtual display in a child process and controls it.
        .target(name: "DisplayHostKit", dependencies: ["CVirtualDisplay"]),
        .executableTarget(name: "qmprobe", dependencies: ["DisplayHostKit"]),
        .testTarget(name: "DisplayHostKitTests", dependencies: ["DisplayHostKit"]),
    ]
)
