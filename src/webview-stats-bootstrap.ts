/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import {
  type CapStatsWindow,
  FLUSH_RETRY_MS,
  MAX_FLUSH_RETRIES,
  MAX_REPORTS,
  type ReporterPayload,
  installErrorCaptureListeners,
  isNativeIos,
} from './webview-stats-shared';

/**
 * Standalone zero-dependency capture bootstrap that can be included via a
 * `<script>` tag in `<head>` before the application entry bundle so resource
 * load failures of the entry script itself are still reported on native iOS.
 */
export function installWebViewStartupBootstrap(): void {
  if (typeof window === 'undefined' || typeof document === 'undefined') {
    return;
  }
  const win = window as CapStatsWindow;
  if (!isNativeIos(win) || win.__capgoWebViewStartupCaptureInstalled) {
    return;
  }
  win.__capgoWebViewStartupCaptureInstalled = true;

  const queue: ReporterPayload[] = Array.isArray(win.__capgoWebViewStartupQueue) ? win.__capgoWebViewStartupQueue : [];
  win.__capgoWebViewStartupQueue = queue;
  let capturedCount = queue.length;
  let retries = 0;

  const flushIfStandalone = (): boolean => {
    if (win.__capgoWebViewErrorReporterInstalled) {
      return true;
    }
    const plugin = win.Capacitor?.Plugins?.CapacitorUpdater;
    if (!plugin || typeof plugin.reportWebViewError !== 'function') {
      return false;
    }
    while (queue.length > 0) {
      const payload = queue.shift();
      if (!payload) {
        continue;
      }
      try {
        const result = plugin.reportWebViewError(payload);
        if (result && typeof result.catch === 'function') {
          result.catch(() => undefined);
        }
      } catch {
        // Ignore reporting errors so startup is never disrupted.
      }
    }
    return true;
  };

  const scheduleFlush = (): void => {
    if (flushIfStandalone() || retries >= MAX_FLUSH_RETRIES) {
      return;
    }
    retries += 1;
    setTimeout(scheduleFlush, FLUSH_RETRY_MS);
  };

  const record = (payload: ReporterPayload): void => {
    if (win.__capgoWebViewErrorReporterInstalled || capturedCount >= MAX_REPORTS) {
      return;
    }
    capturedCount += 1;
    payload.href = payload.href || win.location?.href || '';
    payload.user_agent = typeof navigator !== 'undefined' ? navigator.userAgent || '' : '';
    queue.push(payload);
    scheduleFlush();
  };

  installErrorCaptureListeners(win, record);

  if (typeof document.addEventListener === 'function') {
    document.addEventListener('deviceready', scheduleFlush, false);
  }
}

installWebViewStartupBootstrap();
