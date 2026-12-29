/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

#include "policy.h"

#include <stdlib.h>
#include <string.h>

#include "net_url.h"
#include "rt/str.h"
#include "text.h"

int64_t cg_policy_normalized_period_check_delay_seconds(int64_t seconds) {
    if (seconds <= 0) return 0;
    return seconds > CG_MIN_PERIOD_CHECK_DELAY_SECONDS ? seconds : CG_MIN_PERIOD_CHECK_DELAY_SECONDS;
}

const char *cg_policy_normalized_auto_update_mode(const char *value) {
    if (!value) return CG_AUTO_UPDATE_BACKGROUND;
    if (strcmp(value, "false") == 0 || strcmp(value, CG_AUTO_UPDATE_OFF) == 0) return CG_AUTO_UPDATE_OFF;
    if (strcmp(value, CG_AUTO_UPDATE_INSTALL) == 0) return CG_AUTO_UPDATE_INSTALL;
    if (strcmp(value, CG_AUTO_UPDATE_LAUNCH) == 0) return CG_AUTO_UPDATE_LAUNCH;
    if (strcmp(value, CG_AUTO_UPDATE_ALWAYS) == 0) return CG_AUTO_UPDATE_ALWAYS;
    if (strcmp(value, CG_AUTO_UPDATE_ONLY_DOWNLOAD) == 0) return CG_AUTO_UPDATE_ONLY_DOWNLOAD;
    return CG_AUTO_UPDATE_BACKGROUND;
}

bool cg_policy_is_auto_update_mode_enabled(const char *mode) { return !cg_eq(mode, CG_AUTO_UPDATE_OFF); }

bool cg_policy_should_auto_update_mode_set_next_bundle(const char *mode) {
    return cg_policy_is_auto_update_mode_enabled(mode) && !cg_eq(mode, CG_AUTO_UPDATE_ONLY_DOWNLOAD);
}

const char *cg_policy_direct_update_mode_for_auto_update_mode(const char *mode) {
    if (cg_eq(mode, CG_AUTO_UPDATE_INSTALL)) return CG_AUTO_UPDATE_INSTALL;
    if (cg_eq(mode, CG_AUTO_UPDATE_LAUNCH)) return CG_AUTO_UPDATE_LAUNCH;
    if (cg_eq(mode, CG_AUTO_UPDATE_ALWAYS)) return CG_AUTO_UPDATE_ALWAYS;
    return CG_DIRECT_UPDATE_DISABLED;
}

const char *cg_policy_auto_update_mode_for_legacy_direct_update_mode(const char *direct_update_mode) {
    if (cg_eq(direct_update_mode, CG_AUTO_UPDATE_INSTALL)) return CG_AUTO_UPDATE_INSTALL;
    if (cg_eq(direct_update_mode, CG_AUTO_UPDATE_LAUNCH)) return CG_AUTO_UPDATE_LAUNCH;
    if (cg_eq(direct_update_mode, CG_AUTO_UPDATE_ALWAYS)) return CG_AUTO_UPDATE_ALWAYS;
    return CG_AUTO_UPDATE_BACKGROUND;
}

bool cg_policy_should_consume_on_launch_direct_update(const char *direct_update_mode, bool planned) {
    return planned && cg_eq(direct_update_mode, CG_AUTO_UPDATE_LAUNCH);
}

const char *cg_policy_normalized_update_response_kind(const char *kind) {
    if (cg_eq(kind, "up_to_date")) return "up_to_date";
    if (cg_eq(kind, "blocked")) return "blocked";
    return "failed";
}

const char *cg_policy_normalized_shake_menu_gesture(const char *value) {
    if (!value) return CG_SHAKE_GESTURE_SHAKE;
    size_t start, len;
    cg_trim_range(value, &start, &len);
    if (len == strlen(CG_SHAKE_GESTURE_THREE_FINGER_PINCH) &&
        memcmp(value + start, CG_SHAKE_GESTURE_THREE_FINGER_PINCH, len) == 0)
        return CG_SHAKE_GESTURE_THREE_FINGER_PINCH;
    return CG_SHAKE_GESTURE_SHAKE;
}

const char *cg_policy_stats_action_for_webview_error_type(const char *error_type) {
    static const char *const MAP[][2] = {
        {"unhandled_rejection", "webview_unhandled_rejection"},
        {"resource_error", "webview_resource_error"},
        {"security_policy_violation", "webview_security_policy_violation"},
        {"webview_unclean_restart", "webview_unclean_restart"},
        {"render_process_gone", "webview_render_process_gone"},
        {"web_content_process_terminated", "webview_content_process_terminated"},
        {"webview_dom_content_loaded", "webview_dom_content_loaded"},
        {"webview_page_loaded", "webview_page_loaded"},
    };
    for (size_t i = 0; i < sizeof(MAP) / sizeof(MAP[0]); i++)
        if (cg_eq(error_type, MAP[i][0])) return MAP[i][1];
    return "webview_javascript_error";
}

bool cg_policy_should_reset_for_foreign_bundle(const char *bundle_path, bool is_builtin, bool has_stored_bundle_info) {
    if (!bundle_path) return false;
    size_t start, len;
    cg_trim_range(bundle_path, &start, &len);
    if (len == 0) return false;
    return !is_builtin && !has_stored_bundle_info;
}

bool cg_policy_should_clear_persisted_default_channel(bool persist_default_channel_on_reinstall,
                                                      bool reset_when_update, bool native_build_version_changed,
                                                      bool restored_reinstall) {
    return !persist_default_channel_on_reinstall &&
           (restored_reinstall || (reset_when_update && native_build_version_changed));
}

int64_t cg_policy_manifest_max_concurrent_files(int64_t processor_count) {
    int64_t count = processor_count > 1 ? processor_count : 1;
    int64_t scaled = count > INT64_MAX / 8 ? INT64_MAX : count * 8;
    return scaled < 8 ? 8 : scaled > 32 ? 32 : scaled;
}

bool cg_policy_is_https_url(const char *url) {
    if (!url || !*url) return false;
    cg_url parsed;
    if (cg_url_parse(url, NULL, &parsed) != CG_URL_OK) return false;
    bool ok = cg_url_scheme_is(&parsed, "https") && parsed.host != CG_URL_HOST_NONE;
    cg_url_clear(&parsed);
    return ok;
}

bool cg_policy_https_only_allowed(const char *url, bool https_only) {
    return !https_only || cg_policy_is_https_url(url);
}

char *cg_policy_https_only_message(const char *url) {
    return cg_fmt("httpsOnly is enabled and %s is not https", cg_or_empty(url));
}

static bool is_ascii_digit(unsigned char c) { return c >= '0' && c <= '9'; }

/* Parses major, minor, patch as normalized decimal strings (no leading zeros, "0" if empty).
 * Caller frees the 3 strings in `parts`. */
static bool parse_numeric_core_parts(const char *version, char *parts[3]) {
    parts[0] = parts[1] = parts[2] = NULL;
    if (!version) return false;
    const char *plus = strchr(version, '+');
    size_t len = plus ? (size_t)(plus - version) : strlen(version);
    cg_buf compact = {0};
    for (size_t i = 0; i < len;) {
        uint32_t cp = 0;
        size_t step = cg_text_utf8_next(version + i, len - i, &cp);
        if (!cg_text_is_unicode_whitespace(cp)) cg_buf_put(&compact, version + i, step);
        i += step;
    }
    if (compact.len == 0 || !is_ascii_digit((unsigned char)compact.data[0])) {
        cg_buf_free(&compact);
        return false;
    }
    const char *dash = memchr(compact.data, '-', compact.len);
    size_t core_len = dash ? (size_t)(dash - compact.data) : compact.len;
    const char *p = compact.data;
    const char *end = compact.data + core_len;
    for (int i = 0; i < 3; i++) {
        if (p >= end) {
            parts[i] = cg_strdup("0");
            continue;
        }
        const char *dot = memchr(p, '.', (size_t)(end - p));
        const char *tok_end = dot ? dot : end;
        const char *dig = p;
        while (dig < tok_end && is_ascii_digit((unsigned char)*dig)) dig++;
        const char *nz = p;
        while (nz < dig && *nz == '0') nz++;
        parts[i] = nz < dig ? cg_strndup(nz, (size_t)(dig - nz)) : cg_strdup("0");
        p = dot ? dot + 1 : end;
    }
    cg_buf_free(&compact);
    return true;
}

cg_version_order cg_policy_compare_numeric_core(const char *bundle_version, const char *native_version) {
    char *a[3] = {NULL, NULL, NULL};
    char *b[3] = {NULL, NULL, NULL};
    if (!parse_numeric_core_parts(bundle_version, a) || !parse_numeric_core_parts(native_version, b)) {
        for (int i = 0; i < 3; i++) {
            free(a[i]);
            free(b[i]);
        }
        return CG_VERSION_UNPARSEABLE;
    }
    cg_version_order order = CG_VERSION_SAME;
    for (int i = 0; i < 3; i++) {
        size_t la = strlen(a[i]);
        size_t lb = strlen(b[i]);
        if (la != lb) {
            order = la < lb ? CG_VERSION_BELOW : CG_VERSION_ABOVE;
            break;
        }
        int cmp = memcmp(a[i], b[i], la);
        if (cmp != 0) {
            order = cmp < 0 ? CG_VERSION_BELOW : CG_VERSION_ABOVE;
            break;
        }
    }
    for (int i = 0; i < 3; i++) {
        free(a[i]);
        free(b[i]);
    }
    return order;
}

bool cg_policy_builtin_minimum_blocks(const char *bundle_version, const char *native_version, bool builtin_minimum,
                                      cg_version_order *order_out) {
    cg_version_order order = cg_policy_compare_numeric_core(bundle_version, native_version);
    if (order_out) *order_out = order;
    return builtin_minimum && order == CG_VERSION_BELOW;
}
