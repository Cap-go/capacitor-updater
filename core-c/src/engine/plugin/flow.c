/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/* Plugin load, app lifecycle and the auto-update cycle (Rust engine/plugin/flow.rs). */

#include "engine/plugin/flow.h"

#include <limits.h>
#include <stdlib.h>
#include <string.h>

#include "crypto/crypto.h"
#include "engine/backend.h"
#include "engine/download.h"
#include "engine/crash_guard.h"
#include "engine/engine.h"
#include "engine/manifest.h"
#include "engine/plugin/channel.h"
#include "engine/plugin/delay.h"
#include "engine/plugin/plugin.h"
#include "engine/plugin/preview.h"
#include "engine/plugin/ready.h"
#include "engine/plugin/telemetry.h"
#include "engine/scheduled.h"
#include "engine/stats.h"
#include "engine/store.h"
#include "net_url.h"
#include "policy.h"

static bool can_plan_direct_update_without_consuming(cg_engine *engine);

cg_cycle_end cg_flow_cycle_end(const char *message, const char *latest_version, const cg_bundle_info *current,
                               bool error, bool planned) {
    cg_cycle_end end;
    end.message = message;
    end.latest_version = latest_version;
    end.current = current;
    end.error = error;
    end.planned_direct_update = planned;
    end.send_stats = true;
    end.notify_no_need_update = true;
    end.stat_version = NULL;
    return end;
}

/* url::Url::parse(value) is an http(s) URL with a host. */
static bool is_http_url(const char *value) {
    cg_url url;
    if (cg_url_parse(value, NULL, &url) != CG_URL_OK) return false;
    bool ok = (cg_url_scheme_is(&url, "http") || cg_url_scheme_is(&url, "https")) && url.host != CG_URL_HOST_NONE;
    cg_url_clear(&url);
    return ok;
}

/* `text(object, key)`: non-null values as text (strings as is, others as JSON). malloc'd,
 * NULL = None. */
static char *text(const cj *object, const char *key) {
    const cj *value = cj_get(object, key);
    if (cj_is_null(value)) return NULL;
    if (cj_is_str(value)) return cg_strdup(cj_as_str(value));
    return cj_print(value);
}

static char *text_or_empty(const cj *object, const char *key) {
    char *value = text(object, key);
    return value ? value : cg_strdup("");
}

static void background_task(cg_engine *engine, const char *action, const char *name) {
    cj_free(cg_plugin_hook(engine, CG_HOOK_BACKGROUND_TASK,
                           cj_objv("action", cj_str(action), "name", cj_str(name), NULL)));
}

static void current_bundle(cg_engine *engine, cg_bundle_info *out) { cg_store_current_bundle(engine, out); }

/* ---------------------------------------------------------------- load */

static void cleanup_obsolete_versions(cg_engine *engine, bool reset_when_update, bool native_build_changed);
static void start_periodic_check(cg_engine *engine);

/* `persisted(key)`: the stored URL override when persistModifyUrl, else None. */
static char *persisted(cg_engine *engine, const cg_plugin_config *config, const char *key) {
    return config->persist_modify_url ? cg_plugin_kv_text(engine, key) : NULL;
}

static cj *url_setting(cg_engine *engine, const cg_plugin_config *config, const cj *object, const char *key,
                       const char *field, const char *fallback) {
    char *value = persisted(engine, config, key);
    if (!value) value = text(object, field);
    if (!value) value = cg_strdup(fallback);
    return cj_str_own(value);
}

cj *cg_flow_load_plugin(cg_engine *engine, const cj *input, cg_error *err) {
    cg_host *host = &engine->host;
    const cj *config_json = cj_get(input, "config");
    const cj *native = cj_get(input, "native");
    cg_plugin_config config;
    cg_strs warnings = {0};
    cg_plugin_config_from_json(config_json, native, &warnings, &config);
    for (size_t i = 0; i < warnings.len; i++) cg_host_log(host, CG_ERROR, warnings.items[i]);
    cg_strs_free(&warnings);
    bool launched_in_background = cj_get_bool(native, "inBackground", false);
    cj empty = {.type = CJ_OBJECT};
    const cj *object = cj_is_obj(config_json) ? config_json : &empty;
    {
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        cg_plugin_config_clear(&state->config);
        cg_plugin_config_copy(&state->config, &config);
        state->shake_menu_enabled = config.shake_menu;
        state->shake_channel_selector_enabled = config.allow_shake_channel_selector;
        cg_replace(&state->shake_menu_gesture, cg_strdup(config.shake_menu_gesture));
        state->launch_started_at_ms = cg_plugin_now_ms();
        state->in_background = launched_in_background;
        state->foreground_handled = false;
        state->loaded = true;
        cg_plugin_unlock_state(engine);
    }
    cg_plugin_mark_cleanup(engine, false);

    /* Endpoints, keys and HTTP settings (persisted URL overrides when allowed). */
    cj *runtime = cj_obj();
    char *app_id = text(object, "appId");
    if (app_id && *app_id) cj_set(runtime, "appId", cj_str(app_id));
    free(app_id);
    char *configured_app_id = CG_CONFIG_DUP(engine, app_id);
    bool missing = !*configured_app_id && !cj_has(runtime, "appId");
    free(configured_app_id);
    if (missing) {
        /* Its own code: hosts stop the app only on this and an invalid public key. */
        cj_free(runtime);
        cg_plugin_config_clear(&config);
        cg_err_set(err, "missing_app_id",
                   "appId is missing in capacitor.config.json or plugin config, and cannot be retrieved from the "
                   "native app, please add it globally or in the plugin config");
        return NULL;
    }
    cj_set(runtime, "updateUrl", url_setting(engine, &config, object, CG_KEY_UPDATE_URL, "updateUrl", CG_DEFAULT_UPDATE_URL));
    cj_set(runtime, "statsUrl", url_setting(engine, &config, object, CG_KEY_STATS_URL, "statsUrl", CG_DEFAULT_STATS_URL));
    cj_set(runtime, "channelUrl",
           url_setting(engine, &config, object, CG_KEY_CHANNEL_URL, "channelUrl", CG_DEFAULT_CHANNEL_URL));
    cj_set(runtime, "publicKey", cj_str_own(text_or_empty(object, "publicKey")));
    int64_t response_timeout = cg_plugin_object_i64(object, "responseTimeout", 20);
    cj_set(runtime, "timeoutMs", cj_u64(cg_config_response_timeout_to_ms(response_timeout)));
    cj_set(runtime, "allowHttpsToHttpRedirect",
           cj_bool(cg_plugin_object_bool(object, "allowHttpsToHttpRedirect", false)));
    cj_set(runtime, "httpsOnly", cj_bool(config.https_only));
    cj_set(runtime, "builtinMinimum", cj_bool(config.builtin_minimum));
    cj_set(runtime, "http3", cj_bool(config.http3));
    cj_set(runtime, "encryptionCompiled", cj_bool(config.encryption_compiled));
    char *version_build = CG_CONFIG_DUP(engine, version_build);
    if (*config.native_version && !*version_build) cj_set(runtime, "versionBuild", cj_str(config.native_version));
    free(version_build);
    if (config.https_only) {
        static const struct {
            const char *label;
            const char *field;
        } endpoints[] = {
            {"updateUrl", "updateUrl"},
            {"statsUrl", "statsUrl"},
            {"channelUrl", "channelUrl"},
        };
        for (size_t i = 0; i < 3; i++) {
            const char *url = cj_get_str(runtime, endpoints[i].field);
            if (url && *url && !cg_policy_is_https_url(url))
                cg_error_log(host, "httpsOnly is enabled and %s is not https (%s)", url, endpoints[i].label);
        }
    }
    cg_error configure_error = CG_ERROR_INIT;
    bool configured = cg_engine_configure(engine, runtime, &configure_error);
    cj_free(runtime);
    if (!configured) {
        /* An invalid public key fails the load and the hosts crash, like every previous
         * version: the updater never runs without the encryption the app asked for. */
        cg_host_log(host, CG_ERROR, cg_or_empty(configure_error.message));
        cg_err_move(err, &configure_error);
        cg_plugin_config_clear(&config);
        return NULL;
    }
    char *key_id = CG_CONFIG_DUP(engine, key_id);
    if (*key_id) cg_info(host, "Public key prefix: %s", key_id);
    free(key_id);

    const char *native_build = config.native_build;
    char *stored_build = cg_flow_stored_native_build(engine);
    bool native_build_changed = *stored_build && strcmp(stored_build, native_build) != 0;

    cg_channel_prepare_default_channel(engine, native_build_changed);
    cg_stats_claim_ownership_and_restore(engine);
    /* Before anything reads the current bundle: a bundle that crashed the app goes away. */
    cg_crash_guard_account_native_deaths(engine, cj_get(native, "previousExits"));
    if (config.persist_custom_id) {
        char *custom_id = cg_plugin_kv_text(engine, CG_KEY_CUSTOM_ID);
        if (custom_id && *custom_id) {
            cg_engine_config *writer = cg_engine_config_begin(engine);
            cg_replace(&writer->custom_id, custom_id);
            cg_engine_config_commit(engine, writer);
            custom_id = NULL;
            cg_info(host, "Loaded persisted customId");
        }
        free(custom_id);
    }
    char *device_id = CG_CONFIG_DUP(engine, device_id);
    cg_info(host, "init for device %s", device_id);
    free(device_id);
    cg_info(host, "version native %s", config.native_version);

    cg_preview_restore_preview_state_at_load(engine);
    cg_plugin_lock_state(engine)->was_recently_installed_or_updated =
        !*stored_build || strcmp(stored_build, native_build) != 0;
    cg_plugin_unlock_state(engine);
    cg_store_auto_reset(engine, native_build, config.reset_when_update);
    if (native_build_changed) cg_preview_clear_preview_session_for_native_build_change(engine);
    const char *launch_url = cj_as_str(cj_get(native, "launchUrl"));
    if (launch_url) cg_preview_leave_preview_for_launch_url(engine, launch_url);
    if (!cg_plugin_is_preview_state_active(engine)) (void)cg_store_enforce_startup_version_floor(engine);
    /* After the startup reset: the stat names the bundle this launch really loads (builtin
     * after a native build reset), not the one stored before it. */
    cg_telemetry_report_app_launch_start(engine);
    cg_telemetry_report_native_version_stats_if_changed(engine);
    const cj *previous_exits = cj_get(native, "previousExits");
    if (cj_is_arr(previous_exits)) cg_telemetry_report_previous_exits(engine, previous_exits);
    cg_telemetry_report_previous_render_process_gone(engine);
    if (config.track_unclean_exits)
        cg_telemetry_report_previous_unclean_exit_and_start_session(engine, !launched_in_background);
    if (!config.reset_when_update) cg_flow_persist_native_build_version(engine);
    cleanup_obsolete_versions(engine, config.reset_when_update, native_build_changed);
    cg_delay_check_cancel_delay(engine, CG_DELAY_KILLED);
    start_periodic_check(engine);
    cg_preview_show_preview_notice_if_needed(engine);
    cg_plugin_sync_shake_menu(engine);
    cj_free(cg_plugin_hook(engine, CG_HOOK_KEEP_URL_PATH,
                           cj_objv("enabled", cj_bool(config.keep_url_path_after_reload), NULL)));
    /* The first appReady waits for notifyAppReady from the initial page. */
    cg_ready_arm_pending_ready_wait(engine);
    cg_bundle_info current;
    current_bundle(engine, &current);
    char *result_app_id = CG_CONFIG_DUP(engine, app_id);
    char *path = cg_store_current_bundle_path(engine);
    bool is_builtin = cg_store_is_using_builtin(engine);
    bool preview_session = cg_plugin_lock_state(engine)->preview_session_enabled;
    cg_plugin_unlock_state(engine);
    cj *result = cj_objv("appId", cj_str_own(result_app_id), "bundle", cg_bundle_info_to_js(&current), "path",
                         cj_str_own(path), "isBuiltin", cj_bool(is_builtin), "autoUpdate",
                         cj_str(config.auto_update_mode), "previewSession", cj_bool(preview_session), NULL);
    cg_bundle_info_clear(&current);
    free(stored_build);
    cg_plugin_config_clear(&config);
    return result;
}

char *cg_flow_stored_native_build(cg_engine *engine) {
    cg_engine_config *config = cg_engine_config_snapshot(engine);
    char *key = cg_strdup(config->keys.native_build_version);
    char *legacy_key = cg_strdup(config->keys.legacy_native_build_version);
    cg_config_release(config);
    char *current = cg_host_kv_get(&engine->host, key, NULL);
    if (!current) current = cg_strdup("");
    if (!*current) {
        free(current);
        current = cg_host_kv_get(&engine->host, legacy_key, NULL);
        if (!current) current = cg_strdup("");
    }
    free(key);
    free(legacy_key);
    return current;
}

void cg_flow_persist_native_build_version(cg_engine *engine) {
    bool must_retry = cg_plugin_lock_state(engine)->default_channel_cleanup_must_retry;
    cg_plugin_unlock_state(engine);
    if (must_retry) {
        cg_warn(&engine->host, "Keeping the previous native build version so default channel cleanup retries");
        return;
    }
    cg_plugin_config config;
    cg_plugin_plugin_config(engine, &config);
    char *key = CG_CONFIG_DUP(engine, keys.native_build_version);
    cg_plugin_kv_write(engine, key, config.native_build);
    free(key);
    cg_plugin_config_clear(&config);
}

typedef struct {
    bool reset_when_update;
    bool native_build_changed;
} cleanup_job;

static void cleanup_main(cg_engine_weak *weak, void *ctx) {
    cleanup_job *job = ctx;
    cg_engine *engine = cg_engine_upgrade(weak);
    if (!engine) return;
    cg_host *host = &engine->host;
    if (job->reset_when_update && job->native_build_changed) {
        cg_plugin_config config;
        cg_plugin_plugin_config(engine, &config);
        cg_info(host, "New native build version detected: %s", config.native_build);
        cg_plugin_config_clear(&config);
        cg_bundle_list bundles;
        cg_store_list(engine, false, &bundles);
        for (size_t i = 0; i < bundles.len; i++) {
            const char *id = cg_bundle_info_id(&bundles.items[i]);
            cg_info(host, "Deleting obsolete bundle: %s", id);
            if (!cg_store_delete_bundle(engine, id, true, true)) cg_error_log(host, "Failed to delete: %s", id);
            cg_sleep_ms(CG_OBSOLETE_DELETE_PACING_MS);
        }
        cg_bundle_list_clear(&bundles);
        cg_store_cleanup_delta_cache(engine);
    }
    cg_store_reconcile_interrupted_downloads(engine);
    cg_store_drain_pending_deletes(engine);
    cg_strs allowed = cg_store_allowed_bundle_ids_for_cleanup(engine);
    cg_store_cleanup_download_directories(engine, &allowed, NULL);
    cg_strs_free(&allowed);
    cg_store_cleanup_orphaned_temp_folders(engine, NULL);
    cg_download_cleanup_download_temp_files(engine);
    cg_flow_persist_native_build_version(engine);
    /* Logged before the gate opens: a waiting download logs right after it. */
    cg_info(host, "Cleanup complete");
    cg_plugin_mark_cleanup(engine, true);
    background_task(engine, "end", "CapgoBundleCleanup");
    cg_engine_release(engine);
}

/* Deletes obsolete bundles after a native update and sweeps leftovers; downloads wait on it
 * (cg_plugin_wait_for_cleanup). */
static void cleanup_obsolete_versions(cg_engine *engine, bool reset_when_update, bool native_build_changed) {
    cg_plugin_mark_cleanup(engine, false);
    background_task(engine, "begin", "CapgoBundleCleanup");
    cleanup_job *job = cg_malloc(sizeof(cleanup_job));
    job->reset_when_update = reset_when_update;
    job->native_build_changed = native_build_changed;
    if (!cg_engine_spawn_weak(engine, "cleanup", cleanup_main, job, free)) {
        /* Downloads wait for the cleanup, and an unended background task gets the app killed. */
        cg_plugin_mark_cleanup(engine, true);
        background_task(engine, "end", "CapgoBundleCleanup");
    }
}

/* ---------------------------------------------------------------- lifecycle */

static bool install_queued_bundle_on_foreground_if_needed(cg_engine *engine);

void cg_flow_app_moved_to_foreground(cg_engine *engine, int64_t foreground_at_ms) {
    cg_crash_guard_mark_native_steps_background(engine, false);
    cg_bundle_info current;
    current_bundle(engine, &current);
    cg_stats_send_stats(engine, "app_moved_to_foreground", cg_bundle_info_version_name(&current), NULL, NULL);
    cg_delay_check_cancel_delay_at(engine, CG_DELAY_FOREGROUND, foreground_at_ms);
    cg_delay_unset_background_timestamp(engine);
    (void)install_queued_bundle_on_foreground_if_needed(engine);
    if (cg_plugin_is_auto_update_enabled(engine)) {
        if (cg_flow_is_update_cycle_running(engine))
            cg_info(&engine->host, "Download already in progress, skipping duplicate download request");
        else
            cg_flow_background_download(engine);
    } else {
        cg_plugin_config config;
        cg_plugin_plugin_config(engine, &config);
        bool server_url = config.server_url_configured;
        cg_plugin_config_clear(&config);
        if (server_url)
            cg_stats_send_stats(engine, "blocked_by_server_url", cg_bundle_info_version_name(&current), NULL, NULL);
        cg_info(&engine->host, "Auto update is disabled");
        cg_ready_send_ready_to_js(engine, &current, "disabled");
    }
    cg_bundle_info_clear(&current);
    bool hide_stale_splash = false;
    bool arm_splash_timeout = false;
    {
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        if (!state->in_background && state->background_splash_shown) {
            state->background_splash_shown = false;
            bool holding = state->has_download_started_at && !state->auto_splashscreen_timed_out &&
                           !(state->has_cycle_download && state->cycle_download.launch_released);
            if (!holding) hide_stale_splash = true;
            else if (!state->splash_timer_active) arm_splash_timeout = true;
        }
        cg_plugin_unlock_state(engine);
    }
    if (hide_stale_splash) cg_ready_hide_splashscreen(engine);
    else if (arm_splash_timeout) cg_ready_arm_splashscreen_timeout_if_needed(engine);
    bool in_background = cg_plugin_lock_state(engine)->in_background;
    cg_plugin_unlock_state(engine);
    if (!in_background) cg_ready_check_app_ready(engine, cg_ready_app_ready_check_timeout(engine));
}

uint64_t cg_flow_background_splash(cg_engine *engine) {
    uint64_t bg_gen;
    {
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        state->in_background = true;
        state->foreground_handled = false;
        bg_gen = state->terminated_generation;
        cg_plugin_unlock_state(engine);
    }
    cg_crash_guard_mark_native_steps_background(engine, true);
    /* The page is paused: its readiness is checked again from the next foreground. */
    cg_ready_invalidate_app_ready_check(engine);
    cg_telemetry_mark_session_foreground(engine, false);
    cg_plugin_config config;
    cg_plugin_plugin_config(engine, &config);
    if (config.auto_splashscreen) {
        bool can_show = true;
        if (!cg_plugin_is_auto_update_enabled(engine)) {
            cg_warn(&engine->host,
                    "autoSplashscreen is enabled but autoUpdate is disabled. Splashscreen will not be shown. Enable "
                    "autoUpdate or disable autoSplashscreen.");
            can_show = false;
        }
        if (!can_plan_direct_update_without_consuming(engine)) {
            const char *mode = config.direct_update_mode;
            if (strcmp(mode, CG_DIRECT_UPDATE_DISABLED) == 0)
                cg_warn(&engine->host,
                        "autoSplashscreen is enabled but directUpdate is not configured for immediate updates. Set "
                        "directUpdate to 'always' or disable autoSplashscreen.");
            else if (strcmp(mode, CG_AUTO_UPDATE_INSTALL) == 0 || strcmp(mode, CG_AUTO_UPDATE_LAUNCH) == 0)
                cg_info(&engine->host,
                        "autoSplashscreen is enabled but directUpdate is set to \"%s\". This is normal. Skipping "
                        "autoSplashscreen logic.",
                        mode);
            can_show = false;
        }
        if (cg_plugin_is_preview_state_active(engine)) {
            can_show = false;
        } else {
            cg_plugin_state *state = cg_plugin_lock_state(engine);
            if (state->has_cycle_download && state->cycle_download.launch_released) can_show = false;
            cg_plugin_unlock_state(engine);
        }
        if (can_show) {
            cg_info(&engine->host, "Showing splashscreen for launcher/task switcher");
            cg_ready_show_splashscreen_without_timeout(engine);
        }
    }
    cg_plugin_config_clear(&config);
    return bg_gen;
}

void cg_flow_background_work(cg_engine *engine, int64_t background_at_ms, uint64_t bg_gen) {
    cg_bundle_info current;
    current_bundle(engine, &current);
    background_task(engine, "begin", "CapgoInstallNext");
    cg_stats_send_stats(engine, "app_moved_to_background", cg_bundle_info_version_name(&current), NULL, NULL);
    cg_stats_persist_stats(engine, false);
    cg_info(&engine->host, "Checking for pending update");
    uint64_t cur_gen = cg_plugin_lock_state(engine)->terminated_generation;
    cg_plugin_unlock_state(engine);
    if (cur_gen == bg_gen) {
        cg_delay_set_background_timestamp(engine, background_at_ms);
        cur_gen = cg_plugin_lock_state(engine)->terminated_generation;
        cg_plugin_unlock_state(engine);
        if (cur_gen != bg_gen) cg_delay_set_background_timestamp(engine, 0);
    }
    cg_delay_check_cancel_delay(engine, CG_DELAY_BACKGROUND);
    cg_flow_install_next(engine);
    background_task(engine, "end", "CapgoInstallNext");
    cg_bundle_info_clear(&current);
}

void cg_flow_app_terminated(cg_engine *engine) {
    {
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        state->terminated_generation++;
        cg_plugin_unlock_state(engine);
    }
    cg_telemetry_mark_session_foreground(engine, false);
    cg_delay_check_cancel_delay(engine, CG_DELAY_KILLED);
    cg_delay_set_background_timestamp(engine, 0);
    cg_stats_persist_stats(engine, true);
}

static bool install_next_once(cg_engine *engine, bool require_background, char **attempted_id_out,
                              uint64_t *attempted_gen_out) {
    if (attempted_id_out) *attempted_id_out = NULL;
    if (attempted_gen_out) *attempted_gen_out = 0;
    if (require_background) {
        bool in_background = cg_plugin_lock_state(engine)->in_background;
        cg_plugin_unlock_state(engine);
        if (!in_background) {
            cg_info(&engine->host, "App returned to foreground, skipping background install");
            return false;
        }
    }
    if (cg_plugin_block_for_preview(engine)) return false;
    if (cg_delay_has_delay_conditions(engine)) {
        cg_info(&engine->host, "Update delayed until delay conditions met");
        return false;
    }
    cg_bundle_info current, next;
    char *initial_next_id = NULL;
    cg_lock(&engine->plugin.next_bundle_lock);
    cg_storage_lock *cap_sl = cg_engine_storage_lock(engine);
    uint64_t initial_queue_gen = atomic_load(&engine->plugin.next_bundle_generation);
    cg_store_current_bundle_locked(engine, &current);
    bool has_next = cg_store_next_bundle_locked(engine, &next);
    if (has_next) initial_next_id = cg_strdup(next.id);
    cg_engine_storage_unlock(cap_sl);
    cg_unlock(&engine->plugin.next_bundle_lock);
    if (!has_next) {
        cg_bundle_info_clear(&current);
        return false;
    }
    if (cg_bundle_info_is_error(&next) || strcmp(next.id, current.id) == 0) {
        free(initial_next_id);
        cg_bundle_info_clear(&next);
        cg_bundle_info_clear(&current);
        return false;
    }
    cg_debug(&engine->host, "Next bundle is: %s", cg_bundle_info_version_name(&next));
    if (require_background) {
        bool in_background = cg_plugin_lock_state(engine)->in_background;
        cg_plugin_unlock_state(engine);
        if (!in_background) {
            cg_info(&engine->host, "App returned to foreground, skipping background install");
            free(initial_next_id);
            cg_bundle_info_clear(&next);
            cg_bundle_info_clear(&current);
            return false;
        }
    }
    if (attempted_id_out) *attempted_id_out = cg_strdup(next.id);
    if (attempted_gen_out) *attempted_gen_out = initial_queue_gen;
    bool is_builtin = cg_bundle_info_is_builtin(&next);
    bool guarded = !is_builtin;
    if (guarded) cg_crash_guard_begin_native_step(engine, CG_STEP_SET, cg_crash_guard_step_version(&next), next.id);
    cg_staged_transition staged = {0};
    bool staged_ok;
    if (is_builtin) {
        staged_ok = cg_store_stage_reset_to_bundle_atomic(engine, CG_BUNDLE_ID_BUILTIN, false, &staged);
    } else {
        staged_ok = cg_store_stage_pending_reload_atomic(engine, &next, true, &staged);
    }
    bool installed = false;
    if (!staged_ok) {
        if (!is_builtin) {
            bool missing = false;
            char *failed_version = NULL;
            cg_storage_lock *sl = cg_engine_storage_lock(engine);
            cg_bundle_info live;
            cg_store_get_bundle_info_locked(engine, next.id, &live);
            if (!cg_store_bundle_exists_locked(engine, next.id)) {
                missing = true;
                failed_version = cg_strdup(cg_bundle_info_version_name(&live));
                if (!cg_bundle_info_is_deleting(&live) && !cg_bundle_info_is_deleted(&live)) {
                    cg_store_set_bundle_status_locked(engine, next.id, CG_BUNDLE_ERROR);
                }
            }
            cg_bundle_info_clear(&live);
            cg_engine_storage_unlock(sl);
            if (missing) {
                cg_stats_send_stats(engine, "set_fail", failed_version, NULL, NULL);
            }
            free(failed_version);
        }
        cg_error_log(&engine->host, "Update to bundle: %s Failed!", cg_bundle_info_version_name(&next));
    } else {
        cg_reload_outcome outcome =
            cg_ready_reload_app_outcome_for(engine, true, staged.active_gen, staged.storage_rev);
        if (outcome == CG_RELOAD_SUPERSEDED ||
            (outcome == CG_RELOAD_OK &&
             (atomic_load(&engine->active_bundle_generation) != staged.active_gen ||
              cg_engine_storage_activation_rev(engine) != staged.storage_rev))) {
            cg_info(&engine->host, "Background install reload superseded by a newer bundle activation");
        } else if (outcome == CG_RELOAD_OK) {
            cg_info(&engine->host, "Updated to bundle: %s", cg_bundle_info_version_name(&next));
            if (is_builtin)
                cg_store_finalize_reset_transition(engine, staged.previous_name, false);
            else
                cg_store_finalize_pending_reload(engine, &next, staged.previous_name);
            cg_plugin_emit_set_event(engine, &next);
            cg_ready_clear_next_if_unchanged(engine, initial_queue_gen, next.id, initial_next_id);
            installed = true;
        } else {
            if (cg_ready_should_restore_after_reload_failure(engine, outcome, &next)) {
                (void)cg_ready_restore_if_still_owner_with_status(
                    engine, &staged.previous_state, staged.queue_generation, staged.active_gen, staged.storage_rev,
                    !is_builtin ? next.id : NULL, !is_builtin && staged.had_previous_status, staged.previous_status,
                    "Background install reload failed");
            } else {
                cg_ready_clear_next_if_unchanged(engine, initial_queue_gen, next.id, initial_next_id);
            }
            cg_error_log(&engine->host, "Update to bundle: %s Failed!", cg_bundle_info_version_name(&next));
        }
    }
    if (guarded) cg_crash_guard_end_native_step(engine, cg_crash_guard_step_version(&next));
    cg_staged_transition_clear(&staged);
    free(initial_next_id);
    cg_bundle_info_clear(&next);
    cg_bundle_info_clear(&current);
    return installed;
}

static bool should_install_queued_bundle_on_foreground(cg_engine *engine) {
    cg_plugin_state *state = cg_plugin_lock_state(engine);
    const cg_plugin_config *config = &state->config;
    bool allowed = cg_plugin_config_auto_update_enabled(config) && !config->reload_waits_for_app_ready &&
                   strcmp(config->auto_update_mode, CG_AUTO_UPDATE_ONLY_DOWNLOAD) != 0 &&
                   (strcmp(config->direct_update_mode, CG_AUTO_UPDATE_ALWAYS) == 0 ||
                    strcmp(config->direct_update_mode, CG_AUTO_UPDATE_LAUNCH) == 0);
    cg_plugin_unlock_state(engine);
    return allowed;
}

static bool run_install_next(cg_engine *engine, bool initial_require_background) {
    cg_lock(&engine->plugin.install_lock);
    if (engine->plugin.install_active) {
        if (initial_require_background) engine->plugin.install_retry_background = true;
        else engine->plugin.install_retry_foreground = true;
        cg_unlock(&engine->plugin.install_lock);
        return false;
    }
    engine->plugin.install_active = true;
    cg_unlock(&engine->plugin.install_lock);

    bool installed_any = false;
    bool require_background = initial_require_background;
    char *last_failed_id = NULL;
    uint64_t last_failed_gen = 0;
    for (int attempt = 0; attempt < 4; attempt++) {
        bool skip = false;
        if (attempt > 0) {
            if (!require_background && !should_install_queued_bundle_on_foreground(engine)) {
                skip = true;
            } else if (last_failed_id) {
                cg_lock(&engine->plugin.next_bundle_lock);
                uint64_t cur_gen = atomic_load(&engine->plugin.next_bundle_generation);
                cg_bundle_info queued;
                bool has_queued = cg_store_next_bundle_locked(engine, &queued);
                skip = has_queued && cur_gen == last_failed_gen && strcmp(queued.id, last_failed_id) == 0;
                if (has_queued) cg_bundle_info_clear(&queued);
                cg_unlock(&engine->plugin.next_bundle_lock);
            }
        }
        if (!skip) {
            char *attempted_id = NULL;
            uint64_t attempted_gen = 0;
            if (install_next_once(engine, require_background, &attempted_id, &attempted_gen)) {
                installed_any = true;
                cg_replace(&last_failed_id, NULL);
                free(attempted_id);
            } else if (attempted_id) {
                cg_replace(&last_failed_id, attempted_id);
                last_failed_gen = attempted_gen;
            }
        }
        cg_lock(&engine->plugin.install_lock);
        if (attempt + 1 < 4 && engine->plugin.install_retry_background) {
            engine->plugin.install_retry_background = false;
            require_background = true;
            cg_unlock(&engine->plugin.install_lock);
            continue;
        }
        if (attempt + 1 < 4 && engine->plugin.install_retry_foreground) {
            engine->plugin.install_retry_foreground = false;
            require_background = false;
            cg_unlock(&engine->plugin.install_lock);
            continue;
        }
        engine->plugin.install_retry_background = false;
        engine->plugin.install_retry_foreground = false;
        engine->plugin.install_active = false;
        cg_unlock(&engine->plugin.install_lock);
        break;
    }
    free(last_failed_id);
    return installed_any;
}

void cg_flow_install_next(cg_engine *engine) { (void)run_install_next(engine, true); }

static bool install_if_already_backgrounded(cg_engine *engine) {
    bool in_background = cg_plugin_lock_state(engine)->in_background;
    cg_plugin_unlock_state(engine);
    if (!in_background || cg_delay_has_delay_conditions(engine) || cg_plugin_is_preview_state_active(engine))
        return false;
    return run_install_next(engine, true);
}

static bool install_queued_bundle_on_foreground_if_needed(cg_engine *engine) {
    if (!should_install_queued_bundle_on_foreground(engine)) return false;
    return run_install_next(engine, false);
}

/* ---------------------------------------------------------------- direct update decisions */

bool cg_flow_should_use_direct_update(cg_engine *engine) {
    cg_plugin_state *state = cg_plugin_lock_state(engine);
    const cg_plugin_config *config = &state->config;
    bool result = false;
    if (!cg_plugin_config_auto_update_enabled(config) ||
        strcmp(config->auto_update_mode, CG_AUTO_UPDATE_ONLY_DOWNLOAD) == 0) {
        result = false;
    } else if (state->auto_splashscreen_timed_out) {
        result = false;
    } else if (strcmp(config->direct_update_mode, CG_AUTO_UPDATE_ALWAYS) == 0) {
        result = true;
    } else if (strcmp(config->direct_update_mode, CG_AUTO_UPDATE_INSTALL) == 0) {
        if (state->was_recently_installed_or_updated) {
            state->was_recently_installed_or_updated = false;
            result = true;
        }
    } else if (strcmp(config->direct_update_mode, CG_AUTO_UPDATE_LAUNCH) == 0) {
        result = !state->on_launch_direct_update_used;
    }
    cg_plugin_unlock_state(engine);
    return result;
}

static bool direct_update_allowed_now(cg_engine *engine, bool planned) {
    cg_plugin_state *state = cg_plugin_lock_state(engine);
    bool allowed = planned && !state->auto_splashscreen_timed_out &&
                   !(state->has_cycle_download && state->cycle_download.launch_released);
    cg_plugin_unlock_state(engine);
    return allowed;
}

void cg_flow_consume_on_launch_direct_update(cg_engine *engine, bool planned) {
    cg_plugin_state *state = cg_plugin_lock_state(engine);
    if (cg_policy_should_consume_on_launch_direct_update(state->config.direct_update_mode, planned))
        state->on_launch_direct_update_used = true;
    cg_plugin_unlock_state(engine);
}

static bool should_set_next_bundle(cg_engine *engine) {
    cg_plugin_config config;
    cg_plugin_plugin_config(engine, &config);
    bool set_next = cg_plugin_config_should_set_next_bundle(&config);
    cg_plugin_config_clear(&config);
    return set_next;
}

/* ---------------------------------------------------------------- update cycle */

bool cg_flow_is_update_cycle_running(cg_engine *engine) {
    cg_plugin_state *state = cg_plugin_lock_state(engine);
    bool waiting_scheduled = state->has_cycle_download && state->cycle_download.waiting_scheduled;
    bool running;
    if (!state->has_download_started_at) {
        running = false;
    } else if (waiting_scheduled) {
        /* A scheduled download waits for the network as long as it needs: not stuck. */
        running = true;
    } else {
        int64_t elapsed = cg_mono_ms() - state->download_started_at_ms;
        if (elapsed > CG_DOWNLOAD_STUCK_TIMEOUT_MS) {
            cg_warn(&engine->host,
                    "Download has been in progress for %lld ms, exceeding timeout of %lld ms. Clearing stuck state.",
                    (long long)elapsed, (long long)CG_DOWNLOAD_STUCK_TIMEOUT_MS);
            state->has_download_started_at = false;
            running = false;
        } else {
            running = true;
        }
    }
    cg_plugin_unlock_state(engine);
    return running;
}

static void clear_update_cycle(cg_engine *engine) {
    {
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        state->has_download_started_at = false;
        cg_plugin_state_set_cycle_download(state, NULL);
        state->auto_splashscreen_timed_out = false;
        cg_plugin_unlock_state(engine);
    }
    background_task(engine, "end", "Finish Download Tasks");
}

static void run_update_cycle(cg_engine *engine, const char *update_url, bool planned, const char *message_update);

typedef struct {
    char *update_url;
    bool planned;
    const char *message_update; /* static */
} update_job;

static void update_job_drop(void *ctx) {
    update_job *job = ctx;
    free(job->update_url);
    free(job);
}

static void update_main(cg_engine_weak *weak, void *ctx) {
    update_job *job = ctx;
    cg_engine *engine = cg_engine_upgrade(weak);
    if (!engine) return;
    run_update_cycle(engine, job->update_url, job->planned, job->message_update);
    cg_engine_release(engine);
}

static bool can_plan_direct_update_without_consuming(cg_engine *engine) {
    cg_plugin_state *state = cg_plugin_lock_state(engine);
    bool allowed = false;
    if (cg_plugin_config_auto_update_enabled(&state->config) &&
        strcmp(state->config.auto_update_mode, CG_AUTO_UPDATE_ONLY_DOWNLOAD) != 0 &&
        !state->auto_splashscreen_timed_out) {
        const char *mode = state->config.direct_update_mode;
        if (strcmp(mode, CG_AUTO_UPDATE_ALWAYS) == 0) allowed = true;
        else if (strcmp(mode, CG_AUTO_UPDATE_INSTALL) == 0) allowed = state->was_recently_installed_or_updated;
        else if (strcmp(mode, CG_AUTO_UPDATE_LAUNCH) == 0) allowed = !state->on_launch_direct_update_used;
    }
    cg_plugin_unlock_state(engine);
    return allowed;
}

const char *cg_flow_background_download(cg_engine *engine) {
    cg_lock(&engine->plugin.cycle);
    const char *status = "queued";
    char *update_url = NULL;
    if (cg_plugin_block_for_preview(engine)) {
        status = "unavailable";
        goto done;
    }
    if (cg_flow_is_update_cycle_running(engine)) {
        cg_info(&engine->host, "Download already in progress, skipping duplicate download request");
        status = "already_running";
        goto done;
    }
    update_url = CG_CONFIG_DUP(engine, update_url);
    if (!is_http_url(update_url)) {
        cg_error_log(&engine->host, "Error no url or wrong format");
        status = "unavailable";
        goto done;
    }
    if (!cg_policy_https_only_allowed(update_url, CG_CONFIG_FLAG(engine, https_only))) {
        char *msg = cg_policy_https_only_message(update_url);
        cg_host_log(&engine->host, CG_ERROR, msg);
        free(msg);
        status = "unavailable";
        goto done;
    }
    cg_plugin_lock_state(engine)->auto_splashscreen_timed_out = false;
    cg_plugin_unlock_state(engine);
    /* PR #1015: arm autoSplashscreen timeout on launch direct update without consuming atInstall. */
    cg_plugin_config splash_cfg;
    cg_plugin_plugin_config(engine, &splash_cfg);
    bool auto_splash = splash_cfg.auto_splashscreen;
    cg_plugin_config_clear(&splash_cfg);
    bool splash_shown = auto_splash && can_plan_direct_update_without_consuming(engine);
    if (splash_shown) cg_ready_show_splashscreen(engine);
    bool planned = cg_flow_should_use_direct_update(engine);
    const char *message_update;
    if (direct_update_allowed_now(engine, planned)) message_update = "Update will occur now.";
    else if (should_set_next_bundle(engine)) message_update = "Update will occur next time app moves to background.";
    else message_update = "Update will be downloaded and made available.";
    {
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        state->has_download_started_at = true;
        state->download_started_at_ms = cg_mono_ms();
        cg_plugin_unlock_state(engine);
    }
    background_task(engine, "begin", "Finish Download Tasks");
    update_job *job = cg_malloc(sizeof(update_job));
    job->update_url = update_url;
    update_url = NULL;
    job->planned = planned;
    job->message_update = message_update;
    if (!cg_engine_spawn_weak(engine, "update", update_main, job, update_job_drop)) {
        {
            cg_plugin_state *state = cg_plugin_lock_state(engine);
            state->has_download_started_at = false;
            state->auto_splashscreen_timed_out = false;
            cg_plugin_unlock_state(engine);
        }
        if (splash_shown) cg_ready_hide_splashscreen(engine);
        background_task(engine, "end", "Finish Download Tasks");
        status = "unavailable";
    }
done:
    free(update_url);
    cg_unlock(&engine->plugin.cycle);
    return status;
}

void cg_flow_end_update_cycle(cg_engine *engine, const cg_cycle_end *end) {
    cg_host *host = &engine->host;
    cg_flow_consume_on_launch_direct_update(engine, end->planned_direct_update);
    if (end->error) {
        cg_info(host, "endBackGroundTaskWithNotif error: true current: %s latestVersionName: %s",
                cg_bundle_info_version_name(end->current), end->latest_version);
        if (end->send_stats) {
            const char *version = end->stat_version ? end->stat_version : cg_bundle_info_version_name(end->current);
            cg_stats_send_stats(engine, "download_fail", version, NULL, NULL);
        }
        cj *payload = cj_objv("version", cj_str(end->latest_version), NULL);
        cg_host_emit(host, "downloadFailed", payload);
        cj_free(payload);
    }
    if (end->notify_no_need_update) cg_plugin_emit_bundle_event(engine, "noNeedUpdate", end->current);
    cg_plugin_state *state = cg_plugin_lock_state(engine);
    bool launch_released = state->has_cycle_download && state->cycle_download.launch_released;
    cg_plugin_unlock_state(engine);
    /* Already sent when a retrying scheduled download released the launch. */
    if (!launch_released) cg_ready_send_ready_to_js(engine, end->current, end->message);
    clear_update_cycle(engine);
    cg_info(host, "endBackGroundTaskWithNotif %s", end->message);
}

/* Emits `updateCheckResult` and logs it; *kind (static) and *message (malloc'd) out. */
static void notify_update_check_result(cg_engine *engine, const cj *response, const cg_bundle_info *current,
                                       const char **kind_out, char **message_out) {
    char *error = text_or_empty(response, "error");
    char *message = text(response, "message");
    if (!message) message = cg_strdup("server did not provide a message");
    int64_t status_code = 0;
    if (!cj_as_i64(cj_get(response, "statusCode"), &status_code)) status_code = 0;
    const char *kind = cg_policy_normalized_update_response_kind(cj_as_str(cj_get(response, "kind")));
    char *version = text(response, "version");
    if (!version || !*version) cg_replace(&version, cg_strdup(cg_bundle_info_version_name(current)));
    cj *payload = cj_objv("kind", cj_str(kind), "error", cj_str(error), "message", cj_str(message), "statusCode",
                          cj_i64(status_code), "version", cj_str_own(version), "bundle", cg_bundle_info_to_js(current),
                          NULL);
    cg_host_emit(&engine->host, "updateCheckResult", payload);
    cj_free(payload);
    if (strcmp(kind, "up_to_date") == 0)
        cg_info(&engine->host, "No new version available");
    else if (strcmp(kind, "blocked") == 0)
        cg_info(&engine->host, "Update check blocked with error: %s", error);
    else
        cg_error_log(&engine->host, "getLatest failed with error: %s, message: %s, statusCode: %lld", error, message,
                     (long long)status_code);
    free(error);
    if (kind_out) *kind_out = kind;
    if (message_out) *message_out = message;
    else free(message);
}

/* Valid session key (or no public key): encrypted bundles cannot be reused otherwise. */
static bool require_session_key_quiet(cg_engine *engine, const char *session_key) {
    char *public_key = CG_CONFIG_DUP(engine, public_key);
    bool ok = !*public_key || cg_crypto_is_valid_session_key(session_key);
    free(public_key);
    return ok;
}

static bool is_reusable(const cg_bundle_info *bundle) {
    return cg_bundle_info_is_downloaded(bundle) && !cg_bundle_info_is_downloading(bundle) &&
           !cg_bundle_info_is_deleted(bundle) && !cg_bundle_info_is_deleting(bundle) &&
           !cg_bundle_info_is_error(bundle);
}

static bool should_retry_download_for_existing_bundle(const cg_bundle_info *bundle, bool bundle_on_disk,
                                                      int incomplete_retry_count, bool integrity_blocked,
                                                      bool interrupted_download_failure, bool is_current_bundle,
                                                      bool is_queued_next) {
    (void)is_queued_next;
    if (incomplete_retry_count >= CG_MAX_INCOMPLETE_DOWNLOAD_RETRIES) return false;
    if (!bundle) return true;
    if (integrity_blocked && !(cg_bundle_info_is_error(bundle) && (!bundle_on_disk || interrupted_download_failure)))
        return false;
    if (cg_bundle_info_is_deleted(bundle) || cg_bundle_info_is_deleting(bundle) ||
        cg_bundle_info_is_downloading(bundle))
        return incomplete_retry_count < CG_MAX_INCOMPLETE_DOWNLOAD_RETRIES;
    if (cg_bundle_info_is_error(bundle)) {
        if (!bundle_on_disk) return incomplete_retry_count < CG_MAX_INCOMPLETE_DOWNLOAD_RETRIES;
        return interrupted_download_failure;
    }
    cg_bundle_status status = cg_bundle_info_status(bundle);
    if (status == CG_BUNDLE_SUCCESS) {
        if (is_current_bundle || bundle_on_disk) return false;
        return incomplete_retry_count < CG_MAX_INCOMPLETE_DOWNLOAD_RETRIES;
    }
    if (status == CG_BUNDLE_PENDING) {
        if (bundle_on_disk) return false;
        return true;
    }
    return false;
}

typedef enum {
    QN_QUEUED = 0,
    QN_PRESERVED_APP_QUEUE,
    QN_ALREADY_ACTIVE,
    QN_FAILED,
} queue_next_outcome;

static void update_to_builtin(cg_engine *engine, const cg_bundle_info *current, bool planned, uint64_t cycle_queue_gen);
static void install_downloaded(cg_engine *engine, const cg_bundle_info *next, const cg_bundle_info *current,
                               const char *latest_version, bool planned, uint64_t cycle_queue_gen);

static void decrement_incomplete_download_retry_count(cg_engine *engine, const char *version) {
    cg_store_refund_incomplete_retry(engine, version);
}

/* The download step of run_update_cycle (the `_ =>` arm). true with *next set; false when the
 * cycle already ended. */
static bool download_latest(cg_engine *engine, const cj *response, const char *url, const char *latest_version,
                            const char *session_key, bool planned, const cg_bundle_info *existing_in,
                            bool has_existing_in, bool retry_charged, cg_bundle_info *next) {
    cg_host *host = &engine->host;
    cg_flow_consume_on_launch_direct_update(engine, planned);
    {
        cg_cycle_download download = {.version = (char *)latest_version, .planned = planned};
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        cg_plugin_state_set_cycle_download(state, &download);
        cg_plugin_unlock_state(engine);
    }
    /* A scheduled download an earlier process started (killed mid-download) goes on where it
     * stopped instead of starting over. */
    cg_error error = CG_ERROR_INIT;
    cg_bundle_info result;
    int adopted = cg_scheduled_adopt_scheduled_download(engine, latest_version, &result, &error);
    bool ok;
    if (adopted >= 0) {
        ok = adopted == 1;
    } else {
        /* A job of this version may have finished since `existing` was read: stop any job
         * left, then decide from the record as it is now. */
        if (has_existing_in && cg_bundle_info_is_downloading(existing_in))
            cg_scheduled_cancel_version_download(engine, latest_version);
        cg_bundle_info existing;
        bool has_existing = cg_store_get_bundle_info_by_name(engine, latest_version, &existing);
        bool on_disk = has_existing && cg_store_bundle_exists(engine, existing.id);
        bool integrity_blocked = cg_store_is_integrity_blocked_version(engine, latest_version);
        if (has_existing && on_disk && is_reusable(&existing) && !integrity_blocked &&
            require_session_key_quiet(engine, session_key)) {
            cg_info(host, "Latest bundle %s was downloaded by its scheduled download", existing.id);
            cg_bundle_info_copy(&result, &existing);
            ok = true;
        } else if (!cg_download_require_encryption_compiled(engine, &error) ||
                   !cg_download_require_session_key(engine, session_key, latest_version, &error)) {
            /* Do not clear `next` or delete an existing bundle when pre-download gates reject. */
            ok = false;
        } else {
            if (has_existing) {
                cg_info(host,
                        "Latest bundle already exists in incomplete state (%s) and will be deleted, download will "
                        "overwrite it.",
                        cg_bundle_status_str(cg_bundle_info_status(&existing)));
                (void)cg_store_clear_next_bundle_if_matches(engine, existing.id);
                cg_store_delete_bundle(engine, existing.id, true, true);
            }
            cg_download_request request;
            cg_download_request_init(&request);
            cg_replace(&request.url, cg_strdup(url));
            cg_replace(&request.version, cg_strdup(latest_version));
            cg_replace(&request.session_key, cg_strdup(session_key));
            cg_replace(&request.checksum, text_or_empty(response, "checksum"));
            const cj *manifest = cj_get(response, "manifest");
            request.manifest = (cj_is_arr(manifest) && cj_len(manifest) > 0) ? cj_clone(manifest) : NULL;
            request.link = text(response, "link");
            request.comment = text(response, "comment");
            request.emit_events = false;
            if (request.manifest) ok = cg_manifest_download_manifest(engine, &request, &result, &error);
            else ok = cg_download_download_zip(engine, &request, &result, &error);
            cg_download_request_clear(&request);
        }
        if (has_existing) cg_bundle_info_clear(&existing);
    }
    bool is_disk_space = !ok && cg_err_is(&error, "insufficient_disk_space");
    bool ios_disk_space = is_disk_space && cg_download_is_ios(engine);
    bool refund_disk_space = is_disk_space && (ios_disk_space || error.pre_request_refusal);
    if (retry_charged && !ok && (cg_err_is(&error, "download_detached") || refund_disk_space)) {
        decrement_incomplete_download_retry_count(engine, latest_version);
    }
    if (ok) {
        *next = result;
        return true;
    }
    if (cg_err_is(&error, "download_detached")) {
        /* Plugin released: the scheduled job records the bundle; the next update check installs
         * it. */
        cg_info(host, "%s", cg_or_empty(error.message));
        clear_update_cycle(engine);
        cg_err_clear(&error);
        return false;
    }
    cg_error_log(host, "Error downloading file %s", cg_or_empty(error.message));
    const char *message = "Error downloading file";
    bool send_stats = true;
    if (cg_err_is(&error, "session_key_required")) message = "Session key required when public key is present";
    else if (cg_err_is(&error, "checksum_required")) message = "Checksum required";
    else if (cg_err_is(&error, "checksum_fail") || cg_err_is(&error, "missing_ciphertext_checksum"))
        message = "Error checksum";
    else if (cg_err_is(&error, "encryption_not_enabled")) message = cg_or_empty(error.message);
    else if (cg_err_is(&error, "https_only") || cg_err_is(&error, "version_below_native") || ios_disk_space) {
        message = cg_or_empty(error.message);
        send_stats = false;
    }
    cg_bundle_info current;
    current_bundle(engine, &current);
    cg_cycle_end end = cg_flow_cycle_end(message, latest_version, &current, true, planned);
    end.stat_version = latest_version;
    end.send_stats = send_stats;
    cg_flow_end_update_cycle(engine, &end);
    cg_err_clear(&error);
    cg_bundle_info_clear(&current);
    return false;
}

static void run_update_cycle(cg_engine *engine, const char *update_url, bool planned, const char *message_update) {
    cg_host *host = &engine->host;
    if (cg_plugin_block_for_preview(engine)) {
        clear_update_cycle(engine);
        return;
    }
    uint64_t cycle_queue_gen = atomic_load(&engine->plugin.next_bundle_generation);
    cg_info(host, "Check for update via %s", update_url);
    cj *response = cg_backend_get_latest(engine, update_url, NULL, NULL);
    if (cg_plugin_block_for_preview(engine)) {
        clear_update_cycle(engine);
        cj_free(response);
        return;
    }
    cg_bundle_info current;
    current_bundle(engine, &current);
    if (cj_has(response, "error") || cj_has(response, "kind")) {
        const char *kind;
        char *message;
        notify_update_check_result(engine, response, &current, &kind, &message);
        char *latest = text_or_empty(response, "version");
        cg_flow_notify_breaking_events_if_needed(engine, response, latest);
        bool failed = strcmp(kind, "failed") == 0;
        const char *latest_version = *latest ? latest : cg_bundle_info_version_name(&current);
        if (failed) {
            /* Failed update checks report update_check_error (not download_fail). */
            char *err_code = text_or_empty(response, "error");
            int64_t status_code = 0;
            cj_as_i64(cj_get(response, "statusCode"), &status_code);
            cj *meta = cj_objv("error", cj_str(*err_code ? err_code : "unknown"), NULL);
            if (status_code > 0) cj_set(meta, "status_code", cj_str_own(cg_fmt("%lld", (long long)status_code)));
            cg_stats_send_stats(engine, "update_check_error", cg_bundle_info_version_name(&current), NULL, meta);
            cj_free(meta);
            free(err_code);
        }
        cg_cycle_end end = cg_flow_cycle_end(message, latest_version, &current, failed, planned);
        end.send_stats = false;
        cg_flow_end_update_cycle(engine, &end);
        free(latest);
        free(message);
        cg_bundle_info_clear(&current);
        cj_free(response);
        return;
    }
    cg_error cleanup_error = CG_ERROR_INIT;
    if (!cg_plugin_wait_for_cleanup(engine, &cleanup_error)) {
        cg_error_log(host, "Cleanup still running, skipping download: %s", cg_or_empty(cleanup_error.message));
        cg_err_clear(&cleanup_error);
        cg_cycle_end end =
            cg_flow_cycle_end("Error in update check", cg_bundle_info_version_name(&current), &current, true, planned);
        cg_flow_end_update_cycle(engine, &end);
        cg_bundle_info_clear(&current);
        cj_free(response);
        return;
    }
    cg_bundle_info_clear(&current);
    current_bundle(engine, &current);
    if (cj_str_has_nul(cj_get(response, "version"))) {
        cg_error_log(host, "Invalid bundle version");
        cg_cycle_end end = cg_flow_cycle_end("Invalid bundle version", "", &current, true, planned);
        cg_flow_end_update_cycle(engine, &end);
        cg_bundle_info_clear(&current);
        cj_free(response);
        return;
    }
    char *latest_version = text_or_empty(response, "version");
    cg_flow_notify_breaking_events_if_needed(engine, response, latest_version);
    char *url = NULL, *session_key = NULL;
    cg_bundle_info existing;
    bool has_existing = false;

    if (strcmp(latest_version, CG_BUNDLE_ID_BUILTIN) == 0) {
        update_to_builtin(engine, &current, planned, cycle_queue_gen);
        goto done;
    }
    if (cj_str_has_nul(cj_get(response, "url"))) {
        cg_error_log(host, "Error no url or wrong format");
        cg_cycle_end end = cg_flow_cycle_end("Error no url or wrong format", latest_version, &current, true, planned);
        cg_flow_end_update_cycle(engine, &end);
        goto done;
    }
    url = text_or_empty(response, "url");
    const cj *manifest = cj_get(response, "manifest");
    bool has_manifest = cj_is_arr(manifest) && cj_len(manifest) > 0;
    if (!has_manifest && !is_http_url(url)) {
        cg_error_log(host, "Error no url or wrong format");
        cg_cycle_end end = cg_flow_cycle_end("Error no url or wrong format", latest_version, &current, true, planned);
        cg_flow_end_update_cycle(engine, &end);
        goto done;
    }
    if (!has_manifest && !cg_policy_https_only_allowed(url, CG_CONFIG_FLAG(engine, https_only))) {
        char *msg = cg_policy_https_only_message(url);
        cg_host_log(host, CG_ERROR, msg);
        cg_cycle_end end = cg_flow_cycle_end(msg, latest_version, &current, true, planned);
        end.send_stats = false;
        cg_flow_end_update_cycle(engine, &end);
        free(msg);
        goto done;
    }
    if (!*latest_version || strcmp(latest_version, cg_bundle_info_version_name(&current)) == 0) {
        cg_info(host, "No need to update, %s is the latest bundle.", current.id);
        cg_cycle_end end = cg_flow_cycle_end("No need to update", latest_version, &current, false, planned);
        cg_flow_end_update_cycle(engine, &end);
        goto done;
    }
    cg_error floor_err = CG_ERROR_INIT;
    if (!cg_store_require_version_not_below_builtin(engine, latest_version, &floor_err)) {
        cg_cycle_end end = cg_flow_cycle_end(cg_or_empty(floor_err.message), latest_version, &current, true, planned);
        end.send_stats = false;
        cg_flow_end_update_cycle(engine, &end);
        cg_err_clear(&floor_err);
        goto done;
    }
    /* A version that crashed the app natively twice in a row waits for another one. */
    cg_crash_guard_forget_native_steps_except(engine, latest_version);
    if (cg_crash_guard_native_step_failed(engine, latest_version)) {
        cg_error_log(host,
                     "Latest bundle %s crashed the app natively twice in a row: skipped until the server offers "
                     "another version",
                     latest_version);
        cg_cycle_end end = cg_flow_cycle_end("Latest version crashed the app natively. Aborting update.",
                                             latest_version, &current, true, planned);
        /* Reported once, when it was marked failed. */
        end.send_stats = false;
        cg_flow_end_update_cycle(engine, &end);
        goto done;
    }
    cg_info(host, "New bundle: %s found. Current is: %s. %s", latest_version, cg_bundle_info_version_name(&current),
            message_update);
    session_key = text_or_empty(response, "sessionKey");
    has_existing = cg_store_get_bundle_info_by_name(engine, latest_version, &existing);
    if (!has_existing) has_existing = cg_store_find_registry_bundle_by_version_name(engine, latest_version, &existing);
    bool existing_on_disk = has_existing && cg_store_bundle_exists(engine, existing.id);
    bool integrity_blocked = cg_store_is_integrity_blocked_version(engine, latest_version);
    bool existing_reusable = has_existing && existing_on_disk && is_reusable(&existing) && !integrity_blocked;
    int retry_count = cg_store_incomplete_retry_count(engine, latest_version);
    bool is_current = has_existing && strcmp(existing.id, current.id) == 0 &&
                      cg_bundle_info_status(&current) == CG_BUNDLE_SUCCESS;
    cg_bundle_info queued_next;
    bool has_queued_next = cg_store_next_bundle(engine, &queued_next);
    bool is_queued_next = has_existing && has_queued_next && strcmp(existing.id, queued_next.id) == 0;
    if (has_queued_next) cg_bundle_info_clear(&queued_next);
    bool existing_interrupted = has_existing && cg_store_is_interrupted_bundle(engine, existing.id);
    if (!existing_reusable && cg_download_is_downloading(engine, latest_version) &&
        !cg_scheduled_has_pending_job_for_version(engine, latest_version)) {
        cg_info(host, "Download of %s is already running in-process, waiting for it", latest_version);
        (void)cg_download_wait_for_in_process_version(engine, latest_version, CG_DOWNLOAD_STUCK_TIMEOUT_MS);
        if (atomic_load(&engine->downloads_detached)) {
            cg_info(host, "Engine detached while waiting for active download, aborting update cycle");
            clear_update_cycle(engine);
            goto done;
        }
        if (cg_plugin_block_for_preview(engine)) {
            clear_update_cycle(engine);
            goto done;
        }
        cg_bundle_info_clear(&current);
        current_bundle(engine, &current);
        cg_bundle_info refreshed;
        bool has_refreshed = cg_store_get_bundle_info_by_name(engine, latest_version, &refreshed);
        if (!has_refreshed)
            has_refreshed = cg_store_find_registry_bundle_by_version_name(engine, latest_version, &refreshed);
        bool refreshed_reusable = has_refreshed && cg_store_bundle_exists(engine, refreshed.id) &&
                                  is_reusable(&refreshed) &&
                                  !cg_store_is_integrity_blocked_version(engine, latest_version) &&
                                  require_session_key_quiet(engine, session_key);
        if (refreshed_reusable) {
            cg_info(host, "Latest bundle %s was downloaded by an active in-process download", refreshed.id);
            install_downloaded(engine, &refreshed, &current, latest_version, planned, cycle_queue_gen);
        } else {
            cg_cycle_end end = cg_flow_cycle_end("Active download did not produce a reusable bundle", latest_version,
                                                 &current, false, planned);
            cg_flow_end_update_cycle(engine, &end);
        }
        if (has_refreshed) cg_bundle_info_clear(&refreshed);
        goto done;
    }
    cg_bundle_info next;
    if (existing_reusable && require_session_key_quiet(engine, session_key)) {
        cg_info(host, "Latest bundle already exists and download is NOT required. %s", message_update);
        cg_bundle_info_copy(&next, &existing);
    } else if (has_existing &&
               !should_retry_download_for_existing_bundle(&existing, existing_on_disk, retry_count, integrity_blocked,
                                                          existing_interrupted, is_current, is_queued_next)) {
        if (cg_bundle_info_is_error(&existing) && existing_interrupted)
            cg_store_remove_capped_interrupted_bundle_files(engine, existing.id, latest_version);
        const char *abort_msg = cg_bundle_info_is_error(&existing)
                                    ? "Latest bundle already exists, and is in error state. Aborting update."
                                    : "Incomplete download retry limit reached. Aborting update.";
        cg_error_log(host, "%s", abort_msg);
        cg_cycle_end end = cg_flow_cycle_end(abort_msg, latest_version, &current, true, planned);
        cg_flow_end_update_cycle(engine, &end);
        goto done;
    } else if (!has_existing && retry_count >= CG_MAX_INCOMPLETE_DOWNLOAD_RETRIES) {
        const char *abort_msg = "Incomplete download retry limit reached. Aborting update.";
        cg_error_log(host, "%s", abort_msg);
        cg_cycle_end end = cg_flow_cycle_end(abort_msg, latest_version, &current, true, planned);
        cg_flow_end_update_cycle(engine, &end);
        goto done;
    } else {
        bool is_retry = has_existing && (cg_bundle_info_is_error(&existing) || cg_bundle_info_is_downloading(&existing) ||
                                         cg_bundle_info_is_deleted(&existing) || cg_bundle_info_is_deleting(&existing) ||
                                         !existing_on_disk);
        bool retry_charged = false;
        if (!cg_store_charge_incomplete_retry(engine, latest_version, is_retry, &retry_charged)) {
            const char *abort_msg = "Incomplete download retry limit reached. Aborting update.";
            cg_error_log(host, "%s", abort_msg);
            cg_cycle_end end = cg_flow_cycle_end(abort_msg, latest_version, &current, true, planned);
            cg_flow_end_update_cycle(engine, &end);
            goto done;
        }
        if (!download_latest(engine, response, url, latest_version, session_key, planned, &existing, has_existing,
                             retry_charged, &next)) {
            goto done;
        }
    }
    if (cg_bundle_info_is_error(&next)) {
        cg_error_log(host, "Latest bundle already exists and is in error state. Aborting update.");
        cg_cycle_end end = cg_flow_cycle_end("Latest version is in error state. Aborting update.", latest_version,
                                             &current, true, planned);
        cg_flow_end_update_cycle(engine, &end);
    } else if (cg_plugin_block_for_preview(engine)) {
        clear_update_cycle(engine);
    } else {
        install_downloaded(engine, &next, &current, latest_version, planned, cycle_queue_gen);
    }
    cg_bundle_info_clear(&next);

done:
    if (has_existing) cg_bundle_info_clear(&existing);
    free(session_key);
    free(url);
    free(latest_version);
    cg_bundle_info_clear(&current);
    cj_free(response);
}

void cg_flow_scheduled_download_waiting(cg_engine *engine, const char *version, bool waiting) {
    cg_plugin_state *state = cg_plugin_lock_state(engine);
    if (state->has_cycle_download && strcmp(state->cycle_download.version, version) == 0)
        state->cycle_download.waiting_scheduled = waiting;
    cg_plugin_unlock_state(engine);
}

void cg_flow_scheduled_download_retrying(cg_engine *engine, const char *version) {
    bool release = false;
    {
        cg_plugin_state *state = cg_plugin_lock_state(engine);
        bool timed_out = state->auto_splashscreen_timed_out;
        cg_cycle_download *download = state->has_cycle_download ? &state->cycle_download : NULL;
        if (download && strcmp(download->version, version) == 0 && download->planned && !download->launch_released &&
            !timed_out) {
            download->launch_released = true;
            release = true;
        }
        cg_plugin_unlock_state(engine);
    }
    if (release) {
        const char *message = "Direct update download is retrying, continuing launch on the current bundle";
        cg_warn(&engine->host, "%s", message);
        cg_bundle_info current;
        current_bundle(engine, &current);
        cg_ready_send_ready_to_js(engine, &current, message);
        cg_bundle_info_clear(&current);
    }
}

static queue_next_outcome queue_next_preserving_app(cg_engine *engine, const cg_bundle_info *bundle,
                                                    uint64_t expected_gen) {
    cg_set_next_outcome outcome = {0};
    char *preserved_id = NULL;
    cg_lock(&engine->plugin.next_bundle_lock);
    cg_storage_lock *sl = cg_engine_storage_lock(engine);
    cg_bundle_info live;
    cg_store_current_bundle_locked(engine, &live);
    bool same_current = strcmp(live.id, bundle->id) == 0;
    cg_bundle_info_clear(&live);
    if (same_current) {
        cg_engine_storage_unlock(sl);
        cg_unlock(&engine->plugin.next_bundle_lock);
        return QN_ALREADY_ACTIVE;
    }
    if (!cg_bundle_info_is_builtin(bundle)) {
        cg_bundle_info fresh;
        cg_store_get_bundle_info_locked(engine, bundle->id, &fresh);
        bool err = cg_bundle_info_is_error(&fresh);
        cg_bundle_info_clear(&fresh);
        if (err) {
            cg_engine_storage_unlock(sl);
            cg_unlock(&engine->plugin.next_bundle_lock);
            return QN_FAILED;
        }
    }
    if (atomic_load(&engine->plugin.next_bundle_generation) != expected_gen) {
        cg_bundle_info existing;
        if (cg_store_next_bundle_locked(engine, &existing)) {
            if (strcmp(existing.id, bundle->id) != 0) {
                cg_engine_config *cfg = cg_engine_config_snapshot(engine);
                bool above_floor = !cfg->builtin_minimum ||
                                   cg_policy_compare_numeric_core(cg_bundle_info_version_name(&existing),
                                                                  cfg->version_build) != CG_VERSION_BELOW;
                cg_config_release(cfg);
                bool installable = cg_bundle_info_is_builtin(&existing) ||
                                   (!cg_bundle_info_is_error(&existing) && !cg_bundle_info_is_deleted(&existing) &&
                                    !cg_bundle_info_is_deleting(&existing) &&
                                    cg_store_bundle_exists_locked(engine, existing.id) && above_floor);
                if (installable) {
                    preserved_id = cg_strdup(existing.id);
                    cg_bundle_info_clear(&existing);
                    cg_engine_storage_unlock(sl);
                    cg_unlock(&engine->plugin.next_bundle_lock);
                    cg_info(&engine->host, "Preserving app-selected next bundle %s over auto-update bundle %s",
                            preserved_id, bundle->id);
                    free(preserved_id);
                    return QN_PRESERVED_APP_QUEUE;
                }
            }
            cg_bundle_info_clear(&existing);
        }
    }
    cg_store_set_next_bundle_locked(engine, bundle->id, &outcome);
    cg_engine_storage_unlock(sl);
    cg_unlock(&engine->plugin.next_bundle_lock);
    if (cg_store_finish_set_next_bundle(engine, &outcome)) return QN_QUEUED;
    cg_error_log(&engine->host, "Failed to queue downloaded bundle as next: %s", bundle->id);
    return QN_FAILED;
}

static void update_to_builtin(cg_engine *engine, const cg_bundle_info *current, bool planned,
                              uint64_t cycle_queue_gen) {
    cg_host *host = &engine->host;
    cg_info(host, "Latest version is builtin");
    if (direct_update_allowed_now(engine, planned)) {
        if (cg_delay_has_delay_conditions(engine)) {
            cg_info(host, "Update delayed until delay conditions met");
            cg_bundle_info builtin;
            cg_store_get_bundle_info(engine, CG_BUNDLE_ID_BUILTIN, &builtin);
            (void)queue_next_preserving_app(engine, &builtin, cycle_queue_gen);
            cg_bundle_info_clear(&builtin);
            cg_cycle_end end = cg_flow_cycle_end("Update delayed until delay conditions met", CG_BUNDLE_ID_BUILTIN,
                                                 current, false, planned);
            cg_flow_end_update_cycle(engine, &end);
            return;
        }
        cg_info(host, "Direct update to builtin version");
        cg_ready_perform_reset(engine, false, false, false);
        cg_bundle_info after;
        current_bundle(engine, &after);
        cg_cycle_end end = cg_flow_cycle_end("Updated to builtin version", CG_BUNDLE_ID_BUILTIN, &after, false, planned);
        cg_flow_end_update_cycle(engine, &end);
        cg_bundle_info_clear(&after);
    } else if (should_set_next_bundle(engine)) {
        if (planned)
            cg_info(host,
                    "Direct update skipped because splashscreen timeout occurred. Update will be applied later.");
        cg_bundle_info builtin;
        cg_store_get_bundle_info(engine, CG_BUNDLE_ID_BUILTIN, &builtin);
        queue_next_outcome outcome = queue_next_preserving_app(engine, &builtin, cycle_queue_gen);
        cg_bundle_info_clear(&builtin);
        if (outcome == QN_QUEUED) {
            cg_info(host, "Setting next bundle to builtin");
            bool installed_now = install_if_already_backgrounded(engine);
            cg_bundle_info live;
            if (installed_now) current_bundle(engine, &live);
            else cg_bundle_info_copy(&live, current);
            cg_cycle_end end =
                cg_flow_cycle_end(installed_now ? "Updated to builtin version" : "Next update will be to builtin version",
                                  CG_BUNDLE_ID_BUILTIN, &live, false, planned);
            cg_flow_end_update_cycle(engine, &end);
            cg_bundle_info_clear(&live);
        } else if (outcome == QN_PRESERVED_APP_QUEUE) {
            cg_cycle_end end = cg_flow_cycle_end("update downloaded, preserving app next bundle", CG_BUNDLE_ID_BUILTIN,
                                                 current, false, planned);
            cg_flow_end_update_cycle(engine, &end);
        } else if (outcome == QN_ALREADY_ACTIVE) {
            cg_cycle_end end = cg_flow_cycle_end("No need to update", CG_BUNDLE_ID_BUILTIN, current, false, planned);
            cg_flow_end_update_cycle(engine, &end);
        } else {
            cg_cycle_end end = cg_flow_cycle_end("Update downloaded, but next bundle could not be queued",
                                                 CG_BUNDLE_ID_BUILTIN, current, true, planned);
            cg_flow_end_update_cycle(engine, &end);
        }
    } else {
        cg_info(host, "autoUpdate is set to onlyDownload, builtin version will not be set as next bundle");
        bool available = !cg_bundle_info_is_builtin(current);
        if (available) {
            cg_bundle_info builtin;
            cg_store_get_bundle_info(engine, CG_BUNDLE_ID_BUILTIN, &builtin);
            cg_plugin_emit_only_download_update_available(engine, &builtin);
            cg_bundle_info_clear(&builtin);
        }
        cg_cycle_end end = cg_flow_cycle_end("Latest version is builtin, autoUpdate onlyDownload",
                                             CG_BUNDLE_ID_BUILTIN, current, false, planned);
        end.notify_no_need_update = !available;
        cg_flow_end_update_cycle(engine, &end);
    }
}

static void install_downloaded(cg_engine *engine, const cg_bundle_info *next, const cg_bundle_info *current,
                               const char *latest_version, bool planned, uint64_t cycle_queue_gen) {
    cg_host *host = &engine->host;
    if (direct_update_allowed_now(engine, planned)) {
        if (cg_delay_has_delay_conditions(engine)) {
            cg_info(host, "Update delayed until delay conditions met");
            if (queue_next_preserving_app(engine, next, cycle_queue_gen) == QN_QUEUED)
                cg_plugin_emit_bundle_event(engine, "updateAvailable", next);
            cg_cycle_end end =
                cg_flow_cycle_end("Update delayed until delay conditions met", latest_version, current, false, planned);
            cg_flow_end_update_cycle(engine, &end);
            return;
        }
        cg_direct_apply_outcome apply_outcome = cg_ready_apply_downloaded_bundle(engine, next);
        if (apply_outcome == CG_DIRECT_APPLY_OK) {
            cg_plugin_emit_set_event(engine, next);
            cg_cycle_end end = cg_flow_cycle_end("update installed", latest_version, next, false, planned);
            cg_flow_end_update_cycle(engine, &end);
        } else if (apply_outcome == CG_DIRECT_APPLY_SUPERSEDED) {
            cg_bundle_info live;
            current_bundle(engine, &live);
            cg_cycle_end end = cg_flow_cycle_end("Direct update reload superseded by a newer bundle activation",
                                                 latest_version, &live, false, planned);
            cg_flow_end_update_cycle(engine, &end);
            cg_bundle_info_clear(&live);
        } else if (apply_outcome == CG_DIRECT_APPLY_WATCHDOG) {
            cg_bundle_info live;
            current_bundle(engine, &live);
            cg_cycle_end end = cg_flow_cycle_end("Direct update reload did not confirm in time",
                                                 latest_version, &live, false, planned);
            cg_flow_end_update_cycle(engine, &end);
            cg_bundle_info_clear(&live);
        } else {
            queue_next_outcome outcome = queue_next_preserving_app(engine, next, cycle_queue_gen);
            if (outcome == QN_QUEUED) {
                cg_plugin_emit_bundle_event(engine, "updateAvailable", next);
                cg_bundle_info live;
                current_bundle(engine, &live);
                cg_cycle_end end = cg_flow_cycle_end(
                    "Direct update reload failed, update will install next background", latest_version, &live, false,
                    planned);
                cg_flow_end_update_cycle(engine, &end);
                cg_bundle_info_clear(&live);
            } else if (outcome == QN_PRESERVED_APP_QUEUE || outcome == QN_ALREADY_ACTIVE) {
                cg_bundle_info live;
                current_bundle(engine, &live);
                cg_cycle_end end = cg_flow_cycle_end(
                    "Direct update reload failed, update will install next background", latest_version, &live, false,
                    planned);
                cg_flow_end_update_cycle(engine, &end);
                cg_bundle_info_clear(&live);
            } else {
                cg_cycle_end end = cg_flow_cycle_end(
                    "Direct update reload failed, and next bundle could not be queued", latest_version, current, true,
                    planned);
                cg_flow_end_update_cycle(engine, &end);
            }
        }
    } else if (should_set_next_bundle(engine)) {
        if (planned)
            cg_info(host, "Direct update skipped because splashscreen timeout occurred. Update will install on next "
                          "app background.");
        queue_next_outcome outcome = queue_next_preserving_app(engine, next, cycle_queue_gen);
        if (outcome == QN_QUEUED) {
            cg_plugin_emit_bundle_event(engine, "updateAvailable", next);
            bool installed_now = install_if_already_backgrounded(engine);
            cg_bundle_info live;
            if (installed_now) current_bundle(engine, &live);
            else cg_bundle_info_copy(&live, current);
            cg_cycle_end end = cg_flow_cycle_end(
                installed_now ? "update installed" : "update downloaded, will install next background", latest_version,
                &live, false, planned);
            cg_flow_end_update_cycle(engine, &end);
            cg_bundle_info_clear(&live);
        } else if (outcome == QN_PRESERVED_APP_QUEUE) {
            cg_plugin_emit_bundle_event(engine, "updateAvailable", next);
            cg_cycle_end end = cg_flow_cycle_end("update downloaded, preserving app next bundle", latest_version,
                                                 current, false, planned);
            cg_flow_end_update_cycle(engine, &end);
        } else if (outcome == QN_ALREADY_ACTIVE) {
            cg_cycle_end end = cg_flow_cycle_end("No need to update", latest_version, current, false, planned);
            cg_flow_end_update_cycle(engine, &end);
        } else {
            cg_cycle_end end = cg_flow_cycle_end("Update downloaded, but next bundle could not be queued",
                                                 latest_version, current, true, planned);
            cg_flow_end_update_cycle(engine, &end);
        }
    } else {
        cg_info(host, "autoUpdate is set to onlyDownload, downloaded update will not be set as next bundle");
        cg_plugin_emit_only_download_update_available(engine, next);
        cg_cycle_end end =
            cg_flow_cycle_end("update downloaded, autoUpdate onlyDownload", latest_version, current, false, planned);
        end.notify_no_need_update = false;
        cg_flow_end_update_cycle(engine, &end);
    }
}

/* ---------------------------------------------------------------- triggers */

const char *cg_flow_trigger_update_check(cg_engine *engine) {
    char *update_url = CG_CONFIG_DUP(engine, update_url);
    bool valid = is_http_url(update_url);
    free(update_url);
    if (!valid) {
        cg_error_log(&engine->host, "Error no url or wrong format");
        return "unavailable";
    }
    if (cg_plugin_block_for_preview(engine)) return "unavailable";
    if (!cg_plugin_is_auto_update_enabled(engine)) {
        cg_info(&engine->host, "Auto update is disabled, update check not triggered");
        return "unavailable";
    }
    return cg_flow_background_download(engine);
}

static void periodic_main(cg_engine_weak *weak, void *ctx) {
    int64_t period_ms = *(int64_t *)ctx;
    while (true) {
        cg_engine *engine = cg_engine_sleep_unless_dropped(weak, period_ms);
        if (!engine) return;
        cg_flow_periodic_tick(engine);
        cg_engine_release(engine);
    }
}

/* Periodic update check (`periodCheckDelay`), started once at load. */
static void start_periodic_check(cg_engine *engine) {
    cg_plugin_config config;
    cg_plugin_plugin_config(engine, &config);
    uint64_t period = config.period_check_delay_s;
    cg_plugin_config_clear(&config);
    if (period == 0 || !cg_plugin_is_auto_update_enabled(engine)) return;
    if (atomic_exchange(&engine->plugin.periodic_started, true)) return;
    int64_t ms = period > (uint64_t)(INT64_MAX / 1000) ? INT64_MAX : (int64_t)(period * 1000);
    if (ms <= 0) return;
    int64_t *period_ms = cg_malloc(sizeof(int64_t));
    *period_ms = ms;
    cg_engine_spawn_weak(engine, "periodic-check", periodic_main, period_ms, free);
}

void cg_flow_periodic_tick(cg_engine *engine) {
    if (cg_plugin_block_for_preview(engine) || !cg_plugin_is_auto_update_enabled(engine)) return;
    cj *response = cg_backend_get_latest(engine, NULL, NULL, NULL);
    if (cg_plugin_block_for_preview(engine)) {
        cj_free(response);
        return;
    }
    cg_bundle_info current;
    current_bundle(engine, &current);
    if (cj_has(response, "error") || cj_has(response, "kind")) {
        notify_update_check_result(engine, response, &current, NULL, NULL);
        char *latest = text_or_empty(response, "version");
        cg_flow_notify_breaking_events_if_needed(engine, response, latest);
        free(latest);
    } else if (cj_str_has_nul(cj_get(response, "version")) || cj_str_has_nul(cj_get(response, "url"))) {
        cg_error_log(&engine->host, "Invalid bundle version");
    } else {
        char *version = text(response, "version");
        if (version && *version && strcmp(version, cg_bundle_info_version_name(&current)) != 0) {
            cg_info(&engine->host, "New version found: %s", version);
            cg_flow_background_download(engine);
        }
        free(version);
    }
    cg_bundle_info_clear(&current);
    cj_free(response);
}

void cg_flow_notify_breaking_events_if_needed(cg_engine *engine, const cj *response, const char *version) {
    bool breaking = false;
    if (!cj_as_bool(cj_get(response, "breaking"), &breaking)) breaking = false;
    const char *error = cj_as_str(cj_get(response, "error"));
    breaking = breaking || cg_eq(cj_as_str(cj_get(response, "message")), "store_update_required") ||
               (error && strncmp(error, "disable_auto_update", 19) == 0);
    if (!breaking) return;
    char *name;
    if (!version || !*version) {
        cg_bundle_info current;
        current_bundle(engine, &current);
        name = cg_strdup(cg_bundle_info_version_name(&current));
        cg_bundle_info_clear(&current);
    } else {
        name = cg_strdup(version);
    }
    cj *payload = cj_objv("version", cj_str(name), NULL);
    cg_host_emit(&engine->host, "breakingAvailable", payload);
    cj_free(payload);
    cj_free(cg_host_hook(&engine->host, CG_HOOK_NATIVE_UPDATE_PROMPT, response));
    free(name);
}

/* Android HeadlessUpdateWorker engine op: in-process update check with all plugin gates. */
cj *cg_flow_headless_update_check(cg_engine *engine, const cj *input, cg_error *err) {
    const cj *config_in = cj_get(input, "config");
    const cj *native_in = cj_get(input, "native");
    bool apply_current = cj_get_bool(input, "applyCurrent", true);
    cj empty = {.type = CJ_OBJECT};
    const cj *object = cj_is_obj(config_in) ? config_in : &empty;
    cg_plugin_config plugin_cfg;
    cg_plugin_config_from_json(config_in, native_in, NULL, &plugin_cfg);

    cj *runtime = cj_obj();
    char *app_id = text(object, "appId");
    if (app_id && *app_id) cj_set(runtime, "appId", cj_str(app_id));
    free(app_id);
    cj *update_url_val = url_setting(engine, &plugin_cfg, object, CG_KEY_UPDATE_URL, "updateUrl", CG_DEFAULT_UPDATE_URL);
    cj *stats_url_val = url_setting(engine, &plugin_cfg, object, CG_KEY_STATS_URL, "statsUrl", CG_DEFAULT_STATS_URL);
    cj *channel_url_val =
        url_setting(engine, &plugin_cfg, object, CG_KEY_CHANNEL_URL, "channelUrl", CG_DEFAULT_CHANNEL_URL);
    char *update_url = cg_strdup(cg_or_empty(cj_as_str(update_url_val)));
    char *stats_url = cg_strdup(cg_or_empty(cj_as_str(stats_url_val)));
    char *channel_url = cg_strdup(cg_or_empty(cj_as_str(channel_url_val)));
    cj_set(runtime, "updateUrl", update_url_val);
    cj_set(runtime, "statsUrl", stats_url_val);
    cj_set(runtime, "channelUrl", channel_url_val);
    cj_set(runtime, "publicKey", cj_str_own(text_or_empty(object, "publicKey")));
    cj_set(runtime, "httpsOnly", cj_bool(plugin_cfg.https_only));
    cj_set(runtime, "builtinMinimum", cj_bool(plugin_cfg.builtin_minimum));
    cj_set(runtime, "http3", cj_bool(plugin_cfg.http3));
    cj_set(runtime, "encryptionCompiled", cj_bool(plugin_cfg.encryption_compiled));
    cj_set(runtime, "allowHttpsToHttpRedirect",
           cj_bool(cg_plugin_object_bool(object, "allowHttpsToHttpRedirect", false)));
    int64_t response_timeout = cg_plugin_object_i64(object, "responseTimeout", 20);
    cj_set(runtime, "timeoutMs", cj_u64(cg_config_response_timeout_to_ms(response_timeout)));
    char *version_build = CG_CONFIG_DUP(engine, version_build);
    if (*plugin_cfg.native_version && !*version_build) cj_set(runtime, "versionBuild", cj_str(plugin_cfg.native_version));
    free(version_build);
    char *persisted_channel = cg_plugin_kv_text(engine, CG_KEY_DEFAULT_CHANNEL);
    if (persisted_channel && *persisted_channel) cj_set(runtime, "defaultChannel", cj_str(persisted_channel));
    else if (*plugin_cfg.default_channel) cj_set(runtime, "defaultChannel", cj_str(plugin_cfg.default_channel));
    free(persisted_channel);
    if (plugin_cfg.persist_custom_id) {
        char *custom_id = cg_plugin_kv_text(engine, CG_KEY_CUSTOM_ID);
        if (custom_id && *custom_id) cj_set(runtime, "customId", cj_str(custom_id));
        free(custom_id);
    }
    bool configured = cg_engine_configure(engine, runtime, err);
    cj_free(runtime);
    if (!configured) {
        free(update_url);
        free(stats_url);
        free(channel_url);
        cg_plugin_config_clear(&plugin_cfg);
        return NULL;
    }
    cg_stats_restore_pending_stats_for_headless(engine);

    cj *out = NULL;
    bool preview_flag = false;
    if (!cg_plugin_kv_flag(engine, CG_KEY_PREVIEW_SESSION, &preview_flag)) preview_flag = false;

    if (plugin_cfg.server_url_configured || !cg_plugin_config_auto_update_enabled(&plugin_cfg)) {
        out = cj_objv("status", cj_str("skipped"), "reason", cj_str("auto_update_disabled"), NULL);
        goto cleanup;
    }
    if (preview_flag && plugin_cfg.allow_preview) {
        out = cj_objv("status", cj_str("skipped"), "reason", cj_str("preview_session"), NULL);
        goto cleanup;
    }
    if (!is_http_url(update_url)) {
        out = cj_objv("status", cj_str("skipped"), "reason", cj_str("invalid_update_url"), NULL);
        goto cleanup;
    }
    if (!cg_policy_https_only_allowed(update_url, CG_CONFIG_FLAG(engine, https_only))) {
        char *msg = cg_policy_https_only_message(update_url);
        cg_host_log(&engine->host, CG_ERROR, msg);
        out = cj_objv("status", cj_str("failed"), "error", cj_str("https_only"), "message", cj_str_own(msg), NULL);
        goto cleanup;
    }
    {
        char *stored_native = cg_store_stored_native_build_version(engine);
        bool mismatch = *stored_native && *plugin_cfg.native_build && strcmp(stored_native, plugin_cfg.native_build) != 0;
        free(stored_native);
        if (mismatch) {
            out = cj_objv("status", cj_str("native_update_pending"), NULL);
            goto cleanup;
        }
    }

    cj *response = cg_backend_get_latest(engine, update_url, NULL, NULL);
    cg_bundle_info current;
    current_bundle(engine, &current);
    if (cj_has(response, "error") || cj_has(response, "kind")) {
        const char *kind = cg_policy_normalized_update_response_kind(cj_as_str(cj_get(response, "kind")));
        if (strcmp(kind, "failed") == 0) {
            char *error_code = text_or_empty(response, "error");
            const char *code_str = *error_code ? error_code : "unknown";
            int64_t status_code = 0;
            cj_as_i64(cj_get(response, "statusCode"), &status_code);
            cj *meta = cj_objv("error", cj_str(code_str), NULL);
            if (status_code > 0) cj_set(meta, "status_code", cj_str_own(cg_fmt("%lld", (long long)status_code)));
            cg_stats_send_stats(engine, "update_check_error", cg_bundle_info_version_name(&current), "", meta);
            cj_free(meta);
            cg_stats_flush_stats(engine);
            out = cj_objv("status", cj_str("failed"), "error", cj_str(code_str), NULL);
            free(error_code);
        } else {
            out = cj_objv("status", cj_str("up_to_date"), NULL);
        }
        cg_bundle_info_clear(&current);
        cj_free(response);
        goto cleanup;
    }

    if (cj_str_has_nul(cj_get(response, "version"))) {
        cg_error_log(&engine->host, "Invalid bundle version");
        out = cj_objv("status", cj_str("failed"), "error", cj_str("invalid_version"), "message",
                      cj_str("Invalid bundle version"), NULL);
        cg_bundle_info_clear(&current);
        cj_free(response);
        goto cleanup;
    }
    char *latest_version = text_or_empty(response, "version");
    if (!*latest_version || strcmp(latest_version, cg_bundle_info_version_name(&current)) == 0) {
        out = cj_objv("status", cj_str("up_to_date"), NULL);
        free(latest_version);
        cg_bundle_info_clear(&current);
        cj_free(response);
        goto cleanup;
    }
    bool set_next = cg_plugin_config_should_set_next_bundle(&plugin_cfg);
    if (strcmp(latest_version, CG_BUNDLE_ID_BUILTIN) == 0) {
        cj *hook_reply = cg_plugin_hook(engine, CG_HOOK_CAN_APPLY_HEADLESS, cj_obj());
        bool can_apply_now = cj_get_bool(hook_reply, "allowed", apply_current);
        cj_free(hook_reply);
        bool apply_now = can_apply_now && !cg_delay_has_delay_conditions(engine);
        if (apply_now && set_next) cg_store_reset(engine, false);
        else if (set_next) cg_store_set_next_bundle(engine, CG_BUNDLE_ID_BUILTIN);
        cg_stats_flush_stats(engine);
        out = cj_objv("status", cj_str("updated"), "version", cj_str(CG_BUNDLE_ID_BUILTIN), "applied",
                      cj_bool(apply_now && set_next), NULL);
        free(latest_version);
        cg_bundle_info_clear(&current);
        cj_free(response);
        goto cleanup;
    }

    cg_error gate = CG_ERROR_INIT;
    char *dl_url = NULL;
    char *session_key = NULL;
    char *checksum = NULL;
    if (cj_str_has_nul(cj_get(response, "url"))) {
        out = cj_objv("status", cj_str("failed"), "error", cj_str("invalid_url"), NULL);
        goto done_latest;
    }
    dl_url = text_or_empty(response, "url");
    session_key = text_or_empty(response, "sessionKey");
    checksum = text_or_empty(response, "checksum");
    const cj *manifest = cj_get(response, "manifest");
    bool has_manifest = cj_is_arr(manifest) && cj_len(manifest) > 0;
    if (!has_manifest && !is_http_url(dl_url)) {
        out = cj_objv("status", cj_str("failed"), "error", cj_str("invalid_url"), NULL);
        goto done_latest;
    }
    if (!has_manifest && !cg_policy_https_only_allowed(dl_url, CG_CONFIG_FLAG(engine, https_only))) {
        char *msg = cg_policy_https_only_message(dl_url);
        cg_host_log(&engine->host, CG_ERROR, msg);
        out = cj_objv("status", cj_str("failed"), "error", cj_str("https_only"), "message", cj_str_own(msg), NULL);
        goto done_latest;
    }
    if (!cg_store_require_version_not_below_builtin(engine, latest_version, &gate)) {
        cg_stats_flush_stats(engine);
        out = cj_objv("status", cj_str("failed"), "error", cj_str(cg_or_empty(gate.code)), "message",
                      cj_str(cg_or_empty(gate.message)), NULL);
        cg_err_clear(&gate);
        goto done_latest;
    }

    /* A version that crashed the app natively twice in a row waits for another one. */
    cg_crash_guard_forget_native_steps_except(engine, latest_version);
    if (cg_crash_guard_native_step_failed(engine, latest_version)) {
        cg_error_log(&engine->host,
                     "Latest bundle %s crashed the app natively twice in a row: skipped until the server offers "
                     "another version",
                     latest_version);
        out = cj_objv("status", cj_str("failed"), "error", cj_str("native_crash_blocked"), "message",
                      cj_str("Latest version crashed the app natively. Aborting update."), NULL);
        goto done_latest;
    }
    if (!cg_download_require_encryption_compiled(engine, &gate) ||
        !cg_download_require_session_key(engine, session_key, latest_version, &gate) ||
        (!has_manifest && !cg_download_require_checksum(engine, checksum, latest_version, &gate))) {
        cg_stats_flush_stats(engine);
        out = cj_objv("status", cj_str("failed"), "error", cj_str(cg_or_empty(gate.code)), "message",
                      cj_str(cg_or_empty(gate.message)), NULL);
        cg_err_clear(&gate);
        goto done_latest;
    }

    cg_bundle_info existing;
    bool has_existing = cg_store_get_bundle_info_by_name(engine, latest_version, &existing);
    if (!has_existing) has_existing = cg_store_find_registry_bundle_by_version_name(engine, latest_version, &existing);
    bool on_disk = has_existing && cg_store_bundle_exists(engine, existing.id);
    bool integrity_blocked = cg_store_is_integrity_blocked_version(engine, latest_version);
    bool reusable = has_existing && on_disk && is_reusable(&existing) && !integrity_blocked;
    cg_bundle_info next;
    bool have_next = false;
    if (reusable) {
        cg_bundle_info_copy(&next, &existing);
        have_next = true;
    } else {
        const char *existing_id = has_existing ? existing.id : "";
        bool live_download = cg_download_is_downloading(engine, latest_version) ||
                             cg_scheduled_has_pending_job_for_version(engine, latest_version);
        if (!live_download) {
            cj *live_reply = cg_plugin_hook(engine, CG_HOOK_HAS_LIVE_DOWNLOAD,
                                             cj_objv("version", cj_str(latest_version), "bundleId",
                                                     cj_str(existing_id), NULL));
            live_download = cj_get_bool(live_reply, "active", false);
            cj_free(live_reply);
        }
        if (live_download) {
            out = cj_objv("status", cj_str("skipped"), "reason", cj_str("download_in_progress"), NULL);
            if (has_existing) cg_bundle_info_clear(&existing);
            goto done_latest;
        }
        int retry_count = cg_store_incomplete_retry_count(engine, latest_version);
        bool interrupted = has_existing && cg_store_is_interrupted_bundle(engine, existing.id);
        bool is_current = has_existing && strcmp(existing.id, current.id) == 0 &&
                          cg_bundle_info_status(&current) == CG_BUNDLE_SUCCESS;
        cg_bundle_info queued_next;
        bool has_queued_next = cg_store_next_bundle(engine, &queued_next);
        bool is_queued_next = has_existing && has_queued_next && strcmp(existing.id, queued_next.id) == 0;
        if (has_queued_next) cg_bundle_info_clear(&queued_next);
        if (!should_retry_download_for_existing_bundle(has_existing ? &existing : NULL, on_disk, retry_count,
                                                       integrity_blocked, interrupted, is_current, is_queued_next)) {
            out = cj_objv("status", cj_str("failed"), "error", cj_str("retry_limit_reached"), "message",
                          cj_str("Incomplete download retry limit reached or bundle is blocked"), NULL);
            if (has_existing) cg_bundle_info_clear(&existing);
            goto done_latest;
        }
        bool retry_charged = false;
        if (!cg_store_charge_incomplete_retry(engine, latest_version, has_existing, &retry_charged)) {
            out = cj_objv("status", cj_str("failed"), "error", cj_str("retry_limit_reached"), "message",
                          cj_str("Incomplete download retry limit reached or bundle is blocked"), NULL);
            if (has_existing) cg_bundle_info_clear(&existing);
            goto done_latest;
        }
        if (has_existing) {
            (void)cg_store_clear_next_bundle_if_matches(engine, existing.id);
            cg_store_delete_bundle(engine, existing.id, true, true);
        }
        cg_download_request request = {0};
        request.url = cg_strdup(dl_url);
        request.version = cg_strdup(latest_version);
        request.session_key = cg_strdup(session_key);
        request.checksum = cg_strdup(checksum);
        request.manifest = has_manifest ? cj_clone(manifest) : NULL;
        request.link = text(response, "link");
        request.comment = text(response, "comment");
        request.emit_events = false;
        request.in_process = true;
        bool ok = request.manifest ? cg_manifest_download_manifest(engine, &request, &next, &gate)
                                   : cg_download_download_zip(engine, &request, &next, &gate);
        cg_download_request_clear(&request);
        if (!ok) {
            bool is_disk_space = cg_err_is(&gate, "insufficient_disk_space");
            bool ios_disk_space = is_disk_space && cg_download_is_ios(engine);
            bool refund_disk_space = is_disk_space && (ios_disk_space || gate.pre_request_refusal);
            if (retry_charged && refund_disk_space) {
                decrement_incomplete_download_retry_count(engine, latest_version);
            }
            if (!ios_disk_space) {
                cg_stats_send_stats(engine, "download_fail", latest_version, NULL, NULL);
            }
            cg_stats_flush_stats(engine);
            out = cj_objv("status", cj_str("failed"), "error", cj_str(cg_or_empty(gate.code)), "message",
                          cj_str(cg_or_empty(gate.message)), NULL);
            cg_err_clear(&gate);
            if (has_existing) cg_bundle_info_clear(&existing);
            goto done_latest;
        }
        have_next = true;
    }
    if (has_existing) cg_bundle_info_clear(&existing);
    if (have_next) {
        cj *hook_reply = cg_plugin_hook(engine, CG_HOOK_CAN_APPLY_HEADLESS, cj_obj());
        bool can_apply_now = cj_get_bool(hook_reply, "allowed", apply_current);
        cj_free(hook_reply);
        bool apply_now = can_apply_now && !cg_delay_has_delay_conditions(engine);
        bool applied = false;
        if (set_next) {
            if (apply_now) {
                if (cg_store_set_bundle(engine, next.id)) {
                    cg_store_set_next_bundle(engine, NULL);
                    applied = true;
                }
            } else {
                cg_store_set_next_bundle(engine, next.id);
            }
        }
        cg_stats_flush_stats(engine);
        out = cj_objv("status", cj_str("updated"), "version", cj_str(latest_version), "bundleId", cj_str(next.id),
                      "applied", cj_bool(applied), NULL);
        cg_bundle_info_clear(&next);
    }

done_latest:
    free(dl_url);
    free(session_key);
    free(checksum);
    free(latest_version);
    cg_bundle_info_clear(&current);
    cj_free(response);
cleanup:
    free(update_url);
    free(stats_url);
    free(channel_url);
    cg_plugin_config_clear(&plugin_cfg);
    return out;
}
