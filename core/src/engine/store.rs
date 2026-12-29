//! Bundle store: the registry of downloaded bundles (`<id>_info` records),
//! the current / next / fallback pointers, and the bundle directories.
//!
//! Keys, value formats and directory layout match every previous plugin
//! version so existing installs keep working after upgrade (and downgrade).

use std::collections::BTreeSet;
use std::fs;
use std::path::{Path, PathBuf};
use std::time::Duration;

use serde_json::json;

use super::Engine;
use crate::bundle::{iso8601_now, BundleInfo, BundleStatus, ID_BUILTIN, VERSION_UNKNOWN};
use crate::error::{CoreError, CoreResult};
use crate::host::HostLog;

pub const TEMP_UNZIP_PREFIX: &str = "capgo_unzip_";
const DELETE_PACE: Duration = Duration::from_millis(75);
const ID_ALPHABET: &[u8] = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

pub(crate) enum SetNextLocked {
    Rejected,
    AlreadyCurrent(String),
    Updated {
        bundle: BundleInfo,
        current_version: String,
    },
}

/// Snapshot of the pointers a reset rewrites, restorable if the reload fails.
#[derive(Debug, Clone)]
pub struct ResetState {
    pub current_bundle_path: String,
    pub fallback_bundle_id: String,
    pub next_bundle_id: Option<String>,
}

/// Snapshot captured atomically when activating a bundle for reload so a failed
/// reload can restore the prior pointers and bundle status if still owner.
#[derive(Debug, Clone)]
pub(crate) struct SetBundleAttempt {
    pub previous_state: ResetState,
    pub previous_status: BundleStatus,
    pub queue_generation: u64,
    pub active_generation: u64,
    pub storage_activation_rev: u64,
}

/// Snapshot + activation tokens captured atomically when staging a bundle transition
/// so a failed reload restores the exact state immediately preceding the write.
#[derive(Debug, Clone)]
pub(crate) struct StagedTransition {
    pub previous_state: ResetState,
    pub previous_name: String,
    pub queue_generation: u64,
    pub active_tokens: (u64, u64),
    pub previous_target_status: BundleStatus,
}

/// Outcome of staging a reset transition under `next_bundle_lock -> storage_coord.lock -> active_bundle_lock`.
#[derive(Debug, Clone)]
pub(crate) enum ResetStageOutcome {
    Staged(StagedTransition),
    Superseded,
    Failed,
}

/// Pure KV changes computed under `plugin.confirmation`, applied to host/logs/threads after unlocking.
pub(crate) struct SetSuccessPlan {
    version_name: String,
    persist_deleting_failed: bool,
    delete_previous: Option<(String, String)>,
}

/// 10 random `[0-9A-Za-z]` characters (bundle ids, temp folder names).
pub fn random_id() -> String {
    use ring::rand::SecureRandom;
    let rng = ring::rand::SystemRandom::new();
    let mut bytes = [0u8; 10];
    rng.fill(&mut bytes).expect("system RNG available");
    bytes
        .iter()
        .map(|byte| ID_ALPHABET[(*byte as usize) % ID_ALPHABET.len()] as char)
        .collect()
}

fn is_stored_bundle_id(key: &str, suffix: &str) -> Option<String> {
    let id = key.strip_suffix(suffix)?;
    (id.len() == 10 && id.bytes().all(|c| c.is_ascii_alphanumeric())).then(|| id.to_string())
}

/// Resolves `id` inside `root`, rejecting traversal, and (when it exists)
/// symlinks that point outside `root`.
pub fn resolve_inside(root: &Path, relative: &str) -> CoreResult<PathBuf> {
    let resolved = PathBuf::from(crate::paths::resolve_path_inside(&root.to_string_lossy(), relative)?);
    if let (Ok(canonical_root), Ok(canonical_target)) = (fs::canonicalize(root), fs::canonicalize(&resolved)) {
        if canonical_target == canonical_root || !canonical_target.starts_with(&canonical_root) {
            return Err(CoreError::new(
                "escapes_base",
                format!("Path escapes base directory: {relative}"),
            ));
        }
    }
    Ok(resolved)
}

pub(crate) fn remove_path(path: &Path) -> std::io::Result<()> {
    match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.is_dir() => remove_dir_iteratively(path),
        Ok(_) => fs::remove_file(path),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(error),
    }
}

/// `fs::remove_dir_all` recurses once per level (about 2 KiB of stack each on Apple
/// platforms): deleting a deep bundle tree overflowed host thread stacks (512 KiB on iOS
/// GCD workers) and aborted the app. Same walk, with the work list on the heap.
fn remove_dir_iteratively(root: &Path) -> std::io::Result<()> {
    let mut pending = vec![(root.to_path_buf(), false)];
    while let Some((dir, emptied)) = pending.pop() {
        if emptied {
            fs::remove_dir(&dir)?;
            continue;
        }
        pending.push((dir.clone(), true));
        for entry in fs::read_dir(&dir)? {
            let entry = entry?;
            // `file_type` does not follow symlinks: a link to a folder is removed, not walked.
            if entry.file_type()?.is_dir() {
                pending.push((entry.path(), false));
            } else {
                fs::remove_file(entry.path())?;
            }
        }
    }
    Ok(())
}

impl Engine {
    fn kv(&self, key: &str) -> Option<String> {
        self.host.kv_get(key, None)
    }

    fn kv_or(&self, key: &str, default: &str) -> String {
        self.host
            .kv_get(key, Some(default))
            .unwrap_or_else(|| default.to_string())
    }

    fn kv_put(&self, key: &str, value: Option<&str>) {
        self.host.kv_set(key, value);
    }

    fn info_key(&self, id: &str) -> String {
        format!("{id}{}", self.config().keys.info_suffix)
    }

    pub fn has_stored_bundle_info(&self, id: &str) -> bool {
        !id.is_empty() && id != ID_BUILTIN && id != VERSION_UNKNOWN && self.host.kv_contains(&self.info_key(id))
    }

    fn get_bundle_info_inner(&self, id: Option<&str>) -> (BundleInfo, bool) {
        let id = id.unwrap_or(VERSION_UNKNOWN);
        if id == ID_BUILTIN {
            let version_build = self.config().version_build.clone();
            return (
                BundleInfo::new(
                    ID_BUILTIN,
                    (!version_build.is_empty()).then_some(version_build),
                    BundleStatus::Success,
                    "",
                    "",
                ),
                false,
            );
        }
        if id == VERSION_UNKNOWN {
            return (
                BundleInfo::new(VERSION_UNKNOWN, None, BundleStatus::Error, "", ""),
                false,
            );
        }
        match Some(self.kv_or(&self.info_key(id), "")) {
            None => (BundleInfo::new(id, None, BundleStatus::Pending, "", ""), false),
            Some(stored) if stored.is_empty() => (BundleInfo::new(id, None, BundleStatus::Pending, "", ""), false),
            Some(stored) => match BundleInfo::from_stored_json(&stored) {
                Some(bundle) => (bundle, false),
                None => {
                    self.kv_put(&self.info_key(id), None);
                    (BundleInfo::new(id, None, BundleStatus::Error, "", ""), true)
                }
            },
        }
    }

    pub(crate) fn get_bundle_info_quiet(&self, id: Option<&str>) -> BundleInfo {
        self.get_bundle_info_inner(id).0
    }

    pub fn get_bundle_info(&self, id: Option<&str>) -> BundleInfo {
        let (info, corrupt) = self.get_bundle_info_inner(id);
        if corrupt {
            self.host.error("Failed to parse bundle info");
            self.host.debug(format!("Bundle ID: {}", id.unwrap_or(VERSION_UNKNOWN)));
        }
        info
    }

    pub(crate) fn save_bundle_info_quiet(&self, id: &str, info: Option<&BundleInfo>) -> bool {
        if let Some(info) = info {
            if info.is_builtin() || info.is_unknown() {
                return false;
            }
        }
        let key = self.info_key(id);
        match info {
            None => self.kv_put(&key, None),
            Some(info) => {
                let stored = info.with_id(id).to_stored_json();
                self.kv_put(&key, Some(&stored));
            }
        }
        true
    }

    pub fn save_bundle_info(&self, id: &str, info: Option<&BundleInfo>) -> bool {
        if let Some(info) = info {
            if info.is_builtin() || info.is_unknown() {
                self.host.debug(format!("Not saving info for bundle: [{id}]"));
                return false;
            }
        }
        let key = self.info_key(id);
        match info {
            None => {
                self.host.debug(format!("Removing info for bundle [{id}]"));
                self.kv_put(&key, None);
            }
            Some(info) => {
                let stored = info.with_id(id).to_stored_json();
                self.host.debug(format!("Storing info for bundle [{id}] {stored}"));
                self.kv_put(&key, Some(&stored));
            }
        }
        true
    }

    pub(crate) fn set_bundle_status_quiet(&self, id: &str, status: BundleStatus) {
        let info = self.get_bundle_info_quiet(Some(id));
        self.save_bundle_info_quiet(id, Some(&info.with_status(status)));
    }

    pub fn set_bundle_status(&self, id: &str, status: BundleStatus) {
        let info = self.get_bundle_info(Some(id));
        self.host
            .debug(format!("Setting status for bundle [{id}] to {}", status.as_str()));
        self.save_bundle_info(id, Some(&info.with_status(status)));
    }

    /// Bundles on disk (`raw == false`) or every stored record (`raw == true`).
    pub fn list(&self, raw: bool) -> Vec<BundleInfo> {
        if raw {
            let suffix = self.config().keys.info_suffix.clone();
            let mut ids: Vec<String> = self
                .host
                .kv_keys()
                .iter()
                .filter_map(|key| is_stored_bundle_id(key, &suffix))
                .collect();
            ids.sort();
            ids.dedup();
            return ids.iter().map(|id| self.get_bundle_info(Some(id))).collect();
        }
        let root = self.config().bundle_root.clone();
        let Ok(entries) = fs::read_dir(&root) else {
            self.host
                .info(format!("No versions available to list {}", root.display()));
            return Vec::new();
        };
        let mut ids: Vec<String> = entries
            .filter_map(Result::ok)
            .filter_map(|entry| entry.file_name().to_str().map(str::to_string))
            .filter(|name| !name.starts_with('.'))
            .collect();
        ids.sort();
        ids.iter().map(|id| self.get_bundle_info(Some(id))).collect()
    }

    pub fn get_bundle_info_by_name(&self, version: &str) -> Option<BundleInfo> {
        self.list(false)
            .into_iter()
            .find(|bundle| bundle.version_name() == version)
    }

    pub fn bundle_directory(&self, id: &str) -> CoreResult<PathBuf> {
        resolve_inside(&self.config().bundle_root, id)
    }

    pub(crate) fn bundle_exists_quiet(&self, id: &str) -> bool {
        let Ok(dir) = self.bundle_directory(id) else {
            return false;
        };
        let info = self.get_bundle_info_quiet(Some(id));
        dir.is_dir() && dir.join("index.html").exists() && !info.is_deleted() && !info.is_deleting()
    }

    pub fn bundle_exists(&self, id: &str) -> bool {
        let Ok(dir) = self.bundle_directory(id) else {
            return false;
        };
        let info = self.get_bundle_info(Some(id));
        dir.is_dir() && dir.join("index.html").exists() && !info.is_deleted() && !info.is_deleting()
    }

    // ---- current / fallback / next -------------------------------------------------

    pub fn current_bundle_path(&self) -> String {
        let builtin = self.config().builtin_server_path.clone();
        let key = self.config().keys.server_path.clone();
        let path = if builtin.is_empty() {
            self.kv(&key).unwrap_or_default()
        } else {
            self.kv_or(&key, &builtin)
        };
        if path.trim().is_empty() {
            builtin
        } else {
            path
        }
    }

    pub fn is_using_builtin(&self) -> bool {
        let path = self.current_bundle_path();
        path.trim().is_empty() || path == self.config().builtin_server_path || path == "public"
    }

    pub fn current_bundle_id(&self) -> String {
        if self.is_using_builtin() {
            return ID_BUILTIN.to_string();
        }
        let path = self.current_bundle_path();
        path.rsplit('/').next().unwrap_or(&path).to_string()
    }

    pub(crate) fn current_bundle_quiet(&self) -> BundleInfo {
        self.get_bundle_info_quiet(Some(&self.current_bundle_id()))
    }

    pub fn current_bundle(&self) -> BundleInfo {
        self.get_bundle_info(Some(&self.current_bundle_id()))
    }

    /// Writes `keys.server_path` and increments both `active_bundle_generation` and the
    /// shared `storage_coord.activation_rev` while the caller already holds `storage_coord.lock`
    /// and `active_bundle_lock`. Must not invoke host callbacks under lock.
    fn set_current_bundle_path_locked(&self, storage_coord: &super::StorageRootCoord, path: &str) -> (u64, u64) {
        let key = self.config().keys.server_path.clone();
        self.kv_put(&key, Some(path));
        let active_gen = self
            .active_bundle_generation
            .fetch_add(1, std::sync::atomic::Ordering::SeqCst)
            + 1;
        let storage_rev = storage_coord.bump_activation_rev();
        (active_gen, storage_rev)
    }

    fn set_current_bundle_path(&self, path: &str) -> (u64, u64) {
        let storage_coord = self.storage_coord();
        let _storage_guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
        let _guard = self
            .active_bundle_lock
            .lock()
            .unwrap_or_else(|poison| poison.into_inner());
        self.set_current_bundle_path_locked(&storage_coord, path)
    }

    fn builtin_path(&self) -> String {
        self.config().builtin_server_path.clone()
    }

    /// The current bundle `failed_id` crashed the app (crash-loop breaker, at plugin load):
    /// points the current bundle back at the last successful one, else builtin. No reload: the
    /// host applies the current path after the load.
    pub(crate) fn leave_failed_current_bundle(&self, failed_id: &str) {
        let fallback = self.fallback_bundle();
        let fallback_dir = (!fallback.is_builtin()
            && fallback.id() != failed_id
            && !fallback.is_error()
            && self.bundle_exists(fallback.id()))
        .then(|| self.bundle_directory(fallback.id()).ok())
        .flatten();
        match fallback_dir {
            Some(dir) => {
                self.host
                    .warn(format!("Going back to bundle {} after native crashes", fallback.id()));
                self.set_current_bundle_path(&dir.to_string_lossy());
            }
            None => {
                self.host.warn("Going back to the builtin bundle after native crashes");
                self.set_current_bundle_path(&self.builtin_path());
            }
        }
    }

    pub(crate) fn fallback_bundle_quiet(&self) -> BundleInfo {
        let id = self.kv_or(&self.config().keys.fallback, ID_BUILTIN);
        self.get_bundle_info_quiet(Some(&id))
    }

    pub fn fallback_bundle(&self) -> BundleInfo {
        let id = self.kv_or(&self.config().keys.fallback, ID_BUILTIN);
        self.get_bundle_info(Some(&id))
    }

    fn set_fallback_bundle(&self, fallback: Option<&BundleInfo>) {
        let id = fallback.map_or(ID_BUILTIN.to_string(), |bundle| bundle.id().to_string());
        self.kv_put(&self.config().keys.fallback, Some(&id));
    }

    pub(crate) fn next_bundle_quiet(&self) -> Option<BundleInfo> {
        let id = self.kv(&self.config().keys.next)?;
        Some(self.get_bundle_info_quiet(Some(&id)))
    }

    pub fn next_bundle(&self) -> Option<BundleInfo> {
        let id = self.kv(&self.config().keys.next)?;
        Some(self.get_bundle_info(Some(&id)))
    }

    fn preview_fallback_bundle_quiet(&self) -> Option<BundleInfo> {
        let id = self.kv(&self.config().keys.preview_fallback)?;
        let bundle = self.get_bundle_info_quiet(Some(&id));
        if bundle.is_error() || (!bundle.is_builtin() && !self.bundle_exists_quiet(&id)) {
            self.kv_put(&self.config().keys.preview_fallback, None);
            return None;
        }
        Some(bundle)
    }

    pub fn preview_fallback_bundle(&self) -> Option<BundleInfo> {
        let id = self.kv(&self.config().keys.preview_fallback)?;
        let bundle = self.get_bundle_info(Some(&id));
        if bundle.is_error() || (!bundle.is_builtin() && !self.bundle_exists(&id)) {
            self.set_preview_fallback_bundle(None);
            return None;
        }
        Some(bundle)
    }

    pub fn set_preview_fallback_bundle(&self, fallback: Option<&str>) -> bool {
        let key = self.config().keys.preview_fallback.clone();
        match fallback {
            None => self.kv_put(&key, None),
            Some(id) => {
                let bundle = self.get_bundle_info(Some(id));
                if bundle.is_error() || (!bundle.is_builtin() && !self.bundle_exists(id)) {
                    return false;
                }
                self.kv_put(&key, Some(id));
            }
        }
        true
    }

    pub(crate) fn set_next_bundle_locked(&self, next: &str) -> SetNextLocked {
        let key = self.config().keys.next.clone();
        let bundle = self.get_bundle_info_quiet(Some(next));
        if !bundle.is_builtin() && (bundle.is_deleting() || bundle.is_deleted() || !self.bundle_exists_quiet(next)) {
            return SetNextLocked::Rejected;
        }
        if next == self.current_bundle_id() && bundle.status() == BundleStatus::Success {
            return SetNextLocked::AlreadyCurrent(next.to_string());
        }
        self.kv_put(&key, Some(next));
        self.set_bundle_status_quiet(next, BundleStatus::Pending);
        let current_version = self.current_bundle_quiet().version_name().to_string();
        SetNextLocked::Updated {
            bundle,
            current_version,
        }
    }

    /// Clears `keys.next` while the caller already holds `storage_coord.lock`.
    pub(crate) fn clear_next_bundle_locked(&self) {
        let key = self.config().keys.next.clone();
        self.kv_put(&key, None);
    }

    /// Clears `keys.next` only if it still points at `expected_id`, serialized under `storage_coord.lock`.
    pub(crate) fn clear_next_bundle_if_matches(&self, expected_id: &str) -> bool {
        if expected_id.is_empty() {
            return false;
        }
        let storage_coord = self.storage_coord();
        let _guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
        if self
            .next_bundle_quiet()
            .is_some_and(|queued| queued.id() == expected_id)
        {
            self.clear_next_bundle_locked();
            return true;
        }
        false
    }

    pub(crate) fn finish_set_next_bundle(&self, outcome: SetNextLocked) -> bool {
        match outcome {
            SetNextLocked::Rejected => false,
            SetNextLocked::AlreadyCurrent(id) => {
                self.host.info(format!(
                    "Bundle {id} is already the current successful bundle. Skip next()."
                ));
                true
            }
            SetNextLocked::Updated {
                bundle,
                current_version,
            } => {
                self.send_stats("set_next", Some(bundle.version_name()), Some(&current_version), None);
                self.host.emit("setNext", &json!({ "bundle": bundle.to_js() }));
                true
            }
        }
    }

    pub fn set_next_bundle(&self, next: Option<&str>) -> bool {
        let key = self.config().keys.next.clone();
        let Some(next) = next else {
            self.kv_put(&key, None);
            return true;
        };
        let outcome = {
            let storage_coord = self.storage_coord();
            let _guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
            self.set_next_bundle_locked(next)
        };
        self.finish_set_next_bundle(outcome)
    }

    // ---- delete ------------------------------------------------------------------------

    fn pending_delete_ids(&self) -> Vec<String> {
        self.kv_or(&self.config().keys.pending_deletes, "")
            .split(',')
            .filter(|part| !part.is_empty())
            .map(str::to_string)
            .fold(Vec::new(), |mut ids, id| {
                if !ids.contains(&id) {
                    ids.push(id);
                }
                ids
            })
    }

    fn write_pending_delete_ids(&self, ids: &[String]) {
        let key = self.config().keys.pending_deletes.clone();
        if ids.is_empty() {
            self.kv_put(&key, None);
        } else {
            self.kv_put(&key, Some(&ids.join(",")));
        }
    }

    pub(crate) fn enqueue_pending_delete(&self, id: &str) {
        let mut ids = self.pending_delete_ids();
        if id.is_empty() || ids.iter().any(|existing| existing == id) {
            return;
        }
        ids.push(id.to_string());
        self.write_pending_delete_ids(&ids);
    }

    fn dequeue_pending_delete(&self, id: &str) {
        let mut ids = self.pending_delete_ids();
        let before = ids.len();
        ids.retain(|existing| existing != id);
        if ids.len() != before {
            self.write_pending_delete_ids(&ids);
        }
    }

    /// Deletes a bundle folder. Marks the record DELETING first so a kill mid-delete
    /// resumes on next launch; only drops the record once the folder is gone.
    pub fn delete_bundle(&self, id: &str, remove_info: bool, cancel_active_download: bool) -> bool {
        let protected = |bundle: Option<BundleInfo>| {
            bundle.is_some_and(|bundle| {
                !bundle.is_deleted() && !bundle.is_error() && !bundle.is_deleting() && bundle.id() == id
            })
        };
        let pre_check: Result<(PathBuf, BundleInfo), (&'static str, Option<String>)> = {
            let storage_coord = self.storage_coord();
            let _guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
            match self.bundle_directory(id) {
                Err(error) => Err((
                    "Cannot delete bundle with invalid id",
                    Some(format!("Bundle ID: {id}, Error: {}", error.message)),
                )),
                Ok(dir) => {
                    let deleted = self.get_bundle_info_quiet(Some(id));
                    if deleted.is_builtin() || self.current_bundle_id() == id {
                        Err((
                            "Cannot delete current or builtin bundle",
                            Some(format!("Bundle ID: {id}")),
                        ))
                    } else if protected(self.preview_fallback_bundle_quiet()) {
                        Err((
                            "Cannot delete the preview fallback bundle",
                            Some(format!("Bundle ID: {id}")),
                        ))
                    } else if protected(self.next_bundle_quiet()) {
                        Err(("Cannot delete the next bundle", Some(format!("Bundle ID: {id}"))))
                    } else if !self.has_stored_bundle_info(id) && !dir.exists() {
                        Err(("Cannot delete unknown bundle", Some(format!("Bundle ID: {id}"))))
                    } else if !deleted.is_deleting()
                        && !self.save_bundle_info_quiet(id, Some(&deleted.with_status(BundleStatus::Deleting)))
                    {
                        Err(("Failed to persist DELETING marker, aborting disk delete", None))
                    } else {
                        Ok((dir, deleted))
                    }
                }
            }
        };
        let (dir, deleted) = match pre_check {
            Ok(pair) => pair,
            Err((error, debug)) => {
                self.host.error(error);
                if let Some(debug) = debug {
                    self.host.debug(debug);
                }
                return false;
            }
        };
        // Never hold storage_coord.lock across host cancellation hooks or waits (deadlocks with finish_install / fail_download).
        if cancel_active_download && !self.cancel_bundle_download(id, deleted.version_name()) {
            self.host.error("Failed to cancel active download before delete");
            return false;
        }
        let finish_error: Option<(&'static str, Option<String>)> = {
            let storage_coord = self.storage_coord();
            let _guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
            if self.current_bundle_id() == id
                || protected(self.preview_fallback_bundle_quiet())
                || protected(self.next_bundle_quiet())
            {
                Some((
                    "Bundle became protected before delete completed, aborting delete",
                    Some(format!("Bundle ID: {id}")),
                ))
            } else if let Some(err) = dir.exists().then(|| remove_path(&dir).err()).flatten() {
                Some((
                    "Failed to delete bundle folder, will retry later",
                    Some(format!("Bundle ID: {id}, Error: {err}")),
                ))
            } else if dir.exists() {
                Some(("Bundle folder still present after delete, will retry later", None))
            } else {
                let finalized = if remove_info {
                    self.save_bundle_info_quiet(id, None)
                } else {
                    self.save_bundle_info_quiet(id, Some(&deleted.with_status(BundleStatus::Deleted)))
                };
                if !finalized {
                    Some(("Failed to finalize delete registry update, will retry later", None))
                } else {
                    self.dequeue_pending_delete(id);
                    None
                }
            }
        };
        if let Some((error, debug)) = finish_error {
            self.host.error(error);
            if let Some(debug) = debug {
                self.host.debug(debug);
            }
            return false;
        }
        self.send_stats("delete", Some(deleted.version_name()), None, None);
        self.host.info("Bundle deleted and confirmed gone");
        self.host.debug(format!("Bundle ID: {id}"));
        true
    }

    /// Resumes deletes interrupted by a kill, one by one.
    pub fn drain_pending_deletes(&self) {
        let mut ids: Vec<String> = self
            .list(true)
            .into_iter()
            .filter(|info| info.is_deleting() && !info.id().is_empty())
            .map(|info| info.id().to_string())
            .collect();
        for id in self.pending_delete_ids() {
            if !ids.contains(&id) {
                ids.push(id);
            }
        }
        for id in ids {
            self.host.info(format!("Resuming pending delete for bundle: {id}"));
            if self.delete_bundle(&id, true, true) {
                self.dequeue_pending_delete(&id);
            }
            std::thread::sleep(DELETE_PACE);
        }
    }

    // ---- set / reset -------------------------------------------------------------------

    pub(crate) fn set_bundle_for_reload(&self, id: &str, clear_next_if_current: bool) -> Option<SetBundleAttempt> {
        let bundle = self.get_bundle_info(Some(id));
        if bundle.is_builtin() {
            let builtin_path = self.builtin_path();
            self.host.debug("reset: false");
            let storage_coord = self.storage_coord();
            let (attempt, previous_name) = {
                let _next_guard = self
                    .plugin
                    .next_bundle_lock
                    .lock()
                    .unwrap_or_else(|poison| poison.into_inner());
                let _storage_guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
                let _active_guard = self
                    .active_bundle_lock
                    .lock()
                    .unwrap_or_else(|poison| poison.into_inner());
                let previous_state = self.capture_reset_state();
                let previous_status = self.get_bundle_info_quiet(Some(ID_BUILTIN)).status();
                let previous_name = self.current_bundle_quiet().version_name().to_string();
                let queue_generation = self
                    .plugin
                    .next_bundle_generation
                    .load(std::sync::atomic::Ordering::SeqCst);
                self.reset_epoch.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                let (active_generation, storage_activation_rev) =
                    self.set_current_bundle_path_locked(&storage_coord, &builtin_path);
                self.set_fallback_bundle(None);
                if clear_next_if_current {
                    self.clear_next_bundle_locked();
                }
                (
                    SetBundleAttempt {
                        previous_state,
                        previous_status,
                        queue_generation,
                        active_generation,
                        storage_activation_rev,
                    },
                    previous_name,
                )
            };
            self.host.will_switch_bundle(&builtin_path);
            self.host.info(format!(
                "Current bundle set to: {}",
                if builtin_path.is_empty() {
                    ID_BUILTIN
                } else {
                    &builtin_path
                }
            ));
            if clear_next_if_current {
                self.finalize_reset_transition(&previous_name, false);
            } else {
                let current = self.current_bundle().version_name().to_string();
                self.send_stats("reset", Some(&current), Some(&previous_name), None);
            }
            return Some(attempt);
        }
        let dir = match self.bundle_directory(id) {
            Ok(dir) => dir,
            Err(error) => {
                self.host.error("Invalid bundle id");
                self.host.debug(format!("Bundle ID: {id}, Error: {}", error.message));
                self.set_bundle_status(id, BundleStatus::Error);
                self.send_stats("set_fail", Some(bundle.version_name()), None, None);
                return None;
            }
        };
        let target_path = dir.to_string_lossy().to_string();
        self.host.info(format!("Setting next active bundle: {id}"));
        enum SetReloadOutcome {
            Activated {
                attempt: SetBundleAttempt,
                version: String,
                previous: String,
                floor_debug: Option<String>,
            },
            BelowFloor {
                version: String,
                check: super::download::VersionFloorCheck,
            },
            Failed {
                version: String,
            },
        }
        let storage_coord = self.storage_coord();
        let outcome = {
            let _next_guard = self
                .plugin
                .next_bundle_lock
                .lock()
                .unwrap_or_else(|poison| poison.into_inner());
            let _storage_guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
            let _active_guard = self
                .active_bundle_lock
                .lock()
                .unwrap_or_else(|poison| poison.into_inner());
            let live = self.get_bundle_info_quiet(Some(id));
            if !live.is_deleting() && !live.is_deleted() && self.bundle_exists_quiet(id) {
                match self.check_version_not_below_builtin_no_stats(live.version_name()) {
                    check @ super::download::VersionFloorCheck::BelowBuiltin { .. } => SetReloadOutcome::BelowFloor {
                        version: live.version_name().to_string(),
                        check,
                    },
                    super::download::VersionFloorCheck::Allowed { unparseable_debug } => {
                        let previous_state = self.capture_reset_state();
                        let previous_status = live.status();
                        let queue_generation = self
                            .plugin
                            .next_bundle_generation
                            .load(std::sync::atomic::Ordering::SeqCst);
                        let previous = self.current_bundle_quiet().version_name().to_string();
                        let (active_generation, storage_activation_rev) =
                            self.set_current_bundle_path_locked(&storage_coord, &target_path);
                        self.set_bundle_status_quiet(id, BundleStatus::Pending);
                        if clear_next_if_current && self.next_bundle_quiet().is_some_and(|next| next.id() == id) {
                            self.clear_next_bundle_locked();
                        }
                        SetReloadOutcome::Activated {
                            attempt: SetBundleAttempt {
                                previous_state,
                                previous_status,
                                queue_generation,
                                active_generation,
                                storage_activation_rev,
                            },
                            version: live.version_name().to_string(),
                            previous,
                            floor_debug: unparseable_debug,
                        }
                    }
                }
            } else {
                if !live.is_deleting() && !live.is_deleted() {
                    self.set_bundle_status_quiet(id, BundleStatus::Error);
                }
                SetReloadOutcome::Failed {
                    version: live.version_name().to_string(),
                }
            }
        };
        match outcome {
            SetReloadOutcome::Activated {
                attempt,
                version,
                previous,
                floor_debug,
            } => {
                if let Some(debug) = floor_debug {
                    self.host.debug(debug);
                }
                self.host.will_switch_bundle(&target_path);
                self.host.info(format!("Current bundle set to: {target_path}"));
                self.send_stats("set", Some(&version), Some(&previous), None);
                Some(attempt)
            }
            SetReloadOutcome::BelowFloor { version, check } => {
                let _ = self.finish_version_floor_check(&version, check);
                None
            }
            SetReloadOutcome::Failed { version } => {
                self.send_stats("set_fail", Some(&version), None, None);
                None
            }
        }
    }

    pub fn set_bundle(&self, id: &str) -> bool {
        self.set_bundle_with_generation(id).is_some()
    }

    pub(crate) fn set_bundle_with_generation(&self, id: &str) -> Option<(u64, u64)> {
        let bundle = self.get_bundle_info(Some(id));
        if bundle.is_builtin() {
            return Some(self.reset_with_generation(false));
        }
        let dir = match self.bundle_directory(id) {
            Ok(dir) => dir,
            Err(error) => {
                self.host.error("Invalid bundle id");
                self.host.debug(format!("Bundle ID: {id}, Error: {}", error.message));
                self.set_bundle_status(id, BundleStatus::Error);
                self.send_stats("set_fail", Some(bundle.version_name()), None, None);
                return None;
            }
        };
        let target_path = dir.to_string_lossy().to_string();
        self.host.info(format!("Setting next active bundle: {id}"));
        enum SetOutcome {
            Activated {
                tokens: (u64, u64),
                version: String,
                previous: String,
                floor_debug: Option<String>,
            },
            BelowFloor {
                version: String,
                check: super::download::VersionFloorCheck,
            },
            Failed {
                version: String,
            },
        }
        let storage_coord = self.storage_coord();
        let outcome = {
            let _guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
            let live = self.get_bundle_info_quiet(Some(id));
            if !live.is_deleting() && !live.is_deleted() && self.bundle_exists_quiet(id) {
                match self.check_version_not_below_builtin_no_stats(live.version_name()) {
                    check @ super::download::VersionFloorCheck::BelowBuiltin { .. } => SetOutcome::BelowFloor {
                        version: live.version_name().to_string(),
                        check,
                    },
                    super::download::VersionFloorCheck::Allowed { unparseable_debug } => {
                        let previous = self.current_bundle_quiet().version_name().to_string();
                        let _active_guard = self
                            .active_bundle_lock
                            .lock()
                            .unwrap_or_else(|poison| poison.into_inner());
                        let tokens = self.set_current_bundle_path_locked(&storage_coord, &target_path);
                        self.set_bundle_status_quiet(id, BundleStatus::Pending);
                        // PR #948: clear `next` once this bundle is activated by set().
                        if self.next_bundle_quiet().is_some_and(|next| next.id() == id) {
                            self.kv_put(&self.config().keys.next, None);
                        }
                        SetOutcome::Activated {
                            tokens,
                            version: live.version_name().to_string(),
                            previous,
                            floor_debug: unparseable_debug,
                        }
                    }
                }
            } else {
                if !live.is_deleting() && !live.is_deleted() {
                    self.set_bundle_status_quiet(id, BundleStatus::Error);
                }
                SetOutcome::Failed {
                    version: live.version_name().to_string(),
                }
            }
        };
        match outcome {
            SetOutcome::Activated {
                tokens,
                version,
                previous,
                floor_debug,
            } => {
                if let Some(debug) = floor_debug {
                    self.host.debug(debug);
                }
                self.host.will_switch_bundle(&target_path);
                self.host.info(format!("Current bundle set to: {target_path}"));
                self.send_stats("set", Some(&version), Some(&previous), None);
                Some(tokens)
            }
            SetOutcome::BelowFloor { version, check } => {
                let _ = self.finish_version_floor_check(&version, check);
                None
            }
            SetOutcome::Failed { version } => {
                self.send_stats("set_fail", Some(&version), None, None);
                None
            }
        }
    }

    pub fn can_set(&self, bundle: &BundleInfo) -> bool {
        bundle.is_builtin() || self.bundle_exists(bundle.id())
    }

    pub fn stage_pending_reload(&self, bundle: &BundleInfo) -> bool {
        self.stage_pending_reload_atomic(bundle, false).is_some()
    }

    pub(crate) fn stage_pending_reload_atomic(
        &self,
        bundle: &BundleInfo,
        mark_pending: bool,
    ) -> Option<StagedTransition> {
        if bundle.is_builtin() {
            return None;
        }
        let dir = self.bundle_directory(bundle.id()).ok()?;
        let target_path = dir.to_string_lossy().to_string();
        enum StageOutcome {
            Staged {
                staged: StagedTransition,
                floor_debug: Option<String>,
            },
            Rejected,
            BelowFloor(super::download::VersionFloorCheck),
        }
        let storage_coord = self.storage_coord();
        let outcome = {
            let _next_guard = self
                .plugin
                .next_bundle_lock
                .lock()
                .unwrap_or_else(|poison| poison.into_inner());
            let _storage_guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
            let _active_guard = self
                .active_bundle_lock
                .lock()
                .unwrap_or_else(|poison| poison.into_inner());
            let live = self.get_bundle_info_quiet(Some(bundle.id()));
            if live.is_deleting() || live.is_deleted() || !self.bundle_exists_quiet(bundle.id()) {
                StageOutcome::Rejected
            } else {
                match self.check_version_not_below_builtin_no_stats(bundle.version_name()) {
                    check @ super::download::VersionFloorCheck::BelowBuiltin { .. } => StageOutcome::BelowFloor(check),
                    super::download::VersionFloorCheck::Allowed { unparseable_debug } => {
                        let previous_state = self.capture_reset_state();
                        let previous_name = self.current_bundle_quiet().version_name().to_string();
                        let queue_generation = self
                            .plugin
                            .next_bundle_generation
                            .load(std::sync::atomic::Ordering::SeqCst);
                        let previous_target_status = live.status();
                        let active_tokens = self.set_current_bundle_path_locked(&storage_coord, &target_path);
                        if mark_pending {
                            self.set_bundle_status_quiet(bundle.id(), BundleStatus::Pending);
                        }
                        StageOutcome::Staged {
                            staged: StagedTransition {
                                previous_state,
                                previous_name,
                                queue_generation,
                                active_tokens,
                                previous_target_status,
                            },
                            floor_debug: unparseable_debug,
                        }
                    }
                }
            }
        };
        match outcome {
            StageOutcome::Staged { staged, floor_debug } => {
                if let Some(debug) = floor_debug {
                    self.host.debug(debug);
                }
                self.host.will_switch_bundle(&target_path);
                self.host.info(format!("Current bundle set to: {target_path}"));
                Some(staged)
            }
            StageOutcome::Rejected => None,
            StageOutcome::BelowFloor(check) => {
                let _ = self.finish_version_floor_check(bundle.version_name(), check);
                None
            }
        }
    }

    pub fn stage_preview_fallback_reload(&self, bundle: &BundleInfo) -> bool {
        self.stage_preview_fallback_reload_atomic(bundle).is_some()
    }

    pub(crate) fn stage_preview_fallback_reload_atomic(&self, bundle: &BundleInfo) -> Option<StagedTransition> {
        if bundle.is_error() {
            return None;
        }
        if bundle.is_builtin() {
            let builtin_path = self.builtin_path();
            let storage_coord = self.storage_coord();
            let staged = {
                let _next_guard = self
                    .plugin
                    .next_bundle_lock
                    .lock()
                    .unwrap_or_else(|poison| poison.into_inner());
                let _storage_guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
                let _active_guard = self
                    .active_bundle_lock
                    .lock()
                    .unwrap_or_else(|poison| poison.into_inner());
                let previous_state = self.capture_reset_state();
                let previous_name = self.current_bundle_quiet().version_name().to_string();
                let queue_generation = self
                    .plugin
                    .next_bundle_generation
                    .load(std::sync::atomic::Ordering::SeqCst);
                let active_tokens = self.set_current_bundle_path_locked(&storage_coord, &builtin_path);
                StagedTransition {
                    previous_state,
                    previous_name,
                    queue_generation,
                    active_tokens,
                    previous_target_status: BundleStatus::Success,
                }
            };
            self.host.will_switch_bundle(&builtin_path);
            self.host.info(format!(
                "Current bundle set to: {}",
                if builtin_path.is_empty() {
                    ID_BUILTIN
                } else {
                    &builtin_path
                }
            ));
            return Some(staged);
        }
        self.stage_pending_reload_atomic(bundle, false)
    }

    pub fn finalize_pending_reload(&self, bundle: &BundleInfo, previous_bundle_name: &str) {
        if !bundle.is_builtin() {
            self.send_stats("set", Some(bundle.version_name()), Some(previous_bundle_name), None);
        }
    }

    pub fn capture_reset_state(&self) -> ResetState {
        ResetState {
            current_bundle_path: self.current_bundle_path(),
            fallback_bundle_id: self.kv_or(&self.config().keys.fallback, ID_BUILTIN),
            next_bundle_id: self.kv(&self.config().keys.next),
        }
    }

    pub(crate) fn restore_reset_state_locked(
        &self,
        storage_coord: &super::StorageRootCoord,
        state: &ResetState,
    ) -> ((u64, u64), Option<String>) {
        let builtin = self.builtin_path();
        let trimmed = state.current_bundle_path.trim();
        let mut warning = None;
        let path = if trimmed.is_empty() || trimmed == builtin || trimmed == "public" {
            builtin.clone()
        } else {
            let candidate_id = trimmed.rsplit('/').next().unwrap_or(trimmed);
            if self.bundle_exists_quiet(candidate_id) {
                state.current_bundle_path.clone()
            } else {
                warning = Some(format!(
                    "Saved bundle {candidate_id} is no longer available during restore; falling back to builtin"
                ));
                builtin.clone()
            }
        };
        let keys = self.config().keys.clone();
        self.kv_put(&keys.server_path, Some(&path));
        let fallback = if !state.fallback_bundle_id.is_empty()
            && state.fallback_bundle_id != ID_BUILTIN
            && self.bundle_exists_quiet(&state.fallback_bundle_id)
        {
            state.fallback_bundle_id.as_str()
        } else {
            ID_BUILTIN
        };
        self.kv_put(&keys.fallback, Some(fallback));
        match state
            .next_bundle_id
            .as_deref()
            .filter(|next| !next.is_empty() && (*next == ID_BUILTIN || self.bundle_exists_quiet(next)))
        {
            Some(next) => self.kv_put(&keys.next, Some(next)),
            None => self.kv_put(&keys.next, None),
        }
        let active_gen = self
            .active_bundle_generation
            .fetch_add(1, std::sync::atomic::Ordering::SeqCst)
            + 1;
        let storage_rev = storage_coord.bump_activation_rev();
        ((active_gen, storage_rev), warning)
    }

    pub fn restore_reset_state(&self, state: &ResetState) {
        let storage_coord = self.storage_coord();
        let warning = {
            let _storage_guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
            let _guard = self
                .active_bundle_lock
                .lock()
                .unwrap_or_else(|poison| poison.into_inner());
            self.restore_reset_state_locked(&storage_coord, state).1
        };
        if let Some(warning) = warning {
            self.host.warn(warning);
        }
    }

    /// Writes the watchdog fallback pointer while the caller already holds `storage_coord.lock`.
    fn preserve_fallback_for_watchdog_locked(&self, state: &ResetState, activating_id: &str) {
        let fallback = if state.fallback_bundle_id.is_empty() || state.fallback_bundle_id == activating_id {
            ID_BUILTIN
        } else {
            state.fallback_bundle_id.as_str()
        };
        self.kv_put(&self.config().keys.fallback, Some(fallback));
    }

    pub(crate) fn enforce_startup_version_floor(&self) -> bool {
        let builtin_path = self.builtin_path();
        let storage_coord = self.storage_coord();
        enum StartupFloorOutcome {
            Allowed(Option<String>),
            Reset {
                builtin_version: String,
                rejected_version: String,
                check: super::download::VersionFloorCheck,
            },
        }
        let outcome = {
            let _guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
            let current = self.current_bundle_quiet();
            if current.is_builtin() {
                return false;
            }
            match self.check_version_not_below_builtin_no_stats(current.version_name()) {
                super::download::VersionFloorCheck::Allowed { unparseable_debug } => {
                    StartupFloorOutcome::Allowed(unparseable_debug)
                }
                check @ super::download::VersionFloorCheck::BelowBuiltin { .. } => {
                    if self.next_bundle_quiet().is_some_and(|next| next.id() == current.id()) {
                        self.kv_put(&self.config().keys.next, None);
                    }
                    let _active_guard = self
                        .active_bundle_lock
                        .lock()
                        .unwrap_or_else(|poison| poison.into_inner());
                    let _ = self.set_current_bundle_path_locked(&storage_coord, &builtin_path);
                    self.set_fallback_bundle(None);
                    let rejected_version = current.version_name().to_string();
                    let builtin_version = self.current_bundle_quiet().version_name().to_string();
                    StartupFloorOutcome::Reset {
                        builtin_version,
                        rejected_version,
                        check,
                    }
                }
            }
        };
        match outcome {
            StartupFloorOutcome::Allowed(debug) => {
                if let Some(debug) = debug {
                    self.host.debug(debug);
                }
                false
            }
            StartupFloorOutcome::Reset {
                builtin_version,
                rejected_version,
                check,
            } => {
                self.host
                    .info("Stored startup bundle is below the native version. Falling back to builtin.");
                self.host.will_switch_bundle(&builtin_path);
                self.host.info(format!(
                    "Current bundle set to: {}",
                    if builtin_path.is_empty() {
                        ID_BUILTIN
                    } else {
                        &builtin_path
                    }
                ));
                let _ = self.finish_version_floor_check(&rejected_version, check);
                self.send_stats("reset", Some(&builtin_version), Some(&rejected_version), None);
                true
            }
        }
    }

    pub fn prepare_reset_state_for_transition(&self) {
        let _ = self.prepare_reset_transition_atomic();
    }

    fn prepare_reset_transition_atomic_inner(
        &self,
        clear_all_next: bool,
        expected_active: Option<(u64, u64)>,
    ) -> Option<StagedTransition> {
        let builtin_path = self.builtin_path();
        let storage_coord = self.storage_coord();
        let staged = {
            let _next_guard = self
                .plugin
                .next_bundle_lock
                .lock()
                .unwrap_or_else(|poison| poison.into_inner());
            let _storage_guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
            let _active_guard = self
                .active_bundle_lock
                .lock()
                .unwrap_or_else(|poison| poison.into_inner());
            if expected_active.is_some_and(|(active_gen, storage_rev)| {
                self.active_bundle_generation.load(std::sync::atomic::Ordering::SeqCst) != active_gen
                    || storage_coord.current_rev() != storage_rev
            }) {
                return None;
            }
            let previous_state = self.capture_reset_state();
            let previous_name = self.current_bundle_quiet().version_name().to_string();
            let queue_generation = self
                .plugin
                .next_bundle_generation
                .load(std::sync::atomic::Ordering::SeqCst);
            self.reset_epoch.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            let active_tokens = self.set_current_bundle_path_locked(&storage_coord, &builtin_path);
            self.set_fallback_bundle(None);
            if clear_all_next || self.next_bundle_quiet().is_some_and(|queued| queued.id() == ID_BUILTIN) {
                self.clear_next_bundle_locked();
            }
            StagedTransition {
                previous_state,
                previous_name,
                queue_generation,
                active_tokens,
                previous_target_status: BundleStatus::Success,
            }
        };
        self.host.will_switch_bundle(&builtin_path);
        self.host.info(format!(
            "Current bundle set to: {}",
            if builtin_path.is_empty() {
                ID_BUILTIN
            } else {
                &builtin_path
            }
        ));
        Some(staged)
    }

    pub(crate) fn prepare_reset_transition_atomic(&self) -> StagedTransition {
        self.prepare_reset_transition_atomic_inner(true, None)
            .expect("unconditional reset transition cannot be superseded")
    }

    pub(crate) fn prepare_reset_transition_atomic_if(
        &self,
        expected_active: Option<(u64, u64)>,
    ) -> Option<StagedTransition> {
        self.prepare_reset_transition_atomic_inner(true, expected_active)
    }

    pub(crate) fn stage_reset_to_bundle_atomic(&self, id: &str, clear_all_next: bool) -> Option<StagedTransition> {
        match self.stage_reset_to_bundle_atomic_if(id, clear_all_next, None) {
            ResetStageOutcome::Staged(staged) => Some(staged),
            ResetStageOutcome::Superseded | ResetStageOutcome::Failed => None,
        }
    }

    pub(crate) fn stage_reset_to_bundle_atomic_if(
        &self,
        id: &str,
        clear_all_next: bool,
        expected_active: Option<(u64, u64)>,
    ) -> ResetStageOutcome {
        if expected_active.is_some_and(|expected| self.current_activation_tokens() != expected) {
            return ResetStageOutcome::Superseded;
        }
        if id == ID_BUILTIN {
            return match self.prepare_reset_transition_atomic_inner(clear_all_next, expected_active) {
                Some(staged) => ResetStageOutcome::Staged(staged),
                None => ResetStageOutcome::Superseded,
            };
        }
        let dir = match self.bundle_directory(id) {
            Ok(dir) => dir,
            Err(error) => {
                let version = self.get_bundle_info(Some(id)).version_name().to_string();
                self.host.error("Invalid bundle id");
                self.host.debug(format!("Bundle ID: {id}, Error: {}", error.message));
                self.set_bundle_status(id, BundleStatus::Error);
                self.send_stats("set_fail", Some(&version), None, None);
                return ResetStageOutcome::Failed;
            }
        };
        let target_path = dir.to_string_lossy().to_string();
        self.host.info(format!("Setting next active bundle: {id}"));
        enum InnerResetOutcome {
            Staged {
                staged: StagedTransition,
                version: String,
                floor_debug: Option<String>,
            },
            Superseded,
            BelowFloor {
                version: String,
                check: super::download::VersionFloorCheck,
            },
            Failed {
                version: String,
            },
        }
        let storage_coord = self.storage_coord();
        let outcome = {
            let _next_guard = self
                .plugin
                .next_bundle_lock
                .lock()
                .unwrap_or_else(|poison| poison.into_inner());
            let _storage_guard = storage_coord.lock.lock().unwrap_or_else(|poison| poison.into_inner());
            let _active_guard = self
                .active_bundle_lock
                .lock()
                .unwrap_or_else(|poison| poison.into_inner());
            if expected_active.is_some_and(|(active_gen, storage_rev)| {
                self.active_bundle_generation.load(std::sync::atomic::Ordering::SeqCst) != active_gen
                    || storage_coord.current_rev() != storage_rev
            }) {
                InnerResetOutcome::Superseded
            } else {
                let live = self.get_bundle_info_quiet(Some(id));
                if !live.is_deleting() && !live.is_deleted() && self.bundle_exists_quiet(id) {
                    match self.check_version_not_below_builtin_no_stats(live.version_name()) {
                        check @ super::download::VersionFloorCheck::BelowBuiltin { .. } => {
                            InnerResetOutcome::BelowFloor {
                                version: live.version_name().to_string(),
                                check,
                            }
                        }
                        super::download::VersionFloorCheck::Allowed { unparseable_debug } => {
                            let previous_state = self.capture_reset_state();
                            let previous_name = self.current_bundle_quiet().version_name().to_string();
                            let queue_generation = self
                                .plugin
                                .next_bundle_generation
                                .load(std::sync::atomic::Ordering::SeqCst);
                            let previous_target_status = live.status();
                            self.reset_epoch.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                            let active_tokens = self.set_current_bundle_path_locked(&storage_coord, &target_path);
                            self.set_bundle_status_quiet(id, BundleStatus::Pending);
                            self.preserve_fallback_for_watchdog_locked(&previous_state, id);
                            if clear_all_next || self.next_bundle_quiet().is_some_and(|queued| queued.id() == id) {
                                self.clear_next_bundle_locked();
                            }
                            InnerResetOutcome::Staged {
                                staged: StagedTransition {
                                    previous_state,
                                    previous_name,
                                    queue_generation,
                                    active_tokens,
                                    previous_target_status,
                                },
                                version: live.version_name().to_string(),
                                floor_debug: unparseable_debug,
                            }
                        }
                    }
                } else {
                    if !live.is_deleting() && !live.is_deleted() {
                        self.set_bundle_status_quiet(id, BundleStatus::Error);
                    }
                    InnerResetOutcome::Failed {
                        version: live.version_name().to_string(),
                    }
                }
            }
        };
        match outcome {
            InnerResetOutcome::Staged {
                staged,
                version,
                floor_debug,
            } => {
                if let Some(debug) = floor_debug {
                    self.host.debug(debug);
                }
                self.host.will_switch_bundle(&target_path);
                self.host.info(format!("Current bundle set to: {target_path}"));
                self.send_stats("set", Some(&version), Some(&staged.previous_name), None);
                ResetStageOutcome::Staged(staged)
            }
            InnerResetOutcome::Superseded => ResetStageOutcome::Superseded,
            InnerResetOutcome::BelowFloor { version, check } => {
                let _ = self.finish_version_floor_check(&version, check);
                ResetStageOutcome::Failed
            }
            InnerResetOutcome::Failed { version } => {
                self.send_stats("set_fail", Some(&version), None, None);
                ResetStageOutcome::Failed
            }
        }
    }

    pub fn finalize_reset_transition(&self, previous_bundle_name: &str, internal: bool) {
        self.cancel_all_in_process_downloads();
        self.host.cancel_all_downloads();
        self.cancel_scheduled_downloads(None);
        if !internal {
            let current = self.current_bundle().version_name().to_string();
            self.send_stats("reset", Some(&current), Some(previous_bundle_name), None);
        }
    }

    pub fn reset(&self, internal: bool) {
        let _ = self.reset_with_generation(internal);
    }

    fn reset_with_generation(&self, internal: bool) -> (u64, u64) {
        self.host.debug(format!("reset: {internal}"));
        let staged = self.prepare_reset_transition_atomic();
        self.finalize_reset_transition(&staged.previous_name, internal);
        staged.active_tokens
    }

    pub(crate) fn stored_native_build_version(&self) -> String {
        let keys = self.config().keys.clone();
        let current = self.kv_or(&keys.native_build_version, "");
        if current.is_empty() {
            self.kv_or(&keys.legacy_native_build_version, "")
        } else {
            current
        }
    }

    /// Resets to builtin when the current bundle is gone, foreign, or the native app changed.
    pub fn auto_reset(&self, current_native_build_version: &str, reset_when_native_version_changed: bool) {
        let current = self.current_bundle();
        if !current.is_builtin() && !self.bundle_exists(current.id()) {
            self.host
                .info("Folder at bundle path does not exist. Triggering reset.");
            self.reset(false);
            return;
        }
        let bundle_path = self.kv(&self.config().keys.server_path);
        let has_info = self.has_stored_bundle_info(current.id());
        let builtin_path = self.builtin_path();
        let foreign_path = bundle_path
            .as_deref()
            .filter(|path| *path != builtin_path && *path != "public");
        if crate::policy::should_reset_for_foreign_bundle(foreign_path, current.is_builtin(), has_info) {
            self.host
                .info("Current bundle id is not one of the bundle ids stored by this plugin. Triggering reset.");
            self.reset(false);
            return;
        }
        let previous = self.stored_native_build_version();
        if reset_when_native_version_changed
            && !previous.is_empty()
            && !current_native_build_version.is_empty()
            && previous != current_native_build_version
        {
            self.host.info(format!(
                "Stored native build version {previous} does not match current native build version {current_native_build_version}. Triggering reset."
            ));
            self.reset(false);
        }
    }

    /// Quiet portion of `set_success` safe to run under `plugin.confirmation`:
    /// updates status, fallback, and optional deleting tombstone without logs, stats, or spawns.
    pub(crate) fn set_success_quiet_plan(&self, id: &str, auto_delete_previous: bool) -> SetSuccessPlan {
        self.set_bundle_status_quiet(id, BundleStatus::Success);
        let fallback = self.fallback_bundle_quiet();
        let preview_fallback = self.preview_fallback_bundle_quiet();
        let fallback_is_preview = preview_fallback
            .as_ref()
            .is_some_and(|preview| preview.id() == fallback.id());
        let bundle = self.get_bundle_info_quiet(Some(id));
        let previous_id = fallback.id().to_string();
        let previous_version = fallback.version_name().to_string();
        let previous_is_next = self.next_bundle_quiet().is_some_and(|next| {
            next.id() == previous_id && !next.is_deleted() && !next.is_error() && !next.is_deleting()
        });
        let delete_previous = auto_delete_previous
            && !fallback.is_builtin()
            && previous_id != id
            && !fallback_is_preview
            && !previous_is_next;
        let mut persist_deleting_failed = false;
        if delete_previous
            && !self.save_bundle_info_quiet(&previous_id, Some(&fallback.with_status(BundleStatus::Deleting)))
        {
            persist_deleting_failed = true;
            self.enqueue_pending_delete(&previous_id);
        }
        self.set_fallback_bundle(Some(&bundle));
        SetSuccessPlan {
            version_name: bundle.version_name().to_string(),
            persist_deleting_failed,
            delete_previous: delete_previous.then_some((previous_id, previous_version)),
        }
    }

    /// Post-lock side effects of `set_success`.
    pub(crate) fn finish_set_success(self: &std::sync::Arc<Self>, plan: SetSuccessPlan) {
        self.host
            .info(format!("Version successfully loaded: {}", plan.version_name));
        if plan.persist_deleting_failed {
            self.host
                .error("Failed to persist DELETING for previous bundle; queueing durable retry");
        }
        if let Some((previous_id, previous_version)) = plan.delete_previous {
            let engine = self.clone();
            self.spawn("delete", move || {
                if !engine.cancel_bundle_download(&previous_id, &previous_version) {
                    engine
                        .host
                        .error("Failed to cancel previous bundle download before delete");
                    return;
                }
                if engine.delete_bundle(&previous_id, true, false) {
                    engine.host.info(format!("Deleted previous bundle: {previous_version}"));
                } else {
                    engine
                        .host
                        .debug(format!("Previous bundle delete incomplete, will retry: {previous_id}"));
                }
            });
        }
    }

    /// Marks `id` successful and makes it the fallback; optionally deletes the previous fallback.
    pub fn set_success(self: &std::sync::Arc<Self>, id: &str, auto_delete_previous: bool) {
        let plan = self.set_success_quiet_plan(id, auto_delete_previous);
        self.finish_set_success(plan);
    }

    pub fn set_error(&self, id: &str) {
        self.set_bundle_status(id, BundleStatus::Error);
    }

    // ---- cleanup -----------------------------------------------------------------------

    pub fn allowed_bundle_ids_for_cleanup(&self) -> BTreeSet<String> {
        let mut allowed: BTreeSet<String> = self
            .list(true)
            .into_iter()
            // DELETED tombstones must not protect leftover folders; DELETING stays
            // protected so drain_pending_deletes owns the removal.
            .filter(|info| !info.id().is_empty() && !info.is_deleted())
            .map(|info| info.id().to_string())
            .collect();
        allowed.insert(self.current_bundle_id());
        let fallback = self.fallback_bundle();
        if !fallback.is_deleting() {
            allowed.insert(fallback.id().to_string());
        }
        for bundle in [self.next_bundle(), self.preview_fallback_bundle()]
            .into_iter()
            .flatten()
        {
            if !bundle.is_deleting() {
                allowed.insert(bundle.id().to_string());
            }
        }
        allowed
    }

    /// Deletes bundle folders that no record protects.
    pub fn cleanup_download_directories(&self, allowed: &BTreeSet<String>, cancelled: &dyn Fn() -> bool) {
        let root = self.config().bundle_root.clone();
        let Ok(entries) = fs::read_dir(&root) else {
            return;
        };
        for entry in entries.filter_map(Result::ok) {
            if cancelled() {
                self.host.warn("cleanupDownloadDirectories was cancelled");
                return;
            }
            let path = entry.path();
            if !path.is_dir() {
                continue;
            }
            let id = entry.file_name().to_string_lossy().into_owned();
            if allowed.contains(&id) {
                continue;
            }
            match remove_path(&path) {
                Ok(()) if !path.exists() => {
                    self.save_bundle_info(&id, None);
                    self.host.info("Deleted orphan bundle directory");
                    self.host.debug(format!("Bundle ID: {id}"));
                }
                Ok(()) => self.host.error("Orphan bundle directory still present after delete"),
                Err(error) => {
                    self.host.error("Failed to delete orphan bundle directory");
                    self.host.debug(format!("Bundle ID: {id}, Error: {error}"));
                }
            }
        }
    }

    /// Deletes leftover `capgo_unzip_*` folders from interrupted installs.
    pub fn cleanup_orphaned_temp_folders(&self, cancelled: &dyn Fn() -> bool) {
        let root = self.config().storage_root.clone();
        let Ok(entries) = fs::read_dir(&root) else {
            return;
        };
        for entry in entries.filter_map(Result::ok) {
            if cancelled() {
                self.host.warn("cleanupOrphanedTempFolders was cancelled");
                return;
            }
            let name = entry.file_name().to_string_lossy().into_owned();
            if !entry.path().is_dir() || !name.starts_with(TEMP_UNZIP_PREFIX) {
                continue;
            }
            if super::scheduled::running_jobs() > 0 || self.has_active_in_process_downloads() {
                // An active scheduled or in-process download on this storage root may be extracting into it.
                self.host
                    .info("Download running, orphaned temp folders are swept next launch");
                return;
            }
            match remove_path(&entry.path()) {
                Ok(()) => self.host.info("Deleted orphaned temp unzip folder"),
                Err(error) => {
                    self.host.error("Failed to delete orphaned temp folder");
                    self.host.debug(format!("Folder: {name}, Error: {error}"));
                }
            }
        }
    }

    pub fn cleanup_delta_cache(&self) {
        let cache = self.config().cache_dir.clone();
        if cache.as_os_str().is_empty() || !cache.exists() {
            return;
        }
        match remove_path(&cache) {
            Ok(()) => self.host.info("Cleaned up delta cache folder"),
            Err(error) => {
                self.host.error("Failed to cleanup delta cache");
                self.host.debug(format!("Error: {error}"));
            }
        }
    }

    pub fn new_download_record(&self, version: &str) -> BundleInfo {
        let id = random_id();
        let info = BundleInfo::new(
            id.clone(),
            Some(version.to_string()),
            BundleStatus::Downloading,
            iso8601_now(),
            "",
        );
        self.save_bundle_info(&id, Some(&info));
        info
    }
}
