// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "BakoIOS",
    defaultLocalization: "zh-Hans",
    platforms: [
        .iOS(.v17),
        .macOS(.v14),
    ],
    products: [
        .library(name: "CBakoCore", targets: ["CBakoCore"]),
        .library(name: "BakoIOSApp", targets: ["BakoApp"]),
    ],
    targets: [
        .target(
            name: "CBakoCore",
            path: "Sources/CBakoCore",
            publicHeadersPath: "include",
            cxxSettings: [
                .headerSearchPath("../../../runtime/core/include"),
            ],
            linkerSettings: [
                .linkedFramework("Foundation"),
                .linkedFramework("Metal"),
                .linkedFramework("MetalKit"),
                .linkedFramework("Accelerate"),
            ]
        ),
        .target(
            name: "BakoApp",
            dependencies: ["CBakoCore"],
            path: "Sources/BakoApp"
        ),
    ],
    cxxLanguageStandard: .cxx17
)
