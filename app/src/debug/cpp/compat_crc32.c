// SPDX-License-Identifier: GPL-3.0-or-later
#include <stdio.h>
#include <zlib.h>
#include "compat_app.h"

int compat_run(const unsigned char *input, size_t size) {
    printf("%08lx\n", crc32_z(0, input, size));
    return 0;
}
