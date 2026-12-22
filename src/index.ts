/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
import { Capacitor, registerPlugin } from '@capacitor/core';
import './history';
import './js-logger';
import './webview-stats';

import type { AppReadyResult, CapacitorUpdaterPlugin } from './definitions';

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

const pageToken =
  typeof globalThis !== 'undefined' && typeof globalThis.crypto?.randomUUID === 'function'
    ? globalThis.crypto.randomUUID()
    : `${Date.now()}-${Math.random().toString(36).slice(2)}`;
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

const DISABLED_IOS_REJECTIONS: Record<string, string> = {
  setUpdateUrl: 'setUpdateUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it',
  setStatsUrl: 'setStatsUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it',
  setChannelUrl: 'setChannelUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it',
  setAppId: 'setAppId called without allowModifyAppId set allowModifyAppId in your config to true to allow it',
};

const DISABLED_IOS_FALLBACKS: Record<string, () => unknown> = {
  isShakeMenuEnabled: () => ({ enabled: false, gesture: 'shake' }),
  isShakeChannelSelectorEnabled: () => ({ enabled: false }),
  resetPreview: () => undefined,
};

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
      if (typeof prop === 'string' && getPlatform() === 'ios') {
        const rejectionMessage = DISABLED_IOS_REJECTIONS[prop];
        if (rejectionMessage) {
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
        const fallback = DISABLED_IOS_FALLBACKS[prop];
        if (fallback) {
          return async (...args: unknown[]) => {
            try {
              const fn = Reflect.get(target, prop, receiver) as (...a: unknown[]) => Promise<unknown>;
              return await fn.apply(target, args);
            } catch (error) {
              if (isUnimplementedIosError(error)) {
                return fallback();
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
