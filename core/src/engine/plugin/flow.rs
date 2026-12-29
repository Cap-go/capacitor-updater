//! Plugin load, app lifecycle and the auto-update cycle.

use crate::sync::LockRecover;
use std::time::{Duration, Instant};

use serde_json::{json, Map, Value};

use super::{hooks, keys, DelaySource, PluginConfig, DOWNLOAD_STUCK_TIMEOUT, OBSOLETE_DELETE_PACING};
use crate::bundle::{BundleInfo, ID_BUILTIN};
use crate::engine::download::DownloadRequest;
use crate::engine::Engine;
use crate::error::CoreResult;
use crate::host::HostLog;
use crate::policy;

/// How one update cycle ends (`endBackGroundTaskWithNotif`).
pub(crate) struct CycleEnd<'a> {
    pub message: &'a str,
    pub latest_version: &'a str,
    pub current: &'a BundleInfo,
    pub error: bool,
    pub planned_direct_update: bool,
    pub send_stats: bool,
    pub notify_no_need_update: bool,
    /// Version the failure stat is about (defaults to the current bundle).
    pub stat_version: Option<&'a str>,
}

impl<'a> CycleEnd<'a> {
    pub fn new(message: &'a str, latest_version: &'a str, current: &'a BundleInfo, error: bool, planned: bool) -> Self {
        Self {
            message,
            latest_version,
            current,
            error,
            planned_direct_update: planned,
            send_stats: true,
            notify_no_need_update: true,
            stat_version: None,
        }
    }
}

fn is_http_url(value: &str) -> bool {
    url::Url::parse(value)
        .map(|url| matches!(url.scheme(), "http" | "https") && url.host().is_some())
        .unwrap_or(false)
}

fn text(object: &Map<String, Value>, key: &str) -> Option<String> {
    object
        .get(key)
        .filter(|value| !value.is_null())
        .map(|value| value.as_str().map_or_else(|| value.to_string(), str::to_string))
}

enum QueueNextOutcome {
    Queued,
    PreservedAppQueue,
    AlreadyActive,
    Failed,
}

enum InstallAttempt {
    Installed,
    NoWork,
    Failed { id: String, next_gen: u64 },
}

impl Engine {
    // ---- load --------------------------------------------------------------------------------

    pub(crate) fn load_plugin(&self, input: &Value) -> CoreResult<Value> {
        let config_json = input.get("config").cloned().unwrap_or(Value::Null);
        let native = input.get("native").cloned().unwrap_or(Value::Null);
        let (config, warnings) = PluginConfig::from_json(&config_json, &native);
        for warning in warnings {
            self.host.error(warning);
        }
        let launched_in_background = native.get("inBackground").and_then(Value::as_bool).unwrap_or(false);
        let object = config_json.as_object().cloned().unwrap_or_default();
        {
            let mut state = self.plugin_state();
            state.config = config.clone();
            state.shake_menu_enabled = config.shake_menu;
            state.shake_channel_selector_enabled = config.allow_shake_channel_selector;
            state.shake_menu_gesture = config.shake_menu_gesture.clone();
            state.launch_started_at_ms = super::now_ms();
            state.in_background = launched_in_background;
            state.foreground_handled = false;
            state.loaded = true;
        }
        self.mark_cleanup(false);

        // Endpoints, keys and HTTP settings (persisted URL overrides when allowed).
        let persisted = |key: &str| {
            if config.persist_modify_url {
                self.kv_text(key)
            } else {
                None
            }
        };
        let mut runtime = Map::new();
        if let Some(app_id) = text(&object, "appId").filter(|app_id| !app_id.is_empty()) {
            runtime.insert("appId".into(), json!(app_id));
        }
        if self.config().app_id.is_empty() && !runtime.contains_key("appId") {
            // Its own code: hosts stop the app only on this and an invalid public key.
            return Err(crate::error::CoreError::new(
                "missing_app_id",
                "appId is missing in capacitor.config.json or plugin config, and cannot be retrieved from the native app, please add it globally or in the plugin config",
            ));
        }
        runtime.insert(
            "updateUrl".into(),
            json!(persisted(keys::UPDATE_URL)
                .or_else(|| text(&object, "updateUrl"))
                .unwrap_or_else(|| super::DEFAULT_UPDATE_URL.into())),
        );
        runtime.insert(
            "statsUrl".into(),
            json!(persisted(keys::STATS_URL)
                .or_else(|| text(&object, "statsUrl"))
                .unwrap_or_else(|| super::DEFAULT_STATS_URL.into())),
        );
        runtime.insert(
            "channelUrl".into(),
            json!(persisted(keys::CHANNEL_URL)
                .or_else(|| text(&object, "channelUrl"))
                .unwrap_or_else(|| super::DEFAULT_CHANNEL_URL.into())),
        );
        runtime.insert(
            "publicKey".into(),
            json!(text(&object, "publicKey").unwrap_or_default()),
        );
        let response_timeout = super::object_i64(&object, "responseTimeout", 20);
        runtime.insert(
            "timeoutMs".into(),
            json!(crate::engine::config::response_timeout_to_ms(response_timeout)),
        );
        runtime.insert(
            "allowHttpsToHttpRedirect".into(),
            json!(super::object_bool(&object, "allowHttpsToHttpRedirect", false)),
        );
        runtime.insert("httpsOnly".into(), json!(config.https_only));
        runtime.insert("builtinMinimum".into(), json!(config.builtin_minimum));
        runtime.insert("http3".into(), json!(config.http3));
        runtime.insert("encryptionCompiled".into(), json!(config.encryption_compiled));
        if !config.native_version.is_empty() && self.config().version_build.is_empty() {
            runtime.insert("versionBuild".into(), json!(config.native_version));
        }
        if let Err(error) = self.configure(&Value::Object(runtime)) {
            // An invalid public key fails the load and the hosts crash, like every previous
            // version: the updater never runs without the encryption the app asked for.
            self.host.error(error.message.clone());
            return Err(error);
        }
        // Warn (do not crash) when httpsOnly is enabled and a configured endpoint is not https.
        let cfg = self.config();
        for (name, endpoint) in [
            ("updateUrl", cfg.update_url.as_str()),
            ("statsUrl", cfg.stats_url.as_str()),
            ("channelUrl", cfg.channel_url.as_str()),
        ] {
            if cfg.https_only && !endpoint.is_empty() && !policy::is_https_url(endpoint) {
                self.host
                    .error(format!("{} ({name})", policy::https_only_message(endpoint)));
            }
        }
        let key_id = cfg.key_id.clone();
        drop(cfg);
        if !key_id.is_empty() {
            self.host.info(format!("Public key prefix: {key_id}"));
        }

        let native_build = config.native_build.clone();
        let stored_build = self.stored_native_build();
        let native_build_changed = !stored_build.is_empty() && stored_build != native_build;

        self.prepare_default_channel(native_build_changed);
        self.claim_stats_ownership_and_restore();
        // Before anything reads the current bundle: a bundle that crashed the app goes away.
        self.account_native_deaths(native.get("previousExits").and_then(Value::as_array).map(Vec::as_slice));
        if config.persist_custom_id {
            if let Some(custom_id) = self.kv_text(keys::CUSTOM_ID).filter(|value| !value.is_empty()) {
                self.config_mut().custom_id = custom_id;
                self.host.info("Loaded persisted customId");
            }
        }
        self.host.info(format!("init for device {}", self.config().device_id));
        self.host.info(format!("version native {}", config.native_version));

        self.restore_preview_state_at_load();
        self.plugin_state().was_recently_installed_or_updated = stored_build.is_empty() || stored_build != native_build;
        self.auto_reset(&native_build, config.reset_when_update);
        if native_build_changed {
            self.clear_preview_session_for_native_build_change();
        }
        if let Some(url) = native.get("launchUrl").and_then(Value::as_str) {
            self.leave_preview_for_launch_url(url);
        }
        if !self.is_preview_state_active() {
            self.enforce_startup_version_floor();
        }
        // After the startup reset: the stat names the bundle this launch really loads
        // (builtin after a native build reset), not the one stored before it.
        self.report_app_launch_start();
        self.report_native_version_stats_if_changed();
        if let Some(stats) = native.get("previousExits").and_then(Value::as_array) {
            self.report_previous_exits(stats);
        }
        self.report_previous_render_process_gone();
        if config.track_unclean_exits {
            self.report_previous_unclean_exit_and_start_session(!launched_in_background);
        }
        if !config.reset_when_update {
            self.persist_native_build_version();
        }
        self.cleanup_obsolete_versions(config.reset_when_update, native_build_changed);
        self.check_cancel_delay(DelaySource::Killed);
        self.start_periodic_check();
        self.show_preview_notice_if_needed();
        self.sync_shake_menu();
        self.hook(
            hooks::KEEP_URL_PATH,
            json!({ "enabled": config.keep_url_path_after_reload }),
        );
        // The first appReady waits for notifyAppReady from the initial page.
        self.arm_pending_ready_wait();
        let current = self.current_bundle();
        Ok(json!({
            "appId": self.config().app_id,
            "bundle": current.to_js(),
            "path": self.current_bundle_path(),
            "isBuiltin": self.is_using_builtin(),
            "autoUpdate": config.auto_update_mode,
            "previewSession": self.plugin_state().preview_session_enabled,
        }))
    }

    pub(crate) fn stored_native_build(&self) -> String {
        let keys = self.config().keys.clone();
        let current = self.host.kv_get(&keys.native_build_version, None).unwrap_or_default();
        if current.is_empty() {
            self.host
                .kv_get(&keys.legacy_native_build_version, None)
                .unwrap_or_default()
        } else {
            current
        }
    }

    pub(crate) fn persist_native_build_version(&self) {
        if self.plugin_state().default_channel_cleanup_must_retry {
            self.host
                .warn("Keeping the previous native build version so default channel cleanup retries");
            return;
        }
        let build = self.plugin_config().native_build;
        let key = self.config().keys.native_build_version.clone();
        self.kv_write(&key, Some(&build));
    }

    /// Deletes obsolete bundles after a native update and sweeps leftovers;
    /// downloads wait on it ([`Engine::wait_for_cleanup`]).
    fn cleanup_obsolete_versions(&self, reset_when_update: bool, native_build_changed: bool) {
        self.mark_cleanup(false);
        self.hook(
            hooks::BACKGROUND_TASK,
            json!({ "action": "begin", "name": "CapgoBundleCleanup" }),
        );
        let weak = self.weak_self();
        let started = self.spawn("cleanup", move || {
            let Some(engine) = weak.upgrade() else {
                return;
            };
            if reset_when_update && native_build_changed {
                engine.host.info(format!(
                    "New native build version detected: {}",
                    engine.plugin_config().native_build
                ));
                for bundle in engine.list(false) {
                    engine.host.info(format!("Deleting obsolete bundle: {}", bundle.id()));
                    if !engine.delete_bundle(bundle.id(), true, true) {
                        engine.host.error(format!("Failed to delete: {}", bundle.id()));
                    }
                    std::thread::sleep(OBSOLETE_DELETE_PACING);
                }
                engine.cleanup_delta_cache();
            }
            engine.drain_pending_deletes();
            engine.reconcile_interrupted_downloads();
            let allowed = engine.allowed_bundle_ids_for_cleanup();
            engine.cleanup_download_directories(&allowed, &|| false);
            engine.cleanup_orphaned_temp_folders(&|| false);
            engine.cleanup_download_temp_files();
            engine.persist_native_build_version();
            // Logged before the gate opens: a waiting download logs right after it.
            engine.host.info("Cleanup complete");
            engine.mark_cleanup(true);
            engine.hook(
                hooks::BACKGROUND_TASK,
                json!({ "action": "end", "name": "CapgoBundleCleanup" }),
            );
        });
        if !started {
            // Downloads wait for the cleanup, and an unended background task gets the app killed.
            self.mark_cleanup(true);
            self.hook(
                hooks::BACKGROUND_TASK,
                json!({ "action": "end", "name": "CapgoBundleCleanup" }),
            );
        }
    }

    // ---- lifecycle ---------------------------------------------------------------------------

    #[cfg(any(test, feature = "test-support"))]
    pub(crate) fn begin_foreground_transition(&self) {
        self.plugin_state().in_background = false;
        self.invalidate_app_ready_check();
        self.mark_session_foreground(true);
    }

    pub(crate) fn app_moved_to_foreground(&self, foreground_at_ms: i64) {
        self.mark_native_steps_background(false);
        let current = self.current_bundle();
        self.send_stats("app_moved_to_foreground", Some(current.version_name()), None, None);
        self.check_cancel_delay_at(DelaySource::Foreground, foreground_at_ms);
        self.unset_background_timestamp();
        self.install_queued_bundle_on_foreground_if_needed();
        if self.is_auto_update_enabled() {
            if self.is_update_cycle_running() {
                self.host
                    .info("Download already in progress, skipping duplicate download request");
            } else {
                self.background_download();
            }
        } else {
            if self.plugin_config().server_url_configured {
                self.send_stats("blocked_by_server_url", Some(current.version_name()), None, None);
            }
            self.host.info("Auto update is disabled");
            self.send_ready_to_js(&current, "disabled");
        }
        enum BackgroundSplashAction {
            None,
            Hide,
            ArmTimeout,
        }
        let splash_action = {
            let mut state = self.plugin_state();
            if !state.in_background && state.background_splash_shown {
                state.background_splash_shown = false;
                let holding = state.download_started_at.is_some()
                    && !state.auto_splashscreen_timed_out
                    && !state
                        .cycle_download
                        .as_ref()
                        .is_some_and(|download| download.launch_released);
                if !holding {
                    BackgroundSplashAction::Hide
                } else if !state.splash_timer_active {
                    BackgroundSplashAction::ArmTimeout
                } else {
                    BackgroundSplashAction::None
                }
            } else {
                BackgroundSplashAction::None
            }
        };
        match splash_action {
            BackgroundSplashAction::Hide => self.hide_splashscreen(),
            BackgroundSplashAction::ArmTimeout => self.arm_splashscreen_timeout_if_needed(),
            BackgroundSplashAction::None => {}
        }
        if !self.plugin_state().in_background {
            self.check_app_ready(self.app_ready_check_timeout());
        }
    }

    /// Runs on the caller's thread (the host's background notification) so the
    /// splash screen is up before the OS snapshots the app.
    pub(crate) fn background_splash(&self) -> u64 {
        let bg_gen = {
            let mut state = self.plugin_state();
            state.in_background = true;
            state.foreground_handled = false;
            state.terminated_generation
        };
        self.mark_native_steps_background(true);
        // The page is paused: its readiness is checked again from the next foreground.
        self.invalidate_app_ready_check();
        self.mark_session_foreground(false);
        let config = self.plugin_config();
        if config.auto_splashscreen {
            let mut can_show = true;
            if !self.is_auto_update_enabled() {
                self.host.warn("autoSplashscreen is enabled but autoUpdate is disabled. Splashscreen will not be shown. Enable autoUpdate or disable autoSplashscreen.");
                can_show = false;
            }
            if !self.can_plan_direct_update_without_consuming() {
                match config.direct_update_mode.as_str() {
                    policy::DIRECT_UPDATE_DISABLED => self.host.warn("autoSplashscreen is enabled but directUpdate is not configured for immediate updates. Set directUpdate to 'always' or disable autoSplashscreen."),
                    mode @ (policy::AUTO_UPDATE_INSTALL | policy::AUTO_UPDATE_LAUNCH) => self.host.info(format!(
                        "autoSplashscreen is enabled but directUpdate is set to \"{mode}\". This is normal. Skipping autoSplashscreen logic."
                    )),
                    _ => {}
                }
                can_show = false;
            }
            if self.is_preview_state_active()
                || self
                    .plugin_state()
                    .cycle_download
                    .as_ref()
                    .is_some_and(|download| download.launch_released)
            {
                can_show = false;
            }
            if can_show {
                self.host.info("Showing splashscreen for launcher/task switcher");
                self.show_splashscreen_without_timeout();
            }
        }
        bg_gen
    }

    /// Background bookkeeping and the pending install, kept alive with a background task.
    pub(crate) fn background_work(&self, background_at_ms: i64, bg_gen: u64) {
        if self.plugin_state().terminated_generation != bg_gen {
            return;
        }
        let current = self.current_bundle();
        self.hook(
            hooks::BACKGROUND_TASK,
            json!({ "action": "begin", "name": "CapgoInstallNext" }),
        );
        self.send_stats("app_moved_to_background", Some(current.version_name()), None, None);
        self.persist_stats(false);
        self.host.info("Checking for pending update");
        if self.plugin_state().terminated_generation != bg_gen {
            self.hook(
                hooks::BACKGROUND_TASK,
                json!({ "action": "end", "name": "CapgoInstallNext" }),
            );
            return;
        }
        self.set_background_timestamp(background_at_ms);
        if self.plugin_state().terminated_generation != bg_gen {
            self.set_background_timestamp(0);
            self.hook(
                hooks::BACKGROUND_TASK,
                json!({ "action": "end", "name": "CapgoInstallNext" }),
            );
            return;
        }
        self.check_cancel_delay(DelaySource::Background);
        self.install_next();
        self.hook(
            hooks::BACKGROUND_TASK,
            json!({ "action": "end", "name": "CapgoInstallNext" }),
        );
    }

    /// The app process is going away (Android `onDestroy`).
    pub(crate) fn app_terminated(&self) {
        {
            let mut state = self.plugin_state();
            state.terminated_generation = state.terminated_generation.wrapping_add(1);
        }
        self.mark_session_foreground(false);
        self.check_cancel_delay(DelaySource::Killed);
        self.set_background_timestamp(0);
        self.persist_stats(true);
    }

    fn should_install_queued_bundle_on_foreground(&self) -> bool {
        let config = self.plugin_config();
        !config.reload_waits_for_app_ready
            && config.auto_update_enabled()
            && config.auto_update_mode != policy::AUTO_UPDATE_ONLY_DOWNLOAD
            && matches!(
                config.direct_update_mode.as_str(),
                policy::AUTO_UPDATE_ALWAYS | policy::AUTO_UPDATE_LAUNCH
            )
    }

    fn install_queued_bundle_on_foreground_if_needed(&self) {
        if !self.should_install_queued_bundle_on_foreground() {
            return;
        }
        let _ = self.run_serialized_install(false);
    }

    /// Installs the bundle queued with `next` / `setNext` (at background or after completion while backgrounded).
    pub(crate) fn install_next(&self) {
        let _ = self.run_serialized_install(true);
    }

    fn run_serialized_install(&self, require_background: bool) -> bool {
        const MAX_INSTALL_DRAIN_ITERATIONS: usize = 4;

        struct InstallClaimGuard<'a> {
            engine: &'a Engine,
            released: bool,
        }

        impl Drop for InstallClaimGuard<'_> {
            fn drop(&mut self) {
                if !self.released {
                    let mut reservation = self.engine.plugin.install_state.lock_or_recover();
                    reservation.active = false;
                    reservation.retry_background = false;
                    reservation.retry_foreground = false;
                }
            }
        }

        {
            let mut reservation = self.plugin.install_state.lock_or_recover();
            if reservation.active {
                if require_background {
                    reservation.retry_background = true;
                } else {
                    reservation.retry_foreground = true;
                }
                return false;
            }
            reservation.active = true;
            reservation.retry_background = false;
            reservation.retry_foreground = false;
        }
        let mut claim = InstallClaimGuard {
            engine: self,
            released: false,
        };
        let mut any_installed = false;
        let mut current_require_bg = require_background;
        let mut iterations = 0usize;

        loop {
            iterations += 1;
            let attempt = self.install_next_once(current_require_bg);
            if matches!(attempt, InstallAttempt::Installed) {
                any_installed = true;
            }
            let next_require_bg = loop {
                let (retry_bg, retry_fg) = {
                    let mut reservation = self.plugin.install_state.lock_or_recover();
                    if (!reservation.retry_background && !reservation.retry_foreground)
                        || iterations >= MAX_INSTALL_DRAIN_ITERATIONS
                    {
                        reservation.active = false;
                        reservation.retry_background = false;
                        reservation.retry_foreground = false;
                        claim.released = true;
                        break None;
                    }
                    let taken = (reservation.retry_background, reservation.retry_foreground);
                    reservation.retry_background = false;
                    reservation.retry_foreground = false;
                    taken
                };
                if let InstallAttempt::Failed { ref id, next_gen } = attempt {
                    let same_gen = self
                        .plugin
                        .next_bundle_generation
                        .load(std::sync::atomic::Ordering::SeqCst)
                        == next_gen;
                    let same_id = self.next_bundle().is_some_and(|bundle| bundle.id() == id.as_str());
                    if same_gen && same_id {
                        iterations += 1;
                        continue;
                    }
                }
                if retry_fg && self.should_install_queued_bundle_on_foreground() {
                    break Some(false);
                }
                if retry_bg {
                    break Some(true);
                }
                iterations += 1;
            };
            match next_require_bg {
                Some(next_bg) => current_require_bg = next_bg,
                None => return any_installed,
            }
        }
    }

    fn install_next_once(&self, require_background: bool) -> InstallAttempt {
        if require_background && !self.plugin_state().in_background {
            self.host
                .info("App returned to foreground, skipping background install");
            return InstallAttempt::NoWork;
        }
        if self.block_for_preview() {
            return InstallAttempt::NoWork;
        }
        if self.has_delay_conditions() {
            self.host.info("Update delayed until delay conditions met");
            return InstallAttempt::NoWork;
        }
        let (current, next, initial_queue_gen) = {
            let storage_coord = self.storage_coord();
            let _guard = self.plugin.next_bundle_lock.lock_or_recover();
            let _storage_guard = storage_coord.lock.lock_or_recover();
            let next_gen = self
                .plugin
                .next_bundle_generation
                .load(std::sync::atomic::Ordering::SeqCst);
            (self.current_bundle_quiet(), self.next_bundle_quiet(), next_gen)
        };
        let Some(next) = next else {
            return InstallAttempt::NoWork;
        };
        if next.is_error() || next.id() == current.id() {
            return InstallAttempt::NoWork;
        }
        self.host.debug(format!("Next bundle is: {}", next.version_name()));
        if require_background && !self.plugin_state().in_background {
            self.host
                .info("App returned to foreground, skipping background install");
            return InstallAttempt::NoWork;
        }
        let _step = (!next.is_builtin()).then(|| {
            self.begin_native_step(
                crate::engine::crash_guard::STEP_SET,
                crate::engine::crash_guard::step_version(&next),
                next.id(),
            )
        });
        let initial_next_id = next.id().to_string();
        let staged = if next.is_builtin() {
            self.stage_reset_to_bundle_atomic(ID_BUILTIN, false)
        } else {
            self.stage_pending_reload_atomic(&next, true)
        };
        let Some(staged) = staged else {
            if !next.is_builtin() {
                let failed_version = {
                    let storage_coord = self.storage_coord();
                    let _guard = storage_coord.lock.lock_or_recover();
                    let live = self.get_bundle_info_quiet(Some(next.id()));
                    if !self.bundle_exists_quiet(next.id()) {
                        if !live.is_deleting() && !live.is_deleted() {
                            self.set_bundle_status_quiet(next.id(), crate::bundle::BundleStatus::Error);
                        }
                        Some(live.version_name().to_string())
                    } else {
                        None
                    }
                };
                if let Some(version) = failed_version {
                    self.send_stats("set_fail", Some(&version), None, None);
                }
            }
            self.host
                .error(format!("Update to bundle: {} Failed!", next.version_name()));
            return InstallAttempt::Failed {
                id: next.id().to_string(),
                next_gen: initial_queue_gen,
            };
        };
        let outcome = self.reload_app_outcome_for(Some(staged.active_tokens));
        match outcome {
            super::ready::ReloadOutcome::Reloaded => {
                if self.current_activation_tokens() != staged.active_tokens {
                    self.host
                        .info("Background install reload superseded by a newer bundle activation");
                    return InstallAttempt::NoWork;
                }
                if next.is_builtin() {
                    self.finalize_reset_transition(&staged.previous_name, false);
                } else {
                    self.finalize_pending_reload(&next, &staged.previous_name);
                }
                self.host.info(format!("Updated to bundle: {}", next.version_name()));
                self.emit_set_event(&next);
                self.clear_next_if_unchanged(initial_queue_gen, next.id(), Some(initial_next_id.as_str()));
                InstallAttempt::Installed
            }
            super::ready::ReloadOutcome::Superseded => {
                self.host
                    .info("Background install reload superseded by a newer bundle activation");
                InstallAttempt::NoWork
            }
            super::ready::ReloadOutcome::HostRejected | super::ready::ReloadOutcome::AppReadyNotReceived => {
                if self.should_restore_after_reload_failure(outcome, &next) {
                    self.restore_if_still_owner_with_status(
                        &staged.previous_state,
                        staged.queue_generation,
                        staged.active_tokens,
                        (!next.is_builtin()).then_some((next.id(), staged.previous_target_status)),
                        "Background install reload failed",
                    );
                } else {
                    self.clear_next_if_unchanged(initial_queue_gen, next.id(), Some(initial_next_id.as_str()));
                }
                self.host
                    .error(format!("Update to bundle: {} Failed!", next.version_name()));
                InstallAttempt::Failed {
                    id: next.id().to_string(),
                    next_gen: initial_queue_gen,
                }
            }
        }
    }

    fn install_if_already_backgrounded(&self) -> bool {
        let in_background = self.plugin_state().in_background;
        if !in_background || self.has_delay_conditions() || self.is_preview_state_active() {
            return false;
        }
        self.run_serialized_install(true)
    }

    // ---- direct update decisions -------------------------------------------------------------

    /// Whether this cycle installs right away. Stateful: `atInstall` is consumed by the first caller.
    pub(crate) fn should_use_direct_update(&self) -> bool {
        let mut state = self.plugin_state();
        let config = &state.config;
        if !config.auto_update_enabled() || config.auto_update_mode == policy::AUTO_UPDATE_ONLY_DOWNLOAD {
            return false;
        }
        if state.auto_splashscreen_timed_out {
            return false;
        }
        match config.direct_update_mode.as_str() {
            policy::AUTO_UPDATE_ALWAYS => true,
            policy::AUTO_UPDATE_INSTALL => {
                if state.was_recently_installed_or_updated {
                    state.was_recently_installed_or_updated = false;
                    true
                } else {
                    false
                }
            }
            policy::AUTO_UPDATE_LAUNCH => !state.on_launch_direct_update_used,
            _ => false,
        }
    }

    fn direct_update_allowed_now(&self, planned: bool) -> bool {
        let state = self.plugin_state();
        planned
            && !state.auto_splashscreen_timed_out
            && !state
                .cycle_download
                .as_ref()
                .is_some_and(|download| download.launch_released)
    }

    pub(crate) fn consume_on_launch_direct_update(&self, planned: bool) {
        let mut state = self.plugin_state();
        if policy::should_consume_on_launch_direct_update(&state.config.direct_update_mode, planned) {
            state.on_launch_direct_update_used = true;
        }
    }

    /// Whether this cycle would plan a direct update, without consuming `atInstall`.
    fn can_plan_direct_update_without_consuming(&self) -> bool {
        let state = self.plugin_state();
        let config = &state.config;
        if !config.auto_update_enabled()
            || config.auto_update_mode == policy::AUTO_UPDATE_ONLY_DOWNLOAD
            || state.auto_splashscreen_timed_out
        {
            return false;
        }
        match config.direct_update_mode.as_str() {
            policy::AUTO_UPDATE_ALWAYS => true,
            policy::AUTO_UPDATE_INSTALL => state.was_recently_installed_or_updated,
            policy::AUTO_UPDATE_LAUNCH => !state.on_launch_direct_update_used,
            _ => false,
        }
    }

    // ---- incomplete download retry accounting (PR #1024) -------------------------------------

    fn retry_scoped_version(&self, version: &str) -> String {
        if self.is_preview_state_active() {
            format!("preview:{version}")
        } else {
            version.to_string()
        }
    }

    pub(crate) fn incomplete_download_retry_count(&self, version: &str) -> i64 {
        let key = format!(
            "{}{}",
            keys::INCOMPLETE_RETRY_COUNT_PREFIX,
            self.retry_scoped_version(version)
        );
        self.kv_text(&key).and_then(|v| v.parse::<i64>().ok()).unwrap_or(0)
    }

    pub(crate) fn increment_incomplete_download_retry_count(&self, version: &str) -> i64 {
        let key = format!(
            "{}{}",
            keys::INCOMPLETE_RETRY_COUNT_PREFIX,
            self.retry_scoped_version(version)
        );
        let next = self.incomplete_download_retry_count(version) + 1;
        self.kv_write(&key, Some(&next.to_string()));
        next
    }

    pub(crate) fn decrement_incomplete_download_retry_count(&self, version: &str) -> i64 {
        let key = format!(
            "{}{}",
            keys::INCOMPLETE_RETRY_COUNT_PREFIX,
            self.retry_scoped_version(version)
        );
        let next = (self.incomplete_download_retry_count(version) - 1).max(0);
        if next == 0 {
            self.kv_write(&key, None);
        } else {
            self.kv_write(&key, Some(&next.to_string()));
        }
        next
    }

    pub(crate) fn mark_integrity_blocked_version(&self, version: &str) {
        if version.is_empty() {
            return;
        }
        let key = format!(
            "{}{}",
            keys::INTEGRITY_BLOCKED_VERSION_PREFIX,
            self.retry_scoped_version(version)
        );
        self.kv_write_flag(&key, true);
    }

    pub(crate) fn is_integrity_blocked_version(&self, version: &str) -> bool {
        if version.is_empty() {
            return false;
        }
        let key = format!(
            "{}{}",
            keys::INTEGRITY_BLOCKED_VERSION_PREFIX,
            self.retry_scoped_version(version)
        );
        self.kv_flag(&key).unwrap_or(false)
    }

    pub(crate) fn mark_interrupted_download_bundle(&self, bundle_id: &str) {
        if bundle_id.is_empty() {
            return;
        }
        let key = format!("{}{}", keys::INTERRUPTED_DOWNLOAD_BUNDLE_PREFIX, bundle_id);
        self.kv_write_flag(&key, true);
    }

    pub(crate) fn is_interrupted_download_bundle(&self, bundle_id: &str) -> bool {
        if bundle_id.is_empty() {
            return false;
        }
        let key = format!("{}{}", keys::INTERRUPTED_DOWNLOAD_BUNDLE_PREFIX, bundle_id);
        self.kv_flag(&key).unwrap_or(false)
    }

    pub(crate) fn clear_incomplete_download_retry_state(&self, bundle_id: &str, version: &str) {
        if !bundle_id.is_empty() {
            self.kv_write(
                &format!("{}{}", keys::INTERRUPTED_DOWNLOAD_BUNDLE_PREFIX, bundle_id),
                None,
            );
            self.kv_write(&format!("{}{}", keys::INCOMPLETE_FAIL_REPORTED_PREFIX, bundle_id), None);
        }
        if !version.is_empty() {
            let scoped = self.retry_scoped_version(version);
            self.kv_write(&format!("{}{}", keys::INCOMPLETE_RETRY_COUNT_PREFIX, scoped), None);
            self.kv_write(&format!("{}{}", keys::RECOVERED_FAILURE_PREFIX, scoped), None);
            self.kv_write(
                &format!("{}{}", keys::INCOMPLETE_RETRY_RESERVATION_PREFIX, scoped),
                None,
            );
            self.kv_write(&format!("{}{}", keys::RETRY_CHARGE_PENDING_PREFIX, scoped), None);
        }
    }

    pub(crate) fn should_retry_download_for_existing_bundle(
        bundle: Option<&BundleInfo>,
        bundle_on_disk: bool,
        incomplete_retry_count: i64,
        integrity_blocked: bool,
        interrupted_download_failure: bool,
        is_current_bundle: bool,
        _is_queued_next: bool,
    ) -> bool {
        if incomplete_retry_count >= super::MAX_INCOMPLETE_DOWNLOAD_RETRIES {
            return false;
        }
        let Some(bundle) = bundle else {
            return true;
        };
        if integrity_blocked && !(bundle.is_error() && (!bundle_on_disk || interrupted_download_failure)) {
            return false;
        }
        if bundle.is_deleted() || bundle.is_deleting() || bundle.is_downloading() {
            return incomplete_retry_count < super::MAX_INCOMPLETE_DOWNLOAD_RETRIES;
        }
        if bundle.is_error() {
            if !bundle_on_disk {
                return incomplete_retry_count < super::MAX_INCOMPLETE_DOWNLOAD_RETRIES;
            }
            return interrupted_download_failure;
        }
        if bundle.status() == crate::bundle::BundleStatus::Success {
            if is_current_bundle || bundle_on_disk {
                return false;
            }
            return incomplete_retry_count < super::MAX_INCOMPLETE_DOWNLOAD_RETRIES;
        }
        if bundle.status() == crate::bundle::BundleStatus::Pending {
            if bundle_on_disk {
                return false;
            }
            return true;
        }
        false
    }

    fn find_registry_bundle_by_version_name(&self, version: &str) -> Option<BundleInfo> {
        let mut fallback = None;
        for info in self.list(true) {
            if info.version_name() != version {
                continue;
            }
            if !info.is_deleted() {
                return Some(info);
            }
            if fallback.is_none() {
                fallback = Some(info);
            }
        }
        fallback
    }

    fn reconcile_interrupted_downloads(&self) {
        let pending_jobs: std::collections::HashSet<String> = self.pending_job_ids().into_iter().collect();
        for info in self.list(true) {
            if !info.is_downloading() {
                continue;
            }
            if pending_jobs.contains(info.id()) {
                continue;
            }
            let version = info.version_name().to_string();
            let should_report = {
                let storage_coord = self.storage_coord();
                let _guard = storage_coord.lock.lock_or_recover();
                if self.is_bundle_downloading(info.id()) || self.is_downloading(&version) {
                    continue;
                }
                let fresh = self.get_bundle_info_quiet(Some(info.id()));
                if !fresh.is_downloading() {
                    continue;
                }
                self.mark_interrupted_download_bundle(info.id());
                self.save_bundle_info_quiet(info.id(), Some(&fresh.with_status(crate::bundle::BundleStatus::Error)));
                let reported_key = format!("{}{}", keys::INCOMPLETE_FAIL_REPORTED_PREFIX, info.id());
                if !self.kv_flag(&reported_key).unwrap_or(false) {
                    self.kv_write_flag(&reported_key, true);
                    true
                } else {
                    false
                }
            };
            self.host
                .warn(format!("Reconciling interrupted download bundle: {}", info.id()));
            if should_report {
                self.send_stats("download_fail", Some(&version), None, None);
            }
        }
    }

    // ---- update cycle ------------------------------------------------------------------------

    /// A cycle is running and younger than the stuck timeout.
    pub(crate) fn is_update_cycle_running(&self) -> bool {
        let mut state = self.plugin_state();
        let waiting_scheduled = state
            .cycle_download
            .as_ref()
            .is_some_and(|download| download.waiting_scheduled);
        match state.download_started_at {
            None => false,
            // A scheduled download waits for the network as long as it needs: not stuck.
            Some(_) if waiting_scheduled => true,
            Some(started) if started.elapsed() > DOWNLOAD_STUCK_TIMEOUT => {
                self.host.warn(format!(
                    "Download has been in progress for {} ms, exceeding timeout of {} ms. Clearing stuck state.",
                    started.elapsed().as_millis(),
                    DOWNLOAD_STUCK_TIMEOUT.as_millis()
                ));
                state.download_started_at = None;
                false
            }
            Some(_) => true,
        }
    }

    fn clear_update_cycle(&self) {
        {
            let mut state = self.plugin_state();
            state.download_started_at = None;
            state.cycle_download = None;
            state.auto_splashscreen_timed_out = false;
        }
        self.hook(
            hooks::BACKGROUND_TASK,
            json!({ "action": "end", "name": "Finish Download Tasks" }),
        );
    }

    /// Starts an update check (+ download / install) on a worker thread.
    /// Returns `queued`, `already_running` or `unavailable`.
    pub(crate) fn background_download(&self) -> &'static str {
        let _guard = self.plugin.cycle.lock_or_recover();
        if self.block_for_preview() {
            return "unavailable";
        }
        if self.is_update_cycle_running() {
            self.host
                .info("Download already in progress, skipping duplicate download request");
            return "already_running";
        }
        let update_url = self.config().update_url.clone();
        if !is_http_url(&update_url) {
            self.host.error("Error no url or wrong format");
            return "unavailable";
        }
        if !policy::is_url_allowed_by_https_only(&update_url, self.config().https_only) {
            self.host.error(policy::https_only_message(&update_url));
            return "unavailable";
        }
        self.plugin_state().auto_splashscreen_timed_out = false;
        // PR #1015: arm autoSplashscreen timeout on launch direct update without consuming `atInstall`.
        let splash_shown = self.plugin_config().auto_splashscreen && self.can_plan_direct_update_without_consuming();
        if splash_shown {
            self.show_splashscreen();
        }
        let planned = self.should_use_direct_update();
        let message_update = if self.direct_update_allowed_now(planned) {
            "Update will occur now."
        } else if self.plugin_config().should_set_next_bundle() {
            "Update will occur next time app moves to background."
        } else {
            "Update will be downloaded and made available."
        };
        self.plugin_state().download_started_at = Some(Instant::now());
        self.hook(
            hooks::BACKGROUND_TASK,
            json!({ "action": "begin", "name": "Finish Download Tasks" }),
        );
        let weak = self.weak_self();
        let started = self.spawn("update", move || {
            if let Some(engine) = weak.upgrade() {
                engine.run_update_cycle(&update_url, planned, message_update);
            }
        });
        if !started {
            {
                let mut state = self.plugin_state();
                state.download_started_at = None;
                state.auto_splashscreen_timed_out = false;
            }
            if splash_shown {
                self.hide_splashscreen();
            }
            self.hook(
                hooks::BACKGROUND_TASK,
                json!({ "action": "end", "name": "Finish Download Tasks" }),
            );
            return "unavailable";
        }
        "queued"
    }

    pub(crate) fn end_update_cycle(&self, end: CycleEnd<'_>) {
        self.consume_on_launch_direct_update(end.planned_direct_update);
        if end.error {
            self.host.info(format!(
                "endBackGroundTaskWithNotif error: true current: {} latestVersionName: {}",
                end.current.version_name(),
                end.latest_version
            ));
            if end.send_stats {
                let version = end.stat_version.unwrap_or(end.current.version_name());
                self.send_stats("download_fail", Some(version), None, None);
            }
            self.host
                .emit("downloadFailed", &json!({ "version": end.latest_version }));
        }
        if end.notify_no_need_update {
            self.emit_bundle_event("noNeedUpdate", end.current);
        }
        let launch_released = self
            .plugin_state()
            .cycle_download
            .as_ref()
            .is_some_and(|download| download.launch_released);
        // Already sent when a retrying scheduled download released the launch.
        if !launch_released {
            self.send_ready_to_js(end.current, end.message);
        }
        self.clear_update_cycle();
        self.host.info(format!("endBackGroundTaskWithNotif {}", end.message));
    }

    fn notify_update_check_result(&self, response: &Map<String, Value>, current: &BundleInfo) -> (String, String) {
        let error = text(response, "error").unwrap_or_default();
        let message = text(response, "message").unwrap_or_else(|| "server did not provide a message".into());
        let status_code = response.get("statusCode").and_then(Value::as_i64).unwrap_or(0);
        let kind = policy::normalized_update_response_kind(response.get("kind").and_then(Value::as_str)).to_string();
        let version = text(response, "version")
            .filter(|version| !version.is_empty())
            .unwrap_or_else(|| current.version_name().to_string());
        self.host.emit(
            "updateCheckResult",
            &json!({
                "kind": kind,
                "error": error,
                "message": message,
                "statusCode": status_code,
                "version": version,
                "bundle": current.to_js(),
            }),
        );
        match kind.as_str() {
            "up_to_date" => self.host.info("No new version available"),
            "blocked" => self.host.info(format!("Update check blocked with error: {error}")),
            _ => self.host.error(format!(
                "getLatest failed with error: {error}, message: {message}, statusCode: {status_code}"
            )),
        }
        (kind, message)
    }

    fn run_update_cycle(&self, update_url: &str, planned: bool, message_update: &str) {
        if self.block_for_preview() {
            self.clear_update_cycle();
            return;
        }
        let cycle_queue_gen = self
            .plugin
            .next_bundle_generation
            .load(std::sync::atomic::Ordering::SeqCst);
        self.host.info(format!("Check for update via {update_url}"));
        let response = self.get_latest(Some(update_url), None, None);
        if self.block_for_preview() {
            self.clear_update_cycle();
            return;
        }
        let current = self.current_bundle();
        if response.contains_key("error") || response.contains_key("kind") {
            let (kind, message) = self.notify_update_check_result(&response, &current);
            let latest = text(&response, "version").unwrap_or_default();
            self.notify_breaking_events_if_needed(&response, &latest);
            let failed = kind == "failed";
            if failed {
                let error = text(&response, "error")
                    .filter(|e| !e.is_empty())
                    .unwrap_or_else(|| "unknown".into());
                let status_code = response.get("statusCode").and_then(Value::as_i64).unwrap_or(0);
                let mut metadata = Map::new();
                metadata.insert("error".into(), json!(error));
                if status_code > 0 {
                    metadata.insert("status_code".into(), json!(status_code.to_string()));
                }
                self.send_stats(
                    "update_check_error",
                    Some(current.version_name()),
                    Some(""),
                    Some(&metadata),
                );
            }
            let latest_version = if latest.is_empty() {
                current.version_name().to_string()
            } else {
                latest
            };
            let mut end = CycleEnd::new(&message, &latest_version, &current, failed, planned);
            // Failed update checks report `update_check_error` above, never `download_fail`.
            end.send_stats = false;
            self.end_update_cycle(end);
            return;
        }
        if let Err(error) = self.wait_for_cleanup() {
            self.host
                .error(format!("Cleanup still running, skipping download: {}", error.message));
            let end = CycleEnd::new("Error in update check", current.version_name(), &current, true, planned);
            self.end_update_cycle(end);
            return;
        }
        let current = self.current_bundle();
        let latest_version = text(&response, "version").unwrap_or_default();
        self.notify_breaking_events_if_needed(&response, &latest_version);

        if latest_version == ID_BUILTIN {
            self.update_to_builtin(&current, planned, cycle_queue_gen);
            return;
        }
        let url = text(&response, "url").unwrap_or_default();
        let manifest = response
            .get("manifest")
            .and_then(Value::as_array)
            .filter(|entries| !entries.is_empty())
            .cloned();
        if manifest.is_none() && !is_http_url(&url) {
            self.host.error("Error no url or wrong format");
            let end = CycleEnd::new("Error no url or wrong format", &latest_version, &current, true, planned);
            self.end_update_cycle(end);
            return;
        }
        if let Err(error) = self.require_https_urls(&url, manifest.as_deref()) {
            let end = CycleEnd::new(&error.message, &latest_version, &current, true, planned);
            self.end_update_cycle(end);
            return;
        }
        if latest_version.is_empty() || latest_version == current.version_name() {
            self.host
                .info(format!("No need to update, {} is the latest bundle.", current.id()));
            let end = CycleEnd::new("No need to update", &latest_version, &current, false, planned);
            self.end_update_cycle(end);
            return;
        }
        if let Err(error) = self.require_version_not_below_builtin(&latest_version) {
            let mut end = CycleEnd::new(&error.message, &latest_version, &current, true, planned);
            end.send_stats = false;
            self.end_update_cycle(end);
            return;
        }
        // A version that crashed the app natively twice in a row waits for another one.
        self.forget_native_steps_except(&latest_version);
        if self.native_step_failed(&latest_version) {
            self.host.error(format!(
                "Latest bundle {latest_version} crashed the app natively twice in a row: skipped until the server offers another version"
            ));
            let mut end = CycleEnd::new(
                "Latest version crashed the app natively. Aborting update.",
                &latest_version,
                &current,
                true,
                planned,
            );
            // Reported once, when it was marked failed.
            end.send_stats = false;
            self.end_update_cycle(end);
            return;
        }
        self.host.info(format!(
            "New bundle: {latest_version} found. Current is: {}. {message_update}",
            current.version_name()
        ));
        let session_key = text(&response, "sessionKey").unwrap_or_default();
        let existing = self
            .get_bundle_info_by_name(&latest_version)
            .or_else(|| self.find_registry_bundle_by_version_name(&latest_version));
        let is_reusable = |bundle: &&BundleInfo| {
            bundle.is_downloaded()
                && !bundle.is_downloading()
                && !bundle.is_deleted()
                && !bundle.is_deleting()
                && !bundle.is_error()
                && self.bundle_exists(bundle.id())
        };
        let reusable = existing
            .as_ref()
            .filter(is_reusable)
            .filter(|_| !self.is_integrity_blocked_version(&latest_version));
        let retry_count = self.incomplete_download_retry_count(&latest_version);
        let integrity_blocked = self.is_integrity_blocked_version(&latest_version);
        let is_current = existing
            .as_ref()
            .is_some_and(|b| b.id() == current.id() && current.status() == crate::bundle::BundleStatus::Success);
        let is_queued_next = existing
            .as_ref()
            .zip(self.next_bundle())
            .is_some_and(|(b, n)| b.id() == n.id());
        let bundle_on_disk = existing.as_ref().is_some_and(|b| self.bundle_exists(b.id()));
        let interrupted = existing
            .as_ref()
            .is_some_and(|b| self.is_interrupted_download_bundle(b.id()));
        if reusable.is_none()
            && self.is_downloading(&latest_version)
            && !self.has_pending_job_for_version(&latest_version)
        {
            self.host.info(format!(
                "Download of {latest_version} is already running in-process, waiting for it"
            ));
            self.wait_for_in_process_version_download(&latest_version, super::DOWNLOAD_STUCK_TIMEOUT);
            if self.downloads_detached.load(std::sync::atomic::Ordering::SeqCst) {
                self.host
                    .info("Engine detached while waiting for active download, aborting update cycle");
                self.clear_update_cycle();
                return;
            }
            if self.block_for_preview() {
                self.clear_update_cycle();
                return;
            }
            let current = self.current_bundle();
            let refreshed = self
                .get_bundle_info_by_name(&latest_version)
                .or_else(|| self.find_registry_bundle_by_version_name(&latest_version));
            let finished = refreshed.as_ref().filter(is_reusable).filter(|_| {
                !self.is_integrity_blocked_version(&latest_version) && self.require_session_key_quiet(&session_key)
            });
            if let Some(bundle) = finished {
                self.host.info(format!(
                    "Latest bundle {} was downloaded by an active in-process download",
                    bundle.id()
                ));
                self.install_downloaded(bundle, &current, &latest_version, planned, cycle_queue_gen);
            } else {
                let end = CycleEnd::new(
                    "Active download did not produce a reusable bundle",
                    &latest_version,
                    &current,
                    false,
                    planned,
                );
                self.end_update_cycle(end);
            }
            return;
        }
        let next = match (reusable, &existing) {
            (Some(bundle), _) if self.require_session_key_quiet(&session_key) => {
                self.host.info(format!(
                    "Latest bundle already exists and download is NOT required. {message_update}"
                ));
                bundle.clone()
            }
            (_, Some(bundle))
                if !Self::should_retry_download_for_existing_bundle(
                    Some(bundle),
                    bundle_on_disk,
                    retry_count,
                    integrity_blocked,
                    interrupted,
                    is_current,
                    is_queued_next,
                ) =>
            {
                let message = if bundle.is_error() {
                    "Latest bundle already exists, and is in error state. Aborting update."
                } else {
                    "Incomplete download retry limit reached. Aborting update."
                };
                self.host.error(message);
                let end = CycleEnd::new(message, &latest_version, &current, true, planned);
                self.end_update_cycle(end);
                return;
            }
            (None, None) if retry_count >= super::MAX_INCOMPLETE_DOWNLOAD_RETRIES => {
                let message = "Incomplete download retry limit reached. Aborting update.";
                self.host.error(message);
                let end = CycleEnd::new(message, &latest_version, &current, true, planned);
                self.end_update_cycle(end);
                return;
            }
            _ => {
                let is_retry = existing.as_ref().is_some_and(|b| {
                    b.is_error() || b.is_downloading() || b.is_deleted() || b.is_deleting() || !bundle_on_disk
                });
                let incremented_retry = is_retry;
                if incremented_retry {
                    self.increment_incomplete_download_retry_count(&latest_version);
                }
                self.consume_on_launch_direct_update(planned);
                self.plugin_state().cycle_download = Some(super::CycleDownload {
                    version: latest_version.clone(),
                    planned,
                    ..Default::default()
                });
                // A scheduled download an earlier process started (killed mid-download) goes on
                // where it stopped instead of starting over.
                let adopted = self.adopt_scheduled_download(&latest_version);
                let result = match adopted {
                    Some(result) => result,
                    None => {
                        // A job of this version may have finished since `existing` was read: stop
                        // any job left, then decide from the record as it is now.
                        if existing.as_ref().is_some_and(BundleInfo::is_downloading) {
                            self.cancel_version_download(&latest_version);
                        }
                        let existing = self.get_bundle_info_by_name(&latest_version);
                        let finished = existing.as_ref().filter(is_reusable).filter(|_| {
                            !self.is_integrity_blocked_version(&latest_version)
                                && self.require_session_key_quiet(&session_key)
                        });
                        if let Some(bundle) = finished {
                            self.host.info(format!(
                                "Latest bundle {} was downloaded by its scheduled download",
                                bundle.id()
                            ));
                            Ok(bundle.clone())
                        } else {
                            if let Some(bundle) = &existing {
                                self.host.info(format!(
                                    "Latest bundle already exists in incomplete state ({}) and will be deleted, download will overwrite it.",
                                    bundle.status().as_str()
                                ));
                                self.clear_next_bundle_if_matches(bundle.id());
                                self.delete_bundle(bundle.id(), true, true);
                            }
                            let request = DownloadRequest {
                                url: url.clone(),
                                version: latest_version.clone(),
                                session_key: session_key.clone(),
                                checksum: text(&response, "checksum").unwrap_or_default(),
                                manifest: manifest.clone(),
                                link: text(&response, "link"),
                                comment: text(&response, "comment"),
                                emit_events: false,
                                ..Default::default()
                            };
                            if request.manifest.is_some() {
                                self.download_manifest(&request)
                            } else {
                                self.download_zip(&request)
                            }
                        }
                    }
                };
                match result {
                    Ok(bundle) => bundle,
                    Err(error) if error.code == "download_detached" => {
                        // Plugin released: the scheduled job records the bundle; the next
                        // update check installs it.
                        self.host.info(error.message);
                        self.clear_update_cycle();
                        return;
                    }
                    Err(error) => {
                        self.host.error(format!("Error downloading file {}", error.message));
                        let message = match error.code {
                            "session_key_required" => "Session key required when public key is present",
                            "checksum_required" => "Checksum required",
                            "checksum_fail" | "missing_ciphertext_checksum" => "Error checksum",
                            "encryption_not_enabled" => error.message.as_str(),
                            "https_only" => error.message.as_str(),
                            "version_below_native" => error.message.as_str(),
                            _ => "Error downloading file",
                        };
                        let current = self.current_bundle();
                        let mut end = CycleEnd::new(message, &latest_version, &current, true, planned);
                        end.stat_version = Some(&latest_version);
                        if self.should_drop_record_and_refund_disk_space(&error) && incremented_retry {
                            self.decrement_incomplete_download_retry_count(&latest_version);
                        }
                        if (self.is_ios() && error.code == "insufficient_disk_space")
                            || matches!(error.code, "https_only" | "version_below_native")
                        {
                            end.send_stats = false;
                        }
                        self.end_update_cycle(end);
                        return;
                    }
                }
            }
        };
        if next.is_error() {
            self.host
                .error("Latest bundle already exists and is in error state. Aborting update.");
            let end = CycleEnd::new(
                "Latest version is in error state. Aborting update.",
                &latest_version,
                &current,
                true,
                planned,
            );
            self.end_update_cycle(end);
            return;
        }
        if self.block_for_preview() {
            self.clear_update_cycle();
            return;
        }
        self.install_downloaded(&next, &current, &latest_version, planned, cycle_queue_gen);
    }

    /// A caller starts / stops waiting for the scheduled download of `version`.
    pub(crate) fn scheduled_download_waiting(&self, version: &str, waiting: bool) {
        let mut state = self.plugin_state();
        if let Some(download) = state
            .cycle_download
            .as_mut()
            .filter(|download| download.version == version)
        {
            download.waiting_scheduled = waiting;
        }
    }

    /// The scheduled download of `version` failed an attempt and waits for its retry (no
    /// network, server error). An update cycle that planned a direct update stops holding
    /// the launch: the app goes on with the current bundle, and the bundle installs at the
    /// next background once downloaded (previous Android plugins did the same).
    pub(crate) fn scheduled_download_retrying(&self, version: &str) {
        let release = {
            let mut state = self.plugin_state();
            let timed_out = state.auto_splashscreen_timed_out;
            match state.cycle_download.as_mut() {
                Some(download)
                    if download.version == version && download.planned && !download.launch_released && !timed_out =>
                {
                    download.launch_released = true;
                    true
                }
                _ => false,
            }
        };
        if release {
            let message = "Direct update download is retrying, continuing launch on the current bundle";
            self.host.warn(message);
            let current = self.current_bundle();
            self.send_ready_to_js(&current, message);
        }
    }

    /// Valid session key (or no public key): encrypted bundles cannot be reused otherwise.
    fn require_session_key_quiet(&self, session_key: &str) -> bool {
        self.config().public_key.is_empty() || crate::crypto::is_valid_session_key(Some(session_key))
    }

    fn update_to_builtin(&self, current: &BundleInfo, planned: bool, cycle_queue_gen: u64) {
        self.host.info("Latest version is builtin");
        if self.direct_update_allowed_now(planned) {
            if self.has_delay_conditions() {
                self.host.info("Update delayed until delay conditions met");
                let builtin = self.get_bundle_info(Some(ID_BUILTIN));
                let _ = self.queue_next_preserving_app(&builtin, cycle_queue_gen);
                let end = CycleEnd::new(
                    "Update delayed until delay conditions met",
                    ID_BUILTIN,
                    current,
                    false,
                    planned,
                );
                self.end_update_cycle(end);
                return;
            }
            self.host.info("Direct update to builtin version");
            self.perform_reset(false, false, false);
            let after = self.current_bundle();
            let end = CycleEnd::new("Updated to builtin version", ID_BUILTIN, &after, false, planned);
            self.end_update_cycle(end);
        } else if self.plugin_config().should_set_next_bundle() {
            if planned {
                self.host
                    .info("Direct update skipped because splashscreen timeout occurred. Update will be applied later.");
            }
            let builtin = self.get_bundle_info(Some(ID_BUILTIN));
            match self.queue_next_preserving_app(&builtin, cycle_queue_gen) {
                QueueNextOutcome::Queued => {
                    self.host.info("Setting next bundle to builtin");
                    let installed_now = self.install_if_already_backgrounded();
                    let (message, live) = if installed_now {
                        ("Updated to builtin version", self.current_bundle())
                    } else {
                        ("Next update will be to builtin version", current.clone())
                    };
                    let end = CycleEnd::new(message, ID_BUILTIN, &live, false, planned);
                    self.end_update_cycle(end);
                }
                QueueNextOutcome::PreservedAppQueue => {
                    let end = CycleEnd::new(
                        "update downloaded, preserving app next bundle",
                        ID_BUILTIN,
                        current,
                        false,
                        planned,
                    );
                    self.end_update_cycle(end);
                }
                QueueNextOutcome::AlreadyActive => {
                    let end = CycleEnd::new("No need to update", ID_BUILTIN, current, false, planned);
                    self.end_update_cycle(end);
                }
                QueueNextOutcome::Failed => {
                    let end = CycleEnd::new(
                        "Update downloaded, but next bundle could not be queued",
                        ID_BUILTIN,
                        current,
                        true,
                        planned,
                    );
                    self.end_update_cycle(end);
                }
            }
        } else {
            self.host
                .info("autoUpdate is set to onlyDownload, builtin version will not be set as next bundle");
            let available = !current.is_builtin();
            if available {
                let builtin = self.get_bundle_info(Some(ID_BUILTIN));
                self.emit_only_download_update_available(&builtin);
            }
            let mut end = CycleEnd::new(
                "Latest version is builtin, autoUpdate onlyDownload",
                ID_BUILTIN,
                current,
                false,
                planned,
            );
            end.notify_no_need_update = !available;
            self.end_update_cycle(end);
        }
    }

    fn install_downloaded(
        &self,
        next: &BundleInfo,
        current: &BundleInfo,
        latest_version: &str,
        planned: bool,
        cycle_queue_gen: u64,
    ) {
        if self.direct_update_allowed_now(planned) {
            if self.has_delay_conditions() {
                self.host.info("Update delayed until delay conditions met");
                if matches!(
                    self.queue_next_preserving_app(next, cycle_queue_gen),
                    QueueNextOutcome::Queued
                ) {
                    self.emit_bundle_event("updateAvailable", next);
                }
                let end = CycleEnd::new(
                    "Update delayed until delay conditions met",
                    latest_version,
                    current,
                    false,
                    planned,
                );
                self.end_update_cycle(end);
                return;
            }
            match self.apply_downloaded_bundle(next) {
                super::ready::DirectApplyOutcome::Applied => {
                    self.emit_set_event(next);
                    let end = CycleEnd::new("update installed", latest_version, next, false, planned);
                    self.end_update_cycle(end);
                }
                super::ready::DirectApplyOutcome::Superseded => {
                    let live = self.current_bundle();
                    let end = CycleEnd::new(
                        "Direct update reload superseded by a newer bundle activation",
                        latest_version,
                        &live,
                        false,
                        planned,
                    );
                    self.end_update_cycle(end);
                }
                super::ready::DirectApplyOutcome::DeferredToWatchdog => {
                    let live = self.current_bundle();
                    let end = CycleEnd::new(
                        "Direct update reload did not confirm in time",
                        latest_version,
                        &live,
                        false,
                        planned,
                    );
                    self.end_update_cycle(end);
                }
                super::ready::DirectApplyOutcome::HostRejected => {
                    match self.queue_next_preserving_app(next, cycle_queue_gen) {
                        QueueNextOutcome::Queued => {
                            self.emit_bundle_event("updateAvailable", next);
                            let live = self.current_bundle();
                            let end = CycleEnd::new(
                                "Direct update reload failed, update will install next background",
                                latest_version,
                                &live,
                                false,
                                planned,
                            );
                            self.end_update_cycle(end);
                        }
                        QueueNextOutcome::PreservedAppQueue | QueueNextOutcome::AlreadyActive => {
                            let live = self.current_bundle();
                            let end = CycleEnd::new(
                                "Direct update reload failed, update will install next background",
                                latest_version,
                                &live,
                                false,
                                planned,
                            );
                            self.end_update_cycle(end);
                        }
                        QueueNextOutcome::Failed => {
                            let end = CycleEnd::new(
                                "Direct update reload failed, and next bundle could not be queued",
                                latest_version,
                                current,
                                true,
                                planned,
                            );
                            self.end_update_cycle(end);
                        }
                    }
                }
            }
        } else if self.plugin_config().should_set_next_bundle() {
            if planned {
                self.host.info(
                    "Direct update skipped because splashscreen timeout occurred. Update will install on next app background.",
                );
            }
            match self.queue_next_preserving_app(next, cycle_queue_gen) {
                QueueNextOutcome::Queued => {
                    self.emit_bundle_event("updateAvailable", next);
                    let installed_now = self.install_if_already_backgrounded();
                    let (message, live) = if installed_now {
                        ("update installed", self.current_bundle())
                    } else {
                        ("update downloaded, will install next background", current.clone())
                    };
                    let end = CycleEnd::new(message, latest_version, &live, false, planned);
                    self.end_update_cycle(end);
                }
                QueueNextOutcome::PreservedAppQueue => {
                    self.emit_bundle_event("updateAvailable", next);
                    let end = CycleEnd::new(
                        "update downloaded, preserving app next bundle",
                        latest_version,
                        current,
                        false,
                        planned,
                    );
                    self.end_update_cycle(end);
                }
                QueueNextOutcome::AlreadyActive => {
                    let end = CycleEnd::new("No need to update", latest_version, current, false, planned);
                    self.end_update_cycle(end);
                }
                QueueNextOutcome::Failed => {
                    let end = CycleEnd::new(
                        "Update downloaded, but next bundle could not be queued",
                        latest_version,
                        current,
                        true,
                        planned,
                    );
                    self.end_update_cycle(end);
                }
            }
        } else {
            self.host
                .info("autoUpdate is set to onlyDownload, downloaded update will not be set as next bundle");
            self.emit_only_download_update_available(next);
            let mut end = CycleEnd::new(
                "update downloaded, autoUpdate onlyDownload",
                latest_version,
                current,
                false,
                planned,
            );
            end.notify_no_need_update = false;
            self.end_update_cycle(end);
        }
    }

    fn queue_next_preserving_app(&self, bundle: &BundleInfo, expected_gen: u64) -> QueueNextOutcome {
        enum LockedQueueResult {
            AlreadyActive,
            Failed,
            Preserved(String),
            Set(crate::engine::store::SetNextLocked),
        }
        let result = {
            let storage_coord = self.storage_coord();
            let _guard = self.plugin.next_bundle_lock.lock_or_recover();
            let _storage_guard = storage_coord.lock.lock_or_recover();
            if self.current_bundle_quiet().id() == bundle.id() {
                LockedQueueResult::AlreadyActive
            } else if !bundle.is_builtin() && self.get_bundle_info_quiet(Some(bundle.id())).is_error() {
                LockedQueueResult::Failed
            } else {
                let preserved = if self
                    .plugin
                    .next_bundle_generation
                    .load(std::sync::atomic::Ordering::SeqCst)
                    != expected_gen
                {
                    self.next_bundle_quiet()
                        .filter(|b| b.id() != bundle.id())
                        .and_then(|existing| {
                            let config = self.config();
                            let above_floor = !config.builtin_minimum
                                || policy::compare_core_version_strings(existing.version_name(), &config.version_build)
                                    != Some(std::cmp::Ordering::Less);
                            let installable = existing.is_builtin()
                                || (!existing.is_error()
                                    && !existing.is_deleted()
                                    && !existing.is_deleting()
                                    && self.bundle_exists_quiet(existing.id())
                                    && above_floor);
                            installable.then(|| existing.id().to_string())
                        })
                } else {
                    None
                };
                match preserved {
                    Some(existing_id) => LockedQueueResult::Preserved(existing_id),
                    None => LockedQueueResult::Set(self.set_next_bundle_locked(bundle.id())),
                }
            }
        };
        match result {
            LockedQueueResult::AlreadyActive => QueueNextOutcome::AlreadyActive,
            LockedQueueResult::Failed => QueueNextOutcome::Failed,
            LockedQueueResult::Preserved(existing_id) => {
                self.host.info(format!(
                    "Preserving app-selected next bundle {existing_id} over auto-update bundle {}",
                    bundle.id()
                ));
                QueueNextOutcome::PreservedAppQueue
            }
            LockedQueueResult::Set(outcome) => {
                if self.finish_set_next_bundle(outcome) {
                    QueueNextOutcome::Queued
                } else {
                    self.host
                        .error(format!("Failed to queue downloaded bundle as next: {}", bundle.id()));
                    QueueNextOutcome::Failed
                }
            }
        }
    }

    // ---- triggers ----------------------------------------------------------------------------

    /// `triggerUpdateCheck()`: queues the auto-update cycle. Returns `queued`,
    /// `already_running` or `unavailable` (no valid update URL, a preview session,
    /// or auto update disabled), the only statuses the TypeScript contract knows.
    pub(crate) fn trigger_update_check(&self) -> &'static str {
        let update_url = self.config().update_url.clone();
        if !is_http_url(&update_url) {
            self.host.error("Error no url or wrong format");
            return "unavailable";
        }
        if !policy::is_url_allowed_by_https_only(&update_url, self.config().https_only) {
            self.host.error(policy::https_only_message(&update_url));
            return "unavailable";
        }
        if self.block_for_preview() {
            return "unavailable";
        }
        if !self.is_auto_update_enabled() {
            self.host.info("Auto update is disabled, update check not triggered");
            return "unavailable";
        }
        self.background_download()
    }

    /// Headless background update check (Android `HeadlessUpdateWorker`, PR #999).
    /// Applies every security gate (`httpsOnly`, `builtinMinimum`, `encryptionCompiled`,
    /// `sessionKey`, `checksum`, PR #1024 retry cap) and downloads in-process.
    pub(crate) fn headless_update_check(&self, input: &Value) -> CoreResult<Value> {
        let config_json = input.get("config").cloned().unwrap_or(Value::Null);
        let native = input.get("native").cloned().unwrap_or(Value::Null);
        let apply_current = input.get("applyCurrent").and_then(Value::as_bool).unwrap_or(true);
        let (plugin_cfg, warnings) = PluginConfig::from_json(&config_json, &native);
        for warning in warnings {
            self.host.error(warning);
        }
        {
            let mut state = self.plugin_state();
            state.config = plugin_cfg.clone();
        }
        let object = config_json.as_object().cloned().unwrap_or_default();
        let persisted = |key: &str| {
            if plugin_cfg.persist_modify_url {
                self.kv_text(key)
            } else {
                None
            }
        };
        let mut runtime = Map::new();
        if let Some(app_id) = text(&object, "appId").filter(|id| !id.is_empty()) {
            runtime.insert("appId".into(), json!(app_id));
        }
        let update_url = persisted(keys::UPDATE_URL)
            .or_else(|| text(&object, "updateUrl"))
            .unwrap_or_else(|| super::DEFAULT_UPDATE_URL.into());
        let stats_url = persisted(keys::STATS_URL)
            .or_else(|| text(&object, "statsUrl"))
            .unwrap_or_else(|| super::DEFAULT_STATS_URL.into());
        let channel_url = persisted(keys::CHANNEL_URL)
            .or_else(|| text(&object, "channelUrl"))
            .unwrap_or_else(|| super::DEFAULT_CHANNEL_URL.into());
        runtime.insert("updateUrl".into(), json!(update_url));
        runtime.insert("statsUrl".into(), json!(stats_url));
        runtime.insert("channelUrl".into(), json!(channel_url));
        runtime.insert(
            "publicKey".into(),
            json!(text(&object, "publicKey").unwrap_or_default()),
        );
        runtime.insert("httpsOnly".into(), json!(plugin_cfg.https_only));
        runtime.insert("builtinMinimum".into(), json!(plugin_cfg.builtin_minimum));
        runtime.insert("http3".into(), json!(plugin_cfg.http3));
        runtime.insert("encryptionCompiled".into(), json!(plugin_cfg.encryption_compiled));
        runtime.insert(
            "allowHttpsToHttpRedirect".into(),
            json!(super::object_bool(&object, "allowHttpsToHttpRedirect", false)),
        );
        let response_timeout = super::object_i64(&object, "responseTimeout", 20);
        runtime.insert(
            "timeoutMs".into(),
            json!(crate::engine::config::response_timeout_to_ms(response_timeout)),
        );
        if !plugin_cfg.native_version.is_empty() && self.config().version_build.is_empty() {
            runtime.insert("versionBuild".into(), json!(plugin_cfg.native_version));
        }
        if let Some(ch) = self.kv_text(keys::DEFAULT_CHANNEL).filter(|c| !c.is_empty()) {
            runtime.insert("defaultChannel".into(), json!(ch));
        } else if !plugin_cfg.default_channel.is_empty() {
            runtime.insert("defaultChannel".into(), json!(plugin_cfg.default_channel));
        }
        if plugin_cfg.persist_custom_id {
            if let Some(custom_id) = self.kv_text(keys::CUSTOM_ID).filter(|c| !c.is_empty()) {
                runtime.insert("customId".into(), json!(custom_id));
            }
        }
        self.configure(&Value::Object(runtime))?;
        self.restore_pending_stats_for_headless();

        if plugin_cfg.server_url_configured || !plugin_cfg.auto_update_enabled() {
            return Ok(json!({ "status": "skipped", "reason": "auto_update_disabled" }));
        }
        if self.kv_flag(keys::PREVIEW_SESSION).unwrap_or(false) && plugin_cfg.allow_preview {
            return Ok(json!({ "status": "skipped", "reason": "preview_session" }));
        }
        if !is_http_url(&update_url) {
            return Ok(json!({ "status": "skipped", "reason": "invalid_update_url" }));
        }
        if !policy::is_url_allowed_by_https_only(&update_url, self.config().https_only) {
            let msg = policy::https_only_message(&update_url);
            self.host.error(&msg);
            return Ok(json!({ "status": "failed", "error": "https_only", "message": msg }));
        }
        let stored_native = self.stored_native_build_version();
        if !stored_native.is_empty() && !plugin_cfg.native_build.is_empty() && stored_native != plugin_cfg.native_build
        {
            return Ok(json!({ "status": "native_update_pending" }));
        }

        let response = self.get_latest(Some(&update_url), None, None);
        if response.contains_key("error") || response.contains_key("kind") {
            let kind = policy::normalized_update_response_kind(response.get("kind").and_then(Value::as_str));
            if kind == "failed" {
                let error = text(&response, "error")
                    .filter(|e| !e.is_empty())
                    .unwrap_or_else(|| "unknown".into());
                let status_code = response.get("statusCode").and_then(Value::as_i64).unwrap_or(0);
                let mut metadata = Map::new();
                metadata.insert("error".into(), json!(error));
                if status_code > 0 {
                    metadata.insert("status_code".into(), json!(status_code.to_string()));
                }
                self.send_stats(
                    "update_check_error",
                    Some(self.current_bundle().version_name()),
                    Some(""),
                    Some(&metadata),
                );
                self.flush_stats();
                return Ok(json!({ "status": "failed", "error": error }));
            }
            return Ok(json!({ "status": "up_to_date" }));
        }

        let current = self.current_bundle();
        let latest_version = text(&response, "version").unwrap_or_default();
        if latest_version.is_empty() || latest_version == current.version_name() {
            return Ok(json!({ "status": "up_to_date" }));
        }
        if latest_version == ID_BUILTIN {
            let can_apply_now = self
                .hook(super::hooks::CAN_APPLY_HEADLESS, json!({}))
                .and_then(|value| value.get("allowed").and_then(Value::as_bool))
                .unwrap_or(apply_current);
            let apply_now = can_apply_now && !self.has_delay_conditions();
            if apply_now && plugin_cfg.should_set_next_bundle() {
                self.reset(false);
            } else if plugin_cfg.should_set_next_bundle() {
                self.set_next_bundle(Some(ID_BUILTIN));
            }
            return Ok(json!({
                "status": "updated",
                "version": ID_BUILTIN,
                "applied": apply_now && plugin_cfg.should_set_next_bundle(),
            }));
        }
        let url = text(&response, "url").unwrap_or_default();
        let manifest = response
            .get("manifest")
            .and_then(Value::as_array)
            .filter(|entries| !entries.is_empty())
            .cloned();
        if manifest.is_none() && !is_http_url(&url) {
            return Ok(json!({ "status": "failed", "error": "invalid_url" }));
        }
        if let Err(error) = self.require_https_urls(&url, manifest.as_deref()) {
            return Ok(json!({ "status": "failed", "error": error.code, "message": error.message }));
        }
        if let Err(error) = self.require_version_not_below_builtin(&latest_version) {
            self.flush_stats();
            return Ok(json!({ "status": "failed", "error": error.code, "message": error.message }));
        }
        // A version that crashed the app natively twice in a row waits for another one.
        self.forget_native_steps_except(&latest_version);
        if self.native_step_failed(&latest_version) {
            self.host.error(format!(
                "Latest bundle {latest_version} crashed the app natively twice in a row: skipped until the server offers another version"
            ));
            return Ok(json!({
                "status": "failed",
                "error": "native_crash_blocked",
                "message": "Latest version crashed the app natively. Aborting update."
            }));
        }
        let session_key = text(&response, "sessionKey").unwrap_or_default();
        let checksum = text(&response, "checksum").unwrap_or_default();
        if let Err(error) = self.require_encryption_compiled() {
            return Ok(json!({ "status": "failed", "error": error.code, "message": error.message }));
        }
        if let Err(error) = self.require_session_key(&session_key, &latest_version) {
            self.flush_stats();
            return Ok(json!({ "status": "failed", "error": error.code, "message": error.message }));
        }
        if manifest.is_none() {
            if let Err(error) = self.require_checksum(&checksum, &latest_version) {
                self.flush_stats();
                return Ok(json!({ "status": "failed", "error": error.code, "message": error.message }));
            }
        }

        let existing = self
            .get_bundle_info_by_name(&latest_version)
            .or_else(|| self.find_registry_bundle_by_version_name(&latest_version));
        let is_reusable = existing.as_ref().is_some_and(|b| {
            b.is_downloaded()
                && !b.is_downloading()
                && !b.is_deleted()
                && !b.is_deleting()
                && !b.is_error()
                && self.bundle_exists(b.id())
                && !self.is_integrity_blocked_version(&latest_version)
        });
        let next = if is_reusable {
            existing.unwrap()
        } else {
            let existing_id = existing.as_ref().map(|b| b.id().to_string()).unwrap_or_default();
            let live_download = self.is_downloading(&latest_version)
                || self.has_pending_job_for_version(&latest_version)
                || self
                    .hook(
                        super::hooks::HAS_LIVE_DOWNLOAD,
                        json!({ "version": latest_version, "bundleId": existing_id }),
                    )
                    .and_then(|value| value.get("active").and_then(Value::as_bool))
                    .unwrap_or(false);
            if live_download {
                return Ok(json!({ "status": "skipped", "reason": "download_in_progress" }));
            }
            let retry_count = self.incomplete_download_retry_count(&latest_version);
            let integrity_blocked = self.is_integrity_blocked_version(&latest_version);
            let bundle_on_disk = existing.as_ref().is_some_and(|b| self.bundle_exists(b.id()));
            let interrupted = existing
                .as_ref()
                .is_some_and(|b| self.is_interrupted_download_bundle(b.id()));
            let is_current = existing
                .as_ref()
                .is_some_and(|b| b.id() == current.id() && current.status() == crate::bundle::BundleStatus::Success);
            let is_queued_next = existing
                .as_ref()
                .zip(self.next_bundle())
                .is_some_and(|(b, n)| b.id() == n.id());
            if !Self::should_retry_download_for_existing_bundle(
                existing.as_ref(),
                bundle_on_disk,
                retry_count,
                integrity_blocked,
                interrupted,
                is_current,
                is_queued_next,
            ) {
                return Ok(json!({
                    "status": "failed",
                    "error": "retry_limit_reached",
                    "message": "Incomplete download retry limit reached or bundle is blocked"
                }));
            }
            let incremented_retry = existing.is_some();
            if incremented_retry {
                self.increment_incomplete_download_retry_count(&latest_version);
                if let Some(bundle) = &existing {
                    self.clear_next_bundle_if_matches(bundle.id());
                    self.delete_bundle(bundle.id(), true, true);
                }
            }
            let request = DownloadRequest {
                url,
                version: latest_version.clone(),
                session_key,
                checksum,
                manifest,
                link: text(&response, "link"),
                comment: text(&response, "comment"),
                emit_events: false,
                in_process: true,
                ..Default::default()
            };
            let result = if request.manifest.is_some() {
                self.download_manifest(&request)
            } else {
                self.download_zip(&request)
            };
            match result {
                Ok(bundle) => bundle,
                Err(error) => {
                    if self.should_drop_record_and_refund_disk_space(&error) && incremented_retry {
                        self.decrement_incomplete_download_retry_count(&latest_version);
                    }
                    if !(self.is_ios() && error.code == "insufficient_disk_space") {
                        self.send_stats("download_fail", Some(&latest_version), None, None);
                    }
                    self.flush_stats();
                    return Ok(json!({
                        "status": "failed",
                        "error": error.code,
                        "message": error.message
                    }));
                }
            }
        };

        let can_apply_now = self
            .hook(super::hooks::CAN_APPLY_HEADLESS, json!({}))
            .and_then(|value| value.get("allowed").and_then(Value::as_bool))
            .unwrap_or(apply_current);
        let apply_now = can_apply_now && !self.has_delay_conditions();
        let mut applied = false;
        if plugin_cfg.should_set_next_bundle() {
            if apply_now {
                if self.set_bundle(next.id()) {
                    self.set_next_bundle(None);
                    applied = true;
                }
            } else {
                self.set_next_bundle(Some(next.id()));
            }
        }
        self.flush_stats();
        Ok(json!({
            "status": "updated",
            "version": latest_version,
            "bundleId": next.id(),
            "applied": applied,
        }))
    }

    /// Periodic update check (`periodCheckDelay`), started once at load.
    fn start_periodic_check(&self) {
        let period = self.plugin_config().period_check_delay_s;
        if period == 0 || !self.is_auto_update_enabled() {
            return;
        }
        if self
            .plugin
            .periodic_started
            .swap(true, std::sync::atomic::Ordering::SeqCst)
        {
            return;
        }
        let weak = self.weak_self();
        self.spawn("periodic-check", move || loop {
            let Some(engine) = Engine::sleep_unless_dropped(&weak, Duration::from_secs(period)) else {
                return;
            };
            engine.periodic_tick();
        });
    }

    pub(crate) fn periodic_tick(&self) {
        if self.block_for_preview() || !self.is_auto_update_enabled() {
            return;
        }
        let response = self.get_latest(None, None, None);
        if self.block_for_preview() {
            return;
        }
        let current = self.current_bundle();
        if response.contains_key("error") || response.contains_key("kind") {
            self.notify_update_check_result(&response, &current);
            let latest = text(&response, "version").unwrap_or_default();
            self.notify_breaking_events_if_needed(&response, &latest);
            return;
        }
        let Some(version) = text(&response, "version").filter(|version| !version.is_empty()) else {
            return;
        };
        if version != current.version_name() {
            self.host.info(format!("New version found: {version}"));
            self.background_download();
        }
    }

    /// `breakingAvailable` for major / store-required updates (`majorAvailable` removed in v9).
    pub(crate) fn notify_breaking_events_if_needed(&self, response: &Map<String, Value>, version: &str) {
        let breaking = response.get("breaking").and_then(Value::as_bool).unwrap_or(false)
            || response.get("message").and_then(Value::as_str) == Some("store_update_required")
            || response
                .get("error")
                .and_then(Value::as_str)
                .is_some_and(|e| e.starts_with("disable_auto_update"));
        if !breaking {
            return;
        }
        let version = if version.is_empty() {
            self.current_bundle().version_name().to_string()
        } else {
            version.to_string()
        };
        self.host.emit("breakingAvailable", &json!({ "version": version }));
        self.hook(hooks::NATIVE_UPDATE_PROMPT, Value::Object(response.clone()));
    }
}
