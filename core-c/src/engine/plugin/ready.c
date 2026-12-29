/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/* Reload, `notifyAppReady` and rollback: the part of the update lifecycle that decides
 * whether a bundle stays (Rust engine/plugin/ready.rs). */

#include "engine/plugin/ready.h"

#include <limits.h>
#include <stdlib.h>
#include <string.h>

#include "engine/crash_guard.h"
#include "engine/engine.h"
#include "engine/plugin/plugin.h"
#include "engine/plugin/preview.h"
#include "engine/plugin/telemetry.h"
#include "engine/stats.h"
#include "engine/store.h"

/* Wraps `Capacitor.nativePromise` (not the plugin proxy: registerPlugin's get trap ignores
 * assignments to notifyAppReady) so `notifyAppReady` reports the page's generation. Each
 * document keeps its own generation. */
#define READY_SCRIPT_TAIL                                                                                          \
    ";if(window.__capgoReadyBridge)return;function arm(){var cap=window.Capacitor;if(!cap||typeof "               \
    "cap.nativePromise!=='function'||cap.__capgoNativePromise)return false;var "                                 \
    "orig=cap.nativePromise.bind(cap);cap.nativePromise=function(pluginName,methodName,options){if(pluginName===" \
    "'CapacitorUpdater'&&methodName==='notifyAppReady'){var next={};if(options&&typeof options==='object'){for(" \
    "var k in options){if(Object.prototype.hasOwnProperty.call(options,k))next[k]=options[k];}}next."           \
    "loadGeneration=window.__CAPGO_READY_GEN;options=next;}return "                                               \
    "orig(pluginName,methodName,options);};cap.__capgoNativePromise=true;window.__capgoReadyBridge=true;return "  \
    "true;}if(!arm()){var n=0;var t=setInterval(function(){if(arm()||++n>100)clearInterval(t);},20);}})();"

char *cg_ready_ready_generation_script(int64_t generation) {
    return cg_fmt("(function(){window.__CAPGO_READY_GEN=%lld%s", (long long)generation, READY_SCRIPT_TAIL);
}

/* ---------------------------------------------------------------- notifyAppReady signal */

static uint64_t ready_token(cg_engine *engine) {
    cg_ready_signal *ready = &engine->plugin.ready;
    cg_lock(&ready->lock);
    uint64_t signals = ready->signals;
    cg_unlock(&ready->lock);
    return signals;
}

void cg_ready_arm_pending_ready_wait(cg_engine *engine) {
    cg_ready_signal *ready = &engine->plugin.ready;
    cg_lock(&ready->lock);
    ready->has_pending = true;
    ready->pending = ready->signals;
    cg_unlock(&ready->lock);
}

void cg_ready_clear_pending_ready_wait(cg_engine *engine) {
    cg_ready_signal *ready = &engine->plugin.ready;
    cg_lock(&ready->lock);
    ready->has_pending = false;
    cg_unlock(&ready->lock);
}

static bool take_pending_ready_wait(cg_engine *engine, uint64_t *token) {
    cg_ready_signal *ready = &engine->plugin.ready;
    cg_lock(&ready->lock);
    bool pending = ready->has_pending;
    *token = ready->pending;
    ready->has_pending = false;
    cg_unlock(&ready->lock);
    return pending;
}

bool cg_ready_wait_for_app_ready(cg_engine *engine, uint64_t token, int64_t timeout_ms) {
    /* notifyAppReady comes through the host's method lane. */
    cg_release_method_lane();
    if (timeout_ms < 0) timeout_ms = 0;
    cg_ready_signal *ready = &engine->plugin.ready;
    cg_lock(&ready->lock);
    int64_t now = cg_mono_ms();
    int64_t deadline = timeout_ms > INT64_MAX - now ? INT64_MAX : now + timeout_ms;
    bool timed_out = false;
    while (ready->signals <= token) {
        int64_t current_ms = cg_mono_ms();
        if (current_ms >= deadline) {
            timed_out = true;
            break;
        }
        int64_t left = deadline - current_ms;
        cg_cond_wait_ms(&ready->changed, &ready->lock, left);
    }
    cg_unlock(&ready->lock);
    if (timed_out) {
        cg_error_log(&engine->host, "Semaphore wait timed out after %lldms", (long long)timeout_ms);
        return false;
    }
    return true;
}

static void signal_app_ready(cg_engine *engine) {
    cg_ready_signal *ready = &engine->plugin.ready;
    cg_lock(&ready->lock);
    ready->signals++;
    cg_unlock(&ready->lock);
    cg_cond_broadcast(&ready->changed);
}

typedef struct {
    cg_bundle_info current;
    char *message;
    uint64_t token;
    int64_t timeout_ms;
} ready_emit;

static void ready_emit_drop(void *ctx) {
    ready_emit *emit = ctx;
    cg_bundle_info_clear(&emit->current);
    free(emit->message);
    free(emit);
}

static void emit_app_ready(cg_engine *engine, const cg_bundle_info *current, const char *message) {
    cj *payload = cj_objv("bundle", cg_bundle_info_to_js(current), "status", cj_str(message), NULL);
    cg_host_emit_retained(&engine->host, "appReady", payload);
    cj_free(payload);
    cg_plugin_config config;
    cg_plugin_plugin_config(engine, &config);
    bool auto_splashscreen = config.auto_splashscreen;
    cg_plugin_config_clear(&config);
    if (auto_splashscreen) cg_ready_hide_splashscreen(engine);
    cg_plugin_preview_loader(engine, false, "app-ready");
}

static void ready_emit_main(cg_engine_weak *weak, void *ctx) {
    ready_emit *emit = ctx;
    cg_engine *engine = cg_engine_upgrade(weak);
    if (!engine) return;
    cg_ready_wait_for_app_ready(engine, emit->token, emit->timeout_ms);
    emit_app_ready(engine, &emit->current, emit->message);
    cg_engine_release(engine);
}

void cg_ready_send_ready_to_js(cg_engine *engine, const cg_bundle_info *current, const char *message) {
    cg_info(&engine->host, "sendReadyToJs: %s", message);
    uint64_t token;
    if (!take_pending_ready_wait(engine, &token)) {
        emit_app_ready(engine, current, message);
        return;
    }
    cg_plugin_config config;
    cg_plugin_plugin_config(engine, &config);
    ready_emit *emit = cg_calloc(1, sizeof(ready_emit));
    cg_bundle_info_copy(&emit->current, current);
    emit->message = cg_strdup(message);
    emit->token = token;
    emit->timeout_ms =
        config.app_ready_timeout_ms > (uint64_t)INT64_MAX ? INT64_MAX : (int64_t)config.app_ready_timeout_ms;
    cg_plugin_config_clear(&config);
    cg_engine_spawn_weak(engine, "app-ready-timeout", ready_emit_main, emit, ready_emit_drop);
}

/* ---------------------------------------------------------------- rollback timer */

int64_t cg_ready_app_ready_check_timeout(cg_engine *engine) {
    cg_plugin_config config;
    cg_plugin_plugin_config(engine, &config);
    cg_bundle_info current;
    cg_store_current_bundle(engine, &current);
    uint64_t millis = config.app_ready_timeout_ms;
    if (cg_bundle_info_status(&current) != CG_BUNDLE_SUCCESS && config.pending_bundle_min_timeout_ms > millis)
        millis = config.pending_bundle_min_timeout_ms;
    cg_bundle_info_clear(&current);
    cg_plugin_config_clear(&config);
    return millis > (uint64_t)INT64_MAX ? INT64_MAX : (int64_t)millis;
}

static bool activation_matches(cg_engine *engine, uint64_t expected_active_gen, uint64_t expected_storage_rev) {
    return atomic_load(&engine->active_bundle_generation) == expected_active_gen &&
           cg_engine_storage_activation_rev(engine) == expected_storage_rev;
}

typedef struct {
    uint64_t generation;
    uint64_t expected_active_gen;
    uint64_t expected_storage_rev;
    int64_t wait_ms;
} app_ready_check;

static bool active_gen_superseded(cg_engine *engine, bool has_expected_gen, uint64_t expected_active_gen,
                                  uint64_t expected_storage_rev) {
    return has_expected_gen && !activation_matches(engine, expected_active_gen, expected_storage_rev);
}

static void check_revert_for_generation(cg_engine *engine, bool has_expected_gen, uint64_t expected_active_gen,
                                        uint64_t expected_storage_rev);

static void app_ready_check_main(cg_engine_weak *weak, void *ctx) {
    app_ready_check *check = ctx;
    cg_engine *engine = cg_engine_sleep_unless_dropped(weak, check->wait_ms);
    if (!engine) return;
    if (atomic_load(&engine->plugin.app_ready_check) != check->generation) {
        cg_engine_release(engine);
        return;
    }
    if (!activation_matches(engine, check->expected_active_gen, check->expected_storage_rev)) {
        cg_info(&engine->host, "Active bundle changed before notifyAppReady check fired, skipping stale rollback");
        cg_engine_release(engine);
        return;
    }
    /* A backgrounded (or frozen, then thawed) app cannot confirm its page: the next
     * foreground arms a fresh check. */
    bool in_background = cg_plugin_lock_state(engine)->in_background;
    cg_plugin_unlock_state(engine);
    if (in_background) {
        cg_info(&engine->host, "App is in background, notifyAppReady check deferred to the next foreground");
        cg_engine_release(engine);
        return;
    }
    check_revert_for_generation(engine, true, check->expected_active_gen, check->expected_storage_rev);
    cg_engine_release(engine);
}

void cg_ready_check_app_ready_for_tokens(cg_engine *engine, int64_t wait_ms, bool has_expected,
                                         uint64_t expected_active_gen, uint64_t expected_storage_rev) {
    if (active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev)) {
        cg_info(&engine->host, "Active bundle changed before arming notifyAppReady check, skipping stale watchdog");
        return;
    }
    uint64_t generation = atomic_fetch_add(&engine->plugin.app_ready_check, 1) + 1;
    uint64_t target_active_gen = has_expected ? expected_active_gen : atomic_load(&engine->active_bundle_generation);
    uint64_t target_storage_rev = has_expected ? expected_storage_rev : cg_engine_storage_activation_rev(engine);
    cg_info(&engine->host, "Wait for %lld ms, then check for notifyAppReady", (long long)wait_ms);
    app_ready_check *check = cg_malloc(sizeof(app_ready_check));
    check->generation = generation;
    check->expected_active_gen = target_active_gen;
    check->expected_storage_rev = target_storage_rev;
    check->wait_ms = wait_ms;
    cg_engine_spawn_weak(engine, "delay", app_ready_check_main, check, free);
}

void cg_ready_check_app_ready(cg_engine *engine, int64_t wait_ms) {
    cg_ready_check_app_ready_for_tokens(engine, wait_ms, false, 0, 0);
}

void cg_ready_invalidate_app_ready_check(cg_engine *engine) { atomic_fetch_add(&engine->plugin.app_ready_check, 1); }

typedef struct {
    char *failed_id;
    char *version;
} failed_delete;

static void failed_delete_drop(void *ctx) {
    failed_delete *job = ctx;
    free(job->failed_id);
    free(job->version);
    free(job);
}

static void failed_delete_main(cg_engine_weak *weak, void *ctx) {
    failed_delete *job = ctx;
    cg_engine *engine = cg_engine_upgrade(weak);
    if (!engine) return;
    if (cg_store_delete_bundle(engine, job->failed_id, false, false))
        cg_info(&engine->host, "Failed bundle deleted: %s", job->version);
    else
        cg_error_log(&engine->host, "Failed to delete failed bundle: %s", job->version);
    cg_engine_release(engine);
}

void cg_ready_check_revert(cg_engine *engine) { check_revert_for_generation(engine, false, 0, 0); }

static void check_revert_for_generation(cg_engine *engine, bool has_expected_gen, uint64_t expected_active_gen,
                                        uint64_t expected_storage_rev) {
    cg_host *host = &engine->host;
    if (active_gen_superseded(engine, has_expected_gen, expected_active_gen, expected_storage_rev)) {
        cg_info(host, "Active bundle changed before notifyAppReady check fired, skipping stale rollback");
        return;
    }
    cg_bundle_info current;
    cg_store_current_bundle(engine, &current);
    if (cg_bundle_info_is_builtin(&current)) {
        cg_info(host, "Built-in bundle is active. We skip the check for notifyAppReady.");
        cg_bundle_info_clear(&current);
        return;
    }
    if (cg_plugin_is_preview_state_active(engine)) {
        cg_info(host, "Preview session is active. We skip the check for notifyAppReady.");
        cg_bundle_info_clear(&current);
        return;
    }
    cg_debug(host, "Current bundle is: %s", current.id);
    if (cg_bundle_info_status(&current) == CG_BUNDLE_SUCCESS) {
        cg_info(host, "notifyAppReady was called. This is fine: %s", current.id);
        cg_bundle_info_clear(&current);
        return;
    }
    cg_error_log(host, "notifyAppReady was not called, roll back current bundle: %s", current.id);
    {
        char *stored = cg_bundle_info_to_stored_json(&current);
        bool skip = false;
        const char *skip_msg = NULL;
        cg_lock(&engine->plugin.confirmation);
        if (active_gen_superseded(engine, has_expected_gen, expected_active_gen, expected_storage_rev)) {
            skip = true;
            skip_msg = "Active bundle changed before rollback confirmation, skipping stale rollback";
        } else {
            /* notifyAppReady may have confirmed the bundle since the check above. */
            cg_bundle_info latest;
            cg_store_current_bundle_locked(engine, &latest);
            cg_bundle_status latest_status = cg_bundle_info_status(&latest);
            bool confirmed = strcmp(latest.id, current.id) != 0 || latest_status == CG_BUNDLE_SUCCESS ||
                             (latest_status == CG_BUNDLE_ERROR && cg_bundle_info_status(&current) != CG_BUNDLE_ERROR);
            cg_bundle_info_clear(&latest);
            if (confirmed) {
                skip = true;
                skip_msg = "notifyAppReady was called meanwhile, keeping: %s";
            } else {
                /* PR #986: guard against concurrent rollback checks firing duplicate updateFailed events. */
                cg_plugin_state *state = cg_plugin_lock_state(engine);
                bool already = state->rolling_back_bundle_id && strcmp(state->rolling_back_bundle_id, current.id) == 0;
                if (!already) cg_replace(&state->rolling_back_bundle_id, cg_strdup(current.id));
                cg_plugin_unlock_state(engine);
                if (already) {
                    skip = true;
                    skip_msg = "Rollback already in progress for bundle: %s";
                } else {
                    cg_plugin_kv_write(engine, CG_KEY_LAST_FAILED_BUNDLE, stored);
                    cg_store_set_bundle_status_locked(engine, current.id, CG_BUNDLE_ERROR);
                }
            }
        }
        cg_unlock(&engine->plugin.confirmation);
        free(stored);
        if (skip) {
            if (skip_msg && strstr(skip_msg, "%s")) cg_info(host, skip_msg, current.id);
            else if (skip_msg) cg_info(host, "%s", skip_msg);
            cg_bundle_info_clear(&current);
            return;
        }
        cg_info(host, "Did you forget to call 'notifyAppReady()' in your Capacitor App code?");
        cg_plugin_emit_bundle_event(engine, "updateFailed", &current);
        cg_telemetry_report_app_launch_timeout(engine, &current);
        cg_stats_send_stats(engine, "update_fail", cg_bundle_info_version_name(&current), NULL, NULL);
    }
    if (active_gen_superseded(engine, has_expected_gen, expected_active_gen, expected_storage_rev)) {
        cg_info(host, "Active bundle changed before rollback reset, skipping stale perform_reset");
    } else {
        (void)cg_ready_perform_reset_for_tokens(engine, true, false, true, has_expected_gen, expected_active_gen,
                                                expected_storage_rev);
    }
    {
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        if (state->rolling_back_bundle_id && strcmp(state->rolling_back_bundle_id, current.id) == 0)
            cg_replace(&state->rolling_back_bundle_id, NULL);
        cg_plugin_unlock_state(engine);
    }
    cg_plugin_config config;
    cg_plugin_plugin_config(engine, &config);
    bool auto_delete_failed = config.auto_delete_failed;
    cg_plugin_config_clear(&config);
    if (auto_delete_failed && !cg_bundle_info_is_builtin(&current)) {
        char *failed_id = cg_strdup(current.id);
        cg_bundle_info latest;
        cg_store_get_bundle_info(engine, failed_id, &latest);
        cg_bundle_info now;
        cg_store_current_bundle(engine, &now);
        bool still_current = strcmp(now.id, failed_id) == 0;
        cg_bundle_info_clear(&now);
        /* Resetting onto this same bundle writes SUCCESS: that bundle must survive. */
        if (cg_bundle_info_status(&latest) != CG_BUNDLE_ERROR || still_current) {
            cg_info(host, "Skip deleting bundle %s after reset", failed_id);
            free(failed_id);
            cg_bundle_info_clear(&latest);
            cg_bundle_info_clear(&current);
            return;
        }
        char *version = cg_strdup(cg_bundle_info_version_name(&latest));
        cg_info(host, "Deleting failing bundle: %s", version);
        /* Marked before the async delete so a kill still resumes it (drainPendingDeletes). */
        cg_bundle_info *deleting = cg_bundle_info_with_status(&latest, CG_BUNDLE_DELETING);
        cg_store_save_bundle_info(engine, failed_id, deleting);
        cg_bundle_info_free(deleting);
        cg_bundle_info_clear(&latest);
        failed_delete *job = cg_malloc(sizeof(failed_delete));
        job->failed_id = failed_id;
        job->version = version;
        cg_engine_spawn_weak(engine, "delete", failed_delete_main, job, failed_delete_drop);
    }
    cg_bundle_info_clear(&current);
}

/* ---------------------------------------------------------------- readiness guard */

static int64_t arm_ready_guard(cg_engine *engine) {
    cg_plugin_state *state = cg_plugin_lock_state(engine);
    state->ready_generation++;
    state->ready_guard_armed = true;
    int64_t generation = state->ready_generation;
    cg_plugin_unlock_state(engine);
    return generation;
}

void cg_ready_disarm_ready_guard(cg_engine *engine, int64_t generation) {
    cg_plugin_state *state = cg_plugin_lock_state(engine);
    if (state->ready_generation == generation && state->ready_guard_armed) {
        state->ready_guard_armed = false;
        cg_plugin_unlock_state(engine);
        cg_warn(&engine->host,
                "Could not stamp notifyAppReady for the next page. Readiness guard disabled for this reload.");
        return;
    }
    cg_plugin_unlock_state(engine);
}

bool cg_ready_accepts_ready_call(cg_engine *engine, const int64_t *reported) {
    if (reported && *reported == 0) return false;
    cg_plugin_state *state = cg_plugin_lock_state(engine);
    bool accepts = !state->ready_guard_armed || (reported && *reported == state->ready_generation);
    cg_plugin_unlock_state(engine);
    return accepts;
}

/* ---------------------------------------------------------------- reload primitives */

bool cg_ready_apply_current_bundle(cg_engine *engine) {
    int64_t generation = arm_ready_guard(engine);
    char *path = cg_store_current_bundle_path(engine);
    bool is_builtin = cg_store_is_using_builtin(engine);
    cg_info(&engine->host, "Reloading: %s", path);
    cj *reply = cg_plugin_hook(engine, CG_HOOK_APPLY_BUNDLE,
                               cj_objv("path", cj_str_own(path), "isBuiltin", cj_bool(is_builtin), "readyGeneration",
                                       cj_i64(generation), "readyScript",
                                       cj_str_own(cg_ready_ready_generation_script(generation)), NULL));
    bool ok = false, guarded = true;
    if (!cj_as_bool(cj_get(reply, "ok"), &ok)) ok = false;
    if (!cj_as_bool(cj_get(reply, "guard"), &guarded)) guarded = true;
    cj_free(reply);
    if (!ok || !guarded) cg_ready_disarm_ready_guard(engine, generation);
    return ok;
}

void cg_ready_restore_live_bundle(cg_engine *engine) {
    if (!cg_ready_apply_current_bundle(engine)) cg_warn(&engine->host, "Failed to restore live bundle after rejected reload");
}

static void emit_app_reloaded(cg_engine *engine) {
    cj *payload = cj_obj();
    cg_host_emit(&engine->host, "appReloaded", payload);
    cj_free(payload);
}

cg_reload_outcome cg_ready_reload_app_outcome_for(cg_engine *engine, bool has_expected, uint64_t expected_active_gen,
                                                  uint64_t expected_storage_rev) {
    if (!has_expected) {
        expected_active_gen = atomic_load(&engine->active_bundle_generation);
        expected_storage_rev = cg_engine_storage_activation_rev(engine);
        has_expected = true;
    }
    if (active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev))
        return CG_RELOAD_SUPERSEDED;
    cg_plugin_config config;
    cg_plugin_plugin_config(engine, &config);
    bool waits = config.reload_waits_for_app_ready;
    cg_plugin_config_clear(&config);
    /* A backgrounded page cannot confirm itself: do not wait (the next foreground checks it). */
    if (waits) {
        bool in_background = cg_plugin_lock_state(engine)->in_background;
        cg_plugin_unlock_state(engine);
        waits = !in_background;
    }
    if (waits) {
        /* This reload owns notifyAppReady synchronization. */
        cg_ready_clear_pending_ready_wait(engine);
        uint64_t token = ready_token(engine);
        if (!cg_ready_apply_current_bundle(engine))
            return active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev)
                       ? CG_RELOAD_SUPERSEDED
                       : CG_RELOAD_HOST_REJECTED;
        if (active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev))
            return CG_RELOAD_SUPERSEDED;
        int64_t wait = cg_ready_app_ready_check_timeout(engine);
        cg_ready_check_app_ready_for_tokens(engine, wait, has_expected, expected_active_gen, expected_storage_rev);
        if (active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev))
            return CG_RELOAD_SUPERSEDED;
        emit_app_reloaded(engine);
        bool ready = cg_ready_wait_for_app_ready(engine, token, wait);
        if (!ready) return CG_RELOAD_APP_READY_NOT_RECEIVED;
        return active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev)
                   ? CG_RELOAD_SUPERSEDED
                   : CG_RELOAD_OK;
    }
    cg_ready_arm_pending_ready_wait(engine);
    if (!cg_ready_apply_current_bundle(engine)) {
        if (active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev))
            return CG_RELOAD_SUPERSEDED;
        cg_ready_clear_pending_ready_wait(engine);
        return CG_RELOAD_HOST_REJECTED;
    }
    if (active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev))
        return CG_RELOAD_SUPERSEDED;
    cg_ready_check_app_ready_for_tokens(engine, cg_ready_app_ready_check_timeout(engine), has_expected,
                                        expected_active_gen, expected_storage_rev);
    if (active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev))
        return CG_RELOAD_SUPERSEDED;
    emit_app_reloaded(engine);
    return active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev)
               ? CG_RELOAD_SUPERSEDED
               : CG_RELOAD_OK;
}

cg_reload_outcome cg_ready_reload_app_outcome(cg_engine *engine) {
    return cg_ready_reload_app_outcome_for(engine, false, 0, 0);
}

bool cg_ready_reload_app(cg_engine *engine) {
    return cg_ready_reload_app_outcome(engine) == CG_RELOAD_OK;
}

cg_reload_outcome cg_ready_reload_without_waiting_for(cg_engine *engine, bool has_expected,
                                                      uint64_t expected_active_gen, uint64_t expected_storage_rev) {
    if (!has_expected) {
        expected_active_gen = atomic_load(&engine->active_bundle_generation);
        expected_storage_rev = cg_engine_storage_activation_rev(engine);
        has_expected = true;
    }
    if (active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev))
        return CG_RELOAD_SUPERSEDED;
    if (!cg_ready_apply_current_bundle(engine))
        return active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev)
                   ? CG_RELOAD_SUPERSEDED
                   : CG_RELOAD_HOST_REJECTED;
    if (active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev))
        return CG_RELOAD_SUPERSEDED;
    cg_ready_check_app_ready_for_tokens(engine, cg_ready_app_ready_check_timeout(engine), has_expected,
                                        expected_active_gen, expected_storage_rev);
    if (active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev))
        return CG_RELOAD_SUPERSEDED;
    emit_app_reloaded(engine);
    return active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev)
               ? CG_RELOAD_SUPERSEDED
               : CG_RELOAD_OK;
}

bool cg_ready_reload_without_waiting(cg_engine *engine) {
    return cg_ready_reload_without_waiting_for(engine, false, 0, 0) == CG_RELOAD_OK;
}

void cg_ready_clear_next_if_unchanged(cg_engine *engine, uint64_t expected_gen, const char *installed_id,
                                      const char *previous_next_id) {
    cg_lock(&engine->plugin.next_bundle_lock);
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    bool gen_unchanged = atomic_load(&engine->plugin.next_bundle_generation) == expected_gen;
    cg_bundle_info queued;
    bool has_queued = cg_store_next_bundle_locked(engine, &queued);
    bool still_points_at_installed = has_queued && strcmp(queued.id, installed_id) == 0;
    bool live_next_matches_previous =
        has_queued ? (previous_next_id != NULL && *previous_next_id && strcmp(queued.id, previous_next_id) == 0)
                   : (previous_next_id == NULL || !*previous_next_id);
    if (has_queued) cg_bundle_info_clear(&queued);
    if (still_points_at_installed || (gen_unchanged && live_next_matches_previous)) {
        cg_store_clear_next_bundle_locked(engine);
    }
    cg_engine_storage_unlock(sl);
    cg_unlock(&engine->plugin.next_bundle_lock);
}

static bool restore_reset_state_if_active_generation_matches(cg_engine *engine, const cg_reset_state *previous,
                                                             uint64_t expected_next_gen, uint64_t expected_active_gen,
                                                             uint64_t expected_storage_rev,
                                                             const char *restore_target_id, bool has_restore_status,
                                                             cg_bundle_status restore_status, uint64_t *restored_gen_out,
                                                             uint64_t *restored_storage_rev_out) {
    cg_lock(&engine->plugin.next_bundle_lock);
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->active_bundle_lock);
    if (atomic_load(&engine->active_bundle_generation) != expected_active_gen ||
        cg_storage_lock_activation_rev(sl) != expected_storage_rev) {
        cg_unlock(&engine->active_bundle_lock);
        cg_engine_storage_unlock(sl);
        cg_unlock(&engine->plugin.next_bundle_lock);
        return false;
    }
    cg_reset_state restored = {
        .current_bundle_path = previous->current_bundle_path ? cg_strdup(previous->current_bundle_path) : NULL,
        .fallback_bundle_id = previous->fallback_bundle_id ? cg_strdup(previous->fallback_bundle_id) : NULL,
        .next_bundle_id = previous->next_bundle_id ? cg_strdup(previous->next_bundle_id) : NULL,
    };
    cg_reset_state live;
    cg_store_capture_reset_state(engine, &live);
    bool gen_changed = atomic_load(&engine->plugin.next_bundle_generation) != expected_next_gen;
    bool live_next_changed = live.next_bundle_id != NULL && *live.next_bundle_id &&
                             (!previous->next_bundle_id || strcmp(previous->next_bundle_id, live.next_bundle_id) != 0);
    if (gen_changed || live_next_changed) {
        cg_replace(&restored.next_bundle_id, live.next_bundle_id);
        live.next_bundle_id = NULL;
    }
    cg_reset_state_clear(&live);
    uint64_t restored_storage_rev = 0;
    char *warn_msg = NULL;
    uint64_t restored_gen =
        cg_store_restore_reset_state_locked(engine, sl, &restored, &restored_storage_rev, &warn_msg);
    cg_reset_state_clear(&restored);
    cg_unlock(&engine->active_bundle_lock);
    if (restore_target_id && *restore_target_id && has_restore_status && restore_status != CG_BUNDLE_PENDING) {
        cg_bundle_info target;
        cg_store_get_bundle_info_locked(engine, restore_target_id, &target);
        if (!cg_bundle_info_is_deleting(&target) && !cg_bundle_info_is_deleted(&target) &&
            cg_bundle_info_status(&target) == CG_BUNDLE_PENDING) {
            cg_store_set_bundle_status_locked(engine, restore_target_id, restore_status);
        }
        cg_bundle_info_clear(&target);
    }
    cg_engine_storage_unlock(sl);
    cg_unlock(&engine->plugin.next_bundle_lock);
    if (warn_msg) {
        cg_warn(&engine->host, "%s", warn_msg);
        free(warn_msg);
    }
    if (restored_gen_out) *restored_gen_out = restored_gen;
    if (restored_storage_rev_out) *restored_storage_rev_out = restored_storage_rev;
    return true;
}

bool cg_ready_restore_if_still_owner_with_status(cg_engine *engine, const cg_reset_state *previous,
                                                 uint64_t expected_next_gen, uint64_t expected_active_gen,
                                                 uint64_t expected_storage_rev, const char *restore_target_id,
                                                 bool has_restore_status, cg_bundle_status restore_status,
                                                 const char *context) {
    uint64_t restored_gen = 0;
    uint64_t restored_storage_rev = 0;
    if (restore_reset_state_if_active_generation_matches(engine, previous, expected_next_gen, expected_active_gen,
                                                         expected_storage_rev, restore_target_id, has_restore_status,
                                                         restore_status, &restored_gen, &restored_storage_rev)) {
        if (activation_matches(engine, restored_gen, restored_storage_rev)) {
            cg_ready_restore_live_bundle(engine);
            bool in_background = cg_plugin_lock_state(engine)->in_background;
            cg_plugin_unlock_state(engine);
            if (activation_matches(engine, restored_gen, restored_storage_rev) && !in_background) {
                cg_ready_check_app_ready_for_tokens(engine, cg_ready_app_ready_check_timeout(engine), true,
                                                    restored_gen, restored_storage_rev);
            }
        } else {
            cg_info(&engine->host,
                    "%s: skipping live bundle restore because a newer bundle activation superseded it", context);
        }
        return true;
    }
    cg_info(&engine->host, "%s: skipping restore because a newer bundle activation superseded it", context);
    return false;
}

bool cg_ready_restore_if_still_owner(cg_engine *engine, const cg_reset_state *previous, uint64_t expected_next_gen,
                                     uint64_t expected_active_gen, uint64_t expected_storage_rev,
                                     const char *context) {
    return cg_ready_restore_if_still_owner_with_status(engine, previous, expected_next_gen, expected_active_gen,
                                                       expected_storage_rev, NULL, false, CG_BUNDLE_PENDING, context);
}

bool cg_ready_restore_failed_set_activation(cg_engine *engine, const cg_set_bundle_attempt *attempt,
                                            const char *context, bool recheck_app_ready) {
    cg_lock(&engine->plugin.next_bundle_lock);
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_lock(&engine->active_bundle_lock);
    if (atomic_load(&engine->active_bundle_generation) != attempt->active_generation ||
        cg_storage_lock_activation_rev(sl) != attempt->storage_activation_rev) {
        cg_unlock(&engine->active_bundle_lock);
        cg_engine_storage_unlock(sl);
        cg_unlock(&engine->plugin.next_bundle_lock);
        cg_info(&engine->host, "%s: skipping restore because a newer bundle activation superseded it", context);
        return false;
    }
    cg_reset_state restored = {
        .current_bundle_path =
            attempt->previous_state.current_bundle_path ? cg_strdup(attempt->previous_state.current_bundle_path) : NULL,
        .fallback_bundle_id =
            attempt->previous_state.fallback_bundle_id ? cg_strdup(attempt->previous_state.fallback_bundle_id) : NULL,
        .next_bundle_id =
            attempt->previous_state.next_bundle_id ? cg_strdup(attempt->previous_state.next_bundle_id) : NULL,
    };
    cg_reset_state live;
    cg_store_capture_reset_state(engine, &live);
    bool gen_changed = atomic_load(&engine->plugin.next_bundle_generation) != attempt->next_generation;
    bool live_next_changed = live.next_bundle_id != NULL && *live.next_bundle_id &&
                             (!attempt->previous_state.next_bundle_id ||
                              strcmp(attempt->previous_state.next_bundle_id, live.next_bundle_id) != 0);
    if (gen_changed || live_next_changed) {
        cg_replace(&restored.next_bundle_id, live.next_bundle_id);
        live.next_bundle_id = NULL;
    }
    cg_reset_state_clear(&live);
    uint64_t restored_storage_rev = 0;
    char *warn_msg = NULL;
    uint64_t restored_gen =
        cg_store_restore_reset_state_locked(engine, sl, &restored, &restored_storage_rev, &warn_msg);
    cg_reset_state_clear(&restored);
    cg_unlock(&engine->active_bundle_lock);
    if (!attempt->is_builtin && attempt->had_previous_status && attempt->previous_status != CG_BUNDLE_PENDING &&
        attempt->target_id && *attempt->target_id) {
        cg_bundle_info target;
        cg_store_get_bundle_info_locked(engine, attempt->target_id, &target);
        if (cg_bundle_info_status(&target) == CG_BUNDLE_PENDING) {
            cg_store_set_bundle_status_locked(engine, attempt->target_id, attempt->previous_status);
        }
        cg_bundle_info_clear(&target);
    }
    cg_engine_storage_unlock(sl);
    cg_unlock(&engine->plugin.next_bundle_lock);
    if (warn_msg) {
        cg_warn(&engine->host, "%s", warn_msg);
        free(warn_msg);
    }
    if (activation_matches(engine, restored_gen, restored_storage_rev)) {
        cg_ready_restore_live_bundle(engine);
        bool in_background = cg_plugin_lock_state(engine)->in_background;
        cg_plugin_unlock_state(engine);
        if (recheck_app_ready && activation_matches(engine, restored_gen, restored_storage_rev) && !in_background) {
            cg_ready_check_app_ready_for_tokens(engine, cg_ready_app_ready_check_timeout(engine), true, restored_gen,
                                                restored_storage_rev);
        }
    } else {
        cg_info(&engine->host, "%s: skipping live bundle restore because a newer bundle activation superseded it",
                context);
    }
    return true;
}

bool cg_ready_should_restore_after_reload_failure(cg_engine *engine, cg_reload_outcome outcome,
                                                  const cg_bundle_info *attempted) {
    if (outcome == CG_RELOAD_SUPERSEDED) return false;
    if (outcome != CG_RELOAD_APP_READY_NOT_RECEIVED || cg_bundle_info_is_builtin(attempted) ||
        cg_plugin_is_preview_state_active(engine))
        return true;
    cg_bundle_info live;
    cg_store_get_bundle_info(engine, attempted->id, &live);
    bool should_restore = cg_bundle_info_is_builtin(&live) || cg_bundle_info_status(&live) == CG_BUNDLE_SUCCESS;
    cg_bundle_info_clear(&live);
    return should_restore;
}

cg_direct_apply_outcome cg_ready_apply_downloaded_bundle(cg_engine *engine, const cg_bundle_info *bundle) {
    const char *step_version = cg_crash_guard_step_version(bundle);
    cg_crash_guard_begin_native_step(engine, CG_STEP_SET, step_version, bundle->id);
    cg_staged_transition staged = {0};
    cg_direct_apply_outcome result = CG_DIRECT_APPLY_HOST_REJECTED;
    if (!cg_store_stage_pending_reload_atomic(engine, bundle, false, &staged)) {
        cg_error_log(&engine->host, "Direct update failed to stage downloaded bundle: %s", bundle->id);
    } else {
        cg_reload_outcome outcome =
            cg_ready_reload_app_outcome_for(engine, true, staged.active_gen, staged.storage_rev);
        if (outcome == CG_RELOAD_SUPERSEDED ||
            (outcome == CG_RELOAD_OK && !activation_matches(engine, staged.active_gen, staged.storage_rev))) {
            cg_info(&engine->host, "Direct update reload superseded by a newer bundle activation");
            result = CG_DIRECT_APPLY_SUPERSEDED;
        } else if (outcome == CG_RELOAD_OK) {
            cg_store_finalize_pending_reload(engine, bundle, staged.previous_name);
            cg_ready_clear_next_if_unchanged(engine, staged.queue_generation, bundle->id,
                                             staged.previous_state.next_bundle_id);
            result = CG_DIRECT_APPLY_OK;
        } else if (outcome == CG_RELOAD_APP_READY_NOT_RECEIVED &&
                   !activation_matches(engine, staged.active_gen, staged.storage_rev)) {
            cg_info(&engine->host, "Direct update reload superseded by a newer bundle activation; skipping restore");
            result = CG_DIRECT_APPLY_SUPERSEDED;
        } else if (!cg_ready_should_restore_after_reload_failure(engine, outcome, bundle)) {
            (void)cg_store_clear_next_bundle_if_matches(engine, bundle->id);
            cg_error_log(&engine->host, "Direct update reload did not confirm in time after staging bundle: %s",
                         bundle->id);
            result = CG_DIRECT_APPLY_WATCHDOG;
        } else {
            (void)cg_ready_restore_if_still_owner(engine, &staged.previous_state, staged.queue_generation,
                                                  staged.active_gen, staged.storage_rev,
                                                  "Direct update reload failed");
            cg_error_log(&engine->host, "Direct update reload failed after staging bundle: %s", bundle->id);
        }
    }
    cg_staged_transition_clear(&staged);
    cg_crash_guard_end_native_step(engine, step_version);
    return result;
}

bool cg_ready_set_and_reload(cg_engine *engine, const char *id, cg_bundle_info *out, cg_rejection *rejection) {
    cg_info(&engine->host, "Setting active bundle %s", id);
    cg_bundle_info target;
    cg_store_get_bundle_info(engine, id, &target);
    if (!cg_bundle_info_is_builtin(&target) && cg_store_bundle_exists(engine, id)) {
        cg_error floor_err = CG_ERROR_INIT;
        if (!cg_store_require_version_not_below_builtin(engine, cg_bundle_info_version_name(&target), &floor_err)) {
            cg_rejection_with_code(rejection, cg_or_empty(floor_err.message), "VERSION_BELOW_NATIVE");
            cg_err_clear(&floor_err);
            cg_bundle_info_clear(&target);
            return false;
        }
    }
    /* Recorded under the target's version (an owned copy: target is cleared at the end). */
    char *step_version = cg_bundle_info_is_builtin(&target) ? NULL : cg_strdup(cg_crash_guard_step_version(&target));
    if (step_version) cg_crash_guard_begin_native_step(engine, CG_STEP_SET, step_version, id);
    bool ok = false;
    cg_set_bundle_attempt attempt = {0};
    cg_bundle_info bundle = {0};
    if (!cg_store_set_bundle_for_reload(engine, id, true, &attempt)) {
        cg_rejection_newf(rejection, "Update failed, id %s does not exist.", id);
        goto done;
    }
    bool preview = cg_plugin_lock_state(engine)->preview_session_enabled;
    cg_plugin_unlock_state(engine);
    cg_reload_outcome outcome =
        preview ? cg_ready_reload_without_waiting_for(engine, true, attempt.active_generation,
                                                      attempt.storage_activation_rev)
                : cg_ready_reload_app_outcome_for(engine, true, attempt.active_generation,
                                                  attempt.storage_activation_rev);
    if (outcome == CG_RELOAD_SUPERSEDED) {
        cg_info(&engine->host, "%s: superseded by a newer bundle activation",
                preview ? "Set preview bundle reload" : "Set bundle reload");
        cg_rejection_new(rejection, "Reload superseded by a newer bundle activation");
        goto done;
    }
    if (outcome != CG_RELOAD_OK) {
        if (cg_ready_should_restore_after_reload_failure(engine, outcome, &target)) {
            (void)cg_ready_restore_failed_set_activation(
                engine, &attempt, preview ? "Set preview bundle reload failed" : "Set bundle reload failed", !preview);
        }
        cg_rejection_newf(rejection,
                          preview ? "Reload failed after setting preview bundle %s"
                                  : "Reload failed after setting bundle %s",
                          id);
        goto done;
    }
    if (!activation_matches(engine, attempt.active_generation, attempt.storage_activation_rev)) {
        cg_info(&engine->host, "%s: superseded by a newer bundle activation",
                preview ? "Set preview bundle reload" : "Set bundle reload");
        cg_rejection_new(rejection, "Reload superseded by a newer bundle activation");
        goto done;
    }
    cg_store_get_bundle_info(engine, id, &bundle);
    bool still_preview = preview && cg_plugin_lock_state(engine)->preview_session_enabled;
    if (preview) cg_plugin_unlock_state(engine);
    if (still_preview) cj_free(cg_preview_record_preview_bundle(engine, &bundle, NULL));
    cg_plugin_emit_set_event(engine, &bundle);
    cg_preview_show_preview_notice_if_needed(engine);
    *out = bundle;
    ok = true;
done:
    cg_set_bundle_attempt_clear(&attempt);
    if (step_version) cg_crash_guard_end_native_step(engine, step_version);
    free(step_version);
    cg_bundle_info_clear(&target);
    return ok;
}

bool cg_ready_reload_with_pending(cg_engine *engine, cg_rejection *rejection) {
    cg_bundle_info current, next;
    char *initial_next_id = NULL;
    cg_lock(&engine->plugin.next_bundle_lock);
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    uint64_t initial_queue_gen = atomic_load(&engine->plugin.next_bundle_generation);
    cg_store_current_bundle_locked(engine, &current);
    bool has_next = cg_store_next_bundle_locked(engine, &next);
    if (has_next) initial_next_id = cg_strdup(next.id);
    cg_engine_storage_unlock(sl);
    cg_unlock(&engine->plugin.next_bundle_lock);
    if (has_next && !cg_plugin_is_preview_state_active(engine) && !cg_bundle_info_is_error(&next) &&
        strcmp(next.id, current.id) != 0) {
        if (!cg_bundle_info_is_builtin(&next)) {
            cg_error floor_err = CG_ERROR_INIT;
            if (!cg_store_require_version_not_below_builtin(engine, cg_bundle_info_version_name(&next), &floor_err)) {
                cg_rejection_with_code(rejection, cg_or_empty(floor_err.message), "VERSION_BELOW_NATIVE");
                cg_err_clear(&floor_err);
                free(initial_next_id);
                cg_bundle_info_clear(&next);
                cg_bundle_info_clear(&current);
                return false;
            }
        }
        bool is_builtin = cg_bundle_info_is_builtin(&next);
        bool guarded = !is_builtin;
        if (guarded) cg_crash_guard_begin_native_step(engine, CG_STEP_SET, cg_crash_guard_step_version(&next), next.id);
        cg_info(&engine->host, "Applying pending bundle before reload: %s", cg_bundle_info_version_name(&next));
        cg_staged_transition staged = {0};
        bool staged_ok;
        if (is_builtin) {
            staged_ok = cg_store_stage_reset_to_bundle_atomic(engine, CG_BUNDLE_ID_BUILTIN, false, &staged);
        } else {
            staged_ok = cg_store_stage_pending_reload_atomic(engine, &next, false, &staged);
        }
        bool ok = false;
        if (!staged_ok) {
            cg_rejection_newf(rejection, "Reload failed after applying pending bundle: %s",
                              cg_bundle_info_version_name(&next));
        } else {
            cg_reload_outcome outcome =
                cg_ready_reload_app_outcome_for(engine, true, staged.active_gen, staged.storage_rev);
            if (outcome == CG_RELOAD_SUPERSEDED ||
                (outcome == CG_RELOAD_OK && !activation_matches(engine, staged.active_gen, staged.storage_rev))) {
                cg_info(&engine->host, "Pending bundle reload superseded by a newer bundle activation");
                cg_rejection_new(rejection, "Reload superseded by a newer bundle activation");
            } else if (outcome == CG_RELOAD_OK) {
                if (is_builtin) cg_store_finalize_reset_transition(engine, staged.previous_name, false);
                else cg_store_finalize_pending_reload(engine, &next, staged.previous_name);
                cg_plugin_emit_set_event(engine, &next);
                cg_ready_clear_next_if_unchanged(engine, initial_queue_gen, next.id, initial_next_id);
                cg_preview_show_preview_notice_if_needed(engine);
                ok = true;
            } else if (!cg_ready_should_restore_after_reload_failure(engine, outcome, &next)) {
                cg_ready_clear_next_if_unchanged(engine, initial_queue_gen, next.id, initial_next_id);
                cg_rejection_newf(rejection, "Reload failed after applying pending bundle: %s",
                                  cg_bundle_info_version_name(&next));
            } else {
                (void)cg_ready_restore_if_still_owner(engine, &staged.previous_state, staged.queue_generation,
                                                      staged.active_gen, staged.storage_rev,
                                                      "Pending bundle reload failed");
                cg_rejection_newf(rejection, "Reload failed after applying pending bundle: %s",
                                  cg_bundle_info_version_name(&next));
            }
        }
        cg_staged_transition_clear(&staged);
        if (guarded) cg_crash_guard_end_native_step(engine, cg_crash_guard_step_version(&next));
        free(initial_next_id);
        cg_bundle_info_clear(&next);
        cg_bundle_info_clear(&current);
        return ok;
    }
    if (has_next) cg_bundle_info_clear(&next);
    free(initial_next_id);
    cg_bundle_info_clear(&current);
    if (cg_ready_reload_app(engine)) {
        cg_preview_show_preview_notice_if_needed(engine);
        return true;
    }
    cg_rejection_new(rejection, "Reload failed");
    return false;
}

bool cg_ready_perform_reset(cg_engine *engine, bool to_last_successful, bool use_pending_bundle, bool internal) {
    return cg_ready_perform_reset_for_tokens(engine, to_last_successful, use_pending_bundle, internal, false, 0, 0);
}

bool cg_ready_perform_reset_for_tokens(cg_engine *engine, bool to_last_successful, bool use_pending_bundle,
                                       bool internal, bool has_expected, uint64_t expected_active_gen,
                                       uint64_t expected_storage_rev) {
    cg_host *host = &engine->host;
    if (active_gen_superseded(engine, has_expected, expected_active_gen, expected_storage_rev)) {
        cg_info(host, "Reset superseded by a newer bundle activation before starting");
        return false;
    }
    cg_bundle_info fallback, pending;
    cg_store_fallback_bundle(engine, &fallback);
    char *initial_next_id = NULL;
    cg_lock(&engine->plugin.next_bundle_lock);
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    uint64_t initial_queue_gen = atomic_load(&engine->plugin.next_bundle_generation);
    bool has_pending = cg_store_next_bundle_locked(engine, &pending);
    if (has_pending) initial_next_id = cg_strdup(pending.id);
    cg_engine_storage_unlock(sl);
    cg_unlock(&engine->plugin.next_bundle_lock);
    bool result = false;

    if (use_pending_bundle) {
        if (!has_pending || cg_bundle_info_is_error(&pending)) {
            cg_error_log(host, "No pending bundle available to reset to");
        } else if (!cg_store_can_set(engine, &pending)) {
            cg_error_log(host, "Pending bundle is not installable");
        } else {
            if (!cg_bundle_info_is_builtin(&pending)) {
                cg_error floor_err = CG_ERROR_INIT;
                if (!cg_store_require_version_not_below_builtin(engine, cg_bundle_info_version_name(&pending),
                                                                &floor_err)) {
                    cg_err_clear(&floor_err);
                    goto done;
                }
            }
            cg_info(host, "Resetting to pending bundle: %s", cg_bundle_info_version_name(&pending));
            bool is_builtin = cg_bundle_info_is_builtin(&pending);
            cg_staged_transition staged = {0};
            cg_reset_stage_status stage_status = cg_store_stage_reset_to_bundle_atomic_if(
                engine, pending.id, false, has_expected, expected_active_gen, expected_storage_rev, &staged);
            if (stage_status == CG_RESET_STAGE_SUPERSEDED) {
                cg_info(host, "Reset to pending bundle superseded by a newer bundle activation");
                cg_staged_transition_clear(&staged);
                result = false;
                goto done;
            }
            if (stage_status == CG_RESET_STAGE_STAGED) {
                cg_reload_outcome outcome =
                    cg_ready_reload_app_outcome_for(engine, true, staged.active_gen, staged.storage_rev);
                if (outcome == CG_RELOAD_SUPERSEDED ||
                    (outcome == CG_RELOAD_OK && !activation_matches(engine, staged.active_gen, staged.storage_rev))) {
                    cg_info(host, "Reset to pending bundle superseded by a newer bundle activation");
                    result = false;
                } else if (outcome == CG_RELOAD_OK) {
                    cg_store_finalize_reset_transition(engine, staged.previous_name, internal);
                    cg_plugin_emit_set_event(engine, &pending);
                    cg_ready_clear_next_if_unchanged(engine, initial_queue_gen, pending.id, initial_next_id);
                    result = true;
                } else {
                    /* PR #986: do not overwrite a concurrent watchdog rollback with the pre-reload state. */
                    cg_plugin_state *state = cg_plugin_lock_state(engine);
                    bool watchdog_handled = state->rolling_back_bundle_id != NULL;
                    cg_plugin_unlock_state(engine);
                    if (!watchdog_handled && !is_builtin) {
                        cg_bundle_info latest;
                        cg_store_get_bundle_info(engine, pending.id, &latest);
                        watchdog_handled = cg_bundle_info_status(&latest) == CG_BUNDLE_ERROR;
                        cg_bundle_info_clear(&latest);
                    }
                    if (cg_ready_should_restore_after_reload_failure(engine, outcome, &pending) && !watchdog_handled) {
                        (void)cg_ready_restore_if_still_owner_with_status(
                            engine, &staged.previous_state, staged.queue_generation, staged.active_gen,
                            staged.storage_rev, !is_builtin ? pending.id : NULL,
                            !is_builtin && staged.had_previous_status, staged.previous_status,
                            "Reset to pending bundle failed");
                    } else {
                        cg_ready_clear_next_if_unchanged(engine, initial_queue_gen, pending.id, initial_next_id);
                    }
                    result = false;
                }
            }
            cg_staged_transition_clear(&staged);
        }
        goto done;
    }

    if (to_last_successful && !cg_bundle_info_is_builtin(&fallback)) {
        cg_error floor_err = CG_ERROR_INIT;
        bool allowed = cg_store_can_set(engine, &fallback) &&
                       cg_store_require_version_not_below_builtin(engine, cg_bundle_info_version_name(&fallback),
                                                                  &floor_err);
        cg_err_clear(&floor_err);
        if (allowed) {
            cg_info(host, "Resetting to: %s", cg_bundle_info_version_name(&fallback));
            cg_staged_transition staged = {0};
            cg_reset_stage_status stage_status = cg_store_stage_reset_to_bundle_atomic_if(
                engine, fallback.id, true, has_expected, expected_active_gen, expected_storage_rev, &staged);
            if (stage_status == CG_RESET_STAGE_SUPERSEDED) {
                cg_info(host, "Reset to fallback bundle superseded by a newer bundle activation");
                cg_staged_transition_clear(&staged);
                result = false;
                goto done;
            }
            if (stage_status == CG_RESET_STAGE_STAGED) {
                cg_reload_outcome outcome =
                    cg_ready_reload_app_outcome_for(engine, true, staged.active_gen, staged.storage_rev);
                if (outcome == CG_RELOAD_SUPERSEDED ||
                    !activation_matches(engine, staged.active_gen, staged.storage_rev)) {
                    cg_info(host, "Reset to fallback bundle superseded by a newer bundle activation");
                    cg_staged_transition_clear(&staged);
                    result = false;
                    goto done;
                }
                if (outcome == CG_RELOAD_OK) {
                    cg_store_finalize_reset_transition(engine, staged.previous_name, internal);
                    cg_plugin_emit_set_event(engine, &fallback);
                    cg_staged_transition_clear(&staged);
                    result = true;
                    goto done;
                }
                if (!internal) {
                    if (cg_ready_should_restore_after_reload_failure(engine, outcome, &fallback)) {
                        (void)cg_ready_restore_if_still_owner_with_status(
                            engine, &staged.previous_state, staged.queue_generation, staged.active_gen,
                            staged.storage_rev, fallback.id, staged.had_previous_status, staged.previous_status,
                            "Reset to fallback bundle failed");
                    }
                    cg_staged_transition_clear(&staged);
                    goto done;
                }
                has_expected = true;
                expected_active_gen = staged.active_gen;
                expected_storage_rev = staged.storage_rev;
            } else if (!internal) {
                cg_staged_transition_clear(&staged);
                goto done;
            }
            cg_staged_transition_clear(&staged);
            cg_warn(host, "Fallback reload failed during internal reset, resetting to builtin instead");
        } else {
            cg_warn(host, "Fallback bundle is not installable, resetting to builtin instead");
        }
    }

    cg_staged_transition staged = {0};
    cg_reset_stage_status builtin_stage = cg_store_prepare_reset_transition_atomic_if(
        engine, has_expected, expected_active_gen, expected_storage_rev, &staged);
    if (builtin_stage == CG_RESET_STAGE_SUPERSEDED) {
        cg_info(host, "Reset to builtin superseded by a newer bundle activation");
        cg_staged_transition_clear(&staged);
        result = false;
        goto done;
    }
    cg_info(host, "Resetting to builtin version");
    cg_reload_outcome outcome = cg_ready_reload_app_outcome_for(engine, true, staged.active_gen, staged.storage_rev);
    if (outcome == CG_RELOAD_SUPERSEDED ||
        (outcome == CG_RELOAD_OK && !activation_matches(engine, staged.active_gen, staged.storage_rev))) {
        cg_info(host, "Reset to builtin superseded by a newer bundle activation");
        result = false;
    } else if (outcome == CG_RELOAD_OK) {
        cg_store_finalize_reset_transition(engine, staged.previous_name, internal);
        result = true;
    } else if (!internal) {
        (void)cg_ready_restore_if_still_owner(engine, &staged.previous_state, staged.queue_generation,
                                              staged.active_gen, staged.storage_rev, "Reset to builtin failed");
    }
    cg_staged_transition_clear(&staged);

done:
    free(initial_next_id);
    if (has_pending) cg_bundle_info_clear(&pending);
    cg_bundle_info_clear(&fallback);
    return result;
}

cj *cg_ready_notify_app_ready(cg_engine *engine, const int64_t *reported_generation, bool host_validated) {
    cg_bundle_info current;
    cg_store_current_bundle(engine, &current);
    if (!host_validated && !cg_ready_accepts_ready_call(engine, reported_generation)) {
        cg_info(&engine->host, "Ignoring notifyAppReady from a page that is no longer current");
        cj *out = cj_objv("bundle", cg_bundle_info_to_js(&current), NULL);
        cg_bundle_info_clear(&current);
        return out;
    }
    cg_plugin_config config;
    cg_plugin_plugin_config(engine, &config);
    bool auto_delete_previous = config.auto_delete_previous;
    cg_plugin_config_clear(&config);
    cg_set_success_plan success_plan = {0};
    bool eligible = false;
    {
        cg_lock(&engine->plugin.confirmation);
        cg_bundle_info latest;
        cg_store_current_bundle_locked(engine, &latest);
        eligible = strcmp(latest.id, current.id) == 0 &&
                   (cg_bundle_info_is_builtin(&latest) || !cg_bundle_info_is_error(&latest));
        cg_bundle_info_clear(&latest);
        if (eligible) {
            cg_store_set_success_quiet_plan(engine, current.id, auto_delete_previous, &success_plan);
            cg_store_clear_incomplete_download_retry_state(engine, current.id, cg_bundle_info_version_name(&current));
        }
        cg_unlock(&engine->plugin.confirmation);
    }
    if (!eligible) {
        cg_info(&engine->host, "Ignoring notifyAppReady because bundle %s is no longer eligible for confirmation",
                current.id);
        cg_bundle_info_clear(&current);
        cg_store_current_bundle(engine, &current);
        cj *out = cj_objv("bundle", cg_bundle_info_to_js(&current), NULL);
        cg_bundle_info_clear(&current);
        return out;
    }
    cg_store_finish_set_success(engine, &success_plan);
    cg_telemetry_report_app_launch_ready(engine, &current);
    cg_info(&engine->host, "Current bundle loaded successfully. ['notifyAppReady()' was called] %s", current.id);
    signal_app_ready(engine);
    cg_preview_clear_incoming_preview_transition(engine);
    cg_plugin_preview_loader(engine, false, "notify-app-ready");
    cg_bundle_info_clear(&current);
    cg_store_current_bundle(engine, &current);
    cj *out = cj_objv("bundle", cg_bundle_info_to_js(&current), NULL);
    cg_bundle_info_clear(&current);
    return out;
}

cj *cg_ready_take_failed_update(cg_engine *engine) {
    char *raw = cg_plugin_kv_text(engine, CG_KEY_LAST_FAILED_BUNDLE);
    if (raw) {
        size_t start, len;
        cg_trim_range(raw, &start, &len);
        if (len == 0) {
            free(raw);
            raw = NULL;
        }
    }
    if (!raw) return cj_null();
    cg_plugin_kv_write(engine, CG_KEY_LAST_FAILED_BUNDLE, NULL);
    cg_bundle_info bundle;
    cj *out = NULL;
    if (cg_bundle_info_from_stored_json(raw, &bundle)) {
        if (!cg_bundle_info_is_unknown(&bundle)) out = cj_objv("bundle", cg_bundle_info_to_js(&bundle), NULL);
        cg_bundle_info_clear(&bundle);
    }
    free(raw);
    if (!out) {
        cg_error_log(&engine->host, "Failed to parse failed bundle info");
        out = cj_null();
    }
    return out;
}

/* ---------------------------------------------------------------- splash screen */

typedef struct {
    uint64_t generation;
    int64_t timeout_ms;
} splash_timer;

static void splash_timer_main(cg_engine_weak *weak, void *ctx) {
    splash_timer *timer = ctx;
    cg_engine *engine = cg_engine_sleep_unless_dropped(weak, timer->timeout_ms);
    if (!engine) return;
    bool matched = false;
    {
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        if (atomic_load(&engine->plugin.splash_timer) == timer->generation) {
            state->splash_timer_active = false;
            state->auto_splashscreen_timed_out = true;
            matched = true;
        }
        cg_plugin_unlock_state(engine);
    }
    if (!matched) {
        cg_engine_release(engine);
        return;
    }
    cg_info(&engine->host, "autoSplashscreen timeout reached, hiding splashscreen");
    cj_free(cg_plugin_hook(engine, CG_HOOK_SPLASH, cj_objv("action", cj_str("hide"), NULL)));
    cg_engine_release(engine);
}

void cg_ready_show_splashscreen_without_timeout(cg_engine *engine) {
    cg_plugin_lock_state(engine)->background_splash_shown = true;
    cg_plugin_unlock_state(engine);
    cj_free(cg_plugin_hook(engine, CG_HOOK_SPLASH, cj_objv("action", cj_str("show"), NULL)));
}

void cg_ready_arm_splashscreen_timeout_if_needed(cg_engine *engine) {
    uint64_t timeout = 0;
    uint64_t generation = 0;
    {
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        timeout = state->config.auto_splashscreen_timeout_ms;
        if (timeout == 0 || state->splash_timer_active || state->auto_splashscreen_timed_out) {
            cg_plugin_unlock_state(engine);
            return;
        }
        if (state->in_background) {
            state->background_splash_shown = true;
            cg_plugin_unlock_state(engine);
            return;
        }
        state->splash_timer_active = true;
        generation = atomic_fetch_add(&engine->plugin.splash_timer, 1) + 1;
        cg_plugin_unlock_state(engine);
    }
    splash_timer *timer = cg_malloc(sizeof(splash_timer));
    timer->generation = generation;
    timer->timeout_ms = timeout > (uint64_t)INT64_MAX ? INT64_MAX : (int64_t)timeout;
    /* cg_engine_spawn_weak frees timer on failure via drop_ctx (`free`); do not double-free. */
    if (!cg_engine_spawn_weak(engine, "app-ready-timeout", splash_timer_main, timer, free)) {
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        if (atomic_load(&engine->plugin.splash_timer) == generation) state->splash_timer_active = false;
        cg_plugin_unlock_state(engine);
    }
}

void cg_ready_show_splashscreen(cg_engine *engine) {
    {
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        state->auto_splashscreen_timed_out = false;
        state->background_splash_shown = state->in_background;
        state->splash_timer_active = false;
        atomic_fetch_add(&engine->plugin.splash_timer, 1);
        cg_plugin_unlock_state(engine);
    }
    cj_free(cg_plugin_hook(engine, CG_HOOK_SPLASH, cj_objv("action", cj_str("show"), NULL)));
    cg_ready_arm_splashscreen_timeout_if_needed(engine);
}

void cg_ready_hide_splashscreen(cg_engine *engine) {
    {
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        state->background_splash_shown = false;
        state->splash_timer_active = false;
        atomic_fetch_add(&engine->plugin.splash_timer, 1);
        cg_plugin_unlock_state(engine);
    }
    cj_free(cg_plugin_hook(engine, CG_HOOK_SPLASH, cj_objv("action", cj_str("hide"), NULL)));
}
