/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/* Test-only archive operations (Rust testing.rs): extractZip, installExtracted, manifestSizeUrl. */

#include <stdlib.h>
#include <string.h>

#include "engine/archive.h"
#include "engine/backend.h"
#include "engine/brotli_stream.h"
#include "testing.h"

bool cg_testing_archive(const char *name, const cj *input, cj **result, cg_error *err);

/* req_str: NULL with invalid_input. */
static const char *req_str(const cj *input, const char *key, cg_error *err) {
    const cj *value = cj_get(input, key);
    if (!value || cj_is_null(value)) {
        cg_err_invalid_input(err, "`%s` is required", key);
        return NULL;
    }
    if (!cj_is_str(value)) {
        char *text = cj_print(value);
        cg_err_invalid_input(err, "`%s` must be a string, got %s", key, text);
        free(text);
        return NULL;
    }
    return cj_as_str(value);
}

static bool flag(const cj *input, const char *key) {
    bool value = false;
    return cj_as_bool(cj_get(input, key), &value) && value;
}

static bool opt_u64(const cj *input, const char *key, bool *present, uint64_t *out, cg_error *err) {
    *present = false;
    const cj *value = cj_get(input, key);
    if (!value || cj_is_null(value)) return true;
    if (!cj_as_u64(value, out)) {
        char *text = cj_print(value);
        cg_err_invalid_input(err, "`%s` must be an unsigned integer, got %s", key, text);
        free(text);
        return false;
    }
    *present = true;
    return true;
}

static bool always_cancelled(void *ctx) { return *(bool *)ctx; }

/* testing.rs extract_error: code = kind, message = the inner string. */
static const char *extract_code(cg_extract_kind kind) {
    switch (kind) {
    case CG_EXTRACT_WINDOWS_PATH: return "windows_path";
    case CG_EXTRACT_PATH_ESCAPE: return "path_escape";
    case CG_EXTRACT_DIRECTORY: return "directory";
    case CG_EXTRACT_INSUFFICIENT_DISK_SPACE: return "insufficient_disk_space";
    case CG_EXTRACT_CANCELLED: return "cancelled";
    default: return "failed";
    }
}

bool cg_testing_archive(const char *name, const cj *input, cj **result, cg_error *err) {
    if (strcmp(name, "extractZip") == 0) {
        bool cancelled = flag(input, "cancelled");
        const char *zip = req_str(input, "zip", err);
        const char *destination = zip ? req_str(input, "destination", err) : NULL;
        if (!destination) return true;
        bool has_max = false, has_free = false;
        uint64_t max_bytes = MAX_ZIP_TOTAL_UNCOMPRESSED_BYTES, free_bytes = 0;
        if (!opt_u64(input, "maxUncompressedBytes", &has_max, &max_bytes, err)) return true;
        if (!opt_u64(input, "freeSpaceOverride", &has_free, &free_bytes, err)) return true;
        if (!has_max) max_bytes = MAX_ZIP_TOTAL_UNCOMPRESSED_BYTES;
        cg_extract_error error = CG_EXTRACT_ERROR_INIT;
        if (cg_archive_extract_zip_with_budget(zip, destination, max_bytes, has_free, free_bytes, NULL,
                                               always_cancelled, &cancelled, &error)) {
            *result = cj_objv("error", cj_null(), NULL);
            return true;
        }
        const char *code = extract_code(error.kind);
        if (flag(input, "report")) {
            const char *stat = cg_extract_error_stat(&error);
            size_t message_len;
            char *text = cg_extract_error_message(&error, &message_len);
            cj *message = cj_strn(text, message_len);
            free(text);
            *result = cj_objv("error",
                              cj_objv("code", cj_str(code), "name", cj_strn(cg_or_empty(error.detail), error.detail_len),
                                      "stat", stat ? cj_str(stat) : cj_null(), "message", message, NULL),
                              NULL);
        } else {
            cg_err_set(err, code, "%s", cg_or_empty(error.detail));
        }
        cg_extract_error_clear(&error);
        return true;
    }
    if (strcmp(name, "decodeBrotli") == 0) {
        const char *source = req_str(input, "source", err);
        const char *target = source ? req_str(input, "target", err) : NULL;
        if (!target) return true;
        const cj *expected_val = cj_get(input, "expected");
        const char *expected = cj_is_str(expected_val) ? cj_as_str(expected_val) : NULL;
        bool has_max = false;
        uint64_t max_bytes = CG_MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES;
        if (!opt_u64(input, "maxBytes", &has_max, &max_bytes, err)) return true;
        if (!has_max) max_bytes = CG_MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES;
        char *hash = NULL;
        if (cg_brotli_decode_file_limited(source, target, expected, max_bytes, &hash, err)) {
            *result = cj_objv("hash", hash ? cj_str_own(hash) : cj_null(), NULL);
        } else {
            free(hash);
        }
        return true;
    }
    if (strcmp(name, "installExtracted") == 0) {
        const char *source = req_str(input, "source", err);
        const char *destination = source ? req_str(input, "destination", err) : NULL;
        if (destination && cg_archive_install_extracted(source, destination, err)) *result = cj_obj();
        return true;
    }
    if (strcmp(name, "manifestSizeUrl") == 0) {
        const char *url = req_str(input, "updateUrl", err);
        if (url) *result = cj_objv("url", cj_str_own(cg_backend_manifest_size_url(url)), NULL);
        return true;
    }
    return false;
}
