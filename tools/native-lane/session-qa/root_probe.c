// SPDX-License-Identifier: GPL-3.0-or-later
// Standalone supervisor for the trusted, fixed Android root fixture.
#define _GNU_SOURCE
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include <linux/fs.h>
#include "fixture_install.h"
#ifdef __aarch64__
#include <asm/ptrace.h>
#endif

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
    STEP_TRACEME = 7,
};

// A failed command with ECHILD may be diagnosed. Incomplete supervision
// terminates the entire sequence, including an already running diagnostic.
static _Noreturn void stop_sequence(void) {
    puts("supervision=stopped");
    exit(9);
}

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
        case STEP_TRACEME: return "traceme";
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
    if (out_log < 0 || err_log < 0 || pipe2(err_pipe, O_CLOEXEC | O_NONBLOCK)) {
        int saved = errno;
        if (out_log >= 0) close(out_log);
        if (err_log >= 0) close(err_log);
        printf("%s exit=-1 signal=0 errno=%d reaped=skipped\n", name, saved);
        stop_sequence();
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
        stop_sequence();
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
    struct child_error ce = { .step = STEP_NONE, .err = 0 };
    int has_ce = read_child_err(err_pipe[0], &ce);
    close(err_pipe[0]);
    if (!finished) {
        if (getsid(pid) == pid) kill(-pid, SIGKILL);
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
            if (!finished) stop_sequence();
            return ok;
        }
        if (left < 0 && errno == EINTR) continue;
        clean = 0;
        if (left > 0) orphans++;
        if (left == 0 && waitpid(-pid, &orphan, WNOHANG) == 0) kill(-pid, SIGKILL);
        usleep(10000);
    }
    printf("%s reaped=blocked orphans=%d\n", name, orphans);
    close(out_log);
    close(err_log);
    stop_sequence();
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

// This probe measures the Android arm64 policy, never the build host's ABI.
#if defined(__ANDROID__) && defined(__aarch64__)
struct obs_siginfo {
    int signo;
    int err;
    int code;
    int sysno;
    unsigned int arch;
    int call_addr_set;
    unsigned long long x8;
    unsigned long long x0;
    unsigned long long x1;
    unsigned long long x2;
    unsigned long long x3;
};

static int g_sig_fd = -1;

// Strictly read-only SIGSYS observer: record siginfo_t metadata, restore SIG_DFL,
// and re-deliver SIGSYS untouched. Never spoofs -ENOSYS or alters execution.
static void on_sigsys_obs(int sig, siginfo_t *si, void *uctx) {
    struct obs_siginfo rec;
    memset(&rec, 0, sizeof(rec));
    rec.signo = sig;
    if (si) {
        rec.signo = si->si_signo;
        rec.err = si->si_errno;
        rec.code = si->si_code;
#ifdef si_syscall
        rec.sysno = si->si_syscall;
#endif
#ifdef si_arch
        rec.arch = (unsigned int)si->si_arch;
#endif
#ifdef si_call_addr
        rec.call_addr_set = si->si_call_addr != NULL ? 1 : 0;
#endif
    }
    if (uctx) {
        const ucontext_t *uc = (const ucontext_t *)uctx;
        rec.x0 = (unsigned long long)uc->uc_mcontext.regs[0];
        rec.x1 = (unsigned long long)uc->uc_mcontext.regs[1];
        rec.x2 = (unsigned long long)uc->uc_mcontext.regs[2];
        rec.x3 = (unsigned long long)uc->uc_mcontext.regs[3];
        rec.x8 = (unsigned long long)uc->uc_mcontext.regs[8];
    }
    if (g_sig_fd >= 0) {
        ssize_t ignored = write(g_sig_fd, &rec, sizeof(rec));
        (void)ignored;
    }
    struct sigaction dfl;
    memset(&dfl, 0, sizeof(dfl));
    dfl.sa_handler = SIG_DFL;
    sigemptyset(&dfl.sa_mask);
    sigaction(SIGSYS, &dfl, NULL);
    kill(getpid(), SIGSYS);
}

static int read_obs_siginfo(int fd, struct obs_siginfo *out) {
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

static void observe_syscall(const char *label, long nr) {
    int info_pipe[2] = {-1, -1};
    int has_pipe = pipe2(info_pipe, O_CLOEXEC | O_NONBLOCK) == 0;
    pid_t pid = fork();
    if (pid < 0) {
        if (has_pipe) {
            close(info_pipe[0]);
            close(info_pipe[1]);
        }
        printf("seccomp_obs %s=fork_err:%d\n", label, errno);
        return;
    }
    if (pid == 0) {
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        if (has_pipe) {
            close(info_pipe[0]);
            g_sig_fd = info_pipe[1];
            struct sigaction sa;
            memset(&sa, 0, sizeof(sa));
            sa.sa_sigaction = on_sigsys_obs;
            sa.sa_flags = SA_SIGINFO;
            sigemptyset(&sa.sa_mask);
            sigaction(SIGSYS, &sa, NULL);
        }
        long rc = 0;
        long list_head[3] = {0, 0, 0};
        unsigned cpu = 0, node = 0;
        unsigned long mask = 0;
        int tid = 0;
        switch (nr) {
            case SYS_set_tid_address: rc = syscall(nr, &tid); break;
            case SYS_set_robust_list: rc = syscall(nr, list_head, sizeof(list_head)); break;
            case SYS_sched_getaffinity: rc = syscall(nr, 0, sizeof(mask), &mask); break;
            case SYS_getcpu: rc = syscall(nr, &cpu, &node, NULL); break;
            case SYS_rseq: rc = syscall(nr, NULL, 0, 0, 0); break;
            default: _exit(99);
        }
        if (rc >= 0) _exit(0);
        _exit(100 + (errno > 0 && errno < 120 ? errno : 120));
    }
    struct obs_siginfo rec;
    memset(&rec, 0, sizeof(rec));
    int has_rec = 0;
    int status = 0;
    long long end = millis() + 2000;
    for (;;) {
        pid_t done = waitpid(pid, &status, WNOHANG);
        if (done == pid) break;
        if ((done < 0 && errno != EINTR) || millis() >= end) {
            if (done == 0) kill(pid, SIGKILL);
            printf("seccomp_obs %s reaped=unknown\n", label);
            stop_sequence();
        }
        usleep(5000);
    }
    if (has_pipe) {
        close(info_pipe[1]);
        has_rec = read_obs_siginfo(info_pipe[0], &rec);
        close(info_pipe[0]);
    }
    if (WIFSIGNALED(status)) {
        printf("seccomp_obs %s nr=%ld signal=%d", label, nr, WTERMSIG(status));
        if (has_rec) {
            printf(" si_signo=%d si_errno=%d si_code=%d si_syscall=%d si_arch=0x%x call_addr_set=%d x8=%llu",
                   rec.signo, rec.err, rec.code, rec.sysno, rec.arch, rec.call_addr_set, rec.x8);
        }
        putchar('\n');
    } else if (WIFEXITED(status)) {
        int c = WEXITSTATUS(status);
        if (c == 0) printf("seccomp_obs %s nr=%ld allowed=1 errno=0\n", label, nr);
        else printf("seccomp_obs %s nr=%ld allowed=1 errno=%d\n", label, nr, c - 100);
    } else {
        printf("seccomp_obs %s nr=%ld unknown\n", label, nr);
    }
}

#endif

static void observe_android_policy(void) {
#if defined(__ANDROID__) && defined(__aarch64__)
    observe_syscall("set_tid_address", SYS_set_tid_address);
    observe_syscall("set_robust_list", SYS_set_robust_list);
    observe_syscall("sched_getaffinity", SYS_sched_getaffinity);
    observe_syscall("getcpu", SYS_getcpu);
    observe_syscall("rseq", SYS_rseq);
#else
    puts("seccomp_obs=skipped reason=requires_android_arm64");
#endif
}

static void format_map_offset(pid_t pid, uint64_t addr, char *out, size_t cap) {
    if (addr == 0) {
        snprintf(out, cap, "null");
        return;
    }
    char maps_path[64];
    snprintf(maps_path, sizeof(maps_path), "/proc/%ld/maps", (long)pid);
    FILE *fp = fopen(maps_path, "r");
    if (!fp) {
        snprintf(out, cap, "unmapped");
        return;
    }
    char line[1024];
    int found = 0;
    while (fgets(line, sizeof(line), fp)) {
        unsigned long long start = 0, end = 0, pgoff = 0;
        if (sscanf(line, "%llx-%llx %*s %llx", &start, &end, &pgoff) != 3) continue;
        if (addr >= (uint64_t)start && addr < (uint64_t)end) {
            uint64_t off = (addr - (uint64_t)start) + (uint64_t)pgoff;
            const char *path = strchr(line, '/');
            if (!path) path = strchr(line, '[');
            char base[96];
            if (!path) {
                snprintf(base, sizeof(base), "[anon]");
            } else {
                const char *leaf = path;
                if (*path == '/') {
                    const char *slash = strrchr(path, '/');
                    if (slash && slash[1]) leaf = slash + 1;
                }
                size_t j = 0;
                while (leaf[j] && leaf[j] != '\n' && leaf[j] != '\r' && j + 1 < sizeof(base)) {
                    unsigned char c = (unsigned char)leaf[j];
                    int ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ||
                             (c >= '0' && c <= '9') || c == '.' || c == '_' ||
                             c == '-' || c == '+' || c == '[' || c == ']';
                    base[j] = ok ? (char)c : '_';
                    j++;
                }
                base[j] = 0;
                if (j == 0) snprintf(base, sizeof(base), "[anon]");
            }
            snprintf(out, cap, "%s+0x%llx", base, (unsigned long long)off);
            found = 1;
            break;
        }
    }
    fclose(fp);
    if (!found) snprintf(out, cap, "unmapped");
}

#ifdef __aarch64__
static int peek_u64_ro(pid_t pid, uint64_t addr, uint64_t *out) {
    errno = 0;
    long val = ptrace(PTRACE_PEEKDATA, pid, (void *)(uintptr_t)addr, NULL);
    if (val == -1 && errno != 0) return 0;
    *out = (uint64_t)val;
    return 1;
}

static int peek_u32_ro(pid_t pid, uint64_t addr, uint32_t *out) {
    uint64_t aligned = addr & ~(uint64_t)7;
    uint64_t word = 0;
    if (!peek_u64_ro(pid, aligned, &word)) return 0;
    *out = (addr & 4) ? (uint32_t)(word >> 32) : (uint32_t)(word & 0xffffffffu);
    return 1;
}
#endif

// Strictly read-only ptrace observer: attaches to a disposable child launching
// Debian ld-linux-aarch64.so.1, captures siginfo_t + registers + sanitized
// module-relative offsets on SIGSYS, and forwards SIGSYS untouched.
static void observe_debian_siginfo(const char *root) {
    char ld_path[PATH_MAX], lib_path[PATH_MAX], dash_path[PATH_MAX];
    if (snprintf(ld_path, sizeof(ld_path), "%s/usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", root) >= PATH_MAX ||
        snprintf(lib_path, sizeof(lib_path), "%s/usr/lib/aarch64-linux-gnu", root) >= PATH_MAX ||
        snprintf(dash_path, sizeof(dash_path), "%s/usr/bin/dash", root) >= PATH_MAX) {
        puts("debian_siginfo=skipped reason=path_too_long");
        return;
    }
    struct stat st;
    if (lstat(ld_path, &st) != 0 || access(ld_path, X_OK) != 0) {
        printf("debian_siginfo=skipped reason=missing_ld errno=%d\n", errno);
        return;
    }
    int out_log = make_temp_log("sig-out");
    int err_log = make_temp_log("sig-err");
    int err_pipe[2] = {-1, -1};
    if (out_log < 0 || err_log < 0 || pipe2(err_pipe, O_CLOEXEC | O_NONBLOCK)) {
        if (out_log >= 0) close(out_log);
        if (err_log >= 0) close(err_log);
        puts("debian_siginfo=skipped reason=log_fd");
        return;
    }
    pid_t parent = getpid();
    pid_t pid = fork();
    if (pid < 0) {
        close(out_log);
        close(err_log);
        close(err_pipe[0]);
        close(err_pipe[1]);
        printf("debian_siginfo=fork_err:%d\n", errno);
        return;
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
        if (ptrace(PTRACE_TRACEME, 0, NULL, NULL) != 0) {
            report_child_err(err_pipe[1], STEP_TRACEME, errno);
            _exit(94);
        }
        char *argv[] = {
            ld_path, "--inhibit-cache", "--library-path", lib_path, dash_path, "-c", "true", NULL
        };
        execv(ld_path, argv);
        report_child_err(err_pipe[1], STEP_EXEC, errno);
        _exit(93);
    }
    close(err_pipe[1]);
    long long end = millis() + 15000;
    int status = 0, finished = 0, captured = 0, saw_exec_trap = 0;
    while (millis() < end) {
        pid_t w = waitpid(pid, &status, WNOHANG);
        if (w == 0) {
            usleep(5000);
            continue;
        }
        if (w < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (WIFEXITED(status) || WIFSIGNALED(status)) {
            finished = 1;
            break;
        }
        if (WIFSTOPPED(status)) {
            int sig = WSTOPSIG(status);
            if (!saw_exec_trap && sig == SIGTRAP) {
                saw_exec_trap = 1;
                ptrace(PTRACE_CONT, pid, NULL, NULL);
                continue;
            }
            if (sig == SIGSYS && !captured) {
                siginfo_t si;
                memset(&si, 0, sizeof(si));
                int got_si = ptrace(PTRACE_GETSIGINFO, pid, NULL, &si) == 0;
                if (got_si) {
                    captured = 1;
                    puts("debian_siginfo=captured");
                    char call_map[128] = "na";
                    int sysno = 0;
                    unsigned int arch = 0;
#ifdef si_syscall
                    sysno = si.si_syscall;
#endif
#ifdef si_arch
                    arch = (unsigned int)si.si_arch;
#endif
#ifdef si_call_addr
                    format_map_offset(pid, (uint64_t)(uintptr_t)si.si_call_addr, call_map, sizeof(call_map));
#endif
                    printf("siginfo si_signo=%d si_errno=%d si_code=%d si_syscall=%d si_arch=0x%x si_call_addr_map=%s\n",
                           si.si_signo, si.si_errno, si.si_code, sysno, arch, call_map);
                } else {
                    printf("siginfo=err:%d\n", errno);
                }
#ifdef __aarch64__
                struct user_pt_regs regs;
                memset(&regs, 0, sizeof(regs));
                struct iovec iov = { .iov_base = &regs, .iov_len = sizeof(regs) };
                if (ptrace(PTRACE_GETREGSET, pid, (void *)(uintptr_t)NT_PRSTATUS, &iov) == 0) {
                    char pc_map[128], lr_map[128];
                    format_map_offset(pid, regs.pc, pc_map, sizeof(pc_map));
                    format_map_offset(pid, regs.regs[30], lr_map, sizeof(lr_map));
                    printf("regs pc_map=%s lr_map=%s sp_set=%d pstate=0x%llx x0=0x%llx x1=0x%llx x2=0x%llx x3=0x%llx x8=%llu\n",
                           pc_map, lr_map, regs.sp != 0 ? 1 : 0, (unsigned long long)regs.pstate,
                           (unsigned long long)regs.regs[0], (unsigned long long)regs.regs[1],
                           (unsigned long long)regs.regs[2], (unsigned long long)regs.regs[3],
                           (unsigned long long)regs.regs[8]);
                    uint32_t insn_prev = 0, insn_cur = 0;
                    int ok_prev = regs.pc >= 4 && peek_u32_ro(pid, regs.pc - 4, &insn_prev);
                    int ok_cur = peek_u32_ro(pid, regs.pc, &insn_cur);
                    printf("insn prev=%s0x%08x cur=%s0x%08x\n",
                           ok_prev ? "" : "err:", insn_prev, ok_cur ? "" : "err:", insn_cur);
                    uint64_t fp = regs.regs[29];
                    for (int depth = 0; depth < 6 && fp != 0 && (fp & 7) == 0; depth++) {
                        uint64_t next_fp = 0, ret_addr = 0;
                        if (!peek_u64_ro(pid, fp, &next_fp) || !peek_u64_ro(pid, fp + 8, &ret_addr)) break;
                        if (ret_addr == 0) break;
                        char bt_map[128];
                        format_map_offset(pid, ret_addr, bt_map, sizeof(bt_map));
                        printf("bt depth=%d addr_map=%s\n", depth, bt_map);
                        if (next_fp <= fp) break;
                        fp = next_fp;
                    }
                } else {
                    printf("regs=err:%d\n", errno);
                }
#endif
                // Forward SIGSYS untouched so kernel termination behavior is unchanged.
                ptrace(PTRACE_CONT, pid, NULL, (void *)(long)sig);
                continue;
            }
            printf("debian_siginfo_stop signal=%d\n", sig);
            ptrace(PTRACE_CONT, pid, NULL, (void *)(long)sig);
        }
    }
    struct child_error ce = { .step = STEP_NONE, .err = 0 };
    int has_ce = read_child_err(err_pipe[0], &ce);
    close(err_pipe[0]);
    if (!finished) {
        if (getsid(pid) == pid) kill(-pid, SIGKILL);
        kill(pid, SIGKILL);
    }
    long long reap_end = millis() + 2000;
    int orphans = 0;
    while (millis() < reap_end) {
        int st_left = 0;
        pid_t left = waitpid(-1, &st_left, WNOHANG);
        if (left < 0 && errno == ECHILD) {
            int code = finished && WIFEXITED(status) ? WEXITSTATUS(status) : -1;
            int sig = finished && WIFSIGNALED(status) ? WTERMSIG(status) : 0;
            if (!captured) puts("debian_siginfo=not_captured");
            printf("debian_siginfo_exit exit=%d signal=%d reaped=ok", code, sig);
            if (!finished) fputs(" timeout=1", stdout);
            if (orphans > 0) printf(" orphans=%d", orphans);
            if (has_ce) printf(" child_step=%s child_errno=%d", step_name(ce.step), ce.err);
            putchar('\n');
            if (!captured) {
                emit_fd_detail("sig_out", out_log, 512, 0);
                emit_fd_detail("sig_err", err_log, 512, 0);
            }
            close(out_log);
            close(err_log);
            if (!finished) stop_sequence();
            return;
        }
        if (left < 0 && errno == EINTR) continue;
        if (left > 0) orphans++;
        usleep(10000);
    }
    printf("debian_siginfo_exit reaped=blocked orphans=%d\n", orphans);
    close(out_log);
    close(err_log);
    stop_sequence();
}

static int diagnose(const char *root, const char *proot, const char *loader, int alpine) {
    puts("diag=begin");
    if (!alpine) {
        // Observe Android seccomp-bpf disposition for glibc 2.41 startup syscalls
        // in disposable forked children without relaxing seccomp or targetSdk.
        observe_android_policy();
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
        observe_debian_siginfo(root);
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
    if (argc == 3 && !strcmp(argv[1], "unpack") && getuid() && getuid() == geteuid()) {
        return !clearenv() && fixture_install(argv[2]) ? 0 : 9;
    }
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
