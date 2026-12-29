/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/* version_floor: fuzzes numeric-core version floor comparison with arbitrary UTF-8,
 * Unicode White_Space, non-ASCII digits, +build, -prerelease, and huge numbers. */

#include <stdlib.h>
#include <string.h>

#include "policy.h"

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    size_t split = size / 2;
    for (size_t i = 0; i < size; i++) {
        if (data[i] == 0) {
            split = i;
            break;
        }
    }
    char *bundle = strndup((const char *)data, split);
    char *native = split < size ? strndup((const char *)data + split + (data[split] == 0 ? 1 : 0),
                                          size - split - (data[split] == 0 ? 1 : 0))
                                : strdup("");
    if (!bundle || !native) abort();

    cg_version_order order = cg_policy_compare_numeric_core(bundle, native);
    cg_version_order rev = cg_policy_compare_numeric_core(native, bundle);
    if ((order == CG_VERSION_BELOW && rev != CG_VERSION_ABOVE) ||
        (order == CG_VERSION_ABOVE && rev != CG_VERSION_BELOW) ||
        (order == CG_VERSION_SAME && rev != CG_VERSION_SAME) ||
        (order == CG_VERSION_UNPARSEABLE && rev != CG_VERSION_UNPARSEABLE)) {
        abort();
    }
    bool blocked = cg_policy_builtin_minimum_blocks(bundle, native, true, NULL);
    if (blocked != (order == CG_VERSION_BELOW)) abort();
    if (cg_policy_builtin_minimum_blocks(bundle, native, false, NULL)) abort();

    free(bundle);
    free(native);
    return 0;
}
