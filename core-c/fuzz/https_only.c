/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/* https_only: fuzzes httpsOnly URL validation, exact rejection message formatting,
 * and redirect scheme downgrade checks. */

#include <stdlib.h>
#include <string.h>

#include "net.h"
#include "policy.h"

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    char *url = strndup((const char *)data, size);
    if (!url) abort();

    bool is_https = cg_policy_is_https_url(url);
    if (cg_policy_https_only_allowed(url, true) != is_https) abort();
    if (!cg_policy_https_only_allowed(url, false)) abort();
    if (!is_https) {
        char *msg = cg_policy_https_only_message(url);
        if (!msg || strncmp(msg, "httpsOnly is enabled and ", 25) != 0) abort();
        free(msg);
    }
    (void)cg_net_redirect_allowed("https", url, false);
    (void)cg_net_redirect_allowed("https", url, true);

    free(url);
    return 0;
}
