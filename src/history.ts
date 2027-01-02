/*
 * Maintains navigation history across Capgo-controlled reloads when keepUrlPathAfterReload is enabled.
 */

const KEEP_FLAG_KEY = '__capgo_keep_url_path_after_reload';
const STALE_CURSOR_KEY = '__capgo_history_stale_cursor__';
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

function cloneHistoryState(state: unknown): unknown {
  if (state === null || typeof state !== 'object') {
    return state;
  }
  try {
    return typeof structuredClone === 'function' ? structuredClone(state) : JSON.parse(JSON.stringify(state));
  } catch {
    return state;
  }
}

function isCleanRelativeUrl(url: string): boolean {
  const len = url.length;
  if (len === 0 || url.charCodeAt(0) !== 47) {
    return false;
  }
  if (len > 1 && url.charCodeAt(1) === 47) {
    return false;
  }
  let part = 0; // 0 = path, 1 = query, 2 = hash
  for (let i = 1; i < len; i += 1) {
    const c = url.charCodeAt(i);
    if (c === 63) {
      if (part === 0) {
        if (i + 1 === len || url.charCodeAt(i + 1) === 35) {
          return false;
        }
        part = 1;
        continue;
      }
      return false;
    }
    if (c === 35) {
      if (part < 2) {
        if (i + 1 === len) {
          return false;
        }
        part = 2;
        continue;
      }
      return false;
    }
    if (part === 0) {
      if (c === 46 && url.charCodeAt(i - 1) === 47) {
        const n1 = i + 1 < len ? url.charCodeAt(i + 1) : -1;
        if (n1 === -1 || n1 === 47 || n1 === 63 || n1 === 35) {
          return false;
        }
        if (n1 === 46) {
          const n2 = i + 2 < len ? url.charCodeAt(i + 2) : -1;
          if (n2 === -1 || n2 === 47 || n2 === 63 || n2 === 35) {
            return false;
          }
        }
      } else if (c === 37) {
        // Defer percent-encoded path segments (e.g. %2e dot-segments) to URL parsing.
        return false;
      }
    }
    const isSafe =
      (c >= 97 && c <= 122) || // a-z
      (c >= 65 && c <= 90) || // A-Z
      (c >= 48 && c <= 57) || // 0-9
      c === 47 || // /
      c === 45 || // -
      c === 46 || // .
      c === 95 || // _
      c === 126 || // ~
      c === 58 || // :
      c === 64 || // @
      c === 33 || // !
      c === 36 || // $
      c === 38 || // &
      c === 40 || // (
      c === 41 || // )
      c === 42 || // *
      c === 43 || // +
      c === 44 || // ,
      c === 59 || // ;
      c === 61 || // =
      c === 37; // %
    if (!isSafe) {
      return false;
    }
  }
  return true;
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
    type ReplaceJsonCache = {
      stack: string[];
      index: number;
      prefix: string;
      suffix: string;
    };
    type PushJsonCache = {
      stack: string[];
      itemsJson: string;
      itemLengths: number[];
      trims: number;
    };

    const UNCOMPUTED_FINGERPRINT = Symbol('uncomputedFingerprint');
    let cachedStored: StoredHistory | null = null;
    let cachedRaw: string | null | undefined = undefined;
    let replaceJsonCache: ReplaceJsonCache | null = null;
    let pushJsonCache: PushJsonCache | null = null;
    let lastLocationHref: string | null = null;
    let lastLocationOrigin: string | null = null;
    let lastLocationNormalized: string | null = null;

    const invalidateStoredCache = (): void => {
      cachedStored = null;
      cachedRaw = undefined;
      replaceJsonCache = null;
      pushJsonCache = null;
    };

    // A native reload may land at /, so remember the accepted route independently
    // of the unreadable stack. Only trust a duplicate's index after matching every entry.
    type CursorRepair = { url: string; index: number | null; replace?: boolean };
    // A second document may be able to write before it can read the previous
    // document's repairs. Give each document its own ordered batch until commit.
    let inheritedRepairs: CursorRepair[] | undefined;
    let cursorRepairs: CursorRepair[] = [];
    let repairSlot: number | undefined;
    let committedThrough = -1;
    const repairKey = (slot: number) => STALE_CURSOR_KEY + slot;
    const repairSlots = () => {
      const storage = window.sessionStorage;
      const slots: number[] = [];
      for (let i = 0; i < storage.length; i++) {
        const key = storage.key(i);
        if (key?.startsWith(STALE_CURSOR_KEY)) {
          const slot = Number(key.slice(STALE_CURSOR_KEY.length));
          if (Number.isSafeInteger(slot) && slot >= 0 && key === repairKey(slot)) {
            slots.push(slot);
          }
        }
      }
      return slots.sort((a, b) => a - b);
    };
    let replayRepairs = false;
    const appendRepair = (repairs: CursorRepair[], { url, index, replace }: CursorRepair) => {
      const last = repairs[repairs.length - 1];
      if (replace && last?.replace !== undefined) {
        // Replacing a failed push changes its destination, not its effect on Back.
        last.url = url;
      } else {
        repairs.push({ url, index, replace });
        if (repairs.length > MAX_STACK_ENTRIES) {
          repairs.shift();
        }
      }
    };

    const persistRepairs = (repairs: CursorRepair[]) => {
      cursorRepairs = repairs;
      replayRepairs = false;
      try {
        if (repairSlot === undefined) {
          const slots = repairSlots();
          repairSlot = slots.length ? slots[slots.length - 1] + 1 : 0;
        }
        window.sessionStorage.setItem(repairKey(repairSlot), JSON.stringify(cursorRepairs));
      } catch {
        // Storage may reject writes as well as reads.
      }
    };

    const markCursorStale = (url: string, replace?: boolean, previous?: StoredHistory | null) => {
      const current = previous ? getNavigationEntryIndex(win) : null;
      const index =
        previous && current !== null && matchesNavigationStack(win, previous.stack, current) ? current : null;
      appendRepair(cursorRepairs, { url, index, replace });
      persistRepairs(cursorRepairs);
    };

    const parseRepairs = (raw: string | null): CursorRepair[] => {
      if (raw) {
        try {
          const markers = JSON.parse(raw);
          if (
            Array.isArray(markers) &&
            markers.length <= MAX_STACK_ENTRIES &&
            markers.every(
              (marker) =>
                typeof marker?.url === 'string' &&
                /^\/(?![/\\])/.test(marker.url) &&
                (marker.index === null || Number.isInteger(marker.index)) &&
                (marker.replace === undefined || typeof marker.replace === 'boolean'),
            )
          ) {
            return markers;
          }
        } catch {
          // A malformed marker must not prevent restoring a valid stack.
        }
      }
      return [];
    };

    const parseStored = (raw: string | null): StoredHistory => {
      let next: StoredHistory = { stack: [], index: -1 };
      committedThrough = -1;
      if (raw) {
        try {
          const parsed = JSON.parse(raw) as StoredHistory & { committedThrough?: number };
          if (parsed && Array.isArray(parsed.stack) && typeof parsed.index === 'number') {
            if (typeof parsed.committedThrough === 'number' && Number.isSafeInteger(parsed.committedThrough)) {
              committedThrough = parsed.committedThrough;
            }
            // Externally written fractional indices (e.g. 1.5) are floored so every consumer sees an integer slot.
            next = Number.isInteger(parsed.index) ? parsed : { stack: parsed.stack, index: Math.floor(parsed.index) };
          }
        } catch {
          // Malformed JSON falls back to empty stack.
        }
      }
      return next;
    };

    const readInheritedRepairs = (): CursorRepair[] => {
      let prior: CursorRepair[] = [];
      const slots = repairSlots();
      for (const slot of slots) {
        if (slot <= committedThrough || slot === repairSlot) continue;
        const batch = window.sessionStorage.getItem(repairKey(slot));
        prior = prior.concat(parseRepairs(batch)).slice(-MAX_STACK_ENTRIES);
      }
      repairSlot ??= Math.max(committedThrough, slots[slots.length - 1] ?? -1) + 1;
      return prior;
    };

    const applyRepair = (stored: StoredHistory, { url, index, replace }: CursorRepair): StoredHistory => {
      if (replace !== undefined) {
        return applyNavigationToStack(stored, url, replace);
      }
      return index !== null && stored.stack[index] === url
        ? { stack: stored.stack, index }
        : applyPopstateToStack(stored, url);
    };

    // null means the read failed. Only a successful read can establish an empty stack.
    const readStored = (): StoredHistory | null => {
      let raw: string | null;
      try {
        raw = window.sessionStorage.getItem(HISTORY_STORAGE_KEY) ?? null;
      } catch {
        invalidateStoredCache();
        return null;
      }
      if (cachedStored !== null && raw === cachedRaw) {
        return cachedStored;
      }
      invalidateStoredCache();
      let next = parseStored(raw);
      if (!inheritedRepairs) {
        try {
          inheritedRepairs = readInheritedRepairs();
          replayRepairs ||= inheritedRepairs.length > 0;
        } catch {
          return null;
        }
      }
      if (replayRepairs) {
        for (const repair of [...inheritedRepairs, ...cursorRepairs]) {
          next = applyRepair(next, repair);
        }
      }
      cachedRaw = raw;
      cachedStored = next;
      return next;
    };

    const serializeStored = (stack: string[], index: number, replacedIndex?: number): string => {
      if (
        replacedIndex !== undefined &&
        replacedIndex === index &&
        // Externally written indices like 0.5 must use full serialization so stored JSON stays valid.
        Number.isInteger(index) &&
        index >= 0 &&
        index < stack.length
      ) {
        if (replaceJsonCache && replaceJsonCache.stack === stack && replaceJsonCache.index === index) {
          return `${replaceJsonCache.prefix}${JSON.stringify(stack[index])}${replaceJsonCache.suffix}`;
        }
        const before = index > 0 ? `${JSON.stringify(stack.slice(0, index)).slice(1, -1)},` : '';
        const after = index < stack.length - 1 ? `,${JSON.stringify(stack.slice(index + 1)).slice(1, -1)}` : '';
        const prefix = `{"stack":[${before}`;
        const suffix = `${after}],"index":${index}}`;
        replaceJsonCache = { stack, index, prefix, suffix };
        return `${prefix}${JSON.stringify(stack[index])}${suffix}`;
      }
      replaceJsonCache = null;
      return JSON.stringify({ stack, index });
    };

    const clearRepairs = (slots: number[]) => {
      inheritedRepairs = [];
      cursorRepairs = [];
      replayRepairs = false;
      repairSlot = committedThrough + 1;
      for (const slot of slots) {
        try {
          // Keep the boundary discoverable until the plain stack write succeeds.
          // An empty batch cannot replay if its final removal is rejected.
          if (slot === committedThrough) {
            window.sessionStorage.setItem(repairKey(slot), '[]');
          } else {
            window.sessionStorage.removeItem(repairKey(slot));
          }
        } catch {
          // Leave the highest slot present so an unreadable startup allocates
          // beyond the committed boundary even if some lower slots were removed.
          return false;
        }
      }
      return true;
    };

    const writeStoredPayload = (stack: string[], index: number, payload: string): void => {
      try {
        // Commit the batch boundary atomically with the stack. A read-only batch
        // left behind by cleanup must never be applied to this stack a second time.
        const needsCleanup = committedThrough >= 0 || cursorRepairs.length || inheritedRepairs?.length;
        const slots = needsCleanup ? repairSlots() : [];
        const through = slots[slots.length - 1] ?? -1;
        const committed = through >= 0 ? `${payload.slice(0, -1)},"committedThrough":${through}}` : payload;
        window.sessionStorage.setItem(HISTORY_STORAGE_KEY, committed);
        committedThrough = through;
        cachedStored = { stack, index };
        cachedRaw = committed;
        if (needsCleanup && clearRepairs(slots) && through >= 0) {
          window.sessionStorage.setItem(HISTORY_STORAGE_KEY, payload);
          committedThrough = -1;
          repairSlot = 0;
          cachedRaw = payload;
          window.sessionStorage.removeItem(repairKey(through));
        }
      } catch {
        // Storage might be unavailable; fail silently and drop cache so future reads stay accurate.
        invalidateStoredCache();
      }
    };

    const writeStored = (stack: string[], index: number, replacedIndex?: number): void => {
      pushJsonCache = null;
      let payload: string;
      try {
        payload = serializeStored(stack, index, replacedIndex);
      } catch {
        // Persistence is best-effort (as on main): an unserializable stack must never throw out of navigation.
        invalidateStoredCache();
        return;
      }
      writeStoredPayload(stack, index, payload);
    };

    const clearStored = (): void => {
      invalidateStoredCache();
      try {
        window.sessionStorage.removeItem(HISTORY_STORAGE_KEY);
        committedThrough = -1;
        clearRepairs(repairSlots());
      } catch {
        // ignore
      }
    };

    const currentRelativeUrl = (): string | null => {
      try {
        const loc = window.location;
        if (
          typeof loc.pathname === 'string' &&
          typeof loc.search === 'string' &&
          typeof loc.hash === 'string' &&
          loc.pathname.length > 0 &&
          loc.pathname.charCodeAt(0) === 47 &&
          loc.search !== '?' &&
          loc.hash !== '#'
        ) {
          return `${loc.pathname}${loc.search}${loc.hash}`;
        }
        const href = loc.href;
        if (typeof href === 'string') {
          if (href === lastLocationHref && lastLocationNormalized !== null) {
            return lastLocationNormalized;
          }
          if (
            lastLocationOrigin !== null &&
            href.length > lastLocationOrigin.length &&
            href.startsWith(lastLocationOrigin)
          ) {
            const rest = href.slice(lastLocationOrigin.length);
            if (isCleanRelativeUrl(rest)) {
              lastLocationHref = href;
              lastLocationNormalized = rest;
              return rest;
            }
          }
        }
        const parsed = new URL(href, href);
        const normalized = `${parsed.pathname}${parsed.search}${parsed.hash}`;
        lastLocationHref = href;
        lastLocationNormalized = normalized;
        lastLocationOrigin =
          parsed.origin && parsed.origin !== 'null' && href.startsWith(parsed.origin) ? parsed.origin : null;
        return normalized;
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
    let pendingHadSavedHistory: boolean | null = false;
    let pendingTouched = false;
    let pendingRepairs: CursorRepair[] = [];
    let pendingHistory: StoredHistory = { stack: [], index: -1 };
    let trackPhysicalUntilRestore = false;
    let physicalNavStartIndex: number | null = null;
    let physicalOriginUrl: string | null = null;
    let physicalOriginState: unknown = undefined;
    let physicalOriginStateFingerprint: string | null | typeof UNCOMPUTED_FINGERPRINT = UNCOMPUTED_FINGERPRINT;
    let physicalStack: string[] = [];
    let physicalStates: unknown[] = [];
    let physicalStateFingerprints: (string | null | typeof UNCOMPUTED_FINGERPRINT)[] = [];
    let physicalEntryIds: number[] = [];
    let physicalIndex = 0;
    let physicalBaseOffset = 0;
    let physicalOffsetAmbiguous = false;
    let nextEntryId = 0;
    let logicalEntryIds: number[] = [];
    let startupStates: StartupStateSnapshot[] = [];
    let isRewinding = false;
    // Navigations accepted during a rewind while storage was unreadable. They are folded into the
    // saved stack once restoreHistory() can read it, as a successful record() would have done.
    let unreadableRewindNavigations: { url: string; replace: boolean; state: unknown }[] = [];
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
    let ignoreNextRestorePopstate = false;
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
      pendingRepairs = [];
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
      physicalOriginState = undefined;
      physicalOriginStateFingerprint = UNCOMPUTED_FINGERPRINT;
      physicalStack = [];
      physicalStates = [];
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
      physicalStates = physicalStates.slice(excess);
      physicalStateFingerprints = physicalStateFingerprints.slice(excess);
      physicalEntryIds = physicalEntryIds.slice(excess);
      physicalBaseOffset += excess;
      physicalIndex = Math.max(0, physicalIndex - excess);
    };

    const getPhysicalStateFingerprint = (idx: number): string | null => {
      const cached = physicalStateFingerprints[idx];
      if (cached !== UNCOMPUTED_FINGERPRINT) {
        return cached;
      }
      const computed = fingerprintHistoryState(physicalStates[idx]);
      physicalStateFingerprints[idx] = computed;
      return computed;
    };

    const getPhysicalOriginStateFingerprint = (): string | null => {
      if (physicalOriginStateFingerprint !== UNCOMPUTED_FINGERPRINT) {
        return physicalOriginStateFingerprint;
      }
      const computed = fingerprintRewindState(physicalOriginState);
      physicalOriginStateFingerprint = computed;
      return computed;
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
          const stateMatches = matches.filter((i) => getPhysicalStateFingerprint(i) === identityFingerprint);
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
      if (mode === 'push') {
        physicalStack = physicalStack.slice(0, physicalIndex + 1);
        physicalStates = physicalStates.slice(0, physicalIndex + 1);
        physicalStateFingerprints = physicalStateFingerprints.slice(0, physicalIndex + 1);
        physicalEntryIds = physicalEntryIds.slice(0, physicalIndex + 1);
        physicalStack.push(url);
        physicalStates.push(state);
        physicalStateFingerprints.push(UNCOMPUTED_FINGERPRINT);
        physicalEntryIds.push(entryId ?? 0);
        physicalIndex = physicalStack.length - 1;
        trimPhysicalTracking();
        return;
      }
      if (physicalBaseOffset === 0 && physicalIndex === 0) {
        physicalOriginUrl = url;
        physicalOriginState = state;
        physicalOriginStateFingerprint = UNCOMPUTED_FINGERPRINT;
      }
      if (physicalStack.length === 0) {
        physicalStack = [url];
        physicalStates = [state];
        physicalStateFingerprints = [UNCOMPUTED_FINGERPRINT];
        physicalEntryIds = [entryId ?? 0];
        physicalIndex = 0;
      } else {
        physicalStack[physicalIndex] = url;
        physicalStates[physicalIndex] = state;
        physicalStateFingerprints[physicalIndex] = UNCOMPUTED_FINGERPRINT;
      }
    };

    const clearPendingRewind = (keepNavigations = false) => {
      cancelPendingRewind?.();
      cancelPendingRewind = null;
      compensateRewindPush = null;
      isRewinding = false;
      activeRewindTargetUrl = null;
      activeRewindTargetNavIndex = null;
      activeRewindTargetStateFingerprint = null;
      activeRewindPendingPushes = 0;
      if (!keepNavigations) {
        unreadableRewindNavigations = [];
      }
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
        if (currentRelativeUrl() !== targetUrl) {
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
      const current = currentRelativeUrl();
      if (!current) {
        return;
      }
      if (stored && replayRepairs && stored.stack.length > 0) {
        writeStored(stored.stack, stored.index);
      } else if (stored?.stack.length === 0) {
        writeStored([current], 0);
      }
    };

    // A startup navigation that could not be recorded makes the saved cursor stale. Keep the
    // saved data untouched, but never replay it over the live route once storage recovers.
    const abandonPendingRestore = () => {
      if (isRewinding || lateRewindActive) {
        // A queued traversal is still running; its completion path owns the restore state.
        return;
      }
      clearPhysicalTracking();
      clearStartupMetadata();
      hasRestored = true;
      restoredEntryCount = 0;
    };

    // Apply navigations buffered while reads failed, in order, on the first successful read.
    const drainUnreadableNavigations = (stored: StoredHistory): StoredHistory => {
      if (unreadableRewindNavigations.length === 0) {
        return stored;
      }
      let next = stored;
      for (const nav of unreadableRewindNavigations) {
        next = applyNavigationWithMeta(next, nav.url, nav.replace, nav.state).history;
      }
      unreadableRewindNavigations = [];
      return next;
    };

    // The first readable navigation must see all accepted operations before preflight
    // moves the cursor or a write clears them. Once restoration ends, the URL log
    // includes both rewind operations and any subsequent navigations. Replaying
    // the stateful rewind buffer as well would apply its operations twice.
    const readForNavigation = () => {
      if (!replayRepairs && cursorRepairs.length) {
        replayRepairs = true;
        invalidateStoredCache();
      }
      const stored = readStored();
      if (stored && unreadableRewindNavigations.length > 0) {
        unreadableRewindNavigations = [];
      }
      return stored;
    };

    const record = (replace: boolean) => {
      if (isRestoring || (!featureActive && !pendingNativeFlag)) {
        return;
      }
      const normalized = currentRelativeUrl();
      if (!normalized) {
        return;
      }
      if (!featureActive && pendingNativeFlag) {
        pendingTouched = true;
        if (!pendingHadSavedHistory) {
          if (pendingHadSavedHistory === null) {
            appendRepair(pendingRepairs, { url: normalized, replace, index: null });
          }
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
        const stored = readStored();
        if (!stored) {
          markCursorStale(normalized, replace);
          if (isRewinding || lateRewindActive) {
            unreadableRewindNavigations.push({ url: normalized, replace, state: acceptedState });
            return;
          }
          abandonPendingRestore();
          return;
        }
        // Keep accepted navigations in order: older buffered ones before this newer one.
        const result = applyNavigationWithMeta(drainUnreadableNavigations(stored), normalized, replace, acceptedState);
        writeStored(result.history.stack, result.history.index);
        if (trackPhysicalUntilRestore) {
          updatePhysical(normalized, replace ? 'replace' : 'push', acceptedState, result.entryId);
        }
        return;
      }
      const stored = readForNavigation();
      if (!stored) {
        markCursorStale(normalized, replace);
        return;
      }
      if (replace && stored.stack.length > 0 && stored.stack.length <= MAX_STACK_ENTRIES) {
        const idx = stored.index >= 0 && stored.index < stored.stack.length ? stored.index : stored.stack.length - 1;
        if (stored.stack[idx] === normalized && stored.index === idx) {
          return;
        }
        stored.stack[idx] = normalized;
        stored.index = idx;
        writeStored(stored.stack, idx, idx);
        return;
      }
      if (
        !replace &&
        stored.stack.length <= MAX_STACK_ENTRIES &&
        (stored.stack.length === 0 || stored.index >= stored.stack.length - 1)
      ) {
        try {
          if (pushJsonCache === null || pushJsonCache.stack !== stored.stack) {
            if (stored.stack.length === 0) {
              pushJsonCache = { stack: stored.stack, itemsJson: '', itemLengths: [], trims: 0 };
            } else {
              const encoded = stored.stack.map((entry) => JSON.stringify(entry));
              pushJsonCache = {
                stack: stored.stack,
                itemsJson: encoded.join(','),
                itemLengths: encoded.map((entry) => entry.length),
                trims: 0,
              };
            }
          }
          const encodedNext = JSON.stringify(normalized);
          stored.stack.push(normalized);
          let itemsJson = pushJsonCache.itemsJson;
          if (stored.stack.length > MAX_STACK_ENTRIES) {
            stored.stack.shift();
            pushJsonCache.trims += 1;
            if (pushJsonCache.trims >= MAX_STACK_ENTRIES) {
              const rebuilt = stored.stack.map((entry) => JSON.stringify(entry));
              itemsJson = rebuilt.join(',');
              pushJsonCache.itemLengths = rebuilt.map((entry) => entry.length);
              pushJsonCache.trims = 0;
            } else {
              const droppedLen = pushJsonCache.itemLengths.shift();
              itemsJson =
                droppedLen !== undefined && pushJsonCache.itemLengths.length > 0
                  ? `${itemsJson.slice(droppedLen + 1)},${encodedNext}`
                  : encodedNext;
              pushJsonCache.itemLengths.push(encodedNext.length);
            }
          } else {
            itemsJson = itemsJson.length > 0 ? `${itemsJson},${encodedNext}` : encodedNext;
            pushJsonCache.itemLengths.push(encodedNext.length);
          }
          pushJsonCache.itemsJson = itemsJson;
          const nextIndex = stored.stack.length - 1;
          stored.index = nextIndex;
          replaceJsonCache = null;
          writeStoredPayload(stored.stack, nextIndex, `{"stack":[${itemsJson}],"index":${nextIndex}}`);
        } catch {
          // An entry that cannot be re-serialized (even one about to be evicted) must not block this navigation's
          // synchronous write: drop the possibly mutated cache and use main's trim-then-serialize full path.
          invalidateStoredCache();
          const snapshot = readStored();
          if (!snapshot) {
            markCursorStale(normalized, replace);
            return;
          }
          const fresh = applyNavigationToStack(snapshot, normalized, replace);
          writeStored(fresh.stack, fresh.index);
          return;
        }
        return;
      }
      const updated = applyNavigationToStack(stored, normalized, replace);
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
      let ambiguous: boolean;
      let offset: number;
      if (physicalNavStartIndex !== null && navIdx !== null) {
        ambiguous = physicalOffsetAmbiguous || navIdx < physicalNavStartIndex;
        offset = ambiguous ? 0 : navIdx - physicalNavStartIndex;
      } else {
        ambiguous = physicalOffsetAmbiguous;
        offset = physicalBaseOffset + physicalIndex;
      }
      const targetStateFingerprint = !ambiguous && offset > 0 ? getPhysicalOriginStateFingerprint() : null;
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
      let stored = readStored();
      if (stored && unreadableRewindNavigations.length > 0) {
        // A failed read keeps the buffer for the next successful read instead of dropping it.
        stored = drainUnreadableNavigations(stored);
        writeStored(stored.stack, stored.index);
      }
      if (!stored || stored.stack.length === 0) {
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
      const normalizedCurrent = currentRelativeUrl();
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
        finalizeRestoreNavigation(true, 0);
        return;
      }
      syncStartupMetadataLength(stored.stack.length);
      const replaceState = originalReplaceState ?? history.replaceState;
      const pushState = originalPushState ?? history.pushState;
      let pendingOffset = 0;
      let shouldDispatchPopstate = false;
      const originState = history.state;
      const targetState = startupStates[targetIndex]?.hasState ? startupStates[targetIndex].state : originState;
      isRestoring = true;
      try {
        rebuildHistoryEntries(stored.stack, normalizedCurrent, replaceState, pushState, originState);
        const offset = targetIndex - (stored.stack.length - 1);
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
      finalizeRestoreNavigation(shouldDispatchPopstate, pendingOffset);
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
        if (pendingHadSavedHistory === null) {
          appendRepair(pendingRepairs, { url: normalized, index: null });
        }
        pendingHistory = applyPopstateToStack(pendingHistory, normalized);
        return;
      }
      const acceptedPopState = cloneHistoryState(currentState);
      if (isPendingStartup) {
        pendingTouched = true;
      } else {
        restoredEntryCount = 0;
      }
      const previous = cachedStored;
      const targetHistory = isPendingStartup ? pendingHistory : readStored();
      if (!targetHistory) {
        markCursorStale(normalized, undefined, previous);
        if (!hasRestored) {
          abandonPendingRestore();
        }
        return;
      }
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
            physicalStates[physicalIndex] = acceptedPopState;
            physicalStateFingerprints[physicalIndex] = UNCOMPUTED_FINGERPRINT;
            if (physicalBaseOffset === 0 && physicalIndex === 0) {
              physicalOriginState = acceptedPopState;
              physicalOriginStateFingerprint = UNCOMPUTED_FINGERPRINT;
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

    const reconcileBeforeWrappedNavigation = (replace: boolean): boolean => {
      if (isRestoring || (!featureActive && !pendingNativeFlag)) {
        return false;
      }
      if (isRewinding || lateRewindActive) {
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
        if (replace) {
          if (
            pendingRewindMatchToken === 0 &&
            matchesRewindDestination(
              rewindTargetUrl,
              rewindTargetNavIndex,
              rewindTargetStateFingerprint,
              true,
              history.state,
            )
          ) {
            markRewindDestinationMatched();
          }
          return false;
        }
        // Defer cancellation until nativePushState.call succeeds so a throwing push leaves restoration active.
        return (
          pendingRewindMatchToken !== 0 ||
          matchesRewindDestination(
            rewindTargetUrl,
            rewindTargetNavIndex,
            rewindTargetStateFingerprint,
            true,
            history.state,
          )
        );
      }
      if (pendingReconciledToken !== 0) {
        return false;
      }
      const preUrl = currentRelativeUrl();
      if (!preUrl) {
        return false;
      }
      if (hasRestored) {
        // After an unreadable rewind, preUrl is the rewind destination, not a user
        // traversal. Let record() apply all repairs against the original cursor first.
        if (unreadableRewindNavigations.length > 0) {
          return false;
        }
        const stored = readForNavigation();
        if (!stored) {
          return false;
        }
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
        return false;
      }
      const isPendingStartup = !featureActive && pendingNativeFlag;
      if (trackPhysicalUntilRestore) {
        let traversed = false;
        let preState: unknown;
        let hasPreState = false;
        const navIdx = physicalNavStartIndex !== null ? getNavigationEntryIndex(win) : null;
        if (navIdx !== null && physicalNavStartIndex !== null) {
          traversed = navIdx !== physicalNavStartIndex + physicalBaseOffset + physicalIndex;
        } else if (physicalStack.length > 0) {
          const currentPhysicalUrl = physicalStack[physicalIndex];
          if (preUrl !== currentPhysicalUrl) {
            traversed = true;
          } else {
            let hasOtherSameUrl = false;
            for (let i = 0; i < physicalStack.length; i += 1) {
              if (i !== physicalIndex && physicalStack[i] === preUrl) {
                hasOtherSameUrl = true;
                break;
              }
            }
            if (hasOtherSameUrl) {
              preState = readStartupState();
              hasPreState = true;
              const preFingerprint = fingerprintHistoryState(preState);
              traversed = preFingerprint !== getPhysicalStateFingerprint(physicalIndex);
            }
          }
        }
        if (traversed) {
          if (!hasPreState) {
            preState = readStartupState();
          }
          reconcileStartupPopstate(preUrl, true, preState, preState, isPendingStartup);
          markPopstateReconciled();
        }
        return false;
      }
      const targetHistory = isPendingStartup ? pendingHistory : readStored();
      if (!targetHistory) {
        // Speculative preflight: the native navigation may still be rejected, so let record() decide.
        return false;
      }
      const currentTracked = targetHistory.index >= 0 ? targetHistory.stack[targetHistory.index] : undefined;
      if (currentTracked && preUrl !== currentTracked) {
        const preState = readStartupState();
        reconcileStartupPopstate(preUrl, true, preState, preState, isPendingStartup);
        markPopstateReconciled();
      }
      return false;
    };

    const popstateHandler = (event?: Event) => {
      if (isRestoring || isRewinding || (!featureActive && !pendingNativeFlag)) {
        return;
      }
      if (ignoreNextRestorePopstate) {
        ignoreNextRestorePopstate = false;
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
      const normalized = currentRelativeUrl();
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
      const previous = cachedStored;
      const stored = readForNavigation();
      if (!stored) {
        markCursorStale(normalized, undefined, previous);
        return;
      }
      if (stored.stack.length <= MAX_STACK_ENTRIES) {
        const idx = stored.stack.lastIndexOf(normalized);
        if (idx >= 0 && stored.stack.indexOf(normalized) === idx) {
          if (idx === stored.index) {
            return;
          }
          writeStored(stored.stack, idx);
          return;
        }
      }
      const updated = applyPopstateToStack(stored, normalized);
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
        let shouldCancelRewind = false;
        if (generation === patchGeneration) {
          shouldCancelRewind = reconcileBeforeWrappedNavigation(false);
        }
        const result = nativePushState.call(history, state, title, url as any);
        if (generation === patchGeneration) {
          if (shouldCancelRewind) {
            // A pushState at the rewind destination advances past physical index 0; abort replay to avoid duplicating entries.
            clearPendingRewind(true);
            clearStartupMetadata();
            hasRestored = true;
            restoredEntryCount = 0;
          }
          record(false);
          if (!shouldCancelRewind) {
            if (isRewinding) {
              compensateRewindPush?.();
            } else if (lateRewindActive) {
              lateRewindDeferredPushes += 1;
            }
          }
        }
        return result;
      };

      const replaceWrapper: typeof history.replaceState = function replaceStatePatched(
        state: any,
        title: string,
        url?: string | URL | null,
      ) {
        if (generation === patchGeneration) {
          reconcileBeforeWrappedNavigation(true);
        }
        const result = nativeReplaceState.call(history, state, title, url as any);
        if (generation === patchGeneration) {
          record(true);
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
      invalidateStoredCache();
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
        ignoreNextRestorePopstate = false;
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

    // Saved history will be replayed: track startup metadata and the physical origin so the replay
    // can rewind any navigation made before restoration instead of duplicating browser entries.
    const armSavedHistoryTracking = (saved: StoredHistory, initial: string | null | undefined) => {
      initStartupMetadata(saved.stack.length, saved.index, history.state);
      const initialStateSnapshot = startupStates[saved.index]?.state;
      trackPhysicalUntilRestore = true;
      physicalNavStartIndex = getNavigationEntryIndex(win);
      physicalOriginUrl = initial || null;
      physicalOriginState = initialStateSnapshot;
      physicalOriginStateFingerprint = UNCOMPUTED_FINGERPRINT;
      physicalStack = [initial ?? ''];
      physicalStates = [initialStateSnapshot];
      physicalStateFingerprints = [UNCOMPUTED_FINGERPRINT];
      physicalEntryIds = [logicalEntryIds[saved.index] ?? 0];
      physicalIndex = 0;
      physicalBaseOffset = 0;
      physicalOffsetAmbiguous = false;
    };

    const applyKeepUrlPathFlag = (nextEnabled: boolean) => {
      const wasPending = pendingNativeFlag;
      const hadSaved = pendingHadSavedHistory;
      const touched = pendingTouched;
      const bufferedHistory = pendingHistory;
      const bufferedRepairs = pendingRepairs;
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
            // A failed startup read cannot authorize replacing a saved stack. Only commit
            // the URL buffer if storage was empty or a retry now confirms it is empty.
            const retried = hadSaved === null ? readStored() : null;
            if (retried && retried.stack.length > 0 && !touched) {
              // The retry found saved history before any startup navigation: replay it like a
              // successful initial read, with physical tracking for navigation before restore.
              armSavedHistoryTracking(clampHistoryIndex(retried), currentRelativeUrl());
            } else if (bufferedHistory.stack.length > 0 && (hadSaved === false || retried?.stack.length === 0)) {
              writeStored(bufferedHistory.stack, bufferedHistory.index);
              hasRestored = true;
            } else if (touched || (hadSaved === null && retried === null)) {
              if (bufferedRepairs.length > 0) {
                persistRepairs(bufferedRepairs);
              }
              // Untracked startup navigation, or still unreadable: no physical metadata exists to
              // replay saved history safely. Keep saved data untouched and skip the replay.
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
      const initial = currentRelativeUrl();
      if (existing && existing.stack.length > 0) {
        pendingHadSavedHistory = true;
        pendingHistory = clampHistoryIndex(existing);
      } else {
        pendingHadSavedHistory = existing === null ? null : false;
        pendingHistory = initial ? { stack: [initial], index: 0 } : { stack: [], index: -1 };
      }
      pendingTouched = false;
      if (existing && existing.stack.length > 0) {
        armSavedHistoryTracking(pendingHistory, initial);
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
