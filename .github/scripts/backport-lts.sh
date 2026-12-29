#!/usr/bin/env bash
# Merge the configured sourceBranch into a Capacitor LTS branch, restore major-specific pins, then
# push so bump_version.yml can tag and build.yml can publish.

set -euo pipefail

TARGET="${1:-}"
if [ -z "$TARGET" ]; then
  echo "Usage: backport-lts.sh v5|v6|v7|v8"
  exit 1
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

# Scripts live on main. Copy them before switching onto the LTS branch.
SCRIPT_STASH="$(mktemp -d)"
trap 'rm -rf "$SCRIPT_STASH"' EXIT
cp -a "$ROOT/.github/scripts/." "$SCRIPT_STASH/"
cp "$ROOT/.github/lts-backport.json" "$SCRIPT_STASH/lts-backport.json"
HELPERS="$SCRIPT_STASH/sync-gh-helpers.sh"
RESTORE="$SCRIPT_STASH/restore-lts-constraints.mjs"
# shellcheck source=/dev/null
source "$HELPERS"

if ! jq -e --arg target "$TARGET" '.targets[$target]' "$SCRIPT_STASH/lts-backport.json" >/dev/null; then
  echo "Unknown target '$TARGET'"
  exit 1
fi

TARGET_BRANCH="$(jq -r --arg target "$TARGET" '.targets[$target].branch' "$SCRIPT_STASH/lts-backport.json")"
SOURCE_BRANCH="$(jq -r --arg target "$TARGET" '.targets[$target].sourceBranch // "main"' "$SCRIPT_STASH/lts-backport.json")"
DROP_UISCENE="$(jq -r --arg target "$TARGET" '.targets[$target].dropUiScene' "$SCRIPT_STASH/lts-backport.json")"
NPM_TAG="$(jq -r --arg target "$TARGET" '.targets[$target].npmTag' "$SCRIPT_STASH/lts-backport.json")"
KEEP_NATIVE_PROJECTS="$(jq -r --arg target "$TARGET" '.targets[$target].keepNativeProjects // false' "$SCRIPT_STASH/lts-backport.json")"
SYNC_BRANCH="backport/${SOURCE_BRANCH}-to-${TARGET_BRANCH}"

git fetch origin "$SOURCE_BRANCH" "$TARGET_BRANCH"

# mainUntil caps what a backport may take from main (see lts-backport.json): commits after it change
# runtime behavior that LTS patch releases must keep.
SOURCE_REF="origin/${SOURCE_BRANCH}"
if [[ "$SOURCE_BRANCH" == "main" ]]; then
  MAIN_UNTIL="$(jq -r '.mainUntil // empty' "$SCRIPT_STASH/lts-backport.json")"
  if [[ -n "$MAIN_UNTIL" ]]; then
    if ! git merge-base --is-ancestor "$MAIN_UNTIL" "origin/${SOURCE_BRANCH}"; then
      echo "mainUntil $MAIN_UNTIL is not a commit on origin/${SOURCE_BRANCH}"
      exit 1
    fi
    SOURCE_REF="$MAIN_UNTIL"
  fi
fi

# Each backport merges its source into the LTS branch, so the merge source being an ancestor means nothing is new.
# Stop here: the constraint restore would otherwise bump the LTS patch on every scheduled run.
if git merge-base --is-ancestor "$SOURCE_REF" "origin/${TARGET_BRANCH}"; then
  echo "No backport needed for ${TARGET_BRANCH}; ${SOURCE_REF} is already merged"
  exit 0
fi

STATE_FILE="$(jq -r '.v9Backport.stateFile // ".github/v9-backport-state.json"' "$SCRIPT_STASH/lts-backport.json")"
MERGE_BASE="$(git merge-base "origin/${TARGET_BRANCH}" "$SOURCE_REF" || true)"
if [[ -n "$MERGE_BASE" ]]; then
  CHANGED_SINCE_BASE="$(git diff --name-only "$MERGE_BASE" "$SOURCE_REF" | sed '/^$/d')"
  if [[ -n "$CHANGED_SINCE_BASE" ]] && [[ -z "$(printf '%s\n' "$CHANGED_SINCE_BASE" | grep -vxF "$STATE_FILE" || true)" ]]; then
    echo "No backport needed for ${TARGET_BRANCH}; only ${STATE_FILE} changed in ${SOURCE_REF}"
    exit 0
  fi
fi

git checkout -B "$SYNC_BRANCH" "origin/${TARGET_BRANCH}"

SOURCE_VERSION="$(git show "${SOURCE_REF}:package.json" | node -e "let s='';process.stdin.on('data',d=>s+=d);process.stdin.on('end',()=>console.log(JSON.parse(s).version))")"
TARGET_VERSION="$(node -p "require('./package.json').version")"
echo "${SOURCE_BRANCH}=${SOURCE_VERSION} ${TARGET_BRANCH}=${TARGET_VERSION}"

if [[ "$SOURCE_BRANCH" == "main" ]]; then
  COMMIT_MESSAGE="chore: backport ${SOURCE_VERSION} onto ${TARGET_BRANCH}"
else
  COMMIT_MESSAGE="chore: backport ${SOURCE_VERSION} from ${SOURCE_BRANCH} onto ${TARGET_BRANCH}"
fi
USED_PREFERRED_MERGE="false"

if merge_main_preferred "$COMMIT_MESSAGE" "$SOURCE_REF"; then
  USED_PREFERRED_MERGE="true"
else
  git merge --abort || git reset --hard "origin/${TARGET_BRANCH}"
fi

UNMERGED="$(git diff --name-only --diff-filter=U || true)"
if [ -n "$UNMERGED" ] || [ "$USED_PREFERRED_MERGE" != "true" ]; then
  echo "Unable to complete merge of ${SOURCE_BRANCH} into ${TARGET_BRANCH}"
  if [[ "${DRY_RUN:-false}" == "true" ]]; then
    echo "[dry-run] Merge conflict detected for ${TARGET_BRANCH}; skipping GitHub issue/label mutations"
    exit 1
  fi
  ensure_sync_labels "${GITHUB_REPOSITORY}"
  create_or_update_conflict_issue "${GITHUB_REPOSITORY}" \
    "⚠️ LTS backport to ${TARGET_BRANCH} needs manual conflict resolution" \
    "The scheduled backport of \`${SOURCE_VERSION}\` from \`${SOURCE_BRANCH}\` onto \`${TARGET_BRANCH}\` could not be resolved with the source-preferred merge strategy plus LTS constraint restore. Manual resolution is required." \
    "LTS backport to ${TARGET_BRANCH} needs manual conflict resolution in:title" || true
  exit 1
fi

if [[ "$SOURCE_BRANCH" != "main" ]]; then
  # Older LTS branches can retain branch-only hunks (such as old Capacitor 5/6 iOS 13.4
  # fallbacks) across a clean 3-way merge alongside v8's replacements. Keep shared plugin
  # sources, tests, and scripts identical to sourceBranch; restore-lts-constraints.mjs
  # re-applies major-specific pluginVersion values next.
  for path in src ios android/src scripts; do
    git rm -r -q --ignore-unmatch -- "$path"
    rm -rf "$path"
    if git cat-file -e "${SOURCE_REF}:${path}" 2>/dev/null; then
      git checkout "$SOURCE_REF" -- "$path"
    fi
  done
fi

if [[ "$KEEP_NATIVE_PROJECTS" == "true" ]]; then
  # Newer branches follow a newer Capacitor template and toolchain that older Capacitor majors do not build
  # with. Keep the LTS branch's own native example projects and Gradle wrappers; the plugin source, web
  # example app and tests still come from sourceBranch.
  for path in example-app/android example-app/ios android/gradle android/gradlew android/gradlew.bat; do
    git rm -r -q --ignore-unmatch -- "$path"
    rm -rf "$path"
    if git cat-file -e "origin/${TARGET_BRANCH}:${path}" 2>/dev/null; then
      git checkout "origin/${TARGET_BRANCH}" -- "$path"
    fi
  done
else
  # The example app builds against sourceBranch's Android SDK and AGP. A merge keeps older LTS values when
  # the branch changed them, so take them from sourceBranch before the restore (which leaves example-app alone).
  git checkout "$SOURCE_REF" -- example-app/android/variables.gradle
  SOURCE_EXAMPLE_AGP="$(git show "${SOURCE_REF}:example-app/android/build.gradle" | sed -n "s/.*classpath 'com\.android\.tools\.build:gradle:\([^']*\)'.*/\1/p" | head -1)"
  if [[ -n "$SOURCE_EXAMPLE_AGP" ]]; then
    sed -i.bak "s/classpath 'com\.android\.tools\.build:gradle:[^']*'/classpath 'com.android.tools.build:gradle:${SOURCE_EXAMPLE_AGP}'/" example-app/android/build.gradle
    rm -f example-app/android/build.gradle.bak
  fi
fi

node "$RESTORE" --target "$TARGET" --repo-root "$ROOT" --config "$SCRIPT_STASH/lts-backport.json" --current-version "$TARGET_VERSION"

# Capacitor 5 runs only app-level sync hooks. Keep all features compiled on this
# major so existing apps can still enable them through their runtime settings.
if [[ "$TARGET_BRANCH" == "v5" && -f scripts/configure-dependencies.mjs ]]; then
  CAPACITOR_PLATFORM_NAME='' CAPACITOR_CONFIG='{"plugins":{"CapacitorUpdater":{"allowPreview":true,"allowModifyUrl":true,"allowModifyAppId":true,"autoSplashscreen":true,"publicKey":"capgo-lts-v5-placeholder"}}}' \
    node scripts/configure-dependencies.mjs
fi

if command -v bun >/dev/null 2>&1; then
  bun install
  bun run prettier -- --write || echo "prettier write failed; lockfile and constraint restore still applied"
  if [ -f example-app/package.json ]; then
    (
      cd example-app
      bun install
      bunx cap sync || echo "cap sync failed; lockfile and constraint restore still applied"
    )
  fi
fi

if [ "$DROP_UISCENE" = "true" ]; then
  git checkout "origin/${TARGET_BRANCH}" -- \
    example-app/ios/App/App/AppDelegate.swift \
    example-app/ios/App/App/Info.plist \
    example-app/ios/App/App.xcodeproj/project.pbxproj || true
  git checkout "origin/${TARGET_BRANCH}" -- example-app/ios/App/Podfile || true
  git checkout "origin/${TARGET_BRANCH}" -- example-app/ios/App/App.xcworkspace || true
  if [ -f example-app/ios/App/App/SceneDelegate.swift ]; then
    git rm -f example-app/ios/App/App/SceneDelegate.swift || rm -f example-app/ios/App/App/SceneDelegate.swift
  fi
  if [[ -f example-app/ios/App/Podfile ]]; then
    rm -rf example-app/ios/App/CapApp-SPM
  fi
fi

git add -A
if [ -n "$(git diff --name-only --diff-filter=U || true)" ]; then
  echo "Constraint restore left unresolved files"
  git diff --name-only --diff-filter=U
  if [[ "${DRY_RUN:-false}" == "true" ]]; then
    echo "[dry-run] Unresolved constraints detected for ${TARGET_BRANCH}; skipping branch push and PR creation"
    exit 1
  fi
  ensure_sync_labels "${GITHUB_REPOSITORY}"
  git commit -am "chore: WIP backport ${SOURCE_VERSION} from ${SOURCE_BRANCH} onto ${TARGET_BRANCH} (unresolved constraints)" || true
  git push origin "$SYNC_BRANCH" --force
  PR_BODY=$(cat <<EOF
## What
- Attempted automatic backport of \`${SOURCE_VERSION}\` from \`${SOURCE_BRANCH}\` onto \`${TARGET_BRANCH}\`

## Why
- LTS users need the latest Capgo updater on Capacitor $(jq -r --arg target "$TARGET" '.targets[$target].major' "$SCRIPT_STASH/lts-backport.json")

## How
- Merged \`${SOURCE_BRANCH}\` with a source-preferred conflict strategy, then restored pins from \`.github/lts-backport.json\`
- Constraint restore could not finish; remaining conflict files need a human

## Testing
- Not run; merge is incomplete

## Not Tested
- Publish, native tests, Maestro
EOF
  )
  EXISTING_PR="$(gh pr list --repo "${GITHUB_REPOSITORY}" --base "$TARGET_BRANCH" --head "$SYNC_BRANCH" --state open --json number -q '.[0].number' || true)"
  if [ -z "$EXISTING_PR" ]; then
    EXISTING_PR="$(create_pr_and_capture_number "${GITHUB_REPOSITORY}" "$TARGET_BRANCH" "$SYNC_BRANCH" "chore: backport ${SOURCE_VERSION} from ${SOURCE_BRANCH} to ${TARGET_BRANCH}" "$PR_BODY")"
  fi
  add_labels_to_pr "${GITHUB_REPOSITORY}" "$EXISTING_PR" lts-backport merge-conflict needs-attention || true
  exit 1
fi

if ! git diff --cached --quiet; then
  git commit -m "chore: restore Capacitor ${TARGET_BRANCH} constraints after backport ${SOURCE_VERSION}"
fi

if [ "$(git rev-list --count "origin/${TARGET_BRANCH}..HEAD")" -eq 0 ]; then
  echo "No backport needed for ${TARGET_BRANCH}; already up to date after constraint restore"
  exit 0
fi

if [[ "${DRY_RUN:-false}" == "true" ]]; then
  echo "[dry-run] Would push ${TARGET_BRANCH} from ${SOURCE_BRANCH} (${SOURCE_VERSION} -> $(node -p "require('./package.json').version"))"
  exit 0
fi

git push origin "$SYNC_BRANCH" --force
echo "Pushed ${SYNC_BRANCH}"

PR_BODY=$(cat <<EOF
## What
- Automatic backport of \`${SOURCE_VERSION}\` from \`${SOURCE_BRANCH}\` onto \`${TARGET_BRANCH}\` as the matching LTS version
- Restored Capacitor ${TARGET_BRANCH} pins from \`.github/lts-backport.json\`

## Why
- LTS users should get the latest Capgo updater without waiting on manual merge

## How
- Merged \`${SOURCE_BRANCH}\` with a source-preferred conflict strategy (same approach as capacitor-plus)
- Reapplied major-specific Capacitor, iOS, Android, and example-app constraints
- Direct-push to \`${TARGET_BRANCH}\` so \`bump_version.yml\` can test, tag, and publish \`${NPM_TAG}\`

## Testing
- Constraint restore self-test
- \`bump_version.yml\` on \`${TARGET_BRANCH}\` runs the full test workflow before tagging

## Not Tested
- Live npm publish until the tag job finishes
EOF
)

# Direct push to the LTS branch so bump_version.yml can test, tag, and publish.
if git push origin "HEAD:${TARGET_BRANCH}"; then
  echo "Pushed backport to ${TARGET_BRANCH}. bump_version.yml will tag ${NPM_TAG} after tests pass."
  ensure_sync_labels "${GITHUB_REPOSITORY}"
  EXISTING_PR="$(gh pr list --repo "${GITHUB_REPOSITORY}" --base "$TARGET_BRANCH" --head "$SYNC_BRANCH" --state open --json number -q '.[0].number' || true)"
  if [ -n "$EXISTING_PR" ]; then
    gh pr comment "$EXISTING_PR" --body "Automatic backport succeeded and was pushed directly to \`${TARGET_BRANCH}\`. Closing this PR." >/dev/null 2>&1 || true
    gh pr close "$EXISTING_PR" >/dev/null 2>&1 || true
  fi
else
  echo "Direct push to ${TARGET_BRANCH} failed; opening a PR instead"
  ensure_sync_labels "${GITHUB_REPOSITORY}"
  EXISTING_PR="$(gh pr list --repo "${GITHUB_REPOSITORY}" --base "$TARGET_BRANCH" --head "$SYNC_BRANCH" --state open --json number -q '.[0].number' || true)"
  if [ -z "$EXISTING_PR" ]; then
    EXISTING_PR="$(create_pr_and_capture_number "${GITHUB_REPOSITORY}" "$TARGET_BRANCH" "$SYNC_BRANCH" "chore: backport ${SOURCE_VERSION} from ${SOURCE_BRANCH} to ${TARGET_BRANCH}" "$PR_BODY")"
  fi
  add_labels_to_pr "${GITHUB_REPOSITORY}" "$EXISTING_PR" lts-backport automated || true
  # A merge commit keeps the merged source commit as an ancestor, so the next run's "already merged" check skips it.
  gh pr merge "$EXISTING_PR" --repo "${GITHUB_REPOSITORY}" --merge --auto >/dev/null 2>&1 || true
fi
