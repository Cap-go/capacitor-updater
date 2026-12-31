---
title: "Functions and settings"
description: "All available method and settings of the plugin"
sidebar:
  order: 2
---

# Updater Plugin Config

<docgen-config>
<!--Update the source file JSDoc comments and rerun docgen to update the docs below-->

CapacitorUpdater can be configured with these options:

| Prop | Type | Description | Default | Since |
| --- | --- | --- | --- | --- |
| **`appReadyTimeout`** | `number` | Configure the number of milliseconds the native plugin should wait before considering an update 'failed'. Only available for Android and iOS. | `10000 // (10 seconds)` |  |
| **`responseTimeout`** | `number` | Configure the number of seconds the native plugin should wait before considering an HTTP timeout. Applies to update checks and file downloads. Android caps each connect, read and write timeout at 600 seconds. These limits do not cap total download time. On iOS the request timeout also bounds the total download duration. Only available for Android and iOS. | `20 // (20 second)` |  |
| **`autoDeleteFailed`** | `boolean` | Configure whether the plugin should use automatically delete failed bundles. Only available for Android and iOS. | `true` |  |
| **`autoDeletePrevious`** | `boolean` | Configure whether the plugin should use automatically delete previous bundles after a successful update. Only available for Android and iOS. | `true` |  |
| **`autoUpdate`** | `boolean \| 'always' \| 'off' \| 'atBackground' \| 'atInstall' \| 'onLaunch' \| 'onlyDownload'` | Configure how the plugin checks for, downloads, and applies live updates. The plugin checks for updates when the app moves to the foreground. When {@link periodCheckDelay} is greater than 0, it also checks on a repeating timer while the app stays open. Boolean values keep their existing behavior: - `true`: Same as `"atBackground"`. - `false`: Same as `"off"`. String values merge the previous Auto Update and Direct Update configuration: - `"off"`: Disable automatic update checks. - `"atBackground"`: Check and download automatically on each foreground check, then apply the update the next time the app moves to background. - `"atInstall"`: Apply immediately only after a fresh install or native app store update; otherwise use `"atBackground"` behavior. - `"onLaunch"`: Apply immediately only when the app is brought to the foreground from a killed state (cold start). After that first check, fall back to `"atBackground"` behavior. - `"always"`: Check on every foreground transition and apply immediately whenever an update is available. - `"onlyDownload"`: Check and download automatically, emit `updateAvailable`, and never set the next bundle or apply an update automatically. Instant apply modes (`"atInstall"`, `"onLaunch"`, `"always"`) apply while the user is waiting. Upload with `npx @capgo/cli@latest bundle upload --delta` so only changed files download. A full zip upload slows the user experience. These modes require `autoSplashscreen: true` and `@capacitor/splash-screen` installed with `launchAutoHide: false`. Only available for Android and iOS. | `true` |  |
| **`resetWhenUpdate`** | `boolean` | Automatically delete previous downloaded bundles when a newer native app bundle is installed to the device. Setting this to false can broke the auto update flow if the user download from the store a native app bundle that is older than the current downloaded bundle. Upload will be prevented by channel setting downgrade_under_native. Only available for Android and iOS. | `true` |  |
| **`updateUrl`** | `string` | Configure the URL / endpoint to which update checks are sent. Only available for Android and iOS. | `https://plugin.capgo.app/updates` |  |
| **`channelUrl`** | `string` | Configure the URL / endpoint for channel operations. Only available for Android and iOS. | `https://plugin.capgo.app/channel_self` |  |
| **`statsUrl`** | `string` | Configure the URL / endpoint to which update statistics are sent. Only available for Android and iOS. Set to "" to disable stats reporting. Native stats include update lifecycle events, app health signals such as crashes, Android ANRs, low-memory exits, iOS memory warnings, and WebView health signals such as JavaScript errors, unhandled promise rejections, resource load failures, WebView renderer exits, unclean WebView restarts, app launch readiness timing, and WebView load milestones when available. Failed background update checks that never start a download (network errors, timeouts, non-2xx responses, unreadable payloads) are reported as `update_check_error` with `metadata.error` and optional `metadata.status_code`, not as `download_fail`. Self-hosted Capgo backends must allow the `update_check_error` stats action. On iOS, `cap copy` / `cap sync` automatically copies `capgo-webview-stats-bootstrap.js` into the native `public` folder and injects it into `<head>` (when `statsUrl` is not `""`) so entry-script resource failures are captured without native `WKUserScript` injection. Standalone or OTA web builds can also load `dist/webview-stats-bootstrap.js` before their entry script. | `https://plugin.capgo.app/stats` |  |
| **`publicKey`** | `string` | Configure the public key for end to end live update encryption Version 2. What it guarantees: a bundle can only be installed when its checksum and session key were produced with the matching private key. Capgo never holds that key, so Capgo cannot create, modify or decrypt an update for your app. It does NOT make the bundle unreadable to someone who has your app binary: the public key ships inside the app, and anyone holding the app can recover the session key and read the bundle. If you also need Capgo to be unable to find your app (and so its public key), use a Capgo app id that is not your store bundle id (`appId` in this plugin config) so the app is not identifiable from the dashboard. On iOS, `cap sync` compiles native decryption code (`AES.swift`, `RSA.swift`, `CapgoRawRsa.swift`) only when a non-empty `publicKey` is set in `capacitor.config`. Builds where the sync hook never ran (Capacitor 5, or no `cap sync`) keep it compiled. If a non-empty key reaches a build without it (for example `cap copy` after adding the key, or a key injected through a custom `instanceDescriptor`), every encrypted update is rejected: run `cap sync` and rebuild. Only available for Android and iOS. | `undefined` | 6.2.0 |
| **`version`** | `string` | Configure the current version of the app. This will be used for the first update request. If not set, the plugin will get the version from the native code. Only available for Android and iOS. | `undefined` | 4.17.48 |
| **`directUpdate`** | `boolean \| 'always' \| 'atInstall' \| 'onLaunch'` | Configure when the plugin should direct install updates. Only for autoUpdate mode. Instant apply (`atInstall`, `onLaunch`, `always`) should be uploaded with `--delta` so the update does not slow the user experience. A full zip, especially over 10MB, is relatively slow for users. These modes require `autoSplashscreen: true` and `@capacitor/splash-screen` installed with `launchAutoHide: false`. This flag makes the CLI upload delta in CI and ask for confirmation in local uploads. - false: Never do direct updates - atInstall: Same as `"atInstall"` for {@link autoUpdate} - onLaunch: Same as `"onLaunch"` for {@link autoUpdate} - always: Same as `"always"` for {@link autoUpdate} - true: (deprecated) Same as "always" for backward compatibility | `false` | 5.1.0 |
| **`autoSplashscreen`** | `boolean` | Automatically hide the splashscreen after instant apply updates finish, or when no update is needed. Required when using instant apply modes (`"atInstall"`, `"onLaunch"`, `"always"`), including the deprecated `directUpdate` values `"atInstall"`, `"onLaunch"`, `"always"`, and `true`. `@capacitor/splash-screen` must be installed and configured with `launchAutoHide: false`. This removes the need to manually listen for appReady events and call SplashScreen.hide(). On iOS, `cap sync` compiles the native splashscreen WebView bridge only when this option is `true` in `capacitor.config`. Builds where the sync hook never ran (Capacitor 5, or no `cap sync`) keep it compiled. If it is enabled at runtime in a build without it, the plugin logs an error and cannot hide the splashscreen: run `cap sync` and rebuild. Only available for Android and iOS. | `false` | 7.6.0 |
| **`autoSplashscreenLoader`** | `boolean` | Display a native loading indicator on top of the splashscreen while automatic direct updates are running. Only takes effect when {@link autoSplashscreen} is enabled. Requires the @capacitor/splash-screen plugin to be installed and configured with launchAutoHide: false. Only available for Android and iOS. | `false` | 7.19.0 |
| **`autoSplashscreenTimeout`** | `number` | Automatically hide the splashscreen after the specified number of milliseconds when using automatic direct updates. If the timeout elapses, the update continues to download in the background while the splashscreen is dismissed. Set to `0` (zero) to disable the timeout. If installation has not started when the timeout fires, the downloaded bundle is installed on the next background/launch. If installation has already started, the splashscreen still hides at the deadline while the reload and app-ready checks finish. This can briefly expose the previous page while the new bundle loads. Requires {@link autoSplashscreen} to be enabled. Only available for Android and iOS. | `10000 // (10 seconds)` | 7.19.0 |
| **`periodCheckDelay`** | `number` | Configure the interval in seconds for repeating update checks while the app stays open. Foreground checks still run when this is 0. Values below 600 are normalized to 600. Only available for Android and iOS. Cannot be less than 600 seconds (10 minutes). | `0 (disabled)` |  |
| **`localS3`** | `boolean` | Configure the CLI to use a local server for testing or self-hosted update server. | `undefined` | 4.17.48 |
| **`localHost`** | `string` | Configure the CLI to use a local server for testing or self-hosted update server. | `undefined` | 4.17.48 |
| **`localWebHost`** | `string` | Configure the CLI to use a local server for testing or self-hosted update server. | `undefined` | 4.17.48 |
| **`localSupa`** | `string` | Configure the CLI to use a local server for testing or self-hosted update server. | `undefined` | 4.17.48 |
| **`localSupaAnon`** | `string` | Configure the CLI to use a local server for testing. | `undefined` | 4.17.48 |
| **`localApi`** | `string` | Configure the CLI to use a local api for testing. | `undefined` | 6.3.3 |
| **`localApiFiles`** | `string` | Configure the CLI to use a local file api for testing. | `undefined` | 6.3.3 |
| **`allowModifyUrl`** | `boolean` | Allow the plugin to modify the updateUrl, statsUrl and channelUrl dynamically from the JavaScript side. On iOS, native URL mutation code is excluded from compilation by default and compiled in only when this option is set to `true` in `capacitor.config` before running `cap sync`. | `false` | 5.4.0 |
| **`allowHttpsToHttpRedirect`** | `boolean` | Allow the plugin to follow redirects from HTTPS to plain HTTP for its own network requests (update checks, stats, channel calls, and bundle/manifest downloads). Blocked by default so a redirect can never downgrade updater traffic to an unencrypted connection. Only enable this if your self-hosted update server or CDN must redirect to an HTTP URL. `httpsOnly` (default `true`) rejects every non-https URL and redirect hop regardless of this setting, so an HTTP redirect also needs `httpsOnly: false`. Direct HTTP URLs (for example `localApi` during development) are only allowed with `httpsOnly: false` as well. Only available for Android and iOS. | `false` | 8.52.0 |
| **`httpsOnly`** | `boolean` | Require https for every URL the plugin talks to: `updateUrl`, `statsUrl`, `channelUrl` (from config, persisted values and `setUpdateUrl` / `setStatsUrl` / `setChannelUrl`), bundle zip URLs, every manifest `download_url`, preview payload URLs and every redirect hop. When enabled it overrides `allowHttpsToHttpRedirect`. A non-https URL fails the call or download with `httpsOnly is enabled and <url> is not https`. Set to `false` only for local development servers (for example a plain-http `localApi` on loopback) or a self-hosted plain-http update server you control. Upgrading with a plain-http `updateUrl`, `statsUrl`, `channelUrl` or `allowHttpsToHttpRedirect: true` requires setting this to `false` explicitly. Only available for Android and iOS. | `true` | 8.54.0 |
| **`http3`** | `boolean` | Let bundle and manifest downloads use HTTP/3 when the server advertises it. Android 14+ (and Android 12 or 13 with the S extension at level 7) sends https downloads through the platform `HttpEngine`, which keeps the server's HTTP/3 support across app launches and falls back to HTTP/2 on its own when QUIC is blocked. Older Android versions keep the current HTTP/2 client. iOS marks download requests as HTTP/3 capable, and URLSession falls back to HTTP/2 when QUIC fails. Update checks, stats and channel calls are not affected. Set to `false` to stop preferring HTTP/3. Android then keeps downloads on the previous OkHttp client (HTTP/2 or HTTP/1.1). iOS no longer marks downloads as HTTP/3 capable, but URLSession can still pick HTTP/3 on its own if it already learned the server supports it, so `false` is not a hard HTTP/2 guarantee there. Only available for Android and iOS. | `true` | 8.55.0 |
| **`builtinMinimum`** | `boolean` | Refuse to download or install a bundle whose version is lower than the native app version (`version` config override, else `CFBundleShortVersionString` / `versionName`). This is the on-device counterpart of the Capgo channel setting "disable auto update under native" and protects against a replayed old update response rolling the app back below its store version. This is not strict semver validation: both versions are read as a numeric core, ignoring whitespace and `+build` metadata, cutting the prerelease at the first `-`, and taking the leading digits of the first three dot-separated parts (missing or non-numeric parts count as `0`, extra parts are ignored). So a `1.2.3-beta.1` bundle is accepted on native `1.2.3`, `1.2.preview` is read as `1.2.0`, and native `2.0.0.4` compares as `2.0.0`. Only a version that does not start with a digit (after whitespace is removed) skips the check. Rejections are reported as the `version_below_native` stat. Keep it off if you version web bundles independently of the native app (for example native `2.0.0` with bundle `1.4.7`), or if a preview container app loads other apps' bundles. Future-major default candidate: `true`. Only available for Android and iOS. | `false` | 8.54.0 |
| **`allowModifyAppId`** | `boolean` | Allow the plugin to modify the appId dynamically from the JavaScript side. On iOS, native appId mutation code is excluded from compilation by default and compiled in only when this option is set to `true` in `capacitor.config` before running `cap sync`. | `false` | 7.14.0 |
| **`allowManualBundleError`** | `boolean` | Allow marking bundles as errored from JavaScript while using manual update flows. When enabled, {@link CapacitorUpdaterPlugin.setBundleError} can change a bundle status to `error`. | `false` | 7.20.0 |
| **`allowPreview`** | `boolean` | Allow JavaScript to start a native preview session and temporarily request updates for another app id. This is intended for trusted container apps that implement Expo Go-style preview flows. On iOS, native preview session code (`PreviewSession.swift`) is excluded from compilation by default and compiled in only when this option is set to `true` in `capacitor.config` before running `cap sync`. Only available for Android and iOS. | `false` | 8.47.0 |
| **`persistCustomId`** | `boolean` | Persist the customId set through {@link CapacitorUpdaterPlugin.setCustomId} across app restarts. Calling `setCustomId({ customId: '' })` clears the saved value even when persistence is disabled. Only available for Android and iOS. | `false (will be true by default in a future major release v8.x.x)` | 7.17.3 |
| **`persistModifyUrl`** | `boolean` | Persist the updateUrl, statsUrl and channelUrl set through {@link CapacitorUpdaterPlugin.setUpdateUrl}, {@link CapacitorUpdaterPlugin.setStatsUrl} and {@link CapacitorUpdaterPlugin.setChannelUrl} across app restarts. Only available for Android and iOS. | `false` | 7.20.0 |
| **`allowSetDefaultChannel`** | `boolean` | Allow or disallow the {@link CapacitorUpdaterPlugin.setChannel} method to modify the defaultChannel. When set to `false`, calling `setChannel()` will return an error with code `disabled_by_config`. | `true` | 7.34.0 |
| **`persistDefaultChannelOnReinstall`** | `boolean` | Keep the default channel stored by {@link CapacitorUpdaterPlugin.setChannel} or refreshed by {@link CapacitorUpdaterPlugin.getChannel} when app data is restored into a new app install. `setChannel()` and a successful `getChannel()` still persist the selected channel across app restarts. When this option is `false`, native startup clears that persisted channel when it detects app data restored into a new installation. Native build cleanup clears the persisted channel only when `persistDefaultChannelOnReinstall` is `false`, `resetWhenUpdate` is `true`, and the native build version has changed. Only available for Android and iOS. | `true` | 8.51.0 |
| **`defaultChannel`** | `string` | Set the default channel for the app in the config. Case sensitive. This will setting will override the default channel set in the cloud, but will still respect overrides made in the cloud. This requires the channel to allow devices to self dissociate/associate in the channel settings. https://capgo.app/docs/public-api/channels/#channel-configuration-options | `undefined` | 5.5.0 |
| **`appId`** | `string` | Configure the app id for the app in the config. | `undefined` | 6.0.0 |
| **`keepUrlPathAfterReload`** | `boolean` | Configure the plugin to keep the URL path after a reload. WARNING: When a reload is triggered, 'window.history' will be cleared. | `false` | 6.8.0 |
| **`disableJSLogging`** | `boolean` | Disable the JavaScript logging of the plugin. if true, the plugin will not log to the JavaScript console. only the native log will be done | `false` | 7.3.0 |
| **`osLogging`** | `boolean` | Enable OS-level logging. When enabled, logs are written to the system log which can be inspected in production builds. - **iOS**: Uses os_log instead of Swift.print, logs accessible via Console.app or Instruments - **Android**: Logs to Logcat (android.util.Log) When set to false, system logging is disabled on both platforms (only JavaScript console logging will occur if enabled). This is useful for debugging production apps (App Store/TestFlight builds on iOS, or production APKs on Android). | `true` | 8.42.0 |
| **`shakeMenu`** | `boolean` | Enable the native preview menu gesture while a preview session is active. Outside preview sessions this preview menu is ignored, unless {@link PluginsConfig.CapacitorUpdater.allowShakeChannelSelector} is enabled. By default, `cap sync` strips the native gesture code on iOS and Android. Set this option to `true` to keep it, or use `keepShakeMenu: true` to enable it only at runtime. | `false` | 7.5.0 |
| **`keepShakeMenu`** | `boolean` | Keep the native gesture code on iOS and Android without enabling either menu at startup. Set this to `true` before running `cap sync` if you use `setShakeMenu` or `setShakeChannelSelector` to enable a menu at runtime. This takes precedence over `stripShakeMenu: true`. | `false` |  |
| **`stripShakeMenu`** | `boolean` | Strip native shake and three-finger pinch gestures during `cap sync`. Set this to `false` to keep the code, just like `keepShakeMenu: true`. If any of `shakeMenu`, `allowShakeChannelSelector`, `allowPreview` or `keepShakeMenu` is `true`, the code stays in the build even when this option is `true`. The Capacitor 5 CLI skips plugin sync hooks, so the `lts-v5` package ships with gesture support compiled in. These sync options have no effect on Capacitor 5. | `true` |  |
| **`shakeMenuGesture`** | `ShakeMenuGesture` | Choose which native gesture opens the preview/channel menu. This applies to both {@link PluginsConfig.CapacitorUpdater.shakeMenu} and {@link PluginsConfig.CapacitorUpdater.allowShakeChannelSelector}. Only available for Android and iOS. | `'shake'` | 8.48.0 |
| **`allowShakeChannelSelector`** | `boolean` | Enable the native menu gesture to show a channel selector menu for switching between update channels. If {@link PluginsConfig.CapacitorUpdater.shakeMenu} is also enabled while a preview session is active, the shake menu includes both preview actions and channel switching. The native gesture can be changed with {@link PluginsConfig.CapacitorUpdater.shakeMenuGesture}. By default, `cap sync` strips the native gesture code on iOS and Android. Set this option to `true` to keep it, or use `keepShakeMenu: true` to enable it only at runtime. Only available for Android and iOS. | `false` | 8.43.0 |
| **`nativeUpdatePrompt`** | `boolean` | When enabled, show a native dialog prompting the user to install a newer native app from the App Store or Play Store. The prompt appears when a live update is blocked because the device native app is too old, including backend `disable_auto_update_*` responses, `store_update_required`, and `breakingAvailable` / `majorAvailable` flows. Only available for Android and iOS. No-op on web. | `false` | 8.53.0 |
| **`nativeUpdatePromptTitle`** | `string` | Optional title for the native store update dialog shown when {@link PluginsConfig.CapacitorUpdater.nativeUpdatePrompt} is enabled. Only available for Android and iOS. | `"Update available"` | 8.53.0 |
| **`nativeUpdatePromptMessage`** | `string` | Optional message body for the native store update dialog shown when {@link PluginsConfig.CapacitorUpdater.nativeUpdatePrompt} is enabled. Only available for Android and iOS. | `A short message explaining that a newer native app is available in the store.` | 8.53.0 |
| **`nativeUpdatePromptUpdateButton`** | `string` | Optional label for the primary action button that opens the store or starts an in-app update on Android. Only available for Android and iOS. | `"Update"` | 8.53.0 |
| **`nativeUpdatePromptLaterButton`** | `string` | Optional label for the dismiss action on the native store update dialog. Only available for Android and iOS. | `"Not now"` | 8.53.0 |
| **`nativeUpdatePromptCountry`** | `string` | Optional ISO 3166-1 alpha-2 country filter. When set, the prompt is shown only when the device region matches one of the comma-separated country codes (for example `"US"` or `"US,CA"`). Only available for Android and iOS. | `undefined (show in all regions)` | 8.53.0 |
| **`nativeUpdatePromptOnStoreCheck`** | `boolean` | When {@link PluginsConfig.CapacitorUpdater.nativeUpdatePrompt} is enabled, also show the dialog when {@link CapacitorUpdaterPlugin.getAppUpdateInfo} reports that a store update is available. Only available for Android and iOS. | `false` | 8.53.0 |
| **`nativeUpdatePromptCooldownHours`** | `number` | Minimum hours between native update prompts for the same native app version. Also limited to once per app session. Only available for Android and iOS. | `24` | 8.53.0 |


</docgen-config>

## API Reference

<docgen-index>
<!--Auto-generated, do not edit by hand-->

- [`notifyAppReady`](#notifyappready)
- [`setUpdateUrl`](#setupdateurl)
- [`setStatsUrl`](#setstatsurl)
- [`setChannelUrl`](#setchannelurl)
- [`download`](#download)
- [`next`](#next)
- [`set`](#set)
- [`startPreviewSession`](#startpreviewsession)
- [`listPreviews`](#listpreviews)
- [`setPreview`](#setpreview)
- [`resetPreview`](#resetpreview)
- [`deletePreview`](#deletepreview)
- [`checkPreviewUpdate`](#checkpreviewupdate)
- [`updatePreview`](#updatepreview)
- [`delete`](#delete)
- [`setBundleError`](#setbundleerror)
- [`list`](#list)
- [`reset`](#reset)
- [`current`](#current)
- [`reload`](#reload)
- [`setMultiDelay`](#setmultidelay)
- [`cancelDelay`](#canceldelay)
- [`triggerUpdateCheck`](#triggerupdatecheck)
- [`getLatest`](#getlatest)
- [`getMissingBundleFiles`](#getmissingbundlefiles)
- [`getBundleDownloadSize`](#getbundledownloadsize)
- [`setChannel`](#setchannel)
- [`unsetChannel`](#unsetchannel)
- [`getChannel`](#getchannel)
- [`listChannels`](#listchannels)
- [`setCustomId`](#setcustomid)
- [`getBuiltinVersion`](#getbuiltinversion)
- [`getDeviceId`](#getdeviceid)
- [`getPluginVersion`](#getpluginversion)
- [`isAutoUpdateEnabled`](#isautoupdateenabled)
- [`removeAllListeners`](#removealllisteners)
- [`addListener('updaterEvent')`](#addlistenerupdaterevent)
- [`addListener('download')`](#addlistenerdownload)
- [`addListener('noNeedUpdate')`](#addlistenernoneedupdate)
- [`addListener('updateCheckResult')`](#addlistenerupdatecheckresult)
- [`addListener('updateAvailable')`](#addlistenerupdateavailable)
- [`addListener('downloadComplete')`](#addlistenerdownloadcomplete)
- [`addListener('breakingAvailable')`](#addlistenerbreakingavailable)
- [`addListener('majorAvailable')`](#addlistenermajoravailable)
- [`addListener('updateFailed')`](#addlistenerupdatefailed)
- [`addListener('set')`](#addlistenerset)
- [`addListener('setNext')`](#addlistenersetnext)
- [`addListener('downloadFailed')`](#addlistenerdownloadfailed)
- [`addListener('appReloaded')`](#addlistenerappreloaded)
- [`addListener('appReady')`](#addlistenerappready)
- [`addListener('channelPrivate')`](#addlistenerchannelprivate)
- [`addListener('onFlexibleUpdateStateChange')`](#addlisteneronflexibleupdatestatechange)
- [`isAutoUpdateAvailable`](#isautoupdateavailable)
- [`getNextBundle`](#getnextbundle)
- [`getFailedUpdate`](#getfailedupdate)
- [`setShakeMenu`](#setshakemenu)
- [`isShakeMenuEnabled`](#isshakemenuenabled)
- [`setShakeChannelSelector`](#setshakechannelselector)
- [`isShakeChannelSelectorEnabled`](#isshakechannelselectorenabled)
- [`getAppId`](#getappid)
- [`setAppId`](#setappid)
- [`getAppUpdateInfo`](#getappupdateinfo)
- [`openAppStore`](#openappstore)
- [`performImmediateUpdate`](#performimmediateupdate)
- [`startFlexibleUpdate`](#startflexibleupdate)
- [`completeFlexibleUpdate`](#completeflexibleupdate)

</docgen-index>

<docgen-api>
<!--Auto-generated, do not edit by hand-->

### notifyAppReady

```typescript
notifyAppReady() => Promise<AppReadyResult>
```

Notify the native layer that JavaScript initialized successfully.

**CRITICAL: You must call this method on every app launch to prevent automatic rollback.**

This is a simple notification to confirm that your bundle's JavaScript loaded and executed.
The native web server successfully served the bundle files and your JS runtime started.
That's all it checks - nothing more complex.

**What triggers rollback:**
- NOT calling this method within the timeout (default: 10 seconds)
- Complete JavaScript failure (bundle won't load at all)

**What does NOT trigger rollback:**
- Runtime errors after initialization (API failures, crashes, etc.)
- Network request failures
- Application logic errors

**IMPORTANT: Call this BEFORE any network requests.**
Don't wait for APIs, data loading, or async operations. Call it as soon as your
JavaScript bundle starts executing to confirm the bundle itself is valid.

Best practices:
- Call immediately in your app entry point (main.js, app component mount, etc.)
- Don't put it after network calls or heavy initialization
- Don't wrap it in try/catch with conditions
- Adjust {@link PluginsConfig.CapacitorUpdater.appReadyTimeout} if you need more time

**Returns**

`Promise<AppReadyResult>` — Always resolves successfully with current bundle info. This method never fails.


--------------------


### setUpdateUrl

```typescript
setUpdateUrl(options: UpdateUrl) => Promise<void>
```

Set the update URL for the app dynamically at runtime.

This overrides the {@link PluginsConfig.CapacitorUpdater.updateUrl} config value.
Requires {@link PluginsConfig.CapacitorUpdater.allowModifyUrl} to be set to `true`.

Use {@link PluginsConfig.CapacitorUpdater.persistModifyUrl} to persist this value across app restarts.
Otherwise, the URL will reset to the config value on next app launch.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `UpdateUrl` | Contains the URL to use for checking for updates. |

**Returns**

`Promise<void>` — Resolves when the URL is successfully updated.

**Since:** 5.4.0

**Throws:** {Error} If `allowModifyUrl` is false or if the operation fails.


--------------------


### setStatsUrl

```typescript
setStatsUrl(options: StatsUrl) => Promise<void>
```

Set the statistics URL for the app dynamically at runtime.

This overrides the {@link PluginsConfig.CapacitorUpdater.statsUrl} config value.
Requires {@link PluginsConfig.CapacitorUpdater.allowModifyUrl} to be set to `true`.

Pass an empty string to disable statistics gathering entirely.
Use {@link PluginsConfig.CapacitorUpdater.persistModifyUrl} to persist this value across app restarts.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `StatsUrl` | Contains the URL to use for sending statistics, or an empty string to disable. |

**Returns**

`Promise<void>` — Resolves when the URL is successfully updated.

**Since:** 5.4.0

**Throws:** {Error} If `allowModifyUrl` is false or if the operation fails.


--------------------


### setChannelUrl

```typescript
setChannelUrl(options: ChannelUrl) => Promise<void>
```

Set the channel URL for the app dynamically at runtime.

This overrides the {@link PluginsConfig.CapacitorUpdater.channelUrl} config value.
Requires {@link PluginsConfig.CapacitorUpdater.allowModifyUrl} to be set to `true`.

Use {@link PluginsConfig.CapacitorUpdater.persistModifyUrl} to persist this value across app restarts.
Otherwise, the URL will reset to the config value on next app launch.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `ChannelUrl` | Contains the URL to use for channel operations. |

**Returns**

`Promise<void>` — Resolves when the URL is successfully updated.

**Since:** 5.4.0

**Throws:** {Error} If `allowModifyUrl` is false or if the operation fails.


--------------------


### download

```typescript
download(options: DownloadOptions) => Promise<BundleInfo>
```

Download a new bundle from the provided URL for later installation.

The downloaded bundle is stored locally but not activated. To use it:
- Call {@link next} to set it for installation on next app backgrounding/restart
- Call {@link set} to activate it immediately (destroys current JavaScript context)

The URL should point to a zip file containing either:
- Your app files directly in the zip root, or
- A single folder containing all your app files

The bundle must include an `index.html` file at the root level.

For encrypted bundles, provide the `sessionKey` and `checksum` parameters.
For multi-file delta updates, provide the `manifest` array.

On Android, a rejection with code `DOWNLOAD_UNCONFIRMED` means the plugin
could not confirm the transfer status while waiting. The download may still
finish in the same process if Android loses track of the queued request
by name but continues observing the request by ID. For a timeout or
interruption of a non-preview manifest download, Android tries to cancel
the transfer. It may still finish after restart if the app exits before
cancellation takes effect. A `downloadFailed` event for the same version
may follow the rejection if Android confirms failure.

Check `list({ raw: true })` before retrying. The default list can omit
an in-progress manifest. A `downloading` row is still unresolved.
A completed manual download still requires
`next()` or `set()` to activate it.

**Android Background Runner note:** `@capacitor/background-runner` loads its
configured runner script from native APK assets. Live updates cannot replace
that runner script. Keep it stable across OTA updates and ship a native app
update when the runner code changes. When a bundle switch happens, Capacitor
Updater cancels and reschedules configured Background Runner WorkManager jobs
and syncs the bundled runner script into native `public/` storage when present.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `DownloadOptions` | The {@link DownloadOptions} for downloading a new bundle zip. |

**Returns**

`Promise<BundleInfo>` — The {@link BundleInfo} for the downloaded bundle.

**Throws:** {Error} If the download fails or the bundle is invalid.

**Example**

```ts
const bundle = await CapacitorUpdater.download({
  url: `https://example.com/versions/${version}/dist.zip`,
  version: version
});
// Bundle is downloaded but not active yet
await CapacitorUpdater.next({ id: bundle.id }); // Will activate on next background
```


--------------------


### next

```typescript
next(options: BundleId) => Promise<BundleInfo>
```

Set the next bundle to be activated when the app backgrounds or restarts.

This is the recommended way to apply updates as it doesn't interrupt the user's current session.
The bundle will be activated when:
- The app is backgrounded (user switches away), or
- The app is killed and relaunched, or
- {@link reload} is called manually

Unlike {@link set}, this method does NOT destroy the current JavaScript context immediately.
Your app continues running normally until one of the above events occurs.

Use {@link setMultiDelay} to add additional conditions before the update is applied.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `BundleId` | Contains the ID of the bundle to set as next. Use {@link BundleInfo.id} from a downloaded bundle. |

**Returns**

`Promise<BundleInfo>` — The {@link BundleInfo} for the specified bundle.

**Throws:** {Error} When there is no index.html file inside the bundle folder or the bundle doesn't exist.


--------------------


### set

```typescript
set(options: BundleId) => Promise<void>
```

Set the current bundle and immediately reloads the app.

**IMPORTANT: This is a terminal operation that destroys the current JavaScript context.**

When you call this method:
- The entire JavaScript context is immediately destroyed
- The app reloads from a different folder with different files
- NO code after this call will execute
- NO promises will resolve
- NO callbacks will fire
- Event listeners registered after this call are unreliable and may never fire

The reload happens automatically - you don't need to do anything else.
If you need to preserve state like the current URL path, use the {@link PluginsConfig.CapacitorUpdater.keepUrlPathAfterReload} config option.
For other state preservation needs, save your data before calling this method (e.g., to localStorage).

**Do not** try to execute additional logic after calling `set()` - it won't work as expected.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `BundleId` | A {@link BundleId} object containing the new bundle id to set as current. |

**Returns**

`Promise<void>` — A promise that will never resolve because the JavaScript context is destroyed.

**Throws:** {Error} When there is no index.html file inside the bundle folder.


--------------------


### startPreviewSession

```typescript
startPreviewSession(options?: StartPreviewSessionOptions | undefined) => Promise<void>
```

Start a temporary preview/testing session.

This stores the currently active bundle as the pending fallback, enables the
native shake menu, and makes the next applied bundle show a native notice
explaining that shaking the device can reload or leave the preview.
Requires {@link PluginsConfig.CapacitorUpdater.allowPreview} to be `true`.
When `appId` is provided, the preview session temporarily uses that app id
for update checks until the user leaves the preview. Native updater stats are
skipped while the preview session is active.

Use this before calling {@link set} for Expo Go-style preview flows.
Use {@link listPreviews}, {@link setPreview}, {@link resetPreview},
{@link deletePreview}, {@link checkPreviewUpdate}, and
{@link updatePreview} to manage saved local previews.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `StartPreviewSessionOptions \| undefined` | Optional preview session options. |

**Returns**

`Promise<void>` — Resolves when preview session state is prepared.

**Since:** 8.47.0


--------------------


### listPreviews

```typescript
listPreviews() => Promise<PreviewListResult>
```

Get every locally available preview bundle that was registered by
{@link startPreviewSession} and later applied with {@link set}.

This only returns previews whose bundles are still available locally. It is
safe to show this in a preview switcher or native debug menu.

**Returns**

`Promise<PreviewListResult>` — Locally available previews and current preview state.

**Since:** 8.49.0

**Throws:** {Error} If preview sessions are not enabled by config.


--------------------


### setPreview

```typescript
setPreview(options: BundleId) => Promise<void>
```

Switch to a locally available preview bundle and reload the WebView.

If the app is not already in a preview session, the current live bundle is
saved as the fallback so {@link resetPreview} or the native shake menu can
return to it later.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `BundleId` | A {@link BundleId} object containing the preview bundle ID. |

**Returns**

`Promise<void>` — Resolves once the preview switch is staged.

**Since:** 8.49.0

**Throws:** {Error} If preview sessions are disabled or the preview is not available locally.


--------------------


### resetPreview

```typescript
resetPreview() => Promise<void>
```

Leave the active preview session and reload the saved live bundle.

This does not delete any saved previews. Use {@link deletePreview} to remove
a preview from local storage.

**Returns**

`Promise<void>` — Resolves once the live bundle reload is staged.

**Since:** 8.49.0

**Throws:** {Error} If there is no preview fallback bundle available.


--------------------


### deletePreview

```typescript
deletePreview(options: BundleId) => Promise<DeletePreviewResult>
```

Delete a locally saved preview and its bundle when possible.

Active previews cannot be deleted until you switch away from them or call
{@link resetPreview}. If only the preview metadata can be removed, the
method still resolves with `deleted: false`.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `BundleId` | A {@link BundleId} object containing the preview bundle ID. |

**Returns**

`Promise<DeletePreviewResult>` — Whether the underlying bundle was deleted.

**Since:** 8.49.0

**Throws:** {Error} If preview sessions are disabled.


--------------------


### checkPreviewUpdate

```typescript
checkPreviewUpdate(options: BundleId) => Promise<PreviewUpdateResult>
```

Check whether a saved preview's payload URL points to a newer preview bundle.

Only previews started with a `payloadUrl` can be checked natively. Direct URL
previews can still be switched or deleted locally, but the updater does not
know where to check for newer versions.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `BundleId` | A {@link BundleId} object containing the preview bundle ID. |

**Returns**

`Promise<PreviewUpdateResult>` — Update status for the preview.

**Since:** 8.49.0

**Throws:** {Error} If preview sessions are disabled or the preview has no payload URL.


--------------------


### updatePreview

```typescript
updatePreview(options: BundleId) => Promise<PreviewUpdateResult>
```

Download the newest bundle for a saved preview payload URL.

If the preview being updated is active, the new bundle is applied and the
WebView reloads. Otherwise, the saved preview entry is moved to the newly
downloaded bundle and can be selected later with {@link setPreview}.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `BundleId` | A {@link BundleId} object containing the preview bundle ID. |

**Returns**

`Promise<PreviewUpdateResult>` — The update result and saved preview metadata.

**Since:** 8.49.0

**Throws:** {Error} If preview sessions are disabled or the preview cannot be updated.


--------------------


### delete

```typescript
delete(options: BundleId) => Promise<void>
```

Delete a bundle from local storage to free up disk space.

You cannot delete:
- The currently active bundle
- The `builtin` bundle (the version shipped with your app)
- The bundle set as `next` (call {@link next} with a different bundle first)

Use {@link list} to get all available bundle IDs.

**Note:** The bundle ID is NOT the same as the version name.
Use the `id` field from {@link BundleInfo}, not the `version` field.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `BundleId` | A {@link BundleId} object containing the bundle ID to delete. |

**Returns**

`Promise<void>` — Resolves when the bundle is successfully deleted.

**Throws:** {Error} If the bundle is currently in use or doesn't exist.


--------------------


### setBundleError

```typescript
setBundleError(options: BundleId) => Promise<BundleInfo>
```

Manually mark a bundle as failed/errored in manual update mode.

This is useful when you detect that a bundle has critical issues and want to prevent
it from being used again. The bundle status will be changed to `error` and the plugin
will avoid using this bundle in the future.

**Requirements:**
- {@link PluginsConfig.CapacitorUpdater.allowManualBundleError} must be set to `true`
- Only works in manual update mode (when autoUpdate is disabled)

Common use case: After downloading and testing a bundle, you discover it has critical
bugs and want to mark it as failed so it won't be retried.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `BundleId` | A {@link BundleId} object containing the bundle ID to mark as errored. |

**Returns**

`Promise<BundleInfo>` — The updated {@link BundleInfo} with status set to `error`.

**Since:** 7.20.0

**Throws:** {Error} When the bundle does not exist or `allowManualBundleError` is false.


--------------------


### list

```typescript
list(options?: ListOptions | undefined) => Promise<BundleListResult>
```

Get all locally downloaded bundles stored in your app.

This returns all bundles that have been downloaded and are available locally, including:
- The currently active bundle
- The `builtin` bundle (shipped with your app)
- Any downloaded bundles waiting to be activated
- Failed bundles (with `error` status)

Use this to:
- Check available disk space by counting bundles
- Delete old bundles with {@link delete}
- Monitor bundle download status

After `DOWNLOAD_UNCONFIRMED`, use `list({ raw: true })` to include downloads
that have no bundle directory yet. Avoid retrying while the status is
`downloading`. If Android cannot save the failure status to disk,
the current process can show `error` while the saved status is still
`downloading`. Check the raw list again after restart before retrying.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `ListOptions \| undefined` | The {@link ListOptions} for customizing the bundle list output. |

**Returns**

`Promise<BundleListResult>` — A promise containing the array of {@link BundleInfo} objects.

**Throws:** {Error} If the operation fails.


--------------------


### reset

```typescript
reset(options?: ResetOptions | undefined) => Promise<void>
```

Reset the app to a known good bundle.

This method helps recover from problematic updates by reverting to either:
- The `builtin` bundle (the original version shipped with your app to App Store/Play Store)
- The last successfully loaded bundle (most recent bundle that worked correctly)

**IMPORTANT: This triggers an immediate app reload, destroying the current JavaScript context.**
See {@link set} for details on the implications of this operation.

Use cases:
- Emergency recovery when an update causes critical issues
- Testing rollback functionality
- Providing users a "reset to factory" option

Android requests cancellation of pending downloads without waiting for it to finish. A successful
reset does not confirm that all downloads stopped. Once Android starts switching bundles, older
manifest downloads can no longer publish their results. If Android restores the previous bundle
after a failed switch, it also blocks unfinished manifest downloads started during the switch.
Restart any downloads you still need after the rollback.

On Android, a manifest download that finishes before cancellation but cannot publish its files
can still trigger `downloadFailed` after a successful reset. A download stopped by cancellation
may emit no event. Check that you still want the reported version before retrying it.

If the reset takes effect but Android cannot save the marker that prevents older manifest downloads
from resuming after a restart, the native plugin logs a warning and rejects the call with
`RESET_CANCELLATION_UNCONFIRMED`. This code reports the failed marker write, not the outcome of cancellation.
The reload may already have destroyed the calling JavaScript context, so do not rely on catching the
rejection. After reload, use `current()` to check the active bundle before retrying.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `ResetOptions \| undefined` |  |

**Returns**

`Promise<void>` — A promise that may never resolve because the app will be reloaded.

**Throws:** {Error} If the reset operation fails.


--------------------


### current

```typescript
current() => Promise<CurrentBundleResult>
```

Get information about the currently active bundle.

Returns:
- `bundle`: The currently active bundle information
- `native`: The version of the builtin bundle (the original app version from App/Play Store)

If no updates have been applied, `bundle.id` will be `"builtin"`, indicating the app
is running the original version shipped with the native app.

Use this to:
- Display the current version to users
- Check if an update is currently active
- Compare against available updates
- Log the active bundle for debugging

**Returns**

`Promise<CurrentBundleResult>` — A promise with the current bundle and native version info.

**Throws:** {Error} If the operation fails.


--------------------


### reload

```typescript
reload() => Promise<void>
```

Manually reload the app to apply a pending update.

This triggers the same reload behavior that happens automatically when the app backgrounds.
If you've called {@link next} to queue an update, calling `reload()` will apply it immediately.

**IMPORTANT: This destroys the current JavaScript context immediately.**
See {@link set} for details on the implications of this operation.

Common use cases:
- Applying an update immediately after download instead of waiting for backgrounding
- Providing a "Restart now" button to users after an update is ready
- Testing update flows during development

If no update is pending (no call to {@link next}), this simply reloads the current bundle.
If `builtinMinimum` rejects a pending bundle below the native version, that rejected pending
update is cleared from the queue if it is still queued, and the promise rejects with code
`VERSION_BELOW_NATIVE` and a message naming both versions. On Android, if committing the
preference removal fails, the rejected bundle may remain queued, `failed to clear pending
bundle from queue` is appended to the rejection message, and a subsequent `reload()` can
reject the same bundle again. Otherwise the current bundle remains unchanged, and a
subsequent `reload()` re-evaluates the queue (reloading the current bundle when no other
bundle is queued, or applying a newly queued bundle).

**Returns**

`Promise<void>` — A promise that may never resolve because the app will be reloaded.

**Throws:** {Error} If the reload operation fails.


--------------------


### setMultiDelay

```typescript
setMultiDelay(options: MultiDelayConditions) => Promise<void>
```

Configure conditions that must be met before a pending update is applied.

After calling {@link next} to queue an update, use this method to control when it gets applied.
By default, the update is installed only after **all** specified conditions are satisfied (`conditionMode: 'and'`).
Set `conditionMode` to `'or'` to apply the update as soon as **any** condition is met.

Available condition types:
- `background`: Wait until the app has spent more than the configured time in the background (see value formats below).
- `kill`: The condition clears on the next launch and can also clear during Android activity destruction; activity destruction does not prove that the app process ended. Automatic installation waits for the next background, because it runs from appMovedToBackground. Calling {@link reload} can apply the pending bundle immediately.
- `date`: Wait until a specific date/time (ISO 8601 format)
- `nativeVersion`: Wait until the native app is updated to a specific version

Condition value formats:
- `background`: Time in milliseconds in background must exceed this value before the condition can clear on return to foreground (e.g., `"300000"` for more than 5 minutes; exactly `300000` ms does not clear). Omit `value` or use `"0"` to clear after one background-and-return cycle; the update installs on the following background.
- `kill`: No value needed
- `date`: ISO 8601 date string (e.g., `"2025-12-31T23:59:59Z"`)
- `nativeVersion`: Version string (e.g., `"2.0.0"`)

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `MultiDelayConditions` | Contains the {@link MultiDelayConditions} array of conditions. |

**Returns**

`Promise<void>` — Resolves when the delay conditions are set.

**Since:** 4.3.0

**Throws:** {Error} If the operation fails or conditions are invalid.

**Example**

```ts
// Update after kill condition clears on launch AND background time exceeds 5 minutes
await CapacitorUpdater.setMultiDelay({
  conditionMode: 'or',
  delayConditions: [
    { kind: 'kill' },
    { kind: 'background', value: '300000' }
  ]
});
```

**Example**

```ts
// Update after a specific date
await CapacitorUpdater.setMultiDelay({
  delayConditions: [{ kind: 'date', value: '2025-12-31T23:59:59Z' }]
});
```

**Example**

```ts
// One background-and-return clears the condition; update installs on the next background
await CapacitorUpdater.setMultiDelay({
  delayConditions: [{ kind: 'background' }]
});
```


--------------------


### cancelDelay

```typescript
cancelDelay() => Promise<void>
```

Cancel all delay conditions and apply the pending update immediately.

If you've set delay conditions with {@link setMultiDelay}, this method clears them
and triggers the pending update to be applied on the next app background or restart.

This is useful when:
- User manually requests to update now (e.g., clicks "Update now" button)
- Your app detects it's a good time to update (e.g., user finished critical task)
- You want to override a time-based delay early

**Returns**

`Promise<void>` — Resolves when the delay conditions are cleared.

**Since:** 4.0.0

**Throws:** {Error} If the operation fails.


--------------------


### triggerUpdateCheck

```typescript
triggerUpdateCheck() => Promise<TriggerUpdateCheckResult>
```

Trigger the native auto-update check/download pipeline immediately.

This starts the same background update flow used when the app moves to the
foreground with auto-update enabled. It is useful for native integrations
such as a silent push notification asking the app to check for a Capgo
bundle without reimplementing the update protocol in JavaScript.

The promise resolves after the native background work has been queued, not
after the update has been downloaded or installed. Listen to updater events
such as `updateAvailable`, `downloadComplete`, `downloadFailed`, and
`noNeedUpdate` for the final result.

Native support is available on iOS and Android. On Web, this method returns
a result with `status: 'unavailable'`. Native platforms also return
`unavailable` when the native auto-update system is disabled.

**Returns**

`Promise<TriggerUpdateCheckResult>` — Whether a native update check was queued.


--------------------


### getLatest

```typescript
getLatest(options?: GetLatestOptions | undefined) => Promise<LatestVersion>
```

Check the update server for the latest available bundle version.

This queries your configured update URL (or Capgo backend) to see if a newer bundle
is available for download. It does NOT download the bundle automatically.

The response includes:
- `version`: The latest available version identifier
- `url`: Download URL for the bundle (if available)
- `breaking`: Whether this update is marked as incompatible (requires native app update)
- `message`: Optional message from the server
- `manifest`: File list for delta updates (if using multi-file downloads)

After receiving the latest version info, you can:
1. Compare it with your current version
2. Download it using {@link download}
3. Apply it using {@link next} or {@link set}

**Important: Handling "no new version available"**

When the device's current version matches the latest version on the server (i.e., the device is already
up-to-date), the server returns a 200 response with `error: "no_new_version_available"` and
`message: "No new version available"`. This is a normal, expected condition and resolves with
`kind: "up_to_date"` when the backend provides that classification.

You should check `kind` and `error` before attempting to download:

```typescript
const latest = await CapacitorUpdater.getLatest();
if (latest.kind === 'up_to_date') {
  console.log('Already up to date');
} else if (latest.kind === 'blocked') {
  console.log('Update is blocked:', latest.error);
} else if (latest.url) {
  // New version is available, proceed with download
}
```

In this scenario, the server:
- Logs the request with a "No new version available" message
- Sends a "noNew" stat action to track that the device checked for updates but was already current (done on the backend)

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `GetLatestOptions \| undefined` | Optional {@link GetLatestOptions} to specify which channel to check. |

**Returns**

`Promise<LatestVersion>` — Information about the latest available bundle version.

**Since:** 4.0.0

**Throws:** {Error} Throws for failed update checks or transport/request failures.


--------------------


### getMissingBundleFiles

```typescript
getMissingBundleFiles(options: GetMissingBundleFilesOptions) => Promise<GetMissingBundleFilesResult>
```

Return the manifest entries that still need to be downloaded for a partial update.

Pass the result from {@link getLatest} directly when it includes a `manifest`.
The native plugin compares each manifest entry with the files already available
in the builtin bundle, the local delta cache, and the current bundle. Entries that can be reused are
omitted from the returned `missing` list.

For encrypted manifests, pass the `sessionKey` returned by {@link getLatest} so
encrypted file hashes can be checked against local files.

```typescript
const latest = await CapacitorUpdater.getLatest();
const missing = await CapacitorUpdater.getMissingBundleFiles(latest);
```

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `GetMissingBundleFilesOptions` | A {@link GetMissingBundleFilesOptions} object, or a {@link LatestVersion} response containing `manifest`. |

**Returns**

`Promise<GetMissingBundleFilesResult>` — The manifest entries that require network download.

**Since:** 8.47.0

**Throws:** {Error} If the manifest is missing or invalid.


--------------------


### getBundleDownloadSize

```typescript
getBundleDownloadSize(options: GetBundleDownloadSizeOptions) => Promise<GetBundleDownloadSizeResult>
```

Estimate the download size for manifest entries before downloading them.

This method sends the provided manifest entries to the Capgo update endpoint
once and reads the stored manifest `file_size` metadata. It does not perform
per-file `HEAD` requests from the app.

Use this after {@link getMissingBundleFiles} to estimate only the files this
device still needs:

```typescript
const latest = await CapacitorUpdater.getLatest();
const missing = await CapacitorUpdater.getMissingBundleFiles(latest);
const size = await CapacitorUpdater.getBundleDownloadSize({
  version: latest.version,
  manifest: missing.missing,
});
```

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `GetBundleDownloadSizeOptions` | A {@link GetBundleDownloadSizeOptions} object containing manifest entries. |

**Returns**

`Promise<GetBundleDownloadSizeResult>` — Known byte totals and per-file size results.

**Since:** 8.47.0

**Throws:** {Error} If the manifest is missing or invalid.


--------------------


### setChannel

```typescript
setChannel(options: SetChannelOptions) => Promise<ChannelRes>
```

Assign this device to a specific update channel at runtime.

Channels allow you to distribute different bundle versions to different groups of users
(e.g., "production", "beta", "staging"). This method switches the device to a new channel.

**Device Override UI:** `setChannel()` validates the channel with the backend, then stores the
selected channel locally on the device for future app restarts. It does not create or update
a backend Device Override, so the device will not appear as overridden in the Capgo dashboard.
Only assignments created from the dashboard or the Public API are shown in the Device Override UI.

**Requirements:**
- The target channel must allow self-assignment (configured in your Capgo dashboard or backend)
- The backend may accept or reject the request based on channel settings

**When to use:**
- After the app is ready and the user has interacted (e.g., opted into beta program)
- To implement in-app channel switching (beta toggle, tester access, etc.)
- For user-driven channel changes

**When NOT to use:**
- At app boot/initialization - use {@link PluginsConfig.CapacitorUpdater.defaultChannel} config instead
- Before user interaction

**Important: Listen for the `channelPrivate` event**

When a user attempts to set a channel that doesn't allow device self-assignment, the method will
throw an error AND fire a {@link addListener}('channelPrivate') event. You should listen to this event
to provide appropriate feedback to users:

```typescript
CapacitorUpdater.addListener('channelPrivate', (data) => {
  console.warn(`Cannot access channel "${data.channel}": ${data.message}`);
  // Show user-friendly message
});
```

This sends a request to the Capgo backend to validate the specified channel, then stores the
channel locally on the device for future app restarts.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `SetChannelOptions` | The {@link SetChannelOptions} containing the channel name and optional auto-update trigger. |

**Returns**

`Promise<ChannelRes>` — Channel operation result with status and optional error/message.

**Since:** 4.7.0

**Throws:** {Error} If the channel doesn't exist or doesn't allow self-assignment.


--------------------


### unsetChannel

```typescript
unsetChannel(options: UnsetChannelOptions) => Promise<void>
```

Remove the plugin-managed local channel assignment and return to the default channel.

This clears only the channel stored locally by {@link setChannel}; it does not delete Dashboard or Public API Device Override records. After the local assignment is cleared, normal channel precedence applies:
- An existing Dashboard or Public API Device Override, if one exists
- The {@link PluginsConfig.CapacitorUpdater.defaultChannel} if configured, or
- Your backend default channel for this app

Use this when:
- Users opt out of beta/testing programs
- You want to reset a device to standard update distribution
- Testing channel switching behavior

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `UnsetChannelOptions` |  |

**Returns**

`Promise<void>` — Resolves when the channel is successfully unset.

**Since:** 4.7.0

**Throws:** {Error} If the operation fails.


--------------------


### getChannel

```typescript
getChannel() => Promise<GetChannelRes>
```

Get the current channel assigned to this device.

Returns information about:
- `channel`: The currently assigned channel name (if any)
- `allowSet`: Whether the channel allows self-assignment
- `status`: Operation status
- `error`/`message`: Additional information (if applicable)

Use this to:
- Display current channel to users (e.g., "You're on the Beta channel")
- Check if a device is on a specific channel before showing features
- Verify channel assignment after calling {@link setChannel}

On native platforms, a successful response with a device channel override also refreshes the
default channel used by update checks. Responses with `status: 'default'` are reported only and
are not persisted. This refresh is persisted across app restarts.

**Returns**

`Promise<GetChannelRes>` — The current channel information.

**Since:** 4.8.0

**Throws:** {Error} If the operation fails.


--------------------


### listChannels

```typescript
listChannels() => Promise<ListChannelsResult>
```

Get a list of all channels available for this device to self-assign to.

Only returns channels where `allow_self_set` is `true`. These are channels that
users can switch to using {@link setChannel} without backend administrator intervention.

Each channel includes:
- `id`: Unique channel identifier
- `name`: Human-readable channel name
- `public`: Whether the channel is publicly visible
- `allow_self_set`: Always `true` in results (filtered to only self-assignable channels)

Use this to:
- Build a channel selector UI for users (e.g., "Join Beta" button)
- Show available testing/preview channels
- Implement channel discovery features

**Returns**

`Promise<ListChannelsResult>` — List of channels the device can self-assign to.

**Since:** 7.5.0

**Throws:** {Error} If the operation fails or the request to the backend fails.


--------------------


### setCustomId

```typescript
setCustomId(options: SetCustomIdOptions) => Promise<void>
```

Set a custom identifier for this device.

This allows you to identify devices by your own custom ID (user ID, account ID, etc.)
instead of or in addition to the device's unique hardware ID. The custom ID is sent
to your update server and can be used for:
- Targeting specific users for updates
- Analytics and user tracking
- Debugging and support (correlating devices with users)
- A/B testing or feature flagging

**Persistence:**
- When {@link PluginsConfig.CapacitorUpdater.persistCustomId} is `true`, the ID persists across app restarts
- When `false`, the ID is only kept for the current session

**Clearing the custom ID:**
- Pass an empty string `""` to remove any stored custom ID, even when persistence is disabled

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `SetCustomIdOptions` | The {@link SetCustomIdOptions} containing the custom identifier string. |

**Returns**

`Promise<void>` — Resolves immediately (synchronous operation).

**Since:** 4.9.0

**Throws:** {Error} If the operation fails.


--------------------


### getBuiltinVersion

```typescript
getBuiltinVersion() => Promise<BuiltinVersion>
```

Get the builtin bundle version (the original version shipped with your native app).

This returns the version of the bundle that was included when the app was installed
from the App Store or Play Store. This is NOT the currently active bundle version -
use {@link current} for that.

Returns:
- The {@link PluginsConfig.CapacitorUpdater.version} config value if set, or
- The native app version from platform configs (package.json, Info.plist, build.gradle)

Use this to:
- Display the "factory" version to users
- Compare against downloaded bundle versions
- Determine if any updates have been applied
- Debugging version mismatches

**Returns**

`Promise<BuiltinVersion>` — The builtin bundle version string.

**Since:** 5.2.0


--------------------


### getDeviceId

```typescript
getDeviceId() => Promise<DeviceId>
```

Get the unique, privacy-friendly identifier for this device.

This ID is used to identify the device when communicating with update servers.
It's automatically generated and stored securely by the plugin.

**Privacy & Security characteristics:**
- Generated as a UUID (not based on hardware identifiers)
- Stored securely in platform-specific secure storage
- Android: mirrored into backup-restorable app preferences for reinstall restore
- iOS: Keychain with `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`
- Not synced to cloud (iOS)
- Follows Apple and Google privacy best practices
- Users can clear it via system settings (Android) or keychain access (iOS)

**Persistence:**
The device ID persists across app reinstalls to maintain consistent device identity
for update tracking and analytics when platform storage is preserved. On Android,
apps with custom backup rules must keep the plugin app preferences eligible for
backup/restore; disabling Android backup or clearing app data creates a new ID.

Use this to:
- Debug update delivery issues (check what ID the server sees)
- Implement device-specific features
- Correlate server logs with specific devices

**Returns**

`Promise<DeviceId>` — The unique device identifier string.

**Throws:** {Error} If the operation fails.


--------------------


### getPluginVersion

```typescript
getPluginVersion() => Promise<PluginVersion>
```

Get the version of the Capacitor Updater plugin installed in your app.

This returns the version of the native plugin code (Android/iOS), which is sent
to the update server with each request. This is NOT your app version or bundle version.

Use this to:
- Debug plugin-specific issues (when reporting bugs)
- Verify plugin installation and version
- Check compatibility with backend features
- Display in debug/about screens

**Returns**

`Promise<PluginVersion>` — The Capacitor Updater plugin version string.

**Throws:** {Error} If the operation fails.


--------------------


### isAutoUpdateEnabled

```typescript
isAutoUpdateEnabled() => Promise<AutoUpdateEnabled>
```

Check if automatic updates are currently enabled.

Returns `true` if {@link PluginsConfig.CapacitorUpdater.autoUpdate} is enabled,
meaning the plugin will automatically check for, download, and apply updates.

Returns `false` if in manual mode, where you control the update flow using
{@link getLatest}, {@link download}, {@link next}, and {@link set}.

Use this to:
- Determine which update flow your app is using
- Show/hide manual update UI based on mode
- Debug update behavior

**Returns**

`Promise<AutoUpdateEnabled>` — `true` if auto-update is enabled, `false` if in manual mode.

**Throws:** {Error} If the operation fails.


--------------------


### removeAllListeners

```typescript
removeAllListeners() => Promise<void>
```

Remove all event listeners registered for this plugin.

This unregisters all listeners added via {@link addListener} for all event types:
- `updaterEvent`
- `download`
- `noNeedUpdate`
- `updateCheckResult`
- `updateAvailable`
- `downloadComplete`
- `downloadFailed`
- `breakingAvailable` / `majorAvailable`
- `updateFailed`
- `appReloaded`
- `appReady`

Use this during cleanup (e.g., when unmounting components or closing screens)
to prevent memory leaks from lingering event listeners.

**Returns**

`Promise<void>` — Resolves when all listeners are removed.

**Since:** 1.0.0


--------------------


### addListener('updaterEvent')

```typescript
addListener(eventName: 'updaterEvent', listenerFunc: (event: UpdaterEvent) => void) => Promise<PluginListenerHandle>
```

Listen for every updater event with a single listener.

Each call receives `{ type, data }`: `type` is the event name (`download`, `updateAvailable`,
`downloadFailed`, `appReady`, ...) and `data` is the payload the matching legacy listener receives.
Some events are retained natively until a listener attaches: `set`, `appReady`, `noNeedUpdate`, and
`updateAvailable` from the automatic update when `autoUpdate` is `onlyDownload`. `updaterEvent` gets the
same retention. Do not rely on retention for an `updateAvailable` from a manual `download()` (iOS does not
retain it): register the listener before calling it.

The per-event listeners below are deprecated and will be removed in v9.

```typescript
CapacitorUpdater.addListener('updaterEvent', (event) => {
  switch (event.type) {
    case 'download':
      console.log('progress', event.data.percent);
      break;
    case 'downloadFailed':
      console.warn('download failed', event.data.version);
      break;
  }
});
```

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'updaterEvent'` |  |
| `listenerFunc` | `(event: UpdaterEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 8.53.0


--------------------


### addListener('download')

```typescript
addListener(eventName: 'download', listenerFunc: (state: DownloadEvent) => void) => Promise<PluginListenerHandle>
```

Listen for bundle download event in the App. Fires once a download has started, during downloading and when finished.
This will return you all download percent during the download

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'download'` |  |
| `listenerFunc` | `(state: DownloadEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 2.0.11


--------------------


### addListener('noNeedUpdate')

```typescript
addListener(eventName: 'noNeedUpdate', listenerFunc: (state: NoNeedEvent) => void) => Promise<PluginListenerHandle>
```

Listen for no need to update event, useful when you want force check every time the app is launched

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'noNeedUpdate'` |  |
| `listenerFunc` | `(state: NoNeedEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 4.0.0


--------------------


### addListener('updateCheckResult')

```typescript
addListener(eventName: 'updateCheckResult', listenerFunc: (state: UpdateCheckResultEvent) => void) => Promise<PluginListenerHandle>
```

Listen for update check results before the updater decides whether to download.
The backend can classify the UpdateCheckResultEvent payload as `up_to_date`, `blocked`, or `failed`.

This event is emitted alongside legacy events. For `up_to_date` and `blocked`, it is emitted before
`noNeedUpdate` and does not emit `downloadFailed`. For `failed`, it is emitted before the legacy
`downloadFailed` event; native code also sends an `update_check_error` stat (with error metadata)
instead of `download_fail`, because no bundle download was attempted.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'updateCheckResult'` |  |
| `listenerFunc` | `(state: UpdateCheckResultEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 8.45.11


--------------------


### addListener('updateAvailable')

```typescript
addListener(eventName: 'updateAvailable', listenerFunc: (state: UpdateAvailableEvent) => void) => Promise<PluginListenerHandle>
```

Listen for available update event, useful when you want to force check every time the app is launched

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'updateAvailable'` |  |
| `listenerFunc` | `(state: UpdateAvailableEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 4.0.0


--------------------


### addListener('downloadComplete')

```typescript
addListener(eventName: 'downloadComplete', listenerFunc: (state: DownloadCompleteEvent) => void) => Promise<PluginListenerHandle>
```

Listen for downloadComplete events.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'downloadComplete'` |  |
| `listenerFunc` | `(state: DownloadCompleteEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 4.0.0


--------------------


### addListener('breakingAvailable')

```typescript
addListener(eventName: 'breakingAvailable', listenerFunc: (state: BreakingAvailableEvent) => void) => Promise<PluginListenerHandle>
```

Listen for breaking update events when the backend flags an update as incompatible with the current app.
Emits the same payload as the legacy `majorAvailable` listener.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'breakingAvailable'` |  |
| `listenerFunc` | `(state: MajorAvailableEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 7.22.0


--------------------


### addListener('majorAvailable')

```typescript
addListener(eventName: 'majorAvailable', listenerFunc: (state: MajorAvailableEvent) => void) => Promise<PluginListenerHandle>
```

Listen for Major update event in the App, let you know when major update is blocked by setting disableAutoUpdateBreaking

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'majorAvailable'` |  |
| `listenerFunc` | `(state: MajorAvailableEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 2.3.0


--------------------


### addListener('updateFailed')

```typescript
addListener(eventName: 'updateFailed', listenerFunc: (state: UpdateFailedEvent) => void) => Promise<PluginListenerHandle>
```

Listen for update fail event in the App, let you know when update has fail to install at next app start

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'updateFailed'` |  |
| `listenerFunc` | `(state: UpdateFailedEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 2.3.0


--------------------


### addListener('set')

```typescript
addListener(eventName: 'set', listenerFunc: (state: SetEvent) => void) => Promise<PluginListenerHandle>
```

Listen for set event in the App, let you know when a bundle has been applied successfully.
This event is retained natively until JavaScript consumes it, so if the app reloads before your
listener is attached, the last pending `set` event is delivered once the listener subscribes.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'set'` |  |
| `listenerFunc` | `(state: SetEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 8.43.12


--------------------


### addListener('setNext')

```typescript
addListener(eventName: 'setNext', listenerFunc: (state: SetNextEvent) => void) => Promise<PluginListenerHandle>
```

Listen for set next event in the App, let you know when a bundle is queued as the next bundle to install.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'setNext'` |  |
| `listenerFunc` | `(state: SetNextEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 6.14.0


--------------------


### addListener('downloadFailed')

```typescript
addListener(eventName: 'downloadFailed', listenerFunc: (state: DownloadFailedEvent) => void) => Promise<PluginListenerHandle>
```

Listen for download fail event in the App, let you know when a bundle download has failed

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'downloadFailed'` |  |
| `listenerFunc` | `(state: DownloadFailedEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 4.0.0


--------------------


### addListener('appReloaded')

```typescript
addListener(eventName: 'appReloaded', listenerFunc: () => void) => Promise<PluginListenerHandle>
```

Listen for reload event in the App, let you know when reload has happened

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'appReloaded'` |  |
| `listenerFunc` | `() => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 4.3.0


--------------------


### addListener('appReady')

```typescript
addListener(eventName: 'appReady', listenerFunc: (state: AppReadyEvent) => void) => Promise<PluginListenerHandle>
```

Listen for app ready event in the App, let you know when app is ready to use.
This event is retained natively until JavaScript consumes it, so it can still be delivered after
a reload even if the listener is attached later in app startup.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'appReady'` |  |
| `listenerFunc` | `(state: AppReadyEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 5.1.0


--------------------


### addListener('channelPrivate')

```typescript
addListener(eventName: 'channelPrivate', listenerFunc: (state: ChannelPrivateEvent) => void) => Promise<PluginListenerHandle>
```

Listen for channel private event, fired when attempting to set a channel that doesn't allow device self-assignment.

This event is useful for:
- Informing users they don't have permission to switch to a specific channel
- Implementing custom error handling for channel restrictions
- Logging unauthorized channel access attempts

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'channelPrivate'` |  |
| `listenerFunc` | `(state: ChannelPrivateEvent) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 7.34.0


--------------------


### addListener('onFlexibleUpdateStateChange')

```typescript
addListener(eventName: 'onFlexibleUpdateStateChange', listenerFunc: (state: FlexibleUpdateState) => void) => Promise<PluginListenerHandle>
```

Listen for flexible update state changes on Android.

This event fires during the flexible update download process, providing:
- Download progress (bytes downloaded / total bytes)
- Installation status changes

**Install status values:**
- `UNKNOWN` (0): Unknown status
- `PENDING` (1): Download pending
- `DOWNLOADING` (2): Download in progress
- `INSTALLING` (3): Installing the update
- `INSTALLED` (4): Update installed (app restart needed)
- `FAILED` (5): Update failed
- `CANCELED` (6): Update was canceled
- `DOWNLOADED` (11): Download complete, ready to install

When status is `DOWNLOADED`, you should prompt the user and call
{@link completeFlexibleUpdate} to finish the installation.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `eventName` | `'onFlexibleUpdateStateChange'` |  |
| `listenerFunc` | `(state: FlexibleUpdateState) => void` |  |

**Returns**

`Promise<PluginListenerHandle>`

**Since:** 8.0.0


--------------------


### isAutoUpdateAvailable

```typescript
isAutoUpdateAvailable() => Promise<AutoUpdateAvailable>
```

Check if the auto-update feature is available (not disabled by custom server configuration).

Returns `false` when a custom `updateUrl` is configured, as this typically indicates
you're using a self-hosted update server that may not support all auto-update features.

Returns `true` when using the default Capgo backend or when the feature is available.

This is different from {@link isAutoUpdateEnabled}:
- `isAutoUpdateEnabled()`: Checks if auto-update MODE is turned on/off
- `isAutoUpdateAvailable()`: Checks if auto-update is SUPPORTED with your current configuration

**Returns**

`Promise<AutoUpdateAvailable>` — `false` when custom updateUrl is set, `true` otherwise.

**Throws:** {Error} If the operation fails.


--------------------


### getNextBundle

```typescript
getNextBundle() => Promise<BundleInfo | null>
```

Get information about the bundle queued to be activated on next reload.

Returns:
- {@link BundleInfo} object if a bundle has been queued via {@link next}
- `null` if no update is pending

This is useful to:
- Check if an update is waiting to be applied
- Display "Update pending" status to users
- Show version info of the queued update
- Decide whether to show a "Restart to update" prompt

The queued bundle will be activated when:
- The app is backgrounded (default behavior)
- The app is killed and restarted
- {@link reload} is called manually
- Delay conditions set by {@link setMultiDelay} are met

**Returns**

`Promise<BundleInfo | null>` — The pending bundle info, or `null` if none is queued.

**Since:** 6.8.0

**Throws:** {Error} If the operation fails.


--------------------


### getFailedUpdate

```typescript
getFailedUpdate() => Promise<UpdateFailedEvent | null>
```

Retrieve information about the most recent bundle that failed to load.

When a bundle fails to load (e.g., JavaScript errors prevent initialization, missing files),
the plugin automatically rolls back and stores information about the failure. This method
retrieves that failure information.

**IMPORTANT: The stored value is cleared after being retrieved once.**
Calling this method multiple times will only return the failure info on the first call,
then `null` on subsequent calls until another failure occurs.

Returns:
- {@link UpdateFailedEvent} with bundle info if a failure was recorded
- `null` if no failure has occurred or if it was already retrieved

Use this to:
- Show users why an update failed
- Log failure information for debugging
- Implement custom error handling/reporting
- Display rollback notifications

**Returns**

`Promise<UpdateFailedEvent | null>` — The failed update info (cleared after first retrieval), or `null`.

**Since:** 7.22.0

**Throws:** {Error} If the operation fails.


--------------------


### setShakeMenu

```typescript
setShakeMenu(options: SetShakeMenuOptions) => Promise<void>
```

Enable or disable the native preview menu gesture.

During preview sessions, users can use the configured native gesture to:
- Reload the current preview
- Leave the test app and return to the fallback bundle
- Switch update channel, when {@link PluginsConfig.CapacitorUpdater.allowShakeChannelSelector} is also enabled

Outside preview sessions, this preview menu is ignored. The channel selector can still be
shown outside preview sessions when {@link PluginsConfig.CapacitorUpdater.allowShakeChannelSelector} is enabled.

**Important:** Disable this in production builds or only enable for internal testers.

This can also be configured via {@link PluginsConfig.CapacitorUpdater.shakeMenu}.
The native gesture is configured via {@link PluginsConfig.CapacitorUpdater.shakeMenuGesture}.

Resolution means the plugin handled the request. If `cap sync` stripped the gesture code, the plugin
warns and leaves the menu disabled. Use {@link isShakeMenuEnabled} to confirm the current state.
To enable it at runtime, set `keepShakeMenu: true` or `stripShakeMenu: false`, run `cap sync` and rebuild.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `SetShakeMenuOptions` |  |

**Returns**

`Promise<void>` — Resolves when the plugin has handled the request.

**Since:** 7.5.0

**Throws:** {Error} If the operation fails.


--------------------


### isShakeMenuEnabled

```typescript
isShakeMenuEnabled() => Promise<ShakeMenuEnabled>
```

Check if the native preview menu gesture is currently enabled.

Returns the current state of the shake menu feature that can be toggled via
{@link setShakeMenu} or configured via {@link PluginsConfig.CapacitorUpdater.shakeMenu}.
If `cap sync` stripped the gesture code, this call warns and returns `enabled: false` with the gesture.

Use this to:
- Check if debug features are enabled
- Show/hide debug settings UI
- Verify configuration during testing

If native gestures were stripped at sync, this logs a warning and returns `enabled: false`.

**Returns**

`Promise<ShakeMenuEnabled>` — Object with the current enabled state and gesture.

**Since:** 7.5.0

**Throws:** {Error} If the operation fails.


--------------------


### setShakeChannelSelector

```typescript
setShakeChannelSelector(options: SetShakeChannelSelectorOptions) => Promise<void>
```

Enable or disable the channel selector menu gesture at runtime.

When enabled, the configured native gesture can show a channel selector, including outside preview sessions.
If {@link setShakeMenu} is also enabled while a preview session is active, the shake menu includes
both preview actions and channel switching.

This can also be configured via {@link PluginsConfig.CapacitorUpdater.allowShakeChannelSelector}.
The native gesture is configured via {@link PluginsConfig.CapacitorUpdater.shakeMenuGesture}.

Resolution means the plugin handled the request. If `cap sync` stripped the gesture code, the plugin
warns and leaves the menu disabled. Use {@link isShakeChannelSelectorEnabled} to confirm the current state.
To enable it at runtime, set `keepShakeMenu: true` or `stripShakeMenu: false`, run `cap sync` and rebuild.

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `SetShakeChannelSelectorOptions` |  |

**Returns**

`Promise<void>` — Resolves when the plugin has handled the request.

**Since:** 8.43.0

**Throws:** {Error} If the operation fails.


--------------------


### isShakeChannelSelectorEnabled

```typescript
isShakeChannelSelectorEnabled() => Promise<ShakeChannelSelectorEnabled>
```

Check if the shake channel selector is currently enabled.

Returns the current state of the shake channel selector feature that can be toggled via
{@link setShakeChannelSelector} or configured via {@link PluginsConfig.CapacitorUpdater.allowShakeChannelSelector}.

**Returns**

`Promise<ShakeChannelSelectorEnabled>` — Object with `enabled: true` or `enabled: false`.

**Since:** 8.43.0

**Throws:** {Error} If the operation fails.


--------------------


### getAppId

```typescript
getAppId() => Promise<GetAppIdRes>
```

Get the currently configured App ID used for update server communication.

Returns the App ID that identifies this app to the update server. This can be:
- The value set via {@link setAppId}, or
- The {@link PluginsConfig.CapacitorUpdater.appId} config value, or
- The default app identifier from your native app configuration

Use this to:
- Verify which App ID is being used for updates
- Debug update delivery issues
- Display app configuration in debug screens
- Confirm App ID after calling {@link setAppId}

**Returns**

`Promise<GetAppIdRes>` — Object containing the current `appId` string.

**Since:** 7.14.0

**Throws:** {Error} If the operation fails.


--------------------


### setAppId

```typescript
setAppId(options: SetAppIdOptions) => Promise<void>
```

Dynamically change the App ID used for update server communication.

This overrides the App ID used to identify your app to the update server, allowing you
to switch between different app configurations at runtime (e.g., production vs staging
app IDs, or multi-tenant configurations).

**Requirements:**
- {@link PluginsConfig.CapacitorUpdater.allowModifyAppId} must be set to `true`

**Important considerations:**
- Changing the App ID will affect which updates this device receives
- The new App ID must exist on your update server
- This is primarily for advanced use cases (multi-tenancy, environment switching)
- Most apps should use the config-based {@link PluginsConfig.CapacitorUpdater.appId} instead

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `SetAppIdOptions` |  |

**Returns**

`Promise<void>` — Resolves when the App ID is successfully changed.

**Since:** 7.14.0

**Throws:** {Error} If `allowModifyAppId` is false or the operation fails.


--------------------


### getAppUpdateInfo

```typescript
getAppUpdateInfo(options?: GetAppUpdateInfoOptions | undefined) => Promise<AppUpdateInfo>
```

Get information about the app's availability in the App Store or Play Store.

This method checks the native app stores to see if a newer version of the app
is available for download. This is different from Capgo's OTA updates - this
checks for native app updates that require going through the app stores.

**Platform differences:**
- **Android**: Uses Play Store's In-App Updates API for accurate update information
- **iOS**: Queries the App Store lookup API (requires country code for accurate results)

**Returns information about:**
- Current installed version
- Available version in the store (if any)
- Whether an update is available
- Update priority (Android only)
- Whether immediate/flexible updates are allowed (Android only)

Use this to:
- Check if users need to update from the app store
- Show "Update Available" prompts for native updates
- Implement version gating (require minimum native version)
- Combine with Capgo OTA updates for a complete update strategy

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `GetAppUpdateInfoOptions \| undefined` | Optional {@link GetAppUpdateInfoOptions} with country code for iOS. |

**Returns**

`Promise<AppUpdateInfo>` — Information about the current and available app versions.

**Since:** 8.0.0

**Throws:** {Error} If the operation fails or store information is unavailable.


--------------------


### openAppStore

```typescript
openAppStore(options?: OpenAppStoreOptions | undefined) => Promise<void>
```

Open the app's page in the App Store or Play Store.

This navigates the user to your app's store listing where they can manually
update the app. Use this as a fallback when in-app updates are not available
or when the user needs to update on iOS.

**Platform behavior:**
- **Android**: Opens Play Store to the app's page
- **iOS**: Opens App Store to the app's page

**Customization options:**
- `appId`: Specify a custom App Store ID (iOS) - useful for opening a different app's page
- `packageName`: Specify a custom package name (Android) - useful for opening a different app's page

**Parameters**

| Name | Type | Description |
| --- | --- | --- |
| `options` | `OpenAppStoreOptions \| undefined` | Optional {@link OpenAppStoreOptions} to customize which app's store page to open. |

**Returns**

`Promise<void>` — Resolves when the store is opened.

**Since:** 8.0.0

**Throws:** {Error} If the store cannot be opened.


--------------------


### performImmediateUpdate

```typescript
performImmediateUpdate() => Promise<AppUpdateResult>
```

Perform an immediate in-app update on Android.

This triggers Google Play's immediate update flow, which:
1. Shows a full-screen update UI
2. Downloads and installs the update
3. Restarts the app automatically

The user cannot continue using the app until the update is complete.
This is ideal for critical updates that must be installed immediately.

**Requirements:**
- Android only (throws error on iOS)
- An update must be available (check with {@link getAppUpdateInfo} first)
- The update must allow immediate updates (`immediateUpdateAllowed: true`)

**User experience:**
- Full-screen blocking UI
- Progress shown during download
- App automatically restarts after installation

**Returns**

`Promise<AppUpdateResult>` — Result indicating success, cancellation, or failure.

**Since:** 8.0.0

**Throws:** {Error} If not on Android, no update is available, or immediate updates not allowed.


--------------------


### startFlexibleUpdate

```typescript
startFlexibleUpdate() => Promise<AppUpdateResult>
```

Start a flexible in-app update on Android.

This triggers Google Play's flexible update flow, which:
1. Downloads the update in the background
2. Allows the user to continue using the app
3. Notifies when download is complete
4. Requires calling {@link completeFlexibleUpdate} to install

Monitor the download progress using the `onFlexibleUpdateStateChange` listener.

**Requirements:**
- Android only (throws error on iOS)
- An update must be available (check with {@link getAppUpdateInfo} first)
- The update must allow flexible updates (`flexibleUpdateAllowed: true`)

**Typical flow:**
1. Call `startFlexibleUpdate()` to begin download
2. Listen to `onFlexibleUpdateStateChange` for progress
3. When status is `DOWNLOADED`, prompt user to restart
4. Call `completeFlexibleUpdate()` to install and restart

**Returns**

`Promise<AppUpdateResult>` — Result indicating the update was started, cancelled, or failed.

**Since:** 8.0.0

**Throws:** {Error} If not on Android, no update is available, or flexible updates not allowed.


--------------------


### completeFlexibleUpdate

```typescript
completeFlexibleUpdate() => Promise<void>
```

Complete a flexible in-app update on Android.

After a flexible update has been downloaded (status `DOWNLOADED` in
`onFlexibleUpdateStateChange`), call this method to install the update
and restart the app.

**Important:** This will immediately restart the app. Make sure to:
- Save any user data before calling
- Prompt the user before restarting
- Only call when the download status is `DOWNLOADED`

**Returns**

`Promise<void>` — Resolves when the update installation begins (app will restart).

**Since:** 8.0.0

**Throws:** {Error} If not on Android or no downloaded update is pending.


--------------------


</docgen-api>
