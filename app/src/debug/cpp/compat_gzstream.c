// SPDX-License-Identifier: GPL-3.0-or-later
#include <zlib.h>
#include "compat_gzstream.h"

static z_stream stream(const unsigned char *input, size_t size, unsigned char *out) {
    // The zlib API predates const. It only advances the input cursor.
    return (z_stream){.next_in = (Bytef *)input, .avail_in = (uInt)size,
                      .next_out = out, .avail_out = APP_LIMIT + 1};
}

int gzip_encode(const unsigned char *input, size_t size, unsigned char out[APP_LIMIT + 1]) {
    z_stream s = stream(input, size, out);
    if (deflateInit2(&s, 6, Z_DEFLATED, MAX_WBITS + 16, 8, Z_DEFAULT_STRATEGY) != Z_OK)
        return GZ_INVALID;
    int rc = deflate(&s, Z_FINISH);
    deflateEnd(&s);
    if (!s.avail_out) return GZ_LIMIT;
    return rc == Z_STREAM_END ? (int)s.total_out : GZ_INVALID;
}

int gzip_decode(const unsigned char *input, size_t size, unsigned char out[APP_LIMIT + 1]) {
    z_stream s = stream(input, size, out);
    if (inflateInit2(&s, MAX_WBITS + 16) != Z_OK) return GZ_INVALID;
    int result = GZ_INVALID;
    // Accept concatenated gzip members. Each must consume input and pass
    // its trailer checks. Neither the output budget nor its cursor resets.
    for (;;) {
        uInt before = s.avail_in;
        int rc = inflate(&s, Z_FINISH);
        if (!s.avail_out) { result = GZ_LIMIT; break; }
        if (rc != Z_STREAM_END || s.avail_in >= before) break;
        if (!s.avail_in) { result = (int)(APP_LIMIT + 1 - s.avail_out); break; }
        if (inflateReset(&s) != Z_OK) break;
    }
    inflateEnd(&s);
    return result;
}
