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
        // The short variant completes inside the supervisor deadline even on
        // kernels without /proc/.../children. The long variant tests uncertainty.
        sleep(access(".short-tracer", F_OK) == 0 ? 1 : 10);
        _exit(0);
    }
    close(ready[1]);
    char c;
    if (child < 0 || read(ready[0], &c, 1) != 1) return 3;
    raise(SIGKILL);
    return 4;
}
