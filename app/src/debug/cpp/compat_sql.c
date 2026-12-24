// SPDX-License-Identifier: GPL-3.0-or-later
// A single in-memory SQL batch. No shell commands, file arguments, startup
// scripts, extension loading or persistent state between requests.
#include <stdio.h>
#include <string.h>
#include <sqlite3.h>
#include "compat_sqlfuncs.h"
#ifdef COMPAT_CSV
#include "compat_csv.h"
#endif
#ifndef COMPAT_QUERY
#include "compat_notices.h"
#endif

static char output[APP_LIMIT];
static size_t used;

static int authorize(void *ctx, int action, const char *a, const char *b,
                     const char *db, const char *trigger) {
    (void)ctx; (void)a; (void)b; (void)db; (void)trigger;
    return action == SQLITE_ATTACH || action == SQLITE_DETACH || action == SQLITE_PRAGMA
        ? SQLITE_DENY : SQLITE_OK;
}

static int column(const char *value, size_t size, int last) {
    if (size >= sizeof output - used || memchr(value, 0, size)) return 1;
    memcpy(output + used, value, size);
    used += size;
    output[used++] = last ? '\n' : '|';
    return 0;
}

#ifdef COMPAT_QUERY
static int query(sqlite3 *db, const char *sql, const char *text, int length) {
    sqlite3_stmt *stmt = NULL;
    const char *tail = NULL;
    int rc = sqlite3_prepare_v2(db, sql, -1, &stmt, &tail);
    if (rc == SQLITE_OK) {
        while (*tail == ' ' || *tail == '\t') ++tail;
        if (!stmt || *tail || !sqlite3_stmt_readonly(stmt) || !sqlite3_column_count(stmt) ||
            sqlite3_bind_parameter_count(stmt) != (text ? 1 : 0)) rc = SQLITE_MISUSE;
    }
    if (rc == SQLITE_OK && text) rc = sqlite3_bind_text(stmt, 1, text, length, SQLITE_STATIC);
    if (rc == SQLITE_OK) {
        int count = sqlite3_column_count(stmt);
        while ((rc = sqlite3_step(stmt)) == SQLITE_ROW) {
            for (int i = 0; i < count; ++i) {
                int empty = sqlite3_column_type(stmt, i) == SQLITE_NULL;
                const char *v = empty ? "NULL" : (const char *)sqlite3_column_text(stmt, i);
                if (!v) { rc = SQLITE_NOMEM; break; }
                if (column(v, empty ? 4 : (size_t)sqlite3_column_bytes(stmt, i), i + 1 == count)) {
                    rc = SQLITE_ABORT;
                    break;
                }
            }
            if (rc != SQLITE_ROW) break;
        }
    }
    sqlite3_finalize(stmt);
    return rc == SQLITE_DONE ? SQLITE_OK : rc;
}
#else
static int row(void *ctx, int count, char **values, char **names) {
    (void)ctx; (void)names;
    for (int i = 0; i < count; ++i) {
        const char *value = values[i] ? values[i] : "NULL";
        if (column(value, strlen(value), i + 1 == count)) return 1;
    }
    return 0;
}
#endif

int compat_run(const unsigned char *data, size_t n) {
    const char *input = (const char *)data;
#ifdef COMPAT_QUERY
    const char *separator = memchr(input, 0, n);
    if (!separator || separator == input || separator - input > 4096) return 2;
    const char *text = separator + 1;
    size_t length = n - (size_t)(text - input);
    if (length > APP_LIMIT || !compat_valid_text(data, (size_t)(separator - input)) ||
        !compat_valid_text((const unsigned char *)text, length)) return 2;
#else
    if (!n || memchr(input, 0, n)) return 2;
    if (!strcmp(input, "--license")) {
        printf("SQLite %s · Public domain · https://www.sqlite.org/copyright.html\n"
               "SQLite ext/misc · base64, shathree, decimal, regexp, series · Public domain\n"
               "musl 1.2.6 · Linux AArch64\n%s\n", sqlite3_libversion(), compat_notices);
        return 0;
    }
#endif
    sqlite3_hard_heap_limit64(8 * 1024 * 1024);
    sqlite3 *db = NULL;
    int rc = sqlite3_open(":memory:", &db);
    if (rc == SQLITE_OK) rc = sqlite3_db_config(db, SQLITE_DBCONFIG_DEFENSIVE, 1, NULL);
    if (rc == SQLITE_OK) rc = compat_sql_functions(db);
    if (rc == SQLITE_OK) rc = sqlite3_set_authorizer(db, authorize, NULL);
#ifdef COMPAT_CSV
    unsigned record = 0;
    if (rc == SQLITE_OK) rc = csv_import(db, text, &record);
    if (rc == SQLITE_OK) rc = query(db, input, NULL, 0);
#elif defined(COMPAT_QUERY)
    if (rc == SQLITE_OK) rc = query(db, input, text, (int)length);
#else
    if (rc == SQLITE_OK) rc = sqlite3_exec(db, input, row, NULL, NULL);
#endif
    if (rc == SQLITE_OK) {
        if (fwrite(output, 1, used, stdout) != used || fflush(stdout)) rc = SQLITE_IOERR;
#ifdef COMPAT_CSV
    } else if (rc == CSV_BAD_HEADER) {
        puts("csvsql: invalid CSV header");
    } else if (rc == CSV_BAD_RECORD) {
        printf("csvsql: invalid CSV record %u\n", record);
    } else if (rc == SQLITE_MISUSE) {
        puts("csvsql: expected one read-only query without parameters");
#else
    } else if (rc == SQLITE_MISUSE) {
        puts("query: expected one read-only statement with ?1");
#endif
    } else {
        printf("sql: %s\n", rc == SQLITE_ABORT ? "output exceeds 64 KiB" : sqlite3_errmsg(db));
    }
    sqlite3_close(db);
    return rc == SQLITE_OK ? 0 : 1;
}
