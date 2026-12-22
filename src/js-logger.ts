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
  Capacitor?: {
    isNativePlatform?: () => boolean;
    getPlatform?: () => string;
  };
};

const ALLOWED_LEVELS = new Set<AllowedConsoleLevel>(['error', 'warn', 'info', 'debug']);

function isNativeIos(win: CapWindow): boolean {
  const cap = win.Capacitor;
  return cap?.isNativePlatform?.() === true && cap?.getPlatform?.() === 'ios';
}

/**
 * Listens for native `CapacitorUpdaterLog` events on iOS and forwards them to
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
    const detail = (event as CustomEvent<LogEventDetail>)?.detail;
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
  });
}

installJSLogListener();
