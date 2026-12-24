// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <sqlite3.h>
#include <string.h>
#include "compat_app.h"

// Matches the pinned SQLite column and parameter limits.
#define CSV_COLUMNS 128
// Keep import diagnostics distinct from errors in the subsequent SELECT.
enum { CSV_BAD_HEADER = -1, CSV_BAD_RECORD = -2 };

// Read one logical record from validated, NUL-terminated UTF-8. Quoted
// fields may span lines. Each terminator replaces a comma or ends the row,
// so the decoded fields together need at most the input size plus one.
static int csv_record(const char **next, char **fields) {
    static char row[APP_LIMIT + 1];
    char *out = row;
    const char *p = *next;
    int count = 0;
    for (;;) {
        if (count == CSV_COLUMNS) return 0;
        fields[count++] = out;
        if (*p == '"') {
            ++p;
            for (;;) {
                if (!*p) return 0;
                if (*p == '"') {
                    ++p;
                    if (*p != '"') break;
                }
                *out++ = *p++;
            }
        } else {
            while (*p && *p != ',' && *p != '\r' && *p != '\n') {
                if (*p == '"') return 0;
                *out++ = *p++;
            }
        }
        *out++ = 0;
        if (*p != ',') break;
        ++p;
    }
    if (*p == '\r' && *++p != '\n') return 0;
    if (*p && *p != '\n') return 0;
    *next = p + (*p == '\n');
    return count;
}

static int csv_prepare(sqlite3 *db, char **fields, int count, sqlite3_stmt **insert) {
    if (!count) return CSV_BAD_HEADER;
    for (int i = 0; i < count; ++i)
        if (!*fields[i] || strlen(fields[i]) > 128) return CSV_BAD_HEADER;

    // Identifiers cannot be bound. SQLite %w doubles every embedded quote
    // inside the enclosing double quotes. Duplicate names fail at CREATE.
    sqlite3_str *schema = sqlite3_str_new(db), *values = sqlite3_str_new(db);
    sqlite3_str_appendall(schema, "CREATE TABLE data(");
    sqlite3_str_appendall(values, "INSERT INTO data VALUES(");
    for (int i = 0; i < count; ++i) {
        sqlite3_str_appendf(schema, "%s\"%w\" TEXT", i ? "," : "", fields[i]);
        sqlite3_str_appendall(values, i ? ",?" : "?");
    }
    sqlite3_str_appendall(schema, ")");
    sqlite3_str_appendall(values, ")");
    char *ddl = sqlite3_str_finish(schema), *sql = sqlite3_str_finish(values);
    sqlite3_stmt *create = NULL;
    const char *tail = NULL;
    int rc = ddl && sql ? sqlite3_prepare_v2(db, ddl, -1, &create, &tail) : SQLITE_NOMEM;
    if (rc == SQLITE_OK) rc = create && !*tail ? sqlite3_step(create) : CSV_BAD_HEADER;
    sqlite3_finalize(create);
    if (rc == SQLITE_ERROR) rc = CSV_BAD_HEADER;
    if (rc == SQLITE_DONE) rc = sqlite3_prepare_v2(db, sql, -1, insert, NULL);
    sqlite3_free(ddl);
    sqlite3_free(sql);
    return rc;
}

// The database is private to this request. Never run the user's query if
// even the last record is malformed. All cells, including "", stay TEXT.
static int csv_import(sqlite3 *db, const char *input, unsigned *record) {
    if (!strncmp(input, "\xef\xbb\xbf", 3)) input += 3;
    char *fields[CSV_COLUMNS];
    int count = csv_record(&input, fields);
    sqlite3_stmt *insert = NULL;
    int rc = csv_prepare(db, fields, count, &insert);
    if (rc == SQLITE_OK) rc = sqlite3_exec(db, "BEGIN", NULL, NULL, NULL);
    *record = 1; // Count the header, not physical lines within quoted fields.
    while (rc == SQLITE_OK && *input) {
        ++*record;
        if (csv_record(&input, fields) != count) { rc = CSV_BAD_RECORD; break; }
        for (int i = 0; rc == SQLITE_OK && i < count; ++i)
            rc = sqlite3_bind_text(insert, i + 1, fields[i], -1, SQLITE_TRANSIENT);
        if (rc == SQLITE_OK) rc = sqlite3_step(insert);
        if (rc == SQLITE_DONE) rc = sqlite3_reset(insert);
    }
    sqlite3_finalize(insert);
    return rc == SQLITE_OK ? sqlite3_exec(db, "COMMIT", NULL, NULL, NULL) : rc;
}
