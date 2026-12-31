import { describe, expect, it } from 'bun:test';
import fs from 'node:fs';
import path from 'node:path';

const pluginJavaPath = path.resolve(
  import.meta.dir,
  '../android/src/main/java/ee/forgr/capacitor_updater/CapacitorUpdaterPlugin.java',
);

function extractAndroidWebViewStatsScript(): string {
  const source = fs.readFileSync(pluginJavaPath, 'utf8');
  const match = source.match(
    /static String buildWebViewStatsReporterScript\(\)\s*\{\s*return\s*\(([\s\S]*?)\n\s*\);\s*\n\s*\}/,
  );
  if (!match) {
    throw new Error('Could not locate buildWebViewStatsReporterScript() in CapacitorUpdaterPlugin.java');
  }
  return match[1]
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean)
    .map((line) => line.replace(/\s*\+\s*$/, ''))
    .map((line) => JSON.parse(line) as string)
    .join('');
}

type Listener = (event: Record<string, unknown>) => void;

function createReporterHarness(href = 'https://localhost/home', previousHref?: string) {
  const script = extractAndroidWebViewStatsScript();
  const winListeners: Record<string, Listener[]> = {};
  const docListeners: Record<string, Listener[]> = {};
  const reported: Record<string, string>[] = [];
  const store: Record<string, string> = {};

  const windowObj = {
    addEventListener(type: string, fn: Listener) {
      (winListeners[type] ||= []).push(fn);
    },
    Capacitor: {
      Plugins: {
        CapacitorUpdater: {
          reportWebViewError(payload: Record<string, string>) {
            reported.push(payload);
            return Promise.resolve();
          },
        },
      },
    },
  };
  const documentObj = {
    addEventListener(type: string, fn: Listener) {
      (docListeners[type] ||= []).push(fn);
    },
  };
  const locationObj = { href };
  if (previousHref) {
    store['CapacitorUpdater.webViewSession'] = JSON.stringify({ active: true, href: previousHref });
  }
  const navigatorObj = { userAgent: 'Mozilla/5.0 Android' };
  const localStorageObj = {
    getItem(key: string) {
      return store[key] ?? null;
    },
    setItem(key: string, value: string) {
      store[key] = value;
    },
  };

  const runner = new Function(
    'window',
    'document',
    'location',
    'navigator',
    'localStorage',
    'setInterval',
    'setTimeout',
    script,
  );
  runner(
    windowObj,
    documentObj,
    locationObj,
    navigatorObj,
    localStorageObj,
    () => 0,
    () => 0,
  );

  return { winListeners, docListeners, reported };
}

describe('Android buildWebViewStatsReporterScript()', () => {
  const origin = 'https://example.test';
  const prefix = origin + '/' + 'a'.repeat(2030 - origin.length - 2) + '/';
  const segment = '00000000-0000-4000-8000-000000000000';
  const exact = origin + '/' + 'b'.repeat(2048 - origin.length - 1);

  it.each([
    ['split identifier', prefix + segment, prefix],
    ['long query', origin + '/page?' + 'q'.repeat(3000) + '#part', origin + '/page'],
    ['fragment first', origin + '/page#part?query', origin + '/page'],
    ['exact limit', exact + '?query', exact],
    ['slash just outside limit', exact + '/next', exact],
    ['slash at limit', exact.slice(0, -1) + '/next', exact.slice(0, -1) + '/'],
    ['long first segment', exact + 'x', origin + '/'],
    ['long authority', 'https://' + 'a'.repeat(2050), ''],
    ['long network authority', '//' + 'a'.repeat(2050) + '/next', ''],
    ['no path boundary', 'a'.repeat(2050), ''],
  ])('bounds all URL fields without partial segments (%s)', (_, input, expected) => {
    const { winListeners, reported } = createReporterHarness(input, input);
    winListeners.error[0]({ filename: input, message: 'test' });
    expect(reported).toHaveLength(2);
    expect(reported[0].previous_href).toBe(expected);
    expect(reported[1].href).toBe(expected);
    expect(reported[1].source).toBe(expected);
  });

  it('deduplicates using the original source before bounding URLs', () => {
    const { winListeners, reported } = createReporterHarness();
    for (const suffix of ['a', 'b', 'a']) {
      winListeners.error[0]({ filename: prefix + segment + suffix, message: 'test' });
    }
    expect(reported.map((payload) => payload.source)).toEqual([prefix, prefix]);
  });

  it('deduplicates on full unclipped payload before clipping message and stack', () => {
    const { winListeners, reported } = createReporterHarness();
    const onRejection = winListeners.unhandledrejection[0];

    const sharedPrefix = 'P'.repeat(2048);
    const sharedStackPrefix = 'S'.repeat(4096);

    onRejection({ reason: { message: `${sharedPrefix}-suffix-alpha`, stack: `${sharedStackPrefix}-frame-1` } });
    onRejection({ reason: { message: `${sharedPrefix}-suffix-beta`, stack: `${sharedStackPrefix}-frame-1` } });
    // Duplicate of first rejection must still be dropped
    onRejection({ reason: { message: `${sharedPrefix}-suffix-alpha`, stack: `${sharedStackPrefix}-frame-1` } });
    // Same message but distinct unclipped stack tail must still report
    onRejection({ reason: { message: `${sharedPrefix}-suffix-alpha`, stack: `${sharedStackPrefix}-frame-2` } });

    expect(reported).toHaveLength(3);
    for (const payload of reported) {
      expect(payload.message.length).toBe(2048);
      expect(payload.stack.length).toBe(4096);
    }
  });

  it('skips event and error property access after maxReports cap is reached', () => {
    const { winListeners, docListeners, reported } = createReporterHarness();
    const onRejection = winListeners.unhandledrejection[0];
    const onError = winListeners.error[0];
    const onCsp = docListeners.securitypolicyviolation[0];

    for (let i = 0; i < 20; i += 1) {
      onRejection({ reason: { message: `unique-error-${i}` } });
    }
    expect(reported).toHaveLength(20);

    let getterCalls = 0;
    const errorTrap = {
      get message() {
        getterCalls += 1;
        return 'trap';
      },
      get stack() {
        getterCalls += 1;
        return 'trap-stack';
      },
    };
    const cspTrap = {
      get violatedDirective() {
        getterCalls += 1;
        return 'script-src';
      },
      get blockedURI() {
        getterCalls += 1;
        return 'https://evil.example';
      },
    };

    onRejection({ reason: errorTrap });
    onError({ message: '', filename: '', lineno: 1, colno: 1, error: errorTrap });
    onCsp(cspTrap);

    expect(getterCalls).toBe(0);
    expect(reported).toHaveLength(20);
  });
});
