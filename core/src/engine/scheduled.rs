//! Downloads run as jobs of the host's scheduler (Android WorkManager): they wait for
//! the network, retry with the scheduler's backoff and survive the app process.
//!
//! The engine keeps the download logic. When the host answers the `scheduleDownload`
//! hook, the engine writes the job (request + engine settings) to
//! `<storageRoot>/capgo_download_jobs/<id>.json` and the caller waits. The host's job
//! runs `runScheduledDownload {id}`, which performs one attempt of the normal transfer
//! and install and answers `success`, `retry` (the scheduler backs off and runs it
//! again, resuming the partial file) or `failure`. The final result wakes the waiting
//! caller, which carries on exactly like an in-process download (events, `setNext`,
//! direct update, the JavaScript promise). A job whose caller is gone (the process
//! died) still records the bundle: the next update check finds it downloaded.

use std::collections::HashMap;
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::Ordering;
use std::sync::{Condvar, Mutex, MutexGuard, OnceLock};
use std::time::Duration;

use serde_json::{json, Value};

use super::download::{is_retryable_download_error, Cancel, DownloadRequest};
use super::fsutil;
use super::plugin::hooks;
use super::Engine;
use crate::bundle::BundleInfo;
use crate::error::{CoreError, CoreResult};
use crate::host::HostLog;

pub(crate) const JOBS_DIR: &str = "capgo_download_jobs";
/// How often a waiting caller re-checks cancellation and engine release.
const WAIT_TICK: Duration = Duration::from_millis(500);

/// How a scheduled download ended for its waiting caller.
pub(crate) enum Scheduled {
    /// The job finished; a failure already has its ERROR record.
    Settled(CoreResult<BundleInfo>),
    /// The job was cancelled (bundle deleted, reset) before it finished.
    Cancelled,
    /// The engine was released (plugin destroyed): the job goes on without this caller.
    Detached,
}

struct Waiter {
    storage_root: PathBuf,
    version: String,
    /// Failed attempts the scheduler will retry.
    retries: u32,
    outcome: Option<Scheduled>,
}

struct RunningJob {
    storage_root: PathBuf,
    version: String,
    cancel: Cancel,
}

/// Process-wide: the job may run on another engine of the process (a worker started
/// before the plugin loaded) than the one waiting for it.
#[derive(Default)]
struct Jobs {
    waiters: HashMap<String, Waiter>,
    /// Attempts running in this process, by job id.
    running: HashMap<String, RunningJob>,
}

#[derive(Default)]
struct Registry {
    jobs: Mutex<Jobs>,
    changed: Condvar,
}

fn registry() -> &'static Registry {
    static REGISTRY: OnceLock<Registry> = OnceLock::new();
    REGISTRY.get_or_init(Registry::default)
}

fn jobs() -> MutexGuard<'static, Jobs> {
    registry().jobs.lock().unwrap_or_else(|poison| poison.into_inner())
}

/// Tells the caller waiting for job `id` (if any) that an attempt failed and is retried.
fn count_retry(id: &str) {
    if let Some(waiter) = jobs().waiters.get_mut(id) {
        waiter.retries += 1;
    }
    registry().changed.notify_all();
}

/// Hands the final outcome to the caller waiting for job `id` (if any).
fn publish(id: &str, outcome: Scheduled) {
    let mut jobs = jobs();
    if let Some(waiter) = jobs.waiters.get_mut(id) {
        waiter.outcome = Some(outcome);
    }
    drop(jobs);
    registry().changed.notify_all();
}

/// Scheduled download attempts running in this process.
pub(crate) fn running_jobs() -> usize {
    jobs().running.len()
}

fn failure_reply(error: &CoreError) -> Value {
    json!({ "result": "failure", "error": { "code": error.code, "message": error.message } })
}

impl Engine {
    fn jobs_dir(&self) -> PathBuf {
        self.config().storage_root.join(JOBS_DIR)
    }

    fn job_path(&self, id: &str) -> PathBuf {
        self.jobs_dir().join(format!("{id}.json"))
    }

    /// Ids of the scheduled downloads not finished yet.
    pub(crate) fn pending_job_ids(&self) -> Vec<String> {
        let Ok(entries) = fs::read_dir(self.jobs_dir()) else {
            return Vec::new();
        };
        entries
            .filter_map(Result::ok)
            .filter_map(|entry| {
                entry
                    .file_name()
                    .to_string_lossy()
                    .strip_suffix(".json")
                    .map(str::to_string)
            })
            .collect()
    }

    /// Settings a job needs when it runs on an engine the plugin did not configure
    /// (process started by the scheduler): endpoints, identity, public key, timeouts.
    fn job_settings(&self) -> Value {
        let config = self.config();
        json!({
            "appId": config.app_id,
            "pluginVersion": config.plugin_version,
            "versionBuild": config.version_build,
            "versionCode": config.version_code,
            "versionOs": config.version_os,
            "deviceId": config.device_id,
            "customId": config.custom_id,
            "defaultChannel": config.default_channel,
            "installSource": config.install_source,
            "updateUrl": config.update_url,
            "statsUrl": config.stats_url,
            "channelUrl": config.channel_url,
            "isEmulator": config.is_emulator,
            "isProd": config.is_prod,
            "previewSession": config.preview_session,
            "allowHttpsToHttpRedirect": config.allow_https_to_http_redirect,
            "httpsOnly": config.https_only,
            "builtinMinimum": config.builtin_minimum,
            "http3": config.http3,
            "encryptionCompiled": config.encryption_compiled,
            "timeoutMs": config.timeout_ms,
            "publicKey": config.public_key,
        })
    }

    /// Job `id` downloads a manifest (its partial files are named by file, not job).
    pub(crate) fn job_has_manifest(&self, id: &str) -> bool {
        fsutil::read_file_limited(&self.job_path(id), fsutil::MAX_METADATA_FILE_BYTES)
            .ok()
            .and_then(|bytes| serde_json::from_slice::<Value>(&bytes).ok())
            .is_some_and(|job| job["request"]["manifest"].is_array())
    }

    fn remove_job(&self, id: &str) {
        let path = self.job_path(id);
        let _state = jobs();
        let _ = fs::remove_file(&path);
    }

    /// Removes a job and its partial download files.
    fn discard_job(&self, id: &str) {
        self.remove_job(id);
        let storage = self.config().storage_root.clone();
        for name in [
            format!("temp_{id}.tmp"),
            format!("temp_{id}.plain"),
            format!("update_{id}.dat"),
        ] {
            let _ = fs::remove_file(storage.join(name));
        }
    }

    /// Offers the transfer of a started download to the host's scheduler. `None`: the
    /// host does not schedule downloads (iOS) and the caller runs it in-process.
    pub(crate) fn schedule_download(
        &self,
        request: &DownloadRequest,
        record: &BundleInfo,
        cancel: &Cancel,
    ) -> Option<Scheduled> {
        let id = record.id().to_string();
        let mut job_request = request.clone();
        job_request.id = Some(id.clone());
        let job = json!({ "request": job_request.to_json(), "settings": self.job_settings() });
        // Written before the hook: the scheduler may start the job right away.
        if fs::create_dir_all(self.jobs_dir()).is_err()
            || fsutil::write_atomically(&self.job_path(&id), job.to_string().as_bytes()).is_err()
        {
            return None;
        }
        if !self.hand_to_scheduler(&id, &request.version, false) {
            self.remove_job(&id);
            return None;
        }
        self.host.info(format!(
            "Download of {} scheduled (job {id}), waiting for it",
            request.version
        ));
        Some(self.await_scheduled(&id, &request.version, cancel))
    }

    /// Registers the caller of job `id` and asks the host to run it (`replace` tells the
    /// scheduler to replace an orphaned queued job unless one is already running).
    /// `false`: the host does not schedule downloads.
    fn hand_to_scheduler(&self, id: &str, version: &str, replace: bool) -> bool {
        let storage_root = self.effective_storage_root();
        jobs().waiters.insert(
            id.to_string(),
            Waiter {
                storage_root,
                version: version.to_string(),
                retries: 0,
                outcome: None,
            },
        );
        let scheduled = self
            .hook(
                hooks::SCHEDULE_DOWNLOAD,
                json!({ "id": id, "version": version, "replace": replace }),
            )
            .and_then(|reply| reply.get("scheduled").and_then(Value::as_bool))
            .unwrap_or(false);
        if !scheduled {
            jobs().waiters.remove(id);
        }
        scheduled
    }

    /// Waits for a scheduled job of `version` an earlier process started: the process
    /// died, the scheduler kept the job (and its partial file). `None` when there is no
    /// such job or nobody runs it; the caller then downloads again.
    pub(crate) fn adopt_scheduled_download(&self, version: &str) -> Option<CoreResult<BundleInfo>> {
        let (record, request) = self.pending_job_ids().into_iter().find_map(|id| {
            let request = fsutil::read_file_limited(&self.job_path(&id), fsutil::MAX_METADATA_FILE_BYTES)
                .ok()
                .and_then(|bytes| serde_json::from_slice::<Value>(&bytes).ok())
                .and_then(|job| DownloadRequest::from_json(&job["request"]).ok())
                .filter(|request| request.version == version)?;
            let record = self.get_bundle_info(Some(&id));
            (record.is_downloading() && record.version_name() == version).then_some((record, request))
        })?;
        let id = record.id();
        let (already_waiting, running_here) = {
            let state = jobs();
            (state.waiters.contains_key(id), state.running.contains_key(id))
        };
        if already_waiting || !self.hand_to_scheduler(id, &request.version, !running_here) {
            return None;
        }
        self.host.info(format!(
            "Resuming the scheduled download of {} started before the app restarted",
            request.version
        ));
        let cancel = self.register_download_token(id, &request.version);
        let outcome = self.await_scheduled(id, &request.version, &cancel);
        self.unregister_download_token(&cancel);
        Some(self.scheduled_result(&request, &record, outcome))
    }

    /// Blocks until job `id` ends, is cancelled, or the engine is released. Without a
    /// network the job waits for it, so this can take as long as the device stays offline.
    fn await_scheduled(&self, id: &str, version: &str, cancel: &Cancel) -> Scheduled {
        crate::host::release_method_lane();
        self.scheduled_download_waiting(version, true);
        let registry = registry();
        let mut seen_retries = 0;
        let mut jobs = jobs();
        let outcome = loop {
            let Some(waiter) = jobs.waiters.get_mut(id) else {
                break Scheduled::Cancelled;
            };
            if let Some(outcome) = waiter.outcome.take() {
                break outcome;
            }
            if self.downloads_detached.load(Ordering::SeqCst) {
                break Scheduled::Detached;
            }
            if cancel.is_cancelled() {
                break Scheduled::Cancelled;
            }
            if waiter.retries > seen_retries {
                seen_retries = waiter.retries;
                drop(jobs);
                self.scheduled_download_retrying(version);
                jobs = self::jobs();
                continue;
            }
            jobs = registry
                .changed
                .wait_timeout(jobs, WAIT_TICK)
                .unwrap_or_else(|poison| poison.into_inner())
                .0;
        };
        jobs.waiters.remove(id);
        drop(jobs);
        self.scheduled_download_waiting(version, false);
        outcome
    }

    /// Result of a scheduled download for its caller, like the in-process one.
    pub(crate) fn scheduled_result(
        &self,
        request: &DownloadRequest,
        record: &BundleInfo,
        scheduled: Scheduled,
    ) -> CoreResult<BundleInfo> {
        match scheduled {
            Scheduled::Settled(result) => result,
            Scheduled::Cancelled => {
                let error = CoreError::new("download_stopped", "Download cancelled");
                // A deleted bundle keeps its delete: only a live record becomes ERROR.
                if self.get_bundle_info(Some(record.id())).is_downloading() {
                    self.settle_download(request, record, Err(error))
                } else {
                    Err(error)
                }
            }
            Scheduled::Detached => Err(CoreError::new(
                "download_detached",
                "The updater was released; the scheduled download continues in the background",
            )),
        }
    }

    /// `runScheduledDownload {id}`: one attempt of scheduled job `id`.
    /// Answers `{result: "success" | "retry" | "failure", bundle?, error?}`.
    pub fn run_scheduled_download(&self, id: &str) -> Value {
        if !self.plugin_state().loaded {
            self.stats.participated_in_ownership.store(true, Ordering::SeqCst);
        }
        let start_reset_epoch = self.reset_epoch.load(Ordering::SeqCst);
        let job_file = self.job_path(id);
        let job = fsutil::read_file_limited(&job_file, fsutil::MAX_METADATA_FILE_BYTES)
            .ok()
            .and_then(|bytes| serde_json::from_slice::<Value>(&bytes).ok());
        let request = job
            .as_ref()
            .and_then(|job| job.get("request"))
            .and_then(|request| DownloadRequest::from_json(request).ok());
        let (Some(mut job), Some(request)) = (job, request) else {
            // Cancelled (or never written): nothing to run.
            let error = CoreError::new("download_obsolete", "Scheduled download no longer exists");
            publish(id, Scheduled::Settled(Err(error.clone())));
            return failure_reply(&error);
        };
        let had_prior_attempt = job.get("attempted").and_then(Value::as_bool).unwrap_or(false);
        if !self.plugin_state().loaded {
            // Engine created for the job alone (no plugin in this process yet).
            if let Err(error) = self.configure(job.get("settings").unwrap_or(&Value::Null)) {
                self.host
                    .error(format!("Scheduled download settings rejected: {}", error.message));
                self.discard_job(id);
                publish(id, Scheduled::Settled(Err(error.clone())));
                return failure_reply(&error);
            }
            self.restore_pending_stats_for_headless();
        }
        let record = self.get_bundle_info(Some(id));
        if !record.is_downloading() || record.version_name() != request.version {
            self.host.info(format!(
                "Scheduled download {id} is obsolete (bundle deleted or settled)"
            ));
            self.discard_job(id);
            let error = CoreError::new("download_obsolete", "Scheduled download no longer exists");
            publish(id, Scheduled::Settled(Err(error.clone())));
            return failure_reply(&error);
        }
        let attempted_bytes = if !had_prior_attempt {
            if let Some(object) = job.as_object_mut() {
                object.insert("attempted".into(), json!(true));
            }
            serde_json::to_vec(&job).ok()
        } else {
            None
        };
        let cancel = Cancel::default();
        let storage_root = self.effective_storage_root();
        {
            // Never let two overlapping attempts of the same job share `temp_{id}.tmp`.
            let deadline = std::time::Instant::now() + Duration::from_secs(5);
            let mut state = jobs();
            while let Some(previous) = state.running.get(id) {
                previous.cancel.0.store(true, Ordering::SeqCst);
                let now = std::time::Instant::now();
                if now >= deadline {
                    return json!({
                        "result": "retry",
                        "error": {
                            "code": "download_stopped",
                            "message": "Previous download attempt still unwinding"
                        }
                    });
                }
                let (guard, result) = registry()
                    .changed
                    .wait_timeout(state, deadline - now)
                    .unwrap_or_else(|poison| poison.into_inner());
                state = guard;
                if result.timed_out() && state.running.contains_key(id) {
                    return json!({
                        "result": "retry",
                        "error": {
                            "code": "download_stopped",
                            "message": "Previous download attempt still unwinding"
                        }
                    });
                }
            }
            state.running.insert(
                id.to_string(),
                RunningJob {
                    storage_root,
                    version: request.version.clone(),
                    cancel: cancel.clone(),
                },
            );
            if let Some(bytes) = attempted_bytes.as_deref() {
                if job_file.exists() {
                    let _ = fsutil::write_atomically(&job_file, bytes);
                }
            }
        }
        self.register_existing_download_token(id, &request.version, &cancel);
        let result = self.transfer_and_install(&request, &record, &cancel, true, start_reset_epoch);
        {
            let mut state = jobs();
            if state
                .running
                .get(id)
                .is_some_and(|current| std::sync::Arc::ptr_eq(&current.cancel.0, &cancel.0))
            {
                state.running.remove(id);
            }
        }
        registry().changed.notify_all();
        self.unregister_download_token(&cancel);
        match result {
            Ok(installed) => {
                self.remove_job(id);
                let reply = json!({ "result": "success", "bundle": installed.to_raw() });
                publish(id, Scheduled::Settled(Ok(installed)));
                reply
            }
            // Stopped by the scheduler (constraints lost, time limit): it runs the job again.
            // A cancel also lands here; the scheduler then drops the job.
            Err(error) if error.code == "download_stopped" => {
                self.host.info(format!("Scheduled download {id} stopped"));
                // Waiting for the constraints again is a retry for the caller too (a direct
                // update stops holding the launch). A cancelled job is gone: nothing to retry.
                if self.job_path(id).exists() {
                    count_retry(id);
                }
                json!({ "result": "retry", "error": { "code": error.code, "message": error.message } })
            }
            Err(error) if is_retryable_download_error(&error) => {
                self.host.warn(format!(
                    "Scheduled download {id} failed ({}), the scheduler retries it",
                    error.message
                ));
                count_retry(id);
                json!({ "result": "retry", "error": { "code": error.code, "message": error.message } })
            }
            Err(mut error) => {
                if had_prior_attempt {
                    error.pre_request_refusal = false;
                }
                let reply = failure_reply(&error);
                let settled = self.settle_download(&request, &record, Err(error));
                self.discard_job(id);
                publish(id, Scheduled::Settled(settled));
                reply
            }
        }
    }

    /// `stopScheduledDownload {id}`: the scheduler stopped the job; abort its attempt.
    pub fn stop_scheduled_download(&self, id: &str) {
        if let Some(entry) = jobs().running.get(id) {
            entry.cancel.0.store(true, Ordering::SeqCst);
        }
    }

    fn job_version(&self, id: &str) -> Option<String> {
        fs::read(self.job_path(id))
            .ok()
            .and_then(|bytes| serde_json::from_slice::<Value>(&bytes).ok())
            .and_then(|job| job["request"]["version"].as_str().map(str::to_string))
    }

    /// True if any pending job file, waiter, or running scheduled attempt targets `version`.
    pub(crate) fn has_pending_job_for_version(&self, version: &str) -> bool {
        if self
            .pending_job_ids()
            .into_iter()
            .any(|id| self.job_version(&id).as_deref() == Some(version))
        {
            return true;
        }
        let root = self.effective_storage_root();
        let state = jobs();
        state
            .waiters
            .values()
            .any(|waiter| waiter.storage_root == root && waiter.version == version)
            || state
                .running
                .values()
                .any(|entry| entry.storage_root == root && entry.version == version)
    }

    /// True if another bundle id (not `exclude_id`) has a pending job, waiter, or running attempt for `version`.
    pub(crate) fn has_other_scheduled_download_for_version(&self, version: &str, exclude_id: &str) -> bool {
        if self
            .pending_job_ids()
            .into_iter()
            .filter(|id| id != exclude_id)
            .any(|id| self.job_version(&id).as_deref() == Some(version))
        {
            return true;
        }
        let root = self.effective_storage_root();
        let state = jobs();
        state
            .waiters
            .iter()
            .any(|(id, waiter)| id != exclude_id && waiter.storage_root == root && waiter.version == version)
            || state
                .running
                .iter()
                .any(|(id, entry)| id != exclude_id && entry.storage_root == root && entry.version == version)
    }

    /// Cancels in-process and scheduled downloads of bundle `id` only, waiting (bounded) until
    /// every active attempt for `id` exits. Leaves sibling downloads of the same version running.
    pub(crate) fn cancel_bundle_download(&self, id: &str, version: &str) -> bool {
        self.cancel_bundle_download_tokens(id);
        self.discard_job(id);
        self.stop_scheduled_download(id);
        publish(id, Scheduled::Cancelled);

        let reply = self.hook(hooks::CANCEL_BUNDLE_DOWNLOAD, json!({ "id": id, "version": version }));
        match reply.and_then(|value| value.get("ok").and_then(Value::as_bool)) {
            Some(true) => {}
            Some(false) => return false,
            None => {
                // Host does not implement bundle-scoped cancellation: fall back to version-wide
                // only when no other bundle id shares this version.
                if !version.is_empty()
                    && !self.has_other_in_process_download_for_version(version, id)
                    && !self.has_other_scheduled_download_for_version(version, id)
                    && !self.host.cancel_version_download(version)
                {
                    return false;
                }
            }
        }

        let deadline = std::time::Instant::now() + Duration::from_secs(10);
        {
            let mut state = jobs();
            while state.running.contains_key(id) {
                let now = std::time::Instant::now();
                if now >= deadline {
                    return false;
                }
                let (guard, result) = registry()
                    .changed
                    .wait_timeout(state, deadline - now)
                    .unwrap_or_else(|poison| poison.into_inner());
                state = guard;
                if result.timed_out() && state.running.contains_key(id) {
                    return false;
                }
            }
        }
        // Let fast in-process transfers unwind synchronously, without blocking delete() on stalled sockets.
        let _ = self.wait_for_in_process_bundle_download(id, Duration::from_millis(250));
        true
    }

    /// Cancels the scheduled downloads of `version` (every one with `None`) after the
    /// host cancelled their jobs: their files go and their callers stop waiting.
    pub(crate) fn cancel_scheduled_downloads(&self, version: Option<&str>) {
        let ids: Vec<String> = self
            .pending_job_ids()
            .into_iter()
            .filter(|id| match version {
                None => true,
                Some(version) => {
                    let job_version = self.job_version(id);
                    let waiting_version = jobs().waiters.get(id).map(|waiter| waiter.version.clone());
                    job_version.as_deref() == Some(version) || waiting_version.as_deref() == Some(version)
                }
            })
            .collect();
        for id in ids {
            self.host.info(format!("Cancelling scheduled download {id}"));
            self.discard_job(&id);
            self.stop_scheduled_download(&id);
            publish(&id, Scheduled::Cancelled);
        }
    }

    /// Cancels the platform jobs of `version`, then their engine side.
    pub(crate) fn cancel_version_download(&self, version: &str) -> bool {
        if !self.host.cancel_version_download(version) {
            return false;
        }
        self.cancel_scheduled_downloads(Some(version));
        true
    }

    /// `detachScheduledDownloads`: the host releases this engine. Callers waiting for a
    /// scheduled download return (`download_detached`); the jobs keep running and record
    /// their bundle themselves.
    pub fn detach_scheduled_downloads(&self) {
        self.downloads_detached.store(true, Ordering::SeqCst);
        registry().changed.notify_all();
        self.notify_in_process_downloads_changed();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::host::MemoryHost;
    use std::sync::Arc;

    #[test]
    fn unscheduled_downloads_leave_no_job() {
        let dir = tempfile::tempdir().unwrap();
        let engine = Engine::new(
            Arc::new(MemoryHost::default()),
            &json!({ "bundleRoot": dir.path().join("versions").to_string_lossy() }),
        )
        .unwrap();
        let record = engine.new_download_record("2.0.0");
        let request = DownloadRequest {
            version: "2.0.0".into(),
            ..Default::default()
        };
        assert!(engine
            .schedule_download(&request, &record, &Cancel::default())
            .is_none());
        assert!(engine.pending_job_ids().is_empty());
        assert!(!jobs().waiters.contains_key(record.id()));
    }

    #[test]
    fn overlapping_scheduled_attempt_keeps_newer_running_token() {
        let dir = tempfile::tempdir().unwrap();
        let engine = Engine::new(
            Arc::new(MemoryHost::default()),
            &json!({
                "bundleRoot": dir.path().join("versions").to_string_lossy(),
                "storageRoot": dir.path().to_string_lossy(),
            }),
        )
        .unwrap();
        let id = "overlap001";
        let old_cancel = Cancel::default();
        let new_cancel = Cancel::default();
        jobs().running.insert(
            id.to_string(),
            RunningJob {
                storage_root: engine.effective_storage_root(),
                version: "2.0.0".into(),
                cancel: new_cancel.clone(),
            },
        );
        // Simulate an older attempt unwinding after a newer attempt replaced jobs().running[id].
        {
            let mut state = jobs();
            if state
                .running
                .get(id)
                .is_some_and(|current| std::sync::Arc::ptr_eq(&current.cancel.0, &old_cancel.0))
            {
                state.running.remove(id);
            }
        }
        assert!(jobs()
            .running
            .get(id)
            .is_some_and(|current| std::sync::Arc::ptr_eq(&current.cancel.0, &new_cancel.0)));
        jobs().running.remove(id);
        let _ = engine;
    }

    #[test]
    fn pending_job_checks_are_scoped_by_storage_root() {
        let dir_a = tempfile::tempdir().unwrap();
        let dir_b = tempfile::tempdir().unwrap();
        let engine_a = Engine::new(
            Arc::new(MemoryHost::default()),
            &json!({
                "bundleRoot": dir_a.path().join("versions").to_string_lossy(),
                "storageRoot": dir_a.path().to_string_lossy(),
            }),
        )
        .unwrap();
        let engine_b = Engine::new(
            Arc::new(MemoryHost::default()),
            &json!({
                "bundleRoot": dir_b.path().join("versions").to_string_lossy(),
                "storageRoot": dir_b.path().to_string_lossy(),
            }),
        )
        .unwrap();
        let root_a = engine_a.effective_storage_root();
        let waiter_id = "scope_waiter_01";
        let running_id = "scope_running_01";
        {
            let mut state = jobs();
            state.waiters.insert(
                waiter_id.to_string(),
                Waiter {
                    storage_root: root_a.clone(),
                    version: "2.0.0".into(),
                    retries: 0,
                    outcome: None,
                },
            );
            state.running.insert(
                running_id.to_string(),
                RunningJob {
                    storage_root: root_a,
                    version: "2.0.0".into(),
                    cancel: Cancel::default(),
                },
            );
        }
        let a_pending = engine_a.has_pending_job_for_version("2.0.0");
        let a_other = engine_a.has_other_scheduled_download_for_version("2.0.0", "other");
        let b_pending = engine_b.has_pending_job_for_version("2.0.0");
        let b_other = engine_b.has_other_scheduled_download_for_version("2.0.0", "other");
        {
            let mut state = jobs();
            state.waiters.remove(waiter_id);
            state.running.remove(running_id);
        }
        assert!(a_pending);
        assert!(a_other);
        assert!(!b_pending);
        assert!(!b_other);
    }
}
