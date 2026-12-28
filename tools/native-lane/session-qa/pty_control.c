// SPDX-License-Identifier: GPL-3.0-or-later
// ARM64 RAM control. Every match is on PTY output, never the command echo.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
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
    int latch = open(".input-open", O_WRONLY | O_CREAT | O_EXCL, 0600);
    if (latch < 0 || close(latch)) return 0;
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
    return ok && retired && !unlink(".input-open");
}

static long long millis(void) {
    struct timespec t;
    if (clock_gettime(CLOCK_MONOTONIC, &t)) _exit(96);
    return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}

// Simulate an owner whose writer has filled both the pipe and the PTY.
// Leave the pipe open during a requested stop. Separately test abrupt EOF.
static int pressure(int disconnect) {
    int latch = open(".input-open", O_WRONLY | O_CREAT | O_EXCL, 0600);
    int in[2], out[2];
    if (latch < 0 || close(latch) || pipe2(in, O_CLOEXEC) || pipe2(out, O_CLOEXEC)) return 0;
    pid_t pid = fork();
    if (!pid) {
        if (dup2(in[0], 0) < 0 || dup2(out[1], 1) < 0) _exit(92);
        execl("/lib/libalpinepty.so", "/lib/libalpinepty.so", (char *)NULL);
        _exit(93);
    }
    close(in[0]);
    close(out[1]);
    if (pid < 0 || !command(in[1], out[0], "", "qa# ") ||
        !command(in[1], out[0], "stty -echo; echo BUSY-$(echo OK); sleep 60\n", "BUSY-OK") ||
        fcntl(in[1], F_SETFL, O_NONBLOCK)) return 0;
    char line[4095];
    memset(line, 'x', sizeof(line) - 1);
    line[sizeof(line) - 1] = '\n';
    int blocked = 0, sent = 0;
    for (int i = 0; i < 512 && blocked < 20; i++) {
        ssize_t n = write(in[1], line, sizeof(line));
        if (n == (ssize_t)sizeof(line)) {
            blocked = 0;
            sent++;
        } else if (n < 0 && errno == EAGAIN) {
            blocked++;
            usleep(15000);
        } else return 0;
    }
    if (sent < 5 || blocked < 20) return 0;
    long long start = millis();
    if (disconnect ? close(in[1]) : unlink(".input-open")) return 0;
    int ok = clean(pid, 1);
    long long elapsed = millis() - start;
    if (disconnect ? unlink(".input-open") : close(in[1])) return 0;
    close(out[0]);
    printf("pressure mode=%s lines=%d elapsed_ms=%lld clean=%d\n",
           disconnect ? "disconnect" : "stop", sent, elapsed, ok);
    return ok && elapsed < 6000;
}

static int tracer_loss(int brief) {
    if (brief) {
        int marker = open(".short-tracer", O_WRONLY | O_CREAT | O_EXCL, 0600);
        if (marker < 0 || close(marker)) return 0;
    }
    int latch = open(".input-open", O_WRONLY | O_CREAT | O_EXCL, 0600);
    int in[2], status;
    if (latch < 0 || close(latch) || pipe2(in, O_CLOEXEC)) return 0;
    pid_t pid = fork();
    if (!pid) {
        if (dup2(in[0], 0) < 0) _exit(92);
        execl("/fault/libalpinepty.so", "/fault/libalpinepty.so", (char *)NULL);
        _exit(93);
    }
    close(in[0]);
    if (pid < 0 || waitpid(pid, &status, 0) != pid || !WIFEXITED(status)) return 0;
    close(in[1]);
    int code = WEXITSTATUS(status);
    int no_children = waitpid(-1, &status, WNOHANG) < 0 && errno == ECHILD;
    if (unlink(".input-open")) return 0;
    if (brief) {
        if (unlink(".short-tracer")) return 0;
        printf("tracer_brief code=%d empty=%d\n", code, no_children);
        return code == 13 && no_children;
    }
    printf("tracer_loss code=%d empty=%d\n", code, no_children);
    // A kernel without the optional children file must return unknown.
    // This VM owns only the short-lived fixture. Never signal by global name.
    if (code == 12 && !no_children) {
        if (waitpid(-1, &status, 0) <= 0 || waitpid(-1, &status, WNOHANG) >= 0 || errno != ECHILD) return 0;
        puts("fixture_expired=1 empty=1");
        return 1;
    }
    return code == 13 && no_children;
}

int check_pty(void) {
    if (getuid() != 1001 || chdir("/pair") || prctl(PR_SET_CHILD_SUBREAPER, 1)) return 0;
    if (!run(1) || !run(0)) return 0;
    if (!pressure(0) || !pressure(1) || !tracer_loss(1) || !tracer_loss(0)) return 0;
    puts("ALPINE_PTY_OK uid=1001 sessions=2 children=0");
    return 1;
}
