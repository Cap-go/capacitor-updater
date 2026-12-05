#!/usr/bin/env bash
# The harness scroll swipes must start outside every control of the example app. Bounds come from the UI
# dump of CI run 46308534713 (1080x2274), where a middle-of-screen swipe pressed "Quick mark bundle error".
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
# shellcheck source=scripts/maestro/android-scroll-gesture.sh
source "$ROOT_DIR/scripts/maestro/android-scroll-gesture.sh"

WIDTH=1080
HEIGHT=2274
# Leftmost controls: the full width action buttons and the first QA shortcut column.
CONTROL_LEFT_EDGES=(73 126)
# Middle QA shortcut column, where "Quick mark bundle error" sat under the old swipe start.
MARK_ERROR_BOUNDS=(406 1756 674 1866)

failures=0
fail() {
  echo "FAIL: $*" >&2
  failures=$((failures + 1))
}

x="$(android_scroll_gesture_x "$WIDTH")"
for edge in "${CONTROL_LEFT_EDGES[@]}"; do
  if ((x >= edge)); then
    fail "swipe x=$x reaches a control that starts at x=$edge"
  fi
done
if ((x < 1)); then
  fail "swipe x=$x is off screen"
fi

# The scroll down swipe starts at 4/5 of the height. It must miss the button the old swipe pressed.
start_y=$(((HEIGHT * 4) / 5))
if ((x >= MARK_ERROR_BOUNDS[0] && x <= MARK_ERROR_BOUNDS[2] && start_y >= MARK_ERROR_BOUNDS[1] && start_y <= MARK_ERROR_BOUNDS[3])); then
  fail "scroll down starts on Quick mark bundle error ($x,$start_y)"
fi

# Narrow screens keep the swipe on screen and inside the padding.
for width in 320 720 1440; do
  x="$(android_scroll_gesture_x "$width")"
  if ((x < 1 || x * 40 > width)); then
    fail "width $width gives swipe x=$x"
  fi
done

# Both scroll helpers must use it, not the middle of the screen.
script="$ROOT_DIR/scripts/maestro/run-android-live-update.sh"
if [[ "$(grep -c 'x="$(android_scroll_gesture_x "$width")"' "$script")" != "2" ]]; then
  fail "scroll_page_down and scroll_page_to_top must both use android_scroll_gesture_x"
fi
if grep -q 'x=$((width / 2))' "$script"; then
  fail "a swipe still starts in the middle of the screen"
fi

if ((failures > 0)); then
  exit 1
fi
echo "android scroll gesture: OK"
