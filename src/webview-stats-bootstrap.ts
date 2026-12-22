/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

type StartupReporterPayload = Record<string, string>;

type StartupCapWindow = Window & {
  __capgoWebViewErrorReporterInstalled?: boolean;
  __capgoWebViewStartupCaptureInstalled?: boolean;
  __capgoWebViewStartupQueue?: StartupReporterPayload[];
  Capacitor?: {
    isNativePlatform?: () => boolean;
    getPlatform?: () => string;
    Plugins?: {
      CapacitorUpdater?: {
        reportWebViewError?: (payload: StartupReporterPayload) => Promise<void> | void;
      };
    };
  };
};

const MAX_STARTUP_REPORTS = 20;
const MAX_STARTUP_RETRIES = 40;
const STARTUP_RETRY_MS = 250;
const MAX_STARTUP_FIELD_CHARS = 2048;
const MAX_STARTUP_STACK_CHARS = 4096;

function truncateStartupText(text: string, maxChars: number): string {
  return text.length <= maxChars ? text : `${text.slice(0, maxChars)}...`;
}

function formatStartupObjectValue(value: object): string {
  if ('message' in value) {
    const msg = (value as { message?: unknown }).message;
    if (typeof msg === 'string') {
      return truncateStartupText(msg, MAX_STARTUP_FIELD_CHARS);
    }
  }
  if (value instanceof Date) {
    return truncateStartupText(value.toISOString(), MAX_STARTUP_FIELD_CHARS);
  }
  if (typeof URL !== 'undefined' && value instanceof URL) {
    return truncateStartupText(value.href, MAX_STARTUP_FIELD_CHARS);
  }
  if (Array.isArray(value)) {
    return truncateStartupText(value.join(','), MAX_STARTUP_FIELD_CHARS);
  }
  const customToString = (value as { toString?: unknown }).toString;
  if (typeof customToString === 'function' && customToString !== Object.prototype.toString) {
    const rendered = customToString.call(value) as unknown;
    if (typeof rendered === 'string') {
      return truncateStartupText(rendered, MAX_STARTUP_FIELD_CHARS);
    }
  }
  return truncateStartupText(Object.prototype.toString.call(value), MAX_STARTUP_FIELD_CHARS);
}

function asStartupString(value: unknown): string {
  try {
    if (value === undefined) {
      return '';
    }
    if (value === null) {
      return 'null';
    }
    if (typeof value === 'string') {
      return truncateStartupText(value, MAX_STARTUP_FIELD_CHARS);
    }
    if (typeof value === 'number' || typeof value === 'boolean' || typeof value === 'bigint') {
      return truncateStartupText(`${value}`, MAX_STARTUP_FIELD_CHARS);
    }
    if (typeof value === 'symbol') {
      return truncateStartupText(value.toString(), MAX_STARTUP_FIELD_CHARS);
    }
    if (typeof value === 'object') {
      return formatStartupObjectValue(value);
    }
    return truncateStartupText(Object.prototype.toString.call(value), MAX_STARTUP_FIELD_CHARS);
  } catch {
    return '';
  }
}

function asStartupStack(value: unknown): string {
  try {
    if (typeof value === 'object' && value !== null && 'stack' in value) {
      const stack = (value as { stack?: unknown }).stack;
      return typeof stack === 'string' ? truncateStartupText(stack, MAX_STARTUP_STACK_CHARS) : '';
    }
    return '';
  } catch {
    return '';
  }
}

function isStartupNativeIos(win: StartupCapWindow): boolean {
  const cap = win.Capacitor;
  return cap?.isNativePlatform?.() === true && cap?.getPlatform?.() === 'ios';
}

/**
 * Standalone zero-dependency capture bootstrap that can be included via a
 * `<script>` tag in `<head>` before the application entry bundle so resource
 * load failures of the entry script itself are still reported on native iOS.
 */
export function installWebViewStartupBootstrap(): void {
  if (typeof window === 'undefined' || typeof document === 'undefined') {
    return;
  }
  const win = window as StartupCapWindow;
  if (!isStartupNativeIos(win) || win.__capgoWebViewStartupCaptureInstalled) {
    return;
  }
  win.__capgoWebViewStartupCaptureInstalled = true;

  const queue: StartupReporterPayload[] = Array.isArray(win.__capgoWebViewStartupQueue)
    ? win.__capgoWebViewStartupQueue
    : [];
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
    if (flushIfStandalone() || retries >= MAX_STARTUP_RETRIES) {
      return;
    }
    retries += 1;
    setTimeout(scheduleFlush, STARTUP_RETRY_MS);
  };

  const record = (payload: StartupReporterPayload): void => {
    if (win.__capgoWebViewErrorReporterInstalled || capturedCount >= MAX_STARTUP_REPORTS) {
      return;
    }
    capturedCount += 1;
    payload.href = payload.href || win.location?.href || '';
    payload.user_agent = typeof navigator !== 'undefined' ? navigator.userAgent || '' : '';
    queue.push(payload);
    scheduleFlush();
  };

  win.addEventListener(
    'error',
    (event: Event) => {
      const errorEvent = event as ErrorEvent;
      const target = errorEvent?.target as (EventTarget & { src?: string; href?: string; tagName?: string }) | null;
      if (target && target !== win && (target.src || target.href)) {
        record({
          type: 'resource_error',
          message: 'Resource failed to load',
          source: asStartupString(target.src || target.href),
          tag_name: asStartupString(target.tagName),
        });
        return;
      }
      record({
        type: 'javascript_error',
        message: asStartupString(errorEvent?.message || errorEvent?.error),
        source: asStartupString(errorEvent?.filename),
        line: asStartupString(errorEvent?.lineno),
        column: asStartupString(errorEvent?.colno),
        stack: asStartupStack(errorEvent?.error),
      });
    },
    true,
  );

  win.addEventListener(
    'unhandledrejection',
    (event: Event) => {
      const reason = (event as PromiseRejectionEvent)?.reason;
      record({
        type: 'unhandled_rejection',
        message: asStartupString(reason),
        stack: asStartupStack(reason),
      });
    },
    true,
  );

  document.addEventListener(
    'securitypolicyviolation',
    (event: Event) => {
      const cspEvent = event as SecurityPolicyViolationEvent;
      record({
        type: 'security_policy_violation',
        message: asStartupString(cspEvent?.violatedDirective),
        source: asStartupString(cspEvent?.blockedURI),
      });
    },
    true,
  );

  if (typeof document.addEventListener === 'function') {
    document.addEventListener('deviceready', scheduleFlush, false);
  }
}

installWebViewStartupBootstrap();
