/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/*
 * Bundle store (Rust engine/store.rs): the registry of downloaded bundles (`<id>_info`
 * records), the current / next / fallback pointers, and the bundle directories.
 *
 * Keys, value formats and directory layout match every previous plugin version so existing
 * installs keep working after upgrade (and downgrade).
 *
 * Rust Option<BundleInfo> results are `bool f(..., cg_bundle_info *out)`: true (Some) with
 * *out initialized (the caller clears it), false (None) with *out untouched. Plain
 * BundleInfo results always initialize *out.
 */
#ifndef CG_ENGINE_STORE_H
#define CG_ENGINE_STORE_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#include "bundle.h"
#include "engine/engine_api.h"
#include "rt/err.h"
#include "rt/str.h"

#define CG_TEMP_UNZIP_PREFIX "capgo_unzip_"
#define CG_MAX_INCOMPLETE_DOWNLOAD_RETRIES 3

/* `&dyn Fn() -> bool` cancellation probe. A NULL function never cancels. */
typedef struct {
    bool (*cancelled)(void *ctx);
    void *ctx;
} cg_cancelled_fn;

static inline bool cg_cancelled_fn_check(const cg_cancelled_fn *probe) {
    return probe && probe->cancelled && probe->cancelled(probe->ctx);
}

/* Vec<BundleInfo>. */
typedef struct {
    cg_bundle_info *items;
    size_t len, cap;
} cg_bundle_list;

/* Takes ownership of *info's members (*info is zeroed). */
void cg_bundle_list_push(cg_bundle_list *list, cg_bundle_info *info);
void cg_bundle_list_clear(cg_bundle_list *list);

/* Snapshot of the pointers a reset rewrites, restorable if the reload fails (ResetState). */
typedef struct {
    char *current_bundle_path; /* never NULL */
    char *fallback_bundle_id;  /* never NULL */
    char *next_bundle_id;      /* NULL = None */
} cg_reset_state;

void cg_reset_state_clear(cg_reset_state *state);

/* random_id: 10 random `[0-9A-Za-z]` characters (bundle ids, temp folder names). malloc'd. */
char *cg_store_random_id(void);
/* resolve_inside: resolves `relative` inside `root`, rejecting traversal and (when it exists)
 * symlinks that point outside `root` ("escapes_base"). malloc'd, NULL with *err. */
char *cg_store_resolve_inside(const char *root, const char *relative, cg_error *err);
/* remove_path: a file is unlinked, a directory removed with its content (iteratively,
 * symlinks never followed), a missing path is fine. *err holds the io::Error (see fsutil.h). */
bool cg_store_remove_path(const char *path, cg_error *err);

bool cg_store_has_stored_bundle_info(cg_engine *engine, const char *id);
/* get_bundle_info(Option<&str>): id NULL means "unknown". Always initializes *out. */
void cg_store_get_bundle_info(cg_engine *engine, const char *id, cg_bundle_info *out);
/* Caller holds storage_lock (and optionally active_bundle_lock): reads without calling host.log. */
void cg_store_get_bundle_info_locked(cg_engine *engine, const char *id, cg_bundle_info *out);
/* save_bundle_info: info NULL removes the record. */
bool cg_store_save_bundle_info(cg_engine *engine, const char *id, const cg_bundle_info *info);
/* Caller holds storage_lock (and optionally active_bundle_lock): saves without calling host.log. */
bool cg_store_save_bundle_info_locked(cg_engine *engine, const char *id, const cg_bundle_info *info);
void cg_store_set_bundle_status(cg_engine *engine, const char *id, cg_bundle_status status);
/* Caller holds storage_lock (and optionally active_bundle_lock): updates status without calling host.log. */
void cg_store_set_bundle_status_locked(cg_engine *engine, const char *id, cg_bundle_status status);
/* Bundles on disk (raw false) or every stored record (raw true), sorted by id. *out is
 * initialized (zeroed first). */
void cg_store_list(cg_engine *engine, bool raw, cg_bundle_list *out);
bool cg_store_get_bundle_info_by_name(cg_engine *engine, const char *version, cg_bundle_info *out);
/* malloc'd, NULL with *err (invalid id). */
char *cg_store_bundle_directory(cg_engine *engine, const char *id, cg_error *err);
bool cg_store_bundle_exists(cg_engine *engine, const char *id);
/* Caller holds storage_lock (and optionally active_bundle_lock): checks existence without calling host.log. */
bool cg_store_bundle_exists_locked(cg_engine *engine, const char *id);

/* ---- current / fallback / next */
char *cg_store_current_bundle_path(cg_engine *engine);
bool cg_store_is_using_builtin(cg_engine *engine);
char *cg_store_current_bundle_id(cg_engine *engine);
void cg_store_current_bundle(cg_engine *engine, cg_bundle_info *out);
/* Caller holds storage_lock (and optionally active_bundle_lock): reads without calling host.log. */
void cg_store_current_bundle_locked(cg_engine *engine, cg_bundle_info *out);
/* leave_failed_current_bundle: the current bundle `failed_id` crashed the app (crash-loop
 * breaker, at plugin load): the current bundle goes back to the last successful one, else
 * builtin. No reload. */
void cg_store_leave_failed_current_bundle(cg_engine *engine, const char *failed_id);
void cg_store_fallback_bundle(cg_engine *engine, cg_bundle_info *out);
bool cg_store_next_bundle(cg_engine *engine, cg_bundle_info *out);
/* Caller holds storage_lock (and optionally next_bundle_lock): reads without calling host.log. */
bool cg_store_next_bundle_locked(cg_engine *engine, cg_bundle_info *out);
bool cg_store_preview_fallback_bundle(cg_engine *engine, cg_bundle_info *out);
/* fallback NULL clears it. */
bool cg_store_set_preview_fallback_bundle(cg_engine *engine, const char *fallback);
/* Result of cg_store_set_next_bundle_locked (caller holds storage_lock).
 * When `updated` is true, caller emits `set_next` stats + `setNext` event AFTER unlocking
 * storage_lock, then calls cg_set_next_outcome_clear. */
typedef struct {
    bool ok;
    bool updated;
    bool skipped_current_success;
    cg_bundle_info bundle;
    char *current_version;
} cg_set_next_outcome;

void cg_set_next_outcome_clear(cg_set_next_outcome *outcome);
/* Caller holds storage_lock and `next` is non-NULL. Initializes *out. */
void cg_store_set_next_bundle_locked(cg_engine *engine, const char *next, cg_set_next_outcome *out);
/* Caller holds storage_lock. Clears stored next bundle key. */
void cg_store_clear_next_bundle_locked(cg_engine *engine);
/* Finishes cg_store_set_next_bundle_locked OUTSIDE all locks (stats + setNext event + clear). */
bool cg_store_finish_set_next_bundle(cg_engine *engine, cg_set_next_outcome *outcome);
/* Clears stored next bundle under storage_lock only when it still equals expected_id. */
bool cg_store_clear_next_bundle_if_matches(cg_engine *engine, const char *expected_id);
/* next NULL clears it. */
bool cg_store_set_next_bundle(cg_engine *engine, const char *next);
/* Clears stored next bundle when it matches the currently active bundle (PR #948). */
bool cg_store_clear_next_bundle_if_current(cg_engine *engine);
/* builtinMinimum version floor gate; sends version_below_native stat once per distinct rejection. */
bool cg_store_require_version_not_below_builtin(cg_engine *engine, const char *version, cg_error *err);

/* ---- interrupted download retry accounting (PR #1024) */
int cg_store_incomplete_retry_count(cg_engine *engine, const char *version);
void cg_store_reserve_incomplete_retry(cg_engine *engine, const char *version);
bool cg_store_charge_incomplete_retry(cg_engine *engine, const char *version, bool admitted_retry, bool *charged_out);
void cg_store_refund_incomplete_retry(cg_engine *engine, const char *version);
void cg_store_reset_incomplete_retry(cg_engine *engine, const char *version);
void cg_store_mark_integrity_blocked_version(cg_engine *engine, const char *version);
bool cg_store_is_integrity_blocked_version(cg_engine *engine, const char *version);
void cg_store_clear_incomplete_download_retry_state(cg_engine *engine, const char *bundle_id, const char *version);
void cg_store_mark_interrupted_bundle(cg_engine *engine, const char *bundle_id);
bool cg_store_is_interrupted_bundle(cg_engine *engine, const char *bundle_id);
void cg_store_clear_interrupted_bundle(cg_engine *engine, const char *bundle_id);
void cg_store_remove_capped_interrupted_bundle_files(cg_engine *engine, const char *bundle_id, const char *version);
bool cg_store_find_registry_bundle_by_version_name(cg_engine *engine, const char *version, cg_bundle_info *out);
void cg_store_reconcile_interrupted_downloads(cg_engine *engine);

/* ---- delete */
void cg_store_enqueue_pending_delete(cg_engine *engine, const char *id);
/* Deletes a bundle folder under the process-wide per-storage-root lock (dropped across
 * cancellation hooks/waits). */
bool cg_store_delete_bundle(cg_engine *engine, const char *id, bool remove_info, bool cancel_active_download);
/* Resumes deletes interrupted by a kill, one by one (75 ms apart). */
void cg_store_drain_pending_deletes(cg_engine *engine);

/* ---- set / reset */
typedef struct {
    cg_reset_state previous_state;
    char *previous_name;
    uint64_t queue_generation;
    uint64_t active_gen;
    uint64_t storage_rev;
    bool had_previous_status;
    cg_bundle_status previous_status;
} cg_staged_transition;

void cg_staged_transition_clear(cg_staged_transition *staged);

typedef struct {
    cg_reset_state previous_state;
    uint64_t next_generation;
    uint64_t active_generation;
    uint64_t storage_activation_rev;
    char *target_id;
    bool had_previous_status;
    cg_bundle_status previous_status;
    bool is_builtin;
} cg_set_bundle_attempt;

void cg_set_bundle_attempt_clear(cg_set_bundle_attempt *attempt);
bool cg_store_set_bundle(cg_engine *engine, const char *id);
bool cg_store_set_bundle_with_generation(cg_engine *engine, const char *id, uint64_t *gen_out,
                                         uint64_t *storage_rev_out);
bool cg_store_set_bundle_for_reload(cg_engine *engine, const char *id, bool clear_next_if_current,
                                    cg_set_bundle_attempt *out);
bool cg_store_can_set(cg_engine *engine, const cg_bundle_info *bundle);
bool cg_store_stage_pending_reload(cg_engine *engine, const cg_bundle_info *bundle);
bool cg_store_stage_pending_reload_with_generation(cg_engine *engine, const cg_bundle_info *bundle, uint64_t *gen_out,
                                                   uint64_t *storage_rev_out);
bool cg_store_stage_pending_reload_atomic(cg_engine *engine, const cg_bundle_info *bundle, bool mark_pending,
                                          cg_staged_transition *out);
bool cg_store_stage_preview_fallback_reload(cg_engine *engine, const cg_bundle_info *bundle);
bool cg_store_stage_preview_fallback_reload_atomic(cg_engine *engine, const cg_bundle_info *bundle,
                                                   cg_staged_transition *out);
void cg_store_finalize_pending_reload(cg_engine *engine, const cg_bundle_info *bundle,
                                      const char *previous_bundle_name);
/* *out initialized. */
void cg_store_capture_reset_state(cg_engine *engine, cg_reset_state *out);
void cg_store_restore_reset_state(cg_engine *engine, const cg_reset_state *state);
/* Caller holds storage_lock and engine->active_bundle_lock. Returns the bumped active_bundle_generation.
 * Must not call host.log; any fallback warning is returned via *warn_out (caller frees & logs after unlock). */
struct cg_storage_lock;
uint64_t cg_store_restore_reset_state_locked(cg_engine *engine, struct cg_storage_lock *sl, const cg_reset_state *state,
                                             uint64_t *storage_rev_out, char **warn_out);
void cg_store_prepare_reset_state_for_transition(cg_engine *engine);
uint64_t cg_store_prepare_reset_state_for_transition_with_generation(cg_engine *engine, uint64_t *storage_rev_out);
typedef enum {
    CG_RESET_STAGE_STAGED = 0,
    CG_RESET_STAGE_SUPERSEDED,
    CG_RESET_STAGE_FAILED,
} cg_reset_stage_status;

void cg_store_prepare_reset_transition_atomic(cg_engine *engine, cg_staged_transition *out);
cg_reset_stage_status cg_store_prepare_reset_transition_atomic_if(cg_engine *engine, bool has_expected,
                                                                uint64_t expected_active_gen,
                                                                uint64_t expected_storage_rev,
                                                                cg_staged_transition *out);
bool cg_store_stage_reset_to_bundle_atomic(cg_engine *engine, const char *target_id, bool clear_all_next,
                                           cg_staged_transition *out);
cg_reset_stage_status cg_store_stage_reset_to_bundle_atomic_if(cg_engine *engine, const char *target_id,
                                                               bool clear_all_next, bool has_expected,
                                                               uint64_t expected_active_gen,
                                                               uint64_t expected_storage_rev,
                                                               cg_staged_transition *out);
/* Restores keys.fallback from previous_state (or builtin when empty or equal to activating_id)
 * under storage_lock without host callbacks, so a watchdog rollback still sees the previous fallback. */
void cg_store_preserve_fallback_for_watchdog(cg_engine *engine, const cg_reset_state *previous_state,
                                             const char *activating_id);
void cg_store_finalize_reset_transition(cg_engine *engine, const char *previous_bundle_name, bool internal);
void cg_store_reset(cg_engine *engine, bool internal);
/* Resets to builtin when the current bundle is gone, foreign, or the native app changed. */
void cg_store_auto_reset(cg_engine *engine, const char *current_native_build_version,
                         bool reset_when_native_version_changed);
/* Resets an active non-builtin bundle below builtinMinimum to builtin under storage_lock
 * without cancelling unrelated downloads or clearing an unrelated queued `next` bundle. */
bool cg_store_enforce_startup_version_floor(cg_engine *engine);
/* Persisted native build version (legacy fallback included). malloc'd, never NULL. */
char *cg_store_stored_native_build_version(cg_engine *engine);
/* Marks `id` successful and makes it the fallback; optionally deletes the previous fallback
 * on a "delete" thread holding a strong engine reference (Rust `self: &Arc<Self>`). */
typedef struct {
    char *loaded_version;
    bool delete_previous;
    bool persist_deleting_failed;
    char *previous_id;
    char *previous_version;
} cg_set_success_plan;

void cg_set_success_plan_clear(cg_set_success_plan *plan);
void cg_store_set_success_quiet_plan(cg_engine *engine, const char *id, bool auto_delete_previous,
                                     cg_set_success_plan *out);
void cg_store_finish_set_success(cg_engine *engine, cg_set_success_plan *plan);
void cg_store_set_success(cg_engine *engine, const char *id, bool auto_delete_previous);
void cg_store_set_error(cg_engine *engine, const char *id);

/* ---- cleanup */
/* BTreeSet<String>: sorted, unique. */
cg_strs cg_store_allowed_bundle_ids_for_cleanup(cg_engine *engine);
/* Deletes bundle folders that no record protects (`allowed` need not be sorted). */
void cg_store_cleanup_download_directories(cg_engine *engine, const cg_strs *allowed, const cg_cancelled_fn *cancelled);
/* Deletes leftover `capgo_unzip_*` folders from interrupted installs. */
void cg_store_cleanup_orphaned_temp_folders(cg_engine *engine, const cg_cancelled_fn *cancelled);
void cg_store_cleanup_delta_cache(cg_engine *engine);
/* A DOWNLOADING record with a new random id, saved. *out initialized. */
void cg_store_new_download_record(cg_engine *engine, const char *version, cg_bundle_info *out);

#endif
