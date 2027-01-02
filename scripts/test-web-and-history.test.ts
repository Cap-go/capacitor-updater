import { afterEach, beforeEach, describe, expect, it } from 'bun:test';

import { CapacitorUpdaterWeb } from '../src/web';

type Listener = (event: unknown) => void;

class MockStorage {
  private map = new Map<string, string>();
  get length(): number {
    return this.map.size;
  }
  key(index: number): string | null {
    return [...this.map.keys()][index] ?? null;
  }
  getItem(key: string): string | null {
    return this.map.has(key) ? (this.map.get(key) ?? null) : null;
  }
  setItem(key: string, value: string): void {
    this.map.set(key, String(value));
  }
  removeItem(key: string): void {
    this.map.delete(key);
  }
  clear(): void {
    this.map.clear();
  }
}

class MockEvent {
  type: string;
  constructor(type: string) {
    this.type = type;
  }
}

class MockCustomEvent<T = unknown> extends MockEvent {
  detail: T;
  constructor(type: string, init?: { detail?: T }) {
    super(type);
    this.detail = init?.detail as T;
  }
}

interface MockBrowserEnv {
  window: Record<string, unknown>;
  document: { readyState: string; title: string };
  history: {
    state: unknown;
    pushState: (state: unknown, title: string, url?: string | URL | null) => void;
    replaceState: (state: unknown, title: string, url?: string | URL | null) => void;
    go: (delta?: number) => void;
  };
  localStorage: MockStorage;
  sessionStorage: MockStorage;
  browserStack: string[];
  browserIndex: number;
  originalReplaceCalls: string[];
  originalPushCalls: string[];
  goCalls: number[];
  popstateEvents: unknown[];
  dispatchWindowEvent: (event: MockEvent) => void;
  flushPendingGoPopstates: () => Promise<void>;
  setLocationPath: (path: string) => void;
}

const savedGlobals: Record<string, unknown> = {};
const globalKeys = ['window', 'document', 'history', 'PopStateEvent', 'CustomEvent'] as const;
let importCounter = 0;

function installMockBrowser(options: {
  initialPath: string;
  readyState?: string;
  keepFlag?: boolean;
  sessionStorage?: MockStorage;
  stored?: { stack: string[]; index: number } | null;
  asyncGo?: boolean;
  throwOnSecondReplace?: boolean;
  baseHref?: string;
}): MockBrowserEnv {
  for (const key of globalKeys) {
    savedGlobals[key] = (globalThis as Record<string, unknown>)[key];
  }

  const origin = 'https://app.local';
  const localStorage = new MockStorage();
  const sessionStorage = options.sessionStorage ?? new MockStorage();
  if (options.keepFlag) {
    localStorage.setItem('__capgo_keep_url_path_after_reload', '1');
  }
  if (options.stored) {
    sessionStorage.setItem('__capgo_history_stack__', JSON.stringify(options.stored));
  }

  const listeners = new Map<string, Set<Listener>>();
  const browserStack = [options.initialPath];
  const browserStates: unknown[] = [null];
  let browserIndex = 0;
  const originalReplaceCalls: string[] = [];
  const originalPushCalls: string[] = [];
  const goCalls: number[] = [];
  const popstateEvents: unknown[] = [];
  const pendingGoPopstates: (() => Promise<void>)[] = [];

  const location = {
    origin,
    href: new URL(options.initialPath, origin).toString(),
  };

  const setLocationPath = (urlPath: string) => {
    location.href = new URL(urlPath, origin).toString();
  };

  const resolveHistoryUrl = (url?: string | URL | null): { href: string; path: string } | null => {
    if (url === undefined || url === null || url === '') {
      return null;
    }
    const baseUrl = options.baseHref ? new URL(options.baseHref, origin).toString() : location.href;
    const resolved = new URL(url instanceof URL ? url.toString() : url, baseUrl);
    if (resolved.origin !== origin) {
      throw new Error('SecurityError');
    }
    return {
      href: resolved.toString(),
      path: `${resolved.pathname}${resolved.search}${resolved.hash}`,
    };
  };

  const dispatchWindowEvent = (event: MockEvent) => {
    if (event.type === 'popstate') {
      popstateEvents.push(event);
    }
    const set = listeners.get(event.type);
    if (!set) return;
    for (const fn of [...set]) {
      fn(event);
    }
  };

  const dispatchBrowserEvent = async (event: MockEvent): Promise<void> => {
    if (event.type === 'popstate') {
      popstateEvents.push(event);
    }
    const set = listeners.get(event.type);
    if (!set) return;
    for (const fn of [...set]) {
      if (!set.has(fn)) {
        continue;
      }
      fn(event);
      await Promise.resolve();
    }
  };

  const documentObj = {
    readyState: options.readyState ?? 'complete',
    title: 'Test App',
  };

  let replaceCount = 0;
  const historyObj = {
    state: null as unknown,
    replaceState(state: unknown, _title: string, url?: string | URL | null) {
      if (typeof state === 'function') {
        throw new Error('DataCloneError');
      }
      replaceCount += 1;
      const resolved = resolveHistoryUrl(url);
      const next = resolved ? resolved.path : browserStack[browserIndex];
      originalReplaceCalls.push(next);
      if (options.throwOnSecondReplace && replaceCount === 2) {
        throw new Error('simulated replaceState error');
      }
      browserStack[browserIndex] = next;
      browserStates[browserIndex] = state ?? null;
      historyObj.state = state ?? null;
      if (resolved) {
        location.href = resolved.href;
      } else {
        setLocationPath(next);
      }
    },
    pushState(state: unknown, _title: string, url?: string | URL | null) {
      if (typeof state === 'function') {
        throw new Error('DataCloneError');
      }
      const resolved = resolveHistoryUrl(url);
      const next = resolved ? resolved.path : browserStack[browserIndex];
      originalPushCalls.push(next);
      browserStack.splice(browserIndex + 1, browserStack.length - (browserIndex + 1), next);
      browserStates.splice(browserIndex + 1, browserStates.length - (browserIndex + 1), state ?? null);
      browserIndex = browserStack.length - 1;
      historyObj.state = state ?? null;
      if (resolved) {
        location.href = resolved.href;
      } else {
        setLocationPath(next);
      }
    },
    go(delta = 0) {
      goCalls.push(delta);
      const resolveTraversalEvent = (): (MockEvent & { state?: unknown }) | null => {
        const nextIndex = browserIndex + delta;
        if (nextIndex < 0 || nextIndex >= browserStack.length) {
          return null;
        }
        browserIndex = nextIndex;
        const rawState = browserStates[browserIndex];
        const clonedState = rawState && typeof rawState === 'object' ? JSON.parse(JSON.stringify(rawState)) : rawState;
        historyObj.state = clonedState;
        setLocationPath(browserStack[browserIndex]);
        const ev = new MockEvent('popstate') as MockEvent & { state?: unknown };
        ev.state = clonedState;
        return ev;
      };
      if (options.asyncGo) {
        pendingGoPopstates.push(async () => {
          const ev = resolveTraversalEvent();
          if (ev) {
            await dispatchBrowserEvent(ev);
          }
        });
      } else {
        const ev = resolveTraversalEvent();
        if (ev) {
          dispatchWindowEvent(ev);
        }
      }
    },
  };

  const windowObj: Record<string, unknown> = {
    location,
    localStorage,
    sessionStorage,
    history: historyObj,
    document: documentObj,
    addEventListener(type: string, fn: Listener, opts?: { once?: boolean }) {
      let set = listeners.get(type);
      if (!set) {
        set = new Set();
        listeners.set(type, set);
      }
      if (opts?.once) {
        const wrapped: Listener = (ev) => {
          set?.delete(wrapped);
          fn(ev);
        };
        set.add(wrapped);
      } else {
        set.add(fn);
      }
    },
    removeEventListener(type: string, fn: Listener) {
      listeners.get(type)?.delete(fn);
    },
    dispatchEvent: dispatchWindowEvent,
  };

  const g = globalThis as Record<string, unknown>;
  g.window = windowObj;
  g.document = documentObj;
  g.history = historyObj;
  g.PopStateEvent = MockEvent;
  g.CustomEvent = MockCustomEvent;

  return {
    window: windowObj,
    document: documentObj,
    history: historyObj,
    localStorage,
    sessionStorage,
    browserStack,
    get browserIndex() {
      return browserIndex;
    },
    originalReplaceCalls,
    originalPushCalls,
    goCalls,
    popstateEvents,
    dispatchWindowEvent,
    async flushPendingGoPopstates() {
      while (pendingGoPopstates.length > 0) {
        const fn = pendingGoPopstates.shift();
        await fn?.();
      }
    },
    setLocationPath,
  };
}

function restoreGlobals(): void {
  const g = globalThis as Record<string, unknown>;
  for (const key of globalKeys) {
    if (savedGlobals[key] === undefined) {
      delete g[key];
    } else {
      g[key] = savedGlobals[key];
    }
  }
}

async function loadHistoryFresh(): Promise<void> {
  importCounter += 1;
  await import(`../src/history.ts?case=${importCounter}`);
}

function installIosUpdater(env: MockBrowserEnv, pluginMethods?: Record<string, unknown>): void {
  env.window.Capacitor = {
    isNativePlatform: () => true,
    getPlatform: () => 'ios',
    ...(pluginMethods ? { Plugins: { CapacitorUpdater: pluginMethods } } : {}),
  };
}

function captureKeepUrlPathListener(env: MockBrowserEnv): {
  getCallback: () => ((payload: { enabled?: boolean }) => void) | null;
} {
  let flagCallback: ((payload: { enabled?: boolean }) => void) | null = null;
  (env.document as unknown as Record<string, unknown>).addEventListener = () => undefined;
  installIosUpdater(env, {
    addListener: (eventName: string, cb: (payload: { enabled?: boolean }) => void) => {
      if (eventName === '__capgoKeepUrlPathAfterReload') {
        flagCallback = cb;
      }
      return Promise.resolve({ remove: async () => undefined });
    },
  });
  return { getCallback: () => flagCallback };
}

async function withQueuedTimeouts(run: (retryCallbacks: (() => void)[]) => Promise<void>): Promise<void> {
  const origSetTimeout = globalThis.setTimeout;
  const retryCallbacks: (() => void)[] = [];
  globalThis.setTimeout = ((fn: () => void) => {
    retryCallbacks.push(fn);
    return 0 as unknown as ReturnType<typeof setTimeout>;
  }) as typeof setTimeout;
  try {
    await run(retryCallbacks);
  } finally {
    globalThis.setTimeout = origSetTimeout;
  }
}

async function withWebViewStatsHarness(
  options: {
    initialPath: string;
    readyState?: string;
    immediateTimeout?: boolean;
    performance?: Record<string, unknown>;
    withPlugin?: boolean;
  },
  run: (ctx: {
    env: MockBrowserEnv;
    reported: Record<string, string>[];
    docListeners: Map<string, Set<Listener>>;
    queuedTimeouts: (() => void)[];
  }) => Promise<void>,
): Promise<void> {
  const reported: Record<string, string>[] = [];
  const docListeners = new Map<string, Set<Listener>>();
  const queuedTimeouts: (() => void)[] = [];
  const intervalTimers: ReturnType<typeof setInterval>[] = [];
  const env = installMockBrowser({ initialPath: options.initialPath, readyState: options.readyState });
  const origPerf = (globalThis as Record<string, unknown>).performance;
  const origSetInterval = globalThis.setInterval;
  const origSetTimeout = globalThis.setTimeout;

  globalThis.setInterval = ((fn: () => void, ms?: number) => {
    const id = origSetInterval(fn, ms);
    intervalTimers.push(id);
    return id;
  }) as typeof setInterval;
  globalThis.setTimeout = ((fn: () => void) => {
    if (options.immediateTimeout) {
      fn();
    } else {
      queuedTimeouts.push(fn);
    }
    return 0 as unknown as ReturnType<typeof setTimeout>;
  }) as typeof setTimeout;
  if (options.performance) {
    (globalThis as Record<string, unknown>).performance = options.performance;
  }
  (env.document as unknown as Record<string, unknown>).addEventListener = (type: string, fn: Listener) => {
    let set = docListeners.get(type);
    if (!set) {
      set = new Set();
      docListeners.set(type, set);
    }
    set.add(fn);
  };
  installIosUpdater(
    env,
    options.withPlugin === false
      ? undefined
      : {
          reportWebViewError: (payload: Record<string, string>) => {
            reported.push(payload);
          },
        },
  );

  try {
    await run({ env, reported, docListeners, queuedTimeouts });
  } finally {
    for (const id of intervalTimers) {
      clearInterval(id);
    }
    globalThis.setInterval = origSetInterval;
    globalThis.setTimeout = origSetTimeout;
    (globalThis as Record<string, unknown>).performance = origPerf;
  }
}

// A native subscription retry from a previous browser can otherwise run during
// withQueuedTimeouts and enter the next test's retry or rewind queue.
const realSetTimeout = globalThis.setTimeout;
const browserTimers = new Set<ReturnType<typeof setTimeout>>();

beforeEach(() => {
  globalThis.setTimeout = new Proxy(realSetTimeout, {
    apply(target, thisArg, args) {
      const timer = Reflect.apply(target, thisArg, args);
      browserTimers.add(timer);
      return timer;
    },
  });
});

afterEach(() => {
  globalThis.setTimeout = realSetTimeout;
  for (const timer of browserTimers) {
    clearTimeout(timer);
  }
  browserTimers.clear();
  restoreGlobals();
});

describe('src/history.ts', () => {
  function intactReload() {
    const stack = ['/a', '/b?q=1#top', '/a'];
    const env = installMockBrowser({
      initialPath: stack[0],
      keepFlag: true,
      readyState: 'loading',
      stored: { stack, index: 2 },
    });
    env.history.replaceState({ id: 0 }, '', stack[0]);
    env.history.pushState({ id: 1 }, '', stack[1]);
    env.history.pushState({ id: 2 }, '', stack[2]);
    env.originalPushCalls.length = 0;
    env.originalReplaceCalls.length = 0;
    const entries = stack.map((path, index) => ({ index, sameDocument: true, url: 'https://app.local' + path }));
    const navigation = {
      get currentEntry() {
        return entries[env.browserIndex];
      },
      entries: () => entries,
    };
    env.window.navigation = navigation;
    env.window.performance = { getEntriesByType: () => [{ type: 'reload' }] };
    env.window.__capgoKeepUrlPathAfterReload = true;
    const listener = captureKeepUrlPathListener(env);
    return { env, entries, navigation, listener };
  }

  it('keeps distinct router states on an intact reload and still notifies listeners once', async () => {
    const { env } = intactReload();
    await loadHistoryFresh();
    env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));
    expect(env.originalReplaceCalls).toEqual([]);
    expect(env.originalPushCalls).toEqual([]);
    expect(env.popstateEvents).toHaveLength(1);
    env.history.go(-1);
    expect(env.history.state).toEqual({ id: 1 });
    env.history.go(-1);
    expect(env.history.state).toEqual({ id: 0 });
    const saved = () => JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}');
    expect(saved().index).toBe(0);
    env.history.go(2);
    expect(env.history.state).toEqual({ id: 2 });
    expect(saved().index).toBe(2);
    env.history.go(-2);
    env.history.pushState({ id: 3 }, '', '/c');
    expect(saved()).toEqual({ stack: ['/a', '/c'], index: 1 });
    expect(env.browserStack).toEqual(['/a', '/c']);
  });

  it.each(['changed hash', 'missing API', 'throwing API', 'different document', 'trimmed stack'])(
    'falls back to URL tracking when traversing duplicates with %s',
    async (scenario) => {
      const { env, entries, navigation } = intactReload();
      await loadHistoryFresh();
      env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));
      if (scenario === 'changed hash') entries[1].url += '2';
      if (scenario === 'missing API') delete env.window.navigation;
      if (scenario === 'throwing API') {
        navigation.entries = () => {
          throw new Error('unavailable');
        };
      }
      if (scenario === 'different document') entries[1].sameDocument = false;
      if (scenario === 'trimmed stack') entries.push({ ...entries[2], index: 3 });
      env.history.go(-2);
      expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}').index).toBe(2);
    },
  );

  it('keeps delayed native activation on the replay path even when entries match', async () => {
    const { env, listener } = intactReload();
    delete env.window.__capgoKeepUrlPathAfterReload;
    await loadHistoryFresh();
    listener.getCallback()!({ enabled: true });
    env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));
    expect(env.originalPushCalls).toEqual(['/b?q=1#top', '/a']);
  });

  it.each(['pushState', 'replaceState'] as const)(
    'tracks a same-URL jump before an earlier router listener calls %s',
    async (method) => {
      const { env } = intactReload();
      let armed = false;
      window.addEventListener('popstate', () => {
        if (armed) env.history[method]({ id: 3 }, '', '/c');
      });
      await loadHistoryFresh();
      env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));
      armed = true;
      env.history.go(-2);
      const expected = method === 'pushState' ? ['/a', '/c'] : ['/c', '/b?q=1#top', '/a'];
      expect(env.browserStack).toEqual(expected);
      expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
        stack: expected,
        index: env.browserIndex,
      });
    },
  );

  it.each(['pushState', 'replaceState'] as const)(
    'keeps the traversed cursor when an earlier router listener throws in %s',
    async (method) => {
      const { env } = intactReload();
      let armed = false;
      window.addEventListener('popstate', () => {
        if (!armed) return;
        expect(() => env.history[method](() => undefined, '', '/rejected')).toThrow('DataCloneError');
        expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}').index).toBe(0);
      });
      await loadHistoryFresh();
      env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));
      armed = true;
      env.history.go(-2);
      expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
        stack: ['/a', '/b?q=1#top', '/a'],
        index: 0,
      });
    },
  );

  it('avoids scanning navigation entries on ordinary push and replace calls', async () => {
    const { env, navigation } = intactReload();
    await loadHistoryFresh();
    env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));
    env.history.go(-1);
    let scans = 0;
    navigation.entries = () => {
      scans++;
      return [];
    };
    env.history.replaceState(null, '', '/unique');
    env.history.pushState(null, '', '/other');
    expect(scans).toBe(0);
  });

  it('uses the traversed cursor for replaceState on duplicate paths', async () => {
    const { env } = intactReload();
    await loadHistoryFresh();
    env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));
    env.history.go(-2);
    env.history.replaceState(null, '', '/first');
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/first', '/b?q=1#top', '/a'],
      index: 0,
    });
  });

  it.each([
    'navigate',
    'foreign origin',
    'other document',
    'hash mismatch',
    'extra entry',
    'wrong index',
    'missing entries',
    'throwing entries',
    'startup replace',
    'opaque origin',
    'invalid stored index',
  ])('replays instead of assuming intact history for %s', async (scenario) => {
    const { env, entries, navigation } = intactReload();
    if (scenario === 'navigate') env.window.performance = { getEntriesByType: () => [{ type: 'navigate' }] };
    if (scenario === 'foreign origin') entries[0].url = 'https://other.local/a';
    if (scenario === 'other document') entries[0].sameDocument = false;
    if (scenario === 'hash mismatch') entries[1].url = 'https://app.local/b?q=1#other';
    if (scenario === 'extra entry') entries.push({ ...entries[2], index: 3 });
    if (scenario === 'wrong index') env.window.navigation = { ...navigation, currentEntry: entries[0] };
    if (scenario === 'missing entries') env.window.navigation = { currentEntry: entries[2] };
    if (scenario === 'throwing entries')
      navigation.entries = () => {
        throw new Error('unavailable');
      };
    if (scenario === 'opaque origin') (env.window.location as { origin: string }).origin = 'null';
    if (scenario === 'invalid stored index') {
      env.sessionStorage.setItem(
        '__capgo_history_stack__',
        JSON.stringify({ stack: ['/a', '/b?q=1#top', '/a'], index: 4 }),
      );
    }
    await loadHistoryFresh();
    if (scenario === 'startup replace') env.history.replaceState({ changed: true }, '', '/a');
    env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));
    expect(env.originalPushCalls).toEqual(['/b?q=1#top', '/a']);
    expect(env.popstateEvents).toHaveLength(1);
  });

  it('does not overwrite stored query/hash before restoreHistory runs on DOMContentLoaded', async () => {
    const env = installMockBrowser({
      initialPath: '/items',
      readyState: 'loading',
      keepFlag: true,
      stored: { stack: ['/home', '/items?filter=active#top'], index: 1 },
    });

    await loadHistoryFresh();

    // Before DOMContentLoaded, sessionStorage must NOT be overwritten with stripped '/items'.
    const beforeRestore = JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}');
    expect(beforeRestore).toEqual({
      stack: ['/home', '/items?filter=active#top'],
      index: 1,
    });

    env.document.readyState = 'interactive';
    env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));

    expect(env.browserStack).toEqual(['/home', '/items?filter=active#top']);
    expect((env.window.location as { href: string }).href).toBe('https://app.local/items?filter=active#top');
    expect(env.popstateEvents).toHaveLength(1);
    const afterRestore = JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}');
    expect(afterRestore).toEqual({
      stack: ['/home', '/items?filter=active#top'],
      index: 1,
    });
  });

  it('preserves saved history when the initial read throws and retries on restore', async () => {
    const stored = { stack: ['/start', '/saved'], index: 1 };
    const env = installMockBrowser({ initialPath: '/saved', readyState: 'complete', keepFlag: true, stored });
    const get = env.sessionStorage.getItem.bind(env.sessionStorage);
    env.sessionStorage.getItem = () => {
      env.sessionStorage.getItem = get;
      throw new Error('SecurityError');
    };

    await loadHistoryFresh();

    expect(JSON.parse(get('__capgo_history_stack__') ?? '{}')).toEqual(stored);
    expect(env.browserStack).toEqual(stored.stack);
  });

  it('skips only writes based on unreadable history and resumes after recovery', async () => {
    const stored = { stack: ['/start', '/saved'], index: 1 };
    const env = installMockBrowser({ initialPath: '/saved', readyState: 'complete', keepFlag: true, stored });
    await loadHistoryFresh();
    const get = env.sessionStorage.getItem.bind(env.sessionStorage);
    env.sessionStorage.getItem = () => {
      throw new Error('SecurityError');
    };

    env.history.pushState({}, '', '/temporary');
    env.history.replaceState({}, '', '/other');
    env.dispatchWindowEvent(new MockEvent('popstate'));
    expect(JSON.parse(get('__capgo_history_stack__') ?? '{}')).toEqual(stored);

    env.sessionStorage.getItem = get;
    env.setLocationPath('/saved');
    env.history.pushState({}, '', '/next');
    expect(JSON.parse(get('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/start', '/saved', '/next'],
      index: 2,
    });
  });

  it.each([true, false])('retains failed pushes before a failed replace (deferred iOS: %s)', async (ios) => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listener = ios ? captureKeepUrlPathListener(env) : null;
    if (!ios) await loadHistoryFresh();
    const { sessionStorage } = env;
    const get = sessionStorage.getItem.bind(sessionStorage);
    sessionStorage.getItem = () => {
      throw new Error('SecurityError');
    };
    if (ios) await loadHistoryFresh();
    env.history.pushState({}, '', '/c');
    env.history.pushState({}, '', '/d');
    env.history.replaceState({}, '', '/e');
    sessionStorage.getItem = get;
    listener?.getCallback()!({ enabled: true });
    restoreGlobals();
    const fresh = installMockBrowser({ initialPath: '/', readyState: 'complete', keepFlag: true, sessionStorage });
    await loadHistoryFresh();
    expect(fresh.browserStack).toEqual(['/a', '/b', '/c', '/e']);
    fresh.history.go(-1);
    expect(fresh.browserStack[fresh.browserIndex]).toBe('/c');
  });

  it.each(['push', 'replace', 'back'])('applies skipped pushes before a readable %s', async (action) => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    await loadHistoryFresh();
    const { sessionStorage } = env;
    const get = sessionStorage.getItem.bind(sessionStorage);
    sessionStorage.getItem = () => {
      throw new Error('SecurityError');
    };
    env.history.pushState({}, '', '/c');
    env.history.pushState({}, '', '/c2');
    sessionStorage.getItem = get;
    if (action === 'back') {
      env.history.go(-1);
    } else {
      env.history[action === 'push' ? 'pushState' : 'replaceState']({}, '', '/d');
    }
    const stack = [...env.browserStack];
    const index = env.browserIndex;
    expect(JSON.parse(get('__capgo_history_stack__') ?? '{}')).toEqual({ stack, index });
    restoreGlobals();
    const fresh = installMockBrowser({ initialPath: '/', readyState: 'complete', keepFlag: true, sessionStorage });
    await loadHistoryFresh();
    expect(fresh.browserStack).toEqual(stack);
    fresh.history.go(-1);
    expect(fresh.browserStack[fresh.browserIndex]).toBe(stack[index - 1]);
  });

  const installRepairBatches = (failedSlot?: number) => {
    const env = installMockBrowser({
      initialPath: '/',
      keepFlag: true,
      readyState: 'complete',
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const { sessionStorage } = env;
    const set = sessionStorage.setItem.bind(sessionStorage);
    const remove = sessionStorage.removeItem.bind(sessionStorage);
    for (const [slot, url] of ['/c', '/d'].entries()) {
      set('__capgo_history_stale_cursor__' + slot, JSON.stringify([{ url, index: null, replace: false }]));
    }
    if (failedSlot !== undefined) {
      sessionStorage.removeItem = (key) => {
        if (key === '__capgo_history_stale_cursor__' + failedSlot) {
          throw new Error('SecurityError');
        }
        remove(key);
      };
    }
    return { env, sessionStorage, set, remove };
  };

  it.each(['cleanup write', 'batch removal'])('preserves new unreadable pushes after failed %s', async (failure) => {
    const { env, sessionStorage, set, remove } = installRepairBatches();
    let writes = 0;
    sessionStorage.setItem = (key, value) => {
      if (key === '__capgo_history_stack__' && ++writes === 2 && failure === 'cleanup write') {
        throw new Error('QuotaExceededError');
      }
      set(key, value);
    };
    sessionStorage.removeItem = (key) => {
      if (key === '__capgo_history_stale_cursor__1' && failure === 'batch removal') {
        throw new Error('SecurityError');
      }
      remove(key);
    };
    await loadHistoryFresh();
    expect(env.browserStack).toEqual(['/a', '/b', '/c', '/d']);
    sessionStorage.setItem = set;
    sessionStorage.removeItem = remove;
    restoreGlobals();
    const next = installMockBrowser({ initialPath: '/d', keepFlag: true, readyState: 'complete', sessionStorage });
    const get = sessionStorage.getItem.bind(sessionStorage);
    sessionStorage.getItem = () => {
      throw new Error('SecurityError');
    };
    await loadHistoryFresh();
    next.history.pushState({}, '', '/e');
    sessionStorage.getItem = get;
    restoreGlobals();
    const fresh = installMockBrowser({ initialPath: '/', keepFlag: true, readyState: 'complete', sessionStorage });
    await loadHistoryFresh();
    expect(fresh.browserStack).toEqual(['/a', '/b', '/c', '/d', '/e']);
    fresh.history.go(-1);
    expect(fresh.browserStack[fresh.browserIndex]).toBe('/d');
  });

  it.each([0, 1])('does not replay committed history when removing repair batch %s fails', async (failedSlot) => {
    const { env, sessionStorage, remove } = installRepairBatches(failedSlot);
    await loadHistoryFresh();
    expect(env.browserStack).toEqual(['/a', '/b', '/c', '/d']);
    sessionStorage.removeItem = remove;
    restoreGlobals();
    const fresh = installMockBrowser({ initialPath: '/', keepFlag: true, readyState: 'complete', sessionStorage });
    await loadHistoryFresh();
    expect(fresh.browserStack).toEqual(['/a', '/b', '/c', '/d']);
    fresh.history.go(-1);
    expect(fresh.browserStack[fresh.browserIndex]).toBe('/c');
  });

  it.each([0, 1])('does not replay committed history when repair batch %s is read-only', async (failedSlot) => {
    const { env, sessionStorage, set, remove } = installRepairBatches(failedSlot);
    sessionStorage.setItem = (key, value) => {
      if (key === '__capgo_history_stale_cursor__' + failedSlot) {
        throw new Error('SecurityError');
      }
      set(key, value);
    };
    await loadHistoryFresh();
    expect(env.browserStack).toEqual(['/a', '/b', '/c', '/d']);
    env.history.pushState({}, '', '/e');
    sessionStorage.removeItem = remove;
    sessionStorage.setItem = set;
    restoreGlobals();
    const fresh = installMockBrowser({ initialPath: '/', keepFlag: true, readyState: 'complete', sessionStorage });
    await loadHistoryFresh();
    expect(fresh.browserStack).toEqual(['/a', '/b', '/c', '/d', '/e']);
    fresh.history.go(-1);
    expect(fresh.browserStack[fresh.browserIndex]).toBe('/d');
  });

  it.each([true, false])(
    'keeps earlier repairs through consecutive unreadable startups (reload: %s)',
    async (reload) => {
      const first = installMockBrowser({
        initialPath: '/b',
        readyState: 'complete',
        keepFlag: true,
        stored: { stack: ['/a', '/b'], index: 1 },
      });
      await loadHistoryFresh();
      const { sessionStorage } = first;
      const get = sessionStorage.getItem.bind(sessionStorage);
      sessionStorage.getItem = () => {
        throw new Error('SecurityError');
      };
      first.history.pushState({}, '', '/c');
      restoreGlobals();
      const second = installMockBrowser({ initialPath: '/c', readyState: 'complete', sessionStorage });
      const listener = captureKeepUrlPathListener(second);
      await loadHistoryFresh();
      second.history.pushState({}, '', '/d');
      listener.getCallback()!({ enabled: true });
      sessionStorage.getItem = get;
      if (!reload) {
        second.history.pushState({}, '', '/e');
      }
      restoreGlobals();
      const fresh = installMockBrowser({ initialPath: '/', readyState: 'complete', keepFlag: true, sessionStorage });
      await loadHistoryFresh();
      expect(fresh.browserStack).toEqual(reload ? ['/a', '/b', '/c', '/d'] : ['/a', '/b', '/c', '/d', '/e']);
      fresh.history.go(-1);
      expect(fresh.browserStack[fresh.browserIndex]).toBe(reload ? '/c' : '/d');
      expect(sessionStorage).toHaveLength(1);
    },
  );

  it.each([true, false])(
    'keeps a buffered replace when a listener pushes at the rewind destination (readable: %s)',
    async (readable) => {
      const env = installMockBrowser({
        initialPath: '/b',
        readyState: 'complete',
        stored: { stack: ['/a', '/b'], index: 1 },
        asyncGo: true,
      });
      const listener = captureKeepUrlPathListener(env);
      window.addEventListener('popstate', () => {
        if (env.browserStack[env.browserIndex] === '/b') {
          env.history.pushState({}, '', '/e');
        }
      });
      await loadHistoryFresh();
      env.history.pushState({}, '', '/c');
      listener.getCallback()!({ enabled: true });
      const get = env.sessionStorage.getItem.bind(env.sessionStorage);
      env.sessionStorage.getItem = () => {
        if (readable) env.sessionStorage.getItem = get;
        throw new Error('SecurityError');
      };
      env.history.replaceState({}, '', '/d');
      await env.flushPendingGoPopstates();
      if (!readable) {
        env.sessionStorage.getItem = get;
        env.history.pushState({}, '', '/f');
      }
      expect(JSON.parse(get('__capgo_history_stack__') ?? '{}')).toEqual({
        stack: readable ? ['/a', '/b', '/d', '/e'] : ['/a', '/b', '/d', '/e', '/f'],
        index: readable ? 3 : 4,
      });
    },
  );

  it('keeps the validated duplicate entry across a failed Back read and reload', async () => {
    const stack = ['/a', '/dup', '/middle', '/dup', '/end'];
    const env = installMockBrowser({
      initialPath: '/end',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack, index: 4 },
    });
    await loadHistoryFresh();
    const entries = stack.map((path, index) => ({ index, sameDocument: true, url: 'https://app.local' + path }));
    env.window.navigation = {
      get currentEntry() {
        return entries[env.browserIndex];
      },
      entries: () => entries,
    };
    const { sessionStorage } = env;
    const get = sessionStorage.getItem.bind(sessionStorage);
    sessionStorage.getItem = () => {
      sessionStorage.getItem = get;
      throw new Error('SecurityError');
    };
    env.history.go(-3);
    expect(env.browserIndex).toBe(1);
    restoreGlobals();
    const fresh = installMockBrowser({ initialPath: '/dup', readyState: 'complete', keepFlag: true, sessionStorage });
    await loadHistoryFresh();
    expect(fresh.browserIndex).toBe(1);
    fresh.history.go(-1);
    expect(fresh.browserStack[fresh.browserIndex]).toBe('/a');
  });

  for (const basePath of [true, false]) {
    for (const action of ['push', 'replace', 'back'] as const) {
      it(`keeps the live route across a fresh reload after an unreadable ${action} (base path: ${basePath})`, async () => {
        const stored = { stack: ['/a', '/b'], index: 1 };
        const env = installMockBrowser({ initialPath: '/b', readyState: 'complete', keepFlag: true, stored });
        const { sessionStorage } = env;
        const get = sessionStorage.getItem.bind(sessionStorage);
        const failOnce = () => {
          sessionStorage.getItem = () => {
            sessionStorage.getItem = get;
            throw new Error('SecurityError');
          };
        };
        if (action === 'back') {
          await loadHistoryFresh();
          env.history.pushState({}, '', '/c');
          failOnce();
          env.history.go(-1);
        } else {
          const { getCallback } = captureKeepUrlPathListener(env);
          failOnce();
          await loadHistoryFresh();
          env.history[action === 'push' ? 'pushState' : 'replaceState']({}, '', '/c');
          getCallback()!({ enabled: true });
        }
        const initialPath = action === 'back' ? '/b' : '/c';
        expect(env.browserStack[env.browserIndex]).toBe(initialPath);
        restoreGlobals();
        const fresh = installMockBrowser({
          initialPath: basePath ? '/' : initialPath,
          readyState: 'complete',
          keepFlag: true,
          sessionStorage,
        });
        const listener = action === 'back' ? null : captureKeepUrlPathListener(fresh);
        await loadHistoryFresh();
        listener?.getCallback()!({ enabled: true });
        expect(fresh.browserStack[fresh.browserIndex]).toBe(initialPath);
        const saved = JSON.parse(get('__capgo_history_stack__') ?? '{}');
        expect(saved.stack[saved.index]).toBe(initialPath);
        expect(saved.stack).toEqual(action === 'replace' ? ['/a', '/c'] : ['/a', '/b', '/c']);

        fresh.history.pushState({}, '', '/later');
        restoreGlobals();
        const next = installMockBrowser({ initialPath: '/', readyState: 'complete', keepFlag: true, sessionStorage });
        await loadHistoryFresh();
        expect(next.browserStack[next.browserIndex]).toBe('/later');
      });
    }
  }

  it('rechecks unreadable iOS history before committing buffered startup navigation', async () => {
    const stored = { stack: ['/start', '/saved'], index: 1 };
    const env = installMockBrowser({ initialPath: '/saved', readyState: 'complete', stored });
    const { getCallback } = captureKeepUrlPathListener(env);
    const get = env.sessionStorage.getItem.bind(env.sessionStorage);
    env.sessionStorage.getItem = () => {
      throw new Error('SecurityError');
    };
    await loadHistoryFresh();
    env.history.pushState({}, '', '/temporary');
    env.sessionStorage.getItem = get;
    getCallback()!({ enabled: true });

    expect(JSON.parse(get('__capgo_history_stack__') ?? '{}')).toEqual(stored);
  });

  for (const action of ['push', 'replace', 'back'] as const) {
    it(`keeps the live route when a startup ${action} read fails and storage recovers before restore`, async () => {
      const stored = { stack: ['/start', '/saved'], index: 1 };
      const env = installMockBrowser({ initialPath: '/saved', readyState: 'loading', keepFlag: true, stored });
      await loadHistoryFresh();
      const get = env.sessionStorage.getItem.bind(env.sessionStorage);
      const failNextRead = () => {
        env.sessionStorage.getItem = () => {
          throw new Error('SecurityError');
        };
      };
      let expectedHref = 'https://app.local/next';
      if (action === 'push') {
        failNextRead();
        env.history.pushState({}, '', '/next');
      } else if (action === 'replace') {
        failNextRead();
        env.history.replaceState({}, '', '/next');
      } else {
        env.history.pushState({}, '', '/next');
        failNextRead();
        env.history.go(-1);
        expectedHref = 'https://app.local/saved';
      }
      env.sessionStorage.getItem = get;

      env.document.readyState = 'interactive';
      env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));

      expect((env.window.location as { href: string }).href).toBe(expectedHref);
      // Unreadable navigations never overwrite saved data, and the stale cursor is not replayed.
      expect(JSON.parse(get('__capgo_history_stack__') ?? '{}')).toEqual(
        action === 'back' ? { stack: ['/start', '/saved', '/next'], index: 2 } : stored,
      );
    });
  }

  it('keeps a valid restore when a rejected startup navigation hit a failed read', async () => {
    const stored = { stack: ['/a', '/b'], index: 1 };
    const env = installMockBrowser({ initialPath: '/b', readyState: 'loading', keepFlag: true, stored });
    await loadHistoryFresh();
    const get = env.sessionStorage.getItem.bind(env.sessionStorage);
    env.sessionStorage.getItem = () => {
      env.sessionStorage.getItem = get;
      throw new Error('SecurityError');
    };
    expect(() => env.history.pushState(() => undefined, '', '/c')).toThrow('DataCloneError');
    env.sessionStorage.getItem = get;

    env.document.readyState = 'interactive';
    env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));

    expect(env.browserStack).toEqual(['/a', '/b']);
    expect(JSON.parse(get('__capgo_history_stack__') ?? '{}')).toEqual(stored);
  });

  for (const action of ['push', 'replace'] as const) {
    it(`keeps a ${action} accepted during an in-flight rewind while storage is unreadable`, async () => {
      const saved = { stack: ['/a', '/b'], index: 1 };
      const env = installMockBrowser({ initialPath: '/b', readyState: 'complete', stored: saved, asyncGo: true });
      const { getCallback } = captureKeepUrlPathListener(env);
      await loadHistoryFresh();
      env.history.pushState({}, '', '/c');
      getCallback()!({ enabled: true });
      const get = env.sessionStorage.getItem.bind(env.sessionStorage);
      const committed = get('__capgo_history_stack__');
      env.sessionStorage.getItem = () => {
        throw new Error('SecurityError');
      };
      if (action === 'push') {
        env.history.pushState({}, '', '/d');
      } else {
        env.history.replaceState({}, '', '/d');
      }
      expect(get('__capgo_history_stack__')).toBe(committed);
      env.sessionStorage.getItem = get;
      for (let i = 0; i < 5; i += 1) {
        await env.flushPendingGoPopstates();
      }

      expect(env.browserStack[env.browserIndex]).toBe('/d');
      const after = JSON.parse(get('__capgo_history_stack__') ?? '{}') as typeof saved;
      expect(after.stack.slice(0, 2)).toEqual(saved.stack);
      expect(after.stack[after.index]).toBe('/d');
    });
  }

  it('arms physical tracking when the iOS authorization retry finds saved history', async () => {
    const stored = { stack: ['/start', '/saved'], index: 1 };
    const env = installMockBrowser({ initialPath: '/saved', readyState: 'loading', stored });
    const { getCallback } = captureKeepUrlPathListener(env);
    const get = env.sessionStorage.getItem.bind(env.sessionStorage);
    env.sessionStorage.getItem = () => {
      env.sessionStorage.getItem = get;
      throw new Error('SecurityError');
    };
    await loadHistoryFresh();
    getCallback()!({ enabled: true });
    env.history.pushState({}, '', '/next');

    env.document.readyState = 'interactive';
    env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));

    expect(env.browserStack).toEqual(['/start', '/saved', '/next']);
    expect(env.browserStack[env.browserIndex]).toBe('/next');
    expect(JSON.parse(get('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/start', '/saved', '/next'],
      index: 2,
    });
  });

  const startRewindWithFailedNavigation = async (replace = false) => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      stored: { stack: ['/a', '/b'], index: 1 },
      asyncGo: true,
    });
    const listener = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    env.history.pushState({}, '', '/c');
    listener.getCallback()!({ enabled: true });
    const get = env.sessionStorage.getItem.bind(env.sessionStorage);
    env.sessionStorage.getItem = () => {
      env.sessionStorage.getItem = get;
      throw new Error('SecurityError');
    };
    env.history[replace ? 'replaceState' : 'pushState']({}, '', '/d');
    return { env, get, listener };
  };

  it('keeps a newer readable navigation after a buffered unreadable one during a rewind', async () => {
    const { env, get } = await startRewindWithFailedNavigation();
    env.history.pushState({}, '', '/e');
    for (let i = 0; i < 6; i += 1) {
      await env.flushPendingGoPopstates();
    }

    expect(env.browserStack[env.browserIndex]).toBe('/e');
    const after = JSON.parse(get('__capgo_history_stack__') ?? '{}') as { stack: string[]; index: number };
    expect(after.stack[after.index]).toBe('/e');
    expect(after.stack.indexOf('/d')).toBeLessThan(after.index);
  });

  it('keeps a newer readable replace after a buffered unreadable replace during a rewind', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      stored: { stack: ['/a', '/b'], index: 1 },
      asyncGo: true,
    });
    const { getCallback } = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    env.history.pushState({}, '', '/c');
    getCallback()!({ enabled: true });
    const get = env.sessionStorage.getItem.bind(env.sessionStorage);
    env.sessionStorage.getItem = () => {
      env.sessionStorage.getItem = get;
      throw new Error('SecurityError');
    };
    env.history.replaceState({}, '', '/d');
    env.history.replaceState({}, '', '/e');
    for (let i = 0; i < 6; i += 1) {
      await env.flushPendingGoPopstates();
    }

    expect(env.browserStack[env.browserIndex]).toBe('/e');
    const after = JSON.parse(get('__capgo_history_stack__') ?? '{}') as { stack: string[]; index: number };
    expect(after.stack[after.index]).toBe('/e');
  });

  it('keeps buffered navigations when the restore read also fails and applies them on recovery', async () => {
    const { env, get } = await startRewindWithFailedNavigation();
    env.sessionStorage.getItem = () => {
      throw new Error('SecurityError');
    };
    for (let i = 0; i < 6; i += 1) {
      await env.flushPendingGoPopstates();
    }
    env.sessionStorage.getItem = get;
    env.history.pushState({}, '', '/e');

    const after = JSON.parse(get('__capgo_history_stack__') ?? '{}') as { stack: string[]; index: number };
    expect(after.stack[after.index]).toBe('/e');
    expect(after.stack.slice(-2)).toEqual(['/d', '/e']);
  });

  it('applies a buffered replacement before the rewind destination can move the saved cursor', async () => {
    const { env, get } = await startRewindWithFailedNavigation(true);
    env.sessionStorage.getItem = () => {
      throw new Error('SecurityError');
    };
    await env.flushPendingGoPopstates();
    env.sessionStorage.getItem = get;
    env.history.pushState({}, '', '/e');

    expect(JSON.parse(get('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/a', '/b', '/d', '/e'],
      index: 3,
    });
  });

  it('drops buffered unreadable navigations when tracking is disabled', async () => {
    const { env, get, listener } = await startRewindWithFailedNavigation();
    listener.getCallback()!({ enabled: false });
    for (let i = 0; i < 6; i += 1) {
      await env.flushPendingGoPopstates();
    }
    env.history.replaceState({}, '', '/e');
    listener.getCallback()!({ enabled: true });
    for (let i = 0; i < 6; i += 1) {
      await env.flushPendingGoPopstates();
    }

    expect(env.browserStack[env.browserIndex]).toBe('/e');
    expect(get('__capgo_history_stack__') ?? '').not.toContain('/d');
  });

  it('skips untracked replay when the iOS authorization retry is still unreadable', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'loading',
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const { getCallback } = captureKeepUrlPathListener(env);
    const get = env.sessionStorage.getItem.bind(env.sessionStorage);
    let failures = 2;
    env.sessionStorage.getItem = (key: string) => {
      if (failures > 0) {
        failures -= 1;
        throw new Error('SecurityError');
      }
      return get(key);
    };
    await loadHistoryFresh();
    getCallback()!({ enabled: true });
    expect(failures).toBe(0);
    env.history.pushState({}, '', '/c');
    env.document.readyState = 'interactive';
    env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));

    expect(env.browserStack).toEqual(['/b', '/c']);
    expect(env.browserStack[env.browserIndex]).toBe('/c');
  });

  it('seeds stored history when sessionStorage is empty', async () => {
    const env = installMockBrowser({
      initialPath: '/start?tab=1#hero',
      readyState: 'complete',
      keepFlag: true,
      stored: null,
    });

    await loadHistoryFresh();

    const stored = JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}');
    expect(stored).toEqual({ stack: ['/start?tab=1#hero'], index: 0 });
    expect(env.originalPushCalls).toEqual([]);
    expect(env.originalReplaceCalls).toEqual([]);
  });

  it('records push and replace URLs without reading history.state after restoration', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    await loadHistoryFresh();

    let acceptedState: unknown;
    Object.defineProperty(env.history, 'state', {
      get() {
        throw new Error('URL tracking should not read history.state');
      },
      set(value: unknown) {
        acceptedState = value;
      },
    });

    env.history.pushState({ page: 1 }, '', '/items?page=1');
    expect(acceptedState).toEqual({ page: 1 });
    env.history.replaceState({ page: 2 }, '', '/items?page=2#top');
    expect(acceptedState).toEqual({ page: 2 });
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/a', '/b', '/items?page=2#top'],
      index: 2,
    });
  });

  it('does not replay restoreHistory twice on duplicate enabled events', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });

    await loadHistoryFresh();

    expect(env.browserStack).toEqual(['/a', '/b']);
    const replaceCallsAfterFirst = env.originalReplaceCalls.length;
    const pushCallsAfterFirst = env.originalPushCalls.length;

    env.dispatchWindowEvent(
      new MockCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', { detail: { enabled: true } }),
    );
    env.dispatchWindowEvent(
      new MockCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', { detail: { enabled: true } }),
    );

    expect(env.originalReplaceCalls).toHaveLength(replaceCallsAfterFirst);
    expect(env.originalPushCalls).toHaveLength(pushCallsAfterFirst);
    expect(env.browserStack).toEqual(['/a', '/b']);
  });

  it('guards async history.go(offset) popstate so duplicate URLs do not corrupt stored.index', async () => {
    const env = installMockBrowser({
      initialPath: '/a',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b', '/a'], index: 0 },
      asyncGo: true,
    });

    await loadHistoryFresh();

    expect(env.goCalls).toEqual([-2]);
    expect(env.browserStack).toEqual(['/a', '/b', '/a']);

    // Flush the single async popstate caused by history.go(-2).
    await env.flushPendingGoPopstates();

    const afterGoPopstate = JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}');
    expect(afterGoPopstate).toEqual({ stack: ['/a', '/b', '/a'], index: 0 });

    // A subsequent genuine user popstate must still be tracked normally.
    env.setLocationPath('/b');
    env.dispatchWindowEvent(new MockEvent('popstate'));
    const afterUserNav = JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}');
    expect(afterUserNav).toEqual({ stack: ['/a', '/b', '/a'], index: 1 });
  });

  it('resets isRestoring in finally when offset === 0 replaceState throws', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
      throwOnSecondReplace: true,
    });

    await loadHistoryFresh();

    // Subsequent pushState must still be recorded (proving isRestoring was reset in finally).
    env.history.pushState(null, '', '/c');
    const stored = JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}');
    expect(stored.stack).toEqual(['/a', '/b', '/c']);
    expect(stored.index).toBe(2);
  });

  it('records listener-driven replaceState during restoration popstate dispatch', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'loading',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });

    await loadHistoryFresh();

    (env.window.addEventListener as (type: string, fn: Listener) => void)('popstate', () => {
      env.history.replaceState(null, '', '/b?tab=2');
    });

    env.document.readyState = 'interactive';
    env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));

    const stored = JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}');
    expect(stored).toEqual({ stack: ['/a', '/b?tab=2'], index: 1 });
  });

  it('resets restoration state when disabled and re-enabled so initial URL is seeded again', async () => {
    const env = installMockBrowser({
      initialPath: '/a',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/x', '/a'], index: 1 },
    });

    await loadHistoryFresh();

    env.dispatchWindowEvent(
      new MockCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', { detail: { enabled: false } }),
    );
    expect(env.sessionStorage.getItem('__capgo_history_stack__')).toBeNull();

    env.dispatchWindowEvent(
      new MockCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', { detail: { enabled: true } }),
    );
    env.history.pushState(null, '', '/b');

    const stored = JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}');
    expect(stored).toEqual({ stack: ['/a', '/b'], index: 1 });
  });

  it('seeds empty storage before DOMContentLoaded so early pushState keeps initial URL', async () => {
    const env = installMockBrowser({
      initialPath: '/start',
      readyState: 'loading',
      keepFlag: true,
      stored: null,
    });

    await loadHistoryFresh();

    env.history.pushState(null, '', '/next');
    env.document.readyState = 'interactive';
    env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));

    const stored = JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}');
    expect(stored).toEqual({ stack: ['/start', '/next'], index: 1 });
  });

  it('keeps stored stack and resumes partial browser stack without duplicates when a later pushState throws', async () => {
    const env = installMockBrowser({
      initialPath: '/',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/one', '/two', '/three'], index: 2 },
    });

    const originalPush = env.history.pushState.bind(env.history);
    let pushAttempts = 0;
    env.history.pushState = (data: unknown, unused: string, url?: string | URL | null) => {
      pushAttempts += 1;
      // Let the first push ('/two') succeed and fail on the second push ('/three').
      if (pushAttempts === 2) {
        throw new Error('transient pushState failure after partial rebuild');
      }
      originalPush(data, unused, url);
    };

    await loadHistoryFresh();

    // Stored stack is preserved on failure, partial browser stack is ['/one', '/two'], and retry stays eligible.
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/one', '/two', '/three'],
      index: 2,
    });
    expect(env.browserStack).toEqual(['/one', '/two']);
    expect(env.browserStack[env.browserIndex]).toBe('/two');
    expect(env.popstateEvents.length).toBe(0);

    // A later restore trigger resumes from the partial browser stack without duplicating '/one' or '/two'.
    env.dispatchWindowEvent(
      new MockCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', { detail: { enabled: true } }),
    );

    expect(env.browserStack).toEqual(['/one', '/two', '/three']);
    expect(env.browserStack[env.browserIndex]).toBe('/three');
    expect(env.popstateEvents.length).toBe(1);
  });

  it('syncs localStorage flag on CapacitorUpdaterKeepUrlPathAfterReload events', async () => {
    const env = installMockBrowser({
      initialPath: '/start',
      readyState: 'complete',
      keepFlag: false,
      stored: null,
    });

    await loadHistoryFresh();
    expect(env.localStorage.getItem('__capgo_keep_url_path_after_reload')).toBeNull();

    env.dispatchWindowEvent(
      new MockCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', { detail: { enabled: true } }),
    );
    expect(env.localStorage.getItem('__capgo_keep_url_path_after_reload')).toBe('1');

    env.dispatchWindowEvent(
      new MockCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', { detail: { enabled: false } }),
    );
    expect(env.localStorage.getItem('__capgo_keep_url_path_after_reload')).toBeNull();

    env.dispatchWindowEvent(new MockCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload'));
    expect(env.localStorage.getItem('__capgo_keep_url_path_after_reload')).toBe('1');
  });

  it('activates history tracking on fresh iOS install via native addListener handshake', async () => {
    const env = installMockBrowser({
      initialPath: '/fresh',
      readyState: 'complete',
      keepFlag: false,
      stored: null,
    });
    const { getCallback } = captureKeepUrlPathListener(env);

    await loadHistoryFresh();
    expect(getCallback()).not.toBeNull();
    expect(env.localStorage.getItem('__capgo_keep_url_path_after_reload')).toBeNull();

    getCallback()!({ enabled: true });
    expect(env.localStorage.getItem('__capgo_keep_url_path_after_reload')).toBe('1');
    env.history.pushState(null, '', '/next');
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}').stack).toEqual([
      '/fresh',
      '/next',
    ]);
  });
});

describe('src/webview-stats.ts', () => {
  it('is a no-op outside native iOS', async () => {
    const env = installMockBrowser({ initialPath: '/', readyState: 'complete' });
    env.window.Capacitor = {
      isNativePlatform: () => true,
      getPlatform: () => 'android',
      Plugins: { CapacitorUpdater: { reportWebViewError: () => undefined } },
    };
    const mod = await import(`../src/webview-stats.ts?test=${++importCounter}`);
    mod.installWebViewStatsReporter();
    expect(env.window.__capgoWebViewErrorReporterInstalled).toBeUndefined();
  });

  it('reports unclean restarts, load signals, and runtime errors on native iOS', async () => {
    await withWebViewStatsHarness(
      { initialPath: '/home', readyState: 'complete', immediateTimeout: true },
      async ({ env, reported, docListeners }) => {
        env.localStorage.setItem(
          'CapacitorUpdater.webViewSession',
          JSON.stringify({ id: 'prev', active: true, href: 'https://app.local/old', started_at: '1', updated_at: '2' }),
        );
        const mod = await import(`../src/webview-stats.ts?test=${++importCounter}`);
        // Calling twice must be idempotent.
        mod.installWebViewStatsReporter();
        expect(env.window.__capgoWebViewErrorReporterInstalled).toBe(true);

        env.dispatchWindowEvent({
          type: 'error',
          target: { src: 'https://app.local/missing.js', tagName: 'SCRIPT' },
        } as unknown as MockEvent);
        env.dispatchWindowEvent({
          type: 'error',
          target: env.window,
          message: 'boom',
          filename: 'app.js',
          lineno: 10,
          colno: 4,
        } as unknown as MockEvent);
        env.dispatchWindowEvent({
          type: 'unhandledrejection',
          reason: new Error('rejected'),
        } as unknown as MockEvent);
        for (const fn of docListeners.get('securitypolicyviolation') ?? []) {
          fn({ violatedDirective: 'script-src', blockedURI: 'https://evil.test' });
        }

        expect(reported.map((p) => p.type)).toEqual([
          'webview_unclean_restart',
          'webview_dom_content_loaded',
          'webview_page_loaded',
          'resource_error',
          'javascript_error',
          'unhandled_rejection',
          'security_policy_violation',
        ]);
      },
    );
  });

  it('waits for DOMContentLoaded when interactive, uses navigation timing when complete, and limits rejection payloads', async () => {
    await withWebViewStatsHarness(
      {
        initialPath: '/timing',
        readyState: 'interactive',
        performance: {
          timeOrigin: 1_700_000_000_000,
          now: () => 5000,
          getEntriesByType: (type: string) =>
            type === 'navigation'
              ? [{ domContentLoadedEventStart: 0, domContentLoadedEventEnd: 0, loadEventStart: 0, loadEventEnd: 0 }]
              : [],
        },
      },
      async ({ env, reported, docListeners, queuedTimeouts }) => {
        await import(`../src/webview-stats.ts?test=${++importCounter}`);
        expect(reported.map((p) => p.type)).toEqual([]);

        (globalThis as Record<string, unknown>).performance = {
          timeOrigin: 1_700_000_000_000,
          now: () => 5000,
          getEntriesByType: (type: string) =>
            type === 'navigation'
              ? [
                  {
                    domContentLoadedEventStart: 320,
                    domContentLoadedEventEnd: 350,
                    loadEventStart: 800,
                    loadEventEnd: 850,
                  },
                ]
              : [],
        };
        for (const fn of docListeners.get('DOMContentLoaded') ?? []) {
          fn({});
        }
        expect(reported.find((p) => p.type === 'webview_dom_content_loaded')).toMatchObject({
          duration_ms: '350',
          page_started_at: '1700000000000',
        });

        const secretPayload = { token: 'secret-value', nested: { big: 'x'.repeat(5000) } };
        env.dispatchWindowEvent({
          type: 'unhandledrejection',
          reason: secretPayload,
        } as unknown as MockEvent);
        expect(reported.find((p) => p.type === 'unhandled_rejection')?.message).toBe('[object Object]');

        const cases: unknown[] = [
          new URL('https://example.com/a'),
          new Date('2026-01-01T00:00:00.000Z'),
          ['a', 'b'],
          { toString: () => 'custom failure' },
        ];
        for (const reason of cases) {
          env.dispatchWindowEvent({ type: 'unhandledrejection', reason } as unknown as MockEvent);
        }
        const rejectionMessages = reported.filter((p) => p.type === 'unhandled_rejection').map((p) => p.message);
        expect(rejectionMessages).toContain('https://example.com/a');
        expect(rejectionMessages).toContain('2026-01-01T00:00:00.000Z');
        expect(rejectionMessages).toContain('a,b');
        expect(rejectionMessages).toContain('custom failure');

        const oversizedError = Object.assign(new Error('e'.repeat(3000)), { stack: 's'.repeat(5000) });
        env.dispatchWindowEvent({
          type: 'unhandledrejection',
          reason: oversizedError,
        } as unknown as MockEvent);
        const bigEntry = reported.filter((p) => p.type === 'unhandled_rejection').at(-1)!;
        expect(bigEntry.message).toHaveLength(2051);
        expect(bigEntry.message.endsWith('...')).toBe(true);
        expect(bigEntry.stack).toHaveLength(4099);
        expect(bigEntry.stack.endsWith('...')).toBe(true);
        expect(queuedTimeouts.length).toBeGreaterThan(0);
      },
    );
  });

  it('uses recorded navigation completion timestamps when loaded after complete', async () => {
    await withWebViewStatsHarness(
      {
        initialPath: '/late',
        readyState: 'complete',
        immediateTimeout: true,
        performance: {
          timeOrigin: 1_700_000_000_000,
          now: () => 9999,
          getEntriesByType: (type: string) =>
            type === 'navigation'
              ? [
                  {
                    domContentLoadedEventStart: 400,
                    domContentLoadedEventEnd: 425,
                    loadEventStart: 1200,
                    loadEventEnd: 1275,
                  },
                ]
              : [],
        },
      },
      async ({ reported }) => {
        await import(`../src/webview-stats.ts?test=${++importCounter}`);
        expect(reported.find((p) => p.type === 'webview_dom_content_loaded')).toMatchObject({
          duration_ms: '425',
          page_started_at: '1700000000000',
        });
        expect(reported.find((p) => p.type === 'webview_page_loaded')).toMatchObject({
          duration_ms: '1275',
          page_started_at: '1700000000000',
        });
      },
    );
  });

  it('emits webview_dom_content_loaded on load fallback when navigation timing is unavailable', async () => {
    await withWebViewStatsHarness(
      {
        initialPath: '/no-nav-timing',
        readyState: 'interactive',
        immediateTimeout: true,
        performance: { timeOrigin: 1_700_000_000_000, now: () => 500, getEntriesByType: () => [] },
      },
      async ({ env, reported }) => {
        await import(`../src/webview-stats.ts?test=${++importCounter}`);
        expect(reported.find((p) => p.type === 'webview_dom_content_loaded')).toBeUndefined();
        // Simulate load firing after DOMContentLoaded was already missed without Navigation Timing.
        env.dispatchWindowEvent(new MockEvent('load'));
        expect(reported.find((p) => p.type === 'webview_dom_content_loaded')).toBeDefined();
        expect(reported.find((p) => p.type === 'webview_page_loaded')).toBeDefined();
      },
    );
  });
});

describe('src/webview-stats-bootstrap.ts', () => {
  it('captures failed entry-script resource errors independently of src/index.ts', async () => {
    const reported: Record<string, string>[] = [];
    const env = installMockBrowser({ initialPath: '/boot', readyState: 'loading' });
    (env.document as unknown as Record<string, unknown>).addEventListener = () => undefined;
    installIosUpdater(env, {
      reportWebViewError: (payload: Record<string, string>) => {
        reported.push(payload);
      },
    });
    await import(`../src/webview-stats-bootstrap.ts?test=${++importCounter}`);
    env.dispatchWindowEvent({
      type: 'error',
      target: { src: 'https://app.local/assets/main.js', tagName: 'SCRIPT' },
    } as unknown as MockEvent);
    expect(reported).toHaveLength(1);
    expect(reported[0]).toMatchObject({
      type: 'resource_error',
      source: 'https://app.local/assets/main.js',
      tag_name: 'SCRIPT',
    });
  });

  it('hands off queued startup errors to installWebViewStatsReporter without duplicate reporting', async () => {
    await withWebViewStatsHarness(
      { initialPath: '/handoff', readyState: 'loading', withPlugin: false },
      async ({ env, reported }) => {
        await import(`../src/webview-stats-bootstrap.ts?test=${++importCounter}`);
        env.dispatchWindowEvent({
          type: 'error',
          target: { src: 'https://app.local/early.js', tagName: 'SCRIPT' },
        } as unknown as MockEvent);
        expect(env.window.__capgoWebViewStartupQueue as unknown[]).toHaveLength(1);

        // Now main bundle becomes available with reportWebViewError and installs full reporter.
        installIosUpdater(env, {
          reportWebViewError: (payload: Record<string, string>) => {
            reported.push(payload);
          },
        });
        await import(`../src/webview-stats.ts?test=${++importCounter}`);
        expect(reported.filter((p) => p.type === 'resource_error')).toHaveLength(1);

        // Subsequent error must only be reported once (bootstrap must defer once full reporter is installed).
        env.dispatchWindowEvent({
          type: 'error',
          target: { src: 'https://app.local/later.js', tagName: 'SCRIPT' },
        } as unknown as MockEvent);
        expect(reported.filter((p) => p.source === 'https://app.local/later.js')).toHaveLength(1);
      },
    );
  });

  it.each([0, 5])('skips surplus rejection reads when startup fills the budget after %i sends', async (sent) => {
    await withWebViewStatsHarness(
      { initialPath: '/startup-budget', readyState: 'loading', withPlugin: false },
      async ({ env, reported }) => {
        await import(`../src/webview-stats-bootstrap.ts?test=${++importCounter}`);
        env.window.__capgoWebViewReportsSent = sent;
        const messages = Array.from({ length: 20 - sent }, (_, i) => `startup ${i}`);
        for (const reason of messages) {
          env.dispatchWindowEvent({ type: 'unhandledrejection', reason } as unknown as MockEvent);
        }
        expect(env.window.__capgoWebViewStartupQueue).toHaveLength(messages.length);
        expect(reported).toHaveLength(0);

        let reads = 0;
        const surplus = {
          type: 'unhandledrejection',
          get reason() {
            reads += 1;
            return 'surplus';
          },
        } as unknown as MockEvent;
        env.dispatchWindowEvent(surplus);
        expect(reads).toBe(0);

        installIosUpdater(env, {
          reportWebViewError: (payload: Record<string, string>) => {
            reported.push(payload);
          },
        });
        await import(`../src/webview-stats.ts?test=${++importCounter}`);
        env.dispatchWindowEvent(surplus);
        expect(reads).toBe(0);
        expect(env.window.__capgoWebViewStartupQueue).toHaveLength(0);
        expect(env.window.__capgoWebViewReportsSent).toBe(20);
        expect(reported.map((payload) => payload.message)).toEqual(messages);
      },
    );
  });

  it('reads rejection reasons once after handoff and skips event details at the shared cap', async () => {
    await withWebViewStatsHarness(
      { initialPath: '/capture-budget', readyState: 'loading' },
      async ({ env, reported, docListeners }) => {
        await import(`../src/webview-stats-bootstrap.ts?test=${++importCounter}`);
        env.window.__capgoWebViewReportsSent = 19;
        await import(`../src/webview-stats.ts?test=${++importCounter}`);

        let reads = 0;
        const rejection = {
          type: 'unhandledrejection',
          get reason() {
            reads += 1;
            return 'last report';
          },
        } as unknown as MockEvent;
        env.dispatchWindowEvent(rejection);
        expect(reads).toBe(1);
        expect(reported).toMatchObject([{ type: 'unhandled_rejection', message: 'last report' }]);
        expect(env.window.__capgoWebViewReportsSent).toBe(20);

        env.dispatchWindowEvent(rejection);
        env.dispatchWindowEvent({
          type: 'error',
          get target() {
            reads += 1;
            return env.window;
          },
        } as unknown as MockEvent);
        for (const listener of docListeners.get('securitypolicyviolation') ?? []) {
          listener({
            get violatedDirective() {
              reads += 1;
              return 'script-src';
            },
          });
        }
        expect(reads).toBe(1);
        expect(reported).toHaveLength(1);
        expect(env.window.__capgoWebViewReportsSent).toBe(20);
      },
    );
  });

  it('deduplicates repeated startup errors before consuming the shared 20-report budget across bootstrap and main reporter', async () => {
    await withWebViewStatsHarness(
      {
        initialPath: '/budget',
        readyState: 'loading',
        immediateTimeout: true,
        performance: { timeOrigin: 1_700_000_000_000, now: () => 100, getEntriesByType: () => [] },
      },
      async ({ env, reported }) => {
        await import(`../src/webview-stats-bootstrap.ts?test=${++importCounter}`);
        for (let i = 0; i < 25; i += 1) {
          env.dispatchWindowEvent({
            type: 'error',
            target: { src: 'https://app.local/repeated.js', tagName: 'SCRIPT' },
          } as unknown as MockEvent);
        }
        expect(reported).toHaveLength(1);

        // Emit 17 more distinct startup errors (18 total sent by bootstrap).
        for (let i = 0; i < 17; i += 1) {
          env.dispatchWindowEvent({
            type: 'error',
            target: { src: `https://app.local/boot-${i}.js`, tagName: 'SCRIPT' },
          } as unknown as MockEvent);
        }
        expect(reported).toHaveLength(18);

        await import(`../src/webview-stats.ts?test=${++importCounter}`);
        expect(reported).toHaveLength(18);
        // Duplicate of an error already sent by bootstrap must be skipped before budget exhaustion.
        env.dispatchWindowEvent({
          type: 'error',
          target: { src: 'https://app.local/repeated.js', tagName: 'SCRIPT' },
        } as unknown as MockEvent);
        expect(reported).toHaveLength(18);
        // Main reporter may fill only the remaining 2 slots up to the shared cap of 20.
        for (let i = 0; i < 5; i += 1) {
          env.dispatchWindowEvent({
            type: 'error',
            target: { src: `https://app.local/main-${i}.js`, tagName: 'SCRIPT' },
          } as unknown as MockEvent);
        }
        expect(reported).toHaveLength(20);
        expect(env.window.__capgoWebViewReportsSent).toBe(20);
        expect(reported.slice(-2).map((p) => p.source)).toEqual([
          'https://app.local/main-0.js',
          'https://app.local/main-1.js',
        ]);
      },
    );
  });

  it('does not collide distinct error tuples containing pipe characters', async () => {
    await withWebViewStatsHarness(
      { initialPath: '/dedupe-pipe', readyState: 'complete', immediateTimeout: true },
      async ({ env, reported }) => {
        await import(`../src/webview-stats-bootstrap.ts?test=${++importCounter}`);
        env.dispatchWindowEvent({
          type: 'error',
          target: env.window,
          message: 'a|b',
          filename: 'c',
          lineno: 1,
          colno: 2,
        } as unknown as MockEvent);
        env.dispatchWindowEvent({
          type: 'error',
          target: env.window,
          message: 'a',
          filename: 'b|c',
          lineno: 1,
          colno: 2,
        } as unknown as MockEvent);
        expect(reported.filter((p) => p.type === 'javascript_error')).toHaveLength(2);
      },
    );
  });
});

describe('src/js-logger.ts', () => {
  it('is a no-op outside native iOS (web and native Android)', async () => {
    const webEnv = installMockBrowser({ initialPath: '/', readyState: 'complete' });
    webEnv.window.Capacitor = {
      isNativePlatform: () => false,
      getPlatform: () => 'web',
    };
    await import(`../src/js-logger.ts?test=${++importCounter}`);
    expect(webEnv.window.__capgoJSLoggerInstalled).toBeUndefined();

    restoreGlobals();
    const androidEnv = installMockBrowser({ initialPath: '/', readyState: 'complete' });
    androidEnv.window.Capacitor = {
      isNativePlatform: () => true,
      getPlatform: () => 'android',
    };
    await import(`../src/js-logger.ts?test=${++importCounter}`);
    expect(androidEnv.window.__capgoJSLoggerInstalled).toBeUndefined();
  });

  it('forwards allowlisted log levels from window events and native __capgoJSLog listener on iOS', async () => {
    let listenerCb: ((payload: { level?: unknown; message?: unknown }) => void) | null = null;
    const env = installMockBrowser({ initialPath: '/', readyState: 'complete' });
    installIosUpdater(env, {
      addListener: (eventName: string, cb: (payload: { level?: unknown; message?: unknown }) => void) => {
        if (eventName === '__capgoJSLog') {
          listenerCb = cb;
        }
        return Promise.resolve({ remove: async () => undefined });
      },
    });
    const calls: string[] = [];
    const origError = console.error;
    const origWarn = console.warn;
    const origInfo = console.info;
    const origDebug = console.debug;
    console.error = (m: unknown) => calls.push(`error:${String(m)}`);
    console.warn = (m: unknown) => calls.push(`warn:${String(m)}`);
    console.info = (m: unknown) => calls.push(`info:${String(m)}`);
    console.debug = (m: unknown) => calls.push(`debug:${String(m)}`);
    try {
      await import(`../src/js-logger.ts?test=${++importCounter}`);
      expect(listenerCb).not.toBeNull();
      listenerCb!({ level: 'info', message: 'startup-buffered' });
      for (const level of ['error', 'warn', 'info', 'debug', 'toString', 'constructor', 'silent']) {
        env.dispatchWindowEvent(
          new MockCustomEvent('CapacitorUpdaterLog', { detail: { level, message: `msg-${level}` } }),
        );
      }
      env.dispatchWindowEvent(new MockCustomEvent('CapacitorUpdaterLog', { detail: { level: 'error', message: 123 } }));
      env.dispatchWindowEvent(new MockCustomEvent('CapacitorUpdaterLog'));
      expect(calls).toEqual([
        'info:startup-buffered',
        'error:msg-error',
        'warn:msg-warn',
        'info:msg-info',
        'debug:msg-debug',
      ]);
    } finally {
      console.error = origError;
      console.warn = origWarn;
      console.info = origInfo;
      console.debug = origDebug;
    }
  });

  it('retries __capgoJSLog subscription after a rejected addListener promise', async () => {
    const env = installMockBrowser({ initialPath: '/', readyState: 'complete' });
    (env.document as unknown as Record<string, unknown>).addEventListener = () => undefined;
    const origInfo = console.info;
    const calls: string[] = [];
    let attempts = 0;
    let activeCallback: ((payload: { level?: unknown; message?: unknown }) => void) | null = null;
    console.info = (m: unknown) => calls.push(String(m));
    installIosUpdater(env, {
      addListener: (_eventName: string, cb: (payload: { level?: unknown; message?: unknown }) => void) => {
        attempts += 1;
        if (attempts === 1) {
          return Promise.reject(new Error('bridge not ready'));
        }
        activeCallback = cb;
        return Promise.resolve({ remove: async () => undefined });
      },
    });

    try {
      await withQueuedTimeouts(async (retryCallbacks) => {
        await import(`../src/js-logger.ts?test=${++importCounter}`);
        await Promise.resolve();
        await Promise.resolve();
        expect(env.window.__capgoJSLoggerNativeSubscribed).toBe(false);
        expect(retryCallbacks).toHaveLength(1);
        retryCallbacks.shift()!();
        expect(attempts).toBe(2);
        expect(env.window.__capgoJSLoggerNativeSubscribed).toBe(true);
        activeCallback!({ level: 'info', message: 'after-retry' });
        expect(calls).toEqual(['after-retry']);
      });
    } finally {
      console.info = origInfo;
    }
  });

  it('retries __capgoKeepUrlPathAfterReload subscription after a rejected addListener promise', async () => {
    const env = installMockBrowser({ initialPath: '/fresh', readyState: 'complete' });
    (env.document as unknown as Record<string, unknown>).addEventListener = () => undefined;
    let attempts = 0;
    let activeCallback: ((payload: { enabled?: boolean }) => void) | null = null;
    installIosUpdater(env, {
      addListener: (_eventName: string, cb: (payload: { enabled?: boolean }) => void) => {
        attempts += 1;
        if (attempts === 1) {
          return Promise.reject(new Error('bridge not ready'));
        }
        activeCallback = cb;
        return Promise.resolve({ remove: async () => undefined });
      },
    });

    await withQueuedTimeouts(async (retryCallbacks) => {
      await loadHistoryFresh();
      await Promise.resolve();
      await Promise.resolve();
      expect(env.window.__capgoKeepUrlPathNativeSubscribed).toBe(false);
      expect(retryCallbacks).toHaveLength(1);
      retryCallbacks.shift()!();
      expect(attempts).toBe(2);
      expect(env.window.__capgoKeepUrlPathNativeSubscribed).toBe(true);
      activeCallback!({ enabled: true });
      expect(env.localStorage.getItem('__capgo_keep_url_path_after_reload')).toBe('1');
    });
  });
});

describe('wrapCapacitorUpdaterPlugin (src/index.ts)', () => {
  it('uses default ready metadata provider and marks stalePage after CapacitorUpdaterReloading', async () => {
    const env = installMockBrowser({ initialPath: '/', readyState: 'complete' });
    const { wrapCapacitorUpdaterPlugin } = await import(`../src/index.ts?test=${++importCounter}`);
    const received: Record<string, unknown>[] = [];
    const fakePlugin = {
      notifyAppReady: async (arg?: Record<string, unknown>) => {
        if (arg) {
          received.push(arg);
        }
        return { bundle: { id: 'builtin' } };
      },
    } as never;

    const wrapped = wrapCapacitorUpdaterPlugin(fakePlugin, { getPlatform: () => 'ios' });
    await wrapped.notifyAppReady();
    expect(received).toHaveLength(1);
    expect(typeof received[0].pageToken).toBe('string');
    expect((received[0].pageToken as string).length).toBeGreaterThan(0);
    expect(typeof received[0].pageOriginMs).toBe('number');
    expect(received[0].stalePage).toBe(false);

    env.dispatchWindowEvent(new MockCustomEvent('CapacitorUpdaterReloading', { detail: { generation: 2 } }));
    await wrapped.notifyAppReady();
    expect(received).toHaveLength(2);
    expect(received[1].pageToken).toBe(received[0].pageToken);
    expect(received[1].stalePage).toBe(true);
  });

  it('re-subscribes internal listeners after removeAllListeners on iOS without duplicate logs', async () => {
    const env = installMockBrowser({ initialPath: '/fresh', readyState: 'complete' });
    (env.document as unknown as Record<string, unknown>).addEventListener = () => undefined;
    const listeners = new Map<string, ((payload: unknown) => void)[]>();
    const rawPlugin = {
      addListener: async (eventName: string, cb: (payload: unknown) => void) => {
        const list = listeners.get(eventName) ?? [];
        list.push(cb);
        listeners.set(eventName, list);
        return {
          remove: async () => {
            const current = listeners.get(eventName) ?? [];
            listeners.set(
              eventName,
              current.filter((entry) => entry !== cb),
            );
          },
        };
      },
      removeAllListeners: async () => {
        listeners.clear();
      },
    };
    env.window.Capacitor = {
      isNativePlatform: () => true,
      getPlatform: () => 'ios',
      Plugins: {
        CapacitorUpdater: rawPlugin,
      },
    };

    const calls: string[] = [];
    const origInfo = console.info;
    console.info = (m: unknown) => calls.push(String(m));
    try {
      const { wrapCapacitorUpdaterPlugin } = await import(`../src/index.ts?test=${++importCounter}`);
      await import(`../src/history.ts?test=${++importCounter}`);
      await import(`../src/js-logger.ts?test=${++importCounter}`);
      expect(listeners.get('__capgoJSLog') ?? []).toHaveLength(1);
      expect(listeners.get('__capgoKeepUrlPathAfterReload') ?? []).toHaveLength(1);

      const wrapped = wrapCapacitorUpdaterPlugin(rawPlugin as never, { getPlatform: () => 'ios' });
      await wrapped.removeAllListeners();
      expect(listeners.get('__capgoJSLog') ?? []).toHaveLength(1);
      expect(listeners.get('__capgoKeepUrlPathAfterReload') ?? []).toHaveLength(1);

      for (const cb of listeners.get('__capgoJSLog') ?? []) {
        cb({ level: 'info', message: 'after-clear' });
      }
      expect(calls).toEqual(['after-clear']);
    } finally {
      console.info = origInfo;
    }
  });

  for (const enabled of [true, false]) {
    it(`buffers only URLs through fresh iOS listener retries and traversal (enabled=${enabled})`, async () => {
      const env = installMockBrowser({ initialPath: '/fresh', readyState: 'complete' });
      installIosUpdater(env);
      let reads = 0;
      let currentState: unknown = null;
      Object.defineProperty(env.history, 'state', {
        get() {
          reads++;
          return currentState;
        },
        set(value) {
          currentState = value;
        },
      });

      await withQueuedTimeouts(async (retries) => {
        await loadHistoryFresh();
        env.history.pushState({ page: 1 }, '', '/one');
        env.history.replaceState({ page: 2 }, '', '/two');
        const { getCallback } = captureKeepUrlPathListener(env);
        retries.shift()!();
        env.history.pushState({ page: 3 }, '', '/three');
        env.history.go(-1);
        expect(currentState).toEqual({ page: 2 });
        expect(reads).toBe(0);
        expect(env.sessionStorage.getItem('__capgo_history_stack__')).toBeNull();

        getCallback()!({ enabled });
        const stored = env.sessionStorage.getItem('__capgo_history_stack__');
        expect(JSON.parse(stored ?? 'null')).toEqual(
          enabled ? { stack: ['/fresh', '/two', '/three'], index: 1 } : null,
        );
        expect(env.goCalls).toEqual([-1]);
      });
    });
  }

  it('buffers startup navigation before native keepUrlPathAfterReload flag arrives on iOS', async () => {
    const env = installMockBrowser({ initialPath: '/fresh', readyState: 'complete' });
    const { getCallback } = captureKeepUrlPathListener(env);

    await loadHistoryFresh();
    expect(getCallback()).not.toBeNull();
    env.history.pushState({}, '', '/next');
    // Not written to sessionStorage until native confirms keepUrlPathAfterReload is enabled.
    expect(env.sessionStorage.getItem('__capgo_history_stack__')).toBeNull();

    getCallback()!({ enabled: true });
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/fresh', '/next'],
      index: 1,
    });
    expect(env.localStorage.getItem('__capgo_keep_url_path_after_reload')).toBe('1');
  });

  it('persists buffered iOS startup navigation after a transient read failure during deferred init', async () => {
    const env = installMockBrowser({ initialPath: '/start', readyState: 'complete' });
    const { getCallback } = captureKeepUrlPathListener(env);
    const origGet = env.sessionStorage.getItem.bind(env.sessionStorage);
    let failReads = true;
    env.sessionStorage.getItem = (key: string) => {
      if (failReads) {
        throw new Error('SecurityError');
      }
      return origGet(key);
    };
    await loadHistoryFresh();
    failReads = false;
    env.history.pushState({}, '', '/one');
    env.history.pushState({}, '', '/two');
    await Promise.resolve();

    getCallback()!({ enabled: true });
    expect(JSON.parse(origGet('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/start', '/one', '/two'],
      index: 2,
    });
  });

  it('discards buffered startup navigation and unpatches history when native flag is false', async () => {
    const env = installMockBrowser({ initialPath: '/fresh', readyState: 'complete' });
    const origPush = env.history.pushState;
    const origReplace = env.history.replaceState;
    const { getCallback } = captureKeepUrlPathListener(env);

    await loadHistoryFresh();
    env.history.pushState({}, '', '/next');
    getCallback()!({ enabled: false });
    expect(env.sessionStorage.getItem('__capgo_history_stack__')).toBeNull();
    expect(env.localStorage.getItem('__capgo_keep_url_path_after_reload')).toBeNull();
    expect(env.history.pushState).toBe(origPush);
    expect(env.history.replaceState).toBe(origReplace);
  });

  it('defers restoring cached iOS history until native authorizes keepUrlPathAfterReload', async () => {
    const env = installMockBrowser({
      initialPath: '/start',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const { getCallback } = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    expect(env.browserStack).toEqual(['/start']);
    expect(env.popstateEvents).toHaveLength(0);

    getCallback()!({ enabled: false });
    expect(env.browserStack).toEqual(['/start']);
    expect(env.popstateEvents).toHaveLength(0);
    expect(env.localStorage.getItem('__capgo_keep_url_path_after_reload')).toBeNull();
    expect(env.sessionStorage.getItem('__capgo_history_stack__')).toBeNull();

    restoreGlobals();
    const env2 = installMockBrowser({
      initialPath: '/start',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listener2 = captureKeepUrlPathListener(env2);
    await loadHistoryFresh();
    expect(env2.browserStack).toEqual(['/start']);
    expect(env2.popstateEvents).toHaveLength(0);

    listener2.getCallback()!({ enabled: true });
    expect(env2.browserStack).toEqual(['/a', '/b']);
    expect(env2.popstateEvents).toHaveLength(1);
  });

  it('merges buffered startup replaceState and pushState into saved iOS history when native authorizes', async () => {
    const env = installMockBrowser({
      initialPath: '/start',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listener = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    env.history.replaceState({}, '', '/login');
    listener.getCallback()!({ enabled: true });
    expect(env.browserStack).toEqual(['/a', '/login']);
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/a', '/login'],
      index: 1,
    });

    restoreGlobals();
    const env2 = installMockBrowser({
      initialPath: '/start',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listener2 = captureKeepUrlPathListener(env2);
    await loadHistoryFresh();
    env2.history.pushState({}, '', '/step');
    listener2.getCallback()!({ enabled: true });
    expect(env2.browserStack).toEqual(['/a', '/b', '/step']);
    expect(env2.browserIndex).toBe(2);
    expect(JSON.parse(env2.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/a', '/b', '/step'],
      index: 2,
    });
  });

  it('rewinds multiple pre-authorization pushes and Back traversals without duplicate browser entries', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listener = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    env.history.pushState({}, '', '/c');
    env.history.pushState({}, '', '/d');
    listener.getCallback()!({ enabled: true });
    expect(env.browserStack).toEqual(['/a', '/b', '/c', '/d']);
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/a', '/b', '/c', '/d'],
      index: 3,
    });
    const visitedBack: string[] = [];
    for (let i = 0; i < 4; i += 1) {
      env.history.go(-1);
      visitedBack.push(env.browserStack[env.browserIndex]);
    }
    expect(visitedBack).toEqual(['/c', '/b', '/a', '/a']);

    restoreGlobals();
    const env2 = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
      asyncGo: true,
    });
    const listener2 = captureKeepUrlPathListener(env2);
    await loadHistoryFresh();
    env2.history.pushState({}, '', '/c');
    env2.history.pushState({}, '', '/d');
    env2.history.go(-1);
    await env2.flushPendingGoPopstates();
    listener2.getCallback()!({ enabled: true });
    // Flush rewind traversal to /b, then restore traversal to /c.
    await env2.flushPendingGoPopstates();
    await env2.flushPendingGoPopstates();
    expect(env2.browserStack).toEqual(['/a', '/b', '/c', '/d']);
    expect(env2.browserIndex).toBe(2);
    expect(env2.browserStack[env2.browserIndex]).toBe('/c');
    expect(JSON.parse(env2.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/a', '/b', '/c', '/d'],
      index: 2,
    });
  });

  it('compacts more than 200 startup operations into a bounded 100-entry stack without losing tail context', async () => {
    const env = installMockBrowser({ initialPath: '/init', readyState: 'complete' });
    const listener = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    for (let i = 0; i < 205; i += 1) {
      env.history.pushState({}, '', `/p${i}`);
    }
    env.history.replaceState({}, '', '/final');
    listener.getCallback()!({ enabled: true });
    const stored = JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}') as {
      stack: string[];
      index: number;
    };
    expect(stored.stack).toHaveLength(100);
    expect(stored.index).toBe(99);
    expect(stored.stack.slice(-2)).toEqual(['/p203', '/final']);
  });

  it('tracks physical rewind distance through DOMContentLoaded including post-authorization pushes and Back', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'loading',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listener = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    env.history.pushState({}, '', '/c');
    listener.getCallback()!({ enabled: true });
    env.history.pushState({}, '', '/d');
    env.document.readyState = 'interactive';
    env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));
    expect(env.browserStack).toEqual(['/a', '/b', '/c', '/d']);
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/a', '/b', '/c', '/d'],
      index: 3,
    });

    restoreGlobals();
    const env2 = installMockBrowser({
      initialPath: '/b',
      readyState: 'loading',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listener2 = captureKeepUrlPathListener(env2);
    await loadHistoryFresh();
    env2.history.pushState({}, '', '/c');
    listener2.getCallback()!({ enabled: true });
    env2.history.pushState({}, '', '/d');
    env2.history.go(-1);
    env2.document.readyState = 'interactive';
    env2.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));
    expect(env2.browserStack).toEqual(['/a', '/b', '/c', '/d']);
    expect(env2.browserIndex).toBe(2);
    expect(JSON.parse(env2.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/a', '/b', '/c', '/d'],
      index: 2,
    });
  });

  it('aborts ambiguous repeated-URL replay without Navigation API and rewinds exactly when Navigation API is present', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listener = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    env.history.pushState(null, '', '/c');
    env.history.pushState(null, '', '/b');
    env.history.go(-1);
    env.history.go(1);
    listener.getCallback()!({ enabled: true });
    expect(env.browserStack).toEqual(['/b', '/c', '/b']);
    env.history.pushState({}, '', '/next');
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}').stack.at(-1)).toBe('/next');

    restoreGlobals();
    const envNav = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    envNav.window.navigation = {
      get currentEntry() {
        return { index: envNav.browserIndex };
      },
    };
    const listenerNav = captureKeepUrlPathListener(envNav);
    await loadHistoryFresh();
    envNav.history.pushState({}, '', '/c');
    envNav.history.pushState({}, '', '/b');
    envNav.history.go(-1);
    envNav.history.go(1);
    listenerNav.getCallback()!({ enabled: true });
    expect(envNav.browserStack).toEqual(['/a', '/b', '/c', '/b']);
    expect(envNav.browserIndex).toBe(3);
  });

  it('aborts replay and resumes tracking when rewind history.go throws or silently no-ops', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listener = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    env.history.pushState({}, '', '/c');
    env.history.go = () => {
      throw new Error('blocked rewind');
    };
    listener.getCallback()!({ enabled: true });
    expect(env.browserStack).toEqual(['/b', '/c']);
    env.history.pushState({}, '', '/d');
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}').stack).toEqual([
      '/a',
      '/b',
      '/c',
      '/d',
    ]);

    restoreGlobals();
    await withQueuedTimeouts(async (timers) => {
      const env2 = installMockBrowser({
        initialPath: '/b',
        readyState: 'complete',
        keepFlag: true,
        stored: { stack: ['/a', '/b'], index: 1 },
      });
      const listener2 = captureKeepUrlPathListener(env2);
      await loadHistoryFresh();
      env2.history.pushState({}, '', '/c');
      env2.history.go = () => undefined;
      listener2.getCallback()!({ enabled: true });
      expect(timers).toHaveLength(1);
      timers.shift()!();
      expect(env2.browserStack).toEqual(['/b', '/c']);
      env2.history.pushState({}, '', '/d');
      expect(JSON.parse(env2.sessionStorage.getItem('__capgo_history_stack__') ?? '{}').stack).toEqual([
        '/a',
        '/b',
        '/c',
        '/d',
      ]);
    });
  });

  it('preserves intervening navigation and active state while async rewind is pending, and disambiguates cloned object states', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
      asyncGo: true,
    });
    const listener = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    env.history.pushState({ step: 'c' }, '', '/c');
    listener.getCallback()!({ enabled: true });
    env.history.replaceState({ from: 'auth' }, '', '/login');
    await env.flushPendingGoPopstates();
    expect(env.browserStack).toEqual(['/a', '/b', '/login']);
    expect(env.history.state).toEqual({ from: 'auth' });
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}').stack).toEqual([
      '/a',
      '/b',
      '/login',
    ]);

    restoreGlobals();
    const envClone = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listenerClone = captureKeepUrlPathListener(envClone);
    await loadHistoryFresh();
    envClone.history.replaceState({ id: 1 }, '', '/b');
    envClone.history.pushState({ id: 2 }, '', '/c');
    envClone.history.pushState({ id: 3 }, '', '/b');
    envClone.history.go(-1);
    envClone.history.go(1);
    listenerClone.getCallback()!({ enabled: true });
    expect(envClone.browserStack).toEqual(['/a', '/b', '/c', '/b']);
    expect(envClone.history.state).toEqual({ id: 3 });

    restoreGlobals();
    await withQueuedTimeouts(async (timers) => {
      const envLate = installMockBrowser({
        initialPath: '/b',
        readyState: 'complete',
        keepFlag: true,
        stored: { stack: ['/a', '/b'], index: 1 },
        asyncGo: true,
      });
      const listenerLate = captureKeepUrlPathListener(envLate);
      await loadHistoryFresh();
      envLate.history.pushState({ step: 'c' }, '', '/c');
      listenerLate.getCallback()!({ enabled: true });
      // Competing popstate at an unrelated URL must not trigger premature rebuild.
      envLate.setLocationPath('/other');
      envLate.dispatchWindowEvent(new MockEvent('popstate'));
      expect(envLate.browserStack).toEqual(['/b', '/c']);
      // Fire 250ms timeout before the delayed rewind completes; duplicate enabled events must not re-enter early.
      timers.shift()!();
      envLate.dispatchWindowEvent(
        new MockCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', { detail: { enabled: true } }),
      );
      expect(envLate.browserStack).toEqual(['/b', '/c']);
      await envLate.flushPendingGoPopstates();
      expect(envLate.browserStack).toEqual(['/a', '/b', '/c']);
      expect(envLate.history.state).toEqual({ step: 'c' });
    });
  });

  it('snapshots mutable startup state, applies state to non-tail popstate restore, and keeps rewind origin across trimming', async () => {
    const envMut = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listenerMut = captureKeepUrlPathListener(envMut);
    await loadHistoryFresh();
    const mutableState = { from: 'initial' };
    envMut.history.pushState(mutableState, '', '/c');
    mutableState.from = 'mutated';
    envMut.history.pushState({ from: 'tail' }, '', '/d');
    listenerMut.getCallback()!({ enabled: true });
    expect(envMut.browserStack).toEqual(['/a', '/b', '/c', '/d']);
    expect(envMut.history.state).toEqual({ from: 'tail' });
    envMut.history.go(-1);
    expect(envMut.browserStack[envMut.browserIndex]).toBe('/c');
    expect(envMut.history.state).toEqual({ from: 'initial' });

    restoreGlobals();
    const envNonTail = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listenerNonTail = captureKeepUrlPathListener(envNonTail);
    await loadHistoryFresh();
    envNonTail.history.pushState({ step: 'c' }, '', '/c');
    envNonTail.history.pushState({ step: 'd' }, '', '/d');
    envNonTail.history.go(-1);
    listenerNonTail.getCallback()!({ enabled: true });
    expect(envNonTail.browserStack).toEqual(['/a', '/b', '/c', '/d']);
    expect(envNonTail.browserIndex).toBe(2);
    expect(envNonTail.history.state).toEqual({ step: 'c' });
    envNonTail.history.go(1);
    expect(envNonTail.browserStack[envNonTail.browserIndex]).toBe('/d');
    expect(envNonTail.history.state).toEqual({ step: 'd' });

    restoreGlobals();
    const envBranch = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listenerBranch = captureKeepUrlPathListener(envBranch);
    await loadHistoryFresh();
    envBranch.history.pushState({ step: 'c' }, '', '/c');
    envBranch.history.pushState({ step: 'd' }, '', '/d');
    envBranch.history.go(-1);
    envBranch.history.pushState({ step: 'e' }, '', '/e');
    listenerBranch.getCallback()!({ enabled: true });
    expect(envBranch.browserStack).toEqual(['/a', '/b', '/c', '/e']);
    expect(envBranch.history.state).toEqual({ step: 'e' });
    envBranch.history.go(-1);
    expect(envBranch.browserStack[envBranch.browserIndex]).toBe('/c');
    expect(envBranch.history.state).toEqual({ step: 'c' });

    restoreGlobals();
    const envTrim = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
      asyncGo: true,
    });
    const listenerTrim = captureKeepUrlPathListener(envTrim);
    await loadHistoryFresh();
    for (let i = 0; i < 205; i += 1) {
      envTrim.history.pushState({}, '', `/p${i}`);
    }
    listenerTrim.getCallback()!({ enabled: true });
    await envTrim.flushPendingGoPopstates();
    expect(envTrim.browserStack).toHaveLength(100);
    expect(envTrim.browserStack.at(-1)).toBe('/p204');
  });

  it('preserves history.state updated by an earlier popstate listener instead of stale event.state', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listener = captureKeepUrlPathListener(env);
    let capturedEventState: unknown = undefined;
    let replaceRuns = 0;
    (
      env.window as { addEventListener: (type: string, fn: Listener, opts?: { once?: boolean }) => void }
    ).addEventListener('popstate', (ev) => {
      capturedEventState = (ev as MockEvent & { state?: unknown }).state;
      if (replaceRuns === 0 && String((env.window.location as { href: string }).href).endsWith('/c')) {
        replaceRuns += 1;
        env.history.replaceState({ v: 2 }, '', '/c');
      }
    });
    await loadHistoryFresh();
    env.history.pushState({ v: 1 }, '', '/c');
    env.history.pushState({ v: 9 }, '', '/d');
    env.history.go(-1);
    expect(capturedEventState).toEqual({ v: 1 });
    listener.getCallback()!({ enabled: true });
    expect(replaceRuns).toBe(1);
    expect(env.browserStack).toEqual(['/a', '/b', '/c', '/d']);
    expect(env.browserIndex).toBe(2);
    expect(env.history.state).toEqual({ v: 2 });
    env.history.go(1);
    expect(env.browserStack[env.browserIndex]).toBe('/d');
    expect(env.history.state).toEqual({ v: 9 });

    restoreGlobals();
    const envDup = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    let dupReplaceRuns = 0;
    (
      envDup.window as { addEventListener: (type: string, fn: Listener, opts?: { once?: boolean }) => void }
    ).addEventListener('popstate', () => {
      if (dupReplaceRuns === 0 && String((envDup.window.location as { href: string }).href).endsWith('/b')) {
        dupReplaceRuns += 1;
        envDup.history.replaceState({ id: 0 }, '', '/b');
      }
    });
    const listenerDup = captureKeepUrlPathListener(envDup);
    await loadHistoryFresh();
    envDup.history.replaceState({ id: 0 }, '', '/b');
    envDup.history.pushState({ id: 1 }, '', '/b');
    envDup.history.pushState({ id: 2 }, '', '/d');
    envDup.history.go(-1);
    listenerDup.getCallback()!({ enabled: true });
    expect(dupReplaceRuns).toBe(1);
    expect(envDup.browserStack).toEqual(['/a', '/b', '/b', '/d']);
    expect(envDup.browserIndex).toBe(2);
    expect(envDup.history.state).toEqual({ id: 0 });
    envDup.history.go(1);
    expect(envDup.browserStack[envDup.browserIndex]).toBe('/d');
    expect(envDup.history.state).toEqual({ id: 2 });
  });

  it('reconciles traversed entry in restored history before an earlier popstate listener calls pushState', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    env.window.__capgoKeepUrlPathAfterReload = true;
    let pushed = false;
    (
      env.window as { addEventListener: (type: string, fn: Listener, opts?: { once?: boolean }) => void }
    ).addEventListener('popstate', () => {
      if (!pushed && String((env.window.location as { href: string }).href).endsWith('/c')) {
        pushed = true;
        env.history.pushState({}, '', '/e');
      }
    });
    await loadHistoryFresh();
    env.history.pushState({}, '', '/c');
    env.history.pushState({}, '', '/d');
    env.history.go(-1);
    expect(pushed).toBe(true);
    expect(env.browserStack).toEqual(['/a', '/b', '/c', '/e']);
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/a', '/b', '/c', '/e'],
      index: 3,
    });
  });

  it('recognizes active and delayed rewind completion when an earlier popstate listener redirects via replaceState', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
      asyncGo: true,
    });
    let redirected = false;
    (
      env.window as { addEventListener: (type: string, fn: Listener, opts?: { once?: boolean }) => void }
    ).addEventListener('popstate', () => {
      if (!redirected && String((env.window.location as { href: string }).href).endsWith('/b')) {
        redirected = true;
        env.history.replaceState({ redirected: true }, '', '/login');
      }
    });
    const listener = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    env.history.pushState({ step: 'c' }, '', '/c');
    listener.getCallback()!({ enabled: true });
    await env.flushPendingGoPopstates();
    expect(redirected).toBe(true);
    expect(env.browserStack).toEqual(['/a', '/b', '/login']);
    expect(env.browserIndex).toBe(2);
    expect(env.history.state).toEqual({ redirected: true });
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/a', '/b', '/login'],
      index: 2,
    });

    restoreGlobals();
    await withQueuedTimeouts(async (timers) => {
      const envLate = installMockBrowser({
        initialPath: '/b',
        readyState: 'complete',
        keepFlag: true,
        stored: { stack: ['/a', '/b'], index: 1 },
        asyncGo: true,
      });
      let lateRedirected = false;
      (
        envLate.window as { addEventListener: (type: string, fn: Listener, opts?: { once?: boolean }) => void }
      ).addEventListener('popstate', () => {
        if (!lateRedirected && String((envLate.window.location as { href: string }).href).endsWith('/b')) {
          lateRedirected = true;
          envLate.history.replaceState({ redirected: true }, '', '/login');
        }
      });
      const listenerLate = captureKeepUrlPathListener(envLate);
      await loadHistoryFresh();
      envLate.history.pushState({ step: 'c' }, '', '/c');
      listenerLate.getCallback()!({ enabled: true });
      timers.shift()!();
      await envLate.flushPendingGoPopstates();
      expect(lateRedirected).toBe(true);
      expect(envLate.browserStack).toEqual(['/a', '/b', '/login']);
      expect(envLate.browserIndex).toBe(2);
      expect(envLate.history.state).toEqual({ redirected: true });
    });
  });

  it('keeps popstate reconciliation marker alive across browser callback microtask checkpoints', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
      asyncGo: true,
    });
    const listener = captureKeepUrlPathListener(env);
    let replaceRuns = 0;
    (
      env.window as { addEventListener: (type: string, fn: Listener, opts?: { once?: boolean }) => void }
    ).addEventListener('popstate', () => {
      if (replaceRuns === 0 && String((env.window.location as { href: string }).href).endsWith('/c')) {
        replaceRuns += 1;
        env.history.replaceState({ v: 2 }, '', '/c');
      }
    });
    await loadHistoryFresh();
    env.history.pushState({ v: 1 }, '', '/c');
    env.history.pushState({ v: 9 }, '', '/d');
    env.history.go(-1);
    await env.flushPendingGoPopstates();
    listener.getCallback()!({ enabled: true });
    await env.flushPendingGoPopstates();
    await env.flushPendingGoPopstates();
    expect(replaceRuns).toBe(1);
    expect(env.browserStack).toEqual(['/a', '/b', '/c', '/d']);
    expect(env.browserIndex).toBe(2);
    expect(env.history.state).toEqual({ v: 2 });
  });

  it('defers rewind cancellation until native pushState succeeds', async () => {
    const envRejected = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
      asyncGo: true,
    });
    let rejectedThrew = false;
    (
      envRejected.window as { addEventListener: (type: string, fn: Listener, opts?: { once?: boolean }) => void }
    ).addEventListener('popstate', () => {
      if (!rejectedThrew && String((envRejected.window.location as { href: string }).href).endsWith('/b')) {
        try {
          envRejected.history.pushState(() => undefined, '', '/d');
        } catch {
          rejectedThrew = true;
        }
      }
    });
    const listenerRejected = captureKeepUrlPathListener(envRejected);
    await loadHistoryFresh();
    envRejected.history.pushState({ step: 'c' }, '', '/c');
    listenerRejected.getCallback()!({ enabled: true });
    await envRejected.flushPendingGoPopstates();
    expect(rejectedThrew).toBe(true);
    expect(envRejected.browserStack).toEqual(['/a', '/b', '/c']);
    expect(envRejected.browserIndex).toBe(2);
    expect(envRejected.history.state).toEqual({ step: 'c' });

    restoreGlobals();
    const envAccepted = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
      asyncGo: true,
    });
    let pushed = false;
    (
      envAccepted.window as { addEventListener: (type: string, fn: Listener, opts?: { once?: boolean }) => void }
    ).addEventListener('popstate', () => {
      if (!pushed && String((envAccepted.window.location as { href: string }).href).endsWith('/b')) {
        pushed = true;
        envAccepted.history.pushState({ ok: true }, '', '/d');
      }
    });
    const listenerAccepted = captureKeepUrlPathListener(envAccepted);
    await loadHistoryFresh();
    envAccepted.history.pushState({ step: 'c' }, '', '/c');
    listenerAccepted.getCallback()!({ enabled: true });
    await envAccepted.flushPendingGoPopstates();
    expect(pushed).toBe(true);
    expect(envAccepted.browserStack).toEqual(['/b', '/d']);
    expect(envAccepted.browserIndex).toBe(1);
    expect(envAccepted.history.state).toEqual({ ok: true });
    expect(JSON.parse(envAccepted.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/a', '/b', '/c', '/d'],
      index: 3,
    });
  });

  it('resolves queued async go() delta against current browserIndex at flush time', async () => {
    const env = installMockBrowser({
      initialPath: '/a',
      readyState: 'complete',
      asyncGo: true,
    });
    env.history.pushState({ step: 'b' }, '', '/b');
    env.history.go(-1);
    env.history.pushState({ step: 'c' }, '', '/c');
    await env.flushPendingGoPopstates();
    expect(env.browserStack).toEqual(['/a', '/b', '/c']);
    expect(env.browserIndex).toBe(1);
    expect(env.history.state).toEqual({ step: 'b' });
  });

  it('reconciles intervening pushState calls made while an async pre-restore rewind is pending', async () => {
    // Codex P2 scenario: saved ['/a', '/b'], startup push /c, native auth, intervening push /d before queued go(-1).
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
      asyncGo: true,
    });
    const listener = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    env.history.pushState({ step: 'c' }, '', '/c');
    listener.getCallback()!({ enabled: true });
    env.history.pushState({ step: 'd' }, '', '/d');
    await env.flushPendingGoPopstates();
    expect(env.browserStack).toEqual(['/a', '/b', '/c', '/d']);
    expect(env.browserIndex).toBe(3);
    expect(env.history.state).toEqual({ step: 'd' });
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/a', '/b', '/c', '/d'],
      index: 3,
    });
    env.history.go(-1);
    await env.flushPendingGoPopstates();
    expect(env.browserStack[env.browserIndex]).toBe('/c');
    expect(env.history.state).toEqual({ step: 'c' });
    env.history.go(-1);
    await env.flushPendingGoPopstates();
    expect(env.browserStack[env.browserIndex]).toBe('/b');
    env.history.go(-1);
    await env.flushPendingGoPopstates();
    expect(env.browserStack[env.browserIndex]).toBe('/a');

    // Multiple intervening pushes with a duplicate startup URL carrying distinct state.
    restoreGlobals();
    const envDup = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
      asyncGo: true,
    });
    const listenerDup = captureKeepUrlPathListener(envDup);
    await loadHistoryFresh();
    envDup.history.pushState({ step: 'b2' }, '', '/b');
    listenerDup.getCallback()!({ enabled: true });
    envDup.history.pushState({ step: 'd' }, '', '/d');
    envDup.history.pushState({ step: 'e' }, '', '/e');
    await envDup.flushPendingGoPopstates();
    expect(envDup.browserStack).toEqual(['/a', '/b', '/b', '/d', '/e']);
    expect(envDup.browserIndex).toBe(4);
    expect(envDup.history.state).toEqual({ step: 'e' });

    // Delayed (lateRewindActive) completion preserves pending push count and ignores stale timeouts.
    restoreGlobals();
    await withQueuedTimeouts(async (timers) => {
      const envLate = installMockBrowser({
        initialPath: '/b',
        readyState: 'complete',
        keepFlag: true,
        stored: { stack: ['/a', '/b'], index: 1 },
        asyncGo: true,
      });
      const listenerLate = captureKeepUrlPathListener(envLate);
      await loadHistoryFresh();
      envLate.history.pushState({ step: 'c' }, '', '/c');
      listenerLate.getCallback()!({ enabled: true });
      envLate.history.pushState({ step: 'd' }, '', '/d');
      expect(timers).toHaveLength(2);
      // Stale timeout from before compensating push must not trigger lateRewindActive prematurely.
      timers.shift()!();
      // Latest timeout transitions to lateRewindActive with pendingPushes preserved.
      timers.shift()!();
      await envLate.flushPendingGoPopstates();
      expect(envLate.browserStack).toEqual(['/a', '/b', '/c', '/d']);
      expect(envLate.browserIndex).toBe(3);
      expect(envLate.history.state).toEqual({ step: 'd' });
    });

    // Throwing intervening pushState must not queue a compensating go(-1) and must still restore ['/a', '/b', '/c'].
    restoreGlobals();
    const envThrow = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
      asyncGo: true,
    });
    const listenerThrow = captureKeepUrlPathListener(envThrow);
    await loadHistoryFresh();
    envThrow.history.pushState({ step: 'c' }, '', '/c');
    listenerThrow.getCallback()!({ enabled: true });
    expect(() => envThrow.history.pushState(() => undefined, '', '/d')).toThrow('DataCloneError');
    expect(envThrow.goCalls).toEqual([-1]);
    await envThrow.flushPendingGoPopstates();
    expect(envThrow.browserStack).toEqual(['/a', '/b', '/c']);
    expect(envThrow.browserIndex).toBe(2);
    expect(envThrow.history.state).toEqual({ step: 'c' });
  });

  it('reconciles pushState and replaceState calls made after the rewind timeout expires before delayed traversal completes', async () => {
    // Codex P2 timeout-first scenario: saved ['/a', '/b'], startup push /c, native auth, timeout, then push /d.
    await withQueuedTimeouts(async (timers) => {
      const env = installMockBrowser({
        initialPath: '/b',
        readyState: 'complete',
        keepFlag: true,
        stored: { stack: ['/a', '/b'], index: 1 },
        asyncGo: true,
      });
      const listener = captureKeepUrlPathListener(env);
      await loadHistoryFresh();
      env.history.pushState({ step: 'c' }, '', '/c');
      listener.getCallback()!({ enabled: true });
      timers.shift()!();
      env.history.pushState({ step: 'd' }, '', '/d');
      expect(env.goCalls).toEqual([-1]);
      await env.flushPendingGoPopstates();
      expect(env.goCalls).toEqual([-1, -1]);
      expect(env.browserStack).toEqual(['/a', '/b', '/c', '/d']);
      expect(env.browserIndex).toBe(3);
      expect(env.history.state).toEqual({ step: 'd' });
      expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
        stack: ['/a', '/b', '/c', '/d'],
        index: 3,
      });
      env.history.go(-1);
      await env.flushPendingGoPopstates();
      expect(env.browserStack[env.browserIndex]).toBe('/c');
      env.history.go(-1);
      await env.flushPendingGoPopstates();
      expect(env.browserStack[env.browserIndex]).toBe('/b');
      env.history.go(-1);
      await env.flushPendingGoPopstates();
      expect(env.browserStack[env.browserIndex]).toBe('/a');
    });

    // Multiple pushes and a replaceState after timeout before delayed traversal.
    restoreGlobals();
    await withQueuedTimeouts(async (timers) => {
      const envMulti = installMockBrowser({
        initialPath: '/b',
        readyState: 'complete',
        keepFlag: true,
        stored: { stack: ['/a', '/b'], index: 1 },
        asyncGo: true,
      });
      const listenerMulti = captureKeepUrlPathListener(envMulti);
      await loadHistoryFresh();
      envMulti.history.pushState({ step: 'c' }, '', '/c');
      listenerMulti.getCallback()!({ enabled: true });
      timers.shift()!();
      envMulti.history.pushState({ step: 'd' }, '', '/d');
      envMulti.history.pushState({ step: 'e' }, '', '/e');
      envMulti.history.replaceState({ step: 'e2' }, '', '/e2');
      expect(envMulti.goCalls).toEqual([-1]);
      await envMulti.flushPendingGoPopstates();
      expect(envMulti.goCalls).toEqual([-1, -2]);
      expect(envMulti.browserStack).toEqual(['/a', '/b', '/c', '/d', '/e2']);
      expect(envMulti.browserIndex).toBe(4);
      expect(envMulti.history.state).toEqual({ step: 'e2' });
    });

    // Combined pre-timeout push AND post-timeout push before delayed traversal.
    restoreGlobals();
    await withQueuedTimeouts(async (timers) => {
      const envCombo = installMockBrowser({
        initialPath: '/b',
        readyState: 'complete',
        keepFlag: true,
        stored: { stack: ['/a', '/b'], index: 1 },
        asyncGo: true,
      });
      const listenerCombo = captureKeepUrlPathListener(envCombo);
      await loadHistoryFresh();
      envCombo.history.pushState({ step: 'c' }, '', '/c');
      listenerCombo.getCallback()!({ enabled: true });
      envCombo.history.pushState({ step: 'd' }, '', '/d');
      timers.shift()!();
      timers.shift()!();
      envCombo.history.pushState({ step: 'e' }, '', '/e');
      expect(envCombo.goCalls).toEqual([-1, -1]);
      await envCombo.flushPendingGoPopstates();
      expect(envCombo.goCalls).toEqual([-1, -1, -1]);
      expect(envCombo.browserStack).toEqual(['/a', '/b', '/c', '/d', '/e']);
      expect(envCombo.browserIndex).toBe(4);
      expect(envCombo.history.state).toEqual({ step: 'e' });
    });
  });

  it('uses event.state rather than replaced history.state to disambiguate duplicate URL traversal identity', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const nativeReplace = env.history.replaceState.bind(env.history);
    let replaced = false;
    (
      env.window as { addEventListener: (type: string, fn: Listener, opts?: { once?: boolean }) => void }
    ).addEventListener('popstate', () => {
      if (!replaced && String((env.window.location as { href: string }).href).endsWith('/b')) {
        replaced = true;
        nativeReplace({ id: 0 }, '', '/b');
      }
    });
    const listener = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    env.history.replaceState({ id: 0 }, '', '/b');
    env.history.pushState({ id: 1 }, '', '/b');
    env.history.pushState({ id: 2 }, '', '/d');
    env.history.go(-1);
    listener.getCallback()!({ enabled: true });
    expect(env.browserStack).toEqual(['/a', '/b', '/b', '/d']);
    expect(env.browserIndex).toBe(2);
    expect(env.history.state).toEqual({ id: 0 });
    env.history.go(-1);
    expect(env.browserStack[env.browserIndex]).toBe('/b');
    expect(env.browserIndex).toBe(1);
    expect(env.history.state).toEqual({ id: 0 });
    env.history.go(-1);
    expect(env.browserStack[env.browserIndex]).toBe('/a');
    expect(env.browserIndex).toBe(0);
  });

  it('trims parallel startup metadata when popstate appends a brand-new URL at the 100-entry limit', async () => {
    const savedStack = Array.from({ length: 100 }, (_, i) => `/u${i}`);
    const env = installMockBrowser({
      initialPath: '/u99',
      readyState: 'loading',
      keepFlag: true,
      stored: { stack: savedStack, index: 99 },
    });
    env.window.__capgoKeepUrlPathAfterReload = true;
    await loadHistoryFresh();
    env.history.replaceState({ s: 99 }, '', '/u99');
    env.history.state = { s: 100 };
    env.setLocationPath('/u100');
    const popEv = new MockEvent('popstate') as MockEvent & { state?: unknown };
    popEv.state = { s: 100 };
    env.dispatchWindowEvent(popEv);
    env.document.readyState = 'interactive';
    env.dispatchWindowEvent(new MockEvent('DOMContentLoaded'));
    expect(env.browserStack).toHaveLength(100);
    expect(env.browserStack.slice(-3)).toEqual(['/u98', '/u99', '/u100']);
    expect(env.history.state).toEqual({ s: 100 });
    env.history.go(-1);
    expect(env.browserStack[env.browserIndex]).toBe('/u99');
    expect(env.history.state).toEqual({ s: 99 });
  });

  it('preserves repeated-URL entry identity when traversing back to the original entry and aborts when ambiguous', async () => {
    const env = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listener = captureKeepUrlPathListener(env);
    await loadHistoryFresh();
    env.history.pushState(null, '', '/c');
    env.history.pushState(null, '', '/b');
    env.history.go(-2);
    listener.getCallback()!({ enabled: true });
    expect(env.browserStack).toEqual(['/a', '/b', '/c', '/b']);
    expect(env.browserIndex).toBe(1);
    env.history.go(-1);
    expect(env.browserStack[env.browserIndex]).toBe('/a');
    env.history.go(2);
    expect(env.browserStack[env.browserIndex]).toBe('/c');

    restoreGlobals();
    const envAmbig = installMockBrowser({
      initialPath: '/b',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/b'], index: 1 },
    });
    const listenerAmbig = captureKeepUrlPathListener(envAmbig);
    await loadHistoryFresh();
    envAmbig.history.pushState(null, '', '/b');
    envAmbig.history.pushState(null, '', '/b');
    envAmbig.history.go(-1);
    listenerAmbig.getCallback()!({ enabled: true });
    expect(envAmbig.browserStack).toEqual(['/b', '/b', '/b']);
  });

  const installHostHistoryWrappers = (env: MockBrowserEnv) => {
    const retainedPush = env.history.pushState.bind(env.history);
    const retainedReplace = env.history.replaceState.bind(env.history);
    const hostCalls: string[] = [];
    const hostPush = function hostPushWrapper(state: unknown, title: string, url?: string | URL | null) {
      hostCalls.push(`push:${String(url)}`);
      return retainedPush(state, title, url);
    };
    const hostReplace = function hostReplaceWrapper(state: unknown, title: string, url?: string | URL | null) {
      hostCalls.push(`replace:${String(url)}`);
      return retainedReplace(state, title, url);
    };
    env.history.pushState = hostPush;
    env.history.replaceState = hostReplace;
    return { hostCalls, hostPush, hostReplace };
  };

  it('keeps retained bound History methods and host wrappers working after enabled=false cleanup and avoids double-recording on re-enable', async () => {
    const env = installMockBrowser({ initialPath: '/fresh', readyState: 'complete' });
    const { getCallback } = captureKeepUrlPathListener(env);

    await loadHistoryFresh();
    const { hostCalls, hostPush, hostReplace } = installHostHistoryWrappers(env);

    getCallback()!({ enabled: false });
    expect(env.history.pushState).toBe(hostPush);
    expect(env.history.replaceState).toBe(hostReplace);

    env.history.pushState({}, '', '/after-push');
    env.history.replaceState({}, '', '/after-replace');
    expect(hostCalls).toEqual(['push:/after-push', 'replace:/after-replace']);
    expect(env.originalPushCalls).toContain('/after-push');
    expect(env.originalReplaceCalls).toContain('/after-replace');
    expect(env.sessionStorage.getItem('__capgo_history_stack__')).toBeNull();

    // Re-enabling after cleanup must not let the stale retained wrapper double-record URLs.
    getCallback()!({ enabled: true });
    env.history.pushState({}, '', '/reenabled-route');
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/after-replace', '/reenabled-route'],
      index: 1,
    });
  });

  it('keeps retained bound History methods and host wrappers working after retry exhaustion', async () => {
    const env2 = installMockBrowser({ initialPath: '/fresh', readyState: 'complete' });
    (env2.document as unknown as Record<string, unknown>).addEventListener = () => undefined;
    installIosUpdater(env2);

    await withQueuedTimeouts(async (retryCallbacks) => {
      await loadHistoryFresh();
      const { hostCalls, hostPush, hostReplace } = installHostHistoryWrappers(env2);

      while (retryCallbacks.length > 0) {
        retryCallbacks.shift()!();
      }
      expect(env2.history.pushState).toBe(hostPush);
      expect(env2.history.replaceState).toBe(hostReplace);

      env2.history.pushState({}, '', '/exhausted-push');
      env2.history.replaceState({}, '', '/exhausted-replace');
      expect(hostCalls).toEqual(['push:/exhausted-push', 'replace:/exhausted-replace']);
      expect(env2.originalPushCalls).toContain('/exhausted-push');
      expect(env2.originalReplaceCalls).toContain('/exhausted-replace');
      expect(env2.sessionStorage.getItem('__capgo_history_stack__')).toBeNull();
    });
  });

  it('stamps ready metadata on iOS, preserves inherited object properties, and maps UNIMPLEMENTED errors for stripped methods', async () => {
    const { wrapCapacitorUpdaterPlugin } = await import(`../src/index.ts?test=${++importCounter}`);
    let capturedReadyArg: unknown;
    const unimplemented = Object.assign(new Error('"CapacitorUpdater.x()" is not implemented on ios'), {
      code: 'UNIMPLEMENTED',
    });
    const fakePlugin = {
      notifyAppReady: async (arg?: unknown) => {
        capturedReadyArg = arg;
        return { bundle: { id: 'builtin' } };
      },
      setUpdateUrl: async () => {
        throw unimplemented;
      },
      setStatsUrl: async () => {
        throw unimplemented;
      },
      setChannelUrl: async () => {
        throw unimplemented;
      },
      setAppId: async () => {
        throw unimplemented;
      },
      isShakeMenuEnabled: async () => {
        throw unimplemented;
      },
      isShakeChannelSelectorEnabled: async () => {
        throw unimplemented;
      },
      resetPreview: async () => {
        throw unimplemented;
      },
    } as never;

    const iosWrapped = wrapCapacitorUpdaterPlugin(fakePlugin, {
      getPlatform: () => 'ios',
      getReadyMetadata: () => ({ pageToken: 'tok-1', pageOriginMs: 1234, stalePage: false }),
    });
    expect((iosWrapped as unknown as Record<string, unknown>).toString).toBe(Object.prototype.toString);
    expect((iosWrapped as unknown as Record<string, unknown>).constructor).toBe(Object);
    expect((iosWrapped as unknown as Record<string, unknown>).hasOwnProperty).toBe(Object.prototype.hasOwnProperty);
    await iosWrapped.notifyAppReady();
    expect(capturedReadyArg).toEqual({ pageToken: 'tok-1', pageOriginMs: 1234, stalePage: false });

    await expect(iosWrapped.setUpdateUrl({ url: 'https://example.com' })).rejects.toThrow(
      'setUpdateUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it',
    );
    await expect(iosWrapped.setStatsUrl({ url: 'https://example.com' })).rejects.toThrow(
      'setStatsUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it',
    );
    await expect(iosWrapped.setChannelUrl({ url: 'https://example.com' })).rejects.toThrow(
      'setChannelUrl called without allowModifyUrl set allowModifyUrl in your config to true to allow it',
    );
    await expect(iosWrapped.setAppId({ appId: 'com.example.app' })).rejects.toThrow(
      'setAppId called without allowModifyAppId set allowModifyAppId in your config to true to allow it',
    );
    await expect(iosWrapped.isShakeMenuEnabled()).resolves.toEqual({ enabled: false, gesture: 'shake' });
    await expect(iosWrapped.isShakeChannelSelectorEnabled()).resolves.toEqual({ enabled: false });
    await expect(iosWrapped.resetPreview()).resolves.toBeUndefined();

    // Non-UNIMPLEMENTED errors must pass through unchanged.
    const otherError = new Error('network down');
    const wrappedOther = wrapCapacitorUpdaterPlugin(
      {
        setUpdateUrl: async () => {
          throw otherError;
        },
      } as never,
      { getPlatform: () => 'ios' },
    );
    await expect(wrappedOther.setUpdateUrl({ url: 'https://example.com' })).rejects.toBe(otherError);

    // Non-iOS platforms pass through untouched.
    capturedReadyArg = 'sentinel';
    const androidWrapped = wrapCapacitorUpdaterPlugin(fakePlugin, { getPlatform: () => 'android' });
    await androidWrapped.notifyAppReady();
    expect(capturedReadyArg).toBeUndefined();
    await expect(androidWrapped.isShakeMenuEnabled()).rejects.toBe(unimplemented);
  });
});

describe('src/web.ts', () => {
  it('handles missing or null options in getMissingBundleFiles without throwing', async () => {
    const web = new CapacitorUpdaterWeb();
    const resUndefined = await web.getMissingBundleFiles(undefined as never);
    expect(resUndefined).toEqual({ missing: [], total: 0, missingCount: 0, reusableCount: 0 });

    const resNull = await web.getMissingBundleFiles(null as never);
    expect(resNull).toEqual({ missing: [], total: 0, missingCount: 0, reusableCount: 0 });

    const resEmpty = await web.getMissingBundleFiles({} as never);
    expect(resEmpty).toEqual({ missing: [], total: 0, missingCount: 0, reusableCount: 0 });

    const entry = { file_name: 'index.html', file_hash: 'abc', download_url: 'https://example.com/index.html' };
    const resValid = await web.getMissingBundleFiles({ manifest: [entry] });
    expect(resValid).toEqual({ missing: [entry], total: 1, missingCount: 1, reusableCount: 0 });
  });

  it('handles missing or null options in getBundleDownloadSize without throwing', async () => {
    const web = new CapacitorUpdaterWeb();
    const resUndefined = await web.getBundleDownloadSize(undefined as never);
    expect(resUndefined).toEqual({ totalSize: 0, knownFiles: 0, unknownFiles: 0, files: [] });

    const resNull = await web.getBundleDownloadSize(null as never);
    expect(resNull).toEqual({ totalSize: 0, knownFiles: 0, unknownFiles: 0, files: [] });

    const entry = { file_name: 'app.js', file_hash: 'def', download_url: 'https://example.com/app.js' };
    const resValid = await web.getBundleDownloadSize({ manifest: [entry] });
    expect(resValid).toEqual({
      totalSize: 0,
      knownFiles: 0,
      unknownFiles: 1,
      files: [
        {
          file_name: 'app.js',
          file_hash: 'def',
          download_url: 'https://example.com/app.js',
          error: 'unavailable',
        },
      ],
    });
  });

  it('throws an Error instance with platform_not_supported from listChannels', async () => {
    const web = new CapacitorUpdaterWeb();
    let caught: unknown;
    try {
      await web.listChannels();
    } catch (err) {
      caught = err;
    }
    expect(caught).toBeInstanceOf(Error);
    expect((caught as Error).message).toBe('Cannot listChannels in web');
    expect((caught as { error?: string }).error).toBe('platform_not_supported');
  });
});

describe('src/history.ts caching and fast paths', () => {
  let restoreJsonParse: (() => void) | null = null;

  afterEach(() => {
    restoreJsonParse?.();
    restoreJsonParse = null;
  });

  const setupActiveHistory = async (
    initialPath: string,
    stored: { stack: string[]; index: number } | null,
    extra: { baseHref?: string } = {},
  ) => {
    const env = installMockBrowser({
      initialPath,
      readyState: 'complete',
      keepFlag: true,
      stored,
      ...extra,
    });
    await loadHistoryFresh();
    return env;
  };

  const spySessionStorage = (env: ReturnType<typeof installMockBrowser>, options: { failNextWrite?: boolean } = {}) => {
    restoreJsonParse?.();
    let getCalls = 0;
    let setCalls = 0;
    let parseCalls = 0;
    let failNextWrite = options.failNextWrite ?? false;
    const origGet = env.sessionStorage.getItem.bind(env.sessionStorage);
    const origSet = env.sessionStorage.setItem.bind(env.sessionStorage);
    const origParse = JSON.parse;
    JSON.parse = ((...args: Parameters<typeof JSON.parse>) => {
      parseCalls += 1;
      return origParse(...args);
    }) as typeof JSON.parse;
    restoreJsonParse = () => {
      JSON.parse = origParse;
    };
    env.sessionStorage.getItem = (key: string) => {
      getCalls += 1;
      return origGet(key);
    };
    env.sessionStorage.setItem = (key: string, value: string) => {
      if (failNextWrite) {
        failNextWrite = false;
        throw new Error('QuotaExceededError');
      }
      setCalls += 1;
      origSet(key, value);
    };
    return {
      getCalls: () => getCalls,
      setCalls: () => setCalls,
      parseCalls: () => parseCalls,
      writeExternal: (value: string) => origSet('__capgo_history_stack__', value),
      readRaw: () => origGet('__capgo_history_stack__') ?? '',
      readStored: () => origParse(origGet('__capgo_history_stack__') ?? '{}') as { stack: string[]; index: number },
    };
  };

  it('avoids JSON.parse on cache hits and skips writes on same-URL and null-URL replaceState', async () => {
    const initialStack = Array.from({ length: 100 }, (_, i) => `/p/${i}?tab=main`);
    const env = await setupActiveHistory(initialStack[99], { stack: initialStack, index: 99 });
    const spy = spySessionStorage(env);

    for (let i = 0; i < 50; i += 1) {
      env.history.replaceState({ scrollY: i }, '', initialStack[99]);
      env.history.replaceState({ scrollY: i + 1 }, '', null);
      env.history.replaceState({ scrollY: i + 2 }, '');
    }

    expect(spy.parseCalls()).toBe(0);
    expect(spy.getCalls()).toBe(300);
    expect(spy.setCalls()).toBe(0);
    expect(spy.readStored()).toEqual({
      stack: initialStack,
      index: 99,
    });
  });

  it('keeps exact JSON storage across rapid pushState evictions, URL-changing replaceState bursts, and popstate', async () => {
    const initialStack = Array.from({ length: 20 }, (_, i) => `/init/${i}`);
    const env = await setupActiveHistory(initialStack[19], { stack: initialStack, index: 19 });
    const spy = spySessionStorage(env);

    // Push past 100 entries and past the periodic 100-trim rebuild threshold, including special characters.
    for (let i = 0; i < 230; i += 1) {
      const url = i === 150 ? '/quote/"a"\\b?x=1&emoji=%F0%9F%9A%80' : `/route/${i}?q=${i}#top`;
      env.history.pushState({ i }, '', url);
    }
    expect(spy.parseCalls()).toBe(0);
    expect(spy.getCalls()).toBe(460);
    expect(spy.setCalls()).toBe(230);

    const afterPushesRaw = spy.readRaw();
    const afterPushes = spy.readStored();
    expect(afterPushes.stack).toHaveLength(100);
    expect(afterPushes.index).toBe(99);
    expect(afterPushes.stack[0]).toBe('/route/130?q=130#top');
    expect(afterPushes.stack[20]).toBe('/quote/%22a%22/b?x=1&emoji=%F0%9F%9A%80');
    expect(afterPushes.stack[99]).toBe('/route/229?q=229#top');
    expect(afterPushesRaw).toBe(JSON.stringify(afterPushes));

    // Rapid URL-changing replaceState burst at tail (exercises replaceJsonCache).
    for (let i = 0; i < 25; i += 1) {
      env.history.replaceState({ filter: i }, '', `/search?q=term-${i}&page=1`);
    }
    expect(spy.parseCalls()).toBe(0);
    expect(spy.getCalls()).toBe(510);
    expect(spy.setCalls()).toBe(255);
    const afterReplacesRaw = spy.readRaw();
    const afterReplaces = spy.readStored();
    expect(afterReplaces.stack[99]).toBe('/search?q=term-24&page=1');
    expect(afterReplacesRaw).toBe(JSON.stringify(afterReplaces));

    // Popstate back to earlier entry, then duplicate popstate (no write), then middle replace, then branching push.
    env.setLocationPath('/route/220?q=220#top');
    env.dispatchWindowEvent(new MockEvent('popstate'));
    const writesAfterBack = spy.setCalls();
    env.dispatchWindowEvent(new MockEvent('popstate'));
    expect(spy.setCalls()).toBe(writesAfterBack);

    env.history.replaceState({ mid: true }, '', '/route/220?q=edited');
    env.history.replaceState({ mid: 2 }, '', '/route/220?q=edited-2');
    const afterMidRaw = spy.readRaw();
    const afterMid = spy.readStored();
    expect(afterMid.index).toBe(90);
    expect(afterMid.stack[90]).toBe('/route/220?q=edited-2');
    expect(afterMidRaw).toBe(JSON.stringify(afterMid));

    env.history.pushState({ branch: true }, '', '/branched');
    const afterBranch = spy.readStored();
    expect(afterBranch.index).toBe(91);
    expect(afterBranch.stack).toHaveLength(92);
    expect(afterBranch.stack[91]).toBe('/branched');
    expect(spy.parseCalls()).toBe(0);

    // Popstate on a URL that appears more than once must bypass the unique-URL no-op shortcut.
    env.history.pushState({ dup: 1 }, '', '/dup-pop');
    env.history.pushState({ mid: 1 }, '', '/between-dup');
    env.history.pushState({ dup: 2 }, '', '/dup-pop');
    const writesBeforeDupPop = spy.setCalls();
    env.dispatchWindowEvent(new MockEvent('popstate'));
    expect(spy.setCalls()).toBe(writesBeforeDupPop + 1);
    expect(spy.parseCalls()).toBe(0);
  });

  for (const badIndex of [0.5, 1.5]) {
    it(`floors an externally written fractional index ${badIndex} and keeps saved entries`, async () => {
      const env = await setupActiveHistory('/a', { stack: ['/a'], index: 0 });
      const spy = spySessionStorage(env);
      spy.writeExternal(JSON.stringify({ stack: ['/a', '/b'], index: badIndex }));
      env.history.replaceState(null, '', '/changed');
      const raw = env.sessionStorage.getItem('__capgo_history_stack__') ?? '';
      expect(() => JSON.parse(raw)).not.toThrow();
      const parsed = JSON.parse(raw) as { stack: string[]; index: number };
      expect(Number.isInteger(parsed.index)).toBe(true);
      expect(parsed.stack).toHaveLength(2);
      expect(parsed.stack[parsed.index]).toBe('/changed');
      // A follow-up replace must keep producing valid JSON (no stale fast-path cache).
      env.history.replaceState(null, '', '/again');
      const again = JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '') as {
        stack: string[];
        index: number;
      };
      expect(again.index).toBe(parsed.index);
      expect(again.stack[again.index]).toBe('/again');
      expect(again.stack).toHaveLength(2);
    });
  }

  it('keeps stored history valid JSON when an external write supplies a string index', async () => {
    const env = await setupActiveHistory('/a', { stack: ['/a'], index: 0 });
    const spy = spySessionStorage(env);
    spy.writeExternal(JSON.stringify({ stack: ['/a', '/b'], index: '1' }));
    env.history.replaceState(null, '', '/changed');
    const raw = env.sessionStorage.getItem('__capgo_history_stack__') ?? '';
    const parsed = JSON.parse(raw) as { stack: string[]; index: number };
    expect(Number.isInteger(parsed.index)).toBe(true);
    expect(parsed.stack[parsed.index]).toBe('/changed');
  });

  it('never throws out of pushState/replaceState when the stored stack cannot be reserialized', async () => {
    const env = await setupActiveHistory('/start', { stack: ['/start'], index: 0 });
    const spy = spySessionStorage(env);
    spy.writeExternal('{"stack":["/a","/b"],"index":1}');
    const originalStringify = JSON.stringify;
    const faultHits = { push: 0, replace: 0 };
    JSON.stringify = ((value: unknown, ...rest: unknown[]) => {
      if (value === '/boom') {
        faultHits.push += 1;
        throw new RangeError('Maximum call stack size exceeded');
      }
      if (value === '/boom-replace') {
        faultHits.replace += 1;
        throw new RangeError('Maximum call stack size exceeded');
      }
      return (originalStringify as (...args: unknown[]) => string)(value, ...rest);
    }) as typeof JSON.stringify;
    try {
      expect(() => env.history.pushState(null, '', '/boom')).not.toThrow();
      // A URL-changing replace, so the replace serialization path really runs into the fault.
      expect(() => env.history.replaceState(null, '', '/boom-replace')).not.toThrow();
    } finally {
      JSON.stringify = originalStringify;
    }
    expect(faultHits.push).toBeGreaterThan(0);
    expect(faultHits.replace).toBeGreaterThan(0);
    // The browser navigation still happened and later writes recover from storage, not a mutated cache.
    expect(env.browserStack[env.browserIndex]).toBe('/boom-replace');
    env.history.pushState(null, '', '/after');
    const persisted = JSON.parse(spy.readRaw()) as { stack: string[]; index: number };
    expect(persisted.stack[persisted.index]).toBe('/after');
    expect(persisted.stack).toContain('/a');
  });

  it('still writes a push synchronously when the evicted oldest entry cannot be re-serialized', async () => {
    const stack = ['/bad-oldest', ...Array.from({ length: 99 }, (_, i) => `/p/${i}`)];
    const env = await setupActiveHistory(stack[99], { stack, index: 99 });
    const spy = spySessionStorage(env);
    // Force a cold push cache built from storage.
    spy.writeExternal(JSON.stringify({ stack, index: 99 }));
    const originalStringify = JSON.stringify;
    JSON.stringify = ((value: unknown, ...rest: unknown[]) => {
      if (value === '/bad-oldest') {
        throw new RangeError('Maximum call stack size exceeded');
      }
      return (originalStringify as (...args: unknown[]) => string)(value, ...rest);
    }) as typeof JSON.stringify;
    try {
      expect(() => env.history.pushState(null, '', '/one')).not.toThrow();
    } finally {
      JSON.stringify = originalStringify;
    }
    const persisted = JSON.parse(spy.readRaw()) as { stack: string[]; index: number };
    expect(persisted.stack[persisted.index]).toBe('/one');
    expect(persisted.stack).toHaveLength(100);
    expect(persisted.stack).not.toContain('/bad-oldest');
  });

  it('writes every URL-changing navigation to sessionStorage synchronously (nothing deferred or batched)', async () => {
    const env = await setupActiveHistory('/start', { stack: ['/start'], index: 0 });
    const spy = spySessionStorage(env);
    const readNow = () => JSON.parse(spy.readRaw()) as { stack: string[]; index: number };

    // Each assertion runs in the same synchronous tick as the navigation: no microtask, timer or idle flush.
    env.history.pushState(null, '', '/one');
    expect(readNow()).toEqual({ stack: ['/start', '/one'], index: 1 });
    env.history.pushState({ k: 1 }, '', '/two');
    expect(readNow()).toEqual({ stack: ['/start', '/one', '/two'], index: 2 });
    env.history.replaceState(null, '', '/two-b');
    expect(readNow()).toEqual({ stack: ['/start', '/one', '/two-b'], index: 2 });
    const writesBefore = spy.setCalls();
    for (let i = 0; i < 50; i += 1) {
      env.history.pushState(null, '', `/burst-${i}`);
      // A "crash"/reload right here must still find this entry persisted.
      const persisted = readNow();
      expect(persisted.stack[persisted.index]).toBe(`/burst-${i}`);
    }
    expect(spy.setCalls() - writesBefore).toBe(50);

    // Simulated reload: a fresh module instance reads exactly what was written synchronously.
    const raw = spy.readRaw();
    await loadHistoryFresh();
    expect(spy.readRaw()).toBe(raw);
  });

  it('does not resurrect cleared or externally replaced sessionStorage while enabled', async () => {
    const env = await setupActiveHistory('/here', { stack: ['/old', '/here'], index: 1 });
    const spy = spySessionStorage(env);

    // Clearing sessionStorage (e.g. during logout) must invalidate parsed and incremental caches.
    env.sessionStorage.clear();
    env.history.pushState(null, '', '/new');
    expect(spy.readStored()).toEqual({ stack: ['/new'], index: 0 });
    expect(spy.parseCalls()).toBe(0);

    // Subsequent push continues hitting cache without JSON.parse.
    env.history.pushState(null, '', '/after-clear');
    expect(spy.readStored()).toEqual({ stack: ['/new', '/after-clear'], index: 1 });
    expect(spy.parseCalls()).toBe(0);

    // Clearing before a same-URL replaceState must still persist the current route instead of no-oping.
    env.sessionStorage.clear();
    env.history.replaceState({ logout: true }, '', '/after-clear');
    expect(spy.readStored()).toEqual({ stack: ['/after-clear'], index: 0 });

    // Warm incremental push and replace caches, then externally replace sessionStorage.
    env.history.pushState(null, '', '/v1');
    env.history.replaceState(null, '', '/v2');
    env.history.pushState(null, '', '/v3');
    spy.writeExternal(JSON.stringify({ stack: ['/ext-a', '/v3'], index: 1 }));
    env.history.pushState(null, '', '/ext-next');
    expect(spy.parseCalls()).toBe(1);
    expect(spy.readStored()).toEqual({ stack: ['/ext-a', '/v3', '/ext-next'], index: 2 });

    // External replacement before a URL-changing replaceState must also invalidate replaceJsonCache.
    spy.writeExternal(JSON.stringify({ stack: ['/ext-x', '/ext-next'], index: 1 }));
    env.history.replaceState(null, '', '/ext-replaced');
    expect(spy.parseCalls()).toBe(2);
    expect(spy.readStored()).toEqual({ stack: ['/ext-x', '/ext-replaced'], index: 1 });

    // A preinstalled pushState wrapper that clears sessionStorage during the call must not resurrect prior routes.
    restoreGlobals();
    const envWrapped = installMockBrowser({
      initialPath: '/here',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/old', '/here'], index: 1 },
    });
    const basePush = envWrapped.history.pushState.bind(envWrapped.history);
    envWrapped.history.pushState = (state: unknown, title: string, url?: string | URL | null) => {
      basePush(state, title, url);
      envWrapped.sessionStorage.clear();
    };
    await loadHistoryFresh();
    envWrapped.history.pushState(null, '', '/new');
    expect(JSON.parse(envWrapped.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/new'],
      index: 0,
    });
  });

  it('defers history.state fingerprinting during deferForNativeAuth startup reconcile when URLs are unique', async () => {
    const env = installMockBrowser({
      initialPath: '/start',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/a', '/start'], index: 1 },
    });
    let pushedAfterDup = false;
    (
      env.window as { addEventListener: (type: string, fn: Listener, opts?: { once?: boolean }) => void }
    ).addEventListener('popstate', () => {
      if (!pushedAfterDup && String((env.window.location as { href: string }).href).endsWith('/dup')) {
        pushedAfterDup = true;
        env.history.pushState({ id: 'after-back' }, '', '/after-dup');
      }
    });
    const listener = captureKeepUrlPathListener(env);
    // Structured-cloneable marker (real browsers reject own toJSON functions with DataCloneError).
    let stringifyCalls = 0;
    const trackedState = { payload: 'large-fingerprint-marker' };
    const originalStringify = JSON.stringify;
    JSON.stringify = ((value: unknown, ...rest: unknown[]) => {
      const out = (originalStringify as (...args: unknown[]) => string)(value, ...rest);
      if (typeof out === 'string' && out.includes('large-fingerprint-marker')) {
        stringifyCalls += 1;
      }
      return out;
    }) as typeof JSON.stringify;
    try {
      env.history.replaceState(trackedState, '', '/start');

      await loadHistoryFresh();
      // Initial deferForNativeAuth setup must NOT eagerly JSON.stringify history.state.
      expect(stringifyCalls).toBe(0);

      for (let i = 0; i < 20; i += 1) {
        // Push the marker itself (history.state is read-only in real browsers) so eager fingerprinting would be counted.
        env.history.pushState(trackedState, '', `/unique-${i}`);
      }
      expect(stringifyCalls).toBe(0);

      // Duplicate URLs still disambiguate via lazy state fingerprinting on an actual Back traversal before a wrapped push.
      env.history.pushState({ id: 'first' }, '', '/dup');
      env.history.pushState({ id: 'second' }, '', '/dup');
      expect(stringifyCalls).toBe(0);
      env.history.go(-1);
      expect(pushedAfterDup).toBe(true);

      listener.getCallback()!({ enabled: true });
      const persisted = JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}') as {
        stack: string[];
        index: number;
      };
      expect(persisted.stack.filter((entry) => entry === '/dup')).toHaveLength(1);
      expect(persisted.stack.slice(-2)).toEqual(['/dup', '/after-dup']);
      expect(persisted.index).toBe(persisted.stack.length - 1);
      expect(env.browserStack[env.browserIndex]).toBe('/after-dup');
      expect(env.history.state).toEqual({ id: 'after-back' });

      env.history.go(-1);
      expect(env.browserStack[env.browserIndex]).toBe('/dup');
      expect(env.history.state).toEqual({ id: 'first' });
    } finally {
      JSON.stringify = originalStringify;
    }
  });

  it('invalidates cached history on disable/re-enable and recovers cleanly after sessionStorage write failures', async () => {
    const env = await setupActiveHistory('/start', { stack: ['/prev', '/start'], index: 1 });

    // Disable clears storage and invalidates cache.
    env.dispatchWindowEvent(
      new MockCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', { detail: { enabled: false } }),
    );
    expect(env.sessionStorage.getItem('__capgo_history_stack__')).toBeNull();

    // External storage pre-populated while disabled must be read fresh on re-enable.
    env.sessionStorage.setItem('__capgo_history_stack__', JSON.stringify({ stack: ['/external', '/start'], index: 1 }));
    env.dispatchWindowEvent(
      new MockCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload', { detail: { enabled: true } }),
    );
    env.history.pushState(null, '', '/after-reenable');
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/external', '/start', '/after-reenable'],
      index: 2,
    });

    // Simulate transient QuotaExceededError on setItem: cache must be dropped so subsequent reads re-sync from storage.
    const spy = spySessionStorage(env, { failNextWrite: true });
    env.history.pushState(null, '', '/lost-on-quota');
    expect(spy.readStored()).toEqual({
      stack: ['/external', '/start', '/after-reenable'],
      index: 2,
    });
    // Next navigation re-parses storage (proving cache invalidation), reconciles location, and persists cleanly.
    env.history.pushState(null, '', '/recovered');
    expect(spy.parseCalls()).toBe(1);
    expect(spy.readStored()).toEqual({
      stack: ['/external', '/start', '/after-reenable', '/lost-on-quota', '/recovered'],
      index: 4,
    });
  });

  it('records browser-accepted URLs for relative, query, hash, base href, and leaves storage unchanged on native rejection', async () => {
    const env = await setupActiveHistory('/base/page', { stack: ['/base/page'], index: 0 });

    env.history.pushState(null, '', 'dir/page');
    env.history.pushState(null, '', '?filter=open');
    env.history.replaceState(null, '', '#details');
    env.history.pushState(null, '', '/a/./b/../c?x=1');
    env.history.pushState(null, '', '/trailing?');
    env.history.pushState(null, '', '/trailing-hash#');
    env.history.pushState(null, '', new URL('https://app.local/from-url?k=v#h'));

    const expectedStack = [
      '/base/page',
      '/base/dir/page',
      '/base/dir/page?filter=open#details',
      '/a/c?x=1',
      '/trailing',
      '/trailing-hash',
      '/from-url?k=v#h',
    ];
    expect(() => env.history.pushState(null, '', 'https://other.example/cross?a=1')).toThrow('SecurityError');
    expect(() => env.history.replaceState(null, '', '//other.example/proto-rel')).toThrow('SecurityError');
    expect(() => env.history.pushState(null, '', 'http://[::invalid')).toThrow();
    expect(JSON.parse(env.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: expectedStack,
      index: expectedStack.length - 1,
    });

    // Verify <base href="/app/"> resolution is NOT applied twice against the already-updated location.
    restoreGlobals();
    const envBase = await setupActiveHistory('/app/home', { stack: ['/app/home'], index: 0 }, { baseHref: '/app/' });
    envBase.history.pushState(null, '', 'dir/page');
    envBase.history.replaceState(null, '', 'dir/other?k=1#s');
    envBase.history.pushState(null, '', '');
    envBase.history.pushState(null, '', null);
    expect(() => envBase.history.pushState(null, '', 'https://evil.example/hijack')).toThrow('SecurityError');
    expect(JSON.parse(envBase.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/app/home', '/app/dir/other?k=1#s', '/app/dir/other?k=1#s', '/app/dir/other?k=1#s'],
      index: 3,
    });

    // A preinstalled wrapper supplying url ?? '/new' on omitted/null URLs must record the updated location.
    restoreGlobals();
    const envDefaultUrl = installMockBrowser({
      initialPath: '/start',
      readyState: 'complete',
      keepFlag: true,
      stored: { stack: ['/start'], index: 0 },
    });
    const basePush = envDefaultUrl.history.pushState.bind(envDefaultUrl.history);
    const baseReplace = envDefaultUrl.history.replaceState.bind(envDefaultUrl.history);
    envDefaultUrl.history.pushState = (state: unknown, title: string, url?: string | URL | null) =>
      basePush(state, title, url ?? '/new');
    envDefaultUrl.history.replaceState = (state: unknown, title: string, url?: string | URL | null) =>
      baseReplace(state, title, url ?? '/replaced');
    await loadHistoryFresh();
    envDefaultUrl.history.pushState(null, '', null);
    expect(JSON.parse(envDefaultUrl.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/start', '/new'],
      index: 1,
    });
    envDefaultUrl.history.replaceState(null, '');
    expect(JSON.parse(envDefaultUrl.sessionStorage.getItem('__capgo_history_stack__') ?? '{}')).toEqual({
      stack: ['/start', '/replaced'],
      index: 1,
    });
  });

  it('persists cached navigations across simulated reload when a fresh history instance restores', async () => {
    const env = await setupActiveHistory('/home', null);

    env.history.pushState({ step: 1 }, '', '/catalog?sort=price');
    env.history.replaceState({ step: 1, scroll: 200 }, '', '/catalog?sort=price');
    env.history.pushState({ step: 2 }, '', '/product/42#reviews');
    env.history.replaceState({ step: 2, tab: 'specs' }, '', '/product/42#specs');

    const persistedRaw = env.sessionStorage.getItem('__capgo_history_stack__');
    expect(persistedRaw).not.toBeNull();
    const persisted = JSON.parse(persistedRaw!) as { stack: string[]; index: number };
    expect(persisted).toEqual({
      stack: ['/home', '/catalog?sort=price', '/product/42#specs'],
      index: 2,
    });

    // Simulate reload into a fresh document with the same persisted sessionStorage payload.
    restoreGlobals();
    const reloadedEnv = await setupActiveHistory('/product/42#specs', persisted);

    expect(reloadedEnv.browserStack).toEqual(['/home', '/catalog?sort=price', '/product/42#specs']);
    expect(reloadedEnv.browserIndex).toBe(2);
    expect(reloadedEnv.popstateEvents).toHaveLength(1);
  });
});
