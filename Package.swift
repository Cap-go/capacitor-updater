// swift-tools-version: 5.9
import PackageDescription

// `cap sync` rewrites the capgo-updater-features blocks below via
// scripts/configure-dependencies.mjs. On plugin major v8, checked-in defaults
// include shake/gesture native code unless `stripShakeMenu: true`. Preview and
// URL/appId mutation stay excluded until enabled in config.
let package = Package(
    name: "CapgoCapacitorUpdater",
    platforms: [.iOS("15.0")],
    products: [
        .library(
            name: "CapgoCapacitorUpdater",
            targets: ["CapacitorUpdaterPlugin"])
    ],
    dependencies: [
        .package(url: "https://github.com/ionic-team/capacitor-swift-pm.git", from: "8.0.0")
    ],
    targets: [
        .target(
            name: "CapacitorUpdaterPlugin",
            dependencies: [
                .product(name: "Capacitor", package: "capacitor-swift-pm"),
                .product(name: "Cordova", package: "capacitor-swift-pm")
            ],
            path: "ios/Sources/CapacitorUpdaterPlugin",
            // capgo-updater-features:begin
            // capgo-updater-features: shakeMenu=true, preview=false, allowModifyUrl=false, allowModifyAppId=false
            exclude: [
                "PreviewSession.swift",
            ],
            swiftSettings: [
                .define("CAPGO_UPDATER_SHAKE_MENU"),
            ]
            // capgo-updater-features:end
        ),
        .testTarget(
            name: "CapacitorUpdaterPluginTests",
            dependencies: [
                "CapacitorUpdaterPlugin"
            ],
            path: "ios/Tests/CapacitorUpdaterPluginTests",
            // capgo-updater-test-features:begin
            // capgo-updater-test-features: shakeMenu=true, preview=false, allowModifyUrl=false, allowModifyAppId=false
            swiftSettings: [
                .define("CAPGO_UPDATER_SHAKE_MENU"),
            ]
            // capgo-updater-test-features:end
        )
    ],
    swiftLanguageVersions: [.v5]
)
