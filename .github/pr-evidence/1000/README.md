# Retained event panel: v9 API removal

These are real screenshots of production Vite builds of the example app at `/`,
scrolled to **QA tools → Retained events** in the idle `manual` scenario.
No page content or styling was modified for capture.

- Before: `origin/v9` at `068410787`.
- After: merged v9 implementation at `10dfb1acc`.
- Desktop viewport: 1100 × 1000 CSS pixels.
- Mobile viewport: 390 × 1200 CSS pixels.
- The heading is aligned to the same vertical position in each pair.

The deprecated `majorAvailable` row is removed. `breakingAvailable` remains,
and the following Fake server state section moves up by one grid row.

## Desktop

| Before | After |
| --- | --- |
| ![Before: deprecated majorAvailable row](retained-events-before.png) | ![After: only breakingAvailable remains](retained-events-after.png) |

## Mobile

| Before | After |
| --- | --- |
| ![Before on mobile](retained-events-before-mobile.png) | ![After on mobile](retained-events-after-mobile.png) |
