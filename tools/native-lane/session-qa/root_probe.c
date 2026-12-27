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
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static char g_libs[PATH_MAX];
static char g_work[PATH_MAX];

struct child_error {
    int step;
    int err;
};

enum child_step {
    STEP_NONE = 0,
    STEP_PDEATHSIG = 1,
    STEP_SETSID = 2,
    STEP_DEVNULL = 3,
    STEP_DUP2 = 4,
    STEP_SETENV = 5,
    STEP_EXEC = 6,
};

static long long millis(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts)) _exit(98);
    return ts.tv_sec * 1000LL + ts.tv_nsec / 1000000;
}

static const char *step_name(int step) {
    switch (step) {
        case STEP_NONE: return "none";
        case STEP_PDEATHSIG: return "pdeathsig";
        case STEP_SETSID: return "setsid";
        case STEP_DEVNULL: return "devnull";
        case STEP_DUP2: return "dup2";
        case STEP_SETENV: return "setenv";
        case STEP_EXEC: return "exec";
        default: return "unknown";
    }
}

static void report_child_err(int fd, int step, int err) {
    struct child_error ce = { .step = step, .err = err };
    ssize_t ignored = write(fd, &ce, sizeof(ce));
    (void)ignored;
}

static int read_child_err(int fd, struct child_error *out) {
    unsigned char *dst = (unsigned char *)out;
    size_t got = 0;
    while (got < sizeof(*out)) {
        ssize_t n = read(fd, dst + got, sizeof(*out) - got);
        if (n == 0) break;
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        got += (size_t)n;
    }
    return got == sizeof(*out);
}

static int is_safe_guest_abs(const char *s, size_t len) {
    static const char *const prefixes[] = {
        "/bin/", "/usr/", "/lib/", "/etc/", "/dev/", "/proc/self/",
    };
    if (len == 1 && s[0] == '/') return 1;
    if (len == 4 && (!memcmp(s, "/bin", 4) || !memcmp(s, "/usr", 4) ||
                     !memcmp(s, "/lib", 4) || !memcmp(s, "/etc", 4) ||
                     !memcmp(s, "/dev", 4))) return 1;
    for (size_t i = 0; i < sizeof(prefixes) / sizeof(prefixes[0]); i++) {
        size_t plen = strlen(prefixes[i]);
        if (len >= plen && !memcmp(s, prefixes[i], plen)) return 1;
    }
    return 0;
}

static int is_delim(unsigned char ch) {
    return ch <= ' ' || ch == '\'' || ch == '"' || ch == '(' || ch == ')' ||
           ch == ',' || ch == ';' || ch == ':' || ch == '=' || ch == '[' || ch == ']';
}

// Sanitize diagnostic text so host installation paths and terminal control bytes
// never reach the screen, while keeping guest-relative paths and errno hints intact.
static void emit_sanitized_slice(const char *buf, size_t len) {
    size_t wlen = strlen(g_work);
    size_t llen = strlen(g_libs);
    size_t i = 0;
    while (i < len) {
        int at_boundary = (i == 0 || is_delim((unsigned char)buf[i - 1]));
        if (at_boundary && wlen > 1 && i + wlen <= len && !memcmp(buf + i, g_work, wlen) &&
            (i + wlen == len || buf[i + wlen] == '/' || is_delim((unsigned char)buf[i + wlen]))) {
            fputs("[work]", stdout);
            i += wlen;
            if (i < len && buf[i] == '/') {
                size_t j = i;
                int has_dotdot = 0;
                while (j < len && !is_delim((unsigned char)buf[j])) {
                    if (j + 1 < len && buf[j] == '.' && buf[j + 1] == '.') has_dotdot = 1;
                    j++;
                }
                if (has_dotdot) {
                    fputs("/[path]", stdout);
                } else {
                    for (size_t k = i; k < j; k++) {
                        unsigned char c = (unsigned char)buf[k];
                        putchar(c >= 32 && c < 127 ? c : ' ');
                    }
                }
                i = j;
            }
            continue;
        }
        if (at_boundary && llen > 1 && i + llen <= len && !memcmp(buf + i, g_libs, llen) &&
            (i + llen == len || buf[i + llen] == '/' || is_delim((unsigned char)buf[i + llen]))) {
            fputs("[libs]", stdout);
            i += llen;
            if (i < len && buf[i] == '/') {
                size_t j = i;
                int has_dotdot = 0;
                while (j < len && !is_delim((unsigned char)buf[j])) {
                    if (j + 1 < len && buf[j] == '.' && buf[j + 1] == '.') has_dotdot = 1;
                    j++;
                }
                if (has_dotdot) {
                    fputs("/[path]", stdout);
                } else {
                    for (size_t k = i; k < j; k++) {
                        unsigned char c = (unsigned char)buf[k];
                        putchar(c >= 32 && c < 127 ? c : ' ');
                    }
                }
                i = j;
            }
            continue;
        }
        unsigned char ch = (unsigned char)buf[i];
        if (ch == '/') {
            size_t j = i;
            while (j < len && !is_delim((unsigned char)buf[j])) j++;
            if (is_safe_guest_abs(buf + i, j - i)) {
                for (size_t k = i; k < j; k++) {
                    unsigned char c = (unsigned char)buf[k];
                    putchar(c >= 32 && c < 127 ? c : ' ');
                }
            } else {
                fputs("[path]", stdout);
            }
            i = j;
            continue;
        }
        if (ch == '\n') {
            putchar('\n');
        } else if (ch >= 32 && ch < 127) {
            putchar(ch);
        } else {
            putchar(' ');
        }
        i++;
    }
}

static off_t read_fd_bytes(int fd, off_t offset, char *buf, size_t cap) {
    size_t got = 0;
    while (got < cap) {
        ssize_t n = pread(fd, buf + got, cap - got, offset + (off_t)got);
        if (n == 0) break;
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        got += (size_t)n;
    }
    return (off_t)got;
}

static int contains_token(const char *line, size_t len, const char *tok) {
    size_t klen = strlen(tok);
    if (klen > len) return 0;
    for (size_t pos = 0; pos + klen <= len; pos++) {
        if (!memcmp(line + pos, tok, klen)) return 1;
    }
    return 0;
}

static int line_is_interesting(const char *line, size_t len) {
    // Skip routine signal-0 tracer resume chatter so real errors stay visible.
    if (contains_token(line, len, "restarted using") && contains_token(line, len, ", signal 0")) {
        return 0;
    }
    static const char *const keys[] = {
        "error", "Error", "ERROR", "warning", "Warning", "fatal", "FATAL",
        "seccomp", "SECCOMP", "accelerator", "execve", "loader", "LOADER",
        "signal", "killed", "exited", "SIG", "denied", "DENIED", "not found",
        "cannot", "can't", "ENOENT", "EACCES", "EPERM", "ENOSYS", "ENOEXEC",
        "ENOMEM", "EINVAL", "EFAULT", "syscall", "ptrace", "bind", "chdir",
    };
    for (size_t i = 0; i < sizeof(keys) / sizeof(keys[0]); i++) {
        if (contains_token(line, len, keys[i])) return 1;
    }
    return 0;
}

static void emit_fd_detail(const char *label, int fd, size_t tail_cap, int key_lines) {
    off_t end = lseek(fd, 0, SEEK_END);
    if (end < 0) {
        printf("%s_bytes=err:%d\n", label, errno);
        return;
    }
    printf("%s_bytes=%lld\n", label, (long long)end);
    if (end == 0) return;
    if (key_lines && (size_t)end > tail_cap) {
        size_t scan_cap = (size_t)end < 65536 ? (size_t)end : 65536;
        char *scan = malloc(scan_cap);
        if (scan) {
            off_t got = read_fd_bytes(fd, 0, scan, scan_cap);
            if (got > 0) {
                size_t emitted = 0;
                int hits = 0;
                size_t start = 0;
                printf("%s_keys:\n", label);
                for (size_t i = 0; i <= (size_t)got && hits < 18 && emitted < 1800; i++) {
                    if (i == (size_t)got || scan[i] == '\n') {
                        size_t l = i - start;
                        if (l > 0 && line_is_interesting(scan + start, l)) {
                            size_t clip = l > 180 ? 180 : l;
                            emit_sanitized_slice(scan + start, clip);
                            putchar('\n');
                            emitted += clip + 1;
                            hits++;
                        }
                        start = i + 1;
                    }
                }
            }
            free(scan);
        }
    }
    char *tail = malloc(tail_cap);
    if (!tail) return;
    off_t off = (size_t)end > tail_cap ? end - (off_t)tail_cap : 0;
    off_t got = read_fd_bytes(fd, off, tail, (size_t)end < tail_cap ? (size_t)end : tail_cap);
    if (got > 0) {
        printf("%s_tail:\n", label);
        emit_sanitized_slice(tail, (size_t)got);
        if (tail[got - 1] != '\n') putchar('\n');
    }
    free(tail);
}

static int make_temp_log(const char *prefix) {
    char path[64];
    int n = snprintf(path, sizeof(path), ".qa-%s-XXXXXX", prefix);
    if (n < 0 || (size_t)n >= sizeof(path)) return -1;
    int fd = mkstemp(path);
    if (fd < 0) return -1;
    if (unlink(path) || fcntl(fd, F_SETFD, FD_CLOEXEC)) {
        close(fd);
        return -1;
    }
    return fd;
}

static int run_argv(const char *name, char *const argv[], const char *env_key, const char *env_val,
                    long long timeout_ms, int verbose_diag, int always_detail) {
    int out_log = make_temp_log("out");
    int err_log = make_temp_log("err");
    int err_pipe[2];
    if (out_log < 0 || err_log < 0 || pipe2(err_pipe, O_CLOEXEC)) {
        int saved = errno;
        if (out_log >= 0) close(out_log);
        if (err_log >= 0) close(err_log);
        printf("%s exit=-1 signal=0 errno=%d reaped=skipped\n", name, saved);
        return 0;
    }
    pid_t parent = getpid();
    pid_t pid = fork();
    if (pid < 0) {
        int saved = errno;
        close(out_log);
        close(err_log);
        close(err_pipe[0]);
        close(err_pipe[1]);
        printf("%s exit=-1 signal=0 errno=%d reaped=skipped\n", name, saved);
        return 0;
    }
    if (pid == 0) {
        close(err_pipe[0]);
        if (prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != parent) {
            report_child_err(err_pipe[1], STEP_PDEATHSIG, errno);
            _exit(91);
        }
        if (setsid() < 0) {
            report_child_err(err_pipe[1], STEP_SETSID, errno);
            _exit(91);
        }
        int sink = open("/dev/null", O_RDONLY | O_CLOEXEC);
        if (sink < 0) {
            report_child_err(err_pipe[1], STEP_DEVNULL, errno);
            _exit(92);
        }
        if (dup2(sink, 0) < 0 || dup2(out_log, 1) < 0 || dup2(err_log, 2) < 0) {
            report_child_err(err_pipe[1], STEP_DUP2, errno);
            _exit(92);
        }
        if (env_key && env_val && setenv(env_key, env_val, 1)) {
            report_child_err(err_pipe[1], STEP_SETENV, errno);
            _exit(92);
        }
        execv(argv[0], argv);
        report_child_err(err_pipe[1], STEP_EXEC, errno);
        _exit(93);
    }
    close(err_pipe[1]);
    struct child_error ce = { .step = STEP_NONE, .err = 0 };
    int has_ce = read_child_err(err_pipe[0], &ce);
    close(err_pipe[0]);
    int child_has_sid = !(has_ce && (ce.step == STEP_PDEATHSIG || ce.step == STEP_SETSID));

    long long end = millis() + timeout_ms;
    int status = 0, finished = 0, clean = 1, orphans = 0;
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
        if (child_has_sid) kill(-pid, SIGKILL);
        kill(pid, SIGKILL);
    }
    // The supervisor owns one new session. A lingering child fails this stage
    // even when cleanup succeeds. No further command is allowed without ECHILD.
    end = millis() + 2000;
    while (millis() < end) {
        int orphan;
        pid_t left = waitpid(-1, &orphan, WNOHANG);
        if (left < 0 && errno == ECHILD) {
            int code = finished && WIFEXITED(status) ? WEXITSTATUS(status) : -1;
            int sig = finished && WIFSIGNALED(status) ? WTERMSIG(status) : 0;
            int ok = clean && finished && WIFEXITED(status) && code == 0;
            if (ok && !always_detail) {
                printf("%s exit=0 signal=0 reaped=ok\n", name);
            } else {
                printf("%s exit=%d signal=%d reaped=ok", name, code, sig);
                if (!finished) fputs(" timeout=1", stdout);
                if (orphans > 0) printf(" orphans=%d", orphans);
                if (has_ce) printf(" child_step=%s child_errno=%d", step_name(ce.step), ce.err);
                putchar('\n');
                emit_fd_detail("stdout", out_log, always_detail ? 512 : 1024, 0);
                emit_fd_detail("stderr", err_log, verbose_diag ? 2048 : 1536, verbose_diag);
            }
            close(out_log);
            close(err_log);
            return ok;
        }
        if (left < 0 && errno == EINTR) continue;
        clean = 0;
        if (left > 0) orphans++;
        if (left == 0 && child_has_sid && waitpid(-pid, &orphan, WNOHANG) == 0) kill(-pid, SIGKILL);
        usleep(10000);
    }
    printf("%s reaped=blocked orphans=%d\n", name, orphans);
    close(out_log);
    close(err_log);
    return 0;
}

static int stage(const char *name, const char *root, const char *proot, const char *command) {
    char *argv[] = {
        (char *)proot, "-0", "-r", (char *)root, "-b", "/dev/null", "-w", "/",
        "/bin/sh", "-ec", (char *)command, NULL
    };
    return run_argv(name, argv, NULL, NULL, 40000, 0, 0);
}

static void check_rel_entry(const char *root, const char *rel) {
    char full[PATH_MAX];
    int n = snprintf(full, sizeof(full), "%s/%s", root, rel);
    if (n < 0 || (size_t)n >= sizeof(full)) {
        printf("check %s kind=toolong\n", rel);
        return;
    }
    struct stat st;
    if (lstat(full, &st) != 0) {
        printf("check %s kind=missing errno=%d\n", rel, errno);
        return;
    }
    const char *kind = S_ISDIR(st.st_mode) ? "dir" :
                       S_ISREG(st.st_mode) ? "reg" :
                       S_ISLNK(st.st_mode) ? "lnk" : "other";
    int r = access(full, R_OK) == 0;
    int w = access(full, W_OK) == 0;
    int x = access(full, X_OK) == 0;
    int acc_err = x ? 0 : errno;
    printf("check %s kind=%s mode=%04o rwx=%c%c%c", rel, kind, (unsigned)(st.st_mode & 07777),
           r ? 'r' : '-', w ? 'w' : '-', x ? 'x' : '-');
    if (S_ISREG(st.st_mode)) printf(" size=%lld", (long long)st.st_size);
    if (!x) printf(" x_errno=%d", acc_err);
    if (S_ISLNK(st.st_mode)) {
        char target[PATH_MAX];
        ssize_t tlen = readlink(full, target, sizeof(target) - 1);
        if (tlen >= 0) {
            target[tlen] = 0;
            fputs(" link=", stdout);
            emit_sanitized_slice(target, (size_t)tlen);
        } else {
            printf(" link_errno=%d", errno);
        }
    }
    putchar('\n');
}

static void check_host_entry(const char *label, const char *path, int want_write) {
    struct stat st;
    if (lstat(path, &st) != 0) {
        printf("host %s kind=missing errno=%d\n", label, errno);
        return;
    }
    int r = access(path, R_OK) == 0;
    int w = access(path, W_OK) == 0;
    int x = access(path, X_OK) == 0;
    int mode_ok = x && (!want_write || w);
    printf("host %s mode=%04o rwx=%c%c%c", label, (unsigned)(st.st_mode & 07777),
           r ? 'r' : '-', w ? 'w' : '-', x ? 'x' : '-');
    if (!mode_ok) printf(" errno=%d", errno);
    putchar('\n');
}

static void observe_syscall(const char *label, long nr) {
    pid_t pid = fork();
    if (pid < 0) {
        printf("seccomp_obs %s=fork_err:%d\n", label, errno);
        return;
    }
    if (pid == 0) {
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        long rc = 0;
        long list_head[3] = {0, 0, 0};
        unsigned cpu = 0, node = 0;
        unsigned long mask = 0;
        int tid = 0;
        switch (nr) {
            case 96: rc = syscall(96, &tid); break;
            case 99: rc = syscall(99, list_head, 24L); break;
            case 123: rc = syscall(123, 0, sizeof(mask), &mask); break;
            case 168: rc = syscall(168, &cpu, &node, NULL); break;
            case 293: rc = syscall(293, NULL, 0, 0, 0); break;
            default: _exit(99);
        }
        if (rc >= 0) _exit(0);
        _exit(100 + (errno > 0 && errno < 120 ? errno : 120));
    }
    int status = 0;
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    if (WIFSIGNALED(status)) {
        printf("seccomp_obs %s nr=%ld signal=%d\n", label, nr, WTERMSIG(status));
    } else if (WIFEXITED(status)) {
        int c = WEXITSTATUS(status);
        if (c == 0) printf("seccomp_obs %s nr=%ld allowed=1 errno=0\n", label, nr);
        else printf("seccomp_obs %s nr=%ld allowed=1 errno=%d\n", label, nr, c - 100);
    } else {
        printf("seccomp_obs %s nr=%ld unknown\n", label, nr);
    }
}

static int diagnose(const char *root, const char *proot, const char *loader, int alpine) {
    puts("diag=begin");
    if (!alpine) {
        // Observe Android seccomp-bpf disposition for glibc 2.41 startup syscalls
        // in disposable forked children without relaxing seccomp or targetSdk.
        observe_syscall("set_tid_address", 96);
        observe_syscall("set_robust_list", 99);
        observe_syscall("sched_getaffinity", 123);
        observe_syscall("getcpu", 168);
        observe_syscall("rseq", 293);
    }
    check_host_entry("proot", proot, 0);
    check_host_entry("loader", loader, 0);
    check_host_entry("tmp", g_work, 1);
    check_host_entry("root", root, 1);
    check_rel_entry(root, "bin");
    check_rel_entry(root, "bin/sh");
    check_rel_entry(root, "lib");
    check_rel_entry(root, "etc/os-release");
    check_rel_entry(root, "dev");
    check_rel_entry(root, "dev/null");
    if (alpine) {
        check_rel_entry(root, "bin/busybox");
        check_rel_entry(root, "lib/ld-musl-aarch64.so.1");
    } else {
        check_rel_entry(root, "usr/bin/sh");
        check_rel_entry(root, "usr/bin/dash");
        check_rel_entry(root, "usr/bin/id");
        check_rel_entry(root, "lib/ld-linux-aarch64.so.1");
        check_rel_entry(root, "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1");
        check_rel_entry(root, "usr/lib/aarch64-linux-gnu/libc.so.6");
        check_rel_entry(root, "usr/lib/aarch64-linux-gnu/libselinux.so.1");
    }
    int all_ok = 1;
    char *ver_argv[] = { (char *)proot, "--version", NULL };
    all_ok &= run_argv("diag_proot_version", ver_argv, NULL, NULL, 10000, 0, 1);

    char *sh_v9[] = {
        (char *)proot, "-v", "9", "-0", "-r", (char *)root, "-b", "/dev/null", "-w", "/",
        "/bin/sh", "-c", "echo SH_OK", NULL
    };
    all_ok &= run_argv("diag_shell_v9", sh_v9, NULL, NULL, 15000, 1, 1);

    if (!alpine) {
        char *direct_dash[] = {
            (char *)proot, "-0", "-r", (char *)root, "-b", "/dev/null", "-w", "/",
            "/usr/bin/dash", "-c", "echo DIRECT_OK", NULL
        };
        all_ok &= run_argv("diag_direct_dash", direct_dash, NULL, NULL, 15000, 0, 1);

        char *ld_help[] = {
            (char *)proot, "-0", "-r", (char *)root, "-b", "/dev/null", "-w", "/",
            "/usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", "--help", NULL
        };
        all_ok &= run_argv("diag_ld_help", ld_help, NULL, NULL, 15000, 0, 1);

        char *ld_dash[] = {
            (char *)proot, "-0", "-r", (char *)root, "-b", "/dev/null", "-w", "/",
            "/usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", "/usr/bin/dash", "-c", "echo LD_SH_OK", NULL
        };
        all_ok &= run_argv("diag_ld_dash", ld_dash, NULL, NULL, 15000, 0, 1);

        char *ld_dbg[] = {
            (char *)proot, "-0", "-r", (char *)root, "-b", "/dev/null", "-w", "/",
            "/usr/bin/dash", "-c", "echo LD_DBG_OK", NULL
        };
        all_ok &= run_argv("diag_ld_debug", ld_dbg, "LD_DEBUG", "libs", 15000, 1, 0);

        char *no_bind[] = {
            (char *)proot, "-0", "-r", (char *)root, "-w", "/",
            "/usr/bin/dash", "-c", "echo NOBIND_OK", NULL
        };
        all_ok &= run_argv("diag_no_bind", no_bind, NULL, NULL, 15000, 0, 1);

        char *no_root0[] = {
            (char *)proot, "-r", (char *)root, "-b", "/dev/null", "-w", "/",
            "/usr/bin/dash", "-c", "echo NO0_OK", NULL
        };
        all_ok &= run_argv("diag_no_root0", no_root0, NULL, NULL, 15000, 0, 1);

        char *direct_id[] = {
            (char *)proot, "-0", "-r", (char *)root, "-b", "/dev/null", "-w", "/",
            "/usr/bin/id", "-u", NULL
        };
        all_ok &= run_argv("diag_direct_id", direct_id, NULL, NULL, 15000, 0, 1);

        // Read-only hypothesis probe: isolate glibc 2.41 rseq (syscall 293) under
        // Android seccomp-bpf without relaxing seccomp or lowering targetSdk.
        char *rseq0_dash[] = {
            (char *)proot, "-v", "9", "-0", "-r", (char *)root, "-b", "/dev/null", "-w", "/",
            "/usr/bin/dash", "-c", "echo RSEQ0_OK", NULL
        };
        int rseq0_ok = run_argv("diag_rseq0_dash", rseq0_dash, "GLIBC_TUNABLES", "glibc.pthread.rseq=0", 15000, 1, 0);
        all_ok &= rseq0_ok;
        if (rseq0_ok) {
            char *rseq0_os[] = {
                (char *)proot, "-0", "-r", (char *)root, "-b", "/dev/null", "-w", "/",
                "/bin/sh", "-ec", ". /etc/os-release; echo OS=$ID:$VERSION_ID; test \"$(id -u)\" = 0", NULL
            };
            all_ok &= run_argv("diag_rseq0_shell", rseq0_os, "GLIBC_TUNABLES", "glibc.pthread.rseq=0", 15000, 0, 1);
        }
    }

    char *osrel[] = {
        (char *)proot, "-0", "-r", (char *)root, "-b", "/dev/null", "-w", "/",
        "/bin/sh", "-ec", ". /etc/os-release; echo OS=$ID:$VERSION_ID", NULL
    };
    all_ok &= run_argv("diag_os_release", osrel, NULL, NULL, 15000, 0, 1);

    char *sub_id[] = {
        (char *)proot, "-0", "-r", (char *)root, "-b", "/dev/null", "-w", "/",
        "/bin/sh", "-ec", "echo ID=$(id -u)", NULL
    };
    all_ok &= run_argv("diag_subshell_id", sub_id, NULL, NULL, 15000, 0, 1);

    printf("diag=end all_ok=%d\n", all_ok);
    return all_ok ? 0 : 8;
}

int main(int argc, char **argv) {
    if (argc != 3 || (strcmp(argv[1], "alpine") && strcmp(argv[1], "debian")) ||
        (strcmp(argv[2], "install") && strcmp(argv[2], "verify") && strcmp(argv[2], "diag")) ||
        getuid() != geteuid() || !getuid() || clearenv() || prctl(PR_SET_CHILD_SUBREAPER, 1)) return 1;
    char proot[PATH_MAX], loader[PATH_MAX], root[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", g_libs, sizeof(g_libs) - 1);
    if (n <= 0 || n >= (ssize_t)sizeof(g_libs) - 1 || !getcwd(g_work, sizeof(g_work))) return 2;
    g_libs[n] = 0;
    char *base = strrchr(g_libs, '/');
    if (!base || strcmp(base, "/libroots.so")) return 3;
    *base = 0;
    size_t wlen = strlen(g_work);
    while (wlen > 1 && g_work[wlen - 1] == '/') g_work[--wlen] = 0;
    if (snprintf(proot, sizeof(proot), "%s/libproot.so", g_libs) >= PATH_MAX ||
        snprintf(loader, sizeof(loader), "%s/libloader.so", g_libs) >= PATH_MAX ||
        snprintf(root, sizeof(root), "%s/%s", g_work, argv[1]) >= PATH_MAX ||
        setenv("PROOT_LOADER", loader, 1) || setenv("PROOT_TMP_DIR", g_work, 1) ||
        setenv("HOME", "/root", 1) || setenv("LC_ALL", "C", 1) ||
        setenv("PATH", "/usr/sbin:/usr/bin:/sbin:/bin", 1)) return 4;
    int alpine = !strcmp(argv[1], "alpine");
    setvbuf(stdout, NULL, _IONBF, 0);
    if (!strcmp(argv[2], "diag")) return diagnose(root, proot, loader, alpine);
    int install = !strcmp(argv[2], "install");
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
