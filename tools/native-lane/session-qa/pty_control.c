// SPDX-License-Identifier: GPL-3.0-or-later
// ARM64 RAM control. Every match is on PTY output, never the command echo.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <unistd.h>

static int clean(pid_t child, int disconnected) {
    int status;
    if (child <= 0 || waitpid(child, &status, 0) != child) return 0;
    printf("control exit=%d signal=%d\n", WIFEXITED(status) ? WEXITSTATUS(status) : -1,
           WIFSIGNALED(status) ? WTERMSIG(status) : 0);
    return WIFEXITED(status) && (!WEXITSTATUS(status) || (disconnected && WEXITSTATUS(status) == 10)) &&
           waitpid(-1, &status, WNOHANG) < 0 && errno == ECHILD;
}

static int command(int in, int out, const char *send, const char *match) {
    if (write(in, send, strlen(send)) != (ssize_t)strlen(send)) return 0;
    char text[4096] = {0};
    size_t len = 0;
    while (len + 1 < sizeof(text)) {
        struct pollfd f = {.fd = out, .events = POLLIN};
        if (poll(&f, 1, 10000) <= 0) break;
        ssize_t n = read(out, text + len, sizeof(text) - len - 1);
        if (n <= 0) break;
        len += n;
        text[len] = 0;
        if (strstr(text, match)) {
            printf("matched=%s\n", match);
            return 1;
        }
    }
    printf("missing=%s output=%s\n", match, text);
    return 0;
}

static int run(int fresh) {
    pid_t pid = fork();
    if (!pid) {
        execl("/lib/libroots.so", "/lib/libroots.so", "alpine", fresh ? "install" : "verify", (char *)NULL);
        _exit(91);
    }
    if (!clean(pid, 0)) return 0;
    int input[2], output[2];
    if (pipe2(input, O_CLOEXEC) || pipe2(output, O_CLOEXEC)) return 0;
    pid = fork();
    if (!pid) {
        if (dup2(input[0], 0) < 0 || dup2(output[1], 1) < 0) _exit(92);
        execl("/lib/libalpinepty.so", "/lib/libalpinepty.so", (char *)NULL);
        _exit(93);
    }
    close(input[0]);
    close(output[1]);
    int in = input[1], out = output[0];
    int ok = pid > 0 && command(in, out, "", "qa# ");
    if (ok && fresh) {
        ok = command(in, out, "stty size\n", "32 96") &&
             command(in, out, "\036stty size\n", "40 120") &&
             command(in, out, "\035stty size\n", "32 96") &&
             command(in, out, "printf 'value-'; echo 47 > proof; cat proof\n", "value-47") &&
             command(in, out, "echo SLEEP-$(echo START); sleep 25\n", "SLEEP-START");
        usleep(300000);
        ok = ok && command(in, out, "\003", "qa# ") &&
             command(in, out, "echo INT-$(echo OK)\n", "INT-OK");
        for (int n = 1; ok && n <= 32; n++) {
            char line[96], expected[32];
            snprintf(line, sizeof(line), "printf 'tick-%%d\\n' %d\n", n);
            snprintf(expected, sizeof(expected), "tick-%d", n);
            ok = command(in, out, line, expected);
        }
    } else if (ok) {
        ok = command(in, out, "echo COLD-$(cat proof)\n", "COLD-47") &&
             command(in, out, "tree --version\n", "v2.3.2");
    }
    const char *end = "sleep 30 & exit 0\n";
    if (ok && fresh) ok = write(in, end, strlen(end)) == (ssize_t)strlen(end);
    if (ok && !fresh) {
        ok = command(in, out, "echo STOP-$(echo ACTIVE); sleep 30\n", "STOP-ACTIVE");
        usleep(300000);
    }
    if (!ok || !fresh) close(in);
    int retired = clean(pid, !fresh);
    if (ok && fresh) close(in);
    close(out);
    return ok && retired;
}

int check_pty(void) {
    if (getuid() != 1001 || chdir("/pair") || prctl(PR_SET_CHILD_SUBREAPER, 1)) return 0;
    if (!run(1) || !run(0)) return 0;
    puts("ALPINE_PTY_OK uid=1001 sessions=2 children=0");
    return 1;
}
