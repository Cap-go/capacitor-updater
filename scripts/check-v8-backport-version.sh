#!/usr/bin/env bash
set -euo pipefail

repo="repos/${GITHUB_REPOSITORY:?}"
package_version() {
  gh api "$repo/contents/package.json?ref=$1" -H 'Accept: application/vnd.github.raw+json' | jq -er '.version'
}

stable='^8\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$'
candidate=$(jq -er '.version' package.json)
base=$(package_version v8)
tags=$(gh api "$repo/git/matching-refs/tags/8." --jq '.[].ref | sub("^refs/tags/"; "")')
floor=$(printf '%s\n' "$base" "$tags" | grep -E "$stable" | sort -V | tail -1)
if [[ ! "$candidate" =~ $stable || "$(printf '%s\n' "$candidate" "$floor" | sort -V | head -1)" == "$candidate" ]]; then
  echo "::error::Choose a v8 version above $floor. This backport has $candidate."
  exit 1
fi

peers=$(gh api --paginate "$repo/pulls?state=open&base=v8&per_page=100" |
  jq -r --argjson current "${PR_NUMBER:?}" '.[] | select(.number != $current and .head.repo.id == .base.repo.id and (.head.ref | startswith("backport/v9-to-v8-"))) | [.number, .head.sha] | @tsv')
while read -r number sha; do
  [[ -n "$sha" ]] || continue
  # A resolution may be partway through fixing package.json. Only ignore a
  # failed contents request if the complete root tree confirms it is absent.
  if ! contents=$(gh api "$repo/contents/package.json?ref=$sha" -H 'Accept: application/vnd.github.raw+json'); then
    gh api "$repo/git/trees/$sha" | jq -e '.truncated == false and (.tree | type == "array") and all(.tree[]; .path != "package.json")' >/dev/null
    continue
  fi
  version=$(jq -Rrs 'fromjson? | .version? // empty' <<< "$contents")
  if [[ "$candidate" == "$version" ]]; then
    echo "::error::Version $candidate is also used by https://github.com/$GITHUB_REPOSITORY/pull/$number. Update the package and native versions."
    exit 1
  fi
done <<< "$peers"
