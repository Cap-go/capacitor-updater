//! Plugin layer scenarios: the update cycle, direct updates, rollback, delays,
//! channels and previews, driven like the Capacitor hosts drive the engine.

mod support;

use std::io::Write;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use capgo_updater_core::host::Host;
use serde_json::{json, Value};
use support::{AbiEngine, FakeServer, TestEngine};

fn sha256(bytes: &[u8]) -> String {
    capgo_updater_core::crypto::checksum::sha256_hex(bytes)
}

fn zip_of(files: &[(&str, &[u8])]) -> Vec<u8> {
    let mut buffer = std::io::Cursor::new(Vec::new());
    {
        let mut writer = zip::ZipWriter::new(&mut buffer);
        for (name, content) in files {
            writer
                .start_file(*name, zip::write::SimpleFileOptions::default())
                .unwrap();
            writer.write_all(content).unwrap();
        }
        writer.finish().unwrap();
    }
    buffer.into_inner()
}

fn web_bundle(marker: &str) -> Vec<u8> {
    zip_of(&[("index.html", format!("<html>{marker}</html>").as_bytes())])
}

/// Update server: `/updates` answers `latest`, `/b.zip` serves `bundle`, `/stats` and `/channel_self` accept.
struct Backend {
    server: FakeServer,
    latest: Arc<Mutex<Value>>,
    bundle: Arc<Mutex<Vec<u8>>>,
    channel_reply: Arc<Mutex<(u16, Value)>>,
    /// While set, `/b.zip` requests wait.
    hold: Arc<std::sync::atomic::AtomicBool>,
}

impl Backend {
    fn start() -> Self {
        let latest = Arc::new(Mutex::new(
            json!({ "error": "no_new_version_available", "kind": "up_to_date" }),
        ));
        let bundle = Arc::new(Mutex::new(Vec::new()));
        let channel_reply = Arc::new(Mutex::new((200, json!({ "status": "ok" }))));
        let hold = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let (l, b, c, h) = (latest.clone(), bundle.clone(), channel_reply.clone(), hold.clone());
        let server = FakeServer::start(move |request| {
            let path = request.url.split('?').next().unwrap_or_default().to_string();
            match path.as_str() {
                "/updates" => FakeServer::json(200, l.lock().unwrap().clone()),
                "/b.zip" => {
                    while h.load(std::sync::atomic::Ordering::SeqCst) {
                        std::thread::sleep(Duration::from_millis(5));
                    }
                    let body = b.lock().unwrap().clone();
                    // Resumed transfers (`Range: bytes=N-`) get the rest of the bundle.
                    let start = request
                        .header("Range")
                        .and_then(|range| range.strip_prefix("bytes=")?.strip_suffix('-')?.parse::<usize>().ok())
                        .filter(|start| *start < body.len());
                    match start {
                        Some(start) => (
                            206,
                            vec![(
                                "Content-Range".into(),
                                format!("bytes {start}-{}/{}", body.len() - 1, body.len()),
                            )],
                            body[start..].to_vec(),
                        ),
                        None => (200, vec![], body),
                    }
                }
                "/channel_self" => {
                    let (status, body) = c.lock().unwrap().clone();
                    FakeServer::json(status, body)
                }
                _ => (200, vec![], b"{}".to_vec()),
            }
        });
        Self {
            server,
            latest,
            bundle,
            channel_reply,
            hold,
        }
    }

    fn hold_downloads(&self, hold: bool) {
        self.hold.store(hold, std::sync::atomic::Ordering::SeqCst);
    }

    fn offer(&self, version: &str, bundle: Vec<u8>) {
        *self.latest.lock().unwrap() = json!({
            "version": version,
            "url": format!("{}/b.zip", self.server.url),
            "checksum": sha256(&bundle),
        });
        *self.bundle.lock().unwrap() = bundle;
    }
}

struct Plugin {
    t: TestEngine,
    backend: Backend,
}

impl Plugin {
    fn load(config: Value) -> Self {
        Self::load_with(config, json!({}))
    }

    fn load_with(config: Value, native: Value) -> Self {
        let plugin = Self::launch(Self::engine(), Backend::start(), config, native);
        // The initial page is ready.
        plugin.resolve("notifyAppReady", json!({}));
        plugin
    }

    fn engine() -> TestEngine {
        TestEngine::new(json!({ "platform": "ios", "builtinServerPath": "" }))
    }

    /// `pluginLoad` on an engine whose storage a test prepared; the initial page has not
    /// called notifyAppReady yet.
    fn launch(t: TestEngine, backend: Backend, config: Value, native: Value) -> Self {
        t.host.reply_to_hook("applyBundle", json!({ "ok": true }));
        t.host.reply_to_hook("previewNotice", json!({ "shown": true }));
        let mut config = config;
        let object = config.as_object_mut().unwrap();
        object
            .entry("updateUrl")
            .or_insert(json!(format!("{}/updates", backend.server.url)));
        object
            .entry("statsUrl")
            .or_insert(json!(format!("{}/stats", backend.server.url)));
        object
            .entry("channelUrl")
            .or_insert(json!(format!("{}/channel_self", backend.server.url)));
        object.entry("appReadyTimeout").or_insert(json!(1000));
        object.entry("httpsOnly").or_insert(json!(false));
        let mut native_info = json!({
            "versionName": "1.0.0",
            "versionCode": "10",
            "noBackupDir": t.root().join("nobackup").to_string_lossy(),
            "pendingBundleMinAppReadyTimeoutMs": 0,
        });
        for (key, value) in native.as_object().unwrap() {
            native_info[key] = value.clone();
        }
        t.call("pluginLoad", json!({ "config": config, "native": native_info }));
        // The launch cleanup sweeps unknown bundle folders: let it finish before tests add some.
        t.engine.wait_for_cleanup_for_tests();
        Self { t, backend }
    }

    /// Makes `id` current and confirmed (as if its page called notifyAppReady).
    fn use_bundle(&self, id: &str, version: &str) {
        self.t.install_bundle(id, version, "success");
        self.t.call("bundleSet", json!({ "id": id }));
        let generation = self.last_generation();
        let args = if generation == 0 {
            json!({})
        } else {
            json!({ "loadGeneration": generation })
        };
        self.resolve("notifyAppReady", args);
    }

    fn last_generation(&self) -> i64 {
        self.t
            .host
            .hooks_named("applyBundle")
            .last()
            .map_or(0, |hook| hook["readyGeneration"].as_i64().unwrap())
    }

    fn method(&self, name: &str, args: Value) -> Value {
        self.t.call("pluginMethod", json!({ "name": name, "args": args }))
    }

    fn resolve(&self, name: &str, args: Value) -> Value {
        let result = self.method(name, args);
        assert!(result.get("resolve").is_some(), "{name} rejected: {result}");
        result["resolve"].clone()
    }

    fn reject(&self, name: &str, args: Value) -> Value {
        let result = self.method(name, args);
        assert!(result.get("reject").is_some(), "{name} resolved: {result}");
        result["reject"].clone()
    }

    fn events(&self, name: &str) -> Vec<Value> {
        self.t.host.events_named(name)
    }

    fn wait_for_event(&self, name: &str, count: usize) -> Vec<Value> {
        let deadline = Instant::now() + Duration::from_secs(8);
        loop {
            let events = self.events(name);
            if events.len() >= count {
                return events;
            }
            assert!(Instant::now() < deadline, "timed out waiting for {name}");
            std::thread::sleep(Duration::from_millis(10));
        }
    }

    fn foreground(&self) {
        self.t.call("appForeground", json!({}));
    }

    fn background(&self) {
        self.t.call("appBackground", json!({}));
    }

    fn current(&self) -> Value {
        self.resolve("current", json!({}))["bundle"].clone()
    }

    fn stats_actions(&self) -> Vec<String> {
        // Stats reach the fake server in batches: wait until the queue is drained.
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            self.t.engine.flush_stats();
            if self.t.engine.pending_stats_count() == 0 || Instant::now() > deadline {
                break;
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        std::thread::sleep(Duration::from_millis(50));
        self.backend
            .server
            .requests()
            .iter()
            .filter(|request| request.url.starts_with("/stats"))
            .flat_map(|request| {
                let body = request.json();
                let events = match body {
                    Value::Array(events) => events,
                    other => vec![other],
                };
                events
                    .into_iter()
                    .filter_map(|event| event["action"].as_str().map(str::to_string))
                    .collect::<Vec<_>>()
            })
            .collect()
    }
}

// ---- config and methods -------------------------------------------------------------------------

#[test]
fn load_reports_launch_and_resolves_basic_methods() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    assert_eq!(p.resolve("getBuiltinVersion", json!({}))["version"], "1.0.0");
    assert_eq!(p.resolve("current", json!({}))["native"], "1.0.0");
    assert_eq!(p.resolve("current", json!({}))["bundle"]["id"], "builtin");
    assert_eq!(p.resolve("isAutoUpdateEnabled", json!({}))["enabled"], false);
    assert_eq!(p.resolve("getNextBundle", json!({})), Value::Null);
    assert_eq!(p.resolve("getFailedUpdate", json!({})), Value::Null);
    assert!(p.stats_actions().contains(&"app_launch_start".to_string()));
    // First run snapshots native versions without an event.
    assert_eq!(p.t.kv("CapacitorUpdater.lastVersionCode").unwrap(), "10");
}

/// A launch over a confirmed OTA bundle; the previous launch ran native build `stored_build`,
/// this one runs "10".
fn launch_over_ota_bundle(stored_build: &str) -> Plugin {
    let t = Plugin::engine();
    t.install_bundle("otabundle1", "2.8.35", "success");
    t.call("bundleSet", json!({ "id": "otabundle1" }));
    t.host.kv_set("LatestNativeBuildVersion", Some(stored_build));
    Plugin::launch(t, Backend::start(), json!({ "autoUpdate": false }), json!({}))
}

/// app_launch_start is sent after the startup reset: after a native build update it names
/// the builtin bundle this launch loads, not the OTA bundle stored before the reset.
#[test]
fn app_launch_start_names_the_bundle_left_by_the_native_build_reset() {
    let p = launch_over_ota_bundle("9");
    assert_eq!(p.current()["id"], "builtin");
    let launches = stat_events(&p, "app_launch_start");
    assert_eq!(launches.len(), 1, "{launches:?}");
    // The builtin bundle reports the native version name.
    assert_eq!(launches[0]["version_name"], "1.0.0");
    assert_eq!(launches[0]["metadata"]["source"], "plugin_load");
    assert!(launches[0]["metadata"]["launch_started_at"].is_string());
}

#[test]
fn app_launch_start_names_the_ota_bundle_without_a_native_build_change() {
    let p = launch_over_ota_bundle("10");
    assert_eq!(p.current()["id"], "otabundle1");
    let launches = stat_events(&p, "app_launch_start");
    assert_eq!(launches.len(), 1, "{launches:?}");
    assert_eq!(launches[0]["version_name"], "2.8.35");
}

#[test]
fn url_and_app_id_setters_are_gated() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    assert!(p.reject("setUpdateUrl", json!({ "url": "https://x" }))["message"]
        .as_str()
        .unwrap()
        .contains("allowModifyUrl"));
    assert!(p.reject("setAppId", json!({ "appId": "x" }))["message"]
        .as_str()
        .unwrap()
        .contains("allowModifyAppId"));
    let p = Plugin::load(
        json!({ "autoUpdate": false, "allowModifyUrl": true, "persistModifyUrl": true, "allowModifyAppId": true }),
    );
    p.resolve("setStatsUrl", json!({ "url": "https://stats.example.com" }));
    assert_eq!(
        p.t.kv("CapacitorUpdater.statsUrl").unwrap(),
        "https://stats.example.com"
    );
    assert_eq!(
        p.reject("setChannelUrl", json!({}))["message"],
        "setChannelUrl called without url"
    );
    p.resolve("setAppId", json!({ "appId": "com.other" }));
    assert_eq!(p.resolve("getAppId", json!({}))["appId"], "com.other");
}

#[test]
fn url_setters_change_the_live_endpoints() {
    let p = Plugin::load(json!({ "autoUpdate": false, "allowModifyUrl": true }));
    let url = &p.backend.server.url;
    p.resolve("setUpdateUrl", json!({ "url": format!("{url}/updates2") }));
    p.resolve("setChannelUrl", json!({ "url": format!("{url}/channel2") }));
    p.resolve("setStatsUrl", json!({ "url": format!("{url}/stats2") }));
    p.method("getLatest", json!({}));
    p.method("getChannel", json!({}));
    p.t.call("statsSend", json!({ "action": "set" }));
    p.t.engine.flush_stats();
    wait_until("requests to the new urls", || {
        let paths: Vec<String> = p.backend.server.requests().iter().map(|r| r.url.clone()).collect();
        ["/updates2", "/channel2", "/stats2"]
            .iter()
            .all(|path| paths.iter().any(|url| url.starts_with(path)))
    });
}

/// The engine `download` operation waits for the launch cleanup like the plugin paths.
#[test]
fn download_operation_waits_for_the_launch_cleanup() {
    let backend = Backend::start();
    let bundle = web_bundle("v2");
    backend.offer("2.0.0", bundle.clone());
    let t = TestEngine::new(json!({ "platform": "ios", "builtinServerPath": "" }));
    t.host.reply_to_hook("applyBundle", json!({ "ok": true }));
    // A native update with resetWhenUpdate: the cleanup deletes every bundle, 75 ms apart.
    for index in 0..20 {
        t.install_bundle(&format!("bundle{index:04}"), &format!("1.0.{index}"), "success");
    }
    t.host
        .store
        .lock()
        .unwrap()
        .insert("LatestNativeBuildVersion".into(), "9".into());
    let config =
        json!({ "autoUpdate": false, "httpsOnly": false, "updateUrl": format!("{}/updates", backend.server.url) });
    let native = json!({ "versionName": "1.0.0", "versionCode": "10", "noBackupDir": t.root().join("nobackup").to_string_lossy() });
    t.call("pluginLoad", json!({ "config": config, "native": native }));
    t.call(
        "download",
        json!({ "url": format!("{}/b.zip", backend.server.url), "version": "2.0.0", "checksum": sha256(&bundle) }),
    );
    let logs: Vec<String> = t
        .host
        .logs
        .lock()
        .unwrap()
        .iter()
        .map(|(_, message)| message.clone())
        .collect();
    let cleaned = logs.iter().position(|message| message == "Cleanup complete");
    let proceeded = logs
        .iter()
        .position(|message| message == "Cleanup finished, proceeding with download");
    assert!(cleaned.is_some() && proceeded > cleaned, "{logs:?}");
}

#[test]
fn custom_id_persists_only_when_configured() {
    let p = Plugin::load(json!({ "autoUpdate": false, "persistCustomId": true }));
    p.resolve("setCustomId", json!({ "customId": "user-1" }));
    assert_eq!(p.t.kv("CapacitorUpdater.customId").unwrap(), "user-1");
    p.resolve("setCustomId", json!({ "customId": "" }));
    assert!(p.t.kv("CapacitorUpdater.customId").is_none());
}

#[test]
fn set_bundle_error_rules() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    assert!(p.reject("setBundleError", json!({ "id": "x" }))["message"]
        .as_str()
        .unwrap()
        .contains("allowManualBundleError"));
    let p = Plugin::load(json!({ "autoUpdate": false, "allowManualBundleError": true }));
    assert_eq!(
        p.reject("setBundleError", json!({ "id": "builtin" }))["message"],
        "Cannot set builtin bundle to error state"
    );
    assert_eq!(
        p.reject("setBundleError", json!({ "id": "nope000000" }))["message"],
        "Bundle nope000000 does not exist"
    );
    p.t.install_bundle("abcdefghij", "2.0.0", "success");
    assert_eq!(
        p.resolve("setBundleError", json!({ "id": "abcdefghij" }))["bundle"]["status"],
        "error"
    );
}

// ---- update cycle -------------------------------------------------------------------------------

#[test]
fn background_mode_downloads_then_installs_at_background() {
    let p = Plugin::load(json!({}));
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.foreground();
    let ready = p.wait_for_event("appReady", 1);
    assert_eq!(ready[0]["status"], "update downloaded, will install next background");
    let available = p.events("updateAvailable");
    assert_eq!(available[0]["bundle"]["version"], "2.0.0");
    // Only onlyDownload checks keep updateAvailable for late listeners.
    assert_eq!(p.t.host.retained_count("updateAvailable"), 0);
    assert_eq!(p.t.host.retained_count("appReady"), p.events("appReady").len());
    let next = p.resolve("getNextBundle", json!({}));
    assert_eq!(next["version"], "2.0.0");
    assert!(p.events("download").iter().any(|event| event["percent"] == 100));

    p.background();
    let set = p.wait_for_event("set", 1);
    assert_eq!(set[0]["bundle"]["version"], "2.0.0");
    assert_eq!(p.t.host.retained_count("set"), 1);
    assert_eq!(p.current()["version"], "2.0.0");
    assert_eq!(p.resolve("getNextBundle", json!({})), Value::Null);
    let applied = p.t.host.hooks_named("applyBundle");
    assert!(applied.last().unwrap()["path"]
        .as_str()
        .unwrap()
        .contains(next["id"].as_str().unwrap()));
}

#[test]
fn always_mode_installs_right_away() {
    let p = Plugin::load(json!({ "autoUpdate": "always" }));
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.foreground();
    assert_eq!(p.wait_for_event("set", 1)[0]["bundle"]["version"], "2.0.0");
    // The new page confirms itself; appReady is emitted after that.
    p.resolve("notifyAppReady", json!({ "loadGeneration": p.last_generation() }));
    let ready = p.wait_for_event("appReady", 1);
    assert_eq!(ready[0]["status"], "update installed");
    assert_eq!(p.current()["version"], "2.0.0");
    assert_eq!(p.current()["status"], "success");
}

#[test]
fn only_download_mode_never_schedules() {
    let p = Plugin::load(json!({ "autoUpdate": "onlyDownload" }));
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.foreground();
    let ready = p.wait_for_event("appReady", 1);
    assert_eq!(ready[0]["status"], "update downloaded, autoUpdate onlyDownload");
    assert_eq!(p.events("updateAvailable").len(), 1);
    assert_eq!(p.t.host.retained_count("updateAvailable"), 1);
    assert_eq!(p.resolve("getNextBundle", json!({})), Value::Null);
    assert!(p.events("noNeedUpdate").is_empty());
}

// ---- scheduled downloads (Android WorkManager) ---------------------------------------------------

impl Plugin {
    /// The host runs downloads as scheduled jobs (`scheduleDownload` answered).
    fn schedule_downloads(&self) {
        self.t
            .host
            .reply_to_hook("scheduleDownload", json!({ "scheduled": true }));
    }

    fn scheduled_job(&self, count: usize) -> String {
        let deadline = Instant::now() + Duration::from_secs(8);
        loop {
            let hooks = self.t.host.hooks_named("scheduleDownload");
            if hooks.len() >= count {
                return hooks[count - 1]["id"].as_str().unwrap().to_string();
            }
            assert!(Instant::now() < deadline, "no scheduleDownload hook");
            std::thread::sleep(Duration::from_millis(5));
        }
    }

    fn run_job(&self, id: &str) -> Value {
        self.t.call("runScheduledDownload", json!({ "id": id }))
    }

    /// A new process: same preferences and files, new engine and plugin load.
    fn relaunch(&self) -> Arc<AbiEngine> {
        let root = self.t.root();
        let engine = AbiEngine::new(
            self.t.host.clone(),
            &json!({
                "platform": "ios",
                "appId": "app.capgo.test",
                "pluginVersion": "8.0.0",
                "versionBuild": "1.0.0",
                "versionCode": "10",
                "versionOs": "14",
                "deviceId": "device-1",
                "builtinServerPath": "",
                "bundleRoot": root.join("versions").to_string_lossy(),
                "storageRoot": root.to_string_lossy(),
                "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
            }),
        )
        .unwrap();
        let url = &self.backend.server.url;
        engine
            .call(
                "pluginLoad",
                &json!({
                    "config": {
                        "updateUrl": format!("{url}/updates"),
                        "statsUrl": format!("{url}/stats"),
                        "channelUrl": format!("{url}/channel_self"),
                        "httpsOnly": false,
                        "appReadyTimeout": 1000,
                    },
                    "native": { "versionName": "1.0.0", "versionCode": "10", "noBackupDir": root.join("nobackup").to_string_lossy() },
                }),
            )
            .unwrap();
        engine.wait_for_cleanup_for_tests();
        engine
    }

    /// Points the stored job of `id` at another bundle URL (the server comes back elsewhere).
    fn retarget_job(&self, id: &str, url: &str) {
        let path = self.t.root().join("capgo_download_jobs").join(format!("{id}.json"));
        let mut job: Value = serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap();
        job["request"]["url"] = json!(url);
        std::fs::write(&path, job.to_string()).unwrap();
    }
}

#[test]
fn scheduled_cycle_download_finishes_the_cycle_like_an_in_process_one() {
    let p = Plugin::load(json!({}));
    p.schedule_downloads();
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.foreground();
    let id = p.scheduled_job(1);
    std::thread::sleep(Duration::from_millis(100));
    // The cycle waits for the job (offline: as long as it takes).
    assert!(p.events("appReady").is_empty());
    assert_eq!(p.resolve("triggerUpdateCheck", json!({}))["status"], "already_running");
    assert_eq!(p.run_job(&id)["result"], "success");
    let ready = p.wait_for_event("appReady", 1);
    assert_eq!(ready[0]["status"], "update downloaded, will install next background");
    assert_eq!(p.events("updateAvailable")[0]["bundle"]["version"], "2.0.0");
    assert_eq!(p.resolve("getNextBundle", json!({}))["id"], id.as_str());
}

#[test]
fn manual_download_resolves_when_its_job_succeeds() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.schedule_downloads();
    let bundle = web_bundle("manual");
    p.backend.offer("2.0.0", bundle.clone());
    let engine = p.t.engine.clone();
    let args =
        json!({ "url": format!("{}/b.zip", p.backend.server.url), "version": "2.0.0", "checksum": sha256(&bundle) });
    let call = std::thread::spawn(move || {
        engine
            .call("pluginMethod", &json!({ "name": "download", "args": args }))
            .unwrap()
    });
    let id = p.scheduled_job(1);
    std::thread::sleep(Duration::from_millis(100));
    assert!(!call.is_finished(), "download() stays pending until the job ends");
    assert_eq!(p.run_job(&id)["result"], "success");
    let result = call.join().unwrap();
    assert_eq!(result["resolve"]["version"], "2.0.0");
    assert_eq!(result["resolve"]["status"], "pending");
    assert_eq!(p.events("updateAvailable").len(), 1);
}

#[test]
fn retrying_scheduled_download_releases_a_direct_update_launch() {
    let p = Plugin::load(json!({ "autoUpdate": "always" }));
    p.schedule_downloads();
    p.backend.offer("2.0.0", web_bundle("v2"));
    let online = format!("{}/b.zip", p.backend.server.url);
    // Offline: nothing listens there.
    p.backend.latest.lock().unwrap()["url"] = json!("http://127.0.0.1:9/b.zip");
    p.foreground();
    let id = p.scheduled_job(1);
    assert_eq!(p.run_job(&id)["result"], "retry");
    let ready = p.wait_for_event("appReady", 1);
    assert_eq!(
        ready[0]["status"],
        "Direct update download is retrying, continuing launch on the current bundle"
    );
    // The network is back: the bundle waits for the next background instead of reloading now.
    p.retarget_job(&id, &online);
    assert_eq!(p.run_job(&id)["result"], "success");
    let deadline = Instant::now() + Duration::from_secs(8);
    while p.resolve("getNextBundle", json!({})).is_null() {
        assert!(Instant::now() < deadline, "bundle not queued");
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(p.resolve("getNextBundle", json!({}))["id"], id.as_str());
    std::thread::sleep(Duration::from_millis(100));
    assert!(p.events("set").is_empty());
    assert_eq!(p.events("appReady").len(), 1);
    assert_eq!(p.current()["id"], "builtin");
}

/// The scheduler stops a running attempt (network lost): like a failed attempt, the direct
/// update stops holding the launch while the job waits to run again.
#[test]
fn a_stopped_scheduled_download_releases_a_direct_update_launch() {
    use std::io::{Read, Write as _};
    let p = Plugin::load(json!({ "autoUpdate": "always" }));
    p.schedule_downloads();
    p.backend.offer("2.0.0", web_bundle("v2"));
    // A transfer that never ends: headers, then a byte every 20 ms.
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let slow = format!("http://{}/b.zip", listener.local_addr().unwrap());
    let (connected_tx, connected) = std::sync::mpsc::channel::<()>();
    std::thread::spawn(move || {
        for stream in listener.incoming() {
            let Ok(mut stream) = stream else { continue };
            let connected_tx = connected_tx.clone();
            std::thread::spawn(move || {
                let mut buffer = [0u8; 1024];
                let _ = stream.read(&mut buffer);
                let _ = connected_tx.send(());
                let _ = stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\n");
                while stream.write_all(b"x").and_then(|()| stream.flush()).is_ok() {
                    std::thread::sleep(Duration::from_millis(20));
                }
            });
        }
    });
    p.backend.latest.lock().unwrap()["url"] = json!(slow);
    p.foreground();
    let id = p.scheduled_job(1);
    let engine = p.t.engine.clone();
    let job = id.clone();
    let attempt = std::thread::spawn(move || engine.call("runScheduledDownload", &json!({ "id": job })).unwrap());
    // The attempt is transferring (its cancel token is registered) once the server sees it.
    connected
        .recv_timeout(Duration::from_secs(10))
        .expect("the attempt reached the server");
    assert!(p.events("appReady").is_empty(), "the launch waits for the download");
    p.t.call("stopScheduledDownload", json!({ "id": id }));
    assert_eq!(attempt.join().unwrap()["result"], "retry");
    let ready = p.wait_for_event("appReady", 1);
    assert_eq!(
        ready[0]["status"],
        "Direct update download is retrying, continuing launch on the current bundle"
    );
}

/// Plugin released while its download waits (process killed, activity destroyed): the job
/// still records the bundle, and the next update check installs it without downloading.
#[test]
fn a_job_finished_without_its_cycle_is_installed_by_the_next_check() {
    let p = Plugin::load(json!({}));
    p.schedule_downloads();
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.foreground();
    let id = p.scheduled_job(1);
    p.t.call("detachScheduledDownloads", json!({}));
    let deadline = Instant::now() + Duration::from_secs(8);
    while p
        .t
        .engine
        .call("pluginMethod", &json!({ "name": "triggerUpdateCheck", "args": {} }))
        .unwrap()["resolve"]["status"]
        == "already_running"
    {
        assert!(Instant::now() < deadline, "cycle still waiting");
        std::thread::sleep(Duration::from_millis(10));
    }
    assert!(p.events("downloadFailed").is_empty());
    assert_eq!(p.run_job(&id)["result"], "success");
    assert_eq!(p.t.call("bundleGet", json!({ "id": id }))["status"], "pending");
    let zip_requests = || {
        p.backend
            .server
            .requests()
            .iter()
            .filter(|request| request.url.starts_with("/b.zip"))
            .count()
    };
    let downloads = zip_requests();
    p.background();
    p.foreground();
    let deadline = Instant::now() + Duration::from_secs(8);
    while p.resolve("getNextBundle", json!({})).is_null() {
        assert!(Instant::now() < deadline, "bundle not queued");
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(p.resolve("getNextBundle", json!({}))["id"], id.as_str());
    assert_eq!(zip_requests(), downloads, "no second download");
}

/// The app was killed while its download job waited: the next launch's update check resumes
/// that job (same bundle id, partial file kept) instead of downloading again.
#[test]
fn the_next_launch_resumes_the_job_of_a_killed_process() {
    let p = Plugin::load(json!({}));
    p.schedule_downloads();
    let bundle = web_bundle("v2");
    p.backend.offer("2.0.0", bundle.clone());
    p.foreground();
    let id = p.scheduled_job(1);
    // A first attempt was dropped halfway: its partial file waits for the next one.
    let half = bundle.len() / 2;
    std::fs::write(p.t.root().join(format!("temp_{id}.tmp")), &bundle[..half]).unwrap();
    std::fs::write(p.t.root().join(format!("update_{id}.dat")), "2.0.0").unwrap();
    // Process death: the cycle that waited is gone, the job stays.
    p.t.call("detachScheduledDownloads", json!({}));
    let engine = p.relaunch();
    let ready_before = p.events("appReady").len();
    engine.call("appForeground", &json!({})).unwrap();
    // Same job handed to the scheduler again (it keeps the one it has).
    assert_eq!(p.scheduled_job(2), id);
    let reply = engine.call("runScheduledDownload", &json!({ "id": id })).unwrap();
    assert_eq!(reply["result"], "success", "{reply}");
    let deadline = Instant::now() + Duration::from_secs(8);
    while p.events("appReady").len() == ready_before {
        assert!(Instant::now() < deadline, "cycle did not finish");
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(
        p.events("appReady").last().unwrap()["status"],
        "update downloaded, will install next background"
    );
    let next = engine
        .call("pluginMethod", &json!({ "name": "getNextBundle", "args": {} }))
        .unwrap();
    assert_eq!(next["resolve"]["id"], id.as_str());
    let zip_requests: Vec<Option<String>> = p
        .backend
        .server
        .requests()
        .iter()
        .filter(|request| request.url.starts_with("/b.zip"))
        .map(|request| request.header("Range"))
        .collect();
    assert_eq!(
        zip_requests,
        [Some(format!("bytes={half}-"))],
        "the job resumed the partial file"
    );
}

/// The job of an earlier process finishes while the next launch's check finds no job to
/// adopt: the check uses the finished bundle instead of deleting it and downloading again.
#[test]
fn a_job_that_finishes_during_the_check_is_not_deleted() {
    let p = Plugin::load(json!({}));
    p.schedule_downloads();
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.foreground();
    let id = p.scheduled_job(1);
    p.t.call("detachScheduledDownloads", json!({}));
    let engine = p.relaunch();
    // The new process cannot hand the job over (no adoption) ...
    p.t.host
        .reply_to_hook("scheduleDownload", json!({ "scheduled": false }));
    // ... and the job completes while the check reads the bundles (the log after "New bundle").
    let job_engine = p.t.engine.clone();
    let job_id = id.clone();
    let job_result: Arc<Mutex<Option<Value>>> = Arc::default();
    let result = job_result.clone();
    let armed = Arc::new(std::sync::atomic::AtomicBool::new(false));
    *p.t.host.on_log.lock().unwrap() = Some(Arc::new(move |message: &str| {
        use std::sync::atomic::Ordering;
        if message.starts_with("New bundle: 2.0.0 found") {
            armed.store(true, Ordering::SeqCst);
        } else if armed.swap(false, Ordering::SeqCst) {
            *result.lock().unwrap() = Some(
                job_engine
                    .call("runScheduledDownload", &json!({ "id": job_id }))
                    .unwrap(),
            );
        }
    }));
    let ready_before = p.events("appReady").len();
    engine.call("appForeground", &json!({})).unwrap();
    let deadline = Instant::now() + Duration::from_secs(8);
    while p.events("appReady").len() == ready_before {
        assert!(Instant::now() < deadline, "cycle did not finish");
        std::thread::sleep(Duration::from_millis(10));
    }
    *p.t.host.on_log.lock().unwrap() = None;
    assert_eq!(job_result.lock().unwrap().as_ref().unwrap()["result"], "success");
    let next = engine
        .call("pluginMethod", &json!({ "name": "getNextBundle", "args": {} }))
        .unwrap();
    assert_eq!(next["resolve"]["id"], id.as_str(), "the job's bundle is kept");
    let zip_requests = p
        .backend
        .server
        .requests()
        .iter()
        .filter(|request| request.url.starts_with("/b.zip"))
        .count();
    assert_eq!(zip_requests, 1, "no second download");
}

#[test]
fn up_to_date_and_failed_checks_report_results() {
    let p = Plugin::load(json!({}));
    p.foreground();
    let ready = p.wait_for_event("appReady", 1);
    assert_eq!(p.events("updateCheckResult")[0]["kind"], "up_to_date");
    assert!(p.events("downloadFailed").is_empty());
    assert_eq!(p.events("noNeedUpdate").len(), 1);
    assert_eq!(ready[0]["status"], "server did not provide a message");

    let p = Plugin::load(json!({}));
    *p.backend.latest.lock().unwrap() = json!({ "error": "boom", "message": "server broke" });
    p.foreground();
    p.wait_for_event("appReady", 1);
    assert_eq!(p.events("updateCheckResult")[0]["kind"], "failed");
    assert_eq!(p.events("downloadFailed").len(), 1);
}

#[test]
fn breaking_flag_with_a_failed_check_emits_both_events() {
    let p = Plugin::load(json!({}));
    *p.backend.latest.lock().unwrap() = json!({ "error": "no_channel", "breaking": true, "version": "3.0.0" });
    p.foreground();
    p.wait_for_event("appReady", 1);
    assert_eq!(p.events("breakingAvailable")[0]["version"], "3.0.0");
    assert!(p.events("majorAvailable").is_empty());
    assert_eq!(p.events("downloadFailed").len(), 1);
}

#[test]
fn breaking_update_emits_both_events() {
    let p = Plugin::load(json!({}));
    *p.backend.latest.lock().unwrap() =
        json!({ "error": "disable_auto_update_to_major", "kind": "blocked", "version": "3.0.0" });
    p.foreground();
    p.wait_for_event("appReady", 1);
    assert_eq!(p.events("breakingAvailable")[0]["version"], "3.0.0");
    assert!(p.events("majorAvailable").is_empty());
    assert!(p.events("downloadFailed").is_empty());
}

#[test]
fn builtin_latest_queues_builtin_or_notifies() {
    let p = Plugin::load(json!({}));
    p.use_bundle("abcdefghij", "2.0.0");
    *p.backend.latest.lock().unwrap() = json!({ "version": "builtin" });
    p.foreground();
    let ready = p.wait_for_event("appReady", 1);
    assert_eq!(ready[0]["status"], "Next update will be to builtin version");
    assert_eq!(p.resolve("getNextBundle", json!({}))["id"], "builtin");
}

#[test]
fn checksum_mismatch_ends_cycle_with_failure() {
    let p = Plugin::load(json!({}));
    let bundle = web_bundle("v2");
    p.backend.offer("2.0.0", bundle);
    p.backend.latest.lock().unwrap()["checksum"] = json!(sha256(b"other"));
    p.foreground();
    let ready = p.wait_for_event("appReady", 1);
    assert_eq!(ready[0]["status"], "Error checksum");
    assert_eq!(p.events("downloadFailed")[0]["version"], "2.0.0");
    assert_eq!(p.resolve("getNextBundle", json!({})), Value::Null);
}

#[test]
fn trigger_update_check_statuses() {
    let p = Plugin::load(json!({}));
    let first = p.resolve("triggerUpdateCheck", json!({}));
    assert_eq!(first["status"], "queued");
    assert_eq!(first["queued"], true);

    let p = Plugin::load(json!({ "updateUrl": "not a url" }));
    let unavailable = p.resolve("triggerUpdateCheck", json!({}));
    assert_eq!(unavailable["status"], "unavailable");
    assert_eq!(unavailable["queued"], false);
}

#[test]
fn trigger_update_check_is_unavailable_when_auto_update_is_off() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.backend.offer("2.0.0", web_bundle("v2"));
    let status = p.resolve("triggerUpdateCheck", json!({}));
    assert_eq!(status["status"], "unavailable");
    assert_eq!(status["queued"], false);
    std::thread::sleep(Duration::from_millis(300));
    assert_eq!(update_requests(&p, "/updates"), 0);
}

#[test]
fn trigger_update_check_is_unavailable_during_a_preview_session() {
    let p = Plugin::load(json!({ "allowPreview": true }));
    p.resolve("startPreviewSession", json!({}));
    let status = p.resolve("triggerUpdateCheck", json!({}));
    assert_eq!(status["status"], "unavailable");
    assert_eq!(status["queued"], false);
}

fn update_requests(p: &Plugin, path: &str) -> usize {
    p.backend
        .server
        .requests()
        .iter()
        .filter(|request| request.url.starts_with(path))
        .count()
}

/// periodCheckDelay ticks: error responses are reported and never download, the current
/// version is not downloaded again, a new version is.
#[test]
fn periodic_check_reports_errors_and_downloads_only_new_versions() {
    let p = Plugin::load(json!({}));
    *p.backend.latest.lock().unwrap() = json!({ "error": "server_down", "message": "try later", "version": "9.9.9", "url": format!("{}/b.zip", p.backend.server.url) });
    p.t.call("test.pluginPeriodicTick", json!({}));
    let results = p.events("updateCheckResult");
    assert_eq!(results.len(), 1, "{results:?}");
    assert_eq!(results[0]["error"], "server_down");
    *p.backend.latest.lock().unwrap() =
        json!({ "error": "disabled_auto_update", "kind": "blocked", "message": "blocked" });
    p.t.call("test.pluginPeriodicTick", json!({}));
    assert_eq!(p.events("updateCheckResult")[1]["kind"], "blocked");
    std::thread::sleep(Duration::from_millis(200));
    assert_eq!(update_requests(&p, "/b.zip"), 0, "error responses never download");

    p.use_bundle("abcdefghij", "2.0.0");
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.t.call("test.pluginPeriodicTick", json!({}));
    std::thread::sleep(Duration::from_millis(200));
    assert_eq!(
        update_requests(&p, "/b.zip"),
        0,
        "the current version is not downloaded"
    );

    p.backend.offer("3.0.0", web_bundle("v3"));
    p.t.call("test.pluginPeriodicTick", json!({}));
    wait_until("new version downloaded", || {
        p.events("updateAvailable")
            .iter()
            .any(|event| event["bundle"]["version"] == "3.0.0")
    });
}

/// Shake-menu channel switch: an update without a checksum stops before any download.
#[test]
fn shake_menu_switch_channel_requires_a_checksum_before_downloading() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.backend.offer("2.0.0", web_bundle("two"));
    p.backend.latest.lock().unwrap()["checksum"] = json!("");
    let result = switch_channel(&p, "beta");
    assert_eq!(result["status"], "error");
    assert!(
        result["message"].as_str().unwrap().contains("Checksum required"),
        "{result}"
    );
    assert_eq!(update_requests(&p, "/b.zip"), 0);
    assert!(p.stats_actions().contains(&"checksum_required".to_string()));
    assert!(p.t.call("bundleNext", json!({})).is_null(), "nothing is queued");
}

#[test]
fn server_url_disables_auto_update() {
    let p = Plugin::load_with(json!({}), json!({ "serverUrlConfigured": true }));
    assert_eq!(p.resolve("isAutoUpdateAvailable", json!({}))["available"], false);
    p.foreground();
    assert_eq!(p.wait_for_event("appReady", 1)[0]["status"], "disabled");
    assert!(p.stats_actions().contains(&"blocked_by_server_url".to_string()));
}

// ---- delays -------------------------------------------------------------------------------------

#[test]
fn background_delay_blocks_one_install() {
    let p = Plugin::load(json!({}));
    let id = "abcdefghij";
    p.t.install_bundle(id, "2.0.0", "pending");
    p.resolve("next", json!({ "id": id }));
    p.resolve(
        "setMultiDelay",
        json!({ "delayConditions": [{ "kind": "background" }] }),
    );
    assert!(p
        .t
        .kv("DELAY_CONDITION_PREFERENCES_CAPGO")
        .unwrap()
        .contains("\"value\":\"0\""));
    p.background();
    std::thread::sleep(Duration::from_millis(200));
    assert!(p.events("set").is_empty(), "delayed");
    // Foreground clears the elapsed background condition, next background installs.
    std::thread::sleep(Duration::from_millis(5));
    p.t.call("test.pluginForeground", json!({}));
    assert!(p.t.kv("DELAY_CONDITION_PREFERENCES_CAPGO").is_none());
    p.background();
    assert_eq!(p.wait_for_event("set", 1)[0]["bundle"]["id"], id);
}

/// Unreadable stored delay conditions never block an install or break the launch.
#[test]
fn malformed_stored_delay_conditions_are_ignored() {
    for stored in ["{not json", r#"[{"kind":7},"junk",{"value":"1"},{"kind":"nope"}]"#] {
        let t = Plugin::engine();
        t.host.kv_set("DELAY_CONDITION_PREFERENCES_CAPGO", Some(stored));
        // The launch runs the kill-delay check over the stored conditions.
        let p = Plugin::launch(t, Backend::start(), json!({}), json!({}));
        p.resolve("notifyAppReady", json!({}));
        let id = "abcdefghij";
        p.t.install_bundle(id, "2.0.0", "pending");
        p.resolve("next", json!({ "id": id }));
        p.t.call("test.pluginForeground", json!({}));
        p.background();
        assert_eq!(p.wait_for_event("set", 1)[0]["bundle"]["id"], id, "{stored}");
    }
}

#[test]
fn kill_and_date_delays() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.resolve(
        "setMultiDelay",
        json!({ "delayConditions": [{ "kind": "kill" }, { "kind": "date", "value": "2000-01-01T00:00:00Z" }, { "kind": "date", "value": "2999-01-01T00:00:00Z" }, { "kind": "nativeVersion", "value": "0.9.0" }] }),
    );
    p.t.call("appTerminate", json!({}));
    let stored = p.t.kv("DELAY_CONDITION_PREFERENCES_CAPGO").unwrap();
    assert!(!stored.contains("kill"));
    assert!(!stored.contains("2000-01-01"));
    assert!(stored.contains("2999-01-01"));
    assert!(!stored.contains("nativeVersion"));
    p.resolve("cancelDelay", json!({}));
    assert!(p.t.kv("DELAY_CONDITION_PREFERENCES_CAPGO").is_none());
}

#[test]
fn native_version_delay_orders_prerelease_numbers_numerically() {
    let p = Plugin::load_with(
        json!({ "autoUpdate": false }),
        json!({ "versionName": "1.0.0-beta.10" }),
    );
    p.resolve(
        "setMultiDelay",
        json!({ "delayConditions": [{ "kind": "nativeVersion", "value": "1.0.0-beta.2" }, { "kind": "nativeVersion", "value": "1.0.0-beta.11" }] }),
    );
    p.t.call("test.pluginForeground", json!({}));
    let stored = p.t.kv("DELAY_CONDITION_PREFERENCES_CAPGO").unwrap();
    assert!(!stored.contains("beta.2\""), "beta.10 reached beta.2: {stored}");
    assert!(stored.contains("beta.11"), "beta.10 has not reached beta.11: {stored}");
}

#[test]
fn or_condition_mode_persists_handles_invalid_and_clears_on_cancel() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.resolve(
        "setMultiDelay",
        json!({
            "conditionMode": "or",
            "delayConditions": [
                { "kind": "background", "value": "invalid-number" },
                { "kind": "kill" },
                { "kind": "date", "value": "2999-01-01T00:00:00Z" }
            ]
        }),
    );
    assert_eq!(p.t.kv("DELAY_CONDITION_MODE_PREFERENCES_CAPGO").as_deref(), Some("or"));
    // An invalid background entry in OR mode must drop itself without canceling valid sibling delays.
    p.t.call("test.pluginForeground", json!({}));
    let remaining = p.t.kv("DELAY_CONDITION_PREFERENCES_CAPGO").unwrap();
    assert!(!remaining.contains("invalid-number"), "{remaining}");
    assert!(remaining.contains("kill"), "{remaining}");
    assert!(remaining.contains("2999-01-01"), "{remaining}");
    assert_eq!(p.t.kv("DELAY_CONDITION_MODE_PREFERENCES_CAPGO").as_deref(), Some("or"));

    // Persisted OR mode survives a relaunch and cancels all remaining conditions when kill fires.
    let relaunched = p.relaunch();
    relaunched.call("appTerminate", &json!({})).unwrap();
    assert!(p.t.kv("DELAY_CONDITION_PREFERENCES_CAPGO").is_none());
    assert!(p.t.kv("DELAY_CONDITION_MODE_PREFERENCES_CAPGO").is_none());

    // cancelDelay also clears DELAY_CONDITION_MODE; unknown modes default to "and".
    p.resolve(
        "setMultiDelay",
        json!({
            "conditionMode": "bogus",
            "delayConditions": [{ "kind": "kill" }]
        }),
    );
    assert_eq!(p.t.kv("DELAY_CONDITION_MODE_PREFERENCES_CAPGO").as_deref(), Some("and"));
    p.resolve("cancelDelay", json!({}));
    assert!(p.t.kv("DELAY_CONDITION_MODE_PREFERENCES_CAPGO").is_none());
}

#[test]
fn background_delay_preserved_when_background_timestamp_missing_or_zero() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.resolve(
        "setMultiDelay",
        json!({ "delayConditions": [{ "kind": "background", "value": "0" }] }),
    );
    // Missing timestamp on cold launch preserves background delay.
    p.t.host.kv_set("BACKGROUND_TIMESTAMP_KEY_CAPGO", None);
    p.t.call("test.pluginForeground", json!({}));
    assert!(p
        .t
        .kv("DELAY_CONDITION_PREFERENCES_CAPGO")
        .is_some_and(|raw| raw.contains("background")));

    // After app termination sets timestamp to 0, foreground must still preserve the delay.
    p.t.call("appTerminate", json!({}));
    p.t.call("test.pluginForeground", json!({}));
    assert!(p
        .t
        .kv("DELAY_CONDITION_PREFERENCES_CAPGO")
        .is_some_and(|raw| raw.contains("background")));
}

#[test]
fn set_and_reload_preserve_version_below_native_code() {
    let p = Plugin::load_with(json!({ "autoUpdate": false }), json!({ "versionName": "2.0.0" }));
    p.t.call("configure", json!({ "versionBuild": "2.0.0" }));
    p.t.install_bundle("older00001", "1.5.0", "pending");

    let set_res = p.method("set", json!({ "id": "older00001" }));
    assert_eq!(set_res["reject"]["code"], "VERSION_BELOW_NATIVE", "{set_res}");

    p.resolve("next", json!({ "id": "older00001" }));
    let reload_res = p.method("reload", json!({}));
    assert_eq!(reload_res["reject"]["code"], "VERSION_BELOW_NATIVE", "{reload_res}");
}

#[test]
fn direct_update_with_delay_condition_queues_and_installs_after_delay_clears() {
    let p = Plugin::load(json!({ "autoUpdate": "always" }));
    let bundle = web_bundle("delayed-direct");
    p.backend.offer("2.0.0", bundle);
    p.resolve("setMultiDelay", json!({ "delayConditions": [{ "kind": "kill" }] }));
    p.foreground();
    let ready = p.wait_for_event("appReady", 1);
    assert_eq!(ready[0]["status"], "Update delayed until delay conditions met");
    // Must report the live builtin bundle (not the uninstalled next bundle).
    assert_eq!(ready[0]["bundle"]["id"], "builtin", "{ready:?}");
    assert!(p.events("set").is_empty(), "must not install while delayed");
    assert_eq!(p.events("updateAvailable").len(), 1);
    assert_eq!(p.resolve("getNextBundle", json!({}))["version"], "2.0.0");

    // Killing clears the kill delay, then backgrounding installs the queued bundle.
    p.t.call("appTerminate", json!({}));
    assert!(p.t.kv("DELAY_CONDITION_PREFERENCES_CAPGO").is_none());
    p.background();
    assert_eq!(p.wait_for_event("set", 1)[0]["bundle"]["version"], "2.0.0");
}

#[test]
fn download_completing_while_backgrounded_installs_without_second_background() {
    let bundle = web_bundle("bg-complete");
    let checksum = sha256(&bundle);
    let (started_tx, started_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
    let started_tx = Arc::new(Mutex::new(Some(started_tx)));
    let release_rx = Arc::new(Mutex::new(Some(release_rx)));
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_clone = url_holder.clone();
    let checksum_clone = checksum.clone();
    let served = bundle.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": "2.0.0",
                "url": format!("{}/b.zip", url_holder_clone.lock().unwrap()),
                "checksum": checksum_clone,
            }),
        ),
        "/b.zip" => {
            if let Some(tx) = started_tx.lock().unwrap().take() {
                let _ = tx.send(());
            }
            if let Some(rx) = release_rx.lock().unwrap().take() {
                let _ = rx.recv_timeout(Duration::from_secs(10));
            }
            (200, vec![], served.clone())
        }
        "/stats" => FakeServer::json(200, json!({ "ok": true })),
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    let t = Plugin::engine();
    t.host.reply_to_hook("applyBundle", json!({ "ok": true }));
    t.host.reply_to_hook("previewNotice", json!({ "shown": true }));
    let config = json!({
        "updateUrl": format!("{}/updates", server.url),
        "statsUrl": format!("{}/stats", server.url),
        "channelUrl": format!("{}/channel_self", server.url),
        "autoUpdate": "atBackground",
        "httpsOnly": false,
        "appReadyTimeout": 1000,
    });
    t.call(
        "pluginLoad",
        json!({
            "config": config,
            "native": {
                "versionName": "1.0.0",
                "versionCode": "10",
                "noBackupDir": t.root().join("nobackup").to_string_lossy(),
                "pendingBundleMinAppReadyTimeoutMs": 0,
            },
        }),
    );
    t.engine.wait_for_cleanup_for_tests();
    t.call("pluginMethod", json!({ "name": "notifyAppReady", "args": {} }));
    t.call("appForeground", json!({}));
    started_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    // App moves to background while the bundle is still downloading.
    t.call("appBackground", json!({}));
    std::thread::sleep(Duration::from_millis(50));
    assert!(t.host.events_named("set").is_empty());

    // Releasing the download completes and installs immediately without a second background event.
    let _ = release_tx.send(());
    let deadline = Instant::now() + Duration::from_secs(5);
    while t.host.events_named("set").is_empty() {
        assert!(
            Instant::now() < deadline,
            "bundle was not installed after completing while backgrounded"
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(t.host.events_named("set")[0]["bundle"]["version"], "2.0.0");
    assert_eq!(t.call("bundleCurrent", json!({}))["bundle"]["version"], "2.0.0");
    // R2: applyBundle must run before the "Finish Download Tasks" background task ends.
    let deadline = Instant::now() + Duration::from_secs(5);
    while !t.host.hooks.lock().unwrap().iter().any(|(name, payload)| {
        name == "backgroundTask" && payload["name"] == "Finish Download Tasks" && payload["action"] == "end"
    }) {
        assert!(Instant::now() < deadline, "Finish Download Tasks end hook missing");
        std::thread::sleep(Duration::from_millis(10));
    }
    let hooks = t.host.hooks.lock().unwrap();
    let apply_idx = hooks
        .iter()
        .position(|(name, _)| name == "applyBundle")
        .expect("applyBundle hook missing");
    let end_task_idx = hooks
        .iter()
        .position(|(name, payload)| {
            name == "backgroundTask" && payload["name"] == "Finish Download Tasks" && payload["action"] == "end"
        })
        .expect("Finish Download Tasks end hook missing");
    assert!(
        apply_idx < end_task_idx,
        "applyBundle ({apply_idx}) must run before Finish Download Tasks ends ({end_task_idx})"
    );
}

#[test]
fn explicit_next_during_reload_is_preserved_on_success_and_failure() {
    use capgo_updater_core::host::{Host, LogLevel, MemoryHost};
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Weak;

    struct ReloadNextHost {
        inner: MemoryHost,
        engine: Mutex<Option<Weak<AbiEngine>>>,
        apply_ok: AtomicBool,
        fire_next: AtomicBool,
    }

    impl Host for ReloadNextHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "cleartextPermitted" {
                return Some(json!({ "permitted": true }));
            }
            if name == "applyBundle" {
                if self.fire_next.swap(false, Ordering::SeqCst) {
                    if let Some(engine) = self.engine.lock().unwrap().as_ref().and_then(Weak::upgrade) {
                        let _ = engine.call(
                            "pluginMethod",
                            &json!({ "name": "next", "args": { "id": "chosen0002" } }),
                        );
                    }
                }
                return Some(json!({ "ok": self.apply_ok.load(Ordering::SeqCst), "guard": false }));
            }
            self.inner.hook(name, payload)
        }
    }

    // 1. reload() success and failure preserve explicit next() called during reload.
    for ok in [true, false] {
        let dir = tempfile::tempdir().unwrap();
        let host = Arc::new(ReloadNextHost {
            inner: MemoryHost::default(),
            engine: Mutex::new(None),
            apply_ok: AtomicBool::new(ok),
            fire_next: AtomicBool::new(false),
        });
        let engine = AbiEngine::new(
            host.clone(),
            &json!({
                "platform": "ios",
                "appId": "app.capgo.test",
                "pluginVersion": "9.1.9",
                "versionBuild": "1.0.0",
                "versionCode": "10",
                "versionOs": "16",
                "deviceId": "device-r3",
                "builtinServerPath": "",
                "bundleRoot": dir.path().join("versions").to_string_lossy(),
                "storageRoot": dir.path().to_string_lossy(),
                "cacheDir": dir.path().join("cache/capgo_downloads").to_string_lossy(),
            }),
        )
        .unwrap();
        *host.engine.lock().unwrap() = Some(Arc::downgrade(&engine));
        engine
            .call(
                "pluginLoad",
                &json!({
                    "config": { "autoUpdate": false, "httpsOnly": false, "statsUrl": "" },
                    "native": {
                        "versionName": "1.0.0",
                        "versionCode": "10",
                        "noBackupDir": dir.path().join("nobackup").to_string_lossy(),
                    },
                }),
            )
            .unwrap();
        engine.wait_for_cleanup_for_tests();
        for (id, ver) in [("queued0001", "1.5.0"), ("chosen0002", "1.6.0")] {
            let bdir = dir.path().join("versions").join(id);
            std::fs::create_dir_all(&bdir).unwrap();
            std::fs::write(bdir.join("index.html"), b"<html>ok</html>").unwrap();
            engine
                .call(
                    "bundleSave",
                    &json!({
                        "id": id,
                        "bundle": {
                            "id": id,
                            "version": ver,
                            "downloaded": "2026-01-01T00:00:00.000Z",
                            "checksum": "",
                            "status": "pending",
                        }
                    }),
                )
                .unwrap();
        }
        engine
            .call(
                "pluginMethod",
                &json!({ "name": "next", "args": { "id": "queued0001" } }),
            )
            .unwrap();
        host.fire_next.store(true, Ordering::SeqCst);
        let res = engine
            .call("pluginMethod", &json!({ "name": "reload", "args": {} }))
            .unwrap();
        assert_eq!(res.get("resolve").is_some(), ok, "reload ok={ok}: {res}");
        assert_eq!(
            engine.call("bundleNext", &json!({})).unwrap()["id"],
            "chosen0002",
            "reload ok={ok}"
        );
    }

    // 2. Direct update (apply_downloaded_bundle) success and failure preserve explicit next() called during reload.
    for ok in [true, false] {
        let bundle = web_bundle("direct-r3");
        let checksum = sha256(&bundle);
        let url_holder = Arc::new(Mutex::new(String::new()));
        let url_holder_clone = url_holder.clone();
        let checksum_clone = checksum.clone();
        let served = bundle.clone();
        let server = FakeServer::start(move |req| match req.url.as_str() {
            "/updates" => FakeServer::json(
                200,
                json!({
                    "version": "2.0.0",
                    "url": format!("{}/b.zip", url_holder_clone.lock().unwrap()),
                    "checksum": checksum_clone,
                }),
            ),
            "/b.zip" => (200, vec![], served.clone()),
            _ => (404, vec![], vec![]),
        });
        *url_holder.lock().unwrap() = server.url.clone();

        let dir = tempfile::tempdir().unwrap();
        let host = Arc::new(ReloadNextHost {
            inner: MemoryHost::default(),
            engine: Mutex::new(None),
            apply_ok: AtomicBool::new(ok),
            fire_next: AtomicBool::new(false),
        });
        let engine = AbiEngine::new(
            host.clone(),
            &json!({
                "platform": "ios",
                "appId": "app.capgo.test",
                "pluginVersion": "9.1.9",
                "versionBuild": "1.0.0",
                "versionCode": "10",
                "versionOs": "16",
                "deviceId": "device-r3-direct",
                "builtinServerPath": "",
                "bundleRoot": dir.path().join("versions").to_string_lossy(),
                "storageRoot": dir.path().to_string_lossy(),
                "cacheDir": dir.path().join("cache/capgo_downloads").to_string_lossy(),
            }),
        )
        .unwrap();
        *host.engine.lock().unwrap() = Some(Arc::downgrade(&engine));
        engine
            .call(
                "pluginLoad",
                &json!({
                    "config": {
                        "autoUpdate": "always",
                        "httpsOnly": false,
                        "appReadyTimeout": 1000,
                        "updateUrl": format!("{}/updates", server.url),
                        "statsUrl": "",
                    },
                    "native": {
                        "versionName": "1.0.0",
                        "versionCode": "10",
                        "noBackupDir": dir.path().join("nobackup").to_string_lossy(),
                    },
                }),
            )
            .unwrap();
        engine.wait_for_cleanup_for_tests();
        let bdir = dir.path().join("versions").join("chosen0002");
        std::fs::create_dir_all(&bdir).unwrap();
        std::fs::write(bdir.join("index.html"), b"<html>ok</html>").unwrap();
        engine
            .call(
                "bundleSave",
                &json!({
                    "id": "chosen0002",
                    "bundle": {
                        "id": "chosen0002",
                        "version": "1.6.0",
                        "downloaded": "2026-01-01T00:00:00.000Z",
                        "checksum": "",
                        "status": "pending",
                    }
                }),
            )
            .unwrap();
        engine
            .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
            .unwrap();
        host.fire_next.store(true, Ordering::SeqCst);
        engine.call("appForeground", &json!({})).unwrap();
        let deadline = Instant::now() + Duration::from_secs(5);
        let mut notified_after_reload = false;
        while host.inner.events_named("appReady").is_empty() {
            if ok && !notified_after_reload && !host.inner.events_named("appReloaded").is_empty() {
                engine
                    .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
                    .unwrap();
                notified_after_reload = true;
            }
            assert!(Instant::now() < deadline, "direct update ok={ok} did not finish");
            std::thread::sleep(Duration::from_millis(10));
        }
        assert!(
            !host.fire_next.load(Ordering::SeqCst),
            "direct update ok={ok} did not invoke applyBundle"
        );
        let expected_version = if ok { "2.0.0" } else { "1.0.0" };
        assert_eq!(
            engine.call("bundleCurrent", &json!({})).unwrap()["bundle"]["version"],
            expected_version,
            "direct update ok={ok}"
        );
        assert_eq!(
            engine.call("bundleNext", &json!({})).unwrap()["id"],
            "chosen0002",
            "direct update ok={ok}"
        );
    }
}

#[test]
fn direct_update_to_builtin_honors_delay_conditions() {
    let p = Plugin::load(json!({ "autoUpdate": "always" }));
    p.use_bundle("ota0000001", "2.0.0");
    *p.backend.latest.lock().unwrap() = json!({ "version": "builtin" });
    p.resolve("setMultiDelay", json!({ "delayConditions": [{ "kind": "kill" }] }));
    p.foreground();
    let ready = p.wait_for_event("appReady", 1);
    assert_eq!(ready[0]["status"], "Update delayed until delay conditions met");
    assert_eq!(ready[0]["bundle"]["id"], "ota0000001", "{ready:?}");
    assert_eq!(p.current()["id"], "ota0000001");
    assert_eq!(p.resolve("getNextBundle", json!({}))["id"], "builtin");

    // Killing clears the kill delay, then backgrounding switches to builtin.
    p.t.call("appTerminate", json!({}));
    assert!(p.t.kv("DELAY_CONDITION_PREFERENCES_CAPGO").is_none());
    p.background();
    assert_eq!(p.wait_for_event("set", 1)[0]["bundle"]["id"], "builtin");
    assert_eq!(p.current()["id"], "builtin");
}

#[test]
fn explicit_next_selection_during_download_is_preserved() {
    let bundle = web_bundle("preserve-next");
    let checksum = sha256(&bundle);
    let (started_tx, started_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
    let started_tx = Arc::new(Mutex::new(Some(started_tx)));
    let release_rx = Arc::new(Mutex::new(Some(release_rx)));
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_clone = url_holder.clone();
    let checksum_clone = checksum.clone();
    let served = bundle.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": "2.0.0",
                "url": format!("{}/b.zip", url_holder_clone.lock().unwrap()),
                "checksum": checksum_clone,
            }),
        ),
        "/b.zip" => {
            if let Some(tx) = started_tx.lock().unwrap().take() {
                let _ = tx.send(());
            }
            if let Some(rx) = release_rx.lock().unwrap().take() {
                let _ = rx.recv_timeout(Duration::from_secs(10));
            }
            (200, vec![], served.clone())
        }
        "/stats" => FakeServer::json(200, json!({ "ok": true })),
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    let t = Plugin::engine();
    t.host.reply_to_hook("applyBundle", json!({ "ok": true }));
    t.host.reply_to_hook("previewNotice", json!({ "shown": true }));
    let config = json!({
        "updateUrl": format!("{}/updates", server.url),
        "statsUrl": format!("{}/stats", server.url),
        "channelUrl": format!("{}/channel_self", server.url),
        "autoUpdate": "atBackground",
        "httpsOnly": false,
        "appReadyTimeout": 1000,
    });
    t.call(
        "pluginLoad",
        json!({
            "config": config,
            "native": {
                "versionName": "1.0.0",
                "versionCode": "10",
                "noBackupDir": t.root().join("nobackup").to_string_lossy(),
                "pendingBundleMinAppReadyTimeoutMs": 0,
            },
        }),
    );
    t.engine.wait_for_cleanup_for_tests();
    t.install_bundle("chosen0001", "1.5.0", "pending");
    t.call("pluginMethod", json!({ "name": "notifyAppReady", "args": {} }));
    t.call("appForeground", json!({}));
    started_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    // App explicitly selects chosen0001 while the 2.0.0 download is in flight.
    let res = t.call(
        "pluginMethod",
        json!({ "name": "next", "args": { "id": "chosen0001" } }),
    );
    assert!(res.get("resolve").is_some(), "{res}");

    let _ = release_tx.send(());
    let deadline = Instant::now() + Duration::from_secs(5);
    while t.host.events_named("appReady").is_empty() {
        assert!(Instant::now() < deadline, "update cycle did not finish");
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(t.call("bundleNext", json!({}))["id"], "chosen0001");
}

// ---- readiness and rollback ---------------------------------------------------------------------

#[test]
fn missing_notify_app_ready_rolls_back() {
    let p = Plugin::load(json!({ "autoUpdate": false, "autoDeleteFailed": true }));
    let id = "abcdefghij";
    p.t.install_bundle(id, "2.0.0", "pending");
    p.resolve("set", json!({ "id": id }));
    assert_eq!(p.events("set")[0]["bundle"]["id"], id);
    let failed = p.wait_for_event("updateFailed", 1);
    assert_eq!(failed[0]["bundle"]["id"], id);
    wait_until("rollback to builtin", || p.current()["id"] == "builtin");
    let failed_update = p.resolve("getFailedUpdate", json!({}));
    assert_eq!(failed_update["bundle"]["id"], id);
    assert_eq!(p.resolve("getFailedUpdate", json!({})), Value::Null, "one-shot");
    assert!(p.stats_actions().contains(&"update_fail".to_string()));
}

/// app_launch_timeout is sent once per launch, and never once app_launch_ready was sent.
#[test]
fn app_launch_timeout_is_sent_once_per_launch_and_never_after_ready() {
    // The initial page confirmed the launch: later rollbacks send no launch timeout.
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.t.install_bundle("abcdefghij", "2.0.0", "pending");
    p.resolve("set", json!({ "id": "abcdefghij" }));
    p.wait_for_event("updateFailed", 1);
    assert_eq!(stat_events(&p, "app_launch_ready").len(), 1);
    assert!(stat_events(&p, "app_launch_timeout").is_empty());

    // A launch whose page never calls notifyAppReady: one timeout, even after a second rollback.
    let t = Plugin::engine();
    t.install_bundle("abcdefghij", "2.0.0", "pending");
    t.call("bundleSet", json!({ "id": "abcdefghij" }));
    let p = Plugin::launch(t, Backend::start(), json!({ "autoUpdate": false }), json!({}));
    // The first foreground arms the launch check.
    p.foreground();
    p.wait_for_event("updateFailed", 1);
    wait_until("rollback to builtin", || p.current()["id"] == "builtin");
    p.t.install_bundle("klmnopqrst", "3.0.0", "pending");
    p.resolve("set", json!({ "id": "klmnopqrst" }));
    p.wait_for_event("updateFailed", 2);
    let timeouts = stat_events(&p, "app_launch_timeout");
    assert_eq!(timeouts.len(), 1, "{timeouts:?}");
    assert_eq!(timeouts[0]["version_name"], "2.0.0");
    assert_eq!(timeouts[0]["metadata"]["source"], "app_ready_timeout");
    assert!(stat_events(&p, "app_launch_ready").is_empty());
}

/// PR #1019: pending bundles honor appReadyTimeout directly without a 30 s floor.
#[test]
fn pending_bundle_honors_app_ready_timeout_by_default() {
    let p = Plugin::load_with(
        json!({ "autoUpdate": false, "appReadyTimeout": 1000 }),
        json!({ "pendingBundleMinAppReadyTimeoutMs": null }),
    );
    let id = "abcdefghij";
    p.t.install_bundle(id, "2.0.0", "pending");
    p.resolve("set", json!({ "id": id }));
    wait_until("the 1 s readiness check", || {
        p.t.host
            .logs
            .lock()
            .unwrap()
            .iter()
            .any(|(_, message)| message == "Wait for 1000 ms, then check for notifyAppReady")
    });
    wait_until("rollback after appReadyTimeout", || {
        !p.events("updateFailed").is_empty()
    });
    wait_until("rollback to builtin", || p.current()["id"] == "builtin");
}

/// notifyAppReady arriving while the rollback check runs (after it saw the bundle
/// unconfirmed) wins: the bundle stays.
#[test]
fn notify_app_ready_racing_the_rollback_check_keeps_the_bundle() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    let id = "abcdefghij";
    p.t.install_bundle(id, "2.0.0", "pending");
    p.resolve("set", json!({ "id": id }));
    let generation = p.last_generation();
    let engine = Arc::downgrade(&p.t.engine);
    let fired = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let fired_in_hook = fired.clone();
    *p.t.host.on_log.lock().unwrap() = Some(Arc::new(move |message: &str| {
        if message.starts_with("notifyAppReady was not called")
            && !fired_in_hook.swap(true, std::sync::atomic::Ordering::SeqCst)
        {
            let engine = engine.upgrade().unwrap();
            let args = json!({ "name": "notifyAppReady", "args": { "loadGeneration": generation } });
            engine.call("pluginMethod", &args).unwrap();
        }
    }));
    wait_until("rollback check", || fired.load(std::sync::atomic::Ordering::SeqCst));
    std::thread::sleep(Duration::from_millis(300));
    assert!(p.events("updateFailed").is_empty());
    assert_eq!(p.current()["id"], id);
    assert_eq!(p.current()["status"], "success");
}

/// iOS reports the launch foreground twice (load() and the scene's willEnterForeground): one
/// update check, until the app really goes to the background and comes back.
#[test]
fn a_repeated_foreground_runs_one_update_check() {
    let p = Plugin::load(json!({ "autoUpdate": true }));
    let checks = || {
        p.backend
            .server
            .requests()
            .iter()
            .filter(|request| request.url.starts_with("/updates"))
            .count()
    };
    p.foreground();
    wait_until("first check", || checks() >= 1);
    // The first cycle has ended when the repeated event arrives.
    p.wait_for_event("appReady", 1);
    p.foreground();
    std::thread::sleep(Duration::from_millis(500));
    assert_eq!(checks(), 1, "the repeated foreground is ignored");
    p.background();
    p.foreground();
    wait_until("check after a real background", || checks() >= 2);
}

#[test]
fn notify_app_ready_confirms_and_ignores_stale_pages() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    let id = "abcdefghij";
    p.t.install_bundle(id, "2.0.0", "pending");
    p.resolve("set", json!({ "id": id }));
    let generation = p.t.host.hooks_named("applyBundle").last().unwrap()["readyGeneration"]
        .as_i64()
        .unwrap();
    // A page from before the reload reports an old generation: ignored.
    p.resolve("notifyAppReady", json!({ "loadGeneration": generation - 1 }));
    assert_eq!(p.current()["status"], "pending");
    p.resolve("notifyAppReady", json!({ "loadGeneration": generation }));
    assert_eq!(p.current()["status"], "success");
    std::thread::sleep(Duration::from_millis(1200));
    assert!(p.events("updateFailed").is_empty());
}

#[test]
fn notify_app_ready_rejects_stale_generation_zero_even_after_disarm() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    let id = "gen0test01";
    p.t.install_bundle(id, "2.0.0", "pending");
    p.resolve("set", json!({ "id": id }));
    let generation = p.last_generation();
    assert!(generation >= 1);
    p.t.call("readyGuardDisarm", json!({ "generation": generation }));
    // Outgoing pages stamped with generation 0 remain rejected even after disarm.
    p.resolve("notifyAppReady", json!({ "loadGeneration": 0 }));
    assert_eq!(p.current()["status"], "pending");
    // Untagged readiness from the new page is accepted once the guard is disarmed.
    p.resolve("notifyAppReady", json!({}));
    assert_eq!(p.current()["status"], "success");
}

#[test]
fn failed_reload_restores_previous_state() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    let id = "abcdefghij";
    p.t.install_bundle(id, "2.0.0", "pending");
    p.t.host.reply_to_hook("applyBundle", json!({ "ok": false }));
    let rejection = p.reject("set", json!({ "id": id }));
    assert_eq!(rejection["message"], format!("Reload failed after setting bundle {id}"));
    let next = "klmnopqrst";
    p.t.install_bundle(next, "3.0.0", "pending");
    p.resolve("next", json!({ "id": next }));
    let current = p.current()["id"].clone();
    assert!(p.reject("reload", json!({}))["message"]
        .as_str()
        .unwrap()
        .starts_with("Reload failed after applying pending bundle"));
    assert_eq!(p.resolve("getNextBundle", json!({}))["id"], next, "pending kept");
    assert_eq!(p.current()["id"], current, "live bundle kept");
}

#[test]
fn android_reload_waits_for_notify_app_ready() {
    let p = Plugin::load_with(
        json!({ "autoUpdate": false }),
        json!({ "reloadWaitsForAppReady": true, "pendingBundleMinAppReadyTimeoutMs": 1000 }),
    );
    let id = "abcdefghij";
    p.t.install_bundle(id, "2.0.0", "pending");
    let engine = p.t.engine.clone();
    let notifier = std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(200));
        engine.call(
            "pluginMethod",
            &json!({ "name": "notifyAppReady", "args": { "loadGeneration": 1 } }),
        )
    });
    p.resolve("set", json!({ "id": id }));
    notifier.join().unwrap().unwrap();
    assert_eq!(p.current()["status"], "success");
    // Without notifyAppReady the reload times out and the switch is rejected.
    let other = "klmnopqrst";
    p.t.install_bundle(other, "3.0.0", "pending");
    assert_eq!(
        p.reject("set", json!({ "id": other }))["message"],
        format!("Reload failed after setting bundle {other}")
    );
}

/// Hosts keep their method lane while a detached method runs, until the engine says it
/// waits (`releaseMethodLane`): `set` switches the bundle first, `getLatest` releases before
/// its request, and lane methods never release.
#[test]
fn detached_methods_release_the_method_lane_when_they_wait() {
    let p = Plugin::load_with(
        json!({ "autoUpdate": false }),
        json!({ "reloadWaitsForAppReady": true, "pendingBundleMinAppReadyTimeoutMs": 1000 }),
    );
    let hook_names = || -> Vec<String> {
        p.t.host
            .hooks
            .lock()
            .unwrap()
            .iter()
            .map(|(name, _)| name.clone())
            .collect()
    };
    let releases = || hook_names().iter().filter(|name| *name == "releaseMethodLane").count();
    p.t.host.hooks.lock().unwrap().clear();
    p.resolve("current", json!({}));
    p.resolve("setShakeMenu", json!({ "enabled": true }));
    assert_eq!(releases(), 0, "lane methods: {:?}", hook_names());

    p.method("getLatest", json!({}));
    assert_eq!(releases(), 1, "once per call: {:?}", hook_names());
    assert!(!p.backend.server.requests().is_empty());

    p.t.host.hooks.lock().unwrap().clear();
    let id = "abcdefghij";
    p.t.install_bundle(id, "2.0.0", "pending");
    let engine = p.t.engine.clone();
    let set = std::thread::spawn(move || engine.call("pluginMethod", &json!({ "name": "set", "args": { "id": id } })));
    wait_until("set waits for notifyAppReady", || releases() == 1);
    let names = hook_names();
    let apply = names
        .iter()
        .position(|name| name == "applyBundle")
        .expect("applyBundle");
    let release = names.iter().position(|name| name == "releaseMethodLane").unwrap();
    assert!(apply < release, "switched before releasing: {names:?}");
    p.resolve("notifyAppReady", json!({ "loadGeneration": p.last_generation() }));
    assert!(set.join().unwrap().unwrap().get("resolve").is_some());
    assert_eq!(releases(), 1);
}

#[test]
fn reset_methods() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.use_bundle("abcdefghij", "2.0.0");
    p.resolve("reset", json!({}));
    assert_eq!(p.current()["id"], "builtin");
    assert_eq!(
        p.reject("reset", json!({ "usePendingBundle": true }))["message"],
        "Reset failed"
    );
}

// ---- download method ----------------------------------------------------------------------------

#[test]
fn download_method_events_and_errors() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    let bundle = web_bundle("v2");
    *p.backend.bundle.lock().unwrap() = bundle.clone();
    let url = format!("{}/b.zip", p.backend.server.url);
    let installed = p.resolve(
        "download",
        json!({ "url": url, "version": "2.0.0", "checksum": sha256(&bundle) }),
    );
    assert_eq!(installed["status"], "pending");
    assert_eq!(p.events("updateAvailable").len(), 1);
    assert_eq!(p.t.host.retained_count("updateAvailable"), 0);
    assert_eq!(p.events("downloadComplete").len(), 1);

    let rejection = p.reject("download", json!({ "url": url, "version": "3.0.0" }));
    assert!(
        rejection["message"].as_str().unwrap().contains("Checksum required"),
        "{rejection}"
    );
    assert_eq!(p.events("downloadFailed")[0]["version"], "3.0.0");
    assert_eq!(
        p.reject("download", json!({ "version": "1" }))["message"],
        "Download called without url"
    );
}

// ---- channels -----------------------------------------------------------------------------------

#[test]
fn set_channel_persists_state_and_reports_private_channels() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.resolve("setChannel", json!({ "channel": "beta" }));
    assert_eq!(p.t.kv("CapacitorUpdater.defaultChannel").unwrap(), "beta");
    let state = std::fs::read(p.t.root().join("nobackup/CapacitorUpdater.defaultChannelState")).unwrap();
    assert_eq!(state, b"beta");
    assert!(p
        .t
        .host
        .hooks_named("excludeFromBackup")
        .iter()
        .any(|hook| hook["path"].as_str().unwrap().ends_with("defaultChannelState")));

    *p.backend.channel_reply.lock().unwrap() = (
        400,
        json!({ "error": "channel_self_set_not_allowed", "message": "private" }),
    );
    let rejection = p.reject("setChannel", json!({ "channel": "secret" }));
    assert_eq!(rejection["code"], "SETCHANNEL_FAILED");
    assert_eq!(rejection["data"]["error"], "channel_self_set_not_allowed");
    assert_eq!(p.events("channelPrivate")[0]["channel"], "secret");
    assert_eq!(p.reject("setChannel", json!({}))["code"], "SETCHANNEL_INVALID_PARAMS");
}

#[test]
fn channel_methods_resolve_every_server_field() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    *p.backend.channel_reply.lock().unwrap() = (200, json!({ "channel": "beta", "status": "ok", "extra": 1 }));
    let channel = p.resolve("getChannel", json!({}));
    assert_eq!(channel["channel"], "beta");
    assert_eq!(channel["extra"], 1);
    assert_eq!(channel["allowSet"], true, "allowSet defaults to true");
    *p.backend.channel_reply.lock().unwrap() = (200, json!({ "channel": "beta", "allowSet": false }));
    assert_eq!(p.resolve("getChannel", json!({}))["allowSet"], false);

    *p.backend.channel_reply.lock().unwrap() = (200, json!({ "extra": "x" }));
    let set = p.resolve("setChannel", json!({ "channel": "beta" }));
    assert_eq!(set["extra"], "x");
    assert_eq!(set["status"], "");
    assert_eq!(set["message"], "");
    assert_eq!(set["statusCode"], 200);
    *p.backend.channel_reply.lock().unwrap() = (200, json!({ "unset": true }));
    let unset = p.resolve("setChannel", json!({ "channel": "production" }));
    assert_eq!(unset["status"], "ok");
    assert_eq!(unset["unset"], true);
    assert_eq!(
        unset["message"],
        "Public channel requested, channel override removed. Device will use public channel automatically."
    );
}

#[test]
fn channel_rejections_carry_the_raw_error_code() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    *p.backend.channel_reply.lock().unwrap() = (403, json!({ "error": "not_allowed", "message": "No access" }));
    let rejection = p.reject("getChannel", json!({}));
    assert_eq!(rejection["code"], "GETCHANNEL_FAILED");
    assert_eq!(rejection["message"], "No access");
    assert_eq!(rejection["data"]["error"], "not_allowed");
    let rejection = p.reject("listChannels", json!({}));
    assert_eq!(rejection["code"], "LISTCHANNELS_FAILED");
    assert_eq!(rejection["data"]["error"], "not_allowed");
    *p.backend.channel_reply.lock().unwrap() = (500, json!({}));
    let rejection = p.reject("getChannel", json!({}));
    assert_eq!(rejection["message"], "Server error: 500");
    assert_eq!(rejection["data"]["error"], "response_error");
    let rejection = p.reject("setChannel", json!({ "channel": "beta" }));
    assert_eq!(rejection["code"], "SETCHANNEL_FAILED");
    assert_eq!(rejection["data"]["error"], "response_error");
}

#[test]
fn channel_state_file_failures_do_not_reject() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    // A non-empty directory where the state file goes: it can be neither written nor removed.
    let state = p.t.root().join("nobackup/CapacitorUpdater.defaultChannelState");
    let _ = std::fs::remove_file(&state);
    std::fs::create_dir_all(state.join("blocker")).unwrap();
    assert_eq!(p.resolve("setChannel", json!({ "channel": "beta" }))["status"], "ok");
    assert_eq!(p.t.kv("CapacitorUpdater.defaultChannel").unwrap(), "beta");
    *p.backend.channel_reply.lock().unwrap() = (200, json!({ "channel": "beta" }));
    assert_eq!(p.resolve("getChannel", json!({}))["channel"], "beta");
    p.resolve("unsetChannel", json!({}));
    assert!(p.t.kv("CapacitorUpdater.defaultChannel").is_none());
    assert!(p
        .t
        .host
        .logs
        .lock()
        .unwrap()
        .iter()
        .any(|(_, message)| message.contains("default channel state file could not be updated")));
}

/// Makes `dir` read-only. False (and `dir` left writable) when permissions are not
/// enforced, as for tests running as root.
fn make_read_only(dir: &std::path::Path) -> bool {
    use std::os::unix::fs::PermissionsExt;
    std::fs::set_permissions(dir, std::fs::Permissions::from_mode(0o555)).unwrap();
    let probe = dir.join(".write-probe");
    if std::fs::write(&probe, b"").is_ok() {
        let _ = std::fs::remove_file(&probe);
        std::fs::set_permissions(dir, std::fs::Permissions::from_mode(0o755)).unwrap();
        eprintln!("skipped: permissions are not enforced (running as root)");
        return false;
    }
    true
}

/// The restored channel is only final once the preview snapshot is invalidated: when that
/// write fails, the restore stays pending (like the previous iOS plugin) instead of
/// leaving a snapshot that would override a later setChannel on the next launch.
#[test]
fn preview_channel_restore_retries_when_the_snapshot_cannot_be_invalidated() {
    use std::os::unix::fs::PermissionsExt;
    let nobackup = tempfile::tempdir().unwrap();
    let snapshot = nobackup.path().join("CapacitorUpdater.defaultChannelPreviewSnapshot");
    std::fs::write(&snapshot, b"\x02beta").unwrap();
    if !make_read_only(nobackup.path()) {
        return;
    }
    let p = Plugin::load_with(
        json!({ "autoUpdate": false }),
        json!({ "noBackupDir": nobackup.path().to_string_lossy() }),
    );
    std::fs::set_permissions(nobackup.path(), std::fs::Permissions::from_mode(0o755)).unwrap();
    let logs: Vec<String> =
        p.t.host
            .logs
            .lock()
            .unwrap()
            .iter()
            .map(|(_, message)| message.clone())
            .collect();
    assert!(logs
        .iter()
        .any(|message| message == "Default channel preview restore will retry on next launch"));
    assert!(!logs
        .iter()
        .any(|message| message == "Restored defaultChannel after preview"));
    assert_eq!(std::fs::read(&snapshot).unwrap(), b"\x02beta");
}

/// A preview session that cannot snapshot the default channel does not start, and leaves
/// no preview fallback behind.
#[test]
fn failed_preview_start_leaves_no_preview_state() {
    let p = Plugin::load(json!({ "autoUpdate": false, "allowPreview": true }));
    // A non-empty directory where the snapshot goes: it cannot be written, as root too.
    let snapshot =
        p.t.root()
            .join("nobackup/CapacitorUpdater.defaultChannelPreviewSnapshot");
    std::fs::create_dir_all(snapshot.join("blocker")).unwrap();
    let rejection = p.reject("startPreviewSession", json!({}));
    assert_eq!(
        rejection["message"],
        "Could not save current bundle as preview fallback"
    );
    assert!(p.resolve("listPreviews", json!({})).get("liveBundle").is_none());
    assert!(p.t.kv("CapacitorUpdater.previewPreviousAppId").is_none());
}

/// Leaving a preview restores the channel in use at once, even when the restore must be
/// retried at the next launch (the previous iOS plugin applied it the same way).
#[test]
fn leaving_a_preview_uses_the_restored_channel_even_when_the_restore_retries() {
    let p = Plugin::load(json!({ "autoUpdate": false, "allowPreview": true }));
    assert_eq!(p.resolve("setChannel", json!({ "channel": "beta" }))["status"], "ok");
    p.resolve("startPreviewSession", json!({}));
    assert_eq!(
        p.resolve("setChannel", json!({ "channel": "preview-channel" }))["status"],
        "ok"
    );
    // A non-empty directory where the channel state file goes: the restore cannot be final.
    let state = p.t.root().join("nobackup/CapacitorUpdater.defaultChannelState");
    let _ = std::fs::remove_file(&state);
    std::fs::create_dir_all(state.join("blocker")).unwrap();
    p.resolve("resetPreview", json!({}));
    assert_eq!(p.t.kv("CapacitorUpdater.defaultChannel").unwrap(), "beta");
    p.method("getLatest", json!({}));
    let request = p
        .backend
        .server
        .requests()
        .into_iter()
        .rev()
        .find(|request| request.url.starts_with("/updates"))
        .unwrap();
    assert_eq!(request.json()["defaultChannel"], "beta");
}

#[test]
fn default_channel_is_cleared_on_native_update_when_not_persisted() {
    let backend_config =
        json!({ "autoUpdate": false, "persistDefaultChannelOnReinstall": false, "defaultChannel": "prod" });
    let p = Plugin::load(backend_config.clone());
    p.resolve("setChannel", json!({ "channel": "beta" }));
    assert_eq!(p.t.call("config", json!({}))["defaultChannel"], "beta");
    // Same storage, new native build.
    let native = json!({ "versionName": "1.1.0", "versionCode": "11", "noBackupDir": p.t.root().join("nobackup").to_string_lossy() });
    p.t.call("pluginLoad", json!({ "config": backend_config, "native": native }));
    assert!(p.t.kv("CapacitorUpdater.defaultChannel").is_none());
    assert_eq!(p.t.call("config", json!({}))["defaultChannel"], "prod");
}

// ---- previews -----------------------------------------------------------------------------------

#[test]
fn preview_session_lifecycle() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    assert!(p.reject("startPreviewSession", json!({}))["message"]
        .as_str()
        .unwrap()
        .contains("allowPreview"));
    let p = Plugin::load(json!({ "autoUpdate": false, "allowPreview": true }));
    let id = "abcdefghij";
    p.t.install_bundle(id, "2.0.0-preview", "success");
    assert_eq!(
        p.reject("startPreviewSession", json!({ "payloadUrl": "ftp://x" }))["message"],
        "Invalid preview payloadUrl"
    );
    p.resolve("startPreviewSession", json!({ "name": "PR 12", "source": "github" }));
    assert_eq!(p.resolve("isAutoUpdateEnabled", json!({}))["enabled"], false);
    p.resolve("set", json!({ "id": id }));
    let previews = p.resolve("listPreviews", json!({}));
    assert_eq!(previews["previews"][0]["id"], id);
    assert_eq!(previews["previews"][0]["name"], "PR 12");
    assert_eq!(previews["current"]["id"], id);
    assert_eq!(previews["liveBundle"]["id"], "builtin");
    assert_eq!(
        p.reject("deletePreview", json!({ "id": id }))["message"],
        "Cannot delete the active preview"
    );
    // Preview bundles are never rolled back.
    std::thread::sleep(Duration::from_millis(1200));
    assert!(p.events("updateFailed").is_empty());

    p.resolve("resetPreview", json!({}));
    assert_eq!(p.current()["id"], "builtin");
    let deleted = p.resolve("deletePreview", json!({ "id": id }));
    assert_eq!(deleted["removed"], true);
    assert_eq!(deleted["deleted"], true);
}

#[test]
fn preview_deep_link_leaves_preview() {
    let p = Plugin::load(json!({ "autoUpdate": false, "allowPreview": true }));
    p.resolve("startPreviewSession", json!({}));
    let leaving = p.t.call("openUrl", json!({ "url": "capgo://preview/bundle?id=1" }));
    assert_eq!(leaving["leavingPreview"], true);
    let deadline = Instant::now() + Duration::from_secs(5);
    while p.t.call("previewSessionActive", json!({}))["active"] == true {
        assert!(Instant::now() < deadline, "preview not left");
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(
        p.t.call("openUrl", json!({ "url": "https://x.dev/other" }))["leavingPreview"],
        false
    );
}

// ---- telemetry ----------------------------------------------------------------------------------

#[test]
fn native_version_change_is_reported_until_acknowledged() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    let native = json!({ "versionName": "1.0.0", "versionCode": "11", "noBackupDir": p.t.root().join("nobackup").to_string_lossy() });
    p.t.call("configure", json!({ "versionCode": "11" }));
    p.t.call("pluginLoad", json!({ "config": { "autoUpdate": false, "httpsOnly": false, "statsUrl": format!("{}/stats", p.backend.server.url) }, "native": native }));
    let actions = p.stats_actions();
    assert!(
        actions.contains(&"native_app_version_changed".to_string()),
        "{actions:?}"
    );
    assert_eq!(
        p.t.kv("CapacitorUpdater.lastVersionCode").unwrap(),
        "11",
        "persisted after ack"
    );
}

#[test]
fn web_view_errors_are_sanitized() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.resolve(
        "reportWebViewError",
        json!({ "type": "unhandled_rejection", "message": "boom", "href": "https://a.b/u/1234567?token=x" }),
    );
    let actions = p.stats_actions();
    assert!(actions.contains(&"webview_unhandled_rejection".to_string()));
    let body = p
        .backend
        .server
        .requests()
        .iter()
        .filter(|request| request.url.starts_with("/stats"))
        .map(|request| String::from_utf8_lossy(&request.body).to_string())
        .collect::<String>();
    assert!(body.contains("https://a.b/u/redacted"));
    assert!(!body.contains("token"));
}

// ---- edge cases ported from the native plugin tests ---------------------------------------------

fn wait_until(what: &str, mut condition: impl FnMut() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(8);
    while !condition() {
        assert!(Instant::now() < deadline, "timed out waiting for {what}");
        std::thread::sleep(Duration::from_millis(10));
    }
}

fn contract_public_key() -> String {
    let path = concat!(env!("CARGO_MANIFEST_DIR"), "/../native-contract-tests/crypto-rsa.json");
    let fixture: Value = serde_json::from_slice(&std::fs::read(path).unwrap()).unwrap();
    fixture["publicKeyPem"].as_str().unwrap().to_string()
}

#[test]
fn reset_to_pending_without_installable_bundle_keeps_state() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.use_bundle("abcdefghij", "2.0.0");
    assert_eq!(
        p.reject("reset", json!({ "usePendingBundle": true }))["message"],
        "Reset failed"
    );
    assert_eq!(p.current()["id"], "abcdefghij");
    p.t.install_bundle("klmnopqrst", "3.0.0", "pending");
    p.resolve("next", json!({ "id": "klmnopqrst" }));
    std::fs::remove_dir_all(p.t.root().join("versions/klmnopqrst")).unwrap();
    assert_eq!(
        p.reject("reset", json!({ "usePendingBundle": true }))["message"],
        "Reset failed"
    );
    assert_eq!(p.current()["id"], "abcdefghij", "live bundle kept");
}

#[test]
fn reset_to_last_successful_falls_back_to_builtin_when_fallback_is_gone() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.use_bundle("abcdefghij", "2.0.0");
    p.use_bundle("klmnopqrst", "3.0.0");
    std::fs::remove_dir_all(p.t.root().join("versions/klmnopqrst")).unwrap();
    p.resolve("reset", json!({ "toLastSuccessful": true }));
    assert_eq!(p.current()["id"], "builtin");
}

#[test]
fn rollback_deletes_the_failed_bundle() {
    let p = Plugin::load(json!({ "autoUpdate": false, "autoDeleteFailed": true }));
    let id = "abcdefghij";
    p.t.install_bundle(id, "2.0.0", "pending");
    p.resolve("set", json!({ "id": id }));
    p.wait_for_event("updateFailed", 1);
    wait_until("failed bundle deleted", || {
        !p.t.root().join("versions").join(id).exists()
    });
    let bundles = p.resolve("list", json!({}))["bundles"].clone();
    assert!(bundles.as_array().unwrap().iter().all(|bundle| bundle["id"] != id));
}

#[test]
fn preview_menu_drops_previews_whose_bundle_is_gone() {
    let p = Plugin::load(json!({ "autoUpdate": false, "allowPreview": true }));
    p.t.install_bundle("abcdefghij", "2.0.0", "success");
    p.t.install_bundle("klmnopqrst", "3.0.0", "success");
    p.resolve("startPreviewSession", json!({}));
    p.resolve("set", json!({ "id": "abcdefghij" }));
    p.resolve("set", json!({ "id": "klmnopqrst" }));
    assert_eq!(p.t.call("previewMenuPreviews", json!({})).as_array().unwrap().len(), 2);
    p.t.call("bundleDelete", json!({ "id": "abcdefghij" }));
    let previews = p.t.call("previewMenuPreviews", json!({}));
    assert_eq!(previews.as_array().unwrap().len(), 1);
    assert!(!p
        .t
        .kv("CapacitorUpdater.previewSessions")
        .unwrap()
        .contains("abcdefghij"));
    // Auto update is off during a preview.
    assert_eq!(p.resolve("triggerUpdateCheck", json!({}))["status"], "unavailable");
    assert_eq!(p.t.call("previewMenuLeave", json!({}))["ok"], true);
    assert_eq!(p.current()["id"], "builtin");
}

#[test]
fn on_launch_installs_once_then_queues() {
    let p = Plugin::load(json!({ "autoUpdate": "onLaunch" }));
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.foreground();
    p.wait_for_event("set", 1);
    p.resolve("notifyAppReady", json!({ "loadGeneration": p.last_generation() }));
    assert_eq!(p.wait_for_event("appReady", 1)[0]["status"], "update installed");
    p.backend.offer("3.0.0", web_bundle("v3"));
    p.background();
    p.foreground();
    let ready = p.wait_for_event("appReady", 2);
    assert_eq!(ready[1]["status"], "update downloaded, will install next background");
    assert_eq!(p.resolve("getNextBundle", json!({}))["version"], "3.0.0");
    assert_eq!(p.current()["version"], "2.0.0");
}

#[test]
fn only_download_builtin_latest() {
    let p = Plugin::load(json!({ "autoUpdate": "onlyDownload" }));
    *p.backend.latest.lock().unwrap() = json!({ "version": "builtin" });
    p.foreground();
    p.wait_for_event("appReady", 1);
    assert!(p.events("updateAvailable").is_empty());
    assert_eq!(p.events("noNeedUpdate").len(), 1);

    let p = Plugin::load(json!({ "autoUpdate": "onlyDownload" }));
    p.use_bundle("abcdefghij", "2.0.0");
    *p.backend.latest.lock().unwrap() = json!({ "version": "builtin" });
    p.foreground();
    p.wait_for_event("appReady", 1);
    assert_eq!(p.events("updateAvailable")[0]["bundle"]["id"], "builtin");
    assert_eq!(p.t.host.retained_count("updateAvailable"), 1);
    assert!(p.events("noNeedUpdate").is_empty());
    assert_eq!(p.resolve("getNextBundle", json!({})), Value::Null);
}

#[test]
fn get_latest_method_rejections_and_breaking_events() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    *p.backend.latest.lock().unwrap() = json!({ "error": "no_channel", "message": "No channel" });
    assert_eq!(p.reject("getLatest", json!({}))["message"], "no_channel");
    *p.backend.latest.lock().unwrap() = json!({ "message": "store_update_required", "version": "3.0.0" });
    assert_eq!(p.reject("getLatest", json!({}))["message"], "store_update_required");
    assert_eq!(p.events("breakingAvailable")[0]["version"], "3.0.0");
    assert!(p.events("majorAvailable").is_empty());
    *p.backend.latest.lock().unwrap() = json!({ "error": "no_new_version_available", "kind": "up_to_date" });
    let up_to_date = p.resolve("getLatest", json!({}));
    assert_eq!(up_to_date["kind"], "up_to_date");
    assert_eq!(up_to_date["version"], "1.0.0", "current version filled in");
    assert_eq!(p.events("breakingAvailable").len(), 1);

    // breaking with any error fires both events (current version when the server sends none)
    // and the resolved result keeps every server field.
    *p.backend.latest.lock().unwrap() = json!({
        "error": "some_block", "kind": "blocked", "breaking": true, "major": true,
        "link": "https://example.com", "comment": "note", "data": { "k": "v" },
    });
    let blocked = p.resolve("getLatest", json!({}));
    assert_eq!(blocked["kind"], "blocked");
    assert_eq!(blocked["breaking"], true);
    assert_eq!(blocked["major"], true);
    assert_eq!(blocked["link"], "https://example.com");
    assert_eq!(blocked["comment"], "note");
    assert_eq!(blocked["data"]["k"], "v");
    assert_eq!(p.events("breakingAvailable")[1]["version"], "1.0.0");
    assert!(p.events("majorAvailable").is_empty());
    *p.backend.latest.lock().unwrap() = json!({ "error": "boom", "breaking": true, "version": "4.0.0" });
    assert_eq!(p.reject("getLatest", json!({}))["message"], "boom");
    assert_eq!(p.events("breakingAvailable")[2]["version"], "4.0.0");
    assert!(p.reject("getLatest", json!({ "appId": "other" }))["message"]
        .as_str()
        .unwrap()
        .contains("allowPreview"));
}

#[test]
fn app_ready_is_emitted_after_the_wait_times_out() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.t.install_bundle("abcdefghij", "2.0.0", "success");
    p.resolve("set", json!({ "id": "abcdefghij" }));
    let start = Instant::now();
    p.foreground();
    let ready = p.wait_for_event("appReady", 1);
    assert_eq!(ready[0]["status"], "disabled");
    assert!(
        start.elapsed() >= Duration::from_millis(900),
        "waited for notifyAppReady"
    );
}

#[test]
fn native_update_uses_the_legacy_build_key_and_resets() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.use_bundle("abcdefghij", "2.0.0");
    p.t.host.kv_set("LatestNativeBuildVersion", None);
    p.t.host.kv_set("LatestVersionNative", Some("9"));
    let native = json!({ "versionName": "1.0.0", "versionCode": "10", "noBackupDir": p.t.root().join("nobackup").to_string_lossy() });
    p.t.call(
        "pluginLoad",
        json!({ "config": { "autoUpdate": false }, "native": native }),
    );
    assert_eq!(p.current()["id"], "builtin");
    p.t.engine.wait_for_cleanup_for_tests();
    assert_eq!(p.t.kv("LatestNativeBuildVersion").unwrap(), "10");
    assert!(
        !p.t.root().join("versions/abcdefghij").exists(),
        "obsolete bundle deleted"
    );
}

#[test]
fn os_update_and_app_exits_are_reported_once() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.t.host.kv_set("CapacitorUpdater.lastVersionOs", Some("13"));
    p.t.call("configure", json!({ "versionOs": "14" }));
    let native = json!({
        "versionName": "1.0.0",
        "versionCode": "10",
        "noBackupDir": p.t.root().join("nobackup").to_string_lossy(),
        "previousExits": [
            { "reason": 4, "timestamp": 2000, "pid": 1, "processName": "app" },
            { "reason": 1, "timestamp": 1500 },
            { "reason": 6, "timestamp": 1000 }
        ],
    });
    let config =
        json!({ "autoUpdate": false, "httpsOnly": false, "statsUrl": format!("{}/stats", p.backend.server.url) });
    p.t.call("pluginLoad", json!({ "config": config, "native": native }));
    // The OS snapshot is persisted once the server acknowledged the event.
    p.stats_actions();
    p.t.call("pluginLoad", json!({ "config": config, "native": native }));
    let actions = p.stats_actions();
    assert_eq!(
        actions.iter().filter(|action| *action == "app_crash").count(),
        1,
        "{actions:?}"
    );
    assert_eq!(actions.iter().filter(|action| *action == "app_anr").count(), 1);
    assert_eq!(
        actions.iter().filter(|action| *action == "os_version_changed").count(),
        1
    );
    assert_eq!(p.t.kv("CapacitorUpdater.lastReportedAppExitTimestamp").unwrap(), "2000");
}

#[test]
fn update_cycle_requires_session_key_and_checksum_before_downloading() {
    let p = Plugin::load(json!({ "publicKey": contract_public_key() }));
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.foreground();
    assert_eq!(
        p.wait_for_event("appReady", 1)[0]["status"],
        "Session key required when public key is present"
    );
    assert!(p
        .backend
        .server
        .requests()
        .iter()
        .all(|request| request.url != "/b.zip"));
    assert!(p.stats_actions().contains(&"session_key_required".to_string()));

    let p = Plugin::load(json!({}));
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.backend.latest.lock().unwrap()["checksum"] = json!("");
    p.foreground();
    assert_eq!(p.wait_for_event("appReady", 1)[0]["status"], "Checksum required");
    assert!(p
        .backend
        .server
        .requests()
        .iter()
        .all(|request| request.url != "/b.zip"));
}

#[test]
fn unexpired_background_delay_and_kill_delay() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.resolve(
        "setMultiDelay",
        json!({ "delayConditions": [{ "kind": "background", "value": "600000" }] }),
    );
    p.background();
    std::thread::sleep(Duration::from_millis(100));
    p.t.call("test.pluginForeground", json!({}));
    assert!(
        p.t.kv("DELAY_CONDITION_PREFERENCES_CAPGO").unwrap().contains("600000"),
        "kept"
    );

    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.t.install_bundle("abcdefghij", "2.0.0", "pending");
    p.resolve("next", json!({ "id": "abcdefghij" }));
    p.resolve("setMultiDelay", json!({ "delayConditions": [{ "kind": "kill" }] }));
    p.t.call("appTerminate", json!({}));
    assert!(p.t.kv("DELAY_CONDITION_PREFERENCES_CAPGO").is_none());
    assert!(p.events("set").is_empty(), "killing does not install");
}

#[test]
fn page_load_stats_are_sanitized() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.t.call(
        "reportWebViewStats",
        json!({ "action": "webview_page_loaded", "metadata": { "href": format!("https://u:secret@a.b/p/1234567/{}?t=1", "x".repeat(600)), "source": "android_webview_listener" } }),
    );
    assert!(p.stats_actions().contains(&"webview_page_loaded".to_string()));
    let body = p
        .backend
        .server
        .requests()
        .iter()
        .map(|request| String::from_utf8_lossy(&request.body).to_string())
        .collect::<String>();
    assert!(body.contains("https://a.b/p/redacted"));
    assert!(!body.contains("t=1"));
    assert!(!body.contains("secret"));
    assert!(body.contains(&format!(
        "\"https://a.b/p/redacted/{}\"",
        "x".repeat(512 - "https://a.b/p/redacted/".len())
    )));
}

/// Android freezes backgrounded apps: a rollback timer that expires while the
/// app is in background must wait for the next foreground instead of rolling
/// back a bundle whose page could not run yet.
#[test]
fn no_rollback_while_the_app_is_in_background() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    let id = "abcdefghij";
    p.t.install_bundle(id, "2.0.0", "pending");
    p.resolve("next", json!({ "id": id }));
    p.background();
    p.wait_for_event("set", 1);
    std::thread::sleep(Duration::from_millis(1300));
    assert!(p.events("updateFailed").is_empty(), "no rollback in background");
    assert_eq!(p.current()["id"], id);
    // Back in foreground the page confirms itself.
    p.foreground();
    p.resolve("notifyAppReady", json!({ "loadGeneration": p.last_generation() }));
    std::thread::sleep(Duration::from_millis(1300));
    assert!(p.events("updateFailed").is_empty());
    assert_eq!(p.current()["status"], "success");
}

#[test]
fn android_background_install_does_not_wait_for_the_frozen_page() {
    let p = Plugin::load_with(
        json!({ "autoUpdate": false }),
        json!({ "reloadWaitsForAppReady": true, "pendingBundleMinAppReadyTimeoutMs": 1000 }),
    );
    let id = "abcdefghij";
    p.t.install_bundle(id, "2.0.0", "pending");
    p.resolve("next", json!({ "id": id }));
    let start = Instant::now();
    p.background();
    p.wait_for_event("set", 1);
    assert!(
        start.elapsed() < Duration::from_millis(900),
        "installed without waiting"
    );
    assert_eq!(p.resolve("getNextBundle", json!({})), Value::Null);
    p.foreground();
    p.resolve("notifyAppReady", json!({ "loadGeneration": p.last_generation() }));
    assert_eq!(p.current()["status"], "success");
}

/// Resuming before the rollback deadline arms a fresh wait: the check scheduled
/// before the background never fires on thaw.
#[test]
fn background_resets_the_rollback_deadline() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    let id = "abcdefghij";
    p.t.install_bundle(id, "2.0.0", "pending");
    p.resolve("set", json!({ "id": id }));
    let set_at = Instant::now();
    std::thread::sleep(Duration::from_millis(300));
    p.background();
    std::thread::sleep(Duration::from_millis(200));
    p.t.call("test.pluginForeground", json!({}));
    let resumed_at = Instant::now();
    // The first deadline (set + 1 s) passes without a rollback.
    std::thread::sleep(Duration::from_millis(1100).saturating_sub(set_at.elapsed()));
    assert!(p.events("updateFailed").is_empty(), "old check invalidated");
    // The fresh one (resume + 1 s) still rolls back an unconfirmed bundle.
    p.wait_for_event("updateFailed", 1);
    assert!(resumed_at.elapsed() >= Duration::from_millis(950));
}

#[test]
fn a_failed_download_is_one_stat_on_the_failed_version() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    let bundle = web_bundle("v2");
    *p.backend.bundle.lock().unwrap() = bundle;
    let url = format!("{}/b.zip", p.backend.server.url);
    p.reject(
        "download",
        json!({ "url": url, "version": "9.9.9", "checksum": sha256(b"wrong") }),
    );
    let actions = p.stats_actions();
    assert_eq!(
        actions.iter().filter(|action| *action == "download_fail").count(),
        1,
        "{actions:?}"
    );
    let body = p
        .backend
        .server
        .requests()
        .iter()
        .filter(|request| request.url.starts_with("/stats"))
        .map(|request| request.json())
        .flat_map(|body| match body {
            Value::Array(events) => events,
            other => vec![other],
        })
        .find(|event| event["action"] == "download_fail")
        .unwrap();
    assert_eq!(body["version_name"], "9.9.9");
    assert_eq!(p.events("downloadFailed").len(), 1);
}

fn stat_events(p: &Plugin, action: &str) -> Vec<Value> {
    p.stats_actions();
    p.backend
        .server
        .requests()
        .iter()
        .filter(|request| request.url.starts_with("/stats"))
        .map(|request| request.json())
        .flat_map(|body| match body {
            Value::Array(events) => events,
            other => vec![other],
        })
        .filter(|event| event["action"] == action)
        .collect()
}

#[test]
fn finalize_failures_after_the_transfer_send_finish_download_fail() {
    // Checksum mismatch after a complete transfer.
    let p = Plugin::load(json!({ "autoUpdate": false }));
    *p.backend.bundle.lock().unwrap() = web_bundle("v2");
    let url = format!("{}/b.zip", p.backend.server.url);
    p.reject(
        "download",
        json!({ "url": url, "version": "9.9.9", "checksum": sha256(b"wrong") }),
    );
    let finish = stat_events(&p, "finish_download_fail");
    assert_eq!(finish.len(), 1);
    assert_eq!(finish[0]["version_name"], "9.9.9");
    assert_eq!(stat_events(&p, "checksum_fail").len(), 1);
    // The previous Android plugin: checksum_fail, finish_download_fail and download_fail.
    assert_eq!(stat_events(&p, "download_fail").len(), 1);

    // Not a zip: unzip fails.
    let p = Plugin::load(json!({ "autoUpdate": false }));
    let garbage = b"definitely not a zip".to_vec();
    *p.backend.bundle.lock().unwrap() = garbage.clone();
    let url = format!("{}/b.zip", p.backend.server.url);
    p.reject(
        "download",
        json!({ "url": url, "version": "8.8.8", "checksum": sha256(&garbage) }),
    );
    assert_eq!(stat_events(&p, "unzip_fail").len(), 1);
    let finish = stat_events(&p, "finish_download_fail");
    assert_eq!(finish.len(), 1);
    assert_eq!(finish[0]["version_name"], "8.8.8");

    // The transfer itself failed: no finish_download_fail.
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.reject(
        "download",
        json!({ "url": "http://127.0.0.1:1/b.zip", "version": "7.7.7", "checksum": sha256(b"x") }),
    );
    assert_eq!(stat_events(&p, "download_fail").len(), 1);
    assert!(stat_events(&p, "finish_download_fail").is_empty());
}

// ---- shake menu channel switch ----------------------------------------------------------------

fn switch_channel(p: &Plugin, channel: &str) -> Value {
    p.t.call("shakeMenuSwitchChannel", json!({ "channel": channel }))
}

#[test]
fn shake_menu_switch_channel_downloads_and_queues_the_update() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.backend.offer("2.0.0", web_bundle("two"));
    let result = switch_channel(&p, "beta");
    assert_eq!(result["status"], "updateReady", "{result}");
    assert_eq!(result["message"], "Update downloaded! Reload to apply version 2.0.0?");
    assert_eq!(result["version"], "2.0.0");
    let id = result["bundleId"].as_str().unwrap();
    assert_eq!(p.t.call("bundleNext", json!({}))["id"], id);
    let progress: Vec<Value> = p.t.host.hooks_named("shakeMenuProgress");
    assert_eq!(
        progress,
        vec![
            json!({ "message": "Checking for updates..." }),
            json!({ "message": "Downloading update 2.0.0..." }),
        ]
    );
    assert!(p
        .backend
        .server
        .requests()
        .iter()
        .any(|request| request.url.starts_with("/channel_self") && request.json()["channel"] == "beta"));
}

#[test]
fn shake_menu_switch_channel_reports_each_outcome() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    // Already up to date.
    let result = switch_channel(&p, "beta");
    assert_eq!(
        result,
        json!({ "status": "success", "message": "Channel set to beta. Already on latest version." })
    );

    // Blocked.
    *p.backend.latest.lock().unwrap() =
        json!({ "error": "disabled_auto_update", "kind": "blocked", "message": "blocked by policy" });
    let result = switch_channel(&p, "beta");
    assert_eq!(
        result["message"],
        "Channel set to beta. Update check blocked: blocked by policy"
    );
    assert_eq!(result["status"], "error");

    // An update without a version.
    *p.backend.latest.lock().unwrap() = json!({ "url": format!("{}/b.zip", p.backend.server.url) });
    let result = switch_channel(&p, "beta");
    assert_eq!(
        result["message"],
        "Channel set to beta. Update check failed: missing version."
    );

    // Server error.
    *p.backend.latest.lock().unwrap() = json!({ "error": "server_down", "message": "try later" });
    let result = switch_channel(&p, "beta");
    assert_eq!(result["status"], "error");
    assert!(
        result["message"]
            .as_str()
            .unwrap()
            .starts_with("Channel set to beta. Update check failed: "),
        "{result}"
    );

    // Channel refused by the backend.
    *p.backend.channel_reply.lock().unwrap() = (
        400,
        json!({ "error": "channel_not_found", "message": "no such channel" }),
    );
    let result = switch_channel(&p, "nope");
    assert_eq!(result["status"], "error");
    assert!(
        result["message"]
            .as_str()
            .unwrap()
            .starts_with("Failed to set channel: "),
        "{result}"
    );
}

#[test]
fn shake_menu_switch_channel_reports_download_failures() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.backend.offer("2.0.0", web_bundle("two"));
    // The checksum no longer matches what is served.
    *p.backend.bundle.lock().unwrap() = web_bundle("tampered");
    let result = switch_channel(&p, "beta");
    assert_eq!(result["status"], "error");
    assert!(
        result["message"]
            .as_str()
            .unwrap()
            .starts_with("Failed to download update: "),
        "{result}"
    );
    assert!(p.t.call("bundleNext", json!({})).is_null(), "nothing is queued");
}

#[test]
fn apply_bundle_carries_the_ready_generation_script() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.t.install_bundle("abcdefghij", "2.0.0", "pending");
    p.resolve("set", json!({ "id": "abcdefghij" }));
    let hook = p.t.host.hooks_named("applyBundle").last().cloned().unwrap();
    let generation = hook["readyGeneration"].as_i64().unwrap();
    let script = hook["readyScript"].as_str().unwrap();
    assert!(script.starts_with(&format!("(function(){{window.__CAPGO_READY_GEN={generation};")));
    assert!(script.contains("next.loadGeneration=window.__CAPGO_READY_GEN"));
}

// ---- crash-loop breaker -----------------------------------------------------------------------

const CRASH_GUARD: &str = "CapacitorUpdater.crashGuard";

fn crash_guard(t: &TestEngine) -> Value {
    t.kv(CRASH_GUARD)
        .map(|text| serde_json::from_str(&text).expect("crash guard JSON"))
        .unwrap_or(Value::Null)
}

/// What a process that died during `step` of `version` left in the storage: a running step of
/// another process (`attempts` deaths counted before).
fn died_in_step(t: &TestEngine, version: &str, step: &str, id: &str, attempts: u64, background: bool) {
    let guard = json!({ version: {
        "step": step, "id": id, "attempts": attempts, "active": 1, "process": "dead-process",
        "pid": 4242, "background": background, "failed": false,
    } });
    t.host.kv_set(CRASH_GUARD, Some(&guard.to_string()));
}

fn zip_requests(p: &Plugin) -> usize {
    p.backend
        .server
        .requests()
        .iter()
        .filter(|request| request.url.starts_with("/b.zip"))
        .count()
}

/// A download (transfer, verification, extraction) is recorded while it runs, with the app's
/// foreground state, and forgotten when it ends.
#[test]
fn a_download_leaves_a_crash_marker_until_it_ends() {
    let p = Plugin::load(json!({}));
    p.backend.hold_downloads(true);
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.foreground();
    wait_until("the download marker", || !crash_guard(&p.t).is_null());
    let record = crash_guard(&p.t)["2.0.0"].clone();
    let bundles = p.t.call("bundleList", json!({ "raw": true }));
    let id = bundles
        .as_array()
        .unwrap()
        .iter()
        .find(|bundle| bundle["version"] == "2.0.0")
        .map(|bundle| bundle["id"].clone())
        .expect("the downloading record");
    assert_eq!(p.t.call("bundleGet", json!({ "id": id }))["status"], "downloading");
    assert_eq!(record["step"], "download", "{record}");
    assert_eq!(record["id"], id);
    assert_eq!(record["active"], 1);
    assert_eq!(record["attempts"], 0);
    assert_eq!(record["failed"], false);
    assert_eq!(record["background"], false);
    assert!(record["pid"].as_u64().unwrap() > 0);
    assert!(!record["process"].as_str().unwrap().is_empty());
    p.background();
    wait_until("the background flag", || {
        crash_guard(&p.t)["2.0.0"]["background"] == true
    });
    p.t.call("appForeground", json!({}));
    wait_until("the foreground flag", || {
        crash_guard(&p.t)["2.0.0"]["background"] == false
    });
    p.backend.hold_downloads(false);
    wait_until("the end of the download", || crash_guard(&p.t).is_null());
    wait_until("the downloaded bundle", || {
        !p.resolve("getNextBundle", json!({})).is_null()
    });
}

/// Applying a bundle (`set`) is recorded until the reload returns.
#[test]
fn applying_a_bundle_leaves_a_crash_marker_until_the_reload_returns() {
    let p = Plugin::load(json!({ "autoUpdate": false }));
    p.t.install_bundle("bundlebbbb", "2.0.0", "pending");
    let seen: Arc<Mutex<Option<String>>> = Arc::default();
    let (host, record) = (Arc::downgrade(&p.t.host), seen.clone());
    *p.t.host.on_log.lock().unwrap() = Some(Arc::new(move |message: &str| {
        if message.starts_with("Reloading: ") && message.ends_with("bundlebbbb") {
            if let Some(host) = host.upgrade() {
                *record.lock().unwrap() = host.store.lock().unwrap().get(CRASH_GUARD).cloned();
            }
        }
    }));
    p.resolve("set", json!({ "id": "bundlebbbb" }));
    let during: Value = serde_json::from_str(&seen.lock().unwrap().clone().expect("marker during the reload")).unwrap();
    assert_eq!(during["2.0.0"]["step"], "set", "{during}");
    assert_eq!(during["2.0.0"]["id"], "bundlebbbb");
    assert_eq!(during["2.0.0"]["active"], 1);
    assert!(crash_guard(&p.t).is_null(), "{}", crash_guard(&p.t));
    assert_eq!(p.current()["id"], "bundlebbbb");
}

/// One death is counted, the next launch downloads the version again, and the clean end
/// forgets it.
#[test]
fn one_death_during_a_download_is_counted_and_the_download_retried() {
    let t = Plugin::engine();
    died_in_step(&t, "2.0.0", "download", "", 0, false);
    let p = Plugin::launch(t, Backend::start(), json!({}), json!({}));
    p.resolve("notifyAppReady", json!({}));
    let record = crash_guard(&p.t)["2.0.0"].clone();
    assert_eq!(record["attempts"], 1, "{record}");
    assert_eq!(record["active"], 0);
    assert_eq!(record["failed"], false);
    assert_eq!(record["process"], "");
    assert!(stat_events(&p, "download_fail").is_empty());
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.foreground();
    wait_until("the downloaded bundle", || {
        !p.resolve("getNextBundle", json!({})).is_null()
    });
    wait_until("the end of the download", || crash_guard(&p.t).is_null());
}

/// Two deaths in a row during the download of the same version: its record is ERROR, a
/// `download_fail` statistic says "native crash", and the update cycle skips the version until
/// the server offers another one.
#[test]
fn two_deaths_in_a_row_during_a_download_skip_the_version() {
    let t = Plugin::engine();
    t.call(
        "bundleSave",
        json!({ "id": "deadbundl1", "bundle": { "id": "deadbundl1", "version": "2.0.0", "downloaded": "2024-01-01T00:00:00.000Z", "checksum": "", "status": "downloading" } }),
    );
    died_in_step(&t, "2.0.0", "download", "deadbundl1", 1, false);
    let p = Plugin::launch(t, Backend::start(), json!({}), json!({}));
    p.resolve("notifyAppReady", json!({}));
    let record = crash_guard(&p.t)["2.0.0"].clone();
    assert_eq!(record["attempts"], 2, "{record}");
    assert_eq!(record["failed"], true);
    assert_eq!(record["active"], 0);
    assert_eq!(p.t.call("bundleGet", json!({ "id": "deadbundl1" }))["status"], "error");
    let fails = stat_events(&p, "download_fail");
    assert_eq!(fails.len(), 1, "{fails:?}");
    assert_eq!(fails[0]["version_name"], "2.0.0");
    assert_eq!(
        fails[0]["metadata"]["message"],
        "native crash during download (2 in a row)"
    );
    assert_eq!(fails[0]["metadata"]["step"], "download");
    assert_eq!(fails[0]["metadata"]["attempts"], "2");

    p.backend.offer("2.0.0", web_bundle("v2"));
    p.foreground();
    // appReady may come from another thread (it waits for the armed notifyAppReady).
    wait_until("the skipped cycle", || {
        p.events("appReady")
            .iter()
            .any(|ready| ready["status"] == "Latest version crashed the app natively. Aborting update.")
    });
    assert_eq!(p.events("downloadFailed").last().unwrap()["version"], "2.0.0");
    assert_eq!(zip_requests(&p), 0, "the failed version is not downloaded again");
    assert_eq!(p.current()["id"], "builtin");
    assert_eq!(stat_events(&p, "download_fail").len(), 1, "reported once");

    // Another version: downloaded normally, and the failed record is forgotten.
    p.backend.offer("3.0.0", web_bundle("v3"));
    p.background();
    p.foreground();
    wait_until("the downloaded bundle", || {
        p.resolve("getNextBundle", json!({}))["version"] == "3.0.0"
    });
    wait_until("the forgotten record", || crash_guard(&p.t).is_null());
}

/// Two deaths in a row while applying a bundle: the app goes back to the bundle it ran before
/// (no reload: the host applies the path the load returns), the bundle is ERROR, and a
/// `set_fail` statistic says "native crash".
#[test]
fn two_deaths_in_a_row_applying_a_bundle_go_back_to_the_previous_one() {
    let t = Plugin::engine();
    t.install_bundle("bundleaaaa", "1.1.0", "success");
    t.call("bundleSet", json!({ "id": "bundleaaaa" }));
    t.call("bundleSetSuccess", json!({ "id": "bundleaaaa" }));
    t.install_bundle("bundlebbbb", "2.0.0", "pending");
    t.call("bundleSet", json!({ "id": "bundlebbbb" }));
    t.call("bundleSetNext", json!({ "id": "bundlebbbb" }));
    died_in_step(&t, "2.0.0", "set", "bundlebbbb", 1, false);
    let p = Plugin::launch(t, Backend::start(), json!({ "autoUpdate": false }), json!({}));
    assert_eq!(p.current()["id"], "bundleaaaa");
    assert_eq!(p.t.call("bundleGet", json!({ "id": "bundlebbbb" }))["status"], "error");
    assert!(p.resolve("getNextBundle", json!({})).is_null());
    assert_eq!(crash_guard(&p.t)["2.0.0"]["failed"], true);
    let fails = stat_events(&p, "set_fail");
    assert_eq!(fails.len(), 1, "{fails:?}");
    assert_eq!(fails[0]["version_name"], "2.0.0");
    assert_eq!(fails[0]["metadata"]["message"], "native crash during set (2 in a row)");
}

/// Without a fallback bundle the app goes back to the builtin one.
#[test]
fn two_deaths_applying_the_only_bundle_go_back_to_builtin() {
    let t = Plugin::engine();
    t.install_bundle("bundlebbbb", "2.0.0", "pending");
    t.call("bundleSet", json!({ "id": "bundlebbbb" }));
    died_in_step(&t, "2.0.0", "set", "bundlebbbb", 1, false);
    let p = Plugin::launch(t, Backend::start(), json!({ "autoUpdate": false }), json!({}));
    assert_eq!(p.current()["id"], "builtin");
    assert_eq!(p.t.call("bundleGet", json!({ "id": "bundlebbbb" }))["status"], "error");
}

/// Android reports how the previous processes ended: only crashes (crash, native crash, ANR)
/// count, whatever the foreground state.
#[test]
fn only_exits_the_platform_reports_as_crashes_are_counted() {
    for (reason, counted) in [(10, false), (3, false), (2, false), (4, true), (5, true), (6, true)] {
        let t = Plugin::engine();
        died_in_step(&t, "2.0.0", "download", "", 1, true);
        let exits = json!([
            { "pid": 4243, "reason": 5, "timestamp": 2 },
            { "pid": 4242, "reason": reason, "timestamp": 1 },
        ]);
        let p = Plugin::launch(
            t,
            Backend::start(),
            json!({ "autoUpdate": false }),
            json!({ "previousExits": exits }),
        );
        let record = crash_guard(&p.t)["2.0.0"].clone();
        assert_eq!(
            record["attempts"],
            if counted { 2 } else { 1 },
            "reason {reason}: {record}"
        );
        assert_eq!(record["failed"], counted, "reason {reason}");
        assert_eq!(record["active"], 0, "reason {reason}");
    }
}

/// Without a report, a step that ran in the background is not counted (the OS stops
/// background apps; a user closing the app sends it to the background first).
#[test]
fn a_death_in_the_background_without_a_crash_report_is_not_counted() {
    let t = Plugin::engine();
    died_in_step(&t, "2.0.0", "download", "", 1, true);
    let p = Plugin::launch(t, Backend::start(), json!({ "autoUpdate": false }), json!({}));
    let record = crash_guard(&p.t)["2.0.0"].clone();
    assert_eq!(record["attempts"], 1, "{record}");
    assert_eq!(record["failed"], false);
    assert_eq!(record["active"], 0);
}

/// A step still running in this process (another engine of the same process) is not a death.
#[test]
fn a_step_of_a_live_engine_is_not_a_death() {
    let p = Plugin::load(json!({}));
    p.backend.hold_downloads(true);
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.foreground();
    wait_until("the download marker", || !crash_guard(&p.t).is_null());
    // Another engine of this process loads the plugin on the same storage.
    let engine = p.relaunch();
    let record = crash_guard(&p.t)["2.0.0"].clone();
    assert_eq!(record["active"], 1, "{record}");
    assert_eq!(record["attempts"], 0);
    drop(engine);
    p.backend.hold_downloads(false);
    wait_until("the end of the download", || crash_guard(&p.t).is_null());
}

#[test]
fn background_cold_launch_defers_rollback_and_session_foreground_until_real_foreground() {
    let t = Plugin::engine();
    t.install_bundle("pending001", "2.0.0", "pending");
    t.call("bundleSet", json!({ "id": "pending001" }));
    let p = Plugin::launch(
        t,
        Backend::start(),
        json!({ "autoUpdate": false, "appReadyTimeout": 1000 }),
        json!({ "inBackground": true, "trackUncleanExits": true }),
    );
    assert_eq!(
        p.t.kv("CapacitorUpdater.appSessionForeground").as_deref(),
        Some("false")
    );

    // A second launch after a background-only launch must not report unclean_foreground_exit.
    let second = AbiEngine::new(
        p.t.host.clone(),
        &json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "16",
            "deviceId": "device-bg-check",
            "builtinServerPath": "",
            "bundleRoot": p.t.root().join("versions").to_string_lossy(),
            "storageRoot": p.t.root().to_string_lossy(),
            "cacheDir": p.t.root().join("cache/capgo_downloads").to_string_lossy(),
        }),
    )
    .unwrap();
    second
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "httpsOnly": false,
                    "statsUrl": format!("{}/stats", p.backend.server.url),
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": p.t.root().join("nobackup").to_string_lossy(),
                    "inBackground": true,
                    "trackUncleanExits": true,
                },
            }),
        )
        .unwrap();
    second.wait_for_cleanup_for_tests();
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        second.flush_stats();
        if second.pending_stats_count() == 0 || Instant::now() > deadline {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(
        !p.stats_actions().iter().any(|action| action == "app_crash"),
        "background-only launch must not report app_crash"
    );

    // Reloading while still in background arms a deferred readiness check that must not roll back.
    p.resolve("reload", json!({}));
    let deadline = Instant::now() + Duration::from_secs(3);
    while !p
        .t
        .host
        .logs
        .lock()
        .unwrap()
        .iter()
        .any(|(_, msg)| msg.contains("App is in background, notifyAppReady check deferred"))
    {
        assert!(Instant::now() < deadline, "deferred background check log missing");
        std::thread::sleep(Duration::from_millis(20));
    }
    assert_eq!(p.current()["id"], "pending001");

    // The first real appForeground must not be deduplicated; it marks session foreground and rolls back.
    let fg_reply = p.t.call("appForeground", json!({}));
    assert!(
        fg_reply.get("duplicate").is_none(),
        "first real appForeground was deduplicated: {fg_reply}"
    );
    assert_eq!(p.t.kv("CapacitorUpdater.appSessionForeground").as_deref(), Some("true"));
    let deadline = Instant::now() + Duration::from_secs(4);
    while p.current()["id"] != "builtin" {
        assert!(
            Instant::now() < deadline,
            "pending bundle did not roll back after real foreground"
        );
        std::thread::sleep(Duration::from_millis(20));
    }
}

#[test]
fn foreground_return_aborts_pending_background_install() {
    use capgo_updater_core::host::{Host, LogLevel, MemoryHost};
    use std::sync::atomic::{AtomicUsize, Ordering};

    struct BgPauseHost {
        inner: MemoryHost,
        begin_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        release_rx: Mutex<Option<std::sync::mpsc::Receiver<()>>>,
        end_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        apply_calls: AtomicUsize,
    }

    impl Host for BgPauseHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" {
                self.apply_calls.fetch_add(1, Ordering::SeqCst);
                return Some(json!({ "ok": true }));
            }
            if name == "backgroundTask" && payload["name"] == "CapgoInstallNext" {
                if payload["action"] == "begin" {
                    if let Some(tx) = self.begin_tx.lock().unwrap().take() {
                        let _ = tx.send(());
                    }
                    if let Some(rx) = self.release_rx.lock().unwrap().take() {
                        let _ = rx.recv_timeout(Duration::from_secs(5));
                    }
                } else if payload["action"] == "end" {
                    if let Some(tx) = self.end_tx.lock().unwrap().take() {
                        let _ = tx.send(());
                    }
                }
            }
            self.inner.hook(name, payload)
        }
    }

    let dir = tempfile::tempdir().unwrap();
    let (begin_tx, begin_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel();
    let (end_tx, end_rx) = std::sync::mpsc::channel();
    let host = Arc::new(BgPauseHost {
        inner: MemoryHost::default(),
        begin_tx: Mutex::new(Some(begin_tx)),
        release_rx: Mutex::new(Some(release_rx)),
        end_tx: Mutex::new(Some(end_tx)),
        apply_calls: AtomicUsize::new(0),
    });
    let engine = AbiEngine::new(
        host.clone(),
        &json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "16",
            "deviceId": "device-bg-abort",
            "builtinServerPath": "",
            "bundleRoot": dir.path().join("versions").to_string_lossy(),
            "storageRoot": dir.path().to_string_lossy(),
            "cacheDir": dir.path().join("cache/capgo_downloads").to_string_lossy(),
        }),
    )
    .unwrap();
    engine
        .call(
            "pluginLoad",
            &json!({
                "config": { "autoUpdate": false, "httpsOnly": false, "statsUrl": "" },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": dir.path().join("nobackup").to_string_lossy(),
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();
    let bdir = dir.path().join("versions").join("queued0001");
    std::fs::create_dir_all(&bdir).unwrap();
    std::fs::write(bdir.join("index.html"), b"<html>queued</html>").unwrap();
    engine
        .call(
            "bundleSave",
            &json!({
                "id": "queued0001",
                "bundle": {
                    "id": "queued0001",
                    "version": "1.5.0",
                    "downloaded": "2026-01-01T00:00:00.000Z",
                    "checksum": "",
                    "status": "pending",
                }
            }),
        )
        .unwrap();
    engine
        .call(
            "pluginMethod",
            &json!({ "name": "next", "args": { "id": "queued0001" } }),
        )
        .unwrap();
    engine
        .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
        .unwrap();

    engine.call("appBackground", &json!({})).unwrap();
    begin_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    // Returning to foreground clears in_background synchronously before background_work installs.
    engine.call("appForeground", &json!({})).unwrap();
    let _ = release_tx.send(());
    end_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    let deadline = Instant::now() + Duration::from_secs(5);
    while host.inner.events_named("appReady").is_empty() {
        assert!(Instant::now() < deadline, "appForeground did not finish");
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(host.apply_calls.load(Ordering::SeqCst), 0);
    assert_eq!(engine.call("bundleCurrent", &json!({})).unwrap()["id"], "builtin");
    assert_eq!(engine.call("bundleNext", &json!({})).unwrap()["id"], "queued0001");
}

#[test]
fn detach_unblocks_waiting_in_process_download_and_skips_install() {
    use capgo_updater_core::host::MemoryHost;

    let bundle = web_bundle("detach-wait");
    let checksum = sha256(&bundle);
    let (started_tx, started_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
    let started_tx = Arc::new(Mutex::new(Some(started_tx)));
    let release_rx = Arc::new(Mutex::new(Some(release_rx)));
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_clone = url_holder.clone();
    let checksum_clone = checksum.clone();
    let served = bundle.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": "9.2.0",
                "url": format!("{}/b.zip", url_holder_clone.lock().unwrap()),
                "checksum": checksum_clone,
            }),
        ),
        "/b.zip" => {
            if let Some(tx) = started_tx.lock().unwrap().take() {
                let _ = tx.send(());
            }
            if let Some(rx) = release_rx.lock().unwrap().take() {
                let _ = rx.recv_timeout(Duration::from_secs(10));
            }
            (200, vec![], served.clone())
        }
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    let shared_host = Arc::new(MemoryHost::default());
    shared_host.reply_to_hook("applyBundle", json!({ "ok": true }));
    shared_host.reply_to_hook("canApplyHeadless", json!({ "allowed": false }));
    let storage_dir = tempfile::tempdir().unwrap();
    let root = storage_dir.path();
    let make_engine = || {
        AbiEngine::new(
            shared_host.clone(),
            &json!({
                "platform": "android",
                "appId": "app.capgo.test",
                "pluginVersion": "9.1.9",
                "versionBuild": "1.0.0",
                "versionCode": "20",
                "versionOs": "15",
                "deviceId": "device-detach",
                "bundleRoot": root.join("versions").to_string_lossy(),
                "storageRoot": root.to_string_lossy(),
                "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
            }),
        )
        .unwrap()
    };

    let headless = make_engine();
    let headless_handle = {
        let engine = headless.clone();
        let update_url = format!("{}/updates", server.url);
        std::thread::spawn(move || {
            engine.call(
                "headlessUpdateCheck",
                &json!({
                    "config": {
                        "autoUpdate": "atBackground",
                        "httpsOnly": false,
                        "updateUrl": update_url,
                        "statsUrl": "",
                    },
                    "native": { "versionName": "1.0.0", "versionCode": "20" },
                    "applyCurrent": true,
                }),
            )
        })
    };
    started_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    let foreground = make_engine();
    foreground
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": "always",
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", server.url),
                    "statsUrl": "",
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "20",
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                },
            }),
        )
        .unwrap();
    foreground.wait_for_cleanup_for_tests();
    foreground
        .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
        .unwrap();
    foreground.call("appForeground", &json!({})).unwrap();

    let wait_deadline = Instant::now() + Duration::from_secs(5);
    while !shared_host
        .logs
        .lock()
        .unwrap()
        .iter()
        .any(|(_, msg)| msg.contains("already running in-process, waiting for it"))
    {
        assert!(Instant::now() < wait_deadline, "foreground did not start waiting");
        std::thread::sleep(Duration::from_millis(10));
    }

    let detach_start = Instant::now();
    foreground.call("detachScheduledDownloads", &json!({})).unwrap();
    let detach_deadline = Instant::now() + Duration::from_secs(2);
    while !shared_host.hooks.lock().unwrap().iter().any(|(name, payload)| {
        name == "backgroundTask" && payload["name"] == "Finish Download Tasks" && payload["action"] == "end"
    }) {
        assert!(
            Instant::now() < detach_deadline,
            "detached engine did not abort waiting cycle promptly"
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    assert!(detach_start.elapsed() < Duration::from_secs(2));

    let _ = release_tx.send(());
    let headless_result = headless_handle.join().unwrap().unwrap();
    assert_eq!(headless_result["status"], "updated", "{headless_result}");
    assert_eq!(headless_result["applied"], false, "{headless_result}");

    assert!(shared_host.hooks_named("applyBundle").is_empty());
    assert!(shared_host.events_named("appReady").is_empty());
    assert_eq!(foreground.call("bundleCurrent", &json!({})).unwrap()["id"], "builtin");
}

#[test]
fn background_before_queued_foreground_task_keeps_background_state_and_installs_next() {
    use capgo_updater_core::host::{Host, LogLevel, MemoryHost};
    use std::sync::atomic::{AtomicUsize, Ordering};

    struct PauseFirstBackgroundEndHost {
        inner: MemoryHost,
        end_count: AtomicUsize,
        pause_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        release_rx: Mutex<Option<std::sync::mpsc::Receiver<()>>>,
        second_end_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
    }

    impl Host for PauseFirstBackgroundEndHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" {
                return Some(json!({ "ok": true }));
            }
            if name == "backgroundTask" && payload["name"] == "CapgoInstallNext" && payload["action"] == "end" {
                let count = self.end_count.fetch_add(1, Ordering::SeqCst) + 1;
                if count == 1 {
                    if let Some(tx) = self.pause_tx.lock().unwrap().take() {
                        let _ = tx.send(());
                    }
                    if let Some(rx) = self.release_rx.lock().unwrap().take() {
                        let _ = rx.recv_timeout(Duration::from_secs(5));
                    }
                } else if count == 2 {
                    if let Some(tx) = self.second_end_tx.lock().unwrap().take() {
                        let _ = tx.send(());
                    }
                }
            }
            self.inner.hook(name, payload)
        }
    }

    let dir = tempfile::tempdir().unwrap();
    let (pause_tx, pause_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel();
    let (second_end_tx, second_end_rx) = std::sync::mpsc::channel();
    let host = Arc::new(PauseFirstBackgroundEndHost {
        inner: MemoryHost::default(),
        end_count: AtomicUsize::new(0),
        pause_tx: Mutex::new(Some(pause_tx)),
        release_rx: Mutex::new(Some(release_rx)),
        second_end_tx: Mutex::new(Some(second_end_tx)),
    });
    let engine = AbiEngine::new(
        host.clone(),
        &json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "16",
            "deviceId": "device-fg-bg-race",
            "builtinServerPath": "",
            "bundleRoot": dir.path().join("versions").to_string_lossy(),
            "storageRoot": dir.path().to_string_lossy(),
            "cacheDir": dir.path().join("cache/capgo_downloads").to_string_lossy(),
        }),
    )
    .unwrap();
    engine
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "appReadyTimeout": 1000,
                    "httpsOnly": false,
                    "statsUrl": "",
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": dir.path().join("nobackup").to_string_lossy(),
                    "trackUncleanExits": true,
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();
    engine
        .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
        .unwrap();

    // Park the lifecycle thread at the end of background_work #1 (with no next bundle).
    engine.call("appBackground", &json!({})).unwrap();
    pause_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    let bdir = dir.path().join("versions").join("queued0001");
    std::fs::create_dir_all(&bdir).unwrap();
    std::fs::write(bdir.join("index.html"), b"<html>queued</html>").unwrap();
    engine
        .call(
            "bundleSave",
            &json!({
                "id": "queued0001",
                "bundle": {
                    "id": "queued0001",
                    "version": "1.5.0",
                    "downloaded": "2026-01-01T00:00:00.000Z",
                    "checksum": "",
                    "status": "pending",
                }
            }),
        )
        .unwrap();
    engine
        .call(
            "pluginMethod",
            &json!({ "name": "next", "args": { "id": "queued0001" } }),
        )
        .unwrap();

    // Queue app_moved_to_foreground behind paused task #1, then immediately return to background.
    engine.call("appForeground", &json!({})).unwrap();
    engine.call("appBackground", &json!({})).unwrap();
    let _ = release_tx.send(());
    second_end_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    assert_eq!(
        host.inner
            .kv_get("CapacitorUpdater.appSessionForeground", None)
            .as_deref(),
        Some("false")
    );
    assert_eq!(engine.call("bundleCurrent", &json!({})).unwrap()["id"], "queued0001");
    assert!(engine.call("bundleNext", &json!({})).unwrap().is_null());

    let logs = host.inner.logs.lock().unwrap();
    let fg_idx = logs
        .iter()
        .position(|(_, msg)| msg.contains("Auto update is disabled"))
        .expect("delayed app_moved_to_foreground log missing");
    let bg2_idx = logs
        .iter()
        .enumerate()
        .filter(|(_, (_, msg))| msg.contains("Checking for pending update"))
        .nth(1)
        .map(|(idx, _)| idx)
        .expect("second background_work log missing");
    assert!(
        fg_idx < bg2_idx,
        "expected foreground task ({fg_idx}) before bg2 ({bg2_idx})"
    );
    assert!(
        !logs[fg_idx..bg2_idx].iter().any(|(_, msg)| msg.contains("Wait for ")),
        "delayed app_moved_to_foreground must not arm check_app_ready while backgrounded: {:?}",
        &logs[fg_idx..bg2_idx]
    );
}

#[test]
fn failed_direct_update_reload_does_not_overwrite_concurrent_set_bundle() {
    use capgo_updater_core::host::{Host, LogLevel, MemoryHost};

    struct ConcurrentSetHost {
        inner: MemoryHost,
        apply_paths: Mutex<Vec<String>>,
        direct_apply_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        chosen_apply_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
    }

    impl Host for ConcurrentSetHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "cleartextPermitted" {
                return Some(json!({ "permitted": true }));
            }
            if name == "applyBundle" {
                let path = payload["path"].as_str().unwrap_or_default().to_string();
                let is_chosen = path.ends_with("chosen0002");
                self.apply_paths.lock().unwrap().push(path);
                if is_chosen {
                    if let Some(tx) = self.chosen_apply_tx.lock().unwrap().take() {
                        let _ = tx.send(());
                    }
                } else if let Some(tx) = self.direct_apply_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                }
                return Some(json!({ "ok": true, "guard": false }));
            }
            self.inner.hook(name, payload)
        }
    }

    let bundle = web_bundle("direct-superseded");
    let checksum = sha256(&bundle);
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_clone = url_holder.clone();
    let checksum_clone = checksum.clone();
    let served = bundle.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": "2.0.0",
                "url": format!("{}/b.zip", url_holder_clone.lock().unwrap()),
                "checksum": checksum_clone,
            }),
        ),
        "/b.zip" => (200, vec![], served.clone()),
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    let dir = tempfile::tempdir().unwrap();
    let (direct_apply_tx, direct_apply_rx) = std::sync::mpsc::channel();
    let (chosen_apply_tx, chosen_apply_rx) = std::sync::mpsc::channel();
    let host = Arc::new(ConcurrentSetHost {
        inner: MemoryHost::default(),
        apply_paths: Mutex::new(Vec::new()),
        direct_apply_tx: Mutex::new(Some(direct_apply_tx)),
        chosen_apply_tx: Mutex::new(Some(chosen_apply_tx)),
    });
    let engine = AbiEngine::new(
        host.clone(),
        &json!({
            "platform": "android",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "14",
            "deviceId": "device-active-gen",
            "builtinServerPath": "public",
            "bundleRoot": dir.path().join("versions").to_string_lossy(),
            "storageRoot": dir.path().to_string_lossy(),
            "cacheDir": dir.path().join("cache/capgo_downloads").to_string_lossy(),
        }),
    )
    .unwrap();
    engine
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": "always",
                    "appReadyTimeout": 1500,
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", server.url),
                    "statsUrl": "",
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "reloadWaitsForAppReady": true,
                    "noBackupDir": dir.path().join("nobackup").to_string_lossy(),
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();
    let bdir = dir.path().join("versions").join("chosen0002");
    std::fs::create_dir_all(&bdir).unwrap();
    std::fs::write(bdir.join("index.html"), b"<html>chosen</html>").unwrap();
    engine
        .call(
            "bundleSave",
            &json!({
                "id": "chosen0002",
                "bundle": {
                    "id": "chosen0002",
                    "version": "1.6.0",
                    "downloaded": "2026-01-01T00:00:00.000Z",
                    "checksum": "",
                    "status": "pending",
                }
            }),
        )
        .unwrap();
    engine
        .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
        .unwrap();
    engine.call("appForeground", &json!({})).unwrap();

    // Wait for the direct update to enter reload_app() and start waiting for notifyAppReady.
    direct_apply_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    let deadline = Instant::now() + Duration::from_secs(5);
    while host.inner.events_named("appReloaded").is_empty() {
        assert!(Instant::now() < deadline, "direct update did not emit appReloaded");
        std::thread::sleep(Duration::from_millis(10));
    }

    // Wait briefly so set()'s readiness timer outlives direct update's wait_for_app_ready timeout
    // (and cancels direct update's check_revert timer), while still running during the wait.
    std::thread::sleep(Duration::from_millis(500));
    let set_engine = engine.clone();
    let set_handle = std::thread::spawn(move || {
        set_engine.call(
            "pluginMethod",
            &json!({ "name": "set", "args": { "id": "chosen0002" } }),
        )
    });
    chosen_apply_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    let reload_deadline = Instant::now() + Duration::from_secs(5);
    while host.inner.events_named("appReloaded").len() < 2 {
        assert!(Instant::now() < reload_deadline, "set() did not emit appReloaded");
        std::thread::sleep(Duration::from_millis(10));
    }

    // Let direct update's wait_for_app_ready time out and confirm it skips restore.
    let timeout_deadline = Instant::now() + Duration::from_secs(5);
    while !host.inner.hooks.lock().unwrap().iter().any(|(name, payload)| {
        name == "backgroundTask" && payload["name"] == "Finish Download Tasks" && payload["action"] == "end"
    }) {
        assert!(Instant::now() < timeout_deadline, "direct update did not finish");
        std::thread::sleep(Duration::from_millis(10));
    }
    assert!(
        host.inner
            .logs
            .lock()
            .unwrap()
            .iter()
            .any(|(_, msg)| msg.contains("Direct update reload superseded by a newer bundle activation")),
        "expected superseded restore log: {:?}",
        host.inner.logs.lock().unwrap()
    );

    // Confirm chosen0002 before its own timer fires and verify no 3rd applyBundle call occurred.
    engine
        .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
        .unwrap();
    let set_res = set_handle.join().unwrap().unwrap();
    assert!(set_res.get("resolve").is_some(), "set() rejected: {set_res}");

    let apply_paths = host.apply_paths.lock().unwrap();
    assert_eq!(apply_paths.len(), 2, "unexpected applyBundle calls: {apply_paths:?}");
    assert!(apply_paths[1].ends_with("chosen0002"), "{apply_paths:?}");
    let current = engine.call("bundleCurrent", &json!({})).unwrap();
    assert_eq!(current["id"], "chosen0002");
    assert_eq!(current["bundle"]["status"], "success");
}

#[test]
fn watchdog_fallback_reset_superseded_by_set_does_not_fall_through_to_builtin() {
    use capgo_updater_core::host::{Host, LogLevel, MemoryHost};

    struct FallbackResetHost {
        inner: MemoryHost,
        apply_paths: Mutex<Vec<String>>,
        fallback_apply_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        newer_apply_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
    }

    impl Host for FallbackResetHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" {
                let path = payload["path"].as_str().unwrap_or_default().to_string();
                self.apply_paths.lock().unwrap().push(path.clone());
                if path.ends_with("fallback01") {
                    if let Some(tx) = self.fallback_apply_tx.lock().unwrap().take() {
                        let _ = tx.send(());
                    }
                } else if path.ends_with("newer00001") {
                    if let Some(tx) = self.newer_apply_tx.lock().unwrap().take() {
                        let _ = tx.send(());
                    }
                }
                return Some(json!({ "ok": true, "guard": false }));
            }
            self.inner.hook(name, payload)
        }
    }

    let dir = tempfile::tempdir().unwrap();
    let (fallback_apply_tx, fallback_apply_rx) = std::sync::mpsc::channel();
    let (newer_apply_tx, newer_apply_rx) = std::sync::mpsc::channel();
    let host = Arc::new(FallbackResetHost {
        inner: MemoryHost::default(),
        apply_paths: Mutex::new(Vec::new()),
        fallback_apply_tx: Mutex::new(Some(fallback_apply_tx)),
        newer_apply_tx: Mutex::new(Some(newer_apply_tx)),
    });
    let engine = AbiEngine::new(
        host.clone(),
        &json!({
            "platform": "android",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "14",
            "deviceId": "device-g1",
            "builtinServerPath": "public",
            "bundleRoot": dir.path().join("versions").to_string_lossy(),
            "storageRoot": dir.path().to_string_lossy(),
            "cacheDir": dir.path().join("cache/capgo_downloads").to_string_lossy(),
        }),
    )
    .unwrap();
    engine
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "appReadyTimeout": 1500,
                    "httpsOnly": false,
                    "statsUrl": "",
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "reloadWaitsForAppReady": true,
                    "noBackupDir": dir.path().join("nobackup").to_string_lossy(),
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();
    for (id, ver) in [
        ("fallback01", "1.5.0"),
        ("broken0001", "2.0.0"),
        ("newer00001", "2.1.0"),
    ] {
        let bdir = dir.path().join("versions").join(id);
        std::fs::create_dir_all(&bdir).unwrap();
        std::fs::write(bdir.join("index.html"), b"<html>ok</html>").unwrap();
        engine
            .call(
                "bundleSave",
                &json!({
                    "id": id,
                    "bundle": {
                        "id": id,
                        "version": ver,
                        "downloaded": "2026-01-01T00:00:00.000Z",
                        "checksum": "",
                        "status": "pending",
                    }
                }),
            )
            .unwrap();
    }
    // Establish fallback01 as the last successful bundle (pastVersion), then activate broken0001.
    engine.call("bundleSet", &json!({ "id": "fallback01" })).unwrap();
    engine
        .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
        .unwrap();
    engine.call("bundleSet", &json!({ "id": "broken0001" })).unwrap();
    engine.call("appForeground", &json!({})).unwrap();

    // Wait for watchdog timeout on broken0001 to enter perform_reset(true, false, true) -> fallback01 reload.
    fallback_apply_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    let deadline = Instant::now() + Duration::from_secs(5);
    while host.inner.events_named("appReloaded").is_empty() {
        assert!(Instant::now() < deadline, "watchdog fallback did not emit appReloaded");
        std::thread::sleep(Duration::from_millis(10));
    }

    // Activate newer00001 while watchdog fallback wait_for_app_ready is running (cancelling watchdog's timer).
    std::thread::sleep(Duration::from_millis(500));
    let set_engine = engine.clone();
    let set_handle = std::thread::spawn(move || {
        set_engine.call(
            "pluginMethod",
            &json!({ "name": "set", "args": { "id": "newer00001" } }),
        )
    });
    newer_apply_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    let reload_deadline = Instant::now() + Duration::from_secs(5);
    while host.inner.events_named("appReloaded").len() < 2 {
        assert!(Instant::now() < reload_deadline, "set() did not emit appReloaded");
        std::thread::sleep(Duration::from_millis(10));
    }

    // Wait for watchdog fallback wait_for_app_ready to time out and bail out without resetting to builtin.
    let superseded_deadline = Instant::now() + Duration::from_secs(5);
    while !host
        .inner
        .logs
        .lock()
        .unwrap()
        .iter()
        .any(|(_, msg)| msg.contains("Reset to fallback bundle superseded by a newer bundle activation"))
    {
        assert!(
            Instant::now() < superseded_deadline,
            "expected fallback superseded log: {:?}",
            host.inner.logs.lock().unwrap()
        );
        std::thread::sleep(Duration::from_millis(10));
    }

    engine
        .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
        .unwrap();
    let set_res = set_handle.join().unwrap().unwrap();
    assert!(set_res.get("resolve").is_some(), "set() rejected: {set_res}");

    let apply_paths = host.apply_paths.lock().unwrap();
    assert_eq!(apply_paths.len(), 2, "unexpected applyBundle calls: {apply_paths:?}");
    assert!(apply_paths[0].ends_with("fallback01"), "{apply_paths:?}");
    assert!(apply_paths[1].ends_with("newer00001"), "{apply_paths:?}");
    assert!(
        !host
            .inner
            .logs
            .lock()
            .unwrap()
            .iter()
            .any(|(_, msg)| msg.contains("Resetting to builtin version")),
        "watchdog must not fall through to builtin reset"
    );
    let current = engine.call("bundleCurrent", &json!({})).unwrap();
    assert_eq!(current["id"], "newer00001");
    assert_eq!(current["bundle"]["status"], "success");
}

#[test]
fn stale_check_app_ready_timer_skips_rollback_while_new_set_is_in_apply_bundle() {
    use capgo_updater_core::host::{Host, LogLevel, MemoryHost};

    struct BlockingApplyHost {
        inner: MemoryHost,
        in_apply_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        release_apply_rx: Mutex<Option<std::sync::mpsc::Receiver<()>>>,
    }

    impl Host for BlockingApplyHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" {
                let path = payload["path"].as_str().unwrap_or_default();
                if path.ends_with("new0000002") {
                    if let Some(tx) = self.in_apply_tx.lock().unwrap().take() {
                        let _ = tx.send(());
                    }
                    if let Some(rx) = self.release_apply_rx.lock().unwrap().take() {
                        let _ = rx.recv_timeout(Duration::from_secs(5));
                    }
                }
                return Some(json!({ "ok": true, "guard": false }));
            }
            self.inner.hook(name, payload)
        }
    }

    let dir = tempfile::tempdir().unwrap();
    let (in_apply_tx, in_apply_rx) = std::sync::mpsc::channel();
    let (release_apply_tx, release_apply_rx) = std::sync::mpsc::channel();
    let host = Arc::new(BlockingApplyHost {
        inner: MemoryHost::default(),
        in_apply_tx: Mutex::new(Some(in_apply_tx)),
        release_apply_rx: Mutex::new(Some(release_apply_rx)),
    });
    let engine = AbiEngine::new(
        host.clone(),
        &json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "16",
            "deviceId": "device-g2",
            "builtinServerPath": "",
            "bundleRoot": dir.path().join("versions").to_string_lossy(),
            "storageRoot": dir.path().to_string_lossy(),
            "cacheDir": dir.path().join("cache/capgo_downloads").to_string_lossy(),
        }),
    )
    .unwrap();
    engine
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "appReadyTimeout": 1000,
                    "httpsOnly": false,
                    "statsUrl": "",
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": dir.path().join("nobackup").to_string_lossy(),
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();
    for (id, ver) in [("old0000001", "1.5.0"), ("new0000002", "2.0.0")] {
        let bdir = dir.path().join("versions").join(id);
        std::fs::create_dir_all(&bdir).unwrap();
        std::fs::write(bdir.join("index.html"), b"<html>ok</html>").unwrap();
        engine
            .call(
                "bundleSave",
                &json!({
                    "id": id,
                    "bundle": {
                        "id": id,
                        "version": ver,
                        "downloaded": "2026-01-01T00:00:00.000Z",
                        "checksum": "",
                        "status": "pending",
                    }
                }),
            )
            .unwrap();
    }
    engine.call("bundleSet", &json!({ "id": "old0000001" })).unwrap();
    engine.call("appForeground", &json!({})).unwrap();
    let armed_deadline = Instant::now() + Duration::from_secs(5);
    while !host
        .inner
        .logs
        .lock()
        .unwrap()
        .iter()
        .any(|(_, msg)| msg.contains("Wait for 1000 ms, then check for notifyAppReady"))
    {
        assert!(
            Instant::now() < armed_deadline,
            "appForeground did not arm check_app_ready timer"
        );
        std::thread::sleep(Duration::from_millis(10));
    }

    // Start set(new0000002) and hold it inside applyBundle before set() re-arms check_app_ready.
    let set_engine = engine.clone();
    let set_handle = std::thread::spawn(move || {
        set_engine.call(
            "pluginMethod",
            &json!({ "name": "set", "args": { "id": "new0000002" } }),
        )
    });
    in_apply_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    // Wait for old0000001's 1s timer to wake up and skip because active_bundle_generation changed.
    let skip_deadline = Instant::now() + Duration::from_secs(5);
    while !host.inner.logs.lock().unwrap().iter().any(|(_, msg)| {
        msg.contains("Active bundle changed before notifyAppReady check fired, skipping stale rollback")
    }) {
        assert!(
            Instant::now() < skip_deadline,
            "expected stale check_app_ready skip log: {:?}",
            host.inner.logs.lock().unwrap()
        );
        std::thread::sleep(Duration::from_millis(10));
    }

    let _ = release_apply_tx.send(());
    let set_res = set_handle.join().unwrap().unwrap();
    assert!(set_res.get("resolve").is_some(), "set() rejected: {set_res}");
    engine
        .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
        .unwrap();

    let current = engine.call("bundleCurrent", &json!({})).unwrap();
    assert_eq!(current["id"], "new0000002");
    assert_eq!(current["bundle"]["status"], "success");
    assert_eq!(
        engine.call("bundleGet", &json!({ "id": "new0000002" })).unwrap()["status"],
        "success"
    );
    assert!(host.inner.events_named("updateFailed").is_empty());
}

#[test]
fn restored_unconfirmed_bundle_rearms_check_app_ready_and_rolls_back() {
    use capgo_updater_core::host::{Host, LogLevel, MemoryHost};

    struct FailNextApplyHost {
        inner: MemoryHost,
    }

    impl Host for FailNextApplyHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" {
                let path = payload["path"].as_str().unwrap_or_default();
                let ok = !path.ends_with("nextfailed01");
                return Some(json!({ "ok": ok, "guard": false }));
            }
            self.inner.hook(name, payload)
        }
    }

    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(FailNextApplyHost {
        inner: MemoryHost::default(),
    });
    let engine = AbiEngine::new(
        host.clone(),
        &json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "16",
            "deviceId": "device-h1",
            "builtinServerPath": "",
            "bundleRoot": dir.path().join("versions").to_string_lossy(),
            "storageRoot": dir.path().to_string_lossy(),
            "cacheDir": dir.path().join("cache/capgo_downloads").to_string_lossy(),
        }),
    )
    .unwrap();
    engine
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "appReadyTimeout": 1000,
                    "httpsOnly": false,
                    "statsUrl": "",
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": dir.path().join("nobackup").to_string_lossy(),
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();
    for (id, ver) in [("unconfirmed1", "1.5.0"), ("nextfailed01", "2.0.0")] {
        let bdir = dir.path().join("versions").join(id);
        std::fs::create_dir_all(&bdir).unwrap();
        std::fs::write(bdir.join("index.html"), b"<html>ok</html>").unwrap();
        engine
            .call(
                "bundleSave",
                &json!({
                    "id": id,
                    "bundle": {
                        "id": id,
                        "version": ver,
                        "downloaded": "2026-01-01T00:00:00.000Z",
                        "checksum": "",
                        "status": "pending",
                    }
                }),
            )
            .unwrap();
    }
    engine.call("bundleSet", &json!({ "id": "unconfirmed1" })).unwrap();
    engine
        .call(
            "pluginMethod",
            &json!({ "name": "next", "args": { "id": "nextfailed01" } }),
        )
        .unwrap();

    let reload_res = engine
        .call("pluginMethod", &json!({ "name": "reload", "args": {} }))
        .unwrap();
    assert!(
        reload_res.get("reject").is_some(),
        "expected reload rejection: {reload_res}"
    );
    assert_eq!(engine.call("bundleCurrent", &json!({})).unwrap()["id"], "unconfirmed1");

    // Without calling notifyAppReady, the re-armed check_app_ready timer rolls unconfirmed1 back to builtin.
    let deadline = Instant::now() + Duration::from_secs(4);
    while engine.call("bundleCurrent", &json!({})).unwrap()["id"] != "builtin" {
        assert!(
            Instant::now() < deadline,
            "restored unconfirmed1 bundle did not roll back: {:?}",
            host.inner.logs.lock().unwrap()
        );
        std::thread::sleep(Duration::from_millis(20));
    }
    let failed = host.inner.events_named("updateFailed");
    assert_eq!(failed.len(), 1, "{failed:?}");
    assert_eq!(failed[0]["bundle"]["id"], "unconfirmed1");
}

#[test]
fn background_splash_does_not_consume_at_install_direct_update() {
    let p = Plugin::load(json!({ "autoUpdate": "atInstall", "autoSplashscreen": true }));
    p.backend.offer("2.0.0", web_bundle("at-install-bg-splash"));
    p.background();
    assert!(
        p.t.host
            .hooks_named("splash")
            .iter()
            .any(|payload| payload["action"] == "show"),
        "expected splash show hook on background: {:?}",
        p.t.host.hooks_named("splash")
    );
    p.foreground();
    assert_eq!(p.wait_for_event("set", 1)[0]["bundle"]["version"], "2.0.0");
    assert_eq!(p.current()["version"], "2.0.0");
}

#[test]
fn background_splash_does_not_arm_timeout_while_backgrounded() {
    let p = Plugin::load(json!({
        "autoUpdate": "always",
        "autoSplashscreen": true,
        "autoSplashscreenTimeout": 100,
    }));
    p.foreground();
    p.wait_for_event("appReady", 1);
    let deadline = Instant::now() + Duration::from_secs(5);
    while p
        .t
        .host
        .hooks_named("backgroundTask")
        .iter()
        .filter(|h| h["name"] == "Finish Download Tasks" && h["action"] == "end")
        .count()
        < 1
    {
        assert!(Instant::now() < deadline, "initial update cycle did not finish");
        std::thread::sleep(Duration::from_millis(10));
    }

    let shows_before =
        p.t.host
            .hooks_named("splash")
            .iter()
            .filter(|payload| payload["action"] == "show")
            .count();
    let hides_before =
        p.t.host
            .hooks_named("splash")
            .iter()
            .filter(|payload| payload["action"] == "hide")
            .count();

    p.background();
    std::thread::sleep(Duration::from_millis(250));

    let splash_hooks = p.t.host.hooks_named("splash");
    let shows_after = splash_hooks
        .iter()
        .filter(|payload| payload["action"] == "show")
        .count();
    let hides_after = splash_hooks
        .iter()
        .filter(|payload| payload["action"] == "hide")
        .count();
    assert!(
        shows_after > shows_before,
        "expected splash show on background: before={shows_before}, after={shows_after}, hooks={splash_hooks:?}"
    );
    assert_eq!(
        hides_after, hides_before,
        "background splash must not trigger timeout hide: {splash_hooks:?}"
    );
    assert!(
        !p.t.host
            .logs
            .lock()
            .unwrap()
            .iter()
            .any(|(_, line)| line.contains("autoSplashscreen timeout reached")),
        "background splash must not arm splash timeout: {:?}",
        p.t.host.logs.lock().unwrap()
    );

    p.backend.offer("2.0.0", web_bundle("bg-splash-no-timeout"));
    p.foreground();
    assert_eq!(p.wait_for_event("set", 1)[0]["bundle"]["version"], "2.0.0");
    assert_eq!(p.current()["version"], "2.0.0");
}

#[test]
fn background_during_timed_out_direct_update_preserves_timeout_flag() {
    let b2 = web_bundle("timeout-v2");
    let b2_checksum = sha256(&b2);
    let b3 = web_bundle("timeout-v3");
    let b3_checksum = sha256(&b3);

    let (started_tx, started_rx) = std::sync::mpsc::channel::<()>();
    let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
    let started_tx = Arc::new(Mutex::new(Some(started_tx)));
    let release_rx = Arc::new(Mutex::new(Some(release_rx)));
    let latest = Arc::new(Mutex::new(Value::Null));
    let latest_clone = latest.clone();
    let b2_clone = b2.clone();
    let b3_clone = b3.clone();

    let server = FakeServer::start(move |req| {
        let path = req.url.split('?').next().unwrap_or_default();
        match path {
            "/updates" => FakeServer::json(200, latest_clone.lock().unwrap().clone()),
            "/b2.zip" => {
                if let Some(tx) = started_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                }
                if let Some(rx) = release_rx.lock().unwrap().take() {
                    let _ = rx.recv_timeout(Duration::from_secs(10));
                }
                (200, vec![], b2_clone.clone())
            }
            "/b3.zip" => (200, vec![], b3_clone.clone()),
            "/stats" => FakeServer::json(200, json!({ "ok": true })),
            _ => (404, vec![], vec![]),
        }
    });
    *latest.lock().unwrap() = json!({
        "version": "2.0.0",
        "url": format!("{}/b2.zip", server.url),
        "checksum": b2_checksum,
    });

    let t = Plugin::engine();
    t.host.reply_to_hook("applyBundle", json!({ "ok": true }));
    t.host.reply_to_hook("previewNotice", json!({ "shown": true }));
    t.call(
        "pluginLoad",
        json!({
            "config": {
                "updateUrl": format!("{}/updates", server.url),
                "statsUrl": format!("{}/stats", server.url),
                "channelUrl": format!("{}/channel_self", server.url),
                "autoUpdate": "always",
                "autoSplashscreen": true,
                "autoSplashscreenTimeout": 150,
                "httpsOnly": false,
                "appReadyTimeout": 1000,
            },
            "native": {
                "versionName": "1.0.0",
                "versionCode": "10",
                "noBackupDir": t.root().join("nobackup").to_string_lossy(),
                "pendingBundleMinAppReadyTimeoutMs": 0,
            },
        }),
    );
    t.engine.wait_for_cleanup_for_tests();
    t.call("pluginMethod", json!({ "name": "notifyAppReady", "args": {} }));
    t.call("appForeground", json!({}));

    started_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    let deadline = Instant::now() + Duration::from_secs(5);
    while !t
        .host
        .logs
        .lock()
        .unwrap()
        .iter()
        .any(|(_, line)| line.contains("autoSplashscreen timeout reached"))
    {
        assert!(
            Instant::now() < deadline,
            "splash timeout did not fire: {:?}",
            t.host.logs.lock().unwrap()
        );
        std::thread::sleep(Duration::from_millis(10));
    }

    // Backgrounding and returning while the timed-out direct download is still active
    // must preserve auto_splashscreen_timed_out so the visible foreground page is not reloaded.
    t.call("appBackground", json!({}));
    t.call("appForeground", json!({}));
    let deadline = Instant::now() + Duration::from_secs(5);
    while !t
        .host
        .logs
        .lock()
        .unwrap()
        .iter()
        .any(|(_, line)| line.contains("Download already in progress, skipping duplicate download request"))
    {
        assert!(
            Instant::now() < deadline,
            "foreground return did not hit active cycle: {:?}",
            t.host.logs.lock().unwrap()
        );
        std::thread::sleep(Duration::from_millis(10));
    }

    let _ = release_tx.send(());
    let deadline = Instant::now() + Duration::from_secs(5);
    while t
        .host
        .hooks_named("backgroundTask")
        .iter()
        .filter(|h| h["name"] == "Finish Download Tasks" && h["action"] == "end")
        .count()
        < 1
    {
        assert!(
            Instant::now() < deadline,
            "timed-out download cycle did not finish: {:?}",
            t.host.logs.lock().unwrap()
        );
        std::thread::sleep(Duration::from_millis(10));
    }

    assert_eq!(
        t.host.hooks_named("applyBundle").len(),
        0,
        "timed-out direct update must not reload foreground page"
    );
    assert_eq!(t.call("bundleCurrent", json!({}))["id"], "builtin");
    assert_eq!(t.call("bundleNext", json!({}))["version"], "2.0.0");

    // A subsequent cycle after this cycle finishes resets the flag and can apply directly again.
    *latest.lock().unwrap() = json!({
        "version": "3.0.0",
        "url": format!("{}/b3.zip", server.url),
        "checksum": b3_checksum,
    });
    t.call("appBackground", json!({}));
    let deadline = Instant::now() + Duration::from_secs(5);
    while t.host.events_named("set").is_empty() {
        assert!(
            Instant::now() < deadline,
            "queued 2.0.0 did not install on background: {:?}",
            t.host.logs.lock().unwrap()
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(t.host.events_named("set")[0]["bundle"]["version"], "2.0.0");

    t.call("appForeground", json!({}));
    let deadline = Instant::now() + Duration::from_secs(5);
    while t.host.events_named("set").len() < 2 {
        assert!(
            Instant::now() < deadline,
            "subsequent direct update 3.0.0 did not apply on foreground: {:?}",
            t.host.logs.lock().unwrap()
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(t.call("bundleCurrent", json!({}))["bundle"]["version"], "3.0.0");
}

#[test]
fn native_update_prompt_hook_fires_for_auto_and_manual_breaking_responses() {
    let wait_for_cycle_end = |p: &Plugin, expected_count: usize| {
        let deadline = Instant::now() + Duration::from_secs(5);
        while p
            .t
            .host
            .hooks_named("backgroundTask")
            .iter()
            .filter(|h| h["name"] == "Finish Download Tasks" && h["action"] == "end")
            .count()
            < expected_count
        {
            assert!(
                Instant::now() < deadline,
                "update cycle #{expected_count} did not finish: {:?}",
                p.t.host.logs.lock().unwrap()
            );
            std::thread::sleep(Duration::from_millis(10));
        }
    };

    let with_normalized = |mut value: Value| {
        let obj = value.as_object_mut().unwrap();
        obj.entry("statusCode").or_insert(json!(200));
        if obj.contains_key("error") {
            obj.entry("message")
                .or_insert(json!("server did not provide a message"));
        }
        value
    };

    // Automatic foreground checks and periodic ticks.
    let p = Plugin::load(json!({ "autoUpdate": "onlyDownload" }));

    let minor_block = json!({
        "error": "disable_auto_update_to_minor",
        "kind": "blocked",
        "version": "2.1.0",
        "comment": "minor-block",
    });
    *p.backend.latest.lock().unwrap() = minor_block.clone();
    p.foreground();
    wait_for_cycle_end(&p, 1);
    assert_eq!(
        p.t.host.hooks_named("nativeUpdatePrompt"),
        vec![with_normalized(minor_block)]
    );
    assert_eq!(p.events("breakingAvailable")[0]["version"], "2.1.0");

    let bundle_v3 = web_bundle("breaking-v3");
    let breaking_with_url = json!({
        "version": "3.0.0",
        "breaking": true,
        "url": format!("{}/b.zip", p.backend.server.url),
        "checksum": sha256(&bundle_v3),
        "link": "https://example.com/store",
    });
    *p.backend.bundle.lock().unwrap() = bundle_v3;
    *p.backend.latest.lock().unwrap() = breaking_with_url.clone();
    p.background();
    p.foreground();
    wait_for_cycle_end(&p, 2);
    assert_eq!(p.t.host.hooks_named("nativeUpdatePrompt").len(), 2);
    assert_eq!(
        p.t.host.hooks_named("nativeUpdatePrompt")[1],
        with_normalized(breaking_with_url)
    );
    assert_eq!(p.events("breakingAvailable")[1]["version"], "3.0.0");

    let store_required_no_url = json!({
        "version": "4.0.0",
        "message": "store_update_required",
    });
    *p.backend.latest.lock().unwrap() = store_required_no_url.clone();
    p.background();
    p.foreground();
    wait_for_cycle_end(&p, 3);
    assert_eq!(
        p.t.host.hooks_named("nativeUpdatePrompt").len(),
        3,
        "store_update_required without URL must fire nativeUpdatePrompt exactly once"
    );
    assert_eq!(
        p.t.host.hooks_named("nativeUpdatePrompt")[2],
        with_normalized(store_required_no_url)
    );
    assert_eq!(p.events("breakingAvailable")[2]["version"], "4.0.0");

    let patch_block = json!({
        "error": "disable_auto_update_to_patch",
        "kind": "blocked",
        "version": "4.1.0",
    });
    *p.backend.latest.lock().unwrap() = patch_block.clone();
    p.t.call("test.pluginPeriodicTick", json!({}));
    assert_eq!(p.t.host.hooks_named("nativeUpdatePrompt").len(), 4);
    assert_eq!(
        p.t.host.hooks_named("nativeUpdatePrompt")[3],
        with_normalized(patch_block)
    );
    assert_eq!(p.events("breakingAvailable")[3]["version"], "4.1.0");

    // Manual getLatest() calls (autoUpdate disabled).
    let manual = Plugin::load(json!({ "autoUpdate": false }));

    let manual_breaking_ok = json!({
        "version": "5.0.0",
        "breaking": true,
        "url": "https://example.com/5.zip",
        "link": "https://example.com/manual",
    });
    *manual.backend.latest.lock().unwrap() = manual_breaking_ok.clone();
    let resolved_ok = manual.resolve("getLatest", json!({}));
    assert_eq!(resolved_ok["version"], "5.0.0");
    assert_eq!(
        manual.t.host.hooks_named("nativeUpdatePrompt"),
        vec![with_normalized(manual_breaking_ok)]
    );
    assert_eq!(manual.events("breakingAvailable")[0]["version"], "5.0.0");

    let manual_store_msg = json!({
        "message": "store_update_required",
        "version": "6.0.0",
        "comment": "store",
    });
    *manual.backend.latest.lock().unwrap() = manual_store_msg.clone();
    assert_eq!(
        manual.reject("getLatest", json!({}))["message"],
        "store_update_required"
    );
    assert_eq!(manual.t.host.hooks_named("nativeUpdatePrompt").len(), 2);
    assert_eq!(
        manual.t.host.hooks_named("nativeUpdatePrompt")[1],
        with_normalized(manual_store_msg)
    );
    assert_eq!(manual.events("breakingAvailable")[1]["version"], "6.0.0");

    let manual_minor_block = json!({
        "error": "disable_auto_update_to_minor",
        "kind": "blocked",
        "version": "6.1.0",
    });
    *manual.backend.latest.lock().unwrap() = manual_minor_block.clone();
    let resolved_blocked = manual.resolve("getLatest", json!({}));
    assert_eq!(resolved_blocked["kind"], "blocked");
    assert_eq!(manual.t.host.hooks_named("nativeUpdatePrompt").len(), 3);
    assert_eq!(
        manual.t.host.hooks_named("nativeUpdatePrompt")[2],
        with_normalized(manual_minor_block)
    );
    assert_eq!(manual.events("breakingAvailable")[2]["version"], "6.1.0");
}

#[test]
fn background_splash_skipped_when_scheduled_download_released_launch() {
    let p = Plugin::load(json!({ "autoUpdate": "always", "autoSplashscreen": true }));
    p.schedule_downloads();
    p.backend.offer("2.0.0", web_bundle("v2"));
    p.backend.latest.lock().unwrap()["url"] = json!("http://127.0.0.1:9/b.zip");
    p.foreground();
    let id = p.scheduled_job(1);
    assert_eq!(p.run_job(&id)["result"], "retry");
    p.wait_for_event("appReady", 1);

    let shows_before =
        p.t.host
            .hooks_named("splash")
            .iter()
            .filter(|payload| payload["action"] == "show")
            .count();

    p.background();
    let shows_after_bg =
        p.t.host
            .hooks_named("splash")
            .iter()
            .filter(|payload| payload["action"] == "show")
            .count();
    assert_eq!(
        shows_after_bg, shows_before,
        "background splash must be skipped once scheduled download released launch"
    );

    p.foreground();
    let deadline = Instant::now() + Duration::from_secs(5);
    while !p
        .t
        .host
        .logs
        .lock()
        .unwrap()
        .iter()
        .any(|(_, line)| line.contains("Download already in progress, skipping duplicate download request"))
    {
        assert!(
            Instant::now() < deadline,
            "foreground return did not observe running cycle: {:?}",
            p.t.host.logs.lock().unwrap()
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    let shows_after_fg =
        p.t.host
            .hooks_named("splash")
            .iter()
            .filter(|payload| payload["action"] == "show")
            .count();
    assert_eq!(
        shows_after_fg, shows_before,
        "foreground return must not show a splash when launch was already released"
    );
}

#[test]
fn foreground_hides_background_splash_when_update_url_is_unavailable() {
    let p = Plugin::load(json!({
        "autoUpdate": "always",
        "autoSplashscreen": true,
        "httpsOnly": true,
    }));
    p.background();
    let splash_after_bg = p.t.host.hooks_named("splash");
    assert_eq!(
        splash_after_bg
            .iter()
            .filter(|payload| payload["action"] == "show")
            .count(),
        1,
        "{splash_after_bg:?}"
    );
    assert_eq!(
        splash_after_bg
            .iter()
            .filter(|payload| payload["action"] == "hide")
            .count(),
        0,
        "{splash_after_bg:?}"
    );

    p.foreground();
    let deadline = Instant::now() + Duration::from_secs(5);
    while p
        .t
        .host
        .hooks_named("splash")
        .iter()
        .filter(|payload| payload["action"] == "hide")
        .count()
        < 1
    {
        assert!(
            Instant::now() < deadline,
            "foreground did not hide stale background splash: {:?}",
            p.t.host.hooks_named("splash")
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    let splash_after_fg = p.t.host.hooks_named("splash");
    assert_eq!(
        splash_after_fg
            .iter()
            .filter(|payload| payload["action"] == "show")
            .count(),
        1,
        "{splash_after_fg:?}"
    );
    assert_eq!(
        splash_after_fg
            .iter()
            .filter(|payload| payload["action"] == "hide")
            .count(),
        1,
        "{splash_after_fg:?}"
    );
}

#[test]
fn foreground_rearms_splash_timeout_when_holding_background_splash_without_active_timer() {
    let b2 = web_bundle("rearm-splash-v2");
    let b2_checksum = sha256(&b2);
    let (started_tx, started_rx) = std::sync::mpsc::channel::<()>();
    let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
    let started_tx = Arc::new(Mutex::new(Some(started_tx)));
    let release_rx = Arc::new(Mutex::new(Some(release_rx)));
    let latest = Arc::new(Mutex::new(
        json!({ "error": "no_new_version_available", "kind": "up_to_date" }),
    ));
    let latest_clone = latest.clone();
    let b2_clone = b2.clone();
    let server = FakeServer::start(move |req| {
        let path = req.url.split('?').next().unwrap_or_default();
        match path {
            "/updates" => FakeServer::json(200, latest_clone.lock().unwrap().clone()),
            "/b2.zip" => {
                if let Some(tx) = started_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                }
                if let Some(rx) = release_rx.lock().unwrap().take() {
                    let _ = rx.recv_timeout(Duration::from_secs(10));
                }
                (200, vec![], b2_clone.clone())
            }
            "/stats" => FakeServer::json(200, json!({ "ok": true })),
            _ => (404, vec![], vec![]),
        }
    });

    let t = Plugin::engine();
    t.host.reply_to_hook("applyBundle", json!({ "ok": true }));
    t.host.reply_to_hook("previewNotice", json!({ "shown": true }));
    t.call(
        "pluginLoad",
        json!({
            "config": {
                "updateUrl": format!("{}/updates", server.url),
                "statsUrl": format!("{}/stats", server.url),
                "channelUrl": format!("{}/channel_self", server.url),
                "autoUpdate": "always",
                "autoSplashscreen": true,
                "autoSplashscreenTimeout": 500,
                "httpsOnly": false,
                "appReadyTimeout": 5000,
            },
            "native": {
                "versionName": "1.0.0",
                "versionCode": "10",
                "noBackupDir": t.root().join("nobackup").to_string_lossy(),
                "pendingBundleMinAppReadyTimeoutMs": 0,
            },
        }),
    );
    t.engine.wait_for_cleanup_for_tests();

    // Cycle 1 finishes up-to-date and parks send_ready_to_js waiting for notifyAppReady.
    t.call("appForeground", json!({}));
    let deadline = Instant::now() + Duration::from_secs(5);
    while t
        .host
        .hooks_named("backgroundTask")
        .iter()
        .filter(|h| h["name"] == "Finish Download Tasks" && h["action"] == "end")
        .count()
        < 1
    {
        assert!(Instant::now() < deadline, "cycle 1 did not finish");
        std::thread::sleep(Duration::from_millis(10));
    }

    // Cycle 2 starts downloading 2.0.0 and arms its splash timer.
    *latest.lock().unwrap() = json!({
        "version": "2.0.0",
        "url": format!("{}/b2.zip", server.url),
        "checksum": b2_checksum,
    });
    t.call("appBackground", json!({}));
    t.call("appForeground", json!({}));
    started_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    // Unblocking cycle 1's parked appReady fires a late hide_splashscreen(), cancelling cycle 2's timer.
    t.call("pluginMethod", json!({ "name": "notifyAppReady", "args": {} }));
    let deadline = Instant::now() + Duration::from_secs(5);
    while t.host.events_named("appReady").is_empty()
        || !t
            .host
            .hooks_named("splash")
            .iter()
            .any(|payload| payload["action"] == "hide")
    {
        assert!(
            Instant::now() < deadline,
            "cycle 1 late hide_splashscreen did not fire: events={:?}, hooks={:?}",
            t.host.events_named("appReady"),
            t.host.hooks_named("splash")
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    assert!(
        !t.host
            .logs
            .lock()
            .unwrap()
            .iter()
            .any(|(_, line)| line.contains("autoSplashscreen timeout reached")),
        "splash timeout must not have fired yet"
    );

    // Backgrounding shows the un-timed background splash; returning while cycle 2 holds launch must re-arm the timeout.
    t.call("appBackground", json!({}));
    let hides_before_fg = t
        .host
        .hooks_named("splash")
        .iter()
        .filter(|payload| payload["action"] == "hide")
        .count();
    t.call("appForeground", json!({}));

    let deadline = Instant::now() + Duration::from_secs(5);
    while !t
        .host
        .logs
        .lock()
        .unwrap()
        .iter()
        .any(|(_, line)| line.contains("autoSplashscreen timeout reached"))
        || t.host
            .hooks_named("splash")
            .iter()
            .filter(|payload| payload["action"] == "hide")
            .count()
            <= hides_before_fg
    {
        assert!(
            Instant::now() < deadline,
            "re-armed splash timeout did not fire and hide splash: logs={:?}, hooks={:?}",
            t.host.logs.lock().unwrap(),
            t.host.hooks_named("splash")
        );
        std::thread::sleep(Duration::from_millis(10));
    }

    let _ = release_tx.send(());
    let deadline = Instant::now() + Duration::from_secs(5);
    while t
        .host
        .hooks_named("backgroundTask")
        .iter()
        .filter(|h| h["name"] == "Finish Download Tasks" && h["action"] == "end")
        .count()
        < 2
    {
        assert!(Instant::now() < deadline, "cycle 2 did not finish");
        std::thread::sleep(Duration::from_millis(10));
    }
}

#[test]
fn background_trigger_update_check_rearms_splash_timeout_on_foreground() {
    let (started_tx, started_rx) = std::sync::mpsc::channel::<()>();
    let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
    let started_tx = Arc::new(Mutex::new(Some(started_tx)));
    let release_rx = Arc::new(Mutex::new(Some(release_rx)));
    let held_server = FakeServer::start(move |req| {
        let path = req.url.split('?').next().unwrap_or_default();
        if path == "/updates" {
            if let Some(tx) = started_tx.lock().unwrap().take() {
                let _ = tx.send(());
            }
            if let Some(rx) = release_rx.lock().unwrap().take() {
                let _ = rx.recv_timeout(Duration::from_secs(10));
            }
            return FakeServer::json(
                200,
                json!({ "error": "no_new_version_available", "kind": "up_to_date" }),
            );
        }
        FakeServer::json(200, json!({ "ok": true }))
    });

    let p = Plugin::load(json!({
        "autoUpdate": "always",
        "autoSplashscreen": true,
        "autoSplashscreenTimeout": 500,
        "updateUrl": format!("{}/updates", held_server.url),
    }));
    p.background();
    assert_eq!(p.resolve("triggerUpdateCheck", json!({}))["status"], "queued");
    started_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    let hides_before_fg =
        p.t.host
            .hooks_named("splash")
            .iter()
            .filter(|payload| payload["action"] == "hide")
            .count();
    p.foreground();

    let deadline = Instant::now() + Duration::from_secs(5);
    while !p
        .t
        .host
        .logs
        .lock()
        .unwrap()
        .iter()
        .any(|(_, line)| line.contains("autoSplashscreen timeout reached, hiding splashscreen"))
        || p.t
            .host
            .hooks_named("splash")
            .iter()
            .filter(|payload| payload["action"] == "hide")
            .count()
            <= hides_before_fg
    {
        assert!(
            Instant::now() < deadline,
            "splash timeout did not fire after returning foreground: logs={:?}, hooks={:?}",
            p.t.host.logs.lock().unwrap(),
            p.t.host.hooks_named("splash")
        );
        std::thread::sleep(Duration::from_millis(10));
    }

    let _ = release_tx.send(());
    let deadline = Instant::now() + Duration::from_secs(5);
    while p
        .t
        .host
        .hooks_named("backgroundTask")
        .iter()
        .filter(|h| h["name"] == "Finish Download Tasks" && h["action"] == "end")
        .count()
        < 1
    {
        assert!(Instant::now() < deadline, "held update check did not finish");
        std::thread::sleep(Duration::from_millis(10));
    }
}

#[test]
fn failed_reload_restore_falls_back_to_builtin_when_previous_bundle_deleted() {
    use capgo_updater_core::host::{LogLevel, MemoryHost};

    struct DeletePrevAndFailHost {
        inner: MemoryHost,
        staged_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        deleted_rx: Mutex<Option<std::sync::mpsc::Receiver<()>>>,
    }

    impl Host for DeletePrevAndFailHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" && payload["path"].as_str().unwrap_or_default().ends_with("BUNDLEBBBB") {
                if let Some(tx) = self.staged_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                }
                if let Some(rx) = self.deleted_rx.lock().unwrap().take() {
                    let _ = rx.recv_timeout(Duration::from_secs(5));
                }
                return Some(json!({ "ok": false, "guard": false }));
            }
            self.inner.hook(name, payload)
        }
    }

    let (staged_tx, staged_rx) = std::sync::mpsc::channel::<()>();
    let (deleted_tx, deleted_rx) = std::sync::mpsc::channel::<()>();
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(DeletePrevAndFailHost {
        inner: MemoryHost::default(),
        staged_tx: Mutex::new(Some(staged_tx)),
        deleted_rx: Mutex::new(Some(deleted_rx)),
    });
    let engine = AbiEngine::new(
        host.clone(),
        &json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "16",
            "deviceId": "device-restore-fallback",
            "builtinServerPath": "",
            "bundleRoot": dir.path().join("versions").to_string_lossy(),
            "storageRoot": dir.path().to_string_lossy(),
            "cacheDir": dir.path().join("cache/capgo_downloads").to_string_lossy(),
        }),
    )
    .unwrap();
    engine
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "appReadyTimeout": 1000,
                    "httpsOnly": false,
                    "statsUrl": "",
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": dir.path().join("nobackup").to_string_lossy(),
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();
    for (id, ver, status) in [("BUNDLEAAAA", "1.5.0", "success"), ("BUNDLEBBBB", "2.0.0", "pending")] {
        let bdir = dir.path().join("versions").join(id);
        std::fs::create_dir_all(&bdir).unwrap();
        std::fs::write(bdir.join("index.html"), b"<html>ok</html>").unwrap();
        engine
            .call(
                "bundleSave",
                &json!({
                    "id": id,
                    "bundle": {
                        "id": id,
                        "version": ver,
                        "downloaded": "2026-01-01T00:00:00.000Z",
                        "checksum": "",
                        "status": status,
                    }
                }),
            )
            .unwrap();
    }
    engine.call("bundleSet", &json!({ "id": "BUNDLEAAAA" })).unwrap();
    engine
        .call(
            "pluginMethod",
            &json!({ "name": "next", "args": { "id": "BUNDLEBBBB" } }),
        )
        .unwrap();

    let engine_reload = engine.clone();
    let reload_handle = std::thread::spawn(move || {
        engine_reload
            .call("pluginMethod", &json!({ "name": "reload", "args": {} }))
            .unwrap()
    });

    staged_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    assert_eq!(engine.call("bundleCurrent", &json!({})).unwrap()["id"], "BUNDLEBBBB");
    assert_eq!(
        engine
            .call(
                "bundleDelete",
                &json!({ "id": "BUNDLEAAAA", "removeInfo": true, "cancelActiveDownload": false }),
            )
            .unwrap()["deleted"],
        true
    );
    let _ = deleted_tx.send(());

    let reload_res = reload_handle.join().unwrap();
    assert!(
        reload_res.get("reject").is_some(),
        "expected reload rejection: {reload_res}"
    );
    assert_eq!(engine.call("bundleCurrent", &json!({})).unwrap()["id"], "builtin");
    assert_eq!(engine.call("bundleCurrent", &json!({})).unwrap()["isBuiltin"], true);
    assert!(
        host.inner.logs.lock().unwrap().iter().any(|(_, line)| {
            line.contains("Saved bundle BUNDLEAAAA is no longer available during restore; falling back to builtin")
        }),
        "missing fallback warning in logs: {:?}",
        host.inner.logs.lock().unwrap()
    );
}

#[test]
fn background_install_next_failure_restores_state_and_status_unless_superseded() {
    use std::sync::atomic::{AtomicBool, Ordering};

    let wait_install_next_end = |p: &Plugin| {
        let deadline = Instant::now() + Duration::from_secs(5);
        while !p
            .t
            .host
            .hooks_named("backgroundTask")
            .iter()
            .any(|h| h["name"] == "CapgoInstallNext" && h["action"] == "end")
        {
            assert!(
                Instant::now() < deadline,
                "CapgoInstallNext did not finish: {:?}",
                p.t.host.logs.lock().unwrap()
            );
            std::thread::sleep(Duration::from_millis(10));
        }
    };
    let seed_success_next = |p: &Plugin, id: &str, ver: &str| {
        p.t.install_bundle(id, ver, "pending");
        p.resolve("next", json!({ "id": id }));
        p.t.call(
            "bundleSave",
            json!({
                "id": id,
                "bundle": {
                    "id": id,
                    "version": ver,
                    "downloaded": "2024-01-01T00:00:00.000Z",
                    "checksum": "abc",
                    "status": "success",
                }
            }),
        );
    };

    // Case 1: plain failure restores current, next, and prior status.
    let p1 = Plugin::load(json!({ "autoUpdate": false }));
    p1.use_bundle("PREVBUND01", "1.5.0");
    seed_success_next(&p1, "NEXTBUND02", "2.0.0");
    p1.t.host.reply_to_hook("applyBundle", json!({ "ok": false }));
    p1.background();
    wait_install_next_end(&p1);
    assert_eq!(p1.t.call("bundleCurrent", json!({}))["id"], "PREVBUND01");
    assert_eq!(p1.t.call("bundleNext", json!({}))["id"], "NEXTBUND02");
    assert_eq!(
        p1.t.call("bundleGet", json!({ "id": "NEXTBUND02" }))["status"],
        "success"
    );
    assert!(p1.events("set").is_empty());

    // Case 2: concurrent app next() during failed reload is preserved while prior status is restored.
    let p2 = Plugin::load(json!({ "autoUpdate": false }));
    p2.use_bundle("PREVBUND01", "1.5.0");
    seed_success_next(&p2, "NEXTBUND02", "2.0.0");
    p2.t.install_bundle("APPQUEUE03", "2.1.0", "pending");
    p2.t.host.reply_to_hook("applyBundle", json!({ "ok": false }));
    let weak2 = Arc::downgrade(&p2.t.engine);
    let fired2 = Arc::new(AtomicBool::new(false));
    *p2.t.host.on_log.lock().unwrap() = Some(Arc::new(move |msg: &str| {
        if msg.contains("Reloading:") && msg.ends_with("NEXTBUND02") && !fired2.swap(true, Ordering::SeqCst) {
            if let Some(engine) = weak2.upgrade() {
                let _ = engine.call(
                    "pluginMethod",
                    &json!({ "name": "next", "args": { "id": "APPQUEUE03" } }),
                );
            }
        }
    }));
    p2.background();
    wait_install_next_end(&p2);
    assert_eq!(p2.t.call("bundleCurrent", json!({}))["id"], "PREVBUND01");
    assert_eq!(p2.t.call("bundleNext", json!({}))["id"], "APPQUEUE03");
    assert_eq!(
        p2.t.call("bundleGet", json!({ "id": "NEXTBUND02" }))["status"],
        "success"
    );

    // Case 3: concurrent set() during failed reload supersedes restore.
    let p3 = Plugin::load(json!({ "autoUpdate": false }));
    p3.use_bundle("PREVBUND01", "1.5.0");
    seed_success_next(&p3, "NEXTBUND02", "2.0.0");
    p3.t.install_bundle("SUPERSED04", "3.0.0", "success");
    p3.t.host.reply_to_hook("applyBundle", json!({ "ok": false }));
    let weak3 = Arc::downgrade(&p3.t.engine);
    let fired3 = Arc::new(AtomicBool::new(false));
    *p3.t.host.on_log.lock().unwrap() = Some(Arc::new(move |msg: &str| {
        if msg.contains("Reloading:") && msg.ends_with("NEXTBUND02") && !fired3.swap(true, Ordering::SeqCst) {
            if let Some(engine) = weak3.upgrade() {
                let _ = engine.call("bundleSet", &json!({ "id": "SUPERSED04" }));
            }
        }
    }));
    p3.background();
    wait_install_next_end(&p3);
    assert_eq!(p3.t.call("bundleCurrent", json!({}))["id"], "SUPERSED04");
    assert!(
        p3.t.host
            .logs
            .lock()
            .unwrap()
            .iter()
            .any(|(_, line)| { line.contains("Background install reload superseded by a newer bundle activation") }),
        "missing superseded restore log: {:?}",
        p3.t.host.logs.lock().unwrap()
    );
}

#[test]
fn auto_update_next_during_background_reload_is_preserved_on_success_and_failure() {
    use std::sync::atomic::{AtomicBool, Ordering};

    let wait_install_next_end = |p: &Plugin| {
        let deadline = Instant::now() + Duration::from_secs(5);
        while !p
            .t
            .host
            .hooks_named("backgroundTask")
            .iter()
            .any(|h| h["name"] == "CapgoInstallNext" && h["action"] == "end")
        {
            assert!(
                Instant::now() < deadline,
                "CapgoInstallNext did not finish: {:?}",
                p.t.host.logs.lock().unwrap()
            );
            std::thread::sleep(Duration::from_millis(10));
        }
    };

    for apply_ok in [true, false] {
        let p = Plugin::load(json!({ "autoUpdate": false }));
        p.use_bundle("PREVBUND01", "1.5.0");
        p.t.install_bundle("NEXTBUND02", "2.0.0", "pending");
        p.resolve("next", json!({ "id": "NEXTBUND02" }));
        p.t.install_bundle("AUTOBUND03", "3.0.0", "pending");
        p.t.host.reply_to_hook("applyBundle", json!({ "ok": apply_ok }));

        let weak = Arc::downgrade(&p.t.engine);
        let fired = Arc::new(AtomicBool::new(false));
        *p.t.host.on_log.lock().unwrap() = Some(Arc::new(move |msg: &str| {
            if msg.contains("Reloading:") && msg.ends_with("NEXTBUND02") && !fired.swap(true, Ordering::SeqCst) {
                if let Some(engine) = weak.upgrade() {
                    let _ = engine.call("bundleSetNext", &json!({ "id": "AUTOBUND03" }));
                }
            }
        }));

        p.background();
        wait_install_next_end(&p);
        let expected_current = if apply_ok { "NEXTBUND02" } else { "PREVBUND01" };
        assert_eq!(
            p.t.call("bundleCurrent", json!({}))["id"],
            expected_current,
            "apply_ok={apply_ok}"
        );
        assert_eq!(
            p.t.call("bundleNext", json!({}))["id"],
            "AUTOBUND03",
            "apply_ok={apply_ok}: auto-update bundle queued mid-reload must be preserved"
        );
    }
}

#[test]
fn background_install_marks_missing_next_error_with_set_fail_and_preserves_floor_rejected_next() {
    let wait_install_next_count = |p: &Plugin, count: usize| {
        let deadline = Instant::now() + Duration::from_secs(5);
        while p
            .t
            .host
            .hooks_named("backgroundTask")
            .iter()
            .filter(|h| h["name"] == "CapgoInstallNext" && h["action"] == "end")
            .count()
            < count
        {
            assert!(
                Instant::now() < deadline,
                "CapgoInstallNext #{count} did not finish: {:?}",
                p.t.host.logs.lock().unwrap()
            );
            std::thread::sleep(Duration::from_millis(10));
        }
    };

    // Missing directory: mark error, emit set_fail once, skip on next background.
    let p = Plugin::load(json!({ "autoUpdate": false }));
    let missing_dir = p.t.install_bundle("MISSING001", "2.0.0", "pending");
    p.resolve("next", json!({ "id": "MISSING001" }));
    std::fs::remove_dir_all(&missing_dir).unwrap();

    p.background();
    wait_install_next_count(&p, 1);
    assert_eq!(p.t.call("bundleGet", json!({ "id": "MISSING001" }))["status"], "error");
    assert_eq!(
        p.stats_actions().iter().filter(|a| a.as_str() == "set_fail").count(),
        1,
        "expected exactly one set_fail stat"
    );

    p.foreground();
    p.background();
    wait_install_next_count(&p, 2);
    assert_eq!(
        p.stats_actions().iter().filter(|a| a.as_str() == "set_fail").count(),
        1,
        "errored next bundle must be skipped on subsequent background without extra set_fail"
    );

    // builtinMinimum rejection (folder still exists): keep status pending and emit no set_fail.
    let t_floor = TestEngine::new(json!({ "platform": "ios", "builtinServerPath": "", "versionBuild": "2.0.0" }));
    let p_floor = Plugin::launch(
        t_floor,
        Backend::start(),
        json!({ "autoUpdate": false }),
        json!({ "versionName": "2.0.0" }),
    );
    p_floor.resolve("notifyAppReady", json!({}));
    p_floor.t.install_bundle("BELOWFLR01", "1.5.0", "pending");
    assert_eq!(
        p_floor.t.call("bundleSetNext", json!({ "id": "BELOWFLR01" }))["set"],
        true
    );

    p_floor.background();
    wait_install_next_count(&p_floor, 1);
    assert_eq!(
        p_floor.t.call("bundleGet", json!({ "id": "BELOWFLR01" }))["status"],
        "pending"
    );
    assert_eq!(p_floor.t.call("bundleCurrent", json!({}))["id"], "builtin");
    assert!(
        !p_floor.stats_actions().iter().any(|a| a == "set_fail"),
        "builtinMinimum rejection must not emit set_fail"
    );
}

#[test]
fn queued_bundle_installs_on_foreground_for_direct_update_modes_after_delay_clears() {
    let wait_task_end = |p: &Plugin, name: &str, count: usize| {
        let deadline = Instant::now() + Duration::from_secs(5);
        while p
            .t
            .host
            .hooks_named("backgroundTask")
            .iter()
            .filter(|h| h["name"] == name && h["action"] == "end")
            .count()
            < count
        {
            assert!(
                Instant::now() < deadline,
                "{name} #{count} did not finish: {:?}",
                p.t.host.logs.lock().unwrap()
            );
            std::thread::sleep(Duration::from_millis(10));
        }
    };

    // Parts (a) & (b): onLaunch mode with consumed launch eligibility and a short background delay.
    let p = Plugin::load(json!({ "autoUpdate": "onLaunch" }));
    p.backend.offer("2.0.0", web_bundle("on-launch-v2"));
    p.foreground();
    p.wait_for_event("set", 1);
    p.resolve("notifyAppReady", json!({ "loadGeneration": p.last_generation() }));
    p.wait_for_event("appReady", 1);
    wait_task_end(&p, "Finish Download Tasks", 1);

    p.resolve(
        "setMultiDelay",
        json!({ "delayConditions": [{ "kind": "background", "value": "600" }] }),
    );
    p.backend.offer("3.0.0", web_bundle("on-launch-v3"));
    p.background();
    wait_task_end(&p, "CapgoInstallNext", 1);
    p.foreground();
    wait_task_end(&p, "Finish Download Tasks", 2);
    assert_eq!(p.current()["version"], "2.0.0");
    assert_eq!(p.resolve("getNextBundle", json!({}))["version"], "3.0.0");

    // (a) Returning to foreground before the background delay elapses keeps the bundle queued.
    p.background();
    wait_task_end(&p, "CapgoInstallNext", 2);
    p.foreground();
    wait_task_end(&p, "Finish Download Tasks", 3);
    assert_eq!(p.current()["version"], "2.0.0");
    assert_eq!(p.resolve("getNextBundle", json!({}))["version"], "3.0.0");

    // (b) Returning to foreground after the delay elapses cancels it and installs immediately.
    p.background();
    wait_task_end(&p, "CapgoInstallNext", 3);
    assert_eq!(p.current()["version"], "2.0.0");
    std::thread::sleep(Duration::from_millis(750));
    p.foreground();
    let sets = p.wait_for_event("set", 2);
    assert_eq!(sets[1]["bundle"]["version"], "3.0.0");
    assert_eq!(p.current()["version"], "3.0.0");
    assert!(p.resolve("getNextBundle", json!({})).is_null());

    // (c1) atBackground mode does not install queued bundles on foreground.
    let p_bg = Plugin::load(json!({ "autoUpdate": "atBackground" }));
    p_bg.t.install_bundle("QUEUEDBG01", "2.0.0", "pending");
    p_bg.resolve("next", json!({ "id": "QUEUEDBG01" }));
    p_bg.foreground();
    wait_task_end(&p_bg, "Finish Download Tasks", 1);
    assert_eq!(p_bg.current()["id"], "builtin");
    assert_eq!(p_bg.resolve("getNextBundle", json!({}))["id"], "QUEUEDBG01");
    assert!(p_bg.events("set").is_empty());

    // (c2) Preview session does not install queued bundles on foreground even with autoUpdate: "always".
    let p_prev = Plugin::load(json!({ "autoUpdate": "always", "allowPreview": true }));
    p_prev.resolve("startPreviewSession", json!({}));
    p_prev.t.install_bundle("QUEUEDPR01", "2.0.0", "pending");
    assert_eq!(
        p_prev.t.call("bundleSetNext", json!({ "id": "QUEUEDPR01" }))["set"],
        true
    );
    p_prev.foreground();
    let deadline = Instant::now() + Duration::from_secs(5);
    while !p_prev
        .t
        .host
        .logs
        .lock()
        .unwrap()
        .iter()
        .any(|(_, line)| line.contains("Wait for 1000 ms, then check for notifyAppReady"))
    {
        assert!(
            Instant::now() < deadline,
            "preview foreground transition did not finish: {:?}",
            p_prev.t.host.logs.lock().unwrap()
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(p_prev.current()["id"], "builtin");
    assert_eq!(p_prev.t.call("bundleNext", json!({}))["id"], "QUEUEDPR01");
    assert!(p_prev.events("set").is_empty());

    // (c3) Android (reloadWaitsForAppReady: true) does not install queued bundles on foreground.
    let p_android = Plugin::load_with(
        json!({ "autoUpdate": "onLaunch" }),
        json!({ "reloadWaitsForAppReady": true }),
    );
    p_android.t.install_bundle("QUEUEDAN01", "2.0.0", "pending");
    p_android.resolve("next", json!({ "id": "QUEUEDAN01" }));
    p_android.resolve(
        "setMultiDelay",
        json!({ "delayConditions": [{ "kind": "background", "value": "100" }] }),
    );
    p_android.background();
    wait_task_end(&p_android, "CapgoInstallNext", 1);
    std::thread::sleep(Duration::from_millis(200));
    p_android.foreground();
    wait_task_end(&p_android, "Finish Download Tasks", 1);
    assert_eq!(p_android.current()["id"], "builtin");
    assert_eq!(p_android.resolve("getNextBundle", json!({}))["id"], "QUEUEDAN01");
    assert!(p_android.events("set").is_empty());

    // Subsequent background transition installs the queued bundle.
    p_android.background();
    wait_task_end(&p_android, "CapgoInstallNext", 2);
    let sets = p_android.wait_for_event("set", 1);
    assert_eq!(sets[0]["bundle"]["id"], "QUEUEDAN01");
    assert_eq!(p_android.current()["id"], "QUEUEDAN01");
    assert!(p_android.resolve("getNextBundle", json!({})).is_null());
}

#[test]
fn empty_manifest_array_in_update_cycle_downloads_zip_or_fails_invalid_url() {
    // Case A: empty manifest array with valid ZIP url downloads the ZIP.
    let bundle = web_bundle("empty-manifest-cycle");
    let p = Plugin::load(json!({ "autoUpdate": "always" }));
    *p.backend.latest.lock().unwrap() = json!({
        "version": "2.0.0",
        "url": format!("{}/b.zip", p.backend.server.url),
        "checksum": sha256(&bundle),
        "manifest": [],
    });
    *p.backend.bundle.lock().unwrap() = bundle;
    p.foreground();
    let sets = p.wait_for_event("set", 1);
    assert_eq!(sets[0]["bundle"]["version"], "2.0.0");
    assert_eq!(p.current()["version"], "2.0.0");

    // Case B: empty manifest array without valid url fails with invalid URL error.
    let p2 = Plugin::load(json!({ "autoUpdate": "always" }));
    *p2.backend.latest.lock().unwrap() = json!({
        "version": "3.0.0",
        "url": "",
        "manifest": [],
    });
    p2.foreground();
    let failed = p2.wait_for_event("downloadFailed", 1);
    assert_eq!(failed[0]["version"], "3.0.0");
    assert!(
        p2.t.host
            .logs
            .lock()
            .unwrap()
            .iter()
            .any(|(_, line)| line.contains("Error no url or wrong format")),
        "expected invalid URL log, got: {:?}",
        p2.t.host.logs.lock().unwrap()
    );
    assert_eq!(p2.current()["id"], "builtin");
}

#[test]
fn native_build_upgrade_after_reset_preview_preserves_set_channel() {
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let host = Arc::new(capgo_updater_core::host::MemoryHost::default());
    host.reply_to_hook("applyBundle", json!({ "ok": true }));
    host.reply_to_hook("previewNotice", json!({ "shown": true }));
    let backend = Backend::start();

    let make_engine = |version_build: &str, version_code: &str| {
        Arc::new(
            AbiEngine::new(
                host.clone(),
                &json!({
                    "platform": "ios",
                    "appId": "app.capgo.test",
                    "pluginVersion": "9.1.9",
                    "versionBuild": version_build,
                    "versionCode": version_code,
                    "versionOs": "16",
                    "deviceId": "device-preview-channel",
                    "builtinServerPath": "",
                    "bundleRoot": root.join("versions").to_string_lossy(),
                    "storageRoot": root.to_string_lossy(),
                    "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
                    "httpsOnly": false,
                }),
            )
            .unwrap(),
        )
    };
    let load_engine = |engine: &AbiEngine, version_name: &str, version_code: &str| {
        engine
            .call(
                "pluginLoad",
                &json!({
                    "config": {
                        "allowPreview": true,
                        "autoUpdate": false,
                        "httpsOnly": false,
                        "updateUrl": format!("{}/updates", backend.server.url),
                        "statsUrl": format!("{}/stats", backend.server.url),
                        "channelUrl": format!("{}/channel_self", backend.server.url),
                    },
                    "native": {
                        "versionName": version_name,
                        "versionCode": version_code,
                        "noBackupDir": root.join("nobackup").to_string_lossy(),
                        "pendingBundleMinAppReadyTimeoutMs": 0,
                    },
                }),
            )
            .unwrap();
        engine.wait_for_cleanup_for_tests();
    };
    let call_method = |engine: &AbiEngine, name: &str, args: Value| -> Value {
        let res = engine
            .call("pluginMethod", &json!({ "name": name, "args": args }))
            .unwrap();
        assert!(res.get("resolve").is_some(), "{name} rejected: {res}");
        res["resolve"].clone()
    };

    let engine1 = make_engine("1.0.0", "10");
    load_engine(&engine1, "1.0.0", "10");
    call_method(&engine1, "notifyAppReady", json!({}));

    let preview_dir = root.join("versions").join("preview001");
    std::fs::create_dir_all(&preview_dir).unwrap();
    std::fs::write(preview_dir.join("index.html"), "<html>preview</html>").unwrap();
    engine1
        .call(
            "bundleSave",
            &json!({
                "id": "preview001",
                "bundle": {
                    "id": "preview001",
                    "version": "1.0.1-pr42",
                    "downloaded": "2024-01-01T00:00:00.000Z",
                    "checksum": "abc",
                    "status": "pending",
                },
            }),
        )
        .unwrap();

    call_method(
        &engine1,
        "startPreviewSession",
        json!({ "name": "PR 42", "source": "github" }),
    );
    call_method(&engine1, "set", json!({ "id": "preview001" }));
    assert_eq!(
        call_method(&engine1, "listPreviews", json!({}))["previews"]
            .as_array()
            .unwrap()
            .len(),
        1
    );
    call_method(&engine1, "resetPreview", json!({}));
    assert_eq!(
        call_method(&engine1, "listPreviews", json!({}))["previews"]
            .as_array()
            .unwrap()
            .len(),
        1,
        "saved preview must remain after resetPreview so native upgrade cleanup executes"
    );
    call_method(&engine1, "setChannel", json!({ "channel": "beta" }));
    assert_eq!(
        host.kv_get("CapacitorUpdater.defaultChannel", None).as_deref(),
        Some("beta")
    );

    let engine2 = make_engine("1.0.1", "11");
    load_engine(&engine2, "1.0.1", "11");
    assert!(
        call_method(&engine2, "listPreviews", json!({}))["previews"]
            .as_array()
            .unwrap()
            .is_empty(),
        "native build upgrade must clear saved previews"
    );
    assert_eq!(
        host.kv_get("CapacitorUpdater.defaultChannel", None).as_deref(),
        Some("beta"),
        "native build upgrade after resetPreview must not clear setChannel()"
    );
    let _ = call_method(&engine2, "getLatest", json!({}));
    let updates_req = backend
        .server
        .requests()
        .into_iter()
        .rev()
        .find(|req| req.url.starts_with("/updates"))
        .expect("expected /updates request");
    assert_eq!(updates_req.json()["defaultChannel"], "beta");
}

#[test]
fn synchronous_reentry_in_set_next_listener_does_not_deadlock() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, LogLevel, MemoryHost,
    };

    struct ReentrySetNextHost {
        inner: Arc<MemoryHost>,
        engine: Mutex<Option<std::sync::Weak<AbiEngine>>>,
        reentered: std::sync::atomic::AtomicBool,
    }

    impl Host for ReentrySetNextHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
            self.inner.kv_get(key, default)
        }
        fn kv_contains(&self, key: &str) -> bool {
            self.inner.kv_contains(key)
        }
        fn kv_set(&self, key: &str, value: Option<&str>) {
            self.inner.kv_set(key, value);
        }
        fn kv_keys(&self) -> Vec<String> {
            self.inner.kv_keys()
        }
        fn emit(&self, event: &str, payload: &Value) {
            self.inner.emit(event, payload);
            if event == "setNext"
                && payload["bundle"]["id"] == "reent00001"
                && !self.reentered.swap(true, std::sync::atomic::Ordering::SeqCst)
            {
                if let Some(engine) = self.engine.lock().unwrap().as_ref().and_then(|w| w.upgrade()) {
                    let res = engine
                        .call(
                            "pluginMethod",
                            &json!({ "name": "next", "args": { "id": "reent00002" } }),
                        )
                        .unwrap();
                    assert!(res.get("resolve").is_some(), "re-entrant next() rejected: {res}");
                }
            }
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

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let host = Arc::new(ReentrySetNextHost {
        inner: Arc::new(MemoryHost::default()),
        engine: Mutex::new(None),
        reentered: std::sync::atomic::AtomicBool::new(false),
    });
    let engine = Arc::new(
        AbiEngine::new(
            host.clone(),
            &json!({
                "platform": "ios",
                "appId": "app.capgo.test",
                "pluginVersion": "9.1.9",
                "versionBuild": "1.0.0",
                "versionCode": "10",
                "versionOs": "16",
                "deviceId": "device-reentry-next",
                "builtinServerPath": "",
                "bundleRoot": root.join("versions").to_string_lossy(),
                "storageRoot": root.to_string_lossy(),
                "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
                "httpsOnly": false,
            }),
        )
        .unwrap(),
    );
    *host.engine.lock().unwrap() = Some(Arc::downgrade(&engine));

    for (id, version) in [("reent00001", "2.0.0"), ("reent00002", "3.0.0")] {
        let bdir = root.join("versions").join(id);
        std::fs::create_dir_all(&bdir).unwrap();
        std::fs::write(bdir.join("index.html"), format!("<html>{version}</html>")).unwrap();
        engine
            .call(
                "bundleSave",
                &json!({
                    "id": id,
                    "bundle": {
                        "id": id,
                        "version": version,
                        "downloaded": "2024-01-01T00:00:00.000Z",
                        "checksum": "abc",
                        "status": "pending",
                    },
                }),
            )
            .unwrap();
    }
    let res = engine
        .call(
            "pluginMethod",
            &json!({ "name": "next", "args": { "id": "reent00001" } }),
        )
        .unwrap();
    assert!(res.get("resolve").is_some(), "outer next() rejected: {res}");
    assert!(host.reentered.load(std::sync::atomic::Ordering::SeqCst));
    assert_eq!(engine.call("bundleNext", &json!({})).unwrap()["id"], "reent00002");
}

#[test]
fn synchronous_reentry_during_install_next_does_not_deadlock_or_strand_bundle() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, LogLevel, MemoryHost,
    };

    struct ReentryInstallHost {
        inner: Arc<MemoryHost>,
        engine: Mutex<Option<std::sync::Weak<AbiEngine>>>,
        armed: std::sync::atomic::AtomicBool,
    }

    impl Host for ReentryInstallHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
            self.inner.kv_get(key, default)
        }
        fn kv_contains(&self, key: &str) -> bool {
            self.inner.kv_contains(key)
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
        fn emit_retained(&self, event: &str, payload: &Value) {
            self.inner.emit_retained(event, payload);
        }
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle"
                && !payload["path"].as_str().unwrap_or_default().ends_with("inst000002")
                && self.armed.swap(false, std::sync::atomic::Ordering::SeqCst)
            {
                if let Some(engine) = self.engine.lock().unwrap().as_ref().and_then(|w| w.upgrade()) {
                    let next_res = engine
                        .call(
                            "pluginMethod",
                            &json!({ "name": "next", "args": { "id": "inst000002" } }),
                        )
                        .unwrap();
                    assert!(
                        next_res.get("resolve").is_some(),
                        "re-entrant next() failed: {next_res}"
                    );
                    engine.call("appBackground", &json!({})).unwrap();
                    let deadline = Instant::now() + Duration::from_secs(5);
                    while self
                        .inner
                        .hooks_named("backgroundTask")
                        .iter()
                        .filter(|h| h["name"] == "CapgoInstallNext" && h["action"] == "end")
                        .count()
                        < 2
                    {
                        assert!(
                            Instant::now() < deadline,
                            "re-entrant appBackground deadlocked during install_next"
                        );
                        std::thread::sleep(Duration::from_millis(10));
                    }
                }
            }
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

    let bundle_a = web_bundle("install-reentry-a");
    let checksum_a = sha256(&bundle_a);
    let (dl_started_tx, dl_started_rx) = std::sync::mpsc::channel();
    let (dl_release_tx, dl_release_rx) = std::sync::mpsc::channel();
    let dl_started_tx = Arc::new(Mutex::new(Some(dl_started_tx)));
    let dl_release_rx = Arc::new(Mutex::new(Some(dl_release_rx)));
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_clone = url_holder.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": "2.0.0",
                "url": format!("{}/a.zip", url_holder_clone.lock().unwrap()),
                "checksum": checksum_a,
            }),
        ),
        "/a.zip" => {
            if let Some(tx) = dl_started_tx.lock().unwrap().take() {
                let _ = tx.send(());
            }
            if let Some(rx) = dl_release_rx.lock().unwrap().take() {
                let _ = rx.recv_timeout(Duration::from_secs(5));
            }
            (200, vec![], bundle_a.clone())
        }
        _ => (200, vec![], b"{}".to_vec()),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let inner = Arc::new(MemoryHost::default());
    inner.reply_to_hook("applyBundle", json!({ "ok": true }));
    inner.reply_to_hook("previewNotice", json!({ "shown": true }));
    let host = Arc::new(ReentryInstallHost {
        inner: inner.clone(),
        engine: Mutex::new(None),
        armed: std::sync::atomic::AtomicBool::new(false),
    });
    let engine = Arc::new(
        AbiEngine::new(
            host.clone(),
            &json!({
                "platform": "ios",
                "appId": "app.capgo.test",
                "pluginVersion": "9.1.9",
                "versionBuild": "1.0.0",
                "versionCode": "10",
                "versionOs": "16",
                "deviceId": "device-install-reentry",
                "builtinServerPath": "",
                "bundleRoot": root.join("versions").to_string_lossy(),
                "storageRoot": root.to_string_lossy(),
                "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
                "httpsOnly": false,
            }),
        )
        .unwrap(),
    );
    *host.engine.lock().unwrap() = Some(Arc::downgrade(&engine));

    engine
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": "atBackground",
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", server.url),
                    "statsUrl": format!("{}/stats", server.url),
                    "appReadyTimeout": 5000,
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "pendingBundleMinAppReadyTimeoutMs": 0,
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();
    engine
        .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
        .unwrap();

    engine.call("appForeground", &json!({})).unwrap();
    dl_started_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    engine.call("appBackground", &json!({})).unwrap();
    let bg_deadline = Instant::now() + Duration::from_secs(5);
    while inner
        .hooks_named("backgroundTask")
        .iter()
        .filter(|h| h["name"] == "CapgoInstallNext" && h["action"] == "end")
        .count()
        < 1
    {
        assert!(Instant::now() < bg_deadline, "initial background work did not finish");
        std::thread::sleep(Duration::from_millis(10));
    }

    let b_dir = root.join("versions").join("inst000002");
    std::fs::create_dir_all(&b_dir).unwrap();
    std::fs::write(b_dir.join("index.html"), "<html>v3</html>").unwrap();
    engine
        .call(
            "bundleSave",
            &json!({
                "id": "inst000002",
                "bundle": {
                    "id": "inst000002",
                    "version": "3.0.0",
                    "downloaded": "2024-01-01T00:00:00.000Z",
                    "checksum": "abc",
                    "status": "pending",
                },
            }),
        )
        .unwrap();

    host.armed.store(true, std::sync::atomic::Ordering::SeqCst);
    let _ = dl_release_tx.send(());

    let done_deadline = Instant::now() + Duration::from_secs(5);
    while inner.events_named("set").len() < 2 {
        assert!(
            Instant::now() < done_deadline,
            "second bundle was stranded after re-entrant install: events={:?}",
            inner.events_named("set")
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(engine.call("bundleCurrent", &json!({})).unwrap()["id"], "inst000002");
    assert!(engine.call("bundleNext", &json!({})).unwrap().is_null());
}

#[test]
fn clear_next_if_matches_preserves_peer_queued_next_on_shared_storage_root() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, LogLevel, MemoryHost,
    };

    struct RaceClearNextHost {
        inner: Arc<MemoryHost>,
        slow_next_id: Mutex<Option<String>>,
        stale_reads: std::sync::atomic::AtomicUsize,
        peer_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
    }

    impl Host for RaceClearNextHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
            let value = self.inner.kv_get(key, default);
            if key == "nextVersion" {
                let slow = self.slow_next_id.lock().unwrap().clone();
                if slow.is_some() && value.as_deref() == slow.as_deref() {
                    let read_num = self.stale_reads.fetch_add(1, std::sync::atomic::Ordering::SeqCst) + 1;
                    // Read #1 is `is_queued_next`; read #2 is inside `clear_next_bundle_if_matches`.
                    if read_num == 2 {
                        if let Some(tx) = self.peer_tx.lock().unwrap().take() {
                            let _ = tx.send(());
                        }
                        // Bounded sleep only: never wait on the peer engine while holding storage_lock.
                        std::thread::sleep(Duration::from_millis(50));
                    }
                }
            }
            value
        }
        fn kv_contains(&self, key: &str) -> bool {
            self.inner.kv_contains(key)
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

    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_server = url_holder.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": "2.99.7",
                "url": format!("{}/fail.zip", url_holder_server.lock().unwrap()),
                "checksum": "abc",
            }),
        ),
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let host = Arc::new(RaceClearNextHost {
        inner: Arc::new(MemoryHost::default()),
        slow_next_id: Mutex::new(None),
        stale_reads: std::sync::atomic::AtomicUsize::new(0),
        peer_tx: Mutex::new(None),
    });
    let make_engine = || {
        Arc::new(
            AbiEngine::new(
                host.clone(),
                &json!({
                    "platform": "ios",
                    "appId": "app.capgo.test",
                    "pluginVersion": "9.1.9",
                    "versionBuild": "1.0.0",
                    "versionCode": "10",
                    "versionOs": "16",
                    "deviceId": "device-clear-next-race",
                    "builtinServerPath": "",
                    "bundleRoot": root.join("versions").to_string_lossy(),
                    "storageRoot": root.to_string_lossy(),
                    "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
                    "httpsOnly": false,
                }),
            )
            .unwrap(),
        )
    };

    let engine1 = make_engine();
    let engine2 = make_engine();
    let peer_dir = root.join("versions").join("peer000002");
    std::fs::create_dir_all(&peer_dir).unwrap();
    std::fs::write(peer_dir.join("index.html"), "<html>peer</html>").unwrap();
    engine2
        .call(
            "bundleSave",
            &json!({
                "id": "peer000002",
                "bundle": {
                    "id": "peer000002",
                    "version": "3.0.0",
                    "downloaded": "2024-01-01T00:00:00.000Z",
                    "checksum": "abc",
                    "status": "pending",
                },
            }),
        )
        .unwrap();

    let stale_id = "stale00001";
    let stale_dir = root.join("versions").join(stale_id);
    std::fs::create_dir_all(&stale_dir).unwrap();
    engine1
        .call(
            "bundleSave",
            &json!({
                "id": stale_id,
                "bundle": {
                    "id": stale_id,
                    "version": "2.99.7",
                    "downloaded": "2024-01-01T00:00:00.000Z",
                    "checksum": "abc",
                    "status": "error",
                },
            }),
        )
        .unwrap();
    host.kv_set("nextVersion", Some(stale_id));
    *host.slow_next_id.lock().unwrap() = Some(stale_id.to_string());
    let (tx, rx) = std::sync::mpsc::channel();
    *host.peer_tx.lock().unwrap() = Some(tx);

    let peer = engine2.clone();
    let writer = std::thread::spawn(move || {
        rx.recv_timeout(Duration::from_secs(2)).ok()?;
        Some(peer.call("bundleSetNext", &json!({ "id": "peer000002" })).unwrap())
    });
    let headless_res = engine1
        .call(
            "headlessUpdateCheck",
            &json!({
                "config": {
                    "autoUpdate": "atBackground",
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", server.url),
                    "statsUrl": format!("{}/stats", server.url),
                },
                "native": { "versionName": "1.0.0", "versionCode": "10" },
                "applyCurrent": true,
            }),
        )
        .unwrap();
    let set_res = writer.join().unwrap();
    assert!(
        host.stale_reads.load(std::sync::atomic::Ordering::SeqCst) >= 2,
        "expected read inside clear_next_bundle_if_matches; reads={}, headless={headless_res}, logs={:?}",
        host.stale_reads.load(std::sync::atomic::Ordering::SeqCst),
        host.inner.logs.lock().unwrap()
    );
    let set_res = set_res.expect("peer writer was not woken");
    assert_eq!(set_res["set"], true, "{set_res}");
    assert_eq!(
        engine1.call("bundleNext", &json!({})).unwrap()["id"],
        "peer000002",
        "stale clear_next_bundle_if_matches erased peer's queued next bundle"
    );
    *host.slow_next_id.lock().unwrap() = None;
}

fn read_stats_actions_from_disk(stats_file: &std::path::Path) -> Vec<String> {
    let raw = std::fs::read_to_string(stats_file).unwrap_or_else(|_| "[]".into());
    serde_json::from_str::<Value>(&raw)
        .unwrap()
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|v| v.get("action").and_then(Value::as_str).map(str::to_string))
        .collect()
}

fn make_shared_stats_engine(
    host: Arc<capgo_updater_core::host::MemoryHost>,
    root: &std::path::Path,
    stats_url: &str,
    device_id: &str,
) -> Arc<AbiEngine> {
    AbiEngine::new(
        host,
        &json!({
            "platform": "android",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "20",
            "versionOs": "15",
            "deviceId": device_id,
            "builtinServerPath": "public",
            "bundleRoot": root.join("versions").to_string_lossy(),
            "storageRoot": root.to_string_lossy(),
            "statsDir": root.to_string_lossy(),
            "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
            "statsUrl": stats_url,
            "httpsOnly": false,
        }),
    )
    .unwrap()
}

#[test]
fn stats_ownership_ui_adopts_headless_restored_events_without_clobber_or_duplicates() {
    let stats_status = Arc::new(std::sync::atomic::AtomicU16::new(503));
    let stats_status_srv = stats_status.clone();
    let received = Arc::new(Mutex::new(Vec::<String>::new()));
    let received_srv = received.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({ "error": "no_new_version_available", "kind": "up_to_date" }),
        ),
        "/stats" => {
            let status = stats_status_srv.load(std::sync::atomic::Ordering::SeqCst);
            if status == 200 {
                if let Value::Array(items) = req.json() {
                    let mut guard = received_srv.lock().unwrap();
                    for item in items {
                        if let Some(action) = item.get("action").and_then(Value::as_str) {
                            guard.push(action.to_string());
                        }
                    }
                }
            }
            FakeServer::json(status, json!({ "ok": status == 200 }))
        }
        _ => (404, vec![], vec![]),
    });

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let stats_file = root.join("capgo_pending_stats.json");
    std::fs::write(
        &stats_file,
        json!([{ "action": "initial_persisted", "version_name": "1.0.0" }]).to_string(),
    )
    .unwrap();
    let stats_url = format!("{}/stats", server.url);
    let update_url = format!("{}/updates", server.url);
    let host = Arc::new(capgo_updater_core::host::MemoryHost::default());

    let headless = make_shared_stats_engine(host.clone(), root, &stats_url, "dev-stats-1");
    let _ = headless
        .call(
            "headlessUpdateCheck",
            &json!({
                "config": {
                    "autoUpdate": "atBackground",
                    "httpsOnly": false,
                    "updateUrl": update_url,
                    "statsUrl": stats_url,
                },
                "native": { "versionName": "1.0.0", "versionCode": "20" },
            }),
        )
        .unwrap();

    let ui = make_shared_stats_engine(host.clone(), root, &stats_url, "dev-stats-1");
    ui.call(
        "pluginLoad",
        &json!({
            "config": {
                "autoUpdate": false,
                "httpsOnly": false,
                "updateUrl": update_url,
                "statsUrl": stats_url,
            },
            "native": {
                "versionName": "1.0.0",
                "versionCode": "20",
                "noBackupDir": root.join("nobackup").to_string_lossy(),
                "trackUncleanExits": false,
            },
        }),
    )
    .unwrap();
    ui.wait_for_cleanup_for_tests();
    ui.call("statsSend", &json!({ "action": "fg_event" })).unwrap();
    ui.call("statsPersist", &json!({})).unwrap();

    headless.call("statsShutdown", &json!({})).unwrap();
    drop(headless);

    let on_disk = read_stats_actions_from_disk(&stats_file);
    assert!(on_disk.contains(&"initial_persisted".to_string()), "{on_disk:?}");
    assert!(on_disk.contains(&"fg_event".to_string()), "{on_disk:?}");

    stats_status.store(200, std::sync::atomic::Ordering::SeqCst);
    ui.call("statsFlush", &json!({})).unwrap();
    let got = received.lock().unwrap().clone();
    assert_eq!(
        got.iter().filter(|a| a.as_str() == "initial_persisted").count(),
        1,
        "initial_persisted must be sent exactly once: {got:?}"
    );
    assert_eq!(
        got.iter().filter(|a| a.as_str() == "fg_event").count(),
        1,
        "fg_event must be sent exactly once: {got:?}"
    );
}

#[test]
fn stats_ownership_headless_hands_unsent_events_to_live_ui_owner_on_close() {
    let stats_status = Arc::new(std::sync::atomic::AtomicU16::new(503));
    let stats_status_srv = stats_status.clone();
    let received = Arc::new(Mutex::new(Vec::<String>::new()));
    let received_srv = received.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(500, json!({ "error": "server_error" })),
        "/stats" => {
            let status = stats_status_srv.load(std::sync::atomic::Ordering::SeqCst);
            if status == 200 {
                if let Value::Array(items) = req.json() {
                    let mut guard = received_srv.lock().unwrap();
                    for item in items {
                        if let Some(action) = item.get("action").and_then(Value::as_str) {
                            guard.push(action.to_string());
                        }
                    }
                }
            }
            FakeServer::json(status, json!({ "ok": status == 200 }))
        }
        _ => (404, vec![], vec![]),
    });

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let stats_url = format!("{}/stats", server.url);
    let update_url = format!("{}/updates", server.url);
    let host = Arc::new(capgo_updater_core::host::MemoryHost::default());

    let ui = make_shared_stats_engine(host.clone(), root, &stats_url, "dev-stats-2");
    ui.call(
        "pluginLoad",
        &json!({
            "config": {
                "autoUpdate": false,
                "httpsOnly": false,
                "updateUrl": update_url,
                "statsUrl": stats_url,
            },
            "native": {
                "versionName": "1.0.0",
                "versionCode": "20",
                "noBackupDir": root.join("nobackup").to_string_lossy(),
                "trackUncleanExits": false,
            },
        }),
    )
    .unwrap();
    ui.wait_for_cleanup_for_tests();
    ui.call("statsSend", &json!({ "action": "ui_event" })).unwrap();

    let headless = make_shared_stats_engine(host.clone(), root, &stats_url, "dev-stats-2");
    let _ = headless
        .call(
            "headlessUpdateCheck",
            &json!({
                "config": {
                    "autoUpdate": "atBackground",
                    "httpsOnly": false,
                    "updateUrl": update_url,
                    "statsUrl": stats_url,
                },
                "native": { "versionName": "1.0.0", "versionCode": "20" },
            }),
        )
        .unwrap();
    headless.call("statsShutdown", &json!({})).unwrap();
    drop(headless);

    stats_status.store(200, std::sync::atomic::Ordering::SeqCst);
    ui.call("statsFlush", &json!({})).unwrap();
    let got = received.lock().unwrap().clone();
    assert!(got.contains(&"ui_event".to_string()), "{got:?}");
    assert!(got.contains(&"update_check_error".to_string()), "{got:?}");
}

#[test]
fn stats_ownership_headless_close_after_ui_exit_preserves_or_merges_disk() {
    // Subcase A: headless exits with empty queue after UI exited -> UI's persisted event survives.
    {
        let server = FakeServer::start(move |req| match req.url.as_str() {
            "/updates" => FakeServer::json(
                200,
                json!({ "error": "no_new_version_available", "kind": "up_to_date" }),
            ),
            "/stats" => FakeServer::json(503, json!({})),
            _ => (404, vec![], vec![]),
        });
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let stats_file = root.join("capgo_pending_stats.json");
        let stats_url = format!("{}/stats", server.url);
        let update_url = format!("{}/updates", server.url);
        let host = Arc::new(capgo_updater_core::host::MemoryHost::default());

        let ui = make_shared_stats_engine(host.clone(), root, &stats_url, "dev-stats-3a");
        ui.call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "httpsOnly": false,
                    "updateUrl": update_url,
                    "statsUrl": stats_url,
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "20",
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
        ui.wait_for_cleanup_for_tests();
        ui.call("statsSend", &json!({ "action": "ui_only_event" })).unwrap();

        let headless = make_shared_stats_engine(host.clone(), root, &stats_url, "dev-stats-3a");
        let _ = headless
            .call(
                "headlessUpdateCheck",
                &json!({
                    "config": {
                        "autoUpdate": "atBackground",
                        "httpsOnly": false,
                        "updateUrl": update_url,
                        "statsUrl": stats_url,
                    },
                    "native": { "versionName": "1.0.0", "versionCode": "20" },
                }),
            )
            .unwrap();

        ui.call("statsShutdown", &json!({})).unwrap();
        drop(ui);
        headless.call("statsShutdown", &json!({})).unwrap();
        drop(headless);

        let on_disk = read_stats_actions_from_disk(&stats_file);
        assert!(on_disk.contains(&"ui_only_event".to_string()), "{on_disk:?}");
    }

    // Subcase B: headless queues an event after UI exited -> both UI and headless events merged on disk.
    {
        let (started_tx, started_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let started_tx = Arc::new(Mutex::new(Some(started_tx)));
        let release_rx = Arc::new(Mutex::new(Some(release_rx)));
        let server = FakeServer::start(move |req| match req.url.as_str() {
            "/updates" => {
                if let Some(tx) = started_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                }
                if let Some(rx) = release_rx.lock().unwrap().take() {
                    let _ = rx.recv_timeout(Duration::from_secs(5));
                }
                FakeServer::json(500, json!({ "error": "server_error" }))
            }
            "/stats" => FakeServer::json(503, json!({})),
            _ => (404, vec![], vec![]),
        });
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let stats_file = root.join("capgo_pending_stats.json");
        let stats_url = format!("{}/stats", server.url);
        let update_url = format!("{}/updates", server.url);
        let host = Arc::new(capgo_updater_core::host::MemoryHost::default());

        let ui = make_shared_stats_engine(host.clone(), root, &stats_url, "dev-stats-3b");
        ui.call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "httpsOnly": false,
                    "updateUrl": update_url,
                    "statsUrl": stats_url,
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "20",
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
        ui.wait_for_cleanup_for_tests();
        ui.call("statsSend", &json!({ "action": "ui_first_event" })).unwrap();

        let headless = make_shared_stats_engine(host.clone(), root, &stats_url, "dev-stats-3b");
        let bg = headless.clone();
        let bg_update_url = update_url.clone();
        let bg_stats_url = stats_url.clone();
        let handle = std::thread::spawn(move || {
            let _ = bg
                .call(
                    "headlessUpdateCheck",
                    &json!({
                        "config": {
                            "autoUpdate": "atBackground",
                            "httpsOnly": false,
                            "updateUrl": bg_update_url,
                            "statsUrl": bg_stats_url,
                        },
                        "native": { "versionName": "1.0.0", "versionCode": "20" },
                    }),
                )
                .unwrap();
        });
        started_rx.recv_timeout(Duration::from_secs(5)).unwrap();

        ui.call("statsShutdown", &json!({})).unwrap();
        drop(ui);
        let _ = release_tx.send(());
        handle.join().unwrap();

        headless.call("statsShutdown", &json!({})).unwrap();
        drop(headless);

        let on_disk = read_stats_actions_from_disk(&stats_file);
        assert!(on_disk.contains(&"ui_first_event".to_string()), "{on_disk:?}");
        assert!(on_disk.contains(&"update_check_error".to_string()), "{on_disk:?}");
    }
}

#[test]
fn set_preview_reload_failure_restores_state_and_superseding_skips_stale_restore() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, MemoryHost,
    };

    // Subcase A: reload failure restores previous current, target status, appId, preview mode, and clears liveBundle.
    {
        let p = Plugin::load(json!({
            "appId": "app.live.orig",
            "autoUpdate": false,
            "allowPreview": true,
            "resetWhenUpdate": false,
            "autoDeleteFailed": false,
        }));
        let live_id = "live000001";
        let prev_id = "prev000001";
        p.t.install_bundle(live_id, "1.0.1", "success");
        p.t.install_bundle(prev_id, "2.0.0-preview", "success");
        p.resolve("set", json!({ "id": live_id }));
        p.resolve("notifyAppReady", json!({ "loadGeneration": p.last_generation() }));
        assert_eq!(p.current()["id"], live_id);

        // Register prev000001 in PREVIEW_SESSIONS with its own appId, then leave preview back to live000001.
        p.resolve(
            "startPreviewSession",
            json!({ "appId": "app.preview.alt", "name": "Preview 1" }),
        );
        p.resolve("set", json!({ "id": prev_id }));
        p.resolve("resetPreview", json!({}));
        // Restore prev000001's stored status to "success" so we verify failed setPreview restores it.
        p.t.call(
            "bundleSave",
            json!({ "id": prev_id, "bundle": { "id": prev_id, "version": "2.0.0-preview", "downloaded": "2024-01-01T00:00:00.000Z", "checksum": "abc", "status": "success" } }),
        );
        assert_eq!(p.current()["id"], live_id);
        assert_eq!(p.t.call("previewSessionActive", json!({}))["active"], false);

        // Fail reload on setPreview.
        p.t.host.reply_to_hook("applyBundle", json!({ "ok": false }));
        let err = p.reject("setPreview", json!({ "id": prev_id }));
        assert!(
            err["message"].as_str().unwrap_or_default().contains("Reload failed"),
            "{err}"
        );
        assert_eq!(p.current()["id"], live_id);
        assert_eq!(p.t.call("previewSessionActive", json!({}))["active"], false);
        let prev_bundle = p.resolve("list", json!({ "raw": true }))["bundles"]
            .as_array()
            .unwrap()
            .iter()
            .find(|b| b["id"] == prev_id)
            .cloned()
            .unwrap();
        assert_eq!(prev_bundle["status"], "success", "{prev_bundle}");
        let previews = p.resolve("listPreviews", json!({}));
        assert!(
            previews.get("liveBundle").is_none() || previews["liveBundle"].is_null(),
            "{previews}"
        );

        let req_before = p.backend.server.requests.lock().unwrap().len();
        let _ = p.method("getLatest", json!({}));
        let latest_req = p
            .backend
            .server
            .requests
            .lock()
            .unwrap()
            .iter()
            .skip(req_before)
            .find(|req| req.url.starts_with("/updates"))
            .cloned()
            .expect("getLatest should hit /updates");
        assert_eq!(latest_req.json()["app_id"], "app.live.orig");
    }

    // Subcase B: superseding set() during setPreview's in-flight reload prevents stale restore or preview activation.
    for reload_ok in [false, true] {
        struct SupersedingPreviewHost {
            inner: Arc<MemoryHost>,
            entered_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
            release_rx: Mutex<Option<std::sync::mpsc::Receiver<()>>>,
            reload_ok: bool,
        }

        impl Host for SupersedingPreviewHost {
            fn log(&self, level: capgo_updater_core::host::LogLevel, message: &str) {
                self.inner.log(level, message);
            }
            fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
            fn emit_retained(&self, event: &str, payload: &Value) {
                self.inner.emit_retained(event, payload);
            }
            fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
                if name == "applyBundle" && payload["path"].as_str().unwrap_or_default().ends_with("prev000001") {
                    if let Some(tx) = self.entered_tx.lock().unwrap().take() {
                        let _ = tx.send(());
                        if let Some(rx) = self.release_rx.lock().unwrap().take() {
                            let _ = rx.recv_timeout(Duration::from_secs(5));
                        }
                        return Some(json!({ "ok": self.reload_ok }));
                    }
                }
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

        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let inner = Arc::new(MemoryHost::default());
        inner.reply_to_hook("applyBundle", json!({ "ok": true }));
        inner.reply_to_hook("previewNotice", json!({ "shown": true }));
        let host = Arc::new(SupersedingPreviewHost {
            inner: inner.clone(),
            entered_tx: Mutex::new(None),
            release_rx: Mutex::new(None),
            reload_ok,
        });
        let engine = AbiEngine::new(
            host.clone(),
            &json!({
                "platform": "ios",
                "appId": "app.live.orig",
                "pluginVersion": "8.0.0",
                "versionBuild": "1.0.0",
                "versionCode": "10",
                "versionOs": "14",
                "deviceId": "device-1",
                "builtinServerPath": "",
                "bundleRoot": root.join("versions").to_string_lossy(),
                "storageRoot": root.to_string_lossy(),
                "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
                "httpsOnly": false,
            }),
        )
        .unwrap();
        let backend = Backend::start();
        engine
            .call(
                "pluginLoad",
                &json!({
                    "config": {
                        "appId": "app.live.orig",
                        "autoUpdate": false,
                        "allowPreview": true,
                        "resetWhenUpdate": false,
                        "autoDeleteFailed": false,
                        "httpsOnly": false,
                        "updateUrl": format!("{}/updates", backend.server.url),
                        "statsUrl": format!("{}/stats", backend.server.url),
                        "channelUrl": format!("{}/channel_self", backend.server.url),
                    },
                    "native": { "versionName": "1.0.0", "versionCode": "10", "noBackupDir": root.join("nobackup").to_string_lossy(), "trackUncleanExits": false },
                }),
            )
            .unwrap();
        engine
            .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
            .unwrap();

        for (id, version) in [
            ("live000001", "1.0.1"),
            ("prev000001", "2.0.0-preview"),
            ("newer00002", "3.0.0"),
        ] {
            let bundle_dir = root.join("versions").join(id);
            std::fs::create_dir_all(&bundle_dir).unwrap();
            std::fs::write(bundle_dir.join("index.html"), "<html></html>").unwrap();
            engine
                .call(
                    "bundleSave",
                    &json!({ "id": id, "bundle": { "id": id, "version": version, "downloaded": "2024-01-01T00:00:00.000Z", "checksum": "abc", "status": "success" } }),
                )
                .unwrap();
        }
        engine
            .call(
                "pluginMethod",
                &json!({ "name": "set", "args": { "id": "live000001" } }),
            )
            .unwrap();
        engine
            .call(
                "pluginMethod",
                &json!({ "name": "startPreviewSession", "args": { "appId": "app.preview.alt" } }),
            )
            .unwrap();
        engine
            .call(
                "pluginMethod",
                &json!({ "name": "set", "args": { "id": "prev000001" } }),
            )
            .unwrap();
        engine
            .call("pluginMethod", &json!({ "name": "resetPreview", "args": {} }))
            .unwrap();

        let (entered_tx, entered_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        *host.entered_tx.lock().unwrap() = Some(entered_tx);
        *host.release_rx.lock().unwrap() = Some(release_rx);

        let worker_engine = engine.clone();
        let preview_call = std::thread::spawn(move || {
            worker_engine
                .call(
                    "pluginMethod",
                    &json!({ "name": "setPreview", "args": { "id": "prev000001" } }),
                )
                .unwrap()
        });
        entered_rx.recv_timeout(Duration::from_secs(5)).unwrap();

        let set_res = engine
            .call(
                "pluginMethod",
                &json!({ "name": "set", "args": { "id": "newer00002" } }),
            )
            .unwrap();
        assert!(set_res.get("resolve").is_some(), "superseding set failed: {set_res}");
        let _ = release_tx.send(());

        let preview_res = preview_call.join().unwrap();
        assert!(
            preview_res.get("reject").is_some(),
            "reload_ok={reload_ok}: superseded setPreview must reject, got {preview_res}"
        );
        assert_eq!(
            engine.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
            "newer00002",
            "reload_ok={reload_ok}"
        );
        assert_eq!(
            engine.call("previewSessionActive", &json!({})).unwrap()["active"],
            false,
            "reload_ok={reload_ok}"
        );
        let previews = engine
            .call("pluginMethod", &json!({ "name": "listPreviews", "args": {} }))
            .unwrap()["resolve"]
            .clone();
        assert!(
            previews.get("liveBundle").is_none() || previews["liveBundle"].is_null(),
            "reload_ok={reload_ok}: {previews}"
        );
    }
}

#[test]
fn set_and_update_preview_reload_failure_restores_previous_state() {
    // Subcase A: set() reload failure restores previous current and target status without emitting `set`.
    {
        let p = Plugin::load(json!({
            "autoUpdate": false,
            "resetWhenUpdate": false,
            "autoDeleteFailed": false,
        }));
        let live_id = "live000001";
        let cand_id = "cand000002";
        p.t.install_bundle(live_id, "1.0.1", "success");
        p.t.install_bundle(cand_id, "2.0.0", "success");
        p.resolve("set", json!({ "id": live_id }));
        p.resolve("notifyAppReady", json!({ "loadGeneration": p.last_generation() }));
        assert_eq!(p.current()["id"], live_id);

        let set_events_before = p.events("set").len();
        p.t.host.reply_to_hook("applyBundle", json!({ "ok": false }));
        let err = p.reject("set", json!({ "id": cand_id }));
        assert!(
            err["message"].as_str().unwrap_or_default().contains("Reload failed"),
            "{err}"
        );
        assert_eq!(p.current()["id"], live_id);
        let cand_bundle = p.resolve("list", json!({ "raw": true }))["bundles"]
            .as_array()
            .unwrap()
            .iter()
            .find(|b| b["id"] == cand_id)
            .cloned()
            .unwrap();
        assert_eq!(cand_bundle["status"], "success", "{cand_bundle}");
        assert_eq!(p.events("set").len(), set_events_before);
    }

    // Subcase B: updatePreview() reload failure on an active preview restores previous preview and downloaded status.
    {
        let next_zip = web_bundle("preview-3.1.0");
        let next_checksum = sha256(&next_zip);
        let next_zip_srv = next_zip.clone();
        let payload_server_url = Arc::new(Mutex::new(String::new()));
        let payload_server_url_srv = payload_server_url.clone();
        let payload_server = FakeServer::start(move |req| match req.url.as_str() {
            "/preview.json" => {
                let base = payload_server_url_srv.lock().unwrap().clone();
                FakeServer::json(
                    200,
                    json!({
                        "version": "3.1.0-preview",
                        "url": format!("{base}/preview.zip"),
                        "checksum": next_checksum,
                    }),
                )
            }
            "/preview.zip" => (200, vec![], next_zip_srv.clone()),
            _ => (404, vec![], vec![]),
        });
        *payload_server_url.lock().unwrap() = payload_server.url.clone();

        let p = Plugin::load(json!({
            "autoUpdate": false,
            "allowPreview": true,
            "resetWhenUpdate": false,
            "autoDeleteFailed": false,
        }));
        let prev_id = "prev000001";
        p.t.install_bundle(prev_id, "3.0.0-preview", "success");
        p.resolve(
            "startPreviewSession",
            json!({
                "name": "PR 99",
                "payloadUrl": format!("{}/preview.json", payload_server.url),
            }),
        );
        p.resolve("set", json!({ "id": prev_id }));
        assert_eq!(p.current()["id"], prev_id);
        assert_eq!(p.t.call("previewSessionActive", json!({}))["active"], true);

        p.t.host.reply_to_hook("applyBundle", json!({ "ok": false }));
        let err = p.reject("updatePreview", json!({ "id": prev_id }));
        assert!(
            err["message"].as_str().unwrap_or_default().contains("Reload failed"),
            "{err}"
        );
        assert_eq!(p.current()["id"], prev_id);
        assert_eq!(p.t.call("previewSessionActive", json!({}))["active"], true);
        let previews = p.resolve("listPreviews", json!({}));
        assert_eq!(previews["current"]["id"], prev_id, "{previews}");
        let downloaded = p.resolve("list", json!({ "raw": true }))["bundles"]
            .as_array()
            .unwrap()
            .iter()
            .find(|b| b["version"] == "3.1.0-preview")
            .cloned()
            .expect("downloaded preview bundle missing");
        assert_eq!(downloaded["status"], "pending", "{downloaded}");
    }
}

#[test]
fn stats_ownership_unloaded_scheduled_worker_preserves_ui_pending_stats_on_503() {
    let zip = web_bundle("sched-stats-9.88.1");
    let checksum = sha256(&zip);
    let zip_srv = zip.clone();
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_srv = url_holder.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => {
            let base = url_holder_srv.lock().unwrap().clone();
            FakeServer::json(
                200,
                json!({
                    "version": "9.88.1",
                    "url": format!("{base}/sched.zip"),
                    "checksum": checksum,
                }),
            )
        }
        "/sched.zip" => (200, vec![], zip_srv.clone()),
        "/stats" => FakeServer::json(503, json!({})),
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let stats_file = root.join("capgo_pending_stats.json");
    let stats_url = format!("{}/stats", server.url);
    let update_url = format!("{}/updates", server.url);
    let host = Arc::new(capgo_updater_core::host::MemoryHost::default());
    host.reply_to_hook("scheduleDownload", json!({ "scheduled": true }));
    host.reply_to_hook("applyBundle", json!({ "ok": true }));
    host.reply_to_hook("previewNotice", json!({ "shown": true }));

    let ui = make_shared_stats_engine(host.clone(), root, &stats_url, "dev-sched-stats");
    ui.call(
        "pluginLoad",
        &json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "resetWhenUpdate": false,
                "autoDeleteFailed": false,
                "updateUrl": update_url,
                "statsUrl": stats_url,
            },
            "native": {
                "versionName": "1.0.0",
                "versionCode": "20",
                "noBackupDir": root.join("nobackup").to_string_lossy(),
                "trackUncleanExits": false,
            },
        }),
    )
    .unwrap();
    ui.call("statsSend", &json!({ "action": "ui_persisted_before_worker" }))
        .unwrap();
    ui.call("appForeground", &json!({})).unwrap();
    let mut job_id = String::new();
    wait_until("scheduled download job", || {
        if let Some(id) = host
            .hooks_named("scheduleDownload")
            .last()
            .and_then(|hook| hook["id"].as_str())
        {
            let job_path = root.join("capgo_download_jobs").join(format!("{id}.json"));
            if job_path.exists() {
                job_id = id.to_string();
                return true;
            }
        }
        false
    });
    ui.call("detachScheduledDownloads", &json!({})).unwrap();
    ui.call("statsShutdown", &json!({})).unwrap();
    drop(ui);

    let before_worker = read_stats_actions_from_disk(&stats_file);
    assert!(
        before_worker.contains(&"ui_persisted_before_worker".to_string()),
        "{before_worker:?}"
    );

    let worker = make_shared_stats_engine(host.clone(), root, &stats_url, "dev-sched-stats");
    let reply = worker.call("runScheduledDownload", &json!({ "id": job_id })).unwrap();
    assert_eq!(reply["result"], "success", "{reply}");
    worker.call("statsShutdown", &json!({})).unwrap();
    drop(worker);

    let after_worker = read_stats_actions_from_disk(&stats_file);
    assert!(
        after_worker.contains(&"ui_persisted_before_worker".to_string()),
        "{after_worker:?}"
    );
    assert!(
        after_worker.contains(&"download_complete".to_string()),
        "{after_worker:?}"
    );
}

#[test]
fn stats_ownership_concurrent_ui_and_headless_shutdown_loses_zero_events() {
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({ "error": "no_new_version_available", "kind": "up_to_date" }),
        ),
        "/stats" => FakeServer::json(503, json!({})),
        _ => (404, vec![], vec![]),
    });
    let stats_url = format!("{}/stats", server.url);
    let update_url = format!("{}/updates", server.url);

    for iter in 0..64 {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let stats_file = root.join("capgo_pending_stats.json");
        let host = Arc::new(capgo_updater_core::host::MemoryHost::default());
        let device_id = format!("dev-race-{iter}");

        let ui = make_shared_stats_engine(host.clone(), root, &stats_url, &device_id);
        ui.call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "httpsOnly": false,
                    "resetWhenUpdate": false,
                    "autoDeleteFailed": false,
                    "updateUrl": update_url,
                    "statsUrl": stats_url,
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "20",
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
        let ui_action = format!("ui_event_{iter}");
        ui.call("statsSend", &json!({ "action": ui_action })).unwrap();

        let headless = make_shared_stats_engine(host.clone(), root, &stats_url, &device_id);
        let _ = headless
            .call(
                "headlessUpdateCheck",
                &json!({
                    "config": {
                        "autoUpdate": "atBackground",
                        "httpsOnly": false,
                        "updateUrl": update_url,
                        "statsUrl": stats_url,
                    },
                    "native": { "versionName": "1.0.0", "versionCode": "20" },
                }),
            )
            .unwrap();
        let hl_action = format!("hl_event_{iter}");
        headless.call("statsSend", &json!({ "action": hl_action })).unwrap();

        let explicit_shutdown = iter % 2 == 0;
        let barrier = Arc::new(std::sync::Barrier::new(2));
        let b1 = barrier.clone();
        let b2 = barrier.clone();
        let t_ui = std::thread::spawn(move || {
            b1.wait();
            if explicit_shutdown {
                ui.call("statsShutdown", &json!({})).unwrap();
            }
            drop(ui);
        });
        let t_hl = std::thread::spawn(move || {
            b2.wait();
            if explicit_shutdown {
                headless.call("statsShutdown", &json!({})).unwrap();
            }
            drop(headless);
        });
        t_ui.join().unwrap();
        t_hl.join().unwrap();

        let on_disk = read_stats_actions_from_disk(&stats_file);
        assert!(
            on_disk.contains(&ui_action),
            "iter {iter} (explicit={explicit_shutdown}) missing {ui_action}: {on_disk:?}"
        );
        assert!(
            on_disk.contains(&hl_action),
            "iter {iter} (explicit={explicit_shutdown}) missing {hl_action}: {on_disk:?}"
        );
    }
}

#[test]
fn set_timeout_with_reload_waits_for_app_ready_marks_error_and_rolls_back() {
    let p = Plugin::load_with(
        json!({
            "autoUpdate": false,
            "appReadyTimeout": 250,
            "resetWhenUpdate": false,
            "autoDeleteFailed": false,
        }),
        json!({
            "reloadWaitsForAppReady": true,
            "pendingBundleMinAppReadyTimeoutMs": 250,
        }),
    );
    let id = "cand000001";
    p.t.install_bundle(id, "2.0.0", "pending");
    let err = p.reject("set", json!({ "id": id }));
    assert!(
        err["message"].as_str().unwrap_or_default().contains("Reload failed"),
        "{err}"
    );
    wait_until("rollback to builtin", || p.current()["id"] == "builtin");
    wait_until("updateFailed event", || !p.events("updateFailed").is_empty());
    std::thread::sleep(Duration::from_millis(100));
    assert_eq!(p.events("updateFailed").len(), 1);
    let failed = p.resolve("list", json!({ "raw": true }))["bundles"]
        .as_array()
        .unwrap()
        .iter()
        .find(|b| b["id"] == id)
        .cloned()
        .expect("bundle missing from list");
    assert_eq!(failed["status"], "error", "{failed}");
}

#[test]
fn set_backgrounded_during_reload_wait_keeps_new_bundle_current() {
    let p = Plugin::load_with(
        json!({
            "autoUpdate": false,
            "appReadyTimeout": 300,
            "resetWhenUpdate": false,
            "autoDeleteFailed": false,
        }),
        json!({
            "reloadWaitsForAppReady": true,
            "pendingBundleMinAppReadyTimeoutMs": 300,
        }),
    );
    let id = "bgcand0001";
    p.t.install_bundle(id, "2.0.0", "pending");
    let engine = p.t.engine.clone();
    let set_thread = std::thread::spawn(move || {
        engine
            .call("pluginMethod", &json!({ "name": "set", "args": { "id": id } }))
            .unwrap()
    });
    wait_until("appReloaded emitted", || !p.events("appReloaded").is_empty());
    p.background();
    let res = set_thread.join().unwrap();
    assert!(
        res.get("reject").is_some(),
        "set should reject when wait times out: {res}"
    );
    assert_eq!(p.current()["id"], id);
    assert_eq!(p.current()["status"], "pending");
    assert!(p.events("updateFailed").is_empty());
}

#[test]
fn failed_set_preview_rearms_app_ready_check_for_unconfirmed_live_bundle() {
    let p = Plugin::load_with(
        json!({
            "autoUpdate": false,
            "allowPreview": true,
            "appReadyTimeout": 300,
            "resetWhenUpdate": false,
            "autoDeleteFailed": false,
        }),
        json!({
            "pendingBundleMinAppReadyTimeoutMs": 300,
        }),
    );
    let prev_id = "prev000001";
    let live_id = "live000001";
    p.t.install_bundle(prev_id, "2.0.0-preview", "success");
    p.t.install_bundle(live_id, "1.0.1", "pending");
    p.resolve("startPreviewSession", json!({ "name": "Preview 1" }));
    p.resolve("set", json!({ "id": prev_id }));
    p.resolve("resetPreview", json!({}));
    p.resolve("notifyAppReady", json!({ "loadGeneration": p.last_generation() }));

    p.resolve("set", json!({ "id": live_id }));
    assert_eq!(p.current()["id"], live_id);

    p.t.host.reply_to_hook("applyBundle", json!({ "ok": false }));
    let err = p.reject("setPreview", json!({ "id": prev_id }));
    assert!(
        err["message"].as_str().unwrap_or_default().contains("Reload failed"),
        "{err}"
    );
    p.t.host.reply_to_hook("applyBundle", json!({ "ok": true }));
    assert_eq!(p.current()["id"], live_id);
    wait_until("unconfirmed live bundle rolls back to builtin", || {
        p.current()["id"] == "builtin"
    });
    wait_until("updateFailed emitted for live bundle", || {
        !p.events("updateFailed").is_empty()
    });
}

#[test]
fn peer_engine_activation_during_apply_bundle_prevents_stale_restore() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, MemoryHost,
    };

    struct BlockingApplyHost {
        inner: Arc<MemoryHost>,
        entered_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        release_rx: Mutex<Option<std::sync::mpsc::Receiver<()>>>,
    }

    impl Host for BlockingApplyHost {
        fn log(&self, level: capgo_updater_core::host::LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn emit_retained(&self, event: &str, payload: &Value) {
            self.inner.emit_retained(event, payload);
        }
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" && payload["path"].as_str().unwrap_or_default().ends_with("cand000001") {
                if let Some(tx) = self.entered_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                    if let Some(rx) = self.release_rx.lock().unwrap().take() {
                        let _ = rx.recv_timeout(Duration::from_secs(5));
                    }
                    return Some(json!({ "ok": false }));
                }
            }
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

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let inner = Arc::new(MemoryHost::default());
    inner.reply_to_hook("applyBundle", json!({ "ok": true }));
    let (entered_tx, entered_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel();
    let host_a = Arc::new(BlockingApplyHost {
        inner: inner.clone(),
        entered_tx: Mutex::new(Some(entered_tx)),
        release_rx: Mutex::new(Some(release_rx)),
    });
    let make_config = || {
        json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "8.0.0",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "14",
            "deviceId": "device-peer",
            "builtinServerPath": "",
            "bundleRoot": root.join("versions").to_string_lossy(),
            "storageRoot": root.to_string_lossy(),
            "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
            "httpsOnly": false,
        })
    };
    let engine_a = AbiEngine::new(host_a, &make_config()).unwrap();
    let engine_b = AbiEngine::new(inner.clone(), &make_config()).unwrap();
    let backend = Backend::start();
    for (id, version) in [("cand000001", "2.0.0"), ("peer000002", "3.0.0")] {
        let bundle_dir = root.join("versions").join(id);
        std::fs::create_dir_all(&bundle_dir).unwrap();
        std::fs::write(bundle_dir.join("index.html"), "<html></html>").unwrap();
        engine_a
            .call(
                "bundleSave",
                &json!({ "id": id, "bundle": { "id": id, "version": version, "downloaded": "2024-01-01T00:00:00.000Z", "checksum": "abc", "status": "success" } }),
            )
            .unwrap();
    }
    engine_a
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "resetWhenUpdate": false,
                    "autoDeleteFailed": false,
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", backend.server.url),
                    "statsUrl": format!("{}/stats", backend.server.url),
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    engine_a.wait_for_cleanup_for_tests();

    let worker_a = engine_a.clone();
    let set_thread = std::thread::spawn(move || {
        worker_a
            .call(
                "pluginMethod",
                &json!({ "name": "set", "args": { "id": "cand000001" } }),
            )
            .unwrap()
    });
    entered_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    assert_eq!(
        engine_b.call("bundleSet", &json!({ "id": "peer000002" })).unwrap()["set"],
        true
    );
    let _ = release_tx.send(());

    let res = set_thread.join().unwrap();
    assert!(res.get("reject").is_some(), "set must reject when hook failed: {res}");
    assert_eq!(
        engine_b.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
        "peer000002"
    );
    assert_eq!(
        engine_a.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
        "peer000002"
    );
}

#[test]
fn reentering_next_from_host_log_and_will_switch_bundle_does_not_deadlock() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, MemoryHost,
    };

    struct ReentryHost {
        inner: Arc<MemoryHost>,
        engine: Mutex<Option<std::sync::Weak<AbiEngine>>>,
        log_reentered: std::sync::atomic::AtomicBool,
        switch_reentered: std::sync::atomic::AtomicBool,
    }

    impl Host for ReentryHost {
        fn log(&self, level: capgo_updater_core::host::LogLevel, message: &str) {
            self.inner.log(level, message);
            if message.contains("already the current successful bundle")
                && !self.log_reentered.swap(true, std::sync::atomic::Ordering::SeqCst)
            {
                if let Some(engine) = self.engine.lock().unwrap().as_ref().and_then(|w| w.upgrade()) {
                    let res = engine
                        .call(
                            "pluginMethod",
                            &json!({ "name": "next", "args": { "id": "lognext001" } }),
                        )
                        .unwrap();
                    assert!(res.get("resolve").is_some(), "re-entrant next from log rejected: {res}");
                }
            }
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
            if path.ends_with("curr000001") && !self.switch_reentered.swap(true, std::sync::atomic::Ordering::SeqCst) {
                if let Some(engine) = self.engine.lock().unwrap().as_ref().and_then(|w| w.upgrade()) {
                    let res = engine
                        .call(
                            "pluginMethod",
                            &json!({ "name": "next", "args": { "id": "swnext0001" } }),
                        )
                        .unwrap();
                    assert!(
                        res.get("resolve").is_some(),
                        "re-entrant next from willSwitchBundle rejected: {res}"
                    );
                }
            }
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

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let inner = Arc::new(MemoryHost::default());
    inner.reply_to_hook("applyBundle", json!({ "ok": true }));
    let host = Arc::new(ReentryHost {
        inner,
        engine: Mutex::new(None),
        log_reentered: std::sync::atomic::AtomicBool::new(false),
        switch_reentered: std::sync::atomic::AtomicBool::new(false),
    });
    let engine = AbiEngine::new(
        host.clone(),
        &json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "8.0.0",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "14",
            "deviceId": "device-reentry",
            "builtinServerPath": "",
            "bundleRoot": root.join("versions").to_string_lossy(),
            "storageRoot": root.to_string_lossy(),
            "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
            "httpsOnly": false,
        }),
    )
    .unwrap();
    *host.engine.lock().unwrap() = Some(Arc::downgrade(&engine));
    let backend = Backend::start();
    for (id, version) in [
        ("curr000001", "1.0.1"),
        ("swnext0001", "2.0.0"),
        ("lognext001", "3.0.0"),
    ] {
        let bundle_dir = root.join("versions").join(id);
        std::fs::create_dir_all(&bundle_dir).unwrap();
        std::fs::write(bundle_dir.join("index.html"), "<html></html>").unwrap();
        engine
            .call(
                "bundleSave",
                &json!({ "id": id, "bundle": { "id": id, "version": version, "downloaded": "2024-01-01T00:00:00.000Z", "checksum": "abc", "status": "success" } }),
            )
            .unwrap();
    }
    engine
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "resetWhenUpdate": false,
                    "autoDeleteFailed": false,
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", backend.server.url),
                    "statsUrl": format!("{}/stats", backend.server.url),
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();

    let (done_tx, done_rx) = std::sync::mpsc::channel();
    let worker = engine.clone();
    let worker_inner = host.inner.clone();
    std::thread::spawn(move || {
        let set_res = worker
            .call(
                "pluginMethod",
                &json!({ "name": "set", "args": { "id": "curr000001" } }),
            )
            .unwrap();
        assert!(set_res.get("resolve").is_some(), "{set_res}");
        assert_eq!(worker.call("bundleNext", &json!({})).unwrap()["id"], "swnext0001");
        let gen = worker_inner
            .hooks_named("applyBundle")
            .last()
            .and_then(|hook| hook["readyGeneration"].as_i64())
            .unwrap();
        worker
            .call(
                "pluginMethod",
                &json!({ "name": "notifyAppReady", "args": { "loadGeneration": gen } }),
            )
            .unwrap();
        let next_res = worker
            .call(
                "pluginMethod",
                &json!({ "name": "next", "args": { "id": "curr000001" } }),
            )
            .unwrap();
        assert!(next_res.get("resolve").is_some(), "{next_res}");
        let _ = done_tx.send(());
    });
    done_rx
        .recv_timeout(Duration::from_secs(5))
        .expect("re-entrant next deadlocked");
    assert!(host.switch_reentered.load(std::sync::atomic::Ordering::SeqCst));
    assert!(host.log_reentered.load(std::sync::atomic::Ordering::SeqCst));
    assert_eq!(engine.call("bundleNext", &json!({})).unwrap()["id"], "lognext001");
}

#[test]
fn stopping_engine_before_plugin_load_stats_claim_preserves_live_owner_queue() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, MemoryHost,
    };

    struct PauseBeforeClaimHost {
        inner: Arc<MemoryHost>,
        entered_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        release_rx: Mutex<Option<std::sync::mpsc::Receiver<()>>>,
    }

    impl Host for PauseBeforeClaimHost {
        fn log(&self, level: capgo_updater_core::host::LogLevel, message: &str) {
            self.inner.log(level, message);
            if message.starts_with("Public key prefix:") {
                if let Some(tx) = self.entered_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                    if let Some(rx) = self.release_rx.lock().unwrap().take() {
                        let _ = rx.recv_timeout(Duration::from_secs(5));
                    }
                }
            }
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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

    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/stats" => FakeServer::json(503, json!({})),
        _ => (200, vec![], b"{}".to_vec()),
    });
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let stats_file = root.join("capgo_pending_stats.json");
    let stats_url = format!("{}/stats", server.url);
    let update_url = format!("{}/updates", server.url);
    let inner = Arc::new(MemoryHost::default());

    let engine_a = make_shared_stats_engine(inner.clone(), root, &stats_url, "dev-stop-claim");
    engine_a
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "httpsOnly": false,
                    "resetWhenUpdate": false,
                    "autoDeleteFailed": false,
                    "updateUrl": update_url,
                    "statsUrl": stats_url,
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "20",
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    let pending_before = engine_a.pending_stats_count();
    engine_a
        .call("statsSend", &json!({ "action": "live_owner_a_event" }))
        .unwrap();
    let pending_after_send = engine_a.pending_stats_count();
    assert_eq!(pending_after_send, pending_before + 1);

    let (entered_tx, entered_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel();
    let host_b = Arc::new(PauseBeforeClaimHost {
        inner: inner.clone(),
        entered_tx: Mutex::new(Some(entered_tx)),
        release_rx: Mutex::new(Some(release_rx)),
    });
    let engine_b = AbiEngine::new(
        host_b,
        &json!({
            "platform": "android",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "20",
            "versionOs": "15",
            "deviceId": "dev-stop-claim",
            "builtinServerPath": "public",
            "bundleRoot": root.join("versions").to_string_lossy(),
            "storageRoot": root.to_string_lossy(),
            "statsDir": root.to_string_lossy(),
            "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
            "statsUrl": stats_url,
            "httpsOnly": false,
        }),
    )
    .unwrap();
    let bg_b = engine_b.clone();
    let bg_root = root.to_path_buf();
    let bg_update = update_url.clone();
    let bg_stats = stats_url.clone();
    let pub_key = contract_public_key();
    let load_thread = std::thread::spawn(move || {
        bg_b.call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "httpsOnly": false,
                    "resetWhenUpdate": false,
                    "autoDeleteFailed": false,
                    "updateUrl": bg_update,
                    "statsUrl": bg_stats,
                    "publicKey": pub_key,
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "20",
                    "noBackupDir": bg_root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    });
    entered_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    engine_b.call("statsShutdown", &json!({})).unwrap();
    let _ = release_tx.send(());
    load_thread.join().unwrap();
    drop(engine_b);

    // Engine A must still own and preserve its queued event.
    assert_eq!(engine_a.pending_stats_count(), pending_after_send);
    engine_a.call("statsShutdown", &json!({})).unwrap();
    drop(engine_a);
    let on_disk = read_stats_actions_from_disk(&stats_file);
    assert!(on_disk.contains(&"live_owner_a_event".to_string()), "{on_disk:?}");
}

#[test]
fn stats_ownership_unloaded_scheduled_worker_early_exit_preserves_disk_stats() {
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/stats" => FakeServer::json(503, json!({})),
        _ => (200, vec![], b"{}".to_vec()),
    });
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let stats_file = root.join("capgo_pending_stats.json");
    let stats_url = format!("{}/stats", server.url);
    let update_url = format!("{}/updates", server.url);
    let host = Arc::new(capgo_updater_core::host::MemoryHost::default());

    let ui = make_shared_stats_engine(host.clone(), root, &stats_url, "dev-missing-job");
    ui.call(
        "pluginLoad",
        &json!({
            "config": {
                "autoUpdate": false,
                "httpsOnly": false,
                "resetWhenUpdate": false,
                "autoDeleteFailed": false,
                "updateUrl": update_url,
                "statsUrl": stats_url,
            },
            "native": {
                "versionName": "1.0.0",
                "versionCode": "20",
                "noBackupDir": root.join("nobackup").to_string_lossy(),
                "trackUncleanExits": false,
            },
        }),
    )
    .unwrap();
    ui.call("statsSend", &json!({ "action": "persisted_before_missing_job" }))
        .unwrap();
    ui.call("statsShutdown", &json!({})).unwrap();
    drop(ui);

    // Explicit statsShutdown + drop on unloaded worker with missing job.
    let worker1 = make_shared_stats_engine(host.clone(), root, &stats_url, "dev-missing-job");
    let reply1 = worker1
        .call("runScheduledDownload", &json!({ "id": "missingjob" }))
        .unwrap();
    assert_eq!(reply1["result"], "failure", "{reply1}");
    worker1.call("statsShutdown", &json!({})).unwrap();
    drop(worker1);
    let on_disk_1 = read_stats_actions_from_disk(&stats_file);
    assert!(
        on_disk_1.contains(&"persisted_before_missing_job".to_string()),
        "{on_disk_1:?}"
    );

    // Drop-only on unloaded worker with missing job.
    let worker2 = make_shared_stats_engine(host, root, &stats_url, "dev-missing-job");
    let reply2 = worker2
        .call("runScheduledDownload", &json!({ "id": "missingjob" }))
        .unwrap();
    assert_eq!(reply2["result"], "failure", "{reply2}");
    drop(worker2);
    let on_disk_2 = read_stats_actions_from_disk(&stats_file);
    assert!(
        on_disk_2.contains(&"persisted_before_missing_job".to_string()),
        "{on_disk_2:?}"
    );
}

#[test]
fn stats_ownership_peer_handover_during_plugin_load_restore_preserves_disk_and_no_duplicates() {
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({ "error": "no_new_version_available", "kind": "up_to_date" }),
        ),
        "/stats" => FakeServer::json(503, json!({})),
        _ => (404, vec![], vec![]),
    });
    let stats_url = format!("{}/stats", server.url);
    let update_url = format!("{}/updates", server.url);

    for iter in 0..32 {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let stats_file = root.join("capgo_pending_stats.json");
        let seeded_action = format!("seeded_disk_{iter}");
        let peer_action = format!("peer_handover_{iter}");
        std::fs::write(
            &stats_file,
            json!([{ "action": seeded_action, "timestamp": 1 }]).to_string(),
        )
        .unwrap();

        let host = Arc::new(capgo_updater_core::host::MemoryHost::default());
        let device_id = format!("dev-claim-race-{iter}");
        let headless = make_shared_stats_engine(host.clone(), root, &stats_url, &device_id);
        let _ = headless
            .call(
                "headlessUpdateCheck",
                &json!({
                    "config": {
                        "autoUpdate": "atBackground",
                        "httpsOnly": false,
                        "updateUrl": update_url,
                        "statsUrl": stats_url,
                    },
                    "native": { "versionName": "1.0.0", "versionCode": "20" },
                }),
            )
            .unwrap();
        headless.call("statsSend", &json!({ "action": peer_action })).unwrap();

        let ui = make_shared_stats_engine(host, root, &stats_url, &device_id);
        let barrier = Arc::new(std::sync::Barrier::new(2));
        let b1 = barrier.clone();
        let b2 = barrier.clone();
        let ui_thread = ui.clone();
        let ui_root = root.to_path_buf();
        let ui_update = update_url.clone();
        let ui_stats = stats_url.clone();
        let t_ui = std::thread::spawn(move || {
            b1.wait();
            ui_thread
                .call(
                    "pluginLoad",
                    &json!({
                        "config": {
                            "autoUpdate": false,
                            "httpsOnly": false,
                            "resetWhenUpdate": false,
                            "autoDeleteFailed": false,
                            "updateUrl": ui_update,
                            "statsUrl": ui_stats,
                        },
                        "native": {
                            "versionName": "1.0.0",
                            "versionCode": "20",
                            "noBackupDir": ui_root.join("nobackup").to_string_lossy(),
                            "trackUncleanExits": false,
                        },
                    }),
                )
                .unwrap();
        });
        let t_hl = std::thread::spawn(move || {
            b2.wait();
            headless.call("statsShutdown", &json!({})).unwrap();
            drop(headless);
        });
        t_ui.join().unwrap();
        t_hl.join().unwrap();

        ui.call("statsShutdown", &json!({})).unwrap();
        drop(ui);
        let on_disk = read_stats_actions_from_disk(&stats_file);
        assert_eq!(
            on_disk.iter().filter(|a| a.as_str() == seeded_action).count(),
            1,
            "iter {iter} wrong count for {seeded_action}: {on_disk:?}"
        );
        assert_eq!(
            on_disk.iter().filter(|a| a.as_str() == peer_action).count(),
            1,
            "iter {iter} wrong count for {peer_action}: {on_disk:?}"
        );
    }
}

#[test]
fn set_builtin_timeout_with_reload_waits_for_app_ready_restores_previous_bundle() {
    let p = Plugin::load_with(
        json!({
            "autoUpdate": false,
            "appReadyTimeout": 250,
            "resetWhenUpdate": false,
            "autoDeleteFailed": false,
        }),
        json!({
            "reloadWaitsForAppReady": true,
            "pendingBundleMinAppReadyTimeoutMs": 250,
        }),
    );
    let live_id = "live000001";
    p.t.install_bundle(live_id, "2.0.0", "success");
    let live_engine = p.t.engine.clone();
    let reloads_before = p.events("appReloaded").len();
    let set_live = std::thread::spawn(move || {
        live_engine
            .call("pluginMethod", &json!({ "name": "set", "args": { "id": live_id } }))
            .unwrap()
    });
    wait_until("appReloaded for live bundle", || {
        p.events("appReloaded").len() > reloads_before
    });
    p.resolve("notifyAppReady", json!({ "loadGeneration": p.last_generation() }));
    assert!(set_live.join().unwrap().get("resolve").is_some());
    assert_eq!(p.current()["id"], live_id);

    let err = p.reject("set", json!({ "id": "builtin" }));
    assert!(
        err["message"].as_str().unwrap_or_default().contains("Reload failed"),
        "{err}"
    );
    assert_eq!(p.current()["id"], live_id);
}

#[test]
fn reload_with_pending_timeout_and_background_with_reload_waits_for_app_ready() {
    // Subcase A: timeout marks pending bundle error, emits 1 updateFailed, clears next, and rolls back.
    {
        let p = Plugin::load_with(
            json!({
                "autoUpdate": false,
                "appReadyTimeout": 250,
                "resetWhenUpdate": false,
                "autoDeleteFailed": false,
            }),
            json!({
                "reloadWaitsForAppReady": true,
                "pendingBundleMinAppReadyTimeoutMs": 250,
            }),
        );
        let id = "next000001";
        p.t.install_bundle(id, "2.0.0", "pending");
        p.resolve("next", json!({ "id": id }));
        let err = p.reject("reload", json!({}));
        assert!(
            err["message"].as_str().unwrap_or_default().contains("Reload failed"),
            "{err}"
        );
        wait_until("rollback to builtin", || p.current()["id"] == "builtin");
        wait_until("updateFailed event", || !p.events("updateFailed").is_empty());
        std::thread::sleep(Duration::from_millis(100));
        assert_eq!(p.events("updateFailed").len(), 1);
        assert_eq!(p.resolve("getNextBundle", json!({})), Value::Null);
        let failed = p.resolve("list", json!({ "raw": true }))["bundles"]
            .as_array()
            .unwrap()
            .iter()
            .find(|b| b["id"] == id)
            .cloned()
            .expect("bundle missing from list");
        assert_eq!(failed["status"], "error", "{failed}");
    }

    // Subcase B: moving to background during reload() wait keeps the new bundle current.
    {
        let p = Plugin::load_with(
            json!({
                "autoUpdate": false,
                "appReadyTimeout": 300,
                "resetWhenUpdate": false,
                "autoDeleteFailed": false,
            }),
            json!({
                "reloadWaitsForAppReady": true,
                "pendingBundleMinAppReadyTimeoutMs": 300,
            }),
        );
        let id = "bgnext0001";
        p.t.install_bundle(id, "2.0.0", "pending");
        p.resolve("next", json!({ "id": id }));
        let engine = p.t.engine.clone();
        let reload_thread = std::thread::spawn(move || {
            engine
                .call("pluginMethod", &json!({ "name": "reload", "args": {} }))
                .unwrap()
        });
        wait_until("appReloaded emitted", || !p.events("appReloaded").is_empty());
        p.background();
        let res = reload_thread.join().unwrap();
        assert!(
            res.get("reject").is_some(),
            "reload should reject on wait timeout: {res}"
        );
        assert_eq!(p.current()["id"], id);
        assert_eq!(p.current()["status"], "pending");
        assert!(p.events("updateFailed").is_empty());
    }
}

#[test]
fn direct_update_timeout_with_reload_waits_for_app_ready_rolls_back_without_requeueing() {
    let p = Plugin::load_with(
        json!({
            "autoUpdate": "always",
            "appReadyTimeout": 250,
            "resetWhenUpdate": false,
            "autoDeleteFailed": false,
        }),
        json!({
            "reloadWaitsForAppReady": true,
            "pendingBundleMinAppReadyTimeoutMs": 250,
        }),
    );
    p.backend.offer("9.77.1", web_bundle("direct-timeout-9.77.1"));
    p.foreground();

    wait_until("direct update rolled back to builtin", || {
        !p.events("updateFailed").is_empty() && p.current()["id"] == "builtin"
    });
    std::thread::sleep(Duration::from_millis(100));
    assert_eq!(p.events("updateFailed").len(), 1);
    assert_eq!(p.resolve("getNextBundle", json!({})), Value::Null);
    let failed = p.resolve("list", json!({ "raw": true }))["bundles"]
        .as_array()
        .unwrap()
        .iter()
        .find(|b| b["version"] == "9.77.1")
        .cloned()
        .expect("downloaded bundle missing from list");
    assert_eq!(failed["status"], "error", "{failed}");
}

#[test]
fn direct_update_timeout_to_confirmed_bundle_restores_previous_live_bundle() {
    let p = Plugin::load_with(
        json!({
            "autoUpdate": "always",
            "appReadyTimeout": 250,
            "resetWhenUpdate": false,
            "autoDeleteFailed": false,
        }),
        json!({
            "reloadWaitsForAppReady": true,
            "pendingBundleMinAppReadyTimeoutMs": 250,
        }),
    );
    let live_id = "live000001";
    p.t.install_bundle(live_id, "1.0.1", "success");
    let live_engine = p.t.engine.clone();
    let reloads_before = p.events("appReloaded").len();
    let set_live = std::thread::spawn(move || {
        live_engine
            .call("pluginMethod", &json!({ "name": "set", "args": { "id": live_id } }))
            .unwrap()
    });
    wait_until("appReloaded for live bundle", || {
        p.events("appReloaded").len() > reloads_before
    });
    p.resolve("notifyAppReady", json!({ "loadGeneration": p.last_generation() }));
    assert!(set_live.join().unwrap().get("resolve").is_some());
    assert_eq!(p.current()["id"], live_id);

    let v2_zip = web_bundle("reused-v2");
    let v2_checksum = sha256(&v2_zip);
    let reused_id = "reused0002";
    let reused_dir = p.t.root().join("versions").join(reused_id);
    std::fs::create_dir_all(&reused_dir).unwrap();
    std::fs::write(reused_dir.join("index.html"), "<html>reused-v2</html>").unwrap();
    p.t.call(
        "bundleSave",
        json!({
            "id": reused_id,
            "bundle": {
                "id": reused_id,
                "version": "9.78.1",
                "downloaded": "2024-01-01T00:00:00.000Z",
                "checksum": v2_checksum,
                "status": "success",
            },
        }),
    );
    p.backend.offer("9.78.1", v2_zip);
    p.foreground();

    wait_until("Finish Download Tasks ended", || {
        p.t.host.hooks.lock().unwrap().iter().any(|(name, payload)| {
            name == "backgroundTask" && payload["name"] == "Finish Download Tasks" && payload["action"] == "end"
        })
    });
    assert_eq!(p.current()["id"], live_id);
}

#[test]
fn reset_use_pending_bundle_timeout_rolls_back_to_confirmed_live_bundle() {
    let p = Plugin::load_with(
        json!({
            "autoUpdate": false,
            "appReadyTimeout": 250,
            "resetWhenUpdate": false,
            "autoDeleteFailed": false,
        }),
        json!({
            "reloadWaitsForAppReady": true,
            "pendingBundleMinAppReadyTimeoutMs": 250,
        }),
    );
    let live_id = "live000001";
    p.t.install_bundle(live_id, "1.0.1", "success");
    let live_engine = p.t.engine.clone();
    let reloads_before = p.events("appReloaded").len();
    let set_live = std::thread::spawn(move || {
        live_engine
            .call("pluginMethod", &json!({ "name": "set", "args": { "id": live_id } }))
            .unwrap()
    });
    wait_until("appReloaded for live bundle", || {
        p.events("appReloaded").len() > reloads_before
    });
    p.resolve("notifyAppReady", json!({ "loadGeneration": p.last_generation() }));
    assert!(set_live.join().unwrap().get("resolve").is_some());
    assert_eq!(p.current()["id"], live_id);

    let pend_id = "pend000002";
    p.t.install_bundle(pend_id, "2.0.0", "pending");
    p.resolve("next", json!({ "id": pend_id }));
    let err = p.reject("reset", json!({ "usePendingBundle": true }));
    assert!(!err.is_null(), "{err}");
    wait_until("rollback to confirmed live bundle", || {
        p.current()["id"] == live_id && !p.events("updateFailed").is_empty()
    });
    std::thread::sleep(Duration::from_millis(100));
    assert_eq!(p.current()["id"], live_id);
    assert_eq!(p.events("updateFailed").len(), 1);
    assert_eq!(p.resolve("getNextBundle", json!({})), Value::Null);
    let failed = p.resolve("list", json!({ "raw": true }))["bundles"]
        .as_array()
        .unwrap()
        .iter()
        .find(|b| b["id"] == pend_id)
        .cloned()
        .expect("pending bundle missing from list");
    assert_eq!(failed["status"], "error", "{failed}");
}

#[test]
fn native_upgrade_clears_obsolete_preview_and_enforces_version_floor() {
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let host = Arc::new(capgo_updater_core::host::MemoryHost::default());
    host.reply_to_hook("applyBundle", json!({ "ok": true }));
    host.reply_to_hook("previewNotice", json!({ "shown": true }));
    let backend = Backend::start();

    let make_engine = |version_build: &str, version_code: &str| {
        AbiEngine::new(
            host.clone(),
            &json!({
                "platform": "ios",
                "appId": "app.capgo.test",
                "pluginVersion": "8.0.0",
                "versionBuild": version_build,
                "versionCode": version_code,
                "versionOs": "14",
                "deviceId": "device-preview-floor",
                "builtinServerPath": "",
                "bundleRoot": root.join("versions").to_string_lossy(),
                "storageRoot": root.to_string_lossy(),
                "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
                "httpsOnly": false,
            }),
        )
        .unwrap()
    };

    let engine1 = make_engine("1.0.0", "10");
    engine1
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "allowPreview": true,
                    "resetWhenUpdate": false,
                    "builtinMinimum": true,
                    "autoDeleteFailed": false,
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", backend.server.url),
                    "statsUrl": format!("{}/stats", backend.server.url),
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    engine1.wait_for_cleanup_for_tests();
    let prev_id = "prev000001";
    let prev_dir = root.join("versions").join(prev_id);
    std::fs::create_dir_all(&prev_dir).unwrap();
    std::fs::write(prev_dir.join("index.html"), "<html>preview</html>").unwrap();
    engine1
        .call(
            "bundleSave",
            &json!({
                "id": prev_id,
                "bundle": {
                    "id": prev_id,
                    "version": "1.5.0",
                    "downloaded": "2024-01-01T00:00:00.000Z",
                    "checksum": "abc",
                    "status": "success",
                },
            }),
        )
        .unwrap();
    engine1
        .call("pluginMethod", &json!({ "name": "startPreviewSession", "args": {} }))
        .unwrap();
    engine1
        .call("pluginMethod", &json!({ "name": "set", "args": { "id": prev_id } }))
        .unwrap();
    assert_eq!(
        engine1.call("previewSessionActive", &json!({})).unwrap()["active"],
        true
    );
    drop(engine1);

    let engine2 = make_engine("2.0.0", "20");
    engine2
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "allowPreview": true,
                    "resetWhenUpdate": false,
                    "builtinMinimum": true,
                    "autoDeleteFailed": false,
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", backend.server.url),
                    "statsUrl": format!("{}/stats", backend.server.url),
                },
                "native": {
                    "versionName": "2.0.0",
                    "versionCode": "20",
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    assert_eq!(
        engine2.call("previewSessionActive", &json!({})).unwrap()["active"],
        false
    );
    assert_eq!(
        engine2.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
        "builtin"
    );
}

#[test]
fn ios_double_rollback_from_failing_fallback_settles_on_builtin_without_loop() {
    let p = Plugin::load_with(
        json!({
            "autoUpdate": false,
            "appReadyTimeout": 200,
            "resetWhenUpdate": false,
            "autoDeleteFailed": false,
        }),
        json!({
            "reloadWaitsForAppReady": false,
            "pendingBundleMinAppReadyTimeoutMs": 200,
        }),
    );
    let fb_id = "fb00000001";
    let bad_id = "bad0000002";
    p.t.install_bundle(fb_id, "1.0.1", "success");
    p.resolve("set", json!({ "id": fb_id }));
    p.resolve("notifyAppReady", json!({ "loadGeneration": p.last_generation() }));
    assert_eq!(p.current()["id"], fb_id);

    p.t.install_bundle(bad_id, "2.0.0", "pending");
    p.resolve("set", json!({ "id": bad_id }));

    wait_until("double rollback settles on builtin", || p.current()["id"] == "builtin");
    let apply_count = p.t.host.hooks_named("applyBundle").len();
    std::thread::sleep(Duration::from_millis(450));
    assert_eq!(p.current()["id"], "builtin");
    assert_eq!(p.t.host.hooks_named("applyBundle").len(), apply_count);
}

#[test]
fn reset_use_pending_bundle_timeout_during_preview_restores_previous_preview() {
    let p = Plugin::load_with(
        json!({
            "autoUpdate": false,
            "allowPreview": true,
            "appReadyTimeout": 250,
            "resetWhenUpdate": false,
            "autoDeleteFailed": false,
        }),
        json!({
            "reloadWaitsForAppReady": true,
            "pendingBundleMinAppReadyTimeoutMs": 250,
        }),
    );
    let prev_id = "prev000001";
    let pend_id = "pend000002";
    p.t.install_bundle(prev_id, "2.0.0-preview", "success");
    p.resolve("startPreviewSession", json!({ "name": "Preview 1" }));
    p.resolve("set", json!({ "id": prev_id }));
    assert_eq!(p.current()["id"], prev_id);
    assert_eq!(p.t.call("previewSessionActive", json!({}))["active"], true);

    p.t.install_bundle(pend_id, "3.0.0", "pending");
    p.resolve("next", json!({ "id": pend_id }));
    let err = p.reject("reset", json!({ "usePendingBundle": true }));
    assert!(!err.is_null(), "{err}");
    assert_eq!(p.current()["id"], prev_id);
    assert_eq!(p.t.call("previewSessionActive", json!({}))["active"], true);
}

#[test]
fn preview_fallback_below_native_version_falls_back_to_builtin() {
    let seed_bundle = |root: &std::path::Path, engine: &AbiEngine, id: &str, version: &str| {
        let dir = root.join("versions").join(id);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("index.html"), format!("<html>{version}</html>")).unwrap();
        engine
            .call(
                "bundleSave",
                &json!({
                    "id": id,
                    "bundle": {
                        "id": id,
                        "version": version,
                        "downloaded": "2024-01-01T00:00:00.000Z",
                        "checksum": "abc",
                        "status": "success",
                    },
                }),
            )
            .unwrap();
    };
    let make_engine = |host: &Arc<capgo_updater_core::host::MemoryHost>,
                       root: &std::path::Path,
                       version_build: &str,
                       version_code: &str,
                       device_id: &str| {
        AbiEngine::new(
            host.clone(),
            &json!({
                "platform": "ios",
                "appId": "app.capgo.test",
                "pluginVersion": "8.0.0",
                "versionBuild": version_build,
                "versionCode": version_code,
                "versionOs": "14",
                "deviceId": device_id,
                "builtinServerPath": "",
                "bundleRoot": root.join("versions").to_string_lossy(),
                "storageRoot": root.to_string_lossy(),
                "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
                "httpsOnly": false,
            }),
        )
        .unwrap()
    };
    let load_engine = |engine: &AbiEngine,
                       root: &std::path::Path,
                       backend_url: &str,
                       version_build: &str,
                       version_code: &str,
                       allow_preview: bool| {
        engine
            .call(
                "pluginLoad",
                &json!({
                    "config": {
                        "autoUpdate": false,
                        "allowPreview": allow_preview,
                        "resetWhenUpdate": false,
                        "builtinMinimum": true,
                        "autoDeleteFailed": false,
                        "httpsOnly": false,
                        "updateUrl": format!("{backend_url}/updates"),
                        "statsUrl": format!("{backend_url}/stats"),
                    },
                    "native": {
                        "versionName": version_build,
                        "versionCode": version_code,
                        "noBackupDir": root.join("nobackup").to_string_lossy(),
                        "trackUncleanExits": false,
                    },
                }),
            )
            .unwrap();
        engine.wait_for_cleanup_for_tests();
    };
    let backend = Backend::start();
    let live_id = "live000001";
    let prev_id = "prev000001";

    // Subcase A: native upgrade with allowPreview: false ends preview and falls back to builtin.
    {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let host = Arc::new(capgo_updater_core::host::MemoryHost::default());
        host.reply_to_hook("applyBundle", json!({ "ok": true }));
        host.reply_to_hook("previewNotice", json!({ "shown": true }));

        let engine1 = make_engine(&host, root, "1.0.0", "10", "device-preview-fb-a");
        seed_bundle(root, &engine1, live_id, "1.2.0");
        seed_bundle(root, &engine1, prev_id, "3.0.0");
        load_engine(&engine1, root, &backend.server.url, "1.0.0", "10", true);
        engine1
            .call("pluginMethod", &json!({ "name": "set", "args": { "id": live_id } }))
            .unwrap();
        let gen = host
            .hooks_named("applyBundle")
            .last()
            .and_then(|payload| payload["readyGeneration"].as_i64())
            .expect("applyBundle readyGeneration");
        engine1
            .call(
                "pluginMethod",
                &json!({ "name": "notifyAppReady", "args": { "loadGeneration": gen } }),
            )
            .unwrap();
        engine1
            .call("pluginMethod", &json!({ "name": "startPreviewSession", "args": {} }))
            .unwrap();
        engine1
            .call("pluginMethod", &json!({ "name": "set", "args": { "id": prev_id } }))
            .unwrap();
        assert_eq!(
            engine1.call("previewSessionActive", &json!({})).unwrap()["active"],
            true
        );
        drop(engine1);

        let engine2 = make_engine(&host, root, "2.0.0", "20", "device-preview-fb-a");
        load_engine(&engine2, root, &backend.server.url, "2.0.0", "20", false);
        assert_eq!(
            engine2.call("previewSessionActive", &json!({})).unwrap()["active"],
            false
        );
        assert_eq!(
            engine2.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
            "builtin"
        );
        let logs = host.logs.lock().unwrap().clone();
        assert!(
            logs.iter().any(|(_, msg)| {
                msg.contains("Preview fallback bundle is below the native version for preview disabled.")
            }),
            "expected below-native fallback warning log: {logs:?}"
        );
    }

    // Subcase B: resetPreview() falls back to builtin when saved fallback is below native version.
    {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let host = Arc::new(capgo_updater_core::host::MemoryHost::default());
        host.reply_to_hook("applyBundle", json!({ "ok": true }));
        host.reply_to_hook("previewNotice", json!({ "shown": true }));

        let engine = make_engine(&host, root, "1.0.0", "10", "device-preview-fb-b");
        seed_bundle(root, &engine, live_id, "1.2.0");
        seed_bundle(root, &engine, prev_id, "3.0.0");
        load_engine(&engine, root, &backend.server.url, "1.0.0", "10", true);
        engine
            .call("pluginMethod", &json!({ "name": "set", "args": { "id": live_id } }))
            .unwrap();
        let gen = host
            .hooks_named("applyBundle")
            .last()
            .and_then(|payload| payload["readyGeneration"].as_i64())
            .expect("applyBundle readyGeneration");
        engine
            .call(
                "pluginMethod",
                &json!({ "name": "notifyAppReady", "args": { "loadGeneration": gen } }),
            )
            .unwrap();
        engine
            .call("pluginMethod", &json!({ "name": "startPreviewSession", "args": {} }))
            .unwrap();
        engine
            .call("pluginMethod", &json!({ "name": "set", "args": { "id": prev_id } }))
            .unwrap();
        assert_eq!(engine.call("previewSessionActive", &json!({})).unwrap()["active"], true);

        engine.call("configure", &json!({ "versionBuild": "2.0.0" })).unwrap();
        let reset = engine
            .call("pluginMethod", &json!({ "name": "resetPreview", "args": {} }))
            .unwrap();
        assert!(reset.get("reject").is_none() || reset["reject"].is_null(), "{reset}");
        assert_eq!(
            engine.call("previewSessionActive", &json!({})).unwrap()["active"],
            false
        );
        assert_eq!(
            engine.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
            "builtin"
        );
        let logs = host.logs.lock().unwrap().clone();
        assert!(
            logs.iter().any(|(_, msg)| {
                msg.contains("Preview fallback bundle is below the native version for leave preview.")
            }),
            "expected below-native fallback warning log: {logs:?}"
        );
    }
}

#[test]
fn superseded_set_reload_does_not_arm_watchdog_for_peer_bundle() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, MemoryHost,
    };

    struct BlockingApplyHost {
        inner: Arc<MemoryHost>,
        entered_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        release_rx: Mutex<Option<std::sync::mpsc::Receiver<()>>>,
    }

    impl Host for BlockingApplyHost {
        fn log(&self, level: capgo_updater_core::host::LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn emit_retained(&self, event: &str, payload: &Value) {
            self.inner.emit_retained(event, payload);
        }
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" && payload["path"].as_str().unwrap_or_default().ends_with("cand000001") {
                if let Some(tx) = self.entered_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                    if let Some(rx) = self.release_rx.lock().unwrap().take() {
                        let _ = rx.recv_timeout(Duration::from_secs(5));
                    }
                    return Some(json!({ "ok": true }));
                }
            }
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

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let inner = Arc::new(MemoryHost::default());
    inner.reply_to_hook("applyBundle", json!({ "ok": true }));
    let (entered_tx, entered_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel();
    let host_a = Arc::new(BlockingApplyHost {
        inner: inner.clone(),
        entered_tx: Mutex::new(Some(entered_tx)),
        release_rx: Mutex::new(Some(release_rx)),
    });
    let make_config = || {
        json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "8.0.0",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "14",
            "deviceId": "device-superseded-watchdog",
            "builtinServerPath": "",
            "bundleRoot": root.join("versions").to_string_lossy(),
            "storageRoot": root.to_string_lossy(),
            "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
            "httpsOnly": false,
        })
    };
    let engine_a = AbiEngine::new(host_a, &make_config()).unwrap();
    let engine_b = AbiEngine::new(inner.clone(), &make_config()).unwrap();
    for (id, version, status) in [("cand000001", "2.0.0", "pending"), ("peer000002", "3.0.0", "pending")] {
        let bundle_dir = root.join("versions").join(id);
        std::fs::create_dir_all(&bundle_dir).unwrap();
        std::fs::write(bundle_dir.join("index.html"), "<html></html>").unwrap();
        engine_a
            .call(
                "bundleSave",
                &json!({
                    "id": id,
                    "bundle": {
                        "id": id,
                        "version": version,
                        "downloaded": "2024-01-01T00:00:00.000Z",
                        "checksum": "abc",
                        "status": status,
                    }
                }),
            )
            .unwrap();
    }
    let backend = Backend::start();
    engine_a
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "appReadyTimeout": 250,
                    "resetWhenUpdate": false,
                    "autoDeleteFailed": false,
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", backend.server.url),
                    "statsUrl": format!("{}/stats", backend.server.url),
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "reloadWaitsForAppReady": false,
                    "pendingBundleMinAppReadyTimeoutMs": 250,
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    engine_a.wait_for_cleanup_for_tests();

    let worker_a = engine_a.clone();
    let set_thread = std::thread::spawn(move || {
        worker_a
            .call(
                "pluginMethod",
                &json!({ "name": "set", "args": { "id": "cand000001" } }),
            )
            .unwrap()
    });
    entered_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    assert_eq!(
        engine_b.call("bundleSet", &json!({ "id": "peer000002" })).unwrap()["set"],
        true
    );
    let _ = release_tx.send(());

    let res = set_thread.join().unwrap();
    assert!(
        res["reject"]["message"]
            .as_str()
            .unwrap_or_default()
            .contains("superseded"),
        "expected superseded rejection, got {res}"
    );
    std::thread::sleep(Duration::from_millis(600));
    assert_eq!(
        engine_a.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
        "peer000002"
    );
    assert_eq!(
        engine_b.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
        "peer000002"
    );
    assert!(
        inner.events_named("updateFailed").is_empty(),
        "unexpected updateFailed: {:?}",
        inner.events_named("updateFailed")
    );
    assert!(
        inner.events_named("appReloaded").is_empty(),
        "unexpected appReloaded: {:?}",
        inner.events_named("appReloaded")
    );
}

#[test]
fn preview_exit_superseded_by_peer_does_not_restore_or_emit_set() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, MemoryHost,
    };

    struct BlockingPreviewExitHost {
        inner: Arc<MemoryHost>,
        entered_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        release_rx: Mutex<Option<std::sync::mpsc::Receiver<()>>>,
        reload_ok: bool,
    }

    impl Host for BlockingPreviewExitHost {
        fn log(&self, level: capgo_updater_core::host::LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn emit_retained(&self, event: &str, payload: &Value) {
            self.inner.emit_retained(event, payload);
        }
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" && payload["path"].as_str().unwrap_or_default().ends_with("live000001") {
                if let Some(tx) = self.entered_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                    if let Some(rx) = self.release_rx.lock().unwrap().take() {
                        let _ = rx.recv_timeout(Duration::from_secs(5));
                    }
                    return Some(json!({ "ok": self.reload_ok }));
                }
            }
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

    for reload_ok in [false, true] {
        for via_deeplink in [false, true] {
            let dir = tempfile::tempdir().unwrap();
            let root = dir.path();
            let inner = Arc::new(MemoryHost::default());
            inner.reply_to_hook("applyBundle", json!({ "ok": true }));
            inner.reply_to_hook("previewNotice", json!({ "shown": true }));
            let host_a = Arc::new(BlockingPreviewExitHost {
                inner: inner.clone(),
                entered_tx: Mutex::new(None),
                release_rx: Mutex::new(None),
                reload_ok,
            });
            let make_config = || {
                json!({
                    "platform": "ios",
                    "appId": "app.capgo.test",
                    "pluginVersion": "8.0.0",
                    "versionBuild": "1.0.0",
                    "versionCode": "10",
                    "versionOs": "14",
                    "deviceId": "device-preview-exit-superseded",
                    "builtinServerPath": "",
                    "bundleRoot": root.join("versions").to_string_lossy(),
                    "storageRoot": root.to_string_lossy(),
                    "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
                    "httpsOnly": false,
                })
            };
            let engine_a = AbiEngine::new(host_a.clone(), &make_config()).unwrap();
            let engine_b = AbiEngine::new(inner.clone(), &make_config()).unwrap();
            for (id, version) in [
                ("live000001", "1.0.1"),
                ("prev000001", "2.0.0-preview"),
                ("peer000002", "3.0.0"),
            ] {
                let bundle_dir = root.join("versions").join(id);
                std::fs::create_dir_all(&bundle_dir).unwrap();
                std::fs::write(bundle_dir.join("index.html"), "<html></html>").unwrap();
                engine_a
                    .call(
                        "bundleSave",
                        &json!({
                            "id": id,
                            "bundle": {
                                "id": id,
                                "version": version,
                                "downloaded": "2024-01-01T00:00:00.000Z",
                                "checksum": "abc",
                                "status": "success",
                            }
                        }),
                    )
                    .unwrap();
            }
            let backend = Backend::start();
            engine_a
                .call(
                    "pluginLoad",
                    &json!({
                        "config": {
                            "autoUpdate": false,
                            "allowPreview": true,
                            "resetWhenUpdate": false,
                            "autoDeleteFailed": false,
                            "httpsOnly": false,
                            "updateUrl": format!("{}/updates", backend.server.url),
                            "statsUrl": format!("{}/stats", backend.server.url),
                        },
                        "native": {
                            "versionName": "1.0.0",
                            "versionCode": "10",
                            "noBackupDir": root.join("nobackup").to_string_lossy(),
                            "trackUncleanExits": false,
                        },
                    }),
                )
                .unwrap();
            engine_a.wait_for_cleanup_for_tests();
            engine_a
                .call(
                    "pluginMethod",
                    &json!({ "name": "set", "args": { "id": "live000001" } }),
                )
                .unwrap();
            let gen = inner
                .hooks_named("applyBundle")
                .last()
                .and_then(|payload| payload["readyGeneration"].as_i64())
                .expect("applyBundle readyGeneration");
            engine_a
                .call(
                    "pluginMethod",
                    &json!({ "name": "notifyAppReady", "args": { "loadGeneration": gen } }),
                )
                .unwrap();
            engine_a
                .call("pluginMethod", &json!({ "name": "startPreviewSession", "args": {} }))
                .unwrap();
            engine_a
                .call(
                    "pluginMethod",
                    &json!({ "name": "set", "args": { "id": "prev000001" } }),
                )
                .unwrap();
            let set_events_before = inner.events_named("set").len();

            let (entered_tx, entered_rx) = std::sync::mpsc::channel();
            let (release_tx, release_rx) = std::sync::mpsc::channel();
            *host_a.entered_tx.lock().unwrap() = Some(entered_tx);
            *host_a.release_rx.lock().unwrap() = Some(release_rx);

            let reset_thread = if via_deeplink {
                let res = engine_a
                    .call("openUrl", &json!({ "url": "capgo://preview/channel" }))
                    .unwrap();
                assert_eq!(res["leavingPreview"], true, "{res}");
                None
            } else {
                let worker_a = engine_a.clone();
                Some(std::thread::spawn(move || {
                    worker_a
                        .call("pluginMethod", &json!({ "name": "resetPreview", "args": {} }))
                        .unwrap()
                }))
            };
            entered_rx.recv_timeout(Duration::from_secs(5)).unwrap();
            assert_eq!(
                engine_b.call("bundleSet", &json!({ "id": "peer000002" })).unwrap()["set"],
                true
            );
            let _ = release_tx.send(());

            if let Some(handle) = reset_thread {
                let res = handle.join().unwrap();
                assert!(
                    res.get("reject").is_some(),
                    "reload_ok={reload_ok}: superseded resetPreview must reject, got {res}"
                );
            } else {
                wait_until("incoming preview deeplink reports superseded", || {
                    inner.logs.lock().unwrap().iter().any(|(_, msg)| {
                        msg.contains("Incoming preview deeplink reload superseded by a newer bundle activation")
                    })
                });
            }
            assert_eq!(
                engine_a.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
                "peer000002",
                "reload_ok={reload_ok}, via_deeplink={via_deeplink}"
            );
            assert_eq!(
                engine_b.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
                "peer000002",
                "reload_ok={reload_ok}, via_deeplink={via_deeplink}"
            );
            assert_eq!(
                engine_a.call("previewSessionActive", &json!({})).unwrap()["active"],
                true,
                "reload_ok={reload_ok}, via_deeplink={via_deeplink}"
            );
            assert_eq!(
                inner.events_named("set").len(),
                set_events_before,
                "reload_ok={reload_ok}, via_deeplink={via_deeplink}: unexpected set events {:?}",
                inner.events_named("set")
            );
        }
    }
}

#[test]
fn reload_with_pending_preserves_peer_activated_before_staging_when_apply_rejects() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, MemoryHost,
    };

    struct PreStagePeerHost {
        inner: Arc<MemoryHost>,
        peer: Mutex<Option<Arc<AbiEngine>>>,
        peer_activated: std::sync::atomic::AtomicBool,
    }

    impl Host for PreStagePeerHost {
        fn log(&self, level: capgo_updater_core::host::LogLevel, message: &str) {
            self.inner.log(level, message);
            if message.contains("Applying pending bundle before reload")
                && !self.peer_activated.swap(true, std::sync::atomic::Ordering::SeqCst)
            {
                if let Some(peer) = self.peer.lock().unwrap().clone() {
                    assert_eq!(
                        peer.call("bundleSet", &json!({ "id": "peer000003" })).unwrap()["set"],
                        true
                    );
                }
            }
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn emit_retained(&self, event: &str, payload: &Value) {
            self.inner.emit_retained(event, payload);
        }
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" && payload["path"].as_str().unwrap_or_default().ends_with("next000002") {
                return Some(json!({ "ok": false }));
            }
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

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let inner = Arc::new(MemoryHost::default());
    inner.reply_to_hook("applyBundle", json!({ "ok": true }));
    let host_a = Arc::new(PreStagePeerHost {
        inner: inner.clone(),
        peer: Mutex::new(None),
        peer_activated: std::sync::atomic::AtomicBool::new(false),
    });
    let make_config = || {
        json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "8.0.0",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "14",
            "deviceId": "device-prestage-peer",
            "builtinServerPath": "",
            "bundleRoot": root.join("versions").to_string_lossy(),
            "storageRoot": root.to_string_lossy(),
            "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
            "httpsOnly": false,
        })
    };
    let engine_a = AbiEngine::new(host_a.clone(), &make_config()).unwrap();
    let engine_b = AbiEngine::new(inner.clone(), &make_config()).unwrap();
    *host_a.peer.lock().unwrap() = Some(engine_b.clone());
    for (id, version) in [
        ("live000001", "1.0.1"),
        ("next000002", "2.0.0"),
        ("peer000003", "3.0.0"),
    ] {
        let bundle_dir = root.join("versions").join(id);
        std::fs::create_dir_all(&bundle_dir).unwrap();
        std::fs::write(bundle_dir.join("index.html"), "<html></html>").unwrap();
        engine_a
            .call(
                "bundleSave",
                &json!({
                    "id": id,
                    "bundle": {
                        "id": id,
                        "version": version,
                        "downloaded": "2024-01-01T00:00:00.000Z",
                        "checksum": "abc",
                        "status": "success",
                    }
                }),
            )
            .unwrap();
    }
    let backend = Backend::start();
    engine_a
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "resetWhenUpdate": false,
                    "autoDeleteFailed": false,
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", backend.server.url),
                    "statsUrl": format!("{}/stats", backend.server.url),
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    engine_a.wait_for_cleanup_for_tests();
    engine_a
        .call(
            "pluginMethod",
            &json!({ "name": "set", "args": { "id": "live000001" } }),
        )
        .unwrap();
    let gen = inner
        .hooks_named("applyBundle")
        .last()
        .and_then(|payload| payload["readyGeneration"].as_i64())
        .expect("applyBundle readyGeneration");
    engine_a
        .call(
            "pluginMethod",
            &json!({ "name": "notifyAppReady", "args": { "loadGeneration": gen } }),
        )
        .unwrap();
    engine_a
        .call(
            "pluginMethod",
            &json!({ "name": "next", "args": { "id": "next000002" } }),
        )
        .unwrap();

    let res = engine_a
        .call("pluginMethod", &json!({ "name": "reload", "args": {} }))
        .unwrap();
    assert!(res.get("reject").is_some(), "expected reload rejection, got {res}");
    assert!(
        host_a.peer_activated.load(std::sync::atomic::Ordering::SeqCst),
        "expected peer activation before staging"
    );
    assert_eq!(
        engine_a.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
        "peer000003"
    );
    assert_eq!(
        engine_b.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
        "peer000003"
    );
}

#[test]
fn reentrant_notify_app_ready_from_host_log_and_update_failed_does_not_deadlock() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, MemoryHost,
    };

    struct ReentrantReadyHost {
        inner: Arc<MemoryHost>,
        engine: Mutex<Option<std::sync::Weak<AbiEngine>>>,
        success_log_reentered: std::sync::atomic::AtomicBool,
        rollback_log_reentered: std::sync::atomic::AtomicBool,
        update_failed_reentered: std::sync::atomic::AtomicBool,
    }

    impl ReentrantReadyHost {
        fn call_ready(&self) {
            if let Some(engine) = self.engine.lock().unwrap().as_ref().and_then(|w| w.upgrade()) {
                let res = engine
                    .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
                    .unwrap();
                assert!(
                    res.get("resolve").is_some(),
                    "re-entrant notifyAppReady rejected: {res}"
                );
            }
        }
    }

    impl Host for ReentrantReadyHost {
        fn log(&self, level: capgo_updater_core::host::LogLevel, message: &str) {
            self.inner.log(level, message);
            if message.contains("Version successfully loaded")
                && !self
                    .success_log_reentered
                    .swap(true, std::sync::atomic::Ordering::SeqCst)
            {
                self.call_ready();
            }
            if message.contains("Did you forget to call 'notifyAppReady()'")
                && !self
                    .rollback_log_reentered
                    .swap(true, std::sync::atomic::Ordering::SeqCst)
            {
                self.call_ready();
            }
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
            if event == "updateFailed"
                && !self
                    .update_failed_reentered
                    .swap(true, std::sync::atomic::Ordering::SeqCst)
            {
                self.call_ready();
            }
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

    let make_harness = |device_id: &str| {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_path_buf();
        let inner = Arc::new(MemoryHost::default());
        inner.reply_to_hook("applyBundle", json!({ "ok": true, "guard": false }));
        let host = Arc::new(ReentrantReadyHost {
            inner: inner.clone(),
            engine: Mutex::new(None),
            success_log_reentered: std::sync::atomic::AtomicBool::new(false),
            rollback_log_reentered: std::sync::atomic::AtomicBool::new(false),
            update_failed_reentered: std::sync::atomic::AtomicBool::new(false),
        });
        let engine = AbiEngine::new(
            host.clone(),
            &json!({
                "platform": "ios",
                "appId": "app.capgo.test",
                "pluginVersion": "8.0.0",
                "versionBuild": "1.0.0",
                "versionCode": "10",
                "versionOs": "14",
                "deviceId": device_id,
                "builtinServerPath": "",
                "bundleRoot": root.join("versions").to_string_lossy(),
                "storageRoot": root.to_string_lossy(),
                "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
                "httpsOnly": false,
            }),
        )
        .unwrap();
        *host.engine.lock().unwrap() = Some(Arc::downgrade(&engine));
        let bundle_dir = root.join("versions").join("cand000001");
        std::fs::create_dir_all(&bundle_dir).unwrap();
        std::fs::write(bundle_dir.join("index.html"), "<html></html>").unwrap();
        engine
            .call(
                "bundleSave",
                &json!({
                    "id": "cand000001",
                    "bundle": {
                        "id": "cand000001",
                        "version": "2.0.0",
                        "downloaded": "2024-01-01T00:00:00.000Z",
                        "checksum": "abc",
                        "status": "pending",
                    }
                }),
            )
            .unwrap();
        let backend = Backend::start();
        engine
            .call(
                "pluginLoad",
                &json!({
                    "config": {
                        "autoUpdate": false,
                        "appReadyTimeout": 200,
                        "resetWhenUpdate": false,
                        "autoDeleteFailed": false,
                        "httpsOnly": false,
                        "updateUrl": format!("{}/updates", backend.server.url),
                        "statsUrl": format!("{}/stats", backend.server.url),
                    },
                    "native": {
                        "versionName": "1.0.0",
                        "versionCode": "10",
                        "reloadWaitsForAppReady": false,
                        "pendingBundleMinAppReadyTimeoutMs": 200,
                        "noBackupDir": root.join("nobackup").to_string_lossy(),
                        "trackUncleanExits": false,
                    },
                }),
            )
            .unwrap();
        engine.wait_for_cleanup_for_tests();
        (dir, backend, host, engine)
    };

    // Subcase A: re-entrant notifyAppReady inside "Version successfully loaded" log.
    {
        let (_dir, _backend, host, engine) = make_harness("device-reentrant-ready-a");
        engine
            .call(
                "pluginMethod",
                &json!({ "name": "set", "args": { "id": "cand000001" } }),
            )
            .unwrap();
        let (done_tx, done_rx) = std::sync::mpsc::channel();
        let worker = engine.clone();
        std::thread::spawn(move || {
            let res = worker
                .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
                .unwrap();
            let _ = done_tx.send(res);
        });
        let res = done_rx
            .recv_timeout(Duration::from_secs(5))
            .expect("notifyAppReady deadlocked on confirmation lock");
        assert!(res.get("resolve").is_some(), "{res}");
        assert!(host.success_log_reentered.load(std::sync::atomic::Ordering::SeqCst));
        assert_eq!(
            engine.call("bundleCurrent", &json!({})).unwrap()["bundle"]["status"],
            "success"
        );
    }

    // Subcase B: re-entrant notifyAppReady inside rollback log and updateFailed event.
    {
        let (_dir, _backend, host, engine) = make_harness("device-reentrant-ready-b");
        engine
            .call(
                "pluginMethod",
                &json!({ "name": "set", "args": { "id": "cand000001" } }),
            )
            .unwrap();
        wait_until("rollback log and updateFailed re-entered without deadlock", || {
            host.rollback_log_reentered.load(std::sync::atomic::Ordering::SeqCst)
                && host.update_failed_reentered.load(std::sync::atomic::Ordering::SeqCst)
                && engine.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"] == "builtin"
        });
    }
}

#[test]
fn rollback_reloading_same_confirmed_bundle_accepts_notify_app_ready() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, MemoryHost,
    };

    struct SameBundleRollbackHost {
        inner: Arc<MemoryHost>,
        engine: Mutex<Option<std::sync::Weak<AbiEngine>>>,
        apply_count: std::sync::atomic::AtomicUsize,
    }

    impl Host for SameBundleRollbackHost {
        fn log(&self, level: capgo_updater_core::host::LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn emit_retained(&self, event: &str, payload: &Value) {
            self.inner.emit_retained(event, payload);
        }
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" && payload["path"].as_str().unwrap_or_default().ends_with("same000001") {
                let count = self.apply_count.fetch_add(1, std::sync::atomic::Ordering::SeqCst) + 1;
                if count == 1 || count == 3 {
                    let generation = payload["readyGeneration"].as_i64();
                    if let Some(engine) = self.engine.lock().unwrap().as_ref().and_then(|w| w.upgrade()) {
                        std::thread::spawn(move || {
                            let _ = engine.call(
                                "pluginMethod",
                                &json!({
                                    "name": "notifyAppReady",
                                    "args": { "loadGeneration": generation },
                                }),
                            );
                        });
                    }
                }
                return Some(json!({ "ok": true }));
            }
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

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let inner = Arc::new(MemoryHost::default());
    let host = Arc::new(SameBundleRollbackHost {
        inner,
        engine: Mutex::new(None),
        apply_count: std::sync::atomic::AtomicUsize::new(0),
    });
    let engine = AbiEngine::new(
        host.clone(),
        &json!({
            "platform": "android",
            "appId": "app.capgo.test",
            "pluginVersion": "8.0.0",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "14",
            "deviceId": "device-same-bundle-rollback",
            "builtinServerPath": "public",
            "bundleRoot": root.join("versions").to_string_lossy(),
            "storageRoot": root.to_string_lossy(),
            "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
            "httpsOnly": false,
        }),
    )
    .unwrap();
    *host.engine.lock().unwrap() = Some(Arc::downgrade(&engine));

    let bundle_dir = root.join("versions").join("same000001");
    std::fs::create_dir_all(&bundle_dir).unwrap();
    std::fs::write(bundle_dir.join("index.html"), "<html></html>").unwrap();
    engine
        .call(
            "bundleSave",
            &json!({
                "id": "same000001",
                "bundle": {
                    "id": "same000001",
                    "version": "2.0.0",
                    "downloaded": "2024-01-01T00:00:00.000Z",
                    "checksum": "abc",
                    "status": "pending",
                }
            }),
        )
        .unwrap();

    let backend = Backend::start();
    engine
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "appReadyTimeout": 250,
                    "resetWhenUpdate": false,
                    "autoDeleteFailed": false,
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", backend.server.url),
                    "statsUrl": format!("{}/stats", backend.server.url),
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "reloadWaitsForAppReady": true,
                    "pendingBundleMinAppReadyTimeoutMs": 250,
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();

    let first = engine
        .call(
            "pluginMethod",
            &json!({ "name": "set", "args": { "id": "same000001" } }),
        )
        .unwrap();
    assert!(first.get("resolve").is_some(), "{first}");
    let current = engine.call("bundleCurrent", &json!({})).unwrap();
    assert_eq!(current["bundle"]["id"], "same000001");
    assert_eq!(current["bundle"]["status"], "success");

    let second = engine
        .call(
            "pluginMethod",
            &json!({ "name": "set", "args": { "id": "same000001" } }),
        )
        .unwrap();
    let second_msg = second["reject"]["message"].as_str().unwrap_or_default();
    assert!(
        second_msg.contains("Reload failed") || second_msg.contains("superseded"),
        "{second}"
    );

    wait_until("watchdog reloads same bundle and notifyAppReady confirms it", || {
        let current = engine.call("bundleCurrent", &json!({})).unwrap();
        host.apply_count.load(std::sync::atomic::Ordering::SeqCst) >= 3
            && current["bundle"]["id"] == "same000001"
            && current["bundle"]["status"] == "success"
    });
    std::thread::sleep(Duration::from_millis(350));
    let final_current = engine.call("bundleCurrent", &json!({})).unwrap();
    assert_eq!(final_current["bundle"]["id"], "same000001");
    assert_eq!(final_current["bundle"]["status"], "success");
    assert_eq!(host.apply_count.load(std::sync::atomic::Ordering::SeqCst), 3);
}

#[test]
fn persisted_active_error_bundle_rolls_back_on_next_launch() {
    use capgo_updater_core::host::MemoryHost;

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let host = Arc::new(MemoryHost::default());
    host.reply_to_hook("applyBundle", json!({ "ok": true }));
    let make_config = || {
        json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "8.0.0",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "14",
            "deviceId": "device-persisted-error",
            "builtinServerPath": "",
            "bundleRoot": root.join("versions").to_string_lossy(),
            "storageRoot": root.to_string_lossy(),
            "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
            "httpsOnly": false,
        })
    };

    let engine1 = AbiEngine::new(host.clone(), &make_config()).unwrap();
    let bundle_dir = root.join("versions").join("err0000001");
    std::fs::create_dir_all(&bundle_dir).unwrap();
    std::fs::write(bundle_dir.join("index.html"), "<html></html>").unwrap();
    engine1
        .call(
            "bundleSave",
            &json!({
                "id": "err0000001",
                "bundle": {
                    "id": "err0000001",
                    "version": "2.0.0",
                    "downloaded": "2024-01-01T00:00:00.000Z",
                    "checksum": "abc",
                    "status": "pending",
                }
            }),
        )
        .unwrap();
    assert_eq!(
        engine1.call("bundleSet", &json!({ "id": "err0000001" })).unwrap()["set"],
        true
    );
    engine1
        .call(
            "bundleSave",
            &json!({
                "id": "err0000001",
                "bundle": {
                    "id": "err0000001",
                    "version": "2.0.0",
                    "downloaded": "2024-01-01T00:00:00.000Z",
                    "checksum": "abc",
                    "status": "error",
                }
            }),
        )
        .unwrap();
    drop(engine1);

    let engine2 = AbiEngine::new(host.clone(), &make_config()).unwrap();
    let backend = Backend::start();
    engine2
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "appReadyTimeout": 200,
                    "resetWhenUpdate": false,
                    "autoDeleteFailed": false,
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", backend.server.url),
                    "statsUrl": format!("{}/stats", backend.server.url),
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "reloadWaitsForAppReady": false,
                    "pendingBundleMinAppReadyTimeoutMs": 200,
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    engine2.wait_for_cleanup_for_tests();
    engine2.call("appForeground", &json!({})).unwrap();

    wait_until("persisted active error bundle rolls back to builtin", || {
        engine2.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"] == "builtin"
            && !host.events_named("updateFailed").is_empty()
    });
}

#[test]
fn superseded_non_waiting_reload_preserves_newer_pending_ready_wait() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, MemoryHost,
    };

    struct BlockingFirstApplyHost {
        inner: Arc<MemoryHost>,
        entered_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        release_rx: Mutex<Option<std::sync::mpsc::Receiver<()>>>,
        reload_ok: bool,
    }

    impl Host for BlockingFirstApplyHost {
        fn log(&self, level: capgo_updater_core::host::LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn emit_retained(&self, event: &str, payload: &Value) {
            self.inner.emit_retained(event, payload);
        }
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" && payload["path"].as_str().unwrap_or_default().ends_with("bund000001") {
                if let Some(tx) = self.entered_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                    if let Some(rx) = self.release_rx.lock().unwrap().take() {
                        let _ = rx.recv_timeout(Duration::from_secs(5));
                    }
                    return Some(json!({ "ok": self.reload_ok }));
                }
            }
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

    for reload_ok in [false, true] {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        let inner = Arc::new(MemoryHost::default());
        inner.reply_to_hook("applyBundle", json!({ "ok": true }));
        let (entered_tx, entered_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let host = Arc::new(BlockingFirstApplyHost {
            inner: inner.clone(),
            entered_tx: Mutex::new(Some(entered_tx)),
            release_rx: Mutex::new(Some(release_rx)),
            reload_ok,
        });
        let engine = AbiEngine::new(
            host,
            &json!({
                "platform": "ios",
                "appId": "app.capgo.test",
                "pluginVersion": "8.0.0",
                "versionBuild": "1.0.0",
                "versionCode": "10",
                "versionOs": "14",
                "deviceId": "device-preserve-pending-ready-wait",
                "builtinServerPath": "",
                "bundleRoot": root.join("versions").to_string_lossy(),
                "storageRoot": root.to_string_lossy(),
                "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
                "httpsOnly": false,
            }),
        )
        .unwrap();
        for (id, version) in [("bund000001", "2.0.0"), ("bund000002", "3.0.0")] {
            let bundle_dir = root.join("versions").join(id);
            std::fs::create_dir_all(&bundle_dir).unwrap();
            std::fs::write(bundle_dir.join("index.html"), "<html></html>").unwrap();
            engine
                .call(
                    "bundleSave",
                    &json!({
                        "id": id,
                        "bundle": {
                            "id": id,
                            "version": version,
                            "downloaded": "2024-01-01T00:00:00.000Z",
                            "checksum": "abc",
                            "status": "pending",
                        }
                    }),
                )
                .unwrap();
        }
        let backend = Backend::start();
        engine
            .call(
                "pluginLoad",
                &json!({
                    "config": {
                        "autoUpdate": false,
                        "appReadyTimeout": 600,
                        "resetWhenUpdate": false,
                        "autoDeleteFailed": false,
                        "httpsOnly": false,
                        "updateUrl": format!("{}/updates", backend.server.url),
                        "statsUrl": format!("{}/stats", backend.server.url),
                    },
                    "native": {
                        "versionName": "1.0.0",
                        "versionCode": "10",
                        "reloadWaitsForAppReady": false,
                        "pendingBundleMinAppReadyTimeoutMs": 600,
                        "noBackupDir": root.join("nobackup").to_string_lossy(),
                        "trackUncleanExits": false,
                    },
                }),
            )
            .unwrap();
        engine.wait_for_cleanup_for_tests();

        let worker = engine.clone();
        let set_a = std::thread::spawn(move || {
            worker
                .call(
                    "pluginMethod",
                    &json!({ "name": "set", "args": { "id": "bund000001" } }),
                )
                .unwrap()
        });
        entered_rx.recv_timeout(Duration::from_secs(5)).unwrap();

        let set_b = engine
            .call(
                "pluginMethod",
                &json!({ "name": "set", "args": { "id": "bund000002" } }),
            )
            .unwrap();
        assert!(set_b.get("resolve").is_some(), "reload_ok={reload_ok}: {set_b}");
        let _ = release_tx.send(());

        let res_a = set_a.join().unwrap();
        assert!(
            res_a["reject"]["message"]
                .as_str()
                .unwrap_or_default()
                .contains("superseded"),
            "reload_ok={reload_ok}: expected superseded rejection, got {res_a}"
        );

        let started = Instant::now();
        engine.call("appForeground", &json!({})).unwrap();
        std::thread::sleep(Duration::from_millis(200));
        assert!(
            inner.events_named("appReady").is_empty(),
            "reload_ok={reload_ok}: appReady fired early: {:?}",
            inner.events_named("appReady")
        );
        wait_until("appReady fires after B timeout", || {
            inner.events_named("appReady").len() == 1
        });
        assert!(
            started.elapsed() >= Duration::from_millis(450),
            "reload_ok={reload_ok}: appReady fired too early ({:?})",
            started.elapsed()
        );
    }
}

#[test]
fn ios_insufficient_disk_space_suppresses_stats_and_recovers_after_retries() {
    use std::io::Read;
    use std::net::TcpListener;
    use std::sync::atomic::{AtomicBool, Ordering};

    let bundle = web_bundle("ios-disk-space-recovery");
    let checksum = sha256(&bundle);
    let serve_huge = Arc::new(AtomicBool::new(true));
    let captured_stats: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
    let stop = Arc::new(AtomicBool::new(false));
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let base_url = format!("http://{addr}");

    let server_thread = {
        let serve_huge = serve_huge.clone();
        let captured_stats = captured_stats.clone();
        let stop = stop.clone();
        let checksum = checksum.clone();
        let bundle = bundle.clone();
        let base_url = base_url.clone();
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                if stop.load(Ordering::SeqCst) {
                    break;
                }
                let Ok(mut stream) = stream else {
                    break;
                };
                let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
                let mut buf = Vec::new();
                let mut chunk = [0u8; 4096];
                let header_end = loop {
                    match stream.read(&mut chunk) {
                        Ok(0) | Err(_) => break None,
                        Ok(n) => {
                            buf.extend_from_slice(&chunk[..n]);
                            if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                                break Some(pos + 4);
                            }
                        }
                    }
                };
                let Some(header_end) = header_end else {
                    continue;
                };
                let head = String::from_utf8_lossy(&buf[..header_end]).to_string();
                let path = head
                    .lines()
                    .next()
                    .and_then(|line| line.split_whitespace().nth(1))
                    .unwrap_or_default()
                    .to_string();
                let content_len = head
                    .lines()
                    .find_map(|line| {
                        let (k, v) = line.split_once(':')?;
                        k.eq_ignore_ascii_case("content-length")
                            .then(|| v.trim().parse::<usize>().ok())
                            .flatten()
                    })
                    .unwrap_or(0);
                while buf.len() - header_end < content_len {
                    match stream.read(&mut chunk) {
                        Ok(0) | Err(_) => break,
                        Ok(n) => buf.extend_from_slice(&chunk[..n]),
                    }
                }
                let body = &buf[header_end..];
                if path.starts_with("/updates") {
                    let json_body = serde_json::to_vec(&json!({
                        "version": "2.0.0-ios-disk-space",
                        "url": format!("{base_url}/b.zip"),
                        "checksum": checksum,
                    }))
                    .unwrap();
                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        json_body.len()
                    );
                    let _ = stream.write_all(resp.as_bytes());
                    let _ = stream.write_all(&json_body);
                } else if path.starts_with("/stats") {
                    captured_stats
                        .lock()
                        .unwrap()
                        .push(String::from_utf8_lossy(body).to_string());
                    let _ = stream.write_all(
                        b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}",
                    );
                } else if path.starts_with("/b.zip") {
                    if serve_huge.load(Ordering::SeqCst) {
                        let _ = stream.write_all(
                            b"HTTP/1.1 200 OK\r\nContent-Length: 9000000000000000000\r\nConnection: close\r\n\r\n",
                        );
                    } else {
                        let resp = format!(
                            "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                            bundle.len()
                        );
                        let _ = stream.write_all(resp.as_bytes());
                        let _ = stream.write_all(&bundle);
                    }
                } else {
                    let _ =
                        stream.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                }
            }
        })
    };

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let host = Arc::new(capgo_updater_core::host::MemoryHost::default());
    let engine = AbiEngine::new(
        host.clone(),
        &json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "8.0.0",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "14",
            "deviceId": "device-ios-disk-space",
            "builtinServerPath": "",
            "bundleRoot": root.join("versions").to_string_lossy(),
            "storageRoot": root.to_string_lossy(),
            "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
            "httpsOnly": false,
        }),
    )
    .unwrap();
    // Pre-seed a stale error record so headlessUpdateCheck increments and must refund the retry counter.
    engine
        .call(
            "bundleSave",
            &json!({
                "id": "err0000001",
                "bundle": {
                    "id": "err0000001",
                    "version": "2.0.0-ios-disk-space",
                    "downloaded": "2024-01-01T00:00:00.000Z",
                    "checksum": "abc",
                    "status": "error",
                }
            }),
        )
        .unwrap();

    for attempt in 1..=5 {
        let res = engine
            .call(
                "headlessUpdateCheck",
                &json!({
                    "config": {
                        "autoUpdate": "atBackground",
                        "httpsOnly": false,
                        "updateUrl": format!("{base_url}/updates"),
                        "statsUrl": format!("{base_url}/stats"),
                    },
                    "applyCurrent": false,
                }),
            )
            .unwrap();
        assert_eq!(res["status"], "failed", "attempt {attempt}: {res}");
        assert_eq!(res["error"], "insufficient_disk_space", "attempt {attempt}: {res}");
    }

    let bundles_after_failures = engine.call("bundleList", &json!({ "raw": true })).unwrap();
    assert!(
        bundles_after_failures
            .as_array()
            .unwrap()
            .iter()
            .all(|b| b["status"] != "error"),
        "unexpected error bundle left behind: {bundles_after_failures}"
    );
    let forbidden = ["insufficient_disk_space", "finish_download_fail", "download_fail"];
    for body in captured_stats.lock().unwrap().iter() {
        for word in forbidden {
            assert!(!body.contains(word), "unexpected /stats payload {word}: {body}");
        }
    }

    serve_huge.store(false, Ordering::SeqCst);
    let ok = engine
        .call(
            "headlessUpdateCheck",
            &json!({
                "config": {
                    "autoUpdate": "atBackground",
                    "httpsOnly": false,
                    "updateUrl": format!("{base_url}/updates"),
                    "statsUrl": format!("{base_url}/stats"),
                },
                "applyCurrent": false,
            }),
        )
        .unwrap();
    assert_eq!(ok["status"], "updated", "{ok}");
    assert_eq!(ok["version"], "2.0.0-ios-disk-space", "{ok}");

    stop.store(true, Ordering::SeqCst);
    let _ = std::net::TcpStream::connect(addr);
    let _ = server_thread.join();
}

#[test]
fn android_pre_request_low_disk_space_emits_stats_refunds_retries_and_recovers() {
    let collect_stats = |server: &FakeServer| -> Vec<String> {
        server
            .requests()
            .iter()
            .filter(|request| request.url.starts_with("/stats"))
            .flat_map(|request| {
                let body = request.json();
                let events = match body {
                    Value::Array(events) => events,
                    other => vec![other],
                };
                events
                    .into_iter()
                    .filter_map(|event| event["action"].as_str().map(str::to_string))
                    .collect::<Vec<_>>()
            })
            .collect()
    };

    // Part 1: foreground update cycle.
    let fg_version = "2.0.0-android-fg-disk-space";
    let fg_t = TestEngine::new(json!({ "platform": "android", "builtinServerPath": "public" }));
    let fg_backend = Backend::start();
    fg_backend.offer(fg_version, web_bundle("android-fg-disk-space"));
    let p = Plugin::launch(
        fg_t,
        fg_backend,
        json!({ "autoUpdate": "atBackground", "directUpdate": false }),
        json!({}),
    );
    p.resolve("notifyAppReady", json!({}));
    p.t.engine.wait_for_cleanup_for_tests();
    p.t.call(
        "bundleSave",
        json!({
            "id": "errfg00001",
            "bundle": {
                "id": "errfg00001",
                "version": fg_version,
                "downloaded": "2024-01-01T00:00:00.000Z",
                "checksum": "abc",
                "status": "error",
            }
        }),
    );
    p.t.engine.set_free_space_override_for_tests(Some(100));

    for attempt in 1..=5 {
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            let status = p.resolve("triggerUpdateCheck", json!({}))["status"]
                .as_str()
                .unwrap_or_default()
                .to_string();
            if status == "queued" {
                break;
            }
            assert_eq!(
                status, "already_running",
                "attempt {attempt}: unexpected status {status}"
            );
            assert!(
                Instant::now() < deadline,
                "attempt {attempt}: previous cycle did not finish"
            );
            std::thread::sleep(Duration::from_millis(10));
        }
        p.wait_for_event("downloadFailed", attempt);
    }

    let fg_bundles = p.t.call("bundleList", json!({ "raw": true }));
    let fg_list = fg_bundles.as_array().unwrap();
    // Note: run_update_cycle re-queries get_bundle_info_by_name (on-disk only) before delete,
    // so the pre-seeded registry-only errfg00001 remains (causing every attempt to increment
    // and refund the retry counter), while none of the 5 refused attempts may leave an error
    // or downloading record behind.
    assert_eq!(
        fg_list.len(),
        1,
        "unexpected foreground bundle records left behind: {fg_bundles}"
    );
    assert_eq!(
        fg_list[0]["id"], "errfg00001",
        "unexpected foreground bundle left behind: {fg_bundles}"
    );
    let fg_retry_key = format!("capgo_incomplete_retry_count_{fg_version}");
    assert_eq!(
        p.t.kv(&fg_retry_key).and_then(|v| v.parse::<i64>().ok()).unwrap_or(0),
        0,
        "foreground pre-request disk-space refusals must refund retries"
    );
    let fg_stats = p.stats_actions();
    assert!(
        fg_stats
            .iter()
            .filter(|a| a.as_str() == "insufficient_disk_space")
            .count()
            >= 5,
        "expected >=5 Android foreground insufficient_disk_space stats: {fg_stats:?}"
    );
    assert!(
        fg_stats.iter().filter(|a| a.as_str() == "download_fail").count() >= 5,
        "expected >=5 Android foreground download_fail stats: {fg_stats:?}"
    );

    p.t.engine.set_free_space_override_for_tests(None);
    let recovery_deadline = Instant::now() + Duration::from_secs(5);
    loop {
        let status = p.resolve("triggerUpdateCheck", json!({}))["status"]
            .as_str()
            .unwrap_or_default()
            .to_string();
        if status == "queued" {
            break;
        }
        assert_eq!(status, "already_running", "recovery: unexpected status {status}");
        assert!(
            Instant::now() < recovery_deadline,
            "recovery: previous cycle did not finish"
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    p.wait_for_event("updateAvailable", 1);
    assert_eq!(p.t.call("bundleNext", json!({}))["version"], fg_version);

    // Part 2: headless update check.
    let hl_version = "2.0.0-android-hl-disk-space";
    let hl_t = TestEngine::new(json!({ "platform": "android", "builtinServerPath": "public" }));
    let hl_backend = Backend::start();
    hl_backend.offer(hl_version, web_bundle("android-hl-disk-space"));
    hl_t.engine.set_free_space_override_for_tests(Some(100));
    let hl_config = json!({
        "autoUpdate": "atBackground",
        "httpsOnly": false,
        "updateUrl": format!("{}/updates", hl_backend.server.url),
        "statsUrl": format!("{}/stats", hl_backend.server.url),
    });
    let hl_retry_key = format!("capgo_incomplete_retry_count_{hl_version}");
    for attempt in 1..=5 {
        hl_t.call(
            "bundleSave",
            json!({
                "id": format!("errhl0000{attempt}"),
                "bundle": {
                    "id": format!("errhl0000{attempt}"),
                    "version": hl_version,
                    "downloaded": "2024-01-01T00:00:00.000Z",
                    "checksum": "abc",
                    "status": "error",
                }
            }),
        );
        let res = hl_t.call(
            "headlessUpdateCheck",
            json!({
                "config": hl_config,
                "applyCurrent": false,
            }),
        );
        assert_eq!(res["status"], "failed", "attempt {attempt}: {res}");
        assert_eq!(res["error"], "insufficient_disk_space", "attempt {attempt}: {res}");
        assert_eq!(
            hl_t.kv(&hl_retry_key).and_then(|v| v.parse::<i64>().ok()).unwrap_or(0),
            0,
            "attempt {attempt}: headless pre-request disk-space refusal must refund retry"
        );
        let hl_bundles = hl_t.call("bundleList", json!({ "raw": true }));
        assert!(
            hl_bundles
                .as_array()
                .unwrap()
                .iter()
                .all(|bundle| bundle["status"] != "error"),
            "attempt {attempt}: unexpected headless error bundle left behind: {hl_bundles}"
        );
    }
    let hl_stats_deadline = Instant::now() + Duration::from_secs(5);
    while hl_t.engine.pending_stats_count() > 0 && Instant::now() < hl_stats_deadline {
        std::thread::sleep(Duration::from_millis(20));
    }
    let hl_stats = collect_stats(&hl_backend.server);
    assert!(
        hl_stats
            .iter()
            .filter(|a| a.as_str() == "insufficient_disk_space")
            .count()
            >= 5,
        "expected >=5 Android headless insufficient_disk_space stats: {hl_stats:?}"
    );
    assert!(
        hl_stats.iter().filter(|a| a.as_str() == "download_fail").count() >= 5,
        "expected >=5 Android headless download_fail stats: {hl_stats:?}"
    );

    hl_t.engine.set_free_space_override_for_tests(None);
    let ok = hl_t.call(
        "headlessUpdateCheck",
        json!({
            "config": hl_config,
            "applyCurrent": false,
        }),
    );
    assert_eq!(ok["status"], "updated", "{ok}");
    assert_eq!(ok["version"], hl_version, "{ok}");
}

#[test]
fn android_post_request_content_length_disk_space_keeps_retry_charge_and_hits_limit() {
    use std::io::Read;
    use std::net::TcpListener;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

    let version = "2.0.0-android-post-req-disk-space";
    let bundle = web_bundle("android-post-req-disk-space");
    let checksum = sha256(&bundle);
    let zip_requests = Arc::new(AtomicUsize::new(0));
    let stop = Arc::new(AtomicBool::new(false));
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let base_url = format!("http://{addr}");

    let server_thread = {
        let zip_requests = zip_requests.clone();
        let stop = stop.clone();
        let base_url = base_url.clone();
        let checksum = checksum.clone();
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                if stop.load(Ordering::SeqCst) {
                    break;
                }
                let Ok(mut stream) = stream else {
                    break;
                };
                let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
                let mut buf = Vec::new();
                let mut chunk = [0u8; 4096];
                let header_end = loop {
                    match stream.read(&mut chunk) {
                        Ok(0) | Err(_) => break None,
                        Ok(n) => {
                            buf.extend_from_slice(&chunk[..n]);
                            if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                                break Some(pos + 4);
                            }
                        }
                    }
                };
                let Some(header_end) = header_end else {
                    continue;
                };
                let head = String::from_utf8_lossy(&buf[..header_end]).to_string();
                let path = head
                    .lines()
                    .next()
                    .and_then(|line| line.split_whitespace().nth(1))
                    .unwrap_or_default()
                    .to_string();
                let content_len = head
                    .lines()
                    .find_map(|line| {
                        let (k, v) = line.split_once(':')?;
                        k.eq_ignore_ascii_case("content-length")
                            .then(|| v.trim().parse::<usize>().ok())
                            .flatten()
                    })
                    .unwrap_or(0);
                while buf.len() - header_end < content_len {
                    match stream.read(&mut chunk) {
                        Ok(0) | Err(_) => break,
                        Ok(n) => buf.extend_from_slice(&chunk[..n]),
                    }
                }
                if path.starts_with("/updates") {
                    let json_body = serde_json::to_vec(&json!({
                        "version": version,
                        "url": format!("{base_url}/b.zip"),
                        "checksum": checksum,
                    }))
                    .unwrap();
                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        json_body.len()
                    );
                    let _ = stream.write_all(resp.as_bytes());
                    let _ = stream.write_all(&json_body);
                } else if path.starts_with("/stats") {
                    let _ = stream.write_all(
                        b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}",
                    );
                } else if path.starts_with("/b.zip") {
                    zip_requests.fetch_add(1, Ordering::SeqCst);
                    let _ =
                        stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 500000000\r\nConnection: close\r\n\r\n");
                } else {
                    let _ =
                        stream.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                }
            }
        })
    };

    let t = TestEngine::new(json!({ "platform": "android", "builtinServerPath": "public" }));
    // Above MIN_FREE_BYTES * 2 (100 MiB) so pre-request check passes, below 500 MB * 2 so
    // transfer_zip refuses after reading Content-Length headers.
    t.engine.set_free_space_override_for_tests(Some(200 * 1024 * 1024));
    let retry_key = format!("capgo_incomplete_retry_count_{version}");
    let config = json!({
        "autoUpdate": "atBackground",
        "httpsOnly": false,
        "updateUrl": format!("{base_url}/updates"),
        "statsUrl": format!("{base_url}/stats"),
    });

    for attempt in 1..=4usize {
        let res = t.call(
            "headlessUpdateCheck",
            json!({
                "config": config,
                "applyCurrent": false,
            }),
        );
        assert_eq!(res["status"], "failed", "attempt {attempt}: {res}");
        assert_eq!(res["error"], "insufficient_disk_space", "attempt {attempt}: {res}");
        assert_eq!(
            zip_requests.load(Ordering::SeqCst),
            attempt,
            "attempt {attempt}: expected HTTP request to /b.zip"
        );
        let bundles = t.call("bundleList", json!({ "raw": true }));
        assert!(
            bundles
                .as_array()
                .unwrap()
                .iter()
                .any(|bundle| bundle["version"] == version && bundle["status"] == "error"),
            "attempt {attempt}: expected error bundle record for {version}: {bundles}"
        );
        assert_eq!(
            t.kv(&retry_key).and_then(|v| v.parse::<i64>().ok()).unwrap_or(0),
            (attempt - 1) as i64,
            "attempt {attempt}: expected retry count to remain charged"
        );
    }

    let blocked = t.call(
        "headlessUpdateCheck",
        json!({
            "config": config,
            "applyCurrent": false,
        }),
    );
    assert_eq!(blocked["status"], "failed", "{blocked}");
    assert_eq!(blocked["error"], "retry_limit_reached", "{blocked}");
    assert_eq!(
        zip_requests.load(Ordering::SeqCst),
        4,
        "retry-limited check must not send a 5th request"
    );
    assert_eq!(t.kv(&retry_key).and_then(|v| v.parse::<i64>().ok()).unwrap_or(0), 3);

    stop.store(true, Ordering::SeqCst);
    let _ = std::net::TcpStream::connect(addr);
    let _ = server_thread.join();
}

#[test]
fn android_scheduled_retry_then_low_disk_space_clears_pre_request_refusal_and_hits_limit() {
    let version = "2.0.0-android-sched-disk-space";
    let bundle = web_bundle("android-sched-disk-space");
    let checksum = sha256(&bundle);
    let server_url_slot: Arc<Mutex<String>> = Arc::new(Mutex::new(String::new()));
    let server = {
        let server_url_slot = server_url_slot.clone();
        let checksum = checksum.clone();
        FakeServer::start(move |request| {
            let path = request.url.split('?').next().unwrap_or_default().to_string();
            match path.as_str() {
                "/updates" => FakeServer::json(
                    200,
                    json!({
                        "version": version,
                        "url": format!("{}/b.zip", server_url_slot.lock().unwrap()),
                        "checksum": checksum,
                    }),
                ),
                "/b.zip" => (503, vec![], vec![]),
                "/stats" => FakeServer::json(200, json!({})),
                _ => (404, vec![], vec![]),
            }
        })
    };
    *server_url_slot.lock().unwrap() = server.url.clone();

    let t = TestEngine::new(json!({ "platform": "android", "builtinServerPath": "public" }));
    t.host.reply_to_hook("applyBundle", json!({ "ok": true }));
    t.host.reply_to_hook("scheduleDownload", json!({ "scheduled": true }));
    t.call(
        "pluginLoad",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
                "statsUrl": format!("{}/stats", server.url),
            },
            "native": {
                "versionName": "1.0.0",
                "versionCode": "10",
                "noBackupDir": t.root().join("nobackup").to_string_lossy(),
                "pendingBundleMinAppReadyTimeoutMs": 0,
            },
        }),
    );
    t.call("pluginMethod", json!({ "name": "notifyAppReady", "args": {} }));
    t.engine.wait_for_cleanup_for_tests();

    let retry_key = format!("capgo_incomplete_retry_count_{version}");
    for cycle in 1..=4usize {
        t.engine.set_free_space_override_for_tests(None);
        let queue_deadline = Instant::now() + Duration::from_secs(5);
        loop {
            let status = t.call("pluginMethod", json!({ "name": "triggerUpdateCheck", "args": {} }))["resolve"]
                ["status"]
                .as_str()
                .unwrap_or_default()
                .to_string();
            if status == "queued" {
                break;
            }
            assert_eq!(status, "already_running", "cycle {cycle}: unexpected status {status}");
            assert!(
                Instant::now() < queue_deadline,
                "cycle {cycle}: previous update cycle did not clear"
            );
            std::thread::sleep(Duration::from_millis(10));
        }

        let hook_deadline = Instant::now() + Duration::from_secs(8);
        let job_id = loop {
            let hooks = t.host.hooks_named("scheduleDownload");
            if hooks.len() >= cycle {
                break hooks[cycle - 1]["id"].as_str().unwrap().to_string();
            }
            assert!(
                Instant::now() < hook_deadline,
                "cycle {cycle}: no scheduleDownload hook"
            );
            std::thread::sleep(Duration::from_millis(5));
        };

        let run1 = t.call("runScheduledDownload", json!({ "id": job_id }));
        assert_eq!(run1["result"], "retry", "cycle {cycle}: {run1}");
        let job_path = t.root().join("capgo_download_jobs").join(format!("{job_id}.json"));
        let job_json: Value = serde_json::from_slice(&std::fs::read(&job_path).unwrap()).unwrap();
        assert_eq!(
            job_json["attempted"], true,
            "cycle {cycle}: expected attempted=true persisted in {job_json}"
        );

        t.engine.set_free_space_override_for_tests(Some(100));
        let run2 = t.call("runScheduledDownload", json!({ "id": job_id }));
        assert_eq!(run2["result"], "failure", "cycle {cycle}: {run2}");
        assert_eq!(
            run2["error"]["code"], "insufficient_disk_space",
            "cycle {cycle}: {run2}"
        );

        let event_deadline = Instant::now() + Duration::from_secs(8);
        while t.host.events_named("downloadFailed").len() < cycle {
            assert!(
                Instant::now() < event_deadline,
                "cycle {cycle}: timed out waiting for downloadFailed"
            );
            std::thread::sleep(Duration::from_millis(10));
        }

        let bundles = t.call("bundleList", json!({ "raw": true }));
        assert!(
            bundles
                .as_array()
                .unwrap()
                .iter()
                .any(|bundle| bundle["id"] == job_id && bundle["status"] == "error"),
            "cycle {cycle}: expected job {job_id} marked error: {bundles}"
        );
        assert_eq!(
            t.kv(&retry_key).and_then(|v| v.parse::<i64>().ok()).unwrap_or(0),
            (cycle - 1) as i64,
            "cycle {cycle}: expected retry count to remain charged"
        );
    }

    t.engine.set_free_space_override_for_tests(None);
    let queue_deadline = Instant::now() + Duration::from_secs(5);
    loop {
        let status = t.call("pluginMethod", json!({ "name": "triggerUpdateCheck", "args": {} }))["resolve"]["status"]
            .as_str()
            .unwrap_or_default()
            .to_string();
        if status == "queued" {
            break;
        }
        assert_eq!(status, "already_running", "cycle 5: unexpected status {status}");
        assert!(
            Instant::now() < queue_deadline,
            "cycle 5: previous update cycle did not clear"
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    let event_deadline = Instant::now() + Duration::from_secs(8);
    while t.host.events_named("downloadFailed").len() < 5 {
        assert!(
            Instant::now() < event_deadline,
            "cycle 5: timed out waiting for downloadFailed"
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(
        t.host.hooks_named("scheduleDownload").len(),
        4,
        "retry-limited cycle must not schedule a 5th job"
    );
    assert_eq!(t.kv(&retry_key).and_then(|v| v.parse::<i64>().ok()).unwrap_or(0), 3);
}

#[test]
fn set_custom_id_empty_clears_persisted_id_even_when_persistence_disabled() {
    let custom_id_key = "CapacitorUpdater.customId";
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let host = Arc::new(capgo_updater_core::host::MemoryHost::default());
    let seen_custom_ids: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
    let seen_clone = seen_custom_ids.clone();
    let server = FakeServer::start(move |request| {
        if request.url.starts_with("/updates") {
            let cid = request.json()["custom_id"].as_str().unwrap_or_default().to_string();
            seen_clone.lock().unwrap().push(cid);
            FakeServer::json(
                200,
                json!({ "error": "no_new_version_available", "kind": "up_to_date" }),
            )
        } else {
            FakeServer::json(200, json!({}))
        }
    });

    let make_engine = || {
        AbiEngine::new(
            host.clone(),
            &json!({
                "platform": "ios",
                "appId": "app.capgo.test",
                "pluginVersion": "8.0.0",
                "versionBuild": "1.0.0",
                "versionCode": "10",
                "versionOs": "14",
                "deviceId": "device-custom-id",
                "builtinServerPath": "",
                "bundleRoot": root.join("versions").to_string_lossy(),
                "storageRoot": root.to_string_lossy(),
                "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
                "httpsOnly": false,
            }),
        )
        .unwrap()
    };
    let load_with_persist = |engine: &Arc<AbiEngine>, persist: bool| {
        engine
            .call(
                "pluginLoad",
                &json!({
                    "config": {
                        "autoUpdate": false,
                        "persistCustomId": persist,
                        "httpsOnly": false,
                        "updateUrl": format!("{}/updates", server.url),
                        "statsUrl": format!("{}/stats", server.url),
                    },
                    "native": {
                        "versionName": "1.0.0",
                        "versionCode": "10",
                        "noBackupDir": root.join("nobackup").to_string_lossy(),
                        "trackUncleanExits": false,
                    },
                }),
            )
            .unwrap();
        engine.wait_for_cleanup_for_tests();
    };

    // 1. Save "user-42" with persistCustomId: true.
    let e1 = make_engine();
    load_with_persist(&e1, true);
    e1.call(
        "pluginMethod",
        &json!({ "name": "setCustomId", "args": { "customId": "user-42" } }),
    )
    .unwrap();
    assert_eq!(host.kv_get(custom_id_key, None).as_deref(), Some("user-42"));

    // 2. Relaunch with persistCustomId: false; non-empty id does not overwrite persisted value.
    let e2 = make_engine();
    load_with_persist(&e2, false);
    e2.call(
        "pluginMethod",
        &json!({ "name": "setCustomId", "args": { "customId": "ephemeral-99" } }),
    )
    .unwrap();
    assert_eq!(host.kv_get(custom_id_key, None).as_deref(), Some("user-42"));

    // 3. Clearing with "" removes persisted customId even though persistCustomId is false.
    e2.call(
        "pluginMethod",
        &json!({ "name": "setCustomId", "args": { "customId": "" } }),
    )
    .unwrap();
    assert_eq!(host.kv_get(custom_id_key, None), None);

    // 4. Relaunch with persistCustomId: true and confirm "user-42" is not resurrected.
    let e3 = make_engine();
    load_with_persist(&e3, true);
    assert_eq!(host.kv_get(custom_id_key, None), None);
    e3.call("pluginMethod", &json!({ "name": "getLatest", "args": {} }))
        .unwrap();
    assert_eq!(seen_custom_ids.lock().unwrap().last().map(String::as_str), Some(""));
}

#[test]
fn plain_reload_superseded_by_peer_does_not_arm_watchdog_for_peer() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, MemoryHost,
    };

    struct BlockingPlainReloadHost {
        inner: Arc<MemoryHost>,
        entered_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        release_rx: Mutex<Option<std::sync::mpsc::Receiver<()>>>,
    }

    impl Host for BlockingPlainReloadHost {
        fn log(&self, level: capgo_updater_core::host::LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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
        fn emit_retained(&self, event: &str, payload: &Value) {
            self.inner.emit_retained(event, payload);
        }
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" && payload["path"].as_str().unwrap_or_default().ends_with("live000001") {
                if let Some(tx) = self.entered_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                    if let Some(rx) = self.release_rx.lock().unwrap().take() {
                        let _ = rx.recv_timeout(Duration::from_secs(5));
                    }
                    return Some(json!({ "ok": true }));
                }
            }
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

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let inner = Arc::new(MemoryHost::default());
    inner.reply_to_hook("applyBundle", json!({ "ok": true }));
    let (entered_tx, entered_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel();
    let host_a = Arc::new(BlockingPlainReloadHost {
        inner: inner.clone(),
        entered_tx: Mutex::new(None),
        release_rx: Mutex::new(None),
    });
    let make_config = || {
        json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "8.0.0",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "14",
            "deviceId": "device-plain-reload-superseded",
            "builtinServerPath": "",
            "bundleRoot": root.join("versions").to_string_lossy(),
            "storageRoot": root.to_string_lossy(),
            "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
            "httpsOnly": false,
        })
    };
    let engine_a = AbiEngine::new(host_a.clone(), &make_config()).unwrap();
    let engine_b = AbiEngine::new(inner.clone(), &make_config()).unwrap();
    for (id, version, status) in [("live000001", "1.5.0", "success"), ("peer000002", "2.0.0", "pending")] {
        let bundle_dir = root.join("versions").join(id);
        std::fs::create_dir_all(&bundle_dir).unwrap();
        std::fs::write(bundle_dir.join("index.html"), "<html></html>").unwrap();
        engine_a
            .call(
                "bundleSave",
                &json!({
                    "id": id,
                    "bundle": {
                        "id": id,
                        "version": version,
                        "downloaded": "2024-01-01T00:00:00.000Z",
                        "checksum": "abc",
                        "status": status,
                    }
                }),
            )
            .unwrap();
    }
    let backend = Backend::start();
    engine_a
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "appReadyTimeout": 250,
                    "resetWhenUpdate": false,
                    "autoDeleteFailed": false,
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", backend.server.url),
                    "statsUrl": format!("{}/stats", backend.server.url),
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "reloadWaitsForAppReady": false,
                    "pendingBundleMinAppReadyTimeoutMs": 250,
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    engine_a.wait_for_cleanup_for_tests();
    engine_a
        .call(
            "pluginMethod",
            &json!({ "name": "set", "args": { "id": "live000001" } }),
        )
        .unwrap();
    let gen = inner
        .hooks_named("applyBundle")
        .last()
        .and_then(|payload| payload["readyGeneration"].as_i64())
        .expect("applyBundle readyGeneration");
    engine_a
        .call(
            "pluginMethod",
            &json!({ "name": "notifyAppReady", "args": { "loadGeneration": gen } }),
        )
        .unwrap();

    *host_a.entered_tx.lock().unwrap() = Some(entered_tx);
    *host_a.release_rx.lock().unwrap() = Some(release_rx);

    let worker_a = engine_a.clone();
    let reload_thread = std::thread::spawn(move || {
        worker_a
            .call("pluginMethod", &json!({ "name": "reload", "args": {} }))
            .unwrap()
    });
    entered_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    assert_eq!(
        engine_b.call("bundleSet", &json!({ "id": "peer000002" })).unwrap()["set"],
        true
    );
    let _ = release_tx.send(());

    let res = reload_thread.join().unwrap();
    assert!(
        res.get("reject").is_some(),
        "superseded plain reload must reject: {res}"
    );
    std::thread::sleep(Duration::from_millis(600));
    assert_eq!(
        engine_a.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
        "peer000002"
    );
    assert_eq!(
        engine_b.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
        "peer000002"
    );
    assert!(
        inner.events_named("updateFailed").is_empty(),
        "unexpected updateFailed: {:?}",
        inner.events_named("updateFailed")
    );
}

#[test]
fn watchdog_rollback_superseded_inside_resetting_log_preserves_peer() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, MemoryHost,
    };

    struct ResettingLogPeerHost {
        inner: Arc<MemoryHost>,
        peer: Mutex<Option<Arc<AbiEngine>>>,
        peer_activated: std::sync::atomic::AtomicBool,
    }

    impl Host for ResettingLogPeerHost {
        fn log(&self, level: capgo_updater_core::host::LogLevel, message: &str) {
            self.inner.log(level, message);
            if message.starts_with("Resetting to:")
                && !self.peer_activated.swap(true, std::sync::atomic::Ordering::SeqCst)
            {
                if let Some(peer) = self.peer.lock().unwrap().clone() {
                    assert_eq!(
                        peer.call("bundleSet", &json!({ "id": "peer000003" })).unwrap()["set"],
                        true
                    );
                }
            }
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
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

    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let inner = Arc::new(MemoryHost::default());
    inner.reply_to_hook("applyBundle", json!({ "ok": true }));
    let host_a = Arc::new(ResettingLogPeerHost {
        inner: inner.clone(),
        peer: Mutex::new(None),
        peer_activated: std::sync::atomic::AtomicBool::new(false),
    });
    let make_config = || {
        json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "8.0.0",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "14",
            "deviceId": "device-watchdog-resetting-peer",
            "builtinServerPath": "",
            "bundleRoot": root.join("versions").to_string_lossy(),
            "storageRoot": root.to_string_lossy(),
            "cacheDir": root.join("cache/capgo_downloads").to_string_lossy(),
            "httpsOnly": false,
        })
    };
    let engine_a = AbiEngine::new(host_a.clone(), &make_config()).unwrap();
    let engine_b = AbiEngine::new(inner.clone(), &make_config()).unwrap();
    *host_a.peer.lock().unwrap() = Some(engine_b.clone());
    for (id, version, status) in [
        ("fb00000001", "1.0.1", "success"),
        ("bad0000002", "2.0.0", "pending"),
        ("peer000003", "3.0.0", "success"),
    ] {
        let bundle_dir = root.join("versions").join(id);
        std::fs::create_dir_all(&bundle_dir).unwrap();
        std::fs::write(bundle_dir.join("index.html"), "<html></html>").unwrap();
        engine_a
            .call(
                "bundleSave",
                &json!({
                    "id": id,
                    "bundle": {
                        "id": id,
                        "version": version,
                        "downloaded": "2024-01-01T00:00:00.000Z",
                        "checksum": "abc",
                        "status": status,
                    }
                }),
            )
            .unwrap();
    }
    let backend = Backend::start();
    engine_a
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "appReadyTimeout": 200,
                    "resetWhenUpdate": false,
                    "autoDeleteFailed": false,
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", backend.server.url),
                    "statsUrl": format!("{}/stats", backend.server.url),
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "reloadWaitsForAppReady": false,
                    "pendingBundleMinAppReadyTimeoutMs": 200,
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    engine_a.wait_for_cleanup_for_tests();
    engine_a
        .call(
            "pluginMethod",
            &json!({ "name": "set", "args": { "id": "fb00000001" } }),
        )
        .unwrap();
    let gen = inner
        .hooks_named("applyBundle")
        .last()
        .and_then(|payload| payload["readyGeneration"].as_i64())
        .expect("applyBundle readyGeneration");
    engine_a
        .call(
            "pluginMethod",
            &json!({ "name": "notifyAppReady", "args": { "loadGeneration": gen } }),
        )
        .unwrap();
    engine_a
        .call(
            "pluginMethod",
            &json!({ "name": "set", "args": { "id": "bad0000002" } }),
        )
        .unwrap();

    wait_until("watchdog rollback reports superseded after peer activation", || {
        host_a.peer_activated.load(std::sync::atomic::Ordering::SeqCst)
            && inner
                .logs
                .lock()
                .unwrap()
                .iter()
                .any(|(_, msg)| msg.contains("Reset to fallback bundle superseded by a newer bundle activation"))
    });
    std::thread::sleep(Duration::from_millis(350));
    assert_eq!(
        engine_a.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
        "peer000003"
    );
    assert_eq!(
        engine_b.call("bundleCurrent", &json!({})).unwrap()["bundle"]["id"],
        "peer000003"
    );
}

#[test]
fn app_background_captures_timestamp_before_queued_lifecycle_work_runs() {
    use capgo_updater_core::host::{Host, LogLevel, MemoryHost};
    use std::sync::{
        atomic::{AtomicUsize, Ordering},
        mpsc, Arc, Mutex,
    };

    struct PauseFirstBackgroundHost {
        inner: MemoryHost,
        end_count: AtomicUsize,
        pause_tx: Mutex<Option<mpsc::Sender<()>>>,
        release_rx: Mutex<Option<mpsc::Receiver<()>>>,
        second_end_tx: Mutex<Option<mpsc::Sender<()>>>,
    }

    impl Host for PauseFirstBackgroundHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, ns: Option<&str>) -> Option<String> {
            self.inner.kv_get(key, ns)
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
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "backgroundTask" && payload["name"] == "CapgoInstallNext" && payload["action"] == "end" {
                let count = self.end_count.fetch_add(1, Ordering::SeqCst) + 1;
                if count == 1 {
                    if let Some(tx) = self.pause_tx.lock().unwrap().take() {
                        let _ = tx.send(());
                    }
                    if let Some(rx) = self.release_rx.lock().unwrap().take() {
                        let _ = rx.recv_timeout(Duration::from_secs(5));
                    }
                } else if count == 2 {
                    if let Some(tx) = self.second_end_tx.lock().unwrap().take() {
                        let _ = tx.send(());
                    }
                }
            }
            self.inner.hook(name, payload)
        }
    }

    let dir = tempfile::tempdir().unwrap();
    let (pause_tx, pause_rx) = mpsc::channel();
    let (release_tx, release_rx) = mpsc::channel();
    let (second_end_tx, second_end_rx) = mpsc::channel();
    let host = Arc::new(PauseFirstBackgroundHost {
        inner: MemoryHost::default(),
        end_count: AtomicUsize::new(0),
        pause_tx: Mutex::new(Some(pause_tx)),
        release_rx: Mutex::new(Some(release_rx)),
        second_end_tx: Mutex::new(Some(second_end_tx)),
    });
    let engine = capgo_updater_core::engine::Engine::new(
        host.clone(),
        &json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "16",
            "deviceId": "device-bg-ts",
            "builtinServerPath": "",
            "bundleRoot": dir.path().join("versions").to_string_lossy(),
            "storageRoot": dir.path().to_string_lossy(),
            "cacheDir": dir.path().join("cache/capgo_downloads").to_string_lossy(),
        }),
    )
    .unwrap();
    engine
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "httpsOnly": false,
                    "statsUrl": "",
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": dir.path().join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();

    // Park the lifecycle worker at the end of background_work #1.
    engine.call("appBackground", &json!({})).unwrap();
    pause_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    let now_ms = || {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis() as i64
    };
    let t0 = now_ms();
    // Enqueue background_work #2 while the worker is still blocked.
    engine.call("appBackground", &json!({})).unwrap();
    let t_after_call = now_ms();
    std::thread::sleep(Duration::from_millis(100));
    let t_before_release = now_ms();
    assert!(t_before_release >= t_after_call + 80);

    let _ = release_tx.send(());
    second_end_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    let stored: i64 = host
        .inner
        .kv_get("BACKGROUND_TIMESTAMP_KEY_CAPGO", None)
        .expect("BACKGROUND_TIMESTAMP_KEY_CAPGO must be written")
        .parse()
        .expect("BACKGROUND_TIMESTAMP_KEY_CAPGO must be an integer");
    assert!(
        stored >= t0 && stored < t_before_release,
        "expected stored background timestamp ({stored}) in [{t0}, {t_before_release}), not worker execution time"
    );
}

#[test]
fn app_foreground_captures_timestamp_so_queue_latency_does_not_clear_background_delay() {
    use capgo_updater_core::host::{Host, LogLevel, MemoryHost};
    use std::sync::{
        atomic::{AtomicBool, Ordering},
        mpsc, Arc, Mutex,
    };

    struct PauseBgThenSignalFgHost {
        inner: MemoryHost,
        paused_once: AtomicBool,
        pause_tx: Mutex<Option<mpsc::Sender<()>>>,
        release_rx: Mutex<Option<mpsc::Receiver<()>>>,
        fg_cleared_tx: Mutex<Option<mpsc::Sender<()>>>,
    }

    impl Host for PauseBgThenSignalFgHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, ns: Option<&str>) -> Option<String> {
            self.inner.kv_get(key, ns)
        }
        fn kv_set(&self, key: &str, value: Option<&str>) {
            self.inner.kv_set(key, value);
            if key == "BACKGROUND_TIMESTAMP_KEY_CAPGO" && value.is_none() {
                if let Some(tx) = self.fg_cleared_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                }
            }
        }
        fn kv_keys(&self) -> Vec<String> {
            self.inner.kv_keys()
        }
        fn emit(&self, event: &str, payload: &Value) {
            self.inner.emit(event, payload);
        }
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "backgroundTask"
                && payload["name"] == "CapgoInstallNext"
                && payload["action"] == "end"
                && !self.paused_once.swap(true, Ordering::SeqCst)
            {
                if let Some(tx) = self.pause_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                }
                if let Some(rx) = self.release_rx.lock().unwrap().take() {
                    let _ = rx.recv_timeout(Duration::from_secs(5));
                }
            }
            self.inner.hook(name, payload)
        }
    }

    let dir = tempfile::tempdir().unwrap();
    let (pause_tx, pause_rx) = mpsc::channel();
    let (release_tx, release_rx) = mpsc::channel();
    let (fg_cleared_tx, fg_cleared_rx) = mpsc::channel();
    let host = Arc::new(PauseBgThenSignalFgHost {
        inner: MemoryHost::default(),
        paused_once: AtomicBool::new(false),
        pause_tx: Mutex::new(Some(pause_tx)),
        release_rx: Mutex::new(Some(release_rx)),
        fg_cleared_tx: Mutex::new(Some(fg_cleared_tx)),
    });
    let engine = capgo_updater_core::engine::Engine::new(
        host.clone(),
        &json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "16",
            "deviceId": "device-fg-ts",
            "builtinServerPath": "",
            "bundleRoot": dir.path().join("versions").to_string_lossy(),
            "storageRoot": dir.path().to_string_lossy(),
            "cacheDir": dir.path().join("cache/capgo_downloads").to_string_lossy(),
        }),
    )
    .unwrap();
    engine
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "httpsOnly": false,
                    "statsUrl": "",
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": dir.path().join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();

    let set_delay = engine
        .call(
            "pluginMethod",
            &json!({
                "name": "setMultiDelay",
                "args": { "delayConditions": [{ "kind": "background", "value": "300" }] },
            }),
        )
        .unwrap();
    assert!(set_delay.get("reject").is_none(), "setMultiDelay rejected: {set_delay}");

    // Background #1 stores the timestamp and then parks the lifecycle worker.
    engine.call("appBackground", &json!({})).unwrap();
    pause_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    // Immediately return to foreground, then hold the worker past the 300 ms limit.
    engine.call("appForeground", &json!({})).unwrap();
    std::thread::sleep(Duration::from_millis(500));
    let _ = release_tx.send(());
    fg_cleared_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    let raw = host
        .inner
        .kv_get("DELAY_CONDITION_PREFERENCES_CAPGO", None)
        .expect("background delay condition must be preserved when foreground arrived immediately");
    let conditions: Value = serde_json::from_str(&raw).unwrap();
    let arr = conditions.as_array().expect("delay conditions must be a JSON array");
    assert!(
        arr.iter().any(|c| c["kind"] == "background" && c["value"] == "300"),
        "expected background 300ms delay to remain intact, got {conditions}"
    );
}

#[test]
fn app_terminate_invalidates_queued_background_work_timestamp() {
    use capgo_updater_core::host::{Host, LogLevel, MemoryHost};
    use std::sync::{
        atomic::{AtomicBool, Ordering},
        mpsc, Arc, Mutex,
    };

    struct PauseBgTrackTerminateHost {
        inner: MemoryHost,
        paused_once: AtomicBool,
        track_writes: AtomicBool,
        wrote_nonzero_after_terminate: AtomicBool,
        pause_tx: Mutex<Option<mpsc::Sender<()>>>,
        release_rx: Mutex<Option<mpsc::Receiver<()>>>,
        fg_cleared_tx: Mutex<Option<mpsc::Sender<()>>>,
    }

    impl Host for PauseBgTrackTerminateHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, ns: Option<&str>) -> Option<String> {
            self.inner.kv_get(key, ns)
        }
        fn kv_set(&self, key: &str, value: Option<&str>) {
            if key == "BACKGROUND_TIMESTAMP_KEY_CAPGO" && self.track_writes.load(Ordering::SeqCst) {
                if let Some(v) = value {
                    if v != "0" {
                        self.wrote_nonzero_after_terminate.store(true, Ordering::SeqCst);
                    }
                } else if let Some(tx) = self.fg_cleared_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                }
            }
            self.inner.kv_set(key, value);
        }
        fn kv_keys(&self) -> Vec<String> {
            self.inner.kv_keys()
        }
        fn emit(&self, event: &str, payload: &Value) {
            self.inner.emit(event, payload);
        }
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "backgroundTask"
                && payload["name"] == "CapgoInstallNext"
                && payload["action"] == "end"
                && !self.paused_once.swap(true, Ordering::SeqCst)
            {
                if let Some(tx) = self.pause_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                }
                if let Some(rx) = self.release_rx.lock().unwrap().take() {
                    let _ = rx.recv_timeout(Duration::from_secs(5));
                }
            }
            self.inner.hook(name, payload)
        }
    }

    let dir = tempfile::tempdir().unwrap();
    let (pause_tx, pause_rx) = mpsc::channel();
    let (release_tx, release_rx) = mpsc::channel();
    let (fg_cleared_tx, fg_cleared_rx) = mpsc::channel();
    let host = Arc::new(PauseBgTrackTerminateHost {
        inner: MemoryHost::default(),
        paused_once: AtomicBool::new(false),
        track_writes: AtomicBool::new(false),
        wrote_nonzero_after_terminate: AtomicBool::new(false),
        pause_tx: Mutex::new(Some(pause_tx)),
        release_rx: Mutex::new(Some(release_rx)),
        fg_cleared_tx: Mutex::new(Some(fg_cleared_tx)),
    });
    let engine = capgo_updater_core::engine::Engine::new(
        host.clone(),
        &json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "16",
            "deviceId": "device-term-ts",
            "builtinServerPath": "",
            "bundleRoot": dir.path().join("versions").to_string_lossy(),
            "storageRoot": dir.path().to_string_lossy(),
            "cacheDir": dir.path().join("cache/capgo_downloads").to_string_lossy(),
        }),
    )
    .unwrap();
    engine
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "httpsOnly": false,
                    "statsUrl": "",
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": dir.path().join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();

    let set_delay = engine
        .call(
            "pluginMethod",
            &json!({
                "name": "setMultiDelay",
                "args": { "delayConditions": [{ "kind": "background", "value": "0" }] },
            }),
        )
        .unwrap();
    assert!(set_delay.get("reject").is_none(), "setMultiDelay rejected: {set_delay}");

    // Park lifecycle worker at end of background_work #1.
    engine.call("appBackground", &json!({})).unwrap();
    pause_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    // Queue background_work #2, wait briefly, then terminate.
    engine.call("appBackground", &json!({})).unwrap();
    std::thread::sleep(Duration::from_millis(20));
    engine.call("appTerminate", &json!({})).unwrap();
    host.track_writes.store(true, Ordering::SeqCst);

    // Release worker so queued background_work #2 runs, then foreground and verify.
    let _ = release_tx.send(());
    engine.call("appForeground", &json!({})).unwrap();
    fg_cleared_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    assert!(
        !host.wrote_nonzero_after_terminate.load(Ordering::SeqCst),
        "queued background_work must not overwrite BACKGROUND_TIMESTAMP_KEY_CAPGO with a non-zero timestamp after appTerminate"
    );
    let raw = host
        .inner
        .kv_get("DELAY_CONDITION_PREFERENCES_CAPGO", None)
        .expect("background 0ms delay must remain intact after appTerminate cleared timestamp");
    let conditions: Value = serde_json::from_str(&raw).unwrap();
    let arr = conditions.as_array().expect("delay conditions must be a JSON array");
    assert!(
        arr.iter().any(|c| c["kind"] == "background" && c["value"] == "0"),
        "expected background 0ms delay to remain intact, got {conditions}"
    );
}

#[test]
fn app_background_followed_by_terminate_still_installs_queued_next_bundle() {
    use capgo_updater_core::host::{Host, LogLevel, MemoryHost};
    use std::sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering},
        mpsc, Arc, Mutex,
    };

    struct PauseBgInstallOnTermHost {
        inner: MemoryHost,
        end_count: AtomicUsize,
        track_writes: AtomicBool,
        wrote_nonzero_after_terminate: AtomicBool,
        pause_tx: Mutex<Option<mpsc::Sender<()>>>,
        release_rx: Mutex<Option<mpsc::Receiver<()>>>,
        second_end_tx: Mutex<Option<mpsc::Sender<()>>>,
    }

    impl Host for PauseBgInstallOnTermHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, ns: Option<&str>) -> Option<String> {
            self.inner.kv_get(key, ns)
        }
        fn kv_set(&self, key: &str, value: Option<&str>) {
            if key == "BACKGROUND_TIMESTAMP_KEY_CAPGO" && self.track_writes.load(Ordering::SeqCst) {
                if let Some(v) = value {
                    if v != "0" {
                        self.wrote_nonzero_after_terminate.store(true, Ordering::SeqCst);
                    }
                }
            }
            self.inner.kv_set(key, value);
        }
        fn kv_keys(&self) -> Vec<String> {
            self.inner.kv_keys()
        }
        fn emit(&self, event: &str, payload: &Value) {
            self.inner.emit(event, payload);
        }
        fn hook(&self, name: &str, payload: &Value) -> Option<Value> {
            if name == "applyBundle" {
                return Some(json!({ "ok": true, "guard": false }));
            }
            if name == "backgroundTask" && payload["name"] == "CapgoInstallNext" && payload["action"] == "end" {
                let n = self.end_count.fetch_add(1, Ordering::SeqCst) + 1;
                if n == 1 {
                    if let Some(tx) = self.pause_tx.lock().unwrap().take() {
                        let _ = tx.send(());
                    }
                    if let Some(rx) = self.release_rx.lock().unwrap().take() {
                        let _ = rx.recv_timeout(Duration::from_secs(5));
                    }
                } else if n == 2 {
                    if let Some(tx) = self.second_end_tx.lock().unwrap().take() {
                        let _ = tx.send(());
                    }
                }
            }
            self.inner.hook(name, payload)
        }
    }

    let dir = tempfile::tempdir().unwrap();
    let (pause_tx, pause_rx) = mpsc::channel();
    let (release_tx, release_rx) = mpsc::channel();
    let (second_end_tx, second_end_rx) = mpsc::channel();
    let host = Arc::new(PauseBgInstallOnTermHost {
        inner: MemoryHost::default(),
        end_count: AtomicUsize::new(0),
        track_writes: AtomicBool::new(false),
        wrote_nonzero_after_terminate: AtomicBool::new(false),
        pause_tx: Mutex::new(Some(pause_tx)),
        release_rx: Mutex::new(Some(release_rx)),
        second_end_tx: Mutex::new(Some(second_end_tx)),
    });
    let engine = capgo_updater_core::engine::Engine::new(
        host.clone(),
        &json!({
            "platform": "ios",
            "appId": "app.capgo.test",
            "pluginVersion": "9.1.9",
            "versionBuild": "1.0.0",
            "versionCode": "10",
            "versionOs": "16",
            "deviceId": "device-bg-term-install",
            "builtinServerPath": "",
            "bundleRoot": dir.path().join("versions").to_string_lossy(),
            "storageRoot": dir.path().to_string_lossy(),
            "cacheDir": dir.path().join("cache/capgo_downloads").to_string_lossy(),
        }),
    )
    .unwrap();
    engine
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": false,
                    "httpsOnly": false,
                    "statsUrl": "",
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": dir.path().join("nobackup").to_string_lossy(),
                    "trackUncleanExits": false,
                },
            }),
        )
        .unwrap();
    engine.wait_for_cleanup_for_tests();

    // Park lifecycle worker at end of background_work #1.
    engine.call("appBackground", &json!({})).unwrap();
    pause_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    // Prepare and queue a pending bundle.
    let bundle_dir = dir.path().join("versions/queuednext");
    std::fs::create_dir_all(&bundle_dir).unwrap();
    std::fs::write(bundle_dir.join("index.html"), b"<html>next</html>").unwrap();
    engine
        .call(
            "bundleSave",
            &json!({
                "id": "queuednext",
                "bundle": { "id": "queuednext", "version": "2.0.0", "status": "pending" },
            }),
        )
        .unwrap();
    let next_res = engine
        .call(
            "pluginMethod",
            &json!({ "name": "next", "args": { "id": "queuednext" } }),
        )
        .unwrap();
    assert!(next_res.get("reject").is_none(), "next rejected: {next_res}");

    // Queue background_work #2, then immediately terminate before it runs.
    engine.call("appBackground", &json!({})).unwrap();
    engine.call("appTerminate", &json!({})).unwrap();
    host.track_writes.store(true, Ordering::SeqCst);

    let _ = release_tx.send(());
    second_end_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    let current = engine.call("bundleCurrent", &json!({})).unwrap();
    assert_eq!(
        current["id"], "queuednext",
        "queued bundle must still install when appTerminate follows appBackground"
    );
    assert!(
        !host.wrote_nonzero_after_terminate.load(Ordering::SeqCst),
        "queued background_work must not write a non-zero timestamp after appTerminate"
    );
    assert_eq!(
        host.inner.kv_get("BACKGROUND_TIMESTAMP_KEY_CAPGO", None).as_deref(),
        Some("0"),
        "BACKGROUND_TIMESTAMP_KEY_CAPGO must stay 0 after appTerminate"
    );
}
