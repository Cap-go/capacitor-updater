/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/*
 * Reload, `notifyAppReady` and rollback (Rust engine/plugin/ready.rs), plus the splash
 * screen. Uses engine->plugin.ready, .app_ready_check, .splash_timer and .confirmation.
 */
#ifndef CG_PLUGIN_READY_H
#define CG_PLUGIN_READY_H

#include <stdbool.h>
#include <stdint.h>

#include "bundle.h"
#include "engine/engine_api.h"
#include "engine/plugin/plugin.h"
#include "engine/store.h"
#include "rt/json.h"

/* The document-start script stamping notifyAppReady calls with `generation`. malloc'd. */
char *cg_ready_ready_generation_script(int64_t generation);

void cg_ready_arm_pending_ready_wait(cg_engine *engine);
void cg_ready_clear_pending_ready_wait(cg_engine *engine);
/* Waits until the ready signal count passes `token` or timeout_ms elapses. */
bool cg_ready_wait_for_app_ready(cg_engine *engine, uint64_t token, int64_t timeout_ms);
void cg_ready_send_ready_to_js(cg_engine *engine, const cg_bundle_info *current, const char *message);
/* Duration in ms. */
int64_t cg_ready_app_ready_check_timeout(cg_engine *engine);
void cg_ready_check_app_ready(cg_engine *engine, int64_t wait_ms);
void cg_ready_check_app_ready_for_tokens(cg_engine *engine, int64_t wait_ms, bool has_expected,
                                         uint64_t expected_active_gen, uint64_t expected_storage_rev);
void cg_ready_invalidate_app_ready_check(cg_engine *engine);
void cg_ready_check_revert(cg_engine *engine);
void cg_ready_disarm_ready_guard(cg_engine *engine, int64_t generation);
/* reported NULL = None. */
bool cg_ready_accepts_ready_call(cg_engine *engine, const int64_t *reported);
/* Result of reloading the WebView on the current bundle (Rust ReloadOutcome). */
typedef enum {
    CG_RELOAD_OK = 0,
    CG_RELOAD_HOST_REJECTED,
    CG_RELOAD_APP_READY_NOT_RECEIVED,
    CG_RELOAD_SUPERSEDED,
} cg_reload_outcome;

/* Result of direct update installation (Rust DirectApplyOutcome). */
typedef enum {
    CG_DIRECT_APPLY_OK = 0,
    CG_DIRECT_APPLY_HOST_REJECTED,
    CG_DIRECT_APPLY_WATCHDOG,
    CG_DIRECT_APPLY_SUPERSEDED,
} cg_direct_apply_outcome;

bool cg_ready_apply_current_bundle(cg_engine *engine);
void cg_ready_restore_live_bundle(cg_engine *engine);
cg_reload_outcome cg_ready_reload_app_outcome_for(cg_engine *engine, bool has_expected, uint64_t expected_active_gen,
                                                  uint64_t expected_storage_rev);
cg_reload_outcome cg_ready_reload_app_outcome(cg_engine *engine);
bool cg_ready_reload_app(cg_engine *engine);
cg_reload_outcome cg_ready_reload_without_waiting_for(cg_engine *engine, bool has_expected,
                                                      uint64_t expected_active_gen, uint64_t expected_storage_rev);
bool cg_ready_reload_without_waiting(cg_engine *engine);
cg_direct_apply_outcome cg_ready_apply_downloaded_bundle(cg_engine *engine, const cg_bundle_info *bundle);
bool cg_ready_should_restore_after_reload_failure(cg_engine *engine, cg_reload_outcome outcome,
                                                  const cg_bundle_info *attempted);
void cg_ready_clear_next_if_unchanged(cg_engine *engine, uint64_t expected_gen, const char *installed_id,
                                      const char *previous_next_id);
bool cg_ready_restore_if_still_owner_with_status(cg_engine *engine, const cg_reset_state *previous,
                                                 uint64_t expected_next_gen, uint64_t expected_active_gen,
                                                 uint64_t expected_storage_rev, const char *restore_target_id,
                                                 bool has_restore_status, cg_bundle_status restore_status,
                                                 const char *context);
bool cg_ready_restore_if_still_owner(cg_engine *engine, const cg_reset_state *previous, uint64_t expected_next_gen,
                                     uint64_t expected_active_gen, uint64_t expected_storage_rev,
                                     const char *context);
bool cg_ready_restore_failed_set_activation(cg_engine *engine, const cg_set_bundle_attempt *attempt,
                                            const char *context, bool recheck_app_ready);
/* Result<BundleInfo, Rejection>: true with *out initialized, false with *rejection set. */
bool cg_ready_set_and_reload(cg_engine *engine, const char *id, cg_bundle_info *out, cg_rejection *rejection);
/* Result<(), Rejection>: false with *rejection set. */
bool cg_ready_reload_with_pending(cg_engine *engine, cg_rejection *rejection);
bool cg_ready_perform_reset(cg_engine *engine, bool to_last_successful, bool use_pending_bundle, bool internal);
bool cg_ready_perform_reset_for_tokens(cg_engine *engine, bool to_last_successful, bool use_pending_bundle,
                                       bool internal, bool has_expected, uint64_t expected_active_gen,
                                       uint64_t expected_storage_rev);
/* `notifyAppReady`; reported_generation NULL = None. Owned. */
cj *cg_ready_notify_app_ready(cg_engine *engine, const int64_t *reported_generation, bool host_validated);
/* `getFailedUpdate`. Owned. */
cj *cg_ready_take_failed_update(cg_engine *engine);
void cg_ready_show_splashscreen_without_timeout(cg_engine *engine);
void cg_ready_arm_splashscreen_timeout_if_needed(cg_engine *engine);
void cg_ready_show_splashscreen(cg_engine *engine);
void cg_ready_hide_splashscreen(cg_engine *engine);

#endif
