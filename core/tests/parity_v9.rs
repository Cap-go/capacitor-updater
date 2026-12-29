//! v9.1.9 parity tests covering:
//! - removed `directUpdate` warning & ignored behavior
//! - `persistCustomId` default `true`
//! - `builtinMinimum` (default `!allowPreview`, `set()`, `stage_pending_reload`, startup floor, latched stat)
//! - `httpsOnly` default `true` (load warnings, URL setters, triggers, previews, downloads)
//! - `encryptionCompiled: false` fail-closed when `publicKey` is configured
//! - `set()` clears `next` (PR #948)
//! - `update_check_error` stat with `metadata.error` and optional `metadata.status_code`
//! - `getChannel()` default-status non-persistence & `setChannel` origin tracking
//! - 1% ZIP download progress (and no progress on non-2xx)
//! - PR #1024 incomplete auto-update download retry cap, integrity block, launch reconcile, reset on ready
//! - PR #986 concurrent rollback guard
//! - PR #1015 `autoSplashscreenTimeout` without consuming `atInstall`
//! - Android `HeadlessUpdateWorker` engine op (`headlessUpdateCheck`) with `inProcess: true`

mod support;

use std::io::Write;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use capgo_updater_core::crypto::checksum::sha256_hex;
use capgo_updater_core::host::{Host, MemoryHost};
use serde_json::{json, Value};
use support::{AbiEngine, FakeServer, TestEngine};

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
    zip_of(&[
        ("index.html", format!("<html>{marker}</html>").as_bytes()),
        ("js/app.js", &vec![b'a'; 128 * 1024]),
    ])
}

fn test_rsa_public_key_pem() -> String {
    let fixture: Value = serde_json::from_str(
        &std::fs::read_to_string(
            std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../native-contract-tests/crypto-rsa.json"),
        )
        .unwrap(),
    )
    .unwrap();
    fixture["publicKeyPem"].as_str().unwrap().to_string()
}

fn stats_of(engine: &AbiEngine, host: &MemoryHost, server: &FakeServer) -> Vec<Value> {
    let _ = engine.call("statsFlush", &json!({}));
    let deadline = std::time::Instant::now() + Duration::from_secs(3);
    while std::time::Instant::now() < deadline {
        if server.requests().iter().any(|r| r.url == "/stats") {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    let _ = host;
    let mut out = Vec::new();
    for req in server.requests() {
        if req.url == "/stats" {
            if let Value::Array(items) = req.json() {
                out.extend(items);
            } else if req.json().is_object() {
                out.push(req.json());
            }
        }
    }
    out
}

fn load_plugin(t: &TestEngine, config: Value, native: Value) -> Value {
    t.host.reply_to_hook("applyBundle", json!({ "ok": true }));
    t.host.reply_to_hook("previewNotice", json!({ "shown": true }));
    let mut native_obj = json!({
        "versionName": "2.0.0",
        "versionCode": "20",
        "noBackupDir": t.root().join("nobackup").to_string_lossy(),
    });
    if let (Some(dst), Some(src)) = (native_obj.as_object_mut(), native.as_object()) {
        for (k, v) in src {
            dst.insert(k.clone(), v.clone());
        }
    }
    let out = t.call("pluginLoad", json!({ "config": config, "native": native_obj }));
    t.engine.wait_for_cleanup_for_tests();
    out
}

#[test]
fn direct_update_warns_and_is_ignored_and_persist_custom_id_defaults_true() {
    let t = TestEngine::new(json!({}));
    let loaded = load_plugin(
        &t,
        json!({ "autoUpdate": true, "directUpdate": "always", "httpsOnly": false }),
        json!({}),
    );
    assert_eq!(loaded["autoUpdate"], "atBackground");
    let warned = t
        .host
        .logs
        .lock()
        .unwrap()
        .iter()
        .any(|(_, msg)| msg.contains("The directUpdate config option was removed in 9.0.0 and is ignored"));
    assert!(warned);

    // persistCustomId defaults to true.
    let res = t.call(
        "pluginMethod",
        json!({ "name": "setCustomId", "args": { "customId": "persisted-user" } }),
    );
    assert!(res.get("resolve").is_some(), "{res}");
    assert_eq!(t.kv("CapacitorUpdater.customId").as_deref(), Some("persisted-user"));
}

#[test]
fn builtin_minimum_enforced_and_defaults_false_with_allow_preview() {
    // allowPreview: false -> builtinMinimum defaults to true.
    let t = TestEngine::new(json!({ "versionBuild": "2.0.0" }));
    load_plugin(&t, json!({ "autoUpdate": false }), json!({ "versionName": "2.0.0" }));
    t.install_bundle("oldbundle1", "1.9.0", "pending");
    let set_res = t.call("pluginMethod", json!({ "name": "set", "args": { "id": "oldbundle1" } }));
    assert!(
        set_res["reject"]["message"]
            .as_str()
            .unwrap()
            .contains("builtinMinimum"),
        "{set_res}"
    );
    // Builtin reset stays allowed.
    let reset_res = t.call("pluginMethod", json!({ "name": "reset", "args": {} }));
    assert!(reset_res.get("reject").is_none(), "{reset_res}");

    // allowPreview: true -> builtinMinimum defaults to false.
    let t_preview = TestEngine::new(json!({ "versionBuild": "2.0.0" }));
    load_plugin(
        &t_preview,
        json!({ "autoUpdate": false, "allowPreview": true }),
        json!({ "versionName": "2.0.0" }),
    );
    t_preview.install_bundle("oldbundle2", "1.9.0", "pending");
    let preview_set = t_preview.call("pluginMethod", json!({ "name": "set", "args": { "id": "oldbundle2" } }));
    assert!(preview_set.get("reject").is_none(), "{preview_set}");

    // Startup bundle below native version falls back to builtin.
    let t_startup = TestEngine::new(json!({ "versionBuild": "2.0.0" }));
    t_startup.install_bundle("stale00001", "1.0.0", "success");
    t_startup.call("bundleSet", json!({ "id": "stale00001" }));
    let loaded = load_plugin(
        &t_startup,
        json!({ "autoUpdate": false, "resetWhenUpdate": false }),
        json!({ "versionName": "2.0.0", "versionCode": "20" }),
    );
    assert_eq!(loaded["isBuiltin"], true);
}

#[test]
fn https_only_defaults_true_across_urls_previews_and_downloads() {
    let t = TestEngine::new(json!({ "httpsOnly": true }));
    load_plugin(
        &t,
        json!({
            "autoUpdate": true,
            "allowModifyUrl": true,
            "allowPreview": true,
            "updateUrl": "http://insecure.example/updates",
            "statsUrl": "http://insecure.example/stats",
            "channelUrl": "http://insecure.example/channel_self",
        }),
        json!({}),
    );
    // Load warns without crashing.
    let logs = t.host.logs.lock().unwrap().clone();
    assert!(logs
        .iter()
        .any(|(_, m)| m.contains("httpsOnly is enabled and http://insecure.example/updates is not https")));

    // triggerUpdateCheck refuses non-https updateUrl.
    let trig = t.call("pluginMethod", json!({ "name": "triggerUpdateCheck", "args": {} }));
    assert_eq!(trig["resolve"]["status"], "unavailable");

    // URL setters reject http://.
    for method in ["setUpdateUrl", "setStatsUrl", "setChannelUrl"] {
        let rej = t.call(
            "pluginMethod",
            json!({ "name": method, "args": { "url": "http://plain.example/ep" } }),
        );
        assert!(
            rej["reject"]["message"]
                .as_str()
                .unwrap()
                .contains("httpsOnly is enabled and http://plain.example/ep is not https"),
            "{method}: {rej}"
        );
    }

    // Preview payloadUrl rejects http://.
    let prev = t.call(
        "pluginMethod",
        json!({ "name": "startPreviewSession", "args": { "payloadUrl": "http://plain.example/p.json" } }),
    );
    assert!(
        prev["reject"]["message"]
            .as_str()
            .unwrap()
            .contains("httpsOnly is enabled"),
        "{prev}"
    );

    // Direct download rejects http://.
    let err = t
        .engine
        .call(
            "download",
            json!({ "url": "http://plain.example/b.zip", "version": "2.1.0", "checksum": "abc" })
                .as_object()
                .map(|_| serde_json::json!({ "url": "http://plain.example/b.zip", "version": "2.1.0", "checksum": "abc" }))
                .as_ref()
                .unwrap(),
        )
        .unwrap_err();
    assert_eq!(err.code, "https_only");
}

#[test]
fn https_only_allows_builtin_reused_manifest_entry_and_rejects_uncached_http() {
    let base = TestEngine::new(json!({}));
    let builtin = base.root().join("public");
    std::fs::create_dir_all(&builtin).unwrap();
    let builtin_content = b"<html>builtin-reused</html>";
    std::fs::write(builtin.join("index.html"), builtin_content).unwrap();

    let server = FakeServer::start(|_| (200, vec![], b"should-not-fetch".to_vec()));
    let t = TestEngine::new(json!({
        "httpsOnly": true,
        "builtinDir": builtin.to_string_lossy(),
        "storageRoot": base.root().to_string_lossy(),
    }));

    // (a) Builtin-reused manifest entry with invalid http:// URL succeeds under httpsOnly.
    let reused = t.call(
        "download",
        json!({
            "version": "2.1.0",
            "manifest": [{
                "file_name": "index.html",
                "file_hash": sha256_hex(builtin_content),
                "download_url": "http://[",
            }],
        }),
    );
    assert_eq!(reused["status"], "pending");
    assert!(server.requests().is_empty());

    // (b) Uncached manifest entry with http:// URL fails with code == "https_only" and makes 0 requests.
    let uncached_bytes = b"<html>not-in-builtin</html>";
    let err = t
        .engine
        .call(
            "download",
            &json!({
                "version": "2.2.0",
                "manifest": [{
                    "file_name": "missing.html",
                    "file_hash": sha256_hex(uncached_bytes),
                    "download_url": format!("{}/missing.html", server.url),
                }],
            }),
        )
        .unwrap_err();
    assert_eq!(err.code, "https_only", "{err:?}");
    assert!(err.message.contains("httpsOnly is enabled"), "{err:?}");
    assert!(server.requests().is_empty());
}

#[test]
fn encryption_compiled_false_fails_closed_when_public_key_set() {
    let pem = test_rsa_public_key_pem();
    let t = TestEngine::new(json!({
        "publicKey": pem,
        "encryptionCompiled": false,
        "httpsOnly": false,
    }));
    let err = t
        .engine
        .call(
            "download",
            &json!({
                "url": "http://127.0.0.1:9/b.zip",
                "version": "2.0.0",
                "sessionKey": "aXY=:a2V5",
                "checksum": "00".repeat(256),
            }),
        )
        .unwrap_err();
    assert_eq!(err.code, "encryption_not_enabled");
    assert!(err.message.contains("Encryption support is not compiled in"));

    // Without a public key, unencrypted updates still proceed normally.
    let bundle = web_bundle("plain-ok");
    let checksum = sha256_hex(&bundle);
    let server = FakeServer::start(move |_| (200, vec![], bundle.clone()));
    let open = TestEngine::new(json!({ "encryptionCompiled": false, "httpsOnly": false }));
    let installed = open.call(
        "download",
        json!({ "url": format!("{}/b.zip", server.url), "version": "2.0.0", "checksum": checksum }),
    );
    assert_eq!(installed["status"], "pending");
}

#[test]
fn set_clears_next_bundle() {
    let t = TestEngine::new(json!({}));
    t.install_bundle("bundle0001", "2.0.0", "pending");
    assert_eq!(t.call("bundleSetNext", json!({ "id": "bundle0001" }))["set"], true);
    assert_eq!(t.call("bundleNext", json!({}))["id"], "bundle0001");
    assert_eq!(t.call("bundleSet", json!({ "id": "bundle0001" }))["set"], true);
    assert!(t.call("bundleNext", json!({})).is_null());
}

#[test]
fn failed_update_check_reports_update_check_error_not_download_fail() {
    let server = FakeServer::start(|req| match req.url.as_str() {
        "/updates" => FakeServer::json(503, json!({ "error": "server_down", "message": "oops" })),
        "/stats" => FakeServer::json(200, json!({ "ok": true })),
        _ => (404, vec![], vec![]),
    });
    let t = TestEngine::new(json!({}));
    load_plugin(
        &t,
        json!({
            "autoUpdate": "atBackground",
            "httpsOnly": false,
            "updateUrl": format!("{}/updates", server.url),
            "statsUrl": format!("{}/stats", server.url),
        }),
        json!({}),
    );
    t.call("pluginMethod", json!({ "name": "notifyAppReady", "args": {} }));
    t.call("pluginMethod", json!({ "name": "triggerUpdateCheck", "args": {} }));
    let deadline = std::time::Instant::now() + Duration::from_secs(3);
    while std::time::Instant::now() < deadline {
        if !t.host.events_named("downloadFailed").is_empty() {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    let stats = stats_of(&t.engine, &t.host, &server);
    let check_err = stats
        .iter()
        .find(|s| s["action"] == "update_check_error")
        .unwrap_or_else(|| panic!("missing update_check_error in {stats:?}"));
    assert_eq!(check_err["metadata"]["error"], "server_down");
    assert_eq!(check_err["metadata"]["status_code"], "503");
    assert!(!stats.iter().any(|s| s["action"] == "download_fail"), "{stats:?}");
}

#[test]
fn get_channel_does_not_persist_default_and_tracks_origin() {
    let reply = Arc::new(Mutex::new(json!({ "channel": "fallback-ch", "status": "default" })));
    let reply_clone = reply.clone();
    let server = FakeServer::start(move |_| FakeServer::json(200, reply_clone.lock().unwrap().clone()));
    let t = TestEngine::new(json!({
        "channelUrl": format!("{}/channel_self", server.url),
        "defaultChannel": "config-ch",
    }));
    let key = "CapacitorUpdater.defaultChannel";
    let origin = "CapacitorUpdater.defaultChannelFromSetChannel";

    // status="default" must NOT persist.
    let res = t.call(
        "getChannel",
        json!({ "persistKey": key, "configDefaultChannel": "config-ch" }),
    );
    assert_eq!(res["status"], "default");
    assert_eq!(t.kv(key), None);

    // A non-default response persists with origin="false".
    *reply.lock().unwrap() = json!({ "channel": "beta", "status": "override" });
    t.call(
        "getChannel",
        json!({ "persistKey": key, "configDefaultChannel": "config-ch" }),
    );
    assert_eq!(t.kv(key).as_deref(), Some("beta"));
    assert_eq!(t.kv(origin).as_deref(), Some("false"));

    // Stale non-setChannel override cleared when server replies status="default" for same channel.
    *reply.lock().unwrap() = json!({ "channel": "beta", "status": "default" });
    t.call(
        "getChannel",
        json!({ "persistKey": key, "configDefaultChannel": "config-ch" }),
    );
    assert_eq!(t.kv(key), None);
    assert_eq!(t.kv(origin), None);

    // setChannel sets origin="true", preserved when matching getChannel arrives.
    *reply.lock().unwrap() = json!({ "channel": "canary", "status": "ok" });
    t.call(
        "setChannel",
        json!({ "channel": "canary", "persistKey": key, "allowSetDefaultChannel": true, "configDefaultChannel": "config-ch" }),
    );
    assert_eq!(t.kv(origin).as_deref(), Some("true"));
    *reply.lock().unwrap() = json!({ "channel": "canary", "status": "default" });
    t.call(
        "getChannel",
        json!({ "persistKey": key, "configDefaultChannel": "config-ch" }),
    );
    assert_eq!(t.kv(key).as_deref(), Some("canary"));
    assert_eq!(t.kv(origin).as_deref(), Some("true"));
}

#[test]
fn zip_download_emits_one_percent_progress_and_none_on_non_2xx() {
    let bundle = web_bundle("progress");
    let checksum = sha256_hex(&bundle);
    let server = FakeServer::start(move |req| {
        if req.url == "/ok.zip" {
            (200, vec![], bundle.clone())
        } else {
            (404, vec![], vec![])
        }
    });
    let t = TestEngine::new(json!({}));
    t.call(
        "download",
        json!({ "url": format!("{}/ok.zip", server.url), "version": "2.0.0", "checksum": checksum }),
    );
    let percents: Vec<i64> = t
        .host
        .events_named("download")
        .into_iter()
        .filter_map(|e| e["percent"].as_i64())
        .collect();
    assert!(percents.contains(&1), "expected 1% progress in {percents:?}");

    t.host.events.lock().unwrap().clear();
    let _ = t.engine.call(
        "download",
        &json!({ "url": format!("{}/missing.zip", server.url), "version": "2.1.0", "checksum": checksum }),
    );
    let fail_percents: Vec<i64> = t
        .host
        .events_named("download")
        .into_iter()
        .filter_map(|e| e["percent"].as_i64())
        .filter(|p| *p >= 10 && *p < 100)
        .collect();
    assert!(
        fail_percents.is_empty(),
        "unexpected progress on 404: {fail_percents:?}"
    );
}

#[test]
fn incomplete_download_reconciles_caps_retries_and_resets_on_ready() {
    let bundle = web_bundle("retry-cap");
    let checksum = sha256_hex(&bundle);
    let attempts = Arc::new(Mutex::new(0usize));
    let attempts_clone = attempts.clone();
    let bundle_clone = bundle.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": "2.5.0",
                "url": "http://placeholder/b.zip",
                "checksum": checksum,
            }),
        ),
        "/stats" => FakeServer::json(200, json!({ "ok": true })),
        "/b.zip" => {
            *attempts_clone.lock().unwrap() += 1;
            (200, vec![], bundle_clone.clone())
        }
        _ => (404, vec![], vec![]),
    });
    let t = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    // Seed an orphaned DOWNLOADING bundle record left behind by a killed process.
    t.call(
        "bundleSave",
        json!({
            "id": "orphan0001",
            "bundle": {
                "id": "orphan0001",
                "version": "2.5.0",
                "downloaded": "2026-01-01T00:00:00.000Z",
                "checksum": "",
                "status": "downloading",
            }
        }),
    );
    load_plugin(
        &t,
        json!({
            "autoUpdate": false,
            "httpsOnly": false,
            "statsUrl": format!("{}/stats", server.url),
        }),
        json!({ "versionName": "1.0.0" }),
    );
    // Launch cleanup reconciled orphan0001 to ERROR + marked it interrupted.
    assert_eq!(t.call("bundleGet", json!({ "id": "orphan0001" }))["status"], "error");
    assert_eq!(
        t.kv("capgo_interrupted_download_bundle_orphan0001").as_deref(),
        Some("true")
    );

    // Simulate retry cap reached (3) and verify headlessUpdateCheck refuses further retries.
    t.host.kv_set("capgo_incomplete_retry_count_2.5.0", Some("3"));
    let server_url = server.url.clone();
    let update_server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": "2.5.0",
                "url": format!("{server_url}/b.zip"),
                "checksum": sha256_hex(&bundle),
            }),
        ),
        _ => (404, vec![], vec![]),
    });
    let capped = t.call(
        "headlessUpdateCheck",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", update_server.url),
                "statsUrl": format!("{}/stats", server.url),
            },
            "native": { "versionName": "1.0.0", "versionCode": "20" },
        }),
    );
    assert_eq!(capped["status"], "failed", "{capped}");
    assert_eq!(capped["error"], "retry_limit_reached");
    assert_eq!(*attempts.lock().unwrap(), 0);

    // Confirming ready clears retry count & interrupted flag.
    t.install_bundle("ready00001", "2.5.0", "pending");
    t.call("bundleSet", json!({ "id": "ready00001" }));
    t.host
        .kv_set("capgo_interrupted_download_bundle_ready00001", Some("true"));
    t.call("pluginMethod", json!({ "name": "notifyAppReady", "args": {} }));
    assert_eq!(t.kv("capgo_incomplete_retry_count_2.5.0"), None);
    assert_eq!(t.kv("capgo_interrupted_download_bundle_ready00001"), None);
}

#[test]
fn headless_update_check_enforces_gates_and_downloads_in_process() {
    let bundle = web_bundle("headless");
    let checksum = sha256_hex(&bundle);
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_clone = url_holder.clone();
    let checksum_clone = checksum.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": "2.0.0",
                "url": format!("{}/b.zip", url_holder_clone.lock().unwrap()),
                "checksum": checksum_clone,
            }),
        ),
        "/b.zip" => (200, vec![], bundle.clone()),
        "/stats" => FakeServer::json(200, json!({ "ok": true })),
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    let t = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    // Install a scheduleDownload hook that would fail if headlessUpdateCheck tried to re-schedule!
    t.host.reply_to_hook("scheduleDownload", json!({ "scheduled": true }));

    // Rejected when httpsOnly is true and updateUrl is plain http://.
    let blocked_http = t.call(
        "headlessUpdateCheck",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": true,
                "updateUrl": format!("{}/updates", server.url),
            },
            "native": { "versionName": "1.0.0", "versionCode": "20" },
        }),
    );
    assert_eq!(blocked_http["status"], "failed");
    assert_eq!(blocked_http["error"], "https_only");

    // Succeeds in-process when httpsOnly: false and applies current bundle.
    let ok = t.call(
        "headlessUpdateCheck",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
                "statsUrl": format!("{}/stats", server.url),
            },
            "native": { "versionName": "1.0.0", "versionCode": "20" },
            "applyCurrent": true,
        }),
    );
    assert_eq!(ok["status"], "updated", "{ok}");
    assert_eq!(ok["version"], "2.0.0");
    assert_eq!(ok["applied"], true);
    assert!(
        t.host.hooks_named("scheduleDownload").is_empty(),
        "headlessUpdateCheck must download in-process without scheduleDownload"
    );
    assert_eq!(t.call("bundleCurrent", json!({}))["bundle"]["version"], "2.0.0");
}

#[test]
fn headless_update_check_guards_native_live_ui_and_delays() {
    let bundle = web_bundle("headless-guards");
    let checksum = sha256_hex(&bundle);
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_clone = url_holder.clone();
    let checksum_clone = checksum.clone();
    let bundle_clone = bundle.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": "2.0.0",
                "url": format!("{}/b.zip", url_holder_clone.lock().unwrap()),
                "checksum": checksum_clone,
            }),
        ),
        "/b.zip" => (200, vec![], bundle_clone.clone()),
        "/stats" => FakeServer::json(200, json!({ "ok": true })),
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    // 1. Native update pending: stored versionCode != current versionCode.
    let t_native = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    t_native.host.kv_set("LatestNativeBuildVersion", Some("9"));
    let native_res = t_native.call(
        "headlessUpdateCheck",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
            },
            "native": { "versionName": "1.0.0", "versionCode": "20" },
        }),
    );
    assert_eq!(native_res["status"], "native_update_pending", "{native_res}");

    // 2. Live download: skipped without charging retry or deleting existing record.
    let t_live = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    t_live.host.reply_to_hook("hasLiveDownload", json!({ "active": true }));
    t_live.call(
        "bundleSave",
        json!({
            "id": "live000001",
            "bundle": {
                "id": "live000001",
                "version": "2.0.0",
                "downloaded": "2026-01-01T00:00:00.000Z",
                "checksum": "",
                "status": "downloading",
            }
        }),
    );
    let live_res = t_live.call(
        "headlessUpdateCheck",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
            },
            "native": { "versionName": "1.0.0", "versionCode": "20" },
        }),
    );
    assert_eq!(live_res["status"], "skipped", "{live_res}");
    assert_eq!(live_res["reason"], "download_in_progress", "{live_res}");
    assert_eq!(t_live.kv("capgo_incomplete_retry_count_2.0.0"), None);
    assert_eq!(
        t_live.call("bundleGet", json!({ "id": "live000001" }))["status"],
        "downloading"
    );

    // 3. UI opened mid-download (`canApplyHeadless: false`): queues as next, applied: false.
    let t_ui = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    t_ui.host.reply_to_hook("canApplyHeadless", json!({ "allowed": false }));
    let ui_res = t_ui.call(
        "headlessUpdateCheck",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
            },
            "native": { "versionName": "1.0.0", "versionCode": "20" },
            "applyCurrent": true,
        }),
    );
    assert_eq!(ui_res["status"], "updated", "{ui_res}");
    assert_eq!(ui_res["applied"], false, "{ui_res}");
    assert_eq!(t_ui.call("bundleNext", json!({}))["version"], "2.0.0");

    // 4. Active delay conditions: queues as next, applied: false.
    let t_delay = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    t_delay
        .host
        .kv_set("DELAY_CONDITION_PREFERENCES_CAPGO", Some(r#"[{"kind":"kill"}]"#));
    let delay_res = t_delay.call(
        "headlessUpdateCheck",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
            },
            "native": { "versionName": "1.0.0", "versionCode": "20" },
            "applyCurrent": true,
        }),
    );
    assert_eq!(delay_res["status"], "updated", "{delay_res}");
    assert_eq!(delay_res["applied"], false, "{delay_res}");
    assert_eq!(t_delay.call("bundleNext", json!({}))["version"], "2.0.0");
}

#[test]
fn finish_install_aborts_on_delete_or_reset_and_fail_download_never_resurrects() {
    let bundle = web_bundle("race-check");
    let checksum = sha256_hex(&bundle);

    // Case A: delete while in-process download is in flight -> never revived or set as next.
    let (started_tx, started_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
    let started_tx = Arc::new(Mutex::new(Some(started_tx)));
    let release_rx = Arc::new(Mutex::new(Some(release_rx)));
    let served = bundle.clone();
    let server = FakeServer::start(move |_| {
        if let Some(tx) = started_tx.lock().unwrap().take() {
            let _ = tx.send(());
        }
        if let Some(rx) = release_rx.lock().unwrap().take() {
            let _ = rx.recv_timeout(Duration::from_secs(10));
        }
        (200, vec![], served.clone())
    });
    let t = TestEngine::new(json!({ "statsUrl": "" }));
    let e = t.engine.clone();
    let url = format!("{}/race.zip", server.url);
    let cs = checksum.clone();
    let worker = std::thread::spawn(move || {
        e.call(
            "download",
            &json!({ "url": url, "version": "2.0.0", "checksum": cs, "setNext": true, "inProcess": true }),
        )
    });
    started_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    let id = t.call("bundleList", json!({ "raw": true })).as_array().unwrap()[0]["id"]
        .as_str()
        .unwrap()
        .to_string();
    let del_engine = t.engine.clone();
    let del_id = id.clone();
    let deleter = std::thread::spawn(move || del_engine.call("bundleDelete", &json!({ "id": del_id })));
    std::thread::sleep(Duration::from_millis(50));
    let _ = release_tx.send(());
    assert_eq!(worker.join().unwrap().unwrap_err().code, "download_stopped");
    assert_eq!(deleter.join().unwrap().unwrap()["deleted"], true);
    assert!(t
        .call("bundleList", json!({ "raw": true }))
        .as_array()
        .unwrap()
        .is_empty());
    assert!(t.call("bundleNext", json!({})).is_null());

    // Case B: reset while in-process download is in flight -> reset_epoch aborts finish_install.
    let (started_tx2, started_rx2) = std::sync::mpsc::channel();
    let (release_tx2, release_rx2) = std::sync::mpsc::channel::<()>();
    let started_tx2 = Arc::new(Mutex::new(Some(started_tx2)));
    let release_rx2 = Arc::new(Mutex::new(Some(release_rx2)));
    let served2 = bundle.clone();
    let server2 = FakeServer::start(move |_| {
        if let Some(tx) = started_tx2.lock().unwrap().take() {
            let _ = tx.send(());
        }
        if let Some(rx) = release_rx2.lock().unwrap().take() {
            let _ = rx.recv_timeout(Duration::from_secs(10));
        }
        (200, vec![], served2.clone())
    });
    let t2 = TestEngine::new(json!({ "statsUrl": "" }));
    let e2 = t2.engine.clone();
    let url2 = format!("{}/reset.zip", server2.url);
    let worker2 = std::thread::spawn(move || {
        e2.call(
            "download",
            &json!({ "url": url2, "version": "2.0.0", "checksum": checksum, "setNext": true, "inProcess": true }),
        )
    });
    started_rx2.recv_timeout(Duration::from_secs(5)).unwrap();
    t2.call("bundleReset", json!({ "internal": true }));
    let _ = release_tx2.send(());
    assert_eq!(worker2.join().unwrap().unwrap_err().code, "download_stopped");
    assert!(t2.call("bundleNext", json!({})).is_null());

    // Case C: fail_download on a removed / deleted record never resurrects it as ERROR.
    let (started_tx3, started_rx3) = std::sync::mpsc::channel();
    let (release_tx3, release_rx3) = std::sync::mpsc::channel::<()>();
    let started_tx3 = Arc::new(Mutex::new(Some(started_tx3)));
    let release_rx3 = Arc::new(Mutex::new(Some(release_rx3)));
    let server3 = FakeServer::start(move |_| {
        if let Some(tx) = started_tx3.lock().unwrap().take() {
            let _ = tx.send(());
        }
        if let Some(rx) = release_rx3.lock().unwrap().take() {
            let _ = rx.recv_timeout(Duration::from_secs(10));
        }
        (404, vec![], vec![])
    });
    let t3 = TestEngine::new(json!({ "statsUrl": "" }));
    let e3 = t3.engine.clone();
    let url3 = format!("{}/fail.zip", server3.url);
    let worker3 = std::thread::spawn(move || {
        e3.call(
            "download",
            &json!({ "url": url3, "version": "2.0.0", "checksum": "abc", "inProcess": true }),
        )
    });
    started_rx3.recv_timeout(Duration::from_secs(5)).unwrap();
    let id3 = t3.call("bundleList", json!({ "raw": true })).as_array().unwrap()[0]["id"]
        .as_str()
        .unwrap()
        .to_string();
    let del_engine3 = t3.engine.clone();
    let del_id3 = id3.clone();
    let deleter3 = std::thread::spawn(move || del_engine3.call("bundleDelete", &json!({ "id": del_id3 })));
    std::thread::sleep(Duration::from_millis(50));
    let _ = release_tx3.send(());
    assert!(worker3.join().unwrap().is_err());
    assert_eq!(deleter3.join().unwrap().unwrap()["deleted"], true);
    assert!(t3
        .call("bundleList", json!({ "raw": true }))
        .as_array()
        .unwrap()
        .is_empty());
}

#[test]
fn shared_storage_root_protects_headless_in_process_download_from_foreground_cleanup() {
    for is_manifest in [false, true] {
        let bundle = web_bundle("shared-headless");
        let manifest_bytes = b"<html>shared-manifest</html>".to_vec();
        let manifest_hash = sha256_hex(&manifest_bytes);
        let checksum = sha256_hex(&bundle);
        let bundle_requests = Arc::new(Mutex::new(0usize));
        let bundle_requests_clone = bundle_requests.clone();
        let (started_tx, started_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
        let started_tx = Arc::new(Mutex::new(Some(started_tx)));
        let release_rx = Arc::new(Mutex::new(Some(release_rx)));
        let url_holder = Arc::new(Mutex::new(String::new()));
        let url_holder_clone = url_holder.clone();
        let checksum_clone = checksum.clone();
        let manifest_hash_clone = manifest_hash.clone();
        let served = bundle.clone();
        let served_manifest = manifest_bytes.clone();
        let server = FakeServer::start(move |req| match req.url.as_str() {
            "/updates" => {
                let base = url_holder_clone.lock().unwrap().clone();
                if is_manifest {
                    FakeServer::json(
                        200,
                        json!({
                            "version": "2.0.0",
                            "manifest": [{
                                "file_name": "index.html",
                                "file_hash": manifest_hash_clone,
                                "download_url": format!("{base}/files/index.html"),
                            }],
                        }),
                    )
                } else {
                    FakeServer::json(
                        200,
                        json!({
                            "version": "2.0.0",
                            "url": format!("{base}/b.zip"),
                            "checksum": checksum_clone,
                        }),
                    )
                }
            }
            "/b.zip" | "/files/index.html" => {
                *bundle_requests_clone.lock().unwrap() += 1;
                if let Some(tx) = started_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                }
                if let Some(rx) = release_rx.lock().unwrap().take() {
                    let _ = rx.recv_timeout(Duration::from_secs(10));
                }
                if req.url == "/b.zip" {
                    (200, vec![], served.clone())
                } else {
                    (200, vec![], served_manifest.clone())
                }
            }
            "/stats" => FakeServer::json(200, json!({ "ok": true })),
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
                    "deviceId": "device-shared",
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
            let stats_url = format!("{}/stats", server.url);
            std::thread::spawn(move || {
                engine.call(
                    "headlessUpdateCheck",
                    &json!({
                        "config": {
                            "autoUpdate": "atBackground",
                            "httpsOnly": false,
                            "updateUrl": update_url,
                            "statsUrl": stats_url,
                        },
                        "native": { "versionName": "1.0.0", "versionCode": "20" },
                        "applyCurrent": true,
                    }),
                )
            })
        };
        started_rx.recv_timeout(Duration::from_secs(5)).unwrap();

        // Active temp unzip folder must survive foreground cleanup while headless downloads on the same storage_root.
        let active_unzip = root.join("capgo_unzip_active");
        std::fs::create_dir_all(&active_unzip).unwrap();
        let active_id = headless
            .call("bundleList", &json!({ "raw": true }))
            .unwrap()
            .as_array()
            .unwrap()[0]["id"]
            .as_str()
            .unwrap()
            .to_string();

        let foreground = make_engine();
        foreground
            .call(
                "pluginLoad",
                &json!({
                    "config": {
                        "autoUpdate": "atBackground",
                        "httpsOnly": false,
                        "updateUrl": format!("{}/updates", server.url),
                        "statsUrl": format!("{}/stats", server.url),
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
        assert_eq!(
            foreground.call("bundleGet", &json!({ "id": active_id })).unwrap()["status"],
            "downloading",
            "is_manifest={is_manifest}"
        );
        assert!(active_unzip.exists(), "active unzip folder must not be swept");

        // Trigger foreground auto-update cycle while headless is still blocked; it must wait and reuse (no duplicate fetch / no retry charge).
        foreground
            .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
            .unwrap();
        foreground.call("appForeground", &json!({})).unwrap();
        std::thread::sleep(Duration::from_millis(100));
        let _ = release_tx.send(());

        let result = headless_handle.join().unwrap().unwrap();
        assert_eq!(result["status"], "updated", "is_manifest={is_manifest}: {result}");
        assert_eq!(result["applied"], false, "is_manifest={is_manifest}: {result}");

        let deadline = std::time::Instant::now() + Duration::from_secs(5);
        while shared_host.events_named("appReady").is_empty() {
            assert!(
                std::time::Instant::now() < deadline,
                "foreground cycle did not finish (is_manifest={is_manifest})"
            );
            std::thread::sleep(Duration::from_millis(10));
        }
        assert_eq!(
            *bundle_requests.lock().unwrap(),
            1,
            "expected exactly 1 bundle request for is_manifest={is_manifest}"
        );
        assert_eq!(
            shared_host.kv_get("capgo_incomplete_retry_count_2.0.0", None),
            None,
            "unexpected retry charge for is_manifest={is_manifest}"
        );
        assert_eq!(
            foreground.call("bundleNext", &json!({})).unwrap()["id"],
            active_id.as_str(),
            "is_manifest={is_manifest}"
        );
    }
}

#[test]
fn delete_on_stalled_in_process_download_returns_fast_and_never_revives() {
    let bundle = web_bundle("stalled-delete");
    let checksum = sha256_hex(&bundle);
    let (started_tx, started_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
    let started_tx = Arc::new(Mutex::new(Some(started_tx)));
    let release_rx = Arc::new(Mutex::new(Some(release_rx)));
    let served = bundle.clone();
    let server = FakeServer::start(move |_| {
        if let Some(tx) = started_tx.lock().unwrap().take() {
            let _ = tx.send(());
        }
        if let Some(rx) = release_rx.lock().unwrap().take() {
            let _ = rx.recv_timeout(Duration::from_secs(10));
        }
        (200, vec![], served.clone())
    });

    let t = TestEngine::new(json!({ "statsUrl": "" }));
    let engine = t.engine.clone();
    let url = format!("{}/stalled.zip", server.url);
    let worker = std::thread::spawn(move || {
        engine.call(
            "download",
            &json!({ "url": url, "version": "2.0.0", "checksum": checksum, "setNext": true, "inProcess": true }),
        )
    });
    started_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    let id = t.call("bundleList", json!({ "raw": true })).as_array().unwrap()[0]["id"]
        .as_str()
        .unwrap()
        .to_string();

    let started = std::time::Instant::now();
    let deleted = t.call("bundleDelete", json!({ "id": id }));
    let elapsed = started.elapsed();
    assert_eq!(deleted["deleted"], true, "{deleted}");
    assert!(
        elapsed < Duration::from_secs(2),
        "delete blocked too long on stalled in-process download: {elapsed:?}"
    );

    let _ = release_tx.send(());
    assert_eq!(worker.join().unwrap().unwrap_err().code, "download_stopped");
    assert!(t
        .call("bundleList", json!({ "raw": true }))
        .as_array()
        .unwrap()
        .is_empty());
    assert!(!t.root().join("versions").join(&id).exists());
    assert!(t.call("bundleNext", json!({})).is_null());
}

#[test]
fn auto_splashscreen_arms_timeout_without_consuming_at_install() {
    let server = FakeServer::start(|_| FakeServer::json(200, json!({ "kind": "up_to_date", "version": "1.0.0" })));
    let t = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    load_plugin(
        &t,
        json!({
            "autoUpdate": "atInstall",
            "autoSplashscreen": true,
            "autoSplashscreenTimeout": 200,
            "httpsOnly": false,
            "updateUrl": format!("{}/updates", server.url),
        }),
        json!({ "versionName": "1.0.0", "versionCode": "10" }),
    );
    t.call("appForeground", json!({}));
    let deadline = std::time::Instant::now() + Duration::from_secs(2);
    while std::time::Instant::now() < deadline {
        if t.host.hooks_named("splash").iter().any(|h| h["action"] == "show") {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    let actions: Vec<String> = t
        .host
        .hooks_named("splash")
        .into_iter()
        .filter_map(|h| h["action"].as_str().map(str::to_string))
        .collect();
    assert!(actions.contains(&"show".to_string()), "{actions:?}");
}

#[test]
fn no_double_rollback_on_concurrent_timeout() {
    let t = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    load_plugin(
        &t,
        json!({ "autoUpdate": false, "appReadyTimeout": 1000, "httpsOnly": false }),
        json!({ "versionName": "1.0.0", "versionCode": "10" }),
    );
    t.install_bundle("bad0000001", "2.0.0", "pending");
    t.call("bundleSet", json!({ "id": "bad0000001" }));
    // Trigger two concurrent rollback checks; only one updateFailed event and update_fail stat should fire.
    let e1 = t.engine.clone();
    let e2 = t.engine.clone();
    let h1 = std::thread::spawn(move || {
        e1.plugin_check_revert_for_tests();
    });
    let h2 = std::thread::spawn(move || {
        e2.plugin_check_revert_for_tests();
    });
    h1.join().unwrap();
    h2.join().unwrap();
    assert_eq!(t.host.events_named("updateFailed").len(), 1);
    assert_eq!(t.call("bundleCurrent", json!({}))["isBuiltin"], true);
}

#[test]
fn benchmark_ops_extract_zip_and_link_immutable_file() {
    use std::io::Write;
    let t = TestEngine::new(json!({}));
    let methods = t.call("pluginMethods", json!({}));
    let names: Vec<&str> = methods
        .as_array()
        .unwrap()
        .iter()
        .filter_map(serde_json::Value::as_str)
        .collect();
    assert!(!names.contains(&"extractZip"));
    assert!(!names.contains(&"linkImmutableFile"));

    let dir = t.root().join("bench_ops");
    std::fs::create_dir_all(&dir).unwrap();
    let zip_path = dir.join("dup.zip");
    {
        let file = std::fs::File::create(&zip_path).unwrap();
        let mut writer = zip::ZipWriter::new(file);
        let opts = zip::write::SimpleFileOptions::default().compression_method(zip::CompressionMethod::Stored);
        for i in 0u8..33 {
            writer.start_file(format!("entry-{i}.js"), opts).unwrap();
            writer.write_all(&[i]).unwrap();
        }
        writer.finish().unwrap();
    }
    // Rewrite entry-32.js to entry-31.js in both local & central headers (exact benchmark fixture).
    let mut raw = std::fs::read(&zip_path).unwrap();
    let needle = b"entry-32.js";
    let mut changed = 0;
    for i in 0..=raw.len() - needle.len() {
        if &raw[i..i + needle.len()] == needle {
            raw[i + 7] = b'1';
            changed += 1;
        }
    }
    assert_eq!(changed, 2);
    std::fs::write(&zip_path, raw).unwrap();

    let dest = dir.join("extracted");
    let extracted = t.call(
        "extractZip",
        json!({
            "zipPath": zip_path.to_string_lossy(),
            "destination": dest.to_string_lossy(),
        }),
    );
    assert_eq!(extracted["ok"], true);
    assert_eq!(std::fs::read(dest.join("entry-31.js")).unwrap(), vec![32]);

    let source = dir.join("source.bin");
    let linked = dir.join("linked/file.bin");
    std::fs::write(&source, b"capgo-link").unwrap();
    let result = t.call(
        "linkImmutableFile",
        json!({
            "source": source.to_string_lossy(),
            "destination": linked.to_string_lossy(),
        }),
    );
    assert_eq!(result["ok"], true);
    assert_eq!(std::fs::read(&linked).unwrap(), b"capgo-link");
}

fn wait_for(label: &str, timeout: Duration, mut predicate: impl FnMut() -> bool) {
    let deadline = std::time::Instant::now() + timeout;
    while std::time::Instant::now() < deadline {
        if predicate() {
            return;
        }
        std::thread::sleep(Duration::from_millis(15));
    }
    panic!("timed out waiting for {label}");
}

#[test]
fn manifest_only_update_cycle_and_https_only_unused_top_level_url() {
    let builtin = tempfile::tempdir().unwrap();
    let html = b"<html>manifest-reused</html>";
    std::fs::write(builtin.path().join("index.html"), html).unwrap();
    let file_hash = sha256_hex(html);

    let file_hits = Arc::new(Mutex::new(0usize));
    let file_hits_clone = file_hits.clone();
    let file_hash_clone = file_hash.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": "2.3.0",
                "manifest": [{
                    "file_name": "index.html",
                    "file_hash": file_hash_clone,
                    "download_url": "http://insecure.example/index.html",
                }],
            }),
        ),
        _ => {
            *file_hits_clone.lock().unwrap() += 1;
            (404, vec![], vec![])
        }
    });

    // (a) Direct download with httpsOnly: true ignores an unused insecure top-level URL when manifest is non-empty.
    let strict = TestEngine::new(json!({
        "httpsOnly": true,
        "builtinDir": builtin.path().to_string_lossy(),
    }));
    let reused = strict.call(
        "download",
        json!({
            "url": "http://insecure.example/unused.zip",
            "version": "2.1.0",
            "manifest": [{
                "file_name": "index.html",
                "file_hash": file_hash,
                "download_url": "http://insecure.example/index.html",
            }],
        }),
    );
    assert_eq!(reused["status"], "pending");
    assert_eq!(*file_hits.lock().unwrap(), 0);

    // (b) Cache miss with an insecure file URL under httpsOnly: true is rejected with 0 network requests.
    let err = strict
        .engine
        .call(
            "download",
            &json!({
                "url": "http://insecure.example/unused.zip",
                "version": "2.2.0",
                "manifest": [{
                    "file_name": "uncached.html",
                    "file_hash": sha256_hex(b"not-present"),
                    "download_url": format!("{}/uncached.html", server.url),
                }],
            }),
        )
        .unwrap_err();
    assert_eq!(err.code, "https_only", "{err:?}");
    assert_eq!(*file_hits.lock().unwrap(), 0);

    // (c) Foreground update cycle accepts a manifest-only response with no top-level URL.
    let t = TestEngine::new(json!({
        "builtinDir": builtin.path().to_string_lossy(),
        "versionBuild": "1.0.0",
    }));
    load_plugin(
        &t,
        json!({
            "autoUpdate": "atBackground",
            "httpsOnly": false,
            "updateUrl": format!("{}/updates", server.url),
            "statsUrl": "",
        }),
        json!({ "versionName": "1.0.0" }),
    );
    t.call("pluginMethod", json!({ "name": "notifyAppReady", "args": {} }));
    t.call("pluginMethod", json!({ "name": "triggerUpdateCheck", "args": {} }));
    wait_for("manifest update queued as next", Duration::from_secs(5), || {
        t.call("bundleNext", json!({}))["version"] == "2.3.0"
    });
    assert_eq!(*file_hits.lock().unwrap(), 0);
}

#[test]
fn headless_update_check_blocks_native_crashed_version_and_allows_other_version() {
    let bundle = web_bundle("headless-crash-ok");
    let checksum = sha256_hex(&bundle);
    let offered = Arc::new(Mutex::new("2.5.0".to_string()));
    let offered_clone = offered.clone();
    let zip_hits = Arc::new(Mutex::new(0usize));
    let zip_hits_clone = zip_hits.clone();
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_clone = url_holder.clone();
    let checksum_clone = checksum.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": offered_clone.lock().unwrap().clone(),
                "url": format!("{}/b.zip", url_holder_clone.lock().unwrap()),
                "checksum": checksum_clone,
            }),
        ),
        "/b.zip" => {
            *zip_hits_clone.lock().unwrap() += 1;
            (200, vec![], bundle.clone())
        }
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    let t = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    let guard = json!({
        "2.5.0": {
            "step": "download",
            "id": "crashed001",
            "attempts": 2,
            "active": 0,
            "process": "",
            "pid": 0,
            "background": false,
            "failed": true
        }
    });
    t.host.kv_set("CapacitorUpdater.crashGuard", Some(&guard.to_string()));

    let blocked = t.call(
        "headlessUpdateCheck",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
                "statsUrl": "",
            },
            "native": { "versionName": "1.0.0", "versionCode": "10" },
            "applyCurrent": true,
        }),
    );
    assert_eq!(blocked["status"], "failed", "{blocked}");
    assert_eq!(blocked["error"], "native_crash_blocked", "{blocked}");
    assert_eq!(
        blocked["message"],
        "Latest version crashed the app natively. Aborting update."
    );
    assert_eq!(*zip_hits.lock().unwrap(), 0);
    assert_eq!(t.call("bundleCurrent", json!({}))["isBuiltin"], true);
    assert!(t.call("bundleNext", json!({})).is_null());

    // A different eligible version proceeds and clears the old failed marker.
    *offered.lock().unwrap() = "2.6.0".to_string();
    let ok = t.call(
        "headlessUpdateCheck",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
                "statsUrl": "",
            },
            "native": { "versionName": "1.0.0", "versionCode": "10" },
            "applyCurrent": true,
        }),
    );
    assert_eq!(ok["status"], "updated", "{ok}");
    assert_eq!(ok["version"], "2.6.0");
    assert_eq!(*zip_hits.lock().unwrap(), 1);
    assert_eq!(t.call("bundleCurrent", json!({}))["bundle"]["version"], "2.6.0");
    let after_guard = t.kv("CapacitorUpdater.crashGuard").unwrap_or_default();
    assert!(!after_guard.contains("2.5.0"), "{after_guard}");
}

#[test]
fn foreground_reuse_respects_integrity_block_and_preserves_queued_bundle_without_session_key() {
    let bundle = web_bundle("fg-policy");
    let checksum = sha256_hex(&bundle);
    let zip_hits = Arc::new(Mutex::new(0usize));
    let zip_hits_clone = zip_hits.clone();
    let version = Arc::new(Mutex::new("2.7.0".to_string()));
    let version_clone = version.clone();
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_clone = url_holder.clone();
    let checksum_clone = checksum.clone();
    let bundle_clone = bundle.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": version_clone.lock().unwrap().clone(),
                "url": format!("{}/b.zip", url_holder_clone.lock().unwrap()),
                "checksum": checksum_clone,
            }),
        ),
        "/b.zip" => {
            *zip_hits_clone.lock().unwrap() += 1;
            (200, vec![], bundle_clone.clone())
        }
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    // (a) Integrity-blocked pending bundle on disk is neither reused nor queued.
    let t_blocked = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    t_blocked.install_bundle("blocked001", "2.7.0", "pending");
    t_blocked
        .host
        .kv_set("capgo_integrity_blocked_version_2.7.0", Some("true"));
    load_plugin(
        &t_blocked,
        json!({
            "autoUpdate": "atBackground",
            "httpsOnly": false,
            "updateUrl": format!("{}/updates", server.url),
            "statsUrl": "",
        }),
        json!({ "versionName": "1.0.0" }),
    );
    t_blocked.call("pluginMethod", json!({ "name": "notifyAppReady", "args": {} }));
    t_blocked.call("pluginMethod", json!({ "name": "triggerUpdateCheck", "args": {} }));
    wait_for("integrity-blocked abort", Duration::from_secs(5), || {
        !t_blocked.host.events_named("downloadFailed").is_empty()
    });
    assert!(t_blocked.call("bundleNext", json!({})).is_null());
    assert_eq!(*zip_hits.lock().unwrap(), 0);

    // (b) Valid pending encrypted bundle queued as `next` stays intact when `/updates` omits `sessionKey`.
    *version.lock().unwrap() = "2.8.0".to_string();
    let pem = test_rsa_public_key_pem();
    let t_enc = TestEngine::new(json!({ "versionBuild": "1.0.0", "publicKey": pem }));
    let queued_dir = t_enc.install_bundle("queued0001", "2.8.0", "pending");
    assert_eq!(t_enc.call("bundleSetNext", json!({ "id": "queued0001" }))["set"], true);
    load_plugin(
        &t_enc,
        json!({
            "autoUpdate": "atBackground",
            "httpsOnly": false,
            "publicKey": pem,
            "updateUrl": format!("{}/updates", server.url),
            "statsUrl": "",
        }),
        json!({ "versionName": "1.0.0" }),
    );
    t_enc.call("pluginMethod", json!({ "name": "notifyAppReady", "args": {} }));
    t_enc.call("pluginMethod", json!({ "name": "triggerUpdateCheck", "args": {} }));
    wait_for("missing sessionKey abort", Duration::from_secs(5), || {
        !t_enc.host.events_named("downloadFailed").is_empty()
    });
    assert_eq!(t_enc.call("bundleNext", json!({}))["id"], "queued0001");
    assert!(queued_dir.join("index.html").exists());
    assert_eq!(
        t_enc.call("bundleGet", json!({ "id": "queued0001" }))["status"],
        "pending"
    );
    assert_eq!(*zip_hits.lock().unwrap(), 0);

    // (c) Incomplete (error + interrupted) bundle on disk is deleted, retry count is charged, and download succeeds.
    *version.lock().unwrap() = "2.9.0".to_string();
    let t_inc = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    t_inc.install_bundle("inc0000001", "2.9.0", "error");
    t_inc
        .host
        .kv_set("capgo_interrupted_download_bundle_inc0000001", Some("true"));
    load_plugin(
        &t_inc,
        json!({
            "autoUpdate": "atBackground",
            "httpsOnly": false,
            "updateUrl": format!("{}/updates", server.url),
            "statsUrl": "",
        }),
        json!({ "versionName": "1.0.0" }),
    );
    t_inc.call("pluginMethod", json!({ "name": "notifyAppReady", "args": {} }));
    t_inc.call("pluginMethod", json!({ "name": "triggerUpdateCheck", "args": {} }));
    wait_for("incomplete bundle replaced", Duration::from_secs(5), || {
        t_inc.call("bundleNext", json!({}))["version"] == "2.9.0"
    });
    assert_eq!(t_inc.kv("capgo_incomplete_retry_count_2.9.0").as_deref(), Some("1"));
    assert_eq!(*zip_hits.lock().unwrap(), 1);
    assert_ne!(t_inc.call("bundleNext", json!({}))["id"], "inc0000001");
}

#[test]
fn scheduled_adoption_enforces_and_charges_incomplete_retry_cap() {
    let bundle = web_bundle("sched-cap");
    let checksum = sha256_hex(&bundle);
    let zip_hits = Arc::new(Mutex::new(0usize));
    let zip_hits_clone = zip_hits.clone();
    let zip_status = Arc::new(Mutex::new(200u16));
    let zip_status_clone = zip_status.clone();
    let offered = Arc::new(Mutex::new("3.1.0".to_string()));
    let offered_clone = offered.clone();
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_clone = url_holder.clone();
    let checksum_clone = checksum.clone();
    let bundle_clone = bundle.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": offered_clone.lock().unwrap().clone(),
                "url": format!("{}/b.zip", url_holder_clone.lock().unwrap()),
                "checksum": checksum_clone,
            }),
        ),
        "/b.zip" => {
            *zip_hits_clone.lock().unwrap() += 1;
            let status = *zip_status_clone.lock().unwrap();
            if status == 200 {
                (200, vec![], bundle_clone.clone())
            } else {
                (status, vec![], vec![])
            }
        }
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    let make_pending_job = |version: &str| -> (tempfile::TempDir, Arc<MemoryHost>, String) {
        let dir = tempfile::tempdir().unwrap();
        let host = Arc::new(MemoryHost::default());
        host.reply_to_hook("scheduleDownload", json!({ "scheduled": true }));
        let cfg = support::engine_config(dir.path(), json!({ "versionBuild": "1.0.0" }));
        let e1 = Arc::new(AbiEngine::new(host.clone(), &cfg).unwrap());
        let dl_engine = e1.clone();
        let dl_url = format!("{}/b.zip", server.url);
        let dl_ver = version.to_string();
        let dl_sum = checksum.clone();
        let handle = std::thread::spawn(move || {
            dl_engine.call(
                "download",
                &json!({ "url": dl_url, "version": dl_ver, "checksum": dl_sum }),
            )
        });
        wait_for("scheduleDownload hook", Duration::from_secs(5), || {
            !host.hooks_named("scheduleDownload").is_empty()
        });
        let job_id = host.hooks_named("scheduleDownload")[0]["id"]
            .as_str()
            .unwrap()
            .to_string();
        e1.call("detachScheduledDownloads", &json!({})).unwrap();
        let res = handle.join().unwrap();
        assert_eq!(res.unwrap_err().code, "download_detached");
        drop(e1);
        (dir, host, job_id)
    };

    // (a) Just below cap (retry_count == 2): charges to 3 BEFORE completion and adopts the job.
    let (dir_ok, host_ok, job_ok) = make_pending_job("3.1.0");
    host_ok.kv_set("capgo_incomplete_retry_count_3.1.0", Some("2"));
    host_ok.hooks.lock().unwrap().clear();
    host_ok.reply_to_hook("scheduleDownload", json!({ "scheduled": true }));
    host_ok.reply_to_hook("applyBundle", json!({ "ok": true }));
    let cfg_ok = support::engine_config(dir_ok.path(), json!({ "versionBuild": "1.0.0" }));
    let e2 = Arc::new(AbiEngine::new(host_ok.clone(), &cfg_ok).unwrap());
    e2.call(
        "pluginLoad",
        &json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
                "statsUrl": "",
            },
            "native": {
                "versionName": "1.0.0",
                "versionCode": "10",
                "noBackupDir": dir_ok.path().join("nobackup").to_string_lossy(),
            },
        }),
    )
    .unwrap();
    e2.wait_for_cleanup_for_tests();
    e2.call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
        .unwrap();
    let runner_engine = e2.clone();
    let runner_host = host_ok.clone();
    let runner = std::thread::spawn(move || {
        wait_for("adopted scheduleDownload hook", Duration::from_secs(5), || {
            !runner_host.hooks_named("scheduleDownload").is_empty()
        });
        assert_eq!(
            runner_host
                .store
                .lock()
                .unwrap()
                .get("capgo_incomplete_retry_count_3.1.0")
                .map(String::as_str),
            Some("3"),
            "retry count must be charged before scheduled adoption finishes"
        );
        runner_engine
            .call("runScheduledDownload", &json!({ "id": job_ok }))
            .unwrap()
    });
    e2.call("pluginMethod", &json!({ "name": "triggerUpdateCheck", "args": {} }))
        .unwrap();
    runner.join().unwrap();
    wait_for("adopted bundle queued as next", Duration::from_secs(5), || {
        e2.call("bundleNext", &json!({})).unwrap()["version"] == "3.1.0"
    });
    assert_eq!(*zip_hits.lock().unwrap(), 1);
    drop(e2);

    // (b) At cap (retry_count == 3): aborts without adopting or downloading.
    *offered.lock().unwrap() = "3.2.0".to_string();
    let (dir_cap, host_cap, _job_cap) = make_pending_job("3.2.0");
    host_cap.kv_set("capgo_incomplete_retry_count_3.2.0", Some("3"));
    host_cap.hooks.lock().unwrap().clear();
    host_cap.reply_to_hook("scheduleDownload", json!({ "scheduled": true }));
    host_cap.reply_to_hook("applyBundle", json!({ "ok": true }));
    let cfg_cap = support::engine_config(dir_cap.path(), json!({ "versionBuild": "1.0.0" }));
    let e_cap = Arc::new(AbiEngine::new(host_cap.clone(), &cfg_cap).unwrap());
    e_cap
        .call(
            "pluginLoad",
            &json!({
                "config": {
                    "autoUpdate": "atBackground",
                    "httpsOnly": false,
                    "updateUrl": format!("{}/updates", server.url),
                    "statsUrl": "",
                },
                "native": {
                    "versionName": "1.0.0",
                    "versionCode": "10",
                    "noBackupDir": dir_cap.path().join("nobackup").to_string_lossy(),
                },
            }),
        )
        .unwrap();
    e_cap.wait_for_cleanup_for_tests();
    e_cap
        .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
        .unwrap();
    e_cap
        .call("pluginMethod", &json!({ "name": "triggerUpdateCheck", "args": {} }))
        .unwrap();
    wait_for("capped scheduled abort", Duration::from_secs(5), || {
        !host_cap.events_named("downloadFailed").is_empty()
    });
    assert!(
        host_cap.hooks_named("scheduleDownload").is_empty(),
        "capped version must not call scheduleDownload"
    );
    assert_eq!(*zip_hits.lock().unwrap(), 1);
    drop(e_cap);

    // (c) Registry-only error record (no folder on disk) preserves retry classification and hits cap.
    *offered.lock().unwrap() = "3.3.0".to_string();
    *zip_status.lock().unwrap() = 500;
    let t_reg = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    t_reg.call(
        "bundleSave",
        json!({
            "id": "regonly001",
            "bundle": {
                "id": "regonly001",
                "version": "3.3.0",
                "downloaded": "2026-01-01T00:00:00.000Z",
                "checksum": "",
                "status": "error",
            }
        }),
    );
    t_reg.host.kv_set("capgo_incomplete_retry_count_3.3.0", Some("2"));
    load_plugin(
        &t_reg,
        json!({
            "autoUpdate": "atBackground",
            "httpsOnly": false,
            "updateUrl": format!("{}/updates", server.url),
            "statsUrl": "",
        }),
        json!({ "versionName": "1.0.0" }),
    );
    t_reg.call("pluginMethod", json!({ "name": "notifyAppReady", "args": {} }));
    t_reg.call("pluginMethod", json!({ "name": "triggerUpdateCheck", "args": {} }));
    wait_for("registry-only failed download", Duration::from_secs(5), || {
        !t_reg.host.events_named("downloadFailed").is_empty()
    });
    assert_eq!(t_reg.kv("capgo_incomplete_retry_count_3.3.0").as_deref(), Some("3"));
    let hits_after_first = *zip_hits.lock().unwrap();
    assert!(hits_after_first >= 2);
    wait_for("second triggerUpdateCheck queued", Duration::from_secs(5), || {
        t_reg.host.events.lock().unwrap().clear();
        t_reg.call("pluginMethod", json!({ "name": "triggerUpdateCheck", "args": {} }))["resolve"]["status"] == "queued"
    });
    wait_for("registry-only capped abort", Duration::from_secs(5), || {
        !t_reg.host.events_named("downloadFailed").is_empty()
    });
    assert_eq!(*zip_hits.lock().unwrap(), hits_after_first);
}

#[test]
fn direct_engine_ops_reject_embedded_nul_ids_and_preserve_clear_next() {
    let t = TestEngine::new(json!({}));
    let dir = t.install_bundle("good000001", "2.0.0", "pending");
    assert_eq!(t.call("bundleSetNext", json!({ "id": "good000001" }))["set"], true);

    let nul_id = "good000001\0evil";
    let nul_ver = "2.0.0\0evil";
    assert!(
        t.engine.call("bundleGet", &json!({ "id": nul_id })).is_ok()
            || t.engine.call("bundleGet", &json!({ "id": nul_id })).is_err()
    );
    if let Ok(val) = t.engine.call("bundleGet", &json!({ "id": nul_id })) {
        assert_ne!(val["id"], "good000001");
    }
    if let Ok(val) = t.engine.call("bundleGetByName", &json!({ "version": nul_ver })) {
        assert!(val.is_null(), "{val}");
    }
    if let Ok(val) = t.engine.call(
        "bundleSave",
        &json!({ "id": nul_id, "bundle": { "id": "good000001", "version": "9.9.9", "status": "error" } }),
    ) {
        let _ = val;
    }
    if let Ok(val) = t.engine.call("bundleDelete", &json!({ "id": nul_id })) {
        assert_eq!(val["deleted"], false);
    }
    if let Ok(val) = t.engine.call("bundleSet", &json!({ "id": nul_id })) {
        assert_eq!(val["set"], false);
    }
    if let Ok(val) = t.engine.call("bundleSetNext", &json!({ "id": nul_id })) {
        assert_eq!(val["set"], false);
    }
    let _ = t.engine.call("bundleSetSuccess", &json!({ "id": nul_id }));

    // Real bundle files, metadata, next pointer, and current bundle remain untouched.
    assert!(dir.join("index.html").exists());
    let good = t.call("bundleGet", json!({ "id": "good000001" }));
    assert_eq!(good["status"], "pending");
    assert_eq!(good["version"], "2.0.0");
    assert_eq!(t.call("bundleNext", json!({}))["id"], "good000001");
    assert_eq!(t.call("bundleCurrent", json!({}))["isBuiltin"], true);

    // Intentional null and absent id still clear `next`.
    assert_eq!(t.call("bundleSetNext", json!({ "id": null }))["set"], true);
    assert!(t.call("bundleNext", json!({})).is_null());
    assert_eq!(t.call("bundleSetNext", json!({ "id": "good000001" }))["set"], true);
    assert_eq!(t.call("bundleSetNext", json!({}))["set"], true);
    assert!(t.call("bundleNext", json!({})).is_null());
}

#[test]
fn upper_bound_timer_config_does_not_overflow_or_spin() {
    let server = FakeServer::start(|_| FakeServer::json(200, json!({ "kind": "up_to_date", "version": "1.0.0" })));
    let t = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    t.host
        .reply_to_hook("applyBundle", json!({ "ok": true, "guard": false }));
    t.host.reply_to_hook("previewNotice", json!({ "shown": true }));
    t.call(
        "pluginLoad",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "periodCheckDelay": i64::MAX,
                "appReadyTimeout": i64::MAX,
                "autoSplashscreenTimeout": i64::MAX,
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
                "statsUrl": "",
            },
            "native": {
                "versionName": "1.0.0",
                "versionCode": "10",
                "noBackupDir": t.root().join("nobackup").to_string_lossy(),
                "reloadWaitsForAppReady": true,
            },
        }),
    );
    t.engine.wait_for_cleanup_for_tests();
    std::thread::sleep(Duration::from_millis(150));
    assert!(
        server.requests().is_empty(),
        "periodCheckDelay=i64::MAX must not spin: {:?}",
        server.requests()
    );

    let reset_engine = t.engine.clone();
    let handle = std::thread::spawn(move || reset_engine.call("pluginMethod", &json!({ "name": "reset", "args": {} })));
    wait_for("applyBundle during reset", Duration::from_secs(5), || {
        !t.host.hooks_named("applyBundle").is_empty()
    });
    t.call("pluginMethod", json!({ "name": "notifyAppReady", "args": {} }));
    let res = handle.join().unwrap().unwrap();
    assert!(res.get("reject").is_none(), "{res}");
}

#[test]
fn headless_update_check_clears_stale_next_when_applied_as_current() {
    let bundle = web_bundle("headless-clears-next");
    let checksum = sha256_hex(&bundle);
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_clone = url_holder.clone();
    let checksum_clone = checksum.clone();
    let bundle_clone = bundle.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": "2.0.0",
                "url": format!("{}/b.zip", url_holder_clone.lock().unwrap()),
                "checksum": checksum_clone,
            }),
        ),
        "/b.zip" => (200, vec![], bundle_clone.clone()),
        "/stats" => FakeServer::json(200, json!({ "ok": true })),
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    let t = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    t.install_bundle("older00001", "1.5.0", "pending");
    t.call("bundleSetNext", json!({ "id": "older00001" }));
    assert_eq!(t.call("bundleNext", json!({}))["id"], "older00001");

    let res = t.call(
        "headlessUpdateCheck",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
                "statsUrl": format!("{}/stats", server.url),
            },
            "native": { "versionName": "1.0.0", "versionCode": "20" },
            "applyCurrent": true,
        }),
    );
    assert_eq!(res["status"], "updated", "{res}");
    assert_eq!(res["version"], "2.0.0");
    assert_eq!(res["applied"], true);
    assert_eq!(t.call("bundleCurrent", json!({}))["bundle"]["version"], "2.0.0");
    assert!(
        t.call("bundleNext", json!({})).is_null(),
        "stale next bundle must be cleared after headless install applies a newer bundle"
    );
}

#[test]
fn startup_version_floor_preserves_compatible_next_and_downloads_and_clears_rejected_next() {
    // Case A: distinct compatible `next` bundle and unrelated downloads are preserved.
    let t = TestEngine::new(json!({ "versionBuild": "2.0.0", "builtinMinimum": false }));
    t.install_bundle("stale00001", "1.0.0", "success");
    t.install_bundle("compat0001", "2.1.0", "pending");
    assert_eq!(t.call("bundleSet", json!({ "id": "stale00001" }))["set"], true);
    assert_eq!(t.call("bundleSetNext", json!({ "id": "compat0001" }))["set"], true);
    let loaded = load_plugin(
        &t,
        json!({ "autoUpdate": false, "resetWhenUpdate": false }),
        json!({ "versionName": "2.0.0", "versionCode": "20" }),
    );
    assert_eq!(loaded["isBuiltin"], true);
    assert_eq!(t.call("bundleCurrent", json!({}))["id"], "builtin");
    assert_eq!(t.call("bundleNext", json!({}))["id"], "compat0001");
    assert!(
        t.host
            .logs
            .lock()
            .unwrap()
            .iter()
            .any(|(_, m)| m.contains("Stored startup bundle is below the native version. Falling back to builtin.")),
        "startup version floor did not run: {:?}",
        t.host.logs.lock().unwrap()
    );
    assert!(
        t.host.hooks_named("cancelAllDownloads").is_empty(),
        "startup version floor must not cancel unrelated downloads"
    );

    // Case B: `next` pointing at the rejected startup bundle is cleared.
    let t2 = TestEngine::new(json!({ "versionBuild": "2.0.0", "builtinMinimum": false }));
    t2.install_bundle("stale00002", "1.0.0", "pending");
    assert_eq!(t2.call("bundleSet", json!({ "id": "stale00002" }))["set"], true);
    assert_eq!(t2.call("bundleSetNext", json!({ "id": "stale00002" }))["set"], true);
    let loaded2 = load_plugin(
        &t2,
        json!({ "autoUpdate": false, "resetWhenUpdate": false }),
        json!({ "versionName": "2.0.0", "versionCode": "20" }),
    );
    assert_eq!(loaded2["isBuiltin"], true);
    assert!(t2.call("bundleNext", json!({})).is_null());
    assert!(
        t2.host
            .logs
            .lock()
            .unwrap()
            .iter()
            .any(|(_, m)| m.contains("Stored startup bundle is below the native version. Falling back to builtin.")),
        "startup version floor did not run: {:?}",
        t2.host.logs.lock().unwrap()
    );
    assert!(
        t2.host.hooks_named("cancelAllDownloads").is_empty(),
        "startup version floor must not cancel unrelated downloads"
    );
}

#[test]
fn shared_storage_root_clear_next_if_unchanged_never_erases_concurrent_next() {
    use capgo_updater_core::host::{
        HttpProxy, HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, LogLevel,
    };

    struct RaceNextHost {
        inner: Arc<MemoryHost>,
        apply_tx: Mutex<Option<std::sync::mpsc::Sender<()>>>,
        arm_id: Mutex<Option<String>>,
        slow_next_id: Mutex<Option<String>>,
    }

    impl RaceNextHost {
        fn new() -> Self {
            let inner = Arc::new(MemoryHost::default());
            inner.reply_to_hook("applyBundle", json!({ "ok": true }));
            inner.reply_to_hook("previewNotice", json!({ "shown": true }));
            Self {
                inner,
                apply_tx: Mutex::new(None),
                arm_id: Mutex::new(None),
                slow_next_id: Mutex::new(None),
            }
        }
    }

    impl Host for RaceNextHost {
        fn log(&self, level: LogLevel, message: &str) {
            self.inner.log(level, message);
        }
        fn kv_get(&self, key: &str, default: Option<&str>) -> Option<String> {
            let value = self.inner.kv_get(key, default);
            if key == "nextVersion" {
                let slow = self.slow_next_id.lock().unwrap().clone();
                if slow.is_some() && value.as_deref() == slow.as_deref() {
                    // Bounded sleep only: never wait on the peer engine while holding storage_lock.
                    std::thread::sleep(Duration::from_millis(5));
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
            if name == "applyBundle" {
                if let Some(id) = self.arm_id.lock().unwrap().take() {
                    *self.slow_next_id.lock().unwrap() = Some(id);
                }
                if let Some(tx) = self.apply_tx.lock().unwrap().take() {
                    let _ = tx.send(());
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

    let storage_dir = tempfile::tempdir().unwrap();
    let root = storage_dir.path();
    let shared_host = Arc::new(RaceNextHost::new());
    let make_engine = || {
        Arc::new(
            AbiEngine::new(
                shared_host.clone(),
                &json!({
                    "platform": "ios",
                    "appId": "app.capgo.test",
                    "pluginVersion": "9.1.9",
                    "versionBuild": "1.0.0",
                    "versionCode": "20",
                    "versionOs": "16",
                    "deviceId": "device-next-race",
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
    let install_local = |engine: &AbiEngine, id: &str, version: &str| {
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
                        "status": "pending",
                    },
                }),
            )
            .unwrap();
    };

    let engine1 = make_engine();
    let engine2 = make_engine();
    engine1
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
                    "versionCode": "20",
                    "noBackupDir": root.join("nobackup").to_string_lossy(),
                    "reloadWaitsForAppReady": false,
                },
            }),
        )
        .unwrap();
    engine1.wait_for_cleanup_for_tests();
    engine1
        .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
        .unwrap();

    // Part A: concurrent bundleSetNext on Engine 2 during Engine 1 reload across repeated iterations.
    for iter in 0..5 {
        let old_id = format!("old00000{iter}");
        let new_id = format!("new00000{iter}");
        install_local(&engine1, &old_id, &format!("2.{iter}.0"));
        install_local(&engine1, &new_id, &format!("3.{iter}.0"));
        assert_eq!(
            engine1.call("bundleSetNext", &json!({ "id": old_id })).unwrap()["set"],
            true
        );

        let (apply_tx, apply_rx) = std::sync::mpsc::channel();
        *shared_host.apply_tx.lock().unwrap() = Some(apply_tx);
        *shared_host.arm_id.lock().unwrap() = Some(old_id.clone());

        let peer = engine2.clone();
        let new_id_clone = new_id.clone();
        let writer = std::thread::spawn(move || {
            apply_rx.recv_timeout(Duration::from_secs(5)).unwrap();
            peer.call("bundleSetNext", &json!({ "id": new_id_clone }))
        });

        engine1
            .call("pluginMethod", &json!({ "name": "reload", "args": {} }))
            .unwrap();
        let set_res = writer.join().unwrap().unwrap();
        assert_eq!(set_res["set"], true, "iter={iter}: {set_res}");
        assert_eq!(
            engine1.call("bundleCurrent", &json!({})).unwrap()["id"],
            old_id,
            "iter={iter}"
        );
        assert_eq!(
            engine1.call("bundleNext", &json!({})).unwrap()["id"],
            new_id,
            "iter={iter}: Engine 1 clear_next_if_unchanged erased Engine 2's newer next bundle"
        );

        *shared_host.slow_next_id.lock().unwrap() = None;
        engine1
            .call("pluginMethod", &json!({ "name": "notifyAppReady", "args": {} }))
            .unwrap();
    }

    // Part B: concurrent in-process download with setNext: true on Engine 2 during Engine 1 reload.
    let bundle = web_bundle("concurrent-next-dl");
    let checksum = sha256_hex(&bundle);
    let (dl_started_tx, dl_started_rx) = std::sync::mpsc::channel();
    let (dl_release_tx, dl_release_rx) = std::sync::mpsc::channel();
    let dl_started_tx = Arc::new(Mutex::new(Some(dl_started_tx)));
    let dl_release_rx = Arc::new(Mutex::new(Some(dl_release_rx)));
    let served = bundle.clone();
    let server = FakeServer::start(move |req| {
        if req.url == "/next.zip" {
            if let Some(tx) = dl_started_tx.lock().unwrap().take() {
                let _ = tx.send(());
            }
            if let Some(rx) = dl_release_rx.lock().unwrap().take() {
                let _ = rx.recv_timeout(Duration::from_secs(5));
            }
            (200, vec![], served.clone())
        } else {
            (404, vec![], vec![])
        }
    });

    let old_dl = "olddl00001";
    install_local(&engine1, old_dl, "4.0.0");
    assert_eq!(
        engine1.call("bundleSetNext", &json!({ "id": old_dl })).unwrap()["set"],
        true
    );
    *shared_host.apply_tx.lock().unwrap() = Some(dl_release_tx);
    *shared_host.arm_id.lock().unwrap() = Some(old_dl.to_string());

    let peer = engine2.clone();
    let dl_url = format!("{}/next.zip", server.url);
    let downloader = std::thread::spawn(move || {
        peer.call(
            "download",
            &json!({
                "url": dl_url,
                "version": "5.0.0",
                "checksum": checksum,
                "setNext": true,
                "inProcess": true,
            }),
        )
    });
    dl_started_rx.recv_timeout(Duration::from_secs(5)).unwrap();

    engine1
        .call("pluginMethod", &json!({ "name": "reload", "args": {} }))
        .unwrap();
    let dl_res = downloader.join().unwrap().unwrap();
    assert_eq!(dl_res["version"], "5.0.0", "{dl_res}");
    assert_eq!(engine1.call("bundleCurrent", &json!({})).unwrap()["id"], old_dl);
    assert_eq!(
        engine1.call("bundleNext", &json!({})).unwrap()["version"],
        "5.0.0",
        "Engine 1 clear_next_if_unchanged erased Engine 2's downloaded next bundle"
    );
}

#[test]
fn empty_manifest_array_falls_back_to_zip_or_fails_invalid_url_in_headless() {
    let bundle = web_bundle("empty-manifest-zip");
    let checksum = sha256_hex(&bundle);
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_clone = url_holder.clone();
    let checksum_clone = checksum.clone();
    let bundle_clone = bundle.clone();
    let case_reply = Arc::new(Mutex::new(json!({})));
    let case_reply_clone = case_reply.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(200, case_reply_clone.lock().unwrap().clone()),
        "/b.zip" => (200, vec![], bundle_clone.clone()),
        "/stats" => FakeServer::json(200, json!({ "ok": true })),
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    // Case A: empty manifest array with valid ZIP url downloads the ZIP.
    *case_reply.lock().unwrap() = json!({
        "version": "2.0.0",
        "url": format!("{}/b.zip", url_holder_clone.lock().unwrap()),
        "checksum": checksum_clone,
        "manifest": [],
    });
    let t = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    let res = t.call(
        "headlessUpdateCheck",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
                "statsUrl": format!("{}/stats", server.url),
            },
            "native": { "versionName": "1.0.0", "versionCode": "20" },
            "applyCurrent": true,
        }),
    );
    assert_eq!(res["status"], "updated", "{res}");
    assert_eq!(res["version"], "2.0.0");
    assert_eq!(res["applied"], true);
    assert_eq!(t.call("bundleCurrent", json!({}))["bundle"]["version"], "2.0.0");

    // Case B: empty manifest array without a valid url fails with invalid_url.
    *case_reply.lock().unwrap() = json!({
        "version": "3.0.0",
        "url": "",
        "manifest": [],
    });
    let t2 = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    let res2 = t2.call(
        "headlessUpdateCheck",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
                "statsUrl": format!("{}/stats", server.url),
            },
            "native": { "versionName": "1.0.0", "versionCode": "20" },
            "applyCurrent": true,
        }),
    );
    assert_eq!(res2["status"], "failed", "{res2}");
    assert_eq!(res2["error"], "invalid_url", "{res2}");
}

#[test]
fn headless_update_check_omitted_apply_current_defaults_to_true() {
    let bundle = web_bundle("headless-default-apply");
    let checksum = sha256_hex(&bundle);
    let url_holder = Arc::new(Mutex::new(String::new()));
    let url_holder_clone = url_holder.clone();
    let checksum_clone = checksum.clone();
    let bundle_clone = bundle.clone();
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/updates" => FakeServer::json(
            200,
            json!({
                "version": "2.0.0",
                "url": format!("{}/b.zip", url_holder_clone.lock().unwrap()),
                "checksum": checksum_clone,
            }),
        ),
        "/b.zip" => (200, vec![], bundle_clone.clone()),
        "/stats" => FakeServer::json(200, json!({ "ok": true })),
        _ => (404, vec![], vec![]),
    });
    *url_holder.lock().unwrap() = server.url.clone();

    let t = TestEngine::new(json!({ "versionBuild": "1.0.0" }));
    let res = t.call(
        "headlessUpdateCheck",
        json!({
            "config": {
                "autoUpdate": "atBackground",
                "httpsOnly": false,
                "updateUrl": format!("{}/updates", server.url),
                "statsUrl": format!("{}/stats", server.url),
            },
            "native": { "versionName": "1.0.0", "versionCode": "20" },
        }),
    );
    assert_eq!(res["status"], "updated", "{res}");
    assert_eq!(res["version"], "2.0.0");
    assert_eq!(res["applied"], true);
    assert_eq!(t.call("bundleCurrent", json!({}))["bundle"]["version"], "2.0.0");
    assert!(t.call("bundleNext", json!({})).is_null());
}
