/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
import { Capacitor, registerPlugin } from '@capacitor/core';

import type { AppReadyResult, CapacitorUpdaterPlugin } from './definitions';
import { resubscribeKeepUrlPathSync } from './history';
import { resubscribeJSLogListener } from './js-logger';
import './webview-stats';

const rawPlugin = registerPlugin<CapacitorUpdaterPlugin>('CapacitorUpdater', {
  web: () => import('./web').then((m) => new m.CapacitorUpdaterWeb()),
});

type ReadyCallOptions = {
  pageToken: string;
  pageOriginMs: number;
  stalePage: boolean;
};

type PluginWithInternalReady = CapacitorUpdaterPlugin & {
  notifyAppReady(options?: ReadyCallOptions): Promise<AppReadyResult>;
};

let fallbackTokenCounter = 0;

function generatePageToken(): string {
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
  fallbackTokenCounter += 1;
  return `${Date.now()}-${fallbackTokenCounter}`;
}

const pageToken = generatePageToken();
const pageOriginMs =
  typeof performance !== 'undefined' && typeof performance.timeOrigin === 'number'
    ? performance.timeOrigin
    : Date.now();
let pageReloading = false;

if (typeof window !== 'undefined') {
  window.addEventListener('CapacitorUpdaterReloading', () => {
    pageReloading = true;
  });
}

function isUnimplementedIosError(error: unknown): boolean {
  if (!error || typeof error !== 'object') {
    return false;
  }
  const code = (error as { code?: unknown }).code;
  if (code === 'UNIMPLEMENTED') {
    return true;
  }
  const message = (error as { message?: unknown }).message;
  return typeof message === 'string' && /is not implemented on ios/i.test(message);
}

const DISABLED_IOS_REJECTIONS: Record<string, string> = Object.assign(Object.create(null), {
  setUpdateUrl: 'setUpdateUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it',
  setStatsUrl: 'setStatsUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it',
  setChannelUrl: 'setChannelUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it',
  setAppId: 'setAppId called without allowModifyAppId set allowModifyAppId in your config to true to allow it',
});

// Older stripped iOS builds omitted the setters entirely. Match the native compatibility setters.
function handleStrippedShakeSetter(method: string, option: string, options: unknown): void {
  const enabled = (options as { enabled?: unknown } | undefined)?.enabled;
  if (typeof enabled !== 'boolean') {
    throw new Error(`${method} called without enabled parameter`);
  }
  if (enabled) {
    console.warn(
      `${method}: native code is excluded from this build. Set keepShakeMenu: true, ${option}: true or stripShakeMenu: false in capacitor.config and run cap sync.`,
    );
  }
}

const DISABLED_IOS_FALLBACKS: Record<string, (options: unknown) => unknown> = Object.assign(Object.create(null), {
  setShakeMenu: (options: unknown) => handleStrippedShakeSetter('setShakeMenu', 'shakeMenu', options),
  setShakeChannelSelector: (options: unknown) =>
    handleStrippedShakeSetter('setShakeChannelSelector', 'allowShakeChannelSelector', options),
  isShakeMenuEnabled: () => ({ enabled: false, gesture: 'shake' }),
  isShakeChannelSelectorEnabled: () => ({ enabled: false }),
  resetPreview: () => undefined,
});

/**
 * Wraps the registered plugin so stripped iOS builds preserve the existing JS
 * contract (rejections/defaults) and stamp per-document metadata onto
 * `notifyAppReady` without native `WKUserScript` injection.
 */
export function wrapCapacitorUpdaterPlugin(
  plugin: CapacitorUpdaterPlugin,
  options: {
    getPlatform?: () => string;
    getReadyMetadata?: () => ReadyCallOptions;
  } = {},
): CapacitorUpdaterPlugin {
  const getPlatform = options.getPlatform ?? (() => Capacitor.getPlatform());
  const getReadyMetadata =
    options.getReadyMetadata ??
    (() => ({
      pageToken,
      pageOriginMs,
      stalePage: pageReloading,
    }));

  return new Proxy(plugin, {
    get(target, prop, receiver) {
      if (prop === 'notifyAppReady' && getPlatform() === 'ios') {
        return () => (target as PluginWithInternalReady).notifyAppReady(getReadyMetadata());
      }
      if (prop === 'removeAllListeners' && getPlatform() === 'ios') {
        return async (...args: unknown[]) => {
          const fn = Reflect.get(target, prop, receiver) as (...a: unknown[]) => Promise<unknown>;
          try {
            return await fn.apply(target, args);
          } finally {
            resubscribeJSLogListener();
            resubscribeKeepUrlPathSync();
          }
        };
      }
      if (typeof prop === 'string' && getPlatform() === 'ios') {
        if (Object.prototype.hasOwnProperty.call(DISABLED_IOS_REJECTIONS, prop)) {
          const rejectionMessage = DISABLED_IOS_REJECTIONS[prop];
          return async (...args: unknown[]) => {
            try {
              const fn = Reflect.get(target, prop, receiver) as (...a: unknown[]) => Promise<unknown>;
              return await fn.apply(target, args);
            } catch (error) {
              if (isUnimplementedIosError(error)) {
                const wrapped = new Error(rejectionMessage) as Error & { cause?: unknown };
                wrapped.cause = error;
                throw wrapped;
              }
              throw error;
            }
          };
        }
        if (Object.prototype.hasOwnProperty.call(DISABLED_IOS_FALLBACKS, prop)) {
          const fallback = DISABLED_IOS_FALLBACKS[prop];
          return async (...args: unknown[]) => {
            try {
              const fn = Reflect.get(target, prop, receiver) as (...a: unknown[]) => Promise<unknown>;
              return await fn.apply(target, args);
            } catch (error) {
              if (isUnimplementedIosError(error)) {
                return fallback(args[0]);
              }
              throw error;
            }
          };
        }
      }
      return Reflect.get(target, prop, receiver);
    },
  });
}

const CapacitorUpdater: CapacitorUpdaterPlugin = wrapCapacitorUpdaterPlugin(rawPlugin);

export * from './definitions';
export { CapacitorUpdater };
