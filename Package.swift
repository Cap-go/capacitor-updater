// swift-tools-version: 5.9
import PackageDescription

// `cap sync` rewrites the capgo-updater-features blocks below via
// scripts/configure-dependencies.mjs. By default, optional internal/dev-only
// features (shake menu, preview sessions, runtime URL/appId overrides) are
// excluded from compilation so production App Store binaries do not ship
// unused dynamic or hidden-gesture code.
let package = Package(
    name: "CapgoCapacitorUpdater",
    platforms: [.iOS(.v16)],
    products: [
        .library(
            name: "CapgoCapacitorUpdater",
            targets: ["CapacitorUpdaterPlugin"])
    ],
    dependencies: [
        .package(url: "https://github.com/ionic-team/capacitor.git", from: "9.0.0")
    ],
    targets: [
        // Shared Rust updater core (core/), built by scripts/build-core.sh ios.
        .binaryTarget(
            name: "CapgoUpdaterCore",
            path: "ios/Frameworks/CapgoUpdaterCore.xcframework"),
        .target(
            name: "CapacitorUpdaterPlugin",
            dependencies: [
                "CapgoUpdaterCore",
                .product(name: "Capacitor", package: "capacitor")
            ],
            path: "ios/Sources/CapacitorUpdaterPlugin",
            // capgo-updater-features:begin
            // capgo-updater-features: shakeMenu=false, preview=false, allowModifyUrl=false, allowModifyAppId=false, autoSplashscreen=false, encryption=false
            exclude: [
                "Info.plist",
                "PreviewSession.swift",
                "ShakeMenu.swift",
                "WKWebView+CapgoObjcBridge.swift",
            ],
            resources: [
                .copy("PrivacyInfo.xcprivacy"),
            ],
            swiftSettings: [],
            // capgo-updater-features:end
            linkerSettings: [
                .linkedLibrary("z")
            ]
        ),
        .testTarget(
            name: "CapacitorUpdaterPluginTests",
            dependencies: [
                "CapacitorUpdaterPlugin"
            ],
            path: "ios/Tests/CapacitorUpdaterPluginTests",
            // capgo-updater-test-features:begin
            // capgo-updater-test-features: shakeMenu=false, preview=false, allowModifyUrl=false, allowModifyAppId=false, autoSplashscreen=false, encryption=false
            swiftSettings: []
            // capgo-updater-test-features:end
        )
    ],
    swiftLanguageVersions: [.v5]
)
