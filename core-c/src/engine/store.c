/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/* Bundle store (Rust engine/store.rs). */

#include "engine/store.h"

#include <ctype.h>
#include <inttypes.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "engine/engine.h"
#include "engine/fsutil.h"
#include "engine/scheduled.h"
#include "engine/stats.h"
#include "paths.h"
#include "policy.h"

#define DELETE_PACE_MS 75

/* ---------------------------------------------------------------- small types */

void cg_bundle_list_push(cg_bundle_list *list, cg_bundle_info *info) {
    if (list->len == list->cap) {
        list->cap = list->cap ? list->cap * 2 : 8;
        list->items = cg_realloc(list->items, list->cap * sizeof(cg_bundle_info));
    }
    list->items[list->len++] = *info;
    memset(info, 0, sizeof *info);
}

void cg_bundle_list_clear(cg_bundle_list *list) {
    for (size_t i = 0; i < list->len; i++) cg_bundle_info_clear(&list->items[i]);
    free(list->items);
    list->items = NULL;
    list->len = list->cap = 0;
}

void cg_reset_state_clear(cg_reset_state *state) {
    free(state->current_bundle_path);
    free(state->fallback_bundle_id);
    free(state->next_bundle_id);
    memset(state, 0, sizeof *state);
}

static int compare_strings(const void *a, const void *b) {
    return strcmp(*(char *const *)a, *(char *const *)b);
}

/* Sorts and removes duplicates (BTreeSet / sort + dedup). */
static void sort_dedup(cg_strs *list) {
    if (list->len < 2) return;
    qsort(list->items, list->len, sizeof(char *), compare_strings);
    size_t out = 1;
    for (size_t i = 1; i < list->len; i++) {
        if (strcmp(list->items[i], list->items[out - 1]) == 0) {
            free(list->items[i]);
        } else {
            list->items[out++] = list->items[i];
        }
    }
    list->len = out;
}

/* ---------------------------------------------------------------- free functions */

char *cg_store_random_id(void) { return cg_fsutil_random_id(); }

static bool is_stored_bundle_id(const char *key, const char *suffix) {
    if (!cg_ends_with(key, suffix)) return false;
    size_t len = strlen(key) - strlen(suffix);
    if (len != 10) return false;
    for (size_t i = 0; i < len; i++)
        if (!isalnum((unsigned char)key[i])) return false;
    return true;
}

char *cg_store_resolve_inside(const char *root, const char *relative, cg_error *err) {
    char *resolved = cg_paths_resolve_path_inside(root, relative, err);
    if (!resolved) return NULL;
    char *canonical_root = cg_fsutil_canonicalize(root);
    char *canonical_target = canonical_root ? cg_fsutil_canonicalize(resolved) : NULL;
    bool escapes = canonical_root && canonical_target &&
                   (strcmp(canonical_target, canonical_root) == 0 ||
                    !cg_fsutil_path_starts_with(canonical_target, canonical_root));
    free(canonical_root);
    free(canonical_target);
    if (escapes) {
        free(resolved);
        cg_err_set(err, "escapes_base", "Path escapes base directory: %s", relative);
        return NULL;
    }
    return resolved;
}

bool cg_store_remove_path(const char *path, cg_error *err) { return cg_fsutil_remove_path(path, err); }

/* fs::read_dir names as a list; false when the directory cannot be read. */
static bool read_dir(const char *path, cg_strs *out) {
    cg_error err = CG_ERROR_INIT;
    size_t len = 0;
    char **names = cg_fsutil_read_dir(path, &len, &err);
    cg_err_clear(&err);
    if (!names) return false;
    *out = (cg_strs){.items = names, .len = len, .cap = len};
    return true;
}

/* ---------------------------------------------------------------- kv helpers */

static char *kv(cg_engine *engine, const char *key) { return cg_host_kv_get(&engine->host, key, NULL); }

static char *kv_or(cg_engine *engine, const char *key, const char *fallback) {
    return cg_host_kv_get(&engine->host, key, fallback);
}

static void kv_put(cg_engine *engine, const char *key, const char *value) {
    cg_host_kv_set(&engine->host, key, value);
}

/* kv_put on a key of the config (CG_CONFIG_DUP field). */
#define KV_PUT_KEY(engine, field, value)                                                                             \
    do {                                                                                                             \
        char *key_ = CG_CONFIG_DUP(engine, field);                                                                   \
        kv_put(engine, key_, value);                                                                                 \
        free(key_);                                                                                                  \
    } while (0)

static char *info_key(cg_engine *engine, const char *id) {
    char *suffix = CG_CONFIG_DUP(engine, keys.info_suffix);
    char *key = cg_fmt("%s%s", id, suffix);
    free(suffix);
    return key;
}

/* Quiet helpers never call host.log so callers holding storage_lock / active_bundle_lock /
 * next_bundle_lock cannot re-enter engine APIs through a host log hook. */
static void get_bundle_info_quiet(cg_engine *engine, const char *id, cg_bundle_info *out) {
    if (!id) id = CG_BUNDLE_VERSION_UNKNOWN;
    if (strcmp(id, CG_BUNDLE_ID_BUILTIN) == 0) {
        char *version_build = CG_CONFIG_DUP(engine, version_build);
        cg_bundle_info_init(out, CG_BUNDLE_ID_BUILTIN, *version_build ? version_build : NULL, CG_BUNDLE_SUCCESS, "",
                            "");
        free(version_build);
        return;
    }
    if (strcmp(id, CG_BUNDLE_VERSION_UNKNOWN) == 0) {
        cg_bundle_info_init(out, CG_BUNDLE_VERSION_UNKNOWN, NULL, CG_BUNDLE_ERROR, "", "");
        return;
    }
    char *key = info_key(engine, id);
    char *stored = kv_or(engine, key, "");
    if (!*stored) {
        cg_bundle_info_init(out, id, NULL, CG_BUNDLE_PENDING, "", "");
    } else if (!cg_bundle_info_from_stored_json(stored, out)) {
        kv_put(engine, key, NULL);
        cg_bundle_info_init(out, id, NULL, CG_BUNDLE_ERROR, "", "");
    }
    free(stored);
    free(key);
}

void cg_store_get_bundle_info_locked(cg_engine *engine, const char *id, cg_bundle_info *out) {
    get_bundle_info_quiet(engine, id, out);
}

static bool save_bundle_info_quiet(cg_engine *engine, const char *id, const cg_bundle_info *info) {
    if (info && (cg_bundle_info_is_builtin(info) || cg_bundle_info_is_unknown(info))) return false;
    char *key = info_key(engine, id);
    if (!info) {
        kv_put(engine, key, NULL);
    } else {
        cg_bundle_info *with_id = cg_bundle_info_with_id(info, id);
        char *stored = cg_bundle_info_to_stored_json(with_id);
        cg_bundle_info_free(with_id);
        kv_put(engine, key, stored);
        free(stored);
    }
    free(key);
    return true;
}

bool cg_store_save_bundle_info_locked(cg_engine *engine, const char *id, const cg_bundle_info *info) {
    return save_bundle_info_quiet(engine, id, info);
}

static bool save_with_status_quiet(cg_engine *engine, const char *id, const cg_bundle_info *info,
                                   cg_bundle_status status) {
    cg_bundle_info *copy = cg_bundle_info_with_status(info, status);
    bool saved = save_bundle_info_quiet(engine, id, copy);
    cg_bundle_info_free(copy);
    return saved;
}

void cg_store_set_bundle_status_locked(cg_engine *engine, const char *id, cg_bundle_status status) {
    cg_bundle_info info;
    get_bundle_info_quiet(engine, id, &info);
    (void)save_with_status_quiet(engine, id, &info, status);
    cg_bundle_info_clear(&info);
}

/* save_bundle_info(id, Some(&info.with_status(status))). */
static bool save_with_status(cg_engine *engine, const char *id, const cg_bundle_info *info, cg_bundle_status status) {
    cg_bundle_info *copy = cg_bundle_info_with_status(info, status);
    bool saved = cg_store_save_bundle_info(engine, id, copy);
    cg_bundle_info_free(copy);
    return saved;
}

/* ---------------------------------------------------------------- records */

bool cg_store_has_stored_bundle_info(cg_engine *engine, const char *id) {
    if (!*id || strcmp(id, CG_BUNDLE_ID_BUILTIN) == 0 || strcmp(id, CG_BUNDLE_VERSION_UNKNOWN) == 0) return false;
    char *key = info_key(engine, id);
    bool found = cg_host_kv_contains(&engine->host, key);
    free(key);
    return found;
}

void cg_store_get_bundle_info(cg_engine *engine, const char *id, cg_bundle_info *out) {
    if (!id) id = CG_BUNDLE_VERSION_UNKNOWN;
    if (strcmp(id, CG_BUNDLE_ID_BUILTIN) == 0) {
        char *version_build = CG_CONFIG_DUP(engine, version_build);
        cg_bundle_info_init(out, CG_BUNDLE_ID_BUILTIN, *version_build ? version_build : NULL, CG_BUNDLE_SUCCESS, "",
                            "");
        free(version_build);
        return;
    }
    if (strcmp(id, CG_BUNDLE_VERSION_UNKNOWN) == 0) {
        cg_bundle_info_init(out, CG_BUNDLE_VERSION_UNKNOWN, NULL, CG_BUNDLE_ERROR, "", "");
        return;
    }
    char *key = info_key(engine, id);
    char *stored = kv_or(engine, key, "");
    if (!*stored) {
        cg_bundle_info_init(out, id, NULL, CG_BUNDLE_PENDING, "", "");
    } else if (!cg_bundle_info_from_stored_json(stored, out)) {
        cg_error_log(&engine->host, "Failed to parse bundle info");
        cg_debug(&engine->host, "Bundle ID: %s", id);
        kv_put(engine, key, NULL);
        cg_bundle_info_init(out, id, NULL, CG_BUNDLE_ERROR, "", "");
    }
    free(stored);
    free(key);
}

bool cg_store_save_bundle_info(cg_engine *engine, const char *id, const cg_bundle_info *info) {
    if (info && (cg_bundle_info_is_builtin(info) || cg_bundle_info_is_unknown(info))) {
        cg_debug(&engine->host, "Not saving info for bundle: [%s]", id);
        return false;
    }
    char *key = info_key(engine, id);
    if (!info) {
        cg_debug(&engine->host, "Removing info for bundle [%s]", id);
        kv_put(engine, key, NULL);
    } else {
        cg_bundle_info *with_id = cg_bundle_info_with_id(info, id);
        char *stored = cg_bundle_info_to_stored_json(with_id);
        cg_bundle_info_free(with_id);
        cg_debug(&engine->host, "Storing info for bundle [%s] %s", id, stored);
        kv_put(engine, key, stored);
        free(stored);
    }
    free(key);
    return true;
}

void cg_store_set_bundle_status(cg_engine *engine, const char *id, cg_bundle_status status) {
    cg_bundle_info info;
    cg_store_get_bundle_info(engine, id, &info);
    cg_debug(&engine->host, "Setting status for bundle [%s] to %s", id, cg_bundle_status_str(status));
    save_with_status(engine, id, &info, status);
    cg_bundle_info_clear(&info);
}

void cg_store_list(cg_engine *engine, bool raw, cg_bundle_list *out) {
    memset(out, 0, sizeof *out);
    cg_strs ids = {0};
    if (raw) {
        char *suffix = CG_CONFIG_DUP(engine, keys.info_suffix);
        cg_strs keys = cg_host_kv_keys(&engine->host);
        for (size_t i = 0; i < keys.len; i++) {
            if (is_stored_bundle_id(keys.items[i], suffix))
                cg_strs_push(&ids, cg_strndup(keys.items[i], strlen(keys.items[i]) - strlen(suffix)));
        }
        cg_strs_free(&keys);
        free(suffix);
        sort_dedup(&ids);
    } else {
        char *root = CG_CONFIG_DUP(engine, bundle_root);
        cg_strs names;
        if (!read_dir(root, &names)) {
            cg_info(&engine->host, "No versions available to list %s", root);
            free(root);
            return;
        }
        free(root);
        for (size_t i = 0; i < names.len; i++) {
            /* Names that are not UTF-8 are skipped (OsStr::to_str), as are hidden ones. */
            const char *name = names.items[i];
            if (cg_utf8_valid(name, strlen(name)) && name[0] != '.') cg_strs_push_copy(&ids, name);
        }
        cg_strs_free(&names);
        if (ids.len > 1) qsort(ids.items, ids.len, sizeof(char *), compare_strings);
    }
    for (size_t i = 0; i < ids.len; i++) {
        cg_bundle_info info;
        cg_store_get_bundle_info(engine, ids.items[i], &info);
        cg_bundle_list_push(out, &info);
    }
    cg_strs_free(&ids);
}

bool cg_store_get_bundle_info_by_name(cg_engine *engine, const char *version, cg_bundle_info *out) {
    cg_bundle_list list;
    cg_store_list(engine, false, &list);
    bool found = false;
    for (size_t i = 0; i < list.len; i++) {
        if (strcmp(cg_bundle_info_version_name(&list.items[i]), version) == 0) {
            *out = list.items[i];
            memset(&list.items[i], 0, sizeof list.items[i]);
            found = true;
            break;
        }
    }
    cg_bundle_list_clear(&list);
    return found;
}

char *cg_store_bundle_directory(cg_engine *engine, const char *id, cg_error *err) {
    char *root = CG_CONFIG_DUP(engine, bundle_root);
    char *dir = cg_store_resolve_inside(root, id, err);
    free(root);
    return dir;
}

bool cg_store_bundle_exists(cg_engine *engine, const char *id) {
    cg_error err = CG_ERROR_INIT;
    char *dir = cg_store_bundle_directory(engine, id, &err);
    cg_err_clear(&err);
    if (!dir) return false;
    cg_bundle_info info;
    cg_store_get_bundle_info(engine, id, &info);
    char *index = cg_fsutil_join(dir, "index.html");
    bool exists = cg_fsutil_is_dir(dir) && cg_fsutil_exists(index) && !cg_bundle_info_is_deleted(&info) &&
                  !cg_bundle_info_is_deleting(&info);
    free(index);
    free(dir);
    cg_bundle_info_clear(&info);
    return exists;
}

/* ---------------------------------------------------------------- current / fallback / next */

static bool trimmed_empty(const char *value) {
    size_t start, len;
    cg_trim_range(value, &start, &len);
    return len == 0;
}

char *cg_store_current_bundle_path(cg_engine *engine) {
    char *builtin = CG_CONFIG_DUP(engine, builtin_server_path);
    char *key = CG_CONFIG_DUP(engine, keys.server_path);
    char *path;
    if (!*builtin) {
        path = kv(engine, key);
        if (!path) path = cg_strdup("");
    } else {
        path = kv_or(engine, key, builtin);
    }
    free(key);
    if (trimmed_empty(path)) {
        free(path);
        return builtin;
    }
    free(builtin);
    return path;
}

bool cg_store_is_using_builtin(cg_engine *engine) {
    char *path = cg_store_current_bundle_path(engine);
    char *builtin = CG_CONFIG_DUP(engine, builtin_server_path);
    bool using_builtin = trimmed_empty(path) || strcmp(path, builtin) == 0 || strcmp(path, "public") == 0;
    free(builtin);
    free(path);
    return using_builtin;
}

char *cg_store_current_bundle_id(cg_engine *engine) {
    if (cg_store_is_using_builtin(engine)) return cg_strdup(CG_BUNDLE_ID_BUILTIN);
    char *path = cg_store_current_bundle_path(engine);
    const char *slash = strrchr(path, '/');
    char *id = cg_strdup(slash ? slash + 1 : path);
    free(path);
    return id;
}

void cg_store_current_bundle(cg_engine *engine, cg_bundle_info *out) {
    char *id = cg_store_current_bundle_id(engine);
    cg_store_get_bundle_info(engine, id, out);
    free(id);
}

static bool bundle_exists_quiet(cg_engine *engine, const char *id) {
    cg_error err = CG_ERROR_INIT;
    char *dir = cg_store_bundle_directory(engine, id, &err);
    cg_err_clear(&err);
    if (!dir) return false;
    cg_bundle_info info;
    get_bundle_info_quiet(engine, id, &info);
    char *index = cg_fsutil_join(dir, "index.html");
    bool exists = cg_fsutil_is_dir(dir) && cg_fsutil_exists(index) && !cg_bundle_info_is_deleted(&info) &&
                  !cg_bundle_info_is_deleting(&info);
    free(index);
    free(dir);
    cg_bundle_info_clear(&info);
    return exists;
}

bool cg_store_bundle_exists_locked(cg_engine *engine, const char *id) { return bundle_exists_quiet(engine, id); }

static void current_bundle_quiet(cg_engine *engine, cg_bundle_info *out) {
    char *id = cg_store_current_bundle_id(engine);
    get_bundle_info_quiet(engine, id, out);
    free(id);
}

void cg_store_current_bundle_locked(cg_engine *engine, cg_bundle_info *out) { current_bundle_quiet(engine, out); }

static bool next_bundle_quiet(cg_engine *engine, cg_bundle_info *out) {
    char *key = CG_CONFIG_DUP(engine, keys.next);
    char *id = kv(engine, key);
    free(key);
    if (!id) return false;
    get_bundle_info_quiet(engine, id, out);
    free(id);
    return true;
}

bool cg_store_next_bundle_locked(cg_engine *engine, cg_bundle_info *out) { return next_bundle_quiet(engine, out); }

/* Writes keys.server_path and bumps both active_bundle_generation and storage_coord->activation_rev
 * while storage_lock and active_bundle_lock are held. Must not invoke host callbacks or logs under lock. */
static uint64_t set_current_bundle_path_locked(cg_engine *engine, cg_storage_lock *sl, const char *path,
                                               uint64_t *storage_rev_out) {
    KV_PUT_KEY(engine, keys.server_path, path);
    uint64_t rev = cg_storage_lock_bump_activation_rev(sl);
    if (storage_rev_out) *storage_rev_out = rev;
    return atomic_fetch_add(&engine->active_bundle_generation, 1) + 1;
}

static uint64_t set_current_bundle_path(cg_engine *engine, const char *path) {
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->active_bundle_lock);
    uint64_t generation = set_current_bundle_path_locked(engine, sl, path, NULL);
    cg_unlock(&engine->active_bundle_lock);
    cg_engine_storage_unlock(sl);
    cg_host_will_switch_bundle(&engine->host, path);
    cg_info(&engine->host, "Current bundle set to: %s", *path ? path : CG_BUNDLE_ID_BUILTIN);
    return generation;
}

static char *builtin_path(cg_engine *engine) { return CG_CONFIG_DUP(engine, builtin_server_path); }

static void fallback_bundle_quiet(cg_engine *engine, cg_bundle_info *out) {
    char *key = CG_CONFIG_DUP(engine, keys.fallback);
    char *id = kv_or(engine, key, CG_BUNDLE_ID_BUILTIN);
    free(key);
    get_bundle_info_quiet(engine, id, out);
    free(id);
}

void cg_store_fallback_bundle(cg_engine *engine, cg_bundle_info *out) {
    char *key = CG_CONFIG_DUP(engine, keys.fallback);
    char *id = kv_or(engine, key, CG_BUNDLE_ID_BUILTIN);
    free(key);
    cg_store_get_bundle_info(engine, id, out);
    free(id);
}

/* fallback NULL: builtin. */
static void set_fallback_bundle(cg_engine *engine, const cg_bundle_info *fallback) {
    KV_PUT_KEY(engine, keys.fallback, fallback ? cg_bundle_info_id(fallback) : CG_BUNDLE_ID_BUILTIN);
}

void cg_store_leave_failed_current_bundle(cg_engine *engine, const char *failed_id) {
    cg_bundle_info fallback;
    cg_store_fallback_bundle(engine, &fallback);
    char *dir = NULL;
    if (!cg_bundle_info_is_builtin(&fallback) && strcmp(cg_bundle_info_id(&fallback), failed_id) != 0 &&
        !cg_bundle_info_is_error(&fallback) && cg_store_bundle_exists(engine, cg_bundle_info_id(&fallback))) {
        cg_error ignored = CG_ERROR_INIT;
        dir = cg_store_bundle_directory(engine, cg_bundle_info_id(&fallback), &ignored);
        cg_err_clear(&ignored);
    }
    if (dir) {
        cg_warn(&engine->host, "Going back to bundle %s after native crashes", cg_bundle_info_id(&fallback));
        (void)set_current_bundle_path(engine, dir);
        free(dir);
    } else {
        cg_warn(&engine->host, "Going back to the builtin bundle after native crashes");
        char *path = builtin_path(engine);
        (void)set_current_bundle_path(engine, path);
        free(path);
    }
    cg_bundle_info_clear(&fallback);
}

bool cg_store_next_bundle(cg_engine *engine, cg_bundle_info *out) {
    char *key = CG_CONFIG_DUP(engine, keys.next);
    char *id = kv(engine, key);
    free(key);
    if (!id) return false;
    cg_store_get_bundle_info(engine, id, out);
    free(id);
    return true;
}

/* bundle.is_error() || (!bundle.is_builtin() && !bundle_exists(id)) */
static bool unusable(cg_engine *engine, const cg_bundle_info *bundle, const char *id) {
    return cg_bundle_info_is_error(bundle) ||
           (!cg_bundle_info_is_builtin(bundle) && !cg_store_bundle_exists(engine, id));
}

static bool unusable_quiet(cg_engine *engine, const cg_bundle_info *bundle, const char *id) {
    return cg_bundle_info_is_error(bundle) ||
           (!cg_bundle_info_is_builtin(bundle) && !bundle_exists_quiet(engine, id));
}

static bool preview_fallback_bundle_quiet(cg_engine *engine, cg_bundle_info *out) {
    char *key = CG_CONFIG_DUP(engine, keys.preview_fallback);
    char *id = kv(engine, key);
    free(key);
    if (!id) return false;
    cg_bundle_info bundle;
    get_bundle_info_quiet(engine, id, &bundle);
    bool usable = !unusable_quiet(engine, &bundle, id);
    free(id);
    if (!usable) {
        cg_bundle_info_clear(&bundle);
        KV_PUT_KEY(engine, keys.preview_fallback, NULL);
        return false;
    }
    *out = bundle;
    return true;
}

bool cg_store_preview_fallback_bundle(cg_engine *engine, cg_bundle_info *out) {
    char *key = CG_CONFIG_DUP(engine, keys.preview_fallback);
    char *id = kv(engine, key);
    free(key);
    if (!id) return false;
    cg_bundle_info bundle;
    cg_store_get_bundle_info(engine, id, &bundle);
    bool usable = !unusable(engine, &bundle, id);
    free(id);
    if (!usable) {
        cg_bundle_info_clear(&bundle);
        cg_store_set_preview_fallback_bundle(engine, NULL);
        return false;
    }
    *out = bundle;
    return true;
}

bool cg_store_set_preview_fallback_bundle(cg_engine *engine, const char *fallback) {
    char *key = CG_CONFIG_DUP(engine, keys.preview_fallback);
    bool ok = true;
    if (!fallback) {
        kv_put(engine, key, NULL);
    } else {
        cg_bundle_info bundle;
        cg_store_get_bundle_info(engine, fallback, &bundle);
        if (unusable(engine, &bundle, fallback)) ok = false;
        else kv_put(engine, key, fallback);
        cg_bundle_info_clear(&bundle);
    }
    free(key);
    return ok;
}

void cg_set_next_outcome_clear(cg_set_next_outcome *outcome) {
    if (!outcome) return;
    cg_bundle_info_clear(&outcome->bundle);
    free(outcome->current_version);
    memset(outcome, 0, sizeof(*outcome));
}

void cg_store_set_next_bundle_locked(cg_engine *engine, const char *next, cg_set_next_outcome *out) {
    memset(out, 0, sizeof(*out));
    out->ok = true;
    get_bundle_info_quiet(engine, next, &out->bundle);
    if (!cg_bundle_info_is_builtin(&out->bundle) &&
        (cg_bundle_info_is_deleting(&out->bundle) || cg_bundle_info_is_deleted(&out->bundle) ||
         !bundle_exists_quiet(engine, next))) {
        out->ok = false;
        return;
    }
    char *current_id = cg_store_current_bundle_id(engine);
    bool is_current = strcmp(next, current_id) == 0;
    free(current_id);
    if (is_current && cg_bundle_info_status(&out->bundle) == CG_BUNDLE_SUCCESS) {
        out->skipped_current_success = true;
        return;
    }
    KV_PUT_KEY(engine, keys.next, next);
    cg_store_set_bundle_status_locked(engine, next, CG_BUNDLE_PENDING);
    cg_bundle_info current;
    current_bundle_quiet(engine, &current);
    out->current_version = cg_strdup(cg_bundle_info_version_name(&current));
    cg_bundle_info_clear(&current);
    out->updated = true;
}

void cg_store_clear_next_bundle_locked(cg_engine *engine) { KV_PUT_KEY(engine, keys.next, NULL); }

bool cg_store_finish_set_next_bundle(cg_engine *engine, cg_set_next_outcome *outcome) {
    if (outcome->skipped_current_success) {
        cg_info(&engine->host, "Bundle %s is already the current successful bundle. Skip next().",
                cg_bundle_info_id(&outcome->bundle));
    }
    if (outcome->updated) {
        cg_debug(&engine->host, "Setting status for bundle [%s] to pending", cg_bundle_info_id(&outcome->bundle));
        cg_stats_send_stats(engine, "set_next", cg_bundle_info_version_name(&outcome->bundle),
                            outcome->current_version, NULL);
        cj *payload = cj_objv("bundle", cg_bundle_info_to_js(&outcome->bundle), NULL);
        cg_host_emit(&engine->host, "setNext", payload);
        cj_free(payload);
    }
    bool result = outcome->ok;
    cg_set_next_outcome_clear(outcome);
    return result;
}

bool cg_store_clear_next_bundle_if_matches(cg_engine *engine, const char *expected_id) {
    if (!expected_id || !*expected_id) return false;
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_bundle_info next;
    bool cleared = false;
    if (next_bundle_quiet(engine, &next)) {
        if (!cg_bundle_info_is_unknown(&next) && strcmp(cg_bundle_info_id(&next), expected_id) == 0) {
            cg_store_clear_next_bundle_locked(engine);
            cleared = true;
        }
        cg_bundle_info_clear(&next);
    }
    cg_engine_storage_unlock(sl);
    return cleared;
}

bool cg_store_set_next_bundle(cg_engine *engine, const char *next) {
    if (!next) {
        KV_PUT_KEY(engine, keys.next, NULL);
        return true;
    }
    cg_set_next_outcome outcome = {0};
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_store_set_next_bundle_locked(engine, next, &outcome);
    cg_engine_storage_unlock(sl);
    return cg_store_finish_set_next_bundle(engine, &outcome);
}

/* ---------------------------------------------------------------- delete */

static cg_strs pending_delete_ids(cg_engine *engine) {
    char *key = CG_CONFIG_DUP(engine, keys.pending_deletes);
    char *raw = kv_or(engine, key, "");
    free(key);
    cg_strs parts = cg_split(raw, ',');
    free(raw);
    cg_strs ids = {0};
    for (size_t i = 0; i < parts.len; i++)
        if (*parts.items[i] && !cg_strs_contains(&ids, parts.items[i])) cg_strs_push_copy(&ids, parts.items[i]);
    cg_strs_free(&parts);
    return ids;
}

static void write_pending_delete_ids(cg_engine *engine, const cg_strs *ids) {
    if (!ids->len) {
        KV_PUT_KEY(engine, keys.pending_deletes, NULL);
        return;
    }
    cg_buf joined = {0};
    for (size_t i = 0; i < ids->len; i++) {
        if (i) cg_buf_putc(&joined, ',');
        cg_buf_puts(&joined, ids->items[i]);
    }
    char *value = cg_buf_take(&joined);
    KV_PUT_KEY(engine, keys.pending_deletes, value);
    free(value);
}

void cg_store_enqueue_pending_delete(cg_engine *engine, const char *id) {
    cg_strs ids = pending_delete_ids(engine);
    if (*id && !cg_strs_contains(&ids, id)) {
        cg_strs_push_copy(&ids, id);
        write_pending_delete_ids(engine, &ids);
    }
    cg_strs_free(&ids);
}

static void dequeue_pending_delete(cg_engine *engine, const char *id) {
    cg_strs ids = pending_delete_ids(engine);
    size_t out = 0, before = ids.len;
    for (size_t i = 0; i < ids.len; i++) {
        if (strcmp(ids.items[i], id) == 0) free(ids.items[i]);
        else ids.items[out++] = ids.items[i];
    }
    ids.len = out;
    if (ids.len != before) write_pending_delete_ids(engine, &ids);
    cg_strs_free(&ids);
}

/* A live record of `id` (Some, not deleted / error / deleting) protects it from deletion. */
static bool protects(bool present, const cg_bundle_info *bundle, const char *id) {
    return present && !cg_bundle_info_is_deleted(bundle) && !cg_bundle_info_is_error(bundle) &&
           !cg_bundle_info_is_deleting(bundle) && strcmp(cg_bundle_info_id(bundle), id) == 0;
}

bool cg_store_delete_bundle(cg_engine *engine, const char *id, bool remove_info, bool cancel_active_download) {
    cg_host *host = &engine->host;
    cg_error err = CG_ERROR_INIT;
    char *dir = cg_store_bundle_directory(engine, id, &err);
    if (!dir) {
        cg_error_log(host, "Cannot delete bundle with invalid id");
        cg_debug(host, "Bundle ID: %s, Error: %s", id, cg_or_empty(err.message));
        cg_err_clear(&err);
        return false;
    }
    cg_bundle_info deleted = {0};
    const char *err_msg = NULL;
    char *err_detail = NULL;
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    get_bundle_info_quiet(engine, id, &deleted);
    char *current_id = cg_store_current_bundle_id(engine);
    bool is_current = strcmp(current_id, id) == 0;
    free(current_id);
    cg_bundle_info other;
    bool present = false, protected = false;
    if (cg_bundle_info_is_builtin(&deleted) || is_current) {
        err_msg = "Cannot delete current or builtin bundle";
        err_detail = cg_fmt("Bundle ID: %s", id);
    } else {
        present = preview_fallback_bundle_quiet(engine, &other);
        protected = protects(present, &other, id);
        if (present) cg_bundle_info_clear(&other);
        if (protected) {
            err_msg = "Cannot delete the preview fallback bundle";
            err_detail = cg_fmt("Bundle ID: %s", id);
        } else {
            present = next_bundle_quiet(engine, &other);
            protected = protects(present, &other, id);
            if (present) cg_bundle_info_clear(&other);
            if (protected) {
                err_msg = "Cannot delete the next bundle";
                err_detail = cg_fmt("Bundle ID: %s", id);
            } else if (!cg_store_has_stored_bundle_info(engine, id) && !cg_fsutil_exists(dir)) {
                err_msg = "Cannot delete unknown bundle";
                err_detail = cg_fmt("Bundle ID: %s", id);
            } else if (!cg_bundle_info_is_deleting(&deleted) &&
                       !save_with_status_quiet(engine, id, &deleted, CG_BUNDLE_DELETING)) {
                err_msg = "Failed to persist DELETING marker, aborting disk delete";
            }
        }
    }
    cg_engine_storage_unlock(sl);
    if (err_msg) {
        cg_error_log(host, "%s", err_msg);
        if (err_detail) cg_debug(host, "%s", err_detail);
        free(err_detail);
        cg_bundle_info_clear(&deleted);
        free(dir);
        return false;
    }

    /* Never hold storage_lock across host cancellation hooks or waits (deadlocks with finish_install / fail_download). */
    if (cancel_active_download &&
        !cg_scheduled_cancel_bundle_download(engine, id, cg_bundle_info_version_name(&deleted))) {
        cg_error_log(host, "Failed to cancel active download before delete");
        cg_bundle_info_clear(&deleted);
        free(dir);
        return false;
    }

    bool result = false;
    sl = cg_engine_storage_lock(engine);
    char *live_current_id = cg_store_current_bundle_id(engine);
    bool now_current = strcmp(live_current_id, id) == 0;
    free(live_current_id);
    if (now_current) {
        err_msg = "Cannot delete current or builtin bundle";
        err_detail = cg_fmt("Bundle ID: %s", id);
        goto done;
    }
    present = preview_fallback_bundle_quiet(engine, &other);
    protected = protects(present, &other, id);
    if (present) cg_bundle_info_clear(&other);
    if (protected) {
        err_msg = "Cannot delete the preview fallback bundle";
        err_detail = cg_fmt("Bundle ID: %s", id);
        goto done;
    }
    present = next_bundle_quiet(engine, &other);
    protected = protects(present, &other, id);
    if (present) cg_bundle_info_clear(&other);
    if (protected) {
        err_msg = "Cannot delete the next bundle";
        err_detail = cg_fmt("Bundle ID: %s", id);
        goto done;
    }
    if (cg_fsutil_exists(dir) && !cg_store_remove_path(dir, &err)) {
        err_msg = "Failed to delete bundle folder, will retry later";
        err_detail = cg_fmt("Bundle ID: %s, Error: %s", id, cg_or_empty(err.message));
        cg_err_clear(&err);
        goto done;
    }
    if (cg_fsutil_exists(dir)) {
        err_msg = "Bundle folder still present after delete, will retry later";
        goto done;
    }
    bool finalized = remove_info ? save_bundle_info_quiet(engine, id, NULL)
                                 : save_with_status_quiet(engine, id, &deleted, CG_BUNDLE_DELETED);
    if (!finalized) {
        err_msg = "Failed to finalize delete registry update, will retry later";
        goto done;
    }
    dequeue_pending_delete(engine, id);
    result = true;
done:
    cg_engine_storage_unlock(sl);
    if (result) {
        cg_info(host, "Bundle deleted and confirmed gone");
        cg_debug(host, "Bundle ID: %s", id);
        cg_stats_send_stats(engine, "delete", cg_bundle_info_version_name(&deleted), NULL, NULL);
    } else if (err_msg) {
        cg_error_log(host, "%s", err_msg);
        if (err_detail) cg_debug(host, "%s", err_detail);
    }
    free(err_detail);
    cg_bundle_info_clear(&deleted);
    free(dir);
    return result;
}

void cg_store_drain_pending_deletes(cg_engine *engine) {
    cg_strs ids = {0};
    cg_bundle_list records;
    cg_store_list(engine, true, &records);
    for (size_t i = 0; i < records.len; i++) {
        const cg_bundle_info *info = &records.items[i];
        if (cg_bundle_info_is_deleting(info) && *cg_bundle_info_id(info))
            cg_strs_push_copy(&ids, cg_bundle_info_id(info));
    }
    cg_bundle_list_clear(&records);
    cg_strs pending = pending_delete_ids(engine);
    for (size_t i = 0; i < pending.len; i++)
        if (!cg_strs_contains(&ids, pending.items[i])) cg_strs_push_copy(&ids, pending.items[i]);
    cg_strs_free(&pending);
    for (size_t i = 0; i < ids.len; i++) {
        cg_info(&engine->host, "Resuming pending delete for bundle: %s", ids.items[i]);
        if (cg_store_delete_bundle(engine, ids.items[i], true, true)) dequeue_pending_delete(engine, ids.items[i]);
        cg_sleep_ms(DELETE_PACE_MS);
    }
    cg_strs_free(&ids);
}

/* ---------------------------------------------------------------- version floor & retries */

static char *retry_scoped_key(cg_engine *engine, const char *prefix, const char *version) {
    bool preview = CG_CONFIG_FLAG(engine, preview_session);
    return cg_fmt("%s%s%s", prefix, preview ? "preview:" : "", cg_or_empty(version));
}

static bool can_queue_stats(cg_engine *engine) {
    cg_engine_config *config = cg_engine_config_snapshot(engine);
    bool ok = !atomic_load(&engine->stats.stopped) && !config->preview_session && *config->stats_url;
    cg_config_release(config);
    return ok;
}

static bool check_version_not_below_builtin_quiet(cg_engine *engine, const char *version, cg_error *err,
                                                    bool *report_stats_out, char **debug_msg_out,
                                                    char **error_msg_out) {
    if (report_stats_out) *report_stats_out = false;
    if (debug_msg_out) *debug_msg_out = NULL;
    if (error_msg_out) *error_msg_out = NULL;
    cg_engine_config *config = cg_engine_config_snapshot(engine);
    bool enabled = config->builtin_minimum;
    char *native_version = cg_strdup(config->version_build);
    cg_config_release(config);
    if (!enabled) {
        cg_lock(&engine->floor_lock);
        free(engine->last_version_floor_rejection);
        engine->last_version_floor_rejection = NULL;
        cg_unlock(&engine->floor_lock);
        free(native_version);
        return true;
    }
    cg_version_order order = cg_policy_compare_numeric_core(version, native_version);
    if (order == CG_VERSION_UNPARSEABLE) {
        cg_lock(&engine->floor_lock);
        free(engine->last_version_floor_rejection);
        engine->last_version_floor_rejection = NULL;
        cg_unlock(&engine->floor_lock);
        if (debug_msg_out) {
            *debug_msg_out = cg_fmt("builtinMinimum skipped: cannot parse bundle version '%s' or native version '%s'",
                                    cg_or_empty(version), native_version);
        }
        free(native_version);
        return true;
    }
    if (order == CG_VERSION_BELOW) {
        char *message = cg_fmt("Bundle version %s is below native version %s (builtinMinimum)", cg_or_empty(version),
                               native_version);
        if (error_msg_out) *error_msg_out = cg_strdup(message);
        bool report = false;
        if (can_queue_stats(engine)) {
            cg_lock(&engine->floor_lock);
            if (!cg_eq(engine->last_version_floor_rejection, message)) {
                cg_replace(&engine->last_version_floor_rejection, cg_strdup(message));
                report = true;
            }
            cg_unlock(&engine->floor_lock);
        }
        if (report_stats_out) *report_stats_out = report;
        free(native_version);
        return cg_err_set_own(err, "version_below_native", message);
    }
    cg_lock(&engine->floor_lock);
    free(engine->last_version_floor_rejection);
    engine->last_version_floor_rejection = NULL;
    cg_unlock(&engine->floor_lock);
    free(native_version);
    return true;
}

static void emit_deferred_floor_logs(cg_engine *engine, char *debug_msg, char *error_msg) {
    if (debug_msg) {
        cg_debug(&engine->host, "%s", debug_msg);
        free(debug_msg);
    }
    if (error_msg) {
        cg_host_log(&engine->host, CG_ERROR, error_msg);
        free(error_msg);
    }
}

bool cg_store_require_version_not_below_builtin(cg_engine *engine, const char *version, cg_error *err) {
    bool report = false;
    char *debug_msg = NULL;
    char *error_msg = NULL;
    bool ok = check_version_not_below_builtin_quiet(engine, version, err, &report, &debug_msg, &error_msg);
    emit_deferred_floor_logs(engine, debug_msg, error_msg);
    if (!ok && report) cg_stats_send_stats(engine, "version_below_native", version, NULL, NULL);
    return ok;
}

bool cg_store_clear_next_bundle_if_current(cg_engine *engine) {
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_bundle_info next;
    if (!next_bundle_quiet(engine, &next)) {
        cg_engine_storage_unlock(sl);
        return false;
    }
    cg_bundle_info current;
    current_bundle_quiet(engine, &current);
    bool same = !cg_bundle_info_is_unknown(&next) && strcmp(cg_bundle_info_id(&next), cg_bundle_info_id(&current)) == 0;
    char *next_id = same ? cg_strdup(cg_bundle_info_id(&next)) : NULL;
    cg_bundle_info_clear(&next);
    cg_bundle_info_clear(&current);
    if (same) cg_store_clear_next_bundle_locked(engine);
    cg_engine_storage_unlock(sl);
    if (!same) return false;
    cg_info(&engine->host, "Next bundle %s is already the current bundle. Clearing next.", next_id);
    free(next_id);
    return true;
}

int cg_store_incomplete_retry_count(cg_engine *engine, const char *version) {
    if (!version || !*version) return 0;
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->retry_lock);
    char *key = retry_scoped_key(engine, "capgo_incomplete_retry_count_", version);
    char *raw = kv(engine, key);
    free(key);
    cg_unlock(&engine->retry_lock);
    cg_engine_storage_unlock(sl);
    int64_t count = 0;
    if (!raw || !cg_parse_i64(raw, &count) || count < 0) count = 0;
    free(raw);
    return count > INT_MAX ? INT_MAX : (int)count;
}

void cg_store_reserve_incomplete_retry(cg_engine *engine, const char *version) {
    if (!version || !*version) return;
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->retry_lock);
    char *key = retry_scoped_key(engine, "capgo_incomplete_retry_reserved_", version);
    cg_host_kv_set(&engine->host, key, "true");
    free(key);
    cg_unlock(&engine->retry_lock);
    cg_engine_storage_unlock(sl);
}

bool cg_store_charge_incomplete_retry(cg_engine *engine, const char *version, bool admitted_retry, bool *charged_out) {
    if (charged_out) *charged_out = false;
    if (!version || !*version) return true;
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->retry_lock);
    char *count_key = retry_scoped_key(engine, "capgo_incomplete_retry_count_", version);
    char *res_key = retry_scoped_key(engine, "capgo_incomplete_retry_reserved_", version);
    char *reserved_raw = kv(engine, res_key);
    bool reserved = reserved_raw && strcmp(reserved_raw, "true") == 0;
    free(reserved_raw);
    if (!admitted_retry && !reserved) {
        free(count_key);
        free(res_key);
        cg_unlock(&engine->retry_lock);
        cg_engine_storage_unlock(sl);
        return true;
    }
    char *count_raw = kv(engine, count_key);
    int64_t count = 0;
    if (!count_raw || !cg_parse_i64(count_raw, &count) || count < 0) count = 0;
    free(count_raw);
    if (count >= CG_MAX_INCOMPLETE_DOWNLOAD_RETRIES) {
        free(count_key);
        free(res_key);
        cg_unlock(&engine->retry_lock);
        cg_engine_storage_unlock(sl);
        return false;
    }
    char *next_text = cg_fmt("%" PRId64, count + 1);
    cg_host_kv_set(&engine->host, count_key, next_text);
    cg_host_kv_set(&engine->host, res_key, NULL);
    if (charged_out) *charged_out = true;
    free(next_text);
    free(count_key);
    free(res_key);
    cg_unlock(&engine->retry_lock);
    cg_engine_storage_unlock(sl);
    return true;
}

void cg_store_refund_incomplete_retry(cg_engine *engine, const char *version) {
    if (!version || !*version) return;
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->retry_lock);
    char *count_key = retry_scoped_key(engine, "capgo_incomplete_retry_count_", version);
    char *count_raw = kv(engine, count_key);
    int64_t count = 0;
    if (count_raw && cg_parse_i64(count_raw, &count) && count > 1) {
        char *next_text = cg_fmt("%" PRId64, count - 1);
        cg_host_kv_set(&engine->host, count_key, next_text);
        free(next_text);
    } else {
        cg_host_kv_set(&engine->host, count_key, NULL);
    }
    free(count_raw);
    free(count_key);
    cg_unlock(&engine->retry_lock);
    cg_engine_storage_unlock(sl);
}

void cg_store_reset_incomplete_retry(cg_engine *engine, const char *version) {
    if (!version || !*version) return;
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->retry_lock);
    char *count_key = retry_scoped_key(engine, "capgo_incomplete_retry_count_", version);
    char *res_key = retry_scoped_key(engine, "capgo_incomplete_retry_reserved_", version);
    char *block_key = retry_scoped_key(engine, "capgo_integrity_blocked_version_", version);
    char *rep_key = retry_scoped_key(engine, "capgo_incomplete_fail_reported_", version);
    cg_host_kv_set(&engine->host, count_key, NULL);
    cg_host_kv_set(&engine->host, res_key, NULL);
    cg_host_kv_set(&engine->host, block_key, NULL);
    cg_host_kv_set(&engine->host, rep_key, NULL);
    free(count_key);
    free(res_key);
    free(block_key);
    free(rep_key);
    cg_unlock(&engine->retry_lock);
    cg_engine_storage_unlock(sl);
}

void cg_store_mark_integrity_blocked_version(cg_engine *engine, const char *version) {
    if (!version || !*version) return;
    char *key = retry_scoped_key(engine, "capgo_integrity_blocked_version_", version);
    cg_host_kv_set(&engine->host, key, "true");
    free(key);
}

bool cg_store_is_integrity_blocked_version(cg_engine *engine, const char *version) {
    if (!version || !*version) return false;
    char *key = retry_scoped_key(engine, "capgo_integrity_blocked_version_", version);
    char *raw = kv(engine, key);
    free(key);
    bool flag = raw && strcmp(raw, "true") == 0;
    free(raw);
    return flag;
}

void cg_store_clear_incomplete_download_retry_state(cg_engine *engine, const char *bundle_id, const char *version) {
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->retry_lock);
    if (bundle_id && *bundle_id) {
        cg_store_clear_interrupted_bundle(engine, bundle_id);
        char *rep_key = cg_fmt("capgo_incomplete_fail_reported_%s", bundle_id);
        cg_host_kv_set(&engine->host, rep_key, NULL);
        free(rep_key);
    }
    if (version && *version) {
        char *count_key = retry_scoped_key(engine, "capgo_incomplete_retry_count_", version);
        char *res_key = retry_scoped_key(engine, "capgo_incomplete_retry_reserved_", version);
        char *rec_key = retry_scoped_key(engine, "capgo_recovered_failure_", version);
        char *pend_key = retry_scoped_key(engine, "capgo_incomplete_retry_charge_attempt_", version);
        cg_host_kv_set(&engine->host, count_key, NULL);
        cg_host_kv_set(&engine->host, res_key, NULL);
        cg_host_kv_set(&engine->host, rec_key, NULL);
        cg_host_kv_set(&engine->host, pend_key, NULL);
        free(count_key);
        free(res_key);
        free(rec_key);
        free(pend_key);
    }
    cg_unlock(&engine->retry_lock);
    cg_engine_storage_unlock(sl);
}

void cg_store_mark_interrupted_bundle(cg_engine *engine, const char *bundle_id) {
    if (!bundle_id || !*bundle_id) return;
    char *key = cg_fmt("capgo_interrupted_download_bundle_%s", bundle_id);
    cg_host_kv_set(&engine->host, key, "true");
    free(key);
}

bool cg_store_is_interrupted_bundle(cg_engine *engine, const char *bundle_id) {
    if (!bundle_id || !*bundle_id) return false;
    char *key = cg_fmt("capgo_interrupted_download_bundle_%s", bundle_id);
    char *raw = kv(engine, key);
    free(key);
    bool flag = raw && strcmp(raw, "true") == 0;
    free(raw);
    return flag;
}

void cg_store_clear_interrupted_bundle(cg_engine *engine, const char *bundle_id) {
    if (!bundle_id || !*bundle_id) return;
    char *key = cg_fmt("capgo_interrupted_download_bundle_%s", bundle_id);
    cg_host_kv_set(&engine->host, key, NULL);
    free(key);
}

void cg_store_remove_capped_interrupted_bundle_files(cg_engine *engine, const char *bundle_id, const char *version) {
    if (!cg_store_is_interrupted_bundle(engine, bundle_id)) return;
    if (cg_store_incomplete_retry_count(engine, version) < CG_MAX_INCOMPLETE_DOWNLOAD_RETRIES) return;
    cg_error err = CG_ERROR_INIT;
    char *dir = cg_store_bundle_directory(engine, bundle_id, &err);
    cg_err_clear(&err);
    if (dir) {
        cg_store_remove_path(dir, &err);
        cg_err_clear(&err);
        free(dir);
    }
    char *storage = CG_CONFIG_DUP(engine, storage_root);
    if (*storage) {
        char *tmp = cg_fmt("%s/temp_%s.tmp", storage, bundle_id);
        char *dat = cg_fmt("%s/update_%s.dat", storage, bundle_id);
        unlink(tmp);
        unlink(dat);
        free(tmp);
        free(dat);
    }
    free(storage);
}

bool cg_store_find_registry_bundle_by_version_name(cg_engine *engine, const char *version, cg_bundle_info *out) {
    if (!version || !*version) return false;
    cg_bundle_list records;
    cg_store_list(engine, true, &records);
    bool has_tombstone = false;
    cg_bundle_info tombstone = {0};
    bool found = false;
    for (size_t i = 0; i < records.len; i++) {
        cg_bundle_info *info = &records.items[i];
        if (cg_bundle_info_is_builtin(info) || cg_bundle_info_is_unknown(info) ||
            strcmp(cg_bundle_info_version_name(info), version) != 0)
            continue;
        if (!cg_bundle_info_is_deleted(info) && !cg_bundle_info_is_deleting(info)) {
            cg_bundle_info_copy(out, info);
            found = true;
            break;
        }
        if (!has_tombstone) {
            cg_bundle_info_copy(&tombstone, info);
            has_tombstone = true;
        }
    }
    cg_bundle_list_clear(&records);
    if (!found && has_tombstone) {
        *out = tombstone;
        return true;
    }
    if (has_tombstone) cg_bundle_info_clear(&tombstone);
    return found;
}

void cg_store_reconcile_interrupted_downloads(cg_engine *engine) {
    cg_strs pending_jobs = cg_scheduled_pending_job_ids(engine);
    cg_bundle_list records;
    cg_store_list(engine, true, &records);
    for (size_t i = 0; i < records.len; i++) {
        cg_bundle_info *info = &records.items[i];
        const char *id = cg_bundle_info_id(info);
        const char *version = cg_bundle_info_version_name(info);
        if (!*id || cg_bundle_info_status(info) != CG_BUNDLE_DOWNLOADING) continue;
        if (cg_strs_contains(&pending_jobs, id)) continue;
        bool should_report = false;
        cg_storage_lock *sl = cg_engine_storage_lock(engine);
        if (cg_download_is_bundle_downloading(engine, id) || cg_download_is_downloading(engine, version)) {
            cg_engine_storage_unlock(sl);
            continue;
        }
        cg_bundle_info fresh;
        get_bundle_info_quiet(engine, id, &fresh);
        if (!cg_bundle_info_is_downloading(&fresh)) {
            cg_bundle_info_clear(&fresh);
            cg_engine_storage_unlock(sl);
            continue;
        }
        cg_store_mark_interrupted_bundle(engine, id);
        save_with_status_quiet(engine, id, &fresh, CG_BUNDLE_ERROR);
        cg_bundle_info_clear(&fresh);
        char *rep_key = cg_fmt("capgo_incomplete_fail_reported_%s", id);
        char *reported_raw = kv(engine, rep_key);
        bool reported = reported_raw && strcmp(reported_raw, "true") == 0;
        free(reported_raw);
        if (!reported) {
            cg_host_kv_set(&engine->host, rep_key, "true");
            should_report = true;
        }
        free(rep_key);
        cg_engine_storage_unlock(sl);
        cg_warn(&engine->host, "Reconciling interrupted download bundle: %s", id);
        if (should_report) cg_stats_send_stats(engine, "download_fail", version, NULL, NULL);
        cg_store_remove_capped_interrupted_bundle_files(engine, id, version);
    }
    cg_bundle_list_clear(&records);
    cg_strs_free(&pending_jobs);
}

/* ---------------------------------------------------------------- set / reset */

static void set_failed(cg_engine *engine, const char *id, const cg_bundle_info *bundle) {
    cg_store_set_bundle_status(engine, id, CG_BUNDLE_ERROR);
    cg_stats_send_stats(engine, "set_fail", cg_bundle_info_version_name(bundle), NULL, NULL);
}

void cg_set_bundle_attempt_clear(cg_set_bundle_attempt *attempt) {
    if (!attempt) return;
    cg_reset_state_clear(&attempt->previous_state);
    free(attempt->target_id);
    memset(attempt, 0, sizeof *attempt);
}

static uint64_t reset_with_generation(cg_engine *engine, bool internal, uint64_t *storage_rev_out);

static bool set_bundle_impl(cg_engine *engine, const char *id, bool clear_next_if_current, uint64_t *gen_out,
                            uint64_t *storage_rev_out, cg_set_bundle_attempt *attempt_out) {
    if (attempt_out) memset(attempt_out, 0, sizeof *attempt_out);
    cg_bundle_info bundle;
    cg_store_get_bundle_info(engine, id, &bundle);
    if (cg_bundle_info_is_builtin(&bundle)) {
        cg_bundle_info_clear(&bundle);
        if (!attempt_out) {
            uint64_t generation = reset_with_generation(engine, false, storage_rev_out);
            if (gen_out) *gen_out = generation;
            return true;
        }
        cg_debug(&engine->host, "reset: false");
        char *path = builtin_path(engine);
        cg_lock(&engine->plugin.next_bundle_lock);
        cg_storage_lock *sl = cg_engine_storage_lock(engine);
        cg_lock(&engine->active_bundle_lock);
        cg_store_capture_reset_state(engine, &attempt_out->previous_state);
        attempt_out->next_generation = atomic_load(&engine->plugin.next_bundle_generation);
        cg_bundle_info current;
        current_bundle_quiet(engine, &current);
        char *previous_name = cg_strdup(cg_bundle_info_version_name(&current));
        cg_bundle_info_clear(&current);
        atomic_fetch_add(&engine->reset_epoch, 1);
        uint64_t storage_rev = 0;
        uint64_t generation = set_current_bundle_path_locked(engine, sl, path, &storage_rev);
        set_fallback_bundle(engine, NULL);
        if (clear_next_if_current) KV_PUT_KEY(engine, keys.next, NULL);
        cg_unlock(&engine->active_bundle_lock);
        cg_engine_storage_unlock(sl);
        cg_unlock(&engine->plugin.next_bundle_lock);
        cg_host_will_switch_bundle(&engine->host, path);
        cg_info(&engine->host, "Current bundle set to: %s", *path ? path : CG_BUNDLE_ID_BUILTIN);
        free(path);
        if (clear_next_if_current) {
            cg_store_finalize_reset_transition(engine, previous_name, false);
        } else {
            cg_bundle_info now_current;
            cg_store_current_bundle(engine, &now_current);
            cg_stats_send_stats(engine, "reset", cg_bundle_info_version_name(&now_current), previous_name, NULL);
            cg_bundle_info_clear(&now_current);
        }
        free(previous_name);
        attempt_out->active_generation = generation;
        attempt_out->storage_activation_rev = storage_rev;
        attempt_out->target_id = cg_strdup(CG_BUNDLE_ID_BUILTIN);
        attempt_out->is_builtin = true;
        attempt_out->had_previous_status = false;
        if (gen_out) *gen_out = generation;
        if (storage_rev_out) *storage_rev_out = storage_rev;
        return true;
    }
    cg_error err = CG_ERROR_INIT;
    char *dir = cg_store_bundle_directory(engine, id, &err);
    if (!dir) {
        cg_error_log(&engine->host, "Invalid bundle id");
        cg_debug(&engine->host, "Bundle ID: %s, Error: %s", id, cg_or_empty(err.message));
        cg_err_clear(&err);
        set_failed(engine, id, &bundle);
        cg_bundle_info_clear(&bundle);
        return false;
    }
    cg_bundle_info_clear(&bundle);
    cg_info(&engine->host, "Setting next active bundle: %s", id);
    if (attempt_out) cg_lock(&engine->plugin.next_bundle_lock);
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->active_bundle_lock);
    cg_bundle_info live;
    get_bundle_info_quiet(engine, id, &live);
    bool is_tombstone = cg_bundle_info_is_deleting(&live) || cg_bundle_info_is_deleted(&live);
    bool set = false;
    bool send_set_fail = false;
    bool clear_next_logged = false;
    bool report_floor_stat = false;
    bool below_floor = false;
    char *floor_debug_msg = NULL;
    char *floor_error_msg = NULL;
    cg_bundle_info previous = {0};
    bool has_previous = false;
    if (!is_tombstone && bundle_exists_quiet(engine, id)) {
        cg_error floor_err = CG_ERROR_INIT;
        if (!check_version_not_below_builtin_quiet(engine, cg_bundle_info_version_name(&live), &floor_err,
                                                   &report_floor_stat, &floor_debug_msg, &floor_error_msg)) {
            cg_err_clear(&floor_err);
            below_floor = true;
        } else {
            if (attempt_out) {
                cg_store_capture_reset_state(engine, &attempt_out->previous_state);
                attempt_out->next_generation = atomic_load(&engine->plugin.next_bundle_generation);
                attempt_out->had_previous_status = !cg_bundle_info_is_unknown(&live);
                attempt_out->previous_status = cg_bundle_info_status(&live);
                attempt_out->target_id = cg_strdup(id);
                attempt_out->is_builtin = false;
            }
            current_bundle_quiet(engine, &previous);
            has_previous = true;
            uint64_t storage_rev = 0;
            uint64_t generation = set_current_bundle_path_locked(engine, sl, dir, &storage_rev);
            if (gen_out) *gen_out = generation;
            if (storage_rev_out) *storage_rev_out = storage_rev;
            if (attempt_out) {
                attempt_out->active_generation = generation;
                attempt_out->storage_activation_rev = storage_rev;
            }
            cg_store_set_bundle_status_locked(engine, id, CG_BUNDLE_PENDING);
            if (clear_next_if_current) {
                cg_bundle_info queued;
                if (next_bundle_quiet(engine, &queued)) {
                    if (!cg_bundle_info_is_unknown(&queued) && strcmp(cg_bundle_info_id(&queued), id) == 0) {
                        KV_PUT_KEY(engine, keys.next, NULL);
                        clear_next_logged = true;
                    }
                    cg_bundle_info_clear(&queued);
                }
            }
            set = true;
        }
    } else {
        if (!is_tombstone) cg_store_set_bundle_status_locked(engine, id, CG_BUNDLE_ERROR);
        send_set_fail = true;
    }
    cg_unlock(&engine->active_bundle_lock);
    cg_engine_storage_unlock(sl);
    if (attempt_out) cg_unlock(&engine->plugin.next_bundle_lock);
    emit_deferred_floor_logs(engine, floor_debug_msg, floor_error_msg);
    if (below_floor) {
        if (report_floor_stat)
            cg_stats_send_stats(engine, "version_below_native", cg_bundle_info_version_name(&live), NULL, NULL);
        cg_bundle_info_clear(&live);
        free(dir);
        return false;
    }
    if (clear_next_logged)
        cg_info(&engine->host, "Next bundle %s is already the current bundle. Clearing next.", id);
    if (set) {
        cg_host_will_switch_bundle(&engine->host, dir);
        cg_info(&engine->host, "Current bundle set to: %s", *dir ? dir : CG_BUNDLE_ID_BUILTIN);
        cg_stats_send_stats(engine, "set", cg_bundle_info_version_name(&live),
                            cg_bundle_info_version_name(&previous), NULL);
    } else if (send_set_fail) {
        cg_stats_send_stats(engine, "set_fail", cg_bundle_info_version_name(&live), NULL, NULL);
    }
    if (has_previous) cg_bundle_info_clear(&previous);
    cg_bundle_info_clear(&live);
    free(dir);
    return set;
}

bool cg_store_set_bundle_with_generation(cg_engine *engine, const char *id, uint64_t *gen_out,
                                         uint64_t *storage_rev_out) {
    return set_bundle_impl(engine, id, true, gen_out, storage_rev_out, NULL);
}

bool cg_store_set_bundle_for_reload(cg_engine *engine, const char *id, bool clear_next_if_current,
                                    cg_set_bundle_attempt *out) {
    return set_bundle_impl(engine, id, clear_next_if_current, NULL, NULL, out);
}

bool cg_store_set_bundle(cg_engine *engine, const char *id) {
    return cg_store_set_bundle_with_generation(engine, id, NULL, NULL);
}

bool cg_store_can_set(cg_engine *engine, const cg_bundle_info *bundle) {
    return cg_bundle_info_is_builtin(bundle) || cg_store_bundle_exists(engine, cg_bundle_info_id(bundle));
}

void cg_staged_transition_clear(cg_staged_transition *staged) {
    if (!staged) return;
    cg_reset_state_clear(&staged->previous_state);
    free(staged->previous_name);
    memset(staged, 0, sizeof *staged);
}

static void preserve_fallback_for_watchdog_locked(cg_engine *engine, const cg_reset_state *previous_state,
                                                  const char *activating_id) {
    const char *fallback = (!previous_state || !previous_state->fallback_bundle_id ||
                            !*previous_state->fallback_bundle_id ||
                            (activating_id && strcmp(previous_state->fallback_bundle_id, activating_id) == 0))
                               ? CG_BUNDLE_ID_BUILTIN
                               : previous_state->fallback_bundle_id;
    KV_PUT_KEY(engine, keys.fallback, fallback);
}

static void capture_staged_previous_locked(cg_engine *engine, cg_staged_transition *out) {
    cg_store_capture_reset_state(engine, &out->previous_state);
    cg_bundle_info current;
    current_bundle_quiet(engine, &current);
    out->previous_name = cg_strdup(cg_bundle_info_version_name(&current));
    cg_bundle_info_clear(&current);
    out->queue_generation = atomic_load(&engine->plugin.next_bundle_generation);
}

bool cg_store_stage_pending_reload_atomic(cg_engine *engine, const cg_bundle_info *bundle, bool mark_pending,
                                          cg_staged_transition *out) {
    if (out) memset(out, 0, sizeof *out);
    if (cg_bundle_info_is_builtin(bundle)) return false;
    const char *id = cg_bundle_info_id(bundle);
    cg_error err = CG_ERROR_INIT;
    char *dir = cg_store_bundle_directory(engine, id, &err);
    cg_err_clear(&err);
    if (!dir) return false;
    cg_lock(&engine->plugin.next_bundle_lock);
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->active_bundle_lock);
    cg_bundle_info live;
    get_bundle_info_quiet(engine, id, &live);
    bool ok = false;
    bool report_floor_stat = false;
    char *floor_debug_msg = NULL;
    char *floor_error_msg = NULL;
    if (!cg_bundle_info_is_deleting(&live) && !cg_bundle_info_is_deleted(&live) && bundle_exists_quiet(engine, id)) {
        cg_error floor_err = CG_ERROR_INIT;
        if (check_version_not_below_builtin_quiet(engine, cg_bundle_info_version_name(bundle), &floor_err,
                                                  &report_floor_stat, &floor_debug_msg, &floor_error_msg)) {
            if (out) capture_staged_previous_locked(engine, out);
            uint64_t storage_rev = 0;
            uint64_t generation = set_current_bundle_path_locked(engine, sl, dir, &storage_rev);
            if (out) {
                out->active_gen = generation;
                out->storage_rev = storage_rev;
            }
            if (mark_pending) {
                if (out) {
                    out->had_previous_status = !cg_bundle_info_is_unknown(&live);
                    out->previous_status = cg_bundle_info_status(&live);
                }
                cg_store_set_bundle_status_locked(engine, id, CG_BUNDLE_PENDING);
            }
            ok = true;
        }
        cg_err_clear(&floor_err);
    }
    cg_unlock(&engine->active_bundle_lock);
    cg_engine_storage_unlock(sl);
    cg_unlock(&engine->plugin.next_bundle_lock);
    emit_deferred_floor_logs(engine, floor_debug_msg, floor_error_msg);
    if (ok) {
        cg_host_will_switch_bundle(&engine->host, dir);
        cg_info(&engine->host, "Current bundle set to: %s", *dir ? dir : CG_BUNDLE_ID_BUILTIN);
    } else if (report_floor_stat) {
        cg_stats_send_stats(engine, "version_below_native", cg_bundle_info_version_name(bundle), NULL, NULL);
    }
    cg_bundle_info_clear(&live);
    free(dir);
    return ok;
}

bool cg_store_stage_pending_reload_with_generation(cg_engine *engine, const cg_bundle_info *bundle, uint64_t *gen_out,
                                                   uint64_t *storage_rev_out) {
    cg_staged_transition staged = {0};
    bool ok = cg_store_stage_pending_reload_atomic(engine, bundle, false, &staged);
    if (ok) {
        if (gen_out) *gen_out = staged.active_gen;
        if (storage_rev_out) *storage_rev_out = staged.storage_rev;
    }
    cg_staged_transition_clear(&staged);
    return ok;
}

bool cg_store_stage_pending_reload(cg_engine *engine, const cg_bundle_info *bundle) {
    return cg_store_stage_pending_reload_with_generation(engine, bundle, NULL, NULL);
}

bool cg_store_stage_preview_fallback_reload_atomic(cg_engine *engine, const cg_bundle_info *bundle,
                                                   cg_staged_transition *out) {
    if (out) memset(out, 0, sizeof *out);
    if (cg_bundle_info_is_error(bundle)) return false;
    if (cg_bundle_info_is_builtin(bundle)) {
        char *path = builtin_path(engine);
        cg_lock(&engine->plugin.next_bundle_lock);
        cg_storage_lock *sl = cg_engine_storage_lock(engine);
        cg_lock(&engine->active_bundle_lock);
        if (out) capture_staged_previous_locked(engine, out);
        uint64_t storage_rev = 0;
        uint64_t generation = set_current_bundle_path_locked(engine, sl, path, &storage_rev);
        if (out) {
            out->active_gen = generation;
            out->storage_rev = storage_rev;
        }
        cg_unlock(&engine->active_bundle_lock);
        cg_engine_storage_unlock(sl);
        cg_unlock(&engine->plugin.next_bundle_lock);
        cg_host_will_switch_bundle(&engine->host, path);
        cg_info(&engine->host, "Current bundle set to: %s", *path ? path : CG_BUNDLE_ID_BUILTIN);
        free(path);
        return true;
    }
    return cg_store_stage_pending_reload_atomic(engine, bundle, false, out);
}

bool cg_store_stage_preview_fallback_reload(cg_engine *engine, const cg_bundle_info *bundle) {
    cg_staged_transition staged = {0};
    bool ok = cg_store_stage_preview_fallback_reload_atomic(engine, bundle, &staged);
    cg_staged_transition_clear(&staged);
    return ok;
}

void cg_store_finalize_pending_reload(cg_engine *engine, const cg_bundle_info *bundle,
                                      const char *previous_bundle_name) {
    if (!cg_bundle_info_is_builtin(bundle))
        cg_stats_send_stats(engine, "set", cg_bundle_info_version_name(bundle), previous_bundle_name, NULL);
}

void cg_store_capture_reset_state(cg_engine *engine, cg_reset_state *out) {
    out->current_bundle_path = cg_store_current_bundle_path(engine);
    char *fallback = CG_CONFIG_DUP(engine, keys.fallback);
    out->fallback_bundle_id = kv_or(engine, fallback, CG_BUNDLE_ID_BUILTIN);
    free(fallback);
    char *next = CG_CONFIG_DUP(engine, keys.next);
    out->next_bundle_id = kv(engine, next);
    free(next);
}

uint64_t cg_store_restore_reset_state_locked(cg_engine *engine, cg_storage_lock *sl, const cg_reset_state *state,
                                             uint64_t *storage_rev_out, char **warn_out) {
    if (warn_out) *warn_out = NULL;
    char *builtin = builtin_path(engine);
    char *trimmed = cg_trim(cg_or_empty(state->current_bundle_path));
    char *path = NULL;
    if (!*trimmed || strcmp(trimmed, builtin) == 0 || strcmp(trimmed, "public") == 0) {
        path = cg_strdup(builtin);
    } else {
        size_t len = strlen(trimmed);
        while (len > 0 && trimmed[len - 1] == '/') len--;
        const char *start = trimmed;
        for (size_t i = len; i > 0; i--) {
            if (trimmed[i - 1] == '/') {
                start = trimmed + i;
                break;
            }
        }
        size_t id_len = (size_t)((trimmed + len) - start);
        char *candidate_id = id_len > 0 ? cg_strndup(start, id_len) : NULL;
        if (candidate_id && strcmp(candidate_id, CG_BUNDLE_ID_BUILTIN) != 0 &&
            bundle_exists_quiet(engine, candidate_id)) {
            path = cg_strdup(trimmed);
        } else {
            if (warn_out) {
                *warn_out = cg_fmt("Saved bundle %s is no longer available during restore; falling back to builtin",
                                   candidate_id ? candidate_id : trimmed);
            }
            path = cg_strdup(builtin);
        }
        free(candidate_id);
    }
    free(trimmed);
    KV_PUT_KEY(engine, keys.server_path, path);
    free(path);
    free(builtin);
    const char *raw_fallback = cg_or_empty(state->fallback_bundle_id);
    const char *fallback = CG_BUNDLE_ID_BUILTIN;
    if (*raw_fallback && strcmp(raw_fallback, CG_BUNDLE_ID_BUILTIN) != 0 &&
        bundle_exists_quiet(engine, raw_fallback)) {
        fallback = raw_fallback;
    }
    KV_PUT_KEY(engine, keys.fallback, fallback);
    const char *raw_next = state->next_bundle_id;
    const char *next = NULL;
    if (raw_next && *raw_next &&
        (strcmp(raw_next, CG_BUNDLE_ID_BUILTIN) == 0 || bundle_exists_quiet(engine, raw_next))) {
        next = raw_next;
    }
    KV_PUT_KEY(engine, keys.next, next);
    uint64_t rev = cg_storage_lock_bump_activation_rev(sl);
    if (storage_rev_out) *storage_rev_out = rev;
    return atomic_fetch_add(&engine->active_bundle_generation, 1) + 1;
}

void cg_store_restore_reset_state(cg_engine *engine, const cg_reset_state *state) {
    char *warn_msg = NULL;
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->active_bundle_lock);
    (void)cg_store_restore_reset_state_locked(engine, sl, state, NULL, &warn_msg);
    cg_unlock(&engine->active_bundle_lock);
    cg_engine_storage_unlock(sl);
    if (warn_msg) {
        cg_warn(&engine->host, "%s", warn_msg);
        free(warn_msg);
    }
}

static cg_reset_stage_status prepare_reset_transition_atomic_inner(cg_engine *engine, bool clear_all_next,
                                                                   bool has_expected, uint64_t expected_active_gen,
                                                                   uint64_t expected_storage_rev,
                                                                   cg_staged_transition *out) {
    if (out) memset(out, 0, sizeof *out);
    char *path = builtin_path(engine);
    cg_lock(&engine->plugin.next_bundle_lock);
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->active_bundle_lock);
    if (has_expected && (atomic_load(&engine->active_bundle_generation) != expected_active_gen ||
                         cg_storage_lock_activation_rev(sl) != expected_storage_rev)) {
        cg_unlock(&engine->active_bundle_lock);
        cg_engine_storage_unlock(sl);
        cg_unlock(&engine->plugin.next_bundle_lock);
        free(path);
        return CG_RESET_STAGE_SUPERSEDED;
    }
    if (out) capture_staged_previous_locked(engine, out);
    atomic_fetch_add(&engine->reset_epoch, 1);
    uint64_t storage_rev = 0;
    uint64_t generation = set_current_bundle_path_locked(engine, sl, path, &storage_rev);
    if (out) {
        out->active_gen = generation;
        out->storage_rev = storage_rev;
    }
    set_fallback_bundle(engine, NULL);
    if (clear_all_next) {
        KV_PUT_KEY(engine, keys.next, NULL);
    } else {
        cg_bundle_info queued;
        if (next_bundle_quiet(engine, &queued)) {
            if (strcmp(cg_bundle_info_id(&queued), CG_BUNDLE_ID_BUILTIN) == 0) KV_PUT_KEY(engine, keys.next, NULL);
            cg_bundle_info_clear(&queued);
        }
    }
    cg_unlock(&engine->active_bundle_lock);
    cg_engine_storage_unlock(sl);
    cg_unlock(&engine->plugin.next_bundle_lock);
    cg_host_will_switch_bundle(&engine->host, path);
    cg_info(&engine->host, "Current bundle set to: %s", *path ? path : CG_BUNDLE_ID_BUILTIN);
    free(path);
    return CG_RESET_STAGE_STAGED;
}

cg_reset_stage_status cg_store_prepare_reset_transition_atomic_if(cg_engine *engine, bool has_expected,
                                                                uint64_t expected_active_gen,
                                                                uint64_t expected_storage_rev,
                                                                cg_staged_transition *out) {
    return prepare_reset_transition_atomic_inner(engine, true, has_expected, expected_active_gen, expected_storage_rev,
                                                 out);
}

void cg_store_prepare_reset_transition_atomic(cg_engine *engine, cg_staged_transition *out) {
    (void)cg_store_prepare_reset_transition_atomic_if(engine, false, 0, 0, out);
}

uint64_t cg_store_prepare_reset_state_for_transition_with_generation(cg_engine *engine, uint64_t *storage_rev_out) {
    cg_staged_transition staged = {0};
    cg_store_prepare_reset_transition_atomic(engine, &staged);
    uint64_t generation = staged.active_gen;
    if (storage_rev_out) *storage_rev_out = staged.storage_rev;
    cg_staged_transition_clear(&staged);
    return generation;
}

void cg_store_prepare_reset_state_for_transition(cg_engine *engine) {
    (void)cg_store_prepare_reset_state_for_transition_with_generation(engine, NULL);
}

cg_reset_stage_status cg_store_stage_reset_to_bundle_atomic_if(cg_engine *engine, const char *target_id,
                                                               bool clear_all_next, bool has_expected,
                                                               uint64_t expected_active_gen,
                                                               uint64_t expected_storage_rev,
                                                               cg_staged_transition *out) {
    if (out) memset(out, 0, sizeof *out);
    if (has_expected && (atomic_load(&engine->active_bundle_generation) != expected_active_gen ||
                         cg_engine_storage_activation_rev(engine) != expected_storage_rev))
        return CG_RESET_STAGE_SUPERSEDED;
    if (!target_id || !*target_id) return CG_RESET_STAGE_FAILED;
    if (strcmp(target_id, CG_BUNDLE_ID_BUILTIN) == 0) {
        return prepare_reset_transition_atomic_inner(engine, clear_all_next, has_expected, expected_active_gen,
                                                     expected_storage_rev, out);
    }
    cg_error err = CG_ERROR_INIT;
    char *dir = cg_store_bundle_directory(engine, target_id, &err);
    if (!dir) {
        cg_error_log(&engine->host, "Invalid bundle id");
        cg_debug(&engine->host, "Bundle ID: %s, Error: %s", target_id, cg_or_empty(err.message));
        cg_err_clear(&err);
        return CG_RESET_STAGE_FAILED;
    }
    cg_lock(&engine->plugin.next_bundle_lock);
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->active_bundle_lock);
    if (has_expected && (atomic_load(&engine->active_bundle_generation) != expected_active_gen ||
                         cg_storage_lock_activation_rev(sl) != expected_storage_rev)) {
        cg_unlock(&engine->active_bundle_lock);
        cg_engine_storage_unlock(sl);
        cg_unlock(&engine->plugin.next_bundle_lock);
        free(dir);
        return CG_RESET_STAGE_SUPERSEDED;
    }
    cg_bundle_info live;
    get_bundle_info_quiet(engine, target_id, &live);
    bool is_tombstone = cg_bundle_info_is_deleting(&live) || cg_bundle_info_is_deleted(&live);
    bool ok = false;
    bool below_floor = false;
    bool send_set_fail = false;
    bool report_floor_stat = false;
    char *floor_debug_msg = NULL;
    char *floor_error_msg = NULL;
    char *previous_name = NULL;
    if (!is_tombstone && bundle_exists_quiet(engine, target_id)) {
        cg_error floor_err = CG_ERROR_INIT;
        if (!check_version_not_below_builtin_quiet(engine, cg_bundle_info_version_name(&live), &floor_err,
                                                   &report_floor_stat, &floor_debug_msg, &floor_error_msg)) {
            cg_err_clear(&floor_err);
            below_floor = true;
        } else {
            cg_reset_state local_prev = {0};
            if (out) {
                capture_staged_previous_locked(engine, out);
                out->had_previous_status = !cg_bundle_info_is_unknown(&live);
                out->previous_status = cg_bundle_info_status(&live);
                previous_name = cg_strdup(out->previous_name);
            } else {
                cg_store_capture_reset_state(engine, &local_prev);
                cg_bundle_info current;
                current_bundle_quiet(engine, &current);
                previous_name = cg_strdup(cg_bundle_info_version_name(&current));
                cg_bundle_info_clear(&current);
            }
            atomic_fetch_add(&engine->reset_epoch, 1);
            uint64_t storage_rev = 0;
            uint64_t generation = set_current_bundle_path_locked(engine, sl, dir, &storage_rev);
            if (out) {
                out->active_gen = generation;
                out->storage_rev = storage_rev;
            }
            cg_store_set_bundle_status_locked(engine, target_id, CG_BUNDLE_PENDING);
            if (clear_all_next) {
                KV_PUT_KEY(engine, keys.next, NULL);
            } else {
                cg_bundle_info queued;
                if (next_bundle_quiet(engine, &queued)) {
                    if (strcmp(cg_bundle_info_id(&queued), target_id) == 0) KV_PUT_KEY(engine, keys.next, NULL);
                    cg_bundle_info_clear(&queued);
                }
            }
            preserve_fallback_for_watchdog_locked(engine, out ? &out->previous_state : &local_prev, target_id);
            if (!out) cg_reset_state_clear(&local_prev);
            ok = true;
        }
    } else {
        if (!is_tombstone) cg_store_set_bundle_status_locked(engine, target_id, CG_BUNDLE_ERROR);
        send_set_fail = true;
    }
    cg_unlock(&engine->active_bundle_lock);
    cg_engine_storage_unlock(sl);
    cg_unlock(&engine->plugin.next_bundle_lock);
    emit_deferred_floor_logs(engine, floor_debug_msg, floor_error_msg);
    if (below_floor) {
        if (report_floor_stat)
            cg_stats_send_stats(engine, "version_below_native", cg_bundle_info_version_name(&live), NULL, NULL);
    } else if (ok) {
        cg_host_will_switch_bundle(&engine->host, dir);
        cg_info(&engine->host, "Current bundle set to: %s", *dir ? dir : CG_BUNDLE_ID_BUILTIN);
        cg_stats_send_stats(engine, "set", cg_bundle_info_version_name(&live), previous_name, NULL);
    } else if (send_set_fail) {
        cg_stats_send_stats(engine, "set_fail", cg_bundle_info_version_name(&live), NULL, NULL);
    }
    free(previous_name);
    cg_bundle_info_clear(&live);
    free(dir);
    return ok ? CG_RESET_STAGE_STAGED : CG_RESET_STAGE_FAILED;
}

bool cg_store_stage_reset_to_bundle_atomic(cg_engine *engine, const char *target_id, bool clear_all_next,
                                           cg_staged_transition *out) {
    return cg_store_stage_reset_to_bundle_atomic_if(engine, target_id, clear_all_next, false, 0, 0, out) ==
           CG_RESET_STAGE_STAGED;
}

void cg_store_preserve_fallback_for_watchdog(cg_engine *engine, const cg_reset_state *previous_state,
                                             const char *activating_id) {
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    preserve_fallback_for_watchdog_locked(engine, previous_state, activating_id);
    cg_engine_storage_unlock(sl);
}

void cg_store_finalize_reset_transition(cg_engine *engine, const char *previous_bundle_name, bool internal) {
    cg_download_cancel_all_in_process(engine);
    cg_host_cancel_all_downloads(&engine->host);
    cg_scheduled_cancel_scheduled_downloads(engine, NULL);
    if (!internal) {
        cg_bundle_info current;
        cg_store_current_bundle(engine, &current);
        cg_stats_send_stats(engine, "reset", cg_bundle_info_version_name(&current), previous_bundle_name, NULL);
        cg_bundle_info_clear(&current);
    }
}

static uint64_t reset_with_generation(cg_engine *engine, bool internal, uint64_t *storage_rev_out) {
    cg_debug(&engine->host, "reset: %s", internal ? "true" : "false");
    cg_bundle_info current;
    cg_store_current_bundle(engine, &current);
    char *previous = cg_strdup(cg_bundle_info_version_name(&current));
    cg_bundle_info_clear(&current);
    uint64_t generation = cg_store_prepare_reset_state_for_transition_with_generation(engine, storage_rev_out);
    cg_store_finalize_reset_transition(engine, previous, internal);
    free(previous);
    return generation;
}

void cg_store_reset(cg_engine *engine, bool internal) { (void)reset_with_generation(engine, internal, NULL); }

char *cg_store_stored_native_build_version(cg_engine *engine) {
    char *key = CG_CONFIG_DUP(engine, keys.native_build_version);
    char *current = kv_or(engine, key, "");
    free(key);
    if (*current) return current;
    free(current);
    key = CG_CONFIG_DUP(engine, keys.legacy_native_build_version);
    char *legacy = kv_or(engine, key, "");
    free(key);
    return legacy;
}

void cg_store_auto_reset(cg_engine *engine, const char *current_native_build_version,
                         bool reset_when_native_version_changed) {
    cg_bundle_info current;
    cg_store_current_bundle(engine, &current);
    if (!cg_bundle_info_is_builtin(&current) && !cg_store_bundle_exists(engine, cg_bundle_info_id(&current))) {
        cg_info(&engine->host, "Folder at bundle path does not exist. Triggering reset.");
        cg_bundle_info_clear(&current);
        cg_store_reset(engine, false);
        return;
    }
    char *key = CG_CONFIG_DUP(engine, keys.server_path);
    char *bundle_path = kv(engine, key);
    free(key);
    bool has_info = cg_store_has_stored_bundle_info(engine, cg_bundle_info_id(&current));
    char *builtin = builtin_path(engine);
    const char *foreign =
        bundle_path && strcmp(bundle_path, builtin) != 0 && strcmp(bundle_path, "public") != 0 ? bundle_path : NULL;
    bool foreign_reset =
        cg_policy_should_reset_for_foreign_bundle(foreign, cg_bundle_info_is_builtin(&current), has_info);
    free(builtin);
    free(bundle_path);
    cg_bundle_info_clear(&current);
    if (foreign_reset) {
        cg_info(&engine->host,
                "Current bundle id is not one of the bundle ids stored by this plugin. Triggering reset.");
        cg_store_reset(engine, false);
        return;
    }
    char *previous = cg_store_stored_native_build_version(engine);
    const char *native = cg_or_empty(current_native_build_version);
    if (reset_when_native_version_changed && *previous && *native && strcmp(previous, native) != 0) {
        cg_info(&engine->host,
                "Stored native build version %s does not match current native build version %s. Triggering reset.",
                previous, native);
        cg_store_reset(engine, false);
        free(previous);
        return;
    }
    free(previous);
}

bool cg_store_enforce_startup_version_floor(cg_engine *engine) {
    char *path = builtin_path(engine);
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->active_bundle_lock);
    cg_bundle_info current;
    current_bundle_quiet(engine, &current);
    if (cg_bundle_info_is_builtin(&current)) {
        cg_bundle_info_clear(&current);
        cg_unlock(&engine->active_bundle_lock);
        cg_engine_storage_unlock(sl);
        free(path);
        return false;
    }
    cg_error floor_err = CG_ERROR_INIT;
    bool report_floor_stat = false;
    char *floor_debug_msg = NULL;
    char *floor_error_msg = NULL;
    bool ok = check_version_not_below_builtin_quiet(engine, cg_bundle_info_version_name(&current), &floor_err,
                                                    &report_floor_stat, &floor_debug_msg, &floor_error_msg);
    cg_err_clear(&floor_err);
    if (ok) {
        cg_bundle_info_clear(&current);
        cg_unlock(&engine->active_bundle_lock);
        cg_engine_storage_unlock(sl);
        free(path);
        emit_deferred_floor_logs(engine, floor_debug_msg, floor_error_msg);
        return false;
    }
    char *previous_name = cg_strdup(cg_bundle_info_version_name(&current));
    cg_bundle_info next;
    if (next_bundle_quiet(engine, &next)) {
        if (strcmp(cg_bundle_info_id(&next), cg_bundle_info_id(&current)) == 0)
            KV_PUT_KEY(engine, keys.next, NULL);
        cg_bundle_info_clear(&next);
    }
    (void)set_current_bundle_path_locked(engine, sl, path, NULL);
    set_fallback_bundle(engine, NULL);
    cg_bundle_info after;
    current_bundle_quiet(engine, &after);
    char *builtin_name = cg_strdup(cg_bundle_info_version_name(&after));
    cg_bundle_info_clear(&after);
    cg_bundle_info_clear(&current);
    cg_unlock(&engine->active_bundle_lock);
    cg_engine_storage_unlock(sl);
    emit_deferred_floor_logs(engine, floor_debug_msg, floor_error_msg);
    cg_info(&engine->host, "Stored startup bundle is below the native version. Falling back to builtin.");
    cg_host_will_switch_bundle(&engine->host, path);
    cg_info(&engine->host, "Current bundle set to: %s", *path ? path : CG_BUNDLE_ID_BUILTIN);
    free(path);
    if (report_floor_stat) cg_stats_send_stats(engine, "version_below_native", previous_name, NULL, NULL);
    cg_stats_send_stats(engine, "reset", builtin_name, previous_name, NULL);
    free(builtin_name);
    free(previous_name);
    return true;
}

typedef struct {
    char *previous_id;
    char *previous_version;
} delete_previous_job;

static void delete_previous_drop(void *ctx) {
    delete_previous_job *job = ctx;
    free(job->previous_id);
    free(job->previous_version);
    free(job);
}

static void delete_previous_run(cg_engine *engine, void *ctx) {
    delete_previous_job *job = ctx;
    if (!cg_scheduled_cancel_bundle_download(engine, job->previous_id, job->previous_version)) {
        cg_error_log(&engine->host, "Failed to cancel previous bundle download before delete");
        return;
    }
    if (cg_store_delete_bundle(engine, job->previous_id, true, false))
        cg_info(&engine->host, "Deleted previous bundle: %s", job->previous_version);
    else
        cg_debug(&engine->host, "Previous bundle delete incomplete, will retry: %s", job->previous_id);
}

void cg_set_success_plan_clear(cg_set_success_plan *plan) {
    if (!plan) return;
    free(plan->loaded_version);
    free(plan->previous_id);
    free(plan->previous_version);
    memset(plan, 0, sizeof *plan);
}

void cg_store_set_success_quiet_plan(cg_engine *engine, const char *id, bool auto_delete_previous,
                                     cg_set_success_plan *out) {
    if (out) memset(out, 0, sizeof *out);
    cg_store_set_bundle_status_locked(engine, id, CG_BUNDLE_SUCCESS);
    cg_bundle_info fallback, preview, bundle, next;
    fallback_bundle_quiet(engine, &fallback);
    bool has_preview = preview_fallback_bundle_quiet(engine, &preview);
    bool fallback_is_preview =
        has_preview && strcmp(cg_bundle_info_id(&preview), cg_bundle_info_id(&fallback)) == 0;
    if (has_preview) cg_bundle_info_clear(&preview);
    get_bundle_info_quiet(engine, id, &bundle);
    cg_store_reset_incomplete_retry(engine, cg_bundle_info_version_name(&bundle));
    cg_store_clear_interrupted_bundle(engine, id);
    const char *previous_id = cg_bundle_info_id(&fallback);
    const char *previous_version = cg_bundle_info_version_name(&fallback);
    bool has_next = next_bundle_quiet(engine, &next);
    bool previous_is_next = has_next && strcmp(cg_bundle_info_id(&next), previous_id) == 0 &&
                            !cg_bundle_info_is_deleted(&next) && !cg_bundle_info_is_error(&next) &&
                            !cg_bundle_info_is_deleting(&next);
    if (has_next) cg_bundle_info_clear(&next);
    bool delete_previous = auto_delete_previous && !cg_bundle_info_is_builtin(&fallback) &&
                           strcmp(previous_id, id) != 0 && !fallback_is_preview && !previous_is_next;
    bool persist_deleting_failed = false;
    if (delete_previous && !save_with_status_quiet(engine, previous_id, &fallback, CG_BUNDLE_DELETING)) {
        persist_deleting_failed = true;
        cg_store_enqueue_pending_delete(engine, previous_id);
    }
    set_fallback_bundle(engine, &bundle);
    if (out) {
        out->loaded_version = cg_strdup(cg_bundle_info_version_name(&bundle));
        out->delete_previous = delete_previous;
        out->persist_deleting_failed = persist_deleting_failed;
        if (delete_previous) {
            out->previous_id = cg_strdup(previous_id);
            out->previous_version = cg_strdup(previous_version);
        }
    }
    cg_bundle_info_clear(&bundle);
    cg_bundle_info_clear(&fallback);
}

void cg_store_finish_set_success(cg_engine *engine, cg_set_success_plan *plan) {
    if (!plan) return;
    cg_info(&engine->host, "Version successfully loaded: %s", cg_or_empty(plan->loaded_version));
    if (plan->persist_deleting_failed) {
        cg_error_log(&engine->host, "Failed to persist DELETING for previous bundle; queueing durable retry");
    }
    if (plan->delete_previous && plan->previous_id) {
        delete_previous_job *job = cg_calloc(1, sizeof(delete_previous_job));
        job->previous_id = plan->previous_id;
        job->previous_version = plan->previous_version;
        plan->previous_id = NULL;
        plan->previous_version = NULL;
        cg_engine_spawn_strong(engine, "delete", delete_previous_run, job, delete_previous_drop);
    }
    cg_set_success_plan_clear(plan);
}

void cg_store_set_success(cg_engine *engine, const char *id, bool auto_delete_previous) {
    cg_set_success_plan plan = {0};
    cg_store_set_success_quiet_plan(engine, id, auto_delete_previous, &plan);
    cg_store_finish_set_success(engine, &plan);
}

void cg_store_set_error(cg_engine *engine, const char *id) { cg_store_set_bundle_status(engine, id, CG_BUNDLE_ERROR); }

/* ---------------------------------------------------------------- cleanup */

cg_strs cg_store_allowed_bundle_ids_for_cleanup(cg_engine *engine) {
    cg_strs allowed = {0};
    cg_bundle_list records;
    cg_store_list(engine, true, &records);
    for (size_t i = 0; i < records.len; i++) {
        const cg_bundle_info *info = &records.items[i];
        /* DELETED tombstones must not protect leftover folders; DELETING stays protected so
         * drain_pending_deletes owns the removal. */
        if (*cg_bundle_info_id(info) && !cg_bundle_info_is_deleted(info))
            cg_strs_push_copy(&allowed, cg_bundle_info_id(info));
    }
    cg_bundle_list_clear(&records);
    cg_strs_push(&allowed, cg_store_current_bundle_id(engine));
    cg_bundle_info bundle;
    cg_store_fallback_bundle(engine, &bundle);
    if (!cg_bundle_info_is_deleting(&bundle)) cg_strs_push_copy(&allowed, cg_bundle_info_id(&bundle));
    cg_bundle_info_clear(&bundle);
    if (cg_store_next_bundle(engine, &bundle)) {
        if (!cg_bundle_info_is_deleting(&bundle)) cg_strs_push_copy(&allowed, cg_bundle_info_id(&bundle));
        cg_bundle_info_clear(&bundle);
    }
    if (cg_store_preview_fallback_bundle(engine, &bundle)) {
        if (!cg_bundle_info_is_deleting(&bundle)) cg_strs_push_copy(&allowed, cg_bundle_info_id(&bundle));
        cg_bundle_info_clear(&bundle);
    }
    sort_dedup(&allowed);
    return allowed;
}

void cg_store_cleanup_download_directories(cg_engine *engine, const cg_strs *allowed, const cg_cancelled_fn *cancelled) {
    char *root = CG_CONFIG_DUP(engine, bundle_root);
    cg_strs names;
    if (!read_dir(root, &names)) {
        free(root);
        return;
    }
    for (size_t i = 0; i < names.len; i++) {
        if (cg_cancelled_fn_check(cancelled)) {
            cg_warn(&engine->host, "cleanupDownloadDirectories was cancelled");
            break;
        }
        char *path = cg_fsutil_join(root, names.items[i]);
        char *id = cg_utf8_lossy((const uint8_t *)names.items[i], strlen(names.items[i]));
        if (cg_fsutil_is_dir(path) && !cg_strs_contains(allowed, id)) {
            cg_error err = CG_ERROR_INIT;
            if (cg_store_remove_path(path, &err)) {
                if (!cg_fsutil_exists(path)) {
                    cg_store_save_bundle_info(engine, id, NULL);
                    cg_info(&engine->host, "Deleted orphan bundle directory");
                    cg_debug(&engine->host, "Bundle ID: %s", id);
                } else {
                    cg_error_log(&engine->host, "Orphan bundle directory still present after delete");
                }
            } else {
                cg_error_log(&engine->host, "Failed to delete orphan bundle directory");
                cg_debug(&engine->host, "Bundle ID: %s, Error: %s", id, cg_or_empty(err.message));
                cg_err_clear(&err);
            }
        }
        free(id);
        free(path);
    }
    cg_strs_free(&names);
    free(root);
}

void cg_store_cleanup_orphaned_temp_folders(cg_engine *engine, const cg_cancelled_fn *cancelled) {
    char *root = CG_CONFIG_DUP(engine, storage_root);
    cg_strs names;
    if (!read_dir(root, &names)) {
        free(root);
        return;
    }
    for (size_t i = 0; i < names.len; i++) {
        if (cg_cancelled_fn_check(cancelled)) {
            cg_warn(&engine->host, "cleanupOrphanedTempFolders was cancelled");
            break;
        }
        char *name = cg_utf8_lossy((const uint8_t *)names.items[i], strlen(names.items[i]));
        char *path = cg_fsutil_join(root, names.items[i]);
        bool stop = false;
        if (cg_fsutil_is_dir(path) && cg_starts_with(name, CG_TEMP_UNZIP_PREFIX)) {
            if (cg_scheduled_running_jobs() > 0 || cg_download_has_active_in_process(engine)) {
                /* An active scheduled or in-process download on this storage root may be extracting into it. */
                cg_info(&engine->host, "Download running, orphaned temp folders are swept next launch");
                stop = true;
            } else {
                cg_error err = CG_ERROR_INIT;
                if (cg_store_remove_path(path, &err)) {
                    cg_info(&engine->host, "Deleted orphaned temp unzip folder");
                } else {
                    cg_error_log(&engine->host, "Failed to delete orphaned temp folder");
                    cg_debug(&engine->host, "Folder: %s, Error: %s", name, cg_or_empty(err.message));
                    cg_err_clear(&err);
                }
            }
        }
        free(path);
        free(name);
        if (stop) break;
    }
    cg_strs_free(&names);
    free(root);
}

void cg_store_cleanup_delta_cache(cg_engine *engine) {
    char *cache = CG_CONFIG_DUP(engine, cache_dir);
    if (*cache && cg_fsutil_exists(cache)) {
        cg_error err = CG_ERROR_INIT;
        if (cg_store_remove_path(cache, &err)) {
            cg_info(&engine->host, "Cleaned up delta cache folder");
        } else {
            cg_error_log(&engine->host, "Failed to cleanup delta cache");
            cg_debug(&engine->host, "Error: %s", cg_or_empty(err.message));
            cg_err_clear(&err);
        }
    }
    free(cache);
}

void cg_store_new_download_record(cg_engine *engine, const char *version, cg_bundle_info *out) {
    char *id = cg_store_random_id();
    char *now = cg_bundle_iso8601_now();
    cg_bundle_info_init(out, id, version, CG_BUNDLE_DOWNLOADING, now, "");
    cg_store_save_bundle_info(engine, id, out);
    free(now);
    free(id);
}
