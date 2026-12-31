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
  getReportDedupeKey,
  getReportsSentCount,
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
  const sentSeen: Record<string, boolean> = win.__capgoWebViewSeenKeys ?? {};
  win.__capgoWebViewSeenKeys = sentSeen;
  const queuedSeen: Record<string, boolean> = {};
  for (const item of queue) {
    if (item && typeof item === 'object') {
      queuedSeen[getReportDedupeKey(item)] = true;
    }
  }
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
      const key = getReportDedupeKey(payload);
      if (sentSeen[key]) {
        continue;
      }
      const sentCount = getReportsSentCount(win);
      if (sentCount >= MAX_REPORTS) {
        queue.length = 0;
        break;
      }
      sentSeen[key] = true;
      win.__capgoWebViewReportsSent = sentCount + 1;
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

  const canRecord = (key: string): boolean =>
    !sentSeen[key] && !queuedSeen[key] && getReportsSentCount(win) + queue.length < MAX_REPORTS;

  const record = (payload: ReporterPayload, readStack?: () => string): void => {
    if (win.__capgoWebViewErrorReporterInstalled) {
      return;
    }
    const key = getReportDedupeKey(payload);
    if (!canRecord(key)) {
      return;
    }
    if (readStack) {
      payload.stack = readStack();
      // A stack getter can trigger another report or hand off to the full reporter.
      if (win.__capgoWebViewErrorReporterInstalled || !canRecord(key)) {
        return;
      }
    }
    queuedSeen[key] = true;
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
