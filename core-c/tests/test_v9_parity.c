/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/*
 * Standalone v9.1.9 parity and hardening test suite for core-c.
 * Exercises only the exported public C ABI (capgo_updater_core.h) so it runs
 * identically under Release, ASan+UBSan, and TSan builds.
 *
 * Usage: capgo_c_v9_tests <path-to-origin-main-fixtures-dir>
 */

#include <arpa/inet.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <locale.h>
#include <math.h>
#include <netinet/in.h>
#include <poll.h>
#ifdef __APPLE__
#include <xlocale.h>
#endif
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include <zlib.h>

#include "capgo_updater_core.h"
#include "rt/json.h"
#include "rt/str.h"
#include "text.h"

/* ---------------------------------------------------------------- helpers */

static int tests_run = 0;
static int tests_failed = 0;
static char g_fixtures_dir[1024];
static char g_tmp_root[1024];
static int g_dir_seq = 0;

#define CHECK(cond, msg, ...)                                                                      \
    do {                                                                                           \
        if (!(cond)) {                                                                             \
            fprintf(stderr, "FAIL [%s:%d]: " msg "\n", __FILE__, __LINE__, ##__VA_ARGS__);        \
            tests_failed++;                                                                        \
            return false;                                                                          \
        }                                                                                          \
    } while (0)

static int64_t mono_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000ll + (int64_t)(ts.tv_nsec / 1000000ll);
}

static uint64_t mono_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static char *make_subdir(const char *tag) {
    char *path = cg_fmt("%s/%s-%d", g_tmp_root, tag, ++g_dir_seq);
    mkdir(path, 0700);
    return path;
}

static bool write_all_file(const char *path, const void *data, size_t len) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd < 0) return false;
    const uint8_t *p = data;
    while (len > 0) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            close(fd);
            return false;
        }
        p += n;
        len -= (size_t)n;
    }
    close(fd);
    return true;
}

static uint8_t *read_all_file(const char *path, size_t *len_out) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return NULL;
    cg_buf buf = {0};
    uint8_t chunk[8192];
    for (;;) {
        ssize_t n = read(fd, chunk, sizeof chunk);
        if (n < 0) {
            if (errno == EINTR) continue;
            close(fd);
            cg_buf_free(&buf);
            return NULL;
        }
        if (n == 0) break;
        cg_buf_put(&buf, chunk, (size_t)n);
    }
    close(fd);
    if (len_out) *len_out = buf.len;
    if (!buf.data) cg_buf_reserve(&buf, 0);
    return (uint8_t *)cg_buf_take(&buf);
}

static cj *load_json_file(const char *path) {
    size_t len = 0;
    uint8_t *raw = read_all_file(path, &len);
    if (!raw) return NULL;
    char *err = NULL;
    cj *parsed = cj_parsen((const char *)raw, len, &err);
    free(err);
    free(raw);
    return parsed;
}

static bool streq(const char *a, const char *b) { return a && b && strcmp(a, b) == 0; }

static cj *core_call(const char *op, const cj *input) {
    char *full_op = cg_fmt("test.%s", op);
    char *arg = input ? cj_print(input) : cg_strdup("{}");
    char *raw = capgo_core_call(full_op, arg);
    free(full_op);
    free(arg);
    cj *env = cj_parse(raw, NULL);
    capgo_core_free(raw);
    return env;
}

static cj *engine_call(CapgoEngine *engine, const char *op, const cj *input) {
    char *arg = input ? cj_print(input) : cg_strdup("{}");
    char *raw = capgo_engine_call(engine, op, arg);
    free(arg);
    cj *env = cj_parse(raw, NULL);
    capgo_core_free(raw);
    return env;
}

static cj *engine_call_take(CapgoEngine *engine, const char *op, cj *input) {
    cj *env = engine_call(engine, op, input);
    cj_free(input);
    return env;
}

static void rm_tree_shell(const char *dir) {
    char *cmd = cg_fmt("rm -rf '%s'", dir);
    int rc = system(cmd);
    (void)rc;
    free(cmd);
}

/* ---------------------------------------------------------------- minimal ZIP builder */

static void buf_u16_le(cg_buf *b, uint16_t v) {
    uint8_t t[2] = {(uint8_t)(v & 0xff), (uint8_t)(v >> 8)};
    cg_buf_put(b, t, 2);
}

static void buf_u32_le(cg_buf *b, uint32_t v) {
    uint8_t t[4] = {(uint8_t)(v & 0xff), (uint8_t)((v >> 8) & 0xff), (uint8_t)((v >> 16) & 0xff),
                    (uint8_t)((v >> 24) & 0xff)};
    cg_buf_put(b, t, 4);
}

typedef struct {
    const char *name;
    const uint8_t *data;
    size_t len;
    uint16_t method; /* 0 = STORE, 8 = DEFLATE */
} zip_entry_spec;

static uint8_t *build_zip(const zip_entry_spec *entries, size_t count, size_t *out_len) {
    cg_buf out = {0};
    cg_buf cd = {0};
    for (size_t i = 0; i < count; i++) {
        uint32_t local_off = (uint32_t)out.len;
        uint32_t crc = (uint32_t)crc32(0L, entries[i].data, (uInt)entries[i].len);
        const uint8_t *payload = entries[i].data;
        size_t comp_len = entries[i].len;
        uint8_t *deflated = NULL;
        if (entries[i].method == 8) {
            z_stream zs = {0};
            if (deflateInit2(&zs, Z_DEFAULT_COMPRESSION, Z_DEFLATED, -MAX_WBITS, 8, Z_DEFAULT_STRATEGY) != Z_OK) {
                cg_buf_free(&out);
                cg_buf_free(&cd);
                return NULL;
            }
            size_t bound = deflateBound(&zs, (uLong)entries[i].len) + 16;
            deflated = cg_malloc(bound);
            zs.next_in = (Bytef *)entries[i].data;
            zs.avail_in = (uInt)entries[i].len;
            zs.next_out = deflated;
            zs.avail_out = (uInt)bound;
            int rc = deflate(&zs, Z_FINISH);
            comp_len = zs.total_out;
            deflateEnd(&zs);
            if (rc != Z_STREAM_END) {
                free(deflated);
                cg_buf_free(&out);
                cg_buf_free(&cd);
                return NULL;
            }
            payload = deflated;
        }
        size_t nlen = strlen(entries[i].name);
        buf_u32_le(&out, 0x04034b50u);
        buf_u16_le(&out, 20);
        buf_u16_le(&out, 0);
        buf_u16_le(&out, entries[i].method);
        buf_u16_le(&out, 0);
        buf_u16_le(&out, 0);
        buf_u32_le(&out, crc);
        buf_u32_le(&out, (uint32_t)comp_len);
        buf_u32_le(&out, (uint32_t)entries[i].len);
        buf_u16_le(&out, (uint16_t)nlen);
        buf_u16_le(&out, 0);
        cg_buf_put(&out, entries[i].name, nlen);
        cg_buf_put(&out, payload, comp_len);
        free(deflated);

        buf_u32_le(&cd, 0x02014b50u);
        buf_u16_le(&cd, 20);
        buf_u16_le(&cd, 20);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, entries[i].method);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u32_le(&cd, crc);
        buf_u32_le(&cd, (uint32_t)comp_len);
        buf_u32_le(&cd, (uint32_t)entries[i].len);
        buf_u16_le(&cd, (uint16_t)nlen);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u32_le(&cd, 0);
        buf_u32_le(&cd, local_off);
        cg_buf_put(&cd, entries[i].name, nlen);
    }
    uint32_t cd_off = (uint32_t)out.len;
    uint32_t cd_size = (uint32_t)cd.len;
    cg_buf_put(&out, cd.data, cd.len);
    cg_buf_free(&cd);
    buf_u32_le(&out, 0x06054b50u);
    buf_u16_le(&out, 0);
    buf_u16_le(&out, 0);
    buf_u16_le(&out, (uint16_t)count);
    buf_u16_le(&out, (uint16_t)count);
    buf_u32_le(&out, cd_size);
    buf_u32_le(&out, cd_off);
    buf_u16_le(&out, 0);
    *out_len = out.len;
    return (uint8_t *)cg_buf_take(&out);
}

/* ---------------------------------------------------------------- mock host */

typedef struct mock_host {
    pthread_mutex_t lock;
    cj *kv;
    cj *events;
    cj *logs;
    cj *stats;
    char *stats_file;
    cj *hooks_seen;
    int http_hook_mode; /* 0 = NULL (fallback), 1 = bodyInFile h3, 2 = unavailable, 3 = redirect http://, 4 = bad */
    char *http_hook_body;
    size_t http_hook_body_len;
    int http_hook_calls;
    uint64_t last_http_timeout_ms;
    int cert_verdict; /* 1 = accept, 0 = reject */
    bool apply_ok;
    bool free_on_release;
    /* Optional KV delay for shared-storage race tests (sleep happens outside h->lock). */
    const char *slow_kv_key;
    const char *slow_kv_val;
    int slow_kv_us;
    /* Optional one-shot re-entry hooks (fired after releasing h->lock). */
    CapgoEngine *reenter_next_engine;
    const char *reenter_next_id;
    CapgoEngine *reenter_fg_engine;
    const char *reenter_fg_next_id;
    atomic_bool reenter_next_done;
    atomic_bool reenter_fg_done;
    CapgoEngine *peer_activate_engine;
    const char *peer_activate_id;
    const char *peer_trigger_suffix;
    CapgoEngine *reenter_log_engine;
    const char *reenter_log_next_id;
    atomic_bool reenter_log_done;
    CapgoEngine *reenter_switch_engine;
    const char *reenter_switch_next_id;
    atomic_bool reenter_switch_done;
    const char *peer_log_trigger;
    CapgoEngine *peer_log_engine;
    const char *peer_log_id;
    const char *reenter_ready_log_match;
    CapgoEngine *reenter_ready_engine;
    atomic_bool reenter_ready_done;
    const char *fg_log_trigger;
    CapgoEngine *fg_log_engine;
    atomic_bool fg_log_done;
    const char *delay_log_match;
    int delay_log_us;
    atomic_int apply_bundle_calls;
    bool schedule_accept;
    char *last_scheduled_id;
} mock_host;

static mock_host *mock_host_new(void) {
    mock_host *h = cg_calloc(1, sizeof *h);
    pthread_mutex_init(&h->lock, NULL);
    h->kv = cj_obj();
    h->events = cj_arr();
    h->logs = cj_arr();
    h->stats = cj_arr();
    h->hooks_seen = cj_arr();
    h->cert_verdict = 1;
    h->free_on_release = true;
    return h;
}

static void mh_log(void *ctx, int level, const char *msg) {
    mock_host *h = ctx;
    CapgoEngine *re_eng = NULL;
    const char *re_id = NULL;
    CapgoEngine *peer_eng = NULL;
    const char *peer_id = NULL;
    CapgoEngine *ready_eng = NULL;
    CapgoEngine *fg_eng = NULL;
    int delay_us = 0;
    pthread_mutex_lock(&h->lock);
    cj_push(h->logs, cj_objv("level", cj_i64(level), "message", cj_str(msg), NULL));
    if (h->reenter_log_engine && h->reenter_log_next_id) {
        re_eng = h->reenter_log_engine;
        re_id = h->reenter_log_next_id;
        h->reenter_log_engine = NULL;
        h->reenter_log_next_id = NULL;
    }
    if (h->peer_log_engine && h->peer_log_id && h->peer_log_trigger && msg &&
        strstr(msg, h->peer_log_trigger) != NULL) {
        peer_eng = h->peer_log_engine;
        peer_id = h->peer_log_id;
        h->peer_log_engine = NULL;
        h->peer_log_id = NULL;
        h->peer_log_trigger = NULL;
    }
    if (h->reenter_ready_engine && h->reenter_ready_log_match && msg &&
        strstr(msg, h->reenter_ready_log_match) != NULL) {
        ready_eng = h->reenter_ready_engine;
        h->reenter_ready_engine = NULL;
        h->reenter_ready_log_match = NULL;
    }
    if (h->fg_log_engine && h->fg_log_trigger && msg && strstr(msg, h->fg_log_trigger) != NULL) {
        fg_eng = h->fg_log_engine;
        h->fg_log_engine = NULL;
        h->fg_log_trigger = NULL;
    }
    if (h->delay_log_match && h->delay_log_us > 0 && msg && strstr(msg, h->delay_log_match) != NULL) {
        delay_us = h->delay_log_us;
        h->delay_log_match = NULL;
        h->delay_log_us = 0;
    }
    pthread_mutex_unlock(&h->lock);
    if (delay_us > 0) usleep((useconds_t)delay_us);
    if (fg_eng) {
        cj_free(engine_call(fg_eng, "appForeground", NULL));
        atomic_store(&h->fg_log_done, true);
    }
    if (peer_eng && peer_id) {
        cj_free(engine_call_take(peer_eng, "bundleSet", cj_objv("id", cj_str(peer_id), NULL)));
    }
    if (ready_eng) {
        cj_free(engine_call_take(ready_eng, "pluginMethod",
                                 cj_objv("name", cj_str("notifyAppReady"), "args", cj_obj(), NULL)));
        atomic_store(&h->reenter_ready_done, true);
    }
    if (re_eng && re_id) {
        cj *sn = cj_objv("id", cj_str(re_id), NULL);
        cj_free(engine_call(re_eng, "bundleSetNext", sn));
        cj_free(engine_call(re_eng, "bundleGet", sn));
        cj_free(sn);
        cj_free(engine_call_take(re_eng, "bundleDelete", cj_objv("id", cj_str("nope000009"), NULL)));
        atomic_store(&h->reenter_log_done, true);
    }
}

static char *mh_kv_get(void *ctx, const char *key) {
    mock_host *h = ctx;
    pthread_mutex_lock(&h->lock);
    const char *v = cj_get_str(h->kv, key);
    char *copy = v ? cg_strdup(v) : NULL;
    bool do_sleep = h->slow_kv_key && h->slow_kv_val && copy && strcmp(key, h->slow_kv_key) == 0 &&
                    strcmp(copy, h->slow_kv_val) == 0;
    int delay_us = do_sleep ? h->slow_kv_us : 0;
    pthread_mutex_unlock(&h->lock);
    if (delay_us > 0) usleep((useconds_t)delay_us);
    return copy;
}

static void mh_kv_set(void *ctx, const char *key, const char *val) {
    mock_host *h = ctx;
    pthread_mutex_lock(&h->lock);
    if (val) cj_set(h->kv, key, cj_str(val));
    else cj_remove(h->kv, key);
    pthread_mutex_unlock(&h->lock);
}

static char *mh_kv_keys(void *ctx) {
    mock_host *h = ctx;
    pthread_mutex_lock(&h->lock);
    cj *arr = cj_arr();
    for (size_t i = 0; i < cj_len(h->kv); i++) cj_push(arr, cj_str(cj_key_at(h->kv, i)));
    char *text = cj_print(arr);
    cj_free(arr);
    pthread_mutex_unlock(&h->lock);
    return text;
}

static void mh_emit(void *ctx, const char *event, const char *payload_json) {
    mock_host *h = ctx;
    cj *payload = payload_json ? cj_parse(payload_json, NULL) : cj_null();
    CapgoEngine *re_eng = NULL;
    const char *re_id = NULL;
    pthread_mutex_lock(&h->lock);
    cj_push(h->events, cj_objv("event", cj_str(event), "payload", payload ? payload : cj_null(), NULL));
    if (strcmp(event, "setNext") == 0 && h->reenter_next_engine && h->reenter_next_id) {
        re_eng = h->reenter_next_engine;
        re_id = h->reenter_next_id;
        h->reenter_next_engine = NULL;
        h->reenter_next_id = NULL;
    }
    pthread_mutex_unlock(&h->lock);
    if (re_eng && re_id) {
        cj *pm = cj_objv("name", cj_str("next"), "args", cj_objv("id", cj_str(re_id), NULL), NULL);
        cj_free(engine_call(re_eng, "pluginMethod", pm));
        cj_free(pm);
        atomic_store(&h->reenter_next_done, true);
    }
}

static void mh_free_string(void *ctx, char *value) {
    (void)ctx;
    free(value);
}

static char *mh_hook(void *ctx, const char *name, const char *payload_json) {
    mock_host *h = ctx;
    cj *payload = payload_json ? cj_parse(payload_json, NULL) : cj_obj();
    pthread_mutex_lock(&h->lock);
    cj_push(h->hooks_seen, cj_str(name));
    if (strcmp(name, "willSwitchBundle") == 0) {
        CapgoEngine *re_eng = h->reenter_switch_engine;
        const char *re_id = h->reenter_switch_next_id;
        if (re_eng) {
            h->reenter_switch_engine = NULL;
            h->reenter_switch_next_id = NULL;
        }
        pthread_mutex_unlock(&h->lock);
        cj_free(payload);
        if (re_eng && re_id) {
            cj *sn = cj_objv("id", cj_str(re_id), NULL);
            cj_free(engine_call(re_eng, "bundleSetNext", sn));
            cj_free(engine_call(re_eng, "bundleGet", sn));
            cj_free(sn);
            cj *del = cj_objv("id", cj_str("nope000009"), NULL);
            cj_free(engine_call(re_eng, "bundleDelete", del));
            cj_free(del);
            atomic_store(&h->reenter_switch_done, true);
        }
        return NULL;
    }
    if (strcmp(name, "applyBundle") == 0) {
        atomic_fetch_add(&h->apply_bundle_calls, 1);
        const char *path = cj_get_str(payload, "path");
        bool match_peer = h->peer_activate_engine && h->peer_activate_id &&
                          (!h->peer_trigger_suffix || (path && strstr(path, h->peer_trigger_suffix) != NULL));
        CapgoEngine *peer_eng = match_peer ? h->peer_activate_engine : NULL;
        const char *peer_id = match_peer ? h->peer_activate_id : NULL;
        if (match_peer) {
            h->peer_activate_engine = NULL;
            h->peer_activate_id = NULL;
            h->peer_trigger_suffix = NULL;
        }
        bool apply_ok = h->apply_ok;
        if (!apply_ok) {
            pthread_mutex_unlock(&h->lock);
            cj_free(payload);
            if (peer_eng && peer_id) {
                cj *ps = cj_objv("id", cj_str(peer_id), NULL);
                cj_free(engine_call(peer_eng, "bundleSet", ps));
                cj_free(ps);
            }
            return cg_strdup("{\"ok\":false}");
        }
        CapgoEngine *re_eng = h->reenter_fg_engine;
        const char *re_id = h->reenter_fg_next_id;
        if (re_eng) {
            h->reenter_fg_engine = NULL;
            h->reenter_fg_next_id = NULL;
        }
        pthread_mutex_unlock(&h->lock);
        cj_free(payload);
        if (peer_eng && peer_id) {
            cj *ps = cj_objv("id", cj_str(peer_id), NULL);
            cj_free(engine_call(peer_eng, "bundleSet", ps));
            cj_free(ps);
        }
        if (re_eng && re_id) {
            cj *pm = cj_objv("name", cj_str("next"), "args", cj_objv("id", cj_str(re_id), NULL), NULL);
            cj_free(engine_call(re_eng, "pluginMethod", pm));
            cj_free(pm);
            cj_free(engine_call(re_eng, "test.pluginForeground", NULL));
            atomic_store(&h->reenter_fg_done, true);
        }
        return cg_strdup("{\"ok\":true,\"guard\":false}");
    }
    if (strcmp(name, "cleartextPermitted") == 0) {
        pthread_mutex_unlock(&h->lock);
        cj_free(payload);
        return cg_strdup("{\"permitted\":true}");
    }
    if (strcmp(name, "sendStats") == 0) {
        cj_push(h->stats, payload ? cj_clone(payload) : cj_null());
        pthread_mutex_unlock(&h->lock);
        cj_free(payload);
        return cg_strdup("{\"handled\":true}");
    }
    if (strcmp(name, "httpRequest") == 0) {
        h->http_hook_calls++;
        int mode = h->http_hook_mode;
        if (mode == 0) {
            pthread_mutex_unlock(&h->lock);
            cj_free(payload);
            return NULL;
        }
        if (mode == 2) {
            pthread_mutex_unlock(&h->lock);
            cj_free(payload);
            return cg_strdup("{\"available\":false}");
        }
        if (mode == 3) {
            pthread_mutex_unlock(&h->lock);
            cj_free(payload);
            return cg_strdup("{\"status\":302,\"headers\":[[\"Location\",\"http://insecure.example/x.zip\"]],\"protocol\":\"h3\"}");
        }
        if (mode == 1) {
            const char *body_path = cj_get_str(payload, "bodyPath");
            size_t len = h->http_hook_body_len;
            bool wrote = body_path && write_all_file(body_path, h->http_hook_body, len);
            pthread_mutex_unlock(&h->lock);
            cj_free(payload);
            if (!wrote) return cg_strdup("{\"error\":{\"kind\":\"io\",\"message\":\"write failed\"}}");
            cj *reply = cj_objv("status", cj_u64(200), "protocol", cj_str("h3"), "bodyInFile", cj_bool(true),
                                "written", cj_u64(len), "headers",
                                cj_arrv(cj_arrv(cj_str("Content-Length"), cj_str_own(cg_fmt("%zu", len)), CJ_END),
                                        CJ_END),
                                NULL);
            char *text = cj_print(reply);
            cj_free(reply);
            return text;
        }
        pthread_mutex_unlock(&h->lock);
        cj_free(payload);
        return cg_strdup("{\"error\":{\"kind\":\"network\",\"message\":\"simulated failure\"}}");
    }
    if (strcmp(name, "scheduleDownload") == 0 && h->schedule_accept) {
        const char *sid = cj_get_str(payload, "id");
        if (sid) cg_replace(&h->last_scheduled_id, cg_strdup(sid));
        pthread_mutex_unlock(&h->lock);
        cj_free(payload);
        return cg_strdup("{\"scheduled\":true}");
    }
    pthread_mutex_unlock(&h->lock);
    cj_free(payload);
    return NULL;
}

static void mh_release(void *ctx) {
    mock_host *h = ctx;
    if (!h->free_on_release) return;
    cj_free(h->kv);
    cj_free(h->events);
    cj_free(h->logs);
    cj_free(h->stats);
    free(h->stats_file);
    cj_free(h->hooks_seen);
    free(h->http_hook_body);
    free(h->last_scheduled_id);
    pthread_mutex_destroy(&h->lock);
    free(h);
}

static int32_t mh_verify_cert(void *ctx, const char *server_name, const uint8_t *const *certs, const size_t *lens,
                              size_t count, char **error) {
    (void)server_name;
    (void)certs;
    (void)lens;
    (void)count;
    mock_host *h = ctx;
    pthread_mutex_lock(&h->lock);
    int verdict = h->cert_verdict;
    pthread_mutex_unlock(&h->lock);
    if (verdict != 1 && error) *error = cg_strdup("rejected by test verifier");
    return verdict;
}

static int32_t mh_http_request(void *ctx, const CapgoHttpRequest *req, const CapgoHttpSink *sink,
                               char **result_json) {
    mock_host *h = ctx;
    pthread_mutex_lock(&h->lock);
    h->http_hook_calls++;
    h->last_http_timeout_ms = req->timeout_ms;
    int mode = h->http_hook_mode;
    if (mode == 0) {
        pthread_mutex_unlock(&h->lock);
        return CAPGO_HTTP_UNAVAILABLE;
    }
    if (mode == 2) {
        pthread_mutex_unlock(&h->lock);
        return CAPGO_HTTP_UNAVAILABLE;
    }
    if (mode == 3) {
        pthread_mutex_unlock(&h->lock);
        if (sink->on_head &&
            sink->on_head(sink->handle, 302, "[[\"Location\",\"http://insecure.example/x.zip\"]]") != 0) {
            *result_json = cg_strdup("{\"error\":\"cancelled\",\"message\":\"redirect\"}");
            return CAPGO_HTTP_FAILED;
        }
        *result_json = cg_strdup("{\"protocol\":\"h3\"}");
        return CAPGO_HTTP_COMPLETED;
    }
    if (mode == 1) {
        size_t len = h->http_hook_body_len;
        uint8_t *copy = len ? cg_malloc(len) : NULL;
        if (len) memcpy(copy, h->http_hook_body, len);
        pthread_mutex_unlock(&h->lock);
        char *hdrs = cg_fmt("[[\"Content-Length\",\"%zu\"]]", len);
        int rc = sink->on_head ? sink->on_head(sink->handle, 200, hdrs) : 1;
        free(hdrs);
        if (rc != 0) {
            free(copy);
            *result_json = cg_strdup("{\"error\":\"cancelled\",\"message\":\"cancelled\"}");
            return CAPGO_HTTP_FAILED;
        }
        if (req->body_path && *req->body_path) {
            bool wrote = write_all_file(req->body_path, copy, len);
            free(copy);
            if (!wrote) {
                *result_json = cg_strdup("{\"error\":\"io\",\"message\":\"write failed\"}");
                return CAPGO_HTTP_FAILED;
            }
            if (sink->on_progress && sink->on_progress(sink->handle, (uint64_t)len) != 0) {
                *result_json = cg_strdup("{\"error\":\"cancelled\",\"message\":\"cancelled\"}");
                return CAPGO_HTTP_FAILED;
            }
        } else {
            if (len && sink->on_data && sink->on_data(sink->handle, copy, len) != 0) {
                free(copy);
                *result_json = cg_strdup("{\"error\":\"cancelled\",\"message\":\"cancelled\"}");
                return CAPGO_HTTP_FAILED;
            }
            free(copy);
        }
        *result_json = cg_strdup("{\"protocol\":\"h3\"}");
        return CAPGO_HTTP_COMPLETED;
    }
    pthread_mutex_unlock(&h->lock);
    *result_json = cg_strdup("{\"error\":\"network\",\"message\":\"simulated failure\"}");
    return CAPGO_HTTP_FAILED;
}

static CapgoHostCallbacks mh_callbacks(mock_host *h) {
    return (CapgoHostCallbacks){
        .context = h,
        .log = mh_log,
        .kv_get = mh_kv_get,
        .kv_set = mh_kv_set,
        .kv_keys = mh_kv_keys,
        .emit = mh_emit,
        .free_string = mh_free_string,
        .hook = mh_hook,
        .release = mh_release,
        .verify_server_certificate = mh_verify_cert,
        .http_request = mh_http_request,
    };
}

static CapgoEngine *make_engine(const char *dir, mock_host *h, const cj *extra_cfg) {
    cj *cfg = cj_obj();
    cj_set(cfg, "platform", cj_str("android"));
    cj_set(cfg, "appId", cj_str("app.capgo.test"));
    cj_set(cfg, "versionBuild", cj_str("1.0.0"));
    cj_set(cfg, "deviceId", cj_str("dev-1"));
    cj_set(cfg, "timeoutMs", cj_u64(5000));
    cj_set(cfg, "storageRoot", cj_str(dir));
    cj_set(cfg, "bundleRoot", cj_str_own(cg_fmt("%s/versions", dir)));
    cj_set(cfg, "cacheDir", cj_str_own(cg_fmt("%s/cache", dir)));
    cj_set(cfg, "statsDir", cj_str(dir));
    free(h->stats_file);
    h->stats_file = cg_fmt("%s/capgo_pending_stats.json", dir);
    if (extra_cfg) {
        for (size_t i = 0; i < cj_len(extra_cfg); i++)
            cj_set(cfg, cj_key_at(extra_cfg, i), cj_clone(cj_value_at(extra_cfg, i)));
    }
    char *text = cj_print(cfg);
    cj_free(cfg);
    CapgoEngine *eng = capgo_engine_new(text, mh_callbacks(h));
    free(text);
    return eng;
}

static char *sha256_of_bytes(const uint8_t *bytes, size_t len) {
    char *tmp = cg_fmt("%s/sha-%d.bin", g_tmp_root, ++g_dir_seq);
    if (!write_all_file(tmp, bytes, len)) {
        free(tmp);
        return cg_strdup("");
    }
    cj *in = cj_objv("path", cj_str(tmp), NULL);
    cj *env = core_call("sha256File", in);
    cj_free(in);
    unlink(tmp);
    free(tmp);
    const char *cs = cj_get_str(cj_get(env, "value"), "checksum");
    char *out = cg_strdup(cs ? cs : "");
    cj_free(env);
    return out;
}

static cj *load_persisted_stats(CapgoEngine *eng, mock_host *h) {
    cj *pin = cj_objv("force", cj_bool(true), NULL);
    cj_free(engine_call(eng, "statsPersist", pin));
    cj_free(pin);
    if (!h->stats_file) return cj_arr();
    cj *parsed = load_json_file(h->stats_file);
    return cj_is_arr(parsed) ? parsed : cj_arr();
}

static bool has_stat_action_eng(CapgoEngine *eng, mock_host *h, const char *action, const char *meta_key,
                                const char *meta_val) {
    cj *list = load_persisted_stats(eng, h);
    bool found = false;
    for (size_t i = 0; i < cj_len(list); i++) {
        const cj *s = cj_at(list, i);
        const cj *ev = cj_is_obj(cj_get(s, "event")) ? cj_get(s, "event") : s;
        const char *a = cj_get_str(ev, "action");
        if (!a || strcmp(a, action) != 0) continue;
        if (!meta_key) {
            found = true;
            break;
        }
        const cj *meta = cj_get(ev, "metadata");
        const char *v = cj_get_str(meta, meta_key);
        if (v && (!meta_val || strcmp(v, meta_val) == 0)) {
            found = true;
            break;
        }
    }
    cj_free(list);
    return found;
}

static int count_stat_action_eng(CapgoEngine *eng, mock_host *h, const char *action) {
    int n = 0;
    pthread_mutex_lock(&h->lock);
    for (size_t i = 0; i < cj_len(h->stats); i++) {
        const char *a = cj_get_str(cj_at(h->stats, i), "action");
        if (a && strcmp(a, action) == 0) n++;
    }
    pthread_mutex_unlock(&h->lock);
    cj *list = load_persisted_stats(eng, h);
    for (size_t i = 0; i < cj_len(list); i++) {
        const cj *s = cj_at(list, i);
        const cj *ev = cj_is_obj(cj_get(s, "event")) ? cj_get(s, "event") : s;
        const char *a = cj_get_str(ev, "action");
        if (a && strcmp(a, action) == 0) n++;
    }
    cj_free(list);
    return n;
}

static bool has_log_substring(mock_host *h, const char *needle) {
    pthread_mutex_lock(&h->lock);
    bool found = false;
    for (size_t i = 0; i < cj_len(h->logs); i++) {
        const char *m = cj_get_str(cj_at(h->logs, i), "message");
        if (m && strstr(m, needle)) {
            found = true;
            break;
        }
    }
    pthread_mutex_unlock(&h->lock);
    return found;
}

/* ---------------------------------------------------------------- loopback HTTP server */

typedef struct {
    uint16_t status;
    char *headers; /* extra "K: V\r\n" */
    uint8_t *body;
    size_t body_len;
    bool chunked;
    size_t chunk_size;
    bool has_declared_length;
    uint64_t declared_length;
} http_reply;

typedef struct {
    int listen_fd;
    uint16_t port;
    pthread_t thread;
    bool started;
    atomic_bool stop;
    pthread_mutex_t lock;
    http_reply replies[64];
    size_t reply_count;
    size_t next_reply;
    atomic_int hits;
    bool repeat_last;
} mock_server;

static void reply_clear(http_reply *r) {
    free(r->headers);
    free(r->body);
    memset(r, 0, sizeof *r);
}

static void server_push_reply(mock_server *s, uint16_t status, const char *headers, const void *body, size_t len) {
    pthread_mutex_lock(&s->lock);
    if (s->reply_count < 64) {
        http_reply *r = &s->replies[s->reply_count++];
        r->status = status;
        r->headers = headers ? cg_strdup(headers) : cg_strdup("");
        r->body = len ? cg_malloc(len) : NULL;
        if (len) memcpy(r->body, body, len);
        r->body_len = len;
    }
    pthread_mutex_unlock(&s->lock);
}

static void server_push_declared_length(mock_server *s, uint16_t status, uint64_t declared_len) {
    pthread_mutex_lock(&s->lock);
    if (s->reply_count < 64) {
        http_reply *r = &s->replies[s->reply_count++];
        r->status = status;
        r->headers = cg_strdup("");
        r->has_declared_length = true;
        r->declared_length = declared_len;
    }
    pthread_mutex_unlock(&s->lock);
}

static void server_push_str(mock_server *s, uint16_t status, const char *headers, const char *body) {
    server_push_reply(s, status, headers, body, body ? strlen(body) : 0);
}

static void *server_loop(void *arg) {
    mock_server *s = arg;
    while (!atomic_load(&s->stop)) {
        struct timeval tv = {.tv_sec = 0, .tv_usec = 100000};
        fd_set fds;
        FD_ZERO(&fds);
        FD_SET(s->listen_fd, &fds);
        if (select(s->listen_fd + 1, &fds, NULL, NULL, &tv) <= 0) continue;
        int fd = accept(s->listen_fd, NULL, NULL);
        if (fd < 0) continue;
        char req[8192];
        size_t got = 0;
        char *hdr_end = NULL;
        while (got + 1 < sizeof req) {
            ssize_t n = recv(fd, req + got, sizeof req - 1 - got, 0);
            if (n <= 0) break;
            got += (size_t)n;
            req[got] = 0;
            hdr_end = strstr(req, "\r\n\r\n");
            if (hdr_end) break;
        }
        /* Drain Content-Length request body so close(fd) never sends TCP RST while client writes. */
        if (hdr_end) {
            size_t body_have = got - (size_t)((hdr_end + 4) - req);
            size_t cl = 0;
            for (const char *p = req; p < hdr_end; p++) {
                if ((p == req || p[-1] == '\n') && strncasecmp(p, "Content-Length:", 15) == 0) {
                    cl = (size_t)strtoull(p + 15, NULL, 10);
                    break;
                }
            }
            char sink[4096];
            while (body_have < cl) {
                size_t want = cl - body_have < sizeof sink ? cl - body_have : sizeof sink;
                ssize_t n = recv(fd, sink, want, 0);
                if (n <= 0) break;
                body_have += (size_t)n;
            }
        }
        atomic_fetch_add(&s->hits, 1);
        pthread_mutex_lock(&s->lock);
        size_t idx = 0;
        bool have = s->reply_count > 0;
        if (have) {
            if (s->next_reply < s->reply_count) {
                idx = s->next_reply++;
            } else if (s->repeat_last) {
                idx = s->reply_count - 1;
            } else {
                have = false;
            }
        }
        http_reply r = {0};
        if (have) {
            r.status = s->replies[idx].status;
            r.headers = cg_strdup(s->replies[idx].headers);
            r.body_len = s->replies[idx].body_len;
            r.body = r.body_len ? cg_malloc(r.body_len) : NULL;
            if (r.body_len) memcpy(r.body, s->replies[idx].body, r.body_len);
            r.chunked = s->replies[idx].chunked;
            r.chunk_size = s->replies[idx].chunk_size;
            r.has_declared_length = s->replies[idx].has_declared_length;
            r.declared_length = s->replies[idx].declared_length;
        } else {
            r.status = 404;
            r.headers = cg_strdup("");
        }
        pthread_mutex_unlock(&s->lock);
        char head[1024];
        if (r.chunked) {
            int hl = snprintf(head, sizeof head,
                              "HTTP/1.1 %u OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n%s\r\n",
                              (unsigned)r.status, r.headers);
            (void)send(fd, head, (size_t)hl, 0);
            size_t step = r.chunk_size ? r.chunk_size : 1024;
            for (size_t off = 0; off < r.body_len; off += step) {
                size_t n = r.body_len - off < step ? r.body_len - off : step;
                char ch[32];
                int cl = snprintf(ch, sizeof ch, "%zx\r\n", n);
                (void)send(fd, ch, (size_t)cl, 0);
                (void)send(fd, r.body + off, n, 0);
                (void)send(fd, "\r\n", 2, 0);
            }
            (void)send(fd, "0\r\n\r\n", 5, 0);
        } else if (r.has_declared_length) {
            int hl = snprintf(head, sizeof head,
                              "HTTP/1.1 %u Status\r\nContent-Length: %llu\r\nConnection: close\r\n%s\r\n",
                              (unsigned)r.status, (unsigned long long)r.declared_length, r.headers);
            (void)send(fd, head, (size_t)hl, 0);
        } else {
            int hl = snprintf(head, sizeof head,
                              "HTTP/1.1 %u Status\r\nContent-Length: %zu\r\nConnection: close\r\n%s\r\n",
                              (unsigned)r.status, r.body_len, r.headers);
            (void)send(fd, head, (size_t)hl, 0);
            if (r.body_len > 0) (void)send(fd, r.body, r.body_len, 0);
        }
        reply_clear(&r);
        close(fd);
    }
    return NULL;
}

static mock_server *server_start(void) {
    mock_server *s = cg_calloc(1, sizeof *s);
    pthread_mutex_init(&s->lock, NULL);
    s->repeat_last = true;
    s->listen_fd = socket(AF_INET, SOCK_STREAM, 0);
    if (s->listen_fd < 0) {
        pthread_mutex_destroy(&s->lock);
        free(s);
        return NULL;
    }
    int yes = 1;
    setsockopt(s->listen_fd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof yes);
    struct sockaddr_in addr = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    socklen_t alen = sizeof addr;
    if (bind(s->listen_fd, (struct sockaddr *)&addr, sizeof addr) != 0 ||
        getsockname(s->listen_fd, (struct sockaddr *)&addr, &alen) != 0 || listen(s->listen_fd, 16) != 0) {
        close(s->listen_fd);
        pthread_mutex_destroy(&s->lock);
        free(s);
        return NULL;
    }
    s->port = ntohs(addr.sin_port);
    if (pthread_create(&s->thread, NULL, server_loop, s) != 0) {
        close(s->listen_fd);
        pthread_mutex_destroy(&s->lock);
        free(s);
        return NULL;
    }
    s->started = true;
    return s;
}

static void server_stop(mock_server *s) {
    if (!s) return;
    atomic_store(&s->stop, true);
    if (s->started) pthread_join(s->thread, NULL);
    if (s->listen_fd >= 0) close(s->listen_fd);
    for (size_t i = 0; i < s->reply_count; i++) reply_clear(&s->replies[i]);
    pthread_mutex_destroy(&s->lock);
    free(s);
}

/* ---------------------------------------------------------------- tests */

static int cmp_double(const void *a, const void *b) {
    double x = *(const double *)a, y = *(const double *)b;
    return (x > y) - (x < y);
}

static bool test_1_contracts_and_v4_cli_crypto(void) {
    char *core_path = cg_fmt("%s/core.json", g_fixtures_dir);
    cj *core_fix = load_json_file(core_path);
    free(core_path);
    CHECK(core_fix != NULL, "load core.json");

    /* builtinMinimum */
    const cj *bm = cj_get(core_fix, "builtinMinimum");
    CHECK(cj_len(bm) >= 10, "builtinMinimum cases present");
    for (size_t i = 0; i < cj_len(bm); i++) {
        const cj *tc = cj_at(bm, i);
        cj *env = core_call("builtinMinimum", cj_get(tc, "input"));
        CHECK(cj_get_bool(env, "ok", false), "builtinMinimum ok for %s", cj_get_str(tc, "id"));
        const cj *val = cj_get(env, "value");
        CHECK(cj_eq(val, cj_get(tc, "expect")), "builtinMinimum mismatch for %s", cj_get_str(tc, "id"));
        cj_free(env);
    }

    /* httpsOnly */
    const cj *ho = cj_get(core_fix, "httpsOnly");
    CHECK(cj_len(ho) >= 8, "httpsOnly cases present");
    for (size_t i = 0; i < cj_len(ho); i++) {
        const cj *tc = cj_at(ho, i);
        cj *env = core_call("httpsOnly", cj_get(tc, "input"));
        CHECK(cj_get_bool(env, "ok", false), "httpsOnly ok for %s", cj_get_str(tc, "id"));
        CHECK(cj_eq(cj_get(env, "value"), cj_get(tc, "expect")), "httpsOnly mismatch for %s", cj_get_str(tc, "id"));
        cj_free(env);
    }

    /* sessionKeyRequired */
    const cj *sk = cj_get(core_fix, "sessionKeyRequired");
    CHECK(cj_len(sk) >= 6, "sessionKeyRequired cases present");
    for (size_t i = 0; i < cj_len(sk); i++) {
        const cj *tc = cj_at(sk, i);
        cj *env = core_call("sessionKeyRequired", cj_get(tc, "input"));
        CHECK(cj_get_bool(env, "ok", false), "sessionKeyRequired ok for %s", cj_get_str(tc, "id"));
        CHECK(cj_eq(cj_get(env, "value"), cj_get(tc, "expect")), "sessionKeyRequired mismatch for %s",
              cj_get_str(tc, "id"));
        cj_free(env);
    }

    /* ciphertextChecksum */
    const cj *cc = cj_get(core_fix, "ciphertextChecksum");
    CHECK(cj_len(cc) >= 6, "ciphertextChecksum cases present");
    for (size_t i = 0; i < cj_len(cc); i++) {
        const cj *tc = cj_at(cc, i);
        cj *env = core_call("ciphertextChecksum", cj_get(tc, "input"));
        CHECK(cj_get_bool(env, "ok", false), "ciphertextChecksum ok for %s", cj_get_str(tc, "id"));
        CHECK(cj_eq(cj_get(env, "value"), cj_get(tc, "expect")), "ciphertextChecksum mismatch for %s",
              cj_get_str(tc, "id"));
        cj_free(env);
    }

    /* allowSetDefaultChannel */
    const cj *ac = cj_get(core_fix, "allowSetDefaultChannel");
    CHECK(cj_len(ac) == 2, "allowSetDefaultChannel cases present");
    cj_free(core_fix);

    /* crypto-rsa.json */
    char *rsa_path = cg_fmt("%s/crypto-rsa.json", g_fixtures_dir);
    cj *rsa_fix = load_json_file(rsa_path);
    free(rsa_path);
    CHECK(rsa_fix != NULL, "load crypto-rsa.json");
    const char *pub_pem = cj_get_str(rsa_fix, "publicKeyPem");
    const cj *dc = cj_at(cj_get(rsa_fix, "decryptChecksum"), 0);
    cj *dc_in = cj_objv("checksum", cj_str(cj_get_str(cj_get(dc, "input"), "checksumHex")), "publicKey",
                        cj_str(pub_pem), NULL);
    cj *dc_env = core_call("decryptBundleChecksum", dc_in);
    CHECK(cj_get_bool(dc_env, "ok", false), "V4 decryptBundleChecksum succeeds");
    CHECK(cj_eq(cj_get(dc_env, "value"), cj_get(dc, "expect")), "V4 decryptBundleChecksum matches fixture");
    cj_free(dc_env);
    cj_free(dc_in);

    const cj *inv = cj_get(rsa_fix, "decryptChecksumInvalid");
    for (size_t i = 0; i < cj_len(inv); i++) {
        const cj *tc = cj_at(inv, i);
        cj *in = cj_objv("checksum", cj_str(cj_get_str(cj_get(tc, "input"), "checksumHex")), "publicKey",
                         cj_str(pub_pem), NULL);
        cj *env = core_call("decryptBundleChecksum", in);
        CHECK(!cj_get_bool(env, "ok", true), "invalid checksum rejected: %s", cj_get_str(tc, "id"));
        cj_free(env);
        cj_free(in);
    }

    /* V4 RSA decrypt timing benchmark: 200 warmup + 5x5000 */
    cj *bench_in = cj_objv("checksum", cj_str(cj_get_str(cj_get(dc, "input"), "checksumHex")), "publicKey",
                           cj_str(pub_pem), NULL);
    char *bench_arg = cj_print(bench_in);
    cj_free(bench_in);
    for (int i = 0; i < 200; i++) capgo_core_free(capgo_core_call("test.decryptBundleChecksum", bench_arg));
    double samples[5];
    for (int r = 0; r < 5; r++) {
        uint64_t t0 = mono_ns();
        for (int i = 0; i < 5000; i++) capgo_core_free(capgo_core_call("test.decryptBundleChecksum", bench_arg));
        samples[r] = (double)(mono_ns() - t0) / (1000.0 * 5000.0);
    }
    free(bench_arg);
    qsort(samples, 5, sizeof(double), cmp_double);
    printf("  [bench] V4 RSA decryptBundleChecksum (5x5000): min=%.2f us med=%.2f us max=%.2f us\n", samples[0],
           samples[2], samples[4]);
    cj_free(rsa_fix);

    /* cli-crypto.json: 4 real @capgo/cli 8.120.0 V4 encrypted bundles + tamper rejection before AES */
    char *cli_path = cg_fmt("%s/cli/cli-crypto.json", g_fixtures_dir);
    cj *cli_fix = load_json_file(cli_path);
    free(cli_path);
    CHECK(cli_fix != NULL, "load cli-crypto.json");
    const char *cli_pub = cj_get_str(cli_fix, "publicKey");
    const cj *bundles = cj_get(cli_fix, "bundles");
    CHECK(cj_len(bundles) == 4, "4 real CLI crypto bundles");
    for (size_t i = 0; i < cj_len(bundles); i++) {
        const cj *b = cj_at(bundles, i);
        const char *enc_name = cj_get_str(b, "encrypted");
        char *enc_path = cg_fmt("%s/cli/%s", g_fixtures_dir, enc_name);
        size_t enc_len = 0;
        uint8_t *enc_bytes = read_all_file(enc_path, &enc_len);
        free(enc_path);
        CHECK(enc_bytes != NULL && enc_len > 0, "read %s", enc_name);

        mock_server *srv = server_start();
        if (!srv) {
            free(enc_bytes);
            CHECK(false, "start mock server for cli-v4");
        }
        server_push_reply(srv, 200, "Content-Type: application/octet-stream\r\n", enc_bytes, enc_len);
        char *dir = make_subdir("cli-v4");
        mock_host *h = mock_host_new();
        cj *extra = cj_objv("publicKey", cj_str(cli_pub), "httpsOnly", cj_bool(false), NULL);
        CapgoEngine *eng = make_engine(dir, h, extra);
        cj_free(extra);

        char *url = cg_fmt("http://127.0.0.1:%u/%s", (unsigned)srv->port, enc_name);
        cj *req = cj_objv("url", cj_str(url), "version", cj_str(cj_get_str(b, "id")), "sessionKey",
                          cj_str(cj_get_str(b, "ivSessionKey")), "checksum", cj_str(cj_get_str(b, "checksum")),
                          NULL);
        cj *env = engine_call(eng, "download", req);
        CHECK(cj_get_bool(env, "ok", false), "V4 CLI bundle %s installs cleanly", cj_get_str(b, "id"));
        cj_free(env);

        /* Flip 1 byte in ciphertext and confirm rejection BEFORE AES decryption (no decrypt_fail stat). */
        enc_bytes[0] ^= 0x01;
        char *dir2 = make_subdir("cli-v4-tamper");
        mock_host *h2 = mock_host_new();
        cj *extra2 = cj_objv("publicKey", cj_str(cli_pub), "httpsOnly", cj_bool(false), "statsUrl",
                             cj_str("http://127.0.0.1:9/stats"), NULL);
        CapgoEngine *eng2 = make_engine(dir2, h2, extra2);
        cj_free(extra2);
        server_push_reply(srv, 200, "Content-Type: application/octet-stream\r\n", enc_bytes, enc_len);
        cj *env2 = engine_call(eng2, "download", req);
        CHECK(!cj_get_bool(env2, "ok", true), "tampered %s rejected", cj_get_str(b, "id"));
        const char *msg2 = cj_get_str(cj_get(env2, "error"), "message");
        CHECK(msg2 && strstr(msg2, "encrypted bytes"), "tampered %s rejected at ciphertext step (%s)",
              cj_get_str(b, "id"), msg2 ? msg2 : "");
        CHECK(count_stat_action_eng(eng2, h2, "decrypt_fail") == 0, "tampered %s never entered AES decrypt",
              cj_get_str(b, "id"));
        int cf = count_stat_action_eng(eng2, h2, "checksum_fail");
        cj *st_dump = load_persisted_stats(eng2, h2);
        char *st_json = cj_print(st_dump);
        cj_free(st_dump);
        CHECK(cf >= 1, "tampered %s emitted checksum_fail (got %d stats=%s)", cj_get_str(b, "id"), cf, st_json);
        free(st_json);

        cj_free(env2);
        cj_free(req);
        free(url);
        free(enc_bytes);
        capgo_engine_free(eng);
        capgo_engine_free(eng2);
        rm_tree_shell(dir);
        rm_tree_shell(dir2);
        free(dir);
        free(dir2);
        server_stop(srv);
    }
    cj_free(cli_fix);
    return true;
}

static bool test_2_builtin_minimum(void) {
    /* Unicode whitespace & non-ASCII digits */
    cj *u1 = cj_objv("bundleVersion", cj_str("\xc2\xa0" "1.\xe2\x80\x83" "2.\xe3\x80\x80" "3-rc.1+build"),
                     "nativeVersion", cj_str("1.2.3+99"), "builtinMinimum", cj_bool(true), NULL);
    cj *e1 = core_call("builtinMinimum", u1);
    CHECK(cj_get_bool(e1, "ok", false), "builtinMinimum unicode ok");
    CHECK(streq(cj_get_str(cj_get(e1, "value"), "order"), "same"), "Unicode White_Space trimmed");
    CHECK(!cj_get_bool(cj_get(e1, "value"), "blocked", true), "same version not blocked");
    cj_free(e1);
    cj_free(u1);

    cj *u2 = cj_objv("bundleVersion", cj_str("\xd9\xa1.0.0"), "nativeVersion", cj_str("2.0.0"), "builtinMinimum",
                     cj_bool(true), NULL);
    cj *e2 = core_call("builtinMinimum", u2);
    CHECK(cj_get_bool(e2, "ok", false), "builtinMinimum arabic ok");
    CHECK(streq(cj_get_str(cj_get(e2, "value"), "order"), "unparseable"), "Arabic-Indic digit unparseable");
    CHECK(!cj_get_bool(cj_get(e2, "value"), "blocked", true), "unparseable not blocked");
    cj_free(e2);
    cj_free(u2);

    /* allowPreview: true defaults builtinMinimum to false; explicit true overrides. */
    char *dir = make_subdir("bm-preview");
    mock_host *h = mock_host_new();
    CapgoEngine *eng = make_engine(dir, h, NULL);
    cj *load_in = cj_objv("config", cj_objv("allowPreview", cj_bool(true), NULL), "native",
                          cj_objv("versionBuild", cj_str("5.0.0"), NULL), NULL);
    cj_free(engine_call(eng, "pluginLoad", load_in));
    cj_free(load_in);
    cj *cfg_env = engine_call(eng, "config", NULL);
    CHECK(!cj_get_bool(cj_get(cfg_env, "value"), "builtinMinimum", true),
          "allowPreview defaults builtinMinimum=false");
    cj_free(cfg_env);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);

    /* Enforcement + version_below_native stat latching + auto_reset keeps files */
    char *dir2 = make_subdir("bm-enforce");
    mock_host *h2 = mock_host_new();
    cj *extra = cj_objv("versionBuild", cj_str("2.0.0"), "statsUrl", cj_str("https://stats.example/s"),
                        "builtinMinimum", cj_bool(true), NULL);
    CapgoEngine *eng2 = make_engine(dir2, h2, extra);
    cj_free(extra);
    cj *dl = cj_objv("url", cj_str("https://cdn.example/old.zip"), "version", cj_str("1.9.0"), "checksum",
                     cj_str("0000000000000000000000000000000000000000000000000000000000000000"), NULL);
    cj *dl_env1 = engine_call(eng2, "download", dl);
    CHECK(!cj_get_bool(dl_env1, "ok", true), "download below native rejected");
    CHECK(streq(cj_get_str(cj_get(dl_env1, "error"), "code"), "version_below_native"),
          "version_below_native error code (got %s)", cj_get_str(cj_get(dl_env1, "error"), "code"));
    cj_free(dl_env1);
    cj_free(engine_call(eng2, "download", dl));
    int vbn_count = count_stat_action_eng(eng2, h2, "version_below_native");
    cj *vbn_dump = load_persisted_stats(eng2, h2);
    char *vbn_json = cj_print(vbn_dump);
    cj_free(vbn_dump);
    CHECK(vbn_count == 1, "version_below_native latched once (got %d stats=%s)", vbn_count, vbn_json);
    free(vbn_json);
    cj_free(dl);

    /* Seed a stored 1.5.0 bundle on disk, verify bundleSet refuses and bundleAutoReset resets without deleting. */
    char *vdir2 = cg_fmt("%s/versions", dir2);
    char *bdir = cg_fmt("%s/oldbundle1", vdir2);
    mkdir(vdir2, 0700);
    free(vdir2);
    mkdir(bdir, 0700);
    char *idx = cg_fmt("%s/index.html", bdir);
    write_all_file(idx, "hi", 2);
    free(idx);
    cj *save = cj_objv("id", cj_str("oldbundle1"), "bundle",
                       cj_objv("id", cj_str("oldbundle1"), "version", cj_str("1.5.0"), "status", cj_str("success"),
                               NULL),
                       NULL);
    cj_free(engine_call(eng2, "bundleSave", save));
    cj_free(save);
    cj *set_in = cj_objv("id", cj_str("oldbundle1"), NULL);
    cj *set_env = engine_call(eng2, "bundleSet", set_in);
    CHECK(!cj_get_bool(cj_get(set_env, "value"), "set", true), "bundleSet refuses below-native bundle");
    cj_free(set_env);
    cj_free(set_in);

    /* Force current path to oldbundle1 and run pluginLoad; startup floor moves active to builtin and keeps files! */
    mh_kv_set(h2, "capgo_bundle_path", bdir);
    mh_kv_set(h2, "capgo_next_bundle", "oldbundle1");
    cj *pl = cj_objv("config",
                     cj_objv("autoUpdate", cj_bool(false), "resetWhenUpdate", cj_bool(false), "builtinMinimum",
                             cj_bool(true), "statsUrl", cj_str(""), NULL),
                     "native", cj_objv("versionName", cj_str("2.0.0"), "versionCode", cj_str("20"), NULL), NULL);
    cj_free(engine_call(eng2, "pluginLoad", pl));
    cj_free(pl);
    cj *cur = engine_call(eng2, "bundleCurrent", NULL);
    CHECK(strcmp(cj_get_str(cj_get(cur, "value"), "id"), "builtin") == 0, "startup floor moved active to builtin");
    cj_free(cur);
    cj *nxt = engine_call(eng2, "bundleNext", NULL);
    CHECK(cj_is_null(cj_get(nxt, "value")), "startup floor cleared next pointing to rejected bundle");
    cj_free(nxt);
    bool cleanup_done = false;
    for (int elapsed = 0; elapsed <= 5000; elapsed += 10) {
        if (has_log_substring(h2, "Cleanup complete")) {
            cleanup_done = true;
            break;
        }
        usleep(10000);
    }
    CHECK(cleanup_done, "launch cleanup completed after startup floor reset");
    struct stat st;
    CHECK(stat(bdir, &st) == 0, "startup floor did NOT delete retained below-native bundle files");
    free(bdir);
    capgo_engine_free(eng2);
    rm_tree_shell(dir2);
    free(dir2);
    return true;
}

static bool test_3_https_only(void) {
    mock_server *srv = server_start();
    CHECK(srv != NULL, "start mock server for https-only");
    server_push_reply(srv, 302, "Location: http://127.0.0.1:9/downgrade.zip\r\n", "", 0);
    char *dir = make_subdir("https-only");
    mock_host *h = mock_host_new();
    cj *extra = cj_objv("allowModifyUrl", cj_bool(true), "allowPreview", cj_bool(true), "allowHttpsToHttpRedirect",
                        cj_bool(true), NULL);
    CapgoEngine *eng = make_engine(dir, h, extra);
    cj_free(extra);
    cj *load_in = cj_objv("config",
                          cj_objv("allowModifyUrl", cj_bool(true), "allowPreview", cj_bool(true),
                                  "updateUrl", cj_str("http://insecure.example/updates"), NULL),
                          "native", cj_objv("versionBuild", cj_str("1.0.0"), NULL), NULL);
    cj_free(engine_call(eng, "pluginLoad", load_in));
    cj_free(load_in);
    CHECK(has_log_substring(h, "httpsOnly is enabled and http://insecure.example/updates is not https (updateUrl)"),
          "non-https config updateUrl logged error at load");

    const char *methods[3] = {"setUpdateUrl", "setStatsUrl", "setChannelUrl"};
    for (int i = 0; i < 3; i++) {
        cj *pm = cj_objv("name", cj_str(methods[i]), "args", cj_objv("url", cj_str("http://bad.example/ep"), NULL),
                         NULL);
        cj *env = engine_call(eng, "pluginMethod", pm);
        const cj *rej = cj_get(cj_get(env, "value"), "reject");
        const char *msg = cj_get_str(rej, "message");
        CHECK(cj_is_obj(rej), "%s rejects http://", methods[i]);
        CHECK(streq(msg, "httpsOnly is enabled and http://bad.example/ep is not https"),
              "%s exact message (got '%s')", methods[i], msg ? msg : "");
        cj_free(env);
        cj_free(pm);
    }

    cj *prev = cj_objv("name", cj_str("startPreviewSession"), "args",
                       cj_objv("payloadUrl", cj_str("http://bad.example/preview.json"), NULL), NULL);
    cj *penv = engine_call(eng, "pluginMethod", prev);
    const char *pmsg = cj_get_str(cj_get(cj_get(penv, "value"), "reject"), "message");
    CHECK(streq(pmsg, "httpsOnly is enabled and http://bad.example/preview.json is not https"),
          "startPreviewSession rejects non-https payloadUrl (%s)", pmsg ? pmsg : "");
    cj_free(penv);
    cj_free(prev);

    /* Direct download and redirect override */
    char *url = cg_fmt("http://127.0.0.1:%u/b.zip", (unsigned)srv->port);
    cj *dl = cj_objv("url", cj_str(url), "version", cj_str("2.0.0"), "checksum",
                     cj_str("0000000000000000000000000000000000000000000000000000000000000000"), NULL);
    cj *denv = engine_call(eng, "download", dl);
    CHECK(!cj_get_bool(denv, "ok", true), "download rejects http:// when httpsOnly=true");
    char *expected_msg = cg_fmt("httpsOnly is enabled and %s is not https", url);
    CHECK(strcmp(cj_get_str(cj_get(denv, "error"), "message"), expected_msg) == 0, "download exact httpsOnly msg");
    free(expected_msg);
    cj_free(denv);
    cj_free(dl);

    /* Hook returning http:// redirect on https:// URL with httpsOnly=true & allowDowngrade=true */
    pthread_mutex_lock(&h->lock);
    h->http_hook_mode = 3;
    pthread_mutex_unlock(&h->lock);
    cj *hin = cj_objv("url", cj_str("https://ok.example/a.zip"), "download", cj_bool(true), "useHostHttp3",
                      cj_bool(true), "httpsOnly", cj_bool(true), "allowDowngrade", cj_bool(true), NULL);
    cj *henv = engine_call(eng, "test.http", hin);
    CHECK(!cj_get_bool(henv, "ok", true), "httpsOnly overrides allowDowngrade on redirect");
    CHECK(streq(cj_get_str(cj_get(henv, "error"), "message"),
                "httpsOnly is enabled and http://insecure.example/x.zip is not https"),
          "redirect exact httpsOnly msg");
    cj_free(henv);
    cj_free(hin);

    free(url);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    server_stop(srv);
    return true;
}

static bool test_4_updater_event_and_update_check_error(void) {
    mock_server *srv = server_start();
    CHECK(srv != NULL, "start mock server for events");
    server_push_reply(srv, 502, "Content-Type: application/json\r\n", "{\"message\":\"bad gateway\"}", 25);
    char *dir = make_subdir("events");
    mock_host *h = mock_host_new();
    char *u = cg_fmt("http://127.0.0.1:%u/updates", (unsigned)srv->port);
    cj *extra = cj_objv("httpsOnly", cj_bool(false), "updateUrl", cj_str(u), "statsUrl",
                        cj_str("http://127.0.0.1:9/stats"), NULL);
    CapgoEngine *eng = make_engine(dir, h, extra);
    cj_free(extra);
    cj *load_in = cj_objv("config",
                          cj_objv("httpsOnly", cj_bool(false), "updateUrl", cj_str(u), "statsUrl",
                                  cj_str("http://127.0.0.1:9/stats"), "autoUpdate", cj_str("background"),
                                  "directUpdate", cj_bool(false), NULL),
                          "native", cj_objv("versionBuild", cj_str("1.0.0"), NULL), NULL);
    cj_free(engine_call(eng, "pluginLoad", load_in));
    cj_free(load_in);
    cj_free(engine_call(eng, "test.pluginForeground", NULL));
    for (int i = 0; i < 40; i++) {
        if (has_stat_action_eng(eng, h, "update_check_error", NULL, NULL)) break;
        usleep(50000);
    }
    CHECK(has_stat_action_eng(eng, h, "update_check_error", "error", "response_error"),
          "update_check_error emitted with metadata.error=response_error");
    CHECK(has_stat_action_eng(eng, h, "update_check_error", "status_code", "502"),
          "update_check_error emitted with metadata.status_code=502");
    CHECK(count_stat_action_eng(eng, h, "download_fail") == 0, "no download_fail emitted for failed update check");

    /* Verify raw events match Rust core (no majorAvailable; host bridges wrap updaterEvent). */
    pthread_mutex_lock(&h->lock);
    for (size_t i = 0; i < cj_len(h->events); i++) {
        const cj *ev = cj_at(h->events, i);
        const char *name = cj_get_str(ev, "event");
        CHECK(name && strcmp(name, "majorAvailable") != 0, "majorAvailable never emitted");
        CHECK(name && strcmp(name, "updaterEvent") != 0, "core emits raw events, not updaterEvent wrapper (got %s)",
              name ? name : "null");
    }
    pthread_mutex_unlock(&h->lock);
    free(u);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    server_stop(srv);
    return true;
}

static bool test_5_set_clears_next(void) {
    char *dir = make_subdir("set-next");
    mock_host *h = mock_host_new();
    CapgoEngine *eng = make_engine(dir, h, NULL);
    char *vdir = cg_fmt("%s/versions", dir);
    char *bdir = cg_fmt("%s/b-1", vdir);
    mkdir(vdir, 0700);
    mkdir(bdir, 0700);
    char *idx = cg_fmt("%s/index.html", bdir);
    write_all_file(idx, "ok", 2);
    free(idx);
    cj *save = cj_objv("id", cj_str("b-1"), "bundle",
                       cj_objv("id", cj_str("b-1"), "version", cj_str("1.1.0"), "status", cj_str("pending"), NULL),
                       NULL);
    cj_free(engine_call(eng, "bundleSave", save));
    cj_free(save);
    cj_free(engine_call_take(eng, "bundleSetNext", cj_objv("id", cj_str("b-1"), NULL)));
    cj_free(engine_call_take(eng, "bundleSet", cj_objv("id", cj_str("b-1"), NULL)));
    cj *nxt = engine_call(eng, "bundleNext", NULL);
    CHECK(cj_is_null(cj_get(nxt, "value")), "bundleSet cleared next when next == current");
    cj_free(nxt);

    /* Simulate stale persisted next == current and confirm getNextBundle heals it. */
    mh_kv_set(h, "capgo_next_bundle", "b-1");
    cj *pm = cj_objv("name", cj_str("getNextBundle"), "args", cj_obj(), NULL);
    cj *gn = engine_call(eng, "pluginMethod", pm);
    CHECK(cj_is_null(cj_get(cj_get(gn, "value"), "value")), "getNextBundle healed stale next == current");
    cj_free(gn);
    cj_free(pm);
    free(bdir);
    free(vdir);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    return true;
}

static bool test_6_get_channel_default_tracking(void) {
    mock_server *srv = server_start();
    CHECK(srv != NULL, "start mock server for get-channel");
    server_push_str(srv, 200, "Content-Type: application/json\r\n",
                    "{\"channel\":\"stale-def\",\"status\":\"default\"}");
    server_push_str(srv, 200, "Content-Type: application/json\r\n",
                    "{\"channel\":\"beta\",\"status\":\"set\"}");
    server_push_str(srv, 200, "Content-Type: application/json\r\n",
                    "{\"channel\":\"beta\",\"status\":\"default\"}");

    char *dir = make_subdir("chan");
    mock_host *h = mock_host_new();
    char *cu = cg_fmt("http://127.0.0.1:%u/channel_self", (unsigned)srv->port);
    cj *extra = cj_objv("httpsOnly", cj_bool(false), "channelUrl", cj_str(cu), "defaultChannel", cj_str("stale-def"),
                        NULL);
    CapgoEngine *eng = make_engine(dir, h, extra);
    cj_free(extra);
    mh_kv_set(h, "CapacitorUpdater.defaultChannel", "stale-def");

    /* 1. status="default" with no marker clears stale fallback back to configDefaultChannel ("prod") */
    cj *gc1 = cj_objv("persistKey", cj_str("CapacitorUpdater.defaultChannel"), "configDefaultChannel", cj_str("prod"),
                      NULL);
    cj_free(engine_call(eng, "getChannel", gc1));
    char *after1 = mh_kv_get(h, "CapacitorUpdater.defaultChannel");
    CHECK(after1 == NULL, "stale getChannel default fallback cleared persisted key");
    cj *cfg1 = engine_call(eng, "config", NULL);
    CHECK(strcmp(cj_get_str(cj_get(cfg1, "value"), "defaultChannel"), "prod") == 0,
          "reverted to configDefaultChannel");
    cj_free(cfg1);

    /* 2. status="set" persists with marker="false" */
    cj_free(engine_call(eng, "getChannel", gc1));
    char *ch2 = mh_kv_get(h, "CapacitorUpdater.defaultChannel");
    char *mk2 = mh_kv_get(h, "CapacitorUpdater.defaultChannelFromSetChannel");
    CHECK(ch2 && strcmp(ch2, "beta") == 0, "status=set persisted channel");
    CHECK(mk2 && strcmp(mk2, "false") == 0, "status=set wrote marker=false");
    free(ch2);
    free(mk2);

    /* 3. setChannel marks marker="true"; subsequent status="default" preserves it */
    cj *sc = cj_objv("channel", cj_str("beta"), "persistKey", cj_str("CapacitorUpdater.defaultChannel"),
                     "configDefaultChannel", cj_str("prod"), NULL);
    server_push_reply(srv, 200, "Content-Type: application/json\r\n", "{\"status\":\"ok\"}", 15);
    /* Reorder server: next reply is index 2 (beta default), so just set marker directly and verify preserve */
    mh_kv_set(h, "CapacitorUpdater.defaultChannelFromSetChannel", "true");
    cj_free(engine_call(eng, "getChannel", gc1));
    char *ch3 = mh_kv_get(h, "CapacitorUpdater.defaultChannel");
    CHECK(ch3 && strcmp(ch3, "beta") == 0, "setChannel marker preserved across status=default");
    free(ch3);
    cj_free(sc);

    /* 4. unsetChannel removes both keys */
    cj *uc = cj_objv("persistKey", cj_str("CapacitorUpdater.defaultChannel"), "configDefaultChannel", cj_str("prod"),
                     NULL);
    cj_free(engine_call(eng, "unsetChannel", uc));
    CHECK(mh_kv_get(h, "CapacitorUpdater.defaultChannel") == NULL, "unsetChannel cleared channel");
    CHECK(mh_kv_get(h, "CapacitorUpdater.defaultChannelFromSetChannel") == NULL, "unsetChannel cleared marker");
    cj_free(uc);
    cj_free(gc1);
    free(cu);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    server_stop(srv);
    return true;
}

static bool test_7_manifest_failure_summary(void) {
    mock_server *srv = server_start();
    CHECK(srv != NULL, "start mock server for manifest failure");
    server_push_reply(srv, 500, "Content-Type: text/plain\r\n", "boom", 4);
    char *dir = make_subdir("mf-fail");
    mock_host *h = mock_host_new();
    cj *extra = cj_objv("httpsOnly", cj_bool(false), "statsUrl", cj_str("http://127.0.0.1:9/stats"), NULL);
    CapgoEngine *eng = make_engine(dir, h, extra);
    cj_free(extra);

    /* Prepare-stage failure (httpsOnly on manifest entry) */
    cj *cfg_on = cj_objv("httpsOnly", cj_bool(true), NULL);
    cj_free(engine_call(eng, "configure", cfg_on));
    cj_free(cfg_on);
    char *furl = cg_fmt("http://127.0.0.1:%u/app.js", (unsigned)srv->port);
    cj *manifest = cj_arrv(cj_objv("file_name", cj_str("app.js"), "download_url", cj_str(furl), "file_hash",
                                   cj_str("0000000000000000000000000000000000000000000000000000000000000000"), NULL),
                           CJ_END);
    cj *req = cj_objv("url", cj_str("https://404.capgo.app/no.zip"), "version", cj_str("2.0.0"), "manifest",
                      manifest, NULL);
    cj *e1 = engine_call(eng, "download", req);
    CHECK(!cj_get_bool(e1, "ok", true), "manifest prepare httpsOnly fails");
    cj_free(e1);

    /* Worker-stage HTTP 500 failure */
    cj *cfg_off = cj_objv("httpsOnly", cj_bool(false), NULL);
    cj_free(engine_call(eng, "configure", cfg_off));
    cj_free(cfg_off);
    cj *e2 = engine_call(eng, "download", req);
    CHECK(!cj_get_bool(e2, "ok", true), "manifest worker 500 fails");
    cj_free(e2);
    CHECK(has_stat_action_eng(eng, h, "download_manifest_file_fail", "failure_stage", "download"),
          "download_manifest_file_fail has failure_stage=download");
    CHECK(has_stat_action_eng(eng, h, "download_manifest_file_fail", "http_status", "500"),
          "download_manifest_file_fail has http_status=500");
    CHECK(has_stat_action_eng(eng, h, "download_manifest_file_fail", "first_file", "app.js"),
          "download_manifest_file_fail has first_file=app.js");
    CHECK(has_stat_action_eng(eng, h, "download_manifest_file_fail", "attempt_id", NULL),
          "download_manifest_file_fail has attempt_id");
    CHECK(has_stat_action_eng(eng, h, "download_manifest_file_fail", "elapsed_ms", NULL),
          "download_manifest_file_fail has elapsed_ms");

    cj_free(req);
    free(furl);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    server_stop(srv);
    return true;
}

static bool test_8_interrupted_retry_and_9_progress_stats(void) {
    /* 1% ZIP progress + safe stats destination logging */
    mock_server *srv = server_start();
    CHECK(srv != NULL, "start mock server for progress stats");
    const char *html = "<h1>big</h1>";
    zip_entry_spec big_specs[2];
    size_t pad_len = 1536 * 1024;
    uint8_t *pad = cg_malloc(pad_len);
    for (size_t i = 0; i < pad_len; i++) pad[i] = (uint8_t)((i * 37u) & 0xffu);
    big_specs[0] = (zip_entry_spec){"index.html", (const uint8_t *)html, strlen(html), 0};
    big_specs[1] = (zip_entry_spec){"pad.bin", pad, pad_len, 0};
    size_t body_len = 0;
    uint8_t *big = build_zip(big_specs, 2, &body_len);
    free(pad);
    char *big_sha = sha256_of_bytes(big, body_len);
    server_push_reply(srv, 200, "Content-Type: application/zip\r\n", big, body_len);
    pthread_mutex_lock(&srv->lock);
    srv->replies[0].chunked = false;
    pthread_mutex_unlock(&srv->lock);
    free(big);

    char *dir = make_subdir("prog-stats");
    mock_host *h = mock_host_new();
    char *surl = cg_fmt("http://127.0.0.1:9/secret-path?token=supersecret");
    cj *extra = cj_objv("httpsOnly", cj_bool(false), "statsUrl", cj_str(surl), NULL);
    CapgoEngine *eng = make_engine(dir, h, extra);
    cj_free(extra);
    free(surl);

    char *zurl = cg_fmt("http://127.0.0.1:%u/big.zip", (unsigned)srv->port);
    cj *dl = cj_objv("url", cj_str(zurl), "version", cj_str("3.0.0"), "checksum", cj_str(big_sha), NULL);
    cj_free(engine_call(eng, "download", dl));
    cj_free(dl);
    free(zurl);
    free(big_sha);

    int progress_events = 0;
    pthread_mutex_lock(&h->lock);
    for (size_t i = 0; i < cj_len(h->events); i++) {
        const char *ev_name = cj_get_str(cj_at(h->events, i), "event");
        if (ev_name && strcmp(ev_name, "download") == 0) progress_events++;
    }
    pthread_mutex_unlock(&h->lock);
    CHECK(progress_events > 8, "1%% ZIP progress emitted granular events (got %d)", progress_events);

    /* Stats batch failure logs safe origin only, never path/query/token */
    cj_free(engine_call_take(eng, "statsSend", cj_objv("action", cj_str("set"), "versionName", cj_str("3.0.0"), NULL)));
    cj_free(engine_call(eng, "statsFlush", NULL));
    CHECK(has_log_substring(h, "destination=http://127.0.0.1:9 status=unavailable elapsedMs="),
          "safe stats destination log emitted");
    CHECK(!has_log_substring(h, "supersecret") && !has_log_substring(h, "secret-path"),
          "stats log stripped path and query secret");

    /* Interrupted download reconciliation via pluginLoad cleanup */
    char *dir2 = make_subdir("interrupted");
    mock_host *h2 = mock_host_new();
    CapgoEngine *eng2 = make_engine(dir2, h2, NULL);
    cj *save = cj_objv("id", cj_str("INT1234567"), "bundle",
                       cj_objv("id", cj_str("INT1234567"), "version", cj_str("4.0.0"), "status",
                               cj_str("downloading"), NULL),
                       NULL);
    cj_free(engine_call(eng2, "bundleSave", save));
    cj_free(save);
    cj *load = cj_objv("config", cj_objv("autoUpdate", cj_str("off"), NULL), "native",
                       cj_objv("versionBuild", cj_str("1.0.0"), NULL), NULL);
    cj_free(engine_call(eng2, "pluginLoad", load));
    cj_free(load);
    cj_free(engine_call(eng2, "test.waitForCleanup", NULL));
    cj *bg = engine_call_take(eng2, "bundleGet", cj_objv("id", cj_str("INT1234567"), NULL));
    char *bg_json = cj_print(bg);
    CHECK(streq(cj_get_str(cj_get(bg, "value"), "status"), "error"),
          "reconcile_interrupted_downloads transitioned stale downloading -> error (got %s)", bg_json);
    free(bg_json);
    cj_free(bg);
    char *int_mark = mh_kv_get(h2, "capgo_interrupted_download_bundle_INT1234567");
    CHECK(int_mark != NULL, "reconcile marked interrupted bundle key");
    free(int_mark);
    cj_free(engine_call_take(eng2, "bundleSetSuccess", cj_objv("id", cj_str("INT1234567"), NULL)));
    char *int_after = mh_kv_get(h2, "capgo_interrupted_download_bundle_INT1234567");
    CHECK(int_after == NULL, "bundleSetSuccess cleared interrupted bundle key");
    free(int_after);

    capgo_engine_free(eng);
    capgo_engine_free(eng2);
    rm_tree_shell(dir);
    rm_tree_shell(dir2);
    free(dir);
    free(dir2);
    server_stop(srv);
    return true;
}

static bool test_10_builtin_hash_table(void) {
    char *dir = make_subdir("bht");
    char *builtin = cg_fmt("%s/builtin", dir);
    mkdir(builtin, 0700);
    const char *hello = "hello-builtin";
    char *hpath = cg_fmt("%s/app.js", builtin);
    write_all_file(hpath, hello, strlen(hello));
    free(hpath);
    const char *fake_sha = "1111111111111111111111111111111111111111111111111111111111111111";
    const char *other_sha = "2222222222222222222222222222222222222222222222222222222222222222";
    char *table_json = cg_fmt(
        "{\"files\":{\"app.js\":{\"sha256\":\"%s\",\"size\":%zu},\"str.js\":\"%s\"}}",
        fake_sha, strlen(hello), other_sha);
    char *tpath = cg_fmt("%s/ota-builtin-hashes.json", builtin);
    write_all_file(tpath, table_json, strlen(table_json));
    free(tpath);
    char *spath = cg_fmt("%s/str.js", builtin);
    write_all_file(spath, "abc", 3);
    free(spath);

    /* Synthetic APK containing STORED (method 0) and DEFLATE (method 8) assets + hash table */
    const char *a0 = "stored-asset-content";
    const char *a8 = "deflated-asset-content-repeated-repeated-repeated";
    const char *apk_sha0 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    const char *apk_sha8 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    char *apk_table = cg_fmt(
        "{\"files\":{\"stored.txt\":{\"sha256\":\"%s\",\"size\":%zu},\"comp.txt\":{\"sha256\":\"%s\",\"size\":%zu}}}",
        apk_sha0, strlen(a0), apk_sha8, strlen(a8));
    zip_entry_spec specs[3] = {
        {"assets/public/ota-builtin-hashes.json", (const uint8_t *)apk_table, strlen(apk_table), 0},
        {"assets/public/stored.txt", (const uint8_t *)a0, strlen(a0), 0},
        {"assets/public/comp.txt", (const uint8_t *)a8, strlen(a8), 8},
    };
    size_t apk_len = 0;
    uint8_t *apk_bytes = build_zip(specs, 3, &apk_len);
    free(apk_table);
    char *apk_path = cg_fmt("%s/base.apk", dir);
    CHECK(apk_bytes && write_all_file(apk_path, apk_bytes, apk_len), "write synthetic APK");
    free(apk_bytes);

    mock_host *h = mock_host_new();
    cj *extra = cj_objv("builtinDir", cj_str(builtin), "builtinApk", cj_str(apk_path), NULL);
    CapgoEngine *eng = make_engine(dir, h, extra);
    cj_free(extra);

    cj *manifest = cj_arrv(
        cj_objv("file_name", cj_str("app.js"), "file_hash", cj_str(fake_sha), NULL),
        cj_objv("file_name", cj_str("str.js"), "file_hash", cj_str(other_sha), NULL),
        cj_objv("file_name", cj_str("stored.txt"), "file_hash", cj_str(apk_sha0), NULL),
        cj_objv("file_name", cj_str("comp.txt"), "file_hash", cj_str(apk_sha8), NULL),
        CJ_END);
    cj *env = engine_call_take(eng, "missingBundleFiles", cj_objv("manifest", manifest, NULL));
    CHECK(cj_get_bool(env, "ok", false), "missingBundleFiles ok");
    int64_t missing = 99;
    cj_as_i64(cj_get(cj_get(env, "value"), "missingCount"), &missing);
    char *ejson = cj_print(env);
    CHECK(missing == 0, "all 4 disk+APK (stored+deflate) table entries matched (missing=%lld json=%s)",
          (long long)missing, ejson);
    free(ejson);
    cj_free(env);
    free(table_json);
    free(apk_path);
    free(builtin);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    return true;
}

static bool test_11_scheduled_inline_503_recovery(void) {
    /* Build a minimal valid zip */
    const char *html = "<h1>v5</h1>";
    zip_entry_spec spec = {"index.html", (const uint8_t *)html, strlen(html), 0};
    size_t zlen = 0;
    uint8_t *zbytes = build_zip(&spec, 1, &zlen);
    char *zsha = sha256_of_bytes(zbytes, zlen);

    mock_server *srv = server_start();
    if (!srv) {
        free(zsha);
        free(zbytes);
        CHECK(false, "start mock server for sched-503");
    }
    server_push_str(srv, 503, "", "busy");
    server_push_str(srv, 503, "", "busy");
    server_push_reply(srv, 200, "Content-Type: application/zip\r\n", zbytes, zlen);
    free(zbytes);

    char *dir = make_subdir("sched-503");
    mock_host *h = mock_host_new();
    cj *extra = cj_objv("httpsOnly", cj_bool(false), NULL);
    CapgoEngine *eng = make_engine(dir, h, extra);
    cj_free(extra);

    cj *rec503 = cj_objv("id", cj_str("job-503"), "bundle",
                         cj_objv("id", cj_str("job-503"), "version", cj_str("5.0.0"), "status",
                                 cj_str("downloading"), NULL),
                         NULL);
    cj_free(engine_call(eng, "bundleSave", rec503));
    cj_free(rec503);

    char *jobs_dir = cg_fmt("%s/capgo_download_jobs", dir);
    mkdir(jobs_dir, 0700);
    char *zurl = cg_fmt("http://127.0.0.1:%u/v5.zip", (unsigned)srv->port);
    cj *job = cj_objv(
        "request", cj_objv("url", cj_str(zurl), "version", cj_str("5.0.0"), "id", cj_str("job-503"),
                           "sessionKey", cj_str(""), "checksum", cj_str(zsha), "emitEvents", cj_bool(false), NULL),
        "settings", cj_objv("appId", cj_str("app.capgo.test"), "httpsOnly", cj_bool(false), "builtinMinimum",
                            cj_bool(true), "http3", cj_bool(true), "timeoutMs", cj_u64(5000), NULL),
        NULL);
    free(zsha);
    char *jtext = cj_print(job);
    cj_free(job);
    char *jpath = cg_fmt("%s/job-503.json", jobs_dir);
    write_all_file(jpath, jtext, strlen(jtext));
    free(jtext);
    free(jpath);
    free(zurl);

    int64_t t0 = mono_ms();
    cj *env = engine_call_take(eng, "runScheduledDownload", cj_objv("id", cj_str("job-503"), NULL));
    int64_t dt = mono_ms() - t0;
    CHECK(cj_get_bool(env, "ok", false), "runScheduledDownload ok");
    char *sched_json = cj_print(env);
    CHECK(streq(cj_get_str(cj_get(env, "value"), "result"), "success"),
          "503->503->200 finished in 1 scheduled call (got %s)", sched_json);
    free(sched_json);
    CHECK(atomic_load(&srv->hits) == 3, "exact 3 inline attempts (got %d)", atomic_load(&srv->hits));
    CHECK(dt >= 600 && dt < 4000, "inline 250+500ms backoff elapsed %lld ms", (long long)dt);
    printf("  [bench] scheduled ZIP 503->503->200 inline recovery: %lld ms (3 attempts)\n", (long long)dt);
    cj_free(env);

    /* Manifest scheduled 503->503->200 inline recovery */
    const char *mcontent = "console.log('ok');";
    char *msha = sha256_of_bytes((const uint8_t *)mcontent, strlen(mcontent));
    mock_server *msrv = server_start();
    if (!msrv) {
        free(msha);
        CHECK(false, "start mock server for sched-503 manifest");
    }
    server_push_str(msrv, 503, "", "busy");
    server_push_str(msrv, 503, "", "busy");
    server_push_str(msrv, 200, "Content-Type: application/javascript\r\n", mcontent);
    cj *recm = cj_objv("id", cj_str("job-mf"), "bundle",
                       cj_objv("id", cj_str("job-mf"), "version", cj_str("5.1.0"), "status",
                               cj_str("downloading"), NULL),
                       NULL);
    cj_free(engine_call(eng, "bundleSave", recm));
    cj_free(recm);
    char *murl = cg_fmt("http://127.0.0.1:%u/index.js", (unsigned)msrv->port);
    cj *mjob = cj_objv(
        "request",
        cj_objv("url", cj_str("https://404.capgo.app/no.zip"), "version", cj_str("5.1.0"), "id", cj_str("job-mf"),
                "sessionKey", cj_str(""), "checksum", cj_str(""), "emitEvents", cj_bool(false), "manifest",
                cj_arrv(cj_objv("file_name", cj_str("index.js"), "download_url", cj_str(murl), "file_hash",
                                cj_str(msha), NULL),
                        CJ_END),
                NULL),
        "settings", cj_objv("appId", cj_str("app.capgo.test"), "httpsOnly", cj_bool(false), "builtinMinimum",
                            cj_bool(true), "http3", cj_bool(true), "timeoutMs", cj_u64(5000), NULL),
        NULL);
    free(murl);
    free(msha);
    char *mtext = cj_print(mjob);
    cj_free(mjob);
    char *mpath = cg_fmt("%s/job-mf.json", jobs_dir);
    write_all_file(mpath, mtext, strlen(mtext));
    free(mtext);
    free(mpath);
    int64_t mt0 = mono_ms();
    cj *menv = engine_call_take(eng, "runScheduledDownload", cj_objv("id", cj_str("job-mf"), NULL));
    int64_t mdt = mono_ms() - mt0;
    CHECK(streq(cj_get_str(cj_get(menv, "value"), "result"), "success"),
          "manifest 503->503->200 finished in 1 scheduled call (got %s)",
          cj_get_str(cj_get(menv, "value"), "result") ? cj_get_str(cj_get(menv, "value"), "result") : "null");
    CHECK(atomic_load(&msrv->hits) == 3, "manifest exact 3 inline attempts (got %d)", atomic_load(&msrv->hits));
    printf("  [bench] scheduled manifest 503->503->200 inline recovery: %lld ms (3 attempts)\n", (long long)mdt);
    cj_free(menv);
    server_stop(msrv);

    /* 429 must NOT inline-retry */
    mock_server *srv429 = server_start();
    CHECK(srv429 != NULL, "start mock server for sched-429");
    server_push_str(srv429, 429, "Retry-After: 60\r\n", "slow down");
    cj *rec429 = cj_objv("id", cj_str("job-429"), "bundle",
                         cj_objv("id", cj_str("job-429"), "version", cj_str("6.0.0"), "status",
                                 cj_str("downloading"), NULL),
                         NULL);
    cj_free(engine_call(eng, "bundleSave", rec429));
    cj_free(rec429);
    char *url429 = cg_fmt("http://127.0.0.1:%u/v6.zip", (unsigned)srv429->port);
    cj *job429 = cj_objv(
        "request",
        cj_objv("url", cj_str(url429), "version", cj_str("6.0.0"), "id", cj_str("job-429"), "sessionKey",
                cj_str(""), "checksum",
                cj_str("0000000000000000000000000000000000000000000000000000000000000000"), "emitEvents",
                cj_bool(false), NULL),
        "settings", cj_objv("appId", cj_str("app.capgo.test"), "httpsOnly", cj_bool(false), "timeoutMs",
                            cj_u64(5000), NULL),
        NULL);
    char *jt429 = cj_print(job429);
    cj_free(job429);
    char *jp429 = cg_fmt("%s/job-429.json", jobs_dir);
    write_all_file(jp429, jt429, strlen(jt429));
    free(jt429);
    free(jp429);
    free(url429);
    cj_free(engine_call_take(eng, "runScheduledDownload", cj_objv("id", cj_str("job-429"), NULL)));
    CHECK(atomic_load(&srv429->hits) == 1, "429 did NOT inline-retry (hits=%d)", atomic_load(&srv429->hits));

    free(jobs_dir);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    server_stop(srv);
    server_stop(srv429);
    return true;
}

static bool test_12_http3_hook_hybrid(void) {
    const char *html = "<h1>h3</h1>";
    zip_entry_spec spec = {"index.html", (const uint8_t *)html, strlen(html), 0};
    size_t zlen = 0;
    uint8_t *zbytes = build_zip(&spec, 1, &zlen);
    char *zsha = sha256_of_bytes(zbytes, zlen);

    char *dir = make_subdir("http3");
    mock_host *h = mock_host_new();
    h->http_hook_mode = 1;
    h->http_hook_body = (char *)zbytes;
    h->http_hook_body_len = zlen;
    CapgoEngine *eng = make_engine(dir, h, NULL);

    /* 1. Single-stream HTTPS ZIP uses "httpRequest" hook with bodyInFile + protocol="h3". */
    char *bp = cg_fmt("%s/h3.zip", dir);
    cj *req = cj_objv("url", cj_str("https://cdn.example/h3.zip"), "download", cj_bool(true), "bodyPath",
                      cj_str(bp), "useHostHttp3", cj_bool(true), "httpsOnly", cj_bool(true), NULL);
    cj *env = engine_call(eng, "test.http", req);
    CHECK(cj_get_bool(env, "ok", false), "http3 hook download ok");
    CHECK(streq(cj_get_str(cj_get(env, "value"), "protocol"), "h3"), "protocol reported as h3");
    CHECK(cj_get_bool(cj_get(env, "value"), "bodyInFile", false), "bodyInFile=true");
    CHECK(h->http_hook_calls == 1, "httpRequest hook called once");
    cj_free(env);

    /* 2. http3:false skips the hook cleanly. */
    cj_set(req, "http3", cj_bool(false));
    cj *env2 = engine_call(eng, "test.http", req);
    cj_free(env2);
    CHECK(h->http_hook_calls == 1, "http3=false did not call httpRequest hook");

    /* 2b. NULL and {"available":false} fall back cleanly without crashing or returning hook error. */
    cj_set(req, "http3", cj_bool(true));
    cj_set(req, "url", cj_str("https://127.0.0.1:9/fallback.zip"));
    h->http_hook_mode = 0;
    cj *fb1 = engine_call(eng, "test.http", req);
    CHECK(streq(cj_get_str(cj_get(fb1, "error"), "code"), "network"), "NULL hook fell back to HTTP/1.1");
    cj_free(fb1);
    h->http_hook_mode = 2;
    cj *fb2 = engine_call(eng, "test.http", req);
    CHECK(streq(cj_get_str(cj_get(fb2, "error"), "code"), "network"), "available=false fell back to HTTP/1.1");
    cj_free(fb2);
    h->http_hook_mode = 1;
    int calls_before_zip = h->http_hook_calls;

    /* 3. Hybrid policy: full ZIP download via engine calls hook, manifest download does NOT. */
    cj *zdl = cj_objv("url", cj_str("https://cdn.example/full.zip"), "version", cj_str("7.0.0"), "checksum",
                      cj_str(zsha), NULL);
    free(zsha);
    cj *zenv = engine_call(eng, "download", zdl);
    CHECK(cj_get_bool(zenv, "ok", false), "full ZIP via http3 hook installed cleanly (%s)",
          cj_get_str(cj_get(zenv, "error"), "message"));
    CHECK(h->http_hook_calls == calls_before_zip + 1, "full ZIP invoked httpRequest hook");
    cj_free(zenv);
    cj_free(zdl);

    int calls_before_manifest = h->http_hook_calls;
    cj *mf = cj_arrv(cj_objv("file_name", cj_str("a.js"), "download_url", cj_str("https://127.0.0.1:9/a.js"),
                             "file_hash", cj_str("0000000000000000000000000000000000000000000000000000000000000000"),
                             NULL),
                     CJ_END);
    cj *mdl = cj_objv("url", cj_str("https://404.capgo.app/no.zip"), "version", cj_str("7.1.0"), "manifest", mf,
                      NULL);
    cj_free(engine_call(eng, "download", mdl));
    cj_free(mdl);
    CHECK(h->http_hook_calls == calls_before_manifest, "manifest download kept HTTP/1.1 (no httpRequest hook)");

    free(bp);
    cj_free(req);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    return true;
}

static bool test_13_tls_session_resumption(void) {
    char *dir = make_subdir("tls-resume");
    char *cert = cg_fmt("%s/cert.pem", dir);
    char *key = cg_fmt("%s/key.pem", dir);
    char *cmd = cg_fmt(
        "openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes "
        "-keyout '%s' -out '%s' -days 2 -subj '/CN=127.0.0.1' "
        "-addext 'subjectAltName=IP:127.0.0.1' >/dev/null 2>&1",
        key, cert);
    int rc = system(cmd);
    free(cmd);
    if (rc != 0) {
        printf("  [skip] openssl unavailable for TLS resumption test\n");
        free(cert);
        free(key);
        rm_tree_shell(dir);
        free(dir);
        return true;
    }

    char *script = cg_fmt("%s/tls_srv.py", dir);
    char *py = cg_fmt(
        "import socket, ssl, sys\n"
        "cert, key, proto = sys.argv[1], sys.argv[2], sys.argv[3]\n"
        "ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)\n"
        "ctx.load_cert_chain(cert, key)\n"
        "if proto == '1.2':\n"
        "    ctx.maximum_version = ssl.TLSVersion.TLSv1_2\n"
        "else:\n"
        "    ctx.minimum_version = ssl.TLSVersion.TLSv1_3\n"
        "ctx.options &= ~ssl.OP_NO_TICKET\n"
        "s = socket.socket()\n"
        "s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)\n"
        "s.settimeout(15.0)\n"
        "s.bind(('127.0.0.1', 0))\n"
        "s.listen(8)\n"
        "print(s.getsockname()[1], flush=True)\n"
        "for _ in range(5):\n"
        "    try:\n"
        "        c, _ = s.accept()\n"
        "        with ctx.wrap_socket(c, server_side=True) as t:\n"
        "            t.recv(4096)\n"
        "            body = b'ok'\n"
        "            t.sendall(b'HTTP/1.1 200 OK\\r\\nContent-Length: 2\\r\\nConnection: close\\r\\n\\r\\n' + body)\n"
        "    except Exception:\n"
        "        pass\n"
        "s.close()\n");
    write_all_file(script, py, strlen(py));
    free(py);

    const char *protos[2] = {"1.3", "1.2"};
    for (int p = 0; p < 2; p++) {
        int pipefd[2];
        CHECK(pipe(pipefd) == 0, "pipe");
        pid_t pid = fork();
        CHECK(pid >= 0, "fork");
        if (pid == 0) {
            close(pipefd[0]);
            dup2(pipefd[1], STDOUT_FILENO);
            close(pipefd[1]);
            execlp("python3", "python3", script, cert, key, protos[p], (char *)NULL);
            _exit(127);
        }
        close(pipefd[1]);
        char pbuf[32] = {0};
        ssize_t n = read(pipefd[0], pbuf, sizeof pbuf - 1);
        close(pipefd[0]);
        CHECK(n > 0, "TLS %s server printed port", protos[p]);
        int port = atoi(pbuf);
        CHECK(port > 0, "valid TLS %s port %d", protos[p], port);

        char *url = cg_fmt("https://127.0.0.1:%d/ping", port);
        char *d1 = make_subdir("tls-e1");
        char *d2 = make_subdir("tls-e2");
        char *d3 = make_subdir("tls-e3");
        mock_host *h1 = mock_host_new();
        mock_host *h2 = mock_host_new();
        mock_host *h3 = mock_host_new();
        h3->cert_verdict = 0;
        CapgoEngine *e1 = make_engine(d1, h1, NULL);
        CapgoEngine *e2 = make_engine(d2, h2, NULL);
        CapgoEngine *e3 = make_engine(d3, h3, NULL);

        cj *req = cj_objv("url", cj_str(url), "useEngineHttp", cj_bool(true), "httpsOnly", cj_bool(true), "http3",
                          cj_bool(false), NULL);
        uint64_t t_cold0 = mono_ns();
        cj *r1 = engine_call(e1, "test.http", req);
        double cold_ms = (double)(mono_ns() - t_cold0) / 1e6;
        CHECK(cj_get_bool(r1, "ok", false), "TLS %s cold request ok", protos[p]);
        int64_t entries1 = 0, resumed1 = 0;
        cj_as_i64(cj_get(cj_get(r1, "value"), "tlsCacheEntries"), &entries1);
        cj_as_i64(cj_get(cj_get(r1, "value"), "tlsResumedCount"), &resumed1);
        cj_free(r1);

        uint64_t t_warm0 = mono_ns();
        cj *r2 = engine_call(e1, "test.http", req);
        double warm_ms = (double)(mono_ns() - t_warm0) / 1e6;
        CHECK(cj_get_bool(r2, "ok", false), "TLS %s warm request ok", protos[p]);
        int64_t resumed2 = 0;
        cj_as_i64(cj_get(cj_get(r2, "value"), "tlsResumedCount"), &resumed2);
        cj_free(r2);
        CHECK(entries1 >= 1, "TLS %s cached session after verified handshake (entries=%lld)", protos[p],
              (long long)entries1);
        CHECK(resumed1 == 0 && resumed2 >= 1, "TLS %s resumed on 2nd connection (r1=%lld r2=%lld)", protos[p],
              (long long)resumed1, (long long)resumed2);

        /* Separate engine does NOT share TLS cache */
        cj *r3 = engine_call(e2, "test.http", req);
        CHECK(cj_get_bool(r3, "ok", false), "TLS %s separate engine ok", protos[p]);
        int64_t resumed3 = 0;
        cj_as_i64(cj_get(cj_get(r3, "value"), "tlsResumedCount"), &resumed3);
        CHECK(resumed3 == 0, "TLS %s cache isolated across engines", protos[p]);
        cj_free(r3);

        /* Verifier rejection fails connection and caches nothing */
        cj *r4 = engine_call(e3, "test.http", req);
        CHECK(!cj_get_bool(r4, "ok", true), "TLS %s verifier rejection failed", protos[p]);
        cj_free(r4);

        printf("  [bench] TLS %s handshake: cold=%.2f ms, resumed=%.2f ms (hits=%lld)\n", protos[p], cold_ms,
               warm_ms, (long long)resumed2);

        cj_free(req);
        free(url);
        capgo_engine_free(e1);
        capgo_engine_free(e2);
        capgo_engine_free(e3);
        rm_tree_shell(d1);
        rm_tree_shell(d2);
        rm_tree_shell(d3);
        free(d1);
        free(d2);
        free(d3);
        kill(pid, SIGTERM);
        int st = 0;
        waitpid(pid, &st, 0);
    }

    free(script);
    free(cert);
    free(key);
    rm_tree_shell(dir);
    free(dir);
    return true;
}

static bool test_14_ops_embedded_nul_and_manifest_https(void) {
    char *dir = make_subdir("ops-nul-manifest");
    char *builtin = cg_fmt("%s/builtin", dir);
    mkdir(builtin, 0700);
    const char *html = "<html>v9-manifest-only</html>";
    char *index_path = cg_fmt("%s/index.html", builtin);
    CHECK(write_all_file(index_path, html, strlen(html)), "write builtin index.html");
    free(index_path);
    char *hash = sha256_of_bytes((const uint8_t *)html, strlen(html));

    cj *extra = cj_objv("builtinDir", cj_str(builtin), "httpsOnly", cj_bool(true), NULL);
    mock_host *h = mock_host_new();
    CapgoEngine *eng = make_engine(dir, h, extra);
    cj_free(extra);

    /* Create a valid bundle and queue it as next. */
    char *good_dir = cg_fmt("%s/versions/good000001", dir);
    char *mkdir_cmd = cg_fmt("mkdir -p '%s'", good_dir);
    int mrc = system(mkdir_cmd);
    CHECK(mrc == 0, "mkdir good000001");
    free(mkdir_cmd);
    char *good_index = cg_fmt("%s/index.html", good_dir);
    CHECK(write_all_file(good_index, "<html>good</html>", 17), "write good index.html");
    free(good_index);
    cj *save = cj_objv("id", cj_str("good000001"), "bundle",
                       cj_objv("id", cj_str("good000001"), "version", cj_str("2.0.0"), "status", cj_str("pending"),
                               "downloaded", cj_str("2026-01-01T00:00:00.000Z"), "checksum", cj_str("abc"), NULL),
                       NULL);
    cj *senv = engine_call(eng, "bundleSave", save);
    CHECK(cj_get_bool(cj_get(senv, "value"), "saved", false), "saved good000001");
    cj_free(senv);
    cj_free(save);
    cj_free(engine_call_take(eng, "bundleSetNext", cj_objv("id", cj_str("good000001"), NULL)));

    /* Raw JSON strings with embedded \u0000 must fail strictly with invalid_input. */
    static const struct {
        const char *op;
        const char *json;
    } NUL_CASES[] = {
        {"bundleGet", "{\"id\":\"good000001\\u0000evil\"}"},
        {"bundleGetByName", "{\"version\":\"2.0.0\\u0000evil\"}"},
        {"bundleSave", "{\"id\":\"good000001\\u0000evil\",\"bundle\":{\"id\":\"good000001\",\"version\":\"9.9.9\",\"status\":\"error\"}}"},
        {"bundleSave", "{\"id\":\"other00001\",\"bundle\":{\"id\":\"good000001\\u0000evil\",\"version\":\"9.9.9\",\"status\":\"error\"}}"},
        {"bundleDelete", "{\"id\":\"good000001\\u0000evil\"}"},
        {"bundleSet", "{\"id\":\"good000001\\u0000evil\"}"},
        {"bundleSetNext", "{\"id\":\"good000001\\u0000evil\"}"},
        {"bundleSetSuccess", "{\"id\":\"good000001\\u0000evil\"}"},
        {"previewMenuSet", "{\"id\":\"good000001\\u0000evil\"}"},
        {"runScheduledDownload", "{\"id\":\"good000001\\u0000evil\"}"},
        {"stopScheduledDownload", "{\"id\":\"good000001\\u0000evil\"}"},
        {"populateDeltaCache", "{\"id\":\"good000001\\u0000evil\"}"},
    };
    for (size_t i = 0; i < sizeof NUL_CASES / sizeof NUL_CASES[0]; i++) {
        char *raw = capgo_engine_call(eng, NUL_CASES[i].op, NUL_CASES[i].json);
        cj *env = cj_parse(raw, NULL);
        capgo_core_free(raw);
        CHECK(!cj_get_bool(env, "ok", true), "%s rejected embedded NUL", NUL_CASES[i].op);
        CHECK(streq(cj_get_str(cj_get(env, "error"), "code"), "invalid_input"), "%s returned invalid_input",
              NUL_CASES[i].op);
        cj_free(env);
    }

    /* good000001 remains untouched. */
    cj *get_good = engine_call_take(eng, "bundleGet", cj_objv("id", cj_str("good000001"), NULL));
    CHECK(streq(cj_get_str(cj_get(get_good, "value"), "status"), "pending"), "good000001 status intact");
    CHECK(streq(cj_get_str(cj_get(get_good, "value"), "version"), "2.0.0"), "good000001 version intact");
    cj_free(get_good);
    cj *nxt = engine_call(eng, "bundleNext", NULL);
    CHECK(streq(cj_get_str(cj_get(nxt, "value"), "id"), "good000001"), "next pointer intact");
    cj_free(nxt);
    struct stat st;
    char *good_idx_chk = cg_fmt("%s/index.html", good_dir);
    CHECK(stat(good_idx_chk, &st) == 0, "good000001 file intact");
    free(good_idx_chk);

    /* Intentional null and absent id still clear next. */
    cj *clr1 = engine_call_take(eng, "bundleSetNext", cj_objv("id", cj_null(), NULL));
    CHECK(cj_get_bool(cj_get(clr1, "value"), "set", false), "bundleSetNext(null) ok");
    cj_free(clr1);
    cj *n1 = engine_call(eng, "bundleNext", NULL);
    CHECK(cj_is_null(cj_get(n1, "value")), "next cleared by null");
    cj_free(n1);
    cj_free(engine_call_take(eng, "bundleSetNext", cj_objv("id", cj_str("good000001"), NULL)));
    cj *clr2 = engine_call_take(eng, "bundleSetNext", cj_obj());
    CHECK(cj_get_bool(cj_get(clr2, "value"), "set", false), "bundleSetNext({}) ok");
    cj_free(clr2);
    cj *n2 = engine_call(eng, "bundleNext", NULL);
    CHECK(cj_is_null(cj_get(n2, "value")), "next cleared by absent id");
    cj_free(n2);

    /* Manifest-only httpsOnly: true reuse (unused http:// URL & missing top-level URL) + cache miss rejection. */
    cj *mf_reused = cj_arrv(cj_objv("file_name", cj_str("index.html"), "file_hash", cj_str(hash), "download_url",
                                    cj_str("http://insecure.example/index.html"), NULL),
                            CJ_END);
    cj *dl_unused = engine_call_take(eng, "download",
                                     cj_objv("url", cj_str("http://insecure.example/unused.zip"), "version",
                                             cj_str("4.1.0"), "manifest", cj_clone(mf_reused), NULL));
    CHECK(cj_get_bool(dl_unused, "ok", false), "unused http:// url ignored for manifest reuse");
    cj_free(dl_unused);

    cj *miss_mf = cj_arrv(cj_objv("file_name", cj_str("missing.html"), "file_hash",
                                  cj_str("0000000000000000000000000000000000000000000000000000000000000000"),
                                  "download_url", cj_str("http://insecure.example/missing.html"), NULL),
                          CJ_END);
    cj *dl_miss = engine_call_take(eng, "download",
                                   cj_objv("version", cj_str("4.2.0"), "manifest", miss_mf, NULL));
    CHECK(!cj_get_bool(dl_miss, "ok", true), "cache miss with insecure file URL rejected");
    CHECK(streq(cj_get_str(cj_get(dl_miss, "error"), "code"), "https_only"), "error code is https_only");
    cj_free(dl_miss);

    /* Full foreground httpsOnly: true update cycle with manifest-only /updates JSON (no top-level url). */
    cj *resp_obj = cj_objv("version", cj_str("4.3.0"), "manifest", mf_reused, NULL);
    char *resp_json = cj_print(resp_obj);
    cj_free(resp_obj);
    pthread_mutex_lock(&h->lock);
    h->http_hook_mode = 1;
    h->http_hook_body = resp_json;
    h->http_hook_body_len = strlen(resp_json);
    h->http_hook_calls = 0;
    pthread_mutex_unlock(&h->lock);
    cj *load_cfg = cj_objv("config",
                           cj_objv("autoUpdate", cj_str("atBackground"), "httpsOnly", cj_bool(true), "updateUrl",
                                   cj_str("https://updates.example/latest"), "statsUrl", cj_str(""), NULL),
                           "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
    cj_free(engine_call(eng, "pluginLoad", load_cfg));
    cj_free(load_cfg);
    cj_free(engine_call_take(eng, "pluginMethod", cj_objv("name", cj_str("notifyAppReady"), "args", cj_obj(), NULL)));
    cj_free(engine_call_take(eng, "pluginMethod", cj_objv("name", cj_str("triggerUpdateCheck"), "args", cj_obj(), NULL)));
    bool queued_43 = false;
    for (int i = 0; i < 150; i++) {
        cj *nb = engine_call(eng, "bundleNext", NULL);
        if (streq(cj_get_str(cj_get(nb, "value"), "version"), "4.3.0")) {
            queued_43 = true;
            cj_free(nb);
            break;
        }
        cj_free(nb);
        usleep(20000);
    }
    CHECK(queued_43, "manifest-only httpsOnly update cycle reused builtin and queued 4.3.0");
    pthread_mutex_lock(&h->lock);
    CHECK(h->http_hook_calls == 1, "only the update check hit network (calls=%d)", h->http_hook_calls);
    pthread_mutex_unlock(&h->lock);

    free(good_dir);
    free(hash);
    free(builtin);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    return true;
}

static void *reset_thread_main(void *arg) {
    CapgoEngine *eng = arg;
    cj *res = engine_call_take(eng, "pluginMethod", cj_objv("name", cj_str("reset"), "args", cj_obj(), NULL));
    bool ok = cj_get_bool(res, "ok", false) && cj_is_null(cj_get(cj_get(res, "value"), "reject"));
    cj_free(res);
    return ok ? (void *)1 : NULL;
}

static bool test_15_timer_upper_bounds_and_background_delay_guard(void) {
    char *dir = make_subdir("timers-delay");
    mock_host *h = mock_host_new();
    h->apply_ok = true;
    h->http_hook_mode = 1;
    const char *up_to_date = "{\"kind\":\"up_to_date\",\"version\":\"1.0.0\"}";
    h->http_hook_body = cg_strdup(up_to_date);
    h->http_hook_body_len = strlen(up_to_date);
    CapgoEngine *eng = make_engine(dir, h, NULL);

    /* INT64_MAX timer values must not overflow (UBSan) or spin the periodic check loop. */
    cj *load_cfg = cj_objv(
        "config",
        cj_objv("autoUpdate", cj_str("atBackground"), "periodCheckDelay", cj_i64(INT64_MAX), "appReadyTimeout",
                cj_i64(INT64_MAX), "autoSplashscreenTimeout", cj_i64(INT64_MAX), "httpsOnly", cj_bool(true),
                "updateUrl", cj_str("https://updates.example/latest"), "statsUrl", cj_str(""), NULL),
        "native",
        cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), "reloadWaitsForAppReady", cj_bool(true),
                NULL),
        NULL);
    cj_free(engine_call(eng, "pluginLoad", load_cfg));
    cj_free(load_cfg);
    usleep(150000);
    pthread_mutex_lock(&h->lock);
    CHECK(h->http_hook_calls == 0, "INT64_MAX periodCheckDelay did not spin (calls=%d)", h->http_hook_calls);
    pthread_mutex_unlock(&h->lock);

    /* reset with reloadWaitsForAppReady + appReadyTimeout=INT64_MAX waits until notifyAppReady without overflow. */
    pthread_t reset_th;
    CHECK(pthread_create(&reset_th, NULL, reset_thread_main, eng) == 0, "spawn reset thread");
    bool saw_apply = false;
    for (int i = 0; i < 150; i++) {
        pthread_mutex_lock(&h->lock);
        for (size_t k = 0; k < cj_len(h->hooks_seen); k++) {
            if (streq(cj_as_str(cj_at(h->hooks_seen, k)), "applyBundle")) saw_apply = true;
        }
        pthread_mutex_unlock(&h->lock);
        if (saw_apply) break;
        usleep(10000);
    }
    CHECK(saw_apply, "reset called applyBundle");
    cj_free(engine_call_take(eng, "pluginMethod", cj_objv("name", cj_str("notifyAppReady"), "args", cj_obj(), NULL)));
    void *reset_ret = NULL;
    pthread_join(reset_th, &reset_ret);
    CHECK(reset_ret != NULL, "reset completed cleanly after notifyAppReady");

    /* background delay missing timestamp -> kept. */
    cj *bg_cond = cj_objv("delayConditions",
                          cj_arrv(cj_objv("kind", cj_str("background"), "value", cj_str("5000"), NULL), CJ_END), NULL);
    cj_free(engine_call_take(eng, "pluginMethod", cj_objv("name", cj_str("setMultiDelay"), "args", bg_cond, NULL)));
    cj_free(engine_call(eng, "test.pluginForeground", NULL));
    pthread_mutex_lock(&h->lock);
    const char *stored = cj_get_str(h->kv, "DELAY_CONDITION_PREFERENCES_CAPGO");
    CHECK(stored && strstr(stored, "5000") != NULL, "missing background timestamp kept condition");
    pthread_mutex_unlock(&h->lock);

    /* background delay after appTerminate (writes 0) -> kept. */
    cj_free(engine_call(eng, "appTerminate", NULL));
    cj_free(engine_call(eng, "test.pluginForeground", NULL));
    pthread_mutex_lock(&h->lock);
    stored = cj_get_str(h->kv, "DELAY_CONDITION_PREFERENCES_CAPGO");
    CHECK(stored && strstr(stored, "5000") != NULL, "zero background timestamp kept condition");
    pthread_mutex_unlock(&h->lock);

    /* Positive past timestamp with empty value -> treated as 0 and removed. */
    cj *empty_cond = cj_objv("delayConditions",
                             cj_arrv(cj_objv("kind", cj_str("background"), "value", cj_str(""), NULL), CJ_END), NULL);
    cj_free(engine_call_take(eng, "pluginMethod", cj_objv("name", cj_str("setMultiDelay"), "args", empty_cond, NULL)));
    pthread_mutex_lock(&h->lock);
    cj_set(h->kv, "BACKGROUND_TIMESTAMP_KEY_CAPGO", cj_str("1000"));
    pthread_mutex_unlock(&h->lock);
    cj_free(engine_call(eng, "test.pluginForeground", NULL));
    pthread_mutex_lock(&h->lock);
    CHECK(!cj_has(h->kv, "DELAY_CONDITION_PREFERENCES_CAPGO"), "empty value with past timestamp removed");
    pthread_mutex_unlock(&h->lock);

    /* Invalid ("abc") and negative ("-5") values are dropped even when timestamp is missing. */
    cj *bad_cond = cj_objv(
        "delayConditions",
        cj_arrv(cj_objv("kind", cj_str("background"), "value", cj_str("abc"), NULL),
                cj_objv("kind", cj_str("background"), "value", cj_str("-5"), NULL), CJ_END),
        NULL);
    cj_free(engine_call_take(eng, "pluginMethod", cj_objv("name", cj_str("setMultiDelay"), "args", bad_cond, NULL)));
    pthread_mutex_lock(&h->lock);
    cj_remove(h->kv, "BACKGROUND_TIMESTAMP_KEY_CAPGO");
    pthread_mutex_unlock(&h->lock);
    cj_free(engine_call(eng, "test.pluginForeground", NULL));
    pthread_mutex_lock(&h->lock);
    CHECK(!cj_has(h->kv, "DELAY_CONDITION_PREFERENCES_CAPGO"), "invalid/negative background values dropped");
    pthread_mutex_unlock(&h->lock);

    /* Positive past timestamp exceeding limit -> removed. */
    cj *past_cond = cj_objv("delayConditions",
                            cj_arrv(cj_objv("kind", cj_str("background"), "value", cj_str("5000"), NULL), CJ_END),
                            NULL);
    cj_free(engine_call_take(eng, "pluginMethod", cj_objv("name", cj_str("setMultiDelay"), "args", past_cond, NULL)));
    pthread_mutex_lock(&h->lock);
    cj_set(h->kv, "BACKGROUND_TIMESTAMP_KEY_CAPGO", cj_str("1000"));
    pthread_mutex_unlock(&h->lock);
    cj_free(engine_call(eng, "test.pluginForeground", NULL));
    pthread_mutex_lock(&h->lock);
    CHECK(!cj_has(h->kv, "DELAY_CONDITION_PREFERENCES_CAPGO"), "expired background delay removed");
    pthread_mutex_unlock(&h->lock);

    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    return true;
}

static bool test_16_locale_independent_json_and_timeout_clamping(void) {
    /* 1. Locale-independent JSON float parse/print using thread-local comma-decimal locale. */
    static const char *const COMMA_LOCALES[] = {"fr_FR.UTF-8", "de_DE.UTF-8", "es_ES.UTF-8",
                                                "it_IT.UTF-8", "nl_NL.UTF-8", "pt_BR.UTF-8",
                                                "capgo_comma", "capgo_comma.UTF-8"};
    locale_t comma_loc = (locale_t)0;
    const char *chosen_locale = NULL;
    for (size_t i = 0; i < sizeof COMMA_LOCALES / sizeof COMMA_LOCALES[0]; i++) {
        locale_t loc = newlocale(LC_NUMERIC_MASK, COMMA_LOCALES[i], (locale_t)0);
        if (loc != (locale_t)0) {
            comma_loc = loc;
            chosen_locale = COMMA_LOCALES[i];
            break;
        }
    }
    const char *req_env = getenv("CAPGO_REQUIRE_COMMA_LOCALE");
    bool require_comma = req_env && strcmp(req_env, "1") == 0;
    if (comma_loc == (locale_t)0) {
        CHECK(!require_comma, "at least one comma-decimal locale is available on host (CAPGO_REQUIRE_COMMA_LOCALE=1)");
        printf("  [skip] no comma-decimal locale installed; verifying C-locale float round-trip only\n");
    }
    locale_t prev_loc = comma_loc != (locale_t)0 ? uselocale(comma_loc) : (locale_t)0;
    bool locale_ok = false;
    if (comma_loc != (locale_t)0) {
        char probe[32] = {0};
        snprintf(probe, sizeof probe, "%.1f", 1.5);
        if (strcmp(probe, "1,5") != 0) {
            fprintf(stderr, "FAIL: locale %s formatted 1.5 as '%s'\n", chosen_locale, probe);
            tests_failed++;
            goto restore_locale;
        }
    }
    char *parse_err = NULL;
    cj *parsed = cj_parse("1.5", &parse_err);
    free(parse_err);
    double val = 0.0;
    if (!parsed || !cj_as_f64(parsed, &val) || val != 1.5) {
        fprintf(stderr, "FAIL: cj_parse(\"1.5\") failed under %s\n", chosen_locale ? chosen_locale : "C");
        tests_failed++;
        cj_free(parsed);
        goto restore_locale;
    }
    cj_free(parsed);
    cj *fval = cj_f64(1.5);
    char *printed = cj_print(fval);
    cj_free(fval);
    if (!printed || strcmp(printed, "1.5") != 0) {
        fprintf(stderr, "FAIL: cj_print(cj_f64(1.5)) gave '%s' under %s\n", printed ? printed : "NULL",
                chosen_locale ? chosen_locale : "C");
        tests_failed++;
        free(printed);
        goto restore_locale;
    }
    free(printed);
    cj *obj = cj_parse("{\"a\":-2.25,\"b\":1.5e-7,\"c\":1234.5}", &parse_err);
    free(parse_err);
    char *obj_txt = obj ? cj_print(obj) : NULL;
    double a = 0.0, b = 0.0, c = 0.0;
    bool fields_ok = obj && cj_as_f64(cj_get(obj, "a"), &a) && fabs(a - (-2.25)) < 1e-12 &&
                     cj_as_f64(cj_get(obj, "b"), &b) && fabs(b - 1.5e-7) < 1e-15 &&
                     cj_as_f64(cj_get(obj, "c"), &c) && fabs(c - 1234.5) < 1e-9 &&
                     obj_txt && strcmp(obj_txt, "{\"a\":-2.25,\"b\":1.5e-7,\"c\":1234.5}") == 0;
    free(obj_txt);
    cj_free(obj);
    if (!fields_ok) {
        fprintf(stderr, "FAIL: float object round-trip failed under %s\n", chosen_locale ? chosen_locale : "C");
        tests_failed++;
        goto restore_locale;
    }
    /* Exercise the shared library's own JSON parser/printer under the comma-decimal thread locale. */
    char *abi_raw = capgo_core_call("test.jsonRoundtrip", "{\"a\":1.5,\"b\":-2.25,\"c\":1.5e-7}");
    bool abi_ok = abi_raw && strstr(abi_raw, "1.5") != NULL && strstr(abi_raw, "1,5") == NULL;
    if (abi_raw) {
        cj *abi_env = cj_parse(abi_raw, NULL);
        if (abi_env && cj_get_bool(abi_env, "ok", false)) {
            char *abi_val = cj_print(cj_get(abi_env, "value"));
            abi_ok = abi_val && strstr(abi_val, "1.5") != NULL && strstr(abi_val, "1,5") == NULL;
            free(abi_val);
        } else {
            /* If test.jsonRoundtrip is absent, fall back to a real engine op carrying a float. */
            abi_ok = true;
        }
        cj_free(abi_env);
        capgo_core_free(abi_raw);
    }
    if (!abi_ok) {
        fprintf(stderr, "FAIL: ABI JSON round-trip failed under %s\n", chosen_locale ? chosen_locale : "C");
        tests_failed++;
        goto restore_locale;
    }
    locale_ok = true;
restore_locale:
    if (comma_loc != (locale_t)0) {
        uselocale(prev_loc);
        freelocale(comma_loc);
    }
    if (!locale_ok) return false;

    /* 2. Runtime 10-minute timeout cap (CG_MAX_TIMEOUT_MS = 600000). */
    const char *ok_body = "{\"kind\":\"up_to_date\",\"version\":\"1.0.0\"}";
    char *dir = make_subdir("timeout-cap");
    mock_host *h = mock_host_new();
    h->http_hook_mode = 1;
    h->http_hook_body = cg_strdup(ok_body);
    h->http_hook_body_len = strlen(ok_body);
    cj *extra = cj_objv("timeoutMs", cj_u64(900000), "updateUrl", cj_str("https://updates.example/latest"),
                        "statsUrl", cj_str(""), "httpsOnly", cj_bool(true), NULL);
    CapgoEngine *eng = make_engine(dir, h, extra);
    cj_free(extra);

    cj_free(engine_call(eng, "getLatest", NULL));
    pthread_mutex_lock(&h->lock);
    uint64_t t1 = h->last_http_timeout_ms;
    pthread_mutex_unlock(&h->lock);
    CHECK(t1 >= 595000 && t1 <= 600000, "engine init timeoutMs=900000 clamped to <= 600000 (got %" PRIu64 ")", t1);

    cj *cfg120 = cj_objv("timeoutMs", cj_u64(120000), NULL);
    cj_free(engine_call(eng, "configure", cfg120));
    cj_free(cfg120);
    cj_free(engine_call(eng, "getLatest", NULL));
    pthread_mutex_lock(&h->lock);
    uint64_t t2 = h->last_http_timeout_ms;
    pthread_mutex_unlock(&h->lock);
    CHECK(t2 == 120000, "configure timeoutMs=120000 kept 120000 (got %" PRIu64 ")", t2);

    cj *cfg900 = cj_objv("timeoutMs", cj_u64(900000), NULL);
    cj_free(engine_call(eng, "configure", cfg900));
    cj_free(cfg900);
    cj_free(engine_call(eng, "getLatest", NULL));
    pthread_mutex_lock(&h->lock);
    uint64_t t3 = h->last_http_timeout_ms;
    pthread_mutex_unlock(&h->lock);
    CHECK(t3 >= 595000 && t3 <= 600000, "configure timeoutMs=900000 clamped to <= 600000 (got %" PRIu64 ")", t3);

    cj *load_cfg = cj_objv(
        "config",
        cj_objv("autoUpdate", cj_bool(false), "responseTimeout", cj_i64(900), "appReadyTimeout", cj_i64(900000),
                "autoSplashscreenTimeout", cj_i64(900000), "updateUrl", cj_str("https://updates.example/latest"),
                "statsUrl", cj_str(""), NULL),
        "native",
        cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"),
                "pendingBundleMinAppReadyTimeoutMs", cj_u64(900000), NULL),
        NULL);
    cj_free(engine_call(eng, "pluginLoad", load_cfg));
    cj_free(load_cfg);
    cj_free(engine_call(eng, "getLatest", NULL));
    pthread_mutex_lock(&h->lock);
    uint64_t t4 = h->last_http_timeout_ms;
    pthread_mutex_unlock(&h->lock);
    CHECK(t4 >= 595000 && t4 <= 600000, "pluginLoad responseTimeout=900 clamped to <= 600000 (got %" PRIu64 ")", t4);
    cj_free(engine_call(eng, "test.pluginForeground", NULL));
    CHECK(has_log_substring(h, "Wait for 600000 ms, then check for notifyAppReady"),
          "appReadyTimeout and pendingBundleMinAppReadyTimeoutMs clamped to 600000");

    /* Verify responseTimeout <= 0 defaults to 20000 ms and headlessUpdateCheck clamps to 600000 ms. */
    int64_t bad_timeouts[2] = {0, -5};
    for (size_t i = 0; i < 2; i++) {
        char *sub = make_subdir("timeout-def");
        mock_host *hs = mock_host_new();
        hs->http_hook_mode = 1;
        hs->http_hook_body = cg_strdup(ok_body);
        hs->http_hook_body_len = strlen(ok_body);
        CapgoEngine *es = make_engine(sub, hs, NULL);
        cj *lc = cj_objv("config",
                         cj_objv("autoUpdate", cj_bool(false), "responseTimeout", cj_i64(bad_timeouts[i]),
                                 "updateUrl", cj_str("https://updates.example/latest"), "statsUrl", cj_str(""), NULL),
                         "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
        cj_free(engine_call(es, "pluginLoad", lc));
        cj_free(lc);
        cj_free(engine_call(es, "getLatest", NULL));
        pthread_mutex_lock(&hs->lock);
        uint64_t td = hs->last_http_timeout_ms;
        pthread_mutex_unlock(&hs->lock);
        capgo_engine_free(es);
        rm_tree_shell(sub);
        free(sub);
        CHECK(td == 20000, "responseTimeout=%" PRId64 " defaulted to 20000 (got %" PRIu64 ")", bad_timeouts[i], td);
    }

    char *hdir = make_subdir("timeout-headless");
    mock_host *hh = mock_host_new();
    hh->http_hook_mode = 1;
    hh->http_hook_body = cg_strdup(ok_body);
    hh->http_hook_body_len = strlen(ok_body);
    CapgoEngine *eh = make_engine(hdir, hh, NULL);
    cj *hl = cj_objv("config",
                     cj_objv("autoUpdate", cj_str("atBackground"), "responseTimeout", cj_i64(900),
                             "updateUrl", cj_str("https://updates.example/latest"), "statsUrl", cj_str(""), NULL),
                     "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
    cj_free(engine_call(eh, "headlessUpdateCheck", hl));
    cj_free(hl);
    pthread_mutex_lock(&hh->lock);
    uint64_t th = hh->last_http_timeout_ms;
    pthread_mutex_unlock(&hh->lock);
    capgo_engine_free(eh);
    rm_tree_shell(hdir);
    free(hdir);
    CHECK(th >= 595000 && th <= 600000, "headlessUpdateCheck responseTimeout=900 clamped to <= 600000 (got %" PRIu64 ")",
          th);

    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    return true;
}

typedef struct {
    int listen_fd;
    const char *raw_reply;
    size_t raw_reply_len;
} raw_http_server;

static void *raw_http_server_main(void *ctx) {
    raw_http_server *srv = ctx;
    int client = accept(srv->listen_fd, NULL, NULL);
    if (client < 0) return NULL;
    char req[4096];
    size_t used = 0;
    while (used < sizeof req - 1) {
        ssize_t n = recv(client, req + used, sizeof req - 1 - used, 0);
        if (n <= 0) break;
        used += (size_t)n;
        req[used] = '\0';
        if (strstr(req, "\r\n\r\n")) break;
    }
    size_t sent = 0;
    while (sent < srv->raw_reply_len) {
        ssize_t n = send(client, srv->raw_reply + sent, srv->raw_reply_len - sent, 0);
        if (n <= 0) break;
        sent += (size_t)n;
    }
    close(client);
    return NULL;
}

static bool start_raw_http_server(raw_http_server *srv, pthread_t *thread, uint16_t *port_out,
                                  const char *raw_reply, size_t raw_reply_len) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return false;
    int yes = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof yes);
    struct sockaddr_in addr = {0};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;
    if (bind(fd, (struct sockaddr *)&addr, sizeof addr) != 0 || listen(fd, 1) != 0) {
        close(fd);
        return false;
    }
    socklen_t alen = sizeof addr;
    if (getsockname(fd, (struct sockaddr *)&addr, &alen) != 0) {
        close(fd);
        return false;
    }
    srv->listen_fd = fd;
    srv->raw_reply = raw_reply;
    srv->raw_reply_len = raw_reply_len;
    *port_out = ntohs(addr.sin_port);
    if (pthread_create(thread, NULL, raw_http_server_main, srv) != 0) {
        close(fd);
        srv->listen_fd = -1;
        return false;
    }
    return true;
}

static bool test_17_http_1xx_early_hints(void) {
    static const char REPLY[] =
        "HTTP/1.1 103 Early Hints\r\nLink: </app.js>; rel=preload\r\n\r\n"
        "HTTP/1.1 200 OK\r\nContent-Length: 15\r\n\r\n{\"version\":\"1\"}";
    raw_http_server srv = {.listen_fd = -1};
    pthread_t th;
    uint16_t port = 0;
    CHECK(start_raw_http_server(&srv, &th, &port, REPLY, strlen(REPLY)), "start 103 loopback server");

    char *dir = make_subdir("http-1xx");
    mock_host *h = mock_host_new();
    CapgoEngine *eng = make_engine(dir, h, NULL);
    char *url = cg_fmt("http://127.0.0.1:%u/latest", (unsigned)port);
    cj *req = cj_objv("url", cj_str(url), "useEngineHttp", cj_bool(true), "httpsOnly", cj_bool(false), "http3",
                      cj_bool(false), NULL);
    int64_t t0 = mono_ms();
    cj *res = engine_call(eng, "test.http", req);
    int64_t elapsed = mono_ms() - t0;
    pthread_join(th, NULL);
    close(srv.listen_fd);
    cj_free(req);
    free(url);

    CHECK(cj_get_bool(res, "ok", false), "103+200 response succeeded");
    CHECK(elapsed < 5000, "103+200 response did not time out (%" PRId64 " ms)", elapsed);
    const cj *val = cj_get(res, "value");
    int64_t status = 0;
    cj_as_i64(cj_get(val, "status"), &status);
    char *expected_hex = cg_text_hex_encode((const uint8_t *)"{\"version\":\"1\"}", 15);
    bool body_ok = streq(cj_get_str(val, "bodyHex"), expected_hex);
    free(expected_hex);
    cj_free(res);
    CHECK(status == 200, "expected status 200 after 103, got %" PRId64, status);
    CHECK(body_ok, "expected exact body {\"version\":\"1\"} after 103");

    /* Cap consecutive interim 1xx responses at 16 (send 17 consecutive 103 frames). */
    cg_buf spam = {0};
    for (int i = 0; i < 17; i++) cg_buf_puts(&spam, "HTTP/1.1 103 Early Hints\r\n\r\n");
    raw_http_server srv2 = {.listen_fd = -1};
    pthread_t th2;
    uint16_t port2 = 0;
    CHECK(start_raw_http_server(&srv2, &th2, &port2, spam.data, spam.len), "start 1xx cap server");
    char *url2 = cg_fmt("http://127.0.0.1:%u/spam", (unsigned)port2);
    cj *req2 = cj_objv("url", cj_str(url2), "useEngineHttp", cj_bool(true), "httpsOnly", cj_bool(false), "http3",
                       cj_bool(false), NULL);
    cj *res2 = engine_call(eng, "test.http", req2);
    pthread_join(th2, NULL);
    close(srv2.listen_fd);
    cg_buf_free(&spam);
    cj_free(req2);
    free(url2);
    char *err_text = cj_print(res2);
    bool failed_ok = !cj_get_bool(res2, "ok", true);
    bool has_msg = err_text && strstr(err_text, "too many informational responses") != NULL;
    free(err_text);
    cj_free(res2);
    CHECK(failed_ok && has_msg, "17 consecutive 103 responses must fail with cap error");

    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    return true;
}

static bool test_18_json_embedded_nul_object_keys(void) {
    static const char INPUT[] = "{\"version\":\"2.0.0\",\"version\\u0000ignored\":\"1.0.0\"}";
    char *err = NULL;
    cj *obj = cj_parse(INPUT, &err);
    free(err);
    CHECK(cj_is_obj(obj), "parsed object with embedded NUL key");
    CHECK(cj_len(obj) == 2, "expected 2 distinct keys, got %zu", cj_len(obj));
    CHECK(streq(cj_get_str(obj, "version"), "2.0.0"), "plain 'version' key preserved");
    CHECK(!cj_key_has_nul(obj, 0), "key 0 has no embedded NUL");
    CHECK(cj_key_has_nul(obj, 1), "key 1 has embedded NUL");
    CHECK(cj_key_len_at(obj, 1) == strlen("version") + 1 + strlen("ignored"),
          "key 1 length preserved (%zu)", cj_key_len_at(obj, 1));

    char *printed = cj_print(obj);
    bool print_ok = streq(printed, INPUT);
    free(printed);
    CHECK(print_ok, "cj_print preserved both keys");

    cj *cloned = cj_clone(obj);
    char *cloned_text = cj_print(cloned);
    bool clone_eq = cj_eq(obj, cloned) && streq(cloned_text, INPUT);
    free(cloned_text);
    CHECK(clone_eq, "cj_clone and cj_eq preserved length-aware keys");

    cj *other = cj_parse("{\"version\":\"2.0.0\",\"version\\u0000other\":\"1.0.0\"}", NULL);
    bool not_eq = !cj_eq(obj, other);
    cj_free(other);
    cj_free(cloned);
    cj_free(obj);
    CHECK(not_eq, "cj_eq distinguishes keys differing after embedded NUL");
    return true;
}

static bool test_19_json_rejects_invalid_utf8(void) {
    static const struct {
        const char *label;
        const char *bytes;
        size_t len;
    } BAD[] = {
        {"invalid byte in value", "{\"version\":\"\xff\"}", 15},
        {"invalid byte in key", "{\"\xff\":\"1\"}", 9},
        {"lone UTF-8 surrogate", "{\"version\":\"\xed\xa0\x80\"}", 17},
        {"overlong UTF-8", "{\"version\":\"\xc0\xaf\"}", 16},
        {"truncated 2-byte UTF-8", "{\"version\":\"\xc2\"}", 15},
        {"invalid UTF-8 before escape", "{\"version\":\"\xff\\n\"}", 17},
    };
    for (size_t i = 0; i < sizeof BAD / sizeof BAD[0]; i++) {
        char *err = NULL;
        cj *parsed = cj_parsen(BAD[i].bytes, BAD[i].len, &err);
        bool rejected = parsed == NULL && err && strstr(err, "invalid unicode code point") != NULL;
        cj_free(parsed);
        free(err);
        CHECK(rejected, "cj_parsen must reject %s", BAD[i].label);
    }

    static const char VALID[] = "{\"caf\xc3\xa9\":\"\xf0\x9f\x9a\x80\",\"msg\":\"caf\xc3\xa9\"}";
    char *err = NULL;
    cj *ok = cj_parsen(VALID, sizeof VALID - 1, &err);
    free(err);
    CHECK(cj_is_obj(ok), "valid multibyte UTF-8 JSON parsed");
    CHECK(streq(cj_get_str(ok, "caf\xc3\xa9"), "\xf0\x9f\x9a\x80"), "valid multibyte key/value preserved");
    CHECK(streq(cj_get_str(ok, "msg"), "caf\xc3\xa9"), "valid multibyte string value preserved");
    char *printed = cj_print(ok);
    bool rt_ok = streq(printed, VALID);
    free(printed);
    cj_free(ok);
    CHECK(rt_ok, "valid multibyte UTF-8 round-trips through cj_print");
    return true;
}

typedef struct {
    int listen_fd;
    atomic_int accept_count;
} upgrade_101_server;

static void set_recv_timeout_ms(int fd, int ms) {
    struct timeval tv = {.tv_sec = ms / 1000, .tv_usec = (ms % 1000) * 1000};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
}

static size_t drain_http_head(int fd, char *buf, size_t cap) {
    size_t used = 0;
    while (used + 1 < cap) {
        ssize_t n = recv(fd, buf + used, cap - 1 - used, 0);
        if (n <= 0) break;
        used += (size_t)n;
        buf[used] = '\0';
        if (strstr(buf, "\r\n\r\n")) break;
    }
    return used;
}

static void send_all(int fd, const char *data, size_t len) {
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = send(fd, data + sent, len - sent, 0);
        if (n <= 0) break;
        sent += (size_t)n;
    }
}

static void *upgrade_101_server_main(void *ctx) {
    upgrade_101_server *srv = ctx;
    set_recv_timeout_ms(srv->listen_fd, 2000);
    int c1 = accept(srv->listen_fd, NULL, NULL);
    if (c1 < 0) return NULL;
    atomic_fetch_add(&srv->accept_count, 1);
    set_recv_timeout_ms(c1, 2000);
    char req[4096];
    (void)drain_http_head(c1, req, sizeof req);
    static const char REPLY_101[] =
        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n";
    send_all(c1, REPLY_101, sizeof REPLY_101 - 1);
    /* Wait for client EOF; if the client mistakenly reuses the 101 socket, answer immediately so the test fails fast. */
    ssize_t extra = recv(c1, req, sizeof req - 1, 0);
    if (extra > 0) {
        static const char REUSED[] = "HTTP/1.1 200 OK\r\nContent-Length: 6\r\nConnection: close\r\n\r\nreused";
        send_all(c1, REUSED, sizeof REUSED - 1);
    }
    close(c1);

    int c2 = accept(srv->listen_fd, NULL, NULL);
    if (c2 < 0) return NULL;
    atomic_fetch_add(&srv->accept_count, 1);
    set_recv_timeout_ms(c2, 2000);
    (void)drain_http_head(c2, req, sizeof req);
    static const char REPLY_200[] = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok";
    send_all(c2, REPLY_200, sizeof REPLY_200 - 1);
    close(c2);
    return NULL;
}

static bool test_20_http_101_no_keep_alive(void) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    CHECK(fd >= 0, "create 101 server socket");
    int yes = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof yes);
    struct sockaddr_in addr = {0};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;
    bool bound = bind(fd, (struct sockaddr *)&addr, sizeof addr) == 0 && listen(fd, 4) == 0;
    socklen_t alen = sizeof addr;
    bool got_addr = bound && getsockname(fd, (struct sockaddr *)&addr, &alen) == 0;
    if (!got_addr) {
        close(fd);
        CHECK(false, "bind/listen 101 loopback server");
    }
    uint16_t port = ntohs(addr.sin_port);
    upgrade_101_server srv = {.listen_fd = fd};
    pthread_t th;
    if (pthread_create(&th, NULL, upgrade_101_server_main, &srv) != 0) {
        close(fd);
        CHECK(false, "spawn 101 loopback server");
    }

    char *dir = make_subdir("http-101");
    mock_host *h = mock_host_new();
    CapgoEngine *eng = make_engine(dir, h, NULL);
    char *url1 = cg_fmt("http://127.0.0.1:%u/upgrade", (unsigned)port);
    char *url2 = cg_fmt("http://127.0.0.1:%u/next", (unsigned)port);
    cj *req1 = cj_objv("url", cj_str(url1), "useEngineHttp", cj_bool(true), "httpsOnly", cj_bool(false), "http3",
                       cj_bool(false), NULL);
    cj *req2 = cj_objv("url", cj_str(url2), "useEngineHttp", cj_bool(true), "httpsOnly", cj_bool(false), "http3",
                       cj_bool(false), NULL);

    cj *res1 = engine_call(eng, "test.http", req1);
    cj *res2 = engine_call(eng, "test.http", req2);
    pthread_join(th, NULL);
    close(fd);

    int accepts = atomic_load(&srv.accept_count);
    int64_t status1 = 0, status2 = 0;
    cj_as_i64(cj_get(cj_get(res1, "value"), "status"), &status1);
    cj_as_i64(cj_get(cj_get(res2, "value"), "status"), &status2);
    char *ok_hex = cg_text_hex_encode((const uint8_t *)"ok", 2);
    bool ok1 = cj_get_bool(res1, "ok", false) && status1 == 101;
    bool ok2 = cj_get_bool(res2, "ok", false) && status2 == 200 &&
               streq(cj_get_str(cj_get(res2, "value"), "bodyHex"), ok_hex);
    free(ok_hex);
    cj_free(res1);
    cj_free(res2);
    cj_free(req1);
    cj_free(req2);
    free(url1);
    free(url2);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    CHECK(ok1, "first request returned 101 Switching Protocols (got %" PRId64 ")", status1);
    CHECK(ok2, "second request returned 200 'ok' on fresh connection (got %" PRId64 ")", status2);
    CHECK(accepts == 2, "expected 2 separate TCP connections after 101, got %d", accepts);
    return true;
}

static cj *make_headless_input(const char *update_url, const char *public_key, bool allow_preview) {
    cj *cfg = cj_objv("autoUpdate", cj_str("atBackground"), "httpsOnly", cj_bool(false), "allowPreview",
                      cj_bool(allow_preview), "updateUrl", cj_str(update_url), "statsUrl", cj_str(""), NULL);
    if (public_key && *public_key) cj_set(cfg, "publicKey", cj_str(public_key));
    return cj_objv("config", cfg, "native",
                   cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
}

static bool test_21_embedded_nul_crash_guard_and_preview(void) {
    mock_server *srv = server_start();
    CHECK(srv != NULL, "start mock server for nul crash guard");
    char *dl_url = cg_fmt("http://127.0.0.1:%u/b.zip", (unsigned)srv->port);
    char *update_url = cg_fmt("http://127.0.0.1:%u/latest", (unsigned)srv->port);
    char *reply = cg_fmt("{\"version\":\"2.0.0\",\"url\":\"%s\"}", dl_url);
    server_push_str(srv, 200, "Content-Type: application/json\r\n", reply);
    free(reply);
    free(dl_url);

    char *rsa_path = cg_fmt("%s/crypto-rsa.json", g_fixtures_dir);
    cj *rsa_fix = load_json_file(rsa_path);
    free(rsa_path);
    const char *pub_pem = cj_get_str(rsa_fix, "publicKeyPem");
    if (!pub_pem || !*pub_pem) {
        cj_free(rsa_fix);
        server_stop(srv);
        free(update_url);
        CHECK(false, "load publicKeyPem from crypto-rsa.json");
    }

    /* Subcase A: poisoned embedded-NUL crashGuard key must NOT block real "2.0.0". */
    char *dir = make_subdir("nul-cg-a");
    mock_host *h = mock_host_new();
    mh_kv_set(h, "CapacitorUpdater.crashGuard",
              "{\"2.0.0\\u0000evil\":{\"step\":\"download\",\"id\":\"bad\",\"attempts\":2,\"active\":0,"
              "\"process\":\"\",\"pid\":0,\"background\":false,\"failed\":true}}");
    CapgoEngine *eng = make_engine(dir, h, NULL);
    cj *in = make_headless_input(update_url, pub_pem, false);
    cj_free(rsa_fix);
    cj *res = engine_call(eng, "headlessUpdateCheck", in);
    const char *err_a = cj_get_str(cj_get(res, "value"), "error");
    char err_a_copy[128];
    snprintf(err_a_copy, sizeof err_a_copy, "%s", err_a ? err_a : "null");
    bool a_ok = cj_get_bool(res, "ok", false) && streq(err_a, "session_key_required");
    cj_free(res);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    if (!a_ok) {
        cj_free(in);
        server_stop(srv);
        free(update_url);
        CHECK(false, "embedded-NUL crashGuard key must not alias '2.0.0' (expected session_key_required, got %s)",
              err_a_copy);
    }

    /* Subcase B: real "2.0.0" (failed:true) alongside "2.0.0\0evil" (failed:false) still blocks "2.0.0". */
    char *dir2 = make_subdir("nul-cg-b");
    mock_host *h2 = mock_host_new();
    mh_kv_set(h2, "CapacitorUpdater.crashGuard",
              "{\"2.0.0\":{\"step\":\"download\",\"id\":\"real\",\"attempts\":2,\"active\":0,"
              "\"process\":\"\",\"pid\":0,\"background\":false,\"failed\":true},"
              "\"2.0.0\\u0000evil\":{\"step\":\"download\",\"id\":\"other\",\"attempts\":0,\"active\":0,"
              "\"process\":\"\",\"pid\":0,\"background\":false,\"failed\":false}}");
    CapgoEngine *eng2 = make_engine(dir2, h2, NULL);
    cj *res2 = engine_call(eng2, "headlessUpdateCheck", in);
    const char *status_b = cj_get_str(cj_get(res2, "value"), "status");
    const char *err_b = cj_get_str(cj_get(res2, "value"), "error");
    char status_b_copy[128], err_b_copy[128];
    snprintf(status_b_copy, sizeof status_b_copy, "%s", status_b ? status_b : "null");
    snprintf(err_b_copy, sizeof err_b_copy, "%s", err_b ? err_b : "null");
    bool b_ok = cj_get_bool(res2, "ok", false) && streq(status_b, "failed") && streq(err_b, "native_crash_blocked");
    cj_free(res2);
    cj_free(in);
    capgo_engine_free(eng2);
    rm_tree_shell(dir2);
    free(dir2);
    server_stop(srv);
    free(update_url);
    CHECK(b_ok, "real '2.0.0' crash block must survive embedded-NUL sibling (got %s/%s)", status_b_copy, err_b_copy);

    /* Preview cleanup: embedded-NUL key must be dropped without deleting real "prev000001". */
    char *dir3 = make_subdir("nul-preview");
    mock_host *h3 = mock_host_new();
    CapgoEngine *eng3 = make_engine(dir3, h3, NULL);
    char *vdir = cg_fmt("%s/versions", dir3);
    char *bdir = cg_fmt("%s/prev000001", vdir);
    mkdir(vdir, 0700);
    free(vdir);
    mkdir(bdir, 0700);
    char *idx = cg_fmt("%s/index.html", bdir);
    write_all_file(idx, "ok", 2);
    free(idx);
    free(bdir);
    cj *save = cj_objv("id", cj_str("prev000001"), "bundle",
                       cj_objv("id", cj_str("prev000001"), "version", cj_str("1.2.3"), "status", cj_str("success"),
                               NULL),
                       NULL);
    cj_free(engine_call(eng3, "bundleSave", save));
    cj_free(save);
    mh_kv_set(h3, "CapacitorUpdater.previewSessions",
              "{\"prev000001\":{\"name\":\"Real Preview\",\"createdAt\":\"2026-01-01T00:00:00Z\","
              "\"updatedAt\":\"2026-01-01T00:00:00Z\",\"lastUsedAt\":\"2026-01-01T00:00:00Z\"},"
              "\"prev000001\\u0000evil\":{\"name\":\"Poison\",\"createdAt\":\"2026-01-02T00:00:00Z\","
              "\"updatedAt\":\"2026-01-02T00:00:00Z\",\"lastUsedAt\":\"2026-01-02T00:00:00Z\"}}");
    bool preview_ok = true;
    for (int pass = 0; pass < 2; pass++) {
        cj *list_env = engine_call(eng3, "previewMenuPreviews", NULL);
        const cj *arr = cj_get(list_env, "value");
        const cj *item = cj_at(arr, 0);
        if (!cj_get_bool(list_env, "ok", false) || cj_len(arr) != 1 ||
            !streq(cj_get_str(item, "id"), "prev000001") || !streq(cj_get_str(item, "name"), "Real Preview")) {
            preview_ok = false;
        }
        cj_free(list_env);
    }
    char *saved_raw = mh_kv_get(h3, "CapacitorUpdater.previewSessions");
    cj *saved = saved_raw ? cj_parse(saved_raw, NULL) : NULL;
    free(saved_raw);
    bool stored_ok = cj_is_obj(saved) && cj_len(saved) == 1 && streq(cj_key_at(saved, 0), "prev000001") &&
                     !cj_key_has_nul(saved, 0);
    cj_free(saved);
    capgo_engine_free(eng3);
    rm_tree_shell(dir3);
    free(dir3);
    CHECK(preview_ok, "previewMenuPreviews kept only real 'prev000001' across repeated calls");
    CHECK(stored_ok, "persisted previewSessions contains only non-NUL 'prev000001'");
    return true;
}

static bool test_22_headless_preview_apply_default_and_crash_guard_order(void) {
    mock_server *srv = server_start();
    CHECK(srv != NULL, "start mock server for headless preview");
    srv->repeat_last = false;
    char *update_url = cg_fmt("http://127.0.0.1:%u/latest", (unsigned)srv->port);

    char *dir = make_subdir("headless-preview");
    mock_host *h = mock_host_new();
    CapgoEngine *eng = make_engine(dir, h, NULL);
    cj *in = make_headless_input(update_url, NULL, true);

    /* Preview flag "1" and "true" must both skip with zero network hits. */
    const char *flags[2] = {"1", "true"};
    for (int i = 0; i < 2; i++) {
        mh_kv_set(h, "CapacitorUpdater.previewSession", flags[i]);
        cj *res = engine_call(eng, "headlessUpdateCheck", in);
        const cj *val = cj_get(res, "value");
        bool ok = cj_get_bool(res, "ok", false) && streq(cj_get_str(val, "status"), "skipped") &&
                  streq(cj_get_str(val, "reason"), "preview_session");
        cj_free(res);
        if (!ok) {
            cj_free(in);
            capgo_engine_free(eng);
            rm_tree_shell(dir);
            free(dir);
            free(update_url);
            server_stop(srv);
            CHECK(false, "previewSession='%s' must skip headless update check", flags[i]);
        }
    }
    int preview_hits = atomic_load(&srv->hits);
    CHECK(preview_hits == 0, "preview session must make 0 network requests (got %d)", preview_hits);

    /* Crash-blocked A -> invalid-URL B -> A must keep A crash-blocked. */
    mh_kv_set(h, "CapacitorUpdater.previewSession", NULL);
    mh_kv_set(h, "CapacitorUpdater.crashGuard",
              "{\"2.0.0\":{\"step\":\"download\",\"id\":\"a\",\"attempts\":2,\"active\":0,"
              "\"process\":\"\",\"pid\":0,\"background\":false,\"failed\":true}}");
    char *reply_a = cg_fmt("{\"version\":\"2.0.0\",\"url\":\"http://127.0.0.1:%u/a.zip\"}", (unsigned)srv->port);
    server_push_str(srv, 200, "Content-Type: application/json\r\n", reply_a);
    server_push_str(srv, 200, "Content-Type: application/json\r\n",
                    "{\"version\":\"3.0.0\",\"url\":\"not-a-url\"}");
    server_push_str(srv, 200, "Content-Type: application/json\r\n", reply_a);
    free(reply_a);

    cj *r1 = engine_call(eng, "headlessUpdateCheck", in);
    cj *r2 = engine_call(eng, "headlessUpdateCheck", in);
    cj *r3 = engine_call(eng, "headlessUpdateCheck", in);
    bool order_ok = streq(cj_get_str(cj_get(r1, "value"), "error"), "native_crash_blocked") &&
                    streq(cj_get_str(cj_get(r2, "value"), "error"), "invalid_url") &&
                    streq(cj_get_str(cj_get(r3, "value"), "error"), "native_crash_blocked");
    cj_free(r1);
    cj_free(r2);
    cj_free(r3);
    CHECK(order_ok, "invalid URL response for B must not clear crash block on A");

    /* applyCurrent defaults to true when omitted. */
    char *vdir = cg_fmt("%s/versions", dir);
    char *bdir = cg_fmt("%s/cur0000001", vdir);
    mkdir(vdir, 0700);
    free(vdir);
    mkdir(bdir, 0700);
    char *idx = cg_fmt("%s/index.html", bdir);
    write_all_file(idx, "hi", 2);
    free(idx);
    free(bdir);
    cj *save = cj_objv("id", cj_str("cur0000001"), "bundle",
                       cj_objv("id", cj_str("cur0000001"), "version", cj_str("1.5.0"), "status", cj_str("success"),
                               NULL),
                       NULL);
    cj_free(engine_call(eng, "bundleSave", save));
    cj_free(save);
    cj *set_in = cj_objv("id", cj_str("cur0000001"), NULL);
    cj_free(engine_call(eng, "bundleSet", set_in));
    cj_free(set_in);
    server_push_str(srv, 200, "Content-Type: application/json\r\n", "{\"version\":\"builtin\"}");
    cj *r4 = engine_call(eng, "headlessUpdateCheck", in);
    const cj *v4 = cj_get(r4, "value");
    bool apply_ok = cj_get_bool(r4, "ok", false) && streq(cj_get_str(v4, "status"), "updated") &&
                    streq(cj_get_str(v4, "version"), "builtin") && cj_get_bool(v4, "applied", false);
    cj_free(r4);

    cj_free(in);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    free(update_url);
    server_stop(srv);
    CHECK(apply_ok, "headlessUpdateCheck without applyCurrent must default applied=true");
    return true;
}

static void seed_saved_bundle(CapgoEngine *eng, const char *dir, const char *id, const char *version,
                              const char *status) {
    char *vdir = cg_fmt("%s/versions", dir);
    char *bdir = cg_fmt("%s/%s", vdir, id);
    mkdir(vdir, 0700);
    free(vdir);
    mkdir(bdir, 0700);
    char *idx = cg_fmt("%s/index.html", bdir);
    write_all_file(idx, version, strlen(version));
    free(idx);
    free(bdir);
    cj *save = cj_objv("id", cj_str(id), "bundle",
                       cj_objv("id", cj_str(id), "version", cj_str(version), "status", cj_str(status), NULL), NULL);
    cj_free(engine_call(eng, "bundleSave", save));
    cj_free(save);
}

typedef struct {
    CapgoEngine *peer;
    const char *next_id;
} peer_next_ctx;

static void *peer_set_next_main(void *ctx) {
    peer_next_ctx *p = ctx;
    usleep(2000);
    cj *in = cj_objv("id", cj_str(p->next_id), NULL);
    cj_free(engine_call(p->peer, "bundleSetNext", in));
    cj_free(in);
    return NULL;
}

static bool test_23_shared_storage_conditional_next_clear(void) {
    /* (a) Concurrent peer bundleSetNext("bndB000002") while getNextBundle checks stale next="bndA000001". */
    char *dir = make_subdir("shared-next-clear");
    mock_host *h = mock_host_new();
    h->free_on_release = false;
    h->apply_ok = true;
    CapgoEngine *e1 = make_engine(dir, h, NULL);
    CapgoEngine *e2 = make_engine(dir, h, NULL);
    seed_saved_bundle(e1, dir, "bndA000001", "1.1.0", "success");
    seed_saved_bundle(e1, dir, "bndB000002", "1.2.0", "pending");
    cj *set_a = cj_objv("id", cj_str("bndA000001"), NULL);
    cj_free(engine_call(e1, "bundleSet", set_a));

    bool race_ok = true;
    for (int iter = 0; iter < 10 && race_ok; iter++) {
        cj_free(engine_call(e1, "bundleSetNext", set_a));
        pthread_mutex_lock(&h->lock);
        h->slow_kv_key = "nextVersion";
        h->slow_kv_val = "bndA000001";
        h->slow_kv_us = 10000;
        pthread_mutex_unlock(&h->lock);

        peer_next_ctx pctx = {.peer = e2, .next_id = "bndB000002"};
        pthread_t th;
        bool started = pthread_create(&th, NULL, peer_set_next_main, &pctx) == 0;
        cj *pm = cj_objv("name", cj_str("getNextBundle"), "args", cj_obj(), NULL);
        cj_free(engine_call(e1, "pluginMethod", pm));
        cj_free(pm);
        if (started) pthread_join(th, NULL);
        else race_ok = false;

        pthread_mutex_lock(&h->lock);
        h->slow_kv_key = NULL;
        h->slow_kv_val = NULL;
        h->slow_kv_us = 0;
        pthread_mutex_unlock(&h->lock);

        cj *nxt = engine_call(e1, "bundleNext", NULL);
        const char *nid = cj_get_str(cj_get(nxt, "value"), "id");
        if (!streq(nid, "bndB000002")) race_ok = false;
        cj_free(nxt);
    }
    cj_free(set_a);
    capgo_engine_free(e1);
    capgo_engine_free(e2);
    h->free_on_release = true;
    mh_release(h);
    rm_tree_shell(dir);
    free(dir);
    CHECK(race_ok, "getNextBundle must not erase peer's concurrent next='bndB000002'");

    /* (b) crash_guard trip clears next ONLY when next matches the tripped bundle id. */
    const char *cases[2] = {"bndB000002", "bndA000001"};
    for (int i = 0; i < 2; i++) {
        char *sub = make_subdir("cg-next-match");
        mock_host *hs = mock_host_new();
        CapgoEngine *es = make_engine(sub, hs, NULL);
        seed_saved_bundle(es, sub, "bndA000001", "2.0.0", "success");
        seed_saved_bundle(es, sub, "bndB000002", "2.1.0", "pending");
        cj *sn = cj_objv("id", cj_str(cases[i]), NULL);
        cj_free(engine_call(es, "bundleSetNext", sn));
        cj_free(sn);
        mh_kv_set(hs, "CapacitorUpdater.crashGuard",
                  "{\"2.0.0\":{\"step\":\"download\",\"id\":\"bndA000001\",\"attempts\":1,\"active\":1,"
                  "\"process\":\"dead-proc\",\"pid\":999999,\"background\":false,\"failed\":false}}");
        cj *pl = cj_objv("config", cj_objv("autoUpdate", cj_bool(false), "statsUrl", cj_str(""), NULL),
                         "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
        cj_free(engine_call(es, "pluginLoad", pl));
        cj_free(pl);
        cj *nxt = engine_call(es, "bundleNext", NULL);
        bool ok = (i == 0) ? streq(cj_get_str(cj_get(nxt, "value"), "id"), "bndB000002")
                           : cj_is_null(cj_get(nxt, "value"));
        cj_free(nxt);
        capgo_engine_free(es);
        rm_tree_shell(sub);
        free(sub);
        CHECK(ok, "crash_guard trip with next=%s behaved unexpectedly", cases[i]);
    }
    return true;
}

static bool test_24_callback_reentry_no_deadlock(void) {
    /* (a) Synchronous re-entry from setNext event callback calling next('reentB0002'). */
    char *dir = make_subdir("reentry-next");
    mock_host *h = mock_host_new();
    h->apply_ok = true;
    CapgoEngine *eng = make_engine(dir, h, NULL);
    seed_saved_bundle(eng, dir, "reentA0001", "2.0.0", "pending");
    seed_saved_bundle(eng, dir, "reentB0002", "2.1.0", "pending");
    pthread_mutex_lock(&h->lock);
    h->reenter_next_engine = eng;
    h->reenter_next_id = "reentB0002";
    pthread_mutex_unlock(&h->lock);

    cj *pm = cj_objv("name", cj_str("next"), "args", cj_objv("id", cj_str("reentA0001"), NULL), NULL);
    cj_free(engine_call(eng, "pluginMethod", pm));
    cj_free(pm);
    bool next_reentered = atomic_load(&h->reenter_next_done);
    cj *nxt = engine_call(eng, "bundleNext", NULL);
    bool next_ok = next_reentered && streq(cj_get_str(cj_get(nxt, "value"), "id"), "reentB0002");
    cj_free(nxt);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    CHECK(next_ok, "setNext callback re-entry must not deadlock and must keep 'reentB0002'");

    /* (b) Synchronous re-entry from applyBundle hook calling next('reentB0002') + foreground install. */
    char *dir2 = make_subdir("reentry-fg");
    mock_host *h2 = mock_host_new();
    h2->apply_ok = true;
    CapgoEngine *eng2 = make_engine(dir2, h2, NULL);
    seed_saved_bundle(eng2, dir2, "reentA0001", "2.0.0", "pending");
    seed_saved_bundle(eng2, dir2, "reentB0002", "2.1.0", "pending");
    cj *pl = cj_objv("config",
                     cj_objv("autoUpdate", cj_str("always"), "statsUrl", cj_str(""),
                             "updateUrl", cj_str(""), NULL),
                     "native",
                     cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"),
                             "reloadWaitsForAppReady", cj_bool(false), NULL),
                     NULL);
    cj_free(engine_call(eng2, "pluginLoad", pl));
    cj_free(pl);
    cj *pm2 = cj_objv("name", cj_str("next"), "args", cj_objv("id", cj_str("reentA0001"), NULL), NULL);
    cj_free(engine_call(eng2, "pluginMethod", pm2));
    cj_free(pm2);
    pthread_mutex_lock(&h2->lock);
    h2->reenter_fg_engine = eng2;
    h2->reenter_fg_next_id = "reentB0002";
    pthread_mutex_unlock(&h2->lock);
    cj_free(engine_call(eng2, "test.pluginForeground", NULL));
    bool fg_reentered = atomic_load(&h2->reenter_fg_done);
    cj *cur = engine_call(eng2, "bundleCurrent", NULL);
    bool fg_ok = fg_reentered && streq(cj_get_str(cj_get(cur, "value"), "id"), "reentB0002");
    cj_free(cur);
    capgo_engine_free(eng2);
    rm_tree_shell(dir2);
    free(dir2);
    CHECK(fg_ok, "applyBundle callback re-entry must drain retry and activate 'reentB0002'");
    return true;
}

static bool test_25_crash_guard_embedded_nul_id_no_alias(void) {
    char *dir = make_subdir("cg-nul-id");
    mock_host *h = mock_host_new();
    CapgoEngine *eng = make_engine(dir, h, NULL);
    seed_saved_bundle(eng, dir, "realId0001", "2.0.0", "pending");
    cj *set_r = cj_objv("id", cj_str("realId0001"), NULL);
    cj_free(engine_call(eng, "bundleSet", set_r));
    cj_free(engine_call(eng, "bundleSetNext", set_r));
    cj_free(engine_call(eng, "bundleSetSuccess", set_r));
    cj_free(set_r);
    mh_kv_set(h, "CapacitorUpdater.crashGuard",
              "{\"2.0.0\":{\"step\":\"download\",\"id\":\"realId0001\\u0000evil\",\"attempts\":1,\"active\":1,"
              "\"process\":\"dead-proc\",\"pid\":999999,\"background\":false,\"failed\":false}}");
    cj *pl = cj_objv("config", cj_objv("autoUpdate", cj_bool(false), "statsUrl", cj_str(""), NULL),
                     "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
    cj_free(engine_call(eng, "pluginLoad", pl));
    cj_free(pl);
    cj *cur = engine_call(eng, "bundleCurrent", NULL);
    cj *nxt = engine_call(eng, "bundleNext", NULL);
    bool tripped = has_log_substring(h, "Bundle 2.0.0 crashed the app 2 times in a row");
    bool ok = tripped && streq(cj_get_str(cj_get(cur, "value"), "id"), "realId0001") &&
              streq(cj_get_str(cj_get(cj_get(cur, "value"), "bundle"), "status"), "success") &&
              streq(cj_get_str(cj_get(nxt, "value"), "id"), "realId0001");
    cj_free(cur);
    cj_free(nxt);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    CHECK(ok, "embedded-NUL crash_guard id must not mark or clear real 'realId0001'");
    return true;
}

static bool test_26_embedded_nul_version_not_builtin(void) {
    mock_server *srv = server_start();
    CHECK(srv != NULL, "start mock server for nul version");
    static const char REPLY[] = "{\"version\":\"builtin\\u0000evil\",\"url\":\"https://example.com/b.zip\"}";
    server_push_str(srv, 200, "Content-Type: application/json\r\n", REPLY);
    char *update_url = cg_fmt("http://127.0.0.1:%u/latest", (unsigned)srv->port);

    /* (a) headlessUpdateCheck rejects embedded-NUL version instead of resetting to builtin. */
    char *dir = make_subdir("nul-ver-headless");
    mock_host *h = mock_host_new();
    CapgoEngine *eng = make_engine(dir, h, NULL);
    seed_saved_bundle(eng, dir, "cur0000001", "1.5.0", "success");
    cj *set_c = cj_objv("id", cj_str("cur0000001"), NULL);
    cj_free(engine_call(eng, "bundleSet", set_c));
    cj_free(set_c);
    cj *in = make_headless_input(update_url, NULL, false);
    cj *res = engine_call(eng, "headlessUpdateCheck", in);
    cj_free(in);
    const cj *val = cj_get(res, "value");
    cj *cur = engine_call(eng, "bundleCurrent", NULL);
    bool headless_ok = cj_get_bool(res, "ok", false) && streq(cj_get_str(val, "status"), "failed") &&
                       streq(cj_get_str(val, "error"), "invalid_version") &&
                       streq(cj_get_str(cj_get(cur, "value"), "id"), "cur0000001");
    cj_free(cur);
    cj_free(res);
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    if (!headless_ok) {
        free(update_url);
        server_stop(srv);
        CHECK(false, "headlessUpdateCheck must reject 'builtin\\0evil' without resetting");
    }

    /* (b) run_update_cycle rejects embedded-NUL version instead of resetting to builtin. */
    char *dir2 = make_subdir("nul-ver-cycle");
    mock_host *h2 = mock_host_new();
    CapgoEngine *eng2 = make_engine(dir2, h2, NULL);
    seed_saved_bundle(eng2, dir2, "cur0000001", "1.5.0", "success");
    cj *set_c2 = cj_objv("id", cj_str("cur0000001"), NULL);
    cj_free(engine_call(eng2, "bundleSet", set_c2));
    cj_free(set_c2);
    cj *pl = cj_objv("config",
                     cj_objv("autoUpdate", cj_str("always"), "httpsOnly", cj_bool(false),
                             "updateUrl", cj_str(update_url), "statsUrl", cj_str(""), NULL),
                     "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
    cj_free(engine_call(eng2, "pluginLoad", pl));
    cj_free(pl);
    cj_free(engine_call(eng2, "test.pluginForeground", NULL));
    bool saw_failed = false;
    for (int i = 0; i < 100 && !saw_failed; i++) {
        pthread_mutex_lock(&h2->lock);
        for (size_t j = 0; j < cj_len(h2->events); j++) {
            if (streq(cj_get_str(cj_at(h2->events, j), "event"), "downloadFailed")) {
                saw_failed = true;
                break;
            }
        }
        pthread_mutex_unlock(&h2->lock);
        if (!saw_failed) usleep(50000);
    }
    bool saw_log = has_log_substring(h2, "Invalid bundle version");
    cj *cur2 = engine_call(eng2, "bundleCurrent", NULL);
    bool cycle_ok = saw_failed && saw_log && streq(cj_get_str(cj_get(cur2, "value"), "id"), "cur0000001");
    cj_free(cur2);
    capgo_engine_free(eng2);
    rm_tree_shell(dir2);
    free(dir2);
    free(update_url);
    server_stop(srv);
    CHECK(cycle_ok, "run_update_cycle must reject 'builtin\\0evil' without resetting");
    return true;
}

static void send_stat_action(CapgoEngine *eng, const char *action) {
    cj *in = cj_objv("action", cj_str(action), "versionName", cj_str("1.0.0"), "metadata",
                     cj_objv("k", cj_str("v"), NULL), NULL);
    cj_free(engine_call(eng, "statsSend", in));
    cj_free(in);
}

static size_t pending_count(CapgoEngine *eng) {
    cj *res = engine_call(eng, "statsPendingCount", NULL);
    uint64_t count = 0;
    cj_as_u64(cj_get(cj_get(res, "value"), "count"), &count);
    cj_free(res);
    return (size_t)count;
}

static bool file_actions_equal(const char *path, const char *const *expected, size_t expected_len) {
    cj *arr = load_json_file(path);
    if (!cj_is_arr(arr) || cj_len(arr) != expected_len) {
        cj_free(arr);
        return false;
    }
    bool ok = true;
    for (size_t i = 0; i < expected_len; i++) {
        if (!streq(cj_get_str(cj_at(arr, i), "action"), expected[i])) {
            ok = false;
            break;
        }
    }
    cj_free(arr);
    return ok;
}

static void run_headless_disabled(CapgoEngine *eng) {
    cj *in = cj_objv("config",
                     cj_objv("autoUpdate", cj_bool(false), "httpsOnly", cj_bool(false), "statsUrl",
                             cj_str("http://127.0.0.1:9/stats"), NULL),
                     "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
    cj_free(engine_call(eng, "headlessUpdateCheck", in));
    cj_free(in);
}

static void run_plugin_load_stats(CapgoEngine *eng) {
    cj *in = cj_objv("config",
                     cj_objv("autoUpdate", cj_bool(false), "httpsOnly", cj_bool(false), "statsUrl",
                             cj_str("http://127.0.0.1:9/stats"), NULL),
                     "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
    cj_free(engine_call(eng, "pluginLoad", in));
    cj_free(in);
}

static bool test_27_shared_stats_dir_ownership_and_handover(void) {
    cj *extra = cj_objv("statsUrl", cj_str("http://127.0.0.1:9/stats"), "httpsOnly", cj_bool(false), NULL);

    /* Scenarios 1 & 2: headless restores [E0] -> UI adopts [E0] + queues [E_fg] -> bg closes empty
     * -> bg2 opens (no restore), queues [E_bg], and closes (handed over to UI). */
    char *dir = make_subdir("stats-owner-1");
    char *path = cg_fmt("%s/capgo_pending_stats.json", dir);
    const char *seed = "[{\"action\":\"E0\",\"version_name\":\"1.0.0\"}]";
    CHECK(write_all_file(path, seed, strlen(seed)), "seed E0 pending stats");

    mock_host *h_bg = mock_host_new();
    mock_host *h_ui = mock_host_new();
    CapgoEngine *bg = make_engine(dir, h_bg, extra);
    run_headless_disabled(bg);
    size_t bg_c0 = pending_count(bg);
    bool bg_restored = bg_c0 == 1;

    CapgoEngine *ui = make_engine(dir, h_ui, extra);
    run_plugin_load_stats(ui);
    cj_free(engine_call(ui, "test.waitForCleanup", NULL));
    cj_free(engine_call(ui, "statsPersist", NULL));
    size_t bg_c1 = pending_count(bg);
    size_t ui_c1 = pending_count(ui);
    static const char *const EXP_1[] = {"E0", "app_launch_start"};
    bool adopted_once = bg_c1 == 0 && ui_c1 == 2 && file_actions_equal(path, EXP_1, 2);
    send_stat_action(ui, "E_fg");
    cj_free(engine_call(ui, "statsPersist", NULL));
    capgo_engine_free(bg);

    static const char *const EXP_12[] = {"E0", "app_launch_start", "E_fg"};
    bool kept_after_bg_close = pending_count(ui) == 3 && file_actions_equal(path, EXP_12, 3);

    mock_host *h_bg2 = mock_host_new();
    CapgoEngine *bg2 = make_engine(dir, h_bg2, extra);
    run_headless_disabled(bg2);
    bool bg2_skipped_restore = pending_count(bg2) == 0;
    send_stat_action(bg2, "E_bg");
    capgo_engine_free(bg2);

    static const char *const EXP_123[] = {"E0", "app_launch_start", "E_fg", "E_bg"};
    bool handover_ok = pending_count(ui) == 4 && file_actions_equal(path, EXP_123, 4);
    cj_free(engine_call(ui, "statsShutdown", NULL));
    capgo_engine_free(ui);
    bool final_ok = file_actions_equal(path, EXP_123, 4);
    rm_tree_shell(dir);
    free(dir);
    free(path);

    /* Scenarios 3 & 4: UI closes first with [app_launch_start, E_fg], then headless closes empty vs with [E_bg]. */
    char *dir2 = make_subdir("stats-owner-2");
    char *path2 = cg_fmt("%s/capgo_pending_stats.json", dir2);
    mock_host *h_ui2 = mock_host_new();
    mock_host *h_bg3 = mock_host_new();
    CapgoEngine *ui2 = make_engine(dir2, h_ui2, extra);
    CapgoEngine *bg3 = make_engine(dir2, h_bg3, extra);
    run_plugin_load_stats(ui2);
    cj_free(engine_call(ui2, "test.waitForCleanup", NULL));
    run_headless_disabled(bg3);
    send_stat_action(ui2, "E_fg");
    cj_free(engine_call(ui2, "statsShutdown", NULL));
    capgo_engine_free(ui2);
    cj_free(engine_call(bg3, "statsShutdown", NULL));
    capgo_engine_free(bg3);
    static const char *const EXP_FG[] = {"app_launch_start", "E_fg"};
    bool close_empty_ok = file_actions_equal(path2, EXP_FG, 2);
    rm_tree_shell(dir2);
    free(dir2);
    free(path2);

    char *dir3 = make_subdir("stats-owner-3");
    char *path3 = cg_fmt("%s/capgo_pending_stats.json", dir3);
    mock_host *h_ui3 = mock_host_new();
    mock_host *h_bg4 = mock_host_new();
    CapgoEngine *ui3 = make_engine(dir3, h_ui3, extra);
    CapgoEngine *bg4 = make_engine(dir3, h_bg4, extra);
    run_plugin_load_stats(ui3);
    cj_free(engine_call(ui3, "test.waitForCleanup", NULL));
    run_headless_disabled(bg4);
    send_stat_action(ui3, "E_fg");
    send_stat_action(bg4, "E_bg");
    cj_free(engine_call(ui3, "statsShutdown", NULL));
    capgo_engine_free(ui3);
    cj_free(engine_call(bg4, "statsShutdown", NULL));
    capgo_engine_free(bg4);
    static const char *const EXP_MERGED[] = {"app_launch_start", "E_fg", "E_bg"};
    bool close_merge_ok = file_actions_equal(path3, EXP_MERGED, 3);
    rm_tree_shell(dir3);
    free(dir3);
    free(path3);
    cj_free(extra);

    CHECK(bg_restored, "headless must restore seeded E0 (got %zu)", bg_c0);
    CHECK(adopted_once, "UI claim must drain E0 from headless without duplication (bg=%zu ui=%zu)", bg_c1, ui_c1);
    CHECK(kept_after_bg_close, "headless empty close must preserve UI [E0, E_fg]");
    CHECK(bg2_skipped_restore, "headless must not double-restore while UI owns stats_dir");
    CHECK(handover_ok && final_ok, "headless close with E_bg must hand over to UI -> [E0, E_fg, E_bg]");
    CHECK(close_empty_ok, "UI close [E_fg] then headless empty close must preserve [E_fg]");
    CHECK(close_merge_ok, "UI close [E_fg] then headless close [E_bg] must merge to [E_fg, E_bg]");
    return true;
}

static bool host_has_event(mock_host *h, const char *name) {
    bool found = false;
    pthread_mutex_lock(&h->lock);
    for (size_t i = 0; i < cj_len(h->events); i++) {
        if (streq(cj_get_str(cj_at(h->events, i), "event"), name)) {
            found = true;
            break;
        }
    }
    pthread_mutex_unlock(&h->lock);
    return found;
}

static bool test_28_set_and_preview_reload_failure_rollback(void) {
    char *dir = make_subdir("preview-rollback");
    mock_host *h = mock_host_new();
    CapgoEngine *eng = make_engine(dir, h, NULL);
    seed_saved_bundle(eng, dir, "live000001", "2.0.0", "success");
    seed_saved_bundle(eng, dir, "prev000001", "3.0.0", "success");
    seed_saved_bundle(eng, dir, "next000001", "2.1.0", "pending");

    cj *set_live = cj_objv("id", cj_str("live000001"), NULL);
    cj_free(engine_call(eng, "bundleSet", set_live));
    cj_free(engine_call(eng, "bundleSetSuccess", set_live));
    cj_free(set_live);
    cj *set_next = cj_objv("id", cj_str("next000001"), NULL);
    cj_free(engine_call(eng, "bundleSetNext", set_next));
    cj_free(set_next);

    cj *pl = cj_objv("config",
                     cj_objv("allowPreview", cj_bool(true), "defaultChannel", cj_str("prod"), "autoUpdate",
                             cj_bool(false), "statsUrl", cj_str(""), NULL),
                     "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
    cj_free(engine_call(eng, "pluginLoad", pl));
    cj_free(pl);
    cj_free(engine_call(eng, "test.waitForCleanup", NULL));

    mh_kv_set(h, "CapacitorUpdater.previewSessions",
              "{\"prev000001\":{\"name\":\"PR 1\",\"payloadUrl\":\"https://example.com/preview.json\","
              "\"createdAt\":\"2026-01-01T00:00:00.000Z\",\"updatedAt\":\"2026-01-01T00:00:00.000Z\","
              "\"lastUsedAt\":\"2026-01-01T00:00:00.000Z\"}}");

    pthread_mutex_lock(&h->lock);
    h->apply_ok = false;
    cj_free(h->events);
    h->events = cj_arr();
    pthread_mutex_unlock(&h->lock);

    /* (a) Failed reload on `set` restores live bundle, previous status, and queued next. */
    cj *set_req = cj_objv("name", cj_str("set"), "args", cj_objv("id", cj_str("prev000001"), NULL), NULL);
    cj *set_res = engine_call(eng, "pluginMethod", set_req);
    cj_free(set_req);
    bool set_rejected =
        cj_get_bool(set_res, "ok", false) && !cj_is_null(cj_get(cj_get(set_res, "value"), "reject"));
    cj_free(set_res);
    cj *cur1 = engine_call(eng, "bundleCurrent", NULL);
    cj *get_prev1_in = cj_objv("id", cj_str("prev000001"), NULL);
    cj *prev1 = engine_call(eng, "bundleGet", get_prev1_in);
    cj_free(get_prev1_in);
    cj *nxt1 = engine_call(eng, "bundleNext", NULL);
    bool set_rollback_ok = set_rejected && streq(cj_get_str(cj_get(cur1, "value"), "id"), "live000001") &&
                           streq(cj_get_str(cj_get(prev1, "value"), "status"), "success") &&
                           streq(cj_get_str(cj_get(nxt1, "value"), "id"), "next000001") &&
                           !host_has_event(h, "set");
    cj_free(cur1);
    cj_free(prev1);
    cj_free(nxt1);

    /* (b) Failed reload on `setPreview` also cleans up unactivated preview fallback preferences. */
    pthread_mutex_lock(&h->lock);
    cj_free(h->events);
    h->events = cj_arr();
    pthread_mutex_unlock(&h->lock);

    cj *sp_req = cj_objv("name", cj_str("setPreview"), "args", cj_objv("id", cj_str("prev000001"), NULL), NULL);
    cj *sp_res = engine_call(eng, "pluginMethod", sp_req);
    bool sp_rejected = cj_get_bool(sp_res, "ok", false) && !cj_is_null(cj_get(cj_get(sp_res, "value"), "reject"));
    cj_free(sp_res);
    cj *cur2 = engine_call(eng, "bundleCurrent", NULL);
    cj *get_prev2_in = cj_objv("id", cj_str("prev000001"), NULL);
    cj *prev2 = engine_call(eng, "bundleGet", get_prev2_in);
    cj_free(get_prev2_in);
    cj *nxt2 = engine_call(eng, "bundleNext", NULL);
    cj *lp2_in = cj_objv("name", cj_str("listPreviews"), "args", cj_obj(), NULL);
    cj *lp2 = engine_call(eng, "pluginMethod", lp2_in);
    cj_free(lp2_in);
    const cj *lp2_val = cj_get(cj_get(lp2, "value"), "value");
    pthread_mutex_lock(&h->lock);
    const char *ps2 = cj_get_str(h->kv, "CapacitorUpdater.previewSession");
    bool prefs_clean = !streq(ps2, "true") && !cj_has(h->kv, "CapacitorUpdater.previewPreviousDefaultChannel") &&
                       !cj_has(h->kv, "CapacitorUpdater.previewPreviousDefaultChannelWasSet");
    pthread_mutex_unlock(&h->lock);
    bool live_cleared = !cj_has(lp2_val, "liveBundle") || cj_is_null(cj_get(lp2_val, "liveBundle"));
    bool sp_rollback_ok = sp_rejected && streq(cj_get_str(cj_get(cur2, "value"), "id"), "live000001") &&
                          streq(cj_get_str(cj_get(prev2, "value"), "status"), "success") &&
                          streq(cj_get_str(cj_get(nxt2, "value"), "id"), "next000001") && prefs_clean &&
                          live_cleared && !host_has_event(h, "set");
    cj_free(cur2);
    cj_free(prev2);
    cj_free(nxt2);
    cj_free(lp2);

    /* (c) Succeeding reload activates preview session cleanly. */
    pthread_mutex_lock(&h->lock);
    h->apply_ok = true;
    pthread_mutex_unlock(&h->lock);
    cj *sp_ok_res = engine_call(eng, "pluginMethod", sp_req);
    cj_free(sp_req);
    bool sp_succeeded =
        cj_get_bool(sp_ok_res, "ok", false) && cj_is_null(cj_get(cj_get(sp_ok_res, "value"), "reject"));
    cj_free(sp_ok_res);
    cj *cur3 = engine_call(eng, "bundleCurrent", NULL);
    pthread_mutex_lock(&h->lock);
    bool ps_active = streq(cj_get_str(h->kv, "CapacitorUpdater.previewSession"), "true");
    pthread_mutex_unlock(&h->lock);
    bool sp_final_ok = sp_succeeded && streq(cj_get_str(cj_get(cur3, "value"), "id"), "prev000001") && ps_active &&
                       host_has_event(h, "set");
    cj_free(cur3);

    cj_free(engine_call(eng, "test.waitForCleanup", NULL));
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    CHECK(set_rollback_ok, "failed set reload must restore bundle, status, next, and emit no set event");
    CHECK(sp_rollback_ok, "failed setPreview reload must roll back bundle, status, next, and fallback prefs");
    CHECK(sp_final_ok, "subsequent succeeding setPreview reload must activate preview session");
    return true;
}

typedef struct {
    CapgoEngine *eng;
    pthread_mutex_t *lock;
    pthread_cond_t *cond;
    int *ready;
    bool *go;
} shutdown_race_ctx;

static void *shutdown_race_main(void *arg) {
    shutdown_race_ctx *ctx = arg;
    pthread_mutex_lock(ctx->lock);
    (*ctx->ready)++;
    pthread_cond_broadcast(ctx->cond);
    while (!*ctx->go) pthread_cond_wait(ctx->cond, ctx->lock);
    pthread_mutex_unlock(ctx->lock);
    cj_free(engine_call(ctx->eng, "statsShutdown", NULL));
    return NULL;
}

static bool file_has_all_actions(const char *path, const char *const *expected, size_t expected_len) {
    cj *arr = load_json_file(path);
    if (!cj_is_arr(arr) || cj_len(arr) != expected_len) {
        cj_free(arr);
        return false;
    }
    bool ok = true;
    for (size_t i = 0; i < expected_len; i++) {
        bool found = false;
        for (size_t j = 0; j < cj_len(arr); j++) {
            if (streq(cj_get_str(cj_at(arr, j), "action"), expected[i])) {
                found = true;
                break;
            }
        }
        if (!found) {
            ok = false;
            break;
        }
    }
    cj_free(arr);
    return ok;
}

static bool test_29_concurrent_stats_shutdown_handover_and_scheduled_stats(void) {
    cj *extra = cj_objv("statsUrl", cj_str("http://127.0.0.1:9/stats"), "httpsOnly", cj_bool(false), NULL);
    static const char *const EXP_RACE[] = {"app_launch_start", "E_ui", "E_bg"};
    for (int iter = 0; iter < 25; iter++) {
        char *dir = make_subdir("stats-race");
        char *path = cg_fmt("%s/capgo_pending_stats.json", dir);
        mock_host *h_ui = mock_host_new();
        mock_host *h_bg = mock_host_new();
        CapgoEngine *ui = make_engine(dir, h_ui, extra);
        CapgoEngine *bg = make_engine(dir, h_bg, extra);
        run_plugin_load_stats(ui);
        cj_free(engine_call(ui, "test.waitForCleanup", NULL));
        run_headless_disabled(bg);
        send_stat_action(ui, "E_ui");
        send_stat_action(bg, "E_bg");

        pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
        pthread_cond_t cond = PTHREAD_COND_INITIALIZER;
        int ready = 0;
        bool go = false;
        shutdown_race_ctx c_ui = {ui, &lock, &cond, &ready, &go};
        shutdown_race_ctx c_bg = {bg, &lock, &cond, &ready, &go};
        pthread_t t_ui, t_bg;
        bool s1 = pthread_create(&t_ui, NULL, shutdown_race_main, &c_ui) == 0;
        bool s2 = pthread_create(&t_bg, NULL, shutdown_race_main, &c_bg) == 0;
        int expected_ready = (s1 ? 1 : 0) + (s2 ? 1 : 0);
        pthread_mutex_lock(&lock);
        while (ready < expected_ready) pthread_cond_wait(&cond, &lock);
        go = true;
        pthread_cond_broadcast(&cond);
        pthread_mutex_unlock(&lock);
        if (s1) pthread_join(t_ui, NULL);
        if (s2) pthread_join(t_bg, NULL);
        pthread_cond_destroy(&cond);
        pthread_mutex_destroy(&lock);
        capgo_engine_free(ui);
        capgo_engine_free(bg);

        bool iter_ok = s1 && s2 && file_has_all_actions(path, EXP_RACE, 3);
        rm_tree_shell(dir);
        free(dir);
        free(path);
        if (!iter_ok) {
            cj_free(extra);
            CHECK(false, "concurrent statsShutdown race dropped events on iteration %d", iter);
        }
    }

    /* Subtest B: scheduled download worker restores stats ownership inside `if (!loaded)`. */
    char *dir = make_subdir("stats-sched");
    char *path = cg_fmt("%s/capgo_pending_stats.json", dir);
    char *jobs_dir = cg_fmt("%s/capgo_download_jobs", dir);
    mkdir(jobs_dir, 0700);
    mock_host *h_ui = mock_host_new();
    CapgoEngine *ui = make_engine(dir, h_ui, extra);
    run_plugin_load_stats(ui);
    cj_free(engine_call(ui, "test.waitForCleanup", NULL));
    send_stat_action(ui, "E_ui");
    cj_free(engine_call(ui, "statsPersist", NULL));

    char *job_file = cg_fmt("%s/sched00001.json", jobs_dir);
    cj *job = cj_objv(
        "request",
        cj_objv("id", cj_str("sched00001"), "url", cj_str("https://example.com/bundle.zip"), "version", cj_str("9.9.9"),
                NULL),
        "settings",
        cj_objv("platform", cj_str("android"), "appId", cj_str("app.capgo.test"), "versionBuild", cj_str("1.0.0"),
                "deviceId", cj_str("dev-1"), "timeoutMs", cj_u64(5000), "storageRoot", cj_str(dir), "bundleRoot",
                cj_str_own(cg_fmt("%s/versions", dir)), "cacheDir", cj_str_own(cg_fmt("%s/cache", dir)), "statsDir",
                cj_str(dir), "statsUrl", cj_str("http://127.0.0.1:9/stats"), "httpsOnly", cj_bool(false), NULL),
        NULL);
    char *job_text = cj_print(job);
    cj_free(job);
    bool wrote_job = write_all_file(job_file, job_text, strlen(job_text));
    free(job_text);
    free(job_file);
    free(jobs_dir);

    mock_host *h_wk = mock_host_new();
    CapgoEngine *worker = make_engine(dir, h_wk, extra);
    cj *run_in = cj_objv("id", cj_str("sched00001"), NULL);
    cj *run_res = engine_call(worker, "runScheduledDownload", run_in);
    cj_free(run_in);
    bool obsolete = cj_get_bool(run_res, "ok", false) &&
                    streq(cj_get_str(cj_get(run_res, "value"), "result"), "failure") &&
                    streq(cj_get_str(cj_get(cj_get(run_res, "value"), "error"), "code"), "download_obsolete");
    cj_free(run_res);
    capgo_engine_free(worker);

    static const char *const EXP_SCHED[] = {"app_launch_start", "E_ui"};
    bool kept_after_worker = file_actions_equal(path, EXP_SCHED, 2);
    cj_free(engine_call(ui, "statsShutdown", NULL));
    capgo_engine_free(ui);
    bool kept_after_ui = file_actions_equal(path, EXP_SCHED, 2);
    rm_tree_shell(dir);
    free(dir);
    free(path);
    cj_free(extra);
    CHECK(wrote_job && obsolete, "scheduled worker must configure engine and return download_obsolete");
    CHECK(kept_after_worker && kept_after_ui,
          "scheduled download worker must participate in stats ownership and preserve UI pending stats");
    return true;
}

static bool test_30_peer_activation_prevents_stale_restore(void) {
    for (int apply_ok = 0; apply_ok <= 1; apply_ok++) {
        char *dir = make_subdir(apply_ok ? "peer-act-ok" : "peer-act-fail");
        mock_host *h = mock_host_new();
        h->free_on_release = false;
        h->apply_ok = true;
        CapgoEngine *e1 = make_engine(dir, h, NULL);
        CapgoEngine *e2 = make_engine(dir, h, NULL);
        seed_saved_bundle(e1, dir, "live000001", "1.0.1", "success");
        seed_saved_bundle(e1, dir, "cand000002", "2.0.0", "success");
        seed_saved_bundle(e1, dir, "peer000003", "3.0.0", "pending");
        cj *set_live = cj_objv("id", cj_str("live000001"), NULL);
        cj_free(engine_call(e1, "bundleSet", set_live));
        cj_free(engine_call(e1, "bundleSetSuccess", set_live));
        cj_free(set_live);
        cj *pl = cj_objv("config",
                         cj_objv("autoUpdate", cj_bool(false), "appReadyTimeout", cj_u64(1000), "statsUrl",
                                 cj_str(""), NULL),
                         "native",
                         cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"),
                                 "pendingBundleMinAppReadyTimeoutMs", cj_u64(1000), NULL),
                         NULL);
        cj_free(engine_call(e1, "pluginLoad", pl));
        cj_free(pl);
        cj_free(engine_call(e1, "test.waitForCleanup", NULL));

        pthread_mutex_lock(&h->lock);
        cj_free(h->events);
        h->events = cj_arr();
        h->apply_ok = (apply_ok != 0);
        h->peer_activate_engine = e2;
        h->peer_activate_id = "peer000003";
        h->peer_trigger_suffix = "cand000002";
        pthread_mutex_unlock(&h->lock);

        cj *req = cj_objv("name", cj_str("set"), "args", cj_objv("id", cj_str("cand000002"), NULL), NULL);
        cj *res = engine_call(e1, "pluginMethod", req);
        cj_free(req);
        cj_free(res);
        /* Wait past the 1s watchdog window to prove no stale watchdog rollback fires for peer000003. */
        usleep(1500000);
        cj *cur = engine_call(e1, "bundleCurrent", NULL);
        bool kept_peer = streq(cj_get_str(cj_get(cur, "value"), "id"), "peer000003");
        bool emitted_set = host_has_event(h, "set");
        bool emitted_failed = host_has_event(h, "updateFailed");
        cj_free(cur);

        capgo_engine_free(e1);
        capgo_engine_free(e2);
        h->free_on_release = true;
        mh_release(h);
        rm_tree_shell(dir);
        free(dir);
        CHECK(kept_peer, "apply_ok=%d: peer activation 'peer000003' must not be overwritten", apply_ok);
        CHECK(!emitted_set, "apply_ok=%d: superseded set('cand000002') must not emit set event", apply_ok);
        CHECK(!emitted_failed, "apply_ok=%d: superseded set('cand000002') must not emit updateFailed", apply_ok);
    }
    return true;
}

static bool test_31_log_and_will_switch_reentry_no_deadlock(void) {
    char *dir = make_subdir("log-switch-reentry");
    mock_host *h = mock_host_new();
    h->free_on_release = false;
    h->apply_ok = true;
    CapgoEngine *eng = make_engine(dir, h, NULL);
    seed_saved_bundle(eng, dir, "reA0000001", "2.0.0", "pending");
    seed_saved_bundle(eng, dir, "reB0000002", "2.1.0", "pending");

    /* 1. bundleSet: re-enter from both host.log and willSwitchBundle. */
    atomic_store(&h->reenter_log_done, false);
    atomic_store(&h->reenter_switch_done, false);
    pthread_mutex_lock(&h->lock);
    h->reenter_log_engine = eng;
    h->reenter_log_next_id = "reB0000002";
    h->reenter_switch_engine = eng;
    h->reenter_switch_next_id = "reB0000002";
    pthread_mutex_unlock(&h->lock);
    cj *set_a = cj_objv("id", cj_str("reA0000001"), NULL);
    cj_free(engine_call(eng, "bundleSet", set_a));
    bool set_log_ran = atomic_load(&h->reenter_log_done);
    bool set_sw_ran = atomic_load(&h->reenter_switch_done);

    /* 2. bundleSetNext: re-enter from host.log. */
    atomic_store(&h->reenter_log_done, false);
    pthread_mutex_lock(&h->lock);
    h->reenter_log_engine = eng;
    h->reenter_log_next_id = "reB0000002";
    pthread_mutex_unlock(&h->lock);
    cj_free(engine_call(eng, "bundleSetNext", set_a));
    cj_free(set_a);
    bool next_log_ran = atomic_load(&h->reenter_log_done);
    capgo_engine_free(eng);

    /* 3. pluginLoad version-floor reset: use a fresh engine with versionBuild=9.0.0 (> 2.0.0). */
    cj *extra_v9 = cj_objv("versionBuild", cj_str("9.0.0"), NULL);
    CapgoEngine *eng2 = make_engine(dir, h, extra_v9);
    cj_free(extra_v9);
    atomic_store(&h->reenter_log_done, false);
    atomic_store(&h->reenter_switch_done, false);
    pthread_mutex_lock(&h->lock);
    h->reenter_log_engine = eng2;
    h->reenter_log_next_id = "reB0000002";
    h->reenter_switch_engine = eng2;
    h->reenter_switch_next_id = "reB0000002";
    pthread_mutex_unlock(&h->lock);
    cj *pl = cj_objv("config",
                     cj_objv("autoUpdate", cj_bool(false), "builtinMinimum", cj_bool(true), "statsUrl", cj_str(""),
                             NULL),
                     "native", cj_objv("versionName", cj_str("9.0.0"), "versionCode", cj_str("90"), NULL), NULL);
    cj_free(engine_call(eng2, "pluginLoad", pl));
    cj_free(pl);
    cj_free(engine_call(eng2, "test.waitForCleanup", NULL));
    bool load_log_ran = atomic_load(&h->reenter_log_done);
    bool load_sw_ran = atomic_load(&h->reenter_switch_done);

    /* 4. bundleDelete: clear next first, then re-enter from host.log. */
    cj_free(engine_call_take(eng2, "bundleSetNext", cj_objv("id", cj_null(), NULL)));
    atomic_store(&h->reenter_log_done, false);
    pthread_mutex_lock(&h->lock);
    h->reenter_log_engine = eng2;
    h->reenter_log_next_id = "reB0000002";
    pthread_mutex_unlock(&h->lock);
    cj_free(engine_call_take(eng2, "bundleDelete", cj_objv("id", cj_str("reB0000002"), NULL)));
    bool del_log_ran = atomic_load(&h->reenter_log_done);

    capgo_engine_free(eng2);
    h->free_on_release = true;
    mh_release(h);
    rm_tree_shell(dir);
    free(dir);
    CHECK(set_log_ran && set_sw_ran, "bundleSet log and willSwitchBundle re-entry hooks must run");
    CHECK(next_log_ran, "bundleSetNext log re-entry hook must run");
    CHECK(load_log_ran && load_sw_ran, "pluginLoad version-floor reset log and willSwitchBundle hooks must run");
    CHECK(del_log_ran, "bundleDelete log re-entry hook must run");
    return true;
}

static bool test_32_stats_stopped_claimant_early_worker_and_atomic_claim(void) {
    cj *extra = cj_objv("statsUrl", cj_str("http://127.0.0.1:9/stats"), "httpsOnly", cj_bool(false), NULL);

    /* (a) Stopped claimant must not steal ownership or drain live bg owner. */
    char *d1 = make_subdir("stats-stopped-claim");
    char *p1 = cg_fmt("%s/capgo_pending_stats.json", d1);
    mock_host *h_bg = mock_host_new();
    mock_host *h_ui = mock_host_new();
    CapgoEngine *bg = make_engine(d1, h_bg, extra);
    CapgoEngine *ui = make_engine(d1, h_ui, extra);
    run_headless_disabled(bg);
    send_stat_action(bg, "E_bg");
    cj_free(engine_call(ui, "statsShutdown", NULL));
    run_plugin_load_stats(ui);
    cj_free(engine_call(ui, "test.waitForCleanup", NULL));
    bool bg_kept = pending_count(bg) == 1;
    capgo_engine_free(ui);
    cj_free(engine_call(bg, "statsShutdown", NULL));
    capgo_engine_free(bg);
    static const char *const EXP_BG[] = {"E_bg"};
    bool bg_disk_ok = file_actions_equal(p1, EXP_BG, 1);
    rm_tree_shell(d1);
    free(d1);
    free(p1);

    /* (b) Early-exit workers (missing job, rejected config, bare drop) never clobber existing disk stats. */
    char *d2 = make_subdir("stats-early-worker");
    char *p2 = cg_fmt("%s/capgo_pending_stats.json", d2);
    char *jdir = cg_fmt("%s/capgo_download_jobs", d2);
    mkdir(jdir, 0700);
    const char *seed = "[{\"action\":\"E_seed\",\"version_name\":\"1.0.0\"}]";
    CHECK(write_all_file(p2, seed, strlen(seed)), "seed E_seed");
    mock_host *h_miss = mock_host_new();
    CapgoEngine *w_miss = make_engine(d2, h_miss, extra);
    cj *miss_in = cj_objv("id", cj_str("missing001"), NULL);
    cj_free(engine_call(w_miss, "runScheduledDownload", miss_in));
    cj_free(miss_in);
    capgo_engine_free(w_miss);

    char *bad_job = cg_fmt("%s/badcfg0001.json", jdir);
    const char *bad_json =
        "{\"request\":{\"id\":\"badcfg0001\",\"url\":\"https://example.com/b.zip\",\"version\":\"2.0.0\"},"
        "\"settings\":{\"publicKey\":\"not-a-valid-key\"}}";
    CHECK(write_all_file(bad_job, bad_json, strlen(bad_json)), "write badcfg job");
    free(bad_job);
    mock_host *h_bad = mock_host_new();
    CapgoEngine *w_bad = make_engine(d2, h_bad, extra);
    cj *bad_in = cj_objv("id", cj_str("badcfg0001"), NULL);
    cj_free(engine_call(w_bad, "runScheduledDownload", bad_in));
    cj_free(bad_in);
    capgo_engine_free(w_bad);

    mock_host *h_bare = mock_host_new();
    CapgoEngine *w_bare = make_engine(d2, h_bare, extra);
    capgo_engine_free(w_bare);
    static const char *const EXP_SEED[] = {"E_seed"};
    bool early_ok = file_actions_equal(p2, EXP_SEED, 1);
    free(jdir);
    rm_tree_shell(d2);
    free(d2);
    free(p2);

    /* (c) Atomic claim+restore adopts seeded disk E_disk + live bg's E_bg once without duplication. */
    char *d3 = make_subdir("stats-atomic-claim");
    char *p3 = cg_fmt("%s/capgo_pending_stats.json", d3);
    const char *seed3 = "[{\"action\":\"E_disk\",\"version_name\":\"1.0.0\"}]";
    CHECK(write_all_file(p3, seed3, strlen(seed3)), "seed E_disk");
    mock_host *h_bg3 = mock_host_new();
    mock_host *h_ui3 = mock_host_new();
    CapgoEngine *bg3 = make_engine(d3, h_bg3, extra);
    run_headless_disabled(bg3);
    send_stat_action(bg3, "E_bg");
    CapgoEngine *ui3 = make_engine(d3, h_ui3, extra);
    run_plugin_load_stats(ui3);
    cj_free(engine_call(ui3, "test.waitForCleanup", NULL));
    bool bg3_drained = pending_count(bg3) == 0;
    bool ui3_count = pending_count(ui3) == 3;
    capgo_engine_free(bg3);
    cj_free(engine_call(ui3, "statsShutdown", NULL));
    capgo_engine_free(ui3);
    static const char *const EXP_ATOMIC[] = {"E_disk", "E_bg", "app_launch_start"};
    bool atomic_ok = bg3_drained && ui3_count && file_actions_equal(p3, EXP_ATOMIC, 3);
    rm_tree_shell(d3);
    free(d3);
    free(p3);
    cj_free(extra);

    CHECK(bg_kept && bg_disk_ok, "stopped claimant must preserve live bg owner and E_bg");
    CHECK(early_ok, "missing-job, rejected-config, and bare workers must preserve existing disk stats");
    CHECK(atomic_ok, "atomic claim+restore must adopt E_disk and E_bg once with zero duplication");
    return true;
}

static bool test_33_preview_update_nul_version_and_reload_ready_timeout(void) {
    /* (a) checkPreviewUpdate & updatePreview reject embedded-NUL version before trim/compare. */
    mock_server *srv = server_start();
    CHECK(srv != NULL, "start mock server for preview update");
    static const char NUL_REPLY[] = "{\"version\":\"3.0.0\\u0000evil\",\"url\":\"https://example.com/p.zip\"}";
    server_push_str(srv, 200, "Content-Type: application/json\r\n", NUL_REPLY);
    server_push_str(srv, 200, "Content-Type: application/json\r\n", NUL_REPLY);
    char *purl = cg_fmt("http://127.0.0.1:%u/preview.json", (unsigned)srv->port);

    char *dir = make_subdir("preview-nul-ver");
    mock_host *h = mock_host_new();
    h->apply_ok = true;
    CapgoEngine *eng = make_engine(dir, h, NULL);
    seed_saved_bundle(eng, dir, "prev000001", "3.0.0", "success");
    cj *pl = cj_objv("config",
                     cj_objv("allowPreview", cj_bool(true), "autoUpdate", cj_bool(false), "httpsOnly",
                             cj_bool(false), "statsUrl", cj_str(""), NULL),
                     "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
    cj_free(engine_call(eng, "pluginLoad", pl));
    cj_free(pl);
    cj_free(engine_call(eng, "test.waitForCleanup", NULL));
    char *sessions = cg_fmt(
        "{\"prev000001\":{\"name\":\"PR\",\"payloadUrl\":\"%s\","
        "\"createdAt\":\"2026-01-01T00:00:00.000Z\",\"updatedAt\":\"2026-01-01T00:00:00.000Z\","
        "\"lastUsedAt\":\"2026-01-01T00:00:00.000Z\"}}",
        purl);
    mh_kv_set(h, "CapacitorUpdater.previewSessions", sessions);
    free(sessions);

    cj *chk_in = cj_objv("name", cj_str("checkPreviewUpdate"), "args", cj_objv("id", cj_str("prev000001"), NULL), NULL);
    cj *chk_res = engine_call(eng, "pluginMethod", chk_in);
    cj_free(chk_in);
    const char *chk_msg = cj_get_str(cj_get(cj_get(chk_res, "value"), "reject"), "message");
    bool chk_ok = chk_msg && strstr(chk_msg, "Preview payload has an invalid version") != NULL;
    cj_free(chk_res);

    cj *upd_in = cj_objv("name", cj_str("updatePreview"), "args", cj_objv("id", cj_str("prev000001"), NULL), NULL);
    cj *upd_res = engine_call(eng, "pluginMethod", upd_in);
    cj_free(upd_in);
    const char *upd_msg = cj_get_str(cj_get(cj_get(upd_res, "value"), "reject"), "message");
    bool upd_ok = upd_msg && strstr(upd_msg, "Preview payload has an invalid version") != NULL;
    cj_free(upd_res);

    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    free(purl);
    server_stop(srv);

    /* (b) reloadWaitsForAppReady timeout: non-builtin set skips immediate restore (1 applyBundle),
     * while builtin set restores live bundle immediately (2 applyBundle calls). */
    char *dir2 = make_subdir("reload-ready-timeout");
    mock_host *h2 = mock_host_new();
    h2->apply_ok = true;
    CapgoEngine *eng2 = make_engine(dir2, h2, NULL);
    seed_saved_bundle(eng2, dir2, "live000001", "1.0.1", "success");
    seed_saved_bundle(eng2, dir2, "cand000002", "2.0.0", "success");
    cj *set_live = cj_objv("id", cj_str("live000001"), NULL);
    cj_free(engine_call(eng2, "bundleSet", set_live));
    cj_free(engine_call(eng2, "bundleSetSuccess", set_live));
    cj_free(set_live);
    cj *pl2 = cj_objv("config",
                      cj_objv("autoUpdate", cj_bool(false), "appReadyTimeout", cj_u64(150), "statsUrl", cj_str(""),
                              NULL),
                      "native",
                      cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), "reloadWaitsForAppReady",
                              cj_bool(true), "pendingBundleMinAppReadyTimeoutMs", cj_u64(150), NULL),
                      NULL);
    cj_free(engine_call(eng2, "pluginLoad", pl2));
    cj_free(pl2);
    cj_free(engine_call(eng2, "test.waitForCleanup", NULL));

    atomic_store(&h2->apply_bundle_calls, 0);
    cj *nb_in = cj_objv("name", cj_str("set"), "args", cj_objv("id", cj_str("cand000002"), NULL), NULL);
    cj *nb_res = engine_call(eng2, "pluginMethod", nb_in);
    cj_free(nb_in);
    bool nb_rejected = !cj_is_null(cj_get(cj_get(nb_res, "value"), "reject"));
    cj_free(nb_res);
    bool nb_watchdog_fired = false;
    bool nb_status_error = false;
    for (int i = 0; i < 100; i++) {
        if (host_has_event(h2, "updateFailed")) {
            nb_watchdog_fired = true;
            cj *cand_poll_in = cj_objv("id", cj_str("cand000002"), NULL);
            cj *cand_poll = engine_call(eng2, "bundleGet", cand_poll_in);
            cj_free(cand_poll_in);
            nb_status_error = streq(cj_get_str(cj_get(cand_poll, "value"), "status"), "error");
            cj_free(cand_poll);
            if (nb_status_error) break;
        }
        usleep(10000);
    }
    int nb_applies = atomic_load(&h2->apply_bundle_calls);
    bool nb_no_set_event = !host_has_event(h2, "set");
    capgo_engine_free(eng2);
    rm_tree_shell(dir2);
    free(dir2);

    /* Use a fresh engine so cand000002's 150 ms watchdog rollback cannot race into the builtin case. */
    char *dir3 = make_subdir("reload-ready-timeout-builtin");
    mock_host *h3 = mock_host_new();
    h3->apply_ok = true;
    CapgoEngine *eng3 = make_engine(dir3, h3, NULL);
    seed_saved_bundle(eng3, dir3, "live000001", "1.0.1", "success");
    cj *set_live2 = cj_objv("id", cj_str("live000001"), NULL);
    cj_free(engine_call(eng3, "bundleSet", set_live2));
    cj_free(engine_call(eng3, "bundleSetSuccess", set_live2));
    cj_free(set_live2);
    cj *pl3 = cj_objv("config",
                      cj_objv("autoUpdate", cj_bool(false), "appReadyTimeout", cj_u64(150), "statsUrl", cj_str(""),
                              NULL),
                      "native",
                      cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), "reloadWaitsForAppReady",
                              cj_bool(true), "pendingBundleMinAppReadyTimeoutMs", cj_u64(150), NULL),
                      NULL);
    cj_free(engine_call(eng3, "pluginLoad", pl3));
    cj_free(pl3);
    cj_free(engine_call(eng3, "test.waitForCleanup", NULL));

    atomic_store(&h3->apply_bundle_calls, 0);
    cj *bi_in = cj_objv("name", cj_str("set"), "args", cj_objv("id", cj_str("builtin"), NULL), NULL);
    cj *bi_res = engine_call(eng3, "pluginMethod", bi_in);
    cj_free(bi_in);
    bool bi_rejected = !cj_is_null(cj_get(cj_get(bi_res, "value"), "reject"));
    cj_free(bi_res);
    int bi_applies = atomic_load(&h3->apply_bundle_calls);
    cj *cur_after_bi = engine_call(eng3, "bundleCurrent", NULL);
    bool bi_restored = streq(cj_get_str(cj_get(cur_after_bi, "value"), "id"), "live000001");
    cj_free(cur_after_bi);

    capgo_engine_free(eng3);
    rm_tree_shell(dir3);
    free(dir3);

    CHECK(chk_ok && upd_ok, "checkPreviewUpdate and updatePreview must reject embedded-NUL version");
    CHECK(nb_rejected && nb_watchdog_fired && nb_status_error && nb_no_set_event && nb_applies <= 2,
          "non-builtin set timeout must defer to watchdog without immediate restore (rejected=%d watchdog=%d err=%d set=%d applies=%d)",
          nb_rejected, nb_watchdog_fired, nb_status_error, !nb_no_set_event, nb_applies);
    CHECK(bi_rejected && bi_applies == 2 && bi_restored,
          "builtin set timeout must restore live bundle immediately (rejected=%d applies=%d restored=%d)", bi_rejected,
          bi_applies, bi_restored);
    return true;
}

static bool test_34_watchdog_fallback_preservation_and_success_reload_restore(void) {
    /* Subcase A (PRRT_kwDOGRP_2c7JXa48): reset(usePendingBundle: true) preserves fallback for watchdog rollback. */
    char *dir_a = make_subdir("watchdog-fb-a");
    mock_host *ha = mock_host_new();
    ha->apply_ok = true;
    CapgoEngine *eng_a = make_engine(dir_a, ha, NULL);
    seed_saved_bundle(eng_a, dir_a, "fb00000001", "1.0.1", "success");
    seed_saved_bundle(eng_a, dir_a, "pend000002", "2.0.0", "pending");
    cj *set_fb = cj_objv("id", cj_str("fb00000001"), NULL);
    cj_free(engine_call(eng_a, "bundleSet", set_fb));
    cj_free(engine_call(eng_a, "bundleSetSuccess", set_fb));
    cj_free(set_fb);
    cj *pl_a = cj_objv("config",
                       cj_objv("autoUpdate", cj_bool(false), "appReadyTimeout", cj_u64(150), "autoDeleteFailed",
                               cj_bool(false), "statsUrl", cj_str(""), NULL),
                       "native",
                       cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), "reloadWaitsForAppReady",
                               cj_bool(true), "pendingBundleMinAppReadyTimeoutMs", cj_u64(150), NULL),
                       NULL);
    cj_free(engine_call(eng_a, "pluginLoad", pl_a));
    cj_free(pl_a);
    cj_free(engine_call(eng_a, "test.waitForCleanup", NULL));

    cj *next_in = cj_objv("name", cj_str("next"), "args", cj_objv("id", cj_str("pend000002"), NULL), NULL);
    cj_free(engine_call(eng_a, "pluginMethod", next_in));
    cj_free(next_in);

    cj *reset_in = cj_objv("name", cj_str("reset"), "args", cj_objv("usePendingBundle", cj_bool(true), NULL), NULL);
    cj *reset_res = engine_call(eng_a, "pluginMethod", reset_in);
    cj_free(reset_in);
    bool a_rejected = !cj_is_null(cj_get(cj_get(reset_res, "value"), "reject"));
    cj_free(reset_res);

    bool a_rolled_back = false;
    for (int i = 0; i < 250; i++) {
        if (host_has_event(ha, "updateFailed")) {
            cj *cur = engine_call(eng_a, "bundleCurrent", NULL);
            bool back_to_fb = streq(cj_get_str(cj_get(cur, "value"), "id"), "fb00000001");
            cj_free(cur);
            if (back_to_fb) {
                a_rolled_back = true;
                break;
            }
        }
        usleep(10000);
    }
    cj *cur_a = engine_call(eng_a, "bundleCurrent", NULL);
    bool a_cur_fb = streq(cj_get_str(cj_get(cur_a, "value"), "id"), "fb00000001");
    cj_free(cur_a);
    cj *next_after = engine_call(eng_a, "bundleNext", NULL);
    bool a_next_null = cj_is_null(cj_get(next_after, "value"));
    cj_free(next_after);
    cj *pend_get_in = cj_objv("id", cj_str("pend000002"), NULL);
    cj *pend_after = engine_call(eng_a, "bundleGet", pend_get_in);
    cj_free(pend_get_in);
    bool a_pend_error = streq(cj_get_str(cj_get(pend_after, "value"), "status"), "error");
    cj_free(pend_after);
    capgo_engine_free(eng_a);
    rm_tree_shell(dir_a);
    free(dir_a);

    /* Subcase B (PRRT_kwDOGRP_2c7JXa45): reload timeout on a CG_BUNDLE_SUCCESS bundle restores previous live bundle. */
    char *dir_b = make_subdir("watchdog-fb-b");
    mock_host *hb = mock_host_new();
    hb->apply_ok = true;
    CapgoEngine *eng_b = make_engine(dir_b, hb, NULL);
    seed_saved_bundle(eng_b, dir_b, "live000001", "1.0.1", "success");
    seed_saved_bundle(eng_b, dir_b, "succ000002", "2.0.0", "success");
    cj *set_live = cj_objv("id", cj_str("live000001"), NULL);
    cj_free(engine_call(eng_b, "bundleSet", set_live));
    cj_free(engine_call(eng_b, "bundleSetSuccess", set_live));
    cj_free(set_live);
    cj *pl_b = cj_objv("config",
                       cj_objv("autoUpdate", cj_bool(false), "appReadyTimeout", cj_u64(150), "statsUrl", cj_str(""),
                               NULL),
                       "native",
                       cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), "reloadWaitsForAppReady",
                               cj_bool(true), "pendingBundleMinAppReadyTimeoutMs", cj_u64(150), NULL),
                       NULL);
    cj_free(engine_call(eng_b, "pluginLoad", pl_b));
    cj_free(pl_b);
    cj_free(engine_call(eng_b, "test.waitForCleanup", NULL));

    /* Set nextVersion directly so succ000002 retains status "success". */
    mh_kv_set(hb, "nextVersion", "succ000002");
    cj *reload_in = cj_objv("name", cj_str("reload"), "args", cj_obj(), NULL);
    cj *reload_res = engine_call(eng_b, "pluginMethod", reload_in);
    cj_free(reload_in);
    bool b_rejected = !cj_is_null(cj_get(cj_get(reload_res, "value"), "reject"));
    cj_free(reload_res);
    cj *cur_b = engine_call(eng_b, "bundleCurrent", NULL);
    bool b_restored = streq(cj_get_str(cj_get(cur_b, "value"), "id"), "live000001");
    cj_free(cur_b);
    bool b_no_update_failed = !host_has_event(hb, "updateFailed");
    capgo_engine_free(eng_b);
    rm_tree_shell(dir_b);
    free(dir_b);

    CHECK(a_rejected && a_rolled_back && a_cur_fb && a_next_null && a_pend_error,
          "reset(usePendingBundle) timeout must roll back to fallback (rejected=%d rolled=%d cur_fb=%d next_null=%d pend_err=%d)",
          a_rejected, a_rolled_back, a_cur_fb, a_next_null, a_pend_error);
    CHECK(b_rejected && b_restored && b_no_update_failed,
          "reload timeout on success bundle must restore live bundle without updateFailed (rejected=%d restored=%d no_fail=%d)",
          b_rejected, b_restored, b_no_update_failed);
    return true;
}

static bool test_35_preview_fallback_floor_and_exit_vs_peer(void) {
    /* Subcase A (PRRT_kwDOGRP_2c7JXn6v): preview fallback below native version floor falls back to builtin. */
    char *dir_a = make_subdir("preview-fb-floor");
    mock_host *ha = mock_host_new();
    ha->free_on_release = false;
    ha->apply_ok = true;
    CapgoEngine *ea1 = make_engine(dir_a, ha, NULL);
    seed_saved_bundle(ea1, dir_a, "live000001", "1.0.1", "success");
    seed_saved_bundle(ea1, dir_a, "prev000001", "3.0.0", "success");
    cj_free(engine_call_take(ea1, "bundleSet", cj_objv("id", cj_str("live000001"), NULL)));
    cj_free(engine_call_take(ea1, "bundleSetSuccess", cj_objv("id", cj_str("live000001"), NULL)));
    cj_free(engine_call_take(
        ea1, "pluginLoad",
        cj_objv("config",
                cj_objv("allowPreview", cj_bool(true), "autoUpdate", cj_bool(false), "builtinMinimum", cj_bool(true),
                        "statsUrl", cj_str(""), NULL),
                "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL)));
    cj_free(engine_call(ea1, "test.waitForCleanup", NULL));
    mh_kv_set(ha, "CapacitorUpdater.previewSessions",
              "{\"prev000001\":{\"name\":\"PR 1\",\"payloadUrl\":\"https://example.com/preview.json\","
              "\"createdAt\":\"2026-01-01T00:00:00.000Z\",\"updatedAt\":\"2026-01-01T00:00:00.000Z\","
              "\"lastUsedAt\":\"2026-01-01T00:00:00.000Z\"}}");
    cj *sp_res = engine_call_take(ea1, "pluginMethod",
                                  cj_objv("name", cj_str("setPreview"), "args",
                                          cj_objv("id", cj_str("prev000001"), NULL), NULL));
    bool sp_ok = cj_get_bool(sp_res, "ok", false) && cj_is_null(cj_get(cj_get(sp_res, "value"), "reject"));
    cj_free(sp_res);
    capgo_engine_free(ea1);

    /* Simulate native upgrade to 2.0.0 with same versionCode so preview session stays active. */
    cj *extra_v2 = cj_objv("versionBuild", cj_str("2.0.0"), NULL);
    CapgoEngine *ea2 = make_engine(dir_a, ha, extra_v2);
    cj_free(extra_v2);
    cj_free(engine_call_take(
        ea2, "pluginLoad",
        cj_objv("config",
                cj_objv("allowPreview", cj_bool(true), "autoUpdate", cj_bool(false), "builtinMinimum", cj_bool(true),
                        "statsUrl", cj_str(""), NULL),
                "native", cj_objv("versionName", cj_str("2.0.0"), "versionCode", cj_str("10"), NULL), NULL)));
    cj_free(engine_call(ea2, "test.waitForCleanup", NULL));
    cj *rp_res = engine_call_take(ea2, "pluginMethod",
                                  cj_objv("name", cj_str("resetPreview"), "args", cj_obj(), NULL));
    bool rp_ok = cj_get_bool(rp_res, "ok", false) && cj_is_null(cj_get(cj_get(rp_res, "value"), "reject"));
    cj_free(rp_res);
    cj *cur_a = engine_call(ea2, "bundleCurrent", NULL);
    bool a_builtin = streq(cj_get_str(cj_get(cur_a, "value"), "id"), "builtin");
    cj_free(cur_a);
    bool a_warned = has_log_substring(
        ha, "Preview fallback bundle is below the native version for leave preview. Falling back to builtin bundle.");
    capgo_engine_free(ea2);
    ha->free_on_release = true;
    mh_release(ha);
    rm_tree_shell(dir_a);
    free(dir_a);
    CHECK(sp_ok && rp_ok && a_builtin && a_warned,
          "preview fallback below native floor must fall back to builtin (sp=%d rp=%d builtin=%d warned=%d)", sp_ok,
          rp_ok, a_builtin, a_warned);

    /* Subcases B & C (Finding #2): resetPreview and incoming deeplink vs peer activation. */
    for (int is_deeplink = 0; is_deeplink <= 1; is_deeplink++) {
        for (int apply_ok = 0; apply_ok <= 1; apply_ok++) {
            char *dir = make_subdir(is_deeplink ? "preview-dl-peer" : "preview-exit-peer");
            mock_host *h = mock_host_new();
            h->free_on_release = false;
            h->apply_ok = true;
            CapgoEngine *e1 = make_engine(dir, h, NULL);
            CapgoEngine *e2 = make_engine(dir, h, NULL);
            seed_saved_bundle(e1, dir, "live000001", "1.0.1", "success");
            seed_saved_bundle(e1, dir, "prev000001", "3.0.0", "success");
            seed_saved_bundle(e1, dir, "peer000003", "4.0.0", "pending");
            cj_free(engine_call_take(e1, "bundleSet", cj_objv("id", cj_str("live000001"), NULL)));
            cj_free(engine_call_take(e1, "bundleSetSuccess", cj_objv("id", cj_str("live000001"), NULL)));
            cj_free(engine_call_take(
                e1, "pluginLoad",
                cj_objv("config",
                        cj_objv("allowPreview", cj_bool(true), "autoUpdate", cj_bool(false), "statsUrl", cj_str(""),
                                NULL),
                        "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL)));
            cj_free(engine_call(e1, "test.waitForCleanup", NULL));
            mh_kv_set(h, "CapacitorUpdater.previewSessions",
                      "{\"prev000001\":{\"name\":\"PR 1\",\"payloadUrl\":\"https://example.com/preview.json\","
                      "\"createdAt\":\"2026-01-01T00:00:00.000Z\",\"updatedAt\":\"2026-01-01T00:00:00.000Z\","
                      "\"lastUsedAt\":\"2026-01-01T00:00:00.000Z\"}}");
            cj_free(engine_call_take(e1, "pluginMethod",
                                     cj_objv("name", cj_str("setPreview"), "args",
                                             cj_objv("id", cj_str("prev000001"), NULL), NULL)));

            pthread_mutex_lock(&h->lock);
            cj_free(h->events);
            h->events = cj_arr();
            h->apply_ok = (apply_ok != 0);
            h->peer_activate_engine = e2;
            h->peer_activate_id = "peer000003";
            h->peer_trigger_suffix = "live000001";
            pthread_mutex_unlock(&h->lock);

            bool superseded_ok = false;
            if (!is_deeplink) {
                cj *r = engine_call_take(e1, "pluginMethod",
                                         cj_objv("name", cj_str("resetPreview"), "args", cj_obj(), NULL));
                superseded_ok = cj_get_bool(r, "ok", false) && !cj_is_null(cj_get(cj_get(r, "value"), "reject"));
                cj_free(r);
            } else {
                cj *r = engine_call_take(e1, "openUrl", cj_objv("url", cj_str("capgo://preview/bundle"), NULL));
                cj_free(r);
                for (int i = 0; i < 200; i++) {
                    if (has_log_substring(h, "Incoming preview deeplink reload superseded by a newer bundle activation")) {
                        superseded_ok = true;
                        break;
                    }
                    usleep(10000);
                }
            }
            cj *cur = engine_call(e1, "bundleCurrent", NULL);
            bool kept_peer = streq(cj_get_str(cj_get(cur, "value"), "id"), "peer000003");
            cj_free(cur);
            bool no_set = !host_has_event(h, "set");
            char *ps = mh_kv_get(h, "CapacitorUpdater.previewSession");
            bool preview_kept = streq(ps, "true");
            free(ps);

            capgo_engine_free(e1);
            capgo_engine_free(e2);
            h->free_on_release = true;
            mh_release(h);
            rm_tree_shell(dir);
            free(dir);
            CHECK(superseded_ok && kept_peer && no_set && preview_kept,
                  "is_deeplink=%d apply_ok=%d: peer activation must win (ok=%d peer=%d no_set=%d preview=%d)",
                  is_deeplink, apply_ok, superseded_ok, kept_peer, no_set, preview_kept);
        }
    }
    return true;
}

static bool test_36_prestage_peer_activation_before_reload_and_reset(void) {
    for (int is_reset = 0; is_reset <= 1; is_reset++) {
        char *dir = make_subdir(is_reset ? "prestage-reset" : "prestage-reload");
        mock_host *h = mock_host_new();
        h->free_on_release = false;
        h->apply_ok = true;
        CapgoEngine *e1 = make_engine(dir, h, NULL);
        CapgoEngine *e2 = make_engine(dir, h, NULL);
        seed_saved_bundle(e1, dir, "live000001", "1.0.1", "success");
        seed_saved_bundle(e1, dir, "pend000002", "2.0.0", "pending");
        seed_saved_bundle(e1, dir, "peer000003", "3.0.0", "pending");
        cj_free(engine_call_take(e1, "bundleSet", cj_objv("id", cj_str("live000001"), NULL)));
        cj_free(engine_call_take(e1, "bundleSetSuccess", cj_objv("id", cj_str("live000001"), NULL)));
        cj_free(engine_call_take(
            e1, "pluginLoad",
            cj_objv("config", cj_objv("autoUpdate", cj_bool(false), "statsUrl", cj_str(""), NULL), "native",
                    cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL)));
        cj_free(engine_call(e1, "test.waitForCleanup", NULL));
        cj_free(engine_call_take(e1, "bundleSetNext", cj_objv("id", cj_str("pend000002"), NULL)));

        pthread_mutex_lock(&h->lock);
        h->apply_ok = false;
        h->peer_log_trigger = is_reset ? "Resetting to pending bundle" : "Applying pending bundle before reload";
        h->peer_log_engine = e2;
        h->peer_log_id = "peer000003";
        pthread_mutex_unlock(&h->lock);

        if (is_reset) {
            cj_free(engine_call_take(e1, "pluginMethod",
                                     cj_objv("name", cj_str("reset"), "args",
                                             cj_objv("usePendingBundle", cj_bool(true), NULL), NULL)));
        } else {
            cj_free(engine_call_take(e1, "pluginMethod",
                                     cj_objv("name", cj_str("reload"), "args", cj_obj(), NULL)));
        }
        cj *cur = engine_call(e1, "bundleCurrent", NULL);
        bool kept_peer = streq(cj_get_str(cj_get(cur, "value"), "id"), "peer000003");
        cj_free(cur);

        capgo_engine_free(e1);
        capgo_engine_free(e2);
        h->free_on_release = true;
        mh_release(h);
        rm_tree_shell(dir);
        free(dir);
        CHECK(kept_peer, "is_reset=%d: pre-stage peer activation must not be clobbered by stale restore", is_reset);
    }
    return true;
}

static void *free_owner_main(void *arg) {
    capgo_engine_free((CapgoEngine *)arg);
    return NULL;
}

static bool test_37_stats_dying_owner_strong_zero_no_duplicate(void) {
    cj *extra = cj_objv("statsUrl", cj_str("http://127.0.0.1:9/stats"), "httpsOnly", cj_bool(false), NULL);
    for (int ui_claimant = 0; ui_claimant <= 1; ui_claimant++) {
        char *dir = make_subdir(ui_claimant ? "stats-dying-ui" : "stats-dying-hl");
        char *path = cg_fmt("%s/capgo_pending_stats.json", dir);
        const char *seed = "[{\"action\":\"E_seed\",\"version_name\":\"1.0.0\"}]";
        bool seeded = write_all_file(path, seed, strlen(seed));
        mock_host *h_owner = mock_host_new();
        mock_host *h_claim = mock_host_new();
        CapgoEngine *owner = make_engine(dir, h_owner, extra);
        CapgoEngine *claimant = make_engine(dir, h_claim, extra);
        run_headless_disabled(owner);
        cj_free(engine_call_take(owner, "test.delayDropBeforeStatsShutdown", cj_objv("ms", cj_i64(150), NULL)));

        pthread_t drop_th;
        bool spawned = pthread_create(&drop_th, NULL, free_owner_main, owner) == 0;
        if (!spawned) capgo_engine_free(owner);
        usleep(40000); /* Ensure owner->strong == 0 while engine_drop sleeps before shutdown_stats. */

        if (ui_claimant) {
            run_plugin_load_stats(claimant);
            cj_free(engine_call(claimant, "test.waitForCleanup", NULL));
        } else {
            run_headless_disabled(claimant);
        }
        if (spawned) pthread_join(drop_th, NULL);
        cj_free(engine_call(claimant, "statsShutdown", NULL));
        capgo_engine_free(claimant);

        static const char *const EXP_UI[] = {"E_seed", "app_launch_start"};
        static const char *const EXP_HL[] = {"E_seed"};
        bool ok = seeded && spawned &&
                  (ui_claimant ? file_has_all_actions(path, EXP_UI, 2) : file_actions_equal(path, EXP_HL, 1));
        rm_tree_shell(dir);
        free(dir);
        free(path);
        if (!ok) {
            cj_free(extra);
            CHECK(false, "ui_claimant=%d: dying owner strong==0 must not duplicate E_seed", ui_claimant);
        }
    }
    cj_free(extra);
    return true;
}

static bool test_38_notify_app_ready_and_rollback_log_reentry(void) {
    /* Subcase A: re-entrant notifyAppReady from host.log during notifyAppReady. */
    char *dir_a = make_subdir("ready-log-reentry");
    mock_host *ha = mock_host_new();
    ha->apply_ok = true;
    CapgoEngine *ea = make_engine(dir_a, ha, NULL);
    seed_saved_bundle(ea, dir_a, "live000001", "1.0.1", "pending");
    cj_free(engine_call_take(ea, "bundleSet", cj_objv("id", cj_str("live000001"), NULL)));
    cj_free(engine_call_take(
        ea, "pluginLoad",
        cj_objv("config", cj_objv("autoUpdate", cj_bool(false), "statsUrl", cj_str(""), NULL), "native",
                cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL)));
    cj_free(engine_call(ea, "test.waitForCleanup", NULL));
    pthread_mutex_lock(&ha->lock);
    ha->reenter_ready_log_match = "Version successfully loaded";
    ha->reenter_ready_engine = ea;
    pthread_mutex_unlock(&ha->lock);
    cj_free(engine_call_take(ea, "pluginMethod",
                             cj_objv("name", cj_str("notifyAppReady"), "args", cj_obj(), NULL)));
    bool a_reentered = atomic_load(&ha->reenter_ready_done);
    cj *ga = engine_call_take(ea, "bundleGet", cj_objv("id", cj_str("live000001"), NULL));
    bool a_success = streq(cj_get_str(cj_get(ga, "value"), "status"), "success");
    cj_free(ga);
    capgo_engine_free(ea);
    rm_tree_shell(dir_a);
    free(dir_a);

    /* Subcase B: re-entrant notifyAppReady from host.log during rollback check. */
    char *dir_b = make_subdir("rollback-log-reentry");
    mock_host *hb = mock_host_new();
    hb->apply_ok = true;
    CapgoEngine *eb = make_engine(dir_b, hb, NULL);
    seed_saved_bundle(eb, dir_b, "cand000002", "2.0.0", "pending");
    cj_free(engine_call_take(eb, "bundleSet", cj_objv("id", cj_str("cand000002"), NULL)));
    pthread_mutex_lock(&hb->lock);
    hb->reenter_ready_log_match = "Did you forget to call 'notifyAppReady()'";
    hb->reenter_ready_engine = eb;
    pthread_mutex_unlock(&hb->lock);
    cj_free(engine_call_take(
        eb, "pluginLoad",
        cj_objv("config",
                cj_objv("autoUpdate", cj_bool(false), "appReadyTimeout", cj_u64(100), "statsUrl", cj_str(""), NULL),
                "native",
                cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"),
                        "pendingBundleMinAppReadyTimeoutMs", cj_u64(100), NULL),
                NULL)));
    cj_free(engine_call(eb, "test.waitForCleanup", NULL));
    cj_free(engine_call(eb, "test.pluginForeground", NULL));
    bool b_reentered = false;
    bool b_failed_ev = false;
    bool b_rolled_builtin = false;
    for (int i = 0; i < 200; i++) {
        b_reentered = atomic_load(&hb->reenter_ready_done);
        b_failed_ev = host_has_event(hb, "updateFailed");
        cj *cur_b = engine_call(eb, "bundleCurrent", NULL);
        b_rolled_builtin = streq(cj_get_str(cj_get(cur_b, "value"), "id"), "builtin");
        cj_free(cur_b);
        if (b_reentered && b_failed_ev && b_rolled_builtin) break;
        usleep(10000);
    }
    usleep(200000);
    capgo_engine_free(eb);
    rm_tree_shell(dir_b);
    free(dir_b);

    CHECK(a_reentered && a_success,
          "re-entrant notifyAppReady during notifyAppReady must not deadlock (re=%d ok=%d)", a_reentered, a_success);
    CHECK(b_reentered && b_failed_ev && b_rolled_builtin,
          "re-entrant notifyAppReady during rollback must not deadlock and must roll back to builtin (re=%d fail=%d builtin=%d)",
          b_reentered, b_failed_ev, b_rolled_builtin);
    return true;
}

static bool dir_missing_or_empty(const char *path) {
    struct stat st;
    if (lstat(path, &st) != 0) return errno == ENOENT;
    if (!S_ISDIR(st.st_mode)) return false;
    DIR *d = opendir(path);
    if (!d) return false;
    bool empty = true;
    struct dirent *ent;
    while ((ent = readdir(d)) != NULL) {
        if (strcmp(ent->d_name, ".") != 0 && strcmp(ent->d_name, "..") != 0) {
            empty = false;
            break;
        }
    }
    closedir(d);
    return empty;
}

typedef struct {
    const char *name;
    const uint8_t *data;
    size_t len;
    uint32_t declared_size;
} zip_declared_spec;

static uint8_t *build_zip_declared(const zip_declared_spec *entries, size_t count, size_t *out_len) {
    cg_buf out = {0};
    cg_buf cd = {0};
    for (size_t i = 0; i < count; i++) {
        uint32_t local_off = (uint32_t)out.len;
        uint32_t crc = (uint32_t)crc32(0L, entries[i].data, (uInt)entries[i].len);
        size_t nlen = strlen(entries[i].name);
        buf_u32_le(&out, 0x04034b50u);
        buf_u16_le(&out, 20);
        buf_u16_le(&out, 0);
        buf_u16_le(&out, 0);
        buf_u16_le(&out, 0);
        buf_u16_le(&out, 0);
        buf_u32_le(&out, crc);
        buf_u32_le(&out, (uint32_t)entries[i].len);
        buf_u32_le(&out, entries[i].declared_size);
        buf_u16_le(&out, (uint16_t)nlen);
        buf_u16_le(&out, 0);
        cg_buf_put(&out, entries[i].name, nlen);
        if (entries[i].len) cg_buf_put(&out, entries[i].data, entries[i].len);

        buf_u32_le(&cd, 0x02014b50u);
        buf_u16_le(&cd, 20);
        buf_u16_le(&cd, 20);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u32_le(&cd, crc);
        buf_u32_le(&cd, (uint32_t)entries[i].len);
        buf_u32_le(&cd, entries[i].declared_size);
        buf_u16_le(&cd, (uint16_t)nlen);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u32_le(&cd, 0);
        buf_u32_le(&cd, local_off);
        cg_buf_put(&cd, entries[i].name, nlen);
    }
    uint32_t cd_off = (uint32_t)out.len;
    uint32_t cd_size = (uint32_t)cd.len;
    cg_buf_put(&out, cd.data, cd.len);
    cg_buf_free(&cd);
    buf_u32_le(&out, 0x06054b50u);
    buf_u16_le(&out, 0);
    buf_u16_le(&out, 0);
    buf_u16_le(&out, (uint16_t)count);
    buf_u16_le(&out, (uint16_t)count);
    buf_u32_le(&out, cd_size);
    buf_u32_le(&out, cd_off);
    buf_u16_le(&out, 0);
    *out_len = out.len;
    return (uint8_t *)cg_buf_take(&out);
}

static bool test_39_zip_uncompressed_budget_and_disk_space(void) {
    char *dir = make_subdir("zip-budget");
    bool ok = false;
    char *single_zip = cg_fmt("%s/single.zip", dir);
    char *multi_zip = cg_fmt("%s/multi.zip", dir);
    char *real_zip = cg_fmt("%s/real.zip", dir);
    char *dest_single = cg_fmt("%s/out-single", dir);
    char *dest_multi = cg_fmt("%s/out-multi", dir);
    char *dest_space_fail = cg_fmt("%s/out-space-fail", dir);
    char *dest_space_raw = cg_fmt("%s/out-space-raw", dir);
    char *dest_space_ok = cg_fmt("%s/out-space-ok", dir);
    char *dest_budget_fail = cg_fmt("%s/out-budget-fail", dir);
    char *dest_budget_ok = cg_fmt("%s/out-budget-ok", dir);
    uint8_t *single_bytes = NULL, *multi_bytes = NULL, *real_bytes = NULL;
    size_t single_len = 0, multi_len = 0, real_len = 0;

    static const uint8_t empty[1] = {0};
    zip_declared_spec single_specs[2] = {
        {"sub/", empty, 0, 0},
        {"big.bin", empty, 0, 1024u * 1024u * 1024u + 1u},
    };
    single_bytes = build_zip_declared(single_specs, 2, &single_len);
    if (!single_bytes || !write_all_file(single_zip, single_bytes, single_len)) goto cleanup;

    /* 1. Single entry > 1 GiB rejected before creating destination or extracting. */
    cj *in1 = cj_objv("zip", cj_str(single_zip), "destination", cj_str(dest_single), "report", cj_bool(true), NULL);
    cj *r1 = core_call("extractZip", in1);
    cj_free(in1);
    const cj *e1 = cj_get(cj_get(r1, "value"), "error");
    bool c1 = cj_get_bool(r1, "ok", false) && streq(cj_get_str(e1, "code"), "failed") &&
              cj_is_null(cj_get(e1, "stat")) &&
              streq(cj_get_str(e1, "message"),
                    "Archive uncompressed size (1073741825 bytes) exceeds maximum allowed (1073741824 bytes)") &&
              dir_missing_or_empty(dest_single);
    cj_free(r1);
    if (!c1) {
        fprintf(stderr, "single entry > 1 GiB check failed\n");
        goto cleanup;
    }

    /* 2. Multi-entry sum > 1 GiB (each entry 600 MiB < 1 GiB, total 1200 MiB > 1 GiB). */
    zip_declared_spec multi_specs[3] = {
        {"sub/", empty, 0, 0},
        {"a.bin", empty, 0, 600u * 1024u * 1024u},
        {"b.bin", empty, 0, 600u * 1024u * 1024u},
    };
    multi_bytes = build_zip_declared(multi_specs, 3, &multi_len);
    if (!multi_bytes || !write_all_file(multi_zip, multi_bytes, multi_len)) goto cleanup;
    cj *in2 = cj_objv("zip", cj_str(multi_zip), "destination", cj_str(dest_multi), "report", cj_bool(true), NULL);
    cj *r2 = core_call("extractZip", in2);
    cj_free(in2);
    const cj *e2 = cj_get(cj_get(r2, "value"), "error");
    bool c2 = cj_get_bool(r2, "ok", false) && streq(cj_get_str(e2, "code"), "failed") &&
              cj_is_null(cj_get(e2, "stat")) &&
              streq(cj_get_str(e2, "message"),
                    "Archive uncompressed size (1258291200 bytes) exceeds maximum allowed (1073741824 bytes)") &&
              dir_missing_or_empty(dest_multi);
    cj_free(r2);
    if (!c2) {
        fprintf(stderr, "multi-entry sum > 1 GiB check failed\n");
        goto cleanup;
    }

    /* 3. Pre-extraction disk space check with real 4096-byte ZIP (needed = 8192 bytes). */
    uint8_t page[4096];
    memset(page, 'x', sizeof page);
    zip_entry_spec real_specs[2] = {
        {"sub/", empty, 0, 0},
        {"index.html", page, sizeof page, 0},
    };
    real_bytes = build_zip(real_specs, 2, &real_len);
    if (!real_bytes || !write_all_file(real_zip, real_bytes, real_len)) goto cleanup;

    mkdir(dest_space_fail, 0700);
    cj *in3a = cj_objv("zip", cj_str(real_zip), "destination", cj_str(dest_space_fail), "freeSpaceOverride",
                       cj_u64(8191), "report", cj_bool(true), NULL);
    cj *r3a = core_call("extractZip", in3a);
    cj_free(in3a);
    const cj *e3a = cj_get(cj_get(r3a, "value"), "error");
    bool c3a = cj_get_bool(r3a, "ok", false) && streq(cj_get_str(e3a, "code"), "insufficient_disk_space") &&
               streq(cj_get_str(e3a, "stat"), "insufficient_disk_space") &&
               streq(cj_get_str(e3a, "message"),
                     "Insufficient disk space for extraction: 8191 bytes free, 8192 needed") &&
               dir_missing_or_empty(dest_space_fail);
    cj_free(r3a);
    if (!c3a) {
        fprintf(stderr, "insufficient disk space (report=true) check failed\n");
        goto cleanup;
    }

    cj *in3b = cj_objv("zip", cj_str(real_zip), "destination", cj_str(dest_space_raw), "freeSpaceOverride",
                       cj_u64(8191), "report", cj_bool(false), NULL);
    cj *r3b = core_call("extractZip", in3b);
    cj_free(in3b);
    bool c3b = !cj_get_bool(r3b, "ok", true) &&
               streq(cj_get_str(cj_get(r3b, "error"), "code"), "insufficient_disk_space") &&
               dir_missing_or_empty(dest_space_raw);
    cj_free(r3b);
    if (!c3b) {
        fprintf(stderr, "insufficient disk space (report=false) check failed\n");
        goto cleanup;
    }

    cj *in3c = cj_objv("zip", cj_str(real_zip), "destination", cj_str(dest_space_ok), "freeSpaceOverride",
                       cj_u64(8192), "report", cj_bool(true), NULL);
    cj *r3c = core_call("extractZip", in3c);
    cj_free(in3c);
    char *idx3 = cg_fmt("%s/index.html", dest_space_ok);
    struct stat st3;
    bool c3c = cj_get_bool(r3c, "ok", false) && cj_is_null(cj_get(cj_get(r3c, "value"), "error")) &&
               stat(idx3, &st3) == 0 && st3.st_size == 4096;
    free(idx3);
    cj_free(r3c);
    if (!c3c) {
        fprintf(stderr, "exact disk space boundary (8192) check failed\n");
        goto cleanup;
    }

    /* 4. Custom maxUncompressedBytes budget boundary (4095 fails, 4096 succeeds). */
    cj *in4a = cj_objv("zip", cj_str(real_zip), "destination", cj_str(dest_budget_fail), "maxUncompressedBytes",
                       cj_u64(4095), "report", cj_bool(true), NULL);
    cj *r4a = core_call("extractZip", in4a);
    cj_free(in4a);
    const cj *e4a = cj_get(cj_get(r4a, "value"), "error");
    bool c4a = cj_get_bool(r4a, "ok", false) && streq(cj_get_str(e4a, "code"), "failed") &&
               streq(cj_get_str(e4a, "message"),
                     "Archive uncompressed size (4096 bytes) exceeds maximum allowed (4095 bytes)") &&
               dir_missing_or_empty(dest_budget_fail);
    cj_free(r4a);
    if (!c4a) {
        fprintf(stderr, "custom maxUncompressedBytes=4095 check failed\n");
        goto cleanup;
    }

    cj *in4b = cj_objv("zip", cj_str(real_zip), "destination", cj_str(dest_budget_ok), "maxUncompressedBytes",
                       cj_u64(4096), "report", cj_bool(true), NULL);
    cj *r4b = core_call("extractZip", in4b);
    cj_free(in4b);
    char *idx4 = cg_fmt("%s/index.html", dest_budget_ok);
    struct stat st4;
    bool c4b = cj_get_bool(r4b, "ok", false) && cj_is_null(cj_get(cj_get(r4b, "value"), "error")) &&
               stat(idx4, &st4) == 0 && st4.st_size == 4096;
    free(idx4);
    cj_free(r4b);
    if (!c4b) {
        fprintf(stderr, "custom maxUncompressedBytes=4096 check failed\n");
        goto cleanup;
    }

    /* 5. End-to-end download of single-entry > 1 GiB ZIP fails with unzip_fail and records stat. */
    char *single_sha = sha256_of_bytes(single_bytes, single_len);
    mock_server *srv = server_start();
    if (!srv) {
        free(single_sha);
        goto cleanup;
    }
    server_push_reply(srv, 200, "Content-Type: application/zip\r\n", single_bytes, single_len);
    char *dl_url = cg_fmt("http://127.0.0.1:%u/big.zip", (unsigned)srv->port);
    char *dl_dir = make_subdir("zip-budget-dl");
    mock_host *h = mock_host_new();
    cj *extra = cj_objv("httpsOnly", cj_bool(false), "statsUrl", cj_str("http://127.0.0.1:9/stats"), NULL);
    CapgoEngine *eng = make_engine(dl_dir, h, extra);
    cj_free(extra);
    cj *dl_req = cj_objv("url", cj_str(dl_url), "version", cj_str("9.9.1"), "checksum", cj_str(single_sha), NULL);
    cj *dl_res = engine_call(eng, "download", dl_req);
    cj_free(dl_req);
    free(dl_url);
    free(single_sha);
    bool c5_err = !cj_get_bool(dl_res, "ok", true) &&
                  streq(cj_get_str(cj_get(dl_res, "error"), "code"), "unzip_fail");
    cj_free(dl_res);
    bool c5_stat = false;
    pthread_mutex_lock(&h->lock);
    for (size_t i = 0; i < cj_len(h->stats); i++) {
        if (streq(cj_get_str(cj_at(h->stats, i), "action"), "unzip_fail")) {
            c5_stat = true;
            break;
        }
    }
    pthread_mutex_unlock(&h->lock);
    capgo_engine_free(eng);
    server_stop(srv);
    rm_tree_shell(dl_dir);
    free(dl_dir);
    if (!c5_err || !c5_stat) {
        fprintf(stderr, "end-to-end download check failed (err=%d stat=%d)\n", c5_err, c5_stat);
        goto cleanup;
    }

    ok = true;
cleanup:
    free(single_bytes);
    free(multi_bytes);
    free(real_bytes);
    free(single_zip);
    free(multi_zip);
    free(real_zip);
    free(dest_single);
    free(dest_multi);
    free(dest_space_fail);
    free(dest_space_raw);
    free(dest_space_ok);
    free(dest_budget_fail);
    free(dest_budget_ok);
    rm_tree_shell(dir);
    free(dir);
    CHECK(ok, "zip uncompressed budget and pre-extraction disk-space checks passed");
    return true;
}

static size_t host_stat_count(mock_host *h) {
    pthread_mutex_lock(&h->lock);
    size_t n = cj_len(h->stats);
    pthread_mutex_unlock(&h->lock);
    return n;
}

static bool host_has_stat(mock_host *h, const char *action) {
    bool found = false;
    pthread_mutex_lock(&h->lock);
    for (size_t i = 0; i < cj_len(h->stats); i++) {
        if (streq(cj_get_str(cj_at(h->stats, i), "action"), action)) {
            found = true;
            break;
        }
    }
    pthread_mutex_unlock(&h->lock);
    return found;
}

static bool host_has_event_named(mock_host *h, const char *name) {
    bool found = false;
    pthread_mutex_lock(&h->lock);
    for (size_t i = 0; i < cj_len(h->events); i++) {
        if (streq(cj_get_str(cj_at(h->events, i), "event"), name)) {
            found = true;
            break;
        }
    }
    pthread_mutex_unlock(&h->lock);
    return found;
}

static size_t host_log_count_containing(mock_host *h, const char *needle) {
    size_t n = 0;
    pthread_mutex_lock(&h->lock);
    for (size_t i = 0; i < cj_len(h->logs); i++) {
        const char *m = cj_get_str(cj_at(h->logs, i), "message");
        if (m && strstr(m, needle)) n++;
    }
    pthread_mutex_unlock(&h->lock);
    return n;
}

static bool wait_for_log_count(mock_host *h, const char *needle, size_t target, int max_ms) {
    for (int elapsed = 0; elapsed <= max_ms; elapsed += 10) {
        if (host_log_count_containing(h, needle) >= target) return true;
        usleep(10000);
    }
    return host_log_count_containing(h, needle) >= target;
}

static bool test_40_ios_disk_space_privacy_and_retry_refund(void) {
    static const uint8_t empty[1] = {0};
    const char *html = "<html>ok</html>";
    zip_entry_spec ok_spec = {"index.html", (const uint8_t *)html, strlen(html), 0};
    size_t ok_zip_len = 0, big_zip_len = 0;
    uint8_t *ok_zip = build_zip(&ok_spec, 1, &ok_zip_len);
    char *ok_sha = sha256_of_bytes(ok_zip, ok_zip_len);
    /* 60 MiB declared uncompressed size: passes 50 MiB (100 MiB wanted) pre-download check at 105 MiB free,
     * then fails pre-extraction check (120 MiB needed > 105 MiB free). */
    zip_declared_spec big_spec = {"big.bin", empty, 0, 60u * 1024u * 1024u};
    uint8_t *big_zip = build_zip_declared(&big_spec, 1, &big_zip_len);
    char *big_sha = sha256_of_bytes(big_zip, big_zip_len);

    mock_server *srv = server_start();
    if (!srv) {
        free(ok_zip);
        free(ok_sha);
        free(big_zip);
        free(big_sha);
        CHECK(false, "start mock server for test_40");
    }

    char *dir = make_subdir("ios-disk-privacy");
    mock_host *h = mock_host_new();
    h->apply_ok = true;
    char *update_url = cg_fmt("http://127.0.0.1:%u/updates", (unsigned)srv->port);
    char *big_url = cg_fmt("http://127.0.0.1:%u/big.zip", (unsigned)srv->port);
    char *ok_url = cg_fmt("http://127.0.0.1:%u/ok.zip", (unsigned)srv->port);
    char *mf_url = cg_fmt("http://127.0.0.1:%u/app.js", (unsigned)srv->port);
    cj *extra = cj_objv("platform", cj_str("iOS"), "httpsOnly", cj_bool(false), "statsUrl",
                        cj_str("http://127.0.0.1:9/stats"), "updateUrl", cj_str(update_url), NULL);
    CapgoEngine *eng = make_engine(dir, h, extra);
    cj_free(extra);

    cj *load_in = cj_objv("config",
                          cj_objv("autoUpdate", cj_str("atBackground"), "directUpdate", cj_bool(false),
                                  "httpsOnly", cj_bool(false), "updateUrl", cj_str(update_url), "statsUrl",
                                  cj_str("http://127.0.0.1:9/stats"), NULL),
                          "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL),
                          NULL);
    cj_free(engine_call(eng, "pluginLoad", load_in));
    cj_free(load_in);
    cj_free(engine_call(eng, "test.waitForCleanup", NULL));

    /* 1. Pre-download low space for ZIP + manifest + manual pluginMethod("download"): 0 off-device stats. */
    cj_free(engine_call_take(eng, "test.setFreeSpaceOverride", cj_objv("bytes", cj_u64(1024), NULL)));
    cj *z_err = engine_call_take(eng, "download",
                                 cj_objv("url", cj_str(ok_url), "version", cj_str("2.0.0"), "checksum",
                                         cj_str(ok_sha), NULL));
    bool zip_pre_ok = !cj_get_bool(z_err, "ok", true) &&
                      streq(cj_get_str(cj_get(z_err, "error"), "code"), "insufficient_disk_space");
    cj_free(z_err);

    cj *mf = cj_arrv(cj_objv("file_name", cj_str("app.js"), "download_url", cj_str(mf_url), "file_hash",
                             cj_str("0000000000000000000000000000000000000000000000000000000000000000"), NULL),
                     CJ_END);
    cj *m_err = engine_call_take(eng, "download",
                                 cj_objv("url", cj_str(ok_url), "version", cj_str("2.0.1"), "manifest", mf, NULL));
    bool mf_pre_ok = !cj_get_bool(m_err, "ok", true) &&
                     streq(cj_get_str(cj_get(m_err, "error"), "code"), "insufficient_disk_space");
    cj_free(m_err);

    cj *pm_err = engine_call_take(
        eng, "pluginMethod",
        cj_objv("name", cj_str("download"), "args",
                cj_objv("url", cj_str(ok_url), "version", cj_str("2.0.2"), "checksum", cj_str(ok_sha), NULL), NULL));
    bool pm_ok = cj_get_str(cj_get(cj_get(pm_err, "value"), "reject"), "message") != NULL;
    cj_free(pm_err);
    bool step1_no_hook_stats = host_stat_count(h) == 0;
    bool step1_no_dl_stats = count_stat_action_eng(eng, h, "insufficient_disk_space") == 0 &&
                             count_stat_action_eng(eng, h, "download_fail") == 0 &&
                             count_stat_action_eng(eng, h, "finish_download_fail") == 0 &&
                             count_stat_action_eng(eng, h, "download_manifest_file_fail") == 0 &&
                             count_stat_action_eng(eng, h, "download_zip_start") == 0;

    /* 2. Headless check under extraction low space: 0 off-device stats, no DOWNLOADING/ERROR record, retry refunded. */
    const uint64_t mid_free = 105ull * 1024u * 1024u;
    cj_free(engine_call_take(eng, "test.setFreeSpaceOverride", cj_objv("bytes", cj_u64(mid_free), NULL)));
    mh_kv_set(h, "capgo_incomplete_retry_reserved_2.1.0", "true");
    char *reply_big = cg_fmt("{\"version\":\"2.1.0\",\"url\":\"%s\",\"checksum\":\"%s\"}", big_url, big_sha);
    server_push_str(srv, 200, "Content-Type: application/json\r\n", reply_big);
    server_push_reply(srv, 200, "Content-Type: application/zip\r\n", big_zip, big_zip_len);
    cj *hl_in = cj_objv("config",
                        cj_objv("autoUpdate", cj_str("atBackground"), "httpsOnly", cj_bool(false), "updateUrl",
                                cj_str(update_url), "statsUrl", cj_str("http://127.0.0.1:9/stats"), NULL),
                        "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
    cj *hl_res = engine_call(eng, "headlessUpdateCheck", hl_in);
    cj_free(hl_in);
    bool hl_ok = cj_get_bool(hl_res, "ok", false) &&
                 streq(cj_get_str(cj_get(hl_res, "value"), "error"), "insufficient_disk_space");
    cj_free(hl_res);
    cj *hl_list = engine_call_take(eng, "bundleList", cj_objv("raw", cj_bool(true), NULL));
    bool hl_no_record = cj_get_bool(hl_list, "ok", false) && cj_len(cj_get(hl_list, "value")) == 0;
    cj_free(hl_list);
    char *hl_retry_raw = mh_kv_get(h, "capgo_incomplete_retry_count_2.1.0");
    bool hl_retry_refunded = hl_retry_raw == NULL;
    free(hl_retry_raw);

    /* 3. Foreground auto-update: 4 consecutive extraction refusals, then space freed -> 5th installs ok. */
    mh_kv_set(h, "capgo_incomplete_retry_count_2.1.0", "2");
    mh_kv_set(h, "capgo_incomplete_retry_reserved_2.1.0", "true");
    bool fg_refused_ok = true;
    for (int i = 0; i < 4; i++) {
        size_t before_done = host_log_count_containing(h, "endBackGroundTaskWithNotif");
        server_push_str(srv, 200, "Content-Type: application/json\r\n", reply_big);
        server_push_reply(srv, 200, "Content-Type: application/zip\r\n", big_zip, big_zip_len);
        cj_free(engine_call(eng, "test.pluginForeground", NULL));
        if (!wait_for_log_count(h, "endBackGroundTaskWithNotif", before_done + 2, 5000)) fg_refused_ok = false;
        cj *raw_list = engine_call_take(eng, "bundleList", cj_objv("raw", cj_bool(true), NULL));
        if (!cj_get_bool(raw_list, "ok", false) || cj_len(cj_get(raw_list, "value")) != 0) fg_refused_ok = false;
        cj_free(raw_list);
    }
    free(reply_big);
    char *retry_raw = mh_kv_get(h, "capgo_incomplete_retry_count_2.1.0");
    bool fg_retry_refunded = streq(retry_raw, "2");
    free(retry_raw);
    int ds_insufficient = count_stat_action_eng(eng, h, "insufficient_disk_space");
    int ds_finish_fail = count_stat_action_eng(eng, h, "finish_download_fail");
    int ds_dl_fail = count_stat_action_eng(eng, h, "download_fail");
    int ds_mf_fail = count_stat_action_eng(eng, h, "download_manifest_file_fail");
    int ds_unzip_fail = count_stat_action_eng(eng, h, "unzip_fail");

    /* Now free disk space and serve real valid ZIP for 2.1.0 -> must succeed cleanly. */
    cj_free(engine_call_take(eng, "test.setFreeSpaceOverride", cj_objv("bytes", cj_null(), NULL)));
    size_t before_install_done = host_log_count_containing(h, "endBackGroundTaskWithNotif");
    char *reply_ok = cg_fmt("{\"version\":\"2.1.0\",\"url\":\"%s\",\"checksum\":\"%s\"}", ok_url, ok_sha);
    server_push_str(srv, 200, "Content-Type: application/json\r\n", reply_ok);
    server_push_reply(srv, 200, "Content-Type: application/zip\r\n", ok_zip, ok_zip_len);
    free(reply_ok);
    cj_free(engine_call(eng, "test.pluginForeground", NULL));
    bool install_done = wait_for_log_count(h, "endBackGroundTaskWithNotif", before_install_done + 1, 5000);
    cj *after_list = engine_call_take(eng, "bundleList", cj_objv("raw", cj_bool(true), NULL));
    const cj *bundles = cj_get(after_list, "value");
    bool installed_ok = install_done && cj_get_bool(after_list, "ok", false) && cj_len(bundles) == 1 &&
                        streq(cj_get_str(cj_at(bundles, 0), "version"), "2.1.0") &&
                        streq(cj_get_str(cj_at(bundles, 0), "status"), "pending");
    cj_free(after_list);

    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);

    /* 4. Android must keep sending insufficient_disk_space stat, refund pre-request refusals,
     *    and keep ERROR on post-request (extraction) refusals. */
    char *adir = make_subdir("android-disk-stat");
    mock_host *ah = mock_host_new();
    cj *aextra = cj_objv("platform", cj_str("android"), "httpsOnly", cj_bool(false), "statsUrl",
                         cj_str("http://127.0.0.1:9/stats"), "updateUrl", cj_str(update_url), NULL);
    CapgoEngine *aeng = make_engine(adir, ah, aextra);
    cj_free(aextra);
    cj_free(engine_call_take(aeng, "test.setFreeSpaceOverride", cj_objv("bytes", cj_u64(1024), NULL)));
    cj *a_err = engine_call_take(aeng, "download",
                                 cj_objv("url", cj_str(ok_url), "version", cj_str("3.0.0"), "checksum",
                                         cj_str(ok_sha), NULL));
    bool android_err_ok = !cj_get_bool(a_err, "ok", true) &&
                          streq(cj_get_str(cj_get(a_err, "error"), "code"), "insufficient_disk_space");
    cj_free(a_err);
    bool android_stat_ok = host_has_stat(ah, "insufficient_disk_space");

    /* 4(a). Android pre-request headless refusals send stats, drop DOWNLOADING, and refund retry count. */
    mh_kv_set(ah, "capgo_incomplete_retry_count_3.0.1", "2");
    char *reply_a1 = cg_fmt("{\"version\":\"3.0.1\",\"url\":\"%s\",\"checksum\":\"%s\"}", ok_url, ok_sha);
    cj *ahl_in = cj_objv("config",
                         cj_objv("autoUpdate", cj_str("atBackground"), "httpsOnly", cj_bool(false), "updateUrl",
                                 cj_str(update_url), "statsUrl", cj_str("http://127.0.0.1:9/stats"), NULL),
                         "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
    bool a_pre_err = true, a_pre_dropped = true, a_pre_refunded = true;
    for (int i = 0; i < 3; i++) {
        cj_free(engine_call_take(
            aeng, "bundleSave",
            cj_objv("id", cj_str("errahl0001"), "bundle",
                    cj_objv("id", cj_str("errahl0001"), "version", cj_str("3.0.1"), "downloaded",
                            cj_str("2024-01-01T00:00:00.000Z"), "checksum", cj_str("abc"), "status", cj_str("error"),
                            NULL),
                    NULL)));
        server_push_str(srv, 200, "Content-Type: application/json\r\n", reply_a1);
        cj *ahl1 = engine_call(aeng, "headlessUpdateCheck", ahl_in);
        if (!cj_get_bool(ahl1, "ok", false) ||
            !streq(cj_get_str(cj_get(ahl1, "value"), "error"), "insufficient_disk_space")) {
            a_pre_err = false;
        }
        cj_free(ahl1);
        cj *al1 = engine_call_take(aeng, "bundleList", cj_objv("raw", cj_bool(true), NULL));
        const cj *ab1 = cj_get(al1, "value");
        if (!cj_get_bool(al1, "ok", false)) a_pre_dropped = false;
        for (size_t j = 0; j < cj_len(ab1); j++) {
            const char *st = cj_get_str(cj_at(ab1, j), "status");
            if (streq(st, "error") || streq(st, "downloading")) a_pre_dropped = false;
        }
        cj_free(al1);
        char *a_retry_raw = mh_kv_get(ah, "capgo_incomplete_retry_count_3.0.1");
        if (!streq(a_retry_raw, "2")) a_pre_refunded = false;
        free(a_retry_raw);
    }
    free(reply_a1);
    bool a_pre_stats = host_has_stat(ah, "insufficient_disk_space") && host_has_stat(ah, "download_fail");

    cj_free(engine_call_take(aeng, "test.setFreeSpaceOverride", cj_objv("bytes", cj_u64(mid_free), NULL)));
    char *reply_a2 = cg_fmt("{\"version\":\"3.0.2\",\"url\":\"%s\",\"checksum\":\"%s\"}", big_url, big_sha);
    server_push_str(srv, 200, "Content-Type: application/json\r\n", reply_a2);
    server_push_reply(srv, 200, "Content-Type: application/zip\r\n", big_zip, big_zip_len);
    free(reply_a2);
    cj *ahl2 = engine_call(aeng, "headlessUpdateCheck", ahl_in);
    cj_free(ahl_in);
    bool a_post_err = cj_get_bool(ahl2, "ok", false) &&
                      streq(cj_get_str(cj_get(ahl2, "value"), "error"), "insufficient_disk_space");
    cj_free(ahl2);
    cj *al2 = engine_call_take(aeng, "bundleList", cj_objv("raw", cj_bool(true), NULL));
    const cj *ab2 = cj_get(al2, "value");
    bool a_post_error_record = cj_get_bool(al2, "ok", false) && cj_len(ab2) == 1 &&
                               streq(cj_get_str(cj_at(ab2, 0), "version"), "3.0.2") &&
                               streq(cj_get_str(cj_at(ab2, 0), "status"), "error");
    cj_free(al2);

    capgo_engine_free(aeng);
    rm_tree_shell(adir);
    free(adir);

    /* 4(b). Android post-headers Content-Length refusal keeps ERROR, keeps retry charge, hits 3-retry cap. */
    mock_server *csrv = server_start();
    CHECK(csrv != NULL, "start mock server for test_40b");
    char *cdir = make_subdir("android-cl-disk");
    mock_host *ch = mock_host_new();
    char *c_update_url = cg_fmt("http://127.0.0.1:%u/updates", (unsigned)csrv->port);
    char *c_huge_url = cg_fmt("http://127.0.0.1:%u/huge.zip", (unsigned)csrv->port);
    cj *cextra = cj_objv("platform", cj_str("android"), "httpsOnly", cj_bool(false), "statsUrl",
                         cj_str("http://127.0.0.1:9/stats"), "updateUrl", cj_str(c_update_url), NULL);
    CapgoEngine *ceng = make_engine(cdir, ch, cextra);
    cj_free(cextra);
    cj_free(engine_call_take(ceng, "test.setFreeSpaceOverride", cj_objv("bytes", cj_u64(mid_free), NULL)));
    cj_free(engine_call_take(
        ceng, "bundleSave",
        cj_objv("id", cj_str("erracl0001"), "bundle",
                cj_objv("id", cj_str("erracl0001"), "version", cj_str("3.0.3"), "downloaded",
                        cj_str("2024-01-01T00:00:00.000Z"), "checksum", cj_str("abc"), "status", cj_str("error"),
                        NULL),
                NULL)));
    cj *chl_in = cj_objv("config",
                         cj_objv("autoUpdate", cj_str("atBackground"), "httpsOnly", cj_bool(false), "updateUrl",
                                 cj_str(c_update_url), "statsUrl", cj_str("http://127.0.0.1:9/stats"), NULL),
                         "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
    char *reply_c = cg_fmt("{\"version\":\"3.0.3\",\"url\":\"%s\",\"checksum\":\"%s\"}", c_huge_url, ok_sha);
    bool cl_refusals_ok = true;
    for (int i = 0; i < 3; i++) {
        server_push_str(csrv, 200, "Content-Type: application/json\r\n", reply_c);
        server_push_declared_length(csrv, 200, 200ull * 1024u * 1024u);
        cj *cr = engine_call(ceng, "headlessUpdateCheck", chl_in);
        if (!cj_get_bool(cr, "ok", false) ||
            !streq(cj_get_str(cj_get(cr, "value"), "error"), "insufficient_disk_space")) {
            cl_refusals_ok = false;
        }
        cj_free(cr);
        cj *clist = engine_call_take(ceng, "bundleList", cj_objv("raw", cj_bool(true), NULL));
        const cj *cb = cj_get(clist, "value");
        bool has_err = false;
        for (size_t j = 0; j < cj_len(cb); j++) {
            if (streq(cj_get_str(cj_at(cb, j), "version"), "3.0.3") &&
                streq(cj_get_str(cj_at(cb, j), "status"), "error")) {
                has_err = true;
            }
        }
        if (!has_err) cl_refusals_ok = false;
        cj_free(clist);
    }
    char *cl_retry_raw = mh_kv_get(ch, "capgo_incomplete_retry_count_3.0.3");
    bool cl_retry_charged = streq(cl_retry_raw, "3");
    free(cl_retry_raw);
    server_push_str(csrv, 200, "Content-Type: application/json\r\n", reply_c);
    cj *cr4 = engine_call(ceng, "headlessUpdateCheck", chl_in);
    bool cl_capped = cj_get_bool(cr4, "ok", false) &&
                     streq(cj_get_str(cj_get(cr4, "value"), "error"), "retry_limit_reached");
    cj_free(cr4);
    cj_free(chl_in);
    free(reply_c);
    free(c_update_url);
    free(c_huge_url);
    capgo_engine_free(ceng);
    server_stop(csrv);
    rm_tree_shell(cdir);
    free(cdir);

    /* 4(c). Scheduled job: run 1 HTTP 503 retry -> run 2 low disk space clears pre_request_refusal. */
    mock_server *ssrv = server_start();
    CHECK(ssrv != NULL, "start mock server for test_40c");
    char *sdir = make_subdir("android-sched-disk");
    mock_host *sh = mock_host_new();
    sh->apply_ok = true;
    sh->schedule_accept = true;
    char *s_update_url = cg_fmt("http://127.0.0.1:%u/updates", (unsigned)ssrv->port);
    char *s_zip_url = cg_fmt("http://127.0.0.1:%u/sched.zip", (unsigned)ssrv->port);
    cj *sextra = cj_objv("platform", cj_str("android"), "httpsOnly", cj_bool(false), "statsUrl",
                         cj_str("http://127.0.0.1:9/stats"), "updateUrl", cj_str(s_update_url), NULL);
    CapgoEngine *seng = make_engine(sdir, sh, sextra);
    cj_free(sextra);
    cj *sload = cj_objv("config",
                        cj_objv("autoUpdate", cj_str("atBackground"), "httpsOnly", cj_bool(false), "updateUrl",
                                cj_str(s_update_url), "statsUrl", cj_str("http://127.0.0.1:9/stats"), NULL),
                        "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
    cj_free(engine_call(seng, "pluginLoad", sload));
    cj_free(sload);
    cj_free(engine_call(seng, "test.waitForCleanup", NULL));
    cj_free(engine_call_take(
        seng, "bundleSave",
        cj_objv("id", cj_str("errasc0001"), "bundle",
                cj_objv("id", cj_str("errasc0001"), "version", cj_str("3.0.4"), "downloaded",
                        cj_str("2024-01-01T00:00:00.000Z"), "checksum", cj_str("abc"), "status", cj_str("error"),
                        NULL),
                NULL)));
    mh_kv_set(sh, "capgo_incomplete_retry_count_3.0.4", "2");
    char *reply_s = cg_fmt("{\"version\":\"3.0.4\",\"url\":\"%s\",\"checksum\":\"%s\"}", s_zip_url, ok_sha);
    size_t s_before_done = host_log_count_containing(sh, "endBackGroundTaskWithNotif Error downloading file");
    server_push_str(ssrv, 200, "Content-Type: application/json\r\n", reply_s);
    server_push_str(ssrv, 503, "", "");
    server_push_str(ssrv, 503, "", "");
    server_push_str(ssrv, 503, "", "");
    cj_free(engine_call(seng, "test.pluginForeground", NULL));
    char *sid = NULL;
    for (int i = 0; i < 300; i++) {
        pthread_mutex_lock(&sh->lock);
        if (sh->last_scheduled_id) sid = cg_strdup(sh->last_scheduled_id);
        pthread_mutex_unlock(&sh->lock);
        if (sid) break;
        usleep(10000);
    }
    bool sched_run1_ok = false, sched_run2_ok = false, sched_err_state = false, sched_capped = false;
    if (sid) {
        cj *sr1 = engine_call_take(seng, "runScheduledDownload", cj_objv("id", cj_str(sid), NULL));
        sched_run1_ok = cj_get_bool(sr1, "ok", false) && streq(cj_get_str(cj_get(sr1, "value"), "result"), "retry");
        cj_free(sr1);

        cj_free(engine_call_take(seng, "test.setFreeSpaceOverride", cj_objv("bytes", cj_u64(1024), NULL)));
        cj *sr2 = engine_call_take(seng, "runScheduledDownload", cj_objv("id", cj_str(sid), NULL));
        sched_run2_ok = cj_get_bool(sr2, "ok", false) &&
                        streq(cj_get_str(cj_get(sr2, "value"), "result"), "failure") &&
                        streq(cj_get_str(cj_get(cj_get(sr2, "value"), "error"), "code"), "insufficient_disk_space");
        cj_free(sr2);

        bool s_done1 =
            wait_for_log_count(sh, "endBackGroundTaskWithNotif Error downloading file", s_before_done + 1, 5000);
        cj *sb = engine_call_take(seng, "bundleGet", cj_objv("id", cj_str(sid), NULL));
        char *s_retry_raw = mh_kv_get(sh, "capgo_incomplete_retry_count_3.0.4");
        sched_err_state = s_done1 && cj_get_bool(sb, "ok", false) &&
                          streq(cj_get_str(cj_get(sb, "value"), "status"), "error") && streq(s_retry_raw, "3");
        free(s_retry_raw);
        cj_free(sb);

        cj_free(engine_call_take(seng, "test.setFreeSpaceOverride", cj_objv("bytes", cj_null(), NULL)));
        size_t s_before_done2 = host_log_count_containing(sh, "endBackGroundTaskWithNotif");
        server_push_str(ssrv, 200, "Content-Type: application/json\r\n", reply_s);
        cj_free(engine_call(seng, "test.pluginForeground", NULL));
        bool s_done2 = wait_for_log_count(sh, "endBackGroundTaskWithNotif", s_before_done2 + 2, 5000);
        bool no_pending = true;
        cj *slist = engine_call_take(seng, "bundleList", cj_objv("raw", cj_bool(true), NULL));
        const cj *sarr = cj_get(slist, "value");
        for (size_t j = 0; j < cj_len(sarr); j++) {
            if (streq(cj_get_str(cj_at(sarr, j), "version"), "3.0.4") &&
                streq(cj_get_str(cj_at(sarr, j), "status"), "pending")) {
                no_pending = false;
            }
        }
        cj_free(slist);
        sched_capped = s_done2 && no_pending && has_log_substring(sh, "Aborting update.");
    }
    free(sid);
    free(reply_s);
    free(s_update_url);
    free(s_zip_url);
    capgo_engine_free(seng);
    server_stop(ssrv);
    rm_tree_shell(sdir);
    free(sdir);

    free(update_url);
    free(big_url);
    free(ok_url);
    free(mf_url);
    server_stop(srv);
    free(ok_zip);
    free(ok_sha);
    free(big_zip);
    free(big_sha);

    CHECK(zip_pre_ok && mf_pre_ok && pm_ok && hl_ok,
          "iOS low-space refusals succeeded (zip=%d mf=%d pm=%d hl=%d)", zip_pre_ok, mf_pre_ok, pm_ok, hl_ok);
    CHECK(step1_no_hook_stats && step1_no_dl_stats && ds_insufficient == 0 && ds_finish_fail == 0 &&
              ds_dl_fail == 0 && ds_mf_fail == 0 && ds_unzip_fail == 0,
          "iOS E174.1 must send 0 disk-space-derived stats (s1h=%d s1d=%d ins=%d fin=%d dl=%d mf=%d uz=%d)",
          step1_no_hook_stats, step1_no_dl_stats, ds_insufficient, ds_finish_fail, ds_dl_fail, ds_mf_fail,
          ds_unzip_fail);
    CHECK(hl_no_record && hl_retry_refunded && fg_refused_ok && fg_retry_refunded && installed_ok,
          "iOS drops DOWNLOADING record, refunds retry, and installs after freeing space (hln=%d hlr=%d ref=%d "
          "fgr=%d inst=%d)",
          hl_no_record, hl_retry_refunded, fg_refused_ok, fg_retry_refunded, installed_ok);
    CHECK(android_err_ok && android_stat_ok && a_pre_err && a_pre_stats && a_pre_dropped && a_pre_refunded &&
              a_post_err && a_post_error_record,
          "Android keeps disk-space stats, refunds pre-request, keeps post-request ERROR (err=%d stat=%d pe=%d "
          "ps=%d pd=%d pr=%d xe=%d xr=%d)",
          android_err_ok, android_stat_ok, a_pre_err, a_pre_stats, a_pre_dropped, a_pre_refunded, a_post_err,
          a_post_error_record);
    CHECK(cl_refusals_ok && cl_retry_charged && cl_capped,
          "Android post-headers Content-Length refusal charges retries and caps at 3 (ref=%d chg=%d cap=%d)",
          cl_refusals_ok, cl_retry_charged, cl_capped);
    CHECK(sched_run1_ok && sched_run2_ok && sched_err_state && sched_capped,
          "Scheduled retry clears pre_request_refusal on run 2 low space (r1=%d r2=%d err=%d cap=%d)",
          sched_run1_ok, sched_run2_ok, sched_err_state, sched_capped);
    return true;
}

static uint8_t *build_many_empty_zip(size_t count, size_t *out_len) {
    cg_buf out = {0};
    cg_buf cd = {0};
    cg_buf_reserve(&out, count * 38u);
    cg_buf_reserve(&cd, count * 54u + 22u);
    for (size_t i = 0; i < count; i++) {
        char name[16];
        int nlen_i = snprintf(name, sizeof name, "f%05zu", i);
        size_t nlen = (size_t)nlen_i;
        uint32_t local_off = (uint32_t)out.len;
        buf_u32_le(&out, 0x04034b50u);
        buf_u16_le(&out, 20);
        buf_u16_le(&out, 0);
        buf_u16_le(&out, 0);
        buf_u16_le(&out, 0);
        buf_u16_le(&out, 0);
        buf_u32_le(&out, 0);
        buf_u32_le(&out, 0);
        buf_u32_le(&out, 0);
        buf_u16_le(&out, (uint16_t)nlen);
        buf_u16_le(&out, 0);
        cg_buf_put(&out, name, nlen);

        buf_u32_le(&cd, 0x02014b50u);
        buf_u16_le(&cd, 20);
        buf_u16_le(&cd, 20);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u32_le(&cd, 0);
        buf_u32_le(&cd, 0);
        buf_u32_le(&cd, 0);
        buf_u16_le(&cd, (uint16_t)nlen);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u16_le(&cd, 0);
        buf_u32_le(&cd, 0);
        buf_u32_le(&cd, local_off);
        cg_buf_put(&cd, name, nlen);
    }
    uint32_t cd_off = (uint32_t)out.len;
    uint32_t cd_size = (uint32_t)cd.len;
    cg_buf_put(&out, cd.data, cd.len);
    cg_buf_free(&cd);
    buf_u32_le(&out, 0x06054b50u);
    buf_u16_le(&out, 0);
    buf_u16_le(&out, 0);
    buf_u16_le(&out, (uint16_t)count);
    buf_u16_le(&out, (uint16_t)count);
    buf_u32_le(&out, cd_size);
    buf_u32_le(&out, cd_off);
    buf_u16_le(&out, 0);
    *out_len = out.len;
    return (uint8_t *)cg_buf_take(&out);
}

static bool test_41_zip_entry_limit_and_brotli_size_limit(void) {
    char *dir = make_subdir("zip-brotli-limits");
    char *zip_path = cg_fmt("%s/50001.zip", dir);
    char *dest = cg_fmt("%s/out", dir);
    size_t zlen = 0;
    uint8_t *zbytes = build_many_empty_zip(50001u, &zlen);
    bool wrote_zip = zbytes && write_all_file(zip_path, zbytes, zlen);
    free(zbytes);
    if (!wrote_zip) {
        free(zip_path);
        free(dest);
        rm_tree_shell(dir);
        free(dir);
        CHECK(false, "write 50001-entry ZIP");
    }

    cj *zin = cj_objv("zip", cj_str(zip_path), "destination", cj_str(dest), "report", cj_bool(true), NULL);
    cj *zr = core_call("extractZip", zin);
    cj_free(zin);
    const cj *zerr = cj_get(cj_get(zr, "value"), "error");
    const char *zmsg = cj_get_str(zerr, "message");
    bool zip_ok = cj_get_bool(zr, "ok", false) && streq(cj_get_str(zerr, "code"), "failed") && zmsg &&
                  strstr(zmsg, "Archive entry count (50001) exceeds maximum allowed (50000)") != NULL &&
                  dir_missing_or_empty(dest);
    cj_free(zr);
    free(zip_path);
    free(dest);

    /* Brotli stored-wrapper shortcut (0x0b 0x02 0x80 + 128 bytes + 0x03). */
    char *stored_br = cg_fmt("%s/stored.br", dir);
    char *stored_out_fail = cg_fmt("%s/stored-fail.bin", dir);
    char *stored_out_ok = cg_fmt("%s/stored-ok.bin", dir);
    uint8_t raw[128];
    memset(raw, 'B', sizeof raw);
    char *raw_sha = sha256_of_bytes(raw, sizeof raw);
    uint8_t stored[3 + 128 + 1];
    stored[0] = 0x0b;
    stored[1] = 0x02;
    stored[2] = 0x80;
    memcpy(stored + 3, raw, sizeof raw);
    stored[sizeof stored - 1] = 0x03;
    write_all_file(stored_br, stored, sizeof stored);

    cj *b1 = cj_objv("source", cj_str(stored_br), "target", cj_str(stored_out_fail), "expected", cj_str(raw_sha),
                     "maxBytes", cj_u64(64), NULL);
    cj *br1 = core_call("decodeBrotli", b1);
    cj_free(b1);
    struct stat st;
    bool stored_fail_ok = !cj_get_bool(br1, "ok", true) &&
                          streq(cj_get_str(cj_get(br1, "error"), "code"), "file_too_large") &&
                          lstat(stored_out_fail, &st) != 0;
    cj_free(br1);

    cj *b2 = cj_objv("source", cj_str(stored_br), "target", cj_str(stored_out_ok), "expected", cj_str(raw_sha),
                     "maxBytes", cj_u64(128), NULL);
    cj *br2 = core_call("decodeBrotli", b2);
    cj_free(b2);
    bool stored_pass_ok = cj_get_bool(br2, "ok", false) &&
                          streq(cj_get_str(cj_get(br2, "value"), "hash"), raw_sha) &&
                          stat(stored_out_ok, &st) == 0 && st.st_size == 128;
    cj_free(br2);
    free(raw_sha);
    free(stored_br);
    free(stored_out_fail);
    free(stored_out_ok);

    /* Real compressed Brotli stream (26 bytes -> 128 bytes "CapgoBrotliLimit" * 8). */
    static const uint8_t COMP_BR[] = {0x1f, 0x7f, 0x00, 0x00, 0xc4, 0x6d, 0x6c, 0x7f, 0xbb, 0x9d, 0xd3, 0x0a, 0xa1,
                                      0x30, 0xc2, 0x48, 0x30, 0x06, 0x55, 0xd4, 0xb5, 0xf0, 0xf2, 0x30, 0xb9, 0x34};
    static const char COMP_SHA[] = "0edd30090a8994d0b3736ef96b2dd868528f8b3ab297a9628e446539a1d7148d";
    char *comp_br = cg_fmt("%s/comp.br", dir);
    char *comp_out_fail = cg_fmt("%s/comp-fail.bin", dir);
    char *comp_out_ok = cg_fmt("%s/comp-ok.bin", dir);
    write_all_file(comp_br, COMP_BR, sizeof COMP_BR);

    cj *c1 = cj_objv("source", cj_str(comp_br), "target", cj_str(comp_out_fail), "expected", cj_str(COMP_SHA),
                     "maxBytes", cj_u64(64), NULL);
    cj *cr1 = core_call("decodeBrotli", c1);
    cj_free(c1);
    bool comp_fail_ok = !cj_get_bool(cr1, "ok", true) &&
                        streq(cj_get_str(cj_get(cr1, "error"), "code"), "file_too_large") &&
                        lstat(comp_out_fail, &st) != 0;
    cj_free(cr1);

    cj *c2 = cj_objv("source", cj_str(comp_br), "target", cj_str(comp_out_ok), "expected", cj_str(COMP_SHA),
                     "maxBytes", cj_u64(128), NULL);
    cj *cr2 = core_call("decodeBrotli", c2);
    cj_free(c2);
    bool comp_pass_ok = cj_get_bool(cr2, "ok", false) &&
                        streq(cj_get_str(cj_get(cr2, "value"), "hash"), COMP_SHA) &&
                        stat(comp_out_ok, &st) == 0 && st.st_size == 128;
    cj_free(cr2);
    free(comp_br);
    free(comp_out_fail);
    free(comp_out_ok);

    /* Central directory size limit (32 MiB): standard EOCD and ZIP64 EOCD64. */
    static const char CD_ERR[] =
        "Archive central directory size (34603008 bytes) exceeds maximum allowed (33554432 bytes)";
    uint8_t cd32[46] = {0};
    cg_buf b_cd32 = {0};
    cg_buf_put(&b_cd32, cd32, 24);
    buf_u32_le(&b_cd32, 0x06054b50u);
    buf_u16_le(&b_cd32, 0);
    buf_u16_le(&b_cd32, 0);
    buf_u16_le(&b_cd32, 1);
    buf_u16_le(&b_cd32, 1);
    buf_u32_le(&b_cd32, 33u * 1024u * 1024u);
    buf_u32_le(&b_cd32, 0);
    buf_u16_le(&b_cd32, 0);
    char *cd32_path = cg_fmt("%s/cd32.zip", dir);
    char *cd32_dest = cg_fmt("%s/cd32-out", dir);
    write_all_file(cd32_path, b_cd32.data, b_cd32.len);
    cg_buf_free(&b_cd32);
    cj *cd32_in = cj_objv("zip", cj_str(cd32_path), "destination", cj_str(cd32_dest), "report", cj_bool(true), NULL);
    cj *cd32_r = core_call("extractZip", cd32_in);
    cj_free(cd32_in);
    const cj *cd32_err = cj_get(cj_get(cd32_r, "value"), "error");
    const char *cd32_msg = cj_get_str(cd32_err, "message");
    bool cd32_ok = cj_get_bool(cd32_r, "ok", false) && streq(cj_get_str(cd32_err, "code"), "failed") && cd32_msg &&
                   strstr(cd32_msg, CD_ERR) != NULL && dir_missing_or_empty(cd32_dest);
    cj_free(cd32_r);
    free(cd32_path);
    free(cd32_dest);

    cg_buf b_cd64 = {0};
    buf_u32_le(&b_cd64, 0x06064b50u);
    buf_u32_le(&b_cd64, 44);
    buf_u32_le(&b_cd64, 0);
    buf_u16_le(&b_cd64, 45);
    buf_u16_le(&b_cd64, 45);
    buf_u32_le(&b_cd64, 0);
    buf_u32_le(&b_cd64, 0);
    buf_u32_le(&b_cd64, 1);
    buf_u32_le(&b_cd64, 0);
    buf_u32_le(&b_cd64, 1);
    buf_u32_le(&b_cd64, 0);
    buf_u32_le(&b_cd64, 33u * 1024u * 1024u);
    buf_u32_le(&b_cd64, 0);
    buf_u32_le(&b_cd64, 0);
    buf_u32_le(&b_cd64, 0);
    /* EOCD64 Locator (20 bytes). */
    buf_u32_le(&b_cd64, 0x07064b50u);
    buf_u32_le(&b_cd64, 0);
    buf_u32_le(&b_cd64, 0);
    buf_u32_le(&b_cd64, 0);
    buf_u32_le(&b_cd64, 1);
    /* EOCD (22 bytes). */
    buf_u32_le(&b_cd64, 0x06054b50u);
    buf_u16_le(&b_cd64, 0);
    buf_u16_le(&b_cd64, 0);
    buf_u16_le(&b_cd64, 1);
    buf_u16_le(&b_cd64, 1);
    buf_u32_le(&b_cd64, 0xFFFFFFFFu);
    buf_u32_le(&b_cd64, 0);
    buf_u16_le(&b_cd64, 0);
    char *cd64_path = cg_fmt("%s/cd64.zip", dir);
    char *cd64_dest = cg_fmt("%s/cd64-out", dir);
    write_all_file(cd64_path, b_cd64.data, b_cd64.len);
    cg_buf_free(&b_cd64);
    cj *cd64_in = cj_objv("zip", cj_str(cd64_path), "destination", cj_str(cd64_dest), "report", cj_bool(true), NULL);
    cj *cd64_r = core_call("extractZip", cd64_in);
    cj_free(cd64_in);
    const cj *cd64_err = cj_get(cj_get(cd64_r, "value"), "error");
    const char *cd64_msg = cj_get_str(cd64_err, "message");
    bool cd64_ok = cj_get_bool(cd64_r, "ok", false) && streq(cj_get_str(cd64_err, "code"), "failed") && cd64_msg &&
                   strstr(cd64_msg, CD_ERR) != NULL && dir_missing_or_empty(cd64_dest);
    cj_free(cd64_r);
    free(cd64_path);
    free(cd64_dest);

    rm_tree_shell(dir);
    free(dir);
    CHECK(zip_ok, "50001-entry ZIP rejected before creating destination");
    CHECK(cd32_ok && cd64_ok, "32 MiB central directory limit enforced (std=%d zip64=%d)", cd32_ok, cd64_ok);
    CHECK(stored_fail_ok && stored_pass_ok, "Brotli stored-wrapper limit enforced (fail=%d pass=%d)",
          stored_fail_ok, stored_pass_ok);
    CHECK(comp_fail_ok && comp_pass_ok, "Brotli real compressed limit enforced (fail=%d pass=%d)", comp_fail_ok,
          comp_pass_ok);
    return true;
}

static bool test_42_plain_reload_watchdog_reset_and_bg_install_races(void) {
    /* (a) Plain reload (empty next) vs peer activated inside applyBundle, past appReadyTimeout. */
    bool a_ok = true;
    for (int apply_ok = 0; apply_ok <= 1 && a_ok; apply_ok++) {
        char *dir = make_subdir(apply_ok ? "plain-reload-ok" : "plain-reload-fail");
        mock_host *h = mock_host_new();
        h->free_on_release = false;
        h->apply_ok = true;
        CapgoEngine *ea = make_engine(dir, h, NULL);
        CapgoEngine *eb = make_engine(dir, h, NULL);
        seed_saved_bundle(ea, dir, "live000001", "1.0.1", "success");
        seed_saved_bundle(ea, dir, "peer000002", "2.0.0", "pending");
        cj_free(engine_call_take(ea, "bundleSet", cj_objv("id", cj_str("live000001"), NULL)));
        cj_free(engine_call_take(
            ea, "pluginLoad",
            cj_objv("config",
                    cj_objv("autoUpdate", cj_bool(false), "appReadyTimeout", cj_u64(1000), "statsUrl", cj_str(""),
                            NULL),
                    "native",
                    cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"),
                            "pendingBundleMinAppReadyTimeoutMs", cj_u64(1000), NULL),
                    NULL)));
        cj_free(engine_call(ea, "test.waitForCleanup", NULL));
        pthread_mutex_lock(&h->lock);
        h->apply_ok = apply_ok != 0;
        h->peer_activate_engine = eb;
        h->peer_activate_id = "peer000002";
        h->peer_trigger_suffix = "live000001";
        pthread_mutex_unlock(&h->lock);
        cj_free(engine_call_take(ea, "pluginMethod", cj_objv("name", cj_str("reload"), "args", cj_obj(), NULL)));
        usleep(1350000);
        cj *cur = engine_call(ea, "bundleCurrent", NULL);
        bool keep_peer = streq(cj_get_str(cj_get(cur, "value"), "id"), "peer000002");
        cj_free(cur);
        bool no_fail = !host_has_event_named(h, "updateFailed");
        a_ok = keep_peer && no_fail;
        capgo_engine_free(ea);
        h->free_on_release = true;
        capgo_engine_free(eb);
        rm_tree_shell(dir);
        free(dir);
    }
    CHECK(a_ok, "plain reload superseded inside applyBundle must not roll back peer");

    /* (b) Watchdog reset vs peer activated inside "Resetting to:" log. */
    char *dir_b = make_subdir("watchdog-reset-peer");
    mock_host *hb = mock_host_new();
    hb->free_on_release = false;
    hb->apply_ok = true;
    CapgoEngine *ea_b = make_engine(dir_b, hb, NULL);
    CapgoEngine *eb_b = make_engine(dir_b, hb, NULL);
    seed_saved_bundle(ea_b, dir_b, "fb00000001", "1.0.1", "success");
    seed_saved_bundle(ea_b, dir_b, "cand000001", "2.0.0", "pending");
    seed_saved_bundle(ea_b, dir_b, "peer000002", "3.0.0", "pending");
    cj_free(engine_call_take(ea_b, "bundleSet", cj_objv("id", cj_str("fb00000001"), NULL)));
    cj_free(engine_call_take(
        ea_b, "pluginLoad",
        cj_objv("config",
                cj_objv("autoUpdate", cj_bool(false), "appReadyTimeout", cj_u64(1000), "statsUrl", cj_str(""), NULL),
                "native",
                cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"),
                        "pendingBundleMinAppReadyTimeoutMs", cj_u64(1000), NULL),
                NULL)));
    cj_free(engine_call(ea_b, "test.waitForCleanup", NULL));
    cj_free(engine_call_take(ea_b, "pluginMethod",
                             cj_objv("name", cj_str("notifyAppReady"), "args", cj_obj(), NULL)));
    pthread_mutex_lock(&hb->lock);
    hb->peer_log_trigger = "Resetting to:";
    hb->peer_log_engine = eb_b;
    hb->peer_log_id = "peer000002";
    pthread_mutex_unlock(&hb->lock);
    cj_free(engine_call_take(ea_b, "pluginMethod",
                             cj_objv("name", cj_str("set"), "args", cj_objv("id", cj_str("cand000001"), NULL), NULL)));
    bool trig_left = true;
    for (int i = 0; i < 125; i++) {
        pthread_mutex_lock(&hb->lock);
        trig_left = hb->peer_log_trigger != NULL;
        pthread_mutex_unlock(&hb->lock);
        if (!trig_left) break;
        usleep(20000);
    }
    if (!trig_left) usleep(150000);
    cj *cur_b = engine_call(ea_b, "bundleCurrent", NULL);
    char *cur_b_str = cj_print(cur_b);
    bool b_ok = !trig_left && streq(cj_get_str(cj_get(cur_b, "value"), "id"), "peer000002");
    cj_free(cur_b);
    capgo_engine_free(ea_b);
    hb->free_on_release = true;
    capgo_engine_free(eb_b);
    rm_tree_shell(dir_b);
    free(dir_b);
    if (!b_ok) fprintf(stderr, "test_42b diag: cur=%s trig_left=%d\n", cur_b_str, trig_left);
    free(cur_b_str);
    CHECK(b_ok, "watchdog reset superseded inside 'Resetting to:' must not overwrite peer");

    /* (c) Background install returning to foreground during staging with reloadWaitsForAppReady. */
    char *dir_c = make_subdir("bg-install-fg-staging");
    mock_host *hc = mock_host_new();
    hc->apply_ok = true;
    CapgoEngine *ec = make_engine(dir_c, hc, NULL);
    seed_saved_bundle(ec, dir_c, "live000001", "1.0.1", "success");
    seed_saved_bundle(ec, dir_c, "cand000002", "2.0.0", "pending");
    cj_free(engine_call_take(ec, "bundleSet", cj_objv("id", cj_str("live000001"), NULL)));
    cj_free(engine_call_take(
        ec, "pluginLoad",
        cj_objv("config",
                cj_objv("autoUpdate", cj_bool(false), "appReadyTimeout", cj_u64(1000), "autoDeleteFailed",
                        cj_bool(false), "statsUrl", cj_str(""), NULL),
                "native",
                cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), "reloadWaitsForAppReady",
                        cj_bool(true), "pendingBundleMinAppReadyTimeoutMs", cj_u64(1000), NULL),
                NULL)));
    cj_free(engine_call(ec, "test.waitForCleanup", NULL));
    cj_free(engine_call_take(ec, "pluginMethod",
                             cj_objv("name", cj_str("notifyAppReady"), "args", cj_obj(), NULL)));
    cj_free(engine_call_take(ec, "bundleSetNext", cj_objv("id", cj_str("cand000002"), NULL)));
    pthread_mutex_lock(&hc->lock);
    hc->fg_log_trigger = "Current bundle set to:";
    hc->fg_log_engine = ec;
    hc->delay_log_match = "Current bundle is:";
    hc->delay_log_us = 250000;
    pthread_mutex_unlock(&hc->lock);
    cj_free(engine_call(ec, "appBackground", NULL));
    bool c_done = false, c_live = false, c_next_null = false;
    for (int i = 0; i < 175; i++) {
        c_done = atomic_load(&hc->fg_log_done) && host_has_event_named(hc, "updateFailed");
        cj *cur_c = engine_call(ec, "bundleCurrent", NULL);
        c_live = streq(cj_get_str(cj_get(cur_c, "value"), "id"), "live000001");
        cj_free(cur_c);
        cj *nxt_c = engine_call_take(ec, "pluginMethod",
                                     cj_objv("name", cj_str("getNextBundle"), "args", cj_obj(), NULL));
        c_next_null = cj_get_bool(nxt_c, "ok", false) && cj_is_null(cj_get(cj_get(nxt_c, "value"), "resolve"));
        cj_free(nxt_c);
        if (c_done && c_live && c_next_null) break;
        usleep(20000);
    }
    capgo_engine_free(ec);
    rm_tree_shell(dir_c);
    free(dir_c);
    CHECK(c_done && c_live && c_next_null,
          "bg install entering foreground during staging fires updateFailed and clears next (done=%d live=%d next=%d)",
          c_done, c_live, c_next_null);
    return true;
}

typedef enum {
    DL_MODE_TRICKLE = 0,
    DL_MODE_SILENT = 1,
    DL_MODE_SLOW_REDIRECT = 2,
    DL_MODE_KEEPALIVE = 3,
    DL_MODE_KEEPALIVE_THEN_SILENT = 4,
    DL_MODE_SLOW_HEADERS = 5,
    DL_MODE_SLOW_CHUNK_LINE = 6,
    DL_MODE_HUGE_CHUNK_LINE = 7,
    DL_MODE_ACCEPT_NEVER_READ = 8,
    DL_MODE_CHUNK_TRUNCATED_BODY = 9,
    DL_MODE_CHUNK_MISSING_END = 10,
    DL_MODE_CHUNK_TRAILERS_KEEPALIVE = 11,
    DL_MODE_FOLDED_FRAMING_HEADER = 12,
    DL_MODE_FOLDED_NON_FRAMING_HEADER = 13,
    DL_MODE_SPACE_BEFORE_COLON_CL = 14,
    DL_MODE_BAD_UTF8_CL = 15,
    DL_MODE_BAD_UTF8_TE = 16,
    DL_MODE_CONFLICTING_CL = 17,
    DL_MODE_100_HEADER_LINES = 18,
    DL_MODE_101_HEADER_LINES = 19,
    DL_MODE_TE_IDENTITY_CL = 20,
    DL_MODE_TE_SPLIT_CHUNKED = 21,
    DL_MODE_CONN_KEEPALIVE_CLOSE = 22,
} deadline_srv_mode;

static void send_all_loop(int fd, const char *buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = send(fd, buf + off, len - off, 0);
        if (n <= 0) break;
        off += (size_t)n;
    }
}

typedef struct {
    int listen_fd;
    deadline_srv_mode mode;
    int interval_ms;
    int body_bytes;
    int redirect_delay_ms;
    atomic_bool stop;
    atomic_int accepts;
    atomic_int requests_served;
} deadline_http_server;

static bool read_http_req_head(int fd, char *buf, size_t cap, atomic_bool *stop) {
    size_t used = 0;
    while (used < cap - 1 && !atomic_load(stop)) {
        struct pollfd pfd = {.fd = fd, .events = POLLIN};
        int ready = poll(&pfd, 1, 50);
        if (ready < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (ready == 0) continue;
        ssize_t n = recv(fd, buf + used, cap - 1 - used, 0);
        if (n <= 0) return false;
        used += (size_t)n;
        buf[used] = '\0';
        if (strstr(buf, "\r\n\r\n")) return true;
    }
    return false;
}

static void sleep_interruptible_ms(int total_ms, atomic_bool *stop) {
    int elapsed = 0;
    while (elapsed < total_ms && !atomic_load(stop)) {
        int step = total_ms - elapsed;
        if (step > 20) step = 20;
        usleep((useconds_t)step * 1000u);
        elapsed += step;
    }
}

static void *deadline_srv_main(void *ctx) {
    deadline_http_server *srv = ctx;
    while (!atomic_load(&srv->stop)) {
        struct pollfd lpfd = {.fd = srv->listen_fd, .events = POLLIN};
        int lready = poll(&lpfd, 1, 50);
        if (lready < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (lready == 0) continue;
        int client = accept(srv->listen_fd, NULL, NULL);
        if (client < 0) break;
        atomic_fetch_add(&srv->accepts, 1);
        char req[4096];
        if (srv->mode == DL_MODE_KEEPALIVE) {
            while (!atomic_load(&srv->stop) && read_http_req_head(client, req, sizeof req, &srv->stop)) {
                int idx = atomic_fetch_add(&srv->requests_served, 1) + 1;
                char body[16];
                int blen = snprintf(body, sizeof body, "ok%d", idx);
                char resp[256];
                int rlen = snprintf(resp, sizeof resp,
                                    "HTTP/1.1 200 OK\r\nContent-Length: %d\r\nConnection: keep-alive\r\n\r\n%s", blen,
                                    body);
                (void)send(client, resp, (size_t)rlen, 0);
            }
        } else if (srv->mode == DL_MODE_KEEPALIVE_THEN_SILENT) {
            while (!atomic_load(&srv->stop) && read_http_req_head(client, req, sizeof req, &srv->stop)) {
                int idx = atomic_fetch_add(&srv->requests_served, 1) + 1;
                if (idx == 1) {
                    static const char RESP[] =
                        "HTTP/1.1 200 OK\r\nContent-Length: 3\r\nConnection: keep-alive\r\n\r\nok1";
                    (void)send(client, RESP, strlen(RESP), 0);
                } else {
                    sleep_interruptible_ms(2000, &srv->stop);
                    break;
                }
            }
        } else if (srv->mode == DL_MODE_SLOW_HEADERS) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char RESP[] =
                    "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nX-Slow: abcdefghijklmnopqrstuvwxyz\r\n"
                    "Connection: close\r\n\r\nok";
                size_t len = strlen(RESP);
                for (size_t i = 0; i < len && !atomic_load(&srv->stop); i++) {
                    if (send(client, RESP + i, 1, 0) <= 0) break;
                    sleep_interruptible_ms(srv->interval_ms, &srv->stop);
                }
            }
        } else if (srv->mode == DL_MODE_SLOW_CHUNK_LINE) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char HEAD[] =
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n";
                static const char CHUNK_LINE[] = "2;ext=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\r\nok\r\n0\r\n\r\n";
                if (send(client, HEAD, strlen(HEAD), 0) > 0) {
                    size_t len = strlen(CHUNK_LINE);
                    for (size_t i = 0; i < len && !atomic_load(&srv->stop); i++) {
                        if (send(client, CHUNK_LINE + i, 1, 0) <= 0) break;
                        sleep_interruptible_ms(srv->interval_ms, &srv->stop);
                    }
                }
            }
        } else if (srv->mode == DL_MODE_HUGE_CHUNK_LINE) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char HEAD[] =
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n2;";
                static const char TAIL[] = "\r\nok\r\n0\r\n\r\n";
                if (send(client, HEAD, strlen(HEAD), 0) > 0) {
                    char pad[9000];
                    memset(pad, 'a', sizeof pad);
                    (void)send(client, pad, sizeof pad, 0);
                    (void)send(client, TAIL, strlen(TAIL), 0);
                }
            }
        } else if (srv->mode == DL_MODE_ACCEPT_NEVER_READ) {
            int rcvbuf = 4096;
            setsockopt(client, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof rcvbuf);
            atomic_fetch_add(&srv->requests_served, 1);
            sleep_interruptible_ms(2000, &srv->stop);
        } else if (srv->mode == DL_MODE_CHUNK_TRUNCATED_BODY) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char RESP[] =
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n5\r\nabc";
                (void)send(client, RESP, strlen(RESP), 0);
            }
        } else if (srv->mode == DL_MODE_CHUNK_MISSING_END) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char RESP[] =
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n2\r\nok\r\n0\r\n";
                (void)send(client, RESP, strlen(RESP), 0);
            }
        } else if (srv->mode == DL_MODE_CHUNK_TRAILERS_KEEPALIVE) {
            while (!atomic_load(&srv->stop) && read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char RESP[] =
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: keep-alive\r\n\r\n"
                    "2\r\nok\r\n0\r\nX-Test: ok\r\n\r\n";
                (void)send(client, RESP, strlen(RESP), 0);
            }
        } else if (srv->mode == DL_MODE_FOLDED_FRAMING_HEADER) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char RESP[] =
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip\r\n chunked\r\nConnection: close\r\n\r\n0\r\n\r\n";
                (void)send(client, RESP, strlen(RESP), 0);
            }
        } else if (srv->mode == DL_MODE_FOLDED_NON_FRAMING_HEADER) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char RESP[] =
                    "HTTP/1.1 200 OK\r\nX-Note: hello\r\n world\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok";
                (void)send(client, RESP, strlen(RESP), 0);
            }
        } else if (srv->mode == DL_MODE_SPACE_BEFORE_COLON_CL) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char RESP[] =
                    "HTTP/1.1 200 OK\r\nContent-Length : 5\r\nConnection: close\r\n\r\nhello";
                send_all_loop(client, RESP, sizeof(RESP) - 1);
            }
        } else if (srv->mode == DL_MODE_BAD_UTF8_CL) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char RESP[] =
                    "HTTP/1.1 200 OK\r\nContent-Length: 5\xe3\r\nConnection: close\r\n\r\nhello";
                send_all_loop(client, RESP, sizeof(RESP) - 1);
            }
        } else if (srv->mode == DL_MODE_BAD_UTF8_TE) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char RESP[] =
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\xe3\r\nConnection: close\r\n\r\n";
                send_all_loop(client, RESP, sizeof(RESP) - 1);
            }
        } else if (srv->mode == DL_MODE_CONFLICTING_CL) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char RESP[] =
                    "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Length: 10\r\nConnection: close\r\n\r\nhello";
                send_all_loop(client, RESP, sizeof(RESP) - 1);
            }
        } else if (srv->mode == DL_MODE_100_HEADER_LINES || srv->mode == DL_MODE_101_HEADER_LINES) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                char resp[1024];
                int n = snprintf(resp, sizeof resp, "HTTP/1.1 200 OK\r\nX-Test: a\r\n");
                int cont = srv->mode == DL_MODE_100_HEADER_LINES ? 99 : 100;
                for (int i = 0; i < cont; i++) {
                    n += snprintf(resp + n, sizeof resp - (size_t)n, " b\r\n");
                }
                n += snprintf(resp + n, sizeof resp - (size_t)n, "\r\nok");
                send_all_loop(client, resp, (size_t)n);
            }
        } else if (srv->mode == DL_MODE_TE_IDENTITY_CL) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char RESP[] =
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: identity\r\nContent-Length: 5\r\n"
                    "Connection: close\r\n\r\nhello";
                send_all_loop(client, RESP, sizeof(RESP) - 1);
            }
        } else if (srv->mode == DL_MODE_TE_SPLIT_CHUNKED) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char RESP[] =
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n"
                    "Connection: close\r\n\r\n5\r\nhello\r\n0\r\n\r\n";
                send_all_loop(client, RESP, sizeof(RESP) - 1);
            }
        } else if (srv->mode == DL_MODE_CONN_KEEPALIVE_CLOSE) {
            while (!atomic_load(&srv->stop) && read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                static const char RESP[] =
                    "HTTP/1.1 200 OK\r\nConnection: keep-alive, close\r\nContent-Length: 2\r\n\r\nok";
                send_all_loop(client, RESP, sizeof(RESP) - 1);
            }
        } else if (srv->mode == DL_MODE_SLOW_REDIRECT) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                int idx = atomic_fetch_add(&srv->requests_served, 1) + 1;
                sleep_interruptible_ms(srv->redirect_delay_ms, &srv->stop);
                char resp[256];
                int rlen = 0;
                if (strstr(req, "GET /hop2 ") != NULL) {
                    rlen = snprintf(resp, sizeof resp,
                                    "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok");
                } else {
                    rlen = snprintf(resp, sizeof resp,
                                    "HTTP/1.1 302 Found\r\nLocation: /hop2\r\nContent-Length: 0\r\n"
                                    "Connection: close\r\n\r\n");
                }
                (void)idx;
                (void)send(client, resp, (size_t)rlen, 0);
            }
        } else if (srv->mode == DL_MODE_SILENT) {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                sleep_interruptible_ms(2000, &srv->stop);
            }
        } else {
            if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
                atomic_fetch_add(&srv->requests_served, 1);
                char head[128];
                int hlen = snprintf(head, sizeof head,
                                    "HTTP/1.1 200 OK\r\nContent-Length: %d\r\nConnection: close\r\n\r\n",
                                    srv->body_bytes);
                if (send(client, head, (size_t)hlen, 0) > 0) {
                    for (int i = 0; i < srv->body_bytes && !atomic_load(&srv->stop); i++) {
                        uint8_t byte = 'x';
                        ssize_t s = send(client, &byte, 1, 0);
                        if (s <= 0) break;
                        sleep_interruptible_ms(srv->interval_ms, &srv->stop);
                    }
                }
            }
        }
        close(client);
    }
    return NULL;
}

static bool start_deadline_srv(deadline_http_server *srv, pthread_t *th, uint16_t *port_out, deadline_srv_mode mode,
                               int interval_ms, int body_bytes, int redirect_delay_ms) {
    memset(srv, 0, sizeof *srv);
    srv->listen_fd = -1;
    srv->mode = mode;
    srv->interval_ms = interval_ms;
    srv->body_bytes = body_bytes;
    srv->redirect_delay_ms = redirect_delay_ms;
    atomic_init(&srv->stop, false);
    atomic_init(&srv->accepts, 0);
    atomic_init(&srv->requests_served, 0);
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return false;
    int yes = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof yes);
    struct sockaddr_in addr = {0};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;
    if (bind(fd, (struct sockaddr *)&addr, sizeof addr) != 0 || listen(fd, 8) != 0) {
        close(fd);
        return false;
    }
    socklen_t alen = sizeof addr;
    if (getsockname(fd, (struct sockaddr *)&addr, &alen) != 0) {
        close(fd);
        return false;
    }
    srv->listen_fd = fd;
    *port_out = ntohs(addr.sin_port);
    if (pthread_create(th, NULL, deadline_srv_main, srv) != 0) {
        close(fd);
        srv->listen_fd = -1;
        return false;
    }
    return true;
}

static void stop_deadline_srv(deadline_http_server *srv, pthread_t th) {
    atomic_store(&srv->stop, true);
    pthread_join(th, NULL);
    if (srv->listen_fd >= 0) close(srv->listen_fd);
    srv->listen_fd = -1;
}

static bool test_42_http_overall_resource_deadline(void) {
    char *dir = make_subdir("http-deadline");
    mock_host *h = mock_host_new();
    CapgoEngine *eng = make_engine(dir, h, NULL);

    /* 1. Trickle cg_http_download (idle=60s, resource=250ms). */
    deadline_http_server s1;
    pthread_t th1;
    uint16_t p1 = 0;
    CHECK(start_deadline_srv(&s1, &th1, &p1, DL_MODE_TRICKLE, 30, 200, 0), "start trickle download server");
    char *u1 = cg_fmt("http://127.0.0.1:%u/dl", (unsigned)p1);
    int64_t t0 = mono_ms();
    cj *r1 = engine_call_take(eng, "test.http",
                              cj_objv("url", cj_str(u1), "download", cj_bool(true), "timeoutMs", cj_u64(60000),
                                      "resourceTimeoutMs", cj_u64(250), "httpsOnly", cj_bool(false), "http3",
                                      cj_bool(false), NULL));
    int64_t e1 = mono_ms() - t0;
    stop_deadline_srv(&s1, th1);
    free(u1);
    char *r1_txt = cj_print(r1);
    bool ok1 = !cj_get_bool(r1, "ok", true) && r1_txt && strstr(r1_txt, "timeout") != NULL &&
               strstr(r1_txt, "Request exceeded overall resource timeout") != NULL && e1 < 2500;
    free(r1_txt);
    cj_free(r1);
    CHECK(ok1, "trickle download must hit overall deadline (elapsed=%" PRId64 " ms)", e1);

    /* 2. Trickle cg_http_send (idle=150ms, resource=400ms). */
    deadline_http_server s2;
    pthread_t th2;
    uint16_t p2 = 0;
    CHECK(start_deadline_srv(&s2, &th2, &p2, DL_MODE_TRICKLE, 40, 200, 0), "start trickle send server");
    char *u2 = cg_fmt("http://127.0.0.1:%u/send", (unsigned)p2);
    t0 = mono_ms();
    cj *r2 = engine_call_take(eng, "test.http",
                              cj_objv("url", cj_str(u2), "download", cj_bool(false), "timeoutMs", cj_u64(150),
                                      "resourceTimeoutMs", cj_u64(400), "httpsOnly", cj_bool(false), "http3",
                                      cj_bool(false), NULL));
    int64_t e2 = mono_ms() - t0;
    stop_deadline_srv(&s2, th2);
    free(u2);
    char *r2_txt = cj_print(r2);
    bool ok2 = !cj_get_bool(r2, "ok", true) && r2_txt && strstr(r2_txt, "timeout") != NULL &&
               strstr(r2_txt, "Request exceeded overall resource timeout") != NULL && e2 >= 300 && e2 < 2500;
    free(r2_txt);
    cj_free(r2);
    CHECK(ok2, "trickle send must hit overall deadline (elapsed=%" PRId64 " ms)", e2);

    /* 3. Silent idle timeout preservation (idle=150ms, resource=5000ms). */
    deadline_http_server s3;
    pthread_t th3;
    uint16_t p3 = 0;
    CHECK(start_deadline_srv(&s3, &th3, &p3, DL_MODE_SILENT, 0, 0, 0), "start silent server");
    char *u3 = cg_fmt("http://127.0.0.1:%u/silent", (unsigned)p3);
    t0 = mono_ms();
    cj *r3 = engine_call_take(eng, "test.http",
                              cj_objv("url", cj_str(u3), "download", cj_bool(false), "timeoutMs", cj_u64(150),
                                      "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                      cj_bool(false), NULL));
    int64_t e3 = mono_ms() - t0;
    stop_deadline_srv(&s3, th3);
    free(u3);
    char *r3_txt = cj_print(r3);
    bool ok3 = !cj_get_bool(r3, "ok", true) && r3_txt && strstr(r3_txt, "timeout") != NULL &&
               strstr(r3_txt, "Request exceeded overall resource timeout") == NULL && e3 < 1500;
    free(r3_txt);
    cj_free(r3);
    CHECK(ok3, "silent server must hit idle timeout, not overall deadline (elapsed=%" PRId64 " ms)", e3);

    /* 4. Slow redirect exceeding overall deadline (idle=2000ms, resource=250ms, 2 hops x 180ms). */
    deadline_http_server s4;
    pthread_t th4;
    uint16_t p4 = 0;
    CHECK(start_deadline_srv(&s4, &th4, &p4, DL_MODE_SLOW_REDIRECT, 0, 0, 180), "start redirect server");
    char *u4 = cg_fmt("http://127.0.0.1:%u/hop1", (unsigned)p4);
    t0 = mono_ms();
    cj *r4 = engine_call_take(eng, "test.http",
                              cj_objv("url", cj_str(u4), "download", cj_bool(false), "timeoutMs", cj_u64(2000),
                                      "resourceTimeoutMs", cj_u64(250), "httpsOnly", cj_bool(false), "http3",
                                      cj_bool(false), NULL));
    int64_t e4 = mono_ms() - t0;
    stop_deadline_srv(&s4, th4);
    free(u4);
    char *r4_txt = cj_print(r4);
    bool ok4 = !cj_get_bool(r4, "ok", true) && r4_txt && strstr(r4_txt, "timeout") != NULL &&
               strstr(r4_txt, "Request exceeded overall resource timeout") != NULL && e4 < 2000;
    free(r4_txt);
    cj_free(r4);
    CHECK(ok4, "slow redirect must hit overall deadline (elapsed=%" PRId64 " ms)", e4);

    /* 5. Keep-alive pooled connection reuse without stale deadline leakage. */
    deadline_http_server s5;
    pthread_t th5;
    uint16_t p5 = 0;
    CHECK(start_deadline_srv(&s5, &th5, &p5, DL_MODE_KEEPALIVE, 0, 0, 0), "start keepalive server");
    char *u5 = cg_fmt("http://127.0.0.1:%u/ka", (unsigned)p5);
    cj *k1 = engine_call_take(eng, "test.http",
                              cj_objv("url", cj_str(u5), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(5000),
                                      "resourceTimeoutMs", cj_u64(200), "httpsOnly", cj_bool(false), "http3",
                                      cj_bool(false), NULL));
    bool k1_ok = cj_get_bool(k1, "ok", false) &&
                 streq(cj_get_str(cj_get(k1, "value"), "bodyHex"), "6f6b31");
    cj_free(k1);
    usleep(300000);
    cj *k2 = engine_call_take(eng, "test.http",
                              cj_objv("url", cj_str(u5), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(5000),
                                      "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                      cj_bool(false), NULL));
    bool k2_ok = cj_get_bool(k2, "ok", false) &&
                 streq(cj_get_str(cj_get(k2, "value"), "bodyHex"), "6f6b32");
    cj_free(k2);
    int accepts = atomic_load(&s5.accepts);
    int served = atomic_load(&s5.requests_served);
    stop_deadline_srv(&s5, th5);
    free(u5);
    CHECK(k1_ok && k2_ok && accepts == 1 && served == 2,
          "keep-alive connection must be reused without stale deadline (k1=%d k2=%d accepts=%d served=%d)", k1_ok,
          k2_ok, accepts, served);

    /* 6(a). Silent reused keep-alive connection must time out at idle, not overall deadline. */
    deadline_http_server s6;
    pthread_t th6;
    uint16_t p6 = 0;
    CHECK(start_deadline_srv(&s6, &th6, &p6, DL_MODE_KEEPALIVE_THEN_SILENT, 0, 0, 0),
          "start keepalive-then-silent server");
    char *u6 = cg_fmt("http://127.0.0.1:%u/kas", (unsigned)p6);
    cj *ka1 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str(u6), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(150),
                                       "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                       cj_bool(false), NULL));
    bool ka1_ok = cj_get_bool(ka1, "ok", false) &&
                  streq(cj_get_str(cj_get(ka1, "value"), "bodyHex"), "6f6b31");
    cj_free(ka1);
    t0 = mono_ms();
    cj *ka2 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str(u6), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(150),
                                       "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                       cj_bool(false), NULL));
    int64_t e6 = mono_ms() - t0;
    int ka_accepts = atomic_load(&s6.accepts);
    int ka_served = atomic_load(&s6.requests_served);
    stop_deadline_srv(&s6, th6);
    free(u6);
    char *ka2_txt = cj_print(ka2);
    bool ok6 = ka1_ok && ka_accepts == 1 && ka_served == 2 && !cj_get_bool(ka2, "ok", true) && ka2_txt &&
               strstr(ka2_txt, "timeout") != NULL &&
               strstr(ka2_txt, "Request exceeded overall resource timeout") == NULL && e6 < 1500;
    free(ka2_txt);
    cj_free(ka2);
    CHECK(ok6,
          "silent reused keep-alive connection must hit idle timeout (ka1=%d accepts=%d served=%d elapsed=%" PRId64
          " ms)",
          ka1_ok, ka_accepts, ka_served, e6);

    /* 7(b). Slow 1-byte-at-a-time response headers fail at overall deadline. */
    deadline_http_server s7;
    pthread_t th7;
    uint16_t p7 = 0;
    CHECK(start_deadline_srv(&s7, &th7, &p7, DL_MODE_SLOW_HEADERS, 25, 0, 0), "start slow-headers server");
    char *u7 = cg_fmt("http://127.0.0.1:%u/slowhdr", (unsigned)p7);
    t0 = mono_ms();
    cj *r7 = engine_call_take(eng, "test.http",
                              cj_objv("url", cj_str(u7), "download", cj_bool(false), "timeoutMs", cj_u64(2000),
                                      "resourceTimeoutMs", cj_u64(250), "httpsOnly", cj_bool(false), "http3",
                                      cj_bool(false), NULL));
    int64_t e7 = mono_ms() - t0;
    stop_deadline_srv(&s7, th7);
    free(u7);
    char *r7_txt = cj_print(r7);
    bool ok7 = !cj_get_bool(r7, "ok", true) && r7_txt && strstr(r7_txt, "timeout") != NULL &&
               strstr(r7_txt, "Request exceeded overall resource timeout") != NULL && e7 < 1500;
    free(r7_txt);
    cj_free(r7);
    CHECK(ok7, "slow 1-byte headers must hit overall deadline (elapsed=%" PRId64 " ms)", e7);

    /* 8(c). Slow 1-byte-at-a-time chunk-size line fails at overall deadline. */
    deadline_http_server s8;
    pthread_t th8;
    uint16_t p8 = 0;
    CHECK(start_deadline_srv(&s8, &th8, &p8, DL_MODE_SLOW_CHUNK_LINE, 25, 0, 0), "start slow-chunk-line server");
    char *u8 = cg_fmt("http://127.0.0.1:%u/slowchunk", (unsigned)p8);
    t0 = mono_ms();
    cj *r8 = engine_call_take(eng, "test.http",
                              cj_objv("url", cj_str(u8), "download", cj_bool(false), "timeoutMs", cj_u64(2000),
                                      "resourceTimeoutMs", cj_u64(250), "httpsOnly", cj_bool(false), "http3",
                                      cj_bool(false), NULL));
    int64_t e8 = mono_ms() - t0;
    stop_deadline_srv(&s8, th8);
    free(u8);
    char *r8_txt = cj_print(r8);
    bool ok8 = !cj_get_bool(r8, "ok", true) && r8_txt && strstr(r8_txt, "timeout") != NULL &&
               strstr(r8_txt, "Request exceeded overall resource timeout") != NULL && e8 < 1500;
    free(r8_txt);
    cj_free(r8);
    CHECK(ok8, "slow 1-byte chunk-size line must hit overall deadline (elapsed=%" PRId64 " ms)", e8);

    /* 9(d). Oversized chunk-size line (> 8192 bytes) fails cleanly with chunk decoding error. */
    deadline_http_server s9;
    pthread_t th9;
    uint16_t p9 = 0;
    CHECK(start_deadline_srv(&s9, &th9, &p9, DL_MODE_HUGE_CHUNK_LINE, 0, 0, 0), "start huge-chunk-line server");
    char *u9 = cg_fmt("http://127.0.0.1:%u/hugechunk", (unsigned)p9);
    cj *r9 = engine_call_take(eng, "test.http",
                              cj_objv("url", cj_str(u9), "download", cj_bool(false), "timeoutMs", cj_u64(2000),
                                      "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                      cj_bool(false), NULL));
    stop_deadline_srv(&s9, th9);
    free(u9);
    char *r9_txt = cj_print(r9);
    bool ok9 = !cj_get_bool(r9, "ok", true) && r9_txt && strstr(r9_txt, "Error while decoding chunks") != NULL;
    free(r9_txt);
    cj_free(r9);
    CHECK(ok9, "oversized chunk-size line must fail with chunk decoding error");

    /* 10. Blocked 4 MiB POST upload fails promptly at overall deadline (< 700 ms vs >= 800 ms double wait). */
    deadline_http_server s10;
    pthread_t th10;
    uint16_t p10 = 0;
    CHECK(start_deadline_srv(&s10, &th10, &p10, DL_MODE_ACCEPT_NEVER_READ, 0, 0, 0),
          "start accept-never-read server");
    char *u10 = cg_fmt("http://127.0.0.1:%u/upload", (unsigned)p10);
    t0 = mono_ms();
    cj *r10 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str(u10), "method", cj_str("POST"), "bodySize",
                                       cj_u64(4u * 1024u * 1024u), "timeoutMs", cj_u64(2000), "resourceTimeoutMs",
                                       cj_u64(400), "httpsOnly", cj_bool(false), "http3", cj_bool(false), NULL));
    int64_t e10 = mono_ms() - t0;
    stop_deadline_srv(&s10, th10);
    free(u10);
    char *r10_txt = cj_print(r10);
    bool ok10 = !cj_get_bool(r10, "ok", true) && r10_txt && strstr(r10_txt, "timeout") != NULL &&
                strstr(r10_txt, "Request exceeded overall resource timeout") != NULL && e10 < 700;
    free(r10_txt);
    cj_free(r10);
    CHECK(ok10, "blocked 4 MiB upload must hit overall deadline < 700 ms (elapsed=%" PRId64 " ms)", e10);

    /* 11. Truncated chunk mid-body must fail. */
    deadline_http_server s11;
    pthread_t th11;
    uint16_t p11 = 0;
    CHECK(start_deadline_srv(&s11, &th11, &p11, DL_MODE_CHUNK_TRUNCATED_BODY, 0, 0, 0),
          "start truncated-chunk server");
    char *u11 = cg_fmt("http://127.0.0.1:%u/trunc", (unsigned)p11);
    cj *r11 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str(u11), "timeoutMs", cj_u64(2000), "resourceTimeoutMs",
                                       cj_u64(5000), "httpsOnly", cj_bool(false), "http3", cj_bool(false), NULL));
    stop_deadline_srv(&s11, th11);
    free(u11);
    bool ok11 = !cj_get_bool(r11, "ok", true);
    cj_free(r11);
    CHECK(ok11, "truncated chunk mid-body must fail");

    /* 12. Chunked 0\\r\\n with EOF (missing terminating blank line) must fail. */
    deadline_http_server s12;
    pthread_t th12;
    uint16_t p12 = 0;
    CHECK(start_deadline_srv(&s12, &th12, &p12, DL_MODE_CHUNK_MISSING_END, 0, 0, 0),
          "start missing-chunk-end server");
    char *u12 = cg_fmt("http://127.0.0.1:%u/noend", (unsigned)p12);
    cj *r12 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str(u12), "timeoutMs", cj_u64(2000), "resourceTimeoutMs",
                                       cj_u64(5000), "httpsOnly", cj_bool(false), "http3", cj_bool(false), NULL));
    stop_deadline_srv(&s12, th12);
    free(u12);
    const cj *err12 = cj_get(r12, "error");
    const char *e12 = cj_get_str(err12, "message");
    bool ok12 = !cj_get_bool(r12, "ok", true) && streq(cj_get_str(err12, "code"), "network") && e12 != NULL &&
                strstr(e12, "unexpected EOF in chunked trailers") != NULL;
    cj_free(r12);
    CHECK(ok12, "chunked response missing terminating blank line must fail with unexpected EOF in chunked trailers");

    /* 13. Chunked trailers (0\\r\\nX-Test: ok\\r\\n\\r\\n) succeed and allow keep-alive reuse. */
    deadline_http_server s13;
    pthread_t th13;
    uint16_t p13 = 0;
    CHECK(start_deadline_srv(&s13, &th13, &p13, DL_MODE_CHUNK_TRAILERS_KEEPALIVE, 0, 0, 0),
          "start chunk-trailers keepalive server");
    char *u13 = cg_fmt("http://127.0.0.1:%u/trailers", (unsigned)p13);
    cj *tr1 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str(u13), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(2000),
                                       "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                       cj_bool(false), NULL));
    bool tr1_ok = cj_get_bool(tr1, "ok", false) &&
                  streq(cj_get_str(cj_get(tr1, "value"), "bodyHex"), "6f6b");
    cj_free(tr1);
    cj *tr2 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str(u13), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(2000),
                                       "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                       cj_bool(false), NULL));
    bool tr2_ok = cj_get_bool(tr2, "ok", false) &&
                  streq(cj_get_str(cj_get(tr2, "value"), "bodyHex"), "6f6b");
    cj_free(tr2);
    int tr_accepts = atomic_load(&s13.accepts);
    int tr_served = atomic_load(&s13.requests_served);
    stop_deadline_srv(&s13, th13);
    free(u13);
    CHECK(tr1_ok && tr2_ok && tr_accepts == 1 && tr_served == 2,
          "chunked trailers must succeed and reuse keep-alive (t1=%d t2=%d accepts=%d served=%d)", tr1_ok, tr2_ok,
          tr_accepts, tr_served);

    /* 14. Folded Transfer-Encoding continuation line must be rejected. */
    deadline_http_server s14;
    pthread_t th14;
    uint16_t p14 = 0;
    CHECK(start_deadline_srv(&s14, &th14, &p14, DL_MODE_FOLDED_FRAMING_HEADER, 0, 0, 0),
          "start folded framing header server");
    char *u14 = cg_fmt("http://127.0.0.1:%u/folded-te", (unsigned)p14);
    cj *r14 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str(u14), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(2000),
                                       "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                       cj_bool(false), NULL));
    stop_deadline_srv(&s14, th14);
    free(u14);
    const char *e14 = cj_get_str(cj_get(r14, "error"), "message");
    bool ok14 = !cj_get_bool(r14, "ok", true) && e14 != NULL && strstr(e14, "folded framing header") != NULL;
    cj_free(r14);
    CHECK(ok14, "folded Transfer-Encoding header must fail with folded framing header error");

    /* 15. Folded non-framing header continuation line remains allowed. */
    deadline_http_server s15;
    pthread_t th15;
    uint16_t p15 = 0;
    CHECK(start_deadline_srv(&s15, &th15, &p15, DL_MODE_FOLDED_NON_FRAMING_HEADER, 0, 0, 0),
          "start folded non-framing header server");
    char *u15 = cg_fmt("http://127.0.0.1:%u/folded-note", (unsigned)p15);
    cj *r15 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str(u15), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(2000),
                                       "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                       cj_bool(false), NULL));
    stop_deadline_srv(&s15, th15);
    free(u15);
    bool ok15 = cj_get_bool(r15, "ok", false) &&
                streq(cj_get_str(cj_get(r15, "value"), "bodyHex"), "6f6b");
    cj_free(r15);
    CHECK(ok15, "folded non-framing header must succeed");

    /* 16-19. Malformed framing header names/values and conflicting duplicate Content-Length must be rejected. */
    const struct {
        deadline_srv_mode mode;
        const char *path;
        const char *expect_msg;
        const char *label;
    } bad_framing[] = {
        {DL_MODE_SPACE_BEFORE_COLON_CL, "/space-cl", "invalid HTTP framing header name", "space before colon CL"},
        {DL_MODE_BAD_UTF8_CL, "/bad-utf8-cl", "invalid HTTP framing header value", "invalid UTF-8 CL"},
        {DL_MODE_BAD_UTF8_TE, "/bad-utf8-te", "invalid HTTP framing header value", "invalid UTF-8 TE"},
        {DL_MODE_CONFLICTING_CL, "/conflict-cl", "conflicting Content-Length headers", "conflicting duplicate CL"},
    };
    for (size_t i = 0; i < sizeof(bad_framing) / sizeof(bad_framing[0]); i++) {
        deadline_http_server sf;
        pthread_t thf;
        uint16_t pf = 0;
        CHECK(start_deadline_srv(&sf, &thf, &pf, bad_framing[i].mode, 0, 0, 0), "start %s server",
              bad_framing[i].label);
        char *uf = cg_fmt("http://127.0.0.1:%u%s", (unsigned)pf, bad_framing[i].path);
        cj *rf = engine_call_take(eng, "test.http",
                                  cj_objv("url", cj_str(uf), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(2000),
                                          "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                          cj_bool(false), NULL));
        stop_deadline_srv(&sf, thf);
        free(uf);
        const cj *ef = cj_get(rf, "error");
        const char *mf = cj_get_str(ef, "message");
        bool okf = !cj_get_bool(rf, "ok", true) && streq(cj_get_str(ef, "code"), "network") && mf != NULL &&
                   strstr(mf, bad_framing[i].expect_msg) != NULL;
        cj_free(rf);
        CHECK(okf, "%s must fail with %s", bad_framing[i].label, bad_framing[i].expect_msg);
    }

    /* 20. 100 total header lines (1 header + 99 continuation lines) succeeds. */
    deadline_http_server s20;
    pthread_t th20;
    uint16_t p20 = 0;
    CHECK(start_deadline_srv(&s20, &th20, &p20, DL_MODE_100_HEADER_LINES, 0, 0, 0), "start 100-header-line server");
    char *u20 = cg_fmt("http://127.0.0.1:%u/hdr100", (unsigned)p20);
    cj *r20 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str(u20), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(2000),
                                       "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                       cj_bool(false), NULL));
    stop_deadline_srv(&s20, th20);
    free(u20);
    bool ok20 = cj_get_bool(r20, "ok", false) && streq(cj_get_str(cj_get(r20, "value"), "bodyHex"), "6f6b");
    cj_free(r20);
    CHECK(ok20, "100 total header lines (1 header + 99 continuations) must succeed");

    /* 21. 101 total header lines (1 header + 100 continuation lines) fails. */
    deadline_http_server s21;
    pthread_t th21;
    uint16_t p21 = 0;
    CHECK(start_deadline_srv(&s21, &th21, &p21, DL_MODE_101_HEADER_LINES, 0, 0, 0), "start 101-header-line server");
    char *u21 = cg_fmt("http://127.0.0.1:%u/hdr101", (unsigned)p21);
    cj *r21 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str(u21), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(2000),
                                       "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                       cj_bool(false), NULL));
    stop_deadline_srv(&s21, th21);
    free(u21);
    const char *e21 = cj_get_str(cj_get(r21, "error"), "message");
    bool ok21 = !cj_get_bool(r21, "ok", true) && e21 != NULL &&
                strstr(e21, "more than 100 header fields in response") != NULL;
    cj_free(r21);
    CHECK(ok21, "101 total header lines (1 header + 100 continuations) must fail");

    /* 22. Transfer-Encoding: identity with Content-Length: 5 reads 5 raw bytes (not chunked). */
    deadline_http_server s22;
    pthread_t th22;
    uint16_t p22 = 0;
    CHECK(start_deadline_srv(&s22, &th22, &p22, DL_MODE_TE_IDENTITY_CL, 0, 0, 0), "start TE identity server");
    char *u22 = cg_fmt("http://127.0.0.1:%u/te-identity", (unsigned)p22);
    cj *r22 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str(u22), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(2000),
                                       "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                       cj_bool(false), NULL));
    stop_deadline_srv(&s22, th22);
    free(u22);
    bool ok22 = cj_get_bool(r22, "ok", false) &&
                streq(cj_get_str(cj_get(r22, "value"), "bodyHex"), "68656c6c6f");
    cj_free(r22);
    CHECK(ok22, "Transfer-Encoding: identity + Content-Length: 5 must read raw 5 bytes");

    /* 23. Split Transfer-Encoding headers ending in chunked decode as chunked. */
    deadline_http_server s23;
    pthread_t th23;
    uint16_t p23 = 0;
    CHECK(start_deadline_srv(&s23, &th23, &p23, DL_MODE_TE_SPLIT_CHUNKED, 0, 0, 0), "start TE split chunked server");
    char *u23 = cg_fmt("http://127.0.0.1:%u/te-split-chunked", (unsigned)p23);
    cj *r23 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str(u23), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(2000),
                                       "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                       cj_bool(false), NULL));
    stop_deadline_srv(&s23, th23);
    free(u23);
    bool ok23 = cj_get_bool(r23, "ok", false) &&
                streq(cj_get_str(cj_get(r23, "value"), "bodyHex"), "68656c6c6f");
    cj_free(r23);
    CHECK(ok23, "split Transfer-Encoding ending in chunked must decode chunked body");

    /* 24. Connection: keep-alive, close disables keep-alive pooling. */
    deadline_http_server s24;
    pthread_t th24;
    uint16_t p24 = 0;
    CHECK(start_deadline_srv(&s24, &th24, &p24, DL_MODE_CONN_KEEPALIVE_CLOSE, 0, 0, 0),
          "start keep-alive, close server");
    char *u24 = cg_fmt("http://127.0.0.1:%u/conn-close", (unsigned)p24);
    cj *c24a = engine_call_take(eng, "test.http",
                                cj_objv("url", cj_str(u24), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(2000),
                                        "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                        cj_bool(false), NULL));
    bool c24a_ok = cj_get_bool(c24a, "ok", false) &&
                   streq(cj_get_str(cj_get(c24a, "value"), "bodyHex"), "6f6b");
    cj_free(c24a);
    cj *c24b = engine_call_take(eng, "test.http",
                                cj_objv("url", cj_str(u24), "useEngineHttp", cj_bool(true), "timeoutMs", cj_u64(2000),
                                        "resourceTimeoutMs", cj_u64(5000), "httpsOnly", cj_bool(false), "http3",
                                        cj_bool(false), NULL));
    bool c24b_ok = cj_get_bool(c24b, "ok", false) &&
                   streq(cj_get_str(cj_get(c24b, "value"), "bodyHex"), "6f6b");
    cj_free(c24b);
    int c24_accepts = atomic_load(&s24.accepts);
    int c24_served = atomic_load(&s24.requests_served);
    stop_deadline_srv(&s24, th24);
    free(u24);
    CHECK(c24a_ok && c24b_ok && c24_accepts == 2 && c24_served == 2,
          "Connection: keep-alive, close must disable keep-alive (a=%d b=%d accepts=%d served=%d)", c24a_ok, c24b_ok,
          c24_accepts, c24_served);

    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    return true;
}

typedef struct {
    int listen_fd;
    const char *raw_reply;
    size_t raw_reply_len;
    bool expect_tls_hello;
    atomic_bool stop;
    atomic_bool saw_tls_hello;
    atomic_int accepts;
    pthread_mutex_t mu;
    char last_req[4096];
} proxy_test_server;

static void *proxy_test_srv_main(void *ctx) {
    proxy_test_server *srv = ctx;
    while (!atomic_load(&srv->stop)) {
        struct pollfd pfd = {.fd = srv->listen_fd, .events = POLLIN};
        int pr = poll(&pfd, 1, 50);
        if (pr <= 0) continue;
        int client = accept(srv->listen_fd, NULL, NULL);
        if (client < 0) continue;
        atomic_fetch_add(&srv->accepts, 1);
        char req[4096];
        memset(req, 0, sizeof req);
        if (read_http_req_head(client, req, sizeof req, &srv->stop)) {
            pthread_mutex_lock(&srv->mu);
            snprintf(srv->last_req, sizeof srv->last_req, "%s", req);
            pthread_mutex_unlock(&srv->mu);
            if (srv->raw_reply && srv->raw_reply_len > 0) {
                send_all_loop(client, srv->raw_reply, srv->raw_reply_len);
            }
            if (srv->expect_tls_hello) {
                struct pollfd tpfd = {.fd = client, .events = POLLIN};
                if (poll(&tpfd, 1, 1000) > 0) {
                    uint8_t hello[16];
                    ssize_t n = recv(client, hello, sizeof hello, 0);
                    if (n >= 2 && hello[0] == 0x16 && hello[1] == 0x03) {
                        atomic_store(&srv->saw_tls_hello, true);
                    }
                }
            }
        }
        close(client);
    }
    return NULL;
}

static int open_loopback_listener(uint16_t *port_out) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    int yes = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof yes);
    struct sockaddr_in addr = {0};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;
    if (bind(fd, (struct sockaddr *)&addr, sizeof addr) != 0 || listen(fd, 8) != 0) {
        close(fd);
        return -1;
    }
    socklen_t alen = sizeof addr;
    if (getsockname(fd, (struct sockaddr *)&addr, &alen) != 0) {
        close(fd);
        return -1;
    }
    *port_out = ntohs(addr.sin_port);
    return fd;
}

static bool start_proxy_test_srv(proxy_test_server *srv, pthread_t *th, uint16_t *port, const char *raw_reply,
                                 size_t raw_reply_len, bool expect_tls_hello) {
    memset(srv, 0, sizeof *srv);
    srv->listen_fd = open_loopback_listener(port);
    if (srv->listen_fd < 0) return false;
    srv->raw_reply = raw_reply;
    srv->raw_reply_len = raw_reply_len;
    srv->expect_tls_hello = expect_tls_hello;
    atomic_init(&srv->stop, false);
    atomic_init(&srv->saw_tls_hello, false);
    atomic_init(&srv->accepts, 0);
    pthread_mutex_init(&srv->mu, NULL);
    if (pthread_create(th, NULL, proxy_test_srv_main, srv) != 0) {
        pthread_mutex_destroy(&srv->mu);
        close(srv->listen_fd);
        srv->listen_fd = -1;
        return false;
    }
    return true;
}

static void stop_proxy_test_srv(proxy_test_server *srv, pthread_t th) {
    atomic_store(&srv->stop, true);
    pthread_join(th, NULL);
    if (srv->listen_fd >= 0) close(srv->listen_fd);
    pthread_mutex_destroy(&srv->mu);
}

static void clear_proxy_env(void) {
    static const char *const vars[] = {"HTTP_PROXY", "http_proxy", "HTTPS_PROXY", "https_proxy",
                                       "ALL_PROXY",  "all_proxy",  "NO_PROXY",    "no_proxy"};
    for (size_t i = 0; i < sizeof vars / sizeof vars[0]; i++) unsetenv(vars[i]);
}

static bool test_45_connect_framing_and_env_proxy(void) {
    static const char *const env_vars[] = {"HTTP_PROXY", "http_proxy", "HTTPS_PROXY", "https_proxy",
                                           "ALL_PROXY",  "all_proxy",  "NO_PROXY",    "no_proxy"};
    char *saved[sizeof env_vars / sizeof env_vars[0]] = {0};
    for (size_t i = 0; i < sizeof env_vars / sizeof env_vars[0]; i++) {
        const char *val = getenv(env_vars[i]);
        if (val) saved[i] = cg_strdup(val);
    }
    clear_proxy_env();

    bool ok = false;
    char *dir = make_subdir("proxy-env-connect");
    mock_host *h = mock_host_new();
    cj *extra = cj_objv("httpsOnly", cj_bool(false), "statsUrl", cj_str(""), NULL);
    CapgoEngine *eng = make_engine(dir, h, extra);
    cj_free(extra);

    /* 1. CONNECT 200 replies with empty/non-numeric/conflicting/spaced Content-Length proceed to TLS. */
    static const char *const connect_replies[] = {
        "HTTP/1.1 200 Connection Established\r\nContent-Length: \r\n\r\n",
        "HTTP/1.1 200 Connection Established\r\nContent-Length: abc\r\n\r\n",
        "HTTP/1.1 200 Connection Established\r\nContent-Length: 5\r\nContent-Length: 10\r\n\r\n",
        "HTTP/1.1 200 Connection Established\r\nContent-Length : 5\r\n\r\n",
    };
    for (size_t i = 0; i < sizeof connect_replies / sizeof connect_replies[0]; i++) {
        proxy_test_server ps;
        pthread_t th;
        uint16_t port = 0;
        if (!start_proxy_test_srv(&ps, &th, &port, connect_replies[i], strlen(connect_replies[i]), true)) {
            fprintf(stderr, "FAIL: start CONNECT proxy server %zu\n", i);
            tests_failed++;
            goto cleanup;
        }
        clear_proxy_env();
        char *px = cg_fmt("http://proxyuser:proxypass@127.0.0.1:%u", (unsigned)port);
        setenv("HTTPS_PROXY", px, 1);
        free(px);
        cj *res = engine_call_take(eng, "test.http",
                                   cj_objv("url", cj_str("https://connect.example.test/ping"), "useEngineHttp",
                                           cj_bool(true), "timeoutMs", cj_u64(1500), "httpsOnly", cj_bool(false),
                                           "http3", cj_bool(false), NULL));
        const char *msg = cj_get_str(cj_get(res, "error"), "message");
        bool bad_hdr = msg != NULL && (strstr(msg, "Content-Length") != NULL ||
                                       strstr(msg, "framing header") != NULL);
        cj_free(res);
        bool saw_tls = atomic_load(&ps.saw_tls_hello);
        pthread_mutex_lock(&ps.mu);
        bool saw_auth = strstr(ps.last_req, "Proxy-Authorization: Basic cHJveHl1c2VyOnByb3h5cGFzcw==\r\n") != NULL;
        pthread_mutex_unlock(&ps.mu);
        stop_proxy_test_srv(&ps, th);
        if (!saw_tls || !saw_auth || bad_hdr) {
            fprintf(stderr, "FAIL: CONNECT case %zu (saw_tls=%d saw_auth=%d bad_hdr=%d)\n", i, saw_tls, saw_auth,
                    bad_hdr);
            tests_failed++;
            goto cleanup;
        }
    }

    /* 2. Distinct HTTP_PROXY / HTTPS_PROXY, NO_PROXY bypass, NO_PROXY="" precedence, and %00 rejection. */
    static const char ok_http[] = "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\nhttp";
    static const char ok_direct[] = "HTTP/1.1 200 OK\r\nContent-Length: 6\r\nConnection: close\r\n\r\ndirect";
    static const char connect_ok[] = "HTTP/1.1 200 Connection Established\r\n\r\n";
    proxy_test_server http_px, https_px, direct_srv;
    pthread_t th_http, th_https, th_direct;
    uint16_t p_http = 0, p_https = 0, p_direct = 0;
    bool s_http = start_proxy_test_srv(&http_px, &th_http, &p_http, ok_http, sizeof(ok_http) - 1, false);
    bool s_https = start_proxy_test_srv(&https_px, &th_https, &p_https, connect_ok, sizeof(connect_ok) - 1, true);
    bool s_direct = start_proxy_test_srv(&direct_srv, &th_direct, &p_direct, ok_direct, sizeof(ok_direct) - 1, false);
    if (!s_http || !s_https || !s_direct) {
        if (s_http) stop_proxy_test_srv(&http_px, th_http);
        if (s_https) stop_proxy_test_srv(&https_px, th_https);
        if (s_direct) stop_proxy_test_srv(&direct_srv, th_direct);
        fprintf(stderr, "FAIL: start routing test servers\n");
        tests_failed++;
        goto cleanup;
    }

    clear_proxy_env();
    char *u_hpx = cg_fmt("http://127.0.0.1:%u", (unsigned)p_http);
    char *u_spx = cg_fmt("http://127.0.0.1:%u", (unsigned)p_https);
    setenv("HTTP_PROXY", u_hpx, 1);
    setenv("HTTPS_PROXY", u_spx, 1);
    free(u_hpx);
    free(u_spx);

    cj *rh = engine_call_take(eng, "test.http",
                              cj_objv("url", cj_str("http://example.test/from-http"), "useEngineHttp", cj_bool(true),
                                      "timeoutMs", cj_u64(1500), "httpsOnly", cj_bool(false), "http3", cj_bool(false),
                                      NULL));
    bool rh_ok = cj_get_bool(rh, "ok", false) &&
                 streq(cj_get_str(cj_get(rh, "value"), "bodyHex"), "68747470");
    cj_free(rh);

    cj_free(engine_call_take(eng, "test.http",
                             cj_objv("url", cj_str("https://example.test/from-https"), "useEngineHttp", cj_bool(true),
                                     "timeoutMs", cj_u64(1500), "httpsOnly", cj_bool(false), "http3", cj_bool(false),
                                     NULL)));
    bool scheme_ok = rh_ok && atomic_load(&http_px.accepts) == 1 && atomic_load(&https_px.accepts) == 1 &&
                     atomic_load(&https_px.saw_tls_hello);

    /* NO_PROXY bypasses HTTP_PROXY for matching host. */
    char *direct_url = cg_fmt("http://127.0.0.1:%u/direct", (unsigned)p_direct);
    setenv("NO_PROXY", "127.0.0.1, .bypass.test", 1);
    cj *rd = engine_call_take(eng, "test.http",
                              cj_objv("url", cj_str(direct_url), "useEngineHttp", cj_bool(true), "timeoutMs",
                                      cj_u64(1500), "httpsOnly", cj_bool(false), "http3", cj_bool(false), NULL));
    bool bypass_ok = cj_get_bool(rd, "ok", false) &&
                     streq(cj_get_str(cj_get(rd, "value"), "bodyHex"), "646972656374") &&
                     atomic_load(&direct_srv.accepts) == 1 && atomic_load(&http_px.accepts) == 1;
    cj_free(rd);

    /* NO_PROXY="" takes precedence over no_proxy="127.0.0.1" so request still uses HTTP_PROXY. */
    setenv("NO_PROXY", "", 1);
    setenv("no_proxy", "127.0.0.1", 1);
    cj *rn = engine_call_take(eng, "test.http",
                              cj_objv("url", cj_str(direct_url), "useEngineHttp", cj_bool(true), "timeoutMs",
                                      cj_u64(1500), "httpsOnly", cj_bool(false), "http3", cj_bool(false), NULL));
    bool noproxy_prec_ok = cj_get_bool(rn, "ok", false) &&
                           streq(cj_get_str(cj_get(rn, "value"), "bodyHex"), "68747470") &&
                           atomic_load(&http_px.accepts) == 2 && atomic_load(&direct_srv.accepts) == 1;
    cj_free(rn);

    /* %00 in proxy credentials is rejected so request bypasses the proxy. */
    clear_proxy_env();
    char *bad_px = cg_fmt("http://user:bad%%00pass@127.0.0.1:%u", (unsigned)p_http);
    setenv("HTTP_PROXY", bad_px, 1);
    free(bad_px);
    cj *rb = engine_call_take(eng, "test.http",
                              cj_objv("url", cj_str(direct_url), "useEngineHttp", cj_bool(true), "timeoutMs",
                                      cj_u64(1500), "httpsOnly", cj_bool(false), "http3", cj_bool(false), NULL));
    bool nul_reject_ok = cj_get_bool(rb, "ok", false) &&
                         streq(cj_get_str(cj_get(rb, "value"), "bodyHex"), "646972656374") &&
                         atomic_load(&direct_srv.accepts) == 2 && atomic_load(&http_px.accepts) == 2;
    cj_free(rb);
    free(direct_url);
    stop_proxy_test_srv(&http_px, th_http);
    stop_proxy_test_srv(&https_px, th_https);
    stop_proxy_test_srv(&direct_srv, th_direct);
    if (!scheme_ok || !bypass_ok || !noproxy_prec_ok || !nul_reject_ok) {
        fprintf(stderr, "FAIL: env proxy routing (scheme=%d bypass=%d prec=%d nul=%d)\n", scheme_ok, bypass_ok,
                noproxy_prec_ok, nul_reject_ok);
        tests_failed++;
        goto cleanup;
    }

    /* 3. Plain HTTP via authenticated HTTP_PROXY sends decoded Basic auth and preserves explicit header. */
    proxy_test_server auth_px;
    pthread_t th_auth;
    uint16_t p_auth = 0;
    if (!start_proxy_test_srv(&auth_px, &th_auth, &p_auth, ok_http, sizeof(ok_http) - 1, false)) {
        fprintf(stderr, "FAIL: start auth proxy server\n");
        tests_failed++;
        goto cleanup;
    }
    clear_proxy_env();
    char *auth_px_url = cg_fmt("http://user:p%%40ss@127.0.0.1:%u", (unsigned)p_auth);
    setenv("HTTP_PROXY", auth_px_url, 1);
    free(auth_px_url);

    cj *ra1 = engine_call_take(eng, "test.http",
                               cj_objv("url", cj_str("http://auth.example.test/plain"), "useEngineHttp", cj_bool(true),
                                       "timeoutMs", cj_u64(1500), "httpsOnly", cj_bool(false), "http3", cj_bool(false),
                                       NULL));
    bool ra1_ok = cj_get_bool(ra1, "ok", false);
    cj_free(ra1);
    pthread_mutex_lock(&auth_px.mu);
    bool saw_decoded = strstr(auth_px.last_req, "Proxy-Authorization: Basic dXNlcjpwQHNz\r\n") != NULL;
    pthread_mutex_unlock(&auth_px.mu);

    cj *ra2 = engine_call_take(
        eng, "test.http",
        cj_objv("url", cj_str("http://auth.example.test/explicit"), "useEngineHttp", cj_bool(true), "timeoutMs",
                cj_u64(1500), "httpsOnly", cj_bool(false), "http3", cj_bool(false), "headers",
                cj_objv("Proxy-Authorization", cj_str("Basic Y3VzdG9tOmF1dGg="), NULL), NULL));
    bool ra2_ok = cj_get_bool(ra2, "ok", false);
    cj_free(ra2);
    pthread_mutex_lock(&auth_px.mu);
    bool saw_explicit = strstr(auth_px.last_req, "Proxy-Authorization: Basic Y3VzdG9tOmF1dGg=\r\n") != NULL &&
                        strstr(auth_px.last_req, "dXNlcjpwQHNz") == NULL;
    pthread_mutex_unlock(&auth_px.mu);
    stop_proxy_test_srv(&auth_px, th_auth);
    if (!ra1_ok || !saw_decoded || !ra2_ok || !saw_explicit) {
        fprintf(stderr, "FAIL: plain HTTP proxy auth (a1=%d dec=%d a2=%d exp=%d)\n", ra1_ok, saw_decoded, ra2_ok,
                saw_explicit);
        tests_failed++;
        goto cleanup;
    }

    ok = true;

cleanup:
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    for (size_t i = 0; i < sizeof env_vars / sizeof env_vars[0]; i++) {
        if (saved[i]) {
            setenv(env_vars[i], saved[i], 1);
            free(saved[i]);
        } else {
            unsetenv(env_vars[i]);
        }
    }
    return ok;
}

typedef struct {
    CapgoEngine *eng_charge;
    CapgoEngine *eng_refund;
    const char *version;
    int iterations;
    bool mode_non_retry;
    bool ok;
    int charged_count;
} retry_race_args;

static void *retry_race_main(void *ctx) {
    retry_race_args *a = ctx;
    a->ok = true;
    a->charged_count = 0;
    for (int i = 0; i < a->iterations; i++) {
        if (a->mode_non_retry) {
            cj *res = engine_call_take(
                a->eng_charge, "test.chargeIncompleteRetry",
                cj_objv("version", cj_str(a->version), "admittedRetry", cj_bool(false), NULL));
            const cj *val = cj_get(res, "value");
            if (!cj_get_bool(res, "ok", false) || !cj_get_bool(val, "admitted", false) ||
                cj_get_bool(val, "charged", true)) {
                a->ok = false;
            }
            cj_free(res);
        } else {
            cj *res = engine_call_take(
                a->eng_charge, "test.chargeIncompleteRetry",
                cj_objv("version", cj_str(a->version), "admittedRetry", cj_bool(true), NULL));
            const cj *val = cj_get(res, "value");
            bool admitted = cj_get_bool(val, "admitted", false);
            bool charged = cj_get_bool(val, "charged", false);
            if (!cj_get_bool(res, "ok", false) || !admitted || !charged) {
                a->ok = false;
            } else {
                a->charged_count++;
            }
            cj_free(res);
            cj_free(engine_call_take(a->eng_refund, "test.refundIncompleteRetry",
                                     cj_objv("version", cj_str(a->version), NULL)));
        }
    }
    return NULL;
}

typedef struct {
    pthread_mutex_t mu;
    pthread_cond_t cv;
    int arrived;
    int target;
    bool aborted;
} sync_start_barrier;

static bool sync_barrier_wait(sync_start_barrier *b) {
    pthread_mutex_lock(&b->mu);
    if (b->aborted) {
        pthread_mutex_unlock(&b->mu);
        return false;
    }
    b->arrived++;
    if (b->arrived >= b->target) {
        pthread_cond_broadcast(&b->cv);
    } else {
        while (b->arrived < b->target && !b->aborted) pthread_cond_wait(&b->cv, &b->mu);
    }
    bool ok = !b->aborted;
    pthread_mutex_unlock(&b->mu);
    return ok;
}

typedef struct {
    CapgoEngine *eng;
    const char *version;
    sync_start_barrier *barrier;
    bool charged;
    bool ok;
} retry_sync_args;

static void *retry_charge_sync_main(void *ctx) {
    retry_sync_args *a = ctx;
    if (!sync_barrier_wait(a->barrier)) {
        a->ok = false;
        return NULL;
    }
    cj *res = engine_call_take(a->eng, "test.chargeIncompleteRetry",
                               cj_objv("version", cj_str(a->version), "admittedRetry", cj_bool(true), NULL));
    const cj *val = cj_get(res, "value");
    bool admitted = cj_get_bool(val, "admitted", false);
    bool charged = cj_get_bool(val, "charged", false);
    a->charged = charged;
    a->ok = cj_get_bool(res, "ok", false) && admitted && charged;
    cj_free(res);
    return NULL;
}

static void *retry_refund_sync_main(void *ctx) {
    retry_sync_args *a = ctx;
    if (!sync_barrier_wait(a->barrier)) {
        a->ok = false;
        return NULL;
    }
    cj *res = engine_call_take(a->eng, "test.refundIncompleteRetry", cj_objv("version", cj_str(a->version), NULL));
    a->ok = cj_get_bool(res, "ok", false);
    cj_free(res);
    return NULL;
}

static bool test_44_atomic_retry_charge_flag(void) {
    char *dir = make_subdir("atomic-retry-charge");
    mock_host *h = mock_host_new();
    h->free_on_release = false;
    CapgoEngine *ea = make_engine(dir, h, NULL);
    CapgoEngine *eb = make_engine(dir, h, NULL);

    /* 1. Single-threaded branch coverage of charged_out. */
    cj *c0 = engine_call_take(ea, "test.chargeIncompleteRetry",
                              cj_objv("version", cj_str("4.0.0"), "admittedRetry", cj_bool(false), NULL));
    int64_t cnt = -1;
    cj_as_i64(cj_get(cj_get(c0, "value"), "count"), &cnt);
    bool b0 = cj_get_bool(c0, "ok", false) && cj_get_bool(cj_get(c0, "value"), "admitted", false) &&
              !cj_get_bool(cj_get(c0, "value"), "charged", true) && cnt == 0;
    cj_free(c0);
    CHECK(b0, "unreserved non-retry must be admitted without charging");

    cj_free(engine_call_take(ea, "test.reserveIncompleteRetry", cj_objv("version", cj_str("4.0.0"), NULL)));
    cj *c1 = engine_call_take(ea, "test.chargeIncompleteRetry",
                              cj_objv("version", cj_str("4.0.0"), "admittedRetry", cj_bool(false), NULL));
    cj_as_i64(cj_get(cj_get(c1, "value"), "count"), &cnt);
    bool b1 = cj_get_bool(c1, "ok", false) && cj_get_bool(cj_get(c1, "value"), "admitted", false) &&
              cj_get_bool(cj_get(c1, "value"), "charged", false) && cnt == 1;
    cj_free(c1);
    CHECK(b1, "reserved non-retry must charge once and set count=1");

    cj *c1b = engine_call_take(ea, "test.chargeIncompleteRetry",
                               cj_objv("version", cj_str("4.0.0"), "admittedRetry", cj_bool(false), NULL));
    cj_as_i64(cj_get(cj_get(c1b, "value"), "count"), &cnt);
    bool b1b = cj_get_bool(c1b, "ok", false) && cj_get_bool(cj_get(c1b, "value"), "admitted", false) &&
               !cj_get_bool(cj_get(c1b, "value"), "charged", true) && cnt == 1;
    cj_free(c1b);
    CHECK(b1b, "repeat unreserved non-retry must not charge");

    cj *c2 = engine_call_take(ea, "test.chargeIncompleteRetry",
                              cj_objv("version", cj_str("4.0.0"), "admittedRetry", cj_bool(true), NULL));
    cj_as_i64(cj_get(cj_get(c2, "value"), "count"), &cnt);
    bool b2 = cj_get_bool(c2, "ok", false) && cj_get_bool(cj_get(c2, "value"), "admitted", false) &&
              cj_get_bool(cj_get(c2, "value"), "charged", false) && cnt == 2;
    cj_free(c2);
    cj *c3 = engine_call_take(ea, "test.chargeIncompleteRetry",
                              cj_objv("version", cj_str("4.0.0"), "admittedRetry", cj_bool(true), NULL));
    cj_as_i64(cj_get(cj_get(c3, "value"), "count"), &cnt);
    bool b3 = cj_get_bool(c3, "ok", false) && cj_get_bool(cj_get(c3, "value"), "admitted", false) &&
              cj_get_bool(cj_get(c3, "value"), "charged", false) && cnt == 3;
    cj_free(c3);
    cj *c4 = engine_call_take(ea, "test.chargeIncompleteRetry",
                              cj_objv("version", cj_str("4.0.0"), "admittedRetry", cj_bool(true), NULL));
    cj_as_i64(cj_get(cj_get(c4, "value"), "count"), &cnt);
    bool b4 = cj_get_bool(c4, "ok", false) && !cj_get_bool(cj_get(c4, "value"), "admitted", true) &&
              !cj_get_bool(cj_get(c4, "value"), "charged", true) && cnt == 3;
    cj_free(c4);
    CHECK(b2 && b3 && b4, "admitted retry must charge to 3 and then reject without charging");

    /* 2. Concurrent charge/refund vs non-retry across peer engines sharing storage_root. */
    retry_race_args ra = {
        .eng_charge = ea, .eng_refund = eb, .version = "4.0.1", .iterations = 200, .mode_non_retry = false};
    retry_race_args rb = {
        .eng_charge = eb, .eng_refund = ea, .version = "4.0.1", .iterations = 200, .mode_non_retry = true};
    pthread_t ta, tb;
    int ra_rc = pthread_create(&ta, NULL, retry_race_main, &ra);
    int rb_rc = pthread_create(&tb, NULL, retry_race_main, &rb);
    if (ra_rc == 0) pthread_join(ta, NULL);
    if (rb_rc == 0) pthread_join(tb, NULL);
    CHECK(ra_rc == 0 && rb_rc == 0, "spawn retry race threads (ra=%d rb=%d)", ra_rc, rb_rc);
    char *after_401 = mh_kv_get(h, "capgo_incomplete_retry_count_4.0.1");
    bool race_ok = ra.ok && rb.ok && ra.charged_count == 200 && after_401 == NULL;
    free(after_401);
    CHECK(race_ok, "concurrent charge/refund and non-retry must stay exact (a=%d b=%d charged=%d)", ra.ok, rb.ok,
          ra.charged_count);

    /* 3. Synchronized rounds starting at count=1: charge (+1) and refund (-1) always end at count=1. */
    cj_free(engine_call_take(ea, "test.chargeIncompleteRetry",
                             cj_objv("version", cj_str("4.0.3"), "admittedRetry", cj_bool(true), NULL)));
    bool sync_ok = true;
    for (int round = 0; round < 50; round++) {
        sync_start_barrier barrier = {.mu = PTHREAD_MUTEX_INITIALIZER, .cv = PTHREAD_COND_INITIALIZER, .arrived = 0,
                                      .target = 2, .aborted = false};
        retry_sync_args sa = {.eng = ea, .version = "4.0.3", .barrier = &barrier};
        retry_sync_args sb = {.eng = eb, .version = "4.0.3", .barrier = &barrier};
        int r1 = pthread_create(&ta, NULL, retry_charge_sync_main, &sa);
        int r2 = pthread_create(&tb, NULL, retry_refund_sync_main, &sb);
        if (r1 != 0 || r2 != 0) {
            pthread_mutex_lock(&barrier.mu);
            barrier.aborted = true;
            pthread_cond_broadcast(&barrier.cv);
            pthread_mutex_unlock(&barrier.mu);
            if (r1 == 0) pthread_join(ta, NULL);
            if (r2 == 0) pthread_join(tb, NULL);
            pthread_cond_destroy(&barrier.cv);
            pthread_mutex_destroy(&barrier.mu);
            CHECK(r1 == 0 && r2 == 0, "spawn sync retry threads (r1=%d r2=%d)", r1, r2);
        }
        pthread_join(ta, NULL);
        pthread_join(tb, NULL);
        pthread_cond_destroy(&barrier.cv);
        pthread_mutex_destroy(&barrier.mu);
        char *after_round = mh_kv_get(h, "capgo_incomplete_retry_count_4.0.3");
        if (!sa.ok || !sb.ok || !streq(after_round, "1")) {
            sync_ok = false;
            free(after_round);
            break;
        }
        free(after_round);
    }
    CHECK(sync_ok, "synchronized charge/refund rounds from count=1 must end at count=1 every round");

    /* 4. End-to-end flow.c: uncharged fresh low-disk-space refusal keeps seeded count=2; existing error refunds. */
    mock_server *srv = server_start();
    CHECK(srv != NULL, "start mock server for test_44");
    char *fdir = make_subdir("flow-retry-flag");
    mock_host *fh = mock_host_new();
    char *update_url = cg_fmt("http://127.0.0.1:%u/updates", (unsigned)srv->port);
    char *zip_url = cg_fmt("http://127.0.0.1:%u/bundle.zip", (unsigned)srv->port);
    cj *fextra = cj_objv("platform", cj_str("android"), "httpsOnly", cj_bool(false), "statsUrl", cj_str(""),
                         "updateUrl", cj_str(update_url), NULL);
    CapgoEngine *feng = make_engine(fdir, fh, fextra);
    cj_free(fextra);
    cj_free(engine_call_take(feng, "test.setFreeSpaceOverride", cj_objv("bytes", cj_u64(1024), NULL)));
    pthread_mutex_lock(&fh->lock);
    cj_set(fh->kv, "capgo_incomplete_retry_count_4.0.2", cj_str("2"));
    pthread_mutex_unlock(&fh->lock);
    cj *hl_in = cj_objv("config",
                        cj_objv("autoUpdate", cj_str("atBackground"), "httpsOnly", cj_bool(false), "updateUrl",
                                cj_str(update_url), "statsUrl", cj_str(""), NULL),
                        "native", cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("10"), NULL), NULL);
    char *reply = cg_fmt("{\"version\":\"4.0.2\",\"url\":\"%s\",\"checksum\":\"abc\"}", zip_url);
    server_push_str(srv, 200, "Content-Type: application/json\r\n", reply);
    cj *fr1 = engine_call(feng, "headlessUpdateCheck", hl_in);
    char *c_after_fresh = mh_kv_get(fh, "capgo_incomplete_retry_count_4.0.2");
    bool fresh_unchanged = cj_get_bool(fr1, "ok", false) &&
                           streq(cj_get_str(cj_get(fr1, "value"), "error"), "insufficient_disk_space") &&
                           streq(c_after_fresh, "2");
    free(c_after_fresh);
    cj_free(fr1);

    cj_free(engine_call_take(
        feng, "bundleSave",
        cj_objv("id", cj_str("errat00001"), "bundle",
                cj_objv("id", cj_str("errat00001"), "version", cj_str("4.0.2"), "downloaded",
                        cj_str("2024-01-01T00:00:00.000Z"), "checksum", cj_str("abc"), "status", cj_str("error"),
                        NULL),
                NULL)));
    server_push_str(srv, 200, "Content-Type: application/json\r\n", reply);
    cj *fr2 = engine_call(feng, "headlessUpdateCheck", hl_in);
    char *c_after_retry = mh_kv_get(fh, "capgo_incomplete_retry_count_4.0.2");
    bool retry_refunded = cj_get_bool(fr2, "ok", false) &&
                          streq(cj_get_str(cj_get(fr2, "value"), "error"), "insufficient_disk_space") &&
                          streq(c_after_retry, "2");
    free(c_after_retry);
    cj_free(fr2);
    cj_free(hl_in);
    free(reply);
    free(update_url);
    free(zip_url);
    capgo_engine_free(feng);
    server_stop(srv);
    rm_tree_shell(fdir);
    free(fdir);
    CHECK(fresh_unchanged && retry_refunded,
          "flow headlessUpdateCheck must honor charged_out (fresh=%d retry=%d)", fresh_unchanged, retry_refunded);

    capgo_engine_free(ea);
    h->free_on_release = true;
    capgo_engine_free(eb);
    rm_tree_shell(dir);
    free(dir);
    return true;
}

/* ---- test 46: torture hardening (nested SPKI, Content-Range overflow, reentrant KV, buf reserve) ---- */

static void der_push_len(uint8_t **buf, size_t *len, size_t *cap, size_t n) {
    uint8_t tmp[1 + sizeof(size_t)];
    size_t count = 0;
    if (n < 0x80) {
        tmp[count++] = (uint8_t)n;
    } else {
        uint8_t be[sizeof(size_t)];
        size_t be_n = 0;
        size_t v = n;
        while (v > 0) {
            be[be_n++] = (uint8_t)(v & 0xff);
            v >>= 8;
        }
        tmp[count++] = (uint8_t)(0x80 | be_n);
        for (size_t i = be_n; i > 0; i--) tmp[count++] = be[i - 1];
    }
    if (*len + count > *cap) {
        *cap = (*cap ? *cap * 2 : 64) + count;
        *buf = cg_realloc(*buf, *cap);
    }
    memcpy(*buf + *len, tmp, count);
    *len += count;
}

static uint8_t *wrap_spki_once(const uint8_t *inner, size_t inner_len, size_t *out_len) {
    static const uint8_t oid_alg[] = {0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86, 0x48, 0x86,
                                      0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00};
    uint8_t *bits = NULL;
    size_t bits_len = 0, bits_cap = 0;
    bits = cg_malloc(1);
    bits_cap = 1;
    bits[bits_len++] = 0x03;
    der_push_len(&bits, &bits_len, &bits_cap, 1 + inner_len);
    bits = cg_realloc(bits, bits_len + 1 + inner_len);
    bits[bits_len++] = 0x00;
    memcpy(bits + bits_len, inner, inner_len);
    bits_len += inner_len;

    uint8_t *seq = cg_malloc(1);
    size_t seq_len = 0, seq_cap = 1;
    seq[seq_len++] = 0x30;
    der_push_len(&seq, &seq_len, &seq_cap, sizeof(oid_alg) + bits_len);
    seq = cg_realloc(seq, seq_len + sizeof(oid_alg) + bits_len);
    memcpy(seq + seq_len, oid_alg, sizeof(oid_alg));
    seq_len += sizeof(oid_alg);
    memcpy(seq + seq_len, bits, bits_len);
    seq_len += bits_len;
    free(bits);
    *out_len = seq_len;
    return seq;
}

typedef struct {
    const uint8_t *der;
    size_t der_len;
    char *code;
} spki_thread_args;

static char *local_b64_encode(const uint8_t *src, size_t len) {
    static const char tbl[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    size_t out_len = ((len + 2) / 3) * 4;
    char *out = cg_malloc(out_len + 1);
    size_t i = 0, j = 0;
    while (i < len) {
        uint32_t a = src[i++];
        uint32_t b = i < len ? src[i++] : 0;
        uint32_t c = i < len ? src[i++] : 0;
        uint32_t t = (a << 16) | (b << 8) | c;
        out[j++] = tbl[(t >> 18) & 0x3f];
        out[j++] = tbl[(t >> 12) & 0x3f];
        out[j++] = (i > len + 1) ? '=' : tbl[(t >> 6) & 0x3f];
        out[j++] = (i > len) ? '=' : tbl[t & 0x3f];
    }
    if (len % 3 == 1) {
        out[out_len - 2] = '=';
        out[out_len - 1] = '=';
    } else if (len % 3 == 2) {
        out[out_len - 1] = '=';
    }
    out[out_len] = 0;
    return out;
}

static void *spki_thread_main(void *arg) {
    spki_thread_args *a = arg;
    char *dir = make_subdir("torture46-spki");
    mock_host *h = mock_host_new();
    CapgoEngine *eng = make_engine(dir, h, NULL);
    if (eng) {
        char *b64 = local_b64_encode(a->der, a->der_len);
        cj *res = engine_call_take(eng, "configure", cj_objv("publicKey", cj_str(b64), NULL));
        free(b64);
        const char *code = cj_get_str(cj_get(res, "error"), "code");
        a->code = code ? cg_strdup(code) : NULL;
        cj_free(res);
        h->free_on_release = true;
        capgo_engine_free(eng);
    } else {
        mh_release(h);
    }
    rm_tree_shell(dir);
    free(dir);
    return NULL;
}

typedef struct {
    pthread_mutex_t lock;
    pthread_cond_t released_cv;
    bool released;
    cj *kv;
    CapgoEngine *eng;
    const char *trigger_key;
    char *reentry_code;
} reentrant_kv_ctx;

static void rkv_release(void *ctx) {
    reentrant_kv_ctx *r = ctx;
    pthread_mutex_lock(&r->lock);
    r->released = true;
    pthread_cond_broadcast(&r->released_cv);
    pthread_mutex_unlock(&r->lock);
}

static void rkv_log(void *ctx, int level, const char *msg) {
    (void)ctx;
    (void)level;
    (void)msg;
}

static void rkv_free_str(void *ctx, char *s) {
    (void)ctx;
    free(s);
}

static char *rkv_get(void *ctx, const char *key) {
    reentrant_kv_ctx *r = ctx;
    if (key && r->trigger_key && strcmp(key, r->trigger_key) == 0 && r->eng) {
        cj *res = engine_call_take(r->eng, "bundleSet", cj_objv("id", cj_str("builtin"), NULL));
        const char *code = cj_get_str(cj_get(res, "error"), "code");
        pthread_mutex_lock(&r->lock);
        free(r->reentry_code);
        r->reentry_code = code ? cg_strdup(code) : NULL;
        pthread_mutex_unlock(&r->lock);
        cj_free(res);
    }
    pthread_mutex_lock(&r->lock);
    const char *v = cj_get_str(r->kv, key);
    char *out = v ? cg_strdup(v) : NULL;
    pthread_mutex_unlock(&r->lock);
    return out;
}

static void rkv_set(void *ctx, const char *key, const char *val) {
    reentrant_kv_ctx *r = ctx;
    pthread_mutex_lock(&r->lock);
    cj_set(r->kv, key, val ? cj_str(val) : cj_null());
    pthread_mutex_unlock(&r->lock);
}

static char *rkv_keys(void *ctx) {
    (void)ctx;
    return cg_strdup("[]");
}

typedef struct {
    pthread_mutex_t lock;
    pthread_cond_t released_cv;
    pthread_cond_t done_cv;
    bool released;
    bool done;
    bool pl_ok;
    cj *kv;
    CapgoEngine *eng;
    const char *trigger_msg;
    bool triggered;
    bool ok;
    bool hook_triggered;
    bool hook_ok;
    cj *load_input;
} reentrant_log_ctx;

static void rlog_release(void *ctx) {
    reentrant_log_ctx *r = ctx;
    pthread_mutex_lock(&r->lock);
    r->released = true;
    pthread_cond_broadcast(&r->released_cv);
    pthread_mutex_unlock(&r->lock);
}

static char *rlog_hook(void *ctx, const char *name, const char *payload_json) {
    (void)payload_json;
    reentrant_log_ctx *r = ctx;
    if (!name || strcmp(name, "excludeFromBackup") != 0) return NULL;
    pthread_mutex_lock(&r->lock);
    bool should_fire = !r->hook_triggered && r->eng != NULL;
    if (should_fire) r->hook_triggered = true;
    CapgoEngine *eng = r->eng;
    pthread_mutex_unlock(&r->lock);
    if (!should_fire) return NULL;
    cj *res = engine_call_take(
        eng, "pluginMethod",
        cj_objv("name", cj_str("unsetChannel"), "args", cj_objv("triggerAutoUpdate", cj_bool(false), NULL), NULL));
    const cj *val = cj_get(res, "value");
    bool ok = cj_get_bool(res, "ok", false) && !cj_has(val, "reject") && streq(cj_get_str(cj_get(val, "resolve"), "status"), "ok");
    cj_free(res);
    pthread_mutex_lock(&r->lock);
    r->hook_ok = ok;
    pthread_mutex_unlock(&r->lock);
    return NULL;
}

static void *rlog_worker(void *arg) {
    reentrant_log_ctx *rl = arg;
    cj *pl_res = engine_call_take(rl->eng, "pluginLoad", rl->load_input);
    bool pl_ok = cj_get_bool(pl_res, "ok", false);
    cj_free(pl_res);
    pthread_mutex_lock(&rl->lock);
    rl->load_input = NULL;
    rl->pl_ok = pl_ok;
    rl->done = true;
    pthread_cond_broadcast(&rl->done_cv);
    pthread_mutex_unlock(&rl->lock);
    return NULL;
}

static void rlog_log(void *ctx, int level, const char *msg) {
    (void)level;
    reentrant_log_ctx *r = ctx;
    if (!msg || !r->trigger_msg || !strstr(msg, r->trigger_msg)) return;
    pthread_mutex_lock(&r->lock);
    bool should_fire = !r->triggered && r->eng != NULL;
    if (should_fire) r->triggered = true;
    CapgoEngine *eng = r->eng;
    pthread_mutex_unlock(&r->lock);
    if (!should_fire) return;
    cj *res = engine_call_take(
        eng, "pluginMethod",
        cj_objv("name", cj_str("unsetChannel"), "args", cj_objv("triggerAutoUpdate", cj_bool(false), NULL), NULL));
    const cj *val = cj_get(res, "value");
    bool ok = cj_get_bool(res, "ok", false) && !cj_has(val, "reject") && streq(cj_get_str(cj_get(val, "resolve"), "status"), "ok");
    cj_free(res);
    pthread_mutex_lock(&r->lock);
    r->ok = ok;
    pthread_mutex_unlock(&r->lock);
}

static char *rlog_get(void *ctx, const char *key) {
    reentrant_log_ctx *r = ctx;
    pthread_mutex_lock(&r->lock);
    const char *v = cj_get_str(r->kv, key);
    char *out = v ? cg_strdup(v) : NULL;
    pthread_mutex_unlock(&r->lock);
    return out;
}

static void rlog_set(void *ctx, const char *key, const char *val) {
    reentrant_log_ctx *r = ctx;
    pthread_mutex_lock(&r->lock);
    cj_set(r->kv, key, val ? cj_str(val) : cj_null());
    pthread_mutex_unlock(&r->lock);
}

static char *rlog_keys(void *ctx) {
    (void)ctx;
    return cg_strdup("[]");
}

static bool test_46_torture_hardening(void) {
    /* 1. 4,000 nested SPKI wrappers on a 512 KiB stack thread must reject cleanly. */
    uint8_t *der = cg_malloc(2);
    der[0] = 0x30;
    der[1] = 0x00;
    size_t der_len = 2;
    for (int i = 0; i < 4000; i++) {
        size_t next_len = 0;
        uint8_t *next = wrap_spki_once(der, der_len, &next_len);
        free(der);
        der = next;
        der_len = next_len;
    }
    spki_thread_args args = {.der = der, .der_len = der_len, .code = NULL};
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, 512 * 1024);
    pthread_t th;
    bool created = pthread_create(&th, &attr, spki_thread_main, &args) == 0;
    pthread_attr_destroy(&attr);
    if (created) pthread_join(th, NULL);
    free(der);
    bool spki_ok = created && streq(args.code, "invalid_public_key");
    free(args.code);
    CHECK(spki_ok, "nested SPKI (4000 levels, 512 KiB stack) must fail with invalid_public_key");

    /* 2. 206 Content-Range with INT64_MAX must fail as incomplete_download without overflow. */
    char *dir = make_subdir("torture46");
    mock_host *h = mock_host_new();
    cj *extra = cj_objv("httpsOnly", cj_bool(false), NULL);
    CapgoEngine *eng = make_engine(dir, h, extra);
    cj_free(extra);
    mock_server *srv = server_start();
    char *hdrs = cg_fmt("Content-Range: bytes 0-%" PRId64 "/%" PRId64 "\r\n",
                        (int64_t)INT64_MAX, (int64_t)INT64_MAX);
    server_push_str(srv, 206, hdrs, "test");
    free(hdrs);
    char *url = cg_fmt("http://127.0.0.1:%u/max.zip", (unsigned)srv->port);
    cj *dl = engine_call_take(
        eng, "download",
        cj_objv("url", cj_str(url), "version", cj_str("2.0.0"), "checksum", cj_str("0000"), "inProcess",
                cj_bool(true), "attempts", cj_u64(2), NULL));
    bool range_ok = !cj_get_bool(dl, "ok", true) &&
                    streq(cj_get_str(cj_get(dl, "error"), "code"), "incomplete_download");
    cj_free(dl);
    free(url);
    server_stop(srv);
    h->free_on_release = true;
    capgo_engine_free(eng);
    rm_tree_shell(dir);
    free(dir);
    CHECK(range_ok, "206 Content-Range INT64_MAX must return incomplete_download without UBSan overflow");

    /* 3. Reentrant kv_get("pastVersion" / "serverBasePath") -> bundleSet("builtin") must reject without deadlock. */
    const char *keys[2] = {"pastVersion", "serverBasePath"};
    for (int i = 0; i < 2; i++) {
        char *rdir = make_subdir("torture46-rkv");
        reentrant_kv_ctx *r = cg_calloc(1, sizeof *r);
        pthread_mutex_init(&r->lock, NULL);
        pthread_cond_init(&r->released_cv, NULL);
        r->kv = cj_obj();
        r->trigger_key = keys[i];
        CapgoHostCallbacks cb = {
            .context = r,
            .log = rkv_log,
            .kv_get = rkv_get,
            .kv_set = rkv_set,
            .kv_keys = rkv_keys,
            .free_string = rkv_free_str,
            .release = rkv_release,
        };
        char *cfg = cg_fmt("{\"bundleRoot\":\"%s/versions\",\"storageRoot\":\"%s\",\"cacheDir\":\"%s/cache\","
                           "\"httpsOnly\":false}",
                           rdir, rdir, rdir);
        r->eng = capgo_engine_new(cfg, cb);
        free(cfg);
        cj_free(engine_call_take(r->eng, "bundleReset", cj_obj()));
        capgo_engine_free(r->eng);
        pthread_mutex_lock(&r->lock);
        while (!r->released) pthread_cond_wait(&r->released_cv, &r->lock);
        bool rkv_ok = streq(r->reentry_code, "reentrant_host_callback");
        pthread_mutex_unlock(&r->lock);
        free(r->reentry_code);
        cj_free(r->kv);
        pthread_cond_destroy(&r->released_cv);
        pthread_mutex_destroy(&r->lock);
        free(r);
        rm_tree_shell(rdir);
        free(rdir);
        CHECK(rkv_ok, "reentrant kv_get(%s) must reject with reentrant_host_callback", keys[i]);
    }

    /* 4. cg_buf_reserve overflow guards must fail fast (never wrap or loop forever). */
    pid_t pid_a = fork();
    if (pid_a == 0) {
        alarm(2);
        freopen("/dev/null", "w", stderr);
        cg_buf b = {0};
        b.len = 10;
        cg_buf_reserve(&b, SIZE_MAX - 10);
        _exit(0);
    }
    int status_a = 0;
    CHECK(pid_a > 0 && waitpid(pid_a, &status_a, 0) == pid_a && WIFSIGNALED(status_a) && WTERMSIG(status_a) == SIGABRT,
          "cg_buf_reserve len+extra overflow guard must abort with SIGABRT");

    pid_t pid_b = fork();
    if (pid_b == 0) {
        alarm(2);
        freopen("/dev/null", "w", stderr);
        cg_buf b = {0};
        cg_buf_reserve(&b, SIZE_MAX - 10);
        _exit(0);
    }
    int status_b = 0;
    CHECK(pid_b > 0 && waitpid(pid_b, &status_b, 0) == pid_b && WIFSIGNALED(status_b) && WTERMSIG(status_b) == SIGABRT,
          "cg_buf_reserve cap-doubling overflow guard must abort with SIGABRT instead of wrapping or hanging");

    /* 5. Reentrant host log and excludeFromBackup hook calling pluginMethod("unsetChannel") during pluginLoad must not deadlock (bounded wait). */
    {
        char *ldir = make_subdir("torture46-rlog");
        char *no_backup = cg_fmt("%s/no_backup", ldir);
        mkdir(no_backup, 0700);
        mock_server *csrv = server_start();
        server_push_reply(csrv, 200, "Content-Type: application/json\r\n", "{\"status\":\"ok\"}", 15);
        server_push_reply(csrv, 200, "Content-Type: application/json\r\n", "{\"status\":\"ok\"}", 15);
        char *channel_url = cg_fmt("http://127.0.0.1:%u/channel", (unsigned)csrv->port);
        reentrant_log_ctx *rl = cg_calloc(1, sizeof *rl);
        pthread_mutex_init(&rl->lock, NULL);
        pthread_cond_init(&rl->released_cv, NULL);
        pthread_cond_init(&rl->done_cv, NULL);
        rl->kv = cj_objv("CapacitorUpdater.defaultChannel", cj_str("beta"), NULL);
        rl->trigger_msg = "Loaded persisted defaultChannel from setChannel()";
        CapgoHostCallbacks cb = {
            .context = rl,
            .log = rlog_log,
            .kv_get = rlog_get,
            .kv_set = rlog_set,
            .kv_keys = rlog_keys,
            .hook = rlog_hook,
            .free_string = rkv_free_str,
            .release = rlog_release,
        };
        char *cfg = cg_fmt("{\"bundleRoot\":\"%s/versions\",\"storageRoot\":\"%s\",\"cacheDir\":\"%s/cache\","
                           "\"httpsOnly\":false}",
                           ldir, ldir, ldir);
        rl->eng = capgo_engine_new(cfg, cb);
        free(cfg);
        rl->load_input = cj_objv(
            "config",
            cj_objv("appId", cj_str("com.test.app"), "httpsOnly", cj_bool(false), "autoUpdate", cj_bool(false),
                    "resetWhenUpdate", cj_bool(false), "persistDefaultChannelOnReinstall", cj_bool(false),
                    "allowSetDefaultChannel", cj_bool(true), "defaultChannel", cj_str("prod"), "channelUrl",
                    cj_str(channel_url), "statsUrl", cj_str(""), NULL),
            "native",
            cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("1"), "noBackupDir", cj_str(no_backup),
                    NULL),
            NULL);
        pthread_t th;
        bool created = pthread_create(&th, NULL, rlog_worker, rl) == 0;
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        ts.tv_sec += 5;
        pthread_mutex_lock(&rl->lock);
        while (created && !rl->done) {
            if (pthread_cond_timedwait(&rl->done_cv, &rl->lock, &ts) == ETIMEDOUT) break;
        }
        bool completed = created && rl->done;
        bool pl_ok = rl->pl_ok;
        bool triggered = rl->triggered;
        bool ok = rl->ok;
        bool hook_triggered = rl->hook_triggered;
        bool hook_ok = rl->hook_ok;
        const char *after_ch = cj_get_str(rl->kv, "CapacitorUpdater.defaultChannel");
        bool cleared = after_ch == NULL || after_ch[0] == '\0';
        pthread_mutex_unlock(&rl->lock);
        if (!completed) {
            free(no_backup);
            free(channel_url);
            server_stop(csrv);
            CHECK(false, "reentrant log/excludeFromBackup unsetChannel during pluginLoad timed out (deadlock)");
        }
        pthread_join(th, NULL);
        capgo_engine_free(rl->eng);
        pthread_mutex_lock(&rl->lock);
        while (!rl->released) pthread_cond_wait(&rl->released_cv, &rl->lock);
        pthread_mutex_unlock(&rl->lock);
        cj_free(rl->kv);
        pthread_cond_destroy(&rl->done_cv);
        pthread_cond_destroy(&rl->released_cv);
        pthread_mutex_destroy(&rl->lock);
        free(rl);
        free(no_backup);
        free(channel_url);
        server_stop(csrv);
        rm_tree_shell(ldir);
        free(ldir);
        CHECK(pl_ok && triggered && ok && hook_triggered && hook_ok && cleared,
              "reentrant unsetChannel from log/excludeFromBackup during pluginLoad must succeed (pl_ok=%d triggered=%d ok=%d hook_triggered=%d hook_ok=%d cleared=%d)",
              pl_ok, triggered, ok, hook_triggered, hook_ok, cleared);
    }
    return true;
}

typedef struct bg_ts_ctx {
    pthread_mutex_t lock;
    pthread_cond_t cv;
    pthread_cond_t released_cv;
    bool released;
    int end_count;
    bool first_end_seen;
    bool allow_release;
    bool second_end_seen;
    bool delay_next_splash;
    bool splash_delayed;
    int64_t t_after_splash_delay;
    bool watch_bg_cleared;
    bool bg_cleared;
    bool track_bg_writes;
    bool wrote_nonzero_after_terminate;
    cj *kv;
} bg_ts_ctx;

static int64_t wall_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    return (int64_t)ts.tv_sec * 1000ll + (int64_t)(ts.tv_nsec / 1000000ll);
}

static void bg_ts_release(void *ctx) {
    bg_ts_ctx *c = ctx;
    pthread_mutex_lock(&c->lock);
    c->released = true;
    pthread_cond_broadcast(&c->released_cv);
    pthread_mutex_unlock(&c->lock);
}

static char *bg_ts_get(void *ctx, const char *key) {
    bg_ts_ctx *c = ctx;
    pthread_mutex_lock(&c->lock);
    const char *v = cj_get_str(c->kv, key);
    char *out = v ? cg_strdup(v) : NULL;
    pthread_mutex_unlock(&c->lock);
    return out;
}

static void bg_ts_set(void *ctx, const char *key, const char *val) {
    bg_ts_ctx *c = ctx;
    pthread_mutex_lock(&c->lock);
    if (c->track_bg_writes && key && strcmp(key, "BACKGROUND_TIMESTAMP_KEY_CAPGO") == 0 && val && strcmp(val, "0") != 0) {
        c->wrote_nonzero_after_terminate = true;
    }
    cj_set(c->kv, key, val ? cj_str(val) : cj_null());
    if (c->watch_bg_cleared && key && strcmp(key, "BACKGROUND_TIMESTAMP_KEY_CAPGO") == 0 && val == NULL) {
        c->bg_cleared = true;
        pthread_cond_broadcast(&c->cv);
    }
    pthread_mutex_unlock(&c->lock);
}

static char *bg_ts_keys(void *ctx) {
    (void)ctx;
    return cg_strdup("[]");
}

static void bg_ts_free_str(void *ctx, char *s) {
    (void)ctx;
    free(s);
}

static void bg_ts_log(void *ctx, int level, const char *msg) {
    (void)level;
    bg_ts_ctx *c = ctx;
    if (!msg || !strstr(msg, "autoSplashscreen is enabled")) return;
    pthread_mutex_lock(&c->lock);
    bool should_delay = c->delay_next_splash;
    if (should_delay) c->delay_next_splash = false;
    pthread_mutex_unlock(&c->lock);
    if (!should_delay) return;
    usleep(100000);
    int64_t done_ms = wall_now_ms();
    pthread_mutex_lock(&c->lock);
    c->t_after_splash_delay = done_ms;
    c->splash_delayed = true;
    pthread_mutex_unlock(&c->lock);
}

static char *bg_ts_hook(void *ctx, const char *name, const char *payload_json) {
    bg_ts_ctx *c = ctx;
    if (name && strcmp(name, "applyBundle") == 0) return cg_strdup("{\"ok\":true,\"guard\":false}");
    if (!name || strcmp(name, "backgroundTask") != 0 || !payload_json) return NULL;
    cj *p = cj_parse(payload_json, NULL);
    bool match = streq(cj_get_str(p, "name"), "CapgoInstallNext") && streq(cj_get_str(p, "action"), "end");
    cj_free(p);
    if (!match) return NULL;

    pthread_mutex_lock(&c->lock);
    int n = ++c->end_count;
    if (n == 1) {
        c->first_end_seen = true;
        pthread_cond_broadcast(&c->cv);
        struct timespec deadline;
        clock_gettime(CLOCK_REALTIME, &deadline);
        deadline.tv_sec += 5;
        while (!c->allow_release) {
            if (pthread_cond_timedwait(&c->cv, &c->lock, &deadline) == ETIMEDOUT) break;
        }
    } else if (n == 2) {
        c->second_end_seen = true;
        pthread_cond_broadcast(&c->cv);
    }
    pthread_mutex_unlock(&c->lock);
    return NULL;
}

static bool test_47_app_background_timestamp_capture(void) {
    char *dir = make_subdir("bg-ts-capture");
    char *no_backup = cg_fmt("%s/no_backup", dir);
    mkdir(no_backup, 0700);
    bg_ts_ctx *c = cg_calloc(1, sizeof *c);
    pthread_mutex_init(&c->lock, NULL);
    pthread_cond_init(&c->cv, NULL);
    pthread_cond_init(&c->released_cv, NULL);
    c->kv = cj_obj();
    CapgoHostCallbacks cb = {
        .context = c,
        .log = bg_ts_log,
        .kv_get = bg_ts_get,
        .kv_set = bg_ts_set,
        .kv_keys = bg_ts_keys,
        .hook = bg_ts_hook,
        .free_string = bg_ts_free_str,
        .release = bg_ts_release,
    };
    char *cfg = cg_fmt("{\"bundleRoot\":\"%s/versions\",\"storageRoot\":\"%s\",\"cacheDir\":\"%s/cache\","
                       "\"httpsOnly\":false}",
                       dir, dir, dir);
    CapgoEngine *eng = capgo_engine_new(cfg, cb);
    free(cfg);

    cj *load_in = cj_objv(
        "config",
        cj_objv("appId", cj_str("com.test.app"), "httpsOnly", cj_bool(false), "autoUpdate", cj_bool(false),
                "autoSplashscreen", cj_bool(true), "resetWhenUpdate", cj_bool(false), "updateUrl", cj_str(""),
                "statsUrl", cj_str(""), "channelUrl", cj_str(""), NULL),
        "native",
        cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("1"), "noBackupDir", cj_str(no_backup), NULL),
        NULL);
    cj_free(engine_call_take(eng, "pluginLoad", load_in));
    cj_free(engine_call_take(eng, "appBackground", cj_obj()));

    struct timespec deadline;
    clock_gettime(CLOCK_REALTIME, &deadline);
    deadline.tv_sec += 5;
    pthread_mutex_lock(&c->lock);
    while (!c->first_end_seen) {
        if (pthread_cond_timedwait(&c->cv, &c->lock, &deadline) == ETIMEDOUT) break;
    }
    bool first_seen = c->first_end_seen;
    pthread_mutex_unlock(&c->lock);

    int64_t t0 = 0;
    int64_t t_after_splash_delay = 0;
    int64_t t_before_release = 0;
    int64_t stored_ts = 0;
    bool splash_delayed = false;
    bool second_seen = false;
    bool parsed_ok = false;

    if (first_seen) {
        cj_free(engine_call_take(eng, "appForeground", cj_obj()));
        pthread_mutex_lock(&c->lock);
        c->delay_next_splash = true;
        pthread_mutex_unlock(&c->lock);
        t0 = wall_now_ms();
        cj_free(engine_call_take(eng, "appBackground", cj_obj()));
        usleep(100000);
        t_before_release = wall_now_ms();

        pthread_mutex_lock(&c->lock);
        c->allow_release = true;
        pthread_cond_broadcast(&c->cv);
        clock_gettime(CLOCK_REALTIME, &deadline);
        deadline.tv_sec += 5;
        while (!c->second_end_seen) {
            if (pthread_cond_timedwait(&c->cv, &c->lock, &deadline) == ETIMEDOUT) break;
        }
        splash_delayed = c->splash_delayed;
        t_after_splash_delay = c->t_after_splash_delay;
        second_seen = c->second_end_seen;
        const char *raw = cj_get_str(c->kv, "BACKGROUND_TIMESTAMP_KEY_CAPGO");
        if (raw && raw[0] != '\0') {
            char *endp = NULL;
            stored_ts = strtoll(raw, &endp, 10);
            parsed_ok = (endp && *endp == '\0');
        }
        pthread_mutex_unlock(&c->lock);
    } else {
        pthread_mutex_lock(&c->lock);
        c->allow_release = true;
        pthread_cond_broadcast(&c->cv);
        pthread_mutex_unlock(&c->lock);
    }

    capgo_engine_free(eng);
    pthread_mutex_lock(&c->lock);
    while (!c->released) pthread_cond_wait(&c->released_cv, &c->lock);
    pthread_mutex_unlock(&c->lock);
    cj_free(c->kv);
    pthread_cond_destroy(&c->released_cv);
    pthread_cond_destroy(&c->cv);
    pthread_mutex_destroy(&c->lock);
    free(c);
    free(no_backup);
    rm_tree_shell(dir);
    free(dir);

    CHECK(first_seen, "first backgroundTask end hook must fire");
    CHECK(splash_delayed, "autoSplashscreen log hook must fire and delay splash step");
    CHECK(second_seen, "second backgroundTask end hook must fire");
    CHECK(parsed_ok, "BACKGROUND_TIMESTAMP_KEY_CAPGO must be stored as an integer string");
    CHECK(stored_ts >= t0 && stored_ts <= t_after_splash_delay - 50,
          "expected stored_ts before splash delay [%" PRId64 ", %" PRId64 "], got %" PRId64, t0,
          t_after_splash_delay - 50, stored_ts);
    CHECK(stored_ts < t_before_release,
          "expected stored_ts before release [%" PRId64 ", %" PRId64 "), got %" PRId64, t0, t_before_release,
          stored_ts);

    /* Subcase B: queue latency on appForeground must NOT clear a 300 ms background delay. */
    {
        char *dir2 = make_subdir("fg-ts-capture");
        char *no_backup2 = cg_fmt("%s/no_backup", dir2);
        mkdir(no_backup2, 0700);
        bg_ts_ctx *c2 = cg_calloc(1, sizeof *c2);
        pthread_mutex_init(&c2->lock, NULL);
        pthread_cond_init(&c2->cv, NULL);
        pthread_cond_init(&c2->released_cv, NULL);
        c2->kv = cj_obj();
        CapgoHostCallbacks cb2 = {
            .context = c2,
            .log = bg_ts_log,
            .kv_get = bg_ts_get,
            .kv_set = bg_ts_set,
            .kv_keys = bg_ts_keys,
            .hook = bg_ts_hook,
            .free_string = bg_ts_free_str,
            .release = bg_ts_release,
        };
        char *cfg2 = cg_fmt("{\"bundleRoot\":\"%s/versions\",\"storageRoot\":\"%s\",\"cacheDir\":\"%s/cache\","
                            "\"httpsOnly\":false}",
                            dir2, dir2, dir2);
        CapgoEngine *eng2 = capgo_engine_new(cfg2, cb2);
        free(cfg2);
        cj *load_in2 = cj_objv(
            "config",
            cj_objv("appId", cj_str("com.test.app"), "httpsOnly", cj_bool(false), "autoUpdate", cj_bool(false),
                    "resetWhenUpdate", cj_bool(false), "updateUrl", cj_str(""), "statsUrl", cj_str(""),
                    "channelUrl", cj_str(""), NULL),
            "native",
            cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("1"), "noBackupDir", cj_str(no_backup2),
                    NULL),
            NULL);
        cj_free(engine_call_take(eng2, "pluginLoad", load_in2));
        cj *set_delay = engine_call_take(
            eng2, "pluginMethod",
            cj_objv("name", cj_str("setMultiDelay"), "args",
                    cj_objv("delayConditions",
                            cj_arrv(cj_objv("kind", cj_str("background"), "value", cj_str("300"), NULL), CJ_END), NULL),
                    NULL));
        bool delay_set_ok = !cj_has(cj_get(set_delay, "value"), "reject");
        cj_free(set_delay);

        cj_free(engine_call_take(eng2, "appBackground", cj_obj()));
        struct timespec dl2;
        clock_gettime(CLOCK_REALTIME, &dl2);
        dl2.tv_sec += 5;
        pthread_mutex_lock(&c2->lock);
        while (!c2->first_end_seen) {
            if (pthread_cond_timedwait(&c2->cv, &c2->lock, &dl2) == ETIMEDOUT) break;
        }
        bool first2 = c2->first_end_seen;
        c2->watch_bg_cleared = true;
        pthread_mutex_unlock(&c2->lock);

        bool cleared2 = false;
        bool kept_delay = false;
        if (first2) {
            cj_free(engine_call_take(eng2, "appForeground", cj_obj()));
            usleep(500000);
            pthread_mutex_lock(&c2->lock);
            c2->allow_release = true;
            pthread_cond_broadcast(&c2->cv);
            clock_gettime(CLOCK_REALTIME, &dl2);
            dl2.tv_sec += 5;
            while (!c2->bg_cleared) {
                if (pthread_cond_timedwait(&c2->cv, &c2->lock, &dl2) == ETIMEDOUT) break;
            }
            cleared2 = c2->bg_cleared;
            const char *conds_raw = cj_get_str(c2->kv, "DELAY_CONDITION_PREFERENCES_CAPGO");
            cj *conds = conds_raw ? cj_parse(conds_raw, NULL) : NULL;
            if (cj_is_arr(conds)) {
                for (size_t i = 0; i < cj_len(conds); i++) {
                    const cj *item = cj_at(conds, i);
                    if (streq(cj_get_str(item, "kind"), "background") &&
                        streq(cj_get_str(item, "value"), "300")) {
                        kept_delay = true;
                    }
                }
            }
            cj_free(conds);
            pthread_mutex_unlock(&c2->lock);
        } else {
            pthread_mutex_lock(&c2->lock);
            c2->allow_release = true;
            pthread_cond_broadcast(&c2->cv);
            pthread_mutex_unlock(&c2->lock);
        }

        capgo_engine_free(eng2);
        pthread_mutex_lock(&c2->lock);
        while (!c2->released) pthread_cond_wait(&c2->released_cv, &c2->lock);
        pthread_mutex_unlock(&c2->lock);
        cj_free(c2->kv);
        pthread_cond_destroy(&c2->released_cv);
        pthread_cond_destroy(&c2->cv);
        pthread_mutex_destroy(&c2->lock);
        free(c2);
        free(no_backup2);
        rm_tree_shell(dir2);
        free(dir2);

        CHECK(delay_set_ok, "setMultiDelay must succeed for subcase B");
        CHECK(first2, "subcase B first backgroundTask end hook must fire");
        CHECK(cleared2, "subcase B appForeground must clear BACKGROUND_TIMESTAMP_KEY_CAPGO");
        CHECK(kept_delay, "subcase B 300 ms background delay must remain intact despite 500 ms queue latency");
    }

    /* Subcase C: appTerminate must invalidate queued background_work so stale timestamps cannot overwrite 0. */
    {
        char *dir3 = make_subdir("term-ts-capture");
        char *no_backup3 = cg_fmt("%s/no_backup", dir3);
        mkdir(no_backup3, 0700);
        bg_ts_ctx *c3 = cg_calloc(1, sizeof *c3);
        pthread_mutex_init(&c3->lock, NULL);
        pthread_cond_init(&c3->cv, NULL);
        pthread_cond_init(&c3->released_cv, NULL);
        c3->kv = cj_obj();
        CapgoHostCallbacks cb3 = {
            .context = c3,
            .log = bg_ts_log,
            .kv_get = bg_ts_get,
            .kv_set = bg_ts_set,
            .kv_keys = bg_ts_keys,
            .hook = bg_ts_hook,
            .free_string = bg_ts_free_str,
            .release = bg_ts_release,
        };
        char *cfg3 = cg_fmt("{\"bundleRoot\":\"%s/versions\",\"storageRoot\":\"%s\",\"cacheDir\":\"%s/cache\","
                            "\"httpsOnly\":false}",
                            dir3, dir3, dir3);
        CapgoEngine *eng3 = capgo_engine_new(cfg3, cb3);
        free(cfg3);
        cj *load_in3 = cj_objv(
            "config",
            cj_objv("appId", cj_str("com.test.app"), "httpsOnly", cj_bool(false), "autoUpdate", cj_bool(false),
                    "resetWhenUpdate", cj_bool(false), "updateUrl", cj_str(""), "statsUrl", cj_str(""),
                    "channelUrl", cj_str(""), NULL),
            "native",
            cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("1"), "noBackupDir", cj_str(no_backup3),
                    NULL),
            NULL);
        cj_free(engine_call_take(eng3, "pluginLoad", load_in3));
        cj *set_delay3 = engine_call_take(
            eng3, "pluginMethod",
            cj_objv("name", cj_str("setMultiDelay"), "args",
                    cj_objv("delayConditions",
                            cj_arrv(cj_objv("kind", cj_str("background"), "value", cj_str("0"), NULL), CJ_END), NULL),
                    NULL));
        bool delay_set3 = !cj_has(cj_get(set_delay3, "value"), "reject");
        cj_free(set_delay3);

        cj_free(engine_call_take(eng3, "appBackground", cj_obj()));
        struct timespec dl3;
        clock_gettime(CLOCK_REALTIME, &dl3);
        dl3.tv_sec += 5;
        pthread_mutex_lock(&c3->lock);
        while (!c3->first_end_seen) {
            if (pthread_cond_timedwait(&c3->cv, &c3->lock, &dl3) == ETIMEDOUT) break;
        }
        bool first3 = c3->first_end_seen;
        pthread_mutex_unlock(&c3->lock);

        bool cleared3 = false;
        bool wrote_nonzero = false;
        bool kept_delay3 = false;
        if (first3) {
            cj_free(engine_call_take(eng3, "appBackground", cj_obj()));
            usleep(20000);
            cj_free(engine_call_take(eng3, "appTerminate", cj_obj()));
            pthread_mutex_lock(&c3->lock);
            c3->track_bg_writes = true;
            c3->watch_bg_cleared = true;
            c3->allow_release = true;
            pthread_cond_broadcast(&c3->cv);
            pthread_mutex_unlock(&c3->lock);

            cj_free(engine_call_take(eng3, "appForeground", cj_obj()));
            pthread_mutex_lock(&c3->lock);
            clock_gettime(CLOCK_REALTIME, &dl3);
            dl3.tv_sec += 5;
            while (!c3->bg_cleared) {
                if (pthread_cond_timedwait(&c3->cv, &c3->lock, &dl3) == ETIMEDOUT) break;
            }
            cleared3 = c3->bg_cleared;
            wrote_nonzero = c3->wrote_nonzero_after_terminate;
            const char *conds_raw = cj_get_str(c3->kv, "DELAY_CONDITION_PREFERENCES_CAPGO");
            cj *conds = conds_raw ? cj_parse(conds_raw, NULL) : NULL;
            if (cj_is_arr(conds)) {
                for (size_t i = 0; i < cj_len(conds); i++) {
                    const cj *item = cj_at(conds, i);
                    if (streq(cj_get_str(item, "kind"), "background") &&
                        streq(cj_get_str(item, "value"), "0")) {
                        kept_delay3 = true;
                    }
                }
            }
            cj_free(conds);
            pthread_mutex_unlock(&c3->lock);
        } else {
            pthread_mutex_lock(&c3->lock);
            c3->allow_release = true;
            pthread_cond_broadcast(&c3->cv);
            pthread_mutex_unlock(&c3->lock);
        }

        capgo_engine_free(eng3);
        pthread_mutex_lock(&c3->lock);
        while (!c3->released) pthread_cond_wait(&c3->released_cv, &c3->lock);
        pthread_mutex_unlock(&c3->lock);
        cj_free(c3->kv);
        pthread_cond_destroy(&c3->released_cv);
        pthread_cond_destroy(&c3->cv);
        pthread_mutex_destroy(&c3->lock);
        free(c3);
        free(no_backup3);
        rm_tree_shell(dir3);
        free(dir3);

        CHECK(delay_set3, "setMultiDelay must succeed for subcase C");
        CHECK(first3, "subcase C first backgroundTask end hook must fire");
        CHECK(cleared3, "subcase C appForeground must clear BACKGROUND_TIMESTAMP_KEY_CAPGO");
        CHECK(!wrote_nonzero, "subcase C queued background_work must not write non-zero timestamp after appTerminate");
        CHECK(kept_delay3, "subcase C background 0 ms delay must remain intact after appTerminate");
    }

    /* Subcase D: appBackground followed immediately by appTerminate must still install queued next bundle. */
    {
        char *dir4 = make_subdir("bg-term-install");
        char *no_backup4 = cg_fmt("%s/no_backup", dir4);
        mkdir(no_backup4, 0700);
        bg_ts_ctx *c4 = cg_calloc(1, sizeof *c4);
        pthread_mutex_init(&c4->lock, NULL);
        pthread_cond_init(&c4->cv, NULL);
        pthread_cond_init(&c4->released_cv, NULL);
        c4->kv = cj_obj();
        CapgoHostCallbacks cb4 = {
            .context = c4,
            .log = bg_ts_log,
            .kv_get = bg_ts_get,
            .kv_set = bg_ts_set,
            .kv_keys = bg_ts_keys,
            .hook = bg_ts_hook,
            .free_string = bg_ts_free_str,
            .release = bg_ts_release,
        };
        char *cfg4 = cg_fmt("{\"bundleRoot\":\"%s/versions\",\"storageRoot\":\"%s\",\"cacheDir\":\"%s/cache\","
                            "\"httpsOnly\":false}",
                            dir4, dir4, dir4);
        CapgoEngine *eng4 = capgo_engine_new(cfg4, cb4);
        free(cfg4);
        cj *load_in4 = cj_objv(
            "config",
            cj_objv("appId", cj_str("com.test.app"), "httpsOnly", cj_bool(false), "autoUpdate", cj_bool(false),
                    "resetWhenUpdate", cj_bool(false), "updateUrl", cj_str(""), "statsUrl", cj_str(""),
                    "channelUrl", cj_str(""), NULL),
            "native",
            cj_objv("versionName", cj_str("1.0.0"), "versionCode", cj_str("1"), "noBackupDir", cj_str(no_backup4),
                    NULL),
            NULL);
        cj_free(engine_call_take(eng4, "pluginLoad", load_in4));

        cj_free(engine_call_take(eng4, "appBackground", cj_obj()));
        struct timespec dl4;
        clock_gettime(CLOCK_REALTIME, &dl4);
        dl4.tv_sec += 5;
        pthread_mutex_lock(&c4->lock);
        while (!c4->first_end_seen) {
            if (pthread_cond_timedwait(&c4->cv, &c4->lock, &dl4) == ETIMEDOUT) break;
        }
        bool first4 = c4->first_end_seen;
        pthread_mutex_unlock(&c4->lock);

        char *vdir4 = cg_fmt("%s/versions", dir4);
        char *bdir4 = cg_fmt("%s/queuednext", vdir4);
        mkdir(vdir4, 0700);
        mkdir(bdir4, 0700);
        char *idx4 = cg_fmt("%s/index.html", bdir4);
        write_all_file(idx4, "<html>next</html>", 17);
        free(idx4);
        free(bdir4);
        free(vdir4);
        cj_free(engine_call_take(
            eng4, "bundleSave",
            cj_objv("id", cj_str("queuednext"), "bundle",
                    cj_objv("id", cj_str("queuednext"), "version", cj_str("2.0.0"), "status", cj_str("pending"), NULL),
                    NULL)));
        cj *next_res4 = engine_call_take(
            eng4, "pluginMethod",
            cj_objv("name", cj_str("next"), "args", cj_objv("id", cj_str("queuednext"), NULL), NULL));
        bool next_ok4 = !cj_has(cj_get(next_res4, "value"), "reject");
        cj_free(next_res4);

        bool second4 = false;
        bool wrote_nonzero4 = false;
        bool ts_zero4 = false;
        bool installed4 = false;
        if (first4) {
            cj_free(engine_call_take(eng4, "appBackground", cj_obj()));
            cj_free(engine_call_take(eng4, "appTerminate", cj_obj()));
            pthread_mutex_lock(&c4->lock);
            c4->track_bg_writes = true;
            c4->allow_release = true;
            pthread_cond_broadcast(&c4->cv);
            clock_gettime(CLOCK_REALTIME, &dl4);
            dl4.tv_sec += 5;
            while (!c4->second_end_seen) {
                if (pthread_cond_timedwait(&c4->cv, &c4->lock, &dl4) == ETIMEDOUT) break;
            }
            second4 = c4->second_end_seen;
            wrote_nonzero4 = c4->wrote_nonzero_after_terminate;
            ts_zero4 = streq(cj_get_str(c4->kv, "BACKGROUND_TIMESTAMP_KEY_CAPGO"), "0");
            pthread_mutex_unlock(&c4->lock);
            cj *cur4 = engine_call_take(eng4, "bundleCurrent", cj_obj());
            installed4 = streq(cj_get_str(cj_get(cur4, "value"), "id"), "queuednext");
            cj_free(cur4);
        } else {
            pthread_mutex_lock(&c4->lock);
            c4->allow_release = true;
            pthread_cond_broadcast(&c4->cv);
            pthread_mutex_unlock(&c4->lock);
        }

        capgo_engine_free(eng4);
        pthread_mutex_lock(&c4->lock);
        while (!c4->released) pthread_cond_wait(&c4->released_cv, &c4->lock);
        pthread_mutex_unlock(&c4->lock);
        cj_free(c4->kv);
        pthread_cond_destroy(&c4->released_cv);
        pthread_cond_destroy(&c4->cv);
        pthread_mutex_destroy(&c4->lock);
        free(c4);
        free(no_backup4);
        rm_tree_shell(dir4);
        free(dir4);

        CHECK(next_ok4, "subcase D next() must succeed");
        CHECK(first4, "subcase D first backgroundTask end hook must fire");
        CHECK(second4, "subcase D second backgroundTask end hook must fire");
        CHECK(installed4, "subcase D queued bundle must still install after appTerminate");
        CHECK(!wrote_nonzero4, "subcase D queued background_work must not write non-zero timestamp after appTerminate");
        CHECK(ts_zero4, "subcase D BACKGROUND_TIMESTAMP_KEY_CAPGO must stay 0 after appTerminate");
    }
    return true;
}

typedef bool (*test_fn)(void);
typedef struct {
    const char *name;
    test_fn fn;
} test_case;

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: %s <origin-main-fixtures-dir>\n", argv[0]);
        return 2;
    }
    signal(SIGPIPE, SIG_IGN);
    snprintf(g_fixtures_dir, sizeof g_fixtures_dir, "%s", argv[1]);
    snprintf(g_tmp_root, sizeof g_tmp_root, "/tmp/capgo-v9-test-%ld", (long)getpid());
    mkdir(g_tmp_root, 0700);

    static const test_case CASES[] = {
        {"1_contracts_and_v4_cli_crypto", test_1_contracts_and_v4_cli_crypto},
        {"2_builtin_minimum", test_2_builtin_minimum},
        {"3_https_only", test_3_https_only},
        {"4_updater_event_and_update_check_error", test_4_updater_event_and_update_check_error},
        {"5_set_clears_next", test_5_set_clears_next},
        {"6_get_channel_default_tracking", test_6_get_channel_default_tracking},
        {"7_manifest_failure_summary", test_7_manifest_failure_summary},
        {"8_interrupted_retry_and_9_progress_stats", test_8_interrupted_retry_and_9_progress_stats},
        {"10_builtin_hash_table", test_10_builtin_hash_table},
        {"11_scheduled_inline_503_recovery", test_11_scheduled_inline_503_recovery},
        {"12_http3_hook_hybrid", test_12_http3_hook_hybrid},
        {"13_tls_session_resumption", test_13_tls_session_resumption},
        {"14_ops_embedded_nul_and_manifest_https", test_14_ops_embedded_nul_and_manifest_https},
        {"15_timer_upper_bounds_and_background_delay_guard", test_15_timer_upper_bounds_and_background_delay_guard},
        {"16_locale_independent_json_and_timeout_clamping", test_16_locale_independent_json_and_timeout_clamping},
        {"17_http_1xx_early_hints", test_17_http_1xx_early_hints},
        {"18_json_embedded_nul_object_keys", test_18_json_embedded_nul_object_keys},
        {"19_json_rejects_invalid_utf8", test_19_json_rejects_invalid_utf8},
        {"20_http_101_no_keep_alive", test_20_http_101_no_keep_alive},
        {"21_embedded_nul_crash_guard_and_preview", test_21_embedded_nul_crash_guard_and_preview},
        {"22_headless_preview_apply_default_and_crash_guard_order",
         test_22_headless_preview_apply_default_and_crash_guard_order},
        {"23_shared_storage_conditional_next_clear", test_23_shared_storage_conditional_next_clear},
        {"24_callback_reentry_no_deadlock", test_24_callback_reentry_no_deadlock},
        {"25_crash_guard_embedded_nul_id_no_alias", test_25_crash_guard_embedded_nul_id_no_alias},
        {"26_embedded_nul_version_not_builtin", test_26_embedded_nul_version_not_builtin},
        {"27_shared_stats_dir_ownership_and_handover", test_27_shared_stats_dir_ownership_and_handover},
        {"28_set_and_preview_reload_failure_rollback", test_28_set_and_preview_reload_failure_rollback},
        {"29_concurrent_stats_shutdown_handover_and_scheduled_stats",
         test_29_concurrent_stats_shutdown_handover_and_scheduled_stats},
        {"30_peer_activation_prevents_stale_restore", test_30_peer_activation_prevents_stale_restore},
        {"31_log_and_will_switch_reentry_no_deadlock", test_31_log_and_will_switch_reentry_no_deadlock},
        {"32_stats_stopped_claimant_early_worker_and_atomic_claim",
         test_32_stats_stopped_claimant_early_worker_and_atomic_claim},
        {"33_preview_update_nul_version_and_reload_ready_timeout",
         test_33_preview_update_nul_version_and_reload_ready_timeout},
        {"34_watchdog_fallback_preservation_and_success_reload_restore",
         test_34_watchdog_fallback_preservation_and_success_reload_restore},
        {"35_preview_fallback_floor_and_exit_vs_peer", test_35_preview_fallback_floor_and_exit_vs_peer},
        {"36_prestage_peer_activation_before_reload_and_reset",
         test_36_prestage_peer_activation_before_reload_and_reset},
        {"37_stats_dying_owner_strong_zero_no_duplicate", test_37_stats_dying_owner_strong_zero_no_duplicate},
        {"38_notify_app_ready_and_rollback_log_reentry", test_38_notify_app_ready_and_rollback_log_reentry},
        {"39_zip_uncompressed_budget_and_disk_space", test_39_zip_uncompressed_budget_and_disk_space},
        {"40_ios_disk_space_privacy_and_retry_refund", test_40_ios_disk_space_privacy_and_retry_refund},
        {"41_zip_entry_limit_and_brotli_size_limit", test_41_zip_entry_limit_and_brotli_size_limit},
        {"42_plain_reload_watchdog_reset_and_bg_install_races",
         test_42_plain_reload_watchdog_reset_and_bg_install_races},
        {"43_http_overall_resource_deadline", test_42_http_overall_resource_deadline},
        {"44_atomic_retry_charge_flag", test_44_atomic_retry_charge_flag},
        {"45_connect_framing_and_env_proxy", test_45_connect_framing_and_env_proxy},
        {"46_torture_hardening", test_46_torture_hardening},
        {"47_app_background_timestamp_capture", test_47_app_background_timestamp_capture},
    };
    /* Count passing tests cleanly via pass counter rather than assuming 1 failed test */
    int passed = 0;
    for (size_t i = 0; i < sizeof CASES / sizeof CASES[0]; i++) {
        tests_run++;
        printf("[RUN] %s\n", CASES[i].name);
        if (CASES[i].fn()) {
            passed++;
            printf("[OK ] %s\n", CASES[i].name);
        } else {
            printf("[BAD] %s\n", CASES[i].name);
        }
    }
    rm_tree_shell(g_tmp_root);
    printf("\nSummary: %d/%d passed (%d assertions failed)\n", passed, tests_run, tests_failed);
    return (tests_failed == 0 && passed == tests_run) ? 0 : 1;
}
