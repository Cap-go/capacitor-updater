/*
 * Maintains navigation history across Capgo-controlled reloads when keepUrlPathAfterReload is enabled.
 */

const KEEP_FLAG_KEY = '__capgo_keep_url_path_after_reload';
const HISTORY_STORAGE_KEY = '__capgo_history_stack__';
const MAX_STACK_ENTRIES = 100;
const REWIND_TIMEOUT_MS = 250;

type ListenerHandle = {
  remove?: () => unknown;
};

type KeepUrlPathState = {
  epoch: number;
  handle: ListenerHandle | null;
  resubscribe: () => void;
};

type HistoryEntry = { index?: unknown; url?: string | null; sameDocument?: boolean };

type CapHistoryWindow = Window & {
  __capgoHistoryPatched?: boolean;
  __capgoKeepUrlPathAfterReload?: boolean;
  __capgoKeepUrlPathNativeSubscribed?: boolean;
  __capgoKeepUrlPathState?: KeepUrlPathState;
  navigation?: {
    currentEntry?: HistoryEntry;
    entries?: () => HistoryEntry[];
  };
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

function getNavigationEntryIndex(win: CapHistoryWindow): number | null {
  try {
    const idx = win.navigation?.currentEntry?.index;
    return typeof idx === 'number' && Number.isFinite(idx) && idx >= 0 ? idx : null;
  } catch {
    return null;
  }
}

// Revalidate every entry before trusting an index. Browser eviction and hash navigation can shift the stack.
function matchesNavigationStack(win: CapHistoryWindow, stack: string[], index: number): boolean {
  if (
    stack.length < 2 ||
    stack.length > MAX_STACK_ENTRIES ||
    !Number.isInteger(index) ||
    index < 0 ||
    index >= stack.length
  ) {
    return false;
  }
  try {
    const nav = win.navigation;
    if (nav?.currentEntry?.index !== index || !nav.entries) {
      return false;
    }
    const { origin, href } = win.location;
    if (!origin || origin === 'null' || href !== origin + stack[index]) {
      return false;
    }
    const entries = nav.entries();
    if (entries.length !== stack.length || entries[index] !== nav.currentEntry) {
      return false;
    }
    for (let i = 0; i < entries.length; i++) {
      const entry = entries[i];
      if (
        entry.index !== i ||
        entry.sameDocument !== true ||
        typeof stack[i] !== 'string' ||
        !stack[i].startsWith('/') ||
        entry.url !== origin + stack[i]
      ) {
        return false;
      }
    }
    return true;
  } catch {
    return false;
  }
}

// A reload can retain the entire SPA stack, including state that our URL-only snapshot cannot reproduce.
function hasIntactReloadStack(win: CapHistoryWindow, stack: string[], index: number): boolean {
  if (index !== stack.length - 1 || !matchesNavigationStack(win, stack, index)) {
    return false;
  }
  try {
    const timing = win.performance.getEntriesByType('navigation')[0] as PerformanceNavigationTiming | undefined;
    return timing?.type === 'reload';
  } catch {
    return false;
  }
}

function fingerprintHistoryState(state: unknown): string | null {
  if (state === null || state === undefined) {
    return null;
  }
  try {
    const serialized = JSON.stringify(state);
    return typeof serialized === 'string' ? serialized : null;
  } catch {
    return null;
  }
}

function fingerprintRewindState(state: unknown): string | null {
  if (state === null || state === undefined) {
    return 'n';
  }
  const serialized = fingerprintHistoryState(state);
  return serialized === null ? null : `j:${serialized}`;
}

function cloneArrayBufferView(value: ArrayBufferView, seen: WeakMap<object, unknown>): ArrayBufferView {
  const bufferCopy = cloneHistoryStateFallback(value.buffer, seen) as ArrayBufferLike;
  if (value instanceof DataView) {
    const copy = new DataView(bufferCopy, value.byteOffset, value.byteLength);
    seen.set(value, copy);
    return copy;
  }
  const ViewCtor = value.constructor as new (
    buffer: ArrayBufferLike,
    byteOffset: number,
    length: number,
  ) => ArrayBufferView;
  const elementSize = (value as Uint8Array).BYTES_PER_ELEMENT || 1;
  const copy = new ViewCtor(bufferCopy, value.byteOffset, value.byteLength / elementSize);
  seen.set(value, copy);
  return copy;
}

function copyOwnEnumerableProperties(source: object, target: object, seen: WeakMap<object, unknown>): void {
  for (const key of Object.keys(source)) {
    Object.defineProperty(target, key, {
      value: cloneHistoryStateFallback((source as Record<string, unknown>)[key], seen),
      enumerable: true,
      writable: true,
      configurable: true,
    });
  }
}

function clonePlainObject(value: object, seen: WeakMap<object, unknown>): unknown {
  const proto = Object.getPrototypeOf(value);
  if (proto !== Object.prototype && proto !== null) {
    return value;
  }
  const copy: Record<string, unknown> = proto === null ? Object.create(null) : {};
  seen.set(value, copy);
  copyOwnEnumerableProperties(value, copy, seen);
  return copy;
}

function cloneHistoryStateFallback(value: unknown, seen = new WeakMap<object, unknown>()): unknown {
  if (value === null || typeof value !== 'object') {
    return value;
  }
  if (seen.has(value)) {
    return seen.get(value);
  }
  if (value instanceof Date) {
    const copy = new Date(value);
    seen.set(value, copy);
    return copy;
  }
  if (value instanceof RegExp) {
    const copy = new RegExp(value.source, value.flags);
    copy.lastIndex = value.lastIndex;
    seen.set(value, copy);
    return copy;
  }
  if (Array.isArray(value)) {
    const copy = new Array<unknown>(value.length);
    seen.set(value, copy);
    copyOwnEnumerableProperties(value, copy, seen);
    return copy;
  }
  if (value instanceof Map) {
    const copy = new Map<unknown, unknown>();
    seen.set(value, copy);
    value.forEach((v, k) => {
      copy.set(cloneHistoryStateFallback(k, seen), cloneHistoryStateFallback(v, seen));
    });
    return copy;
  }
  if (value instanceof Set) {
    const copy = new Set<unknown>();
    seen.set(value, copy);
    value.forEach((v) => {
      copy.add(cloneHistoryStateFallback(v, seen));
    });
    return copy;
  }
  if (typeof SharedArrayBuffer !== 'undefined' && value instanceof SharedArrayBuffer) {
    return value;
  }
  if (value instanceof ArrayBuffer) {
    const copy = value.slice(0);
    seen.set(value, copy);
    return copy;
  }
  if (ArrayBuffer.isView(value)) {
    return cloneArrayBufferView(value, seen);
  }
  return clonePlainObject(value, seen);
}

function cloneHistoryState(state: unknown): unknown {
  if (state === null || typeof state !== 'object') {
    return state;
  }
  try {
    return typeof structuredClone === 'function' ? structuredClone(state) : cloneHistoryStateFallback(state);
  } catch {
    return state;
  }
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
    type StartupStateSnapshot = { hasState: boolean; state: unknown };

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

    const MAX_PENDING_PHYSICAL = MAX_STACK_ENTRIES * 2;
    let featureActive = false;
    let pendingNativeFlag = false;
    let pendingHadSavedHistory = false;
    let pendingTouched = false;
    let pendingHistory: StoredHistory = { stack: [], index: -1 };
    let trackPhysicalUntilRestore = false;
    let physicalNavStartIndex: number | null = null;
    let physicalOriginUrl: string | null = null;
    let physicalOriginStateFingerprint: string | null = null;
    let physicalStack: string[] = [];
    let physicalStateFingerprints: (string | null)[] = [];
    let physicalEntryIds: number[] = [];
    let physicalIndex = 0;
    let physicalBaseOffset = 0;
    let physicalOffsetAmbiguous = false;
    let nextEntryId = 0;
    let logicalEntryIds: number[] = [];
    let startupStates: StartupStateSnapshot[] = [];
    let isRewinding = false;
    let cancelPendingRewind: (() => void) | null = null;
    let compensateRewindPush: (() => void) | null = null;
    let activeRewindTargetUrl: string | null = null;
    let activeRewindTargetNavIndex: number | null = null;
    let activeRewindTargetStateFingerprint: string | null = null;
    let activeRewindPendingPushes = 0;
    let rewindMatchToken = 0;
    let pendingRewindMatchToken = 0;
    let pendingRewindMatchTimer: ReturnType<typeof setTimeout> | null = null;
    let lateRewindActive = false;
    let lateRewindTargetUrl: string | null = null;
    let lateRewindTargetNavIndex: number | null = null;
    let lateRewindTargetStateFingerprint: string | null = null;
    let lateRewindPendingPushes = 0;
    let lateRewindDeferredPushes = 0;
    let isRestoring = false;
    let hasRestored = false;
    let reusedReloadStack = false;
    let restoreScheduled = false;
    let restoredEntryCount = 0;
    let pendingRestorePhysicalIndex: number | null = null;
    let pendingRestoreOffset = 0;
    let pendingRestoreNavIndex: number | null = null;
    let pendingRestoreMutated = false;
    let pendingRestorePhysicalStateFingerprint: string | null = null;
    let pendingRestoreLandedStateFingerprint: string | null = null;
    let pendingRestoreSyncTurn = false;
    let pendingRestoreTurnToken = 0;
    let reconciledPopstateToken = 0;
    let pendingReconciledToken = 0;
    let pendingReconciledTimer: ReturnType<typeof setTimeout> | null = null;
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

    // An earlier router listener can mutate history before our popstate handler runs.
    // Check the cursor first so ordinary pushes never need to enumerate navigation entries.
    const validatedCursorChange = (stack: string[], expected: number, url: string): number | null => {
      if (!reusedReloadStack) {
        return null;
      }
      const current = getNavigationEntryIndex(win);
      return current !== null &&
        current !== expected &&
        stack[current] === url &&
        matchesNavigationStack(win, stack, current)
        ? current
        : null;
    };

    const applyPopstateToStack = (stored: StoredHistory, normalized: string): StoredHistory => {
      const stack = [...stored.stack];
      const last = stack.lastIndexOf(normalized);
      const idx = validatedCursorChange(stack, last, normalized) ?? last;
      let nextIndex: number;
      if (idx >= 0) {
        nextIndex = idx;
      } else {
        stack.push(normalized);
        nextIndex = stack.length - 1;
      }
      return trimStack(stack, nextIndex);
    };

    const clampHistoryIndex = (stored: StoredHistory): StoredHistory => {
      if (stored.stack.length === 0) {
        return { stack: [], index: -1 };
      }
      const index = stored.index >= 0 && stored.index < stored.stack.length ? stored.index : stored.stack.length - 1;
      return { stack: [...stored.stack], index };
    };

    const resetPendingState = () => {
      pendingNativeFlag = false;
      pendingHadSavedHistory = false;
      pendingTouched = false;
      pendingHistory = { stack: [], index: -1 };
    };

    const clearLateRewind = () => {
      lateRewindActive = false;
      lateRewindTargetUrl = null;
      lateRewindTargetNavIndex = null;
      lateRewindTargetStateFingerprint = null;
      lateRewindPendingPushes = 0;
      lateRewindDeferredPushes = 0;
    };

    const clearPendingReconciledMarker = () => {
      pendingReconciledToken = 0;
      if (pendingReconciledTimer !== null) {
        clearTimeout(pendingReconciledTimer);
        pendingReconciledTimer = null;
      }
    };

    const clearPendingRewindMatchMarker = () => {
      pendingRewindMatchToken = 0;
      if (pendingRewindMatchTimer !== null) {
        clearTimeout(pendingRewindMatchTimer);
        pendingRewindMatchTimer = null;
      }
    };

    const allocateEntryId = (): number => {
      nextEntryId += 1;
      return nextEntryId;
    };

    const clearStartupMetadata = () => {
      logicalEntryIds = [];
      startupStates = [];
    };

    const initStartupMetadata = (stackLength: number, currentIndex: number, initialState: unknown) => {
      logicalEntryIds = [];
      startupStates = [];
      for (let i = 0; i < stackLength; i += 1) {
        logicalEntryIds.push(allocateEntryId());
        startupStates.push(
          i === currentIndex
            ? { hasState: true, state: cloneHistoryState(initialState) }
            : { hasState: false, state: undefined },
        );
      }
    };

    const syncStartupMetadataLength = (stackLength: number) => {
      if (logicalEntryIds.length === stackLength && startupStates.length === stackLength) {
        return;
      }
      if (stackLength <= 0) {
        clearStartupMetadata();
        return;
      }
      if (logicalEntryIds.length > stackLength) {
        logicalEntryIds = logicalEntryIds.slice(logicalEntryIds.length - stackLength);
      } else {
        while (logicalEntryIds.length < stackLength) {
          logicalEntryIds.push(allocateEntryId());
        }
      }
      if (startupStates.length > stackLength) {
        startupStates = startupStates.slice(startupStates.length - stackLength);
      } else {
        while (startupStates.length < stackLength) {
          startupStates.push({ hasState: false, state: undefined });
        }
      }
    };

    const applyNavigationWithMeta = (
      stored: StoredHistory,
      normalized: string,
      replace: boolean,
      acceptedState: unknown,
    ): { history: StoredHistory; entryId: number } => {
      syncStartupMetadataLength(stored.stack.length);
      let stack = [...stored.stack];
      let ids = [...logicalEntryIds];
      let states = [...startupStates];
      let { index } = stored;
      let entryId: number;
      if (stack.length === 0 || (!replace && index >= stack.length - 1)) {
        entryId = allocateEntryId();
        stack.push(normalized);
        ids.push(entryId);
        states.push({ hasState: true, state: acceptedState });
        index = stack.length - 1;
      } else if (replace) {
        if (index < 0 || index >= stack.length) {
          index = stack.length - 1;
        }
        stack[index] = normalized;
        entryId = ids[index];
        states[index] = { hasState: true, state: acceptedState };
      } else {
        entryId = allocateEntryId();
        stack = stack.slice(0, index + 1);
        ids = ids.slice(0, index + 1);
        states = states.slice(0, index + 1);
        stack.push(normalized);
        ids.push(entryId);
        states.push({ hasState: true, state: acceptedState });
        index = stack.length - 1;
      }
      if (stack.length > MAX_STACK_ENTRIES) {
        const start = stack.length - MAX_STACK_ENTRIES;
        stack = stack.slice(start);
        ids = ids.slice(start);
        states = states.slice(start);
        index = Math.max(0, index - start);
      }
      logicalEntryIds = ids;
      startupStates = states;
      return { history: { stack, index }, entryId };
    };

    const applyPopstateWithMeta = (
      stored: StoredHistory,
      normalized: string,
      acceptedState: unknown,
    ): StoredHistory => {
      syncStartupMetadataLength(stored.stack.length);
      let stack = [...stored.stack];
      let ids = [...logicalEntryIds];
      let states = [...startupStates];
      const idx = stack.lastIndexOf(normalized);
      let nextIndex: number;
      if (idx >= 0) {
        nextIndex = idx;
        states[nextIndex] = { hasState: true, state: acceptedState };
      } else {
        stack.push(normalized);
        ids.push(allocateEntryId());
        states.push({ hasState: true, state: acceptedState });
        nextIndex = stack.length - 1;
      }
      if (stack.length > MAX_STACK_ENTRIES) {
        const start = stack.length - MAX_STACK_ENTRIES;
        stack = stack.slice(start);
        ids = ids.slice(start);
        states = states.slice(start);
        nextIndex = Math.max(0, nextIndex - start);
      }
      logicalEntryIds = ids;
      startupStates = states;
      return { stack, index: nextIndex };
    };

    const clearPhysicalTracking = () => {
      trackPhysicalUntilRestore = false;
      physicalNavStartIndex = null;
      physicalOriginUrl = null;
      physicalOriginStateFingerprint = null;
      physicalStack = [];
      physicalStateFingerprints = [];
      physicalEntryIds = [];
      physicalIndex = 0;
      physicalBaseOffset = 0;
      physicalOffsetAmbiguous = false;
    };

    const trimPhysicalTracking = () => {
      if (physicalStack.length <= MAX_PENDING_PHYSICAL) {
        return;
      }
      const excess = physicalStack.length - MAX_STACK_ENTRIES;
      physicalStack = physicalStack.slice(excess);
      physicalStateFingerprints = physicalStateFingerprints.slice(excess);
      physicalEntryIds = physicalEntryIds.slice(excess);
      physicalBaseOffset += excess;
      physicalIndex = Math.max(0, physicalIndex - excess);
    };

    const resolvePopstatePhysicalIndex = (
      url: string,
      hasEventState: boolean,
      eventState: unknown,
      currentState: unknown,
    ): number | null => {
      if (physicalBaseOffset > 0) {
        return null;
      }
      const matches: number[] = [];
      for (let i = 0; i < physicalStack.length; i += 1) {
        if (i !== physicalIndex && physicalStack[i] === url) {
          matches.push(i);
        }
      }
      if (matches.length === 1) {
        return matches[0];
      }
      if (matches.length > 1) {
        const identityState = hasEventState ? eventState : currentState;
        const identityFingerprint = fingerprintHistoryState(identityState);
        if (identityFingerprint !== null) {
          const stateMatches = matches.filter((i) => physicalStateFingerprints[i] === identityFingerprint);
          if (stateMatches.length === 1) {
            return stateMatches[0];
          }
        }
      }
      return null;
    };

    const updatePhysical = (url: string, mode: 'push' | 'replace', state: unknown, entryId?: number) => {
      if (!trackPhysicalUntilRestore) {
        return;
      }
      const fingerprint = fingerprintHistoryState(state);
      if (mode === 'push') {
        physicalStack = physicalStack.slice(0, physicalIndex + 1);
        physicalStateFingerprints = physicalStateFingerprints.slice(0, physicalIndex + 1);
        physicalEntryIds = physicalEntryIds.slice(0, physicalIndex + 1);
        physicalStack.push(url);
        physicalStateFingerprints.push(fingerprint);
        physicalEntryIds.push(entryId ?? 0);
        physicalIndex = physicalStack.length - 1;
        trimPhysicalTracking();
        return;
      }
      if (physicalBaseOffset === 0 && physicalIndex === 0) {
        physicalOriginUrl = url;
        physicalOriginStateFingerprint = fingerprintRewindState(state);
      }
      if (physicalStack.length === 0) {
        physicalStack = [url];
        physicalStateFingerprints = [fingerprint];
        physicalEntryIds = [entryId ?? 0];
        physicalIndex = 0;
      } else {
        physicalStack[physicalIndex] = url;
        physicalStateFingerprints[physicalIndex] = fingerprint;
      }
    };

    const clearPendingRewind = () => {
      cancelPendingRewind?.();
      cancelPendingRewind = null;
      compensateRewindPush = null;
      isRewinding = false;
      activeRewindTargetUrl = null;
      activeRewindTargetNavIndex = null;
      activeRewindTargetStateFingerprint = null;
      activeRewindPendingPushes = 0;
      clearPendingRewindMatchMarker();
      clearLateRewind();
    };

    const matchesRewindDestination = (
      targetUrl: string | null,
      targetNavIndex: number | null,
      targetStateFingerprint: string | null,
      hasIdentityState: boolean,
      identityState: unknown,
    ): boolean => {
      if (targetNavIndex !== null) {
        const navIdx = getNavigationEntryIndex(win);
        if (navIdx !== null) {
          return navIdx === targetNavIndex;
        }
      }
      if (targetUrl !== null) {
        if (normalize() !== targetUrl) {
          return false;
        }
        if (targetStateFingerprint !== null && hasIdentityState) {
          const currentFingerprint = fingerprintRewindState(identityState);
          if (currentFingerprint !== null && currentFingerprint !== targetStateFingerprint) {
            return false;
          }
        }
        return true;
      }
      return true;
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
        pendingTouched = true;
        if (!pendingHadSavedHistory) {
          pendingHistory = applyNavigationToStack(pendingHistory, normalized, replace);
          return;
        }
        const acceptedState = cloneHistoryState(history.state);
        const result = applyNavigationWithMeta(pendingHistory, normalized, replace, acceptedState);
        pendingHistory = result.history;
        updatePhysical(normalized, replace ? 'replace' : 'push', acceptedState, result.entryId);
        return;
      }
      restoredEntryCount = 0;
      if (!hasRestored) {
        const acceptedState = cloneHistoryState(history.state);
        const result = applyNavigationWithMeta(readStored(), normalized, replace, acceptedState);
        writeStored(result.history.stack, result.history.index);
        if (trackPhysicalUntilRestore) {
          updatePhysical(normalized, replace ? 'replace' : 'push', acceptedState, result.entryId);
        }
        return;
      }
      const updated = applyNavigationToStack(readStored(), normalized, replace);
      writeStored(updated.stack, updated.index);
    };

    const clearPendingRestore = () => {
      pendingRestoreTurnToken += 1;
      pendingRestorePhysicalIndex = null;
      pendingRestoreOffset = 0;
      pendingRestoreNavIndex = null;
      pendingRestoreMutated = false;
      pendingRestorePhysicalStateFingerprint = null;
      pendingRestoreLandedStateFingerprint = null;
      pendingRestoreSyncTurn = false;
    };

    const finalizeRestoreNavigation = (
      shouldDispatchPopstate: boolean,
      pendingOffset: number,
      physicalIndex: number,
      physicalStateFingerprint: string | null,
      landedStateFingerprint: string | null,
    ) => {
      clearPendingRestore();
      if (shouldDispatchPopstate) {
        window.dispatchEvent(new PopStateEvent('popstate'));
        return;
      }
      if (pendingOffset !== 0) {
        pendingRestorePhysicalIndex = physicalIndex;
        pendingRestoreOffset = pendingOffset;
        pendingRestoreNavIndex = getNavigationEntryIndex(win);
        pendingRestoreMutated = false;
        pendingRestorePhysicalStateFingerprint = physicalStateFingerprint;
        pendingRestoreLandedStateFingerprint = landedStateFingerprint;
        pendingRestoreSyncTurn = true;
        const turnToken = ++pendingRestoreTurnToken;
        void Promise.resolve().then(() => {
          if (pendingRestoreTurnToken === turnToken) {
            pendingRestoreSyncTurn = false;
          }
        });
        try {
          history.go(pendingOffset);
        } catch {
          clearPendingRestore();
        }
      }
    };

    const rebuildHistoryEntries = (
      stack: string[],
      normalizedCurrent: string | null,
      replaceState: typeof history.replaceState,
      pushState: typeof history.pushState,
      originState: unknown,
    ) => {
      const canResume =
        restoredEntryCount > 0 &&
        restoredEntryCount <= stack.length &&
        normalizedCurrent === stack[restoredEntryCount - 1];
      let startIndex = canResume ? restoredEntryCount : 0;
      const entryStateAt = (idx: number): unknown =>
        startupStates[idx]?.hasState ? startupStates[idx].state : originState;
      if (startIndex === 0) {
        replaceState.call(history, entryStateAt(0), document.title, stack[0]);
        restoredEntryCount = 1;
        startIndex = 1;
      }
      for (let i = startIndex; i < stack.length; i += 1) {
        pushState.call(history, entryStateAt(i), document.title, stack[i]);
        restoredEntryCount = i + 1;
      }
    };

    const consumePreRestoreRewind = (): {
      ambiguous: boolean;
      offset: number;
      targetUrl: string | null;
      targetNavIndex: number | null;
      targetStateFingerprint: string | null;
    } => {
      if (!trackPhysicalUntilRestore) {
        return { ambiguous: false, offset: 0, targetUrl: null, targetNavIndex: null, targetStateFingerprint: null };
      }
      const navIdx = getNavigationEntryIndex(win);
      const targetUrl = physicalOriginUrl;
      const targetNavIndex = physicalNavStartIndex;
      const targetStateFingerprint = physicalOriginStateFingerprint;
      let ambiguous: boolean;
      let offset: number;
      if (physicalNavStartIndex !== null && navIdx !== null) {
        ambiguous = physicalOffsetAmbiguous || navIdx < physicalNavStartIndex;
        offset = ambiguous ? 0 : navIdx - physicalNavStartIndex;
      } else {
        ambiguous = physicalOffsetAmbiguous;
        offset = physicalBaseOffset + physicalIndex;
      }
      clearPhysicalTracking();
      return { ambiguous, offset, targetUrl, targetNavIndex, targetStateFingerprint };
    };

    const startRewindBeforeRestore = (
      rewindOffset: number,
      targetUrl: string | null,
      targetNavIndex: number | null,
      targetStateFingerprint: string | null,
    ): void => {
      let completed = false;
      let rewindTimer: ReturnType<typeof setTimeout> | null = null;
      let rewindTimerToken = 0;
      const finishRewind = (): boolean => {
        if (completed) {
          return false;
        }
        completed = true;
        if (rewindTimer !== null) {
          clearTimeout(rewindTimer);
          rewindTimer = null;
        }
        isRewinding = false;
        activeRewindTargetUrl = null;
        activeRewindTargetNavIndex = null;
        activeRewindTargetStateFingerprint = null;
        activeRewindPendingPushes = 0;
        cancelPendingRewind = null;
        compensateRewindPush = null;
        window.removeEventListener('popstate', onRewindPopstate);
        return true;
      };
      const scheduleRewindTimeout = () => {
        if (rewindTimer !== null) {
          clearTimeout(rewindTimer);
          rewindTimer = null;
        }
        rewindTimerToken += 1;
        const token = rewindTimerToken;
        rewindTimer = setTimeout(() => {
          if (rewindTimerToken !== token) {
            return;
          }
          const pendingPushes = activeRewindPendingPushes;
          if (!finishRewind()) {
            return;
          }
          lateRewindActive = true;
          lateRewindTargetUrl = targetUrl;
          lateRewindTargetNavIndex = targetNavIndex;
          lateRewindTargetStateFingerprint = targetStateFingerprint;
          lateRewindPendingPushes = pendingPushes;
          lateRewindDeferredPushes = 0;
        }, REWIND_TIMEOUT_MS);
      };
      const onRewindPopstate = (event?: Event) => {
        if (activeRewindPendingPushes > 0) {
          activeRewindPendingPushes -= 1;
          return;
        }
        const matchedBeforeMutation = pendingRewindMatchToken !== 0;
        clearPendingRewindMatchMarker();
        const hasEventState = event !== undefined && 'state' in event;
        const eventState = hasEventState ? (event as PopStateEvent).state : undefined;
        if (
          !matchedBeforeMutation &&
          !matchesRewindDestination(targetUrl, targetNavIndex, targetStateFingerprint, hasEventState, eventState)
        ) {
          return;
        }
        if (!finishRewind()) {
          return;
        }
        restoreHistory();
      };
      cancelPendingRewind = () => {
        finishRewind();
      };
      compensateRewindPush = () => {
        if (completed) {
          return;
        }
        activeRewindPendingPushes += 1;
        scheduleRewindTimeout();
        try {
          history.go(-1);
        } catch {
          if (finishRewind()) {
            clearLateRewind();
            clearStartupMetadata();
            hasRestored = true;
            restoredEntryCount = 0;
          }
        }
      };
      isRewinding = true;
      activeRewindTargetUrl = targetUrl;
      activeRewindTargetNavIndex = targetNavIndex;
      activeRewindTargetStateFingerprint = targetStateFingerprint;
      activeRewindPendingPushes = 0;
      window.addEventListener('popstate', onRewindPopstate);
      scheduleRewindTimeout();
      try {
        history.go(-rewindOffset);
      } catch {
        if (finishRewind()) {
          clearLateRewind();
          clearStartupMetadata();
          hasRestored = true;
          restoredEntryCount = 0;
        }
      }
    };

    const restoreHistory = () => {
      if (!featureActive || isRestoring || isRewinding || lateRewindActive || hasRestored) {
        return;
      }
      const stored = readStored();
      if (stored.stack.length === 0) {
        clearPhysicalTracking();
        clearStartupMetadata();
        hasRestored = true;
        restoredEntryCount = 0;
        ensureCurrentTracked();
        return;
      }
      const rewind = consumePreRestoreRewind();
      if (rewind.ambiguous) {
        clearStartupMetadata();
        hasRestored = true;
        restoredEntryCount = 0;
        return;
      }
      const targetIndex =
        stored.index >= 0 && stored.index < stored.stack.length ? stored.index : stored.stack.length - 1;
      if (rewind.offset > 0) {
        syncStartupMetadataLength(stored.stack.length);
        if (!startupStates[targetIndex]?.hasState) {
          startupStates[targetIndex] = { hasState: true, state: cloneHistoryState(history.state) };
        }
        startRewindBeforeRestore(rewind.offset, rewind.targetUrl, rewind.targetNavIndex, rewind.targetStateFingerprint);
        return;
      }
      if (stored.index !== targetIndex) {
        writeStored(stored.stack, targetIndex);
      }
      const normalizedCurrent = normalize();
      if (stored.stack.length === 1 && normalizedCurrent === stored.stack[0]) {
        clearStartupMetadata();
        hasRestored = true;
        restoredEntryCount = 0;
        return;
      }
      if (!stored.stack[0]) {
        clearStartupMetadata();
        hasRestored = true;
        restoredEntryCount = 0;
        return;
      }
      if (
        restoredEntryCount === 0 &&
        startupStates.length === 0 &&
        logicalEntryIds.length === 0 &&
        hasIntactReloadStack(win, stored.stack, stored.index)
      ) {
        reusedReloadStack = true;
        hasRestored = true;
        finalizeRestoreNavigation(true, 0, stored.index, null, null);
        return;
      }
      syncStartupMetadataLength(stored.stack.length);
      const replaceState = originalReplaceState ?? history.replaceState;
      const pushState = originalPushState ?? history.pushState;
      let pendingOffset = 0;
      let shouldDispatchPopstate = false;
      const originState = history.state;
      const tailIdx = stored.stack.length - 1;
      const tailState = startupStates[tailIdx]?.hasState ? startupStates[tailIdx].state : originState;
      const targetState = startupStates[targetIndex]?.hasState ? startupStates[targetIndex].state : originState;
      const tailStateFingerprint = fingerprintRewindState(tailState);
      const targetStateFingerprint = fingerprintRewindState(targetState);
      isRestoring = true;
      try {
        rebuildHistoryEntries(stored.stack, normalizedCurrent, replaceState, pushState, originState);
        const offset = targetIndex - tailIdx;
        if (offset === 0) {
          replaceState.call(history, targetState, document.title, stored.stack[targetIndex]);
          shouldDispatchPopstate = true;
        } else {
          pendingOffset = offset;
        }
        clearStartupMetadata();
        hasRestored = true;
        restoredEntryCount = 0;
      } catch {
        return;
      } finally {
        isRestoring = false;
      }
      finalizeRestoreNavigation(
        shouldDispatchPopstate,
        pendingOffset,
        tailIdx,
        tailStateFingerprint,
        targetStateFingerprint,
      );
    };

    const scheduleRestore = () => {
      if (!featureActive || hasRestored || restoreScheduled || isRewinding || lateRewindActive) {
        return;
      }
      restoreScheduled = true;
      runWhenReady(() => {
        restoreScheduled = false;
        restoreHistory();
      });
    };

    const markPopstateReconciled = () => {
      clearPendingReconciledMarker();
      reconciledPopstateToken += 1;
      const token = reconciledPopstateToken;
      pendingReconciledToken = token;
      pendingReconciledTimer = setTimeout(() => {
        if (pendingReconciledToken === token) {
          pendingReconciledToken = 0;
          pendingReconciledTimer = null;
        }
      }, 0);
    };

    const markRewindDestinationMatched = () => {
      clearPendingRewindMatchMarker();
      rewindMatchToken += 1;
      const token = rewindMatchToken;
      pendingRewindMatchToken = token;
      pendingRewindMatchTimer = setTimeout(() => {
        if (pendingRewindMatchToken === token) {
          pendingRewindMatchToken = 0;
          pendingRewindMatchTimer = null;
        }
      }, 0);
    };

    // Fresh startup commits only URLs when authorized. Only saved history needs state for replay.
    const readStartupState = () => (pendingNativeFlag && !pendingHadSavedHistory ? undefined : history.state);

    const reconcileStartupPopstate = (
      normalized: string,
      hasEventState: boolean,
      eventState: unknown,
      currentState: unknown,
      isPendingStartup: boolean,
    ): void => {
      if (isPendingStartup && !pendingHadSavedHistory) {
        pendingTouched = true;
        pendingHistory = applyPopstateToStack(pendingHistory, normalized);
        return;
      }
      const acceptedPopState = cloneHistoryState(currentState);
      if (isPendingStartup) {
        pendingTouched = true;
      } else {
        restoredEntryCount = 0;
      }
      const targetHistory = isPendingStartup ? pendingHistory : readStored();
      const saveHistory = (next: StoredHistory) => {
        if (isPendingStartup) {
          pendingHistory = next;
        } else {
          writeStored(next.stack, next.index);
        }
      };
      if (trackPhysicalUntilRestore && !hasRestored) {
        if (!physicalOffsetAmbiguous) {
          const navIdx = physicalNavStartIndex !== null ? getNavigationEntryIndex(win) : null;
          let resolvedPhysical: number | null;
          if (navIdx !== null && physicalNavStartIndex !== null) {
            const candidate = navIdx - physicalNavStartIndex - physicalBaseOffset;
            resolvedPhysical = candidate >= 0 && candidate < physicalStack.length ? candidate : null;
          } else {
            resolvedPhysical = resolvePopstatePhysicalIndex(normalized, hasEventState, eventState, currentState);
          }
          if (resolvedPhysical !== null) {
            physicalIndex = resolvedPhysical;
            physicalStateFingerprints[physicalIndex] = fingerprintHistoryState(acceptedPopState);
            if (physicalBaseOffset === 0 && physicalIndex === 0) {
              physicalOriginStateFingerprint = fingerprintRewindState(acceptedPopState);
            }
            syncStartupMetadataLength(targetHistory.stack.length);
            const resolvedEntryId = physicalEntryIds[physicalIndex];
            const logicalIdx = resolvedEntryId !== undefined ? logicalEntryIds.indexOf(resolvedEntryId) : -1;
            if (
              logicalIdx >= 0 &&
              logicalIdx < targetHistory.stack.length &&
              targetHistory.stack[logicalIdx] === normalized
            ) {
              startupStates[logicalIdx] = { hasState: true, state: acceptedPopState };
              saveHistory({ stack: targetHistory.stack, index: logicalIdx });
              return;
            }
          }
          physicalOffsetAmbiguous = true;
        }
      }
      const updated = applyPopstateWithMeta(targetHistory, normalized, acceptedPopState);
      saveHistory(updated);
    };

    const reconcileRewindBeforeWrappedNavigation = (replace: boolean): boolean => {
      const rewindStepsRemaining = isRewinding
        ? activeRewindPendingPushes
        : lateRewindPendingPushes + lateRewindDeferredPushes;
      if (rewindStepsRemaining > 0) {
        return false;
      }
      const rewindTargetUrl = isRewinding ? activeRewindTargetUrl : lateRewindTargetUrl;
      const rewindTargetNavIndex = isRewinding ? activeRewindTargetNavIndex : lateRewindTargetNavIndex;
      const rewindTargetStateFingerprint = isRewinding
        ? activeRewindTargetStateFingerprint
        : lateRewindTargetStateFingerprint;
      const destinationMatches =
        pendingRewindMatchToken !== 0 ||
        matchesRewindDestination(
          rewindTargetUrl,
          rewindTargetNavIndex,
          rewindTargetStateFingerprint,
          true,
          history.state,
        );
      if (replace) {
        if (pendingRewindMatchToken === 0 && destinationMatches) {
          markRewindDestinationMatched();
        }
        return false;
      }
      // Defer cancellation until nativePushState.call succeeds so a throwing push leaves restoration active.
      return destinationMatches;
    };

    const hasPendingRestoreAlreadyLanded = (
      stored: StoredHistory,
      preUrl: string | null,
      landedIndex: number,
    ): boolean => {
      if (pendingRestoreNavIndex !== null) {
        const navIdx = getNavigationEntryIndex(win);
        if (navIdx !== null) {
          return navIdx !== pendingRestoreNavIndex;
        }
      }
      const expectedPhysicalUrl = stored.stack[pendingRestorePhysicalIndex ?? -1];
      if (preUrl && expectedPhysicalUrl && preUrl !== expectedPhysicalUrl) {
        return true;
      }
      const expectedLandedUrl =
        landedIndex >= 0 && landedIndex < stored.stack.length ? stored.stack[landedIndex] : undefined;
      if (!expectedPhysicalUrl || !expectedLandedUrl || expectedPhysicalUrl !== expectedLandedUrl) {
        return false;
      }
      const curFp = fingerprintRewindState(history.state);
      if (pendingRestorePhysicalStateFingerprint !== pendingRestoreLandedStateFingerprint && curFp !== null) {
        return curFp === pendingRestoreLandedStateFingerprint;
      }
      return !pendingRestoreSyncTurn;
    };

    const reconcilePendingRestoreBeforeWrappedNavigation = (): boolean => {
      const stored = readStored();
      const preUrl = normalize();
      const landedIndex = (pendingRestorePhysicalIndex ?? 0) + pendingRestoreOffset;
      if (!hasPendingRestoreAlreadyLanded(stored, preUrl, landedIndex)) {
        return true;
      }
      clearPendingRestore();
      if (preUrl) {
        if (landedIndex >= 0 && landedIndex < stored.stack.length && stored.stack[landedIndex] === preUrl) {
          if (stored.index !== landedIndex) {
            writeStored(stored.stack, landedIndex);
          }
        } else {
          const updated = applyPopstateToStack(stored, preUrl);
          writeStored(updated.stack, updated.index);
        }
      }
      markPopstateReconciled();
      return false;
    };

    const hasPhysicalStartupTraversed = (preUrl: string, preState: unknown): boolean => {
      const navIdx = physicalNavStartIndex !== null ? getNavigationEntryIndex(win) : null;
      if (navIdx !== null && physicalNavStartIndex !== null) {
        return navIdx !== physicalNavStartIndex + physicalBaseOffset + physicalIndex;
      }
      if (physicalStack.length === 0) {
        return false;
      }
      if (preUrl !== physicalStack[physicalIndex]) {
        return true;
      }
      const preFingerprint = fingerprintHistoryState(preState);
      const hasOtherSameUrl = physicalStack.some((u, i) => i !== physicalIndex && u === preUrl);
      return hasOtherSameUrl && preFingerprint !== physicalStateFingerprints[physicalIndex];
    };

    const reconcileStartupBeforeWrappedNavigation = (preUrl: string): void => {
      if (hasRestored) {
        const stored = readStored();
        const currentTracked = stored.index >= 0 ? stored.stack[stored.index] : undefined;
        if (currentTracked === preUrl) {
          const cursor = validatedCursorChange(stored.stack, stored.index, preUrl);
          if (cursor !== null) {
            writeStored(stored.stack, cursor);
            markPopstateReconciled();
          }
        } else if (currentTracked) {
          restoredEntryCount = 0;
          const updated = applyPopstateToStack(stored, preUrl);
          writeStored(updated.stack, updated.index);
          markPopstateReconciled();
        }
        return;
      }
      const preState = readStartupState();
      const isPendingStartup = !featureActive && pendingNativeFlag;
      if (trackPhysicalUntilRestore) {
        if (hasPhysicalStartupTraversed(preUrl, preState)) {
          reconcileStartupPopstate(preUrl, true, preState, preState, isPendingStartup);
          markPopstateReconciled();
        }
        return;
      }
      const targetHistory = isPendingStartup ? pendingHistory : readStored();
      const currentTracked = targetHistory.index >= 0 ? targetHistory.stack[targetHistory.index] : undefined;
      if (currentTracked && preUrl !== currentTracked) {
        reconcileStartupPopstate(preUrl, true, preState, preState, isPendingStartup);
        markPopstateReconciled();
      }
    };

    const reconcileBeforeWrappedNavigation = (
      replace: boolean,
    ): { cancelRewind: boolean; alignPendingRestore: boolean } => {
      if (isRestoring || (!featureActive && !pendingNativeFlag)) {
        return { cancelRewind: false, alignPendingRestore: false };
      }
      if (isRewinding || lateRewindActive) {
        return { cancelRewind: reconcileRewindBeforeWrappedNavigation(replace), alignPendingRestore: false };
      }
      if (pendingRestorePhysicalIndex !== null) {
        return { cancelRewind: false, alignPendingRestore: reconcilePendingRestoreBeforeWrappedNavigation() };
      }
      if (pendingReconciledToken !== 0) {
        return { cancelRewind: false, alignPendingRestore: false };
      }
      const preUrl = normalize();
      if (preUrl) {
        reconcileStartupBeforeWrappedNavigation(preUrl);
      }
      return { cancelRewind: false, alignPendingRestore: false };
    };

    const popstateHandler = (event?: Event) => {
      if (isRestoring || isRewinding || (!featureActive && !pendingNativeFlag)) {
        return;
      }
      if (pendingRestorePhysicalIndex !== null) {
        const landedIndex = pendingRestorePhysicalIndex + pendingRestoreOffset;
        const wasMutated = pendingRestoreMutated;
        clearPendingRestore();
        if (!wasMutated) {
          return;
        }
        const normalized = normalize();
        if (!normalized) {
          return;
        }
        restoredEntryCount = 0;
        const stored = readStored();
        if (landedIndex >= 0 && landedIndex < stored.stack.length && stored.stack[landedIndex] === normalized) {
          writeStored(stored.stack, landedIndex);
        } else {
          const updated = applyPopstateToStack(stored, normalized);
          writeStored(updated.stack, updated.index);
        }
        return;
      }
      if (lateRewindActive) {
        if (lateRewindPendingPushes > 0) {
          lateRewindPendingPushes -= 1;
          return;
        }
        if (lateRewindDeferredPushes > 0) {
          const navIdx = lateRewindTargetNavIndex !== null ? getNavigationEntryIndex(win) : null;
          if (navIdx !== null && navIdx === lateRewindTargetNavIndex) {
            clearLateRewind();
            restoreHistory();
            return;
          }
          const remainingOffset = lateRewindDeferredPushes;
          const targetUrl = lateRewindTargetUrl;
          const targetNavIndex = lateRewindTargetNavIndex;
          const targetStateFingerprint = lateRewindTargetStateFingerprint;
          clearLateRewind();
          startRewindBeforeRestore(remainingOffset, targetUrl, targetNavIndex, targetStateFingerprint);
          return;
        }
        const matchedBeforeMutation = pendingRewindMatchToken !== 0;
        clearPendingRewindMatchMarker();
        const hasEventState = event !== undefined && 'state' in event;
        const eventState = hasEventState ? (event as PopStateEvent).state : undefined;
        if (
          matchedBeforeMutation ||
          matchesRewindDestination(
            lateRewindTargetUrl,
            lateRewindTargetNavIndex,
            lateRewindTargetStateFingerprint,
            hasEventState,
            eventState,
          )
        ) {
          clearLateRewind();
          restoreHistory();
          return;
        }
        clearLateRewind();
        clearStartupMetadata();
        hasRestored = true;
        restoredEntryCount = 0;
      }
      if (pendingReconciledToken !== 0) {
        clearPendingReconciledMarker();
        return;
      }
      const normalized = normalize();
      if (!normalized) {
        return;
      }
      const hasEventState = event !== undefined && 'state' in event;
      const eventState = hasEventState ? (event as PopStateEvent).state : undefined;
      const isPendingStartup = !featureActive && pendingNativeFlag;
      const shouldTrackStartupPopstate = isPendingStartup || !hasRestored;
      if (shouldTrackStartupPopstate) {
        reconcileStartupPopstate(normalized, hasEventState, eventState, readStartupState(), isPendingStartup);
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

      const commitPendingRestoreMutation = (url: string | URL | null | undefined, replace: boolean) => {
        const stored = readStored();
        const alignedIdx = Math.min(pendingRestorePhysicalIndex ?? 0, Math.max(0, stored.stack.length - 1));
        if (stored.stack.length > 0 && stored.index !== alignedIdx) {
          writeStored(stored.stack, alignedIdx);
        }
        record(url, replace);
        if (!replace) {
          pendingRestorePhysicalIndex = (pendingRestorePhysicalIndex ?? 0) + 1;
        }
        pendingRestorePhysicalStateFingerprint = fingerprintRewindState(history.state);
        if (pendingRestoreNavIndex !== null) {
          pendingRestoreNavIndex = getNavigationEntryIndex(win);
        }
        pendingRestoreMutated = true;
      };

      const commitPostPushRewind = (url: string | URL | null | undefined, cancelRewind: boolean) => {
        if (cancelRewind) {
          // A pushState at the rewind destination advances past physical index 0; abort replay to avoid duplicating entries.
          clearPendingRewind();
          clearStartupMetadata();
          hasRestored = true;
          restoredEntryCount = 0;
          record(url, false);
          return;
        }
        record(url, false);
        if (isRewinding) {
          compensateRewindPush?.();
        } else if (lateRewindActive) {
          lateRewindDeferredPushes += 1;
        }
      };

      const pushWrapper: typeof history.pushState = function pushStatePatched(
        state: any,
        title: string,
        url?: string | URL | null,
      ) {
        const preNav =
          generation === patchGeneration
            ? reconcileBeforeWrappedNavigation(false)
            : { cancelRewind: false, alignPendingRestore: false };
        const result = nativePushState.call(history, state, title, url as any);
        if (generation !== patchGeneration) {
          return result;
        }
        if (preNav.alignPendingRestore && pendingRestorePhysicalIndex !== null) {
          commitPendingRestoreMutation(url, false);
        } else {
          commitPostPushRewind(url, preNav.cancelRewind);
        }
        return result;
      };

      const replaceWrapper: typeof history.replaceState = function replaceStatePatched(
        state: any,
        title: string,
        url?: string | URL | null,
      ) {
        const preNav =
          generation === patchGeneration
            ? reconcileBeforeWrappedNavigation(true)
            : { cancelRewind: false, alignPendingRestore: false };
        const result = nativeReplaceState.call(history, state, title, url as any);
        if (generation !== patchGeneration) {
          return result;
        }
        if (preNav.alignPendingRestore && pendingRestorePhysicalIndex !== null) {
          commitPendingRestoreMutation(url, true);
        } else {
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
      clearPendingRestore();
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
        clearPhysicalTracking();
        clearPendingRewind();
        clearStartupMetadata();
        clearPendingReconciledMarker();
        clearPendingRewindMatchMarker();
        hasRestored = false;
        reusedReloadStack = false;
        restoredEntryCount = 0;
        clearPendingRestore();
        unpatchHistory();
        clearStored();
      }
    };

    const discardPendingCapture = () => {
      resetPendingState();
      clearPhysicalTracking();
      clearPendingRewind();
      clearStartupMetadata();
      clearPendingReconciledMarker();
      clearPendingRewindMatchMarker();
      if (!featureActive) {
        unpatchHistory();
      }
    };

    const applyKeepUrlPathFlag = (nextEnabled: boolean) => {
      const wasPending = pendingNativeFlag;
      const hadSaved = pendingHadSavedHistory;
      const touched = pendingTouched;
      const bufferedHistory = pendingHistory;
      resetPendingState();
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
          if (!hadSaved) {
            clearPhysicalTracking();
            clearStartupMetadata();
            if (bufferedHistory.stack.length > 0) {
              writeStored(bufferedHistory.stack, bufferedHistory.index);
              hasRestored = true;
            }
          } else if (touched && bufferedHistory.stack.length > 0) {
            writeStored(bufferedHistory.stack, bufferedHistory.index);
          }
        }
        win.__capgoKeepUrlPathAfterReload = true;
        setFeatureActive(true);
        return;
      }
      delete win.__capgoKeepUrlPathAfterReload;
      clearPhysicalTracking();
      clearPendingRewind();
      clearStartupMetadata();
      setFeatureActive(false);
      if (wasPending) {
        clearStartupMetadata();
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
      const existing = readStored();
      const initial = normalize();
      if (existing.stack.length > 0) {
        pendingHadSavedHistory = true;
        pendingHistory = clampHistoryIndex(existing);
      } else {
        pendingHadSavedHistory = false;
        pendingHistory = initial ? { stack: [initial], index: 0 } : { stack: [], index: -1 };
      }
      pendingTouched = false;
      if (existing.stack.length > 0) {
        initStartupMetadata(pendingHistory.stack.length, pendingHistory.index, history.state);
        trackPhysicalUntilRestore = true;
        physicalNavStartIndex = getNavigationEntryIndex(win);
        physicalOriginUrl = initial || null;
        physicalOriginStateFingerprint = fingerprintRewindState(history.state);
        physicalStack = [initial ?? ''];
        physicalStateFingerprints = [fingerprintHistoryState(history.state)];
        physicalEntryIds = [logicalEntryIds[pendingHistory.index] ?? 0];
        physicalIndex = 0;
        physicalBaseOffset = 0;
        physicalOffsetAmbiguous = false;
      }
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
