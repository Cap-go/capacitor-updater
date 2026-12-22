/*
 * Maintains navigation history across Capgo-controlled reloads when keepUrlPathAfterReload is enabled.
 */

const KEEP_FLAG_KEY = '__capgo_keep_url_path_after_reload';
const HISTORY_STORAGE_KEY = '__capgo_history_stack__';
const MAX_STACK_ENTRIES = 100;

type ListenerHandle = {
  remove?: () => unknown;
};

type KeepUrlPathState = {
  epoch: number;
  handle: ListenerHandle | null;
  resubscribe: () => void;
};

type CapHistoryWindow = Window & {
  __capgoHistoryPatched?: boolean;
  __capgoKeepUrlPathAfterReload?: boolean;
  __capgoKeepUrlPathNativeSubscribed?: boolean;
  __capgoKeepUrlPathState?: KeepUrlPathState;
  Capacitor?: {
    isNativePlatform?: () => boolean;
    getPlatform?: () => string;
    Plugins?: {
      CapacitorUpdater?: {
        addListener?: (eventName: string, callback: (payload: { enabled?: boolean }) => void) => unknown;
      };
    };
  };
};

const isBrowser = typeof window !== 'undefined' && typeof document !== 'undefined' && typeof history !== 'undefined';

function removeListenerHandleQuietly(handle: ListenerHandle | null): void {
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

function isThenableHandle(value: unknown): value is Promise<ListenerHandle | undefined> {
  return value !== null && typeof value === 'object' && typeof (value as Promise<unknown>).then === 'function';
}

function isNativeIosWindow(win: CapHistoryWindow): boolean {
  const cap = win.Capacitor;
  return cap?.isNativePlatform?.() === true && cap?.getPlatform?.() === 'ios';
}

if (isBrowser) {
  const win = window as CapHistoryWindow;

  if (!win.__capgoHistoryPatched) {
    win.__capgoHistoryPatched = true;

    const isFeatureConfigured = (): boolean => {
      try {
        if (win.__capgoKeepUrlPathAfterReload) {
          return true;
        }
      } catch {
        // ignore access issues
      }
      try {
        return window.localStorage.getItem(KEEP_FLAG_KEY) === '1';
      } catch {
        return false;
      }
    };

    type StoredHistory = { stack: string[]; index: number };
    type PendingNavOp = { url: string; mode: 'push' | 'replace' | 'popstate' };

    const readStored = (): StoredHistory => {
      try {
        const raw = window.sessionStorage.getItem(HISTORY_STORAGE_KEY);
        if (!raw) {
          return { stack: [], index: -1 };
        }
        const parsed = JSON.parse(raw) as StoredHistory;
        if (!parsed || !Array.isArray(parsed.stack) || typeof parsed.index !== 'number') {
          return { stack: [], index: -1 };
        }
        return parsed;
      } catch {
        return { stack: [], index: -1 };
      }
    };

    const writeStored = (stack: string[], index: number): void => {
      try {
        window.sessionStorage.setItem(HISTORY_STORAGE_KEY, JSON.stringify({ stack, index }));
      } catch {
        // Storage might be unavailable; fail silently.
      }
    };

    const clearStored = (): void => {
      try {
        window.sessionStorage.removeItem(HISTORY_STORAGE_KEY);
      } catch {
        // ignore
      }
    };

    const normalize = (url?: string | URL | null): string | null => {
      try {
        const base = url ?? window.location.href;
        const parsed = new URL(base instanceof URL ? base.toString() : base, window.location.href);
        return `${parsed.pathname}${parsed.search}${parsed.hash}`;
      } catch {
        return null;
      }
    };

    const trimStack = (stack: string[], index: number): StoredHistory => {
      if (stack.length <= MAX_STACK_ENTRIES) {
        return { stack, index };
      }
      const start = stack.length - MAX_STACK_ENTRIES;
      const trimmed = stack.slice(start);
      const adjustedIndex = Math.max(0, index - start);
      return { stack: trimmed, index: adjustedIndex };
    };

    const runWhenReady = (fn: () => void): void => {
      if (document.readyState === 'complete' || document.readyState === 'interactive') {
        fn();
      } else {
        window.addEventListener('DOMContentLoaded', fn, { once: true });
      }
    };

    let featureActive = false;
    let pendingNativeFlag = false;
    let pendingInitialUrl: string | null = null;
    let pendingNavOps: PendingNavOp[] = [];
    let isRestoring = false;
    let hasRestored = false;
    let restoreScheduled = false;
    let restoredEntryCount = 0;
    let ignoreNextRestorePopstate = false;
    let originalPushState: typeof history.pushState | null = null;
    let originalReplaceState: typeof history.replaceState | null = null;
    let patchedPushState: typeof history.pushState | null = null;
    let patchedReplaceState: typeof history.replaceState | null = null;
    let patchGeneration = 0;

    const applyNavigationToStack = (stored: StoredHistory, normalized: string, replace: boolean): StoredHistory => {
      let { stack, index } = stored;
      if (stack.length === 0 || (!replace && index >= stack.length - 1)) {
        stack.push(normalized);
        index = stack.length - 1;
      } else if (replace) {
        if (index < 0 || index >= stack.length) {
          index = stack.length - 1;
        }
        stack[index] = normalized;
      } else {
        stack = stack.slice(0, index + 1);
        stack.push(normalized);
        index = stack.length - 1;
      }
      return trimStack(stack, index);
    };

    const applyPopstateToStack = (stored: StoredHistory, normalized: string): StoredHistory => {
      const stack = [...stored.stack];
      const idx = stack.lastIndexOf(normalized);
      let nextIndex: number;
      if (idx >= 0) {
        nextIndex = idx;
      } else {
        stack.push(normalized);
        nextIndex = stack.length - 1;
      }
      return trimStack(stack, nextIndex);
    };

    const replayPendingNavOps = (base: StoredHistory, ops: PendingNavOp[]): StoredHistory => {
      let initialIndex = -1;
      if (base.stack.length > 0) {
        initialIndex = base.index >= 0 && base.index < base.stack.length ? base.index : base.stack.length - 1;
      }
      let current: StoredHistory = {
        stack: [...base.stack],
        index: initialIndex,
      };
      for (const op of ops) {
        current =
          op.mode === 'popstate'
            ? applyPopstateToStack(current, op.url)
            : applyNavigationToStack(current, op.url, op.mode === 'replace');
      }
      return current;
    };

    const bufferPendingNavOp = (url: string, mode: PendingNavOp['mode']) => {
      pendingNavOps.push({ url, mode });
      if (pendingNavOps.length > MAX_STACK_ENTRIES * 2) {
        pendingNavOps = pendingNavOps.slice(-MAX_STACK_ENTRIES);
      }
    };

    const ensureCurrentTracked = () => {
      if (!featureActive) {
        return;
      }
      const stored = readStored();
      const current = normalize();
      if (!current) {
        return;
      }
      if (stored.stack.length === 0) {
        stored.stack.push(current);
        stored.index = 0;
        writeStored(stored.stack, stored.index);
      }
    };

    const record = (url: string | URL | null | undefined, replace: boolean) => {
      if (isRestoring || (!featureActive && !pendingNativeFlag)) {
        return;
      }
      const normalized = normalize(url);
      if (!normalized) {
        return;
      }
      if (!featureActive && pendingNativeFlag) {
        bufferPendingNavOp(normalized, replace ? 'replace' : 'push');
        return;
      }
      restoredEntryCount = 0;
      const updated = applyNavigationToStack(readStored(), normalized, replace);
      writeStored(updated.stack, updated.index);
    };

    const finalizeRestoreNavigation = (shouldDispatchPopstate: boolean, pendingOffset: number) => {
      if (shouldDispatchPopstate) {
        window.dispatchEvent(new PopStateEvent('popstate'));
        return;
      }
      if (pendingOffset !== 0) {
        ignoreNextRestorePopstate = true;
        try {
          history.go(pendingOffset);
        } catch {
          ignoreNextRestorePopstate = false;
        }
      }
    };

    const rebuildHistoryEntries = (
      stack: string[],
      normalizedCurrent: string | null,
      replaceState: typeof history.replaceState,
      pushState: typeof history.pushState,
    ) => {
      const canResume =
        restoredEntryCount > 0 &&
        restoredEntryCount <= stack.length &&
        normalizedCurrent === stack[restoredEntryCount - 1];
      let startIndex = canResume ? restoredEntryCount : 0;
      if (startIndex === 0) {
        replaceState.call(history, history.state, document.title, stack[0]);
        restoredEntryCount = 1;
        startIndex = 1;
      }
      for (let i = startIndex; i < stack.length; i += 1) {
        pushState.call(history, history.state, document.title, stack[i]);
        restoredEntryCount = i + 1;
      }
    };

    const restoreHistory = () => {
      if (!featureActive || isRestoring || hasRestored) {
        return;
      }
      const stored = readStored();
      if (stored.stack.length === 0) {
        hasRestored = true;
        restoredEntryCount = 0;
        ensureCurrentTracked();
        return;
      }
      const targetIndex =
        stored.index >= 0 && stored.index < stored.stack.length ? stored.index : stored.stack.length - 1;
      if (stored.index !== targetIndex) {
        writeStored(stored.stack, targetIndex);
      }
      const normalizedCurrent = normalize();
      if (stored.stack.length === 1 && normalizedCurrent === stored.stack[0]) {
        hasRestored = true;
        restoredEntryCount = 0;
        return;
      }
      if (!stored.stack[0]) {
        hasRestored = true;
        restoredEntryCount = 0;
        return;
      }
      const replaceState = originalReplaceState ?? history.replaceState;
      const pushState = originalPushState ?? history.pushState;
      let pendingOffset = 0;
      let shouldDispatchPopstate = false;
      isRestoring = true;
      try {
        rebuildHistoryEntries(stored.stack, normalizedCurrent, replaceState, pushState);
        const offset = targetIndex - (stored.stack.length - 1);
        if (offset === 0) {
          replaceState.call(history, history.state, document.title, stored.stack[targetIndex]);
          shouldDispatchPopstate = true;
        } else {
          pendingOffset = offset;
        }
        hasRestored = true;
        restoredEntryCount = 0;
      } catch {
        return;
      } finally {
        isRestoring = false;
      }
      finalizeRestoreNavigation(shouldDispatchPopstate, pendingOffset);
    };

    const scheduleRestore = () => {
      if (!featureActive || hasRestored || restoreScheduled) {
        return;
      }
      restoreScheduled = true;
      runWhenReady(() => {
        restoreScheduled = false;
        restoreHistory();
      });
    };

    const popstateHandler = () => {
      if (isRestoring || (!featureActive && !pendingNativeFlag)) {
        return;
      }
      if (ignoreNextRestorePopstate) {
        ignoreNextRestorePopstate = false;
        return;
      }
      const normalized = normalize();
      if (!normalized) {
        return;
      }
      if (!featureActive && pendingNativeFlag) {
        bufferPendingNavOp(normalized, 'popstate');
        return;
      }
      restoredEntryCount = 0;
      const updated = applyPopstateToStack(readStored(), normalized);
      writeStored(updated.stack, updated.index);
    };

    const patchHistory = () => {
      if (patchedPushState && patchedReplaceState) {
        return;
      }
      const nativePushState = history.pushState;
      const nativeReplaceState = history.replaceState;
      const generation = ++patchGeneration;
      originalPushState = nativePushState;
      originalReplaceState = nativeReplaceState;

      const pushWrapper: typeof history.pushState = function pushStatePatched(
        state: any,
        title: string,
        url?: string | URL | null,
      ) {
        const result = nativePushState.call(history, state, title, url as any);
        if (generation === patchGeneration) {
          record(url, false);
        }
        return result;
      };

      const replaceWrapper: typeof history.replaceState = function replaceStatePatched(
        state: any,
        title: string,
        url?: string | URL | null,
      ) {
        const result = nativeReplaceState.call(history, state, title, url as any);
        if (generation === patchGeneration) {
          record(url, true);
        }
        return result;
      };

      patchedPushState = pushWrapper;
      patchedReplaceState = replaceWrapper;
      history.pushState = pushWrapper;
      history.replaceState = replaceWrapper;

      window.addEventListener('popstate', popstateHandler);
    };

    const unpatchHistory = () => {
      patchGeneration += 1;
      if (originalPushState && history.pushState === patchedPushState) {
        history.pushState = originalPushState;
      }
      if (originalReplaceState && history.replaceState === patchedReplaceState) {
        history.replaceState = originalReplaceState;
      }
      originalPushState = null;
      originalReplaceState = null;
      patchedPushState = null;
      patchedReplaceState = null;
      window.removeEventListener('popstate', popstateHandler);
    };

    const setFeatureActive = (enabled: boolean) => {
      if (featureActive === enabled) {
        if (featureActive) {
          scheduleRestore();
        }
        return;
      }
      featureActive = enabled;
      if (featureActive) {
        patchHistory();
        ensureCurrentTracked();
        scheduleRestore();
      } else {
        hasRestored = false;
        restoredEntryCount = 0;
        ignoreNextRestorePopstate = false;
        unpatchHistory();
        clearStored();
      }
    };

    const discardPendingCapture = () => {
      pendingNativeFlag = false;
      pendingInitialUrl = null;
      pendingNavOps = [];
      if (!featureActive) {
        unpatchHistory();
      }
    };

    const applyKeepUrlPathFlag = (nextEnabled: boolean) => {
      const wasPending = pendingNativeFlag;
      const bufferedInitial = pendingInitialUrl;
      const bufferedOps = pendingNavOps;
      pendingNativeFlag = false;
      pendingInitialUrl = null;
      pendingNavOps = [];
      try {
        if (nextEnabled) {
          window.localStorage.setItem(KEEP_FLAG_KEY, '1');
        } else {
          window.localStorage.removeItem(KEEP_FLAG_KEY);
        }
      } catch {
        // ignore storage errors
      }
      if (nextEnabled) {
        if (wasPending) {
          const stored = readStored();
          if (stored.stack.length === 0) {
            const seed: StoredHistory = bufferedInitial
              ? { stack: [bufferedInitial], index: 0 }
              : { stack: [], index: -1 };
            const merged = replayPendingNavOps(seed, bufferedOps);
            if (merged.stack.length > 0) {
              writeStored(merged.stack, merged.index);
              hasRestored = true;
            }
          } else if (bufferedOps.length > 0) {
            const merged = replayPendingNavOps(stored, bufferedOps);
            writeStored(merged.stack, merged.index);
          }
        }
        win.__capgoKeepUrlPathAfterReload = true;
        setFeatureActive(true);
        return;
      }
      delete win.__capgoKeepUrlPathAfterReload;
      setFeatureActive(false);
      if (wasPending) {
        unpatchHistory();
        clearStored();
      }
    };

    const state: KeepUrlPathState = {
      epoch: 0,
      handle: null,
      resubscribe: () => undefined,
    };

    const subscribeNativeKeepUrlPathSync = () => {
      const MAX_RETRIES = 20;
      const RETRY_MS = 100;
      let retries = 0;

      const queueRetry = () => {
        if (retries >= MAX_RETRIES) {
          discardPendingCapture();
          return;
        }
        retries += 1;
        setTimeout(scheduleRetry, RETRY_MS);
      };

      const trySubscribe = (): boolean => {
        if (win.__capgoKeepUrlPathNativeSubscribed) {
          return true;
        }
        if (!isNativeIosWindow(win)) {
          return false;
        }
        const plugin = win.Capacitor?.Plugins?.CapacitorUpdater;
        if (!plugin || typeof plugin.addListener !== 'function') {
          return false;
        }
        const epoch = ++state.epoch;
        win.__capgoKeepUrlPathNativeSubscribed = true;
        try {
          const result = plugin.addListener('__capgoKeepUrlPathAfterReload', (payload) => {
            if (epoch !== state.epoch) {
              return;
            }
            if (payload && typeof payload.enabled === 'boolean') {
              applyKeepUrlPathFlag(payload.enabled);
            }
          });
          if (isThenableHandle(result)) {
            result.then(
              (handle) => {
                if (epoch !== state.epoch) {
                  removeListenerHandleQuietly(handle ?? null);
                  return;
                }
                state.handle = handle ?? null;
              },
              () => {
                if (epoch !== state.epoch) {
                  return;
                }
                win.__capgoKeepUrlPathNativeSubscribed = false;
                queueRetry();
              },
            );
          } else if (result && typeof result === 'object') {
            state.handle = result as ListenerHandle;
          }
        } catch {
          win.__capgoKeepUrlPathNativeSubscribed = false;
          return false;
        }
        return true;
      };

      const scheduleRetry = () => {
        if (trySubscribe()) {
          return;
        }
        queueRetry();
      };

      if (!trySubscribe()) {
        if (typeof document.addEventListener === 'function') {
          document.addEventListener('deviceready', () => {
            trySubscribe();
          });
        }
        scheduleRetry();
      }
    };

    state.resubscribe = () => {
      state.epoch += 1;
      removeListenerHandleQuietly(state.handle);
      state.handle = null;
      win.__capgoKeepUrlPathNativeSubscribed = false;
      subscribeNativeKeepUrlPathSync();
    };
    win.__capgoKeepUrlPathState = state;

    window.addEventListener('CapacitorUpdaterKeepUrlPathAfterReload', (event) => {
      const evt = event as CustomEvent<{ enabled?: boolean }>;
      const enabled = evt?.detail?.enabled;
      applyKeepUrlPathFlag(typeof enabled === 'boolean' ? enabled : true);
    });

    let hasLiveWindowFlag: boolean;
    try {
      hasLiveWindowFlag = win.__capgoKeepUrlPathAfterReload === true;
    } catch {
      hasLiveWindowFlag = false;
    }
    const configured = isFeatureConfigured();
    const deferForNativeAuth = isNativeIosWindow(win) && !hasLiveWindowFlag;
    if (deferForNativeAuth) {
      pendingNativeFlag = true;
      pendingInitialUrl = normalize();
      pendingNavOps = [];
      patchHistory();
    } else {
      setFeatureActive(configured);
    }
    subscribeNativeKeepUrlPathSync();
  }
}

/**
 * Re-subscribes the internal `__capgoKeepUrlPathAfterReload` listener after
 * public `removeAllListeners()` clears plugin listeners on iOS.
 */
export function resubscribeKeepUrlPathSync(): void {
  if (!isBrowser) {
    return;
  }
  const win = window as CapHistoryWindow;
  if (!isNativeIosWindow(win)) {
    return;
  }
  win.__capgoKeepUrlPathState?.resubscribe();
}
