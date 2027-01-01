#!/usr/bin/env bash
# Prints "false" only when no changed file can affect an iOS job, else "true".
# Reads NUL-separated paths on stdin (git diff --name-only --no-renames -z).
# At most five macOS jobs run at once for the whole organization, so a pull
# request that needs none must not queue any. Unlisted paths always run iOS.
set -euo pipefail

seen=false
needed=false
# Reads to the end even once iOS is needed: the writer must not hit a closed pipe.
while IFS= read -r -d '' file || [[ -n "$file" ]]; do
  seen=true
  case "$file" in
    # configure-dependencies.mjs and test-ios.sh use it on the iOS side too.
    android/gradle.properties) needed=true ;;
    android/*) ;;
    # Root documents only. The web job regenerates and builds them.
    */*) needed=true ;;
    *.md) ;;
    *) needed=true ;;
  esac
done

# An empty list means the diff could not be read as expected.
if [[ "$seen" == true && "$needed" == false ]]; then echo false; else echo true; fi
