// swift-tools-version: 5.9
import PackageDescription

// `cap sync` rewrites the capgo-updater-features blocks below via
// scripts/configure-dependencies.mjs. Runtime gesture setters remain available
// unless stripShakeMenu is explicitly enabled. Preview and mutation code opt in.
let package = Package(
    name: "CapgoCapacitorUpdater",
    platforms: [.iOS("13.4")],
    products: [
        .library(
            name: "CapgoCapacitorUpdater",
            targets: ["CapacitorUpdaterPlugin"])
    ],
    dependencies: [
        .package(url: "https://github.com/ionic-team/capacitor-swift-pm.git", from: "5.0.0")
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
            // capgo-updater-features: shakeMenu=true, preview=true, allowModifyUrl=true, allowModifyAppId=true
            exclude: [],
            swiftSettings: [
                .define("CAPGO_UPDATER_SHAKE_MENU"),
                .define("CAPGO_UPDATER_PREVIEW"),
                .define("CAPGO_UPDATER_ALLOW_MODIFY_URL"),
                .define("CAPGO_UPDATER_ALLOW_MODIFY_APP_ID")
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
            // capgo-updater-test-features: shakeMenu=true, preview=true, allowModifyUrl=true, allowModifyAppId=true
            swiftSettings: [
                .define("CAPGO_UPDATER_SHAKE_MENU"),
                .define("CAPGO_UPDATER_PREVIEW"),
                .define("CAPGO_UPDATER_ALLOW_MODIFY_URL"),
                .define("CAPGO_UPDATER_ALLOW_MODIFY_APP_ID")
            ]
            // capgo-updater-test-features:end
        )
    ],
    swiftLanguageVersions: [.v5]
)
