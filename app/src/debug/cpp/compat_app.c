// SPDX-License-Identifier: GPL-3.0-or-later
#include <errno.h>
#include <stdio.h>
#include <sys/time.h>
#include <unistd.h>
#include "compat_app.h"
#include "compat_seccomp.h"

int main(void) {
    // Relocation is finished. Do not request any data from the parent until
    // the filter, its active denial probes and the independent timer pass.
    if (restrict_app()) return ISOLATION_FAILURE;
    const struct itimerval timer = {.it_value.tv_sec = 2};
    if (setitimer(ITIMER_REAL, &timer, NULL) < 0 ||
        write(1, TOOL_READY, sizeof TOOL_READY - 1) != sizeof TOOL_READY - 1)
        return ISOLATION_FAILURE;
    static unsigned char input[APP_LIMIT + 1];
    size_t n = 0;
    while (n < sizeof input) {
        ssize_t part = read(0, input + n, sizeof input - n);
        if (part < 0 && errno == EINTR) continue;
        if (part < 0) return 1;
        if (!part) break;
        n += part;
    }
    if (n > APP_LIMIT) return 2;
    int status = compat_run(input, n);
    return fflush(stdout) || ferror(stdout) ? 1 : status;
}
