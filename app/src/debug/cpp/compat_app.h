// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <stddef.h>

#define APP_LIMIT 65536u

// Exactly one bounded byte stream per isolated process. The extra trailing
// zero is for text consumers. Binary tools must use the explicit size.
int compat_run(const unsigned char *input, size_t size);
