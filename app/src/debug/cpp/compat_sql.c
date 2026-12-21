// SPDX-License-Identifier: GPL-3.0-or-later
// A single in-memory SQL batch. No shell commands, file arguments, startup
// scripts, extension loading or persistent state between requests.
#include <stdio.h>
#include <string.h>
#include <sqlite3.h>
#include "compat_app.h"
#include "compat_notices.h"

static char output[APP_LIMIT];
static size_t used;

static int authorize(void *ctx, int action, const char *a, const char *b,
                     const char *db, const char *trigger) {
    (void)ctx; (void)a; (void)b; (void)db; (void)trigger;
    return action == SQLITE_ATTACH || action == SQLITE_DETACH || action == SQLITE_PRAGMA
        ? SQLITE_DENY : SQLITE_OK;
}

static int row(void *ctx, int count, char **values, char **names) {
    (void)ctx; (void)names;
    for (int i = 0; i < count; ++i) {
        const char *value = values[i] ? values[i] : "NULL";
        size_t size = strlen(value);
        if (size >= sizeof output - used) return 1;
        memcpy(output + used, value, size);
        used += size;
        output[used++] = i + 1 < count ? '|' : '\n';
    }
    return 0;
}

int compat_run(const unsigned char *data, size_t n) {
    const char *input = (const char *)data;
    if (!n || memchr(input, 0, n)) return 2;
    if (!strcmp(input, "--license")) {
        printf("SQLite %s · Public domain · https://www.sqlite.org/copyright.html\n"
               "musl 1.2.6 · Linux AArch64\n%s\n", sqlite3_libversion(), compat_notices);
        return 0;
    }
    sqlite3_hard_heap_limit64(8 * 1024 * 1024);
    sqlite3 *db = NULL;
    int rc = sqlite3_open(":memory:", &db);
    if (rc == SQLITE_OK) rc = sqlite3_db_config(db, SQLITE_DBCONFIG_DEFENSIVE, 1, NULL);
    if (rc == SQLITE_OK) rc = sqlite3_set_authorizer(db, authorize, NULL);
    if (rc == SQLITE_OK) rc = sqlite3_exec(db, input, row, NULL, NULL);
    if (rc == SQLITE_OK) {
        if (fwrite(output, 1, used, stdout) != used || fflush(stdout)) rc = SQLITE_IOERR;
    } else {
        printf("sql: %s\n", rc == SQLITE_ABORT ? "output exceeds 64 KiB" : sqlite3_errmsg(db));
    }
    sqlite3_close(db);
    return rc == SQLITE_OK ? 0 : 1;
}
