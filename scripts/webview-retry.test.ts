import { describe, expect, it } from 'bun:test';
import { runInNewContext } from 'node:vm';

const ios = await Bun.build({ entrypoints: [`${import.meta.dir}/../src/webview-stats.ts`], format: 'iife' });
const java = await Bun.file(
  `${import.meta.dir}/../android/src/main/java/ee/forgr/capacitor_updater/CapacitorUpdaterPlugin.java`,
).text();
const method = java.split('static String buildWebViewStatsReporterScript() {')[1].split('\n    }')[0];
const android = Array.from(method.matchAll(/^\s*(".*")/gm), (match) => JSON.parse(match[1])).join('');

function install(script: string) {
  const events: Record<string, (event?: unknown) => void> = {};
  const addEventListener = (name: string, handler: () => void) => (events[name] = handler);
  const timers = new Map<number, { due: number; run: () => void }>();
  const messages: string[] = [];
  let now = 0;
  let id = 0;
  let peak = 0;
  let callbacks = 0;
  const plugins: Record<string, unknown> = {};
  const location = { href: 'https://localhost/' };
  runInNewContext(script, {
    window: {
      addEventListener,
      location,
      Capacitor: { isNativePlatform: () => true, getPlatform: () => 'ios', Plugins: plugins },
    },
    document: { addEventListener, readyState: 'loading' },
    location,
    navigator: {},
    setInterval: () => 0,
    setTimeout(run: () => void, delay: number) {
      timers.set(id, { due: now + delay, run });
      peak = Math.max(peak, timers.size);
      return id++;
    },
    clearTimeout: (key: number) => timers.delete(key),
  });
  return {
    messages,
    error: (message: string) => events.error({ message }),
    ready: () => events.deviceready(),
    connect(onReport?: (message: string) => unknown) {
      plugins.CapacitorUpdater = {
        reportWebViewError({ message }: { message: string }) {
          messages.push(message);
          return onReport?.(message);
        },
      };
    },
    advance(until: number) {
      while (timers.size) {
        const [key, timer] = [...timers].sort((a, b) => a[1].due - b[1].due)[0];
        if (timer.due > until) break;
        timers.delete(key);
        now = timer.due;
        if (++callbacks > 100) throw new Error('Unbounded retries');
        timer.run();
      }
      now = until;
    },
    stats: () => ({ peak, callbacks, pending: timers.size, delivered: messages.length }),
  };
}

for (const [platform, script] of Object.entries({ ios: await ios.outputs[0].text(), android })) {
  describe(platform, () => {
    it('does no idle polling and delivers immediately when connected', () => {
      const reporter = install(script);
      reporter.ready();
      reporter.advance(12000);
      reporter.connect();
      reporter.error('first');
      expect(reporter.messages).toEqual(['first']);
      expect(reporter.stats().peak).toBe(0);
    });

    it('shares one retry across a burst, preserving order, dedupe and the report cap', () => {
      const reporter = install(script);
      const messages = Array.from({ length: 20 }, (_, i) => String(i));
      for (const message of messages) {
        reporter.error(message);
        reporter.error(message);
      }
      reporter.error('over cap');
      reporter.advance(900);
      expect(reporter.stats()).toEqual({ peak: 1, callbacks: 3, pending: 1, delivered: 0 });
      reporter.connect();
      reporter.advance(1000);
      expect(reporter.messages).toEqual(messages);
      reporter.advance(12000);
      expect(reporter.stats()).toEqual({ peak: 1, callbacks: 4, pending: 0, delivered: 20 });
    });

    for (const trigger of ['send', 'deviceready']) {
      it(`flushes on ${trigger} while pending and cancels the timer`, () => {
        const reporter = install(script);
        reporter.error('first');
        reporter.connect();
        if (trigger === 'send') reporter.error('second');
        else reporter.ready();
        expect(reporter.messages).toEqual(trigger === 'send' ? ['first', 'second'] : ['first']);
        reporter.advance(12000);
        expect(reporter.stats().callbacks).toBe(0);
      });
    }

    it('stops after 40 retries but keeps the queue available to a later readiness event', () => {
      const reporter = install(script);
      reporter.error('first');
      reporter.advance(9999);
      expect(reporter.stats().callbacks).toBe(39);
      reporter.advance(12000);
      reporter.error('second');
      expect(reporter.stats()).toEqual({ peak: 1, callbacks: 40, pending: 0, delivered: 0 });
      reporter.connect();
      reporter.ready();
      expect(reporter.messages).toEqual(['first', 'second']);
    });

    it('continues past throwing and rejecting bridge calls', () => {
      const reporter = install(script);
      reporter.error('throw');
      reporter.error('reject');
      reporter.error('last');
      reporter.connect((message) => {
        if (message === 'throw') throw new Error('bridge failure');
        if (message === 'reject') return Promise.reject(new Error('bridge failure'));
      });
      reporter.advance(250);
      expect(reporter.messages).toEqual(['throw', 'reject', 'last']);
      expect(reporter.stats().pending).toBe(0);
    });
  });
}
