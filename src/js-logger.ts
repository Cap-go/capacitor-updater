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

type ListenerHandle = {
  remove?: () => unknown;
};

type JSLoggerState = {
  epoch: number;
  handle: ListenerHandle | null;
};

type CapWindow = Window & {
  __capgoJSLoggerInstalled?: boolean;
  __capgoJSLoggerNativeSubscribed?: boolean;
  __capgoJSLoggerState?: JSLoggerState;
  Capacitor?: {
    isNativePlatform?: () => boolean;
    getPlatform?: () => string;
    Plugins?: {
      CapacitorUpdater?: {
        addListener?: (eventName: string, callback: (payload: LogEventDetail) => void) => unknown;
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

function getLoggerState(win: CapWindow): JSLoggerState {
  if (!win.__capgoJSLoggerState) {
    win.__capgoJSLoggerState = { epoch: 0, handle: null };
  }
  return win.__capgoJSLoggerState;
}

function isThenable(value: unknown): value is Promise<ListenerHandle | undefined> {
  return value !== null && typeof value === 'object' && typeof (value as Promise<unknown>).then === 'function';
}

function removeHandleQuietly(handle: ListenerHandle | null): void {
  if (!handle || typeof handle.remove !== 'function') {
    return;
  }
  try {
    const res = handle.remove();
    if (res && typeof (res as Promise<unknown>).catch === 'function') {
      (res as Promise<unknown>).catch(() => undefined);
    }
  } catch {
    // Ignore listener cleanup errors.
  }
}

function subscribeNativeJSLogSync(win: CapWindow): void {
  const state = getLoggerState(win);
  let retries = 0;

  const queueRetry = (): void => {
    if (retries >= MAX_SUBSCRIBE_RETRIES) {
      return;
    }
    retries += 1;
    setTimeout(scheduleRetry, SUBSCRIBE_RETRY_MS);
  };

  const trySubscribe = (): boolean => {
    if (win.__capgoJSLoggerNativeSubscribed) {
      return true;
    }
    const plugin = win.Capacitor?.Plugins?.CapacitorUpdater;
    if (!plugin || typeof plugin.addListener !== 'function') {
      return false;
    }
    const epoch = ++state.epoch;
    win.__capgoJSLoggerNativeSubscribed = true;
    try {
      const result = plugin.addListener('__capgoJSLog', (payload) => {
        if (epoch !== state.epoch) {
          return;
        }
        forwardLogDetail(payload);
      });
      if (isThenable(result)) {
        result.then(
          (handle) => {
            if (epoch !== state.epoch) {
              removeHandleQuietly(handle ?? null);
              return;
            }
            state.handle = handle ?? null;
          },
          () => {
            if (epoch !== state.epoch) {
              return;
            }
            win.__capgoJSLoggerNativeSubscribed = false;
            queueRetry();
          },
        );
      } else if (result && typeof result === 'object') {
        state.handle = result as ListenerHandle;
      }
    } catch {
      win.__capgoJSLoggerNativeSubscribed = false;
      return false;
    }
    return true;
  };

  const scheduleRetry = (): void => {
    if (trySubscribe()) {
      return;
    }
    queueRetry();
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
 * Re-subscribes the internal `__capgoJSLog` listener after public
 * `removeAllListeners()` clears plugin listeners on iOS.
 */
export function resubscribeJSLogListener(): void {
  if (typeof window === 'undefined') {
    return;
  }
  const win = window as CapWindow;
  if (!isNativeIos(win) || !win.__capgoJSLoggerInstalled) {
    return;
  }
  const state = getLoggerState(win);
  state.epoch += 1;
  removeHandleQuietly(state.handle);
  state.handle = null;
  win.__capgoJSLoggerNativeSubscribed = false;
  subscribeNativeJSLogSync(win);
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
