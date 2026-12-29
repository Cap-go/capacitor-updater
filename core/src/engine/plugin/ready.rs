//! Reload, `notifyAppReady` and rollback: the part of the update lifecycle
//! that decides whether a bundle stays.

use crate::sync::LockRecover;
use std::time::Duration;

use serde_json::{json, Value};

use super::{hooks, keys};
use crate::bundle::{BundleInfo, BundleStatus, ID_BUILTIN};
use crate::engine::crash_guard::{step_version, STEP_SET};
use crate::engine::Engine;
use crate::host::HostLog;

/// Wraps `Capacitor.nativePromise` (not the plugin proxy: registerPlugin's get trap
/// ignores assignments to notifyAppReady) so `notifyAppReady` reports the page's
/// generation. Each document keeps its own generation.
const READY_SCRIPT_TAIL: &str = ";if(window.__capgoReadyBridge)return;function arm(){var cap=window.Capacitor;if(!cap||typeof cap.nativePromise!=='function'||cap.__capgoNativePromise)return false;var orig=cap.nativePromise.bind(cap);cap.nativePromise=function(pluginName,methodName,options){if(pluginName==='CapacitorUpdater'&&methodName==='notifyAppReady'){var next={};if(options&&typeof options==='object'){for(var k in options){if(Object.prototype.hasOwnProperty.call(options,k))next[k]=options[k];}}next.loadGeneration=window.__CAPGO_READY_GEN;options=next;}return orig(pluginName,methodName,options);};cap.__capgoNativePromise=true;window.__capgoReadyBridge=true;return true;}if(!arm()){var n=0;var t=setInterval(function(){if(arm()||++n>100)clearInterval(t);},20);}})();";

/// Document-start script the host injects with `applyBundle` (`readyScript`).
pub(crate) fn ready_generation_script(generation: i64) -> String {
    format!("(function(){{window.__CAPGO_READY_GEN={generation}{READY_SCRIPT_TAIL}")
}

/// Result of reloading the WebView on the current bundle.
#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum ReloadOutcome {
    Reloaded,
    HostRejected,
    AppReadyNotReceived,
    Superseded,
}

/// Result of applying a downloaded direct-update bundle.
#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum DirectApplyOutcome {
    Applied,
    HostRejected,
    DeferredToWatchdog,
    Superseded,
}

impl Engine {
    // ---- notifyAppReady signal ---------------------------------------------------------------

    fn ready_token(&self) -> u64 {
        self.plugin.ready.inner.lock_or_recover().signals
    }

    /// Arms the wait consumed by the next `appReady` emission.
    pub(crate) fn arm_pending_ready_wait(&self) {
        let mut inner = self.plugin.ready.inner.lock_or_recover();
        inner.pending = Some(inner.signals);
    }

    pub(crate) fn clear_pending_ready_wait(&self) {
        self.plugin.ready.inner.lock_or_recover().pending = None;
    }

    fn take_pending_ready_wait(&self) -> Option<u64> {
        self.plugin.ready.inner.lock_or_recover().pending.take()
    }

    /// Waits until `notifyAppReady` fires after `token` (false on timeout).
    pub(crate) fn wait_for_app_ready(&self, token: u64, timeout: Duration) -> bool {
        // notifyAppReady comes through the host's method lane.
        crate::host::release_method_lane();
        let inner = self.plugin.ready.inner.lock_or_recover();
        let (inner, result) = self
            .plugin
            .ready
            .changed
            .wait_timeout_while(inner, timeout, |inner| inner.signals <= token)
            .unwrap();
        drop(inner);
        if result.timed_out() {
            self.host
                .error(format!("Semaphore wait timed out after {}ms", timeout.as_millis()));
            return false;
        }
        true
    }

    fn signal_app_ready(&self) {
        let mut inner = self.plugin.ready.inner.lock_or_recover();
        inner.signals += 1;
        drop(inner);
        self.plugin.ready.changed.notify_all();
    }

    /// Emits `appReady`, after the armed `notifyAppReady` wait when there is one.
    pub(crate) fn send_ready_to_js(&self, current: &BundleInfo, message: &str) {
        self.host.info(format!("sendReadyToJs: {message}"));
        let pending = self.take_pending_ready_wait();
        let emit = {
            let current = current.clone();
            let message = message.to_string();
            move |engine: &Engine| {
                engine
                    .host
                    .emit_retained("appReady", &json!({ "bundle": current.to_js(), "status": message }));
                if engine.plugin_config().auto_splashscreen {
                    engine.hide_splashscreen();
                }
                engine.preview_loader(false, "app-ready");
            }
        };
        match pending {
            None => emit(self),
            Some(token) => {
                let timeout = Duration::from_millis(self.plugin_config().app_ready_timeout_ms);
                let weak = self.weak_self();
                self.spawn("app-ready-timeout", move || {
                    if let Some(engine) = weak.upgrade() {
                        engine.wait_for_app_ready(token, timeout);
                        emit(&engine);
                    }
                });
            }
        }
    }

    // ---- rollback timer ----------------------------------------------------------------------

    /// Rollback delay: `appReadyTimeout`, and at least the pending-bundle minimum while the current
    /// bundle is unconfirmed.
    pub(crate) fn app_ready_check_timeout(&self) -> Duration {
        let config = self.plugin_config();
        let current = self.current_bundle();
        let millis = if current.status() == BundleStatus::Success {
            config.app_ready_timeout_ms
        } else {
            config.app_ready_timeout_ms.max(config.pending_bundle_min_timeout_ms)
        };
        Duration::from_millis(millis)
    }

    /// (Re)arms the deferred `notifyAppReady` check; the previous one is dropped.
    pub(crate) fn check_app_ready(&self, wait: Duration) {
        self.check_app_ready_for_tokens(wait, None);
    }

    /// (Re)arms the deferred `notifyAppReady` check bound to `expected_active` when supplied.
    pub(crate) fn check_app_ready_for_tokens(&self, wait: Duration, expected_active: Option<(u64, u64)>) {
        if expected_active.is_some_and(|expected| self.current_activation_tokens() != expected) {
            self.host
                .info("Active bundle changed before arming notifyAppReady check, skipping stale watchdog");
            return;
        }
        let expected_active = expected_active.unwrap_or_else(|| self.current_activation_tokens());
        let generation = self
            .plugin
            .app_ready_check
            .fetch_add(1, std::sync::atomic::Ordering::SeqCst)
            + 1;
        self.host.info(format!(
            "Wait for {} ms, then check for notifyAppReady",
            wait.as_millis()
        ));
        let weak = self.weak_self();
        self.spawn("delay", move || {
            let Some(engine) = Engine::sleep_unless_dropped(&weak, wait) else {
                return;
            };
            if engine.plugin.app_ready_check.load(std::sync::atomic::Ordering::SeqCst) != generation {
                return;
            }
            if engine.current_activation_tokens() != expected_active {
                engine
                    .host
                    .info("Active bundle changed before notifyAppReady check fired, skipping stale rollback");
                return;
            }
            // A backgrounded (or frozen, then thawed) app cannot confirm its page: the next
            // foreground arms a fresh check.
            if engine.plugin_state().in_background {
                engine
                    .host
                    .info("App is in background, notifyAppReady check deferred to the next foreground");
                return;
            }
            engine.check_revert_for_generation(Some(expected_active));
        });
    }

    /// Drops the pending `notifyAppReady` check without arming a new one.
    pub(crate) fn invalidate_app_ready_check(&self) {
        self.plugin
            .app_ready_check
            .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
    }

    /// Rolls back the current bundle when `notifyAppReady` never confirmed it.
    #[cfg(any(test, feature = "test-support"))]
    pub(crate) fn check_revert(&self) {
        self.check_revert_for_generation(None);
    }

    fn check_revert_for_generation(&self, expected_active: Option<(u64, u64)>) {
        let is_superseded = || expected_active.is_some_and(|expected| self.current_activation_tokens() != expected);
        if is_superseded() {
            self.host
                .info("Active bundle changed before notifyAppReady check fired, skipping stale rollback");
            return;
        }
        let current = self.current_bundle();
        if current.is_builtin() {
            self.host
                .info("Built-in bundle is active. We skip the check for notifyAppReady.");
            return;
        }
        if self.is_preview_state_active() {
            self.host
                .info("Preview session is active. We skip the check for notifyAppReady.");
            return;
        }
        self.host.debug(format!("Current bundle is: {}", current.id()));
        if current.status() == BundleStatus::Success {
            self.host
                .info(format!("notifyAppReady was called. This is fine: {}", current.id()));
            return;
        }
        self.host.error(format!(
            "notifyAppReady was not called, roll back current bundle: {}",
            current.id()
        ));
        let rollback_id = current.id().to_string();
        enum RollbackClaim {
            Superseded,
            AlreadyHandled,
            AlreadyInProgress,
            Claimed,
        }
        let claim = {
            let _confirmation = self
                .plugin
                .confirmation
                .lock()
                .unwrap_or_else(|poison| poison.into_inner());
            if is_superseded() {
                RollbackClaim::Superseded
            } else {
                // notifyAppReady may have confirmed the bundle, or a concurrent rollback already started (PR #986).
                let latest = self.current_bundle_quiet();
                if latest.id() != current.id()
                    || latest.status() == BundleStatus::Success
                    || (latest.status() == BundleStatus::Error && current.status() != BundleStatus::Error)
                {
                    RollbackClaim::AlreadyHandled
                } else {
                    let already_in_progress = {
                        let mut state = self.plugin_state();
                        if state.rolling_back_bundle_id.as_deref() == Some(rollback_id.as_str()) {
                            true
                        } else {
                            state.rolling_back_bundle_id = Some(rollback_id.clone());
                            false
                        }
                    };
                    if already_in_progress {
                        RollbackClaim::AlreadyInProgress
                    } else {
                        self.kv_write(keys::LAST_FAILED_BUNDLE, Some(&current.to_stored_json()));
                        self.set_bundle_status_quiet(current.id(), BundleStatus::Error);
                        RollbackClaim::Claimed
                    }
                }
            }
        };
        match claim {
            RollbackClaim::Superseded => {
                self.host
                    .info("Active bundle changed before rollback confirmation, skipping stale rollback");
                return;
            }
            RollbackClaim::AlreadyHandled => {
                self.host.info(format!(
                    "notifyAppReady or another rollback already handled bundle: {}",
                    current.id()
                ));
                return;
            }
            RollbackClaim::AlreadyInProgress => {
                self.host
                    .info(format!("Rollback already in progress for bundle: {rollback_id}"));
                return;
            }
            RollbackClaim::Claimed => {}
        }
        self.host
            .info("Did you forget to call 'notifyAppReady()' in your Capacitor App code?");
        self.emit_bundle_event("updateFailed", &current);
        self.report_app_launch_timeout(&current);
        self.send_stats("update_fail", Some(current.version_name()), None, None);
        if is_superseded() {
            self.host
                .info("Active bundle changed before rollback reset, skipping stale perform_reset");
        } else {
            self.perform_reset_for_tokens(true, false, true, expected_active);
        }
        {
            let mut state = self.plugin_state();
            if state.rolling_back_bundle_id.as_deref() == Some(rollback_id.as_str()) {
                state.rolling_back_bundle_id = None;
            }
        }
        if self.plugin_config().auto_delete_failed && !current.is_builtin() {
            let failed_id = current.id().to_string();
            let latest = self.get_bundle_info(Some(&failed_id));
            let still_current = self.current_bundle().id() == failed_id;
            // Resetting onto this same bundle writes SUCCESS: that bundle must survive.
            if latest.status() != BundleStatus::Error || still_current {
                self.host.info(format!("Skip deleting bundle {failed_id} after reset"));
                return;
            }
            let version = latest.version_name().to_string();
            self.host.info(format!("Deleting failing bundle: {version}"));
            // Marked before the async delete so a kill still resumes it (drainPendingDeletes).
            self.save_bundle_info(&failed_id, Some(&latest.with_status(BundleStatus::Deleting)));
            let weak = self.weak_self();
            self.spawn("delete", move || {
                if let Some(engine) = weak.upgrade() {
                    if engine.delete_bundle(&failed_id, false, false) {
                        engine.host.info(format!("Failed bundle deleted: {version}"));
                    } else {
                        engine.host.error(format!("Failed to delete failed bundle: {version}"));
                    }
                }
            });
        }
    }

    // ---- readiness guard (stale pages) -------------------------------------------------------

    fn arm_ready_guard(&self) -> i64 {
        let mut state = self.plugin_state();
        state.ready_generation += 1;
        state.ready_guard_armed = true;
        state.ready_generation
    }

    /// The page for `generation` could not be stamped: accept any `notifyAppReady`.
    pub(crate) fn disarm_ready_guard(&self, generation: i64) {
        let mut state = self.plugin_state();
        if state.ready_generation == generation && state.ready_guard_armed {
            state.ready_guard_armed = false;
            drop(state);
            self.host
                .warn("Could not stamp notifyAppReady for the next page. Readiness guard disabled for this reload.");
        }
    }

    /// `notifyAppReady` from a page loaded before the last reload is ignored.
    /// Generation `0` is reserved for stamped outgoing pages and is always rejected.
    pub(crate) fn accepts_ready_call(&self, reported: Option<i64>) -> bool {
        if reported == Some(0) {
            return false;
        }
        let state = self.plugin_state();
        if !state.ready_guard_armed {
            return true;
        }
        reported == Some(state.ready_generation)
    }

    // ---- reload primitives -------------------------------------------------------------------

    /// Points the WebView at the current bundle.
    pub(crate) fn apply_current_bundle(&self) -> bool {
        let generation = self.arm_ready_guard();
        let path = self.current_bundle_path();
        let is_builtin = self.is_using_builtin();
        self.host.info(format!("Reloading: {path}"));
        let reply = self.hook(
            hooks::APPLY_BUNDLE,
            json!({
                "path": path,
                "isBuiltin": is_builtin,
                "readyGeneration": generation,
                "readyScript": ready_generation_script(generation),
            }),
        );
        let ok = reply
            .as_ref()
            .and_then(|reply| reply.get("ok"))
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let guarded = reply
            .as_ref()
            .and_then(|reply| reply.get("guard"))
            .and_then(Value::as_bool)
            .unwrap_or(true);
        if !ok || !guarded {
            self.disarm_ready_guard(generation);
        }
        ok
    }

    /// Re-applies the live bundle after a rejected reload.
    pub(crate) fn restore_live_bundle(&self) {
        if !self.apply_current_bundle() {
            self.host.warn("Failed to restore live bundle after rejected reload");
        }
    }

    /// Reloads the WebView on the current bundle, distinguishing host rejection,
    /// missing `notifyAppReady` confirmation, and superseding activations.
    pub(crate) fn reload_app_outcome_for(&self, expected_active: Option<(u64, u64)>) -> ReloadOutcome {
        let expected_active = expected_active.unwrap_or_else(|| self.current_activation_tokens());
        let is_superseded = || self.current_activation_tokens() != expected_active;
        if is_superseded() {
            return ReloadOutcome::Superseded;
        }
        let config = self.plugin_config();
        // A backgrounded page cannot confirm itself: do not wait (the next foreground checks it).
        if config.reload_waits_for_app_ready && !self.plugin_state().in_background {
            // This reload owns notifyAppReady synchronization.
            self.clear_pending_ready_wait();
            let token = self.ready_token();
            if !self.apply_current_bundle() {
                return if is_superseded() {
                    ReloadOutcome::Superseded
                } else {
                    ReloadOutcome::HostRejected
                };
            }
            if is_superseded() {
                return ReloadOutcome::Superseded;
            }
            let wait = self.app_ready_check_timeout();
            self.check_app_ready_for_tokens(wait, Some(expected_active));
            if is_superseded() {
                return ReloadOutcome::Superseded;
            }
            self.host.emit("appReloaded", &json!({}));
            let confirmed = self.wait_for_app_ready(token, wait);
            return if !confirmed {
                ReloadOutcome::AppReadyNotReceived
            } else if is_superseded() {
                ReloadOutcome::Superseded
            } else {
                ReloadOutcome::Reloaded
            };
        }
        self.arm_pending_ready_wait();
        if !self.apply_current_bundle() {
            if is_superseded() {
                return ReloadOutcome::Superseded;
            }
            self.clear_pending_ready_wait();
            return ReloadOutcome::HostRejected;
        }
        if is_superseded() {
            return ReloadOutcome::Superseded;
        }
        self.check_app_ready_for_tokens(self.app_ready_check_timeout(), Some(expected_active));
        if is_superseded() {
            return ReloadOutcome::Superseded;
        }
        self.host.emit("appReloaded", &json!({}));
        if is_superseded() {
            ReloadOutcome::Superseded
        } else {
            ReloadOutcome::Reloaded
        }
    }

    /// Reloads the WebView on the current bundle, distinguishing host rejection
    /// from a missing `notifyAppReady` confirmation after navigation started.
    #[cfg(test)]
    #[allow(dead_code)]
    pub(crate) fn reload_app_outcome(&self) -> ReloadOutcome {
        self.reload_app_outcome_for(None)
    }

    /// Reloads the WebView on the current bundle. Hosts that wait for readiness
    /// return `false` when `notifyAppReady` does not arrive in time.
    pub(crate) fn reload_app(&self) -> bool {
        self.reload_app_outcome_for(None) == ReloadOutcome::Reloaded
    }

    /// Reload used by preview sessions: never waits for readiness.
    pub(crate) fn reload_without_waiting_for(&self, expected_active: Option<(u64, u64)>) -> ReloadOutcome {
        let expected_active = expected_active.unwrap_or_else(|| self.current_activation_tokens());
        let is_superseded = || self.current_activation_tokens() != expected_active;
        if is_superseded() {
            return ReloadOutcome::Superseded;
        }
        if !self.apply_current_bundle() {
            return if is_superseded() {
                ReloadOutcome::Superseded
            } else {
                ReloadOutcome::HostRejected
            };
        }
        if is_superseded() {
            return ReloadOutcome::Superseded;
        }
        self.check_app_ready_for_tokens(self.app_ready_check_timeout(), Some(expected_active));
        if is_superseded() {
            return ReloadOutcome::Superseded;
        }
        self.host.emit("appReloaded", &json!({}));
        if is_superseded() {
            ReloadOutcome::Superseded
        } else {
            ReloadOutcome::Reloaded
        }
    }

    /// Reload used by preview sessions: never waits for readiness.
    pub(crate) fn reload_without_waiting(&self) -> bool {
        self.reload_without_waiting_for(None) == ReloadOutcome::Reloaded
    }

    pub(crate) fn clear_next_if_unchanged(
        &self,
        expected_gen: u64,
        installed_id: &str,
        previous_next_id: Option<&str>,
    ) {
        let _guard = self.plugin.next_bundle_lock.lock_or_recover();
        let storage_coord = self.storage_coord();
        let _storage_guard = storage_coord.lock.lock_or_recover();
        let live_next = self.next_bundle_quiet();
        let live_next_id = live_next.as_ref().map(|queued| queued.id());
        let unchanged = self
            .plugin
            .next_bundle_generation
            .load(std::sync::atomic::Ordering::SeqCst)
            == expected_gen
            && live_next_id == previous_next_id;
        if live_next_id == Some(installed_id) || unchanged {
            self.clear_next_bundle_locked();
        }
    }

    fn restore_reset_state_if_active_generation_matches(
        &self,
        previous: &crate::engine::store::ResetState,
        expected_next_gen: u64,
        expected_active: (u64, u64),
        restore_target_status: Option<(&str, BundleStatus)>,
    ) -> Option<(u64, u64)> {
        let storage_coord = self.storage_coord();
        let outcome = {
            let _next_guard = self.plugin.next_bundle_lock.lock_or_recover();
            let _storage_guard = storage_coord.lock.lock_or_recover();
            let _active_guard = self.active_bundle_lock.lock_or_recover();
            if self.active_bundle_generation.load(std::sync::atomic::Ordering::SeqCst) != expected_active.0
                || storage_coord.current_rev() != expected_active.1
            {
                None
            } else {
                let mut restored = previous.clone();
                let live_next = self.capture_reset_state().next_bundle_id;
                if self
                    .plugin
                    .next_bundle_generation
                    .load(std::sync::atomic::Ordering::SeqCst)
                    != expected_next_gen
                    || live_next
                        .as_deref()
                        .is_some_and(|live| previous.next_bundle_id.as_deref() != Some(live))
                {
                    restored.next_bundle_id = live_next;
                }
                let restored = self.restore_reset_state_locked(&storage_coord, &restored);
                if let Some((id, previous_status)) = restore_target_status {
                    self.restore_bundle_status_after_failed_activation(id, previous_status);
                }
                Some(restored)
            }
        };
        let (tokens, warning) = outcome?;
        if let Some(warning) = warning {
            self.host.warn(warning);
        }
        Some(tokens)
    }

    pub(crate) fn restore_if_still_owner_with_status(
        &self,
        previous: &crate::engine::store::ResetState,
        expected_next_gen: u64,
        expected_active: (u64, u64),
        restore_target_status: Option<(&str, BundleStatus)>,
        context: &str,
    ) -> bool {
        match self.restore_reset_state_if_active_generation_matches(
            previous,
            expected_next_gen,
            expected_active,
            restore_target_status,
        ) {
            Some(restored_tokens) => {
                if self.current_activation_tokens() == restored_tokens {
                    self.restore_live_bundle();
                    let in_background = self.plugin_state().in_background;
                    if self.current_activation_tokens() == restored_tokens && !in_background {
                        self.check_app_ready_for_tokens(self.app_ready_check_timeout(), Some(restored_tokens));
                    }
                } else {
                    self.host.info(format!(
                        "{context}: skipping live bundle restore because a newer bundle activation superseded it"
                    ));
                }
                true
            }
            None => {
                self.host.info(format!(
                    "{context}: skipping restore because a newer bundle activation superseded it"
                ));
                false
            }
        }
    }

    pub(crate) fn restore_if_still_owner(
        &self,
        previous: &crate::engine::store::ResetState,
        expected_next_gen: u64,
        expected_active: (u64, u64),
        context: &str,
    ) -> bool {
        self.restore_if_still_owner_with_status(previous, expected_next_gen, expected_active, None, context)
    }

    pub(crate) fn should_restore_after_reload_failure(&self, outcome: ReloadOutcome, attempted: &BundleInfo) -> bool {
        if outcome == ReloadOutcome::Superseded {
            return false;
        }
        if outcome != ReloadOutcome::AppReadyNotReceived || self.is_preview_state_active() || attempted.is_builtin() {
            return true;
        }
        let live = self.get_bundle_info(Some(attempted.id()));
        live.is_builtin() || live.status() == BundleStatus::Success
    }

    /// Stages `bundle`, reloads, finalizes (or restores on host rejection / leaves to watchdog on timeout).
    pub(crate) fn apply_downloaded_bundle(&self, bundle: &BundleInfo) -> DirectApplyOutcome {
        let _step = self.begin_native_step(STEP_SET, step_version(bundle), bundle.id());
        let Some(staged) = self.stage_pending_reload_atomic(bundle, false) else {
            self.host.error(format!(
                "Direct update failed to stage downloaded bundle: {}",
                bundle.id()
            ));
            return DirectApplyOutcome::HostRejected;
        };
        let outcome = self.reload_app_outcome_for(Some(staged.active_tokens));
        match outcome {
            ReloadOutcome::Reloaded => {
                if self.current_activation_tokens() != staged.active_tokens {
                    self.host
                        .info("Direct update reload superseded by a newer bundle activation");
                    return DirectApplyOutcome::Superseded;
                }
                self.finalize_pending_reload(bundle, &staged.previous_name);
                self.clear_next_if_unchanged(
                    staged.queue_generation,
                    bundle.id(),
                    staged.previous_state.next_bundle_id.as_deref(),
                );
                DirectApplyOutcome::Applied
            }
            ReloadOutcome::Superseded => {
                self.host
                    .info("Direct update reload superseded by a newer bundle activation; skipping restore");
                DirectApplyOutcome::Superseded
            }
            ReloadOutcome::HostRejected | ReloadOutcome::AppReadyNotReceived => {
                if outcome == ReloadOutcome::AppReadyNotReceived
                    && self.current_activation_tokens() != staged.active_tokens
                {
                    self.host
                        .info("Direct update reload superseded by a newer bundle activation; skipping restore");
                    DirectApplyOutcome::Superseded
                } else if self.should_restore_after_reload_failure(outcome, bundle) {
                    self.restore_if_still_owner(
                        &staged.previous_state,
                        staged.queue_generation,
                        staged.active_tokens,
                        "Direct update reload failed",
                    );
                    self.host.error(format!(
                        "Direct update reload failed after staging bundle: {}",
                        bundle.id()
                    ));
                    DirectApplyOutcome::HostRejected
                } else {
                    self.clear_next_bundle_if_matches(bundle.id());
                    self.host.error(format!(
                        "Direct update reload did not confirm in time after staging bundle: {}",
                        bundle.id()
                    ));
                    DirectApplyOutcome::DeferredToWatchdog
                }
            }
        }
    }

    fn restore_bundle_status_after_failed_activation(&self, id: &str, previous_status: BundleStatus) {
        if id == ID_BUILTIN || previous_status == BundleStatus::Pending {
            return;
        }
        let live = self.get_bundle_info_quiet(Some(id));
        if live.status() == BundleStatus::Pending {
            self.set_bundle_status_quiet(id, previous_status);
        }
    }

    pub(crate) fn restore_failed_set_activation(
        &self,
        id: &str,
        attempt: &crate::engine::store::SetBundleAttempt,
        context: &str,
        recheck_app_ready: bool,
    ) -> bool {
        let storage_coord = self.storage_coord();
        let outcome = {
            let _next_guard = self.plugin.next_bundle_lock.lock_or_recover();
            let _storage_guard = storage_coord.lock.lock_or_recover();
            let _active_guard = self.active_bundle_lock.lock_or_recover();
            if self.active_bundle_generation.load(std::sync::atomic::Ordering::SeqCst) != attempt.active_generation
                || storage_coord.current_rev() != attempt.storage_activation_rev
            {
                None
            } else {
                let mut restored = attempt.previous_state.clone();
                let live_next = self.capture_reset_state().next_bundle_id;
                if self
                    .plugin
                    .next_bundle_generation
                    .load(std::sync::atomic::Ordering::SeqCst)
                    != attempt.queue_generation
                    || live_next
                        .as_deref()
                        .is_some_and(|live| attempt.previous_state.next_bundle_id.as_deref() != Some(live))
                {
                    restored.next_bundle_id = live_next;
                }
                let restored = self.restore_reset_state_locked(&storage_coord, &restored);
                self.restore_bundle_status_after_failed_activation(id, attempt.previous_status);
                Some(restored)
            }
        };
        match outcome {
            Some((restored_tokens, warning)) => {
                if let Some(warning) = warning {
                    self.host.warn(warning);
                }
                if self.current_activation_tokens() == restored_tokens {
                    self.restore_live_bundle();
                    let in_background = self.plugin_state().in_background;
                    if recheck_app_ready && !in_background && self.current_activation_tokens() == restored_tokens {
                        self.check_app_ready_for_tokens(self.app_ready_check_timeout(), Some(restored_tokens));
                    }
                } else {
                    self.host.info(format!(
                        "{context}: skipping live bundle restore because a newer bundle activation superseded it"
                    ));
                }
                true
            }
            None => {
                self.host.info(format!(
                    "{context}: skipping restore because a newer bundle activation superseded it"
                ));
                false
            }
        }
    }

    /// `set(id)` from JavaScript: switch and reload.
    pub(crate) fn set_and_reload(&self, id: &str) -> Result<BundleInfo, super::Rejection> {
        self.host.info(format!("Setting active bundle {id}"));
        let candidate = self.get_bundle_info(Some(id));
        if !candidate.is_builtin() && self.bundle_exists(id) {
            self.require_version_not_below_builtin(candidate.version_name())
                .map_err(|error| super::Rejection::with_code(error.message, "VERSION_BELOW_NATIVE"))?;
        }
        let _step = (!candidate.is_builtin()).then(|| self.begin_native_step(STEP_SET, step_version(&candidate), id));
        let Some(attempt) = self.set_bundle_for_reload(id, true) else {
            return Err(super::Rejection::new(format!("Update failed, id {id} does not exist.")));
        };
        let attempt_tokens = (attempt.active_generation, attempt.storage_activation_rev);
        let is_preview = self.plugin_state().preview_session_enabled;
        let outcome = if is_preview {
            self.reload_without_waiting_for(Some(attempt_tokens))
        } else {
            self.reload_app_outcome_for(Some(attempt_tokens))
        };
        if outcome == ReloadOutcome::Superseded {
            self.host.info("Set reload superseded by a newer bundle activation");
            return Err(super::Rejection::new(
                "Set reload superseded by a newer bundle activation",
            ));
        }
        if outcome != ReloadOutcome::Reloaded {
            if self.should_restore_after_reload_failure(outcome, &candidate) {
                self.restore_failed_set_activation(id, &attempt, "Set reload failed", !is_preview);
            }
            let message = if is_preview {
                format!("Reload failed after setting preview bundle {id}")
            } else {
                format!("Reload failed after setting bundle {id}")
            };
            return Err(super::Rejection::new(message));
        }
        if self.current_activation_tokens() != attempt_tokens {
            self.host.info("Set reload superseded by a newer bundle activation");
            return Err(super::Rejection::new(
                "Set reload superseded by a newer bundle activation",
            ));
        }
        let bundle = self.get_bundle_info(Some(id));
        if is_preview && self.plugin_state().preview_session_enabled {
            self.record_preview_bundle(&bundle, None);
        }
        self.emit_set_event(&bundle);
        self.show_preview_notice_if_needed();
        Ok(bundle)
    }

    /// `reload()` from JavaScript: applies a pending bundle first when there is one.
    pub(crate) fn reload_with_pending(&self) -> Result<(), super::Rejection> {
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
        if let Some(next) =
            next.filter(|next| !self.is_preview_state_active() && !next.is_error() && next.id() != current.id())
        {
            if !next.is_builtin() {
                self.require_version_not_below_builtin(next.version_name())
                    .map_err(|error| super::Rejection::with_code(error.message, "VERSION_BELOW_NATIVE"))?;
            }
            let _step = (!next.is_builtin()).then(|| self.begin_native_step(STEP_SET, step_version(&next), next.id()));
            let initial_next_id = next.id().to_string();
            self.host.info(format!(
                "Applying pending bundle before reload: {}",
                next.version_name()
            ));
            let staged = if next.is_builtin() {
                self.stage_reset_to_bundle_atomic(ID_BUILTIN, false)
            } else {
                self.stage_pending_reload_atomic(&next, false)
            };
            let Some(staged) = staged else {
                return Err(super::Rejection::new(format!(
                    "Reload failed after applying pending bundle: {}",
                    next.version_name()
                )));
            };
            let outcome = self.reload_app_outcome_for(Some(staged.active_tokens));
            match outcome {
                ReloadOutcome::Reloaded => {
                    if self.current_activation_tokens() != staged.active_tokens {
                        self.host
                            .info("Pending bundle reload superseded by a newer bundle activation");
                        return Err(super::Rejection::new("Reload superseded by a newer bundle activation"));
                    }
                    if next.is_builtin() {
                        self.finalize_reset_transition(&staged.previous_name, false);
                    } else {
                        self.finalize_pending_reload(&next, &staged.previous_name);
                    }
                    self.emit_set_event(&next);
                    self.clear_next_if_unchanged(initial_queue_gen, next.id(), Some(initial_next_id.as_str()));
                    self.show_preview_notice_if_needed();
                    return Ok(());
                }
                ReloadOutcome::Superseded => {
                    self.host
                        .info("Pending bundle reload superseded by a newer bundle activation");
                    return Err(super::Rejection::new("Reload superseded by a newer bundle activation"));
                }
                ReloadOutcome::HostRejected | ReloadOutcome::AppReadyNotReceived => {
                    if self.should_restore_after_reload_failure(outcome, &next) {
                        self.restore_if_still_owner(
                            &staged.previous_state,
                            staged.queue_generation,
                            staged.active_tokens,
                            "Pending bundle reload failed",
                        );
                    } else {
                        self.clear_next_if_unchanged(initial_queue_gen, next.id(), Some(initial_next_id.as_str()));
                    }
                    return Err(super::Rejection::new(format!(
                        "Reload failed after applying pending bundle: {}",
                        next.version_name()
                    )));
                }
            }
        }
        if self.reload_app() {
            self.show_preview_notice_if_needed();
            Ok(())
        } else {
            Err(super::Rejection::new("Reload failed"))
        }
    }

    /// Reset to the pending bundle, the last successful bundle, or builtin.
    pub(crate) fn perform_reset(&self, to_last_successful: bool, use_pending_bundle: bool, internal: bool) -> bool {
        self.perform_reset_for_tokens(to_last_successful, use_pending_bundle, internal, None)
    }

    pub(crate) fn perform_reset_for_tokens(
        &self,
        to_last_successful: bool,
        use_pending_bundle: bool,
        internal: bool,
        expected_active: Option<(u64, u64)>,
    ) -> bool {
        use crate::engine::store::ResetStageOutcome;
        let is_superseded =
            |tokens: Option<(u64, u64)>| tokens.is_some_and(|expected| self.current_activation_tokens() != expected);
        if is_superseded(expected_active) {
            self.host
                .info("Reset superseded by a newer bundle activation before starting");
            return false;
        }
        let fallback = self.fallback_bundle();
        let (pending, initial_queue_gen) = {
            let storage_coord = self.storage_coord();
            let _guard = self.plugin.next_bundle_lock.lock_or_recover();
            let _storage_guard = storage_coord.lock.lock_or_recover();
            let next_gen = self
                .plugin
                .next_bundle_generation
                .load(std::sync::atomic::Ordering::SeqCst);
            (self.next_bundle_quiet(), next_gen)
        };

        if use_pending_bundle {
            let Some(pending) = pending.filter(|pending| !pending.is_error()) else {
                self.host.error("No pending bundle available to reset to");
                return false;
            };
            if !self.can_set(&pending) {
                self.host.error("Pending bundle is not installable");
                return false;
            }
            if !pending.is_builtin() && self.require_version_not_below_builtin(pending.version_name()).is_err() {
                return false;
            }
            let initial_next_id = pending.id().to_string();
            self.host
                .info(format!("Resetting to pending bundle: {}", pending.version_name()));
            let staged = match self.stage_reset_to_bundle_atomic_if(pending.id(), false, expected_active) {
                ResetStageOutcome::Staged(staged) => staged,
                ResetStageOutcome::Superseded => {
                    self.host
                        .info("Reset to pending bundle superseded by a newer bundle activation");
                    return false;
                }
                ResetStageOutcome::Failed => return false,
            };
            let outcome = self.reload_app_outcome_for(Some(staged.active_tokens));
            match outcome {
                ReloadOutcome::Reloaded => {
                    if self.current_activation_tokens() != staged.active_tokens {
                        self.host
                            .info("Reset to pending bundle superseded by a newer bundle activation");
                        return false;
                    }
                    self.finalize_reset_transition(&staged.previous_name, internal);
                    self.emit_set_event(&pending);
                    self.clear_next_if_unchanged(initial_queue_gen, pending.id(), Some(initial_next_id.as_str()));
                    return true;
                }
                ReloadOutcome::Superseded => {
                    self.host
                        .info("Reset to pending bundle superseded by a newer bundle activation");
                    return false;
                }
                ReloadOutcome::HostRejected | ReloadOutcome::AppReadyNotReceived => {
                    // PR #986: do not overwrite a concurrent watchdog rollback with the pre-reload state.
                    let watchdog_handled = self.plugin_state().rolling_back_bundle_id.is_some()
                        || (!pending.is_builtin()
                            && self.get_bundle_info(Some(pending.id())).status() == BundleStatus::Error);
                    if self.should_restore_after_reload_failure(outcome, &pending) && !watchdog_handled {
                        self.restore_if_still_owner_with_status(
                            &staged.previous_state,
                            staged.queue_generation,
                            staged.active_tokens,
                            (!pending.is_builtin()).then_some((pending.id(), staged.previous_target_status)),
                            "Reset to pending bundle failed",
                        );
                    } else {
                        self.clear_next_if_unchanged(initial_queue_gen, pending.id(), Some(initial_next_id.as_str()));
                    }
                    return false;
                }
            }
        }

        let mut builtin_expected_active = expected_active;
        if to_last_successful && !fallback.is_builtin() {
            if self.can_set(&fallback) && self.require_version_not_below_builtin(fallback.version_name()).is_ok() {
                self.host.info(format!("Resetting to: {}", fallback.version_name()));
                match self.stage_reset_to_bundle_atomic_if(fallback.id(), true, expected_active) {
                    ResetStageOutcome::Staged(staged) => {
                        let outcome = self.reload_app_outcome_for(Some(staged.active_tokens));
                        if outcome == ReloadOutcome::Superseded
                            || self.current_activation_tokens() != staged.active_tokens
                        {
                            self.host
                                .info("Reset to fallback bundle superseded by a newer bundle activation");
                            return false;
                        }
                        if outcome == ReloadOutcome::Reloaded {
                            self.finalize_reset_transition(&staged.previous_name, internal);
                            self.emit_set_event(&fallback);
                            return true;
                        }
                        if !internal {
                            if self.should_restore_after_reload_failure(outcome, &fallback) {
                                self.restore_if_still_owner_with_status(
                                    &staged.previous_state,
                                    staged.queue_generation,
                                    staged.active_tokens,
                                    Some((fallback.id(), staged.previous_target_status)),
                                    "Reset to fallback bundle failed",
                                );
                            }
                            return false;
                        }
                        builtin_expected_active = Some(staged.active_tokens);
                        self.host
                            .warn("Fallback reload failed during internal reset, resetting to builtin instead");
                    }
                    ResetStageOutcome::Superseded => {
                        self.host
                            .info("Reset to fallback bundle superseded by a newer bundle activation");
                        return false;
                    }
                    ResetStageOutcome::Failed => {
                        if !internal {
                            return false;
                        }
                        self.host.warn(
                            "Fallback bundle could not be staged during internal reset, resetting to builtin instead",
                        );
                    }
                }
            } else {
                self.host
                    .warn("Fallback bundle is not installable, resetting to builtin instead");
            }
        }

        if is_superseded(builtin_expected_active) {
            self.host
                .info("Reset to builtin superseded by a newer bundle activation");
            return false;
        }
        self.host.info("Resetting to builtin version");
        let Some(staged) = self.prepare_reset_transition_atomic_if(builtin_expected_active) else {
            self.host
                .info("Reset to builtin superseded by a newer bundle activation");
            return false;
        };
        match self.reload_app_outcome_for(Some(staged.active_tokens)) {
            ReloadOutcome::Reloaded => {
                if self.current_activation_tokens() != staged.active_tokens {
                    self.host
                        .info("Reset to builtin superseded by a newer bundle activation");
                    return false;
                }
                self.finalize_reset_transition(&staged.previous_name, internal);
                true
            }
            ReloadOutcome::Superseded => {
                self.host
                    .info("Reset to builtin superseded by a newer bundle activation");
                false
            }
            ReloadOutcome::HostRejected | ReloadOutcome::AppReadyNotReceived => {
                if !internal {
                    self.restore_if_still_owner(
                        &staged.previous_state,
                        staged.queue_generation,
                        staged.active_tokens,
                        "Reset to builtin failed",
                    );
                }
                false
            }
        }
    }

    /// `notifyAppReady()`: confirms the current bundle.
    pub(crate) fn notify_app_ready(&self, reported_generation: Option<i64>, host_validated: bool) -> Value {
        let current = self.current_bundle();
        if !host_validated && !self.accepts_ready_call(reported_generation) {
            self.host
                .info("Ignoring notifyAppReady from a page that is no longer current");
            return json!({ "bundle": current.to_js() });
        }
        let auto_delete_previous = self.plugin_config().auto_delete_previous;
        let plan = {
            let _confirmation = self
                .plugin
                .confirmation
                .lock()
                .unwrap_or_else(|poison| poison.into_inner());
            let latest = self.current_bundle_quiet();
            if latest.id() != current.id() || (!latest.is_builtin() && latest.is_error()) {
                None
            } else {
                let plan = self.set_success_quiet_plan(current.id(), auto_delete_previous);
                self.clear_incomplete_download_retry_state(current.id(), current.version_name());
                Some(plan)
            }
        };
        let Some(plan) = plan else {
            self.host.info(format!(
                "Ignoring notifyAppReady because bundle {} is no longer eligible for confirmation",
                current.id()
            ));
            return json!({ "bundle": self.current_bundle().to_js() });
        };
        if let Some(engine) = self.weak_self().upgrade() {
            engine.finish_set_success(plan);
        }
        self.report_app_launch_ready(&current);
        self.host.info(format!(
            "Current bundle loaded successfully. ['notifyAppReady()' was called] {}",
            current.id()
        ));
        self.signal_app_ready();
        self.clear_incoming_preview_transition();
        self.preview_loader(false, "notify-app-ready");
        json!({ "bundle": self.current_bundle().to_js() })
    }

    /// One-shot read of the bundle that was rolled back.
    pub(crate) fn take_failed_update(&self) -> Value {
        let Some(raw) = self
            .kv_text(keys::LAST_FAILED_BUNDLE)
            .filter(|raw| !raw.trim().is_empty())
        else {
            return Value::Null;
        };
        self.kv_write(keys::LAST_FAILED_BUNDLE, None);
        match BundleInfo::from_stored_json(&raw) {
            Some(bundle) if !bundle.is_unknown() => json!({ "bundle": bundle.to_js() }),
            _ => {
                self.host.error("Failed to parse failed bundle info");
                Value::Null
            }
        }
    }

    // ---- splash screen -----------------------------------------------------------------------

    pub(crate) fn show_splashscreen_without_timeout(&self) {
        self.plugin_state().background_splash_shown = true;
        self.hook(hooks::SPLASH, json!({ "action": "show" }));
    }

    pub(crate) fn arm_splashscreen_timeout_if_needed(&self) {
        let (timeout, generation) = {
            let mut state = self.plugin_state();
            let timeout = state.config.auto_splashscreen_timeout_ms;
            if timeout == 0 || state.splash_timer_active || state.auto_splashscreen_timed_out {
                return;
            }
            if state.in_background {
                state.background_splash_shown = true;
                return;
            }
            state.splash_timer_active = true;
            let generation = self
                .plugin
                .splash_timer
                .fetch_add(1, std::sync::atomic::Ordering::SeqCst)
                + 1;
            (timeout, generation)
        };
        let weak = self.weak_self();
        let started = self.spawn("app-ready-timeout", move || {
            let Some(engine) = Engine::sleep_unless_dropped(&weak, Duration::from_millis(timeout)) else {
                return;
            };
            {
                let mut state = engine.plugin_state();
                if engine.plugin.splash_timer.load(std::sync::atomic::Ordering::SeqCst) != generation {
                    return;
                }
                state.splash_timer_active = false;
                state.auto_splashscreen_timed_out = true;
            }
            engine
                .host
                .info("autoSplashscreen timeout reached, hiding splashscreen");
            engine.hook(hooks::SPLASH, json!({ "action": "hide" }));
        });
        if !started {
            let mut state = self.plugin_state();
            if self.plugin.splash_timer.load(std::sync::atomic::Ordering::SeqCst) == generation {
                state.splash_timer_active = false;
            }
        }
    }

    pub(crate) fn show_splashscreen(&self) {
        {
            let mut state = self.plugin_state();
            state.background_splash_shown = state.in_background;
            state.auto_splashscreen_timed_out = false;
            state.splash_timer_active = false;
            self.plugin
                .splash_timer
                .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        }
        self.hook(hooks::SPLASH, json!({ "action": "show" }));
        self.arm_splashscreen_timeout_if_needed();
    }

    pub(crate) fn hide_splashscreen(&self) {
        {
            let mut state = self.plugin_state();
            state.background_splash_shown = false;
            state.splash_timer_active = false;
            self.plugin
                .splash_timer
                .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        }
        self.hook(hooks::SPLASH, json!({ "action": "hide" }));
    }
}

#[cfg(test)]
mod tests {
    use super::ready_generation_script;

    /// Byte-identical to the script the Android and iOS hosts used to build.
    #[test]
    fn ready_generation_script_stamps_notify_app_ready() {
        let script = ready_generation_script(7);
        assert_eq!(
            script,
            "(function(){window.__CAPGO_READY_GEN=7;if(window.__capgoReadyBridge)return;function arm(){var cap=window.Capacitor;if(!cap||typeof cap.nativePromise!=='function'||cap.__capgoNativePromise)return false;var orig=cap.nativePromise.bind(cap);cap.nativePromise=function(pluginName,methodName,options){if(pluginName==='CapacitorUpdater'&&methodName==='notifyAppReady'){var next={};if(options&&typeof options==='object'){for(var k in options){if(Object.prototype.hasOwnProperty.call(options,k))next[k]=options[k];}}next.loadGeneration=window.__CAPGO_READY_GEN;options=next;}return orig(pluginName,methodName,options);};cap.__capgoNativePromise=true;window.__capgoReadyBridge=true;return true;}if(!arm()){var n=0;var t=setInterval(function(){if(arm()||++n>100)clearInterval(t);},20);}})();"
        );
        assert!(script.contains("window.__CAPGO_READY_GEN=7;"));
        assert!(script.contains("methodName==='notifyAppReady'"));
        assert!(script.contains("next.loadGeneration=window.__CAPGO_READY_GEN"));
        assert!(!script.contains("plugin.notifyAppReady="));
    }
}
