// SPDX-License-Identifier: GPL-3.0-or-later
// ARM64 RAM guest only. Simulate tracer death with a detached child.
#include <signal.h>
#include <unistd.h>

int main(void) {
    int ready[2];
    if (getuid() != 1001 || pipe(ready)) return 1;
    pid_t child = fork();
    if (!child) {
        close(ready[0]);
        if (setsid() < 0 || write(ready[1], "!", 1) != 1) _exit(2);
        sleep(10); // bounded fallback even without /proc/.../children
        _exit(0);
    }
    close(ready[1]);
    char c;
    if (child < 0 || read(ready[0], &c, 1) != 1) return 3;
    raise(SIGKILL);
    return 4;
}
