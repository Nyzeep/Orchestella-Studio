// SPDX-License-Identifier: GPL-3.0-or-later
// Guest-only PID 1 for test_compat_sql_vm.py. Never linked into the APK.
#include <errno.h>
#include <arpa/inet.h>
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
#define ZLIB "/lib/liborchestella_zlib.so"
#define GZSTREAM "/lib/liborchestella_gzstream.so"
#define READY "restricted-v1\n"

enum scenario { NORMAL, DENY_FILTER, INJECT_ENV, WRONG_ARG, MISSING_IMAGE };

static void launch(enum scenario test, const char *tool) {
    char *args[] = {"ignored", test == WRONG_ARG ? "--list" : (char *)tool, NULL};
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
enum { USE_SQLITE = 1, USE_ZLIB = 2, USE_GZSTREAM = 4, COMPRESSION = USE_ZLIB | USE_GZSTREAM };

static int restricted_and_mapped(pid_t child, const char *tool, unsigned expected) {
    char path[64], line[512], image[96];
    snprintf(image, sizeof image, "/lib/liborchestella_%s.so\n", tool);
    int app = 0, loader = 0, restricted = 0, filtered = 0;
    unsigned mapped = 0;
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
        if (strstr(line, image)) app = 1;
        else if (strstr(line, LOADER "\n")) loader = 1;
        else if (strstr(line, SQLITE "\n")) mapped |= USE_SQLITE;
        else if (strstr(line, ZLIB "\n")) mapped |= USE_ZLIB;
        else if (strstr(line, GZSTREAM "\n")) mapped |= USE_GZSTREAM;
        else if (strchr(line, '/')) { fclose(file); return 0; }
    }
    fclose(file);
    return app && loader && mapped == expected && restricted && filtered;
}

static int check_tool(enum scenario test, const char *tool, unsigned deps,
                      const void *data, size_t length, int exit_code,
                      const void *expected, size_t expected_size) {
    static unsigned step;
    ++step;
    int input[2], output[2], status;
    if (pipe(input) || pipe(output)) return 0;
    pid_t child = fork();
    if (child < 0) return 0;
    if (!child) {
        if (dup2(input[0], 0) < 0 || dup2(output[1], 1) < 0) _exit(93);
        close(input[0]); close(input[1]); close(output[0]); close(output[1]);
        launch(test, tool);
    }
    close(input[0]); close(output[1]);
    char marker[sizeof READY - 1];
    ssize_t n = read(output[0], marker, sizeof marker);
    int ok = n == 0;
    if (test == NORMAL) {
        ok = n == sizeof marker && !memcmp(marker, READY, sizeof marker) &&
             restricted_and_mapped(child, tool, deps) &&
             write(input[1], data, length) == (ssize_t)length;
    }
    close(input[1]);
    char reply[65537] = {0};
    size_t size = 0;
    while (size < sizeof reply &&
           (n = read(output[0], reply + size, sizeof reply - size)) > 0)
        size += n;
    close(output[0]);
    if (waitpid(child, &status, 0) != child) return 0;
    int code = WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
    if (ok && !n && code == exit_code && size == expected_size && !memcmp(reply, expected, size))
        return 1;
    printf("%s case %u failed: status=%d, handshake=%d, bytes=%zu\n", tool, step, status, ok, size);
    return 0;
}

static int run(enum scenario test, const char *sql, int exit_code, const char *expected) {
    return check_tool(test, "sql", USE_SQLITE, sql, sql ? strlen(sql) : 0, exit_code, expected, strlen(expected));
}

// Exercise concatenated streams, trailer verification and the input/output
// budgets, then run valid data again. No error may publish a partial result.
static int check_limits(void) {
    unsigned char joined[3 * 1024];
    static unsigned char binary[65537];
    FILE *member = fopen("/member.gz", "rb");
    if (!member) return 0;
    size_t n = fread(joined, 1, sizeof joined / 3, member);
    int complete = feof(member);
    fclose(member);
    if (n < 18 || !complete) return 0;
    memcpy(joined + n, joined, n);
    memcpy(joined + 2 * n, joined, n);
    for (size_t i = 0; i < sizeof binary; ++i) binary[i] = (unsigned char)i;
    const char bad_crc[] = "gunzip: invalid gzip stream\n";
    const char too_large[] = "gunzip: output exceeds 64 KiB\n";
    const char json_limit[] = "json: input exceeds 64 KiB\n";
    joined[2 * n - 8] ^= 1;
    if (!check_tool(NORMAL, "gunzip", COMPRESSION, joined, 2 * n, 1, bad_crc, sizeof bad_crc - 1))
        return 0;
    joined[2 * n - 8] ^= 1;
    return check_tool(NORMAL, "gunzip", COMPRESSION, joined, 2 * n, 0, binary, 65536) &&
           check_tool(NORMAL, "gunzip", COMPRESSION, joined, 3 * n, 1, too_large, sizeof too_large - 1) &&
           check_tool(NORMAL, "json", USE_SQLITE | COMPRESSION, joined, 3 * n, 1, json_limit, sizeof json_limit - 1) &&
           check_tool(NORMAL, "crc32", USE_ZLIB, binary, sizeof binary, 2, "", 0) &&
           check_tool(NORMAL, "crc32", USE_ZLIB, "", 0, 0, "00000000\n", 9) &&
           check_tool(NORMAL, "gunzip", COMPRESSION, joined, n, 0, binary, 32768);
}

// Use the actual restricted broker with a private, non-root workspace.
// A file containing NULs or a command must round-trip without evaluation.
static int check_files(void) {
    const char *broker = "/lib/liborchestella_compat.so";
    int input[2], output[2], status;
    if (chmod(broker, 0755) || chmod("/lib/liborchestella_wc.so", 0755) ||
        chmod("/lib/liborchestella_lua.so", 0755) || mkdir("/work", 0700) ||
        chown("/work", 1001, 1001) || pipe(input) || pipe(output)) return 0;
    pid_t child = fork();
    if (child < 0) return 0;
    if (!child) {
        if (setgid(1001) || setuid(1001) || chdir("/work") ||
            dup2(input[0], 0) < 0 || dup2(output[1], 1) < 0) _exit(93);
        close(input[0]); close(input[1]); close(output[0]); close(output[1]);
        execle(broker, broker, NULL, (char *[]){NULL});
        _exit(94);
    }
    close(input[0]); close(output[1]);
    FILE *in = fdopen(input[1], "w"), *out = fdopen(output[0], "r");
    if (!in || !out) return 0;
    const char data[] = "\x00\xff\nOCS1\nrm keep\n";
    const char *paths[] = {NULL, "/tmp/file", "/tmp/file", "/tmp/sub/../file", "/etc/no", "/tmp/file"};
    for (unsigned i = 0; i < sizeof paths / sizeof paths[0]; ++i) {
        if (i) {
            size_t length = strlen(paths[i]);
            unsigned size = i == 5 ? UINT32_MAX : i == 1 ? sizeof data : 0;
            uint32_t request[] = {htonl(0x4f434231), htonl(length), htonl(size)};
            if (!fwrite(request, sizeof request, 1, in) || !fwrite(paths[i], length, 1, in) ||
                (i == 1 && !fwrite(data, sizeof data, 1, in)) || fflush(in)) return 0;
        }
        uint32_t reply[4];
        char bytes[1024];
        if (!fread(reply, sizeof reply, 1, out) || ntohl(reply[0]) != 0x4f435331 ||
            (ntohl(reply[1]) == 0) != (i < 2 || i == 5) || ntohl(reply[2]) != 5 ||
            !fread(bytes, 5, 1, out) || memcmp(bytes, "/home", 5)) return 0;
        unsigned n = ntohl(reply[3]);
        if (n > sizeof bytes || (n && !fread(bytes, n, 1, out))) return 0;
        if (i == 5 && (n != sizeof data || memcmp(bytes, data, n))) return 0;
    }
    fclose(in); fclose(out);
    return waitpid(child, &status, 0) == child && status == 0;
}

static int check(void) {
    // Some host filesystems do not preserve Unix modes in the archive.
    if ((mkdir("/proc", 0755) && errno != EEXIST) || mount("proc", "/proc", "proc", 0, NULL) ||
        chmod("/lib", 0755) || chmod(LOADER, 0755) || chmod(APP, 0755) || chmod(SQLITE, 0755) ||
        chmod(ZLIB, 0755) || chmod("/lib/liborchestella_crc32.so", 0755) ||
        chmod(GZSTREAM, 0755) || chmod("/lib/liborchestella_gzip.so", 0755) ||
        chmod("/lib/liborchestella_gunzip.so", 0755) || chmod("/lib/liborchestella_json.so", 0755)) {
        perror("VM fixture");
        return 0;
    }
    if (!check_files()) { puts("broker file exchange failed"); return 0; }
    if (!check_limits()) { puts("stream limits failed"); return 0; }
    if (!check_tool(NORMAL, "crc32", USE_ZLIB, "123456789", 9, 0, "cbf43926\n", 9)) return 0;
    // Python zlib.compress(b'{"x":1}', level=6, wbits=31) on Linux.
    const char gzip[] = "\x1f\x8b\x08\x00\x00\x00\x00\x00\x00\x03\xab\x56\xaa\x50"
                        "\xb2\x32\xac\x05\x00\x5c\x59\xeb\x3b\x07\x00\x00\x00";
    const char pretty[] = "{\n  \"x\": 1\n}\n";
    const char malformed[] = "gunzip: invalid gzip stream\n";
    const char invalid_json[] = "json: invalid document\n";
    const char *tools[] = {"json", "gzip", "gunzip", "crc32"};
    for (size_t i = 0; i < sizeof tools / sizeof tools[0]; ++i) {
        if (!check_tool(DENY_FILTER, tools[i], 0, NULL, 0, 122, "", 0) ||
            !check_tool(INJECT_ENV, tools[i], 0, NULL, 0, 122, "", 0)) return 0;
    }
    if (!check_tool(NORMAL, "gzip", COMPRESSION, "{\"x\":1}", 7, 0, gzip, sizeof gzip - 1) ||
        !check_tool(NORMAL, "gunzip", COMPRESSION, gzip, sizeof gzip - 1, 0, "{\"x\":1}", 7) ||
        !check_tool(NORMAL, "gunzip", COMPRESSION, gzip, sizeof gzip - 2, 1, malformed, sizeof malformed - 1) ||
        !check_tool(NORMAL, "json", COMPRESSION | USE_SQLITE, gzip, sizeof gzip - 1, 0, pretty, sizeof pretty - 1) ||
        !check_tool(NORMAL, "json", COMPRESSION | USE_SQLITE, "{\"x\":1}", 7, 0, pretty, sizeof pretty - 1) ||
        !check_tool(NORMAL, "json", COMPRESSION | USE_SQLITE, "\"\xff\"", 3, 1, invalid_json, sizeof invalid_json - 1))
        return 0;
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
        !run(DENY_FILTER, NULL, 122, "") ||
        !check_tool(MISSING_IMAGE, "zlib", 0, NULL, 0, 122, "", 0) ||
        !check_tool(MISSING_IMAGE, APP, 0, NULL, 0, 122, "", 0)) return 0;
    // Only modify the disposable initramfs. A missing DSO must be fatal
    // even when another copy is available in the working directory.
    return !chdir("/") && !rename(ZLIB, "/liborchestella_zlib.so") &&
           check_tool(MISSING_IMAGE, "json", 0, NULL, 0, 127, "", 0) &&
           run(NORMAL, "select 42", 0, "42\n") &&
           !rename("/liborchestella_zlib.so", ZLIB) &&
           check_tool(NORMAL, "json", COMPRESSION | USE_SQLITE, gzip, sizeof gzip - 1, 0, pretty, sizeof pretty - 1) &&
           !rename(SQLITE, "/liborchestella_sqlite.so") &&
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
