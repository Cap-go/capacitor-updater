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
  asString,
  getReportDedupeKey,
  getReportsSentCount,
  installErrorCaptureListeners,
  isNativeIos,
} from './webview-stats-shared';

type StoredSession = {
  id?: string;
  active?: boolean;
  href?: string;
  started_at?: string;
  updated_at?: string;
};

type CapWindow = CapStatsWindow;

const HEARTBEAT_MS = 15000;
const SESSION_KEY = 'CapacitorUpdater.webViewSession';

type NavTimingLike = {
  domContentLoadedEventStart?: number;
  domContentLoadedEventEnd?: number;
  loadEventStart?: number;
  loadEventEnd?: number;
};

type LegacyTimingLike = {
  navigationStart?: number;
};

function getNavigationStartMs(): number {
  try {
    if (typeof performance !== 'undefined') {
      if (
        typeof performance.timeOrigin === 'number' &&
        Number.isFinite(performance.timeOrigin) &&
        performance.timeOrigin > 0
      ) {
        return Math.round(performance.timeOrigin);
      }
      const legacy = (performance as Performance & { timing?: LegacyTimingLike }).timing;
      if (
        typeof legacy?.navigationStart === 'number' &&
        Number.isFinite(legacy.navigationStart) &&
        legacy.navigationStart > 0
      ) {
        return Math.round(legacy.navigationStart);
      }
    }
  } catch {
    // ignore timing errors
  }
  return Date.now();
}

function getNavigationTiming(): NavTimingLike | null {
  try {
    if (typeof performance !== 'undefined' && typeof performance.getEntriesByType === 'function') {
      const entry = performance.getEntriesByType('navigation')?.[0] as NavTimingLike | undefined;
      return entry && typeof entry === 'object' ? entry : null;
    }
  } catch {
    // ignore timing errors
  }
  return null;
}

let fallbackSessionCounter = 0;

function generateSessionId(): string {
  if (typeof globalThis !== 'undefined') {
    if (typeof globalThis.crypto?.randomUUID === 'function') {
      return globalThis.crypto.randomUUID();
    }
    if (typeof globalThis.crypto?.getRandomValues === 'function') {
      const bytes = new Uint8Array(16);
      globalThis.crypto.getRandomValues(bytes);
      return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
    }
  }
  fallbackSessionCounter += 1;
  return `${Date.now()}-${fallbackSessionCounter}`;
}

function drainStartupQueue(win: CapWindow, send: (payload: ReporterPayload) => void): void {
  if (!Array.isArray(win.__capgoWebViewStartupQueue) || win.__capgoWebViewStartupQueue.length === 0) {
    return;
  }
  const pendingStartup = win.__capgoWebViewStartupQueue.splice(0, MAX_REPORTS);
  win.__capgoWebViewStartupQueue.length = 0;
  for (const item of pendingStartup) {
    if (item && typeof item === 'object') {
      send({ ...item });
    }
  }
}

function installLoadTimingReporters(
  win: CapWindow,
  navigationStartMs: number,
  resolveDurationMs: (recordedMs?: number) => string,
  send: (payload: ReporterPayload) => void,
): void {
  let domContentLoadedSent = false;
  const sendDomContentLoaded = (recordedMs?: number): void => {
    if (domContentLoadedSent) {
      return;
    }
    domContentLoadedSent = true;
    send({
      type: 'webview_dom_content_loaded',
      message: 'WebView DOM content loaded',
      duration_ms: resolveDurationMs(recordedMs),
      page_started_at: String(navigationStartMs),
    });
  };

  let pageLoadedSent = false;
  const sendPageLoaded = (recordedMs?: number): void => {
    if (pageLoadedSent) {
      return;
    }
    pageLoadedSent = true;
    send({
      type: 'webview_page_loaded',
      message: 'WebView page loaded',
      duration_ms: resolveDurationMs(recordedMs),
      page_started_at: String(navigationStartMs),
    });
  };

  const initialNav = getNavigationTiming();
  const domAlreadyLoaded =
    document.readyState === 'complete' ||
    (typeof initialNav?.domContentLoadedEventStart === 'number' && initialNav.domContentLoadedEventStart > 0);
  if (domAlreadyLoaded) {
    sendDomContentLoaded(initialNav?.domContentLoadedEventEnd || initialNav?.domContentLoadedEventStart);
  } else {
    document.addEventListener(
      'DOMContentLoaded',
      () => {
        const nav = getNavigationTiming();
        sendDomContentLoaded(nav?.domContentLoadedEventEnd || nav?.domContentLoadedEventStart);
      },
      true,
    );
    if (document.readyState === 'interactive') {
      setTimeout(() => {
        if (domContentLoadedSent) {
          return;
        }
        const nav = getNavigationTiming();
        if (
          document.readyState === 'complete' ||
          (typeof nav?.domContentLoadedEventStart === 'number' && nav.domContentLoadedEventStart > 0)
        ) {
          sendDomContentLoaded(nav?.domContentLoadedEventEnd || nav?.domContentLoadedEventStart);
        }
      }, 0);
    }
  }

  if (document.readyState === 'complete') {
    sendPageLoaded(initialNav?.loadEventEnd || initialNav?.loadEventStart);
  } else {
    win.addEventListener(
      'load',
      () => {
        const nav = getNavigationTiming();
        if (!domContentLoadedSent) {
          sendDomContentLoaded(nav?.domContentLoadedEventEnd || nav?.domContentLoadedEventStart);
        }
        sendPageLoaded(nav?.loadEventEnd || nav?.loadEventStart);
      },
      true,
    );
  }
}

/**
 * Installs WebView runtime error, unclean-restart, and load-timing reporting
 * directly in the JS layer on native iOS so native Swift never injects scripts
 * into WKWebView via WKUserScript or evaluateJavaScript.
 */
export function installWebViewStatsReporter(): void {
  if (typeof window === 'undefined' || typeof document === 'undefined') {
    return;
  }
  const win = window as CapWindow;
  if (!isNativeIos(win) || win.__capgoWebViewErrorReporterInstalled) {
    return;
  }
  win.__capgoWebViewErrorReporterInstalled = true;

  win.__capgoWebViewReportsSent = getReportsSentCount(win);
  let retries = 0;
  const queue: ReporterPayload[] = [];
  const seen: Record<string, boolean> = win.__capgoWebViewSeenKeys ?? {};
  win.__capgoWebViewSeenKeys = seen;
  const sessionId = generateSessionId();

  const getUpdater = () => win.Capacitor?.Plugins?.CapacitorUpdater ?? null;

  const flush = (): boolean => {
    const plugin = getUpdater();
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
        // Ignore reporting failures so app behavior is never disrupted.
      }
    }
    return true;
  };

  const scheduleFlush = (): void => {
    if (flush()) {
      return;
    }
    if (retries < MAX_FLUSH_RETRIES) {
      retries += 1;
      setTimeout(scheduleFlush, FLUSH_RETRY_MS);
    }
  };

  const send = (payload: ReporterPayload, readStack?: () => string): void => {
    try {
      let sentCount = getReportsSentCount(win);
      if (sentCount >= MAX_REPORTS) {
        return;
      }
      const key = getReportDedupeKey(payload);
      if (seen[key]) {
        return;
      }
      if (readStack) {
        payload.stack = readStack();
        // A stack getter can dispatch another event before this one is queued.
        sentCount = getReportsSentCount(win);
        if (seen[key] || sentCount >= MAX_REPORTS) {
          return;
        }
      }
      payload.href = payload.href || win.location?.href || '';
      payload.user_agent = typeof navigator !== 'undefined' ? navigator.userAgent || '' : '';
      payload.session_id = sessionId;
      seen[key] = true;
      win.__capgoWebViewReportsSent = sentCount + 1;
      queue.push(payload);
      scheduleFlush();
    } catch {
      // Ignore reporting failures.
    }
  };

  const readSession = (): StoredSession | null => {
    try {
      const raw = win.localStorage.getItem(SESSION_KEY);
      if (!raw) {
        return null;
      }
      const parsed = JSON.parse(raw) as StoredSession | null;
      return parsed && typeof parsed === 'object' ? parsed : null;
    } catch {
      return null;
    }
  };

  const writeSession = (active: boolean): void => {
    try {
      win.localStorage.setItem(
        SESSION_KEY,
        JSON.stringify({
          id: sessionId,
          active,
          href: win.location?.href || '',
          started_at: win.__capgoWebViewSessionStartedAt,
          updated_at: String(Date.now()),
        }),
      );
    } catch {
      // Ignore storage errors (private mode, quota).
    }
  };

  const navigationStartMs = getNavigationStartMs();
  const resolveDurationMs = (recordedMs?: number): string => {
    if (typeof recordedMs === 'number' && Number.isFinite(recordedMs) && recordedMs > 0) {
      return String(Math.max(0, Math.round(recordedMs)));
    }
    try {
      if (typeof performance !== 'undefined' && typeof performance.now === 'function') {
        const now = performance.now();
        if (Number.isFinite(now)) {
          return String(Math.max(0, Math.round(now)));
        }
      }
    } catch {
      // ignore timing errors
    }
    return String(Math.max(0, Date.now() - navigationStartMs));
  };

  win.__capgoWebViewSessionStartedAt = String(navigationStartMs);
  const previous = readSession();
  if (previous?.active) {
    send({
      type: 'webview_unclean_restart',
      message: 'WebView restarted without a clean page unload',
      previous_session_id: asString(previous.id),
      previous_href: asString(previous.href),
      previous_started_at: asString(previous.started_at),
      previous_updated_at: asString(previous.updated_at),
    });
  }
  drainStartupQueue(win, send);
  writeSession(true);
  setInterval(() => {
    writeSession(true);
  }, HEARTBEAT_MS);

  const markClean = (): void => {
    writeSession(false);
  };
  win.addEventListener('pagehide', markClean, true);
  win.addEventListener('beforeunload', markClean, true);

  installErrorCaptureListeners(win, send);

  installLoadTimingReporters(win, navigationStartMs, resolveDurationMs, send);

  document.addEventListener('deviceready', scheduleFlush, false);
  setTimeout(scheduleFlush, 0);
}

installWebViewStatsReporter();
