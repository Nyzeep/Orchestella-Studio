// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <stddef.h>

#define APP_LIMIT 65536u

// Exactly one bounded byte stream per isolated process. The extra trailing
// zero is for text consumers. Binary tools must use the explicit size.
int compat_run(const unsigned char *input, size_t size);

// SQLite can accept malformed UTF-8 in text values. Check the whole input
// before parsing CSV or passing a decompressed document to json_valid().
static inline int compat_valid_text(const unsigned char *text, size_t size) {
    for (size_t i = 0; i < size;) {
        unsigned c = text[i++];
        if (!c) return 0;
        if (c < 0x80) continue;
        if (c < 0xc2 || c > 0xf4) return 0;
        unsigned more = c < 0xe0 ? 1 : c < 0xf0 ? 2 : 3;
        if (more > size - i) return 0;
        if ((c == 0xe0 && text[i] < 0xa0) || (c == 0xed && text[i] > 0x9f) ||
            (c == 0xf0 && text[i] < 0x90) || (c == 0xf4 && text[i] > 0x8f)) return 0;
        while (more--) if ((text[i++] & 0xc0) != 0x80) return 0;
    }
    return 1;
}
