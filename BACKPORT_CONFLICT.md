## What

Resolve the [source commit](https://github.com/Cap-go/capacitor-updater/commit/aaa78f9e886e136b99904cd386b480f2f05e8570) on v8.

## Why

Automatic application or verification failed. Inspect the prepare job log.

## How

Update this branch from v8. Run `git rm BACKPORT_CONFLICT.md` and commit the removal, then `git cherry-pick --no-commit aaa78f9e886e136b99904cd386b480f2f05e8570`. Resolve conflicts, preserve LTS pins and APIs, assign a fresh v8 package version and matching native versions before verification and merge. Rebase onto the latest target and recheck the version against tags and all open backports immediately before merge. Then add the full source SHA as a standalone `Backported-from` trailer to the final merge commit after applying the fix.

## Testing

Run bun run fmt and bun run verify before requesting review.

## Not Tested

This automated draft contains only this checklist. No source changes have been applied.
