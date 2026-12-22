// SPDX-License-Identifier: GPL-3.0-or-later
#include <stdio.h>
#include "compat_sqlfuncs.h"

int compat_run(const unsigned char *input, size_t size) {
#if defined(COMPAT_ENCODE) || defined(COMPAT_DECODE)
    static unsigned char out[APP_LIMIT + 1];
#ifdef COMPAT_ENCODE
    int n = compat_base64(input, size, out);
    const char *error = "base64: output exceeds 64 KiB";
#else
    int n = compat_unbase64(input, size, out);
    const char *error = "unbase64: invalid input";
#endif
    if (n < 0) {
        puts(error);
        return 1;
    }
    return fwrite(out, 1, (size_t)n, stdout) != (size_t)n;
#else
    unsigned char digest[32];
    compat_sha3(input, size, digest);
    for (size_t i = 0; i < sizeof digest; ++i) printf("%02x", (unsigned)digest[i]);
    return puts("") == EOF;
#endif
}
