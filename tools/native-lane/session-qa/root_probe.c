// SPDX-License-Identifier: GPL-3.0-or-later
// Standalone supervisor for the trusted, fixed Android root fixture.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static long long millis(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts)) _exit(98);
    return ts.tv_sec * 1000LL + ts.tv_nsec / 1000000;
}

// Retain a bounded diagnostic from this fixed child only. Do not include
// installation paths or pass terminal controls into the on-screen report.
static void failure_detail(int fd) {
    char data[512];
    off_t end = lseek(fd, 0, SEEK_END);
    ssize_t n = pread(fd, data, sizeof(data), end > 512 ? end - 512 : 0);
    int path = 0;
    for (ssize_t i = 0; i < n; i++) {
        unsigned char ch = (unsigned char)data[i];
        if (ch == '/') {
            if (!path) fputs("[path]", stdout);
            path = 1;
        } else if (ch <= ' ' || ch == '\'') {
            path = 0;
            putchar(ch == '\n' ? '\n' : ' ');
        } else if (!path && ch < 127) putchar(ch);
    }
    if (n > 0) putchar('\n');
}

static int stage(const char *name, const char *root, const char *proot, const char *command) {
    char path[] = ".qa-stderr-XXXXXX";
    int log = mkstemp(path);
    if (log < 0) return 0;
    if (unlink(path) || fcntl(log, F_SETFD, FD_CLOEXEC)) {
        close(log);
        return 0;
    }
    pid_t parent = getpid();
    pid_t pid = fork();
    if (pid < 0) {
        close(log);
        return 0;
    }
    if (pid == 0) {
        if (prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != parent || setsid() < 0) _exit(91);
        int sink = open("/dev/null", O_RDWR | O_CLOEXEC);
        if (sink < 0 || dup2(sink, 0) < 0 || dup2(sink, 1) < 0 || dup2(log, 2) < 0) _exit(92);
        execl(proot, proot, "-0", "-r", root, "-b", "/dev/null", "-w", "/", "/bin/sh", "-ec",
              command, (char *)NULL);
        _exit(93);
    }
    long long end = millis() + 40000;
    int status = 0, finished = 0, clean = 1;
    while (millis() < end) {
        pid_t result = waitpid(pid, &status, WNOHANG);
        if (result == pid) {
            finished = 1;
            break;
        }
        if (result < 0 && errno != EINTR) break;
        usleep(20000);
    }
    if (!finished) {
        kill(-pid, SIGKILL);
        kill(pid, SIGKILL);
    }
    // The supervisor owns one new session. A lingering child fails this stage
    // even when cleanup succeeds. No further command is allowed without ECHILD.
    end = millis() + 2000;
    while (millis() < end) {
        int orphan;
        pid_t left = waitpid(-1, &orphan, WNOHANG);
        if (left < 0 && errno == ECHILD) {
            printf("%s exit=%d signal=%d reaped=ok\n", name, finished && WIFEXITED(status) ? WEXITSTATUS(status) : -1,
                   finished && WIFSIGNALED(status) ? WTERMSIG(status) : 0);
            int ok = clean && finished && WIFEXITED(status) && WEXITSTATUS(status) == 0;
            if (!ok) failure_detail(log);
            close(log);
            return ok;
        }
        if (left < 0 && errno == EINTR) continue;
        clean = 0;
        if (left == 0 && waitpid(-pid, &orphan, WNOHANG) == 0) kill(-pid, SIGKILL);
        usleep(10000);
    }
    printf("%s reaped=blocked\n", name);
    close(log);
    return 0;
}

int main(int argc, char **argv) {
    if (argc != 3 || (strcmp(argv[1], "alpine") && strcmp(argv[1], "debian")) ||
        (strcmp(argv[2], "install") && strcmp(argv[2], "verify")) ||
        getuid() != geteuid() || !getuid() || clearenv() || prctl(PR_SET_CHILD_SUBREAPER, 1)) return 1;
    char libs[PATH_MAX], work[PATH_MAX], proot[PATH_MAX], loader[PATH_MAX], root[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", libs, sizeof(libs) - 1);
    if (n <= 0 || n >= (ssize_t)sizeof(libs) - 1 || !getcwd(work, sizeof(work))) return 2;
    libs[n] = 0;
    char *base = strrchr(libs, '/');
    if (!base || strcmp(base, "/libroots.so")) return 3;
    *base = 0;
    if (snprintf(proot, sizeof(proot), "%s/libproot.so", libs) >= PATH_MAX ||
        snprintf(loader, sizeof(loader), "%s/libloader.so", libs) >= PATH_MAX ||
        snprintf(root, sizeof(root), "%s/%s", work, argv[1]) >= PATH_MAX ||
        setenv("PROOT_LOADER", loader, 1) || setenv("PROOT_TMP_DIR", work, 1) ||
        setenv("HOME", "/root", 1) || setenv("LC_ALL", "C", 1) ||
        setenv("PATH", "/usr/sbin:/usr/bin:/sbin:/bin", 1)) return 4;
    int alpine = !strcmp(argv[1], "alpine");
    int install = !strcmp(argv[2], "install");
    setvbuf(stdout, NULL, _IONBF, 0);
    if (!stage("shell", root, proot, alpine
        ? ". /etc/os-release; test \"$ID\" = alpine; test \"$(id -u)\" = 0"
        : ". /etc/os-release; test \"$ID:$VERSION_ID\" = debian:13; test \"$(id -u)\" = 0")) return 5;
    if (install && !stage("install", root, proot, alpine
        ? "test ! -e /tmp/persist; test ! -L /tmp/persist; test -L /usr/bin/tree; "
          "apk --no-network --no-cache add /tmp/tree.apk; test ! -L /usr/bin/tree; "
          "/usr/bin/tree --version; echo alpine > /tmp/persist"
        : "test ! -e /tmp/persist; test ! -L /tmp/persist; test ! -e /usr/bin/hello; "
          "dpkg -i /tmp/hello.deb; hello; echo debian > /tmp/persist")) return 6;
    if (!stage(install ? "reentry" : "persistence", root, proot, alpine
        ? "test \"$(cat /tmp/persist)\" = alpine; apk info -e tree; test ! -L /usr/bin/tree; "
          "/usr/bin/tree --version | grep -F 'v2.3.2'; test ! -e /usr/bin/hello"
        : "test \"$(cat /tmp/persist)\" = debian; dpkg -s hello | grep 'Status: install ok installed'; "
          "test \"$(hello)\" = 'Hello, world!'; test ! -e /usr/bin/tree")) return 7;
    return 0;
}
