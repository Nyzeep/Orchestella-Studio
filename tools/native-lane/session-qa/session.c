// SPDX-License-Identifier: GPL-3.0-or-later
// Standalone QA supervisor, never linked into the terminal or its broker.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/wait.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

static long long now_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts)) _exit(90);
    return ts.tv_sec * 1000LL + ts.tv_nsec / 1000000;
}

static int await_status(pid_t pid, int *status, int flags) {
    long long end = now_ms() + 1500;
    do {
        pid_t result = waitpid(pid, status, flags | WNOHANG);
        if (result > 0) return 1;
        if (result < 0 && errno != EINTR) return 0;
        usleep(10000);
    } while (now_ms() < end);
    return 0;
}

// Consume only a fixed marker. Never print the process environment or provider paths.
static int marker(int fd, const char *value) {
    char text[2048];
    size_t n = 0;
    long long end = now_ms() + 2500;
    while (n + 1 < sizeof(text)) {
        int remaining = (int)(end - now_ms());
        struct pollfd pfd = { .fd = fd, .events = POLLIN };
        if (remaining <= 0 || poll(&pfd, 1, remaining) <= 0) break;
        ssize_t got = read(fd, text + n, sizeof(text) - n - 1);
        if (got <= 0) break;
        n += (size_t)got;
        text[n] = 0;
        if (strstr(text, value)) return 1;
    }
    return 0;
}

static void interrupted(int signal_number) {
    (void)signal_number;
    ssize_t sent = write(STDOUT_FILENO, "INTERRUPTED\n", 12);
    _exit(sent == 12 ? 0 : 24);
}

static int terminal_child(void) {
    struct winsize size;
    char input[8] = {0};
    struct sigaction action = { .sa_handler = interrupted };
    sigemptyset(&action.sa_mask);
    if (sigaction(SIGINT, &action, NULL) || !isatty(0) || !isatty(1)) return 20;
    if (write(1, "READY\n", 6) != 6 || read(0, input, sizeof(input)) != 3 || strcmp(input, "go\n")) return 21;
    if (ioctl(0, TIOCGWINSZ, &size) || size.ws_row != 32 || size.ws_col != 96) return 22;
    if (write(1, "RESIZED\n", 8) != 8) return 23;
    for (;;) pause();
}

static void stop_group(pid_t pid) {
    // Only called for our own unreaped child, whose session ID is its PID.
    kill(-pid, SIGKILL);
    kill(pid, SIGKILL);
    int status;
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
}

static int terminal(const char *self) {
    int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    char name[128];
    if (master < 0 || grantpt(master) || unlockpt(master) || ptsname_r(master, name, sizeof(name))) {
        printf("pty=blocked errno=%d\n", errno);
        if (master >= 0) close(master);
        return 0;
    }
    pid_t parent = getpid();
    pid_t pid = fork();
    if (pid == 0) {
        if (prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != parent || setsid() < 0) _exit(10);
        int slave = open(name, O_RDWR | O_NOCTTY);
        if (slave < 0 || ioctl(slave, TIOCSCTTY, 0)) _exit(11);
        for (int i = 0; i < 3; i++) if (dup2(slave, i) < 0) _exit(12);
        close(slave);
        if (ptrace(PTRACE_TRACEME, 0, NULL, NULL) < 0) _exit(40 + errno % 100);
        raise(SIGSTOP);
        execl(self, self, "--pty-child", (char *)NULL);
        _exit(13);
    }
    int ok = 0, status = 0;
    if (pid < 0) {
        printf("fork=blocked errno=%d\n", errno);
        goto done;
    }
    if (!await_status(pid, &status, WUNTRACED)) goto stop;
    if (!WIFSTOPPED(status)) {
        int code = WIFEXITED(status) ? WEXITSTATUS(status) : -1;
        printf("%s=blocked child=%d errno=%d signal=%d\n", code >= 40 ? "trace" : "setup",
               code, code >= 40 ? code - 40 : 0,
               WIFSIGNALED(status) ? WTERMSIG(status) : 0);
        goto done;
    }
    if (WSTOPSIG(status) != SIGSTOP || ptrace(PTRACE_DETACH, pid, NULL, NULL) < 0) {
        printf("detach=blocked errno=%d\n", errno);
        goto stop;
    }
    puts("trace=ok");
    struct winsize size = { .ws_row = 32, .ws_col = 96 };
    if (!marker(master, "READY") || ioctl(master, TIOCSWINSZ, &size) ||
        write(master, "go\n", 3) != 3 || !marker(master, "RESIZED") ||
        write(master, "\003", 1) != 1 || !marker(master, "INTERRUPTED") ||
        !await_status(pid, &status, 0)) goto stop;
    ok = WIFEXITED(status) && WEXITSTATUS(status) == 0;
    if (ok) puts("pty=ok resize=ok interrupt=ok reaped=ok");
    goto done;
stop:
    stop_group(pid);
done:
    close(master);
    return ok;
}

static int load_sample(const char *directory) {
    char proot[PATH_MAX], loader[PATH_MAX], mapping[PATH_MAX], work[PATH_MAX];
    if (snprintf(proot, sizeof(proot), "%s/libproot.so", directory) >= PATH_MAX ||
        snprintf(loader, sizeof(loader), "%s/libloader.so", directory) >= PATH_MAX ||
        snprintf(mapping, sizeof(mapping), "%s/libsample.so:/sample", directory) >= PATH_MAX ||
        !getcwd(work, sizeof(work)) || access(proot, X_OK) || access(loader, X_OK)) return 0;
    int output[2];
    if (pipe2(output, O_CLOEXEC)) return 0;
    pid_t parent = getpid();
    pid_t pid = fork();
    if (pid == 0) {
        if (prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != parent ||
            setsid() < 0 || dup2(output[1], 1) < 0) _exit(31);
        int null_fd = open("/dev/null", O_RDWR | O_CLOEXEC);
        if (null_fd < 0 || dup2(null_fd, 0) < 0 || dup2(null_fd, 2) < 0) _exit(32);
        if (setenv("PROOT_LOADER", loader, 1) || setenv("PROOT_TMP_DIR", work, 1)) _exit(33);
        execl(proot, proot, "-r", work, "-w", "/", "-b", mapping, "/sample", (char *)NULL);
        _exit(34);
    }
    close(output[1]);
    int loaded = pid > 0 && marker(output[0], "QA_LOADED\n");
    close(output[0]);
    if (pid < 0) return 0;
    int status = 0;
    int finished = await_status(pid, &status, 0);
    if (!finished) {
        stop_group(pid);
        puts("loader=timeout");
    }
    // As subreaper we may inherit the fixed sample if the tracer dies early.
    // Reap only this new session's children. Their presence also fails the check.
    int orphan;
    pid_t result = waitpid(-pid, &orphan, WNOHANG);
    if (result >= 0) {
        long long until = now_ms() + 1500;
        do {
            if (!result) {
                kill(-pid, SIGKILL);
                usleep(10000);
            }
            result = waitpid(-pid, &orphan, WNOHANG);
        } while ((result >= 0 || errno == EINTR) && now_ms() < until);
        puts("loader=left-child");
        return 0;
    }
    if (!finished) return 0;
    printf("loader=%s exit=%d signal=%d\n", loaded ? "ok" : "blocked",
           WIFEXITED(status) ? WEXITSTATUS(status) : -1, WIFSIGNALED(status) ? WTERMSIG(status) : 0);
    return loaded && WIFEXITED(status) && WEXITSTATUS(status) == 0;
}

int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "--pty-child")) return terminal_child();
    if (argc != 1 || clearenv() || prctl(PR_SET_CHILD_SUBREAPER, 1)) {
        printf("supervisor=blocked errno=%d\n", errno);
        return 1;
    }
    char self[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", self, sizeof(self) - 1);
    if (n <= 0 || n >= (ssize_t)sizeof(self) - 1) return 2;
    self[n] = 0;
    char *leaf = strrchr(self, '/');
    if (!leaf || strcmp(leaf, "/libsession.so")) return 3;
    setvbuf(stdout, NULL, _IONBF, 0);
    if (!terminal(self)) {
        puts("terminal=blocked");
        return 4;
    }
    *leaf = 0;
    int ok = load_sample(self);
    int status;
    // Only this short-lived supervisor has children. Never wait on app processes.
    long long until = now_ms() + 1000;
    pid_t remaining;
    while ((remaining = waitpid(-1, &status, WNOHANG)) >= 0 && now_ms() < until) {
        ok = 0;
        if (!remaining) usleep(10000);
    }
    if (remaining != -1 || errno != ECHILD) {
        puts("reaped=blocked");
        return 5;
    }
    puts(ok ? "proot=ok reaped=ok" : "proot=blocked");
    return ok ? 0 : 6;
}
