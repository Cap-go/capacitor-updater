import './style.css';
import { App } from '@capacitor/app';
import { Capacitor } from '@capacitor/core';
import { SplashScreen } from '@capacitor/splash-screen';
import { CapacitorUpdater } from '@capgo/capacitor-updater';

if (window.__capgoProbe) {
  window.__capgoProbe.moduleLoadedAt = new Date().toISOString();
}
console.log('[Harness] module boot', window.__capgoProbe ?? null);

const plugin = CapacitorUpdater;
const platform = Capacitor.getPlatform();
const isMaestroE2E =
  import.meta.env.VITE_CAPGO_MAESTRO_BUILD === 'true' || window.__capgoMaestroIsE2E === true;
const buildLabel = import.meta.env.VITE_CAPGO_APP_LABEL ?? 'manual-build';
const scenarioId = import.meta.env.VITE_CAPGO_SCENARIO ?? 'manual';
const directUpdateMode = import.meta.env.VITE_CAPGO_DIRECT_UPDATE ?? 'false';
const serverUrl = import.meta.env.VITE_CAPGO_SERVER_URL ?? 'not-configured';
const allowManualBundleError = import.meta.env.VITE_CAPGO_ALLOW_MANUAL_BUNDLE_ERROR === 'true';
const allowModifyAppId = import.meta.env.VITE_CAPGO_ALLOW_MODIFY_APP_ID === 'true';
const allowModifyUrl = import.meta.env.VITE_CAPGO_ALLOW_MODIFY_URL === 'true';
const allowSetDefaultChannel = import.meta.env.VITE_CAPGO_ALLOW_SET_DEFAULT_CHANNEL !== 'false';
const persistCustomId = import.meta.env.VITE_CAPGO_PERSIST_CUSTOM_ID === 'true';
const persistModifyUrl = import.meta.env.VITE_CAPGO_PERSIST_MODIFY_URL === 'true';
const skipNotifyAppReady = import.meta.env.VITE_CAPGO_SKIP_NOTIFY_APP_READY === 'true';
const bootStorageKey = '__capgo_maestro_boot_count';
const lastActionStorageKey = '__capgo_maestro_last_action';
const lastActionMarkerStorageKey = '__capgo_maestro_last_action_marker';
const lastActionResultStorageKey = '__capgo_maestro_last_action_result';
const lastErrorStorageKey = '__capgo_maestro_last_error';
const lastPhaseStorageKey = '__capgo_maestro_last_phase';
const pendingBootActionStorageKey = '__capgo_maestro_pending_boot_action';
const pendingReloadActionStorageKey = '__capgo_maestro_pending_reload_action';
const fallbackUpdateUrl = 'https://example.com/api/auto_update';
const maxEvents = 10;
const defaultSmokeAppId = 'app.capgo.updater';
const runtimeSmokeAppId = 'app.capgo.updater.e2e';
const runtimeSmokeCustomId = 'qa-user-42';
const runtimeStoreAppId = '361309726';
const bootActionFromStorage = window.localStorage.getItem(pendingBootActionStorageKey) ?? 'none';
const reloadActionFromStorage =
  window.localStorage.getItem(pendingReloadActionStorageKey) ?? 'none';

if (bootActionFromStorage === 'none' && reloadActionFromStorage === 'none') {
  window.localStorage.removeItem(lastActionStorageKey);
  window.localStorage.removeItem(lastActionMarkerStorageKey);
  window.localStorage.removeItem(lastActionResultStorageKey);
  window.localStorage.removeItem(lastErrorStorageKey);
  window.localStorage.removeItem(lastPhaseStorageKey);
}

window.localStorage.removeItem(pendingBootActionStorageKey);
window.localStorage.removeItem(pendingReloadActionStorageKey);

const lastActionFromStorage = window.localStorage.getItem(lastActionStorageKey) ?? 'none';
const lastActionMarkerFromStorage =
  window.localStorage.getItem(lastActionMarkerStorageKey) ??
  window.localStorage.getItem(lastActionResultStorageKey) ??
  'none';
const lastActionResultFromStorage =
  window.localStorage.getItem(lastActionResultStorageKey) ?? 'idle';

function requireElement(id) {
  const element = document.getElementById(id);
  if (!element) {
    throw new Error(`Expected #${id} in index.html`);
  }
  return element;
}

const elements = {
  actionStatus: requireElement('action-status'),
  appIdState: requireElement('app-id-state'),
  appLabel: requireElement('app-label'),
  appReadyEvent: requireElement('app-ready-event'),
  autoUpdateAvailable: requireElement('auto-update-available'),
  autoUpdateEnabled: requireElement('auto-update-enabled'),
  bootCount: requireElement('boot-count'),
  breakingEvent: requireElement('breaking-event'),
  bundleCount: requireElement('bundle-count'),
  channelPrivateEvent: requireElement('channel-private-event'),
  currentBundle: requireElement('current-bundle'),
  currentBundleSource: requireElement('current-bundle-source'),
  debugOutput: requireElement('debug-output'),
  demoApplyUpdate: requireElement('demo-apply-update'),
  demoBundleChip: requireElement('demo-bundle-chip'),
  demoChannelChip: requireElement('demo-channel-chip'),
  demoCheckUpdate: requireElement('demo-check-update'),
  demoDownloadUpdate: requireElement('demo-download-update'),
  demoLastDownload: requireElement('demo-last-download'),
  demoLatestChip: requireElement('demo-latest-chip'),
  demoNextBundle: requireElement('demo-next-bundle'),
  demoNotifyChip: requireElement('demo-notify-chip'),
  demoReloadApp: requireElement('demo-reload-app'),
  downloadCompleteEventState: requireElement('download-complete-event-state'),
  downloadCompleteEvent: requireElement('download-complete-event'),
  directUpdateMode: requireElement('direct-update-mode'),
  downloadEventState: requireElement('download-event-state'),
  downloadEvent: requireElement('download-event'),
  downloadFailedEvent: requireElement('download-failed-event'),
  e2eSummary: requireElement('e2e-summary'),
  eventLog: requireElement('event-log'),
  failedUpdateState: requireElement('failed-update-state'),
  flexibleUpdateEvent: requireElement('flexible-update-event'),
  getChannelState: requireElement('get-channel-state'),
  getChannelReadState: requireElement('get-channel-read-state'),
  harnessReady: requireElement('harness-ready'),
  heroBootProbe: requireElement('hero-boot-probe'),
  heroResultMarker: requireElement('hero-result-marker'),
  lastGetLatestCheckState: requireElement('last-get-latest-check-state'),
  lastListChannelsCheckState: requireElement('last-list-channels-check-state'),
  lastPrivateChannelCheckState: requireElement('last-private-channel-check-state'),
  lastSetChannelBetaCheckState: requireElement('last-set-channel-beta-check-state'),
  lastUnsetChannelCheckState: requireElement('last-unset-channel-check-state'),
  lastAction: requireElement('last-action'),
  lastActionResult: requireElement('last-action-result'),
  lastDownload: requireElement('last-download'),
  lastError: requireElement('last-error'),
  latestVersionState: requireElement('latest-version-state'),
  listChannelsState: requireElement('list-channels-state'),
  nextBundle: requireElement('next-bundle'),
  noNeedUpdateEventState: requireElement('no-need-update-event-state'),
  noNeedUpdateEvent: requireElement('no-need-update-event'),
  notifyStatus: requireElement('notify-status'),
  output: requireElement('plugin-output'),
  qaToolsDetails: requireElement('qa-tools-details'),
  quickActions: requireElement('quick-actions'),
  quickRunSmokeSequenceButton: requireElement('quick-run-smoke-sequence'),
  refreshButton: requireElement('refresh-state'),
  reloadMarker: requireElement('reload-marker'),
  resultMarker: requireElement('result-marker'),
  runSmokeSequenceButton: requireElement('run-smoke-sequence'),
  scenarioId: requireElement('scenario-id'),
  sequenceStatus: requireElement('sequence-status'),
  setNextEventState: requireElement('set-next-event-state'),
  serverActiveRelease: requireElement('server-active-release'),
  serverLastAppId: requireElement('server-last-app-id'),
  serverLastChannel: requireElement('server-last-channel'),
  serverLastCustomId: requireElement('server-last-custom-id'),
  serverLastDefaultChannel: requireElement('server-last-default-channel'),
  serverChannelUrl: requireElement('server-channel-url'),
  serverLastVersion: requireElement('server-last-version'),
  serverStatsUrl: requireElement('server-stats-url'),
  serverStatsActions: requireElement('server-stats-actions'),
  serverUpdateUrl: requireElement('server-update-url'),
  serverUrl: requireElement('server-url'),
  setEvent: requireElement('set-event'),
  setNextEvent: requireElement('set-next-event'),
  shakeChannelSelectorState: requireElement('shake-channel-selector-state'),
  shakeMenuState: requireElement('shake-menu-state'),
  smokeActions: requireElement('smoke-actions'),
  updateAvailableEventState: requireElement('update-available-event-state'),
  updateAvailableEvent: requireElement('update-available-event'),
  updateFailedEventState: requireElement('update-failed-event-state'),
  updateFailedEvent: requireElement('update-failed-event'),
};

const actionCards = new Map();
const actionMarkers = new Map();
let listenersAttached = false;
let smokeSequencePromise = null;
let refreshStatePromise = null;
let refreshStateQueued = false;
let actionInProgress = false;
let sequenceInProgress = false;
let smokeSequenceStatus = 'idle';
let lastTouchLikeActionAt = 0;
let lastGlobalActionTriggerAt = 0;
let suppressNonSequenceActionsUntil = 0;
let suppressActionTriggersUntil = 0;
const quickActionIds = [
  'set-app-id',
  'set-custom-id',
  'set-runtime-urls',
  'set-channel-beta',
  'unset-channel',
  'reset-server-release',
  'advance-server-release',
  'download-latest-bundle',
  'download-latest-bundle-observe-store',
  'set-last-downloaded-bundle',
  'queue-last-downloaded-bundle',
  'reload-app',
  'get-next-bundle',
  'set-multi-delay',
  'cancel-delay',
  'get-latest',
  'queue-boot-get-latest',
  'get-latest-no-update',
  'get-failed-update',
  'set-bundle-error',
  'delete-inactive-bundle',
  'reset-to-builtin',
  'verify-persisted-config',
  'get-app-update-info',
  'perform-immediate-update',
  'start-flexible-update',
  'complete-flexible-update',
  'open-app-store',
  'queue-boot-verify-persisted-config',
];
const smokeSequenceDefaultDelayMs = isMaestroE2E ? 0 : 150;
const smokeSequenceMutationDelayMs = isMaestroE2E ? 0 : 300;
const actionTriggerCooldownMs = 250;
const reloadActionTriggerCooldownMs = isMaestroE2E ? 1500 : 8000;
const smokeSequenceExtendedSettleActionIds = new Set([
  'set-app-id',
  'set-custom-id',
  'set-update-url',
  'set-stats-url',
  'set-channel-url',
  'set-channel-beta',
  'unset-channel',
  'remove-all-listeners',
]);
const manualZipStoreContractSmokeActionIds =
  platform === 'ios'
    ? []
    : [
        'get-app-update-info',
        'perform-immediate-update',
        'start-flexible-update',
        'complete-flexible-update',
        'get-latest',
      ];
const manualZipChannelSmokeActionIds =
  platform === 'ios' ? [] : ['set-channel-beta', 'get-channel', 'unset-channel'];
const manualZipSmokeActionIds =
  platform === 'ios'
    ? [
        'set-app-id',
        'set-custom-id',
        'set-update-url',
        'set-stats-url',
        'notify-app-ready',
        'set-channel-url',
        'set-channel-beta',
        'unset-channel',
        'queue-boot-verify-persisted-config',
      ]
    : [
        'notify-app-ready',
        'current-bundle',
        'list-bundles',
        'get-plugin-version',
        'get-builtin-version',
        'get-device-id',
        'is-auto-update-enabled',
        'is-auto-update-available',
        'get-app-id',
        'set-app-id',
        'set-custom-id',
        'set-update-url',
        'set-stats-url',
        'set-channel-url',
        'get-latest',
        ...manualZipChannelSmokeActionIds,
        'get-next-bundle',
        'get-failed-update',
        'set-shake-menu',
        'is-shake-menu-enabled',
        'set-shake-channel-selector',
        'is-shake-channel-selector-enabled',
        'queue-boot-verify-persisted-config',
        'remove-all-listeners',
        ...manualZipStoreContractSmokeActionIds,
      ];
const coreSmokeExcludedActionIds = new Set([
  'get-app-update-info',
  'open-app-store',
  'perform-immediate-update',
  'start-flexible-update',
  'complete-flexible-update',
  'set-shake-menu',
  'is-shake-menu-enabled',
  'set-shake-channel-selector',
  'is-shake-channel-selector-enabled',
]);
const smokeSequenceActionIdsByScenario = {
  'manual-zip': manualZipSmokeActionIds,
  'manual-zip-no-persist': [
    'set-custom-id',
    'set-app-id',
    'set-update-url',
    'set-stats-url',
    'set-channel-url',
    'set-channel-beta',
    'get-channel',
    'unset-channel',
    'queue-boot-verify-persisted-config',
  ],
  'manual-zip-config-guards': [
    'set-custom-id',
    'set-app-id',
    'set-update-url',
    'set-stats-url',
    'set-channel-url',
    'set-channel-beta',
    'get-channel',
    'set-channel-private',
    'unset-channel',
    'queue-boot-verify-persisted-config',
  ],
};

// One token per WebView page session: a bundle reload in the same WebView keeps it, a new app process starts
// without it. E2E flows compare it across a background install to prove the app was resumed, not relaunched.
// Only a 32-hex token is valid: the 'unavailable' fallback never matches, so a flow cannot pass without storage.
const WEB_SESSION_STORAGE_KEY = 'capgo-e2e-web-session';
const webSessionId = (() => {
  try {
    let id = window.sessionStorage.getItem(WEB_SESSION_STORAGE_KEY);
    if (!id) {
      id = Array.from(window.crypto.getRandomValues(new Uint8Array(16)), (byte) => byte.toString(16).padStart(2, '0')).join('');
      window.sessionStorage.setItem(WEB_SESSION_STORAGE_KEY, id);
    }
    return id;
  } catch {
    return 'unavailable';
  }
})();

const state = {
  autoUpdateAvailable: 'loading',
  autoUpdateEnabled: 'loading',
  bootCount: incrementBootCount(),
  bootProbe: 'not-needed',
  bundles: [],
  currentBundle: null,
  eventMarkers: {
    appReady: 'none',
    appReloaded: 'none',
    breakingAvailable: 'none',
    channelPrivate: 'none',
    download: 'none',
    downloadComplete: 'none',
    downloadFailed: 'none',
    flexibleUpdate: 'none',
    noNeedUpdate: 'none',
    set: 'none',
    setNext: 'none',
    updateAvailable: 'none',
    updateFailed: 'none',
  },
  events: [],
  failedUpdate: null,
  getChannelResult: null,
  getChannelReadMarker: 'not-run',
  harnessReady: false,
  runtimeUrlsReady: false,
  lastGetLatestCheck: 'not-run',
  lastListChannelsCheck: 'not-run',
  lastPrivateChannelCheck: 'not-run',
  lastSetChannelBetaCheck: 'not-run',
  lastUnsetChannelCheck: 'not-run',
  listChannelsResult: null,
  lastAction: lastActionFromStorage,
  lastActionMarker: lastActionMarkerFromStorage,
  lastActionResult: lastActionResultFromStorage,
  lastDownload: 'none',
  lastDownloadedBundleId: null,
  lastDownloadedBundleVersion: 'none',
  lastError: null,
  lastHarnessSnapshot: '',
  lastPhase: 'idle',
  lastLatest: null,
  nextBundle: null,
  notifyStatus: skipNotifyAppReady ? 'skipped by build' : 'pending',
  reloadMarkerAction: reloadActionFromStorage,
  serverDebug: null,
  sequenceRuns: 0,
  shakeChannelSelectorEnabled: 'loading',
  shakeMenuEnabled: 'loading',
};

function incrementBootCount() {
  const stored = Number(window.localStorage.getItem(bootStorageKey) ?? '0');
  const previous = Number.isFinite(stored) ? stored : 0;
  const next = previous + 1;
  window.localStorage.setItem(bootStorageKey, String(next));
  return next;
}

function getServerBaseUrl() {
  if (!serverUrl.startsWith('http')) {
    return null;
  }

  try {
    const parsed = new URL(serverUrl);
    return `${parsed.protocol}//${parsed.host}`;
  } catch {
    return null;
  }
}

function pause(ms) {
  const delayMs = isMaestroE2E ? Math.min(ms, Math.max(0, Math.floor(ms * 0.2))) : ms;
  return new Promise((resolve) => window.setTimeout(resolve, delayMs));
}

function getSmokeSequenceDelayMs(actionId) {
  if (smokeSequenceExtendedSettleActionIds.has(actionId)) {
    return smokeSequenceMutationDelayMs;
  }

  return smokeSequenceDefaultDelayMs;
}

function createServerEndpoint(pathname) {
  const baseUrl = getServerBaseUrl();

  if (!baseUrl) {
    return null;
  }

  const url = new URL(pathname, `${baseUrl}/`);
  url.searchParams.set('scenario', scenarioId);
  return url.toString();
}

function appendQueryParam(urlString, key, value) {
  try {
    const url = new URL(urlString);
    url.searchParams.set(key, value);
    return url.toString();
  } catch {
    return urlString;
  }
}

function getDefaultUpdateUrl() {
  return serverUrl.startsWith('http') ? serverUrl : fallbackUpdateUrl;
}

function getDefaultStatsUrl() {
  return createServerEndpoint('/api/stats') ?? 'https://example.com/api/stats';
}

function getDefaultChannelUrl() {
  return createServerEndpoint('/api/channel') ?? 'https://example.com/api/channel';
}

function getRuntimeUpdateUrl() {
  return appendQueryParam(getDefaultUpdateUrl(), 'source', 'runtime-update');
}

function getRuntimeStatsUrl() {
  return appendQueryParam(getDefaultStatsUrl(), 'source', 'runtime-stats');
}

function getRuntimeChannelUrl() {
  return appendQueryParam(getDefaultChannelUrl(), 'source', 'runtime-channel');
}

function formatObservedRequestUrl(value, allowedKeys = []) {
  if (!value) {
    return 'none';
  }

  try {
    const url = new URL(value, window.location.origin);
    if (allowedKeys.length) {
      const search = new URLSearchParams();
      allowedKeys.forEach((key) => {
        const nextValue = url.searchParams.get(key);
        if (nextValue !== null) {
          search.set(key, nextValue);
        }
      });
      const normalizedSearch = search.toString();
      return normalizedSearch ? `${url.pathname}?${normalizedSearch}` : url.pathname;
    }
    return `${url.pathname}${url.search}`;
  } catch {
    return String(value);
  }
}

function getBundleVersion(bundle) {
  if (typeof bundle === 'string') {
    const parsedVersion =
      bundle.match(/versionName=([^,}]+)/)?.[1] ??
      bundle.match(/version_name=([^,}]+)/)?.[1] ??
      bundle.match(/version=([^,}]+)/)?.[1];
    return parsedVersion?.trim() || bundle;
  }

  if (!bundle) {
    return 'none';
  }

  return bundle.versionName ?? bundle.version_name ?? bundle.version ?? bundle.id ?? 'unknown';
}

function getBundleSource(bundle) {
  if (!bundle) {
    return 'none';
  }

  return bundle.id === 'builtin' ? 'builtin' : 'downloaded';
}

function getBundleStatus(bundle) {
  return bundle?.status ?? 'unknown';
}

function getTimestamp(bundle) {
  if (!bundle?.downloaded) {
    return Number.NEGATIVE_INFINITY;
  }

  const parsed = Date.parse(bundle.downloaded);
  return Number.isNaN(parsed) ? Number.NEGATIVE_INFINITY : parsed;
}

function sortBundlesByDownloadDate(left, right) {
  return getTimestamp(right) - getTimestamp(left);
}

function getLastDownloadedBundle(bundles) {
  return (
    [...bundles].filter((bundle) => bundle?.id !== 'builtin').sort(sortBundlesByDownloadDate)[0] ??
    null
  );
}

function getLatestInactiveBundle(bundles) {
  const currentId = state.currentBundle?.id;
  const nextId = state.nextBundle?.id;

  return (
    [...bundles]
      .filter(
        (bundle) => bundle?.id !== 'builtin' && bundle?.id !== currentId && bundle?.id !== nextId,
      )
      .sort(sortBundlesByDownloadDate)[0] ?? null
  );
}

function formatAvailableChannels(result) {
  const channels = Array.isArray(result?.channels) ? result.channels : [];

  if (!channels.length) {
    return 'none';
  }

  return channels
    .map((channel) => channel?.name ?? channel?.id ?? 'unknown')
    .filter(Boolean)
    .join(', ');
}

function addEvent(label, payload) {
  const entry = {
    label,
    payload,
    timestamp: new Date().toISOString(),
  };

  state.events.unshift(entry);
  state.events = state.events.slice(0, maxEvents);
  renderEventLog();
}

function renderEventLog() {
  elements.eventLog.innerHTML = '';

  if (!state.events.length) {
    const item = document.createElement('li');
    item.textContent = 'No updater events captured yet.';
    elements.eventLog.appendChild(item);
    return;
  }

  state.events.forEach((entry) => {
    const item = document.createElement('li');
    const bundle = entry.payload?.bundle ? getBundleVersion(entry.payload.bundle) : '';
    const detail =
      bundle ||
      entry.payload?.version ||
      entry.payload?.message ||
      entry.payload?.status ||
      entry.payload?.installStatus ||
      '';
    const detailSuffix = detail ? `: ${detail}` : '';
    item.textContent = `${entry.label}${detailSuffix}`;
    elements.eventLog.appendChild(item);
  });
}

function formatEventMarkerValue(eventName, payload) {
  if (eventName === 'appReloaded') {
    return 'observed';
  }

  if (eventName === 'onFlexibleUpdateStateChange') {
    return `${payload?.installStatus ?? 'unknown'}:${payload?.bytesDownloaded ?? 0}/${payload?.totalBytesToDownload ?? 0}`;
  }

  if (eventName === 'download') {
    return `${payload?.percent ?? 0}%:${getBundleVersion(payload?.bundle ?? payload)}`;
  }

  if (payload?.bundle) {
    return getBundleVersion(payload.bundle);
  }

  return (
    payload?.channel ??
    payload?.version ??
    payload?.message ??
    payload?.status ??
    payload?.error ??
    'observed'
  );
}

/**
 * Stores the latest value seen for an updater event type, shown in the event status lines.
 * @param {string} eventName The updaterEvent type.
 * @param {object | undefined} payload The updaterEvent data.
 */
function recordEventMarker(eventName, payload) {
  const markerValue = formatEventMarkerValue(eventName, payload);

  if (eventName === 'breakingAvailable') {
    state.eventMarkers.breakingAvailable = markerValue;
    return;
  }

  if (eventName === 'onFlexibleUpdateStateChange') {
    state.eventMarkers.flexibleUpdate = markerValue;
    return;
  }

  state.eventMarkers[eventName] = markerValue;
}

function createHarnessSnapshot() {
  return {
    appId: elements.appIdState.textContent,
    allowManualBundleError,
    allowModifyAppId,
    allowModifyUrl,
    allowSetDefaultChannel,
    autoUpdateAvailable: state.autoUpdateAvailable,
    autoUpdateEnabled: state.autoUpdateEnabled,
    bootCount: state.bootCount,
    buildLabel,
    currentBundleSource: getBundleSource(state.currentBundle),
    currentBundleVersion: getBundleVersion(state.currentBundle),
    directUpdateMode,
    failedUpdateVersion: getBundleVersion(state.failedUpdate?.bundle ?? state.failedUpdate),
    harnessReady: state.harnessReady,
    lastDownload: state.lastDownload,
    lastPhase: state.lastPhase,
    lastActionMarker: state.lastActionMarker,
    lastActionResult: state.lastActionResult,
    latestVersion: state.lastLatest?.version ?? 'none',
    nextBundleVersion: getBundleVersion(state.nextBundle),
    notifyStatus: state.notifyStatus,
    platform,
    persistCustomId,
    persistModifyUrl,
    reloadMarkerAction: state.reloadMarkerAction,
    scenarioId,
    serverActiveRelease: state.serverDebug?.activeRelease ?? 'none',
    serverLastAppId: state.serverDebug?.debug?.lastUpdateRequest?.payload?.app_id ?? 'none',
    serverLastCustomId:
      state.serverDebug?.debug?.lastUpdateRequest?.payload?.custom_id ??
      state.serverDebug?.debug?.lastChannelRequest?.payload?.custom_id ??
      'none',
    downloadCompleteEventVersion: state.eventMarkers.downloadComplete,
    updateAvailableEventVersion: state.eventMarkers.updateAvailable,
    setEventVersion: state.eventMarkers.set,
    setNextEventVersion: state.eventMarkers.setNext,
  };
}

function logHarnessState(snapshot) {
  const serializedSnapshot = JSON.stringify(snapshot);

  if (serializedSnapshot === state.lastHarnessSnapshot) {
    return;
  }

  state.lastHarnessSnapshot = serializedSnapshot;
  console.log({ harnessState: sanitizeLogValue(snapshot) });
}

function sanitizeLogValue(value) {
  if (typeof value === 'string') {
    return value.replace(/[\r\n]+/g, ' ');
  }

  if (Array.isArray(value)) {
    return value.map((entry) => sanitizeLogValue(entry));
  }

  if (value && typeof value === 'object') {
    return Object.fromEntries(
      Object.entries(value).map(([key, entry]) => [key, sanitizeLogValue(entry)]),
    );
  }

  return value;
}

async function refreshServerState() {
  const controlStateUrl = createServerEndpoint('/api/control/state');

  if (!controlStateUrl) {
    state.serverDebug = null;
    return;
  }

  try {
    const response = await withTimeout('refreshServerState()', () => fetch(controlStateUrl), 15000);

    if (!response.ok) {
      throw new Error(`HTTP ${response.status}`);
    }

    state.serverDebug = await response.json();
  } catch (error) {
    state.serverDebug = {
      debug: null,
      error: error?.message ?? String(error),
    };
  }
}

async function performRefreshState() {
  try {
    state.lastPhase = 'refresh-state:core';
    renderState();
    const [currentResult, nextBundle, listResult] = await Promise.all([
      withTimeout('refreshState current()', () => plugin.current()),
      withTimeout('refreshState getNextBundle()', () => plugin.getNextBundle()),
      withTimeout('refreshState list()', () => plugin.list()),
    ]);

    state.currentBundle = currentResult?.bundle ?? currentResult;
    state.nextBundle = nextBundle?.bundle ?? nextBundle;
    state.bundles = listResult?.bundles ?? [];
    state.lastDownload = getBundleVersion(getLastDownloadedBundle(state.bundles));

    const lastDownloadedBundle = getLastDownloadedBundle(state.bundles);
    if (lastDownloadedBundle) {
      state.lastDownloadedBundleId = lastDownloadedBundle.id ?? null;
      state.lastDownloadedBundleVersion = getBundleVersion(lastDownloadedBundle);
    }

    state.lastPhase = 'refresh-state:probes';
    renderState();
    const [autoUpdateEnabled, autoUpdateAvailable, shakeMenu, shakeChannelSelector] =
      await Promise.allSettled([
        withTimeout('refreshState isAutoUpdateEnabled()', () => plugin.isAutoUpdateEnabled()),
        withTimeout('refreshState isAutoUpdateAvailable()', () => plugin.isAutoUpdateAvailable()),
        withTimeout('refreshState isShakeMenuEnabled()', () => plugin.isShakeMenuEnabled()),
        withTimeout('refreshState isShakeChannelSelectorEnabled()', () =>
          plugin.isShakeChannelSelectorEnabled(),
        ),
      ]);

    if (autoUpdateEnabled.status === 'fulfilled') {
      state.autoUpdateEnabled = String(autoUpdateEnabled.value?.enabled ?? 'unknown');
    }

    if (autoUpdateAvailable.status === 'fulfilled') {
      state.autoUpdateAvailable = String(autoUpdateAvailable.value?.available ?? 'unknown');
    }

    if (shakeMenu.status === 'fulfilled') {
      state.shakeMenuEnabled = String(shakeMenu.value?.enabled ?? 'unknown');
    }

    if (shakeChannelSelector.status === 'fulfilled') {
      state.shakeChannelSelectorEnabled = String(shakeChannelSelector.value?.enabled ?? 'unknown');
    }

    if (!state.lastActionMarker?.includes(':error')) {
      state.lastError = null;
    }
  } catch (error) {
    state.lastError = error?.message ?? String(error);
    addEvent('Refresh error', { message: state.lastError });
  }

  await refreshServerState();
  renderState();
}

async function refreshState() {
  if (refreshStatePromise) {
    refreshStateQueued = true;
    return refreshStatePromise;
  }

  refreshStatePromise = (async () => {
    do {
      refreshStateQueued = false;
      await performRefreshState();
    } while (refreshStateQueued);
  })();

  try {
    return await refreshStatePromise;
  } finally {
    refreshStatePromise = null;
  }
}

function publishHarnessMarker(markerId, outcome = 'success') {
  const marker = `${markerId}:${outcome}`;
  state.lastActionMarker = marker;
  state.lastActionResult = marker;
  state.lastPhase = marker;
  if (outcome === 'success') {
    state.lastError = null;
  }
  window.localStorage.setItem(lastActionMarkerStorageKey, marker);
  window.localStorage.setItem(lastActionResultStorageKey, marker);
  elements.heroResultMarker.textContent = `Marker: ${marker}`;
  elements.resultMarker.textContent = `M:${marker}`;
  renderState();
}

/** Writes the current harness state into the page, including the event status lines Maestro asserts. */
function renderState() {
  const serverDebug = state.serverDebug?.debug ?? null;
  const lastUpdatePayload = serverDebug?.lastUpdateRequest?.payload ?? {};
  const lastChannelPayload = serverDebug?.lastChannelRequest?.payload ?? {};
  const serverStatsActions = serverDebug?.statsActions ?? [];
  const serverUpdateUrl = formatObservedRequestUrl(serverDebug?.lastUpdateRequest?.url);
  const serverChannelUrl = formatObservedRequestUrl(serverDebug?.lastChannelRequest?.url, [
    'scenario',
    'source',
  ]);
  const serverStatsUrl = formatObservedRequestUrl(serverDebug?.lastStatsRequest?.url);
  const harnessSnapshot = createHarnessSnapshot();

  elements.appLabel.textContent = `Build label: ${buildLabel}`;
  elements.lastAction.textContent = `Last action: ${state.lastAction}`;
  elements.lastActionResult.textContent = `Last action result: ${state.lastActionResult}`;
  elements.heroBootProbe.textContent = `Probe: ${state.bootProbe}`;
  elements.heroResultMarker.textContent = `Marker: ${state.lastActionMarker}`;
  elements.resultMarker.textContent = `M:${state.lastActionMarker}`;
  elements.lastError.textContent = `Last error: ${state.lastError ?? 'none'}`;
  elements.downloadEventState.textContent = `Download event: ${state.eventMarkers.download}`;
  elements.downloadCompleteEventState.textContent = `Download complete event: ${state.eventMarkers.downloadComplete}`;
  elements.updateAvailableEventState.textContent = `Update available event: ${state.eventMarkers.updateAvailable}`;
  elements.setNextEventState.textContent = `Set next event: ${state.eventMarkers.setNext}`;
  elements.noNeedUpdateEventState.textContent = `No need update event: ${state.eventMarkers.noNeedUpdate}`;
  elements.updateFailedEventState.textContent = `Update failed event: ${state.eventMarkers.updateFailed}`;
  elements.actionStatus.textContent = `Status: ${state.lastPhase}`;
  const runtimeUrlsLabel =
    scenarioId === 'manual-manifest'
      ? ` | Runtime URLs: ${state.runtimeUrlsReady ? 'ready' : 'pending'}`
      : '';
  elements.harnessReady.textContent = `Harness ready: ${state.harnessReady ? 'yes' : 'no'}${runtimeUrlsLabel}`;
  elements.scenarioId.textContent = `Scenario: ${scenarioId}`;
  elements.directUpdateMode.textContent = `Direct update mode: ${directUpdateMode}`;
  elements.serverUrl.textContent = `Server URL: ${serverUrl}`;
  elements.bootCount.textContent = `Boot count: ${state.bootCount}`;
  elements.notifyStatus.textContent = `Notify app ready: ${state.notifyStatus}`;
  elements.autoUpdateEnabled.textContent = `Auto update enabled: ${state.autoUpdateEnabled}`;
  elements.autoUpdateAvailable.textContent = `Auto update available: ${state.autoUpdateAvailable}`;
  elements.currentBundleSource.textContent = `Current bundle source: ${getBundleSource(state.currentBundle)}`;
  elements.currentBundle.textContent = `Current bundle version: ${getBundleVersion(state.currentBundle)}`;
  elements.nextBundle.textContent = `Next bundle version: ${getBundleVersion(state.nextBundle)}`;
  elements.bundleCount.textContent = `Downloaded bundle count: ${state.bundles.length}`;
  elements.lastDownload.textContent = `Last completed download: ${state.lastDownload}`;
  elements.latestVersionState.textContent = `Latest available version: ${state.lastLatest?.version ?? 'none'}`;
  elements.lastGetLatestCheckState.textContent = `Last getLatest check: ${state.lastGetLatestCheck}`;
  elements.failedUpdateState.textContent = `Failed update: ${getBundleVersion(state.failedUpdate?.bundle ?? state.failedUpdate)}`;
  elements.getChannelState.textContent = `Current channel: ${state.getChannelResult?.channel ?? 'none'}`;
  elements.lastListChannelsCheckState.textContent = `Last listChannels check: ${state.lastListChannelsCheck}`;
  elements.lastSetChannelBetaCheckState.textContent = `Last setChannel beta check: ${state.lastSetChannelBetaCheck}`;
  elements.getChannelReadState.textContent = `Last getChannel check: ${state.getChannelReadMarker}`;
  elements.lastPrivateChannelCheckState.textContent = `Last private channel check: ${state.lastPrivateChannelCheck}`;
  elements.lastUnsetChannelCheckState.textContent = `Last unsetChannel check: ${state.lastUnsetChannelCheck}`;
  elements.listChannelsState.textContent = `Available channels: ${formatAvailableChannels(state.listChannelsResult)}`;
  elements.shakeMenuState.textContent = `Shake menu enabled: ${state.shakeMenuEnabled}`;
  elements.shakeChannelSelectorState.textContent = `Shake channel selector enabled: ${state.shakeChannelSelectorEnabled}`;
  elements.appIdState.textContent = `App ID: ${lastUpdatePayload.app_id ?? lastChannelPayload.app_id ?? 'not-yet-observed'}`;
  elements.reloadMarker.textContent =
    state.reloadMarkerAction === 'none'
      ? 'Reload marker: none'
      : `Reload marker: ${state.reloadMarkerAction}:${getBundleVersion(state.currentBundle)}`;
  elements.serverActiveRelease.textContent = `Server active release: ${state.serverDebug?.activeRelease ?? 'none'}`;
  elements.serverLastVersion.textContent = `Server saw version_name: ${lastUpdatePayload.version_name ?? 'none'}`;
  elements.serverLastAppId.textContent = `Server saw app_id: ${lastUpdatePayload.app_id ?? lastChannelPayload.app_id ?? 'none'}`;
  elements.serverLastCustomId.textContent = `Server saw custom_id: ${lastUpdatePayload.custom_id ?? lastChannelPayload.custom_id ?? 'none'}`;
  elements.serverLastChannel.textContent = `Server saw channel request: ${lastChannelPayload.channel ?? 'none'}`;
  elements.serverLastDefaultChannel.textContent = `Server saw defaultChannel: ${lastUpdatePayload.defaultChannel ?? lastChannelPayload.defaultChannel ?? 'none'}`;
  elements.serverUpdateUrl.textContent = `Server update URL: ${serverUpdateUrl}`;
  elements.serverChannelUrl.textContent = `Server channel URL: ${serverChannelUrl}`;
  elements.serverStatsUrl.textContent = `Server stats URL: ${serverStatsUrl}`;
  elements.serverStatsActions.textContent = `Server stats actions: ${serverStatsActions.length ? serverStatsActions.join(', ') : 'none'}`;
  elements.appReadyEvent.textContent = `appReady event: ${state.eventMarkers.appReady}`;
  elements.setEvent.textContent = `set event: ${state.eventMarkers.set}`;
  elements.setNextEvent.textContent = `setNext event: ${state.eventMarkers.setNext}`;
  elements.updateAvailableEvent.textContent = `updateAvailable event: ${state.eventMarkers.updateAvailable}`;
  elements.updateFailedEvent.textContent = `updateFailed event: ${state.eventMarkers.updateFailed}`;
  elements.channelPrivateEvent.textContent = `channelPrivate event: ${state.eventMarkers.channelPrivate}`;
  elements.downloadEvent.textContent = `download event: ${state.eventMarkers.download}`;
  elements.downloadCompleteEvent.textContent = `downloadComplete event: ${state.eventMarkers.downloadComplete}`;
  elements.downloadFailedEvent.textContent = `downloadFailed event: ${state.eventMarkers.downloadFailed}`;
  elements.noNeedUpdateEvent.textContent = `noNeedUpdate event: ${state.eventMarkers.noNeedUpdate}`;
  elements.breakingEvent.textContent = `breakingAvailable event: ${state.eventMarkers.breakingAvailable}`;
  elements.flexibleUpdateEvent.textContent = `flexible update event: ${state.eventMarkers.flexibleUpdate}`;

  const notifyReady = String(state.notifyStatus ?? '').toLowerCase();
  const notifyChipClass =
    notifyReady.includes('yes') || notifyReady.includes('ready') || notifyReady.includes('ok')
      ? 'status-chip status-chip-ok'
      : notifyReady.includes('fail') || notifyReady.includes('error')
        ? 'status-chip status-chip-warn'
        : 'status-chip status-chip-pending';
  elements.demoNotifyChip.className = notifyChipClass;
  elements.demoNotifyChip.textContent = `App ready: ${state.notifyStatus}`;
  elements.demoChannelChip.textContent = `Channel: ${state.getChannelResult?.channel ?? 'none'}`;
  elements.demoBundleChip.textContent = `Active bundle: ${getBundleVersion(state.currentBundle)}`;
  elements.demoLatestChip.textContent = `Server latest: ${state.lastLatest?.version ?? 'none'}`;
  elements.demoNextBundle.textContent = `Queued next bundle: ${getBundleVersion(state.nextBundle)}`;
  elements.demoLastDownload.textContent = `Last download: ${state.lastDownload}`;
  renderDemoActionButtons();

  // Web session comes first: Maestro's copyTextFrom keeps only the first 512 characters of an iOS element,
  // and the full summary is longer than that.
  elements.e2eSummary.textContent =
    `Web session: ${webSessionId} | ` +
    `Smoke sequence: ${smokeSequenceStatus} | ` +
    `Action marker: ${state.lastActionMarker} | ` +
    `M:${state.lastActionMarker} | ` +
    `Harness: ${state.harnessReady ? 'ready' : 'pending'}${runtimeUrlsLabel} | ` +
    `Build label: ${buildLabel} | ` +
    `Scenario: ${scenarioId} | ` +
    `Direct update mode: ${directUpdateMode} | ` +
    `Auto update enabled: ${state.autoUpdateEnabled} | ` +
    `Auto update available: ${state.autoUpdateAvailable} | ` +
    `Notify app ready: ${state.notifyStatus} | ` +
    `Current bundle source: ${getBundleSource(state.currentBundle)} | ` +
    `Current bundle version: ${getBundleVersion(state.currentBundle)} | ` +
    `Next bundle version: ${getBundleVersion(state.nextBundle)} | ` +
    `Last completed download: ${state.lastDownload} | ` +
    `Download event: ${state.eventMarkers.download} | ` +
    `Download complete event: ${state.eventMarkers.downloadComplete} | ` +
    `Update available event: ${state.eventMarkers.updateAvailable} | ` +
    `Set next event: ${state.eventMarkers.setNext} | ` +
    `No need update event: ${state.eventMarkers.noNeedUpdate} | ` +
    `Update failed event: ${state.eventMarkers.updateFailed} | ` +
    `Failed update: ${getBundleVersion(state.failedUpdate?.bundle ?? state.failedUpdate)} | ` +
    `Last error: ${state.lastError ?? 'none'}`;
  elements.debugOutput.textContent = JSON.stringify(
    {
      ...harnessSnapshot,
      bundles: state.bundles,
      currentBundle: state.currentBundle,
      failedUpdate: state.failedUpdate,
      getChannelResult: state.getChannelResult,
      lastError: state.lastError,
      lastLatest: state.lastLatest,
      nextBundle: state.nextBundle,
      probe: window.__capgoProbe ?? null,
      recentEvents: state.events,
      serverDebug: state.serverDebug,
      skipNotifyAppReady,
    },
    null,
    2,
  );
  window.localStorage.setItem(lastErrorStorageKey, state.lastError ?? 'none');
  window.localStorage.setItem(lastPhaseStorageKey, state.lastPhase);

  logHarnessState(harnessSnapshot);
  syncContentOffsetForBanner();
}

function resetScrollPosition() {
  const scrollToTop = () => {
    window.scrollTo({
      top: 0,
      left: 0,
      behavior: 'auto',
    });
  };

  scrollToTop();
  window.requestAnimationFrame(scrollToTop);
  window.setTimeout(scrollToTop, 100);
  window.setTimeout(scrollToTop, 500);
}

async function waitForCondition(
  check,
  timeoutMs = 45000,
  intervalMs = isMaestroE2E ? 150 : 500,
) {
  const deadline = Date.now() + timeoutMs;

  while (Date.now() < deadline) {
    const result = await check();

    if (result) {
      return result;
    }

    await new Promise((resolve) => window.setTimeout(resolve, intervalMs));
  }

  throw new Error(`Condition timed out after ${timeoutMs}ms`);
}

async function withTimeout(label, operation, timeoutMs = 30000) {
  let timeoutId = null;

  try {
    return await Promise.race([
      operation(),
      new Promise((_, reject) => {
        timeoutId = window.setTimeout(() => {
          reject(new Error(`${label} timed out after ${timeoutMs}ms`));
        }, timeoutMs);
      }),
    ]);
  } finally {
    if (timeoutId !== null) {
      window.clearTimeout(timeoutId);
    }
  }
}

async function waitForBundleVersion(version, timeoutMs = 45000) {
  return waitForCondition(async () => {
    const result = await plugin.list();
    const bundle = (result?.bundles ?? []).find(
      (candidate) =>
        getBundleVersion(candidate) === version && getBundleStatus(candidate) !== 'downloading',
    );

    if (!bundle) {
      return null;
    }

    state.bundles = result?.bundles ?? [];
    state.lastDownloadedBundleId = bundle.id ?? null;
    state.lastDownloadedBundleVersion = getBundleVersion(bundle);
    renderState();
    return bundle;
  }, timeoutMs);
}

async function waitForEventMarker(markerKey, expectedFragment, timeoutMs = 8000) {
  return waitForCondition(
    async () => {
      const value = state.eventMarkers[markerKey];
      return value && value.includes(expectedFragment) ? value : null;
    },
    timeoutMs,
    250,
  );
}

async function getBundleByVersion(version) {
  if (!version || version === 'none') {
    return null;
  }

  if (state.bundles.length) {
    const existingMatch = state.bundles.find((bundle) => getBundleVersion(bundle) === version);
    if (existingMatch && getBundleStatus(existingMatch) !== 'downloading') {
      return existingMatch;
    }
  }

  return waitForBundleVersion(version);
}

async function getLastDownloadedBundleOrThrow() {
  const version = state.lastDownloadedBundleVersion;
  const bundle = await getBundleByVersion(version);

  if (!bundle) {
    throw new Error('No downloaded bundle is available.');
  }

  return bundle;
}

async function runBootProbe() {
  const channels = expectListChannelsResult(await plugin.listChannels());
  const latest = expectGetLatestResult(await plugin.getLatest());
  state.listChannelsResult = channels;
  state.lastListChannelsCheck = formatAvailableChannels(channels);
  state.lastLatest = latest;
  state.lastGetLatestCheck = latest.version ?? 'none';
  state.bootProbe = 'success';
}

async function getLatestInactiveBundleOrThrow() {
  const candidate = getLatestInactiveBundle(state.bundles);

  if (candidate) {
    return candidate;
  }

  await refreshState();
  const latestInactive = getLatestInactiveBundle(state.bundles);

  if (!latestInactive) {
    throw new Error('No inactive bundle is available.');
  }

  return latestInactive;
}

async function getBundleForSetBundleErrorTest() {
  if (!allowManualBundleError) {
    const pickDownloadedBundle = () =>
      [...(state.bundles ?? [])]
        .filter((bundle) => bundle?.id && bundle.id !== 'builtin')
        .sort(sortBundlesByDownloadDate)[0] ?? null;

    let bundle = pickDownloadedBundle();
    if (!bundle) {
      await refreshState();
      bundle = pickDownloadedBundle();
    }

    if (!bundle?.id) {
      throw new Error('No downloaded bundle is available for setBundleError guard test.');
    }

    return bundle;
  }

  return getLatestInactiveBundleOrThrow();
}

function formatResult(result) {
  if (result === undefined) {
    return 'Action completed.';
  }

  if (typeof result === 'string') {
    return result;
  }

  try {
    return JSON.stringify(result, null, 2);
  } catch (error) {
    console.warn('Unable to serialize plugin result for display', error);
    return String(result);
  }
}

function markPendingReloadAction(actionId) {
  window.localStorage.setItem(pendingReloadActionStorageKey, actionId);
}

function markPendingBootAction(actionId) {
  window.localStorage.setItem(pendingBootActionStorageKey, actionId);
}

async function performNotifyAppReady() {
  try {
    const result = await plugin.notifyAppReady();
    state.notifyStatus = result?.bundle
      ? `ok (${getBundleVersion(result.bundle)})`
      : (result?.message ?? 'ok');
    addEvent('notifyAppReady()', result ?? { status: 'ok' });
    state.lastError = null;
    return result;
  } catch (error) {
    state.notifyStatus = `error: ${error?.message ?? error}`;
    state.lastError = error?.message ?? String(error);
    addEvent('notifyAppReady() failed', { message: state.lastError });
    throw error;
  }
}

function normalizeError(error) {
  return {
    code: error?.code ?? error?.error ?? null,
    businessCode: error?.data?.error ?? null,
    message: error?.message ?? String(error),
  };
}

function errorMatches(error, fragments) {
  const normalized = normalizeError(error);
  const haystack =
    `${normalized.code ?? ''} ${normalized.businessCode ?? ''} ${normalized.message}`.toLowerCase();
  return fragments.some((fragment) => haystack.includes(fragment.toLowerCase()));
}

async function expectConfiguredRejection(label, operation, fragments) {
  try {
    await operation();
  } catch (error) {
    invariant(
      errorMatches(error, fragments),
      `${label} rejected unexpectedly: ${normalizeError(error).message}`,
    );
    return {
      outcome: 'expected-rejection',
      ...normalizeError(error),
    };
  }

  throw new Error(`${label} unexpectedly resolved`);
}

function invariant(condition, message) {
  if (!condition) {
    throw new Error(message);
  }
}

function expectBoolean(value, message) {
  invariant(typeof value === 'boolean', message);
}

function expectNumber(value, message) {
  invariant(typeof value === 'number' && !Number.isNaN(value), message);
}

function expectString(value, message) {
  invariant(typeof value === 'string' && value.trim().length > 0, message);
}

function expectBundle(bundle, label) {
  invariant(bundle && typeof bundle === 'object', `${label} did not return a bundle`);
  expectString(bundle.id ?? '', `${label} did not return a bundle id`);
  expectString(getBundleVersion(bundle), `${label} did not return a bundle version`);
  return bundle;
}

function expectCurrentBundleResult(result) {
  expectBundle(result?.bundle, 'current()');
  expectString(String(result?.native ?? ''), 'current() did not return the native version');
  return result;
}

function expectBundleListResult(result) {
  invariant(Array.isArray(result?.bundles), 'list() did not return a bundles array');
  return result;
}

function expectStringFieldResult(result, fieldName, label) {
  expectString(result?.[fieldName] ?? '', `${label} did not return ${fieldName}`);
  return result;
}

function expectBooleanFieldResult(result, fieldName, label) {
  expectBoolean(result?.[fieldName], `${label} did not return ${fieldName}`);
  return result;
}

function expectOptionalBundleResult(result, label) {
  if (result == null) {
    return result;
  }

  if (result?.bundle) {
    expectBundle(result.bundle, label);
    return result;
  }

  expectBundle(result, label);
  return result;
}

function expectListChannelsResult(result) {
  invariant(Array.isArray(result?.channels), 'listChannels() did not return a channels array');
  invariant(
    result.channels.some((channel) => channel?.name === 'beta'),
    'listChannels() did not include the beta channel',
  );
  return result;
}

function expectChannel(channelResult, expectedChannel, label) {
  invariant(
    channelResult && typeof channelResult === 'object',
    `${label} did not return a channel result`,
  );
  invariant(
    (channelResult.channel ?? '') === expectedChannel,
    `${label} expected channel ${expectedChannel || 'none'}, received ${channelResult.channel || 'none'}`,
  );
  return channelResult;
}

function expectEnabledResult(result, label) {
  expectBoolean(result?.enabled, `${label} did not return enabled`);
  invariant(result.enabled === true, `${label} expected enabled=true`);
  return result;
}

function expectGetLatestResult(result) {
  expectString(result?.version ?? '', 'getLatest() did not return version');
  invariant(
    Array.isArray(result?.manifest) ||
      (typeof result?.url === 'string' && result.url.trim().length > 0),
    'getLatest() did not return a download target',
  );
  return result;
}

function expectResolvedContract(contractResult, methodName) {
  invariant(
    contractResult.outcome === 'resolved',
    `${methodName} unexpectedly rejected: ${contractResult.code ?? contractResult.message ?? 'unknown error'}`,
  );
  return contractResult.result;
}

function expectNotSupportedContract(contractResult, methodName) {
  invariant(contractResult.outcome === 'rejected', `${methodName} unexpectedly resolved`);
  const errorText = `${contractResult.code ?? ''} ${contractResult.message ?? ''}`.toLowerCase();
  invariant(
    errorText.includes('not_supported') || errorText.includes('not supported'),
    `${methodName} did not reject with NOT_SUPPORTED`,
  );
}

function validateGetAppUpdateInfoContract(contractResult) {
  if (contractResult.outcome === 'rejected' && platform === 'android') {
    invariant(
      errorMatches(contractResult, [
        'install error',
        'play store',
        'store information is unavailable',
        'app update info',
        'not allowed',
        'not available',
      ]),
      `getAppUpdateInfo() rejected unexpectedly: ${contractResult.message ?? 'unknown error'}`,
    );
    return contractResult;
  }

  if (contractResult.outcome === 'rejected' && platform === 'ios') {
    invariant(
      errorMatches(contractResult, [
        'app store lookup failed',
        'failed to parse app store response',
        'invalid response from app store',
        'no data received from app store',
        'timed out',
        'network',
        'offline',
      ]),
      `getAppUpdateInfo() rejected unexpectedly: ${contractResult.message ?? 'unknown error'}`,
    );
    return contractResult;
  }

  const result = expectResolvedContract(contractResult, 'getAppUpdateInfo()');
  expectString(
    result?.currentVersionName ?? '',
    'getAppUpdateInfo() did not return currentVersionName',
  );
  expectString(
    result?.currentVersionCode ?? '',
    'getAppUpdateInfo() did not return currentVersionCode',
  );
  expectNumber(result?.updateAvailability, 'getAppUpdateInfo() did not return updateAvailability');

  if (platform === 'ios') {
    if (result.immediateUpdateAllowed !== undefined) {
      expectBoolean(
        result.immediateUpdateAllowed,
        'getAppUpdateInfo() returned an invalid immediateUpdateAllowed',
      );
      invariant(
        result.immediateUpdateAllowed === false,
        'getAppUpdateInfo() reported iOS immediate updates as allowed',
      );
    }

    if (result.flexibleUpdateAllowed !== undefined) {
      expectBoolean(
        result.flexibleUpdateAllowed,
        'getAppUpdateInfo() returned an invalid flexibleUpdateAllowed',
      );
      invariant(
        result.flexibleUpdateAllowed === false,
        'getAppUpdateInfo() reported iOS flexible updates as allowed',
      );
    }

    return contractResult;
  }

  expectBoolean(
    result?.immediateUpdateAllowed,
    'getAppUpdateInfo() did not return immediateUpdateAllowed',
  );
  expectBoolean(
    result?.flexibleUpdateAllowed,
    'getAppUpdateInfo() did not return flexibleUpdateAllowed',
  );

  return contractResult;
}

function validateOpenAppStoreContract(contractResult) {
  expectResolvedContract(contractResult, 'openAppStore()');
  return contractResult;
}

function validateImmediateUpdateContract(contractResult) {
  if (platform === 'ios') {
    expectNotSupportedContract(contractResult, 'performImmediateUpdate()');
    return contractResult;
  }

  const result = expectResolvedContract(contractResult, 'performImmediateUpdate()');
  expectNumber(result?.code, 'performImmediateUpdate() did not return a result code');
  return contractResult;
}

function validateFlexibleUpdateContract(contractResult) {
  if (platform === 'ios') {
    expectNotSupportedContract(contractResult, 'startFlexibleUpdate()');
    return contractResult;
  }

  const result = expectResolvedContract(contractResult, 'startFlexibleUpdate()');
  expectNumber(result?.code, 'startFlexibleUpdate() did not return a result code');
  return contractResult;
}

function validateCompleteFlexibleUpdateContract(contractResult) {
  if (platform === 'ios') {
    expectNotSupportedContract(contractResult, 'completeFlexibleUpdate()');
    return contractResult;
  }

  if (contractResult.outcome === 'resolved') {
    return contractResult;
  }

  expectString(
    contractResult.message ?? '',
    'completeFlexibleUpdate() rejected without an error message',
  );
  return contractResult;
}

async function invokeContractMethod(methodName, runner, validator, timeoutMs = 45000) {
  try {
    const contractResult = {
      method: methodName,
      outcome: 'resolved',
      result: await withTimeout(`${methodName}()`, () => runner(), timeoutMs),
    };
    validator?.(contractResult);
    return contractResult;
  } catch (error) {
    const contractResult = {
      method: methodName,
      outcome: 'rejected',
      ...normalizeError(error),
    };
    validator?.(contractResult);
    return contractResult;
  }
}

async function fetchJson(url, options = {}) {
  const method = options.method ?? 'GET';

  try {
    const response = await withTimeout(`${method} ${url}`, () => fetch(url, options), 15000);

    if (!response.ok) {
      throw new Error(`${method} ${url} returned HTTP ${response.status}`);
    }

    return response.json();
  } catch (error) {
    const message = `${method} ${url} failed: ${error?.message ?? String(error)}`;
    console.error('[Harness] fetchJson failed', message, error);
    throw new Error(message);
  }
}

async function callServerControl(name, path, marker) {
  const endpoint = createServerEndpoint(path);

  if (!endpoint) {
    throw new Error('Server control endpoint is not available.');
  }

  try {
    console.log(`[Harness] ${name}`, endpoint);
    await fetchJson(endpoint);
    publishHarnessMarker(marker, 'success');
    void refreshServerState()
      .then(() => {
        renderState();
      })
      .catch((refreshError) => {
        console.error(`[Harness] ${name} refresh failed`, refreshError);
      });
    return state.serverDebug;
  } catch (error) {
    const message = error?.message ?? String(error);
    addEvent(`${name}() failed`, { endpoint, message });
    throw error;
  }
}

function resetServerRelease() {
  return callServerControl('resetServerRelease', '/api/control/reset', 'reset');
}

async function purgeDownloadedBundlesAfterServerReset() {
  if (!scenarioId.includes('manifest')) {
    return;
  }

  await refreshState();

  const activeBundleId = state.currentBundle?.id;
  const nextBundleId = state.nextBundle?.id;
  const hasActiveDownloadedBundle = activeBundleId && activeBundleId !== 'builtin';
  const hasQueuedBundle = Boolean(nextBundleId);

  if (hasActiveDownloadedBundle || hasQueuedBundle) {
    try {
      await plugin.reset();
    } catch (error) {
      throw new Error(
        `purgeDownloadedBundlesAfterServerReset: reset to builtin before purge failed: ${error?.message ?? String(error)}`,
      );
    }
    await refreshState();
  }

  let purgePasses = 0;
  while (purgePasses < 20) {
    purgePasses += 1;
    await refreshState();
    const inactive = getLatestInactiveBundle(state.bundles ?? []);
    if (!inactive?.id) {
      break;
    }
    try {
      await plugin.delete({ id: inactive.id });
    } catch (error) {
      throw new Error(
        `purgeDownloadedBundlesAfterServerReset: delete ${inactive.id} failed: ${error?.message ?? String(error)}`,
      );
    }
  }

  const listResult = await plugin.list();
  const remaining = (listResult?.bundles ?? []).filter(
    (bundle) => bundle?.id && bundle.id !== 'builtin',
  );
  if (remaining.length > 0) {
    const blockedIds = remaining.map((bundle) => bundle.id).join(', ');
    throw new Error(
      `purgeDownloadedBundlesAfterServerReset: ${remaining.length} bundle(s) still on disk (${blockedIds}). Reset to builtin or clear next before server reset.`,
    );
  }

  state.lastDownloadedBundleId = null;
  state.lastDownloadedBundleVersion = null;
  void refreshState().catch((refreshError) => {
    console.error('[Harness] purgeDownloadedBundlesAfterServerReset refresh failed', refreshError);
  });
}

function advanceServerRelease() {
  return callServerControl('advanceServerRelease', '/api/control/advance', 'advance');
}

async function verifyPersistedRuntimeConfig(options = {}) {
  const includePluginAppId = options.includePluginAppId !== false;
  const shouldProbeLatest = options.probeLatest !== false;
  const skipStatsUrlRaceCheck = options.skipStatsUrlRaceCheck === true;
  const latest = shouldProbeLatest ? expectGetLatestResult(await plugin.getLatest()) : null;
  const channels = expectListChannelsResult(await plugin.listChannels());
  const appIdResult = includePluginAppId
    ? expectStringFieldResult(await plugin.getAppId(), 'appId', 'verify persisted getAppId()')
    : null;

  state.listChannelsResult = channels;
  if (latest) {
    state.lastLatest = latest;
  }
  await refreshServerState();
  renderState();

  if (platform === 'android' && !state.serverDebug?.debug) {
    return {
      appId: appIdResult?.appId ?? defaultSmokeAppId,
      channels: channels.channels,
      customId: persistCustomId ? runtimeSmokeCustomId : 'none',
      note: 'server debug unavailable in Android WebView',
      version: latest?.version ?? 'not-probed',
    };
  }

  const serverDebug = state.serverDebug?.debug ?? {};
  const lastUpdateRequest = serverDebug.lastUpdateRequest ?? {};
  const lastChannelRequest = serverDebug.lastChannelRequest ?? {};
  const lastStatsRequest = serverDebug.lastStatsRequest ?? {};
  const observedUpdateUrl = formatObservedRequestUrl(lastUpdateRequest.url);
  const observedChannelUrl = formatObservedRequestUrl(lastChannelRequest.url, [
    'scenario',
    'source',
  ]);
  const observedStatsUrl = formatObservedRequestUrl(lastStatsRequest.url);
  const shouldVerifyUpdateUrl = shouldProbeLatest || Boolean(lastUpdateRequest.url);
  const expectedUsesRuntimeUrls = allowModifyUrl && persistModifyUrl;
  const shouldVerifyStatsUrl =
    Boolean(lastStatsRequest.url) && (!skipStatsUrlRaceCheck || !expectedUsesRuntimeUrls);
  const expectedUpdateUrl = formatObservedRequestUrl(
    expectedUsesRuntimeUrls ? getRuntimeUpdateUrl() : getDefaultUpdateUrl(),
  );
  const expectedChannelUrl = formatObservedRequestUrl(
    expectedUsesRuntimeUrls ? getRuntimeChannelUrl() : getDefaultChannelUrl(),
    ['scenario', 'source'],
  );
  const expectedStatsUrl = formatObservedRequestUrl(
    expectedUsesRuntimeUrls ? getRuntimeStatsUrl() : getDefaultStatsUrl(),
  );
  const observedAppId =
    lastUpdateRequest.payload?.app_id || lastChannelRequest.payload?.app_id || 'none';
  const expectedCustomId = persistCustomId ? runtimeSmokeCustomId : 'none';
  const observedUpdateCustomId = lastUpdateRequest.payload?.custom_id || 'none';
  const observedChannelCustomId = lastChannelRequest.payload?.custom_id || 'none';

  if (shouldVerifyUpdateUrl) {
    invariant(
      observedUpdateUrl === expectedUpdateUrl,
      `verify persisted config expected update URL ${expectedUpdateUrl}, received ${observedUpdateUrl}`,
    );
  }
  invariant(
    observedChannelUrl === expectedChannelUrl,
    `verify persisted config expected channel URL ${expectedChannelUrl}, received ${observedChannelUrl}`,
  );
  if (shouldVerifyStatsUrl) {
    invariant(
      observedStatsUrl === expectedStatsUrl,
      `verify persisted config expected stats URL ${expectedStatsUrl}, received ${observedStatsUrl}`,
    );
  }
  invariant(
    observedAppId === defaultSmokeAppId,
    `verify persisted config expected server app_id ${defaultSmokeAppId}, received ${observedAppId}`,
  );
  invariant(
    observedAppId !== runtimeSmokeAppId,
    `verify persisted config should not keep the runtime app_id ${runtimeSmokeAppId} after relaunch`,
  );
  if (shouldVerifyUpdateUrl) {
    invariant(
      observedUpdateCustomId === expectedCustomId,
      `verify persisted config expected update custom_id ${expectedCustomId}, received ${observedUpdateCustomId}`,
    );
  }
  invariant(
    observedChannelCustomId === expectedCustomId,
    `verify persisted config expected channel custom_id ${expectedCustomId}, received ${observedChannelCustomId}`,
  );

  if (appIdResult) {
    invariant(
      appIdResult.appId === defaultSmokeAppId,
      `verify persisted getAppId() expected ${defaultSmokeAppId}, received ${appIdResult.appId}`,
    );
    invariant(
      appIdResult.appId === observedAppId,
      `verify persisted config expected server app_id ${appIdResult.appId}, received ${observedAppId}`,
    );
    invariant(
      appIdResult.appId !== runtimeSmokeAppId,
      `verify persisted getAppId() should not keep the runtime app ID ${runtimeSmokeAppId} after relaunch`,
    );
  }

  return {
    appId: appIdResult?.appId ?? observedAppId,
    channels: channels.channels,
    customId: expectedCustomId,
    channelUrl: observedChannelUrl,
    statsUrl: observedStatsUrl,
    updateUrl: observedUpdateUrl,
    version: latest?.version ?? state.serverDebug?.activeRelease ?? 'not-probed',
  };
}

async function runGetLatestCheck() {
  const latest = expectGetLatestResult(await plugin.getLatest());
  state.lastLatest = latest;
  state.lastGetLatestCheck = latest.version ?? 'none';
  return latest;
}

const actions = [
  {
    id: 'notify-app-ready',
    label: 'Notify app ready',
    buttonLabel: 'Run notifyAppReady',
    description: 'Confirm that the current bundle booted successfully.',
    includeInSmokeSequence: true,
    run: async () => {
      const result = await performNotifyAppReady();
      expectBundle(result?.bundle, 'notifyAppReady()');
      return result;
    },
  },
  {
    id: 'current-bundle',
    label: 'Get current bundle',
    buttonLabel: 'Run current()',
    description: 'Read the active bundle and builtin native version.',
    includeInSmokeSequence: true,
    run: async () => expectCurrentBundleResult(await plugin.current()),
  },
  {
    id: 'list-bundles',
    label: 'List downloaded bundles',
    buttonLabel: 'Run list()',
    description: 'Inspect bundles currently stored on the device.',
    includeInSmokeSequence: true,
    run: async () => expectBundleListResult(await plugin.list()),
  },
  {
    id: 'get-plugin-version',
    label: 'Get plugin version',
    buttonLabel: 'Run getPluginVersion()',
    description: 'Return the installed native plugin version.',
    includeInSmokeSequence: true,
    run: async () =>
      expectStringFieldResult(await plugin.getPluginVersion(), 'version', 'getPluginVersion()'),
  },
  {
    id: 'get-builtin-version',
    label: 'Get builtin version',
    buttonLabel: 'Run getBuiltinVersion()',
    description: 'Return the builtin bundle version shipped with the native app.',
    includeInSmokeSequence: true,
    run: async () =>
      expectStringFieldResult(await plugin.getBuiltinVersion(), 'version', 'getBuiltinVersion()'),
  },
  {
    id: 'get-device-id',
    label: 'Get device ID',
    buttonLabel: 'Run getDeviceId()',
    description: 'Return the secure device identifier used by the updater.',
    includeInSmokeSequence: true,
    run: async () =>
      expectStringFieldResult(await plugin.getDeviceId(), 'deviceId', 'getDeviceId()'),
  },
  {
    id: 'is-auto-update-enabled',
    label: 'Check auto update mode',
    buttonLabel: 'Run isAutoUpdateEnabled()',
    description: 'Read whether the native plugin is in automatic update mode.',
    includeInSmokeSequence: true,
    run: async () =>
      expectBooleanFieldResult(
        await plugin.isAutoUpdateEnabled(),
        'enabled',
        'isAutoUpdateEnabled()',
      ),
  },
  {
    id: 'is-auto-update-available',
    label: 'Check auto update availability',
    buttonLabel: 'Run isAutoUpdateAvailable()',
    description: 'Read whether the current configuration still supports auto update.',
    includeInSmokeSequence: true,
    run: async () =>
      expectBooleanFieldResult(
        await plugin.isAutoUpdateAvailable(),
        'available',
        'isAutoUpdateAvailable()',
      ),
  },
  {
    id: 'get-app-id',
    label: 'Get app ID',
    buttonLabel: 'Run getAppId()',
    description: 'Read the current updater app ID.',
    includeInSmokeSequence: true,
    run: async () => expectStringFieldResult(await plugin.getAppId(), 'appId', 'getAppId()'),
  },
  {
    id: 'set-app-id',
    label: 'Set app ID',
    buttonLabel: 'Apply app ID',
    quickButtonLabel: 'Quick apply app ID',
    description: 'Change the updater app ID at runtime.',
    includeInSmokeSequence: true,
    successMarker: (result) =>
      result?.outcome === 'expected-rejection'
        ? 'Action marker: set-app-id:expected-rejection'
        : 'Action marker: set-app-id:success',
    inputs: [
      {
        label: 'App ID',
        name: 'appId',
        type: 'text',
        value: runtimeSmokeAppId,
      },
    ],
    run: async (values) => {
      const nextAppId = values.appId ?? runtimeSmokeAppId;

      if (!allowModifyAppId) {
        return expectConfiguredRejection(
          'setAppId()',
          () => plugin.setAppId({ appId: nextAppId }),
          ['allowmodifyappid', 'not allowed'],
        );
      }

      await plugin.setAppId({ appId: nextAppId });
      const result = await plugin.getAppId();
      expectStringFieldResult(result, 'appId', 'setAppId()');
      invariant(
        result.appId === nextAppId,
        `setAppId() expected ${nextAppId}, received ${result.appId}`,
      );
      return result;
    },
  },
  {
    id: 'set-custom-id',
    label: 'Set custom ID',
    buttonLabel: 'Apply custom ID',
    quickButtonLabel: 'Quick set custom ID',
    description: 'Persist a custom identifier that the fake server can observe.',
    includeInSmokeSequence: true,
    inputs: [
      {
        label: 'Custom ID',
        name: 'customId',
        type: 'text',
        value: runtimeSmokeCustomId,
      },
    ],
    run: async (values) => {
      const nextCustomId = values.customId ?? runtimeSmokeCustomId;

      await plugin.setCustomId({ customId: nextCustomId });
      return {
        customId: nextCustomId,
        message: 'customId stored',
      };
    },
  },
  {
    id: 'set-runtime-urls',
    label: 'Apply runtime URLs',
    buttonLabel: 'Apply runtime URLs',
    quickButtonLabel: 'Quick apply runtime URLs',
    description: 'Point update, stats, and channel methods at the fake OTA server.',
    showWhen: () => serverUrl.startsWith('http'),
    run: async () => {
      if (!allowModifyUrl) {
        return expectConfiguredRejection(
          'runtime URL update',
          () => plugin.setUpdateUrl({ url: getRuntimeUpdateUrl() }),
          ['allowmodifyurl', 'not allowed'],
        );
      }

      const updateUrl = getRuntimeUpdateUrl();
      const statsUrl = getRuntimeStatsUrl();
      const channelUrl = getRuntimeChannelUrl();

      await plugin.setUpdateUrl({ url: updateUrl });
      await plugin.setStatsUrl({ url: statsUrl });
      await plugin.setChannelUrl({ url: channelUrl });

      return {
        channelUrl,
        statsUrl,
        updateUrl,
      };
    },
  },
  {
    id: 'set-update-url',
    label: 'Set update URL',
    buttonLabel: 'Apply update URL',
    description: 'Point the example app at a custom update endpoint.',
    includeInSmokeSequence: true,
    successMarker: (result) =>
      result?.outcome === 'expected-rejection'
        ? 'Action marker: set-update-url:expected-rejection'
        : 'Action marker: set-update-url:success',
    inputs: [
      {
        label: 'Update URL',
        name: 'updateUrl',
        type: 'text',
        value: getRuntimeUpdateUrl(),
      },
    ],
    run: async (values) => {
      if (!allowModifyUrl) {
        return expectConfiguredRejection(
          'setUpdateUrl()',
          () => plugin.setUpdateUrl({ url: values.updateUrl }),
          ['allowmodifyurl', 'not allowed'],
        );
      }

      await plugin.setUpdateUrl({ url: values.updateUrl });
      return {
        message: 'Update URL set.',
        url: values.updateUrl,
      };
    },
  },
  {
    id: 'set-stats-url',
    label: 'Set stats URL',
    buttonLabel: 'Apply stats URL',
    description: 'Point updater statistics at the fake server.',
    includeInSmokeSequence: true,
    successMarker: (result) =>
      result?.outcome === 'expected-rejection'
        ? 'Action marker: set-stats-url:expected-rejection'
        : 'Action marker: set-stats-url:success',
    inputs: [
      {
        label: 'Stats URL',
        name: 'statsUrl',
        type: 'text',
        value: getRuntimeStatsUrl(),
      },
    ],
    run: async (values) => {
      if (!allowModifyUrl) {
        return expectConfiguredRejection(
          'setStatsUrl()',
          () => plugin.setStatsUrl({ url: values.statsUrl }),
          ['allowmodifyurl', 'not allowed'],
        );
      }

      await plugin.setStatsUrl({ url: values.statsUrl });
      return {
        message: 'Stats URL set.',
        url: values.statsUrl,
      };
    },
  },
  {
    id: 'set-channel-url',
    label: 'Set channel URL',
    buttonLabel: 'Apply channel URL',
    description: 'Point channel operations at the fake server.',
    includeInSmokeSequence: true,
    successMarker: (result) =>
      result?.outcome === 'expected-rejection'
        ? 'Action marker: set-channel-url:expected-rejection'
        : 'Action marker: set-channel-url:success',
    inputs: [
      {
        label: 'Channel URL',
        name: 'channelUrl',
        type: 'text',
        value: getRuntimeChannelUrl(),
      },
    ],
    run: async (values) => {
      if (!allowModifyUrl) {
        return expectConfiguredRejection(
          'setChannelUrl()',
          () => plugin.setChannelUrl({ url: values.channelUrl }),
          ['allowmodifyurl', 'not allowed'],
        );
      }

      await plugin.setChannelUrl({ url: values.channelUrl });
      return {
        message: 'Channel URL set.',
        url: values.channelUrl,
      };
    },
  },
  {
    id: 'list-channels',
    label: 'List channels',
    buttonLabel: 'Run listChannels()',
    description: 'Read the channels that the device is allowed to self-assign to.',
    includeInSmokeSequence: true,
    smokeTimeoutMs: 90000,
    showWhen: () => serverUrl.startsWith('http'),
    run: async () => {
      const result = expectListChannelsResult(await plugin.listChannels());
      state.listChannelsResult = result;
      state.lastListChannelsCheck = formatAvailableChannels(result);
      return result;
    },
  },
  {
    id: 'set-channel-beta',
    label: 'Set public channel',
    buttonLabel: 'Set channel beta',
    quickButtonLabel: 'Quick set beta channel',
    description: 'Persist a real channel override the server can observe.',
    includeInSmokeSequence: true,
    smokeTimeoutMs: 90000,
    showWhen: () => serverUrl.startsWith('http'),
    successMarker: (result) =>
      result?.outcome === 'expected-rejection'
        ? 'Action marker: set-channel-beta:expected-rejection'
        : 'Action marker: set-channel-beta:success',
    run: async () => {
      if (!allowSetDefaultChannel) {
        const result = await expectConfiguredRejection(
          'setChannel(beta)',
          () => plugin.setChannel({ channel: 'beta' }),
          ['disabled_by_config', 'configuration'],
        );
        state.lastSetChannelBetaCheck = 'expected-rejection';
        return result;
      }

      await plugin.setChannel({ channel: 'beta' });
      const result = expectChannel(await plugin.getChannel(), 'beta', 'setChannel(beta)');
      state.getChannelResult = result;
      state.lastSetChannelBetaCheck = 'success';
      return result;
    },
  },
  {
    id: 'get-channel',
    label: 'Get channel',
    buttonLabel: 'Run getChannel()',
    description: 'Read the currently active channel override.',
    includeInSmokeSequence: true,
    smokeTimeoutMs: 90000,
    showWhen: () => serverUrl.startsWith('http'),
    successMarker: (result) => `Action marker: get-channel:${result?.channel || 'none'}`,
    run: async () => {
      const result = expectChannel(
        await plugin.getChannel(),
        allowSetDefaultChannel ? 'beta' : '',
        'getChannel()',
      );
      state.getChannelResult = result;
      state.getChannelReadMarker = result?.channel || 'none';
      return result;
    },
  },
  {
    id: 'set-channel-private',
    label: 'Reject private channel',
    buttonLabel: 'Set channel private-alpha',
    description: 'Assert the private-channel event and rejection contract.',
    includeInSmokeSequence: true,
    smokeTimeoutMs: 90000,
    showWhen: () => serverUrl.startsWith('http'),
    successMarker: (result) =>
      result?.outcome === 'expected-rejection'
        ? 'Action marker: set-channel-private:expected-rejection'
        : 'Action marker: set-channel-private:success',
    run: async () => {
      state.eventMarkers.channelPrivate = 'none';
      renderState();

      if (!allowSetDefaultChannel) {
        const result = await expectConfiguredRejection(
          'setChannel(private-alpha)',
          () => plugin.setChannel({ channel: 'private-alpha' }),
          ['disabled_by_config', 'configuration'],
        );
        state.lastPrivateChannelCheck = 'expected-rejection';
        return result;
      }

      try {
        await plugin.setChannel({ channel: 'private-alpha' });
        throw new Error('setChannel(private-alpha) unexpectedly resolved');
      } catch (error) {
        await waitForEventMarker('channelPrivate', 'private-alpha');
        state.lastPrivateChannelCheck = 'expected-rejection';
        return {
          outcome: 'expected-rejection',
          ...normalizeError(error),
        };
      }
    },
  },
  {
    id: 'unset-channel',
    label: 'Unset channel',
    buttonLabel: 'Run unsetChannel()',
    quickButtonLabel: 'Quick unset channel',
    description: 'Clear the local channel override and fall back to default behaviour.',
    includeInSmokeSequence: true,
    smokeTimeoutMs: 90000,
    showWhen: () => serverUrl.startsWith('http'),
    successMarker: (result) =>
      result?.outcome === 'expected-rejection'
        ? 'Action marker: unset-channel:expected-rejection'
        : 'Action marker: unset-channel:success',
    run: async () => {
      if (!allowSetDefaultChannel) {
        const result = await expectConfiguredRejection(
          'unsetChannel()',
          () => plugin.unsetChannel(),
          ['disabled_by_config'],
        );
        state.lastUnsetChannelCheck = 'expected-rejection';
        return result;
      }

      await plugin.unsetChannel();
      const result = expectChannel(await plugin.getChannel(), '', 'unsetChannel()');
      state.getChannelResult = result;
      state.lastUnsetChannelCheck = 'success';
      return result;
    },
  },
  {
    id: 'get-next-bundle',
    label: 'Get next bundle',
    buttonLabel: 'Run getNextBundle()',
    quickButtonLabel: 'Quick read next bundle',
    description: 'Read the queued bundle that would be applied on the next reload.',
    includeInSmokeSequence: true,
    markerId: 'next',
    run: async () => expectOptionalBundleResult(await plugin.getNextBundle(), 'getNextBundle()'),
  },
  {
    id: 'get-failed-update',
    label: 'Get failed update',
    buttonLabel: 'Run getFailedUpdate()',
    quickButtonLabel: 'Quick read failed update',
    description: 'Read the last failed bundle if a rollback occurred.',
    includeInSmokeSequence: true,
    markerId: 'failed',
    run: async () => {
      const result = expectOptionalBundleResult(
        await plugin.getFailedUpdate(),
        'getFailedUpdate()',
      );
      state.failedUpdate = result;
      return result;
    },
  },
  {
    id: 'set-shake-menu',
    label: 'Enable shake menu',
    buttonLabel: 'Run setShakeMenu(true)',
    description: 'Toggle the debug shake menu at runtime.',
    includeInSmokeSequence: true,
    run: async () => {
      await plugin.setShakeMenu({ enabled: true });
      return expectEnabledResult(await plugin.isShakeMenuEnabled(), 'setShakeMenu(true)');
    },
  },
  {
    id: 'is-shake-menu-enabled',
    label: 'Check shake menu',
    buttonLabel: 'Run isShakeMenuEnabled()',
    description: 'Read the current shake menu state.',
    includeInSmokeSequence: true,
    run: async () => expectEnabledResult(await plugin.isShakeMenuEnabled(), 'isShakeMenuEnabled()'),
  },
  {
    id: 'set-shake-channel-selector',
    label: 'Enable shake channel selector',
    buttonLabel: 'Run setShakeChannelSelector(true)',
    description: 'Toggle the shake-driven channel selector at runtime.',
    includeInSmokeSequence: true,
    run: async () => {
      await plugin.setShakeChannelSelector({ enabled: true });
      return expectEnabledResult(
        await plugin.isShakeChannelSelectorEnabled(),
        'setShakeChannelSelector(true)',
      );
    },
  },
  {
    id: 'is-shake-channel-selector-enabled',
    label: 'Check shake channel selector',
    buttonLabel: 'Run isShakeChannelSelectorEnabled()',
    description: 'Read the current shake channel selector state.',
    includeInSmokeSequence: true,
    run: async () =>
      expectEnabledResult(
        await plugin.isShakeChannelSelectorEnabled(),
        'isShakeChannelSelectorEnabled()',
      ),
  },
  {
    id: 'remove-all-listeners',
    label: 'Reset listeners',
    buttonLabel: 'Run removeAllListeners()',
    description: 'Exercise the listener cleanup path, then re-attach the harness listeners.',
    includeInSmokeSequence: true,
    run: async () => {
      await plugin.removeAllListeners();
      listenersAttached = false;
      await attachListeners();
      return {
        message: 'Listeners removed and reattached.',
      };
    },
  },
  {
    id: 'get-app-update-info',
    label: 'Get store update info',
    buttonLabel: 'Run getAppUpdateInfo()',
    quickButtonLabel: 'Quick get store info',
    description: 'Read the App Store or Play Store update contract for the example app.',
    includeInSmokeSequence: true,
    run: async () =>
      invokeContractMethod(
        'getAppUpdateInfo',
        () => plugin.getAppUpdateInfo(),
        validateGetAppUpdateInfoContract,
      ),
  },
  {
    id: 'open-app-store',
    label: 'Open store page',
    buttonLabel: 'Run openAppStore()',
    quickButtonLabel: 'Quick open store page',
    description: 'Exercise the store-opening contract used as the fallback for native app updates.',
    skipRefresh: true,
    run: async () =>
      invokeContractMethod(
        'openAppStore',
        () =>
          platform === 'ios'
            ? plugin.openAppStore({ appId: runtimeStoreAppId })
            : plugin.openAppStore(),
        validateOpenAppStoreContract,
      ),
  },
  {
    id: 'perform-immediate-update',
    label: 'Try immediate update',
    buttonLabel: 'Run performImmediateUpdate()',
    quickButtonLabel: 'Quick immediate update',
    description: 'Exercise the platform contract for immediate store updates.',
    includeInSmokeSequence: true,
    run: async () =>
      invokeContractMethod(
        'performImmediateUpdate',
        () => plugin.performImmediateUpdate(),
        validateImmediateUpdateContract,
      ),
  },
  {
    id: 'start-flexible-update',
    label: 'Try flexible update',
    buttonLabel: 'Run startFlexibleUpdate()',
    quickButtonLabel: 'Quick flexible update',
    description: 'Exercise the platform contract for flexible store updates.',
    includeInSmokeSequence: true,
    run: async () =>
      invokeContractMethod(
        'startFlexibleUpdate',
        () => plugin.startFlexibleUpdate(),
        validateFlexibleUpdateContract,
      ),
  },
  {
    id: 'complete-flexible-update',
    label: 'Complete flexible update',
    buttonLabel: 'Run completeFlexibleUpdate()',
    quickButtonLabel: 'Quick complete update',
    description: 'Exercise the platform contract for completing a downloaded flexible update.',
    includeInSmokeSequence: true,
    run: async () =>
      invokeContractMethod(
        'completeFlexibleUpdate',
        () => plugin.completeFlexibleUpdate(),
        validateCompleteFlexibleUpdateContract,
      ),
  },
  {
    id: 'queue-boot-verify-persisted-config',
    label: 'Queue boot persisted config check',
    buttonLabel: 'Queue persisted config check on next boot',
    quickButtonLabel: 'Quick queue persisted check',
    description:
      'Persist a verify-persisted-config check that runs automatically on the next cold launch.',
    showWhen: () => serverUrl.startsWith('http'),
    markerId: 'boot-persisted',
    run: async () => {
      markPendingBootAction('verify-persisted-config-boot');
      return {
        message: 'Queued persisted-config verification for the next boot.',
      };
    },
  },
  {
    id: 'verify-persisted-config-boot',
    label: 'Boot verify persisted runtime config',
    showWhen: () => false,
    markerId: 'persisted',
    skipRefresh: true,
    run: async () =>
      verifyPersistedRuntimeConfig({
        includePluginAppId: false,
        probeLatest:
          platform !== 'ios' &&
          scenarioId !== 'manual-zip' &&
          scenarioId !== 'manual-zip-config-guards' &&
          scenarioId !== 'manual-zip-no-persist',
        skipStatsUrlRaceCheck:
          platform === 'ios' ||
          scenarioId === 'manual-zip' ||
          scenarioId === 'manual-zip-config-guards' ||
          scenarioId === 'manual-zip-no-persist',
      }),
  },
  {
    id: 'verify-persisted-runtime-traffic-boot',
    label: 'Boot verify persisted runtime traffic',
    showWhen: () => false,
    markerId: 'persisted',
    skipRefresh: true,
    run: async () => {
      await runBootProbe();
      return {
        message: 'Verified persisted runtime traffic after boot.',
      };
    },
  },
  {
    id: 'verify-persisted-config',
    label: 'Verify persisted runtime config',
    buttonLabel: 'Verify persisted runtime config',
    quickButtonLabel: 'Quick verify persisted config',
    description: 'Re-run persisted routing checks after a cold launch.',
    showWhen: () => serverUrl.startsWith('http'),
    markerId: 'persisted',
    skipRefresh: true,
    run: async () =>
      verifyPersistedRuntimeConfig({ probeLatest: scenarioId !== 'manual-zip-config-guards' }),
  },
  {
    id: 'refresh-server-state',
    label: 'Read fake server state',
    buttonLabel: 'Refresh fake server state',
    description: 'Pull the fake server debug view used by Maestro assertions.',
    showWhen: () => serverUrl.startsWith('http'),
    markerId: 'server',
    run: async () => {
      await refreshServerState();
      renderState();
      return state.serverDebug;
    },
  },
  {
    id: 'reset-server-release',
    label: 'Reset fake server release',
    buttonLabel: 'Run resetServerRelease()',
    quickButtonLabel: 'Quick reset release',
    description: 'Reset the fake OTA server back to the first release for this scenario.',
    showWhen: () => serverUrl.startsWith('http'),
    markerId: 'reset',
    skipRefresh: true,
    run: async () => {
      const serverDebug = await resetServerRelease();
      await purgeDownloadedBundlesAfterServerReset();
      return serverDebug;
    },
  },
  {
    id: 'advance-server-release',
    label: 'Advance fake server release',
    buttonLabel: 'Run advanceServerRelease()',
    quickButtonLabel: 'Quick advance release',
    description: 'Move the fake OTA server to the next release in the scenario.',
    showWhen: () => serverUrl.startsWith('http'),
    markerId: 'advance',
    skipRefresh: true,
    run: async () => advanceServerRelease(),
  },
  {
    id: 'get-latest',
    label: 'Get latest OTA bundle',
    buttonLabel: 'Run getLatest()',
    quickButtonLabel: 'Quick get latest',
    description: 'Fetch the latest bundle metadata from the fake OTA server.',
    includeInSmokeSequence: true,
    smokeTimeoutMs: 90000,
    skipRefresh: true,
    showWhen: () => serverUrl.startsWith('http'),
    run: async () => runGetLatestCheck(),
  },
  {
    id: 'queue-boot-get-latest',
    label: 'Queue boot getLatest',
    buttonLabel: 'Queue getLatest() on next boot',
    quickButtonLabel: 'Quick queue boot get latest',
    description: 'Persist a getLatest() check that runs automatically on the next cold launch.',
    showWhen: () => serverUrl.startsWith('http'),
    markerId: 'boot-get-latest',
    run: async () => {
      markPendingBootAction('get-latest');
      return {
        message: 'Queued getLatest() for the next boot.',
      };
    },
  },
  {
    id: 'get-latest-no-update',
    label: 'Assert no OTA update available',
    buttonLabel: 'Assert no update available',
    quickButtonLabel: 'Quick confirm no update',
    description:
      'Call getLatest() when the current bundle already matches the server and assert the expected rejection.',
    showWhen: () => serverUrl.startsWith('http'),
    markerId: 'no-update',
    run: async () => {
      const currentVersion = getBundleVersion(state.currentBundle);
      invariant(
        currentVersion !== 'builtin' && currentVersion !== 'none',
        'No downloaded bundle is active to prove the no-update getLatest() branch.',
      );

      try {
        await plugin.getLatest();
      } catch (error) {
        invariant(
          errorMatches(error, [
            'no new version available',
            'no_new_version_available',
            'no_need_update',
            'no need update',
          ]),
          `getLatest() rejected unexpectedly: ${normalizeError(error).message}`,
        );
        return {
          currentVersion,
          outcome: 'expected-no-update',
          ...normalizeError(error),
        };
      }

      throw new Error('getLatest() unexpectedly resolved when no update should be available.');
    },
  },
  {
    id: 'download-latest-bundle',
    label: 'Download latest OTA bundle',
    buttonLabel: 'Download latest bundle',
    quickButtonLabel: 'Quick download latest bundle',
    description: 'Run getLatest() and then download the returned zip or manifest bundle.',
    showWhen: () => serverUrl.startsWith('http'),
    markerId: 'download',
    run: async () => {
      state.eventMarkers.download = 'none';
      state.eventMarkers.downloadComplete = 'none';
      state.eventMarkers.downloadFailed = 'none';
      state.eventMarkers.updateAvailable = 'none';
      renderState();

      state.lastPhase = 'download-latest-bundle:getLatest:invoke:start';
      renderState();
      const latestPromise = plugin.getLatest();
      state.lastPhase = 'download-latest-bundle:getLatest:invoke:success';
      renderState();
      const latest = await latestPromise;
      state.lastLatest = latest;
      state.lastPhase = 'download-latest-bundle:getLatest:await:success';
      renderState();

      state.lastPhase = 'download-latest-bundle:download:start';
      renderState();
      const downloadResult = await plugin.download({
        checksum: latest.checksum,
        manifest: latest.manifest,
        sessionKey: latest.sessionKey,
        url: latest.url,
        version: latest.version,
      });
      state.lastPhase = 'download-latest-bundle:download:success';
      renderState();

      state.lastPhase = 'download-latest-bundle:list:start';
      renderState();
      const storedBundle = await waitForBundleVersion(latest.version);
      state.lastDownloadedBundleId = storedBundle.id ?? downloadResult?.id ?? null;
      state.lastDownloadedBundleVersion = latest.version;
      state.lastPhase = 'download-latest-bundle:list:success';
      renderState();

      await waitForEventMarker('updateAvailable', latest.version, 30000);
      await waitForEventMarker('downloadComplete', latest.version, 30000);
      invariant(
        state.eventMarkers.downloadFailed === 'none',
        `download() emitted downloadFailed for ${latest.version}: ${state.eventMarkers.downloadFailed}`,
      );

      return {
        downloadResult,
        storedBundle,
      };
    },
  },
  {
    id: 'download-latest-bundle-observe-store',
    label: 'Observe downloaded OTA bundle',
    buttonLabel: 'Observe downloaded bundle',
    quickButtonLabel: 'Quick observe downloaded bundle',
    description:
      'Start a download, then confirm that the native bundle store lands the bundle without waiting on JS event delivery.',
    showWhen: () => serverUrl.startsWith('http'),
    markerId: 'download-store',
    run: async () => {
      state.eventMarkers.download = 'none';
      state.eventMarkers.downloadComplete = 'none';
      state.eventMarkers.downloadFailed = 'none';
      state.eventMarkers.updateAvailable = 'none';
      renderState();

      state.lastPhase = 'download-latest-bundle-observe-store:getLatest:start';
      renderState();
      const latest = expectGetLatestResult(await plugin.getLatest());
      state.lastLatest = latest;
      state.lastPhase = 'download-latest-bundle-observe-store:getLatest:success';
      renderState();

      let downloadFailure = null;
      const downloadPromise = plugin
        .download({
          checksum: latest.checksum,
          manifest: latest.manifest,
          sessionKey: latest.sessionKey,
          url: latest.url,
          version: latest.version,
        })
        .catch((error) => {
          downloadFailure = normalizeError(error);
          state.lastError = downloadFailure.message;
          renderState();
          return null;
        });

      state.lastPhase = 'download-latest-bundle-observe-store:download:started';
      renderState();

      const storedBundle = await waitForCondition(async () => {
        if (downloadFailure) {
          throw new Error(downloadFailure.message);
        }

        const result = await plugin.list();
        const bundle = (result?.bundles ?? []).find(
          (candidate) =>
            getBundleVersion(candidate) === latest.version &&
            getBundleStatus(candidate) !== 'downloading',
        );

        if (!bundle) {
          return null;
        }

        state.bundles = result?.bundles ?? [];
        state.lastDownloadedBundleId = bundle.id ?? null;
        state.lastDownloadedBundleVersion = latest.version;
        renderState();
        return bundle;
      }, 120000);

      await Promise.race([downloadPromise, pause(1000)]);

      if (downloadFailure) {
        throw new Error(downloadFailure.message);
      }

      state.lastPhase = 'download-latest-bundle-observe-store:store:success';
      renderState();

      return {
        observedDownloadEvent: state.eventMarkers.download,
        storedBundle,
      };
    },
  },
  {
    id: 'set-last-downloaded-bundle',
    label: 'Apply downloaded bundle now',
    buttonLabel: 'Apply last downloaded bundle now',
    quickButtonLabel: 'Quick apply bundle now',
    description: 'Call set() on the latest downloaded bundle and reload immediately.',
    showWhen: () => serverUrl.startsWith('http'),
    reloadsApp: true,
    run: async () => {
      const bundle = await getLastDownloadedBundleOrThrow();
      markPendingReloadAction('set-last-downloaded-bundle');
      void plugin.set({ id: bundle.id });
      return {
        bundle,
        message: `Applying ${getBundleVersion(bundle)} with set().`,
      };
    },
  },
  {
    id: 'queue-last-downloaded-bundle',
    label: 'Queue downloaded bundle',
    buttonLabel: 'Queue last downloaded bundle',
    quickButtonLabel: 'Quick queue bundle',
    description: 'Call next() on the latest downloaded bundle.',
    showWhen: () => serverUrl.startsWith('http'),
    markerId: 'queue',
    run: async () => {
      state.eventMarkers.setNext = 'none';
      renderState();

      const bundle = await getLastDownloadedBundleOrThrow();
      const result = await plugin.next({ id: bundle.id });
      await waitForEventMarker('setNext', getBundleVersion(bundle), 30000);
      return result;
    },
  },
  {
    id: 'set-multi-delay',
    label: 'Set background delay',
    buttonLabel: 'Run setMultiDelay()',
    quickButtonLabel: 'Quick set delay',
    description: 'Require one background cycle before a queued bundle applies.',
    showWhen: () => serverUrl.startsWith('http'),
    markerId: 'delay',
    run: async () => {
      await plugin.setMultiDelay({
        delayConditions: [{ kind: 'background' }],
      });
      return {
        message: 'Delay conditions stored.',
      };
    },
  },
  {
    id: 'cancel-delay',
    label: 'Cancel delay',
    buttonLabel: 'Run cancelDelay()',
    quickButtonLabel: 'Quick cancel delay',
    description: 'Clear any queued delay conditions for the pending bundle.',
    showWhen: () => serverUrl.startsWith('http'),
    markerId: 'cancel',
    run: async () => {
      await plugin.cancelDelay();
      return {
        message: 'Delay cancelled.',
      };
    },
  },
  {
    id: 'reload-app',
    label: 'Reload app',
    buttonLabel: 'Run reload()',
    quickButtonLabel: 'Quick reload app',
    description: 'Reload the current web bundle or apply the queued next bundle immediately.',
    showWhen: () => serverUrl.startsWith('http'),
    reloadsApp: true,
    run: async () => {
      markPendingReloadAction('reload-app');
      void plugin.reload();
      return {
        message: 'Reload requested.',
      };
    },
  },
  {
    id: 'set-bundle-error',
    label: 'Mark inactive bundle as error',
    buttonLabel: 'Run setBundleError()',
    quickButtonLabel: 'Quick mark bundle error',
    description: 'Mark the newest inactive bundle as failed in manual mode.',
    showWhen: () => serverUrl.startsWith('http'),
    skipRefresh: true,
    markerId: 'bundle',
    successMarker: (result) =>
      result?.outcome === 'expected-rejection'
        ? 'Action marker: bundle:expected-rejection'
        : 'Action marker: bundle:success',
    run: async () => {
      const bundle = await getBundleForSetBundleErrorTest();

      if (!allowManualBundleError) {
        return expectConfiguredRejection(
          'setBundleError()',
          () => plugin.setBundleError({ id: bundle.id }),
          ['allowmanualbundleerror', 'not allowed'],
        );
      }

      return plugin.setBundleError({ id: bundle.id });
    },
  },
  {
    id: 'delete-inactive-bundle',
    label: 'Delete inactive bundle',
    buttonLabel: 'Run delete() on inactive bundle',
    quickButtonLabel: 'Quick delete inactive bundle',
    description: 'Delete the newest bundle that is neither current nor pending.',
    showWhen: () => serverUrl.startsWith('http'),
    markerId: 'delete',
    run: async () => {
      const bundle = await getLatestInactiveBundleOrThrow();
      await plugin.delete({ id: bundle.id });
      await refreshState();
      return {
        deletedBundle: bundle,
      };
    },
  },
  {
    id: 'reset-to-builtin',
    label: 'Reset to builtin bundle',
    buttonLabel: 'Run reset() to builtin',
    quickButtonLabel: 'Quick reset to builtin',
    description: 'Reset back to the builtin bundle and reload immediately.',
    showWhen: () => serverUrl.startsWith('http'),
    reloadsApp: true,
    run: async () => {
      markPendingReloadAction('reset-to-builtin');
      void plugin.reset();
      return {
        message: 'Reset to builtin requested.',
      };
    },
  },
];

function getVisibleActions() {
  return actions.filter((action) => !action.showWhen || action.showWhen());
}

function getActionById(id) {
  const action = actions.find((candidate) => candidate.id === id);

  if (!action) {
    throw new Error(`Unknown action ${id}`);
  }

  return action;
}

function getCardValues(card, action) {
  const values = {};

  (action.inputs || []).forEach((input) => {
    const field = card.querySelector(`[name="${input.name}"]`);
    if (!field) {
      return;
    }

    values[input.name] = field.value;
  });

  return values;
}

function getActionMarkerId(action) {
  return action.markerId ?? action.id;
}

function shouldIgnoreNonSequenceActionTrigger() {
  return (
    sequenceInProgress ||
    Boolean(smokeSequencePromise) ||
    Date.now() < suppressNonSequenceActionsUntil
  );
}

function shouldIgnoreActionTrigger() {
  return (
    actionInProgress ||
    sequenceInProgress ||
    Boolean(smokeSequencePromise) ||
    Date.now() < suppressActionTriggersUntil
  );
}

function getActionTriggerCooldown(action) {
  return action.reloadsApp ? reloadActionTriggerCooldownMs : actionTriggerCooldownMs;
}

async function waitForPendingRefresh(label) {
  if (!refreshStatePromise) {
    return;
  }
  await withTimeout(label, () => refreshStatePromise, 20000);
}

async function runAction(action, values, options = {}) {
  const skipRefresh = options.skipRefresh ?? action.skipRefresh ?? false;
  const actionMarker = actionMarkers.get(action.id);
  const actionMarkerId = getActionMarkerId(action);
  const actionTriggerCooldown = getActionTriggerCooldown(action);
  actionInProgress = true;
  suppressActionTriggersUntil = Date.now() + actionTriggerCooldown;
  // A previous action's background refresh must not land after this action's markers.
  if (!skipRefresh) {
    await waitForPendingRefresh(`pending refreshState before ${action.id}`);
  }
  state.lastAction = action.label;
  state.lastActionMarker = `${actionMarkerId}:${action.reloadsApp ? 'reloading' : 'running'}`;
  state.lastActionResult = `${action.id}:running`;
  state.lastPhase = `${action.id}:start`;
  window.localStorage.setItem(lastActionStorageKey, action.label);
  window.localStorage.setItem(lastActionMarkerStorageKey, state.lastActionMarker);
  window.localStorage.setItem(lastActionResultStorageKey, state.lastActionResult);
  elements.lastAction.textContent = `Last action: ${state.lastAction}`;
  elements.lastActionResult.textContent = `Last action result: ${state.lastActionResult}`;
  elements.resultMarker.textContent = `M:${action.id}:${action.reloadsApp ? 'reloading' : 'running'}`;
  elements.output.textContent = `Running ${action.label}...`;

  if (actionMarker) {
    actionMarker.textContent = `Action marker: ${actionMarkerId}:${action.reloadsApp ? 'reloading' : 'running'}`;
  }
  renderState();

  try {
    const result = await action.run(values ?? {});
    const actionOutcome =
      result?.outcome === 'expected-rejection' ? 'expected-rejection' : 'success';
    elements.output.textContent = formatResult(result);

    if (action.reloadsApp) {
      state.lastActionMarker = `${actionMarkerId}:reloading`;
      state.lastActionResult = `${action.id}:reloading`;
      state.lastPhase = `${action.id}:reloading`;
      window.localStorage.setItem(lastActionMarkerStorageKey, state.lastActionMarker);
      window.localStorage.setItem(lastActionResultStorageKey, state.lastActionResult);
      elements.lastActionResult.textContent = `Last action result: ${state.lastActionResult}`;
      elements.resultMarker.textContent = `M:${action.id}:reloading`;
      if (actionMarker) {
        actionMarker.textContent = `Action marker: ${actionMarkerId}:reloading`;
      }
      renderState();
      return result;
    }

    state.lastActionMarker = `${actionMarkerId}:${actionOutcome}`;
    state.lastActionResult = `${action.id}:${actionOutcome}`;
    state.lastPhase = `${action.id}:${actionOutcome}`;
    window.localStorage.setItem(lastActionMarkerStorageKey, state.lastActionMarker);
    window.localStorage.setItem(lastActionResultStorageKey, state.lastActionResult);
    elements.lastActionResult.textContent = `Last action result: ${state.lastActionResult}`;
    elements.resultMarker.textContent = `M:${state.lastActionMarker}`;
    if (actionMarker) {
      actionMarker.textContent =
        typeof action.successMarker === 'function'
          ? action.successMarker(result)
          : `Action marker: ${actionMarkerId}:${actionOutcome}`;
    }
    renderState();
    if (!skipRefresh) {
      void refreshState().catch((refreshError) => {
        console.error(`Post-action refresh failed for ${action.id}`, refreshError);
      });
    }
    return result;
  } catch (error) {
    const message = error?.message ?? String(error);
    state.lastError = message;
    state.lastActionMarker = `${actionMarkerId}:error`;
    state.lastActionResult = `${action.id}:error`;
    state.lastPhase = `${action.id}:error`;
    window.localStorage.setItem(lastActionMarkerStorageKey, state.lastActionMarker);
    window.localStorage.setItem(lastActionResultStorageKey, state.lastActionResult);
    elements.lastActionResult.textContent = `Last action result: ${state.lastActionResult}`;
    elements.resultMarker.textContent = `M:${action.id}:error`;
    elements.output.textContent = `Error: ${message}`;
    if (actionMarker) {
      actionMarker.textContent = `Action marker: ${actionMarkerId}:error`;
    }
    renderState();
    throw error;
  } finally {
    actionInProgress = false;
    suppressActionTriggersUntil = Date.now() + actionTriggerCooldown;
    renderDemoActionButtons();
  }
}

async function runSmokeSequence() {
  if (smokeSequencePromise) {
    return smokeSequencePromise;
  }

  const sequenceActions = getSmokeSequenceActions();
  suppressNonSequenceActionsUntil = Date.now() + (isMaestroE2E ? 200 : 1500);

  smokeSequencePromise = (async () => {
    smokeSequenceStatus = 'running';
    elements.sequenceStatus.textContent = 'Sequence: running';
    elements.resultMarker.textContent = 'M:smoke-sequence:running';
    elements.output.textContent = 'Running smoke test sequence...';
    elements.runSmokeSequenceButton.disabled = true;
    elements.quickRunSmokeSequenceButton.disabled = true;
    state.sequenceRuns += 1;
    sequenceInProgress = true;

    state.lastAction = 'Smoke test sequence';
    state.lastActionMarker = 'smoke-sequence:running';
    state.lastActionResult = 'smoke-sequence:running';
    state.lastError = null;
    state.lastPhase = 'smoke-sequence:running';
    window.localStorage.setItem(lastActionStorageKey, state.lastAction);
    window.localStorage.setItem(lastActionMarkerStorageKey, state.lastActionMarker);
    window.localStorage.setItem(lastActionResultStorageKey, state.lastActionResult);
    renderState();

    try {
      await waitForCondition(() => !actionInProgress, 20000, 100);
      await waitForPendingRefresh('pending refreshState before smoke sequence');
      for (const action of sequenceActions) {
        state.lastPhase = `smoke-sequence:next:${action.id}`;
        renderState();
        const card = actionCards.get(action.id);
        const values = card ? getCardValues(card, action) : {};
        await withTimeout(
          `smoke action ${action.id}`,
          () => runAction(action, values, { skipRefresh: true }),
          action.smokeTimeoutMs ?? (isMaestroE2E ? 25000 : 45000),
        );
        await pause(getSmokeSequenceDelayMs(action.id));
      }

      state.lastAction = 'Smoke test sequence';
      state.lastActionMarker = 'smoke-sequence:success';
      state.lastActionResult = 'smoke-sequence:success';
      state.lastError = null;
      state.lastPhase = 'smoke-sequence:success';
      window.localStorage.setItem(lastActionStorageKey, state.lastAction);
      window.localStorage.setItem(lastActionMarkerStorageKey, state.lastActionMarker);
      window.localStorage.setItem(lastActionResultStorageKey, state.lastActionResult);
      smokeSequenceStatus = 'success';
      elements.sequenceStatus.textContent = 'Sequence: success';
      elements.resultMarker.textContent = 'M:smoke-sequence:success';
      renderState();
      void refreshState().catch((error) => {
        console.error('Smoke sequence refresh failed', error);
      });
    } catch (error) {
      const failedPhase = state.lastPhase;
      const rawMessage = error?.message ?? String(error);
      const message = rawMessage && rawMessage !== '[object Object]' ? rawMessage : 'unknown';
      const failureSummary = `${failedPhase}: ${message}`;
      state.lastAction = 'Smoke test sequence';
      state.lastActionMarker = `smoke-sequence:error:${failedPhase}`;
      state.lastActionResult = `smoke-sequence:error:${failedPhase}`;
      state.lastError = failureSummary;
      state.lastPhase = `smoke-sequence:error:${failedPhase}`;
      window.localStorage.setItem(lastActionStorageKey, state.lastAction);
      window.localStorage.setItem(lastActionMarkerStorageKey, state.lastActionMarker);
      window.localStorage.setItem(lastActionResultStorageKey, state.lastActionResult);
      smokeSequenceStatus = 'error';
      elements.sequenceStatus.textContent = 'Sequence: error';
      elements.resultMarker.textContent = `M:${state.lastActionResult}`;
      elements.output.textContent = `Error: ${failureSummary}`;
      renderState();
      console.error('Smoke sequence failed', error);
      throw error;
    } finally {
      sequenceInProgress = false;
      suppressNonSequenceActionsUntil = Date.now() + 1500;
      elements.runSmokeSequenceButton.disabled = false;
      elements.quickRunSmokeSequenceButton.disabled = false;
      smokeSequencePromise = null;
      renderDemoActionButtons();
    }
  })();

  return smokeSequencePromise;
}

function getSmokeSequenceActions() {
  const visibleActions = getVisibleActions();
  const overrideIds = smokeSequenceActionIdsByScenario[scenarioId];
  const isExcludedFromCoreSmoke = (action) => action && coreSmokeExcludedActionIds.has(action.id);

  if (!overrideIds) {
    return visibleActions.filter(
      (action) => action.includeInSmokeSequence && !isExcludedFromCoreSmoke(action),
    );
  }

  const visibleActionsById = new Map(visibleActions.map((action) => [action.id, action]));
  return overrideIds
    .map((id) => visibleActionsById.get(id))
    .filter((action) => action && !isExcludedFromCoreSmoke(action));
}

function createInputField(card, input) {
  const fieldWrapper = document.createElement('label');
  fieldWrapper.className = 'action-input';
  fieldWrapper.textContent = input.label;

  const field = document.createElement('input');
  field.type = input.type || 'text';
  field.name = input.name;
  field.value = input.value || '';
  if (input.placeholder) {
    field.placeholder = input.placeholder;
  }

  fieldWrapper.appendChild(field);
  card.appendChild(fieldWrapper);
}

function createActionCard(action) {
  const card = document.createElement('article');
  card.className = 'action-card';

  const title = document.createElement('h3');
  title.textContent = action.label;
  card.appendChild(title);

  const description = document.createElement('p');
  description.className = 'action-copy';
  description.textContent = action.description;
  card.appendChild(description);

  (action.inputs || []).forEach((input) => {
    createInputField(card, input);
  });

  const button = document.createElement('button');
  const buttonId = `action-button-${action.id}`;
  button.type = 'button';
  button.id = buttonId;
  button.setAttribute('data-testid', buttonId);
  button.textContent = action.buttonLabel;
  bindActionButton(button, () => {
    if (shouldIgnoreActionTrigger()) {
      return;
    }
    if (shouldIgnoreNonSequenceActionTrigger()) {
      return;
    }
    const values = getCardValues(card, action);
    void runAction(action, values).catch(() => {});
  });
  card.appendChild(button);

  const actionMarker = document.createElement('p');
  actionMarker.className = 'status-line action-marker';
  actionMarker.textContent = `Action marker: ${getActionMarkerId(action)}:idle`;
  card.appendChild(actionMarker);
  actionMarkers.set(action.id, actionMarker);

  return card;
}

function renderActions() {
  elements.smokeActions.innerHTML = '';
  actionCards.clear();
  actionMarkers.clear();

  getVisibleActions().forEach((action) => {
    const card = createActionCard(action);
    actionCards.set(action.id, card);
    elements.smokeActions.appendChild(card);
  });
}

function getVisibleQuickActions() {
  return quickActionIds
    .map((id) => getActionById(id))
    .filter((action) => !action.showWhen || action.showWhen());
}

function bindActionButton(button, handler) {
  const minTriggerGapMs = 200;
  const syntheticClickGapMs = 450;

  const trigger = (event) => {
    if (
      (event.type === 'pointerdown' ||
        event.type === 'pointerup' ||
        event.type === 'touchstart' ||
        event.type === 'touchend') &&
      'cancelable' in event &&
      event.cancelable === false
    ) {
      return;
    }

    if (event.type === 'pointerdown' || event.type === 'pointerup') {
      if (typeof event.button === 'number' && event.button !== 0) {
        return;
      }

      if ('isPrimary' in event && event.isPrimary === false) {
        return;
      }
    }

    if (event.type === 'mousedown' && typeof event.button === 'number' && event.button !== 0) {
      return;
    }

    if (event.type === 'keydown' && event.key !== 'Enter' && event.key !== ' ') {
      return;
    }

    const now = Date.now();

    if (
      (event.type === 'pointerdown' ||
        event.type === 'pointerup' ||
        event.type === 'touchstart' ||
        event.type === 'touchend') &&
      now - lastTouchLikeActionAt < minTriggerGapMs
    ) {
      event.preventDefault();
      return;
    }

    if (event.type === 'click' && now - lastTouchLikeActionAt < syntheticClickGapMs) {
      event.preventDefault();
      return;
    }

    if (now - lastGlobalActionTriggerAt < minTriggerGapMs) {
      event.preventDefault();
      return;
    }

    if (
      event.type === 'pointerdown' ||
      event.type === 'pointerup' ||
      event.type === 'touchstart' ||
      event.type === 'touchend'
    ) {
      lastTouchLikeActionAt = now;
    }

    lastGlobalActionTriggerAt = now;
    event.preventDefault();
    handler();
  };

  button.addEventListener('pointerdown', trigger);
  button.addEventListener('pointerup', trigger);
  button.addEventListener('mousedown', trigger);
  button.addEventListener('touchstart', trigger, { passive: false });
  button.addEventListener('touchend', trigger, { passive: false });
  button.addEventListener('click', trigger);
  button.addEventListener('keydown', trigger);
}

function createQuickActionButton(action) {
  const button = document.createElement('button');
  const quickActionId = `quick-action-${action.id}`;
  button.type = 'button';
  button.id = quickActionId;
  button.setAttribute('data-testid', quickActionId);
  button.textContent = action.quickButtonLabel ?? action.buttonLabel;
  bindActionButton(button, () => {
    if (shouldIgnoreActionTrigger()) {
      return;
    }
    if (shouldIgnoreNonSequenceActionTrigger()) {
      return;
    }
    const values = Object.fromEntries(
      (action.inputs || []).map((input) => [input.name, input.value || '']),
    );
    void runAction(action, values).catch((error) => {
      console.error(`Quick action ${action.id} failed`, error);
    });
  });
  return button;
}

function renderQuickActions() {
  elements.quickActions.innerHTML = '';

  getVisibleQuickActions().forEach((action) => {
    elements.quickActions.appendChild(createQuickActionButton(action));
  });
}

function triggerQuickAction(actionId) {
  const action = getActionById(actionId);
  if (action.showWhen && !action.showWhen()) {
    elements.output.textContent = `${action.label} is not available in this configuration.`;
    return;
  }
  const values = Object.fromEntries(
    (action.inputs || []).map((input) => [input.name, input.value || '']),
  );
  void runAction(action, values).catch((error) => {
    console.error(`Demo action ${actionId} failed`, error);
  });
}

function syncContentOffsetForBanner() {
  const bannerHeight = elements.e2eSummary.getBoundingClientRect().height;
  const offset = Math.ceil(bannerHeight + 20);
  document.documentElement.style.setProperty('--content-offset-top', `${offset}px`);
}

function renderDemoActionButtons() {
  const demoBusy = actionInProgress || sequenceInProgress;
  for (const button of [
    elements.demoCheckUpdate,
    elements.demoDownloadUpdate,
    elements.demoApplyUpdate,
    elements.demoReloadApp,
  ]) {
    button.disabled = demoBusy;
    button.setAttribute('aria-busy', demoBusy ? 'true' : 'false');
  }
}

const maestroPinnedActionIdsByScenario = {
  'manual-zip-config-guards': [
    'get-latest',
    'reset-server-release',
    'download-latest-bundle',
    'set-bundle-error',
  ],
  'manual-manifest': [
    'set-runtime-urls',
    'reset-server-release',
    'download-latest-bundle',
    'queue-last-downloaded-bundle',
    'reload-app',
  ],
};

function configureQaToolsPanel() {
  const panel = elements.qaToolsDetails;
  const openOnNative = platform !== 'web';

  panel.classList.toggle('qa-tools-native-open', openOnNative);
}

function clearElementChildren(element) {
  while (element.firstChild) {
    element.removeChild(element.firstChild);
  }
}

function scrollHarnessElementIntoView(element) {
  if (!element) {
    return false;
  }

  element.scrollIntoView({
    block: 'center',
    inline: 'nearest',
    behavior: isMaestroE2E ? 'instant' : 'smooth',
  });
  return true;
}

function focusQuickAction(actionId) {
  return scrollHarnessElementIntoView(document.getElementById(`quick-action-${actionId}`));
}

function focusByVisibleText(label) {
  const nodes = document.querySelectorAll('button, [role="button"]');

  for (const node of nodes) {
    if ((node.textContent ?? '').trim().includes(label)) {
      return scrollHarnessElementIntoView(node);
    }
  }

  return false;
}

async function handleMaestroDeepLink(rawUrl) {
  if (import.meta.env.VITE_CAPGO_MAESTRO_BUILD !== 'true' || !rawUrl?.startsWith('capgo-maestro://')) {
    return;
  }

  let parsed;
  try {
    parsed = new URL(rawUrl);
  } catch {
    return;
  }

  const route = parsed.host;
  const value = decodeURIComponent(parsed.pathname.replace(/^\/+/, ''));

  if (route === 'action' && value) {
    focusQuickAction(value);
    return;
  }

  if (route === 'focus-text' && value) {
    focusByVisibleText(value);
    return;
  }

  if (route === 'harness' && value === 'smoke-sequence') {
    scrollHarnessElementIntoView(elements.quickRunSmokeSequenceButton);
    return;
  }

  if (route === 'run' && value === 'smoke-sequence') {
    await runSmokeSequence();
    return;
  }

  if (route === 'run' && value === 'refresh-state') {
    await refreshState();
  }
}

// Driverless E2E channel (scripts/e2e). The app reports what it renders to the fake server and
// runs commands the runner queues there, so CI needs no UI automation driver on the device.
const e2eChannelEnabled = import.meta.env.VITE_CAPGO_MAESTRO_BUILD === 'true';
// Identifies this JS context to the runner. Not a secret, but use the platform CSPRNG anyway.
const e2eBootId = Array.from(window.crypto.getRandomValues(new Uint32Array(2)), (part) => part.toString(36)).join('-');
let e2eReportInFlight = false;
let e2eReportDirty = false;
let e2eLastReportedText = null;

function e2eEndpoint(pathname) {
  const baseUrl = getServerBaseUrl();
  return baseUrl ? `${baseUrl}${pathname}` : null;
}

function scheduleE2EReport() {
  if (!e2eChannelEnabled) {
    return;
  }
  e2eReportDirty = true;
  if (!e2eReportInFlight) {
    void flushE2EReport();
  }
}

async function flushE2EReport() {
  const url = e2eEndpoint('/api/control/e2e/report');
  if (!url) {
    return;
  }
  e2eReportInFlight = true;
  try {
    while (e2eReportDirty) {
      e2eReportDirty = false;
      // Let the current render finish so one report carries the whole update.
      await new Promise((resolve) => window.setTimeout(resolve, 0));
      const text = document.body?.innerText ?? '';
      if (text === e2eLastReportedText) {
        continue;
      }
      try {
        await fetch(url, {
          method: 'POST',
          headers: { 'content-type': 'text/plain' },
          body: JSON.stringify({ boot: e2eBootId, text, snapshot: createHarnessSnapshot() }),
        });
        e2eLastReportedText = text;
      } catch {
        // The server is the only reader; keep the latest state pending until it is reachable.
        e2eReportDirty = true;
        await new Promise((resolve) => window.setTimeout(resolve, 250));
      }
    }
  } finally {
    e2eReportInFlight = false;
  }
}

function startE2EReporter() {
  if (!e2eChannelEnabled || !e2eEndpoint('/')) {
    return;
  }
  new MutationObserver(() => scheduleE2EReport()).observe(document.body, {
    characterData: true,
    childList: true,
    subtree: true,
  });
  // A resumed WebView may not mutate the DOM, so announce visibility changes too.
  document.addEventListener('visibilitychange', () => {
    e2eLastReportedText = null;
    scheduleE2EReport();
  });
  scheduleE2EReport();
}

async function waitForIdleHarness() {
  while (actionInProgress || sequenceInProgress || smokeSequencePromise) {
    await new Promise((resolve) => window.setTimeout(resolve, 50));
  }
}

async function executeE2ECommand(command) {
  await waitForIdleHarness();
  if (command.kind === 'action') {
    const action = getActionById(command.value);
    // Boot-only actions are hidden from the UI but the runner may ask for them after a cold launch.
    if (!action.id.endsWith('-boot') && action.showWhen && !action.showWhen()) {
      elements.output.textContent = `${action.label} is not available in this configuration.`;
      return;
    }
    const values = Object.fromEntries((action.inputs || []).map((input) => [input.name, input.value || '']));
    await runAction(action, values);
    return;
  }
  if (command.kind === 'run' && command.value === 'smoke-sequence') {
    await runSmokeSequence();
    return;
  }
  if (command.kind === 'run' && command.value === 'refresh-state') {
    await refreshState();
    return;
  }
  throw new Error(`Unknown E2E command ${command.kind}:${command.value}`);
}

// Stop polling once this page is going away, so a reloading WebView never keeps a stale poll open.
let e2eCommandPollingActive = true;

async function pollE2ECommandOnce(commandUrl) {
  let command = null;
  try {
    const response = await fetch(commandUrl, { cache: 'no-store' });
    if (response.status === 200) {
      command = await response.json();
    }
  } catch {
    return 250;
  }
  const commandId = Number(command?.id);
  if (!Number.isSafeInteger(commandId) || commandId < 1) {
    return 0;
  }
  await fetch(e2eEndpoint(`/api/control/e2e/ack?id=${commandId}`), { method: 'POST' }).catch(() => {});
  try {
    await executeE2ECommand(command);
  } catch (error) {
    console.error(`E2E command #${commandId} failed`, error);
  }
  return 0;
}

function scheduleE2ECommandPoll(commandUrl, delayMs) {
  if (!e2eCommandPollingActive) {
    return;
  }
  window.setTimeout(() => {
    void pollE2ECommandOnce(commandUrl).then((nextDelayMs) => scheduleE2ECommandPoll(commandUrl, nextDelayMs));
  }, delayMs);
}

async function runE2ECommandLoop() {
  const commandUrl = e2eEndpoint(`/api/control/e2e/command?boot=${encodeURIComponent(e2eBootId)}`);
  if (!e2eChannelEnabled || !commandUrl) {
    return;
  }
  window.addEventListener('pagehide', () => {
    e2eCommandPollingActive = false;
  });
  scheduleE2ECommandPoll(commandUrl, 0);
}

async function attachMaestroDeepLinks() {
  if (import.meta.env.VITE_CAPGO_MAESTRO_BUILD !== 'true' || !Capacitor.isPluginAvailable('App')) {
    return;
  }

  try {
    await App.addListener('appUrlOpen', ({ url }) => {
      void handleMaestroDeepLink(url).catch((error) => console.error('Maestro deep link failed', error));
    });
    const launch = await App.getLaunchUrl();
    if (launch?.url) {
      await handleMaestroDeepLink(launch.url);
    }
  } catch (error) {
    console.error('Maestro deep links unavailable', error);
  }
}

function pinMaestroQuickActions() {
  if (platform === 'web') {
    return;
  }

  const host = document.getElementById('maestro-pinned-actions');
  if (!host) {
    return;
  }

  clearElementChildren(host);
  const smokeWrap = document.createElement('div');
  smokeWrap.className = 'maestro-pinned-smoke';
  smokeWrap.appendChild(elements.quickRunSmokeSequenceButton);
  host.appendChild(smokeWrap);

  const pinIds = maestroPinnedActionIdsByScenario[scenarioId] ?? [];
  for (const actionId of pinIds) {
    const button = document.getElementById(`quick-action-${actionId}`);
    if (button) {
      host.appendChild(button);
    }
  }
}

async function ensureManualManifestRuntimeUrls() {
  if (scenarioId !== 'manual-manifest' || !serverUrl.startsWith('http')) {
    return;
  }

  if (!allowModifyUrl) {
    state.runtimeUrlsReady = true;
    renderState();
    return;
  }

  const runtimeUrlsAction = getActionById('set-runtime-urls');
  for (let attempt = 1; attempt <= 12; attempt += 1) {
    try {
      await runAction(runtimeUrlsAction, {}, { skipRefresh: true });
      state.runtimeUrlsReady = true;
      publishHarnessMarker('set-runtime-urls', 'success');
      renderState();
      return;
    } catch (error) {
      console.error(`Bootstrap set-runtime-urls attempt ${attempt} failed`, error);
      await pause(attempt <= 4 ? 500 : 1500);
    }
  }

  publishHarnessMarker('set-runtime-urls', 'error');
  renderState();
}

function bindDemoActions() {
  bindActionButton(elements.demoCheckUpdate, () => {
    if (shouldIgnoreActionTrigger() || shouldIgnoreNonSequenceActionTrigger()) {
      return;
    }
    triggerQuickAction('get-latest');
  });

  bindActionButton(elements.demoDownloadUpdate, () => {
    if (shouldIgnoreActionTrigger() || shouldIgnoreNonSequenceActionTrigger()) {
      return;
    }
    triggerQuickAction('download-latest-bundle');
  });

  bindActionButton(elements.demoApplyUpdate, () => {
    if (shouldIgnoreActionTrigger() || shouldIgnoreNonSequenceActionTrigger()) {
      return;
    }
    triggerQuickAction('set-last-downloaded-bundle');
  });

  bindActionButton(elements.demoReloadApp, () => {
    if (shouldIgnoreActionTrigger() || shouldIgnoreNonSequenceActionTrigger()) {
      return;
    }
    triggerQuickAction('reload-app');
  });
}

/** Subscribes once to the single updaterEvent listener and routes each event type to the harness UI. */
async function attachListeners() {
  if (listenersAttached) {
    return;
  }

  // Since 9.0.0 every plugin event arrives through the single updaterEvent listener as { type, data }.
  const eventDefinitions = {
    appReady: { label: 'App ready event', refreshAfter: true },
    appReloaded: { label: 'App reloaded event', refreshAfter: true },
    breakingAvailable: { label: 'Breaking update event', refreshAfter: false },
    channelPrivate: { label: 'Channel private event', refreshAfter: false },
    download: { label: 'Download progress', refreshAfter: false },
    downloadComplete: { label: 'Download complete', refreshAfter: true },
    downloadFailed: { label: 'Download failed', refreshAfter: true },
    noNeedUpdate: { label: 'No need update event', refreshAfter: false },
    onFlexibleUpdateStateChange: { label: 'Flexible update event', refreshAfter: false },
    set: { label: 'Set event', refreshAfter: true },
    setNext: { label: 'Set next event', refreshAfter: true },
    updateAvailable: { label: 'Update available event', refreshAfter: isMaestroE2E },
    updateFailed: { label: 'Update failed event', refreshAfter: true },
  };

  await plugin.addListener('updaterEvent', async (event) => {
    const eventName = event?.type;
    const payload = event?.data;
    const definition = eventDefinitions[eventName];
    if (!definition) {
      // The harness UI only tracks the event types above (for example it ignores updateCheckResult).
      return;
    }

    recordEventMarker(eventName, payload);

    if (eventName === 'downloadComplete') {
      state.lastDownload = getBundleVersion(payload?.bundle ?? payload);
    }

    if (eventName === 'updateFailed') {
      state.failedUpdate = payload;
    }

    addEvent(definition.label, payload);
    renderState();

    if (definition.refreshAfter) {
      await refreshState();
    }
  });

  listenersAttached = true;
}

function startStateRefreshWatchers() {
  const pollState = async () => {
    if (!document.hidden && !actionInProgress && !sequenceInProgress) {
      await refreshState();
    }

    window.setTimeout(
      () => {
        void pollState();
      },
      isMaestroE2E ? 1000 : 5000,
    );
  };

  window.setTimeout(
    () => {
      void pollState();
    },
    isMaestroE2E ? 1000 : 5000,
  );

  document.addEventListener('visibilitychange', () => {
    if (!document.hidden && !actionInProgress && !sequenceInProgress) {
      resetScrollPosition();
      void refreshState();
    }
  });

  window.addEventListener('focus', () => {
    resetScrollPosition();
  });

  window.addEventListener('pageshow', () => {
    resetScrollPosition();
  });
}

async function bootstrap() {
  if ('scrollRestoration' in window.history) {
    window.history.scrollRestoration = 'manual';
  }
  if (isMaestroE2E && platform !== 'web') {
    void SplashScreen.hide({ fadeOutDuration: 0 });
  }
  document.body.classList.add(`platform-${platform}`);
  if (isMaestroE2E) {
    document.documentElement.classList.add('maestro-e2e');
  }
  resetScrollPosition();
  configureQaToolsPanel();
  renderQuickActions();
  pinMaestroQuickActions();
  renderActions();
  bindDemoActions();
  renderState();
  await attachListeners();

  if (!skipNotifyAppReady) {
    try {
      await performNotifyAppReady();
    } catch (error) {
      console.error('notifyAppReady() bootstrap failed', error);
    }
  } else {
    addEvent('notifyAppReady skipped', { message: 'disabled by VITE_CAPGO_SKIP_NOTIFY_APP_READY' });
  }

  await refreshState();
  const skipAndroidBootProbeForBootAction =
    bootActionFromStorage === 'verify-persisted-runtime-traffic-boot';
  const shouldRunAndroidBootProbe =
    platform === 'android' &&
    scenarioId.startsWith('manual-zip') &&
    buildLabel.endsWith('-builtin') &&
    state.bootCount > 1 &&
    !skipAndroidBootProbeForBootAction;
  if (shouldRunAndroidBootProbe) {
    state.bootProbe = 'running';
    renderState();
    try {
      await runBootProbe();
    } catch (error) {
      state.bootProbe = `error:${error?.message ?? String(error)}`;
    }
    renderState();
  }
  const bootActionIds = bootActionFromStorage !== 'none' ? [bootActionFromStorage] : [];
  startStateRefreshWatchers();
  if (bootActionIds.length) {
    if (serverUrl.startsWith('http')) {
      await refreshServerState().catch(() => {});
      // Android native requests can work even when the WebView cannot fetch server debug.
      // Let the queued action validate them using its native-only fallback.
      if (platform !== 'android' && !state.serverDebug?.debug) {
        await waitForCondition(
          async () => {
            try {
              await refreshServerState();
              return Boolean(state.serverDebug?.debug);
            } catch {
              return false;
            }
          },
          isMaestroE2E ? 15000 : 45000,
          isMaestroE2E ? 100 : 500,
        );
      }
    } else {
      await waitForCondition(
        () => (state.notifyStatus ?? '').startsWith('ok'),
        45000,
        isMaestroE2E ? 200 : 500,
      );
    }
  }
  for (const bootActionId of bootActionIds) {
    try {
      await runAction(getActionById(bootActionId), {}, { skipRefresh: false });
    } catch (error) {
      console.error(`Boot action ${bootActionId} failed`, error);
      break;
    }
  }
  await ensureManualManifestRuntimeUrls();
  if (!state.harnessReady) {
    state.harnessReady = true;
    renderState();
  }

  await attachMaestroDeepLinks();
  void runE2ECommandLoop();
}

bindActionButton(elements.refreshButton, () => {
  if (shouldIgnoreActionTrigger()) {
    return;
  }
  void refreshState();
});

bindActionButton(elements.runSmokeSequenceButton, () => {
  if (shouldIgnoreActionTrigger()) {
    return;
  }
  void runSmokeSequence().catch((error) => {
    console.error('Smoke sequence failed', error);
  });
});

bindActionButton(elements.quickRunSmokeSequenceButton, () => {
  if (shouldIgnoreActionTrigger()) {
    return;
  }
  void runSmokeSequence().catch((error) => {
    console.error('Quick smoke sequence failed', error);
  });
});

startE2EReporter();
void bootstrap();
