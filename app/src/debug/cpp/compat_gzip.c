// SPDX-License-Identifier: GPL-3.0-or-later
#include <stdio.h>
#include "compat_gzstream.h"

int compat_run(const unsigned char *input, size_t size) {
    static unsigned char output[APP_LIMIT + 1];
#ifdef COMPAT_DECOMPRESS
    int n = gzip_decode(input, size, output);
    const char *name = "gunzip";
#else
    int n = gzip_encode(input, size, output);
    const char *name = "gzip";
#endif
    if (n < 0) {
        printf("%s: %s\n", name, n == GZ_LIMIT ? "output exceeds 64 KiB" : "invalid gzip stream");
        return 1;
    }
    return fwrite(output, 1, n, stdout) == (size_t)n ? 0 : 1;
}
