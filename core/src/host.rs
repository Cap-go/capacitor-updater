//! What the updater engine needs from the platform it runs on.
//!
//! Everything else (network, file system, crypto, update decisions) is in
//! Rust. A host only provides persistence that already exists on user devices
//! (SharedPreferences / UserDefaults, kept for backward compatibility),
//! logging, event delivery to the app, and, where the OS owns TLS trust
//! (Android network security config), certificate verification.

#[cfg(any(test, feature = "test-support"))]
use crate::sync::LockRecover;
use serde_json::Value;

use std::cell::RefCell;
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use crate::engine::plugin::hooks::{CLEARTEXT_PERMITTED, PROXY_FOR_URL, RELEASE_METHOD_LANE};

/// One HTTP exchange delegated to the platform network stack (`Host::http_request`).
pub struct HttpTransportRequest<'a> {
    pub method: &'a str,
    pub url: &'a str,
    pub headers: &'a [(String, String)],
    pub body: Option<&'a [u8]>,
    pub timeout: Duration,
    /// `None`: body goes to `Data`. Otherwise host appends to this file and reports `Written`.
    pub body_path: Option<&'a Path>,
}

/// Response events delivered synchronously on the thread calling `Host::http_request`.
pub enum HttpTransportEvent<'a> {
    Head {
        status: u16,
        headers: Vec<(String, String)>,
    },
    Data(&'a [u8]),
    Written(u64),
}

/// Final outcome of `Host::http_request`.
pub enum HttpTransportOutcome {
    Unavailable,
    Completed { protocol: Option<String> },
    Failed { kind: String, message: String },
}

/// Payload flag of [`Host::emit_retained`] events: keep the event for listeners
/// registered after it fired. Hosts strip it from the payload.
pub const RETAIN_EVENT_KEY: &str = "__retainUntilConsumed";

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub enum LogLevel {
    Debug = 0,
    Info = 1,
    Warn = 2,
    Error = 3,
}

/// An HTTP proxy (plain HTTP to the proxy; HTTPS goes through `CONNECT`). This is
/// also what iOS reports as `kCFProxyTypeHTTPS`: the system proxy for HTTPS URLs,
/// which URLSession reaches the same way (cleartext `CONNECT`, then end-to-end TLS).
/// `host` is a name or an IPv4/IPv6 literal (IPv6 without brackets).
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct HttpProxy {
    pub host: String,
    pub port: u16,
}

impl HttpProxy {
    /// Parses a `proxyForUrl` hook reply: `{"type":"http","host":...,"port":...}`;
    /// `{"type":"direct"}` or anything else means no proxy.
    pub fn from_reply(reply: &Value) -> Option<Self> {
        if !reply.get("type")?.as_str()?.eq_ignore_ascii_case("http") {
            return None;
        }
        let host = reply.get("host")?.as_str()?.trim();
        let host = host
            .strip_prefix('[')
            .and_then(|host| host.strip_suffix(']'))
            .unwrap_or(host);
        let port = reply.get("port")?.as_u64()?;
        // A ':' only belongs in an IPv6 literal; anything else that is not a host name is unusable.
        let valid_host = if host.contains(':') {
            host.parse::<std::net::Ipv6Addr>().is_ok()
        } else {
            !host.is_empty() && !host.contains(['@', '/', ' '])
        };
        if !valid_host || !(1..=u64::from(u16::MAX)).contains(&port) {
            return None;
        }
        Some(Self {
            host: host.to_string(),
            port: port as u16,
        })
    }
}

thread_local! {
    /// Host whose method lane the detached plugin method running on this thread still holds.
    static METHOD_LANE: RefCell<Option<Arc<dyn Host>>> = const { RefCell::new(None) };
    /// Engine instances currently executing a `kv_*` host callback on this thread.
    static ACTIVE_KV_ENGINES: RefCell<Vec<usize>> = const { RefCell::new(Vec::new()) };
}

struct KvCallbackGuard(usize);

impl KvCallbackGuard {
    fn enter(engine_id: usize) -> Self {
        ACTIVE_KV_ENGINES.with(|stack| stack.borrow_mut().push(engine_id));
        Self(engine_id)
    }
}

impl Drop for KvCallbackGuard {
    fn drop(&mut self) {
        ACTIVE_KV_ENGINES.with(|stack| {
            let mut stack = stack.borrow_mut();
            if let Some(pos) = stack.iter().rposition(|id| *id == self.0) {
                stack.remove(pos);
            }
        });
    }
}

pub(crate) fn is_in_kv_callback(engine_id: usize) -> bool {
    ACTIVE_KV_ENGINES.with(|stack| stack.borrow().contains(&engine_id))
}

/// Wraps an engine's [`Host`] so same-engine reentrant calls from `kv_*` callbacks can be rejected.
pub(crate) struct EngineHostGuard {
    inner: Arc<dyn Host>,
    engine_id: usize,
}

impl EngineHostGuard {
    pub(crate) fn new(inner: Arc<dyn Host>, engine_id: usize) -> Self {
        Self { inner, engine_id }
    }
}

impl Host for EngineHostGuard {
    fn log(&self, level: LogLevel, message: &str) {
        self.inner.log(level, message);
    }

    fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
        let _guard = KvCallbackGuard::enter(self.engine_id);
        self.inner.kv_get(key, default)
    }

    fn kv_contains(&self, key: &str) -> bool {
        let _guard = KvCallbackGuard::enter(self.engine_id);
        self.inner.kv_contains(key)
    }

    fn kv_set(&self, key: &str, value: Option<&str>) {
        let _guard = KvCallbackGuard::enter(self.engine_id);
        self.inner.kv_set(key, value);
    }

    fn kv_keys(&self) -> Vec<String> {
        let _guard = KvCallbackGuard::enter(self.engine_id);
        self.inner.kv_keys()
    }

    fn emit(&self, event: &str, payload: &Value) {
        self.inner.emit(event, payload);
    }

    fn emit_retained(&self, event: &str, payload: &Value) {
        self.inner.emit_retained(event, payload);
    }

    fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
        self.inner.hook(name, payload)
    }

    fn cleartext_permitted(&self, host: &str) -> Option<bool> {
        self.inner.cleartext_permitted(host)
    }

    fn proxy_for_url(&self, url: &str) -> Option<HttpProxy> {
        self.inner.proxy_for_url(url)
    }

    fn will_switch_bundle(&self, path: &str) {
        self.inner.will_switch_bundle(path);
    }

    fn cancel_version_download(&self, version: &str) -> bool {
        self.inner.cancel_version_download(version)
    }

    fn before_download(&self) -> Result<(), String> {
        self.inner.before_download()
    }

    fn cancel_all_downloads(&self) {
        self.inner.cancel_all_downloads();
    }

    fn send_stats(&self, action: &str, version_name: &str, old_version_name: &str) -> bool {
        self.inner.send_stats(action, version_name, old_version_name)
    }

    fn verify_server_certificate(&self, chain: &[&[u8]], server_name: &str) -> Option<Result<(), String>> {
        self.inner.verify_server_certificate(chain, server_name)
    }

    fn http_request(
        &self,
        request: &HttpTransportRequest<'_>,
        sink: &mut dyn FnMut(HttpTransportEvent<'_>) -> bool,
    ) -> HttpTransportOutcome {
        self.inner.http_request(request, sink)
    }
}

/// Held while a detached plugin method runs: its host keeps the method lane until the
/// method blocks ([`release_method_lane`]) or returns, so the calls after it wait for
/// what it changes first (`set` stages and reloads before `reset` runs).
pub(crate) struct MethodLaneHold;

impl MethodLaneHold {
    pub(crate) fn new(host: Arc<dyn Host>) -> Self {
        METHOD_LANE.with(|lane| *lane.borrow_mut() = Some(host));
        Self
    }
}

impl Drop for MethodLaneHold {
    fn drop(&mut self) {
        METHOD_LANE.with(|lane| lane.borrow_mut().take());
    }
}

/// Called before the running method waits (network, `notifyAppReady`, launch cleanup,
/// a scheduled download): its host runs the next calls meanwhile. Once per method.
pub(crate) fn release_method_lane() {
    if let Some(host) = METHOD_LANE.with(|lane| lane.borrow_mut().take()) {
        host.hook(RELEASE_METHOD_LANE, &Value::Object(Default::default()));
    }
}

/// Platform services used by the engine. Implementations must be thread-safe:
/// the engine calls them from download and stats worker threads.
pub trait Host: Send + Sync + 'static {
    fn log(&self, level: LogLevel, message: &str);

    /// Reads a persisted string value, `default` when absent (the default is
    /// passed through so hosts can keep their historical storage calls).
    fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String>;

    /// True when `key` is persisted.
    fn kv_contains(&self, key: &str) -> bool {
        self.kv_get(key, None).is_some()
    }

    /// Persists (`Some`) or removes (`None`) a string value, durably.
    fn kv_set(&self, key: &str, value: Option<&str>);

    /// Every persisted key (used to enumerate `<id>_info` bundle records).
    fn kv_keys(&self) -> Vec<String>;

    /// Delivers an event (`download`, `updateAvailable`, ...) to the app.
    fn emit(&self, event: &str, payload: &Value);

    /// Delivers an event the app must still receive when its listener is registered
    /// later (Capacitor `retainUntilConsumed`). Bridged hosts get it through [`emit`]
    /// with [`RETAIN_EVENT_KEY`] set in the payload and remove that key before delivery.
    ///
    /// [`emit`]: Host::emit
    fn emit_retained(&self, event: &str, payload: &Value) {
        let mut payload = payload.clone();
        if let Value::Object(object) = &mut payload {
            object.insert(RETAIN_EVENT_KEY.into(), Value::Bool(true));
        }
        self.emit(event, &payload);
    }

    /// Platform hook by name (see [`crate::engine::plugin::hooks`]): WebView,
    /// splash screen, loaders, alerts. `None` means "not handled".
    fn hook(&self, _name: &str, _payload: &Value) -> Option<Value> {
        None
    }

    /// Whether plain HTTP to `host` is allowed by the app (Android network
    /// security config, iOS App Transport Security). `None` (no answer) is
    /// treated as "not allowed".
    fn cleartext_permitted(&self, host: &str) -> Option<bool> {
        self.hook(CLEARTEXT_PERMITTED, &serde_json::json!({ "host": host }))
            .and_then(|reply| reply.get("permitted").and_then(Value::as_bool))
    }

    /// System HTTP proxy for `url` (Android `ProxySelector`, iOS system proxy
    /// settings), asked before every request; `None` connects directly.
    fn proxy_for_url(&self, url: &str) -> Option<HttpProxy> {
        HttpProxy::from_reply(&self.hook(PROXY_FOR_URL, &serde_json::json!({ "url": url }))?)
    }

    /// Called right before the current bundle path changes (Android reschedules
    /// Background Runner work here).
    fn will_switch_bundle(&self, _path: &str) {}

    /// Cancels a platform-scheduled download of `version` (Android WorkManager)
    /// and waits for it; `false` when it could not be cancelled.
    fn cancel_version_download(&self, _version: &str) -> bool {
        true
    }

    /// Gate run before any download touches disk (e.g. wait for launch cleanup).
    fn before_download(&self) -> Result<(), String> {
        Ok(())
    }

    /// Cancels every platform-scheduled download.
    fn cancel_all_downloads(&self) {}

    /// Lets the host observe (and route) statistics the engine emits itself.
    /// Returns `true` when the host queued the event (by calling the `statsSend`
    /// operation); `false` makes the engine queue it directly.
    fn send_stats(&self, _action: &str, _version_name: &str, _old_version_name: &str) -> bool {
        false
    }

    /// Verifies a TLS server chain (DER, leaf first) with the platform trust
    /// store (`server_name` lets platform policies such as pins apply; the
    /// engine checks the name itself too). `None` (no verifier) refuses every
    /// HTTPS connection: there is no built-in fallback.
    fn verify_server_certificate(&self, _chain: &[&[u8]], _server_name: &str) -> Option<Result<(), String>> {
        None
    }

    /// Sends one request through the platform's network stack (URLSession, Android `HttpEngine`).
    /// `sink` runs on the calling thread and returns `false` to cancel. Default: unavailable.
    fn http_request(
        &self,
        _request: &HttpTransportRequest<'_>,
        _sink: &mut dyn FnMut(HttpTransportEvent<'_>) -> bool,
    ) -> HttpTransportOutcome {
        HttpTransportOutcome::Unavailable
    }
}

/// Scripted host transport for tests ([`MemoryHost::http_transport`]).
#[cfg(any(test, feature = "test-support"))]
pub type TestTransport = std::sync::Arc<
    dyn Fn(&HttpTransportRequest<'_>, &mut dyn FnMut(HttpTransportEvent<'_>) -> bool) -> HttpTransportOutcome
        + Send
        + Sync,
>;

/// Convenience logging helpers.
pub trait HostLog {
    fn debug(&self, message: impl AsRef<str>);
    fn info(&self, message: impl AsRef<str>);
    fn warn(&self, message: impl AsRef<str>);
    fn error(&self, message: impl AsRef<str>);
}

impl<T: Host + ?Sized> HostLog for T {
    fn debug(&self, message: impl AsRef<str>) {
        self.log(LogLevel::Debug, message.as_ref());
    }
    fn info(&self, message: impl AsRef<str>) {
        self.log(LogLevel::Info, message.as_ref());
    }
    fn warn(&self, message: impl AsRef<str>) {
        self.log(LogLevel::Warn, message.as_ref());
    }
    fn error(&self, message: impl AsRef<str>) {
        self.log(LogLevel::Error, message.as_ref());
    }
}

/// In-memory host for tests.
#[cfg(any(test, feature = "test-support"))]
#[derive(Default)]
pub struct MemoryHost {
    pub store: std::sync::Mutex<std::collections::BTreeMap<String, String>>,
    pub events: std::sync::Mutex<Vec<(String, Value)>>,
    /// Names of the events emitted with [`Host::emit_retained`], in order.
    pub retained_events: std::sync::Mutex<Vec<String>>,
    pub logs: std::sync::Mutex<Vec<(LogLevel, String)>>,
    /// Hooks the engine called, in order.
    pub hooks: std::sync::Mutex<Vec<(String, Value)>>,
    /// Scripted hook replies by name.
    pub hook_replies: std::sync::Mutex<std::collections::BTreeMap<String, Value>>,
    /// Scripted TLS verdict; unset uses the test machine's trust store.
    pub certificate_verdict: std::sync::Mutex<Option<Option<Result<(), String>>>>,
    /// `(chain, server name)` of every TLS verification request.
    pub certificate_requests: std::sync::Mutex<Vec<(Vec<Vec<u8>>, String)>>,
    /// Called with every log message, after it is recorded (lets tests act at a precise point).
    #[allow(clippy::type_complexity)]
    pub on_log: std::sync::Mutex<Option<std::sync::Arc<dyn Fn(&str) + Send + Sync>>>,
    /// Scripted host HTTP transport. Unset: none unless `CAPGO_TEST_HOST_TRANSPORT=1`.
    pub http_transport: std::sync::Mutex<Option<TestTransport>>,
}

#[cfg(any(test, feature = "test-support"))]
impl MemoryHost {
    pub fn events_named(&self, name: &str) -> Vec<Value> {
        self.events
            .lock()
            .unwrap()
            .iter()
            .filter(|(event, _)| event == name)
            .map(|(_, payload)| payload.clone())
            .collect()
    }

    /// How many `name` events were emitted with [`Host::emit_retained`].
    pub fn retained_count(&self, name: &str) -> usize {
        self.retained_events
            .lock()
            .unwrap()
            .iter()
            .filter(|event| *event == name)
            .count()
    }

    pub fn hooks_named(&self, name: &str) -> Vec<Value> {
        self.hooks
            .lock()
            .unwrap()
            .iter()
            .filter(|(hook, _)| hook == name)
            .map(|(_, payload)| payload.clone())
            .collect()
    }

    pub fn reply_to_hook(&self, name: &str, reply: Value) {
        self.hook_replies.lock_or_recover().insert(name.to_string(), reply);
    }
}

#[cfg(any(test, feature = "test-support"))]
impl Host for MemoryHost {
    fn log(&self, level: LogLevel, message: &str) {
        self.logs.lock_or_recover().push((level, message.to_string()));
        let on_log = self.on_log.lock_or_recover().clone();
        if let Some(on_log) = on_log {
            on_log(message);
        }
    }

    fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
        self.store
            .lock()
            .unwrap()
            .get(key)
            .cloned()
            .or_else(|| default.map(str::to_string))
    }

    fn kv_set(&self, key: &str, value: Option<&str>) {
        let mut store = self.store.lock_or_recover();
        match value {
            Some(value) => {
                store.insert(key.to_string(), value.to_string());
            }
            None => {
                store.remove(key);
            }
        }
    }

    fn kv_keys(&self) -> Vec<String> {
        self.store.lock_or_recover().keys().cloned().collect()
    }

    fn emit(&self, event: &str, payload: &Value) {
        self.events.lock_or_recover().push((event.to_string(), payload.clone()));
    }

    fn emit_retained(&self, event: &str, payload: &Value) {
        self.retained_events.lock_or_recover().push(event.to_string());
        self.emit(event, payload);
    }

    fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
        self.hooks.lock_or_recover().push((name.to_string(), payload.clone()));
        self.hook_replies.lock_or_recover().get(name).cloned()
    }

    fn cancel_all_downloads(&self) {
        self.hooks
            .lock_or_recover()
            .push(("cancelAllDownloads".to_string(), serde_json::json!({})));
    }

    fn verify_server_certificate(&self, chain: &[&[u8]], server_name: &str) -> Option<Result<(), String>> {
        self.certificate_requests.lock_or_recover().push((
            chain.iter().map(|cert| cert.to_vec()).collect(),
            server_name.to_string(),
        ));
        if let Some(verdict) = self.certificate_verdict.lock_or_recover().clone() {
            return verdict;
        }
        #[cfg(feature = "test-support")]
        return Some(crate::net::platform_verify_for_tests(chain, server_name));
        #[cfg(not(feature = "test-support"))]
        None
    }

    fn http_request(
        &self,
        request: &HttpTransportRequest<'_>,
        sink: &mut dyn FnMut(HttpTransportEvent<'_>) -> bool,
    ) -> HttpTransportOutcome {
        let transport = self.http_transport.lock_or_recover().clone();
        match transport {
            Some(transport) => transport(request, sink),
            #[cfg(feature = "test-support")]
            None if crate::test_transport::enabled_by_env() => crate::test_transport::send(self, request, sink),
            None => HttpTransportOutcome::Unavailable,
        }
    }

    /// Tests talk to local plain-HTTP servers: allowed unless a reply says otherwise.
    fn cleartext_permitted(&self, host: &str) -> Option<bool> {
        let reply = self.hook(CLEARTEXT_PERMITTED, &serde_json::json!({ "host": host }));
        Some(
            reply
                .and_then(|reply| reply.get("permitted").and_then(Value::as_bool))
                .unwrap_or(true),
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Default)]
    struct Bridged {
        events: std::sync::Mutex<Vec<(String, Value)>>,
    }

    impl Host for Bridged {
        fn log(&self, _level: LogLevel, _message: &str) {}
        fn kv_get(&self, _key: &str, default: Option<&str>) -> Option<String> {
            default.map(str::to_string)
        }
        fn kv_set(&self, _key: &str, _value: Option<&str>) {}
        fn kv_keys(&self) -> Vec<String> {
            Vec::new()
        }
        fn emit(&self, event: &str, payload: &Value) {
            self.events.lock_or_recover().push((event.to_string(), payload.clone()));
        }
    }

    #[test]
    fn retained_events_reach_bridged_hosts_with_the_retain_flag() {
        let host = Bridged::default();
        host.emit_retained("set", &serde_json::json!({ "bundle": { "id": "abc" } }));
        host.emit("download", &serde_json::json!({ "percent": 5 }));
        let events = host.events.lock_or_recover();
        assert_eq!(events[0].1[RETAIN_EVENT_KEY], true);
        assert_eq!(events[0].1["bundle"]["id"], "abc");
        assert!(events[1].1.get(RETAIN_EVENT_KEY).is_none());
    }
}
