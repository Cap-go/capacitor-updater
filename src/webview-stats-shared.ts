/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

export type ReporterPayload = Record<string, string>;

export type CapStatsWindow = Window & {
  __capgoWebViewErrorReporterInstalled?: boolean;
  __capgoWebViewReportsSent?: number;
  __capgoWebViewSeenKeys?: Record<string, boolean>;
  __capgoWebViewSessionStartedAt?: string;
  __capgoWebViewStartupCaptureInstalled?: boolean;
  __capgoWebViewStartupQueue?: ReporterPayload[];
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

export const MAX_REPORTS = 20;
export const MAX_FLUSH_RETRIES = 40;
export const FLUSH_RETRY_MS = 250;
export const MAX_FIELD_CHARS = 2048;
export const MAX_STACK_CHARS = 4096;

export function truncateText(text: string, maxChars: number): string {
  return text.length <= maxChars ? text : `${text.slice(0, maxChars)}...`;
}

export function isNativeIos(win: CapStatsWindow): boolean {
  const cap = win.Capacitor;
  return cap?.isNativePlatform?.() === true && cap?.getPlatform?.() === 'ios';
}

export function getReportDedupeKey(payload: ReporterPayload): string {
  return JSON.stringify([
    payload.type ?? '',
    payload.message ?? '',
    payload.source ?? '',
    payload.line ?? '',
    payload.column ?? '',
    payload.tag_name ?? '',
  ]);
}

export function getReportsSentCount(win: CapStatsWindow): number {
  const count = win.__capgoWebViewReportsSent;
  return typeof count === 'number' && Number.isFinite(count) && count >= 0 ? count : 0;
}

const nativeArrayJoin = Array.prototype.join;
const nativeArrayToString = Array.prototype.toString;
const nativeObjectToString = Object.prototype.toString;
const nativeObjectValueOf = Object.prototype.valueOf;

function hasOwnDataValue(obj: object, key: PropertyKey, expected: unknown): boolean {
  const desc = Object.getOwnPropertyDescriptor(obj, key);
  return desc !== undefined && 'value' in desc && desc.value === expected;
}

function hasIntactArrayPrototypes(): boolean {
  return (
    hasOwnDataValue(Array.prototype, 'toString', nativeArrayToString) &&
    hasOwnDataValue(Array.prototype, 'join', nativeArrayJoin) &&
    hasOwnDataValue(Object.prototype, 'toString', nativeObjectToString) &&
    hasOwnDataValue(Object.prototype, 'valueOf', nativeObjectValueOf) &&
    Object.getOwnPropertyDescriptor(Array.prototype, Symbol.toPrimitive) === undefined &&
    Object.getOwnPropertyDescriptor(Object.prototype, Symbol.toPrimitive) === undefined &&
    Object.getOwnPropertyDescriptor(Object.prototype, Symbol.toStringTag) === undefined
  );
}

function isPlainNativeArray(value: unknown): value is readonly unknown[] {
  return (
    Array.isArray(value) &&
    Object.getPrototypeOf(value) === Array.prototype &&
    Object.getOwnPropertyDescriptor(value, Symbol.toPrimitive) === undefined &&
    Object.getOwnPropertyDescriptor(value, 'toString') === undefined &&
    Object.getOwnPropertyDescriptor(value, 'valueOf') === undefined &&
    Object.getOwnPropertyDescriptor(value, 'join') === undefined
  );
}

function isPlainDefaultObject(value: object): boolean {
  return (
    Object.getPrototypeOf(value) === Object.prototype &&
    Object.getOwnPropertyDescriptor(value, Symbol.toPrimitive) === undefined &&
    Object.getOwnPropertyDescriptor(value, 'toString') === undefined &&
    Object.getOwnPropertyDescriptor(value, 'valueOf') === undefined &&
    Object.getOwnPropertyDescriptor(value, Symbol.toStringTag) === undefined
  );
}

type BoundedAppendStatus = 'done' | 'exceeded' | 'bail';

function appendPlainArrayBounded(
  arr: readonly unknown[],
  limit: number,
  state: { out: string },
  visited: Set<unknown> | null,
): BoundedAppendStatus {
  const { length } = arr;
  for (let i = 0; i < length; i++) {
    if (i > 0) {
      if (state.out.length >= limit) {
        return 'exceeded';
      }
      state.out += ',';
    }
    const desc = Object.getOwnPropertyDescriptor(arr, i);
    if (!desc) {
      if (
        Object.getOwnPropertyDescriptor(Array.prototype, i) !== undefined ||
        Object.getOwnPropertyDescriptor(Object.prototype, i) !== undefined
      ) {
        return 'bail';
      }
      continue;
    }
    if (!('value' in desc)) {
      return 'bail';
    }
    const el: unknown = desc.value;
    if (el === null || el === undefined) {
      continue;
    }
    let rendered: string;
    if (typeof el === 'string') {
      rendered = el;
    } else if (typeof el === 'number' || typeof el === 'boolean' || typeof el === 'bigint') {
      rendered = `${el}`;
    } else if (Array.isArray(el)) {
      if (!isPlainNativeArray(el)) {
        return 'bail';
      }
      const active = visited ?? new Set<unknown>([arr]);
      if (active.has(el)) {
        continue;
      }
      active.add(el);
      const nestedStatus = appendPlainArrayBounded(el, limit, state, active);
      active.delete(el);
      if (nestedStatus !== 'done') {
        return nestedStatus;
      }
      continue;
    } else if (typeof el === 'object' && isPlainDefaultObject(el)) {
      rendered = '[object Object]';
    } else {
      return 'bail';
    }
    if (rendered.length === 0) {
      continue;
    }
    const remaining = limit - state.out.length;
    if (rendered.length > remaining) {
      if (remaining > 0) {
        state.out += rendered.slice(0, remaining);
      }
      return 'exceeded';
    }
    state.out += rendered;
  }
  return 'done';
}

function tryFormatPlainArrayBounded(value: readonly unknown[], maxChars: number): string | null {
  if (!hasIntactArrayPrototypes() || !isPlainNativeArray(value)) {
    return null;
  }
  const state = { out: '' };
  const status = appendPlainArrayBounded(value, maxChars, state, null);
  if (status === 'bail') {
    return null;
  }
  return status === 'exceeded' ? `${state.out}...` : state.out;
}

function formatArrayValue(value: readonly unknown[], maxChars: number): string {
  const fast = tryFormatPlainArrayBounded(value, maxChars);
  if (fast !== null) {
    return fast;
  }
  return truncateText(value.join(','), maxChars);
}

function formatObjectValue(value: object): string {
  if ('message' in value) {
    const msg = (value as { message?: unknown }).message;
    if (typeof msg === 'string') {
      return truncateText(msg, MAX_FIELD_CHARS);
    }
  }
  if (value instanceof Date) {
    return truncateText(value.toISOString(), MAX_FIELD_CHARS);
  }
  if (typeof URL !== 'undefined' && value instanceof URL) {
    return truncateText(value.href, MAX_FIELD_CHARS);
  }
  if (Array.isArray(value)) {
    return formatArrayValue(value, MAX_FIELD_CHARS);
  }
  const customToString = (value as { toString?: unknown }).toString;
  if (typeof customToString === 'function' && customToString !== Object.prototype.toString) {
    const rendered = customToString.call(value) as unknown;
    if (typeof rendered === 'string') {
      return truncateText(rendered, MAX_FIELD_CHARS);
    }
  }
  return truncateText(Object.prototype.toString.call(value), MAX_FIELD_CHARS);
}

export function asString(value: unknown): string {
  try {
    if (value === undefined) {
      return '';
    }
    if (value === null) {
      return 'null';
    }
    if (typeof value === 'string') {
      return truncateText(value, MAX_FIELD_CHARS);
    }
    if (typeof value === 'number' || typeof value === 'boolean' || typeof value === 'bigint') {
      return truncateText(`${value}`, MAX_FIELD_CHARS);
    }
    if (typeof value === 'symbol') {
      return truncateText(value.toString(), MAX_FIELD_CHARS);
    }
    if (typeof value === 'object') {
      return formatObjectValue(value);
    }
    return truncateText(Object.prototype.toString.call(value), MAX_FIELD_CHARS);
  } catch {
    return '';
  }
}

export function asStack(value: unknown): string {
  try {
    if (typeof value === 'object' && value !== null && 'stack' in value) {
      const stack = (value as { stack?: unknown }).stack;
      return typeof stack === 'string' ? truncateText(stack, MAX_STACK_CHARS) : '';
    }
    return '';
  } catch {
    return '';
  }
}

export function installErrorCaptureListeners(win: CapStatsWindow, emit: (payload: ReporterPayload) => void): void {
  win.addEventListener(
    'error',
    (event: Event) => {
      const errorEvent = event as ErrorEvent;
      const target = errorEvent?.target as (EventTarget & { src?: string; href?: string; tagName?: string }) | null;
      if (target && target !== win && (target.src || target.href)) {
        emit({
          type: 'resource_error',
          message: 'Resource failed to load',
          source: asString(target.src || target.href),
          tag_name: asString(target.tagName),
        });
        return;
      }
      emit({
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
      emit({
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
      emit({
        type: 'security_policy_violation',
        message: asString(cspEvent?.violatedDirective),
        source: asString(cspEvent?.blockedURI),
      });
    },
    true,
  );
}
