/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

type ReporterPayload = Record<string, string>;

type StoredSession = {
  id?: string;
  active?: boolean;
  href?: string;
  started_at?: string;
  updated_at?: string;
};

type CapWindow = Window & {
  __capgoWebViewErrorReporterInstalled?: boolean;
  __capgoWebViewSessionStartedAt?: string;
  Capacitor?: {
    isNativePlatform?: () => boolean;
    getPlatform?: () => string;
    Plugins?: {
      CapacitorUpdater?: {
        reportWebViewError?: (payload: ReporterPayload) => Promise<void> | void;
      };
    };
  };
};

const MAX_REPORTS = 20;
const MAX_FLUSH_RETRIES = 40;
const FLUSH_RETRY_MS = 250;
const HEARTBEAT_MS = 15000;
const SESSION_KEY = 'CapacitorUpdater.webViewSession';

function isNativeIos(win: CapWindow): boolean {
  const cap = win.Capacitor;
  return cap?.isNativePlatform?.() === true && cap?.getPlatform?.() === 'ios';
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

function asString(value: unknown): string {
  try {
    if (value === undefined) {
      return '';
    }
    if (value === null) {
      return 'null';
    }
    if (typeof value === 'string') {
      return value;
    }
    if (typeof value === 'number' || typeof value === 'boolean' || typeof value === 'bigint') {
      return String(value);
    }
    if (typeof value === 'symbol') {
      return value.toString();
    }
    if (typeof value === 'object' && 'message' in value) {
      const msg = (value as { message?: unknown }).message;
      if (typeof msg === 'string') {
        return msg;
      }
    }
    return JSON.stringify(value) ?? '';
  } catch {
    return '';
  }
}

function asStack(value: unknown): string {
  try {
    if (typeof value === 'object' && value !== null && 'stack' in value) {
      const stack = (value as { stack?: unknown }).stack;
      return typeof stack === 'string' ? stack : '';
    }
    return '';
  } catch {
    return '';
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

  let sentReports = 0;
  let retries = 0;
  const queue: ReporterPayload[] = [];
  const seen: Record<string, boolean> = {};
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

  const send = (payload: ReporterPayload): void => {
    try {
      if (sentReports >= MAX_REPORTS) {
        return;
      }
      payload.href = payload.href || win.location?.href || '';
      payload.user_agent = typeof navigator !== 'undefined' ? navigator.userAgent || '' : '';
      payload.session_id = sessionId;
      const key = [
        payload.type ?? '',
        payload.message ?? '',
        payload.source ?? '',
        payload.line ?? '',
        payload.column ?? '',
        payload.tag_name ?? '',
      ].join('|');
      if (seen[key]) {
        return;
      }
      seen[key] = true;
      sentReports += 1;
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

  const pageDuration = (): string => {
    const started = Number(win.__capgoWebViewSessionStartedAt || Date.now());
    return String(Math.max(0, Date.now() - started));
  };

  win.__capgoWebViewSessionStartedAt = String(Date.now());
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
  writeSession(true);
  setInterval(() => {
    writeSession(true);
  }, HEARTBEAT_MS);

  const markClean = (): void => {
    writeSession(false);
  };
  win.addEventListener('pagehide', markClean, true);
  win.addEventListener('beforeunload', markClean, true);

  win.addEventListener(
    'error',
    (event: Event) => {
      const errorEvent = event as ErrorEvent;
      const target = errorEvent?.target as (EventTarget & { src?: string; href?: string; tagName?: string }) | null;
      if (target && target !== win && (target.src || target.href)) {
        send({
          type: 'resource_error',
          message: 'Resource failed to load',
          source: asString(target.src || target.href),
          tag_name: asString(target.tagName),
        });
        return;
      }
      send({
        type: 'javascript_error',
        message: asString(errorEvent?.message || errorEvent?.error),
        source: asString(errorEvent?.filename),
        line: asString(errorEvent?.lineno),
        column: asString(errorEvent?.colno),
        stack: asStack(errorEvent?.error),
      });
    },
    true,
  );

  win.addEventListener(
    'unhandledrejection',
    (event: Event) => {
      const reason = (event as PromiseRejectionEvent)?.reason;
      send({
        type: 'unhandled_rejection',
        message: asString(reason),
        stack: asStack(reason),
      });
    },
    true,
  );

  document.addEventListener(
    'securitypolicyviolation',
    (event: Event) => {
      const cspEvent = event as SecurityPolicyViolationEvent;
      send({
        type: 'security_policy_violation',
        message: asString(cspEvent?.violatedDirective),
        source: asString(cspEvent?.blockedURI),
      });
    },
    true,
  );

  let domContentLoadedSent = false;
  const sendDomContentLoaded = (): void => {
    if (domContentLoadedSent) {
      return;
    }
    domContentLoadedSent = true;
    send({
      type: 'webview_dom_content_loaded',
      message: 'WebView DOM content loaded',
      duration_ms: pageDuration(),
      page_started_at: String(win.__capgoWebViewSessionStartedAt),
    });
  };

  let pageLoadedSent = false;
  const sendPageLoaded = (): void => {
    if (pageLoadedSent) {
      return;
    }
    pageLoadedSent = true;
    send({
      type: 'webview_page_loaded',
      message: 'WebView page loaded',
      duration_ms: pageDuration(),
      page_started_at: String(win.__capgoWebViewSessionStartedAt),
    });
  };

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', sendDomContentLoaded, true);
  } else {
    sendDomContentLoaded();
  }

  if (document.readyState === 'complete') {
    sendPageLoaded();
  } else {
    win.addEventListener('load', sendPageLoaded, true);
  }

  document.addEventListener('deviceready', scheduleFlush, false);
  setTimeout(scheduleFlush, 0);
}

installWebViewStatsReporter();
