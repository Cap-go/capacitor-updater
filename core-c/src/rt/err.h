/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/* Core errors: a stable machine code (static string) and a log message (Rust CoreError). */
#ifndef CG_ERR_H
#define CG_ERR_H

#include <errno.h>
#include <stdbool.h>

#include "str.h"

/* On macOS arm64, `errno` lives in `struct _pthread` outside thread stack bounds; when a
 * detached worker writes `errno` and exits, TSan may not clear that shadow cell before
 * macOS recycles the `struct _pthread` for a new thread, causing a false-positive race.
 * Route `errno` reads/writes through out-of-line `no_sanitize("thread")` helpers under
 * Apple Clang TSan only so all real shared memory stays fully TSan-instrumented. */
#if defined(__APPLE__) && defined(__clang__) && defined(__has_feature)
#if __has_feature(thread_sanitizer)
#define CG_TSAN_APPLE_ERRNO 1
#endif
#endif
#ifdef CG_TSAN_APPLE_ERRNO
int cg_errno_get(void);
void cg_errno_set(int errnum);
#else
#define cg_errno_get() (errno)
#define cg_errno_set(errnum) ((void)(errno = (errnum)))
#endif

typedef struct {
    const char *code; /* NULL: no error */
    char *message;
    bool pre_request_refusal;
} cg_error;

#define CG_ERROR_INIT {0}

/* Sets the error (replacing a previous one). Always returns false (for `return cg_err_set(...)`). */
bool cg_err_set(cg_error *err, const char *code, const char *format, ...) CG_PRINTF(3, 4);
/* Takes ownership of message. */
bool cg_err_set_own(cg_error *err, const char *code, char *message);
bool cg_err_invalid_input(cg_error *err, const char *format, ...) CG_PRINTF(2, 3);
/* "io_error", "<context>: <strerror> (os error N)" (Rust std::io::Error display). */
bool cg_err_io(cg_error *err, const char *context, int errnum);
/* Rust io::Error display for errno. Caller frees. */
char *cg_io_message(int errnum);
bool cg_err_is(const cg_error *err, const char *code);
void cg_err_clear(cg_error *err);
/* Moves src into dst (dst cleared first); src is left empty. */
void cg_err_move(cg_error *dst, cg_error *src);
/* "code: message" (Rust Display), malloc'd. */
char *cg_err_display(const cg_error *err);

#ifdef __clang_analyzer__
/* The static analyzer reads one file at a time: tell it these always return false, so it does
 * not follow `return cg_err_set(...)` paths as successes. No effect on builds. */
#define cg_err_set(...) (cg_err_set(__VA_ARGS__), false)
#define cg_err_set_own(...) (cg_err_set_own(__VA_ARGS__), false)
#define cg_err_invalid_input(...) (cg_err_invalid_input(__VA_ARGS__), false)
#define cg_err_io(...) (cg_err_io(__VA_ARGS__), false)
#endif

#endif
