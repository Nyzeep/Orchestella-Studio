// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "compat_app.h"

struct sqlite3;
int compat_sql_functions(struct sqlite3 *db);
void compat_sha3(const unsigned char *input, size_t size, unsigned char digest[32]);
int compat_base64(const unsigned char *input, size_t size, unsigned char out[APP_LIMIT + 1]);
int compat_unbase64(const unsigned char *input, size_t size, unsigned char out[APP_LIMIT + 1]);
