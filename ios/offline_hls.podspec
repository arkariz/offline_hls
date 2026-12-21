#
# To learn more about a Podspec see http://guides.cocoapods.org/syntax/podspec.html.
# Run `pod lib lint offline_hls.podspec` to validate before publishing.
#
Pod::Spec.new do |s|
  s.name             = 'offline_hls'
  s.version          = '0.2.0'
  s.summary          = 'Background, resumable HLS downloads with encrypted local HLS playback.'
  s.description      = <<-DESC
Background, resumable HLS downloads kept as encrypted local HLS.
                       DESC
  s.homepage         = 'https://github.com/arkariz/offline_hls'
  s.license          = { :file => '../LICENSE' }
  s.author           = { 'arkarizdev' => 'noreply@example.com' }
  s.source           = { :path => '.' }
  s.source_files = 'offline_hls/Sources/offline_hls/**/*'
  s.dependency 'Flutter'
  s.platform = :ios, '15.0'

  # Flutter.framework does not contain a i386 slice.
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES', 'EXCLUDED_ARCHS[sdk=iphonesimulator*]' => 'i386' }
  s.swift_version = '5.9'

  # If your plugin requires a privacy manifest, for example if it uses any
  # required reason APIs, update the PrivacyInfo.xcprivacy file to describe your
  # plugin's privacy impact, and then uncomment this line. For more information,
  # see https://developer.apple.com/documentation/bundleresources/privacy_manifest_files
  s.resource_bundles = {'offline_hls_privacy' => ['offline_hls/Sources/offline_hls/PrivacyInfo.xcprivacy']}
end
