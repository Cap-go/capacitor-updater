//! The updater engine: everything that used to live in `CapgoUpdater.java`
//! / `CapgoUpdater.swift` and the update decisions of the Capacitor plugins.
//!
//! Hosts create one engine per process with their [`Host`] services and a
//! JSON configuration, then drive it with [`Engine::call`] (blocking; call it
//! off the UI thread). Long-running work reports progress through events.

mod apk;
pub mod archive;
pub mod backend;
pub mod config;
mod crash_guard;
pub mod download;
pub mod fsutil;
pub mod manifest;
mod ops;
pub mod plugin;
mod scheduled;
pub mod stats;
pub mod store;

use std::sync::{Arc, Mutex, RwLock, RwLockWriteGuard, Weak};
use std::time::Duration;

use serde_json::Value;

use crate::error::{CoreError, CoreResult};
use crate::host::{Host, HostLog};
use crate::net::Http;

pub use config::EngineConfig;

pub(crate) struct ConfigWrite<'a>(RwLockWriteGuard<'a, Arc<EngineConfig>>);

impl std::ops::Deref for ConfigWrite<'_> {
    type Target = EngineConfig;
    fn deref(&self) -> &EngineConfig {
        &self.0
    }
}

impl std::ops::DerefMut for ConfigWrite<'_> {
    fn deref_mut(&mut self) -> &mut EngineConfig {
        // Snapshots taken earlier keep the old values.
        Arc::make_mut(&mut self.0)
    }
}

pub struct Engine {
    pub(crate) host: Arc<dyn Host>,
    pub(crate) http: Http,
    /// Readers take a snapshot and never hold the lock: a read guard kept across a host
    /// callback, a network call or a second `config()` deadlocked as soon as a writer queued
    /// (std's RwLock blocks new readers behind a waiting writer), hanging main-thread calls.
    config: RwLock<Arc<EngineConfig>>,
    pub(crate) stats: stats::StatsState,
    /// Incremented whenever a reset transition begins so in-flight downloads abort instead of reviving.
    pub(crate) reset_epoch: std::sync::atomic::AtomicU64,
    /// Leaf lock serializing `server_path` writes and `active_bundle_generation` bumps.
    /// Strictly below `storage_coord.lock`, `next_bundle_lock`, `install_state`, and `plugin_state`.
    pub(crate) active_bundle_lock: Mutex<()>,
    /// Serializes default-channel config, KV, snapshot, and state-file commits across detached channel calls.
    /// Never held across HTTP requests, hooks that reenter the engine, or `trigger_after_channel_change`.
    pub(crate) default_channel_lock: Mutex<()>,
    /// Monotonically incremented whenever the active bundle path (`server_path`) changes.
    pub(crate) active_bundle_generation: std::sync::atomic::AtomicU64,
    /// Cached per-storage-root coordinator so it stays alive while this engine lives.
    storage_coord_cache: Mutex<Option<(std::path::PathBuf, Arc<StorageRootCoord>)>>,
    pub(crate) plugin: plugin::Plugin,
    /// Set when the host releases the engine: callers waiting for a scheduled download return.
    pub(crate) downloads_detached: std::sync::atomic::AtomicBool,
    /// Last `version_below_native` rejection message reported (latched per engine instance).
    pub(crate) last_version_floor_rejection: Mutex<Option<String>>,
    #[cfg(any(test, feature = "test-support"))]
    pub(crate) free_space_override: Mutex<Option<u64>>,
    weak: Weak<Engine>,
}

static NEXT_STORAGE_ACTIVATION_REV: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);

pub(crate) struct StorageRootCoord {
    pub(crate) lock: Mutex<()>,
    pub(crate) activation_rev: std::sync::atomic::AtomicU64,
}

impl StorageRootCoord {
    fn new() -> Self {
        Self {
            lock: Mutex::new(()),
            activation_rev: std::sync::atomic::AtomicU64::new(
                NEXT_STORAGE_ACTIVATION_REV.fetch_add(1, std::sync::atomic::Ordering::SeqCst),
            ),
        }
    }

    pub(crate) fn current_rev(&self) -> u64 {
        self.activation_rev.load(std::sync::atomic::Ordering::SeqCst)
    }

    pub(crate) fn bump_activation_rev(&self) -> u64 {
        let next = NEXT_STORAGE_ACTIVATION_REV.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        self.activation_rev.store(next, std::sync::atomic::Ordering::SeqCst);
        next
    }
}

type StorageCoordsMap = std::collections::HashMap<std::path::PathBuf, Weak<StorageRootCoord>>;

static STORAGE_COORDS: std::sync::OnceLock<Mutex<StorageCoordsMap>> = std::sync::OnceLock::new();

impl Engine {
    /// Scope key shared by engines operating on the same app storage directory.
    pub(crate) fn effective_storage_root(&self) -> std::path::PathBuf {
        let config = self.config();
        if !config.storage_root.as_os_str().is_empty() {
            config.storage_root.clone()
        } else {
            config.bundle_root.clone()
        }
    }

    /// Process-wide per-storage-root coordinator (lock + shared activation revision)
    /// serializing delete, reset, finish_install, fail_download, activation, and startup
    /// reconciliation across engines sharing the same storage root.
    pub(crate) fn storage_coord(&self) -> Arc<StorageRootCoord> {
        let root = self.effective_storage_root();
        {
            let cache = self
                .storage_coord_cache
                .lock()
                .unwrap_or_else(|poison| poison.into_inner());
            if let Some((cached_root, coord)) = cache.as_ref() {
                if *cached_root == root {
                    return coord.clone();
                }
            }
        }
        let table = STORAGE_COORDS.get_or_init(|| Mutex::new(std::collections::HashMap::new()));
        let coord = {
            let mut guard = table.lock().unwrap_or_else(|poison| poison.into_inner());
            if let Some(coord) = guard.get(&root).and_then(Weak::upgrade) {
                coord
            } else {
                guard.retain(|_, coord| coord.strong_count() > 0);
                let coord = Arc::new(StorageRootCoord::new());
                guard.insert(root.clone(), Arc::downgrade(&coord));
                coord
            }
        };
        let mut cache = self
            .storage_coord_cache
            .lock()
            .unwrap_or_else(|poison| poison.into_inner());
        *cache = Some((root, coord.clone()));
        coord
    }

    pub(crate) fn current_activation_tokens(&self) -> (u64, u64) {
        (
            self.active_bundle_generation.load(std::sync::atomic::Ordering::SeqCst),
            self.storage_coord().current_rev(),
        )
    }

    pub(crate) fn is_ios(&self) -> bool {
        self.config().platform.eq_ignore_ascii_case("ios")
    }

    pub(crate) fn free_space_override_for_tests(&self) -> Option<u64> {
        #[cfg(any(test, feature = "test-support"))]
        {
            *self
                .free_space_override
                .lock()
                .unwrap_or_else(|poison| poison.into_inner())
        }
        #[cfg(not(any(test, feature = "test-support")))]
        {
            None
        }
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn set_free_space_override_for_tests(&self, free_bytes: Option<u64>) {
        *self
            .free_space_override
            .lock()
            .unwrap_or_else(|poison| poison.into_inner()) = free_bytes;
    }

    pub(crate) fn available_space_for(&self, path: &std::path::Path) -> Option<u64> {
        self.free_space_override_for_tests()
            .or_else(|| fsutil::available_space(path))
    }

    pub fn new(host: Arc<dyn Host>, config: &Value) -> CoreResult<Arc<Self>> {
        let config = EngineConfig::from_json(config)?;
        let user_agent = crate::http::user_agent(
            &config.app_id,
            &config.plugin_version,
            &config.version_os,
            &config.platform,
        );
        let timeout = Duration::from_millis(config.timeout_ms);
        let allow_downgrade = config.allow_https_to_http_redirect;
        let https_only = config.https_only;
        let http3 = config.http3;
        let engine = Arc::new_cyclic(|weak| {
            let guarded_host: Arc<dyn Host> =
                Arc::new(crate::host::EngineHostGuard::new(host.clone(), weak.as_ptr() as usize));
            Self {
                http: Http::new(host, user_agent, timeout),
                host: guarded_host,
                config: RwLock::new(Arc::new(config)),
                stats: stats::StatsState::default(),
                reset_epoch: std::sync::atomic::AtomicU64::new(0),
                active_bundle_lock: Mutex::new(()),
                default_channel_lock: Mutex::new(()),
                active_bundle_generation: std::sync::atomic::AtomicU64::new(0),
                storage_coord_cache: Mutex::new(None),
                plugin: plugin::Plugin::default(),
                downloads_detached: Default::default(),
                last_version_floor_rejection: Mutex::new(None),
                #[cfg(any(test, feature = "test-support"))]
                free_space_override: Mutex::new(None),
                weak: weak.clone(),
            }
        });
        engine.http.set_allow_https_to_http_redirect(allow_downgrade);
        engine.http.set_https_only(https_only);
        engine.http.set_system_http(http3);
        Ok(engine)
    }

    /// A snapshot of the settings; later changes do not affect it.
    pub fn config(&self) -> Arc<EngineConfig> {
        self.config.read().unwrap_or_else(|poison| poison.into_inner()).clone()
    }

    /// Exclusive access for a change. Keep it to the change itself: no `config()`, host
    /// callback or network call while it is alive.
    pub(crate) fn config_mut(&self) -> ConfigWrite<'_> {
        ConfigWrite(self.config.write().unwrap_or_else(|poison| poison.into_inner()))
    }

    /// Starts a worker thread. `std::thread::spawn` panics when the OS cannot create one
    /// (out of threads or memory); this logs and returns false so callers can undo.
    pub(crate) fn spawn(&self, name: &str, work: impl FnOnce() + Send + 'static) -> bool {
        match std::thread::Builder::new().name(format!("capgo-{name}")).spawn(work) {
            Ok(_) => true,
            Err(error) => {
                self.host.error(format!("Could not start the {name} thread: {error}"));
                false
            }
        }
    }

    pub(crate) fn weak_self(&self) -> Weak<Engine> {
        self.weak.clone()
    }

    /// Applies runtime settings (endpoints, ids, public key, preview session, timeout).
    pub fn configure(&self, value: &Value) -> CoreResult<()> {
        let (user_agent, timeout, allow_downgrade, https_only, http3) = {
            let mut config = self.config_mut();
            // All or nothing: an invalid public key must not leave half the settings applied.
            let mut updated = config.clone();
            updated.apply(value)?;
            *config = updated;
            let allow_downgrade = config.allow_https_to_http_redirect;
            (
                crate::http::user_agent(
                    &config.app_id,
                    &config.plugin_version,
                    &config.version_os,
                    &config.platform,
                ),
                Duration::from_millis(config.timeout_ms),
                allow_downgrade,
                config.https_only,
                config.http3,
            )
        };
        self.http.set_user_agent(user_agent);
        self.http.set_timeout(timeout);
        self.http.set_allow_https_to_http_redirect(allow_downgrade);
        self.http.set_https_only(https_only);
        self.http.set_system_http(http3);
        Ok(())
    }

    /// Runs one engine operation (see `ops.rs`); unknown names fall back to the
    /// stateless core operations of [`crate::api`].
    pub fn call(&self, operation: &str, input: &Value) -> CoreResult<Value> {
        if crate::host::is_in_kv_callback(self as *const Self as usize) {
            return Err(CoreError::new(
                "reentrant_host_callback",
                "Engine calls are not allowed from inside kv callbacks",
            ));
        }
        let empty = Value::Object(Default::default());
        let input = if input.is_null() { &empty } else { input };
        if !input.is_object() {
            return Err(CoreError::invalid_input("input must be a JSON object"));
        }
        #[cfg(feature = "test-support")]
        if let Some(result) = operation
            .strip_prefix(crate::testing::PREFIX)
            .and_then(|name| crate::testing::engine_call(self, name, input))
        {
            return result;
        }
        match self.call_engine(operation, input) {
            Some(result) => result,
            None => crate::api::call(operation, input).map_err(|error| {
                if error.code == "unknown_operation" {
                    CoreError::new("unknown_operation", format!("Unknown engine operation: {operation}"))
                } else {
                    error
                }
            }),
        }
    }

    pub fn call_json(&self, operation: &str, input_json: &str) -> String {
        let result = if input_json.trim().is_empty() {
            self.call(operation, &Value::Null)
        } else {
            serde_json::from_str::<Value>(input_json)
                .map_err(|error| CoreError::invalid_input(format!("Invalid JSON input: {error}")))
                .and_then(|input| self.call(operation, &input))
        };
        crate::api::envelope(result)
    }
}

impl Drop for Engine {
    fn drop(&mut self) {
        self.shutdown_stats();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::host::MemoryHost;
    use serde_json::json;

    struct ReentrantKvHost {
        inner: MemoryHost,
        engine: Mutex<Option<Weak<Engine>>>,
        trigger_key: &'static str,
        reentry_error: Mutex<Option<String>>,
    }

    impl Host for ReentrantKvHost {
        fn log(&self, level: crate::host::LogLevel, message: &str) {
            self.inner.log(level, message);
        }

        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
            if key == self.trigger_key {
                if let Some(engine) = self.engine.lock().unwrap().as_ref().and_then(Weak::upgrade) {
                    if let Err(err) = engine.call("bundleSet", &json!({ "id": "builtin" })) {
                        *self.reentry_error.lock().unwrap() = Some(err.code.to_string());
                    }
                }
            }
            self.inner.kv_get(key, default)
        }

        fn kv_set(&self, key: &str, value: Option<&str>) {
            self.inner.kv_set(key, value);
        }

        fn kv_keys(&self) -> Vec<String> {
            self.inner.kv_keys()
        }

        fn emit(&self, event: &str, payload: &Value) {
            self.inner.emit(event, payload);
        }
    }

    #[test]
    fn reentrant_kv_get_during_bundle_reset_is_rejected_without_deadlock() {
        for key in ["pastVersion", "serverBasePath"] {
            let dir = tempfile::tempdir().unwrap();
            let host = Arc::new(ReentrantKvHost {
                inner: MemoryHost::default(),
                engine: Mutex::new(None),
                trigger_key: key,
                reentry_error: Mutex::new(None),
            });
            let engine = Engine::new(
                host.clone(),
                &json!({
                    "bundleRoot": dir.path().join("versions").to_string_lossy(),
                    "storageRoot": dir.path().to_string_lossy(),
                    "cacheDir": dir.path().join("cache").to_string_lossy(),
                    "httpsOnly": false,
                }),
            )
            .unwrap();
            *host.engine.lock().unwrap() = Some(engine.weak_self());
            let _ = engine.call("bundleReset", &json!({}));
            assert_eq!(
                host.reentry_error.lock().unwrap().as_deref(),
                Some("reentrant_host_callback"),
                "expected reentrancy guard for {key}"
            );
        }
    }
}
