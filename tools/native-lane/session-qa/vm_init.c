// SPDX-License-Identifier: GPL-3.0-or-later
// Linux RAM-only control. No block device, external filesystem or NIC.
#define _GNU_SOURCE
#include <grp.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/mount.h>
#include <sys/reboot.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#ifdef SESSION_ROOTS
int check_roots(void);
#endif
#ifdef SESSION_PTY
int check_pty(void);
#endif

int main(void) {
    if (getpid() != 1) return 1;
    setvbuf(stdout, NULL, _IONBF, 0);
    mkdir("/dev", 0755);
    mkdir("/proc", 0755);
    if (mount("proc", "/proc", "proc", 0, NULL) ||
        mount("devtmpfs", "/dev", "devtmpfs", 0, NULL)) goto fail;
    mkdir("/dev/pts", 0755);
    if (mount("devpts", "/dev/pts", "devpts", 0, "mode=0620,ptmxmode=0666") ||
        chmod("/dev/ptmx", 0666) || mkdir("/work", 0700) || chown("/work", 1001, 1001)) goto fail;
    pid_t pid = fork();
    if (pid == 0) {
        if (setgroups(0, NULL) || setgid(1001) || setuid(1001) || chdir("/work")) _exit(70);
#ifdef SESSION_PTY
        _exit(check_pty() ? 0 : 1);
#else
        execl("/lib/libsession.so", "/lib/libsession.so", (char *)NULL);
#endif
        _exit(71);
    }
    int status;
    if (pid > 0 && waitpid(pid, &status, 0) == pid && WIFEXITED(status) && !WEXITSTATUS(status)) {
        puts("SESSION_LINUX_CONTROL_OK");
#ifdef SESSION_ROOTS
        pid = fork();
        if (!pid) {
            if (setgroups(0, NULL) || setgid(1001) || setuid(1001)) _exit(72);
            _exit(check_roots() ? 0 : 1);
        }
        if (pid < 0 || waitpid(pid, &status, 0) != pid || !WIFEXITED(status) || WEXITSTATUS(status)) goto fail;
        puts("SESSION_ROOTS_OK");
#endif
        reboot(RB_POWER_OFF);
    }
fail:
    perror("SESSION_LINUX_CONTROL_FAILED");
    reboot(RB_POWER_OFF);
    return 1;
}
