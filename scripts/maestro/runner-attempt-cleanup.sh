#!/usr/bin/env bash
# Attempt folders a Maestro runner created carry this marker; cleanup removes only those,
# so files a caller staged in the results directory survive (even in attempt-* folders).
RUNNER_ATTEMPT_MARKER=".capgo-maestro-runner-attempt"

# Physical absolute path of an existing file or directory (symlinks and ./.. resolved).
canonical_path() {
  local target="$1"
  if [[ -d "$target" ]]; then
    (CDPATH= cd -P -- "$target" && pwd -P)
    return
  fi
  local parent
  parent="$(dirname "$target")"
  [[ -d "$parent" ]] || return 1
  printf '%s/%s\n' "$(CDPATH= cd -P -- "$parent" && pwd -P)" "$(basename "$target")"
}

mark_runner_attempt_dir() {
  local attempt_dir="$1"
  : >"$attempt_dir/$RUNNER_ATTEMPT_MARKER"
}

# Removes marked attempt folders under $1, except one that contains $2 (the app this run installs).
# Paths are compared canonically, so a relative app path under an absolute results path is still kept.
clear_runner_attempt_dirs() {
  local results_dir="$1"
  local keep_path="$2"
  local keep=""
  local attempt_dir=""
  local canonical_dir=""

  if [[ -n "$keep_path" ]]; then
    keep="$(canonical_path "$keep_path" 2>/dev/null || true)"
  fi
  for attempt_dir in "$results_dir"/attempt-*; do
    [[ -f "$attempt_dir/$RUNNER_ATTEMPT_MARKER" ]] || continue
    canonical_dir="$(canonical_path "$attempt_dir")"
    if [[ -n "$keep" && ("$keep" == "$canonical_dir" || "$keep" == "$canonical_dir"/*) ]]; then
      continue
    fi
    rm -rf "$attempt_dir"
  done
}
