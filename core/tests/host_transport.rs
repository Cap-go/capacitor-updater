//! Tests for the hybrid host HTTP transport (`http_request` callback: URLSession /
//! Android `HttpEngine`):
//! - When `http3` is `true` (default), single-stream ZIP transfers and API calls use
//!   the host transport (when provided), while multi-file manifest transfers keep the
//!   built-in parallel HTTP/1.1 client so lossy links do not collapse onto one QUIC pipe.
//! - When `http3` is `false`, all requests use the built-in HTTP/1.1 client.
//! - `httpsOnly` is enforced on initial URLs and redirect hops even when
//!   `allowHttpsToHttpRedirect` is `true` and a host transport is installed.

mod support;

use std::io::Write;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use capgo_updater_core::crypto::checksum::sha256_hex;
use capgo_updater_core::host::{HttpTransportEvent, HttpTransportOutcome, HttpTransportRequest, MemoryHost};
use capgo_updater_core::net::{Http, NetErrorKind};
use serde_json::json;
use support::{FakeServer, TestEngine};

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
        ("js/app.js", &vec![b'x'; 64 * 1024]),
    ])
}

#[derive(Clone, Debug)]
struct SeenRequest {
    url: String,
    body_path_present: bool,
}

fn install_recording_transport(
    host: &MemoryHost,
    handler: impl Fn(&HttpTransportRequest<'_>, &mut dyn FnMut(HttpTransportEvent<'_>) -> bool) -> HttpTransportOutcome
        + Send
        + Sync
        + 'static,
) -> Arc<Mutex<Vec<SeenRequest>>> {
    let seen = Arc::new(Mutex::new(Vec::new()));
    let seen_clone = seen.clone();
    *host.http_transport.lock().unwrap() = Some(Arc::new(move |request, sink| {
        seen_clone.lock().unwrap().push(SeenRequest {
            url: request.url.to_string(),
            body_path_present: request.body_path.is_some(),
        });
        handler(request, sink)
    }));
    seen
}

fn respond(
    request: &HttpTransportRequest<'_>,
    sink: &mut dyn FnMut(HttpTransportEvent<'_>) -> bool,
    status: u16,
    headers: &[(&str, &str)],
    body: &[u8],
    protocol: &str,
) -> HttpTransportOutcome {
    let header_vec = headers.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect();
    if !sink(HttpTransportEvent::Head {
        status,
        headers: header_vec,
    }) {
        return HttpTransportOutcome::Failed {
            kind: "cancelled".into(),
            message: "cancelled".into(),
        };
    }
    if let Some(path) = request.body_path {
        std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(path)
            .unwrap()
            .write_all(body)
            .unwrap();
        if !sink(HttpTransportEvent::Written(body.len() as u64)) {
            return HttpTransportOutcome::Failed {
                kind: "cancelled".into(),
                message: "cancelled".into(),
            };
        }
    } else if !body.is_empty() && !sink(HttpTransportEvent::Data(body)) {
        return HttpTransportOutcome::Failed {
            kind: "cancelled".into(),
            message: "cancelled".into(),
        };
    }
    HttpTransportOutcome::Completed {
        protocol: Some(protocol.into()),
    }
}

#[test]
fn hybrid_routing_uses_host_for_zip_and_api_but_builtin_for_manifest() {
    let bundle = web_bundle("hybrid");
    let bundle_checksum = sha256_hex(&bundle);
    let manifest_file = b"<html>manifest-file</html>".to_vec();
    let manifest_hash = sha256_hex(&manifest_file);
    let manifest_hits = Arc::new(AtomicUsize::new(0));
    let manifest_hits_clone = manifest_hits.clone();
    let server = FakeServer::start(move |req| {
        if req.url == "/files/index.html" {
            manifest_hits_clone.fetch_add(1, Ordering::SeqCst);
            (200, vec![], manifest_file.clone())
        } else {
            (404, vec![], vec![])
        }
    });

    let t = TestEngine::new(json!({ "http3": true }));
    let bundle_for_host = bundle.clone();
    let seen = install_recording_transport(&t.host, move |req, sink| {
        if req.url.ends_with("/latest") {
            let body = json!({ "version": "1.0.0" }).to_string();
            respond(
                req,
                sink,
                200,
                &[("Content-Type", "application/json")],
                body.as_bytes(),
                "h3",
            )
        } else if req.url.ends_with("/bundle.zip") {
            respond(
                req,
                sink,
                200,
                &[("Content-Length", &bundle_for_host.len().to_string())],
                &bundle_for_host,
                "h3",
            )
        } else {
            HttpTransportOutcome::Unavailable
        }
    });

    // API call uses host transport.
    let latest = t.call("getLatest", json!({ "updateUrl": "https://updates.invalid/latest" }));
    assert_eq!(latest["version"], "1.0.0");

    // ZIP download uses host transport writing directly to body_path.
    let installed = t.call(
        "download",
        json!({
            "url": "https://updates.invalid/bundle.zip",
            "version": "2.0.0",
            "checksum": bundle_checksum,
        }),
    );
    assert_eq!(installed["status"], "pending");

    // Multi-file manifest stays on built-in parallel HTTP/1.1 (never hits host transport).
    let before_manifest = seen.lock().unwrap().len();
    let manifest_installed = t.call(
        "download",
        json!({
            "version": "2.1.0",
            "manifest": [{
                "file_name": "index.html",
                "file_hash": manifest_hash,
                "download_url": format!("{}/files/index.html", server.url),
            }],
        }),
    );
    assert_eq!(manifest_installed["status"], "pending");
    assert_eq!(manifest_hits.load(Ordering::SeqCst), 1);

    let recorded = seen.lock().unwrap().clone();
    assert_eq!(recorded.len(), before_manifest);
    assert!(recorded
        .iter()
        .any(|r| r.url == "https://updates.invalid/latest" && !r.body_path_present));
    assert!(recorded
        .iter()
        .any(|r| r.url == "https://updates.invalid/bundle.zip" && r.body_path_present));
}

#[test]
fn http3_false_disables_host_transport_for_api_and_zip() {
    let bundle = web_bundle("h1");
    let checksum = sha256_hex(&bundle);
    let server = FakeServer::start(move |req| match req.url.as_str() {
        "/latest" => FakeServer::json(200, json!({ "version": "1.0.0" })),
        "/bundle.zip" => (200, vec![], bundle.clone()),
        _ => (404, vec![], vec![]),
    });
    let t = TestEngine::new(json!({ "http3": false }));
    let seen = install_recording_transport(&t.host, |_req, _sink| {
        panic!("host transport must not be called when http3 is false");
    });
    assert_eq!(
        t.call("getLatest", json!({ "updateUrl": format!("{}/latest", server.url) }))["version"],
        "1.0.0"
    );
    let installed = t.call(
        "download",
        json!({
            "url": format!("{}/bundle.zip", server.url),
            "version": "2.0.0",
            "checksum": checksum,
        }),
    );
    assert_eq!(installed["status"], "pending");
    assert!(seen.lock().unwrap().is_empty());
}

#[test]
fn host_transport_unavailable_falls_back_to_builtin_client() {
    let server = FakeServer::start(|_| FakeServer::json(200, json!({ "version": "3.0.0" })));
    let t = TestEngine::new(json!({ "http3": true }));
    let seen = install_recording_transport(&t.host, |_req, _sink| HttpTransportOutcome::Unavailable);
    let latest = t.call("getLatest", json!({ "updateUrl": format!("{}/latest", server.url) }));
    assert_eq!(latest["version"], "3.0.0");
    assert_eq!(seen.lock().unwrap().len(), 1);
}

#[test]
fn https_only_blocks_host_redirect_downgrade_even_when_allow_redirect_is_true() {
    let host = Arc::new(MemoryHost::default());
    let seen = install_recording_transport(&host, |req, sink| {
        respond(
            req,
            sink,
            302,
            &[("Location", "http://insecure.example/bundle.zip")],
            b"",
            "h3",
        )
    });
    let http = Http::new(host, "CapacitorUpdater/test".into(), Duration::from_secs(5));
    http.set_https_only(true);
    http.set_allow_https_to_http_redirect(true);
    http.set_system_http(true);

    let err = http.get("https://secure.example/start").unwrap_err();
    assert_eq!(err.kind, NetErrorKind::InsecureRedirect);
    assert_eq!(
        err.message,
        "httpsOnly is enabled and http://insecure.example/bundle.zip is not https"
    );
    assert_eq!(seen.lock().unwrap().len(), 1);
}
