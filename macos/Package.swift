// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "Rafale",
    platforms: [.macOS(.v14)],
    targets: [
        .executableTarget(name: "Rafale", path: "Sources/Rafale"),
        .executableTarget(name: "rafale-host", path: "Sources/rafale-host"),
    ]
)
