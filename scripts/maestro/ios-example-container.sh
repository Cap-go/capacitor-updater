#!/usr/bin/env bash
# Sets IOS_EXAMPLE_CONTAINER to the xcodebuild container arguments for the example app in "$1".
# LTS branches whose example app uses CocoaPods (v5) build the workspace that pod install generates;
# SwiftPM example apps build the project directly.
# shellcheck disable=SC2034 # IOS_EXAMPLE_CONTAINER is read by the scripts that source this file.
set_ios_example_container() {
  local example_dir="$1"
  if [[ -d "$example_dir/ios/App/App.xcworkspace" ]]; then
    IOS_EXAMPLE_CONTAINER=(-workspace "$example_dir/ios/App/App.xcworkspace")
  else
    IOS_EXAMPLE_CONTAINER=(-project "$example_dir/ios/App/App.xcodeproj")
  fi
}
