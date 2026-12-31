#!/usr/bin/env bash
# Prints "false" only when no changed file can affect an iOS job, else "true".
# Reads NUL-separated paths on stdin (git diff --name-only --no-renames -z).
# At most five macOS jobs run at once for the whole organization, so a pull
# request that needs none must not queue any. Unlisted paths always run iOS.
set -euo pipefail

seen=false
while IFS= read -r -d '' file || [[ -n "$file" ]]; do
  seen=true
  case "$file" in
    # configure-dependencies.mjs and test-ios.sh use it on the iOS side too.
    android/gradle.properties) echo true; exit 0 ;;
    android/*) ;;
    # Root documents only. The web job regenerates and builds them.
    */*) echo true; exit 0 ;;
    *.md) ;;
    *) echo true; exit 0 ;;
  esac
done

# An empty list means the diff could not be read as expected.
if [[ "$seen" == true ]]; then echo false; else echo true; fi
