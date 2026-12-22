/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

type AllowedConsoleLevel = 'error' | 'warn' | 'info' | 'debug';

type LogEventDetail = {
  level?: unknown;
  message?: unknown;
};

type CapWindow = Window & {
  __capgoJSLoggerInstalled?: boolean;
  __capgoJSLoggerNativeSubscribed?: boolean;
  Capacitor?: {
    isNativePlatform?: () => boolean;
    getPlatform?: () => string;
    Plugins?: {
      CapacitorUpdater?: {
        addListener?: (eventName: string, callback: (payload: LogEventDetail) => void) => Promise<unknown> | unknown;
      };
    };
  };
};

const ALLOWED_LEVELS = new Set<AllowedConsoleLevel>(['error', 'warn', 'info', 'debug']);
const MAX_SUBSCRIBE_RETRIES = 20;
const SUBSCRIBE_RETRY_MS = 100;

function isNativeIos(win: CapWindow): boolean {
  const cap = win.Capacitor;
  return cap?.isNativePlatform?.() === true && cap?.getPlatform?.() === 'ios';
}

function forwardLogDetail(detail: LogEventDetail | null | undefined): void {
  if (!detail || typeof detail !== 'object') {
    return;
  }
  const level = detail.level;
  const message = detail.message;
  if (typeof level !== 'string' || !ALLOWED_LEVELS.has(level as AllowedConsoleLevel) || typeof message !== 'string') {
    return;
  }
  switch (level as AllowedConsoleLevel) {
    case 'error':
      console.error(message);
      break;
    case 'warn':
      console.warn(message);
      break;
    case 'info':
      console.info(message);
      break;
    case 'debug':
      console.debug(message);
      break;
  }
}

function subscribeNativeJSLogSync(win: CapWindow): void {
  let retries = 0;

  const trySubscribe = (): boolean => {
    if (win.__capgoJSLoggerNativeSubscribed) {
      return true;
    }
    const plugin = win.Capacitor?.Plugins?.CapacitorUpdater;
    if (!plugin || typeof plugin.addListener !== 'function') {
      return false;
    }
    win.__capgoJSLoggerNativeSubscribed = true;
    try {
      const result = plugin.addListener('__capgoJSLog', (payload) => {
        forwardLogDetail(payload);
      });
      if (result && typeof (result as Promise<unknown>).catch === 'function') {
        (result as Promise<unknown>).catch(() => undefined);
      }
    } catch {
      win.__capgoJSLoggerNativeSubscribed = false;
      return false;
    }
    return true;
  };

  const scheduleRetry = (): void => {
    if (trySubscribe() || retries >= MAX_SUBSCRIBE_RETRIES) {
      return;
    }
    retries += 1;
    setTimeout(scheduleRetry, SUBSCRIBE_RETRY_MS);
  };

  if (!trySubscribe()) {
    if (typeof document !== 'undefined' && typeof document.addEventListener === 'function') {
      document.addEventListener('deviceready', () => {
        trySubscribe();
      });
    }
    scheduleRetry();
  }
}

/**
 * Listens for native log events on iOS (via plugin listener with startup log
 * replay and legacy `CapacitorUpdaterLog` window events) and forwards them to
 * the browser console using an allowlisted level table, avoiding native
 * `WKWebView.evaluateJavaScript` log forwarding.
 */
export function installJSLogListener(): void {
  if (typeof window === 'undefined') {
    return;
  }
  const win = window as CapWindow;
  if (!isNativeIos(win) || win.__capgoJSLoggerInstalled) {
    return;
  }
  win.__capgoJSLoggerInstalled = true;

  win.addEventListener('CapacitorUpdaterLog', (event: Event) => {
    forwardLogDetail((event as CustomEvent<LogEventDetail>)?.detail);
  });

  subscribeNativeJSLogSync(win);
}

installJSLogListener();
