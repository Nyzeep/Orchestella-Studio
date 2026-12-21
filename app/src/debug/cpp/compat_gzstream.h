// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "compat_app.h"

// Return a complete byte count or a negative error. No partial output
// may leave the worker. The extra byte distinguishes the exact limit.
enum { GZ_INVALID = -1, GZ_LIMIT = -2 };
int gzip_encode(const unsigned char *input, size_t size, unsigned char out[APP_LIMIT + 1]);
int gzip_decode(const unsigned char *input, size_t size, unsigned char out[APP_LIMIT + 1]);
