//! Zip bundle downloads and the shared download lifecycle (gates, progress,
//! cancellation, status transitions, post-install actions).

use crate::sync::LockRecover;
use std::fs::{self, OpenOptions};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

use serde_json::{json, Value};

use super::archive::{self, ExtractError};
use super::fsutil;
use super::store::{random_id, remove_path, TEMP_UNZIP_PREFIX};
use super::Engine;
use crate::bundle::{iso8601_now, BundleInfo, BundleStatus};
use crate::crypto;
use crate::error::{CoreError, CoreResult};
use crate::host::HostLog;
use crate::net::NetError;

/// Minimum free space (x2 margin) required before any bundle download.
const MIN_FREE_BYTES: u64 = 50 * 1024 * 1024;
const MAX_ZIP_ATTEMPTS: u32 = 3;
/// Fast inline retries for scheduled downloads (250ms, 500ms) on transient transport/408/5xx errors.
pub(crate) const INLINE_RETRY_BACKOFFS_MS: [u64; 2] = [250, 500];
const INLINE_RETRY_SLEEP_STEP: Duration = Duration::from_millis(25);
const IN_PROCESS_WAIT_TICK: Duration = Duration::from_millis(500);

/// What to do with the bundle once it is installed (PENDING).
#[derive(Debug, Clone, Default)]
pub struct DownloadRequest {
    /// Existing DOWNLOADING record to fill (hosts that schedule downloads
    /// themselves create it up front); a new id is generated otherwise.
    pub id: Option<String>,
    pub url: String,
    pub version: String,
    pub session_key: String,
    pub checksum: String,
    pub manifest: Option<Vec<Value>>,
    pub link: Option<String>,
    pub comment: Option<String>,
    /// Schedule the bundle (`setNextBundle`) or, with `direct_update`, hand it
    /// to the host for an immediate install (`directUpdateFinish` event).
    pub set_next: bool,
    pub direct_update: bool,
    /// Emit `updateAvailable` / `downloadFailed` (hosts whose plugin layer
    /// reports those events itself pass `false`).
    pub emit_events: bool,
    /// Run transfer directly in-process, bypassing the host's `scheduleDownload` hook
    /// (used by `HeadlessUpdateWorker`, which already runs inside WorkManager).
    pub in_process: bool,
}

impl DownloadRequest {
    pub fn from_json(input: &Value) -> CoreResult<Self> {
        let text = |key: &str| input.get(key).and_then(Value::as_str).unwrap_or_default().to_string();
        let version = text("version");
        if version.is_empty() {
            return Err(CoreError::invalid_input("Download called without version"));
        }
        Ok(Self {
            id: input
                .get("id")
                .and_then(Value::as_str)
                .filter(|id| !id.is_empty())
                .map(str::to_string),
            url: text("url"),
            version,
            session_key: text("sessionKey"),
            checksum: text("checksum"),
            manifest: input.get("manifest").and_then(Value::as_array).cloned(),
            link: input.get("link").and_then(Value::as_str).map(str::to_string),
            comment: input.get("comment").and_then(Value::as_str).map(str::to_string),
            set_next: input.get("setNext").and_then(Value::as_bool).unwrap_or(false),
            direct_update: input.get("directUpdate").and_then(Value::as_bool).unwrap_or(false),
            emit_events: input.get("emitEvents").and_then(Value::as_bool).unwrap_or(true),
            in_process: input.get("inProcess").and_then(Value::as_bool).unwrap_or(false),
        })
    }

    /// Inverse of [`DownloadRequest::from_json`] (scheduled download jobs persist it).
    pub fn to_json(&self) -> Value {
        json!({
            "id": self.id,
            "url": self.url,
            "version": self.version,
            "sessionKey": self.session_key,
            "checksum": self.checksum,
            "manifest": self.manifest,
            "link": self.link,
            "comment": self.comment,
            "setNext": self.set_next,
            "directUpdate": self.direct_update,
            "emitEvents": self.emit_events,
            "inProcess": self.in_process,
        })
    }
}

/// Extracts a 3-digit HTTP status following `"Unexpected response code: "` or `"HTTP error: "` anywhere in `message`.
pub(crate) fn extract_http_status_code(message: &str) -> Option<i64> {
    let rest = ["Unexpected response code: ", "HTTP error: "]
        .iter()
        .find_map(|prefix| message.find(prefix).map(|idx| &message[idx + prefix.len()..]))?;
    let bytes = rest.as_bytes();
    if bytes.len() >= 3 && bytes[..3].iter().all(u8::is_ascii_digit) {
        rest[..3].parse::<i64>().ok()
    } else {
        None
    }
}

/// Transfer failures a later attempt can fix: no network, timeouts, truncated bodies and
/// 5xx / 408 / 429 answers. Everything else (checksum, decryption, 4xx, invalid manifest,
/// disk space) is definitive.
pub(crate) fn is_retryable_download_error(error: &CoreError) -> bool {
    match error.code {
        "network_error" | "timeout" | "incomplete_download" => true,
        "http_error" => extract_http_status_code(&error.message).is_some_and(crate::http::is_retryable_http_status),
        _ => false,
    }
}

/// Fast inline retry predicate for scheduled downloads: transient transport failures,
/// HTTP 408, or HTTP 5xx ONLY (never 429, other 4xx, TLS, redirects, crypto, checksum, IO).
pub(crate) fn is_inline_retryable_transfer_error(error: &CoreError) -> bool {
    match error.code {
        "network_error" | "timeout" | "incomplete_download" => true,
        "http_error" | "download_manifest_file_fail" => extract_http_status_code(&error.message)
            .is_some_and(|status| status == 408 || (500..=599).contains(&status)),
        _ => false,
    }
}

/// Sleeps for `delay_ms` in small chunks so cancellation aborts immediately. Returns `false` if cancelled.
pub(crate) fn sleep_cancelable(delay_ms: u64, cancel: &Cancel) -> bool {
    let mut remaining = Duration::from_millis(delay_ms);
    while !remaining.is_zero() {
        if cancel.is_cancelled() {
            return false;
        }
        let step = remaining.min(INLINE_RETRY_SLEEP_STEP);
        std::thread::sleep(step);
        remaining = remaining.saturating_sub(step);
    }
    !cancel.is_cancelled()
}

/// Whether a transfer failure can succeed on a later attempt (TLS, invalid URLs, refused
/// redirects and local file errors cannot; network reads fail as Network / Timeout).
pub(crate) fn net_error_retryable(error: &NetError) -> bool {
    !matches!(
        error.kind,
        crate::net::NetErrorKind::InvalidUrl
            | crate::net::NetErrorKind::Tls
            | crate::net::NetErrorKind::InsecureRedirect
            | crate::net::NetErrorKind::Io
    )
}

/// Error code of a transfer failure.
pub(crate) fn net_error_code(error: &NetError) -> &'static str {
    match error.kind {
        crate::net::NetErrorKind::InvalidUrl => "invalid_url",
        crate::net::NetErrorKind::Tls => "tls_error",
        crate::net::NetErrorKind::InsecureRedirect => "blocked_redirect",
        crate::net::NetErrorKind::Io => "io_error",
        _ if error.is_timeout() => "timeout",
        _ => "network_error",
    }
}

/// Cancellation token for one in-flight download.
#[derive(Clone, Default)]
pub struct Cancel(pub(crate) Arc<AtomicBool>);

impl Cancel {
    pub fn is_cancelled(&self) -> bool {
        self.0.load(Ordering::SeqCst)
    }
}

/// In-flight download entry tracked process-wide and scoped by `storage_root`.
#[derive(Clone)]
pub(crate) struct ActiveDownload {
    pub(crate) storage_root: PathBuf,
    pub(crate) id: String,
    pub(crate) version: String,
    pub(crate) cancel: Cancel,
}

#[derive(Default)]
struct InProcessDownloads {
    entries: std::sync::Mutex<Vec<ActiveDownload>>,
    changed: std::sync::Condvar,
}

static IN_PROCESS_DOWNLOADS: std::sync::OnceLock<InProcessDownloads> = std::sync::OnceLock::new();

fn in_process_downloads() -> &'static InProcessDownloads {
    IN_PROCESS_DOWNLOADS.get_or_init(InProcessDownloads::default)
}

pub(crate) enum VersionFloorCheck {
    Allowed { unparseable_debug: Option<String> },
    BelowBuiltin { error: CoreError, report_stats: bool },
}

impl Engine {
    pub(crate) fn progress(&self, id: &str, percent: i64) {
        self.notify_download(id, percent.clamp(0, 100));
    }

    pub(crate) fn register_download_token(&self, id: &str, version: &str) -> Cancel {
        let token = Cancel::default();
        self.register_existing_download_token(id, version, &token);
        token
    }

    pub(crate) fn register_existing_download_token(&self, id: &str, version: &str, token: &Cancel) {
        let root = self.effective_storage_root();
        in_process_downloads().entries.lock_or_recover().push(ActiveDownload {
            storage_root: root,
            id: id.to_string(),
            version: version.to_string(),
            cancel: token.clone(),
        });
    }

    /// Removes this download's token only and wakes waiters waiting for it to unwind.
    pub(crate) fn unregister_download_token(&self, token: &Cancel) {
        let registry = in_process_downloads();
        let mut downloads = registry.entries.lock_or_recover();
        downloads.retain(|entry| !Arc::ptr_eq(&entry.cancel.0, &token.0));
        drop(downloads);
        registry.changed.notify_all();
    }

    /// Cancels all in-flight downloads of `version` for this storage root.
    pub fn cancel_download(&self, version: &str) -> bool {
        let root = self.effective_storage_root();
        let downloads = in_process_downloads().entries.lock_or_recover();
        let mut matched = false;
        for entry in downloads.iter() {
            if entry.storage_root == root && entry.version == version {
                entry.cancel.0.store(true, Ordering::SeqCst);
                matched = true;
            }
        }
        matched
    }

    /// Cancels all in-flight downloads of bundle `id` only for this storage root.
    pub(crate) fn cancel_bundle_download_tokens(&self, id: &str) -> bool {
        let root = self.effective_storage_root();
        let downloads = in_process_downloads().entries.lock_or_recover();
        let mut matched = false;
        for entry in downloads.iter() {
            if entry.storage_root == root && entry.id == id {
                entry.cancel.0.store(true, Ordering::SeqCst);
                matched = true;
            }
        }
        matched
    }

    /// Signals every in-flight download for this storage root to stop (used on reset transitions).
    pub(crate) fn cancel_all_in_process_downloads(&self) {
        let root = self.effective_storage_root();
        let downloads = in_process_downloads().entries.lock_or_recover();
        for entry in downloads.iter() {
            if entry.storage_root == root {
                entry.cancel.0.store(true, Ordering::SeqCst);
            }
        }
    }

    pub fn is_downloading(&self, version: &str) -> bool {
        let root = self.effective_storage_root();
        in_process_downloads()
            .entries
            .lock_or_recover()
            .iter()
            .any(|entry| entry.storage_root == root && entry.version == version)
    }

    pub(crate) fn is_bundle_downloading(&self, id: &str) -> bool {
        let root = self.effective_storage_root();
        in_process_downloads()
            .entries
            .lock_or_recover()
            .iter()
            .any(|entry| entry.storage_root == root && entry.id == id)
    }

    pub(crate) fn has_active_in_process_downloads(&self) -> bool {
        let root = self.effective_storage_root();
        in_process_downloads()
            .entries
            .lock_or_recover()
            .iter()
            .any(|entry| entry.storage_root == root)
    }

    pub(crate) fn has_other_in_process_download_for_version(&self, version: &str, exclude_id: &str) -> bool {
        let root = self.effective_storage_root();
        in_process_downloads()
            .entries
            .lock_or_recover()
            .iter()
            .any(|entry| entry.storage_root == root && entry.version == version && entry.id != exclude_id)
    }

    /// Wakes threads waiting on the in-process download registry without lost-wakeup races.
    pub(crate) fn notify_in_process_downloads_changed(&self) {
        let registry = in_process_downloads();
        let downloads = registry.entries.lock_or_recover();
        drop(downloads);
        registry.changed.notify_all();
    }

    /// Waits (bounded) for all in-process downloads of `version` on this storage root to unregister,
    /// returning `false` immediately if this engine is detached or if `timeout` elapses first.
    pub(crate) fn wait_for_in_process_version_download(&self, version: &str, timeout: Duration) -> bool {
        let root = self.effective_storage_root();
        let registry = in_process_downloads();
        let deadline = std::time::Instant::now() + timeout;
        let mut downloads = registry.entries.lock_or_recover();
        while downloads
            .iter()
            .any(|entry| entry.storage_root == root && entry.version == version)
        {
            if self.downloads_detached.load(Ordering::SeqCst) {
                return false;
            }
            let now = std::time::Instant::now();
            if now >= deadline {
                return false;
            }
            let wait = (deadline - now).min(IN_PROCESS_WAIT_TICK);
            let (guard, _result) = registry
                .changed
                .wait_timeout(downloads, wait)
                .unwrap_or_else(|poison| poison.into_inner());
            downloads = guard;
            if self.downloads_detached.load(Ordering::SeqCst) {
                return false;
            }
        }
        !self.downloads_detached.load(Ordering::SeqCst)
    }

    /// Waits (bounded) for all in-process downloads of bundle `id` on this storage root to unregister.
    pub(crate) fn wait_for_in_process_bundle_download(&self, id: &str, timeout: Duration) -> bool {
        let root = self.effective_storage_root();
        let registry = in_process_downloads();
        let deadline = std::time::Instant::now() + timeout;
        let mut downloads = registry.entries.lock_or_recover();
        while downloads
            .iter()
            .any(|entry| entry.storage_root == root && entry.id == id)
        {
            let now = std::time::Instant::now();
            if now >= deadline {
                return false;
            }
            let (guard, result) = registry
                .changed
                .wait_timeout(downloads, deadline - now)
                .unwrap_or_else(|poison| poison.into_inner());
            downloads = guard;
            if result.timed_out()
                && downloads
                    .iter()
                    .any(|entry| entry.storage_root == root && entry.id == id)
            {
                return false;
            }
        }
        true
    }

    /// Refuses unencrypted delivery when a public key is configured.
    pub(crate) fn require_session_key(&self, session_key: &str, version: &str) -> CoreResult<()> {
        if !self.config().public_key.is_empty() && !crypto::is_valid_session_key(Some(session_key)) {
            self.host.error("Public key present but no valid session key provided");
            self.send_stats("session_key_required", Some(version), None, None);
            return Err(CoreError::new(
                "session_key_required",
                "Session key required when public key is present",
            ));
        }
        Ok(())
    }

    pub(crate) fn require_checksum(&self, checksum: &str, version: &str) -> CoreResult<()> {
        if checksum.is_empty() {
            self.host.error("No checksum provided");
            self.send_stats("checksum_required", Some(version), None, None);
            return Err(CoreError::new("checksum_required", "Checksum required"));
        }
        Ok(())
    }

    pub(crate) fn require_encryption_compiled(&self) -> CoreResult<()> {
        let config = self.config();
        if !config.public_key.is_empty() && !config.encryption_compiled {
            let message = "Encryption support is not compiled in; run cap sync with publicKey configured";
            self.host.error(message);
            return Err(CoreError::new("encryption_not_enabled", message));
        }
        Ok(())
    }

    pub(crate) fn require_https_urls(&self, url: &str, manifest: Option<&[Value]>) -> CoreResult<()> {
        if !self.config().https_only {
            return Ok(());
        }
        // Manifest entries are checked lazily right before network transfer so
        // builtin, APK, and delta-cache reuse still succeeds without downloading.
        if manifest.is_some_and(|entries| !entries.is_empty()) {
            return Ok(());
        }
        if !crate::policy::is_https_url(url) {
            let message = crate::policy::https_only_message(url);
            self.host.error(&message);
            return Err(CoreError::new("https_only", message));
        }
        Ok(())
    }

    /// Outcome of checking `builtinMinimum` without invoking host callbacks.
    /// Call [`Self::finish_version_floor_check`] after releasing any locks.
    pub(crate) fn check_version_not_below_builtin_no_stats(&self, version: &str) -> VersionFloorCheck {
        let (builtin_minimum, native_version, stats_available) = {
            let config = self.config();
            (
                config.builtin_minimum,
                config.version_build.clone(),
                !config.preview_session && !config.stats_url.is_empty(),
            )
        };
        if !builtin_minimum {
            *self.last_version_floor_rejection.lock_or_recover() = None;
            return VersionFloorCheck::Allowed {
                unparseable_debug: None,
            };
        }
        match crate::policy::compare_core_version_strings(version, &native_version) {
            None => {
                *self.last_version_floor_rejection.lock_or_recover() = None;
                VersionFloorCheck::Allowed {
                    unparseable_debug: Some(format!(
                        "builtinMinimum skipped: cannot parse bundle version '{version}' or native version '{native_version}'"
                    )),
                }
            }
            Some(std::cmp::Ordering::Less) => {
                let message =
                    format!("Bundle version {version} is below native version {native_version} (builtinMinimum)");
                let mut latched = self.last_version_floor_rejection.lock_or_recover();
                let report_stats = if latched.as_deref() != Some(message.as_str()) && stats_available {
                    *latched = Some(message.clone());
                    true
                } else {
                    false
                };
                VersionFloorCheck::BelowBuiltin {
                    error: CoreError::new("version_below_native", message),
                    report_stats,
                }
            }
            Some(_) => {
                *self.last_version_floor_rejection.lock_or_recover() = None;
                VersionFloorCheck::Allowed {
                    unparseable_debug: None,
                }
            }
        }
    }

    pub(crate) fn finish_version_floor_check(&self, version: &str, check: VersionFloorCheck) -> CoreResult<()> {
        match check {
            VersionFloorCheck::Allowed { unparseable_debug } => {
                if let Some(debug) = unparseable_debug {
                    self.host.debug(debug);
                }
                Ok(())
            }
            VersionFloorCheck::BelowBuiltin { error, report_stats } => {
                self.host.error(&error.message);
                if report_stats {
                    self.send_stats("version_below_native", Some(version), None, None);
                }
                Err(error)
            }
        }
    }

    pub(crate) fn require_version_not_below_builtin(&self, version: &str) -> CoreResult<()> {
        self.finish_version_floor_check(version, self.check_version_not_below_builtin_no_stats(version))
    }

    pub(crate) fn run_pre_download_gates(&self, request: &DownloadRequest) -> CoreResult<()> {
        self.require_https_urls(&request.url, request.manifest.as_deref())?;
        self.require_version_not_below_builtin(&request.version)?;
        self.require_encryption_compiled()?;
        self.require_session_key(&request.session_key, &request.version)?;
        if request.manifest.is_none() {
            self.require_checksum(&request.checksum, &request.version)?;
        }
        Ok(())
    }

    pub(crate) fn should_drop_record_and_refund_disk_space(&self, error: &CoreError) -> bool {
        error.code == "insufficient_disk_space" && (self.is_ios() || error.pre_request_refusal)
    }

    pub(crate) fn check_disk_space(&self, needed: u64, version: &str) -> CoreResult<()> {
        let root = self.config().storage_root.clone();
        match self.available_space_for(&root) {
            Some(free) if free < needed.saturating_mul(2) => {
                self.host.error(format!(
                    "Insufficient disk space: {free} bytes free, {} needed",
                    needed.saturating_mul(2)
                ));
                if !self.is_ios() {
                    self.send_stats("insufficient_disk_space", Some(version), None, None);
                }
                Err(
                    CoreError::new("insufficient_disk_space", "Insufficient disk space for download")
                        .with_pre_request_refusal(),
                )
            }
            Some(_) => Ok(()),
            None => {
                self.host.warn("Could not determine free disk space; continuing");
                Ok(())
            }
        }
    }

    /// Deletes a previous failed/deleted record for the same version before retrying.
    fn clear_failed_version(&self, version: &str) -> CoreResult<()> {
        if let Some(existing) = self.get_bundle_info_by_name(version) {
            if existing.is_error() || existing.is_deleted() || existing.is_deleting() {
                self.host.info(format!(
                    "Found existing failed bundle for version {version}, deleting before retry"
                ));
                if !self.delete_bundle(existing.id(), true, false) {
                    return Err(CoreError::new(
                        "delete_failed",
                        "Failed to delete existing bundle before retry",
                    ));
                }
            }
        }
        Ok(())
    }

    /// Marks a download failed: ERROR record (only if still DOWNLOADING), `downloadFailed` event, `download_fail` stat.
    pub(crate) fn fail_download(&self, record: &BundleInfo, error: &CoreError, emit_events: bool) {
        self.host.error(format!("Download failed: {}", error.message));
        if matches!(
            error.code,
            "checksum_fail"
                | "missing_ciphertext_checksum"
                | "checksum_required"
                | "decrypt_fail"
                | "session_key_required"
                | "encryption_not_enabled"
                | "signature_fail"
        ) {
            self.mark_integrity_blocked_version(record.version_name());
        }
        let suppress_ios_disk_space = self.is_ios() && error.code == "insufficient_disk_space";
        let drop_record = self.should_drop_record_and_refund_disk_space(error);
        {
            let storage_coord = self.storage_coord();
            let _guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
            if self.get_bundle_info_quiet(Some(record.id())).is_downloading() {
                if drop_record {
                    self.save_bundle_info_quiet(record.id(), None);
                } else {
                    self.save_bundle_info_quiet(record.id(), Some(&record.with_status(BundleStatus::Error)));
                }
            }
        }
        if drop_record {
            if let Ok(dir) = self.bundle_directory(record.id()) {
                let _ = remove_path(&dir);
            }
        }
        self.forget_download_progress(record.id());
        // Callers that report failures themselves (plugin methods, the update cycle)
        // send the event and the stat once.
        if emit_events {
            self.host.emit(
                "downloadFailed",
                &json!({ "version": record.version_name(), "error": error.code }),
            );
            if !suppress_ios_disk_space {
                self.send_stats("download_fail", Some(record.version_name()), None, None);
            }
        }
    }

    /// Final step shared by zip and manifest downloads, serialized with delete/reset.
    pub(crate) fn finish_install(
        &self,
        record: &BundleInfo,
        checksum: &str,
        request: &DownloadRequest,
        cancel: &Cancel,
        start_reset_epoch: u64,
    ) -> CoreResult<BundleInfo> {
        let (installed, next_outcome) = {
            let storage_coord = self.storage_coord();
            let _guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
            if cancel.is_cancelled()
                || self.reset_epoch.load(Ordering::SeqCst) != start_reset_epoch
                || !self.get_bundle_info_quiet(Some(record.id())).is_downloading()
            {
                if let Ok(dir) = self.bundle_directory(record.id()) {
                    let _ = remove_path(&dir);
                }
                return Err(CoreError::new("download_stopped", "Download cancelled"));
            }
            let mut installed = BundleInfo::new(
                record.id(),
                record.version.clone(),
                BundleStatus::Pending,
                iso8601_now(),
                checksum,
            );
            installed.link = record.link.clone();
            installed.comment = record.comment.clone();
            self.save_bundle_info_quiet(record.id(), Some(&installed));
            let next_outcome = if request.set_next && !self.config().preview_session && !request.direct_update {
                Some(self.set_next_bundle_locked(record.id()))
            } else {
                None
            };
            (installed, next_outcome)
        };
        if let Some(outcome) = next_outcome {
            self.finish_set_next_bundle(outcome);
        }
        self.progress(record.id(), 100);
        if request.emit_events {
            self.host
                .emit("updateAvailable", &json!({ "bundle": installed.to_js() }));
        }
        if request.set_next {
            if self.config().preview_session {
                self.host
                    .info("Preview session is active, skipping automatic install of downloaded bundle");
            } else if request.direct_update {
                self.host
                    .emit("directUpdateFinish", &json!({ "bundle": installed.to_raw() }));
            }
        }
        Ok(installed)
    }

    /// Downloads, verifies and installs a zip bundle. Blocking.
    pub fn download_zip(&self, request: &DownloadRequest) -> CoreResult<BundleInfo> {
        self.run_pre_download_gates(request)?;
        self.host
            .before_download()
            .map_err(|message| CoreError::new("download_blocked", message))?;
        self.clear_failed_version(&request.version)?;
        self.start_and_run_download(request)
    }

    /// Registers the in-process download token before writing the `downloading` record so
    /// concurrent startup reconciliation on another engine never observes the record without
    /// its active token, then runs scheduled or in-process transfer and unregisters on exit.
    pub(crate) fn start_and_run_download(&self, request: &DownloadRequest) -> CoreResult<BundleInfo> {
        struct DownloadTokenGuard<'a> {
            engine: &'a Engine,
            cancel: &'a Cancel,
        }
        impl Drop for DownloadTokenGuard<'_> {
            fn drop(&mut self) {
                self.engine.unregister_download_token(self.cancel);
            }
        }

        let start_reset_epoch = self.reset_epoch.load(Ordering::SeqCst);
        let id = request.id.clone().unwrap_or_else(random_id);
        let cancel = self.register_download_token(&id, &request.version);
        let _token_guard = DownloadTokenGuard {
            engine: self,
            cancel: &cancel,
        };
        let mut record = BundleInfo::new(
            id.clone(),
            Some(request.version.clone()),
            BundleStatus::Downloading,
            iso8601_now(),
            "",
        );
        record.link = request.link.clone();
        record.comment = request.comment.clone();
        self.save_bundle_info(&id, Some(&record));
        self.progress(record.id(), 0);
        let scheduled = if request.in_process {
            None
        } else {
            self.schedule_download(request, &record, &cancel)
        };
        match scheduled {
            Some(scheduled) => self.scheduled_result(request, &record, scheduled),
            None => {
                let result = self.transfer_and_install(request, &record, &cancel, false, start_reset_epoch);
                self.settle_download(request, &record, result)
            }
        }
    }

    /// One transfer + install attempt of a started download. `resumable` (scheduled jobs)
    /// makes a single network attempt and keeps the partial file of a retryable failure
    /// for the next attempt; otherwise retries run here and failures clean up.
    pub(crate) fn transfer_and_install(
        &self,
        request: &DownloadRequest,
        record: &BundleInfo,
        cancel: &Cancel,
        resumable: bool,
        start_reset_epoch: u64,
    ) -> CoreResult<BundleInfo> {
        let _step = self.begin_native_step(super::crash_guard::STEP_DOWNLOAD, &request.version, record.id());
        match &request.manifest {
            Some(manifest) => {
                self.download_manifest_inner(request, manifest, record, cancel, resumable, start_reset_epoch)
            }
            None => self.download_zip_inner(request, record, cancel, resumable, start_reset_epoch),
        }
    }

    /// Final bookkeeping of a download result: a failed download gets an ERROR record
    /// (`downloadFailed` / `download_fail` when the request emits events) and loses its
    /// partially written bundle folder.
    pub(crate) fn settle_download(
        &self,
        request: &DownloadRequest,
        record: &BundleInfo,
        result: CoreResult<BundleInfo>,
    ) -> CoreResult<BundleInfo> {
        match result {
            Ok(installed) => Ok(installed),
            Err(error) => {
                if request.manifest.is_some() || error.code == "download_stopped" {
                    if let Ok(dir) = self.bundle_directory(record.id()) {
                        let _ = remove_path(&dir);
                    }
                }
                self.fail_download(record, &error, request.emit_events);
                Err(error)
            }
        }
    }

    fn download_zip_inner(
        &self,
        request: &DownloadRequest,
        record: &BundleInfo,
        cancel: &Cancel,
        resumable: bool,
        start_reset_epoch: u64,
    ) -> CoreResult<BundleInfo> {
        let id = record.id().to_string();
        self.run_pre_download_gates(request)?;
        self.check_disk_space(MIN_FREE_BYTES, &request.version)?;
        let attempt_meta = attempt_id_meta(&id);
        self.send_stats("download_zip_start", Some(&request.version), None, Some(&attempt_meta));
        let storage = self.config().storage_root.clone();
        fs::create_dir_all(&storage).map_err(|error| CoreError::io("Cannot create updater storage", error))?;
        let temp = storage.join(format!("temp_{id}.tmp"));
        let info = storage.join(format!("update_{id}.dat"));
        let cleanup = |paths: &[&Path]| {
            for path in paths {
                let _ = fs::remove_file(path);
            }
        };

        // V4 checksums sign ciphertext SHA-256 for encrypted bundles: always hash the raw
        // downloaded bytes first, verify ciphertext BEFORE decrypting, then decrypt and
        // verify plaintext SHA-256. Host HTTP/3 transports write directly to `temp`, so
        // `streamed_hash` is `None` and we hash the file on disk.
        let encrypted =
            !self.config().public_key.is_empty() && crypto::is_valid_session_key(Some(&request.session_key));
        let transfer = self.transfer_zip(
            &request.url,
            &request.version,
            &id,
            &temp,
            &info,
            cancel,
            fsutil::StreamSink::Hash,
            MAX_ZIP_ATTEMPTS,
            resumable,
        );
        let streamed_hash = match transfer {
            Ok(hash) => {
                cleanup(&[&info]);
                hash
            }
            Err(error) => {
                // A scheduled job keeps a consistent partial file: its next attempt resumes it.
                let inconsistent = error.code == "incomplete_download" || error.message == "invalid_content_range";
                if resumable
                    && !inconsistent
                    && (is_retryable_download_error(&error) || error.code == "download_stopped")
                {
                    // Keep `temp` & `info` so WorkManager resumes the partial file.
                } else {
                    cleanup(&[&info, &temp]);
                }
                return Err(error);
            }
        };
        let finalized = self.finish_zip_download(
            request,
            record,
            &temp,
            streamed_hash,
            encrypted,
            cancel,
            start_reset_epoch,
        );
        if let Err(error) = &finalized {
            // The transfer succeeded but the bundle could not be finalized
            // (decrypt, checksum, unzip, move or install).
            if error.code != "download_stopped" && !(self.is_ios() && error.code == "insufficient_disk_space") {
                self.send_stats("finish_download_fail", Some(&request.version), None, None);
            }
        }
        finalized
    }

    /// Everything after a successful zip transfer: verification (V4 ciphertext before AES),
    /// extraction and install.
    #[allow(clippy::too_many_arguments)]
    fn finish_zip_download(
        &self,
        request: &DownloadRequest,
        record: &BundleInfo,
        temp: &Path,
        streamed_hash: Option<String>,
        encrypted: bool,
        cancel: &Cancel,
        start_reset_epoch: u64,
    ) -> CoreResult<BundleInfo> {
        let id = record.id().to_string();
        let storage = self.config().storage_root.clone();
        let cleanup = |paths: &[&Path]| {
            for path in paths {
                let _ = fs::remove_file(path);
            }
        };
        let attempt_meta = attempt_id_meta(&id);
        self.send_stats(
            "download_zip_complete",
            Some(&request.version),
            None,
            Some(&attempt_meta),
        );
        self.progress(&id, 71);

        let verified = self.verify_zip(temp, request, streamed_hash, encrypted);
        let checksum = match verified {
            Ok(checksum) => checksum,
            Err(error) => {
                cleanup(&[temp]);
                return Err(error);
            }
        };

        let extract_dir = storage.join(format!("{TEMP_UNZIP_PREFIX}{}", random_id()));
        self.progress(&id, 75);
        let mut last = 75;
        let extracted = archive::extract_zip_with_budget(
            temp,
            &extract_dir,
            archive::MAX_ZIP_TOTAL_UNCOMPRESSED_BYTES,
            self.free_space_override_for_tests(),
            &mut |done, total| {
                let percent = 75 + (done * 15 / total.max(1)) as i64;
                if percent != last {
                    last = percent;
                    self.progress(&id, percent);
                }
            },
            &|| cancel.is_cancelled(),
        );
        cleanup(&[temp]);
        if let Err(error) = extracted {
            let _ = remove_path(&extract_dir);
            let is_disk_space = matches!(error, ExtractError::InsufficientDiskSpace(_));
            if let Some(stat) = error.stat() {
                if !(self.is_ios() && is_disk_space) {
                    self.send_stats(stat, Some(&request.version), None, None);
                }
            }
            if is_disk_space {
                return Err(CoreError::new("insufficient_disk_space", error.message()));
            }
            if error != ExtractError::Cancelled {
                self.send_stats("unzip_fail", Some(&request.version), None, None);
            }
            return Err(CoreError::new(
                if error == ExtractError::Cancelled {
                    "download_stopped"
                } else {
                    "unzip_fail"
                },
                error.message(),
            ));
        }
        let bundle_dir = self.bundle_directory(&id)?;
        if let Err(error) = archive::install_extracted(&extract_dir, &bundle_dir) {
            let _ = remove_path(&extract_dir);
            let _ = remove_path(&bundle_dir);
            return Err(error);
        }
        self.progress(&id, 91);
        let installed = self.finish_install(record, &checksum, request, cancel, start_reset_epoch)?;
        if let Some(engine) = self.weak_self().upgrade() {
            self.spawn("delta-cache", move || engine.populate_delta_cache(&id));
        }
        Ok(installed)
    }

    /// Verifies (V4 ciphertext SHA-256 BEFORE AES decryption) and decrypts an encrypted zip,
    /// then checks the plaintext SHA-256 before extraction. Returns the SHA-256 of the plain zip.
    fn verify_zip(
        &self,
        zip: &Path,
        request: &DownloadRequest,
        streamed_hash: Option<String>,
        encrypted: bool,
    ) -> CoreResult<String> {
        let public_key = self.config().public_key.clone();
        let signed = crypto::decrypt_bundle_checksum(&request.checksum, &public_key)?;
        let expected = signed.plain;
        let actual =
            if encrypted || (!public_key.is_empty() && crypto::is_valid_session_key(Some(&request.session_key))) {
                self.require_encryption_compiled()?;
                let expected_ciphertext = signed.ciphertext.as_deref().unwrap_or_default();
                let cipher_check = match streamed_hash.as_deref() {
                    Some(digest) => crypto::verify_ciphertext_digest(digest, expected_ciphertext),
                    None => crypto::verify_ciphertext_checksum(zip, expected_ciphertext),
                };
                if let Err(error) = cipher_check {
                    self.host.error(&error.message);
                    self.send_stats("checksum_fail", Some(&request.version), None, None);
                    return Err(error);
                }
                let session = crypto::bundle_session_key(&public_key, &request.session_key)?.ok_or_else(|| {
                    CoreError::new(
                        "session_key_required",
                        "Session key required when public key is present",
                    )
                })?;
                crypto::aes_cbc::decrypt_file_in_place_hashed(zip, &session.key, &session.iv).map_err(|error| {
                    self.send_stats("decrypt_fail", Some(&request.version), None, None);
                    CoreError::new("decrypt_fail", format!("AES file decryption failed: {}", error.message))
                })?
            } else {
                match streamed_hash {
                    Some(hash) => hash,
                    None => crypto::checksum::sha256_file(zip)?,
                }
            };
        // Exact match, as both native implementations compared the zip checksum.
        if expected != actual {
            self.host.error("Checksum mismatch");
            self.host.debug(format!("Expected: {expected}, Got: {actual}"));
            self.send_stats("checksum_fail", Some(&request.version), None, None);
            return Err(CoreError::new(
                "checksum_fail",
                format!("Checksum failed: expected {expected}, got {actual}"),
            ));
        }
        Ok(actual)
    }

    /// GET with resume and up to `attempts` tries into `temp`. With `hash`, returns the
    /// SHA-256 of the body when it arrived in one response. With `resume`, a partial
    /// `temp` left by an earlier attempt for the same version (`info`) is continued.
    #[allow(clippy::too_many_arguments)]
    fn transfer_zip(
        &self,
        url: &str,
        version: &str,
        id: &str,
        temp: &Path,
        info: &Path,
        cancel: &Cancel,
        sink: fsutil::StreamSink,
        attempts: u32,
        resume: bool,
    ) -> CoreResult<Option<String>> {
        let resumable = resume && temp.exists() && fs::read_to_string(info).is_ok_and(|saved| saved == version);
        if !resumable {
            let _ = fs::write(info, version);
            let _ = fs::remove_file(temp);
        }
        let mut attempt = 0;
        let mut restarted = false;
        loop {
            attempt += 1;
            match self.transfer_zip_once(url, version, id, temp, cancel, &sink) {
                Ok(hash) => return Ok(hash),
                // The resumed partial already holds the whole body (the previous attempt
                // ended before it was verified): start over once.
                Err((error, _)) if resumable && !restarted && error.message == "HTTP error: 416" => {
                    restarted = true;
                    attempt -= 1;
                    let _ = fs::remove_file(temp);
                }
                Err((error, retryable)) => {
                    let can_retry = if resume {
                        retryable && is_inline_retryable_transfer_error(&error)
                    } else {
                        retryable
                    };
                    if !can_retry || attempt >= attempts || cancel.is_cancelled() {
                        return Err(error);
                    }
                    let delay_ms = if resume {
                        INLINE_RETRY_BACKOFFS_MS
                            .get((attempt - 1) as usize)
                            .copied()
                            .unwrap_or(500)
                    } else {
                        500 * u64::from(attempt)
                    };
                    self.host.warn(format!(
                        "Download attempt {attempt} failed ({}), retrying in {delay_ms}ms",
                        error.message
                    ));
                    if !sleep_cancelable(delay_ms, cancel) {
                        return Err(CoreError::new("download_stopped", "Download cancelled"));
                    }
                }
            }
        }
    }

    fn transfer_zip_once(
        &self,
        url: &str,
        version: &str,
        id: &str,
        temp: &Path,
        cancel: &Cancel,
        sink: &fsutil::StreamSink,
    ) -> Result<Option<String>, (CoreError, bool)> {
        let existing = fs::metadata(temp).map(|metadata| metadata.len()).unwrap_or(0);
        let range = format!("bytes={existing}-");
        let headers: Vec<(&str, &str)> = if existing > 0 {
            vec![("Range", range.as_str())]
        } else {
            Vec::new()
        };
        // Hashed while writing when the whole body comes in this response. A host transport
        // appends directly to `temp`: hashed on disk after transfer.
        let mut file: Option<fsutil::BlockWriter> = None;
        let mut written: u64 = 0;
        let mut base: u64 = 0;
        let mut expected_total: Option<u64> = None;
        let mut offset: u64 = 0;
        let mut last_percent = 0;
        let mut emitted_one_percent = false;
        let mut head_status = 0u16;
        let mut content_range = None;
        let mut body_len: Option<u64> = None;
        let stopped = || NetError {
            kind: crate::net::NetErrorKind::Io,
            message: "download_stopped".into(),
        };
        let result = self
            .http
            .download_to(url, &headers, Some(temp), &mut |event| match event {
                crate::net::Stream::Head(head) => {
                    if !(head.status == 200 || head.status == 206) {
                        return Err(NetError {
                            kind: crate::net::NetErrorKind::Network,
                            message: format!("HTTP error: {}", head.status),
                        });
                    }
                    let plan = crate::http::plan_zip_resume_write(
                        head.status as i64,
                        existing as i64,
                        head.header("Content-Range"),
                    )
                    .map_err(|code| NetError {
                        kind: crate::net::NetErrorKind::Network,
                        message: code.to_string(),
                    })?;
                    head_status = head.status;
                    offset = plan.write_offset as u64;
                    content_range = head.header("Content-Range").map(str::to_string);
                    body_len = head.content_length;
                    let append = crate::http::should_append_http_body(plan.response_code, existing as i64);
                    expected_total =
                        head.content_length
                            .map(|length| if append { length.saturating_add(offset) } else { length });
                    if let (Some(total), Some(free)) = (expected_total, self.available_space_for(temp)) {
                        if free < total.saturating_mul(2) {
                            return Err(NetError {
                                kind: crate::net::NetErrorKind::Io,
                                message: "insufficient_disk_space".into(),
                            });
                        }
                    }
                    let handle = OpenOptions::new()
                        .create(true)
                        .write(true)
                        .append(append)
                        .truncate(!append)
                        .open(temp)
                        .map_err(|error| NetError {
                            kind: crate::net::NetErrorKind::Io,
                            message: error.to_string(),
                        })?;
                    written = if append { existing } else { 0 };
                    base = written;
                    if head.body_in_file {
                        return Ok(());
                    }
                    // A resumed body only covers the tail: no streamed result.
                    let sink = if append { fsutil::StreamSink::None } else { sink.clone() };
                    file = Some(fsutil::BlockWriter::new(handle, sink));
                    Ok(())
                }
                crate::net::Stream::Chunk(chunk) => {
                    if cancel.is_cancelled() {
                        return Err(stopped());
                    }
                    let handle = file.as_mut().ok_or_else(stopped)?;
                    handle.write(chunk).map_err(|error| NetError {
                        kind: crate::net::NetErrorKind::Io,
                        message: error.to_string(),
                    })?;
                    written += chunk.len() as u64;
                    if !emitted_one_percent && written > 0 {
                        emitted_one_percent = true;
                        self.progress(id, 1);
                    }
                    if let Some(percent) =
                        zip_progress_step(written, expected_total, &mut last_percent, &mut emitted_one_percent)
                    {
                        self.progress(id, percent);
                    }
                    Ok(())
                }
                crate::net::Stream::Written(total) => {
                    if cancel.is_cancelled() {
                        return Err(stopped());
                    }
                    written = base + total;
                    if !emitted_one_percent && written > 0 {
                        emitted_one_percent = true;
                        self.progress(id, 1);
                    }
                    if let Some(percent) =
                        zip_progress_step(written, expected_total, &mut last_percent, &mut emitted_one_percent)
                    {
                        self.progress(id, percent);
                    }
                    Ok(())
                }
            });
        let streamed_hash = match file.map(fsutil::BlockWriter::finish) {
            Some(Ok(hash)) => hash,
            Some(Err(error)) => {
                return Err((CoreError::io("Cannot write download", error), true));
            }
            None => None,
        };
        match result {
            Ok(_) => {}
            Err(error) => {
                if error.message == "insufficient_disk_space" {
                    if !self.is_ios() {
                        self.send_stats("insufficient_disk_space", Some(version), None, None);
                    }
                    return Err((
                        CoreError::new("insufficient_disk_space", "Insufficient disk space for download"),
                        false,
                    ));
                }
                if error.message == "download_stopped" {
                    return Err((CoreError::new("download_stopped", "Download cancelled"), false));
                }
                let retryable = match error
                    .message
                    .strip_prefix("HTTP error: ")
                    .and_then(|code| code.parse::<i64>().ok())
                {
                    Some(status) => crate::http::is_retryable_http_status(status),
                    None => net_error_retryable(&error),
                };
                let code = if error.message.starts_with("HTTP error") {
                    "http_error"
                } else {
                    net_error_code(&error)
                };
                return Err((CoreError::new(code, error.message), retryable));
            }
        }
        // Completeness checks (resume safety).
        let length = fs::metadata(temp).map(|metadata| metadata.len()).unwrap_or(0);
        let incomplete = |reason: &str| Err((CoreError::new("incomplete_download", reason.to_string()), true));
        if head_status == 206 {
            match crate::http::parse_content_range(content_range.as_deref()) {
                Some(range) if range.total >= 0 && range.start >= 0 && range.end >= range.start => {
                    let start = range.start as u64;
                    let end = range.end as u64;
                    let total = range.total as u64;
                    if start != offset {
                        return incomplete("content_range_mismatch");
                    }
                    let Some(expected_chunk) = end.checked_sub(start).and_then(|diff| diff.checked_add(1)) else {
                        return incomplete("incomplete_content_range");
                    };
                    if length.checked_sub(offset) != Some(expected_chunk) {
                        return incomplete("incomplete_content_range");
                    }
                    if length != total {
                        return incomplete("incomplete_download");
                    }
                }
                _ => return incomplete("unknown_content_range_total"),
            }
        } else if let Some(body) = body_len {
            if length != body {
                return incomplete("incomplete_download");
            }
        }
        Ok(streamed_hash)
    }

    /// Copies the files of an installed bundle into the delta cache
    /// (`<hash>_<name>`) so the next manifest download can reuse them.
    pub fn populate_delta_cache(&self, id: &str) {
        let Ok(bundle) = self.bundle_directory(id) else {
            return;
        };
        let cache = self.config().cache_dir.clone();
        if cache.as_os_str().is_empty() || !bundle.is_dir() || fs::create_dir_all(&cache).is_err() {
            return;
        }
        let builtin = self.config().builtin_dir.clone();
        let mut files = Vec::new();
        collect_files(&bundle, &mut files);
        for file in files {
            let Ok(hash) = crypto::checksum::sha256_file(&file) else {
                continue;
            };
            let relative = file.strip_prefix(&bundle).unwrap_or(&file);
            if !builtin.as_os_str().is_empty() && fsutil::file_matches_hash(&builtin.join(relative), &hash) {
                continue;
            }
            let name = file
                .file_name()
                .map(|name| name.to_string_lossy().into_owned())
                .unwrap_or_default();
            let target = cache.join(format!("{hash}_{name}"));
            if target.exists() {
                continue;
            }
            if fsutil::copy_atomically(&file, &target).is_err() {
                self.host.debug(format!("Delta cache copy failed: {}", file.display()));
            }
        }
    }

    /// Sweeps download leftovers older than one hour.
    pub fn cleanup_download_temp_files(&self) {
        let age = Duration::from_secs(3600);
        let storage = self.config().storage_root.clone();
        let cache = self.config().cache_dir.clone();
        // Partial files of scheduled downloads wait for their next attempt. Manifest partials
        // are named by file, not job: keep them all while a manifest job is pending.
        let jobs = self.pending_job_ids();
        let manifest_pending = jobs.iter().any(|id| self.job_has_manifest(id));
        let pending = |name: &str| {
            jobs.iter().any(|id| name.contains(id.as_str())) || (manifest_pending && name.starts_with("partial_"))
        };
        for dir in [storage, cache] {
            let Ok(entries) = fs::read_dir(&dir) else {
                continue;
            };
            for entry in entries.filter_map(Result::ok) {
                let name = entry.file_name().to_string_lossy().into_owned();
                if pending(&name) {
                    continue;
                }
                let stale = (name.starts_with("temp_") && name.ends_with(".tmp"))
                    || (name.starts_with("update_") && name.ends_with(".dat"))
                    || (name.starts_with("partial_") && name.ends_with(".tmp"))
                    || name.starts_with("work_");
                if stale && fsutil::modified_before(&entry.path(), age) {
                    let _ = remove_path(&entry.path());
                }
            }
        }
    }
}

/// Helper returning `{ "attempt_id": id }` metadata map for download stats (PR #1021).
pub(crate) fn attempt_id_meta(id: &str) -> serde_json::Map<String, Value> {
    let mut map = serde_json::Map::new();
    map.insert("attempt_id".into(), json!(id));
    map
}

/// Zip transfer progress: emits 1% once data begins arriving (never on non-2xx heads),
/// then 10..=70% in steps of 10.
fn zip_progress_step(
    written: u64,
    expected_total: Option<u64>,
    last_percent: &mut i64,
    emitted_one_percent: &mut bool,
) -> Option<i64> {
    if written > 0 && !*emitted_one_percent && *last_percent == 0 {
        *emitted_one_percent = true;
        if let Some(total) = expected_total.filter(|total| *total > 0) {
            let percent = (((written as f64 / total as f64) * 100.0) as i64).clamp(1, 70);
            if percent >= 10 {
                *last_percent = (percent / 10) * 10;
                return Some(*last_percent);
            }
        }
        return Some(1);
    }
    let total = expected_total.filter(|total| *total > 0)?;
    let percent = (((written as f64 / total as f64) * 100.0) as i64).clamp(10, 70);
    if percent >= *last_percent + 10 {
        *last_percent = (percent / 10) * 10;
        Some(*last_percent)
    } else {
        None
    }
}

/// Every file under `dir`. Walks with a heap work list: recursion per folder level could
/// overflow a host thread's stack on a deeply nested bundle.
pub(crate) fn collect_files(dir: &Path, out: &mut Vec<PathBuf>) {
    let mut pending = vec![dir.to_path_buf()];
    while let Some(dir) = pending.pop() {
        let Ok(entries) = fs::read_dir(&dir) else {
            continue;
        };
        for entry in entries.filter_map(Result::ok) {
            let name = entry.file_name().to_string_lossy().into_owned();
            if name.starts_with("__MACOSX") || name.starts_with('.') {
                continue;
            }
            let path = entry.path();
            // Never descend through a directory symlink: `assets/loop -> .` would loop forever.
            if entry.file_type().is_ok_and(|kind| kind.is_dir()) {
                pending.push(path);
            } else if path.is_file() {
                out.push(path);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::host::MemoryHost;
    use std::fs::File;
    use std::io::Write;
    use std::sync::Arc;

    #[test]
    fn ios_suppresses_disk_space_stats_and_drops_downloading_record() {
        let dir = tempfile::tempdir().unwrap();
        let host = Arc::new(MemoryHost::default());
        let ios = Engine::new(
            host,
            &json!({
                "platform": "ios",
                "bundleRoot": dir.path().join("versions").to_string_lossy(),
                "storageRoot": dir.path().to_string_lossy(),
                "cacheDir": dir.path().join("cache").to_string_lossy(),
                "statsUrl": "http://127.0.0.1:1/stats",
                "httpsOnly": false,
            }),
        )
        .unwrap();
        *ios.free_space_override.lock().unwrap() = Some(100);
        let ios_pre_err = ios.check_disk_space(1024, "2.0.0").unwrap_err();
        assert_eq!(ios_pre_err.code, "insufficient_disk_space");
        assert!(ios_pre_err.pre_request_refusal);

        let zip_path = dir.path().join("temp_test.tmp");
        let mut writer = zip::ZipWriter::new(File::create(&zip_path).unwrap());
        writer
            .start_file("index.html", zip::write::SimpleFileOptions::default())
            .unwrap();
        writer.write_all(&[b'x'; 200]).unwrap();
        writer.finish().unwrap();
        let checksum = crypto::checksum::sha256_file(&zip_path).unwrap();
        let record = ios.new_download_record("2.0.0");
        let request = DownloadRequest {
            url: "http://127.0.0.1/b.zip".into(),
            version: "2.0.0".into(),
            checksum,
            emit_events: true,
            in_process: true,
            ..Default::default()
        };
        let cancel = Cancel::default();
        let res = ios.finish_zip_download(&request, &record, &zip_path, None, false, &cancel, 0);
        let extract_err = res.as_ref().unwrap_err();
        assert_eq!(extract_err.code, "insufficient_disk_space");
        assert!(!extract_err.pre_request_refusal);
        let _ = ios.settle_download(&request, &record, res);
        assert!(!ios.has_stored_bundle_info(record.id()));
        let ios_actions: Vec<String> = ios
            .stats
            .queue
            .lock()
            .unwrap()
            .iter()
            .filter_map(|item| item.event["action"].as_str().map(str::to_string))
            .collect();
        assert!(
            ios_actions.iter().all(|action| !matches!(
                action.as_str(),
                "insufficient_disk_space" | "finish_download_fail" | "download_fail"
            )),
            "unexpected iOS disk-space stats: {ios_actions:?}"
        );

        let android_host = Arc::new(MemoryHost::default());
        let android = Engine::new(
            android_host,
            &json!({
                "platform": "android",
                "bundleRoot": dir.path().join("versions-a").to_string_lossy(),
                "storageRoot": dir.path().to_string_lossy(),
                "cacheDir": dir.path().join("cache-a").to_string_lossy(),
                "statsUrl": "http://127.0.0.1:1/stats",
                "httpsOnly": false,
            }),
        )
        .unwrap();
        *android.free_space_override.lock().unwrap() = Some(100);
        let android_pre_err = android.check_disk_space(1024, "2.0.0").unwrap_err();
        assert_eq!(android_pre_err.code, "insufficient_disk_space");
        assert!(android_pre_err.pre_request_refusal);
        let android_actions: Vec<String> = android
            .stats
            .queue
            .lock()
            .unwrap()
            .iter()
            .filter_map(|item| item.event["action"].as_str().map(str::to_string))
            .collect();
        assert!(
            android_actions.iter().any(|action| action == "insufficient_disk_space"),
            "expected Android insufficient_disk_space stat: {android_actions:?}"
        );
    }

    #[test]
    fn partial_content_range_max_i64_and_shrunk_partial_do_not_overflow_or_panic() {
        use std::io::{Read, Write};
        use std::net::TcpListener;

        let dir = tempfile::tempdir().unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut req = [0u8; 1024];
            let _ = stream.read(&mut req);
            let resp = format!(
                "HTTP/1.1 206 Partial Content\r\n\
                 Content-Range: bytes 0-{0}/{0}\r\n\
                 Content-Length: 4\r\n\
                 Connection: close\r\n\r\ntest",
                i64::MAX
            );
            let _ = stream.write_all(resp.as_bytes());
        });

        let host = Arc::new(MemoryHost::default());
        let engine = Engine::new(
            host,
            &json!({
                "platform": "ios",
                "bundleRoot": dir.path().join("versions").to_string_lossy(),
                "storageRoot": dir.path().to_string_lossy(),
                "cacheDir": dir.path().join("cache").to_string_lossy(),
                "httpsOnly": false,
            }),
        )
        .unwrap();
        let temp = dir.path().join("partial.tmp");
        let cancel = Cancel::default();
        let sink = fsutil::StreamSink::None;
        let err = engine
            .transfer_zip_once(
                &format!("http://127.0.0.1:{port}/u.zip"),
                "2.0.0",
                "id-max",
                &temp,
                &cancel,
                &sink,
            )
            .unwrap_err()
            .0;
        assert_eq!(err.code, "incomplete_download");
        let _ = server.join();

        // Retry with pre-existing 4-byte partial: plan_zip_resume_write downgrades response_code
        // to 200 (write_offset = 0), but head_status is still 206 so Content-Range must still reject.
        let listener2 = TcpListener::bind("127.0.0.1:0").unwrap();
        let port2 = listener2.local_addr().unwrap().port();
        let server2 = std::thread::spawn(move || {
            let (mut stream, _) = listener2.accept().unwrap();
            let mut req = [0u8; 1024];
            let _ = stream.read(&mut req);
            let resp = format!(
                "HTTP/1.1 206 Partial Content\r\n\
                 Content-Range: bytes 0-{0}/{0}\r\n\
                 Content-Length: 4\r\n\
                 Connection: close\r\n\r\ntest",
                i64::MAX
            );
            let _ = stream.write_all(resp.as_bytes());
        });
        assert_eq!(fs::metadata(&temp).unwrap().len(), 4);
        let err2 = engine
            .transfer_zip_once(
                &format!("http://127.0.0.1:{port2}/u.zip"),
                "2.0.0",
                "id-max-retry",
                &temp,
                &cancel,
                &sink,
            )
            .unwrap_err()
            .0;
        assert_eq!(err2.code, "incomplete_download");
        let _ = server2.join();
    }
}
