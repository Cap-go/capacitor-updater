import { afterEach, describe, expect, it } from 'bun:test';

import { CapacitorUpdaterWeb } from '../src/web';

type Listener = (event: unknown) => void;

class MockStorage {
  private map = new Map<string, string>();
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
  flushPendingGoPopstates: () => void;
  setLocationPath: (path: string) => void;
}

const savedGlobals: Record<string, unknown> = {};
const globalKeys = ['window', 'document', 'history', 'PopStateEvent', 'CustomEvent'] as const;
let importCounter = 0;

function installMockBrowser(options: {
  initialPath: string;
  readyState?: string;
  keepFlag?: boolean;
  stored?: { stack: string[]; index: number } | null;
  asyncGo?: boolean;
  throwOnSecondReplace?: boolean;
}): MockBrowserEnv {
  for (const key of globalKeys) {
    savedGlobals[key] = (globalThis as Record<string, unknown>)[key];
  }

  const origin = 'https://app.local';
  const localStorage = new MockStorage();
  const sessionStorage = new MockStorage();
  if (options.keepFlag) {
    localStorage.setItem('__capgo_keep_url_path_after_reload', '1');
  }
  if (options.stored) {
    sessionStorage.setItem('__capgo_history_stack__', JSON.stringify(options.stored));
  }

  const listeners = new Map<string, Set<Listener>>();
  const browserStack = [options.initialPath];
  let browserIndex = 0;
  const originalReplaceCalls: string[] = [];
  const originalPushCalls: string[] = [];
  const goCalls: number[] = [];
  const popstateEvents: unknown[] = [];
  const pendingGoPopstates: (() => void)[] = [];

  const location = {
    href: new URL(options.initialPath, origin).toString(),
  };

  const setLocationPath = (urlPath: string) => {
    location.href = new URL(urlPath, origin).toString();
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

  const documentObj = {
    readyState: options.readyState ?? 'complete',
    title: 'Test App',
  };

  let replaceCount = 0;
  const historyObj = {
    state: null as unknown,
    replaceState(_state: unknown, _title: string, url?: string | URL | null) {
      replaceCount += 1;
      const next = url ? String(url) : browserStack[browserIndex];
      originalReplaceCalls.push(next);
      if (options.throwOnSecondReplace && replaceCount === 2) {
        throw new Error('simulated replaceState error');
      }
      browserStack[browserIndex] = next;
      setLocationPath(next);
    },
    pushState(_state: unknown, _title: string, url?: string | URL | null) {
      const next = url ? String(url) : browserStack[browserIndex];
      originalPushCalls.push(next);
      browserStack.splice(browserIndex + 1, browserStack.length - (browserIndex + 1), next);
      browserIndex = browserStack.length - 1;
      setLocationPath(next);
    },
    go(delta = 0) {
      goCalls.push(delta);
      const nextIndex = browserIndex + delta;
      const runTraversal = () => {
        if (nextIndex >= 0 && nextIndex < browserStack.length) {
          browserIndex = nextIndex;
          setLocationPath(browserStack[browserIndex]);
          dispatchWindowEvent(new MockEvent('popstate'));
        }
      };
      if (options.asyncGo) {
        pendingGoPopstates.push(runTraversal);
      } else {
        runTraversal();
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
    flushPendingGoPopstates() {
      while (pendingGoPopstates.length > 0) {
        const fn = pendingGoPopstates.shift();
        fn?.();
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

afterEach(() => {
  restoreGlobals();
});

describe('src/history.ts', () => {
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
    env.flushPendingGoPopstates();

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
