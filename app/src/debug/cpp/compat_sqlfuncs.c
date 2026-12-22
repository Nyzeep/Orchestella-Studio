// SPDX-License-Identifier: GPL-3.0-or-later
// Built-in functions from SQLite's pinned public-domain CLI amalgamation.
// No extension filename, dynamic entry-point lookup or nested sha3_query().
#include <sqlite3ext.h>
#include "compat_sqlfuncs.h"

typedef unsigned char u8;
typedef sqlite3_uint64 u64;
#include "shathree.inc"
#include "decimal.inc"
#include "base64.inc"
#include "regexp.inc"
#include "series.inc"

int compat_sql_functions(sqlite3 *db) {
    int rc = sqlite3_base64_init(db, NULL, NULL);
    if (rc == SQLITE_OK) rc = sqlite3_regexp_init(db, NULL, NULL);
    if (rc == SQLITE_OK) rc = sqlite3_series_init(db, NULL, NULL);
    if (rc == SQLITE_OK) rc = sqlite3_decimal_init(db, NULL, NULL);
    if (rc == SQLITE_OK) rc = sqlite3_create_function(db, "sha3", 1,
        SQLITE_UTF8 | SQLITE_DETERMINISTIC | SQLITE_INNOCUOUS, NULL, sha3Func, NULL, NULL);
    return rc;
}

void compat_sha3(const unsigned char *input, size_t size, unsigned char digest[32]) {
    SHA3Context ctx;
    SHA3Init(&ctx, 256);
    SHA3Update(&ctx, input, (unsigned)size);
    memcpy(digest, SHA3Final(&ctx), 32);
}

int compat_base64(const unsigned char *input, size_t size, unsigned char out[APP_LIMIT + 1]) {
    size_t digits = 4 * ((size + 2) / 3);
    if (digits + (digits + B64_DARK_MAX - 1) / B64_DARK_MAX > APP_LIMIT) return -1;
    return (int)(toBase64((u8 *)input, (int)size, (char *)out) - (char *)out);
}

int compat_unbase64(const unsigned char *input, size_t size, unsigned char out[APP_LIMIT + 1]) {
    // SQLite's SQL function is intentionally forgiving. File conversion
    // requires complete quads, canonical padding and no discarded garbage.
    unsigned digits = 0, pad = 0, last = 0;
    for (size_t i = 0; i < size; ++i) {
        if (input[i] >= 128) return -1;
        unsigned value = b64DigitValues[input[i]];
        if (IS_BX_WS(value)) continue;
        if (IS_BX_PAD(value)) {
            if (++pad > 2) return -1;
        } else {
            if (pad || !IS_BX_DIGIT(value)) return -1;
            last = value;
            ++digits;
        }
    }
    if ((digits + pad) % 4 || (pad == 1 && (last & 3)) || (pad == 2 && (last & 15))) return -1;
    return (int)(fromBase64((char *)input, (int)size, out) - out);
}
