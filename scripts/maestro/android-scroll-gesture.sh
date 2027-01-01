#!/usr/bin/env bash
# Where the Android harness puts its scroll swipes. Every swipe starts with a touch, and on a slow emulator
# the WebView can take that touch as a tap on the control under it. A swipe down the middle of the screen
# started on the middle column of the QA shortcut grid, so UI waits pressed buttons such as "Quick mark bundle
# error" or "Quick set delay" and changed the update under test. The example app keeps a 20px body padding
# with no controls in it, so swipe inside the left padding instead.

android_scroll_gesture_x() {
  local width="$1"
  local x=$((width / 40))
  if ((x < 1)); then
    x=1
  fi
  echo "$x"
}
