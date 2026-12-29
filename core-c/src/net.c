/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/*
 * HTTP client (Rust net.rs over ureq 2.12 + rustls), see net.h.
 *
 * What ureq does and the engine relies on is reproduced here: request headers (set
 * semantics, Host / Accept defaults, Content-Length, Basic auth from the URL userinfo),
 * HTTP/1.1 keep-alive with an idle pool per client (direct connections only, 64 idle,
 * LIFO, liveness peek, one retry of idempotent requests on a recycled connection),
 * Content-Length / chunked / read-to-close bodies, HTTP proxies (absolute-form requests,
 * CONNECT tunnels), connect / read / write timeouts and the ureq error texts, which the
 * Rust client classifies into NetErrorKind by substring exactly as done here.
 */

#include "net.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <unistd.h>
#include <zlib.h>

#include "crypto/checksum.h"
#include "net_internal.h"
#include "net_url.h"
#include "policy.h"
#include "rt/sync.h"
#include "text.h"

#define DEFAULT_TIMEOUT_MS 20000u
#define MAX_TIMEOUT_MS 600000ull
#define DOWNLOAD_MIN_TIMEOUT_MS 60000u
#define RESOURCE_TIMEOUT_MESSAGE "Request exceeded overall resource timeout"
/* ureq: read buffer of the connection, longest header line, most header fields. */
#define CONN_BUFFER (16 * 1024)
#define MAX_HEADER_SIZE (100 * 1024)
#define MAX_HEADER_COUNT 100
#define POOL_MAX_IDLE 64
#define POOL_MAX_IDLE_PER_HOST 64
/* ureq's own user agent (CONNECT requests). */
#define UREQ_USER_AGENT "ureq/2.12.1"
/* Proxy server name given to ureq for host proxies (it shows in DNS errors). */
#define PROXY_PLACEHOLDER "capgo-system-proxy"

/* ======================================================================================
 * io errors and sockets
 * ==================================================================================== */

bool net_io_set(net_io_error *err, net_io_kind kind, const char *format, ...) {
    va_list args;
    va_start(args, format);
    char *message = cg_vfmt(format, args);
    va_end(args);
    cg_replace(&err->message, message);
    err->kind = kind;
    return false;
}

static net_io_kind kind_of_errno(int errnum) {
    switch (errnum) {
    case ETIMEDOUT:
        return NET_IO_TIMED_OUT;
    case EAGAIN:
#if EWOULDBLOCK != EAGAIN
    case EWOULDBLOCK:
#endif
        return NET_IO_WOULD_BLOCK;
    case ECONNRESET:
        return NET_IO_CONNECTION_RESET;
    case ECONNABORTED:
        return NET_IO_CONNECTION_ABORTED;
    default:
        return NET_IO_OTHER;
    }
}

bool net_io_errno(net_io_error *err, int errnum) {
    cg_replace(&err->message, cg_io_message(errnum));
    err->kind = kind_of_errno(errnum);
    return false;
}

void net_io_clear(net_io_error *err) {
    free(err->message);
    err->message = NULL;
    err->kind = NET_IO_OTHER;
}

static uint64_t now_ms(void) { return (uint64_t)cg_mono_ms(); }

static uint64_t add_deadline_ms(uint64_t base, uint64_t delta) {
    return delta > UINT64_MAX - base ? UINT64_MAX : base + delta;
}

static bool deadline_expired(uint64_t deadline_ms, cg_net_error *err) {
    if (deadline_ms != 0 && now_ms() >= deadline_ms) {
        cg_net_error_set(err, CG_NET_TIMEOUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
        return true;
    }
    return false;
}

static void set_socket_timeouts(int fd, uint64_t timeout_ms) {
    if (timeout_ms == 0) timeout_ms = 1;
    struct timeval tv;
    tv.tv_sec = (time_t)(timeout_ms / 1000);
    tv.tv_usec = (suseconds_t)((timeout_ms % 1000) * 1000);
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
}

bool net_sock_apply_deadline(int fd, uint64_t idle_ms, uint64_t deadline_ms, net_io_error *err) {
    uint64_t effective = idle_ms;
    if (deadline_ms != 0) {
        uint64_t now = now_ms();
        if (now >= deadline_ms) return net_io_set(err, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
        uint64_t remaining = deadline_ms - now;
        if (effective == 0 || remaining < effective) effective = remaining;
    }
    if (effective == 0) effective = 1;
    set_socket_timeouts(fd, effective);
    return true;
}

long net_sock_recv(int fd, uint8_t *buffer, size_t len, uint64_t idle_ms, uint64_t deadline_ms, net_io_error *err) {
    for (;;) {
        if (!net_sock_apply_deadline(fd, idle_ms, deadline_ms, err)) return -1;
        ssize_t read = recv(fd, buffer, len, 0);
        if (read >= 0) return (long)read;
        if (errno == EINTR) continue;
        if ((errno == EAGAIN || errno == EWOULDBLOCK || errno == ETIMEDOUT) && deadline_ms != 0 &&
            now_ms() >= deadline_ms) {
            net_io_set(err, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
            return -1;
        }
        net_io_errno(err, errno);
        return -1;
    }
}

bool net_sock_send_all(int fd, const uint8_t *data, size_t len, uint64_t idle_ms, uint64_t deadline_ms,
                       net_io_error *err) {
    while (len > 0) {
        if (!net_sock_apply_deadline(fd, idle_ms, deadline_ms, err)) return false;
#ifdef MSG_NOSIGNAL
        ssize_t sent = send(fd, data, len, MSG_NOSIGNAL);
#else
        ssize_t sent = send(fd, data, len, 0);
#endif
        if (sent < 0) {
            if (errno == EINTR) continue;
            if ((errno == EAGAIN || errno == EWOULDBLOCK || errno == ETIMEDOUT) && deadline_ms != 0 &&
                now_ms() >= deadline_ms) {
                return net_io_set(err, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
            }
            return net_io_errno(err, errno);
        }
        if (sent == 0) return net_io_set(err, NET_IO_OTHER, "failed to write whole buffer");
        data += sent;
        len -= (size_t)sent;
    }
    return true;
}

/* ======================================================================================
 * public error / header / response helpers
 * ==================================================================================== */

bool cg_net_error_set_own(cg_net_error *err, cg_net_error_kind kind, char *message) {
    if (!err) {
        free(message);
        return false;
    }
    free(err->message);
    err->kind = kind;
    err->message = message ? message : cg_strdup("");
    return false;
}

bool cg_net_error_set(cg_net_error *err, cg_net_error_kind kind, const char *format, ...) {
    va_list args;
    va_start(args, format);
    char *message = cg_vfmt(format, args);
    va_end(args);
    return cg_net_error_set_own(err, kind, message);
}

void cg_net_error_clear(cg_net_error *err) {
    if (!err) return;
    free(err->message);
    err->message = NULL;
    err->kind = CG_NET_TIMEOUT;
}

bool cg_net_error_is_timeout(const cg_net_error *err) { return err && err->message && err->kind == CG_NET_TIMEOUT; }

const char *cg_net_error_kind_code(cg_net_error_kind kind) {
    switch (kind) {
    case CG_NET_TIMEOUT:
        return "timeout";
    case CG_NET_NETWORK:
        return "network";
    case CG_NET_TLS:
        return "tls";
    case CG_NET_INVALID_URL:
        return "invalid_url";
    case CG_NET_INSECURE_REDIRECT:
        return "insecure_redirect";
    case CG_NET_IO:
        return "io";
    }
    return "network";
}

const char *cg_net_headers_get(const cg_net_headers *headers, const char *name) {
    for (size_t i = 0; headers && i < headers->len; i++)
        if (strcasecmp(headers->items[i].name, name) == 0) return headers->items[i].value;
    return NULL;
}

void cg_net_headers_push(cg_net_headers *headers, const char *name, const char *value) {
    if (headers->len == headers->cap) {
        headers->cap = headers->cap ? headers->cap * 2 : 8;
        headers->items = cg_realloc(headers->items, headers->cap * sizeof *headers->items);
    }
    headers->items[headers->len].name = cg_strdup(name);
    headers->items[headers->len].value = cg_strdup(value);
    headers->len++;
}

void cg_net_headers_clear(cg_net_headers *headers) {
    for (size_t i = 0; i < headers->len; i++) {
        free(headers->items[i].name);
        free(headers->items[i].value);
    }
    free(headers->items);
    memset(headers, 0, sizeof *headers);
}

const char *cg_net_response_header(const cg_net_response *response, const char *name) {
    return cg_net_headers_get(&response->headers, name);
}

char *cg_net_response_text(const cg_net_response *response) {
    return cg_utf8_lossy(response->body, response->body_len);
}

bool cg_net_response_is_success(const cg_net_response *response) {
    return response->status >= 200 && response->status < 300;
}

cj *cg_net_response_json(const cg_net_response *response) {
    if (!response->body) return NULL;
    return cj_parsen((const char *)response->body, response->body_len, NULL);
}

void cg_net_response_clear(cg_net_response *response) {
    cg_net_headers_clear(&response->headers);
    free(response->body);
    free(response->protocol);
    memset(response, 0, sizeof *response);
}

const char *cg_net_stream_head_header(const cg_net_stream_head *head, const char *name) {
    return cg_net_headers_get(&head->headers, name);
}

void cg_net_stream_head_clear(cg_net_stream_head *head) {
    cg_net_headers_clear(&head->headers);
    free(head->protocol);
    memset(head, 0, sizeof *head);
}

bool cg_net_redirect_allowed(const char *from_scheme, const char *to_scheme, bool allow_downgrade) {
    return !(cg_eq_nocase(from_scheme, "https") && cg_eq_nocase(to_scheme, "http")) || allow_downgrade;
}

/* ======================================================================================
 * error texts (ureq Error Display, net.rs classification)
 * ==================================================================================== */

typedef enum {
    UREQ_INVALID_URL,
    UREQ_UNKNOWN_SCHEME,
    UREQ_DNS,
    UREQ_CONNECTION_FAILED,
    UREQ_BAD_STATUS,
    UREQ_BAD_HEADER,
    UREQ_IO,
    UREQ_PROXY_CONNECT,
    UREQ_PROXY_UNAUTHORIZED,
} ureq_kind;

static const char *ureq_kind_text(ureq_kind kind) {
    switch (kind) {
    case UREQ_INVALID_URL:
        return "Bad URL";
    case UREQ_UNKNOWN_SCHEME:
        return "Unknown Scheme";
    case UREQ_DNS:
        return "Dns Failed";
    case UREQ_CONNECTION_FAILED:
        return "Connection Failed";
    case UREQ_BAD_STATUS:
        return "Bad Status";
    case UREQ_BAD_HEADER:
        return "Bad Header";
    case UREQ_IO:
        return "Network Error";
    case UREQ_PROXY_CONNECT:
        return "Proxy failed to connect";
    case UREQ_PROXY_UNAUTHORIZED:
        return "Provided proxy credentials are incorrect";
    }
    return "";
}

static bool lower_contains(const char *text, const char *needle) {
    char *lower = cg_lower(text);
    bool found = strstr(lower, needle) != NULL;
    free(lower);
    return found;
}

/* net.rs transport_error: a ureq transport error ("[url: ]Kind[: message][: source]"). */
static bool transport_fail(cg_net_error *err, ureq_kind kind, const char *url, const char *message,
                           const char *source) {
    cg_buf text = {0};
    if (url) cg_buf_printf(&text, "%s: ", url);
    cg_buf_puts(&text, ureq_kind_text(kind));
    if (message) cg_buf_printf(&text, ": %s", message);
    if (source) cg_buf_printf(&text, ": %s", source);
    char *display = cg_buf_take(&text);
    cg_net_error_kind net_kind = CG_NET_NETWORK;
    if (kind == UREQ_INVALID_URL || kind == UREQ_UNKNOWN_SCHEME) {
        net_kind = CG_NET_INVALID_URL;
    } else if (kind == UREQ_IO || kind == UREQ_CONNECTION_FAILED) {
        char *lower = cg_lower(display);
        if (strstr(lower, "timed out") || strstr(lower, "timeout")) net_kind = CG_NET_TIMEOUT;
        else if (strstr(lower, "certificate") || strstr(lower, "tls")) net_kind = CG_NET_TLS;
        free(lower);
    }
    return cg_net_error_set_own(err, net_kind, display);
}

/* An io::Error surfaced by ureq (ErrorKind::Io, the error as source). */
static bool io_transport_fail(cg_net_error *err, const char *url, const net_io_error *io) {
    return transport_fail(err, UREQ_IO, url, NULL, io->message ? io->message : "");
}

/* net.rs classify_io (body reads). */
static bool io_fail(cg_net_error *err, const net_io_error *io) {
    const char *message = io->message ? io->message : "";
    cg_net_error_kind kind = CG_NET_NETWORK;
    if (io->kind == NET_IO_TIMED_OUT || io->kind == NET_IO_WOULD_BLOCK) kind = CG_NET_TIMEOUT;
    else if (lower_contains(message, "timed out") || lower_contains(message, "timeout")) kind = CG_NET_TIMEOUT;
    else if (lower_contains(message, "certificate") || lower_contains(message, "tls") ||
             lower_contains(message, "handshake"))
        kind = CG_NET_TLS;
    return cg_net_error_set(err, kind, "%s", message);
}

/* ======================================================================================
 * client
 * ==================================================================================== */

typedef struct net_conn {
    int fd;
    net_tls *tls;
    uint8_t *buf; /* read-ahead (ureq BufReader) */
    size_t pos, len;
    uint64_t idle_timeout_ms;
    uint64_t deadline_ms;
    char *pool_key; /* set for direct connections: may go back to the idle pool */
} net_conn;

static void conn_set_deadline(net_conn *conn, uint64_t idle_timeout_ms, uint64_t deadline_ms) {
    conn->idle_timeout_ms = idle_timeout_ms;
    conn->deadline_ms = deadline_ms;
    if (conn->tls) net_tls_set_deadline(conn->tls, idle_timeout_ms, deadline_ms);
}

typedef struct {
    char *host;
    bool permitted;
} cleartext_entry;

struct cg_http {
    const cg_host *host;
    cg_mutex lock; /* everything below */
    char *user_agent;
    uint64_t timeout_ms;
    atomic_uint_least64_t resource_timeout_ms;
    atomic_bool allow_downgrade;
    atomic_bool https_only;
    atomic_bool http3;
    net_tls_cache *tls_cache;
    cleartext_entry *cleartext;
    size_t cleartext_len, cleartext_cap;
    /* Host proxies already announced in the log (Rust: proxied agents cache). */
    cg_strs proxies_seen;
    /* Last protocol reported by the host HTTP/3 hook per host name (logged when it changes). */
    cg_strs protocol_hosts, protocol_names;
    net_conn **pool; /* idle connections, oldest first */
    size_t pool_len, pool_cap;
};

static void conn_close(net_conn *conn) {
    if (!conn) return;
    net_tls_free(conn->tls);
    if (conn->fd >= 0) close(conn->fd);
    free(conn->buf);
    free(conn->pool_key);
    free(conn);
}

static void strip_brackets_slice(const char *s, size_t len, const char **out_start, size_t *out_len) {
    if (len >= 2 && s[0] == '[' && s[len - 1] == ']') {
        *out_start = s + 1;
        *out_len = len - 2;
    } else {
        *out_start = s;
        *out_len = len;
    }
}

static bool is_ascii_ws(char c) {
    return c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\v' || c == '\f';
}

/* Matches core/src/net_http1.rs::host_matches_no_proxy. */
static bool host_matches_no_proxy(const char *host, const char *no_proxy) {
    if (!host || !no_proxy) return false;
    const char *host_start = NULL;
    size_t host_len = 0;
    strip_brackets_slice(host, strlen(host), &host_start, &host_len);
    if (host_len == 0) return false;
    const char *p = no_proxy;
    for (;;) {
        const char *comma = strchr(p, ',');
        const char *start = p;
        const char *end = comma ? comma : p + strlen(p);
        while (start < end && is_ascii_ws(*start)) start++;
        while (end > start && is_ascii_ws(end[-1])) end--;
        size_t entry_len = (size_t)(end - start);
        if (entry_len == 1 && start[0] == '*') return true;
        if (entry_len > 0) {
            const char *pat = start;
            size_t pat_len = entry_len;
            if (start[0] == '[') {
                size_t rpos = 0;
                while (rpos < entry_len && start[rpos] != ']') rpos++;
                if (rpos < entry_len) {
                    pat_len = rpos;
                    while (pat_len > 0 && pat[0] == '[') {
                        pat++;
                        pat_len--;
                    }
                }
            } else {
                size_t cpos = 0;
                while (cpos < entry_len && start[cpos] != ':') cpos++;
                pat_len = cpos;
            }
            while (pat_len > 0 && pat[0] == '.') {
                pat++;
                pat_len--;
            }
            if (pat_len > 0 && pat_len <= host_len) {
                if (host_len == pat_len && strncasecmp(host_start, pat, pat_len) == 0) return true;
                if (host_len > pat_len) {
                    size_t dot_idx = host_len - pat_len - 1;
                    if (dot_idx < host_len && host_start[dot_idx] == '.' &&
                        strncasecmp(host_start + dot_idx + 1, pat, pat_len) == 0) {
                        return true;
                    }
                }
            }
        }
        if (!comma) break;
        p = comma + 1;
    }
    return false;
}

static int hex_nibble(uint8_t byte) {
    if (byte >= '0' && byte <= '9') return byte - '0';
    if (byte >= 'a' && byte <= 'f') return byte - 'a' + 10;
    if (byte >= 'A' && byte <= 'F') return byte - 'A' + 10;
    return -1;
}

/* Percent-decodes credential fields; rejects %00 so embedded NUL cannot truncate auth. */
static bool percent_decode_no_nul(const char *input, char **out) {
    cg_buf buf = {0};
    size_t len = strlen(input);
    for (size_t i = 0; i < len;) {
        if (input[i] == '%' && i + 2 < len) {
            int hi = hex_nibble((uint8_t)input[i + 1]);
            int lo = hex_nibble((uint8_t)input[i + 2]);
            if (hi >= 0 && lo >= 0) {
                uint8_t decoded = (uint8_t)((hi << 4) | lo);
                if (decoded == 0) {
                    cg_buf_free(&buf);
                    return false;
                }
                cg_buf_putc(&buf, (char)decoded);
                i += 3;
                continue;
            }
        }
        cg_buf_putc(&buf, input[i]);
        i++;
    }
    *out = buf.data ? cg_buf_take(&buf) : cg_strdup("");
    return true;
}

/* Matches core/src/net_http1.rs::parse_env_proxy_value (HTTP proxies only). */
static bool parse_env_proxy(const char *raw, char **host, uint16_t *port, char **auth) {
    *host = NULL;
    *port = 0;
    *auth = NULL;
    if (!raw) return false;
    char *trimmed = cg_trim(raw);
    size_t len = strlen(trimmed);
    while (len > 0 && trimmed[len - 1] == '/') trimmed[--len] = '\0';
    if (len == 0) {
        free(trimmed);
        return false;
    }
    char *candidate = strstr(trimmed, "://") ? trimmed : cg_fmt("http://%s", trimmed);
    if (candidate != trimmed) free(trimmed);
    cg_url proxy_url = {0};
    cg_url_error parse_err = cg_url_parse(candidate, NULL, &proxy_url);
    free(candidate);
    if (parse_err != CG_URL_OK) {
        cg_url_clear(&proxy_url);
        return false;
    }
    if (!cg_url_scheme_is(&proxy_url, "http")) {
        cg_url_clear(&proxy_url);
        return false;
    }
    char *raw_host = cg_url_host_str(&proxy_url);
    if (!raw_host) {
        cg_url_clear(&proxy_url);
        return false;
    }
    const char *hs = NULL;
    size_t hl = 0;
    strip_brackets_slice(raw_host, strlen(raw_host), &hs, &hl);
    while (hl > 0 && is_ascii_ws(*hs)) {
        hs++;
        hl--;
    }
    while (hl > 0 && is_ascii_ws(hs[hl - 1])) hl--;
    if (hl == 0) {
        free(raw_host);
        cg_url_clear(&proxy_url);
        return false;
    }
    int parsed_port = cg_url_port_or_default(&proxy_url);
    if (parsed_port < 0 || parsed_port > 65535) parsed_port = 80;
    char *raw_user = cg_url_username(&proxy_url);
    char *raw_pass = cg_url_password(&proxy_url);
    char *decoded_auth = NULL;
    if ((raw_user && *raw_user != '\0') || raw_pass != NULL) {
        char *dec_user = NULL;
        char *dec_pass = NULL;
        bool ok = percent_decode_no_nul(raw_user ? raw_user : "", &dec_user) &&
                  percent_decode_no_nul(raw_pass ? raw_pass : "", &dec_pass);
        if (ok) decoded_auth = cg_fmt("%s:%s", dec_user, dec_pass);
        free(dec_user);
        free(dec_pass);
        if (!ok) {
            free(raw_user);
            free(raw_pass);
            free(raw_host);
            cg_url_clear(&proxy_url);
            return false;
        }
    }
    free(raw_user);
    free(raw_pass);
    *host = cg_strndup(hs, hl);
    *port = (uint16_t)parsed_port;
    *auth = decoded_auth;
    free(raw_host);
    cg_url_clear(&proxy_url);
    return true;
}

/* Matches core/src/net_http1.rs::env_proxy_for_url. */
static bool env_proxy_for_url(const char *url_text, char **host, uint16_t *port, char **auth) {
    *host = NULL;
    *port = 0;
    *auth = NULL;
    if (!url_text) return false;
    cg_url url = {0};
    if (cg_url_parse(url_text, NULL, &url) != CG_URL_OK) {
        cg_url_clear(&url);
        return false;
    }
    char *url_host = cg_url_host_str(&url);
    bool is_https = cg_url_scheme_is(&url, "https");
    cg_url_clear(&url);
    if (!url_host || *url_host == '\0') {
        free(url_host);
        return false;
    }
    const char *no_proxy = getenv("NO_PROXY");
    if (!no_proxy) no_proxy = getenv("no_proxy");
    if (no_proxy && *no_proxy != '\0' && host_matches_no_proxy(url_host, no_proxy)) {
        free(url_host);
        return false;
    }
    free(url_host);
    static const char *const https_vars[] = {"HTTPS_PROXY", "https_proxy", "ALL_PROXY", "all_proxy"};
    static const char *const http_vars[] = {"HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy"};
    const char *const *vars = is_https ? https_vars : http_vars;
    for (size_t i = 0; i < 4; i++) {
        const char *val = getenv(vars[i]);
        if (!val) continue;
        const char *p = val;
        while (*p && is_ascii_ws(*p)) p++;
        if (*p != '\0') return parse_env_proxy(val, host, port, auth);
    }
    return false;
}

/* Caller holds the lock; returns the closed connections' list for closing outside of it. */
static net_conn **pool_drain(cg_http *http, size_t *count) {
    net_conn **items = http->pool;
    *count = http->pool_len;
    http->pool = NULL;
    http->pool_len = http->pool_cap = 0;
    return items;
}

static void close_all(net_conn **items, size_t count) {
    for (size_t i = 0; i < count; i++) conn_close(items[i]);
    free(items);
}

cg_http *cg_http_new(const cg_host *host, const char *user_agent, uint64_t timeout_ms) {
    cg_http *http = cg_calloc(1, sizeof *http);
    http->host = host;
    cg_mutex_init(&http->lock);
    http->user_agent = cg_strdup(cg_or_empty(user_agent));
    http->timeout_ms = timeout_ms == 0 ? DEFAULT_TIMEOUT_MS
                                       : (timeout_ms > MAX_TIMEOUT_MS ? MAX_TIMEOUT_MS : timeout_ms);
    atomic_init(&http->resource_timeout_ms, 0);
    atomic_init(&http->allow_downgrade, false);
    atomic_init(&http->https_only, true);
    atomic_init(&http->http3, true);
    http->tls_cache = net_tls_cache_new();
    return http;
}

void cg_http_free(cg_http *http) {
    if (!http) return;
    size_t count;
    net_conn **idle = pool_drain(http, &count);
    close_all(idle, count);
    net_tls_cache_free(http->tls_cache);
    free(http->user_agent);
    for (size_t i = 0; i < http->cleartext_len; i++) free(http->cleartext[i].host);
    free(http->cleartext);
    cg_strs_free(&http->proxies_seen);
    cg_strs_free(&http->protocol_hosts);
    cg_strs_free(&http->protocol_names);
    cg_mutex_destroy(&http->lock);
    free(http);
}

void cg_http_set_user_agent(cg_http *http, const char *user_agent) {
    cg_lock(&http->lock);
    cg_replace(&http->user_agent, cg_strdup(cg_or_empty(user_agent)));
    cg_unlock(&http->lock);
}

char *cg_http_get_user_agent(cg_http *http) {
    cg_lock(&http->lock);
    char *user_agent = cg_strdup(http->user_agent);
    cg_unlock(&http->lock);
    return user_agent;
}

void cg_http_set_timeout(cg_http *http, uint64_t timeout_ms) {
    if (timeout_ms == 0) timeout_ms = DEFAULT_TIMEOUT_MS;
    else if (timeout_ms > MAX_TIMEOUT_MS) timeout_ms = MAX_TIMEOUT_MS;
    cg_lock(&http->lock);
    if (http->timeout_ms == timeout_ms) {
        cg_unlock(&http->lock);
        return;
    }
    /* Rust rebuilds its agents: new pools and cleared TLS session cache. */
    http->timeout_ms = timeout_ms;
    cg_strs_free(&http->proxies_seen);
    net_tls_cache_clear(http->tls_cache);
    size_t count;
    net_conn **idle = pool_drain(http, &count);
    cg_unlock(&http->lock);
    close_all(idle, count);
}

void cg_http_set_resource_timeout_ms(cg_http *http, uint64_t timeout_ms) {
    if (!http) return;
    if (timeout_ms > CG_NET_MAX_RESOURCE_TIMEOUT_MS) timeout_ms = CG_NET_MAX_RESOURCE_TIMEOUT_MS;
    atomic_store(&http->resource_timeout_ms, timeout_ms);
}

static uint64_t resource_timeout_ms(cg_http *http) {
    uint64_t configured = http ? atomic_load(&http->resource_timeout_ms) : 0;
    return configured == 0 ? CG_NET_MAX_RESOURCE_TIMEOUT_MS : configured;
}

void cg_http_set_allow_https_to_http_redirect(cg_http *http, bool allow) {
    atomic_store(&http->allow_downgrade, allow);
}

void cg_http_set_https_only(cg_http *http, bool enabled) { atomic_store(&http->https_only, enabled); }

void cg_http_set_http3(cg_http *http, bool enabled) { atomic_store(&http->http3, enabled); }

void cg_http_set_system_http(cg_http *http, bool enabled) { atomic_store(&http->http3, enabled); }

size_t cg_http_tls_resumed_count(cg_http *http) {
    return http ? net_tls_cache_resumed_count(http->tls_cache) : 0;
}

size_t cg_http_tls_cache_entries(cg_http *http) {
    return http ? net_tls_cache_entry_count(http->tls_cache) : 0;
}

/* ---- idle pool (ureq ConnectionPool) */

static net_conn *pool_take(cg_http *http, const char *key) {
    cg_lock(&http->lock);
    net_conn *found = NULL;
    for (size_t i = http->pool_len; i > 0; i--) {
        if (strcmp(http->pool[i - 1]->pool_key, key) == 0) {
            found = http->pool[i - 1];
            memmove(http->pool + i - 1, http->pool + i, (http->pool_len - i) * sizeof *http->pool);
            http->pool_len--;
            break;
        }
    }
    cg_unlock(&http->lock);
    return found;
}

static void pool_put(cg_http *http, net_conn *conn) {
    net_conn *evicted[2] = {NULL, NULL};
    cg_lock(&http->lock);
    if (http->pool_len == http->pool_cap) {
        http->pool_cap = http->pool_cap ? http->pool_cap * 2 : 8;
        http->pool = cg_realloc(http->pool, http->pool_cap * sizeof *http->pool);
    }
    http->pool[http->pool_len++] = conn;
    size_t same = 0, oldest_same = 0;
    for (size_t i = http->pool_len; i > 0; i--)
        if (strcmp(http->pool[i - 1]->pool_key, conn->pool_key) == 0) {
            same++;
            oldest_same = i - 1;
        }
    if (same > POOL_MAX_IDLE_PER_HOST) {
        evicted[0] = http->pool[oldest_same];
        memmove(http->pool + oldest_same, http->pool + oldest_same + 1,
                (http->pool_len - oldest_same - 1) * sizeof *http->pool);
        http->pool_len--;
    }
    if (http->pool_len > POOL_MAX_IDLE) {
        evicted[1] = http->pool[0];
        memmove(http->pool, http->pool + 1, (http->pool_len - 1) * sizeof *http->pool);
        http->pool_len--;
    }
    cg_unlock(&http->lock);
    conn_close(evicted[0]);
    conn_close(evicted[1]);
}

/* Stream::server_closed: an idle connection that has data or EOF pending was closed (or broken). */
static bool conn_server_closed(net_conn *conn) {
    if (conn->tls && net_tls_buffered(conn->tls)) return true;
    uint8_t byte;
    ssize_t peeked;
    do {
        peeked = recv(conn->fd, &byte, 1, MSG_PEEK | MSG_DONTWAIT);
    } while (peeked < 0 && errno == EINTR);
    return !(peeked < 0 && (errno == EAGAIN || errno == EWOULDBLOCK));
}

/* ---- cleartext policy */

/* net.rs check_cleartext. */
static bool check_cleartext(cg_http *http, const char *url_text, cg_net_error *err) {
    cg_url url;
    if (cg_url_parse(url_text, NULL, &url) != CG_URL_OK) return true;
    if (!cg_url_scheme_is(&url, "http")) {
        cg_url_clear(&url);
        return true;
    }
    char *raw_host = cg_url_host_str(&url);
    char *host = cg_lower(cg_or_empty(raw_host));
    free(raw_host);
    cg_url_clear(&url);
    int permitted = -1;
    cg_lock(&http->lock);
    for (size_t i = 0; i < http->cleartext_len; i++)
        if (strcmp(http->cleartext[i].host, host) == 0) permitted = http->cleartext[i].permitted;
    cg_unlock(&http->lock);
    if (permitted < 0) {
        /* No answer (no policy hook, hook error): fail closed, as the OS HTTP stacks do. */
        int answer = cg_host_cleartext_permitted(http->host, host);
        if (answer >= 0) {
            cg_lock(&http->lock);
            if (http->cleartext_len == http->cleartext_cap) {
                http->cleartext_cap = http->cleartext_cap ? http->cleartext_cap * 2 : 4;
                http->cleartext = cg_realloc(http->cleartext, http->cleartext_cap * sizeof *http->cleartext);
            }
            http->cleartext[http->cleartext_len].host = cg_strdup(host);
            http->cleartext[http->cleartext_len].permitted = answer == 1;
            http->cleartext_len++;
            cg_unlock(&http->lock);
        }
        permitted = answer == 1;
    }
    if (!permitted) {
        cg_net_error_set(err, CG_NET_INVALID_URL,
                         "Cleartext HTTP traffic to %s is not permitted by the app's network security policy", host);
        free(host);
        return false;
    }
    free(host);
    return true;
}

/* ---- routes: direct, host proxy or environment proxy (net.rs agent_for) */

typedef struct {
    bool download;
    uint64_t timeout_ms;
    bool proxy;      /* through an HTTP proxy */
    bool host_proxy; /* the host's proxy (else the environment's) */
    char *proxy_host;
    uint16_t proxy_port;
    char *proxy_auth;
    char *user_agent;
} net_route;

static void route_clear(net_route *route) {
    free(route->proxy_host);
    free(route->proxy_auth);
    free(route->user_agent);
    memset(route, 0, sizeof *route);
}

static void route_for(cg_http *http, bool download, const char *url, net_route *route) {
    memset(route, 0, sizeof *route);
    route->download = download;
    cg_http_proxy proxy = {0};
    bool found = cg_host_proxy_for_url(http->host, url, &proxy);
    char *env_host = NULL;
    uint16_t env_port = 0;
    char *env_auth = NULL;
    bool has_env_proxy = !found && env_proxy_for_url(url, &env_host, &env_port, &env_auth);
    cg_lock(&http->lock);
    route->timeout_ms = http->timeout_ms;
    if (download && route->timeout_ms < DOWNLOAD_MIN_TIMEOUT_MS) route->timeout_ms = DOWNLOAD_MIN_TIMEOUT_MS;
    route->user_agent = cg_strdup(http->user_agent);
    bool announce = false;
    if (found) {
        route->proxy = route->host_proxy = true;
        route->proxy_host = proxy.host;
        route->proxy_port = proxy.port;
        char *key = cg_fmt("%d|%s|%u", download ? 1 : 0, proxy.host, proxy.port);
        if (!cg_strs_contains(&http->proxies_seen, key)) {
            cg_strs_push(&http->proxies_seen, key);
            announce = true;
        } else {
            free(key);
        }
    } else if (has_env_proxy) {
        route->proxy = true;
        route->proxy_host = env_host;
        route->proxy_port = env_port;
        route->proxy_auth = env_auth;
    }
    cg_unlock(&http->lock);
    if (announce) cg_debug(http->host, "Using system HTTP proxy %s:%u", route->proxy_host, route->proxy_port);
}

/* ======================================================================================
 * connecting
 * ==================================================================================== */

/* TcpStream::connect_timeout. -1 with *io on failure. */
static int connect_timeout(const struct addrinfo *address, uint64_t timeout_ms, net_io_error *io) {
    int fd = socket(address->ai_family, SOCK_STREAM, 0);
    if (fd < 0) {
        net_io_errno(io, errno);
        return -1;
    }
    fcntl(fd, F_SETFD, FD_CLOEXEC);
#ifdef SO_NOSIGPIPE
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof one);
#endif
    int flags = fcntl(fd, F_GETFL, 0);
    fcntl(fd, F_SETFL, flags | O_NONBLOCK);
    int result = connect(fd, address->ai_addr, address->ai_addrlen);
    if (result != 0 && errno != EINPROGRESS && errno != EINTR) {
        net_io_errno(io, errno);
        close(fd);
        return -1;
    }
    if (result != 0) {
        uint64_t deadline = now_ms() + timeout_ms;
        for (;;) {
            uint64_t now = now_ms();
            if (now >= deadline) {
                net_io_set(io, NET_IO_TIMED_OUT, "connection timed out");
                close(fd);
                return -1;
            }
            uint64_t wait = deadline - now;
            struct pollfd poll_fd = {.fd = fd, .events = POLLOUT};
            int ready = poll(&poll_fd, 1, wait > INT32_MAX ? INT32_MAX : (int)wait);
            if (ready < 0) {
                if (errno == EINTR) continue;
                net_io_errno(io, errno);
                close(fd);
                return -1;
            }
            if (ready == 0) continue;
            int error = 0;
            socklen_t len = sizeof error;
            if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &len) != 0) error = errno;
            if (error != 0) {
                net_io_errno(io, error);
                close(fd);
                return -1;
            }
            if (poll_fd.revents & (POLLHUP | POLLERR)) {
                net_io_set(io, NET_IO_OTHER, "no error set after POLLHUP");
                close(fd);
                return -1;
            }
            break;
        }
    }
    fcntl(fd, F_SETFL, flags & ~O_NONBLOCK);
    return fd;
}

/* std to_socket_addrs (getaddrinfo, any family, stream sockets). NULL with *error. */
static struct addrinfo *resolve(const char *name, uint16_t port, char **error) {
    struct addrinfo hints = {0}, *result = NULL;
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;
    char service[8];
    snprintf(service, sizeof service, "%u", port);
    int status = getaddrinfo(name, service, &hints, &result);
    if (status != 0) {
        if (status == EAI_SYSTEM) *error = cg_io_message(errno);
        else *error = cg_fmt("failed to lookup address information: %s", gai_strerror(status));
        return NULL;
    }
    return result;
}

/* ---- responses (ureq Response) */

typedef struct {
    char *name;
    char *value; /* trimmed */
    bool valid;  /* ureq Header::value() is Some: UTF-8, visible ASCII, spaces and tabs only */
} raw_header;

typedef enum { BODY_LENGTH, BODY_CHUNKED, BODY_CLOSE } body_type;

typedef struct {
    cg_http *http;
    net_conn *conn; /* NULL once the body is done (connection pooled or closed) */
    uint16_t status;
    raw_header *headers;
    size_t header_count, header_cap;
    body_type body;
    uint64_t remaining;  /* BODY_LENGTH */
    bool has_content_length;
    uint64_t content_length;
    bool chunk_open;     /* BODY_CHUNKED: inside a chunk */
    uint64_t chunk_left; /* BODY_CHUNKED */
    bool finished;
    bool keep_alive;
} net_response;

static bool read_head(net_conn *conn, const char *method, const char *url_text, net_response *response,
                      net_io_error *io, cg_net_error *err);
static void response_free(net_response *response);
static void base64_put(cg_buf *out, const char *text);

/* ureq connect_host: socket to the target or the proxy, timeouts, CONNECT tunnel for HTTPS. */
static int connect_host(cg_http *http, const net_route *route, bool https, const char *url_text,
                        const char *hostname, uint16_t port, uint64_t deadline_ms, cg_net_error *err) {
    if (deadline_expired(deadline_ms, err)) return -1;
    char *netloc;
    char *name;
    uint16_t connect_port;
    if (route->proxy) {
        netloc = cg_fmt("%s:%u", route->host_proxy ? PROXY_PLACEHOLDER : route->proxy_host, route->proxy_port);
        name = cg_strdup(route->proxy_host);
        connect_port = route->proxy_port;
    } else {
        netloc = cg_fmt("%s:%u", hostname, port);
        /* IPv6 literals resolve without their brackets. */
        size_t len = strlen(hostname);
        if (len >= 2 && hostname[0] == '[' && hostname[len - 1] == ']') name = cg_strndup(hostname + 1, len - 2);
        else name = cg_strdup(hostname);
        connect_port = port;
    }
    char *detail = NULL;
    struct addrinfo *addresses = resolve(name, connect_port, &detail);
    free(name);
    if (!addresses) {
        char *message = cg_fmt("resolve dns name '%s'", netloc);
        transport_fail(err, UREQ_DNS, url_text, message, detail);
        free(message);
        free(detail);
        free(netloc);
        return -1;
    }
    free(netloc);
    if (deadline_expired(deadline_ms, err)) {
        freeaddrinfo(addresses);
        return -1;
    }
    bool multiple = addresses->ai_next != NULL;
    uint64_t connect_deadline = add_deadline_ms(now_ms(), route->timeout_ms);
    if (deadline_ms != 0 && deadline_ms < connect_deadline) connect_deadline = deadline_ms;
    net_io_error io = {0};
    int fd = -1;
    for (struct addrinfo *address = addresses; address; address = address->ai_next) {
        uint64_t now = now_ms();
        if (now >= connect_deadline) {
            bool overall = deadline_ms != 0 && now >= deadline_ms;
            net_io_set(&io, NET_IO_TIMED_OUT, "%s", overall ? RESOURCE_TIMEOUT_MESSAGE : "timed out reading response");
            freeaddrinfo(addresses);
            io_transport_fail(err, url_text, &io);
            net_io_clear(&io);
            return -1;
        }
        uint64_t timeout = connect_deadline - now;
        if (multiple) timeout /= 2;
        if (timeout == 0) timeout = 1;
        fd = connect_timeout(address, timeout, &io);
        if (fd >= 0) break;
    }
    freeaddrinfo(addresses);
    if (fd < 0) {
        if ((io.kind == NET_IO_TIMED_OUT || io.kind == NET_IO_WOULD_BLOCK) && deadline_ms != 0 &&
            now_ms() >= deadline_ms) {
            net_io_set(&io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
            io_transport_fail(err, url_text, &io);
        } else {
            transport_fail(err, UREQ_CONNECTION_FAILED, url_text, "Connect error", io.message ? io.message : "");
        }
        net_io_clear(&io);
        return -1;
    }
    if (!net_sock_apply_deadline(fd, route->timeout_ms, deadline_ms, &io)) {
        io_transport_fail(err, url_text, &io);
        net_io_clear(&io);
        close(fd);
        return -1;
    }
    net_io_clear(&io);
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
    if (route->proxy && https) {
        cg_buf connect_request = {0};
        cg_buf_printf(&connect_request,
                      "CONNECT %s:%u HTTP/1.1\r\nHost: %s:%u\r\nUser-Agent: " UREQ_USER_AGENT
                      "\r\nProxy-Connection: Keep-Alive\r\n",
                      hostname, port, hostname, port);
        if (route->proxy_auth) {
            cg_buf_puts(&connect_request, "Proxy-Authorization: Basic ");
            base64_put(&connect_request, route->proxy_auth);
            cg_buf_puts(&connect_request, "\r\n");
        }
        cg_buf_puts(&connect_request, "\r\n");
        bool sent = net_sock_send_all(fd, (const uint8_t *)connect_request.data, connect_request.len,
                                      route->timeout_ms, deadline_ms, &io);
        cg_buf_free(&connect_request);
        if (!sent) {
            io_transport_fail(err, url_text, &io);
            net_io_clear(&io);
            close(fd);
            return -1;
        }
        /* ureq reads the answer through its own buffer: bytes after the head are dropped. */
        net_conn tunnel = {
            .fd = fd, .buf = cg_malloc(CONN_BUFFER), .idle_timeout_ms = route->timeout_ms, .deadline_ms = deadline_ms};
        net_response response = {0};
        bool ok = read_head(&tunnel, "CONNECT", url_text, &response, &io, err);
        free(tunnel.buf);
        net_io_clear(&io);
        uint16_t status = response.status;
        response_free(&response);
        if (!ok) {
            close(fd);
            return -1;
        }
        if (deadline_expired(deadline_ms, err)) {
            close(fd);
            return -1;
        }
        if (status != 200) {
            transport_fail(err, (status == 401 || status == 407) ? UREQ_PROXY_UNAUTHORIZED : UREQ_PROXY_CONNECT,
                           url_text, NULL, NULL);
            close(fd);
            return -1;
        }
    }
    return fd;
}

/* ======================================================================================
 * reading (ureq DeadlineStream over a BufReader)
 * ==================================================================================== */

/* Raw read; a socket read timeout becomes ureq's "timed out reading response" or the overall
 * resource timeout error when the deadline has elapsed. */
static long conn_read_raw(net_conn *conn, uint8_t *buffer, size_t len, net_io_error *io) {
    long read = conn->tls ? net_tls_read(conn->tls, buffer, len, io)
                          : net_sock_recv(conn->fd, buffer, len, conn->idle_timeout_ms, conn->deadline_ms, io);
    if (read < 0 && (io->kind == NET_IO_WOULD_BLOCK || io->kind == NET_IO_TIMED_OUT)) {
        if (conn->deadline_ms != 0 && now_ms() >= conn->deadline_ms) {
            net_io_set(io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
        } else if (io->kind == NET_IO_WOULD_BLOCK) {
            net_io_set(io, NET_IO_TIMED_OUT, "timed out reading response");
        }
    }
    return read;
}

/* Buffered read: bytes, 0 at EOF, -1 on error. Large reads bypass the buffer. */
static long conn_read(net_conn *conn, uint8_t *buffer, size_t len, net_io_error *io) {
    if (conn->pos == conn->len) {
        if (len >= CONN_BUFFER) return conn_read_raw(conn, buffer, len, io);
        long read = conn_read_raw(conn, conn->buf, CONN_BUFFER, io);
        if (read <= 0) return read;
        conn->pos = 0;
        conn->len = (size_t)read;
    }
    size_t available = conn->len - conn->pos;
    size_t n = available < len ? available : len;
    memcpy(buffer, conn->buf + conn->pos, n);
    conn->pos += n;
    return (long)n;
}

/* More data can be read without waiting on the socket. */
static bool conn_buffered(net_conn *conn) {
    return conn->pos < conn->len || (conn->tls && net_tls_buffered(conn->tls));
}

/* One byte: 0..255, -1 at EOF, -2 on error. */
static int conn_byte(net_conn *conn, net_io_error *io) {
    uint8_t byte;
    long read = conn_read(conn, &byte, 1, io);
    if (read < 0) return -2;
    if (read == 0) return -1;
    return byte;
}

/* ureq read_next_line: a header line without its line end. */
static bool read_line_ex(net_conn *conn, const char *context, cg_buf *line, net_io_error *io, bool *eof_out) {
    if (eof_out) *eof_out = false;
    line->len = 0;
    if (line->data) line->data[0] = 0;
    size_t total = 0;
    bool newline = false;
    bool hit_eof = false;
    while (!newline && total < MAX_HEADER_SIZE + 1) {
        if (conn->deadline_ms != 0 && now_ms() >= conn->deadline_ms) {
            return net_io_set(io, NET_IO_TIMED_OUT, "Network Error: Error encountered in %s: %s", context,
                              RESOURCE_TIMEOUT_MESSAGE);
        }
        if (conn->pos == conn->len) {
            long read = conn_read_raw(conn, conn->buf, CONN_BUFFER, io);
            if (read < 0) {
                char *inner = io->message;
                io->message = cg_fmt("Network Error: Error encountered in %s: %s", context, inner ? inner : "");
                free(inner);
                return false;
            }
            if (read == 0) {
                hit_eof = true;
                break;
            }
            conn->pos = 0;
            conn->len = (size_t)read;
        }
        size_t available = conn->len - conn->pos;
        size_t limit = MAX_HEADER_SIZE + 1 - total;
        size_t n = available < limit ? available : limit;
        uint8_t *start = conn->buf + conn->pos;
        uint8_t *end = memchr(start, '\n', n);
        if (end) {
            n = (size_t)(end - start) + 1;
            newline = true;
        }
        cg_buf_put(line, start, n);
        conn->pos += n;
        total += n;
    }
    if (total == 0) {
        if (eof_out) *eof_out = hit_eof;
        return net_io_set(io, NET_IO_CONNECTION_ABORTED, "Unexpected EOF");
    }
    if (total > MAX_HEADER_SIZE)
        return net_io_set(io, NET_IO_OTHER, "header field longer than %d bytes", MAX_HEADER_SIZE);
    if (!newline) {
        if (eof_out) *eof_out = hit_eof;
        cg_buf text = {0};
        cg_buf_puts(&text, "Header field didn't end with \\n: [");
        for (size_t i = 0; i < line->len; i++) cg_buf_printf(&text, "%s%u", i ? ", " : "", (uint8_t)line->data[i]);
        cg_buf_putc(&text, ']');
        io->kind = NET_IO_INVALID_INPUT;
        cg_replace(&io->message, cg_buf_take(&text));
        return false;
    }
    line->len--;
    if (line->len > 0 && line->data[line->len - 1] == '\r') line->len--;
    line->data[line->len] = 0;
    return true;
}

static bool read_line(net_conn *conn, const char *context, cg_buf *line, net_io_error *io) {
    return read_line_ex(conn, context, line, io, NULL);
}

static bool is_tchar(uint8_t c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
           (c && strchr("!#$%&'*+-.^_`|~", c));
}

static bool is_field_char(uint8_t c) { return c == ' ' || c == '\t' || (c >= 0x21 && c <= 0x7E); }

/* ureq get_header: the first header with that name, if its value is valid. */
static const char *response_header(const net_response *response, const char *name) {
    for (size_t i = 0; i < response->header_count; i++)
        if (strcasecmp(response->headers[i].name, name) == 0)
            return response->headers[i].valid ? response->headers[i].value : NULL;
    return NULL;
}

static bool is_framing_header_line(const char *line, size_t len) {
    const char *colon = memchr(line, ':', len);
    if (!colon) return false;
    const char *start = line;
    const char *end = colon;
    while (start < end && (*start == ' ' || *start == '\t')) start++;
    while (end > start && (end[-1] == ' ' || end[-1] == '\t')) end--;
    size_t name_len = (size_t)(end - start);
    return (name_len == 14 && strncasecmp(start, "Content-Length", 14) == 0) ||
           (name_len == 17 && strncasecmp(start, "Transfer-Encoding", 17) == 0);
}

static bool parse_strict_u64(const char *s, size_t len, uint64_t *out) {
    const char *start = s;
    const char *end = s + len;
    while (start < end && (*start == ' ' || *start == '\t')) start++;
    while (end > start && (end[-1] == ' ' || end[-1] == '\t')) end--;
    if (start == end) return false;
    uint64_t val = 0;
    for (const char *p = start; p < end; p++) {
        if (*p < '0' || *p > '9') return false;
        uint64_t digit = (uint64_t)(*p - '0');
        if (val > (UINT64_MAX - digit) / 10) return false;
        val = val * 10 + digit;
    }
    *out = val;
    return true;
}

static const char *response_add_header(net_response *response, const char *line, size_t len, bool is_framing) {
    const char *colon = memchr(line, ':', len);
    if (!colon) return NULL;
    size_t index = (size_t)(colon - line);
    bool name_ok = index > 0;
    for (size_t i = 0; name_ok && i < index; i++) {
        if (!is_tchar((uint8_t)line[i])) name_ok = false;
    }
    if (!name_ok) return is_framing ? "invalid HTTP framing header name" : NULL;
    const char *vstart = colon + 1;
    const char *vend = line + len;
    while (vstart < vend && (*vstart == ' ' || *vstart == '\t')) vstart++;
    while (vend > vstart && (vend[-1] == ' ' || vend[-1] == '\t')) vend--;
    size_t vlen = (size_t)(vend - vstart);
    bool valid = cg_utf8_valid(vstart, vlen) && memchr(vstart, 0, vlen) == NULL;
    for (size_t i = 0; valid && i < vlen; i++) {
        if (!is_field_char((uint8_t)vstart[i])) valid = false;
    }
    if (!valid) return is_framing ? "invalid HTTP framing header value" : NULL;
    if (response->header_count == response->header_cap) {
        response->header_cap = response->header_cap ? response->header_cap * 2 : 16;
        response->headers = cg_realloc(response->headers, response->header_cap * sizeof *response->headers);
    }
    raw_header *header = &response->headers[response->header_count++];
    header->name = cg_strndup(line, index);
    header->value = cg_strndup(vstart, vlen);
    header->valid = true;
    return NULL;
}

static void response_clear_headers(net_response *response) {
    for (size_t i = 0; i < response->header_count; i++) {
        free(response->headers[i].name);
        free(response->headers[i].value);
    }
    free(response->headers);
    response->headers = NULL;
    response->header_count = 0;
    response->header_cap = 0;
}

static void response_free(net_response *response) {
    conn_close(response->conn);
    response_clear_headers(response);
    memset(response, 0, sizeof *response);
}

/* ureq parse_status_line; NULL or the error text (in `scratch`). */
static const char *parse_status_line(const char *line, uint16_t *status, bool *http10, char *scratch,
                                     size_t scratch_len) {
    for (const char *c = line; *c; c++)
        if ((uint8_t)*c >= 0x80) return "Status line not ASCII";
    const char *first = strchr(line, ' ');
    if (!first) return "Wrong number of tokens in status line";
    const char *second = strchr(first + 1, ' ');
    size_t version_len = (size_t)(first - line);
    size_t code_len = second ? (size_t)(second - first - 1) : strlen(first + 1);
    if (version_len < 5 || strncmp(line, "HTTP/", 5) != 0) return "HTTP version did not start with HTTP/";
    if (version_len != 8) return "HTTP version was wrong length";
    if (line[5] < '0' || line[5] > '9' || line[7] < '0' || line[7] > '9') return "HTTP version did not match format";
    if (code_len != 3) return "Status code was wrong length";
    const char *code = first + 1;
    const char *digits = code[0] == '+' ? code + 1 : code;
    size_t digit_count = (size_t)(code + 3 - digits);
    unsigned value = 0;
    bool valid = digit_count > 0;
    for (size_t i = 0; valid && i < digit_count; i++) {
        if (digits[i] < '0' || digits[i] > '9') valid = false;
        else value = value * 10 + (unsigned)(digits[i] - '0');
    }
    if (!valid) {
        snprintf(scratch, scratch_len, "unable to parse status as u16 (%.3s)", code);
        return scratch;
    }
    *status = (uint16_t)value;
    *http10 = strncasecmp(line, "HTTP/1.0", 8) == 0;
    return NULL;
}

/* Response::do_from_stream: status line and headers, body framing. On failure *err is the ureq
 * error and *io the underlying io error, when there is one (retry decisions). */
static bool read_head(net_conn *conn, const char *method, const char *url_text, net_response *response,
                      net_io_error *io, cg_net_error *err) {
    enum { MAX_INTERIM_RESPONSES = 16 };
    bool is_connect = strcasecmp(method, "CONNECT") == 0;
    cg_buf line = {0};
    bool http10 = false;
    for (int interim = 0;; interim++) {
        response_clear_headers(response);
        if (!read_line(conn, "the status line", &line, io)) {
            io_transport_fail(err, url_text, io);
            cg_buf_free(&line);
            return false;
        }
        char *status_line = cg_utf8_lossy((const uint8_t *)line.data, line.len);
        char scratch[64];
        const char *bad = parse_status_line(status_line, &response->status, &http10, scratch, sizeof scratch);
        free(status_line);
        if (bad) {
            transport_fail(err, UREQ_BAD_STATUS, url_text, bad, NULL);
            cg_buf_free(&line);
            return false;
        }
        bool last_was_framing = false;
        size_t header_lines = 0;
        for (;;) {
            if (!read_line(conn, "a header", &line, io)) {
                io_transport_fail(err, url_text, io);
                cg_buf_free(&line);
                return false;
            }
            if (line.len == 0) break;
            header_lines++;
            if (header_lines > MAX_HEADER_COUNT) {
                cg_buf_free(&line);
                char message[64];
                snprintf(message, sizeof message, "more than %d header fields in response", MAX_HEADER_COUNT);
                return transport_fail(err, UREQ_BAD_HEADER, url_text, message, NULL);
            }
            if (line.data[0] == ' ' || line.data[0] == '\t') {
                if (last_was_framing) {
                    cg_buf_free(&line);
                    return transport_fail(err, UREQ_BAD_HEADER, url_text, "folded framing header", NULL);
                }
                continue;
            }
            bool is_framing = !is_connect && is_framing_header_line(line.data, line.len);
            last_was_framing = is_framing;
            const char *bad_hdr = response_add_header(response, line.data, line.len, is_framing);
            if (bad_hdr) {
                cg_buf_free(&line);
                return transport_fail(err, UREQ_BAD_HEADER, url_text, bad_hdr, NULL);
            }
        }
        if (response->status >= 100 && response->status < 200 && response->status != 101) {
            response_clear_headers(response);
            if (interim >= MAX_INTERIM_RESPONSES) {
                cg_buf_free(&line);
                return transport_fail(err, UREQ_BAD_STATUS, url_text, "too many informational responses", NULL);
            }
            continue;
        }
        break;
    }
    cg_buf_free(&line);
    if (is_connect) {
        /* RFC 9110 section 9.3.6: a 2xx CONNECT reply transitions to a tunnel, ignoring body framing. */
        response->has_content_length = false;
        response->content_length = 0;
        response->keep_alive = false;
        response->body = BODY_LENGTH;
        response->remaining = 0;
        return true;
    }
    bool has_cl = false;
    uint64_t cl_val = 0;
    for (size_t i = 0; i < response->header_count; i++) {
        if (strcasecmp(response->headers[i].name, "content-length") != 0) continue;
        const char *p = response->headers[i].value;
        for (;;) {
            const char *comma = strchr(p, ',');
            size_t part_len = comma ? (size_t)(comma - p) : strlen(p);
            uint64_t parsed = 0;
            if (!parse_strict_u64(p, part_len, &parsed)) {
                return transport_fail(err, UREQ_BAD_HEADER, url_text, "invalid Content-Length header", NULL);
            }
            if (has_cl && parsed != cl_val) {
                return transport_fail(err, UREQ_BAD_HEADER, url_text, "conflicting Content-Length headers", NULL);
            }
            has_cl = true;
            cl_val = parsed;
            if (!comma) break;
            p = comma + 1;
        }
    }
    response->has_content_length = has_cl;
    response->content_length = cl_val;
    bool has_close = false;
    bool has_keep_alive = false;
    for (size_t i = 0; i < response->header_count; i++) {
        if (strcasecmp(response->headers[i].name, "connection") != 0) continue;
        const char *p = response->headers[i].value;
        for (;;) {
            const char *comma = strchr(p, ',');
            const char *start = p;
            const char *end = comma ? comma : p + strlen(p);
            while (start < end && (*start == ' ' || *start == '\t')) start++;
            while (end > start && (end[-1] == ' ' || end[-1] == '\t')) end--;
            size_t tok_len = (size_t)(end - start);
            if (tok_len == 5 && strncasecmp(start, "close", 5) == 0) has_close = true;
            else if (tok_len == 10 && strncasecmp(start, "keep-alive", 10) == 0) has_keep_alive = true;
            if (!comma) break;
            p = comma + 1;
        }
    }
    if (response->status >= 100 && response->status < 200) response->keep_alive = false;
    else if (has_close) response->keep_alive = false;
    else if (http10) response->keep_alive = has_keep_alive;
    else response->keep_alive = true;
    bool no_body = strcasecmp(method, "HEAD") == 0 || (response->status >= 100 && response->status < 200) ||
                   response->status == 204 || response->status == 304;
    const char *last_te = NULL;
    size_t last_te_len = 0;
    for (size_t i = 0; i < response->header_count; i++) {
        if (strcasecmp(response->headers[i].name, "transfer-encoding") != 0) continue;
        const char *p = response->headers[i].value;
        for (;;) {
            const char *comma = strchr(p, ',');
            const char *start = p;
            const char *end = comma ? comma : p + strlen(p);
            while (start < end && (*start == ' ' || *start == '\t')) start++;
            while (end > start && (end[-1] == ' ' || end[-1] == '\t')) end--;
            size_t tok_len = (size_t)(end - start);
            if (tok_len > 0) {
                last_te = start;
                last_te_len = tok_len;
            }
            if (!comma) break;
            p = comma + 1;
        }
    }
    bool is_chunked = !http10 && last_te != NULL && last_te_len == 7 && strncasecmp(last_te, "chunked", 7) == 0;
    if (no_body) {
        response->body = BODY_LENGTH;
        response->remaining = 0;
    } else if (is_chunked) {
        response->body = BODY_CHUNKED;
        response->has_content_length = false;
        response->content_length = 0;
    } else if (has_cl) {
        response->body = BODY_LENGTH;
        response->remaining = cl_val;
    } else {
        response->body = BODY_CLOSE;
        response->keep_alive = false;
    }
    return true;
}

/* The body is complete: the connection goes back to the pool (keep-alive) or is closed. */
static void response_done(net_response *response) {
    response->finished = true;
    net_conn *conn = response->conn;
    response->conn = NULL;
    if (!conn) return;
    bool expired = conn->deadline_ms != 0 && now_ms() >= conn->deadline_ms;
    if (response->keep_alive && conn->pool_key && response->http && !expired) {
        conn_set_deadline(conn, conn->idle_timeout_ms, 0);
        pool_put(response->http, conn);
    } else {
        conn_close(conn);
    }
}

static long chunk_error(net_io_error *io) {
    net_io_set(io, NET_IO_INVALID_INPUT, "Error while decoding chunks");
    return -1;
}

/* ureq chunked Decoder. */
static long read_chunked(net_response *response, uint8_t *buffer, size_t len, net_io_error *io) {
    enum { MAX_CHUNK_LINE_BYTES = 8192 };
    net_conn *conn = response->conn;
    if (conn->deadline_ms != 0 && now_ms() >= conn->deadline_ms) {
        net_io_set(io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
        return -1;
    }
    if (!response->chunk_open) {
        cg_buf size_text = {0};
        bool extension = false;
        size_t line_bytes = 0;
        for (;;) {
            if (conn->deadline_ms != 0 && now_ms() >= conn->deadline_ms) {
                cg_buf_free(&size_text);
                net_io_set(io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
                return -1;
            }
            int byte = conn_byte(conn, io);
            if (byte < 0) {
                cg_buf_free(&size_text);
                return byte == -2 ? -1 : chunk_error(io);
            }
            if (byte == '\r') break;
            if (++line_bytes > MAX_CHUNK_LINE_BYTES) {
                cg_buf_free(&size_text);
                return chunk_error(io);
            }
            if (byte == ';') {
                extension = true;
                break;
            }
            cg_buf_putc(&size_text, (char)byte);
        }
        if (extension) {
            for (;;) {
                if (conn->deadline_ms != 0 && now_ms() >= conn->deadline_ms) {
                    cg_buf_free(&size_text);
                    net_io_set(io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
                    return -1;
                }
                int byte = conn_byte(conn, io);
                if (byte < 0) {
                    cg_buf_free(&size_text);
                    return byte == -2 ? -1 : chunk_error(io);
                }
                if (byte == '\r') break;
                if (++line_bytes > MAX_CHUNK_LINE_BYTES) {
                    cg_buf_free(&size_text);
                    return chunk_error(io);
                }
            }
        }
        if (conn->deadline_ms != 0 && now_ms() >= conn->deadline_ms) {
            cg_buf_free(&size_text);
            net_io_set(io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
            return -1;
        }
        net_io_error ignored = {0};
        int line_feed = conn_byte(conn, &ignored);
        if (line_feed == -2 && ignored.kind == NET_IO_TIMED_OUT) {
            cg_buf_free(&size_text);
            *io = ignored;
            return -1;
        }
        net_io_clear(&ignored);
        bool utf8 = cg_utf8_valid(size_text.data ? size_text.data : "", size_text.len);
        char *trimmed = cg_trim(size_text.data ? size_text.data : "");
        cg_buf_free(&size_text);
        const char *digits = trimmed[0] == '+' ? trimmed + 1 : trimmed;
        bool valid = utf8 && *digits && line_feed == '\n';
        uint64_t size = 0;
        for (const char *c = digits; valid && *c; c++) {
            int digit = (*c >= '0' && *c <= '9')   ? *c - '0'
                        : (*c >= 'a' && *c <= 'f') ? *c - 'a' + 10
                        : (*c >= 'A' && *c <= 'F') ? *c - 'A' + 10
                                                   : -1;
            if (digit < 0 || size > (UINT64_MAX >> 4)) valid = false;
            else size = size * 16 + (uint64_t)digit;
        }
        free(trimmed);
        if (!valid) return chunk_error(io);
        if (size == 0) {
            /* Consume bounded trailer lines until the terminating blank line before pooling. */
            cg_buf trailer = {0};
            size_t trailer_count = 0;
            for (;;) {
                if (conn->deadline_ms != 0 && now_ms() >= conn->deadline_ms) {
                    cg_buf_free(&trailer);
                    response->finished = true;
                    conn_close(response->conn);
                    response->conn = NULL;
                    net_io_set(io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
                    return -1;
                }
                bool trailer_eof = false;
                if (!read_line_ex(conn, "chunk trailers", &trailer, io, &trailer_eof)) {
                    cg_buf_free(&trailer);
                    response->finished = true;
                    conn_close(response->conn);
                    response->conn = NULL;
                    if (trailer_eof) net_io_set(io, NET_IO_UNEXPECTED_EOF, "unexpected EOF in chunked trailers");
                    return -1;
                }
                if (trailer.len == 0) break;
                if (++trailer_count > MAX_HEADER_COUNT) {
                    cg_buf_free(&trailer);
                    response->finished = true;
                    conn_close(response->conn);
                    response->conn = NULL;
                    net_io_set(io, NET_IO_INVALID_DATA, "Too many HTTP trailer headers");
                    return -1;
                }
            }
            cg_buf_free(&trailer);
            response_done(response);
            return 0;
        }
        response->chunk_open = true;
        response->chunk_left = size;
    }
    if (conn->deadline_ms != 0 && now_ms() >= conn->deadline_ms) {
        net_io_set(io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
        return -1;
    }
    size_t want = len < response->chunk_left ? len : (size_t)response->chunk_left;
    long read = conn_read(conn, buffer, want, io);
    if (read < 0) return -1;
    if (conn->deadline_ms != 0 && now_ms() >= conn->deadline_ms) {
        net_io_set(io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
        return -1;
    }
    if (read == 0) {
        response->finished = true;
        conn_close(response->conn);
        response->conn = NULL;
        net_io_set(io, NET_IO_UNEXPECTED_EOF, "Unexpected EOF inside chunk body");
        return -1;
    }
    response->chunk_left -= (uint64_t)read;
    if (response->chunk_left == 0) {
        if (conn->deadline_ms != 0 && now_ms() >= conn->deadline_ms) {
            net_io_set(io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
            return -1;
        }
        net_io_error ignored = {0};
        int cr = conn_byte(conn, &ignored);
        if (cr == -2 && ignored.kind == NET_IO_TIMED_OUT) {
            *io = ignored;
            return -1;
        }
        if (cr == '\r' && conn->deadline_ms != 0 && now_ms() >= conn->deadline_ms) {
            net_io_clear(&ignored);
            net_io_set(io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
            return -1;
        }
        int lf = cr == '\r' ? conn_byte(conn, &ignored) : -1;
        if (lf == -2 && ignored.kind == NET_IO_TIMED_OUT) {
            *io = ignored;
            return -1;
        }
        net_io_clear(&ignored);
        if (cr == -1 || lf == -1) {
            response->finished = true;
            conn_close(response->conn);
            response->conn = NULL;
            net_io_set(io, NET_IO_UNEXPECTED_EOF, "Unexpected EOF after chunk body");
            return -1;
        }
        if (cr != '\r' || lf != '\n') return chunk_error(io);
        response->chunk_open = false;
    }
    return read;
}

/* Body read: bytes, 0 at the end, -1 with *io. */
static long response_read(net_response *response, uint8_t *buffer, size_t len, net_io_error *io) {
    if (response->finished || !response->conn || len == 0) return 0;
    switch (response->body) {
    case BODY_LENGTH: {
        if (response->remaining == 0) {
            response_done(response);
            return 0;
        }
        size_t want = len < response->remaining ? len : (size_t)response->remaining;
        long read = conn_read(response->conn, buffer, want, io);
        if (read < 0) return -1;
        if (read == 0) {
            net_io_set(io, NET_IO_UNEXPECTED_EOF, "response body closed before all bytes were read");
            return -1;
        }
        response->remaining -= (uint64_t)read;
        if (response->remaining == 0) response_done(response);
        return read;
    }
    case BODY_CHUNKED:
        return read_chunked(response, buffer, len, io);
    case BODY_CLOSE: {
        long read = conn_read(response->conn, buffer, len, io);
        if (read == 0) response_done(response);
        return read;
    }
    }
    return 0;
}

/* ======================================================================================
 * requests (ureq Request::call / send_bytes, one hop)
 * ==================================================================================== */

typedef struct {
    char *name;
    char *value;
} req_header;

typedef struct {
    req_header *items;
    size_t len, cap;
} req_headers;

static void headers_free(req_headers *headers) {
    for (size_t i = 0; i < headers->len; i++) {
        free(headers->items[i].name);
        free(headers->items[i].value);
    }
    free(headers->items);
    memset(headers, 0, sizeof *headers);
}

static void headers_push(req_headers *headers, const char *name, const char *value) {
    if (headers->len == headers->cap) {
        headers->cap = headers->cap ? headers->cap * 2 : 8;
        headers->items = cg_realloc(headers->items, headers->cap * sizeof *headers->items);
    }
    headers->items[headers->len].name = cg_strdup(name);
    headers->items[headers->len].value = cg_strdup(value);
    headers->len++;
}

/* Request::set (header::add_header): replaces headers of the exact same name, except x-*. */
static void headers_set(req_headers *headers, const char *name, const char *value) {
    if (strncmp(name, "x-", 2) != 0 && strncmp(name, "X-", 2) != 0) {
        size_t kept = 0;
        for (size_t i = 0; i < headers->len; i++) {
            if (strcmp(headers->items[i].name, name) == 0) {
                free(headers->items[i].name);
                free(headers->items[i].value);
            } else {
                headers->items[kept++] = headers->items[i];
            }
        }
        headers->len = kept;
    }
    headers_push(headers, name, value);
}

/* has_header: the first header of that name has a valid value. */
static bool headers_has(const req_headers *headers, const char *name) {
    for (size_t i = 0; i < headers->len; i++)
        if (strcasecmp(headers->items[i].name, name) == 0) {
            for (const char *c = headers->items[i].value; *c; c++)
                if (!is_field_char((uint8_t)*c)) return false;
            return true;
        }
    return false;
}

static bool header_valid(const req_header *header) {
    if (!*header->name) return false;
    for (const char *c = header->name; *c; c++)
        if (!is_tchar((uint8_t)*c)) return false;
    for (const char *c = header->value; *c; c++)
        if (!is_field_char((uint8_t)*c)) return false;
    return true;
}

static void base64_put(cg_buf *out, const char *text) {
    static const char alphabet[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    const unsigned char *in = (const unsigned char *)text;
    size_t len = strlen(text);
    for (size_t i = 0; i < len; i += 3) {
        uint32_t chunk = (uint32_t)in[i] << 16 | (i + 1 < len ? (uint32_t)in[i + 1] << 8 : 0) |
                         (i + 2 < len ? in[i + 2] : 0);
        cg_buf_putc(out, alphabet[(chunk >> 18) & 63]);
        cg_buf_putc(out, alphabet[(chunk >> 12) & 63]);
        cg_buf_putc(out, i + 1 < len ? alphabet[(chunk >> 6) & 63] : '=');
        cg_buf_putc(out, i + 2 < len ? alphabet[chunk & 63] : '=');
    }
}

static bool idempotent(const char *method) {
    static const char *const methods[] = {"DELETE", "GET", "HEAD", "OPTIONS", "PUT", "TRACE"};
    for (size_t i = 0; i < sizeof methods / sizeof *methods; i++)
        if (strcmp(method, methods[i]) == 0) return true;
    return false;
}

static bool conn_write(net_conn *conn, const uint8_t *data, size_t len, net_io_error *io) {
    bool ok = conn->tls ? net_tls_write_all(conn->tls, data, len, io)
                        : net_sock_send_all(conn->fd, data, len, conn->idle_timeout_ms, conn->deadline_ms, io);
    if (!ok && (io->kind == NET_IO_WOULD_BLOCK || io->kind == NET_IO_TIMED_OUT) && conn->deadline_ms != 0 &&
        now_ms() >= conn->deadline_ms) {
        net_io_set(io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
    }
    return ok;
}

/* A new connection (ureq connect_http / connect_https). */
static net_conn *open_connection(cg_http *http, const net_route *route, bool https, const char *url_text,
                                 const char *hostname, uint16_t port, const char *pool_key, uint64_t deadline_ms,
                                 cg_net_error *err) {
    int fd = connect_host(http, route, https, url_text, hostname, port, deadline_ms, err);
    if (fd < 0) return NULL;
    net_conn *conn = cg_calloc(1, sizeof *conn);
    conn->fd = fd;
    conn->buf = cg_malloc(CONN_BUFFER);
    conn->idle_timeout_ms = route->timeout_ms;
    conn->deadline_ms = deadline_ms;
    if (https) {
        net_io_error io = {0};
        conn->tls = net_tls_connect(fd, http->host, hostname, port, http->tls_cache, route->timeout_ms, deadline_ms,
                                    &io);
        if (!conn->tls) {
            io_transport_fail(err, url_text, &io);
            net_io_clear(&io);
            conn_close(conn);
            return NULL;
        }
    }
    conn->pool_key = cg_strdup(pool_key);
    return conn;
}

/* One request without redirects. On success *response holds the head and the connection. */
static bool request_once(cg_http *http, const net_route *route, const char *method, const char *url_text,
                         const cg_net_header *extra, size_t extra_count, const uint8_t *body, size_t body_len,
                         uint64_t deadline_ms, net_response *response, cg_net_error *err) {
    /* Request::set: the client's User-Agent, then the caller's headers. */
    req_headers headers = {0};
    headers_set(&headers, "User-Agent", route->user_agent);
    for (size_t i = 0; i < extra_count; i++) headers_set(&headers, extra[i].name, extra[i].value);
    for (size_t i = 0; i < headers.len; i++) {
        if (!header_valid(&headers.items[i])) {
            char *line = cg_fmt("invalid header '%s: %s'", headers.items[i].name, headers.items[i].value);
            transport_fail(err, UREQ_BAD_HEADER, NULL, line, NULL);
            free(line);
            headers_free(&headers);
            return false;
        }
    }
    cg_url url;
    cg_url_error parse_error = cg_url_parse(url_text, NULL, &url);
    if (parse_error == CG_URL_OK && url.host == CG_URL_HOST_NONE) {
        cg_url_clear(&url);
        parse_error = CG_URL_EMPTY_HOST;
    }
    if (parse_error != CG_URL_OK) {
        char *message = cg_fmt("failed to parse URL: %s", cg_url_error_name(parse_error));
        transport_fail(err, UREQ_INVALID_URL, NULL, message, cg_url_error_text(parse_error));
        free(message);
        headers_free(&headers);
        return false;
    }
    const char *shown_url = url.serialization;
    /* Unit::new: Content-Length for a sized body, Basic auth from the URL userinfo. */
    if (body && !headers_has(&headers, "content-length") && !headers_has(&headers, "transfer-encoding")) {
        char length[32];
        snprintf(length, sizeof length, "%zu", body_len);
        headers_push(&headers, "Content-Length", length);
    }
    char *username = cg_url_username(&url);
    char *password = cg_url_password(&url);
    if ((*username || (password && *password)) && !headers_has(&headers, "authorization")) {
        char *credentials = cg_fmt("%s:%s", username, password ? password : "");
        cg_buf value = {0};
        cg_buf_puts(&value, "Basic ");
        base64_put(&value, credentials);
        headers_push(&headers, "Authorization", value.data);
        cg_buf_free(&value);
        free(credentials);
    }
    free(username);
    free(password);
    bool https = cg_url_scheme_is(&url, "https");
    if (!https && !cg_url_scheme_is(&url, "http")) {
        char *scheme = cg_url_scheme(&url);
        char *message = cg_fmt("unknown scheme '%s'", scheme);
        transport_fail(err, UREQ_UNKNOWN_SCHEME, shown_url, message, NULL);
        free(message);
        free(scheme);
        cg_url_clear(&url);
        headers_free(&headers);
        return false;
    }
    if (route->proxy && !https && route->proxy_auth && !headers_has(&headers, "proxy-authorization")) {
        cg_buf value = {0};
        cg_buf_puts(&value, "Basic ");
        base64_put(&value, route->proxy_auth);
        headers_push(&headers, "Proxy-Authorization", value.data);
        cg_buf_free(&value);
    }
    char *hostname = cg_url_host_str(&url);
    uint16_t port = (uint16_t)cg_url_port_or_default(&url);
    /* send_prelude */
    char *path = cg_url_path(&url);
    char *query = cg_url_query(&url);
    cg_buf prelude = {0};
    cg_buf_printf(&prelude, "%s ", method);
    if (route->proxy) {
        /* HTTP proxies take the absolute form (CONNECT tunnels too, as ureq does). */
        cg_buf_printf(&prelude, "%s://%s", https ? "https" : "http", hostname);
        if (url.port >= 0) cg_buf_printf(&prelude, ":%d", url.port);
    }
    cg_buf_puts(&prelude, path);
    if (query && *query) cg_buf_printf(&prelude, "?%s", query);
    cg_buf_puts(&prelude, " HTTP/1.1\r\n");
    if (!headers_has(&headers, "host")) {
        if (url.port >= 0) cg_buf_printf(&prelude, "Host: %s:%d\r\n", hostname, url.port);
        else cg_buf_printf(&prelude, "Host: %s\r\n", hostname);
    }
    if (!headers_has(&headers, "user-agent")) cg_buf_puts(&prelude, "User-Agent: " UREQ_USER_AGENT "\r\n");
    if (!headers_has(&headers, "accept")) cg_buf_puts(&prelude, "Accept: */*\r\n");
    for (size_t i = 0; i < headers.len; i++) {
        char *value = cg_trim(headers.items[i].value);
        cg_buf_printf(&prelude, "%s: %s\r\n", headers.items[i].name, value);
        free(value);
    }
    cg_buf_puts(&prelude, "\r\n");
    free(path);
    free(query);
    headers_free(&headers);

    /* ureq pools direct connections only (its proxied pool keys never match). */
    char *pool_key = route->proxy ? NULL
                                  : cg_fmt("%d|%s|%s|%u", route->download ? 1 : 0, https ? "https" : "http",
                                           hostname, port);
    bool retryable = idempotent(method) && (!body || body_len == 0);
    bool use_pooled = pool_key != NULL;
    bool ok = false;
    for (;;) {
        if (deadline_expired(deadline_ms, err)) break;
        net_conn *conn = NULL;
        bool recycled = false;
        while (use_pooled && (conn = pool_take(http, pool_key))) {
            if (!conn_server_closed(conn)) {
                recycled = true;
                break;
            }
            conn_close(conn);
            conn = NULL;
        }
        if (!conn) conn = open_connection(http, route, https, shown_url, hostname, port, pool_key, deadline_ms, err);
        if (!conn) break;
        conn_set_deadline(conn, route->timeout_ms, deadline_ms);
        net_io_error io = {0};
        bool sent = conn_write(conn, (const uint8_t *)prelude.data, prelude.len, &io);
        if (!sent && recycled) {
            bool expired = deadline_ms != 0 && now_ms() >= deadline_ms;
            /* The server closed the idle connection: once more on a new one unless out of time. */
            if (expired) {
                net_io_clear(&io);
                conn_close(conn);
                cg_net_error_set(err, CG_NET_TIMEOUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
                break;
            }
            net_io_clear(&io);
            conn_close(conn);
            use_pooled = false;
            continue;
        }
        if (sent && body && body_len > 0) sent = conn_write(conn, body, body_len, &io);
        if (!sent) {
            io_transport_fail(err, shown_url, &io);
            net_io_clear(&io);
            conn_close(conn);
            break;
        }
        memset(response, 0, sizeof *response);
        if (!read_head(conn, method, shown_url, response, &io, err)) {
            bool closed =
                io.message && (io.kind == NET_IO_CONNECTION_ABORTED || io.kind == NET_IO_CONNECTION_RESET);
            net_io_clear(&io);
            response_free(response);
            conn_close(conn);
            if (closed && retryable && recycled) {
                if (deadline_expired(deadline_ms, err)) break;
                cg_net_error_clear(err);
                use_pooled = false;
                continue;
            }
            break;
        }
        net_io_clear(&io);
        response->http = http;
        response->conn = conn;
        if (response->body == BODY_LENGTH && response->remaining == 0) response_done(response);
        ok = true;
        break;
    }
    free(pool_key);
    free(hostname);
    cg_buf_free(&prelude);
    cg_url_clear(&url);
    return ok;
}

/* ======================================================================================
 * host HTTP/3 transport hook ("httpRequest"): hybrid policy delegates single-stream HTTPS
 * downloads to the host network stack while keeping multi-file manifests on HTTP/1.1.
 * ==================================================================================== */

#define OWN_PROTOCOL "http/1.1"
#define HOST_HTTP_HOOK "httpRequest"

static uint64_t timeout_for(cg_http *http, bool download) {
    cg_lock(&http->lock);
    uint64_t timeout_ms = http->timeout_ms;
    cg_unlock(&http->lock);
    if (download && timeout_ms < DOWNLOAD_MIN_TIMEOUT_MS) timeout_ms = DOWNLOAD_MIN_TIMEOUT_MS;
    return timeout_ms;
}

static bool host_transport_url(const char *url_text) {
    cg_url url;
    if (cg_url_parse(url_text, NULL, &url) != CG_URL_OK) return false;
    bool web = cg_url_scheme_is(&url, "http") || cg_url_scheme_is(&url, "https");
    char *host = cg_url_host_str(&url);
    bool has_host = host && *host;
    free(host);
    cg_url_clear(&url);
    return web && has_host;
}

static void note_protocol(cg_http *http, const char *url_text, const char *protocol) {
    if (!protocol || !*protocol) return;
    char *host = NULL;
    cg_url url;
    if (cg_url_parse(url_text, NULL, &url) == CG_URL_OK) {
        char *raw = cg_url_host_str(&url);
        if (raw) host = cg_lower(raw);
        free(raw);
        cg_url_clear(&url);
    }
    if (!host) host = cg_strdup("");
    bool changed = true;
    size_t index = 0;
    cg_lock(&http->lock);
    while (index < http->protocol_hosts.len && strcmp(http->protocol_hosts.items[index], host) != 0) index++;
    if (index == http->protocol_hosts.len) {
        cg_strs_push_copy(&http->protocol_hosts, host);
        cg_strs_push_copy(&http->protocol_names, protocol);
    } else if (strcmp(http->protocol_names.items[index], protocol) == 0) {
        changed = false;
    } else {
        cg_replace(&http->protocol_names.items[index], cg_strdup(protocol));
    }
    cg_unlock(&http->lock);
    if (changed) cg_debug(http->host, "System HTTP transport: %s with %s", protocol, host);
    free(host);
}

static cg_net_error_kind transport_error_kind(const char *kind) {
    if (!kind) return CG_NET_NETWORK;
    if (strcmp(kind, "timeout") == 0) return CG_NET_TIMEOUT;
    if (strcmp(kind, "tls") == 0) return CG_NET_TLS;
    if (strcmp(kind, "invalid_url") == 0) return CG_NET_INVALID_URL;
    if (strcmp(kind, "io") == 0) return CG_NET_IO;
    return CG_NET_NETWORK;
}

/* net.rs normalize_headers: lower-case names, each with the first value of that name. */
static void normalize_headers(const cg_http_event *event, cg_net_headers *out) {
    for (size_t i = 0; i < event->header_count; i++) {
        const char *value = "";
        for (size_t j = 0; j < event->header_count; j++)
            if (strcasecmp(event->names[j], event->names[i]) == 0) {
                value = event->values[j];
                break;
            }
        char *name = cg_lower(event->names[i]);
        cg_net_headers_push(out, name, value);
        free(name);
    }
}

static bool headers_gzip(const cg_net_headers *headers) {
    const char *encoding = cg_net_headers_get(headers, "Content-Encoding");
    if (!encoding) return false;
    char *trimmed = cg_trim(encoding);
    bool gzip = strcasecmp(trimmed, "gzip") == 0 || strcasecmp(trimmed, "x-gzip") == 0;
    free(trimmed);
    return gzip;
}

static void strip_content_coding(cg_net_headers *headers) {
    size_t kept = 0;
    for (size_t i = 0; i < headers->len; i++) {
        cg_net_header_own *header = &headers->items[i];
        if (strcasecmp(header->name, "Content-Encoding") == 0 || strcasecmp(header->name, "Content-Length") == 0) {
            free(header->name);
            free(header->value);
        } else {
            headers->items[kept++] = *header;
        }
    }
    headers->len = kept;
}

typedef enum { HOP_ERROR = 0, HOP_UNAVAILABLE, HOP_REDIRECT, HOP_FINAL } hop_result;

typedef struct {
    const char *body_path;
    uint64_t deadline_ms;
    cg_net_stream_handler handler;
    void *context;
    bool have_head;
    cg_net_stream_head head;
    bool redirect;
    uint16_t redirect_status;
    char *location;
    bool failed;
    cg_net_error failure;
} hop_state;

static bool hop_violation(hop_state *s, const char *problem) {
    s->failed = true;
    return cg_net_error_set(&s->failure, CG_NET_NETWORK, "Invalid response from the system HTTP transport: %s",
                            problem);
}

static bool hop_sink(void *context, const cg_http_event *event) {
    hop_state *s = context;
    if (deadline_expired(s->deadline_ms, &s->failure)) {
        s->failed = true;
        return false;
    }
    cg_net_stream stream;
    switch (event->kind) {
    case CG_HTTP_EVENT_HEAD: {
        if (s->have_head) return hop_violation(s, "second response head");
        cg_net_headers headers = {0};
        normalize_headers(event, &headers);
        const char *location = cg_net_headers_get(&headers, "location");
        /* The engine follows redirects itself: no body needed. */
        if (location && event->status >= 300 && event->status < 400 && event->status != 304) {
            s->redirect = true;
            s->redirect_status = event->status;
            s->location = cg_strdup(location);
            cg_net_headers_clear(&headers);
            return false;
        }
        memset(&s->head, 0, sizeof s->head);
        s->head.status = event->status;
        const char *length = cg_net_headers_get(&headers, "content-length");
        if (length) {
            char *trimmed = cg_trim(length);
            s->head.has_content_length = cg_parse_u64(trimmed, &s->head.content_length);
            free(trimmed);
        }
        s->head.headers = headers;
        s->head.body_in_file = s->body_path != NULL;
        s->have_head = true;
        stream = (cg_net_stream){.kind = CG_NET_STREAM_HEAD, .head = &s->head};
        break;
    }
    case CG_HTTP_EVENT_DATA:
        if (!s->have_head) return hop_violation(s, "body before the response head");
        stream = (cg_net_stream){.kind = CG_NET_STREAM_CHUNK, .data = event->data, .len = event->len};
        break;
    case CG_HTTP_EVENT_WRITTEN:
        if (!s->have_head) return hop_violation(s, "body before the response head");
        stream = (cg_net_stream){.kind = CG_NET_STREAM_WRITTEN, .written = event->written};
        break;
    default:
        return hop_violation(s, "unknown event");
    }
    if (s->handler(s->context, &stream, &s->failure)) return true;
    s->failed = true;
    return false;
}

/* net.rs host_hop: one hop through the host transport (CapgoHostCallbacks.http_request). */
static hop_result host_hop(cg_http *http, bool download, bool use_host_http3, const char *method, const char *url,
                           const cg_net_header *headers, size_t header_count, const uint8_t *body, size_t body_len,
                           const char *body_path, uint64_t deadline_ms, cg_net_stream_handler handler, void *context,
                           cg_net_stream_head *head_out, uint16_t *status_out, char **location_out,
                           cg_net_error *err) {
    if (!use_host_http3 || !atomic_load(&http->http3) || !host_transport_url(url)) return HOP_UNAVAILABLE;
    if (!http->host || !http->host->cb.http_request) return HOP_UNAVAILABLE;
    uint64_t hop_timeout_ms = timeout_for(http, download);
    if (deadline_ms != 0) {
        uint64_t now = now_ms();
        if (now >= deadline_ms) {
            cg_net_error_set(err, CG_NET_TIMEOUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
            return HOP_ERROR;
        }
        uint64_t remaining = deadline_ms - now;
        if (remaining < hop_timeout_ms) hop_timeout_ms = remaining;
    }
    if (hop_timeout_ms == 0) hop_timeout_ms = 1;
    char *user_agent = cg_http_get_user_agent(http);
    cj *list = cj_arrv(cj_arrv(cj_str("User-Agent"), cj_str_own(user_agent), CJ_END), CJ_END);
    bool has_accept = false;
    for (size_t i = 0; i < header_count; i++) {
        cj_push(list, cj_arrv(cj_str(headers[i].name), cj_str(headers[i].value), CJ_END));
        if (strcasecmp(headers[i].name, "Accept") == 0) has_accept = true;
    }
    if (!has_accept) cj_push(list, cj_arrv(cj_str("Accept"), cj_str("*/*"), CJ_END));
    char *headers_json = cj_print(list);
    cj_free(list);
    hop_state s = {.body_path = body_path,
                   .deadline_ms = deadline_ms,
                   .handler = handler,
                   .context = context,
                   .failure = CG_NET_ERROR_INIT};
    cg_http_transport_outcome outcome;
    cg_host_http_request(http->host, method, url, headers_json, body, body_len, hop_timeout_ms, body_path, hop_sink,
                         &s, &outcome);
    free(headers_json);
    hop_result result = HOP_ERROR;
    if (s.failed) {
        cg_net_error_set_own(err, s.failure.kind, s.failure.message ? s.failure.message : cg_strdup(""));
        s.failure.message = NULL;
    } else if (s.redirect) {
        *status_out = s.redirect_status;
        *location_out = s.location;
        s.location = NULL;
        result = HOP_REDIRECT;
    } else if (outcome.result == CG_HTTP_TRANSPORT_UNAVAILABLE && !s.have_head) {
        result = HOP_UNAVAILABLE;
    } else if (outcome.result == CG_HTTP_TRANSPORT_COMPLETED && s.have_head) {
        note_protocol(http, url, outcome.protocol);
        s.head.protocol = outcome.protocol;
        outcome.protocol = NULL;
        *head_out = s.head;
        memset(&s.head, 0, sizeof s.head);
        s.have_head = false;
        result = HOP_FINAL;
    } else if (outcome.result == CG_HTTP_TRANSPORT_FAILED) {
        cg_net_error_set_own(err, transport_error_kind(outcome.kind), outcome.message);
        outcome.message = NULL;
    } else {
        hop_violation(&s, outcome.result == CG_HTTP_TRANSPORT_COMPLETED ? "no response head"
                                                                        : "unavailable after the response head");
        cg_net_error_set_own(err, s.failure.kind, s.failure.message);
        s.failure.message = NULL;
    }
    cg_http_transport_outcome_clear(&outcome);
    cg_net_error_clear(&s.failure);
    free(s.location);
    cg_net_stream_head_clear(&s.head);
    return result;
}

typedef struct {
    bool by_host;
    cg_net_stream_head head;
    net_response response;
} exchange_out;

/* Up to 5 redirects; enforces httpsOnly (overriding allow_downgrade) on every hop and target.
 * Single-stream ZIP downloads and API calls delegate hops to the host http_request callback
 * when `http3` is enabled; parallel manifest downloads keep built-in HTTP/1.1. */
static bool exchange(cg_http *http, bool download, bool use_host_http3, const char *method_in, const char *url,
                     const cg_net_header *headers, size_t header_count, const uint8_t *body_in, size_t body_len,
                     const char *body_path, uint64_t deadline_ms, cg_net_stream_handler handler, void *context,
                     exchange_out *out, cg_net_error *err) {
    memset(out, 0, sizeof *out);
    cg_release_method_lane();
    char *current = cg_strdup(url);
    char *method = cg_strdup(method_in);
    const uint8_t *body = body_in;
    bool ok = false;
    for (int hop = 0; hop <= CG_NET_MAX_REDIRECTS; hop++) {
        if (deadline_expired(deadline_ms, err)) goto done;
        if (atomic_load(&http->https_only) && !cg_policy_is_https_url(current)) {
            cg_net_error_set_own(err, CG_NET_INSECURE_REDIRECT, cg_policy_https_only_message(current));
            goto done;
        }
        if (!check_cleartext(http, current, err)) goto done;
        uint16_t status = 0;
        char *location = NULL;
        hop_result via_host = HOP_UNAVAILABLE;
        if (handler) {
            via_host = host_hop(http, download, use_host_http3, method, current, headers, header_count, body, body_len,
                                body_path, deadline_ms, handler, context, &out->head, &status, &location, err);
        }
        if (via_host == HOP_ERROR) goto done;
        if (via_host == HOP_FINAL) {
            if (deadline_expired(deadline_ms, err)) {
                cg_net_stream_head_clear(&out->head);
                goto done;
            }
            out->by_host = true;
            ok = true;
            goto done;
        }
        if (via_host == HOP_UNAVAILABLE) {
            net_route route;
            route_for(http, download, current, &route);
            bool sent = request_once(http, &route, method, current, headers, header_count, body, body_len, deadline_ms,
                                     &out->response, err);
            route_clear(&route);
            if (!sent) goto done;
            status = out->response.status;
            if (status < 300 || status >= 400 || status == 304) {
                if (deadline_expired(deadline_ms, err)) {
                    response_free(&out->response);
                    goto done;
                }
                ok = true;
                goto done;
            }
            const char *found = response_header(&out->response, "Location");
            if (!found) {
                if (deadline_expired(deadline_ms, err)) {
                    response_free(&out->response);
                    goto done;
                }
                ok = true;
                goto done;
            }
            location = cg_strdup(found);
            response_free(&out->response);
            memset(&out->response, 0, sizeof out->response);
        }
        cg_url base, next;
        cg_url_error error = cg_url_parse(current, NULL, &base);
        if (error == CG_URL_OK) {
            error = cg_url_parse(location, &base, &next);
            if (error != CG_URL_OK) cg_url_clear(&base);
        }
        free(location);
        if (error != CG_URL_OK) {
            cg_net_error_set(err, CG_NET_INVALID_URL, "%s", cg_url_error_text(error));
            goto done;
        }
        if (atomic_load(&http->https_only) && !cg_policy_is_https_url(next.serialization)) {
            cg_net_error_set_own(err, CG_NET_INSECURE_REDIRECT, cg_policy_https_only_message(next.serialization));
            cg_url_clear(&base);
            cg_url_clear(&next);
            goto done;
        }
        char *from = cg_url_scheme(&base), *to = cg_url_scheme(&next);
        bool allowed = cg_net_redirect_allowed(from, to, atomic_load(&http->allow_downgrade));
        free(from);
        free(to);
        cg_url_clear(&base);
        if (!allowed) {
            cg_net_error_set(err, CG_NET_INSECURE_REDIRECT, "Refused redirect from HTTPS to HTTP: %s",
                             next.serialization);
            cg_url_clear(&next);
            goto done;
        }
        /* 303 (and 301/302 for POST, like browsers) switch to GET without a body. */
        if (status == 303 ||
            ((status == 301 || status == 302) && strcmp(method, "GET") != 0 && strcmp(method, "HEAD") != 0)) {
            cg_replace(&method, cg_strdup("GET"));
            body = NULL;
            body_len = 0;
        }
        cg_replace(&current, next.serialization);
        next.serialization = NULL;
        cg_url_clear(&next);
    }
    cg_net_error_set(err, CG_NET_NETWORK, "Too many redirects");
done:
    free(current);
    free(method);
    return ok;
}

/* `headers` plus `Accept-Encoding: <value>` unless the caller set one. */
static cg_net_header *with_accept_encoding(const cg_net_header *headers, size_t count, const char *value,
                                           size_t *out_count) {
    cg_net_header *all = cg_malloc((count + 1) * sizeof *all);
    bool present = false;
    for (size_t i = 0; i < count; i++) {
        all[i] = headers[i];
        if (strcasecmp(headers[i].name, "Accept-Encoding") == 0) present = true;
    }
    *out_count = count;
    if (!present) all[(*out_count)++] = (cg_net_header){"Accept-Encoding", value};
    return all;
}

/* net.rs headers_of: lower-cased names, each with the first value of that name. */
static void headers_of(const net_response *response, cg_net_headers *out) {
    for (size_t i = 0; i < response->header_count; i++) {
        char *name = cg_lower(response->headers[i].name);
        const char *value = response_header(response, name);
        if (value) cg_net_headers_push(out, name, value);
        free(name);
    }
}

/* ======================================================================================
 * gzip (flate2 MultiGzDecoder, output capped like Read::take)
 * ==================================================================================== */

static bool gunzip(const uint8_t *in, size_t len, size_t cap, cg_buf *out, net_io_error *io) {
    enum { FHCRC = 2, FEXTRA = 4, FNAME = 8, FCOMMENT = 16, FRESERVED = 0xE0, MAX_HEADER_BUF = 65535 };
    size_t pos = 0;
    bool first = true;
    while (first || pos < len) {
        first = false;
        /* member header */
        if (len - pos < 10) return net_io_set(io, NET_IO_UNEXPECTED_EOF, "unexpected end of file");
        const uint8_t *header = in + pos;
        if (header[0] != 0x1f || header[1] != 0x8b || header[2] != 8 || (header[3] & FRESERVED))
            return net_io_set(io, NET_IO_INVALID_INPUT, "invalid gzip header");
        uint8_t flags = header[3];
        size_t start = pos;
        pos += 10;
        if (flags & FEXTRA) {
            if (len - pos < 2) return net_io_set(io, NET_IO_UNEXPECTED_EOF, "unexpected end of file");
            size_t xlen = (size_t)in[pos] | (size_t)in[pos + 1] << 8;
            pos += 2;
            if (len - pos < xlen) return net_io_set(io, NET_IO_UNEXPECTED_EOF, "unexpected end of file");
            pos += xlen;
        }
        for (int field = 0; field < 2; field++) {
            if (!(flags & (field == 0 ? FNAME : FCOMMENT))) continue;
            size_t field_len = 0;
            for (;;) {
                if (pos >= len) return net_io_set(io, NET_IO_UNEXPECTED_EOF, "unexpected end of file");
                if (in[pos++] == 0) break;
                if (field_len == MAX_HEADER_BUF)
                    return net_io_set(io, NET_IO_INVALID_INPUT, "gzip header field too long");
                field_len++;
            }
        }
        if (flags & FHCRC) {
            if (len - pos < 2) return net_io_set(io, NET_IO_UNEXPECTED_EOF, "unexpected end of file");
            uint32_t crc = (uint32_t)crc32(0L, in + start, (uInt)(pos - start));
            uint16_t stored = (uint16_t)(in[pos] | in[pos + 1] << 8);
            if (stored != (uint16_t)crc)
                return net_io_set(io, NET_IO_INVALID_INPUT, "corrupt gzip stream does not have a matching checksum");
            pos += 2;
        }
        /* deflate data */
        z_stream stream;
        memset(&stream, 0, sizeof stream);
        if (inflateInit2(&stream, -MAX_WBITS) != Z_OK) return net_io_set(io, NET_IO_OTHER, "inflate init failed");
        uLong crc = crc32(0L, Z_NULL, 0);
        uint64_t member_size = 0;
        bool ended = false;
        while (!ended) {
            if (out->len >= cap) {
                inflateEnd(&stream);
                return true; /* Read::take: the cap ends the body */
            }
            size_t room = cap - out->len;
            if (room > 256 * 1024) room = 256 * 1024;
            cg_buf_reserve(out, room);
            size_t remaining_in = len - pos;
            uInt avail_in = remaining_in > UINT32_MAX ? UINT32_MAX : (uInt)remaining_in;
            stream.next_in = (Bytef *)(in + pos);
            stream.avail_in = avail_in;
            stream.next_out = (Bytef *)(out->data + out->len);
            stream.avail_out = (uInt)room;
            int ret = inflate(&stream, Z_NO_FLUSH);
            size_t consumed = avail_in - stream.avail_in;
            size_t produced = room - stream.avail_out;
            pos += consumed;
            if (produced) crc = crc32(crc, (const Bytef *)(out->data + out->len), (uInt)produced);
            out->len += produced;
            out->data[out->len] = 0;
            member_size += produced;
            if (ret == Z_STREAM_END) {
                ended = true;
            } else if (ret == Z_OK || ret == Z_BUF_ERROR) {
                if (produced == 0 && consumed == 0 && pos >= len) {
                    inflateEnd(&stream);
                    return net_io_set(io, NET_IO_UNEXPECTED_EOF, "incomplete deflate stream");
                }
            } else {
                inflateEnd(&stream);
                return net_io_set(io, NET_IO_INVALID_INPUT, "corrupt deflate stream");
            }
        }
        inflateEnd(&stream);
        /* trailer: CRC-32 and size */
        if (len - pos < 8) return net_io_set(io, NET_IO_UNEXPECTED_EOF, "unexpected end of file");
        uint32_t stored_crc = (uint32_t)in[pos] | (uint32_t)in[pos + 1] << 8 | (uint32_t)in[pos + 2] << 16 |
                              (uint32_t)in[pos + 3] << 24;
        uint32_t stored_size = (uint32_t)in[pos + 4] | (uint32_t)in[pos + 5] << 8 | (uint32_t)in[pos + 6] << 16 |
                               (uint32_t)in[pos + 7] << 24;
        pos += 8;
        if (stored_crc != (uint32_t)crc || stored_size != (uint32_t)member_size)
            return net_io_set(io, NET_IO_INVALID_INPUT, "corrupt gzip stream does not have a matching checksum");
    }
    return true;
}

/* ======================================================================================
 * public requests
 * ==================================================================================== */

/* cg_http_send through the host transport: the decoded body arrives in chunks; the cap ends it
 * (like Read::take). */
typedef struct {
    bool have_head;
    cg_net_stream_head head;
    cg_buf buffer;
    bool capped;
} send_state;

static bool send_sink(void *context, const cg_net_stream *event, cg_net_error *err) {
    send_state *s = context;
    if (event->kind == CG_NET_STREAM_HEAD) {
        cg_net_stream_head_clear(&s->head);
        s->head.status = event->head->status;
        s->head.has_content_length = event->head->has_content_length;
        s->head.content_length = event->head->content_length;
        s->head.body_in_file = event->head->body_in_file;
        for (size_t i = 0; i < event->head->headers.len; i++)
            cg_net_headers_push(&s->head.headers, event->head->headers.items[i].name,
                                event->head->headers.items[i].value);
        s->have_head = true;
    } else if (event->kind == CG_NET_STREAM_CHUNK) {
        size_t room = CG_NET_MAX_API_BODY_BYTES - s->buffer.len;
        if (event->len >= room) {
            cg_buf_put(&s->buffer, event->data, room);
            s->capped = true;
            return cg_net_error_set(err, CG_NET_IO, "Response body cap reached");
        }
        cg_buf_put(&s->buffer, event->data, event->len);
    }
    return true;
}

static void host_response(cg_net_stream_head *head, cg_buf *buffer, cg_net_response *out) {
    out->status = head->status;
    out->headers = head->headers;
    if (headers_gzip(&out->headers)) strip_content_coding(&out->headers);
    out->protocol = head->protocol;
    memset(head, 0, sizeof *head);
    out->body_len = buffer->len;
    out->body = buffer->data ? (uint8_t *)buffer->data : (uint8_t *)cg_calloc(1, 1);
    memset(buffer, 0, sizeof *buffer);
}

bool cg_http_send(cg_http *http, const char *method, const char *url, const cg_net_header *headers,
                  size_t header_count, const uint8_t *body, size_t body_len, cg_net_response *out,
                  cg_net_error *err) {
    memset(out, 0, sizeof *out);
    uint64_t deadline_ms = add_deadline_ms(now_ms(), resource_timeout_ms(http));
    /* Transparent gzip, as OkHttp and URLSession did for API calls. */
    size_t count;
    cg_net_header *all = with_accept_encoding(headers, header_count, "gzip", &count);
    send_state state = {0};
    exchange_out ex;
    bool ok = exchange(http, false, true, method, url, all, count, body, body_len, NULL, deadline_ms, send_sink,
                       &state, &ex, err);
    free(all);
    if (!ok || ex.by_host) {
        if (ok) {
            host_response(&ex.head, &state.buffer, out);
        } else if (state.have_head && state.capped) {
            cg_net_error_clear(err);
            host_response(&state.head, &state.buffer, out);
            ok = true;
        }
        cg_net_stream_head_clear(&state.head);
        cg_buf_free(&state.buffer);
        return ok;
    }
    cg_net_stream_head_clear(&state.head);
    cg_buf_free(&state.buffer);
    net_response response = ex.response;
    out->status = response.status;
    headers_of(&response, &out->headers);
    const char *encoding = response_header(&response, "Content-Encoding");
    bool gzip = false;
    if (encoding) {
        char *trimmed = cg_trim(encoding);
        gzip = strcasecmp(trimmed, "gzip") == 0 || strcasecmp(trimmed, "x-gzip") == 0;
        free(trimmed);
    }
    cg_buf buffer = {0};
    net_io_error io = {0};
    while (buffer.len < CG_NET_MAX_API_BODY_BYTES) {
        if (deadline_expired(deadline_ms, err)) {
            cg_buf_free(&buffer);
            response_free(&response);
            cg_net_response_clear(out);
            return false;
        }
        size_t want = CG_NET_MAX_API_BODY_BYTES - buffer.len;
        if (want > 64 * 1024) want = 64 * 1024;
        cg_buf_reserve(&buffer, want);
        long read = response_read(&response, (uint8_t *)buffer.data + buffer.len, want, &io);
        if (read < 0) {
            io_fail(err, &io);
            net_io_clear(&io);
            cg_buf_free(&buffer);
            response_free(&response);
            cg_net_response_clear(out);
            return false;
        }
        if (deadline_expired(deadline_ms, err)) {
            cg_buf_free(&buffer);
            response_free(&response);
            cg_net_response_clear(out);
            return false;
        }
        if (read == 0) break;
        buffer.len += (size_t)read;
        buffer.data[buffer.len] = 0;
    }
    response_free(&response);
    if (gzip) {
        /* The decoded size is capped too (gzip bomb). */
        cg_buf decoded = {0};
        if (buffer.len > 0 &&
            !gunzip((const uint8_t *)buffer.data, buffer.len, CG_NET_MAX_API_BODY_BYTES, &decoded, &io)) {
            io_fail(err, &io);
            net_io_clear(&io);
            cg_buf_free(&decoded);
            cg_buf_free(&buffer);
            cg_net_response_clear(out);
            return false;
        }
        cg_buf_free(&buffer);
        buffer = decoded;
        strip_content_coding(&out->headers);
    }
    out->body_len = buffer.len;
    out->body = buffer.data ? (uint8_t *)buffer.data : (uint8_t *)cg_calloc(1, 1);
    out->protocol = cg_strdup(OWN_PROTOCOL);
    return true;
}

bool cg_http_get(cg_http *http, const char *url, cg_net_response *out, cg_net_error *err) {
    return cg_http_send(http, "GET", url, NULL, 0, NULL, 0, out, err);
}

bool cg_http_post_json(cg_http *http, const char *url, const cj *body, cg_net_response *out, cg_net_error *err) {
    return cg_http_send_json(http, "POST", url, body, out, err);
}

bool cg_http_send_json(cg_http *http, const char *method, const char *url, const cj *body, cg_net_response *out,
                       cg_net_error *err) {
    char *bytes = cj_print(body);
    static const cg_net_header headers[] = {
        {"Content-Type", "application/json; charset=utf-8"},
        {"Accept", "application/json"},
    };
    bool ok = cg_http_send(http, method, url, headers, 2, (const uint8_t *)bytes, strlen(bytes), out, err);
    free(bytes);
    return ok;
}

bool cg_http_download(cg_http *http, const char *url, const cg_net_header *headers, size_t header_count,
                      cg_net_stream_handler handler, void *context, cg_net_stream_head *head_out,
                      cg_net_error *err) {
    return cg_http_download_to(http, url, headers, header_count, NULL, false, handler, context, head_out, err);
}

bool cg_http_download_to(cg_http *http, const char *url, const cg_net_header *headers, size_t header_count,
                         const char *body_path, bool use_host_http3, cg_net_stream_handler handler, void *context,
                         cg_net_stream_head *head_out, cg_net_error *err) {
    if (head_out) memset(head_out, 0, sizeof *head_out);
    uint64_t deadline_ms = add_deadline_ms(now_ms(), resource_timeout_ms(http));
    /* Bundle files are stored byte for byte (checksums, Range resume): no content coding. */
    size_t count;
    cg_net_header *all = with_accept_encoding(headers, header_count, "identity", &count);
    exchange_out ex;
    bool ok = exchange(http, true, use_host_http3, "GET", url, all, count, NULL, 0, body_path, deadline_ms, handler,
                       context, &ex, err);
    free(all);
    if (!ok) return false;
    if (ex.by_host) {
        if (head_out) *head_out = ex.head;
        else cg_net_stream_head_clear(&ex.head);
        return true;
    }
    net_response response = ex.response;
    cg_net_stream_head head = {0};
    head.status = response.status;
    headers_of(&response, &head.headers);
    head.has_content_length = response.has_content_length;
    head.content_length = response.content_length;
    head.protocol = cg_strdup(OWN_PROTOCOL);
    if (deadline_expired(deadline_ms, err)) {
        response_free(&response);
        cg_net_stream_head_clear(&head);
        return false;
    }
    cg_net_stream event = {.kind = CG_NET_STREAM_HEAD, .head = &head};
    if (!handler(context, &event, err)) {
        response_free(&response);
        cg_net_stream_head_clear(&head);
        return false;
    }
    uint8_t *buffer = cg_malloc(CG_IO_BUFFER_BYTES);
    net_io_error io = {0};
    bool failed = false;
    while (!failed) {
        if (deadline_expired(deadline_ms, err)) {
            ok = false;
            break;
        }
        long read = response_read(&response, buffer, CG_IO_BUFFER_BYTES, &io);
        /* Hand over bigger chunks when more data is already there (TLS records, read-ahead); a
         * failure there is reported after the bytes read so far, like the next read would. */
        while (read > 0 && (size_t)read < CG_IO_BUFFER_BYTES && response.conn && response.body != BODY_CHUNKED &&
               conn_buffered(response.conn)) {
            if (deadline_ms != 0 && now_ms() >= deadline_ms) {
                net_io_set(&io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
                failed = true;
                break;
            }
            long more = response_read(&response, buffer + read, CG_IO_BUFFER_BYTES - (size_t)read, &io);
            if (more < 0) failed = true;
            if (more <= 0) break;
            read += more;
            if (deadline_ms != 0 && now_ms() >= deadline_ms) {
                net_io_set(&io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
                failed = true;
                break;
            }
        }
        if (read < 0) failed = true;
        if (!failed && deadline_ms != 0 && now_ms() >= deadline_ms) {
            net_io_set(&io, NET_IO_TIMED_OUT, "%s", RESOURCE_TIMEOUT_MESSAGE);
            failed = true;
        }
        if (read > 0 && !failed) {
            event = (cg_net_stream){.kind = CG_NET_STREAM_CHUNK, .data = buffer, .len = (size_t)read};
            if (!handler(context, &event, err)) {
                ok = false;
                break;
            }
        }
        if (failed) {
            io_fail(err, &io);
            ok = false;
            break;
        }
        if (read == 0) break;
    }
    free(buffer);
    net_io_clear(&io);
    response_free(&response);
    if (ok && head_out) *head_out = head;
    else cg_net_stream_head_clear(&head);
    return ok;
}
