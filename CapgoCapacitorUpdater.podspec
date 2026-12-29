require 'json'

package = JSON.parse(File.read(File.join(__dir__, 'package.json')))

Pod::Spec.new do |s|
  s.name = 'CapgoCapacitorUpdater'
  s.version = package['version']
  s.summary = package['description']
  s.license = package['license']
  s.homepage = package['repository']['url']
  s.author = package['author']
  s.source = { :git => package['repository']['url'], :tag => s.version.to_s }
  s.source_files = 'ios/Sources/**/*.{swift,h,m,c,cc,mm,cpp}'
  s.resource_bundles = {
    'CapgoCapacitorUpdater' => ['ios/Sources/CapacitorUpdaterPlugin/PrivacyInfo.xcprivacy']
  }
  s.ios.deployment_target = '16.0'
  s.dependency 'Capacitor', '~> 9.0'
  s.swift_version = '5.1'
  # `cap sync` rewrites this block via scripts/configure-dependencies.mjs.
  # By default, optional internal/dev-only features are excluded from compilation.
  # capgo-updater-features:begin
  # capgo-updater-features: shakeMenu=false, preview=false, allowModifyUrl=false, allowModifyAppId=false, autoSplashscreen=false, encryption=false
  s.exclude_files = [
    'ios/Sources/CapacitorUpdaterPlugin/AES.swift',
    'ios/Sources/CapacitorUpdaterPlugin/CapgoRawRsa.swift',
    'ios/Sources/CapacitorUpdaterPlugin/RSA.swift',
    'ios/Sources/CapacitorUpdaterPlugin/PreviewSession.swift',
    'ios/Sources/CapacitorUpdaterPlugin/ShakeMenu.swift',
    'ios/Sources/CapacitorUpdaterPlugin/WKWebView+CapgoObjcBridge.swift',
  ]
  s.pod_target_xcconfig = { 'SWIFT_ACTIVE_COMPILATION_CONDITIONS' => '$(inherited)' }
  # capgo-updater-features:end
end
