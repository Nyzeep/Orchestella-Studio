// SPDX-License-Identifier: GPL-3.0-or-later
// Validate and pretty-print a JSON document, including a gzip stream.
// User content is a bound value. It cannot supply a SQL expression.
#include <stdio.h>
#include <sqlite3.h>
#include "compat_gzstream.h"

static int format(sqlite3 *db, const unsigned char *input, size_t size) {
    static const char query[] =
        "SELECT CASE WHEN json_valid(?1) THEN json_pretty(?1,'  ') END";
    sqlite3_stmt *stmt = NULL;
    sqlite3_limit(db, SQLITE_LIMIT_LENGTH, APP_LIMIT);
    int rc = sqlite3_prepare_v2(db, query, -1, &stmt, NULL);
    if (rc == SQLITE_OK)
        rc = sqlite3_bind_text(stmt, 1, (const char *)input, (int)size, SQLITE_STATIC);
    if (rc == SQLITE_OK) rc = sqlite3_step(stmt);
    if (rc == SQLITE_ROW) {
        const unsigned char *text = sqlite3_column_text(stmt, 0);
        int n = sqlite3_column_bytes(stmt, 0);
        if (!text) rc = SQLITE_ERROR;
        else if (n >= (int)APP_LIMIT) rc = SQLITE_TOOBIG;
        else rc = fwrite(text, 1, n, stdout) == (size_t)n && fputc('\n', stdout) != EOF
            ? SQLITE_OK : SQLITE_IOERR;
    }
    sqlite3_finalize(stmt);
    return rc;
}

int compat_run(const unsigned char *input, size_t size) {
    static unsigned char plain[APP_LIMIT + 1];
    if (size >= 2 && input[0] == 0x1f && input[1] == 0x8b) {
        int n = gzip_decode(input, size, plain);
        if (n < 0) {
            puts(n == GZ_LIMIT ? "json: input exceeds 64 KiB" : "json: invalid gzip stream");
            return 1;
        }
        input = plain;
        size = (size_t)n;
    }
    sqlite3_hard_heap_limit64(8 * 1024 * 1024);
    sqlite3 *db = NULL;
    int rc = sqlite3_open(":memory:", &db);
    if (rc == SQLITE_OK) rc = compat_valid_text(input, size) ? format(db, input, size) : SQLITE_ERROR;
    sqlite3_close(db);
    if (rc == SQLITE_OK) return 0;
    puts(rc == SQLITE_TOOBIG ? "json: output exceeds 64 KiB" : "json: invalid document");
    return 1;
}
