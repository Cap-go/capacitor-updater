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
  s.ios.deployment_target = '13.4'
  s.dependency 'Capacitor', '~> 5.0'
  s.swift_version = '5.1'
  # `cap sync` rewrites this block via scripts/configure-dependencies.mjs.
  # By default, optional internal/dev-only features are excluded from compilation.
  # capgo-updater-features:begin
  # capgo-updater-features: shakeMenu=true, preview=true, allowModifyUrl=true, allowModifyAppId=true
  s.exclude_files = []
  s.pod_target_xcconfig = { 'SWIFT_ACTIVE_COMPILATION_CONDITIONS' => '$(inherited) CAPGO_UPDATER_SHAKE_MENU CAPGO_UPDATER_PREVIEW CAPGO_UPDATER_ALLOW_MODIFY_URL CAPGO_UPDATER_ALLOW_MODIFY_APP_ID' }
  # capgo-updater-features:end
end
