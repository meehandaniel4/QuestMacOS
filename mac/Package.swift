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
        // Protocol and encryption. No system frameworks beyond CryptoKit.
        .target(name: "QuestMacCore"),
        // Screen capture and HEVC encoding.
        .target(name: "MacStream"),
        // The menu bar app.
        .executableTarget(name: "QuestMac", dependencies: ["DisplayHostKit", "QuestMacCore", "MacStream"]),
        // Hardware tests.
        .executableTarget(name: "qmprobe", dependencies: ["CVirtualDisplay", "DisplayHostKit", "MacStream"]),
        .testTarget(name: "DisplayHostKitTests", dependencies: ["DisplayHostKit"]),
        .testTarget(name: "QuestMacCoreTests", dependencies: ["QuestMacCore"]),
    ]
)
