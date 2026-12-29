#![forbid(unsafe_code)]
//! Minimal zero-`unsafe` HTTP/1.1 client with strict per-operation and overall
//! request deadlines (`min(idle, deadline - now)` applied to every socket op).

use std::collections::HashSet;
use std::io::{self, BufRead, BufReader, ErrorKind, Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use base64::Engine as _;
use rustls::pki_types::ServerName;
use rustls::ClientConfig;

use crate::net::{NetError, NetErrorKind};
use crate::sync::LockRecover;

const MAX_IDLE_CONNECTIONS: usize = 64;
const MAX_IDLE_PER_HOST: usize = 64;
const MAX_HEADER_LINE_BYTES: usize = 100 * 1024;
const MAX_HEADER_COUNT: usize = 100;
const MAX_INTERIM_RESPONSES: usize = 16;
const MAX_CHUNK_LINE_BYTES: usize = 8 * 1024;
const READ_BUF_BYTES: usize = 32 * 1024;
const MIN_SOCKET_TIMEOUT: Duration = Duration::from_millis(1);

pub(crate) fn remaining_until(deadline: Instant) -> Result<Duration, NetError> {
    match deadline.checked_duration_since(Instant::now()) {
        Some(remaining) if !remaining.is_zero() => Ok(remaining),
        _ => Err(NetError {
            kind: NetErrorKind::Timeout,
            message: "Request exceeded overall resource timeout".into(),
        }),
    }
}

fn timeout_io_error() -> io::Error {
    io::Error::new(ErrorKind::TimedOut, "Request exceeded overall resource timeout")
}

fn normalize_timeout_err(error: io::Error) -> io::Error {
    if error.kind() == ErrorKind::WouldBlock {
        io::Error::new(ErrorKind::TimedOut, error.to_string())
    } else {
        error
    }
}

fn net_error_from_io(error: io::Error) -> NetError {
    if let Some(inner) = error.get_ref() {
        if let Some(tls_err) = inner.downcast_ref::<rustls::Error>() {
            return NetError {
                kind: NetErrorKind::Tls,
                message: tls_err.to_string(),
            };
        }
    }
    let kind = match error.kind() {
        ErrorKind::TimedOut | ErrorKind::WouldBlock => NetErrorKind::Timeout,
        _ => {
            let lower = error.to_string().to_ascii_lowercase();
            if lower.contains("timed out") || lower.contains("timeout") {
                NetErrorKind::Timeout
            } else if lower.contains("certificate") || lower.contains("tls") || lower.contains("handshake") {
                NetErrorKind::Tls
            } else {
                NetErrorKind::Network
            }
        }
    };
    NetError {
        kind,
        message: error.to_string(),
    }
}

/// TCP stream enforcing `min(idle, deadline - now)` on every read and write.
pub(crate) struct DeadlineTcp {
    stream: TcpStream,
    idle: Duration,
    deadline: Option<Instant>,
}

impl DeadlineTcp {
    fn new(stream: TcpStream, idle: Duration, deadline: Instant) -> Self {
        Self {
            stream,
            idle: idle.max(MIN_SOCKET_TIMEOUT),
            deadline: Some(deadline),
        }
    }

    fn set_timeouts(&mut self, idle: Duration, deadline: Option<Instant>) {
        self.idle = idle.max(MIN_SOCKET_TIMEOUT);
        self.deadline = deadline;
    }

    fn clear_deadline(&mut self) {
        self.deadline = None;
    }

    fn effective_timeout(&self) -> io::Result<Duration> {
        let timeout = match self.deadline {
            Some(deadline) => {
                let remaining = deadline
                    .checked_duration_since(Instant::now())
                    .filter(|d| !d.is_zero())
                    .ok_or_else(timeout_io_error)?;
                self.idle.min(remaining)
            }
            None => self.idle,
        };
        Ok(timeout.max(MIN_SOCKET_TIMEOUT))
    }

    fn apply_timeouts(&self) -> io::Result<()> {
        let timeout = self.effective_timeout()?;
        self.stream.set_read_timeout(Some(timeout))?;
        self.stream.set_write_timeout(Some(timeout))?;
        Ok(())
    }

    /// Returns `true` when the peer has closed the connection, left unread bytes
    /// (including TLS close_notify alerts), or the socket state cannot be verified.
    fn is_server_closed(&self) -> bool {
        if self.stream.set_nonblocking(true).is_err() {
            return true;
        }
        let mut byte = [0u8; 1];
        let peek = self.stream.peek(&mut byte);
        let restore = self.stream.set_nonblocking(false);
        if restore.is_err() {
            return true;
        }
        !matches!(peek, Err(error) if error.kind() == ErrorKind::WouldBlock)
    }
}

impl Read for DeadlineTcp {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            self.apply_timeouts()?;
            match self.stream.read(buf) {
                Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                Err(error) => return Err(normalize_timeout_err(error)),
                Ok(n) => return Ok(n),
            }
        }
    }
}

impl Write for DeadlineTcp {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        loop {
            self.apply_timeouts()?;
            match self.stream.write(buf) {
                Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                Err(error) => return Err(normalize_timeout_err(error)),
                Ok(n) => return Ok(n),
            }
        }
    }

    fn flush(&mut self) -> io::Result<()> {
        loop {
            self.apply_timeouts()?;
            match self.stream.flush() {
                Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                Err(error) => return Err(normalize_timeout_err(error)),
                Ok(()) => return Ok(()),
            }
        }
    }
}

enum HttpStream {
    Plain(DeadlineTcp),
    Tls(Box<rustls::StreamOwned<rustls::ClientConnection, DeadlineTcp>>),
}

impl HttpStream {
    fn tcp_mut(&mut self) -> &mut DeadlineTcp {
        match self {
            HttpStream::Plain(tcp) => tcp,
            HttpStream::Tls(tls) => &mut tls.sock,
        }
    }

    fn is_server_closed(&self) -> bool {
        match self {
            HttpStream::Plain(tcp) => tcp.is_server_closed(),
            HttpStream::Tls(tls) => tls.sock.is_server_closed(),
        }
    }
}

impl Read for HttpStream {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            let result = match self {
                HttpStream::Plain(tcp) => tcp.read(buf),
                HttpStream::Tls(tls) => tls.read(buf),
            };
            match result {
                Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                Err(error) => return Err(normalize_timeout_err(error)),
                Ok(n) => return Ok(n),
            }
        }
    }
}

impl Write for HttpStream {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        loop {
            let result = match self {
                HttpStream::Plain(tcp) => tcp.write(buf),
                HttpStream::Tls(tls) => tls.write(buf),
            };
            match result {
                Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                Err(error) => return Err(normalize_timeout_err(error)),
                Ok(n) => return Ok(n),
            }
        }
    }

    fn flush(&mut self) -> io::Result<()> {
        loop {
            let result = match self {
                HttpStream::Plain(tcp) => tcp.flush(),
                HttpStream::Tls(tls) => tls.flush(),
            };
            match result {
                Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                Err(error) => return Err(normalize_timeout_err(error)),
                Ok(()) => return Ok(()),
            }
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct PoolKey {
    scheme: String,
    host: String,
    port: u16,
}

struct PooledConn {
    key: PoolKey,
    reader: BufReader<HttpStream>,
}

/// Bounded keep-alive pool for direct (non-proxied) HTTP/1.1 connections.
#[derive(Default)]
pub(crate) struct ConnPool {
    entries: Mutex<Vec<PooledConn>>,
}

impl ConnPool {
    fn take(&self, key: &PoolKey) -> Option<BufReader<HttpStream>> {
        loop {
            let candidate = {
                let mut entries = self.entries.lock_or_recover();
                entries
                    .iter()
                    .rposition(|entry| &entry.key == key)
                    .map(|index| entries.remove(index))
            }?;
            if candidate.reader.buffer().is_empty() && !candidate.reader.get_ref().is_server_closed() {
                return Some(candidate.reader);
            }
            drop(candidate);
        }
    }

    fn put(&self, key: PoolKey, mut reader: BufReader<HttpStream>) {
        if !reader.buffer().is_empty() {
            return;
        }
        reader.get_mut().tcp_mut().clear_deadline();
        let mut evicted = Vec::new();
        {
            let mut entries = self.entries.lock_or_recover();
            let host_count = entries
                .iter()
                .filter(|entry| entry.key.host == key.host && entry.key.port == key.port)
                .count();
            if host_count >= MAX_IDLE_PER_HOST {
                if let Some(pos) = entries
                    .iter()
                    .position(|entry| entry.key.host == key.host && entry.key.port == key.port)
                {
                    evicted.push(entries.remove(pos));
                }
            }
            while entries.len() >= MAX_IDLE_CONNECTIONS {
                evicted.push(entries.remove(0));
            }
            entries.push(PooledConn { key, reader });
        }
        drop(evicted);
    }

    pub(crate) fn clear(&self) {
        let drained = {
            let mut entries = self.entries.lock_or_recover();
            std::mem::take(&mut *entries)
        };
        drop(drained);
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct ResolvedProxy {
    pub(crate) host: String,
    pub(crate) port: u16,
    pub(crate) auth: Option<String>,
}

fn strip_brackets(host: &str) -> &str {
    host.trim_start_matches('[').trim_end_matches(']')
}

fn format_host_header(host: &str, scheme: &str, port: u16) -> String {
    let bare = strip_brackets(host);
    let bracketed = if bare.contains(':') {
        format!("[{bare}]")
    } else {
        bare.to_string()
    };
    let default_port = if scheme == "https" { 443 } else { 80 };
    if port == default_port {
        bracketed
    } else {
        format!("{bracketed}:{port}")
    }
}

fn format_authority(host: &str, port: u16) -> String {
    let bare = strip_brackets(host);
    if bare.contains(':') {
        format!("[{bare}]:{port}")
    } else {
        format!("{bare}:{port}")
    }
}

fn host_matches_no_proxy(host: &str, no_proxy: &str) -> bool {
    let host_lower = strip_brackets(host).to_ascii_lowercase();
    for raw_entry in no_proxy.split(',') {
        let entry = raw_entry.trim().to_ascii_lowercase();
        if entry.is_empty() {
            continue;
        }
        if entry == "*" {
            return true;
        }
        let pattern = if entry.starts_with('[') {
            entry
                .split_once(']')
                .map(|(ip, _)| ip.trim_start_matches('['))
                .unwrap_or(&entry)
        } else {
            entry.split(':').next().unwrap_or(&entry)
        };
        let suffix = pattern.trim_start_matches('.');
        if !suffix.is_empty() && (host_lower == suffix || host_lower.ends_with(&format!(".{suffix}"))) {
            return true;
        }
    }
    false
}

fn hex_nibble(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' => Some(byte - b'A' + 10),
        _ => None,
    }
}

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(hi), Some(lo)) = (hex_nibble(bytes[i + 1]), hex_nibble(bytes[i + 2])) {
                out.push((hi << 4) | lo);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

pub(crate) fn parse_env_proxy_value(raw: &str) -> Option<ResolvedProxy> {
    let trimmed = raw.trim().trim_end_matches('/');
    if trimmed.is_empty() {
        return None;
    }
    let candidate = if trimmed.contains("://") {
        trimmed.to_string()
    } else {
        format!("http://{trimmed}")
    };
    let proxy_url = url::Url::parse(&candidate).ok()?;
    if !proxy_url.scheme().eq_ignore_ascii_case("http") {
        return None;
    }
    let proxy_host = strip_brackets(proxy_url.host_str()?).trim().to_string();
    if proxy_host.is_empty() {
        return None;
    }
    let port = proxy_url.port_or_known_default().unwrap_or(80);
    let auth = if !proxy_url.username().is_empty() || proxy_url.password().is_some() {
        Some(format!(
            "{}:{}",
            percent_decode(proxy_url.username()),
            percent_decode(proxy_url.password().unwrap_or(""))
        ))
    } else {
        None
    };
    Some(ResolvedProxy {
        host: proxy_host,
        port,
        auth,
    })
}

/// Resolves an HTTP proxy from standard environment variables (HTTP scheme only).
pub(crate) fn env_proxy_for_url(parsed: &url::Url) -> Option<ResolvedProxy> {
    let host = parsed.host_str()?;
    let no_proxy = std::env::var("NO_PROXY")
        .ok()
        .or_else(|| std::env::var("no_proxy").ok())
        .unwrap_or_default();
    if !no_proxy.is_empty() && host_matches_no_proxy(host, &no_proxy) {
        return None;
    }
    let vars: &[&str] = if parsed.scheme().eq_ignore_ascii_case("https") {
        &["HTTPS_PROXY", "https_proxy", "ALL_PROXY", "all_proxy"]
    } else {
        &["HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy"]
    };
    let raw = vars
        .iter()
        .find_map(|name| std::env::var(name).ok().filter(|v| !v.trim().is_empty()))?;
    parse_env_proxy_value(&raw)
}

fn is_tchar(byte: u8) -> bool {
    byte.is_ascii_alphanumeric()
        || matches!(
            byte,
            b'!' | b'#' | b'$' | b'%' | b'&' | b'\'' | b'*' | b'+' | b'-' | b'.' | b'^' | b'_' | b'`' | b'|' | b'~'
        )
}

fn is_header_value_byte(byte: u8) -> bool {
    byte == b'\t' || (0x20..=0x7e).contains(&byte)
}

fn validate_method(method: &str) -> Result<(), NetError> {
    if method.is_empty() || !method.bytes().all(is_tchar) {
        return Err(NetError {
            kind: NetErrorKind::InvalidUrl,
            message: format!("Invalid HTTP method: {method}"),
        });
    }
    Ok(())
}

fn validate_header(name: &str, value: &str) -> Result<(), NetError> {
    if name.is_empty() || !name.bytes().all(is_tchar) {
        return Err(NetError {
            kind: NetErrorKind::InvalidUrl,
            message: format!("Invalid HTTP header name: {name}"),
        });
    }
    if !value.bytes().all(is_header_value_byte) {
        return Err(NetError {
            kind: NetErrorKind::InvalidUrl,
            message: format!("Invalid HTTP header value for {name}"),
        });
    }
    Ok(())
}

fn basic_auth_value(credentials: &str) -> String {
    format!(
        "Basic {}",
        base64::engine::general_purpose::STANDARD.encode(credentials.as_bytes())
    )
}

fn connect_tcp(host: &str, port: u16, idle: Duration, deadline: Instant) -> Result<DeadlineTcp, NetError> {
    remaining_until(deadline)?;
    let bare = strip_brackets(host);
    let addrs: Vec<_> = (bare, port)
        .to_socket_addrs()
        .map_err(|error| NetError {
            kind: NetErrorKind::Network,
            message: error.to_string(),
        })?
        .collect();
    remaining_until(deadline)?;
    if addrs.is_empty() {
        return Err(NetError {
            kind: NetErrorKind::Network,
            message: format!("Could not resolve {bare}:{port}"),
        });
    }
    let mut last_error: Option<NetError> = None;
    for (idx, addr) in addrs.iter().enumerate() {
        let remaining = remaining_until(deadline)?;
        let cap = remaining.min(idle);
        let budget = if idx + 1 < addrs.len() { cap / 2 } else { cap }.max(MIN_SOCKET_TIMEOUT);
        match TcpStream::connect_timeout(addr, budget) {
            Ok(stream) => {
                let _ = stream.set_nodelay(true);
                return Ok(DeadlineTcp::new(stream, idle, deadline));
            }
            Err(error) => {
                let net_err = net_error_from_io(normalize_timeout_err(error));
                if net_err.kind == NetErrorKind::Timeout && Instant::now() >= deadline {
                    return Err(NetError {
                        kind: NetErrorKind::Timeout,
                        message: "Request exceeded overall resource timeout".into(),
                    });
                }
                last_error = Some(net_err);
            }
        }
    }
    Err(last_error.unwrap_or_else(|| NetError {
        kind: NetErrorKind::Network,
        message: format!("Failed to connect to {bare}:{port}"),
    }))
}

fn read_byte_line(tcp: &mut DeadlineTcp, deadline: Instant, total_bytes: &mut usize) -> Result<Vec<u8>, NetError> {
    let mut line = Vec::new();
    let mut byte = [0u8; 1];
    loop {
        remaining_until(deadline)?;
        let read = tcp.read(&mut byte).map_err(net_error_from_io)?;
        if read == 0 {
            return Err(NetError {
                kind: NetErrorKind::Network,
                message: "Unexpected EOF from proxy CONNECT response".into(),
            });
        }
        *total_bytes = total_bytes.saturating_add(1);
        if *total_bytes > MAX_HEADER_LINE_BYTES {
            return Err(NetError {
                kind: NetErrorKind::Network,
                message: "Proxy CONNECT response headers exceeded size limit".into(),
            });
        }
        line.push(byte[0]);
        if byte[0] == b'\n' {
            break;
        }
    }
    while line.ends_with(b"\n") || line.ends_with(b"\r") {
        line.pop();
    }
    Ok(line)
}

fn tunnel_connect(
    tcp: &mut DeadlineTcp,
    target_authority: &str,
    user_agent: &str,
    proxy_auth: Option<&str>,
    deadline: Instant,
) -> Result<(), NetError> {
    let mut req =
        format!("CONNECT {target_authority} HTTP/1.1\r\nHost: {target_authority}\r\nUser-Agent: {user_agent}\r\n");
    if let Some(auth) = proxy_auth {
        req.push_str(&format!("Proxy-Authorization: {}\r\n", basic_auth_value(auth)));
    }
    req.push_str("\r\n");
    tcp.write_all(req.as_bytes()).map_err(net_error_from_io)?;
    tcp.flush().map_err(net_error_from_io)?;

    let mut total_bytes = 0usize;
    let status_line = read_byte_line(tcp, deadline, &mut total_bytes)?;
    let status_text = String::from_utf8_lossy(&status_line);
    let status = status_text
        .split_whitespace()
        .nth(1)
        .and_then(|code| code.parse::<u16>().ok())
        .ok_or_else(|| NetError {
            kind: NetErrorKind::Network,
            message: format!("Invalid proxy CONNECT status line: {status_text}"),
        })?;
    let mut header_count = 0usize;
    loop {
        let line = read_byte_line(tcp, deadline, &mut total_bytes)?;
        if line.is_empty() {
            break;
        }
        header_count += 1;
        if header_count > MAX_HEADER_COUNT {
            return Err(NetError {
                kind: NetErrorKind::Network,
                message: "Proxy CONNECT response had too many headers".into(),
            });
        }
    }
    if status != 200 {
        return Err(NetError {
            kind: NetErrorKind::Network,
            message: format!("Proxy CONNECT failed with HTTP {status}"),
        });
    }
    Ok(())
}

fn tls_handshake(
    mut tcp: DeadlineTcp,
    tls: Arc<ClientConfig>,
    host: &str,
    deadline: Instant,
) -> Result<HttpStream, NetError> {
    let bare = strip_brackets(host);
    let server_name = ServerName::try_from(bare.to_string()).map_err(|_| NetError {
        kind: NetErrorKind::InvalidUrl,
        message: format!("Invalid TLS server name {bare}"),
    })?;
    let mut conn = rustls::ClientConnection::new(tls, server_name).map_err(|error| NetError {
        kind: NetErrorKind::Tls,
        message: error.to_string(),
    })?;
    while conn.is_handshaking() {
        remaining_until(deadline)?;
        match conn.complete_io(&mut tcp) {
            Ok(_) => {}
            Err(error) if error.kind() == ErrorKind::Interrupted => continue,
            Err(error) => return Err(net_error_from_io(normalize_timeout_err(error))),
        }
    }
    Ok(HttpStream::Tls(Box::new(rustls::StreamOwned::new(conn, tcp))))
}

fn read_header_line(
    reader: &mut BufReader<HttpStream>,
    deadline: Instant,
    max_bytes: usize,
) -> io::Result<Option<Vec<u8>>> {
    let mut line = Vec::new();
    loop {
        remaining_until(deadline).map_err(|_| timeout_io_error())?;
        let chunk = match reader.fill_buf() {
            Ok(chunk) => chunk,
            Err(error) if error.kind() == ErrorKind::Interrupted => continue,
            Err(error) => return Err(normalize_timeout_err(error)),
        };
        remaining_until(deadline).map_err(|_| timeout_io_error())?;
        if chunk.is_empty() {
            if line.is_empty() {
                return Ok(None);
            }
            return Err(io::Error::new(
                ErrorKind::UnexpectedEof,
                "Unexpected EOF in HTTP headers",
            ));
        }
        if let Some(pos) = chunk.iter().position(|&b| b == b'\n') {
            let take = pos + 1;
            if line.len().saturating_add(take) > max_bytes {
                return Err(io::Error::new(
                    ErrorKind::InvalidData,
                    "HTTP header or chunk line exceeded size limit",
                ));
            }
            line.extend_from_slice(&chunk[..take]);
            reader.consume(take);
            break;
        }
        let len = chunk.len();
        if line.len().saturating_add(len) > max_bytes {
            return Err(io::Error::new(
                ErrorKind::InvalidData,
                "HTTP header or chunk line exceeded size limit",
            ));
        }
        line.extend_from_slice(chunk);
        reader.consume(len);
    }
    while line.ends_with(b"\n") || line.ends_with(b"\r") {
        line.pop();
    }
    Ok(Some(line))
}

fn parse_status_line(line: &[u8]) -> io::Result<(bool, u16)> {
    let text =
        std::str::from_utf8(line).map_err(|_| io::Error::new(ErrorKind::InvalidData, "Non-UTF-8 HTTP status line"))?;
    let mut parts = text.split_whitespace();
    let version = parts
        .next()
        .ok_or_else(|| io::Error::new(ErrorKind::InvalidData, "Missing HTTP version"))?;
    let is_http10 = match version {
        "HTTP/1.1" => false,
        "HTTP/1.0" => true,
        _ => {
            return Err(io::Error::new(
                ErrorKind::InvalidData,
                format!("Unsupported HTTP version: {version}"),
            ))
        }
    };
    let status = parts
        .next()
        .and_then(|code| code.parse::<u16>().ok())
        .filter(|&code| (100..=999).contains(&code))
        .ok_or_else(|| io::Error::new(ErrorKind::InvalidData, format!("Invalid HTTP status line: {text}")))?;
    Ok((is_http10, status))
}

fn trim_ows(bytes: &[u8]) -> &[u8] {
    let start = bytes
        .iter()
        .position(|&b| b != b' ' && b != b'\t')
        .unwrap_or(bytes.len());
    let end = bytes
        .iter()
        .rposition(|&b| b != b' ' && b != b'\t')
        .map_or(start, |idx| idx + 1);
    &bytes[start..end]
}

fn is_framing_header(raw_name: &[u8]) -> bool {
    let trimmed = trim_ows(raw_name);
    trimmed.eq_ignore_ascii_case(b"content-length") || trimmed.eq_ignore_ascii_case(b"transfer-encoding")
}

fn parse_headers(reader: &mut BufReader<HttpStream>, deadline: Instant) -> io::Result<Vec<(String, String)>> {
    let mut headers = Vec::new();
    let mut line_count = 0usize;
    let mut last_was_framing = false;
    loop {
        let Some(raw) = read_header_line(reader, deadline, MAX_HEADER_LINE_BYTES)? else {
            return Err(io::Error::new(
                ErrorKind::UnexpectedEof,
                "Unexpected EOF in HTTP headers",
            ));
        };
        if raw.is_empty() {
            return Ok(headers);
        }
        line_count += 1;
        if line_count > MAX_HEADER_COUNT {
            return Err(io::Error::new(ErrorKind::InvalidData, "Too many HTTP response headers"));
        }
        if matches!(raw.first(), Some(b' ' | b'\t')) {
            if last_was_framing {
                return Err(io::Error::new(ErrorKind::InvalidData, "Folded HTTP framing header"));
            }
            continue;
        }
        last_was_framing = false;
        let Some(colon) = raw.iter().position(|&b| b == b':') else {
            // Header line without ':': skip while still counting toward the cap.
            continue;
        };
        let raw_name = &raw[..colon];
        let raw_value = &raw[colon + 1..];
        let is_framing = is_framing_header(raw_name);
        last_was_framing = is_framing;
        if raw_name.is_empty() || !raw_name.iter().copied().all(is_tchar) {
            if is_framing {
                return Err(io::Error::new(
                    ErrorKind::InvalidData,
                    "Invalid HTTP framing header name",
                ));
            }
            continue;
        }
        let name = String::from_utf8_lossy(raw_name).to_ascii_lowercase();
        let trimmed_value = trim_ows(raw_value);
        let value_ok = trimmed_value.iter().copied().all(is_header_value_byte);
        let value = match (value_ok, std::str::from_utf8(trimmed_value)) {
            (true, Ok(value)) => value,
            _ => {
                if is_framing {
                    return Err(io::Error::new(
                        ErrorKind::InvalidData,
                        "Invalid HTTP framing header value",
                    ));
                }
                continue;
            }
        };
        headers.push((name, value.to_string()));
    }
}

fn is_stale_reuse_error(error: &io::Error) -> bool {
    matches!(
        error.kind(),
        ErrorKind::UnexpectedEof | ErrorKind::ConnectionReset | ErrorKind::BrokenPipe | ErrorKind::ConnectionAborted
    )
}

#[derive(Clone, Copy)]
enum ChunkState {
    Size,
    Data(u64),
    DataCrlf,
    Trailers,
}

enum BodyFraming {
    Length(u64),
    Chunked(ChunkState),
    Close,
}

pub(crate) struct Http1Response {
    pub(crate) status: u16,
    pub(crate) headers: Vec<(String, String)>,
    pub(crate) content_length: Option<u64>,
    pub(crate) body: Http1Body,
}

impl Http1Response {
    pub(crate) fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    }
}

pub(crate) struct Http1Body {
    reader: Option<BufReader<HttpStream>>,
    framing: BodyFraming,
    deadline: Instant,
    keep_alive: bool,
    pool: Option<Arc<ConnPool>>,
    pool_key: Option<PoolKey>,
    errored: bool,
    done: bool,
}

impl Http1Body {
    fn finish_ok(&mut self) {
        if self.done {
            return;
        }
        self.done = true;
        if let Some(reader) = self.reader.take() {
            if !self.errored && self.keep_alive && reader.buffer().is_empty() {
                if let (Some(pool), Some(key)) = (&self.pool, self.pool_key.take()) {
                    pool.put(key, reader);
                }
            }
        }
    }

    fn fail<T>(&mut self, error: io::Error) -> io::Result<T> {
        self.errored = true;
        self.done = true;
        self.reader.take();
        Err(normalize_timeout_err(error))
    }
}

fn clamp_read_limit(buf_len: usize, remaining: u64) -> usize {
    buf_len.min(usize::try_from(remaining).unwrap_or(usize::MAX))
}

impl Read for Http1Body {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.done {
            return Ok(0);
        }
        if remaining_until(self.deadline).is_err() {
            return self.fail(timeout_io_error());
        }
        loop {
            match self.framing {
                BodyFraming::Length(0) => {
                    self.finish_ok();
                    return Ok(0);
                }
                BodyFraming::Length(remaining) => {
                    if buf.is_empty() {
                        return Ok(0);
                    }
                    let limit = clamp_read_limit(buf.len(), remaining);
                    let Some(reader) = self.reader.as_mut() else {
                        self.done = true;
                        return Ok(0);
                    };
                    match reader.read(&mut buf[..limit]) {
                        Ok(0) => {
                            return self.fail(io::Error::new(
                                ErrorKind::UnexpectedEof,
                                "Unexpected EOF before Content-Length completed",
                            ));
                        }
                        Ok(n) => {
                            let next = remaining - n as u64;
                            self.framing = BodyFraming::Length(next);
                            if next == 0 {
                                self.finish_ok();
                            }
                            return Ok(n);
                        }
                        Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                        Err(error) => return self.fail(error),
                    }
                }
                BodyFraming::Close => {
                    if buf.is_empty() {
                        return Ok(0);
                    }
                    let Some(reader) = self.reader.as_mut() else {
                        self.done = true;
                        return Ok(0);
                    };
                    match reader.read(buf) {
                        Ok(0) => {
                            self.done = true;
                            self.reader.take();
                            return Ok(0);
                        }
                        Ok(n) => return Ok(n),
                        Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                        Err(error) => return self.fail(error),
                    }
                }
                BodyFraming::Chunked(ChunkState::Size) => {
                    let Some(reader) = self.reader.as_mut() else {
                        self.done = true;
                        return Ok(0);
                    };
                    let line = match read_header_line(reader, self.deadline, MAX_CHUNK_LINE_BYTES) {
                        Ok(Some(line)) => line,
                        Ok(None) => {
                            return self.fail(io::Error::new(
                                ErrorKind::UnexpectedEof,
                                "Unexpected EOF reading chunk size",
                            ));
                        }
                        Err(error) => return self.fail(error),
                    };
                    let text = match std::str::from_utf8(&line) {
                        Ok(text) => text,
                        Err(_) => {
                            return self.fail(io::Error::new(ErrorKind::InvalidData, "Invalid chunk size encoding"));
                        }
                    };
                    let hex = text.split(';').next().unwrap_or("").trim_matches([' ', '\t']);
                    if hex.is_empty() || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
                        return self.fail(io::Error::new(
                            ErrorKind::InvalidData,
                            format!("Invalid chunk size: {text}"),
                        ));
                    }
                    let Ok(size) = u64::from_str_radix(hex, 16) else {
                        return self.fail(io::Error::new(ErrorKind::InvalidData, "Chunk size overflow"));
                    };
                    self.framing = if size == 0 {
                        BodyFraming::Chunked(ChunkState::Trailers)
                    } else {
                        BodyFraming::Chunked(ChunkState::Data(size))
                    };
                }
                BodyFraming::Chunked(ChunkState::Data(remaining)) => {
                    if buf.is_empty() {
                        return Ok(0);
                    }
                    let limit = clamp_read_limit(buf.len(), remaining);
                    let Some(reader) = self.reader.as_mut() else {
                        self.done = true;
                        return Ok(0);
                    };
                    match reader.read(&mut buf[..limit]) {
                        Ok(0) => {
                            return self.fail(io::Error::new(
                                ErrorKind::UnexpectedEof,
                                "Unexpected EOF inside chunk body",
                            ));
                        }
                        Ok(n) => {
                            let next = remaining - n as u64;
                            self.framing = if next == 0 {
                                BodyFraming::Chunked(ChunkState::DataCrlf)
                            } else {
                                BodyFraming::Chunked(ChunkState::Data(next))
                            };
                            return Ok(n);
                        }
                        Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                        Err(error) => return self.fail(error),
                    }
                }
                BodyFraming::Chunked(ChunkState::DataCrlf) => {
                    let Some(reader) = self.reader.as_mut() else {
                        self.done = true;
                        return Ok(0);
                    };
                    let mut crlf = [0u8; 2];
                    let mut got = 0usize;
                    while got < 2 {
                        if remaining_until(self.deadline).is_err() {
                            return self.fail(timeout_io_error());
                        }
                        match reader.read(&mut crlf[got..]) {
                            Ok(0) => {
                                return self.fail(io::Error::new(
                                    ErrorKind::UnexpectedEof,
                                    "Unexpected EOF after chunk body",
                                ));
                            }
                            Ok(n) => got += n,
                            Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                            Err(error) => return self.fail(error),
                        }
                    }
                    if crlf != *b"\r\n" {
                        return self.fail(io::Error::new(ErrorKind::InvalidData, "Missing CRLF after chunk body"));
                    }
                    self.framing = BodyFraming::Chunked(ChunkState::Size);
                }
                BodyFraming::Chunked(ChunkState::Trailers) => {
                    let Some(reader) = self.reader.as_mut() else {
                        self.done = true;
                        return Ok(0);
                    };
                    let mut count = 0usize;
                    loop {
                        match read_header_line(reader, self.deadline, MAX_HEADER_LINE_BYTES) {
                            Ok(Some(line)) if line.is_empty() => {
                                self.finish_ok();
                                return Ok(0);
                            }
                            Ok(Some(_)) => {
                                count += 1;
                                if count > MAX_HEADER_COUNT {
                                    return self
                                        .fail(io::Error::new(ErrorKind::InvalidData, "Too many HTTP trailer headers"));
                                }
                            }
                            Ok(None) => {
                                return self.fail(io::Error::new(
                                    ErrorKind::UnexpectedEof,
                                    "Unexpected EOF reading chunk trailers",
                                ));
                            }
                            Err(error) => return self.fail(error),
                        }
                    }
                }
            }
        }
    }
}

#[allow(clippy::too_many_arguments)]
pub(crate) fn request(
    pool: &Arc<ConnPool>,
    tls: &Arc<ClientConfig>,
    proxy: Option<&ResolvedProxy>,
    idle: Duration,
    deadline: Instant,
    method: &str,
    url: &str,
    user_agent: &str,
    headers: &[(&str, &str)],
    body: Option<&[u8]>,
) -> Result<Http1Response, NetError> {
    validate_method(method)?;
    validate_header("User-Agent", user_agent)?;
    let parsed = url::Url::parse(url).map_err(|error| NetError {
        kind: NetErrorKind::InvalidUrl,
        message: error.to_string(),
    })?;
    let scheme = parsed.scheme().to_ascii_lowercase();
    let is_https = match scheme.as_str() {
        "https" => true,
        "http" => false,
        _ => {
            return Err(NetError {
                kind: NetErrorKind::InvalidUrl,
                message: format!("Unsupported URL scheme: {scheme}"),
            })
        }
    };
    let host = parsed.host_str().filter(|h| !h.is_empty()).ok_or_else(|| NetError {
        kind: NetErrorKind::InvalidUrl,
        message: format!("URL has no host: {url}"),
    })?;
    let port = parsed
        .port_or_known_default()
        .unwrap_or(if is_https { 443 } else { 80 });
    let host_header = format_host_header(host, &scheme, port);
    let path_and_query = match parsed.query() {
        Some(query) => format!("{}?{query}", parsed.path()),
        None => parsed.path().to_string(),
    };
    let path_and_query = if path_and_query.is_empty() {
        "/".to_string()
    } else {
        path_and_query
    };
    let target = if proxy.is_some() && !is_https {
        format!("http://{host_header}{path_and_query}")
    } else {
        path_and_query
    };

    let mut req_headers: Vec<(String, String)> = vec![
        ("Host".into(), host_header),
        ("User-Agent".into(), user_agent.to_string()),
    ];
    let mut seen_lower: HashSet<String> = ["host".into(), "user-agent".into()].into_iter().collect();
    for (name, value) in headers {
        validate_header(name, value)?;
        let lower = name.to_ascii_lowercase();
        if !lower.starts_with("x-") {
            req_headers.retain(|(existing, _)| !existing.eq_ignore_ascii_case(name));
        }
        seen_lower.insert(lower);
        req_headers.push(((*name).to_string(), (*value).to_string()));
    }
    if !seen_lower.contains("accept") {
        req_headers.push(("Accept".into(), "*/*".into()));
    }
    if !seen_lower.contains("authorization") && (!parsed.username().is_empty() || parsed.password().is_some()) {
        let creds = format!("{}:{}", parsed.username(), parsed.password().unwrap_or(""));
        req_headers.push(("Authorization".into(), basic_auth_value(&creds)));
    }
    if let Some(proxy) = proxy.filter(|_| !is_https) {
        if let Some(auth) = proxy.auth.as_deref() {
            if !seen_lower.contains("proxy-authorization") {
                req_headers.push(("Proxy-Authorization".into(), basic_auth_value(auth)));
            }
        }
    }
    let method_upper = method.to_ascii_uppercase();
    if let Some(body) = body {
        req_headers.retain(|(existing, _)| !existing.eq_ignore_ascii_case("Content-Length"));
        req_headers.push(("Content-Length".into(), body.len().to_string()));
    } else if matches!(method_upper.as_str(), "POST" | "PUT" | "PATCH") && !seen_lower.contains("content-length") {
        req_headers.push(("Content-Length".into(), "0".into()));
    }

    let mut prelude = Vec::with_capacity(256);
    prelude.extend_from_slice(format!("{method} {target} HTTP/1.1\r\n").as_bytes());
    for (name, value) in &req_headers {
        prelude.extend_from_slice(format!("{name}: {value}\r\n").as_bytes());
    }
    prelude.extend_from_slice(b"\r\n");

    let pool_key = if proxy.is_none() {
        Some(PoolKey {
            scheme: scheme.clone(),
            host: strip_brackets(host).to_ascii_lowercase(),
            port,
        })
    } else {
        None
    };
    let can_retry_reused = body.is_none()
        && matches!(
            method_upper.as_str(),
            "GET" | "HEAD" | "DELETE" | "OPTIONS" | "PUT" | "TRACE"
        );

    let mut allow_pool = pool_key.is_some();
    let mut retried = false;
    loop {
        remaining_until(deadline)?;
        let (mut reader, reused) = if allow_pool {
            if let Some(key) = &pool_key {
                if let Some(mut pooled) = pool.take(key) {
                    pooled.get_mut().tcp_mut().set_timeouts(idle, Some(deadline));
                    (pooled, true)
                } else {
                    (
                        open_fresh_reader(proxy, host, port, is_https, tls, user_agent, idle, deadline)?,
                        false,
                    )
                }
            } else {
                (
                    open_fresh_reader(proxy, host, port, is_https, tls, user_agent, idle, deadline)?,
                    false,
                )
            }
        } else {
            (
                open_fresh_reader(proxy, host, port, is_https, tls, user_agent, idle, deadline)?,
                false,
            )
        };

        let write_res = (|| -> io::Result<()> {
            let stream = reader.get_mut();
            stream.write_all(&prelude)?;
            if let Some(body) = body {
                stream.write_all(body)?;
            }
            stream.flush()
        })();
        if let Err(error) = write_res {
            let error = normalize_timeout_err(error);
            if reused
                && can_retry_reused
                && !retried
                && error.kind() != ErrorKind::TimedOut
                && remaining_until(deadline).is_ok()
            {
                retried = true;
                allow_pool = false;
                continue;
            }
            return Err(net_error_from_io(error));
        }

        let mut interim = 0usize;
        let (is_http10, status, resp_headers) = loop {
            let line = match read_header_line(&mut reader, deadline, MAX_HEADER_LINE_BYTES) {
                Ok(Some(line)) => line,
                Ok(None) => {
                    if reused && can_retry_reused && !retried && remaining_until(deadline).is_ok() {
                        retried = true;
                        allow_pool = false;
                        break (false, 0, Vec::new());
                    }
                    return Err(NetError {
                        kind: NetErrorKind::Network,
                        message: "Unexpected EOF reading HTTP status line".into(),
                    });
                }
                Err(error) => {
                    if reused
                        && can_retry_reused
                        && !retried
                        && error.kind() != ErrorKind::TimedOut
                        && is_stale_reuse_error(&error)
                        && remaining_until(deadline).is_ok()
                    {
                        retried = true;
                        allow_pool = false;
                        break (false, 0, Vec::new());
                    }
                    return Err(net_error_from_io(error));
                }
            };
            let (is_http10, status) = parse_status_line(&line).map_err(net_error_from_io)?;
            let resp_headers = parse_headers(&mut reader, deadline).map_err(net_error_from_io)?;
            if (100..200).contains(&status) && status != 101 {
                interim += 1;
                if interim > MAX_INTERIM_RESPONSES {
                    return Err(NetError {
                        kind: NetErrorKind::Network,
                        message: "Too many 1xx interim HTTP responses".into(),
                    });
                }
                continue;
            }
            break (is_http10, status, resp_headers);
        };
        if status == 0 {
            continue;
        }

        let mut has_close = false;
        let mut has_keep_alive = false;
        for (name, value) in &resp_headers {
            if name == "connection" {
                for token in value.split(',') {
                    match token.trim().to_ascii_lowercase().as_str() {
                        "close" => has_close = true,
                        "keep-alive" => has_keep_alive = true,
                        _ => {}
                    }
                }
            }
        }
        let mut keep_alive = if has_close {
            false
        } else if is_http10 {
            has_keep_alive
        } else {
            true
        };

        let mut parsed_content_length: Option<u64> = None;
        for (name, value) in &resp_headers {
            if name == "content-length" {
                for part in value.split(',') {
                    let trimmed = part.trim();
                    let n = trimmed.parse::<u64>().map_err(|_| NetError {
                        kind: NetErrorKind::Network,
                        message: format!("Invalid Content-Length header: {value}"),
                    })?;
                    if let Some(prev) = parsed_content_length {
                        if prev != n {
                            return Err(NetError {
                                kind: NetErrorKind::Network,
                                message: "Conflicting Content-Length headers".into(),
                            });
                        }
                    } else {
                        parsed_content_length = Some(n);
                    }
                }
            }
        }

        let last_te = resp_headers
            .iter()
            .filter(|(name, _)| name == "transfer-encoding")
            .flat_map(|(_, value)| value.split(','))
            .map(|token| token.trim().to_ascii_lowercase())
            .rfind(|token| !token.is_empty());
        let is_chunked = !is_http10 && last_te.as_deref() == Some("chunked");

        let (framing, content_length) =
            if method_upper == "HEAD" || (100..200).contains(&status) || status == 204 || status == 304 {
                (BodyFraming::Length(0), parsed_content_length)
            } else if is_chunked {
                (BodyFraming::Chunked(ChunkState::Size), None)
            } else if let Some(len) = parsed_content_length {
                (BodyFraming::Length(len), Some(len))
            } else {
                keep_alive = false;
                (BodyFraming::Close, None)
            };

        let is_empty_body = matches!(framing, BodyFraming::Length(0));
        let mut body_reader = Http1Body {
            reader: Some(reader),
            framing,
            deadline,
            keep_alive,
            pool: pool_key.as_ref().map(|_| pool.clone()),
            pool_key,
            errored: false,
            done: false,
        };
        if is_empty_body {
            body_reader.finish_ok();
        }
        return Ok(Http1Response {
            status,
            headers: resp_headers,
            content_length,
            body: body_reader,
        });
    }
}

#[allow(clippy::too_many_arguments)]
fn open_fresh_reader(
    proxy: Option<&ResolvedProxy>,
    host: &str,
    port: u16,
    is_https: bool,
    tls: &Arc<ClientConfig>,
    user_agent: &str,
    idle: Duration,
    deadline: Instant,
) -> Result<BufReader<HttpStream>, NetError> {
    let mut tcp = match proxy {
        Some(proxy) => {
            let mut tcp = connect_tcp(&proxy.host, proxy.port, idle, deadline)?;
            if is_https {
                let authority = format_authority(host, port);
                tunnel_connect(&mut tcp, &authority, user_agent, proxy.auth.as_deref(), deadline)?;
            }
            tcp
        }
        None => connect_tcp(host, port, idle, deadline)?,
    };
    let stream = if is_https {
        tls_handshake(tcp, tls.clone(), host, deadline)?
    } else {
        tcp.set_timeouts(idle, Some(deadline));
        HttpStream::Plain(tcp)
    };
    Ok(BufReader::with_capacity(READ_BUF_BYTES, stream))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_env_proxy_value_handles_default_ports_bare_hosts_auth_and_schemes() {
        assert_eq!(
            parse_env_proxy_value("http://127.0.0.1:80"),
            Some(ResolvedProxy {
                host: "127.0.0.1".into(),
                port: 80,
                auth: None,
            })
        );
        assert_eq!(
            parse_env_proxy_value("http://proxy.local"),
            Some(ResolvedProxy {
                host: "proxy.local".into(),
                port: 80,
                auth: None,
            })
        );
        assert_eq!(
            parse_env_proxy_value("127.0.0.1:3128"),
            Some(ResolvedProxy {
                host: "127.0.0.1".into(),
                port: 3128,
                auth: None,
            })
        );
        assert_eq!(
            parse_env_proxy_value("user:pass@proxy.local:3128"),
            Some(ResolvedProxy {
                host: "proxy.local".into(),
                port: 3128,
                auth: Some("user:pass".into()),
            })
        );
        assert_eq!(
            parse_env_proxy_value("http://u:p%40ss@proxy.local:8080"),
            Some(ResolvedProxy {
                host: "proxy.local".into(),
                port: 8080,
                auth: Some("u:p@ss".into()),
            })
        );
        assert_eq!(parse_env_proxy_value("socks5://127.0.0.1:1080"), None);
    }

    #[test]
    fn clamp_read_limit_avoids_u32_truncation() {
        assert_eq!(clamp_read_limit(4096, 100), 100);
        assert_eq!(clamp_read_limit(4096, 1u64 << 32), 4096);
        assert_eq!(clamp_read_limit(4096, u64::MAX), 4096);
    }
}
