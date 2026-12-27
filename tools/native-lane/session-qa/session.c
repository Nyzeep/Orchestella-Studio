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

struct exec_error {
    int step;
    int err;
};

static long long now_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts)) _exit(90);
    return ts.tv_sec * 1000LL + ts.tv_nsec / 1000000;
}

static void write_exec_error(int fd, int step, int err) {
    struct exec_error info = { .step = step, .err = err };
    ssize_t ignored = write(fd, &info, sizeof(info));
    (void)ignored;
}

static int read_exec_error(int fd, struct exec_error *info) {
    unsigned char *dst = (unsigned char *)info;
    size_t got = 0;
    while (got < sizeof(*info)) {
        ssize_t n = read(fd, dst + got, sizeof(*info) - got);
        if (n == 0) break;
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        got += (size_t)n;
    }
    return got == sizeof(*info);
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

static int sweep_orphans(int *count_out) {
    int count = 0;
    int status;
    long long until = now_ms() + 1500;
    for (;;) {
        pid_t left = waitpid(-1, &status, WNOHANG);
        if (left < 0 && errno == ECHILD) {
            if (count_out) *count_out = count;
            return 1;
        }
        if (left < 0 && errno == EINTR) continue;
        if (left < 0) break;
        if (left > 0) count++;
        if (now_ms() >= until) break;
        if (left == 0) usleep(10000);
    }
    if (count_out) *count_out = count;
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
        if (remaining <= 0) break;
        int ready = poll(&pfd, 1, remaining);
        if (ready < 0 && errno == EINTR) continue;
        if (ready <= 0) break;
        ssize_t got = read(fd, text + n, sizeof(text) - n - 1);
        if (got < 0 && errno == EINTR) continue;
        if (got <= 0) break;
        n += (size_t)got;
        text[n] = 0;
        if (strstr(text, value)) return 1;
    }
    return 0;
}

static void emit_sanitized_err(int fd, const char *work, const char *libs) {
    off_t end = lseek(fd, 0, SEEK_END);
    if (end < 0) {
        printf("loader_stderr_bytes=err:%d\n", errno);
        return;
    }
    printf("loader_stderr_bytes=%lld\n", (long long)end);
    if (end == 0) return;
    char buf[512];
    off_t off = end > (off_t)sizeof(buf) ? end - (off_t)sizeof(buf) : 0;
    size_t want = (size_t)(end - off);
    if (want > sizeof(buf)) want = sizeof(buf);
    size_t got = 0;
    while (got < want) {
        ssize_t n = pread(fd, buf + got, sizeof(buf) - got, off + (off_t)got);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        got += (size_t)n;
    }
    if (got > want) got = want;
    size_t wlen = strlen(work), llen = strlen(libs);
    size_t i = 0;
    fputs("loader_stderr_tail:\n", stdout);
    while (i < got) {
        if (wlen > 1 && i + wlen <= got && !memcmp(buf + i, work, wlen)) {
            fputs("[work]", stdout);
            i += wlen;
            continue;
        }
        if (llen > 1 && i + llen <= got && !memcmp(buf + i, libs, llen)) {
            fputs("[libs]", stdout);
            i += llen;
            continue;
        }
        unsigned char ch = (unsigned char)buf[i];
        if (ch == '/') {
            fputs("[path]", stdout);
            while (i < got && (unsigned char)buf[i] > ' ' && buf[i] != '\'') i++;
            continue;
        }
        putchar(ch == '\n' ? '\n' : (ch >= 32 && ch < 127 ? ch : ' '));
        i++;
    }
    if (got > 0 && buf[got - 1] != '\n') putchar('\n');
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

static void stop_group(pid_t pid, int has_sid) {
    // Only signal the process group when setsid() succeeded for this owned child.
    if (has_sid && getsid(pid) == pid) kill(-pid, SIGKILL);
    kill(pid, SIGKILL);
    int status;
    await_status(pid, &status, 0);
}

static int terminal(const char *self) {
    int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    char name[128];
    if (master < 0 || grantpt(master) || unlockpt(master) || ptsname_r(master, name, sizeof(name))) {
        printf("pty=blocked errno=%d\n", errno);
        if (master >= 0) close(master);
        return 0;
    }
    int err_pipe[2];
    if (pipe2(err_pipe, O_CLOEXEC)) {
        printf("pipe=blocked errno=%d\n", errno);
        close(master);
        return 0;
    }
    pid_t parent = getpid();
    pid_t pid = fork();
    if (pid == 0) {
        close(err_pipe[0]);
        if (prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != parent) {
            write_exec_error(err_pipe[1], 1, errno);
            _exit(10);
        }
        if (setsid() < 0) {
            write_exec_error(err_pipe[1], 2, errno);
            _exit(10);
        }
        int slave = open(name, O_RDWR | O_NOCTTY);
        if (slave < 0 || ioctl(slave, TIOCSCTTY, 0)) {
            write_exec_error(err_pipe[1], 3, errno);
            _exit(11);
        }
        for (int i = 0; i < 3; i++) {
            if (dup2(slave, i) < 0) {
                write_exec_error(err_pipe[1], 4, errno);
                _exit(12);
            }
        }
        close(slave);
        if (ptrace(PTRACE_TRACEME, 0, NULL, NULL) < 0) {
            write_exec_error(err_pipe[1], 6, errno);
            _exit(40);
        }
        raise(SIGSTOP);
        execl(self, self, "--pty-child", (char *)NULL);
        write_exec_error(err_pipe[1], 5, errno);
        _exit(13);
    }
    close(err_pipe[1]);
    int ok = 0, status = 0, has_sid = 1;
    struct exec_error info = {0, 0};
    if (pid < 0) {
        printf("fork=blocked errno=%d\n", errno);
        goto done;
    }
    if (!await_status(pid, &status, WUNTRACED)) {
        puts("trace=timeout");
        goto stop;
    }
    if (!WIFSTOPPED(status)) {
        int has_info = read_exec_error(err_pipe[0], &info);
        if (has_info && info.step <= 2) has_sid = 0;
        int code = WIFEXITED(status) ? WEXITSTATUS(status) : -1;
        printf("%s=blocked child=%d errno=%d signal=%d\n", has_info && info.step == 6 ? "traceme" : "setup",
               code, has_info ? info.err : 0,
               WIFSIGNALED(status) ? WTERMSIG(status) : 0);
        goto done;
    }
    if (WSTOPSIG(status) != SIGSTOP || ptrace(PTRACE_DETACH, pid, NULL, NULL) < 0) {
        printf("detach=blocked errno=%d\n", errno);
        goto stop;
    }
    puts("trace=ok");
    struct winsize size = { .ws_row = 32, .ws_col = 96 };
    const char *pty_step = "ready";
    if (!marker(master, "READY")) goto pty_fail;
    pty_step = "resize";
    if (ioctl(master, TIOCSWINSZ, &size)) goto pty_fail;
    pty_step = "write_go";
    if (write(master, "go\n", 3) != 3) goto pty_fail;
    pty_step = "resized";
    if (!marker(master, "RESIZED")) goto pty_fail;
    pty_step = "write_sigint";
    if (write(master, "\003", 1) != 1) goto pty_fail;
    pty_step = "interrupted";
    if (!marker(master, "INTERRUPTED")) goto pty_fail;
    pty_step = "wait";
    if (!await_status(pid, &status, 0)) goto pty_fail;
    ok = WIFEXITED(status) && WEXITSTATUS(status) == 0;
    if (ok) {
        int orphans = 0;
        if (sweep_orphans(&orphans) && orphans == 0) {
            puts("pty=ok resize=ok interrupt=ok reaped=ok");
        } else {
            printf("pty=blocked step=reap orphans=%d\n", orphans);
            ok = 0;
        }
    } else {
        printf("pty=blocked step=exit code=%d signal=%d\n",
               WIFEXITED(status) ? WEXITSTATUS(status) : -1,
               WIFSIGNALED(status) ? WTERMSIG(status) : 0);
    }
    goto done;
pty_fail:
    printf("pty=blocked step=%s errno=%d\n", pty_step, errno);
stop:
    stop_group(pid, has_sid);
done:
    close(err_pipe[0]);
    close(master);
    return ok;
}

static int load_sample(const char *directory) {
    char proot[PATH_MAX], loader[PATH_MAX], mapping[PATH_MAX], work[PATH_MAX];
    if (!getcwd(work, sizeof(work))) {
        printf("loader=blocked step=getcwd errno=%d\n", errno);
        return 0;
    }
    if (snprintf(proot, sizeof(proot), "%s/libproot.so", directory) >= PATH_MAX ||
        snprintf(loader, sizeof(loader), "%s/libloader.so", directory) >= PATH_MAX ||
        snprintf(mapping, sizeof(mapping), "%s/libsample.so:/sample", directory) >= PATH_MAX) {
        puts("loader=blocked step=path");
        return 0;
    }
    if (access(proot, X_OK)) {
        printf("loader=blocked step=proot_access errno=%d\n", errno);
        return 0;
    }
    if (access(loader, X_OK)) {
        printf("loader=blocked step=loader_access errno=%d\n", errno);
        return 0;
    }
    char err_path[] = ".qa-loader-err-XXXXXX";
    int err_fd = mkstemp(err_path);
    if (err_fd < 0) {
        printf("loader=blocked step=errlog errno=%d\n", errno);
        return 0;
    }
    if (unlink(err_path) || fcntl(err_fd, F_SETFD, FD_CLOEXEC)) {
        close(err_fd);
        puts("loader=blocked step=errlog");
        return 0;
    }
    int output[2], err_pipe[2];
    if (pipe2(output, O_CLOEXEC) || pipe2(err_pipe, O_CLOEXEC | O_NONBLOCK)) {
        close(err_fd);
        printf("loader=blocked step=pipe errno=%d\n", errno);
        return 0;
    }
    pid_t parent = getpid();
    pid_t pid = fork();
    if (pid == 0) {
        close(output[0]);
        close(err_pipe[0]);
        if (prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != parent) {
            write_exec_error(err_pipe[1], 1, errno);
            _exit(31);
        }
        if (setsid() < 0) {
            write_exec_error(err_pipe[1], 2, errno);
            _exit(31);
        }
        int null_fd = open("/dev/null", O_RDONLY | O_CLOEXEC);
        if (null_fd < 0 || dup2(null_fd, 0) < 0 || dup2(output[1], 1) < 0 || dup2(err_fd, 2) < 0) {
            write_exec_error(err_pipe[1], 3, errno);
            _exit(32);
        }
        if (setenv("PROOT_LOADER", loader, 1) || setenv("PROOT_TMP_DIR", work, 1)) {
            write_exec_error(err_pipe[1], 4, errno);
            _exit(33);
        }
        execl(proot, proot, "-r", work, "-w", "/", "-b", mapping, "/sample", (char *)NULL);
        write_exec_error(err_pipe[1], 5, errno);
        _exit(34);
    }
    close(output[1]);
    close(err_pipe[1]);
    if (pid < 0) {
        close(output[0]);
        close(err_pipe[0]);
        close(err_fd);
        printf("loader=blocked step=fork errno=%d\n", errno);
        return 0;
    }
    struct exec_error info = {0, 0};
    int loaded = marker(output[0], "QA_LOADED\n");
    close(output[0]);
    int status = 0;
    int finished = await_status(pid, &status, 0);
    int has_info = read_exec_error(err_pipe[0], &info);
    close(err_pipe[0]);
    int has_sid = !(has_info && info.step <= 2);
    if (!finished) {
        stop_group(pid, has_sid);
        puts("loader=timeout");
    }
    // As subreaper we may inherit the fixed sample if the tracer dies early.
    // Reap only this new session's children. Their presence also fails the check.
    int orphan;
    pid_t result = waitpid(-pid, &orphan, WNOHANG);
    if (result >= 0 && has_sid) {
        long long until = now_ms() + 1500;
        do {
            if (!result) {
                kill(-pid, SIGKILL);
                usleep(10000);
            }
            result = waitpid(-pid, &orphan, WNOHANG);
        } while ((result >= 0 || errno == EINTR) && now_ms() < until);
        puts("loader=left-child");
        close(err_fd);
        return 0;
    }
    if (!finished) {
        emit_sanitized_err(err_fd, work, directory);
        close(err_fd);
        return 0;
    }
    int code = WIFEXITED(status) ? WEXITSTATUS(status) : -1;
    int sig = WIFSIGNALED(status) ? WTERMSIG(status) : 0;
    int ok = loaded && WIFEXITED(status) && code == 0;
    printf("loader=%s exit=%d signal=%d", ok ? "ok" : "blocked", code, sig);
    if (has_info) printf(" child_step=%d child_errno=%d", info.step, info.err);
    putchar('\n');
    if (!ok) emit_sanitized_err(err_fd, work, directory);
    close(err_fd);
    return ok;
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
        int orphans = 0;
        sweep_orphans(&orphans);
        puts("terminal=blocked");
        return 4;
    }
    *leaf = 0;
    int ok = load_sample(self);
    int orphans = 0;
    // Only this short-lived supervisor has children. Never wait on app processes.
    if (!sweep_orphans(&orphans)) {
        puts("reaped=blocked");
        return 5;
    }
    if (orphans > 0) ok = 0;
    puts(ok ? "proot=ok reaped=ok" : "proot=blocked");
    return ok ? 0 : 6;
}
