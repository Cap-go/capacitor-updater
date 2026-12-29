//! Statistics events: queued, batched (one POST per second at most),
//! persisted across launches (`capgo_pending_stats.json`, written by the same
//! 1 s timer, at background and at exit) and retried on transient failures.

use crate::sync::LockRecover;
use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::Duration;

use serde_json::{json, Map, Value};

use super::Engine;
use crate::host::HostLog;

pub const PENDING_STATS_FILE: &str = "capgo_pending_stats.json";
pub const MAX_PENDING_STATS: usize = 200;
const FLUSH_INTERVAL: Duration = Duration::from_secs(1);

#[derive(Clone)]
pub(crate) struct QueuedEvent {
    pub event: Value,
    /// Host callback id, emitted as `statsSent` once the event reached the server.
    pub callback_id: Option<String>,
}

/// Key/value writes (`None` removes the key).
pub(crate) type KvWrites = Vec<(String, Option<String>)>;

static NEXT_STATS_OWNER_ID: AtomicU64 = AtomicU64::new(1);

#[derive(Default)]
struct StatsDirState {
    owner_id: u64,
    owner: Weak<Engine>,
    restored_from_disk: bool,
    handover: Vec<Value>,
}

type StatsCoordinatorMap = HashMap<PathBuf, Arc<Mutex<StatsDirState>>>;

static STATS_COORDINATORS: OnceLock<Mutex<StatsCoordinatorMap>> = OnceLock::new();

fn stats_coordinators() -> &'static Mutex<StatsCoordinatorMap> {
    STATS_COORDINATORS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn append_capped_events(target: &mut Vec<Value>, events: impl IntoIterator<Item = Value>) {
    for event in events.into_iter().filter(Value::is_object) {
        target.push(event);
    }
    let overflow = target.len().saturating_sub(MAX_PENDING_STATS);
    if overflow > 0 {
        target.drain(..overflow);
    }
}

fn push_capped_queued_events(queue: &mut Vec<QueuedEvent>, events: impl IntoIterator<Item = Value>) -> bool {
    let mut added = false;
    for event in events.into_iter().filter(Value::is_object) {
        while queue.len() >= MAX_PENDING_STATS {
            queue.remove(0);
        }
        queue.push(QueuedEvent {
            event,
            callback_id: None,
        });
        added = true;
    }
    added
}

fn prune_stats_coordinator(dir: &Path, coord: &Arc<Mutex<StatsDirState>>) {
    let mut table = stats_coordinators().lock_or_recover();
    let should_remove = table.get(dir).is_some_and(|existing| {
        Arc::ptr_eq(existing, coord)
            && Arc::strong_count(existing) == 2
            && existing
                .try_lock()
                .is_ok_and(|state| state.owner_id == 0 && !state.restored_from_disk && state.handover.is_empty())
    });
    if should_remove {
        table.remove(dir);
    }
}

fn read_pending_stats_file(file: &Path) -> Result<Vec<Value>, &'static str> {
    let backup = backup_path(file);
    if !file.exists() && backup.exists() && fs::rename(&backup, file).is_err() {
        return Err("Failed to restore stats backup");
    }
    let Ok(bytes) = super::fsutil::read_file_limited(file, super::fsutil::MAX_METADATA_FILE_BYTES) else {
        return Ok(Vec::new());
    };
    let Ok(Value::Array(events)) = serde_json::from_slice::<Value>(&bytes) else {
        return Err("Failed to restore pending stats");
    };
    let _ = fs::remove_file(&backup);
    Ok(events.into_iter().filter(Value::is_object).collect())
}

pub(crate) struct StatsState {
    pub owner_id: u64,
    pub participated_in_ownership: AtomicBool,
    pub has_touched_disk_stats: AtomicBool,
    pub queue: Mutex<Vec<QueuedEvent>>,
    pub in_flight: Mutex<Vec<QueuedEvent>>,
    pub flush_in_flight: AtomicBool,
    pub stopped: AtomicBool,
    pub timer_started: AtomicBool,
    /// Events queued since the last write of the stats file.
    pub unsaved: AtomicBool,
    /// Engine-owned acknowledgements: persisted key/value writes applied once the
    /// event reached the server (snapshots that must retry until delivered).
    pub acks: Mutex<HashMap<String, KvWrites>>,
}

impl Default for StatsState {
    fn default() -> Self {
        Self {
            owner_id: NEXT_STATS_OWNER_ID.fetch_add(1, Ordering::Relaxed),
            participated_in_ownership: AtomicBool::new(false),
            has_touched_disk_stats: AtomicBool::new(false),
            queue: Mutex::new(Vec::new()),
            in_flight: Mutex::new(Vec::new()),
            flush_in_flight: AtomicBool::new(false),
            stopped: AtomicBool::new(false),
            timer_started: AtomicBool::new(false),
            unsaved: AtomicBool::new(false),
            acks: Mutex::new(HashMap::new()),
        }
    }
}

fn millis_now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_millis() as i64)
        .unwrap_or_default()
}

impl Engine {
    fn stats_dir_coordinator(&self) -> Option<(PathBuf, PathBuf, Arc<Mutex<StatsDirState>>)> {
        let dir = self.config().stats_dir.clone();
        if dir.as_os_str().is_empty() {
            return None;
        }
        let file = dir.join(PENDING_STATS_FILE);
        let coord = {
            let mut table = stats_coordinators().lock_or_recover();
            table.retain(|_, existing| {
                !(Arc::strong_count(existing) == 1
                    && existing.try_lock().is_ok_and(|state| {
                        state.owner_id == 0 && !state.restored_from_disk && state.handover.is_empty()
                    }))
            });
            table
                .entry(dir.clone())
                .or_insert_with(|| Arc::new(Mutex::new(StatsDirState::default())))
                .clone()
        };
        Some((dir, file, coord))
    }

    fn drain_handed_over_stats(&self) {
        if self.stats.stopped.load(Ordering::SeqCst) {
            return;
        }
        let Some((_dir, _file, coord)) = self.stats_dir_coordinator() else {
            return;
        };
        let drained = {
            let mut state = coord.lock_or_recover();
            if state.owner_id != self.stats.owner_id
                || self.stats.stopped.load(Ordering::SeqCst)
                || state.handover.is_empty()
            {
                false
            } else {
                let mut queue = self.stats.queue.lock_or_recover();
                if self.stats.stopped.load(Ordering::SeqCst) {
                    false
                } else {
                    push_capped_queued_events(&mut queue, state.handover.drain(..))
                }
            }
        };
        if drained {
            self.stats.unsaved.store(true, Ordering::SeqCst);
            self.ensure_stats_timer();
            self.persist_stats(false);
        }
    }

    /// Atomically claims ownership of this engine's `stats_dir`, restores any un-restored
    /// persisted events from disk once, and adopts any callback-free events already queued
    /// by a previous live owner or waiting in `handover`.
    pub(crate) fn claim_stats_ownership_and_restore(&self) {
        self.stats.participated_in_ownership.store(true, Ordering::SeqCst);
        let Some((_dir, file, coord)) = self.stats_dir_coordinator() else {
            return;
        };
        let (prev_owner, disk_error, restored_count, has_items, adopted_any) = {
            let mut state = coord.lock_or_recover();
            if self.stats.stopped.load(Ordering::SeqCst) {
                return;
            }
            let (disk_events, disk_error) = if state.restored_from_disk {
                (Vec::new(), None)
            } else {
                match read_pending_stats_file(&file) {
                    Ok(events) => {
                        state.restored_from_disk = true;
                        self.stats.has_touched_disk_stats.store(true, Ordering::SeqCst);
                        (events, None)
                    }
                    Err(message) => (Vec::new(), Some(message)),
                }
            };
            let mut prev_owner = None;
            let mut adopted = Vec::new();
            if state.owner_id != 0 && state.owner_id != self.stats.owner_id {
                if let Some(prev) = state.owner.upgrade() {
                    let mut prev_queue = prev.stats.queue.lock_or_recover();
                    let mut remaining = Vec::with_capacity(prev_queue.len());
                    for item in prev_queue.drain(..) {
                        if item.callback_id.is_none() {
                            adopted.push(item.event);
                        } else {
                            remaining.push(item);
                        }
                    }
                    *prev_queue = remaining;
                    drop(prev_queue);
                    prev_owner = Some(prev);
                }
            }
            append_capped_events(&mut adopted, state.handover.drain(..));
            state.owner_id = self.stats.owner_id;
            state.owner = self.weak_self();
            let (restored_count, has_items, adopted_any) = {
                let mut queue = self.stats.queue.lock_or_recover();
                let mut restored_count = 0usize;
                for event in disk_events {
                    if queue.len() >= MAX_PENDING_STATS {
                        break;
                    }
                    queue.push(QueuedEvent {
                        event,
                        callback_id: None,
                    });
                    restored_count += 1;
                }
                let adopted_any = push_capped_queued_events(&mut queue, adopted);
                if adopted_any {
                    self.stats.unsaved.store(true, Ordering::SeqCst);
                }
                (restored_count, !queue.is_empty(), adopted_any)
            };
            (prev_owner, disk_error, restored_count, has_items, adopted_any)
        };
        // Drop upgraded Arc<Engine> strictly outside `dir_lock` (Drop calls `shutdown_stats`).
        drop(prev_owner);
        if let Some(message) = disk_error {
            self.host.error(message);
        }
        if restored_count > 0 {
            self.host
                .info(format!("Restored {restored_count} pending stats events"));
        }
        if has_items {
            self.ensure_stats_timer();
        }
        if adopted_any {
            self.persist_stats(false);
        }
    }

    /// Headless worker entry point: skips disk restore if another live owner owns `stats_dir`,
    /// otherwise claims provisional ownership and restores persisted events once.
    pub(crate) fn restore_pending_stats_for_headless(&self) {
        self.stats.participated_in_ownership.store(true, Ordering::SeqCst);
        let Some((_dir, file, coord)) = self.stats_dir_coordinator() else {
            return;
        };
        let (live_owner, disk_error, restored_count, has_items, adopted_any) = {
            let mut state = coord.lock_or_recover();
            if self.stats.stopped.load(Ordering::SeqCst) {
                return;
            }
            if state.owner_id != 0 && state.owner_id != self.stats.owner_id {
                if let Some(live) = state.owner.upgrade() {
                    (Some(live), None, 0, false, false)
                } else {
                    state.owner_id = self.stats.owner_id;
                    state.owner = self.weak_self();
                    let (disk_events, disk_error) = if state.restored_from_disk {
                        (Vec::new(), None)
                    } else {
                        match read_pending_stats_file(&file) {
                            Ok(events) => {
                                state.restored_from_disk = true;
                                self.stats.has_touched_disk_stats.store(true, Ordering::SeqCst);
                                (events, None)
                            }
                            Err(message) => (Vec::new(), Some(message)),
                        }
                    };
                    let handed_over = std::mem::take(&mut state.handover);
                    let (restored_count, has_items, adopted_any) = {
                        let mut queue = self.stats.queue.lock_or_recover();
                        let mut restored_count = 0usize;
                        for event in disk_events {
                            if queue.len() >= MAX_PENDING_STATS {
                                break;
                            }
                            queue.push(QueuedEvent {
                                event,
                                callback_id: None,
                            });
                            restored_count += 1;
                        }
                        let adopted_any = push_capped_queued_events(&mut queue, handed_over);
                        if adopted_any {
                            self.stats.unsaved.store(true, Ordering::SeqCst);
                        }
                        (restored_count, !queue.is_empty(), adopted_any)
                    };
                    (None, disk_error, restored_count, has_items, adopted_any)
                }
            } else {
                state.owner_id = self.stats.owner_id;
                state.owner = self.weak_self();
                let (disk_events, disk_error) = if state.restored_from_disk {
                    (Vec::new(), None)
                } else {
                    match read_pending_stats_file(&file) {
                        Ok(events) => {
                            state.restored_from_disk = true;
                            self.stats.has_touched_disk_stats.store(true, Ordering::SeqCst);
                            (events, None)
                        }
                        Err(message) => (Vec::new(), Some(message)),
                    }
                };
                let handed_over = std::mem::take(&mut state.handover);
                let (restored_count, has_items, adopted_any) = {
                    let mut queue = self.stats.queue.lock_or_recover();
                    let mut restored_count = 0usize;
                    for event in disk_events {
                        if queue.len() >= MAX_PENDING_STATS {
                            break;
                        }
                        queue.push(QueuedEvent {
                            event,
                            callback_id: None,
                        });
                        restored_count += 1;
                    }
                    let adopted_any = push_capped_queued_events(&mut queue, handed_over);
                    if adopted_any {
                        self.stats.unsaved.store(true, Ordering::SeqCst);
                    }
                    (restored_count, !queue.is_empty(), adopted_any)
                };
                (None, disk_error, restored_count, has_items, adopted_any)
            }
        };
        drop(live_owner);
        if let Some(message) = disk_error {
            self.host.error(message);
        }
        if restored_count > 0 {
            self.host
                .info(format!("Restored {restored_count} pending stats events"));
        }
        if has_items {
            self.ensure_stats_timer();
        }
        if adopted_any {
            self.persist_stats(false);
        }
    }

    fn apply_restored_stats(&self, result: Option<Result<Vec<Value>, &'static str>>) {
        let Some(result) = result else {
            return;
        };
        let events = match result {
            Ok(events) => events,
            Err(message) => {
                self.host.error(message);
                return;
            }
        };
        let restored = {
            let mut queue = self.stats.queue.lock_or_recover();
            for event in events {
                if queue.len() >= MAX_PENDING_STATS {
                    break;
                }
                queue.push(QueuedEvent {
                    event,
                    callback_id: None,
                });
            }
            queue.len()
        };
        if restored > 0 {
            self.host.info(format!("Restored {restored} pending stats events"));
            self.ensure_stats_timer();
        }
    }

    /// Emits a statistics event from engine logic. The host may observe/route
    /// it (see [`crate::host::Host::send_stats`]); otherwise it is queued.
    pub fn send_stats(
        &self,
        action: &str,
        version_name: Option<&str>,
        old_version_name: Option<&str>,
        metadata: Option<&Map<String, Value>>,
    ) {
        if metadata.is_none() {
            let version = match version_name {
                Some(version) => version.to_string(),
                None => self.current_bundle().version_name().to_string(),
            };
            if self
                .host
                .send_stats(action, &version, old_version_name.unwrap_or_default())
            {
                return;
            }
            self.send_stats_with_callback(action, Some(&version), old_version_name, None, None);
            return;
        }
        self.send_stats_with_callback(action, version_name, old_version_name, metadata, None);
    }

    pub fn send_stats_with_callback(
        &self,
        action: &str,
        version_name: Option<&str>,
        old_version_name: Option<&str>,
        metadata: Option<&Map<String, Value>>,
        callback_id: Option<String>,
    ) {
        if self.stats.stopped.load(Ordering::SeqCst) {
            return;
        }
        if self.config().preview_session {
            self.host.debug("Skipping sendStats during preview session.");
            return;
        }
        if self.config().stats_url.is_empty() {
            return;
        }
        let version_name = match version_name {
            Some(version) => version.to_string(),
            None => self.current_bundle().version_name().to_string(),
        };
        let mut event = self.info_object(None);
        event.insert("version_name".into(), json!(version_name));
        event.insert("old_version_name".into(), json!(old_version_name.unwrap_or_default()));
        event.insert("action".into(), json!(action));
        event.insert("timestamp".into(), json!(millis_now()));
        if let Some(metadata) = metadata.filter(|metadata| !metadata.is_empty()) {
            event.insert("metadata".into(), Value::Object(metadata.clone()));
        }
        {
            let mut queue = self.stats.queue.lock_or_recover();
            if self.stats.stopped.load(Ordering::SeqCst) {
                return;
            }
            while queue.len() >= MAX_PENDING_STATS {
                queue.remove(0);
            }
            queue.push(QueuedEvent {
                event: Value::Object(event),
                callback_id,
            });
        }
        // Written by the next timer tick (at most one write a second), sent or not.
        self.stats.unsaved.store(true, Ordering::SeqCst);
        self.ensure_stats_timer();
    }

    pub fn pending_stats_count(&self) -> usize {
        self.stats.queue.lock_or_recover().len()
    }

    fn ensure_stats_timer(&self) {
        if self.stats.stopped.load(Ordering::SeqCst) || self.stats.timer_started.swap(true, Ordering::SeqCst) {
            return;
        }
        let weak: Weak<Engine> = self.weak_self();
        if std::thread::Builder::new()
            .name("capgo-stats".into())
            .spawn(move || loop {
                std::thread::sleep(FLUSH_INTERVAL);
                let Some(engine) = weak.upgrade() else {
                    return;
                };
                if engine.stats.stopped.load(Ordering::SeqCst) {
                    return;
                }
                engine.flush_stats();
            })
            .is_err()
        {
            self.stats.timer_started.store(false, Ordering::SeqCst);
        }
    }

    /// Sends queued events now (also called by the 1 s timer).
    pub fn flush_stats(&self) {
        if self.stats.stopped.load(Ordering::SeqCst) || self.stats.queue.lock_or_recover().is_empty() {
            return;
        }
        // While Retry-After is active, keep stats queued (on disk too) and skip the network call.
        if self.is_remote_blocked() {
            self.host.debug("Deferring stats flush until Retry-After expires.");
            if self.stats.unsaved.load(Ordering::SeqCst) {
                self.persist_stats(false);
            }
            return;
        }
        let stats_url = self.config().stats_url.clone();
        if stats_url.is_empty() {
            self.stats.queue.lock_or_recover().clear();
            self.stats.in_flight.lock_or_recover().clear();
            self.stats.has_touched_disk_stats.store(true, Ordering::SeqCst);
            self.persist_stats(false);
            return;
        }
        if self.stats.flush_in_flight.swap(true, Ordering::SeqCst) {
            return;
        }
        let events: Vec<QueuedEvent> = {
            let mut queue = self.stats.queue.lock_or_recover();
            let events = std::mem::take(&mut *queue);
            *self.stats.in_flight.lock_or_recover() = events.clone();
            events
        };
        if events.is_empty() {
            self.stats.flush_in_flight.store(false, Ordering::SeqCst);
            return;
        }
        self.persist_stats(false);
        let body = Value::Array(events.iter().map(|queued| queued.event.clone()).collect());
        let destination = safe_stats_destination(&stats_url);
        let started = std::time::Instant::now();
        let result = self.http.post_json(&stats_url, &body);
        let elapsed_ms = started.elapsed().as_millis() as u64;
        if self.stats.stopped.load(Ordering::SeqCst) {
            self.stats.flush_in_flight.store(false, Ordering::SeqCst);
            return;
        }
        match result {
            Err(error) => {
                self.requeue_stats(events);
                self.host.error(format_stats_failure(
                    "Failed to send stats batch",
                    &destination,
                    "unavailable",
                    elapsed_ms,
                ));
                self.host.debug(format!("Error: {error}"));
            }
            Ok(response) => {
                if self.handle_rate_limit(&response).blocked {
                    self.requeue_stats(events);
                } else if response.is_success() {
                    self.stats.in_flight.lock_or_recover().clear();
                    self.stats.has_touched_disk_stats.store(true, Ordering::SeqCst);
                    self.persist_stats(false);
                    self.host.info("Stats batch sent successfully");
                    self.host.debug(format!("Sent {} events", events.len()));
                    for callback_id in events.iter().filter_map(|queued| queued.callback_id.clone()) {
                        let ack = self.stats.acks.lock_or_recover().remove(&callback_id);
                        if let Some(writes) = ack {
                            for (key, value) in writes {
                                self.host.kv_set(&key, value.as_deref());
                            }
                            continue;
                        }
                        self.host.emit("statsSent", &json!({ "callbackId": callback_id }));
                    }
                } else if crate::http::is_retryable_http_status(response.status as i64) {
                    self.requeue_stats(events);
                    self.host.error(format_stats_failure(
                        "Error sending stats batch",
                        &destination,
                        &response.status.to_string(),
                        elapsed_ms,
                    ));
                    self.host
                        .debug(format!("Retrying later, response code: {}", response.status));
                } else {
                    self.stats.in_flight.lock_or_recover().clear();
                    self.stats.has_touched_disk_stats.store(true, Ordering::SeqCst);
                    self.persist_stats(false);
                    self.host.error(format_stats_failure(
                        "Dropping stats batch after permanent error",
                        &destination,
                        &response.status.to_string(),
                        elapsed_ms,
                    ));
                    self.host.debug(format!("Response code: {}", response.status));
                }
            }
        }
        self.stats.flush_in_flight.store(false, Ordering::SeqCst);
    }

    fn requeue_stats(&self, events: Vec<QueuedEvent>) {
        if self.stats.stopped.load(Ordering::SeqCst) || events.is_empty() {
            return;
        }
        let handed_over = self.stats_dir_coordinator().and_then(|(_dir, _file, coord)| {
            let mut state = coord.lock_or_recover();
            if state.owner_id != 0 && state.owner_id != self.stats.owner_id {
                append_capped_events(&mut state.handover, events.iter().map(|queued| queued.event.clone()));
                Some(state.owner.upgrade())
            } else {
                None
            }
        });
        if let Some(live_owner) = handed_over {
            self.stats.in_flight.lock_or_recover().clear();
            if let Some(live_owner) = live_owner {
                live_owner.drain_handed_over_stats();
                drop(live_owner);
            }
            return;
        }
        {
            let mut queue = self.stats.queue.lock_or_recover();
            self.stats.in_flight.lock_or_recover().clear();
            let mut combined = events;
            combined.append(&mut queue);
            let overflow = combined.len().saturating_sub(MAX_PENDING_STATS);
            combined.drain(..overflow);
            *queue = combined;
        }
        self.persist_stats(false);
        self.ensure_stats_timer();
    }

    /// Writes in-flight + queued events (newest 200) so a kill does not lose them.
    pub fn persist_stats(&self, force: bool) {
        let Some((_dir, file, coord)) = self.stats_dir_coordinator() else {
            return;
        };
        let (live_owner, write_error) = {
            let mut state = coord.lock_or_recover();
            if self.stats.stopped.load(Ordering::SeqCst) && !force {
                return;
            }
            if state.owner_id == self.stats.owner_id {
                (None, self.write_stats_snapshot_locked(&file, Some(&mut state.handover)))
            } else if state.owner_id != 0 {
                if let Some(live) = state.owner.upgrade() {
                    (Some(live), None)
                } else if self.stats.participated_in_ownership.load(Ordering::SeqCst) {
                    (None, None)
                } else {
                    (None, self.write_stats_snapshot_locked(&file, None))
                }
            } else if self.stats.participated_in_ownership.load(Ordering::SeqCst) {
                (None, None)
            } else {
                (None, self.write_stats_snapshot_locked(&file, None))
            }
        };
        drop(live_owner);
        if let Some(error) = write_error {
            // Not on disk yet: the next timer tick tries again.
            self.stats.unsaved.store(true, Ordering::SeqCst);
            self.host.error("Failed to persist stats queue");
            self.host.debug(format!("Error: {error}"));
        }
    }

    fn write_stats_snapshot_locked(&self, file: &Path, handover: Option<&mut Vec<Value>>) -> Option<std::io::Error> {
        let is_owner = handover.is_some();
        let events: Vec<Value> = {
            let mut queue = self.stats.queue.lock_or_recover();
            if let Some(handover) = handover {
                if !handover.is_empty() {
                    push_capped_queued_events(&mut queue, handover.drain(..));
                }
            }
            let in_flight = self.stats.in_flight.lock_or_recover();
            let combined: Vec<Value> = in_flight
                .iter()
                .chain(queue.iter())
                .map(|queued| queued.event.clone())
                .collect();
            let start = combined.len().saturating_sub(MAX_PENDING_STATS);
            combined[start..].to_vec()
        };
        if !is_owner && events.is_empty() && !self.stats.has_touched_disk_stats.load(Ordering::SeqCst) {
            return None;
        }
        self.stats.unsaved.store(false, Ordering::SeqCst);
        let bytes = Value::Array(events).to_string();
        match write_atomically(file, bytes.as_bytes()) {
            Ok(()) => {
                self.stats.has_touched_disk_stats.store(true, Ordering::SeqCst);
                None
            }
            Err(err) => Some(err),
        }
    }

    /// Restores events persisted by a previous launch.
    pub fn restore_pending_stats(&self) {
        let Some((_dir, file, coord)) = self.stats_dir_coordinator() else {
            return;
        };
        let (live_owner, result) = {
            let mut state = coord.lock_or_recover();
            if state.owner_id != 0 && state.owner_id != self.stats.owner_id {
                if let Some(live) = state.owner.upgrade() {
                    (Some(live), None)
                } else {
                    let parsed = read_pending_stats_file(&file);
                    if parsed.is_ok() {
                        self.stats.has_touched_disk_stats.store(true, Ordering::SeqCst);
                    }
                    (None, Some(parsed))
                }
            } else if state.owner_id == self.stats.owner_id && state.restored_from_disk {
                (None, None)
            } else {
                let parsed = read_pending_stats_file(&file);
                if parsed.is_ok() {
                    self.stats.has_touched_disk_stats.store(true, Ordering::SeqCst);
                    if state.owner_id == self.stats.owner_id {
                        state.restored_from_disk = true;
                    }
                }
                (None, Some(parsed))
            }
        };
        drop(live_owner);
        self.apply_restored_stats(result);
    }

    /// Stops the stats timer and persists (or hands over to the live owner) what is left.
    pub fn shutdown_stats(&self) {
        self.stats.stopped.store(true, Ordering::SeqCst);
        let Some((dir, file, coord)) = self.stats_dir_coordinator() else {
            let mut queue = self.stats.queue.lock_or_recover();
            let mut in_flight = self.stats.in_flight.lock_or_recover();
            in_flight.clear();
            queue.clear();
            return;
        };
        let (live_owner, write_error, should_prune) = {
            let mut state = coord.lock_or_recover();
            let unsent: Vec<Value> = {
                let mut queue = self.stats.queue.lock_or_recover();
                let mut in_flight = self.stats.in_flight.lock_or_recover();
                let mut combined: Vec<Value> = in_flight
                    .drain(..)
                    .chain(queue.drain(..))
                    .map(|queued| queued.event)
                    .collect();
                let overflow = combined.len().saturating_sub(MAX_PENDING_STATS);
                combined.drain(..overflow);
                combined
            };
            if state.owner_id == self.stats.owner_id {
                let mut combined = unsent;
                append_capped_events(&mut combined, state.handover.drain(..));
                self.stats.unsaved.store(false, Ordering::SeqCst);
                let bytes = Value::Array(combined).to_string();
                let err = match write_atomically(&file, bytes.as_bytes()) {
                    Ok(()) => {
                        self.stats.has_touched_disk_stats.store(true, Ordering::SeqCst);
                        None
                    }
                    Err(err) => Some(err),
                };
                state.owner_id = 0;
                state.owner = Weak::new();
                state.restored_from_disk = false;
                (None, err, state.handover.is_empty())
            } else if state.owner_id != 0 {
                append_capped_events(&mut state.handover, unsent);
                let live = state.owner.upgrade();
                (live, None, false)
            } else if self.stats.participated_in_ownership.load(Ordering::SeqCst) {
                let mut to_append = std::mem::take(&mut state.handover);
                append_capped_events(&mut to_append, unsent);
                let err = if to_append.is_empty() {
                    None
                } else {
                    let mut merged = read_pending_stats_file(&file).unwrap_or_default();
                    append_capped_events(&mut merged, to_append);
                    let bytes = Value::Array(merged).to_string();
                    match write_atomically(&file, bytes.as_bytes()) {
                        Ok(()) => {
                            self.stats.has_touched_disk_stats.store(true, Ordering::SeqCst);
                            None
                        }
                        Err(err) => Some(err),
                    }
                };
                (None, err, !state.restored_from_disk && state.handover.is_empty())
            } else {
                let mut combined = std::mem::take(&mut state.handover);
                append_capped_events(&mut combined, unsent);
                let err = if combined.is_empty() && !self.stats.has_touched_disk_stats.load(Ordering::SeqCst) {
                    None
                } else {
                    self.stats.unsaved.store(false, Ordering::SeqCst);
                    let bytes = Value::Array(combined).to_string();
                    match write_atomically(&file, bytes.as_bytes()) {
                        Ok(()) => {
                            self.stats.has_touched_disk_stats.store(true, Ordering::SeqCst);
                            None
                        }
                        Err(err) => Some(err),
                    }
                };
                (None, err, !state.restored_from_disk && state.handover.is_empty())
            }
        };
        if let Some(live_owner) = live_owner {
            live_owner.drain_handed_over_stats();
            drop(live_owner);
        }
        if let Some(error) = write_error {
            self.stats.unsaved.store(true, Ordering::SeqCst);
            self.host.error("Failed to persist stats queue");
            self.host.debug(format!("Error: {error}"));
        }
        if should_prune {
            prune_stats_coordinator(&dir, &coord);
        }
    }
}

fn backup_path(file: &std::path::Path) -> PathBuf {
    PathBuf::from(format!("{}.bak", file.display()))
}

/// Safe origin for stats failure logs (PR #990): scheme + host (+ non-default port), no credentials/path/query.
pub(crate) fn safe_stats_destination(raw_url: &str) -> String {
    let Ok(parsed) = url::Url::parse(raw_url) else {
        return "invalid_url".to_string();
    };
    let Some(host) = parsed.host_str() else {
        return "invalid_url".to_string();
    };
    let host_display = if host.contains(':') && !host.starts_with('[') {
        format!("[{host}]")
    } else {
        host.to_string()
    };
    match parsed.port() {
        Some(port) => format!("{}://{host_display}:{port}", parsed.scheme()),
        None => format!("{}://{host_display}", parsed.scheme()),
    }
}

pub(crate) fn format_stats_failure(prefix: &str, destination: &str, status: &str, elapsed_ms: u64) -> String {
    format!("{prefix} destination={destination} status={status} elapsedMs={elapsed_ms}")
}

fn write_atomically(file: &std::path::Path, bytes: &[u8]) -> std::io::Result<()> {
    if let Some(parent) = file.parent() {
        fs::create_dir_all(parent)?;
    }
    let temp = PathBuf::from(format!("{}.tmp", file.display()));
    fs::write(&temp, bytes)?;
    let result = fs::rename(&temp, file);
    if result.is_err() {
        let _ = fs::remove_file(&temp);
    } else {
        let _ = fs::remove_file(backup_path(file));
    }
    result
}

#[allow(dead_code)]
pub(crate) fn assert_send_sync() {
    fn check<T: Send + Sync>() {}
    check::<Arc<Engine>>();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stats_failure_diagnostics_redact_credentials_path_and_query() {
        assert_eq!(
            safe_stats_destination("https://user:pw@stats.capgo.app:8443/v1/stats?token=secret#frag"),
            "https://stats.capgo.app:8443"
        );
        assert_eq!(safe_stats_destination("https://[::1]:9443/x"), "https://[::1]:9443");
        assert_eq!(safe_stats_destination("not a url"), "invalid_url");
        assert_eq!(
            format_stats_failure("Stats failed", "https://stats.capgo.app", "503", 42),
            "Stats failed destination=https://stats.capgo.app status=503 elapsedMs=42"
        );
    }
}
