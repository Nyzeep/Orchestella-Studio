// SPDX-License-Identifier: GPL-3.0-or-later
// Guest-only PID 1 for test_compat_sql_vm.py. Never linked into the APK.
#include <errno.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/reboot.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#define LOADER "/lib/liborchestella_musl.so"
#define APP "/lib/liborchestella_sql.so"
#define SQLITE "/lib/liborchestella_sqlite.so"
#define READY "restricted-v1\n"

enum scenario { NORMAL, DENY_FILTER, INJECT_ENV, WRONG_ARG, MISSING_IMAGE };

static void launch(enum scenario test) {
    char *args[] = {"ignored", test == WRONG_ARG ? "--list" : "sql", NULL};
    char *env[] = {test == INJECT_ENV ? "LD_PRELOAD=missing.so" : NULL, NULL};
    if (setgid(1001) || setuid(1001) || access("/lib", W_OK) == 0) _exit(90);
    if (test == DENY_FILTER) {
        // Simulate a kernel that rejects the extra PR_SET_SECCOMP layer.
        struct sock_filter instructions[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_prctl, 0, 3),
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_SET_SECCOMP, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        struct sock_fprog filter = {sizeof instructions / sizeof instructions[0], instructions};
        if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) ||
            prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &filter)) _exit(91);
    }
    execve(LOADER, args, env);
    _exit(92);
}

// Inspect the waiting worker from the test parent. It has no permission
// to open procfs itself. None of this evidence depends on SQL output.
static int restricted_and_mapped(pid_t child) {
    char path[64], line[512];
    int app = 0, loader = 0, sqlite = 0, restricted = 0, filtered = 0;
    snprintf(path, sizeof path, "/proc/%d/status", child);
    FILE *file = fopen(path, "r");
    if (!file) return 0;
    while (fgets(line, sizeof line, file)) {
        if (!strcmp(line, "NoNewPrivs:\t1\n")) restricted = 1;
        if (!strcmp(line, "Seccomp:\t2\n")) filtered = 1;
    }
    fclose(file);
    snprintf(path, sizeof path, "/proc/%d/maps", child);
    file = fopen(path, "r");
    if (!file) return 0;
    while (fgets(line, sizeof line, file)) {
        if (!strstr(line, " r-xp ")) continue;
        if (strstr(line, APP)) app = 1;
        if (strstr(line, LOADER)) loader = 1;
        if (strstr(line, SQLITE)) sqlite = 1;
    }
    fclose(file);
    return app && loader && sqlite && restricted && filtered;
}

static int run(enum scenario test, const char *sql, int exit_code, const char *expected) {
    static unsigned step;
    ++step;
    int input[2], output[2], status;
    if (pipe(input) || pipe(output)) return 0;
    pid_t child = fork();
    if (child < 0) return 0;
    if (!child) {
        if (dup2(input[0], 0) < 0 || dup2(output[1], 1) < 0) _exit(93);
        close(input[0]); close(input[1]); close(output[0]); close(output[1]);
        launch(test);
    }
    close(input[0]); close(output[1]);
    char marker[sizeof READY - 1];
    ssize_t n = read(output[0], marker, sizeof marker);
    int ok = n == 0;
    if (test == NORMAL) {
        ok = n == sizeof marker && !memcmp(marker, READY, sizeof marker) && restricted_and_mapped(child) &&
             write(input[1], sql, strlen(sql)) == (ssize_t)strlen(sql);
    }
    close(input[1]);
    char reply[65537] = {0};
    size_t size = 0;
    while (size < sizeof reply - 1 &&
           (n = read(output[0], reply + size, sizeof reply - 1 - size)) > 0)
        size += n;
    close(output[0]);
    if (waitpid(child, &status, 0) != child) return 0;
    int code = WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
    if (ok && !n && code == exit_code && !strcmp(reply, expected))
        return 1;
    printf("SQL case %u failed: status=%d, handshake=%d, bytes=%zu\n", step, status, ok, size);
    return 0;
}

static int check(void) {
    // Some host filesystems do not preserve Unix modes in the archive.
    if ((mkdir("/proc", 0755) && errno != EEXIST) || mount("proc", "/proc", "proc", 0, NULL) ||
        chmod("/lib", 0755) || chmod(LOADER, 0755) || chmod(APP, 0755) || chmod(SQLITE, 0755)) {
        perror("VM fixture");
        return 0;
    }
    // Test both a query and a multi-statement batch, then clean process state.
    if (!run(NORMAL, "select sqlite_version(), 6*7", 0, "3.55.0|42\n") ||
        !run(NORMAL, "create table t(x);insert into t values (14),(28);select sum(x) from t", 0, "42\n") ||
        !run(NORMAL, "select * from t", 1, "sql: no such table: t\n") ||
        !run(NORMAL, "with recursive t(x) as (values(1) union all select x from t) select count(*) from t",
             128 + SIGALRM, "") ||
        !run(NORMAL, "attach 'file' as x", 1, "sql: not authorized\n") ||
        !run(NORMAL, "select load_extension('x')", 1, "sql: no such function: load_extension\n") ||
        !run(NORMAL, "select hex(zeroblob(65536))", 1, "sql: output exceeds 64 KiB\n")) return 0;
    if (!run(WRONG_ARG, NULL, 122, "") || !run(INJECT_ENV, NULL, 122, "") ||
        !run(DENY_FILTER, NULL, 122, "")) return 0;
    // Only modify the disposable initramfs. A missing DSO must be fatal
    // even when another copy is available in the working directory.
    return !chdir("/") && !rename(SQLITE, "/liborchestella_sqlite.so") &&
           run(MISSING_IMAGE, NULL, 127, "") && !rename(APP, "/liborchestella_sql.so") &&
           run(MISSING_IMAGE, NULL, 1, "");
}

int main(void) {
    if (getpid() != 1) return 1;
    puts(check() ? "COMPAT_SQL_VM_OK" : "COMPAT_SQL_VM_FAILED");
    fflush(stdout);
    reboot(RB_POWER_OFF);
    return 1;
}
