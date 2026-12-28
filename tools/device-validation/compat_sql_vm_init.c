// SPDX-License-Identifier: GPL-3.0-or-later
// Guest-only PID 1 for test_compat_sql_vm.py. Never linked into the APK.
#include <errno.h>
#include <fcntl.h>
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
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define GUEST_HOME "/home"
#define LOADER "/lib/liborchestella_musl.so"
#define APP "/lib/liborchestella_sql.so"
#define SQLITE "/lib/liborchestella_sqlite.so"
#define SQLFUNCS "/lib/liborchestella_sqlfuncs.so"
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
enum { USE_SQLITE = 1, USE_ZLIB = 2, USE_GZSTREAM = 4, USE_SQLFUNCS = 8,
       COMPRESSION = USE_ZLIB | USE_GZSTREAM, FUNCTIONS = USE_SQLITE | USE_SQLFUNCS };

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
        else if (strstr(line, SQLFUNCS "\n")) mapped |= USE_SQLFUNCS;
        else if (strstr(line, ZLIB "\n")) mapped |= USE_ZLIB;
        else if (strstr(line, GZSTREAM "\n")) mapped |= USE_GZSTREAM;
        else if (strchr(line, '/')) { fclose(file); return 0; }
    }
    fclose(file);
    return app && loader && mapped == expected && restricted && filtered;
}

static int exercise(enum scenario test, const char *tool, unsigned deps,
                    const void *data, size_t length, int exit_code,
                    const void *expected, size_t expected_size, FILE *forward) {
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
    if (forward && ok && !n && code >= 0 && code <= 2 && size <= 65536) {
        uint32_t result[] = {htonl(code), htonl(size)};
        return fwrite(result, sizeof result, 1, forward) && fwrite(reply, 1, size, forward) == size &&
               !fflush(forward);
    }
    if (ok && !n && code == exit_code && size == expected_size && !memcmp(reply, expected, size))
        return 1;
    printf("%s case %u failed: status=%d, handshake=%d, bytes=%zu\n", tool, step, status, ok, size);
    return 0;
}

static int check_tool(enum scenario test, const char *tool, unsigned deps,
                      const void *data, size_t length, int exit_code,
                      const void *expected, size_t expected_size) {
    return exercise(test, tool, deps, data, length, exit_code, expected, expected_size, NULL);
}

static int run(enum scenario test, const char *sql, int exit_code, const char *expected) {
    return check_tool(test, "sql", FUNCTIONS, sql, sql ? strlen(sql) : 0, exit_code, expected, strlen(expected));
}

static int check_functions(void) {
    const char digest[] = "3a985da74fe225b2045c172d6bd390bd855f086e3e9d525b46bfe24511431532\n";
    const char sum[] = "select sum(value) from json_each(?1)\0[14,28]";
    const char literal[] = "select ?1\0'; drop table users; --";
    const char bad[] = "select ?1; select 2\0xyz";
    const char reject[] = "query: expected one read-only statement with ?1\n";
    const char invalid[] = "unbase64: invalid input\n";
    const char full[] = "base64: output exceeds 64 KiB\n";
    static unsigned char bytes[65536];
    if (!check_tool(NORMAL, "base64", FUNCTIONS, "\0\xff", 2, 0, "AP8=\n", 5) ||
        !check_tool(NORMAL, "base64", FUNCTIONS, bytes, sizeof bytes, 1, full, sizeof full - 1) ||
        !check_tool(NORMAL, "unbase64", FUNCTIONS, "A P8=\r\n", 7, 0, "\0\xff", 2) ||
        !check_tool(NORMAL, "unbase64", FUNCTIONS, "AB==", 4, 1, invalid, sizeof invalid - 1) ||
        !check_tool(NORMAL, "unbase64", FUNCTIONS, "YQ==x", 5, 1, invalid, sizeof invalid - 1) ||
        !check_tool(NORMAL, "sha3sum", FUNCTIONS, "abc", 3, 0, digest, sizeof digest - 1) ||
        !check_tool(NORMAL, "query", FUNCTIONS, sum, sizeof sum - 1, 0, "42\n", 3) ||
        !check_tool(NORMAL, "query", FUNCTIONS, bad, sizeof bad - 1, 1, reject, sizeof reject - 1) ||
        !check_tool(NORMAL, "query", FUNCTIONS, literal, sizeof literal - 1, 0,
                    "'; drop table users; --\n", strlen("'; drop table users; --\n"))) return 0;
    return run(NORMAL, "select sum(value) from generate_series(1,9)", 0, "45\n") &&
           run(NORMAL, "select decimal_add('0.1','0.2'), 'abc' regexp '^a', hex(base64('AP8='))",
               0, "0.3|1|00FF\n") &&
           run(NORMAL, "select lower(hex(sha3('abc')))", 0, digest) &&
           run(NORMAL, "select sha3_query('select 1')", 1, "sql: no such function: sha3_query\n");
}

static int check_csv(void) {
    static const struct {
        const char *request;
        size_t size;
        int status;
        const char *expected;
    } cases[] = {
#define CSV(request, status, expected) {request, sizeof(request) - 1, status, expected}
        CSV("select item, sum(qty) from data group by item\0item,qty\n\"tea,hot\",14\n\"tea,hot\",28\n",
            0, "tea,hot|42\n"),
        CSV("select id, \"单价\", note, length(extra) from data\0"
            "\xef\xbb\xbfid,单价,note,extra\r\n007,0.10,\"a,\"\"b\"\"\r\nc\",", 0, "007|0.10|a,\"b\"\r\nc|0\n"),
        CSV("select * from data\0\"x\"\" TEXT); DROP TABLE data;--\"\n');select 2;--", 0, "');select 2;--\n"),
        CSV("select count(*) from data\0name,qty", 0, "0\n"),
        CSV("select * from data\0", 1, "csvsql: invalid CSV header\n"),
        CSV("select * from data\0name,NAME\n1,2", 1, "csvsql: invalid CSV header\n"),
        CSV("select * from data\0a,\n1,2", 1, "csvsql: invalid CSV header\n"),
        CSV("select * from data\0a,b\n\"1\n2\",2\n3", 1, "csvsql: invalid CSV record 3\n"),
        CSV("select * from data\0a\n1,2", 1, "csvsql: invalid CSV record 2\n"),
        CSV("select * from data\0x\n\"open", 1, "csvsql: invalid CSV record 2\n"),
        CSV("select * from data\0x\n\"x\"y", 1, "csvsql: invalid CSV record 2\n"),
        CSV("select * from data\0x\nx\"y", 1, "csvsql: invalid CSV record 2\n"),
        CSV("select * from data\0x\nok\rbad", 1, "csvsql: invalid CSV record 2\n"),
        CSV("select * from data\0x\n\xff", 2, ""),
        CSV("select * from data\0x\nok\0bad", 2, ""),
        CSV("select ?1 from data\0x\nok", 1, "csvsql: expected one read-only query without parameters\n"),
        CSV("delete from data returning *\0x\nok", 1, "csvsql: expected one read-only query without parameters\n"),
        CSV("select 1; select 2\0x\nok", 1, "csvsql: expected one read-only query without parameters\n"),
        CSV("attach 'file' as other\0x\nok", 1, "sql: not authorized\n"),
        CSV("select * from data limit 'bad'\0x\nok", 1, "sql: datatype mismatch\n"),
        CSV("select hex(zeroblob(65536)) from data\0x\nok", 1, "sql: output exceeds 64 KiB\n"),
        CSV("select decimal_sum(price) from data\0price\n0.1\n0.2\n", 0, "0.3\n"),
#undef CSV
    };
    for (size_t i = 0; i < sizeof cases / sizeof cases[0]; ++i) {
        if (!check_tool(NORMAL, "csvsql", FUNCTIONS, cases[i].request, cases[i].size,
                        cases[i].status, cases[i].expected, strlen(cases[i].expected))) return 0;
    }
    // Exercise the full stdin budget independently of the query frame.
    // A 10-byte header and 10,921 six-byte records take exactly 64 KiB.
    const char sum[] = "select sum(qty) from data", count[] = "select count(*) from data";
    static char request[4097 + 65537];
    memcpy(request, sum, sizeof sum);
    char *csv = request + sizeof sum;
    memcpy(csv, "item,qty\r\n", 10);
    for (int i = 0; i < 10921; ++i) memcpy(csv + 10 + i * 6, "tea,1\n", 6);
    csv[65536] = 'x';
    if (!check_tool(NORMAL, "csvsql", FUNCTIONS, request, sizeof sum + 65536, 0, "10921\n", 6) ||
        !check_tool(NORMAL, "csvsql", FUNCTIONS, request, sizeof sum + 65537, 2, "", 0)) return 0;

    const char invalid[] = "csvsql: invalid CSV header\n";
    memcpy(request, count, sizeof count);
    csv = request + sizeof count;
    memset(csv, 'a', 129);
    if (!check_tool(NORMAL, "csvsql", FUNCTIONS, request, sizeof count + 128, 0, "0\n", 2) ||
        !check_tool(NORMAL, "csvsql", FUNCTIONS, request, sizeof count + 129, 1, invalid, sizeof invalid - 1))
        return 0;
    size_t n = 0;
    for (int i = 0; i < 128; ++i) n += snprintf(csv + n, 16, "%sc%d", i ? "," : "", i);
    memcpy(csv + n, ",extra", 6);
    return check_tool(NORMAL, "csvsql", FUNCTIONS, request, sizeof count + n, 0, "0\n", 2) &&
           check_tool(NORMAL, "csvsql", FUNCTIONS, request, sizeof count + n + 6, 1, invalid, sizeof invalid - 1);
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

static int exercise_cli(const char *cmd, char *const cli_args[], unsigned argc,
                        const void *data, size_t length, FILE *forward) {
    const char *manifest_id = NULL;
    if (!strcmp(cmd, "lua54")) manifest_id = "lua54cli";
    else if (!strcmp(cmd, "minigzip")) manifest_id = "minigzip";
    else if (!strcmp(cmd, "md2html")) manifest_id = "md2html";
    else return 0;

    int in_p[2], out_p[2], err_p[2], status;
    if (pipe(in_p) || pipe(out_p) || pipe(err_p)) return 0;
    pid_t child = fork();
    if (child < 0) return 0;
    if (!child) {
        if (dup2(in_p[0], 0) < 0 || dup2(out_p[1], 1) < 0 || dup2(err_p[1], 2) < 0) _exit(93);
        close(in_p[0]); close(in_p[1]); close(out_p[0]); close(out_p[1]);
        close(err_p[0]); close(err_p[1]);
        if (setgid(1001) || setuid(1001) || access("/lib", W_OK) == 0) _exit(90);
        char *argv[24];
        unsigned pos = 0;
        argv[pos++] = "ignored";
        argv[pos++] = "--elf-run";
        argv[pos++] = (char *)manifest_id;
        argv[pos++] = "--";
        for (unsigned i = 0; i < argc && pos < 23; ++i) argv[pos++] = cli_args[i];
        argv[pos] = NULL;
        char *env[] = {NULL};
        execve(LOADER, argv, env);
        _exit(92);
    }
    close(in_p[0]); close(out_p[1]); close(err_p[1]);
    if (length && write(in_p[1], data, length) != (ssize_t)length) {
        close(in_p[1]); close(out_p[0]); close(err_p[0]);
        waitpid(child, &status, 0);
        return 0;
    }
    close(in_p[1]);
    static char out_buf[65537], err_buf[16385];
    size_t out_n = 0, err_n = 0;
    ssize_t n;
    while (out_n < sizeof out_buf && (n = read(out_p[0], out_buf + out_n, sizeof out_buf - out_n)) > 0)
        out_n += (size_t)n;
    while (err_n < sizeof err_buf && (n = read(err_p[0], err_buf + err_n, sizeof err_buf - err_n)) > 0)
        err_n += (size_t)n;
    close(out_p[0]); close(err_p[0]);
    if (waitpid(child, &status, 0) != child) return 0;
    int code = WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
    if (out_n > 65536) return 0;
    printf("CLI id=%s exit=%d reaped=yes stdout=%zu stderr=%zu\n", manifest_id, code, out_n, err_n);
    if (code != 0 && err_n) printf("CLI error: %.*s\n", (int)err_n, err_buf);
    const char *reply = out_buf;
    size_t reply_n = out_n;
    if (code != 0 && err_n > 0) {
        reply = err_buf;
        reply_n = err_n > 16384 ? 16384 : err_n;
    }
    uint32_t hdr[2] = {htonl((uint32_t)code), htonl((uint32_t)reply_n)};
    return fwrite(hdr, sizeof hdr, 1, forward) &&
           (!reply_n || fwrite(reply, 1, reply_n, forward) == reply_n) &&
           !fflush(forward);
}

// Act as the terminal parent, forwarding raw bytes to real, separately
// restricted workers. The test has no shell interpreter of its own.
static int command(FILE *in, FILE *out, const char *line, int status, const char *expect) {
    uint32_t request[] = {htonl(0x4f435431), htonl(strlen(line))};
    if (!fwrite(request, sizeof request, 1, in) || fputs(line, in) < 0 || fflush(in)) return 0;
    for (int i = 0; i <= 8; ++i) {
        uint32_t fields[4];
        static char name[33], argv_buf[4097], payload[4096 + 1 + 65536];
        memset(name, 0, sizeof name);
        if (!fread(fields, sizeof fields, 1, out)) return 0;
        unsigned tag = ntohl(fields[0]), id = ntohl(fields[1]);
        unsigned arg = ntohl(fields[2]), size = ntohl(fields[3]);
        if (tag == 0x4f435331) {
            if (size > 65536 || arg != 5 || !fread(name, 5, 1, out) || strcmp(name, "/home") ||
                fread(payload, 1, size, out) != size) return 0;
            printf("Command exit=%u bytes=%u %s\n", id, size, line);
            if (id == (unsigned)status &&
                (!expect || (size == strlen(expect) && !memcmp(payload, expect, size)))) return 1;
            printf("Command failed: %s, status=%u (want %d), size=%u\n", line, id, status, size);
            return 0;
        }
        if (tag == 0x4f434331) {
            uint32_t data_be = 0;
            if (!fread(&data_be, sizeof data_be, 1, out)) return 0;
            unsigned argc = arg, argv_len = size, data_len = ntohl(data_be);
            if (!id || id >= sizeof name || argc > 16 || argv_len > 4096 || data_len > 65536 ||
                !fread(name, id, 1, out) ||
                (argv_len && fread(argv_buf, 1, argv_len, out) != argv_len) ||
                (data_len && fread(payload, 1, data_len, out) != data_len)) return 0;
            char *cli_args[17];
            unsigned pos = 0, parsed = 0;
            while (pos < argv_len && parsed < argc) {
                cli_args[parsed++] = argv_buf + pos;
                while (pos < argv_len && argv_buf[pos]) ++pos;
                if (pos >= argv_len) return 0;
                ++pos;
            }
            if (parsed != argc || pos != argv_len) return 0;
            cli_args[argc] = NULL;
            if (!exercise_cli(name, cli_args, argc, payload, data_len, in)) return 0;
            continue;
        }
        if (size > 65536 || tag != 0x4f434131 || !id || id >= sizeof name || arg > 4096 ||
            !fread(name, id, 1, out) || fread(payload, 1, arg, out) != arg) return 0;
        if (arg) payload[arg++] = 0;
        unsigned deps = !strcmp(name, "gzip") || !strcmp(name, "gunzip") ? COMPRESSION : FUNCTIONS;
        if (fread(payload + arg, 1, size, out) != size ||
            !exercise(NORMAL, name, deps, payload, arg + size, -1, "", 0, in)) return 0;
    }
    return 0;
}

// Replay the guide even if the user continued past "directory already exists".
// An unrelated note, CSV, HTML or archive must survive every attempted write.
static int check_guide(FILE *in, FILE *out) {
    const char *names[] = {"notes.md", "sales.csv", "notes.html", "notes.html.gz"};
    char line[4098], expected[32];
    if (!command(in, out, "mkdir mdproj", 0, "")) return 0;
    for (int i = 0; i < 4; ++i) {
        snprintf(line, sizeof line, "echo keep-%d > mdproj/%s", i, names[i]);
        if (!command(in, out, line, 0, "")) return 0;
    }
    FILE *guide = fopen("/sample", "r");
    if (!guide) return 0;
    int refused = 0;
    while (fgets(line, sizeof line, guide)) {
        line[strcspn(line, "\n")] = 0;
        if (!strncmp(line, "mkdir ", 6) || strstr(line, " > ")) {
            if (!command(in, out, line, 1, "File exists")) return 0;
            ++refused;
        }
    }
    if (refused != 5 || !feof(guide)) return 0;
    for (int i = 0; i < 4; ++i) {
        snprintf(line, sizeof line, "cat mdproj/%s", names[i]);
        snprintf(expected, sizeof expected, "keep-%d\n", i);
        if (!command(in, out, line, 0, expected)) return 0;
        snprintf(line, sizeof line, "rm mdproj/%s", names[i]);
        if (!command(in, out, line, 0, "")) return 0;
    }
    if (!command(in, out, "rmdir mdproj", 0, "")) return 0;
    printf("GUIDE_EXISTING_OK files=4 refused=%d\n", refused);
    rewind(guide);
    int count = 0;
    while (fgets(line, sizeof line, guide)) {
        line[strcspn(line, "\n")] = 0;
        if (!command(in, out, line, 0, NULL)) return 0;
        ++count;
    }
    if (!feof(guide) || fclose(guide)) return 0;
    printf("GUIDE_CLI_OK commands=%d\n", count);
    return 1;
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
    if (!command(in, out, "printf abc | base64 | unbase64 | wc -c", 0, "3\n") ||
        !command(in, out, "echo '[14,28]' | query 'select sum(value) from json_each(?1)'", 0, "42\n") ||
        !command(in, out, "printf 'item,qty\\n\"tea,hot\",14\\n\"tea,hot\",28\\n' > sales.csv", 0, "") ||
        !command(in, out, "csvsql 'select item, sum(qty) from data group by item' < sales.csv", 0, "tea,hot|42\n") ||
        !command(in, out, "gzip < sales.csv > sales.csv.gz", 0, "") ||
        !command(in, out, "gunzip < sales.csv.gz | csvsql 'select sum(qty) from data'", 0, "42\n") ||
        !command(in, out, "echo 'csvsql \"select sum(qty) from data\" < \"$1\"' > total.sh", 0, "") ||
        !command(in, out, "sh total.sh sales.csv | base64", 0, "NDIK\n") ||
        !command(in, out, "sh total.sh sales.csv > sales.csv", 1, "File exists") ||
        !command(in, out, "cat sales.csv | csvsql 'select count(*) from data'", 0, "2\n") ||
        !command(in, out, "printf 'x,y\\n1,2\\n3' | csvsql 'select * from data' > partial", 1,
                 "csvsql: invalid CSV record 3\n") ||
        !command(in, out, "cat partial", 1, "No such file or directory") ||
        !command(in, out, "csvsql 'select * from data' < /etc/os-release", 1, "Path refused") ||
        !command(in, out, "csvsql < sales.csv", 2, "Invalid arguments. Try help.") ||
        !command(in, out, "echo 'base64 -d < \"$1\" | lua -e \"print(input():upper())\"' > convert.sh", 0, "") ||
        !command(in, out, "printf abc | base64 > input", 0, "") ||
        !command(in, out, "printf xyz | base64 > input", 1, "File exists") ||
        !command(in, out, "sh convert.sh input", 0, "ABC\n") ||
        !command(in, out, "echo 'printf abc | base64; echo done' > encode.sh", 0, "") ||
        !command(in, out, "echo original > keep", 0, "") ||
        !command(in, out, "sh encode.sh | head -n1 > keep", 1, "File exists") ||
        !command(in, out, "sh encode.sh >> keep", 2, "Invalid arguments. Try help.") ||
        !command(in, out, "cat keep", 0, "original\n") ||
        !command(in, out, "sh encode.sh > new-file", 0, "") ||
        !command(in, out, "cat new-file", 0, "YWJj\ndone\n") ||
        !command(in, out, "echo 'printf abc | base64 > encoded; echo ok' > local.sh", 0, "") ||
        !command(in, out, "sh local.sh > keep", 0, "") ||
        !command(in, out, "cat keep", 0, "ok\n") ||
        !command(in, out, "cat encoded", 0, "YWJj\n") ||
        !command(in, out, "echo ABC! | unbase64 > missing", 1, "unbase64: invalid input\n") ||
        !command(in, out, "cat missing", 1, "No such file or directory") ||
        !command(in, out, "base64 < /etc/os-release", 1, "Path refused") ||
        // R15 C1: built-in text output pipes to trusted external CLI tools + full repeatable Markdown workflow.
        !check_guide(in, out) ||
        !command(in, out, "echo '# Quick Preview' | md2html --github", 0, "<h1>Quick Preview</h1>\n") ||
        !command(in, out, "echo hello | minigzip | minigzip -d", 0, "hello\n") ||
        !command(in, out, "echo 'print(6*7)' | lua54 -", 0, "42\n") ||
        !command(in, out, "md2html --github < mdproj/notes.md > mdproj/notes.html", 1, "File exists") ||
        !command(in, out, "echo '# Dup' | md2html --github > mdproj/notes.html", 1, "File exists") ||
        !command(in, out, "echo '# App' | md2html --github >> mdproj/notes.html", 2, "Invalid arguments. Try help.") ||
        !command(in, out, "echo hello | minigzip", 2, "Invalid arguments. Try help.") ||
        !command(in, out, "minigzip -d < mdproj/notes.html.gz | wc -c", 0, "274\n") ||
        !command(in, out, "csvsql 'select item, sum(qty) from data group by item' < mdproj/sales.csv", 0, "tea,hot|42\n") ||
        !command(in, out, "lua54 -e 'print(\"sum=\" .. (14+28))'", 0, "sum=42\n") ||
        !command(in, out, "echo '# Hi' | md2html --nope > mdproj/never.html", 1, NULL) ||
        !command(in, out, "cat mdproj/never.html", 1, "No such file or directory") ||
        !command(in, out, "echo '# Hi' | md2html /etc/passwd", 1, "Cannot open /etc/passwd.\n") ||
        !command(in, out, "minigzip /etc/passwd > mdproj/never.gz", 1, "/etc/passwd: Operation not permitted\n") ||
        !command(in, out, "cat mdproj/never.gz", 1, "No such file or directory") ||
        !command(in, out, "lua54 -e 'local f,e,n=io.open(\"/etc/passwd\"); print(f,n)'", 0, "nil\t1\n") ||
        !command(in, out, "lua54 -e 'local f,e,n=io.open(\"/etc/passwd\"); if f or n~=1 then os.exit(9) end; print(\"DENIED\")'", 0, "DENIED\n") ||
        !command(in, out, "md2html --github < /etc/os-release", 1, "Path refused") ||
        !command(in, out, "echo '# Recovered' | md2html --github | wc -c", 0, "19\n") ||
        !command(in, out, "echo 'echo \"# Script\" | md2html --github' > mdproj/build.sh", 0, "") ||
        !command(in, out, "sh mdproj/build.sh > mdproj/script.html", 0, "") ||
        !command(in, out, "cat mdproj/script.html", 0, "<h1>Script</h1>\n") ||
        !command(in, out, "sh mdproj/build.sh > mdproj/script.html", 1, "File exists") ||
        !command(in, out, "rm mdproj/notes.md", 0, "") ||
        !command(in, out, "rm mdproj/notes.html", 0, "") ||
        !command(in, out, "rm mdproj/notes.html.gz", 0, "") ||
        !command(in, out, "rm mdproj/sales.csv", 0, "") ||
        !command(in, out, "rm mdproj/build.sh", 0, "") ||
        !command(in, out, "rm mdproj/script.html", 0, "") ||
        !command(in, out, "rmdir mdproj", 0, "") ||
        !command(in, out, "pwd", 0, "/home")) return 0;
    fclose(in); fclose(out);
    return waitpid(child, &status, 0) == child && status == 0;
}

// Mirror CompatProjectNativeTest.kotlinAndLinuxExchangeLargeProjectsAlongsideOrdinaryCommands
// inside the real ARM64 Linux kernel with seccomp enabled (no qemu-user).
static int start_broker_pipe(const char *workdir, int *pid_out, FILE **in_out, FILE **out_out) {
    const char *broker = "/lib/liborchestella_compat.so";
    int input[2], output[2];
    if (chmod(broker, 0755) || chmod("/lib/liborchestella_wc.so", 0755) ||
        chmod("/lib/liborchestella_lua.so", 0755)) return 0;
    if ((mkdir(workdir, 0700) && errno != EEXIST) || chown(workdir, 1001, 1001)) return 0;
    if (pipe(input) || pipe(output)) return 0;
    pid_t child = fork();
    if (child < 0) return 0;
    if (!child) {
        if (setgid(1001) || setuid(1001) || chdir(workdir) ||
            dup2(input[0], 0) < 0 || dup2(output[1], 1) < 0) _exit(93);
        close(input[0]); close(input[1]); close(output[0]); close(output[1]);
        execle(broker, broker, NULL, (char *[]){NULL});
        _exit(94);
    }
    close(input[0]); close(output[1]);
    FILE *in = fdopen(input[1], "w"), *out = fdopen(output[0], "r");
    if (!in || !out) return 0;
    uint32_t hdr[4];
    char buf[1024];
    if (!fread(hdr, sizeof hdr, 1, out) || ntohl(hdr[0]) != 0x4f435331 || ntohl(hdr[1]) != 0 ||
        ntohl(hdr[2]) != 5 || !fread(buf, 5, 1, out) || memcmp(buf, "/home", 5)) return 0;
    unsigned n = ntohl(hdr[3]);
    if (n > sizeof buf || (n && !fread(buf, n, 1, out))) return 0;
    *pid_out = child;
    *in_out = in;
    *out_out = out;
    return 1;
}

static int read_ocs1_header(FILE *out, unsigned *status, char *cwd_out, unsigned cwd_cap, unsigned *size_out) {
    uint32_t hdr[4];
    if (!fread(hdr, sizeof hdr, 1, out) || ntohl(hdr[0]) != 0x4f435331) return 0;
    *status = ntohl(hdr[1]);
    unsigned cwd_len = ntohl(hdr[2]);
    *size_out = ntohl(hdr[3]);
    if (!cwd_len || cwd_len >= cwd_cap || fread(cwd_out, 1, cwd_len, out) != cwd_len) return 0;
    cwd_out[cwd_len] = 0;
    return 1;
}

static int send_cmd_expect(FILE *in, FILE *out, const char *cmd, unsigned want_rc,
                           const char *want_cwd, const char *want_body) {
    uint32_t len_be = htonl((uint32_t)strlen(cmd));
    if (!fwrite(&len_be, 4, 1, in) || fputs(cmd, in) < 0 || fflush(in)) return 0;
    unsigned rc = 0, size = 0;
    char cwd_buf[2048], body[2048];
    if (!read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &size)) return 0;
    if (size >= sizeof body || (size && fread(body, 1, size, out) != size)) return 0;
    body[size] = 0;
    if (rc != want_rc) return 0;
    if (want_cwd && strcmp(cwd_buf, want_cwd)) return 0;
    if (want_body && strcmp(body, want_body)) return 0;
    return 1;
}

static int root_list(FILE *in, FILE *out, const char *first, const char *second) {
    uint32_t start[] = {htonl(0x4f435031), 0, 0};
    unsigned rc, n;
    char cwd[2048], items[65536];
    if (!fwrite(start, sizeof start, 1, in) || fflush(in) ||
        !read_ocs1_header(out, &rc, cwd, sizeof cwd, &n) || rc || n > sizeof items ||
        fread(items, 1, n, out) != n) return 0;
    int a = !first, b = !second;
    for (unsigned p = 0; p < n;) {
        size_t len = strnlen(items + p, n - p);
        if (!len || len > 255 || p + len >= n) return 0;
        if (first && !strcmp(items + p, first)) a = 1;
        if (second && !strcmp(items + p, second)) b = 1;
        p += len + 1;
    }
    return a && b;
}

static int deep_project(FILE *in, FILE *out) {
    // Longest valid root plus six 255-byte components. Exercise cd, the
    // normal editor protocol (OCF1) and a second read in the same session.
    char component[256], path[2048] = GUEST_HOME "/", cwd_buf[2048], command[2060];
    memset(component, 'x', 255);
    component[255] = 0;
    strcat(path, component);
    uint32_t publish[] = {htonl(255), htonl(1 + 6 * 261 + 1)};
    if (!root_list(in, out, "中文项目", NULL) || !fwrite(publish, sizeof publish, 1, in) ||
        fputs(component, in) < 0 || fputc(6, in) == EOF) return 0;
    for (int i = 0; i < 6; i++) {
        uint32_t size = htonl(i < 5 ? 0xffffffffu : 1);
        if (fputc(i, in) == EOF || fputc(255, in) == EOF ||
            !fwrite(&size, 4, 1, in) || fputs(component, in) < 0) return 0;
        if (i < 5) { strcat(path, "/"); strcat(path, component); }
    }
    unsigned rc, n;
    if (fputc('a', in) == EOF || fflush(in) ||
        !read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &n) || rc || n) return 0;
    snprintf(command, sizeof command, "cd %s", path);
    if (!send_cmd_expect(in, out, command, 0, path, "")) return 0;
    strcat(path, "/"); strcat(path, component);
    if (strlen(path) != 1797) return 0;
    for (int i = 0; i < 2; ++i) {
        uint32_t edit[] = {htonl(0x4f434631), htonl(strlen(path)), htonl(i ? 0xffffffffu : 1)};
        if (!fwrite(edit, sizeof edit, 1, in) || fputs(path, in) < 0 ||
            (!i && fputc('b', in) == EOF) || fflush(in) ||
            !read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &n) || rc ||
            n != (unsigned)i || (i && fgetc(out) != 'b')) return 0;
    }
    if (!send_cmd_expect(in, out, "cd " GUEST_HOME "/Demo", 0, GUEST_HOME "/Demo", "")) return 0;
    puts("PROJECT_PATH_OK bytes=1797 cd=1 edit=1");
    return 1;
}

static int check_large_project_exchange(void) {
#define LFAIL(m) do { puts("LPROJ FAIL: " m); return 0; } while (0)
    int pid = 0, status = 0;
    FILE *in = NULL, *out = NULL;
    if (!start_broker_pipe("/work-proj", &pid, &in, &out)) LFAIL("start");
    static unsigned char binary[2 * 1024 * 1024 + 7];
    for (size_t i = 0; i < sizeof binary; ++i) binary[i] = (unsigned char)i;
    // OCP1 publish Demo with { "dir": null, "dir/file": binary }
    const unsigned body_len = 1 + (6 + 3) + (6 + 4 + sizeof binary);
    uint32_t req[3] = {htonl(0x4f435031), htonl(4), htonl(body_len)};
    unsigned char rec0[1 + 6 + 3] = {2, 0, 3, 0xff, 0xff, 0xff, 0xff, 'd', 'i', 'r'};
    uint32_t fsz_be = htonl((uint32_t)sizeof binary);
    unsigned char rec1[6 + 4] = {1, 4, 0, 0, 0, 0, 'f', 'i', 'l', 'e'};
    memcpy(rec1 + 2, &fsz_be, 4);
    if (!fwrite(req, sizeof req, 1, in) || fputs("Demo", in) < 0 ||
        fwrite(rec0, sizeof rec0, 1, in) != 1 ||
        fwrite(rec1, sizeof rec1, 1, in) != 1 ||
        fwrite(binary, 1, sizeof binary, in) != sizeof binary || fflush(in)) LFAIL("write_pub");
    unsigned rc = 0, size = 0;
    char cwd_buf[128];
    if (!read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &size) || rc != 0 || size != 0) {
        printf("LPROJ pub rc=%u size=%u cwd=%s\n", rc, size, cwd_buf);
        LFAIL("reply_pub");
    }

    if (!send_cmd_expect(in, out, "cd Demo", 0, GUEST_HOME "/Demo", "")) LFAIL("cd");
    if (!send_cmd_expect(in, out, "wc -c dir/file", 0, GUEST_HOME "/Demo", "2097159\n")) LFAIL("wc");
    if (!send_cmd_expect(in, out, "cp dir/file out", 0, GUEST_HOME "/Demo", "")) LFAIL("cp");

    // OCP1 snapshot Demo and verify both dir/file and out byte-identically.
    uint32_t snap[3] = {htonl(0x4f435031), htonl(4), htonl(0xffffffffu)};
    if (!fwrite(snap, sizeof snap, 1, in) || fputs("Demo", in) < 0 || fflush(in)) LFAIL("write_snap");
    if (!read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &size) || rc != 0 || size < 1) {
        printf("LPROJ snap rc=%u size=%u\n", rc, size);
        LFAIL("reply_snap");
    }
    static unsigned char snap_buf[2 * (2 * 1024 * 1024 + 7) + 256];
    if (size > sizeof snap_buf || fread(snap_buf, 1, size, out) != size) LFAIL("read_snap");
    if (snap_buf[0] != 3) LFAIL("snap_count");
    unsigned pos = 1, dir_idx = 0;
    int seen_file = 0, seen_out = 0;
    for (int i = 0; i < 3; ++i) {
        if (size - pos < 6) LFAIL("snap_hdr");
        unsigned parent = snap_buf[pos++], n = snap_buf[pos++];
        unsigned fsz = ((unsigned)snap_buf[pos] << 24) | ((unsigned)snap_buf[pos + 1] << 16) |
                       ((unsigned)snap_buf[pos + 2] << 8) | snap_buf[pos + 3];
        pos += 4;
        if (n > size - pos) LFAIL("snap_leaf");
        const unsigned char *leaf = snap_buf + pos;
        pos += n;
        if (fsz == 0xffffffffu) {
            if (parent == 0 && n == 3 && !memcmp(leaf, "dir", 3)) dir_idx = (unsigned)(i + 1);
            continue;
        }
        if (fsz != sizeof binary || fsz > size - pos) LFAIL("snap_fsz");
        if (memcmp(snap_buf + pos, binary, sizeof binary) != 0) LFAIL("snap_data");
        if (dir_idx && parent == dir_idx && n == 4 && !memcmp(leaf, "file", 4)) seen_file = 1;
        if (parent == 0 && n == 3 && !memcmp(leaf, "out", 3)) seen_out = 1;
        pos += fsz;
    }
    if (pos != size || !seen_file || !seen_out) LFAIL("snap_done");

    // Real OCP1, including the UTF-8 root and parent reference. No OCX1
    // filename rule or command quoting is involved in either direction.
    const char utfroot[] = "中文项目";
    const char names[] = "\2\0\6\xff\xff\xff\xff" "资料"
                         "\1\11\0\0\0\6" "笔记.md" "内容";
    req[1] = snap[1] = htonl(sizeof utfroot - 1);
    req[2] = htonl(sizeof names - 1);
    if (!root_list(in, out, "Demo", NULL) || !fwrite(req + 1, 8, 1, in) || fputs(utfroot, in) < 0 ||
        !fwrite(names, sizeof names - 1, 1, in) || fflush(in) ||
        !read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &size) || rc || size) LFAIL("utf8_put");
    if (!send_cmd_expect(in, out, "wc -c /home/中文项目/资料/笔记.md", 0, GUEST_HOME "/Demo", "6\n"))
        LFAIL("utf8_wc");
    if (!root_list(in, out, "Demo", utfroot) || !fwrite(snap + 1, 8, 1, in) || fputs(utfroot, in) < 0 || fflush(in) ||
        !read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &size) || rc || size != sizeof names - 1 ||
        fread(snap_buf, 1, size, out) != size || memcmp(snap_buf, names, size)) LFAIL("utf8_snapshot");
    const char *bad_roots[] = {"\xc0\xaf", "a\xe2\x80\xae", "\xed\xa0\x80", "..", "a/b", ".env"};
    for (size_t i = 0; i < sizeof bad_roots / sizeof bad_roots[0]; ++i) {
        req[1] = htonl(strlen(bad_roots[i]));
        if (!fwrite(req, sizeof req, 1, in) || fputs(bad_roots[i], in) < 0 ||
            !fwrite(names, sizeof names - 1, 1, in) || fflush(in) ||
            !read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &size) || rc != 2 || size) LFAIL("utf8_reject");
    }
    puts("PROJECT_UTF8_OK bytes=6 rejected=6");
    if (!deep_project(in, out)) LFAIL("deep");
    uint32_t cancel[] = {0, 0};
    if (!send_cmd_expect(in, out, "mkdir " GUEST_HOME "/é", 0, GUEST_HOME "/Demo", "") ||
        !send_cmd_expect(in, out, "mkdir " GUEST_HOME "/e\u0301", 0, GUEST_HOME "/Demo", "") ||
        !root_list(in, out, "é", "e\u0301") || !fwrite(cancel, sizeof cancel, 1, in) || fflush(in) ||
        !send_cmd_expect(in, out, "pwd", 0, GUEST_HOME "/Demo", GUEST_HOME "/Demo")) LFAIL("alias");
    puts("PROJECT_ALIAS_LIST_OK cancelled=1 next=1");

    // OCX1 small write/read alongside ordinary pwd.
    const unsigned char small[3] = {0, 255, 10};
    uint32_t ocx_w[3] = {htonl(0x4f435831), htonl(5), htonl(3)};
    uint32_t ocx_r[3] = {htonl(0x4f435831), htonl(5), htonl(0xffffffffu)};
    if (!fwrite(ocx_w, sizeof ocx_w, 1, in) || fputs("small", in) < 0 ||
        fwrite(small, 1, 3, in) != 3 || fflush(in)) LFAIL("ocx_w");
    if (!read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &size) || rc != 0 || size != 0) LFAIL("ocx_w_reply");
    if (!fwrite(ocx_r, sizeof ocx_r, 1, in) || fputs("small", in) < 0 || fflush(in)) LFAIL("ocx_r");
    unsigned char back[3];
    if (!read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &size) || rc != 0 || size != 3 ||
        fread(back, 1, 3, out) != 3 || memcmp(back, small, 3) != 0) LFAIL("ocx_r_reply");
    if (!send_cmd_expect(in, out, "pwd", 0, GUEST_HOME "/Demo", GUEST_HOME "/Demo")) LFAIL("pwd");

    fclose(in); fclose(out);
    if (waitpid(pid, &status, 0) != pid || status != 0) LFAIL("wait");
    puts("PROJECT_NATIVE_PARITY_OK bytes=2097159");
    return 1;
#undef LFAIL
}

static int ocw1_write_buf(FILE *in, FILE *out, const char *path, const unsigned char *data, unsigned total,
                          unsigned cancel_after, unsigned *want_rc) {
    uint32_t req[3] = {htonl(0x4f435731), htonl((uint32_t)strlen(path)), htonl(total)};
    if (!fwrite(req, sizeof req, 1, in) || fputs(path, in) < 0 || fflush(in)) return 0;
    unsigned rc = 0, size = 0;
    char cwd_buf[128], msg[256];
    if (!read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &size)) return 0;
    if (size >= sizeof msg || (size && fread(msg, 1, size, out) != size)) return 0;
    if (rc != 0) {
        if (want_rc && rc == *want_rc) return 1;
        return 0;
    }
    unsigned off = 0;
    while (off < total) {
        if (cancel_after && off >= cancel_after) {
            uint32_t zero = 0;
            if (!fwrite(&zero, 4, 1, in) || fflush(in)) return 0;
            break;
        }
        unsigned chunk = total - off;
        if (chunk > 65536u) chunk = 65536u;
        uint32_t clen = htonl(chunk);
        if (!fwrite(&clen, 4, 1, in) || fwrite(data + off, 1, chunk, in) != chunk) return 0;
        off += chunk;
    }
    if (fflush(in)) return 0;
    if (!read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &size)) return 0;
    if (size >= sizeof msg || (size && fread(msg, 1, size, out) != size)) return 0;
    return want_rc ? (rc == *want_rc) : (rc == 0);
}

static int ocr1_read_verify(FILE *in, FILE *out, const char *path, const unsigned char *expected, unsigned want_len) {
    uint32_t req[2] = {htonl(0x4f435231), htonl((uint32_t)strlen(path))};
    if (!fwrite(req, sizeof req, 1, in) || fputs(path, in) < 0 || fflush(in)) return 0;
    unsigned rc = 0, size = 0;
    char cwd_buf[128];
    if (!read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &size) || rc != 0 || size != 4) return 0;
    uint32_t total_be = 0;
    if (fread(&total_be, 4, 1, out) != 1 || ntohl(total_be) != want_len) return 0;
    unsigned got = 0;
    static unsigned char chunk[65536];
    for (;;) {
        if (!read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &size) || rc != 0 || size > sizeof chunk) return 0;
        if (size == 0) break;
        if (got + size > want_len || fread(chunk, 1, size, out) != size) return 0;
        if (expected && memcmp(chunk, expected + got, size) != 0) return 0;
        got += size;
    }
    return got == want_len;
}

enum cli_result { CLI_FAILED, CLI_OK, CLI_OVERFLOW };
static long last_peak_kib;

static int run_elf_cli_large(const char *manifest_id, char *const extra[],
                             const unsigned char *in_buf, unsigned in_len,
                             unsigned char *out_buf, unsigned out_cap, unsigned *out_len) {
    int in_p[2], out_p[2], err_p[2], status = 0;
    if (pipe(in_p) || pipe(out_p) || pipe(err_p)) return 0;
    pid_t child = fork();
    if (child < 0) return 0;
    if (!child) {
        if (dup2(in_p[0], 0) < 0 || dup2(out_p[1], 1) < 0 || dup2(err_p[1], 2) < 0) _exit(93);
        close(in_p[0]); close(in_p[1]); close(out_p[0]); close(out_p[1]);
        close(err_p[0]); close(err_p[1]);
        if (setgid(1001) || setuid(1001) || access("/lib", W_OK) == 0) _exit(90);
        char *argv[12] = {"ignored", "--elf-run", (char *)manifest_id, "--", NULL};
        int pos = 4;
        for (int i = 0; extra && extra[i] && pos < 11; ++i) argv[pos++] = extra[i];
        argv[pos] = NULL;
        execve(LOADER, argv, (char *[]){NULL});
        _exit(92);
    }
    close(in_p[0]); close(out_p[1]); close(err_p[1]);
    // Write stdin in a forked helper so stdout cannot deadlock on large 1 MiB payloads.
    pid_t feeder = fork();
    if (feeder < 0) return 0;
    if (!feeder) {
        close(out_p[0]); close(err_p[0]);
        unsigned off = 0;
        while (off < in_len) {
            unsigned want = in_len - off;
            if (want > 65536u) want = 65536u;
            ssize_t w = write(in_p[1], in_buf + off, want);
            if (w <= 0) break;
            off += (unsigned)w;
        }
        close(in_p[1]);
        _exit(off == in_len ? 0 : 1);
    }
    close(in_p[1]);
    unsigned total = 0;
    ssize_t n;
    unsigned char extra_byte;
    for (;;) {
        unsigned want = out_cap - total;
        if (want > 65536u) want = 65536u;
        n = read(out_p[0], want ? out_buf + total : &extra_byte, want ? want : 1);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0 || !want) break;
        total += (unsigned)n;
    }
    close(out_p[0]); close(err_p[0]);
    int fstat_v = 0;
    struct rusage usage;
    if (waitpid(feeder, &fstat_v, 0) != feeder || wait4(child, &status, 0, &usage) != child) return 0;
    if (n < 0 || fstat_v != 0) return CLI_FAILED;
    last_peak_kib = usage.ru_maxrss;
    if (n > 0) return CLI_OVERFLOW;
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) return 0;
    *out_len = total;
    return 1;
}

static int check_interrupted_stream(void) {
    const char *work = "/work-kill";
    int pid, other, status;
    FILE *in, *out, *second_in, *second_out;
    if (!start_broker_pipe(work, &pid, &in, &out)) return 0;
    uint32_t req[] = {htonl(0x4f435731), htonl(9), htonl(1024)};
    unsigned rc, size;
    char cwd_buf[128], slot[128];
    snprintf(slot, sizeof slot, "%s/compat-stream-v1/.compat-%d", work, pid);
    if (!fwrite(req, sizeof req, 1, in) || fputs(GUEST_HOME "/out", in) < 0 || fflush(in) ||
        !read_ocs1_header(out, &rc, cwd_buf, sizeof cwd_buf, &size) || rc || size) return 0;
    uint32_t chunk[] = {htonl(4), 0};
    if (!fwrite(chunk, sizeof chunk, 1, in) || fflush(in)) return 0;
    if (!start_broker_pipe(work, &other, &second_in, &second_out) || access(slot, F_OK)) return 0;
    if (kill(pid, SIGKILL) || waitpid(pid, &status, 0) != pid || !WIFSIGNALED(status)) return 0;
    fclose(in); fclose(out);
    fclose(second_in); fclose(second_out);
    if (waitpid(other, &status, 0) != other || status || access(slot, F_OK)) return 0;
    if (!start_broker_pipe(work, &pid, &in, &out) || !access(slot, F_OK)) return 0;
    if (!send_cmd_expect(in, out, "ls /home", 0, "/home", "")) return 0;
    if (!ocw1_write_buf(in, out, GUEST_HOME "/out", (const unsigned char *)"ok", 2, 0, NULL)) return 0;
    fclose(in); fclose(out);
    if (waitpid(pid, &status, 0) != pid || status) return 0;
    puts("STREAM_RECONNECT_OK active_preserved=1 abandoned_removed=1 retry=1");
    return 1;
}

static int check_chunked_streams(void) {
    if (!check_interrupted_stream()) return 0;
    int pid = 0, status = 0;
    FILE *in = NULL, *out = NULL;
    if (!start_broker_pipe("/work-stream", &pid, &in, &out)) return 0;
    enum { file_limit = 4 * 1024 * 1024 };
    static unsigned char src[file_limit + 1];
    static unsigned char gz[file_limit];
    static unsigned char dec[file_limit];
    for (unsigned i = 0; i < sizeof src; ++i) src[i] = (unsigned char)('A' + (i % 26));
    src[sizeof src - 1] = '\n';

    // Boundary tests on OCR1/OCW1: 0, 65535, 65536, 65537, 256 KiB, 1 MiB.
    const unsigned sizes[] = {0, 65535, 65536, 65537, 256 * 1024, 1024 * 1024};
    for (unsigned i = 0; i < sizeof sizes / sizeof sizes[0]; ++i) {
        char path[64];
        snprintf(path, sizeof path, GUEST_HOME "/s%u", sizes[i]);
        if (!ocw1_write_buf(in, out, path, src, sizes[i], 0, NULL)) return 0;
        if (!ocr1_read_verify(in, out, path, src, sizes[i])) return 0;
    }
    // Duplicate destination refused with code 4 (File exists).
    unsigned want_exists = 4;
    if (!ocw1_write_buf(in, out, GUEST_HOME "/s65536", src, 65536, 0, &want_exists)) return 0;
    if (!ocw1_write_buf(in, out, GUEST_HOME "/S65536", src, 1, 0, &want_exists)) return 0;
    if (!ocr1_read_verify(in, out, GUEST_HOME "/s65536", src, 65536)) return 0;
    // Cancel mid-stream via chunkLen == 0 leaves no target file and keeps session alive.
    unsigned want_cancel = 1;
    if (!ocw1_write_buf(in, out, GUEST_HOME "/cancelled", src, 256 * 1024, 65536, &want_cancel)) return 0;
    if (!send_cmd_expect(in, out, "cat " GUEST_HOME "/cancelled", 1, "/home", "No such file or directory")) return 0;
    if (!send_cmd_expect(in, out, "pwd", 0, "/home", "/home")) return 0;

    // Measure each real ARM64 process separately from the broker and PID 1.
    const unsigned stream_sizes[] = {65535, 65536, 65537, 256 * 1024, 1024 * 1024, file_limit};
    for (unsigned i = 0; i < sizeof stream_sizes / sizeof stream_sizes[0]; ++i) {
        unsigned sz = stream_sizes[i];
        unsigned gz_len = 0, dec_len = 0;
        struct timespec start, end;
        if (clock_gettime(CLOCK_MONOTONIC, &start)) return 0;
        if (run_elf_cli_large("minigzip", NULL, src, sz, gz, sizeof gz, &gz_len) != CLI_OK) return 0;
        long compress_peak = last_peak_kib;
        if (gz_len < 18 || gz[0] != 0x1f || gz[1] != 0x8b) return 0;
        char *d_args[] = {"-d", NULL};
        if (run_elf_cli_large("minigzip", d_args, gz, gz_len, dec, sizeof dec, &dec_len) != CLI_OK) return 0;
        if (dec_len != sz || memcmp(dec, src, sz) != 0) return 0;
        char gz_path[64], dec_path[64];
        snprintf(gz_path, sizeof gz_path, GUEST_HOME "/mgz_%u.gz", sz);
        snprintf(dec_path, sizeof dec_path, GUEST_HOME "/mgz_%u.out", sz);
        if (!ocw1_write_buf(in, out, gz_path, gz, gz_len, 0, NULL)) return 0;
        if (!ocw1_write_buf(in, out, dec_path, dec, dec_len, 0, NULL)) return 0;
        if (!ocr1_read_verify(in, out, dec_path, src, sz)) return 0;
        if (clock_gettime(CLOCK_MONOTONIC, &end)) return 0;
        long us = (end.tv_sec - start.tv_sec) * 1000000L + (end.tv_nsec - start.tv_nsec) / 1000L;
        printf("ARM64_ROUNDTRIP bytes=%u gzip=%u elapsed_us=%ld compress_peak_kib=%ld decompress_peak_kib=%ld verified=1\n",
               sz, gz_len, us, compress_peak, last_peak_kib);
    }

    // A small valid compressed input can exceed the output budget by one byte.
    // Generate the fixture outside the broker, refuse it before OCW1 publication.
    unsigned fixture_len, refused_len = 0;
    char *inflate[] = {"-d", NULL};
    if (run_elf_cli_large("minigzip", NULL, src, sizeof src, gz, sizeof gz, &fixture_len) != CLI_OK ||
        run_elf_cli_large("minigzip", inflate, gz, fixture_len, dec, sizeof dec, &refused_len) != CLI_OVERFLOW ||
        refused_len || memcmp(dec, src, sizeof dec)) return 0;
    puts("ARM64_OUTPUT_REJECTED bytes=4194305");

    // Real ARM64 md2html --github on 256 KiB Markdown!
    static unsigned char md_in[256 * 1024];
    const char line[] = "# Heading\n\nParagraph text for chunked streaming verification.\n\n";
    unsigned line_len = (unsigned)strlen(line), mpos = 0;
    while (mpos + line_len <= sizeof md_in) { memcpy(md_in + mpos, line, line_len); mpos += line_len; }
    unsigned html_len = 0;
    char *md_args[] = {"--github", NULL};
    if (run_elf_cli_large("md2html", md_args, md_in, mpos, gz, sizeof gz, &html_len) != CLI_OK) return 0;
    if (html_len <= 65536u || memcmp(gz, "<h1>Heading</h1>\n", 17) != 0) return 0;
    if (!ocw1_write_buf(in, out, GUEST_HOME "/big.html", gz, html_len, 0, NULL)) return 0;
    if (!ocr1_read_verify(in, out, GUEST_HOME "/big.html", gz, html_len)) return 0;

    // 4 MiB exact write+read passes, and 4 MiB + 1 byte ends session cleanly (fatal 2) with zero file!
    static unsigned char four_mb[4u * 1024u * 1024u];
    four_mb[0] = 0x5a;
    four_mb[sizeof four_mb - 1] = 0xa5;
    if (!ocw1_write_buf(in, out, GUEST_HOME "/four_m", four_mb, sizeof four_mb, 0, NULL)) return 0;
    if (!ocr1_read_verify(in, out, GUEST_HOME "/four_m", four_mb, sizeof four_mb)) return 0;

    // Verify 4 MiB + 1 on OCW1 header returns fatal rc=2 and creates no file.
    uint32_t over[3] = {htonl(0x4f435731), htonl(11), htonl(4u * 1024u * 1024u + 1u)};
    if (!fwrite(over, sizeof over, 1, in) || fputs(GUEST_HOME "/overm", in) < 0 || fflush(in)) return 0;
    fclose(in); fclose(out);
    if (waitpid(pid, &status, 0) != pid || !WIFEXITED(status) || WEXITSTATUS(status) != 2) return 0;
    if (access("/work-stream/compat-lab-v1" GUEST_HOME "/overm", F_OK) == 0) return 0;
    printf("CHUNKED_STREAM_VM_OK md_html_bytes=%u four_mb=pass\n", html_len);
    return 1;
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
    if (!check_large_project_exchange()) { puts("large project exchange failed"); return 0; }
    if (!check_chunked_streams()) { puts("chunked stream exchange failed"); return 0; }
    if (!check_functions()) { puts("SQLite functions failed"); return 0; }
    if (!check_csv()) { puts("CSV queries failed"); return 0; }
    if (!check_limits()) { puts("stream limits failed"); return 0; }
    if (!check_tool(NORMAL, "crc32", USE_ZLIB, "123456789", 9, 0, "cbf43926\n", 9)) return 0;
    // Exercise generic ELF CLI loader (--check-elf & --elf-run) on unmodified upstream ELFs.
    {
        char *chk_args[] = {"ignored", "--check-elf", "lua54cli", NULL};
        char *env_clean[] = {NULL};
        char *env_dirty[] = {"LD_PRELOAD=bad.so", NULL};
        int st;
        pid_t p = fork();
        if (p == 0) { if (setgid(1001) || setuid(1001)) _exit(90); execve(LOADER, chk_args, env_clean); _exit(92); }
        if (p < 0 || waitpid(p, &st, 0) != p || !WIFEXITED(st) || WEXITSTATUS(st) != 0) return 0;
        p = fork();
        if (p == 0) { if (setgid(1001) || setuid(1001)) _exit(90); execve(LOADER, chk_args, env_dirty); _exit(92); }
        if (p < 0 || waitpid(p, &st, 0) != p || !WIFEXITED(st) || WEXITSTATUS(st) != 122) return 0;
        // Run unmodified Lua 5.4.9 CLI and prove kernel seccomp blocks io.open & os.execute.
        int out[2];
        if (pipe(out)) return 0;
        char *lua_args[] = {"ignored", "--elf-run", "lua54cli", "--", "-e",
                            "local f=io.open('/etc/passwd'); assert(not f); print(6*7)", NULL};
        p = fork();
        if (p == 0) {
            dup2(out[1], 1); close(out[0]); close(out[1]);
            if (setgid(1001) || setuid(1001)) _exit(90);
            execve(LOADER, lua_args, env_clean);
            _exit(92);
        }
        close(out[1]);
        char buf[64] = {0};
        ssize_t n = read(out[0], buf, sizeof buf - 1);
        close(out[0]);
        if (p < 0 || waitpid(p, &st, 0) != p || !WIFEXITED(st) || WEXITSTATUS(st) != 0 ||
            n != 3 || memcmp(buf, "42\n", 3)) return 0;
    }
    // Verify unmodified md4c 0.5.2 md2html CLI (--check-elf, env rejection, stdin render, seccomp openat denial).
    {
        char *chk_args[] = {"ignored", "--check-elf", "md2html", NULL};
        char *env_clean[] = {NULL};
        char *env_dirty[] = {"LD_PRELOAD=bad.so", NULL};
        int st;
        pid_t p = fork();
        if (p == 0) { if (setgid(1001) || setuid(1001)) _exit(90); execve(LOADER, chk_args, env_clean); _exit(92); }
        if (p < 0 || waitpid(p, &st, 0) != p || !WIFEXITED(st) || WEXITSTATUS(st) != 0) return 0;
        p = fork();
        if (p == 0) { if (setgid(1001) || setuid(1001)) _exit(90); execve(LOADER, chk_args, env_dirty); _exit(92); }
        if (p < 0 || waitpid(p, &st, 0) != p || !WIFEXITED(st) || WEXITSTATUS(st) != 122) return 0;
        int in_pipe[2], out_pipe[2];
        if (pipe(in_pipe) || pipe(out_pipe)) return 0;
        char *md_args[] = {"ignored", "--elf-run", "md2html", "--", "--github", NULL};
        p = fork();
        if (p == 0) {
            dup2(in_pipe[0], 0); dup2(out_pipe[1], 1);
            close(in_pipe[0]); close(in_pipe[1]); close(out_pipe[0]); close(out_pipe[1]);
            if (setgid(1001) || setuid(1001)) _exit(90);
            execve(LOADER, md_args, env_clean);
            _exit(92);
        }
        close(in_pipe[0]); close(out_pipe[1]);
        const char md_in[] = "# Hi\n\n- [x] ok\n";
        const char md_expect[] = "<h1>Hi</h1>\n<ul>\n<li class=\"task-list-item\"><input type=\"checkbox\" class=\"task-list-item-checkbox\" disabled checked>ok</li>\n</ul>\n";
        if (write(in_pipe[1], md_in, sizeof md_in - 1) != (ssize_t)(sizeof md_in - 1)) return 0;
        close(in_pipe[1]);
        char buf[256] = {0};
        size_t total = 0;
        ssize_t n;
        while (total < sizeof buf - 1 && (n = read(out_pipe[0], buf + total, sizeof buf - 1 - total)) > 0) total += n;
        close(out_pipe[0]);
        if (p < 0 || waitpid(p, &st, 0) != p || !WIFEXITED(st) || WEXITSTATUS(st) != 0 ||
            total != sizeof md_expect - 1 || memcmp(buf, md_expect, total)) return 0;
        // Confirm seccomp denies opening /etc/passwd via fopen.
        char *deny_args[] = {"ignored", "--elf-run", "md2html", "--", "/etc/passwd", NULL};
        p = fork();
        if (p == 0) {
            int dn = open("/dev/null", 2);
            if (dn >= 0) { dup2(dn, 0); dup2(dn, 1); dup2(dn, 2); if (dn > 2) close(dn); }
            if (setgid(1001) || setuid(1001)) _exit(90);
            execve(LOADER, deny_args, env_clean);
            _exit(92);
        }
        if (p < 0 || waitpid(p, &st, 0) != p || !WIFEXITED(st) || WEXITSTATUS(st) == 0) return 0;
    }
    // Python zlib.compress(b'{"x":1}', level=6, wbits=31) on Linux.
    const char gzip[] = "\x1f\x8b\x08\x00\x00\x00\x00\x00\x00\x03\xab\x56\xaa\x50"
                        "\xb2\x32\xac\x05\x00\x5c\x59\xeb\x3b\x07\x00\x00\x00";
    const char pretty[] = "{\n  \"x\": 1\n}\n";
    const char malformed[] = "gunzip: invalid gzip stream\n";
    const char invalid_json[] = "json: invalid document\n";
    const char *tools[] = {"json", "gzip", "gunzip", "crc32", "sha3sum", "query", "csvsql", "base64", "unbase64"};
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
    if (chdir("/")) return 0;
    // Also verify missing liborchestella_md4c.so fails closed on --check-elf md2html.
    if (!rename("/lib/liborchestella_md4c.so", "/liborchestella_md4c.so")) {
        int st = 0;
        char *chk_args[] = {"ignored", "--check-elf", "md2html", NULL};
        char *env_clean[] = {NULL};
        pid_t p = fork();
        if (p == 0) {
            int dn = open("/dev/null", 2);
            if (dn >= 0) { dup2(dn, 1); dup2(dn, 2); if (dn > 2) close(dn); }
            if (setgid(1001) || setuid(1001)) _exit(90);
            execve(LOADER, chk_args, env_clean);
            _exit(92);
        }
        if (p < 0 || waitpid(p, &st, 0) != p || !WIFEXITED(st) || WEXITSTATUS(st) == 0) return 0;
        if (rename("/liborchestella_md4c.so", "/lib/liborchestella_md4c.so")) return 0;
    } else return 0;
    return !rename(SQLFUNCS, "/liborchestella_sqlfuncs.so") &&
           check_tool(MISSING_IMAGE, "base64", 0, NULL, 0, 127, "", 0) &&
           check_tool(MISSING_IMAGE, "csvsql", 0, NULL, 0, 127, "", 0) &&
           check_tool(NORMAL, "crc32", USE_ZLIB, "", 0, 0, "00000000\n", 9) &&
           !rename("/liborchestella_sqlfuncs.so", SQLFUNCS) &&
           !rename(ZLIB, "/liborchestella_zlib.so") &&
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
