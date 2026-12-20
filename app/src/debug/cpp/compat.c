#include "compat_root.h"
#include <asm/signal.h>
#include <linux/time.h>
#include <linux/utsname.h>
#include <stddef.h>

#define COMMAND_CAP 4096
#define MAX_ARGS 64
#define FRAME_MAGIC 0x4f435331u  // OCS1

static char wc_path[4096];
static char output[65536];
static unsigned used;

static void append(const char *s) {
    while (*s && used < sizeof(output)) output[used++] = *s++;
}

static void number(unsigned long n) {
    char text[21];
    text[decimal(text, n)] = 0;
    append(text);
}

static int read_all(char *p, unsigned n) {
    while (n) {
        long count = read_some(0, p, n);
        if (count <= 0) return 0;
        p += count;
        n -= count;
    }
    return 1;
}

// Network byte order. Lengths frame binary output (including NULs), so cat
// can never inject a command or fake the boundary of the next response.
static int respond(int status) {
    unsigned cwd_size = length(cwd);
    uint32_t header[] = {
        __builtin_bswap32(FRAME_MAGIC), __builtin_bswap32(status),
        __builtin_bswap32(cwd_size), __builtin_bswap32(used),
    };
    return write_all(1, (const char *)header, sizeof(header)) == 0 &&
           write_all(1, cwd, cwd_size) == 0 && write_all(1, output, used) == 0;
}

static int describe_error(int rc) {
    used = 0;
    switch (-rc) {
        case EINVAL: append("Invalid arguments. Try help."); return 2;
        case ENOENT: append("No such file or directory"); break;
        case ENOTDIR: append("Not a directory"); break;
        case EEXIST: append("File exists"); break;
        case EFBIG: append("File or output too large"); break;
        case ENAMETOOLONG: append("Path too long"); break;
        case EROFS: append("Only /home and /tmp are writable"); break;
        case ELOOP:
        case EPERM: append("Path refused"); break;
        default: append("Linux errno "); number(-rc); break;
    }
    return 1;
}

static void identity(void) {
    append("uid="); number(sys(getuid, 0, 0, 0, 0));
    append(" gid="); number(sys(getgid, 0, 0, 0, 0));
    append(" pid="); number(sys(getpid, 0, 0, 0, 0));
}

static int uname_command(const char *option) {
    struct new_utsname info;
    int rc = sys(uname, &info, 0, 0, 0);
    if (rc < 0) return rc;
    if (equal(option, "-m")) append(info.machine);
    else if (equal(option, "-r")) append(info.release);
    else if (equal(option, "-s")) append(info.sysname);
    else if (equal(option, "-a") || equal(option, "-srm")) {
        append(info.sysname); append(" ");
        if (equal(option, "-a")) { append(info.nodename); append(" "); }
        append(info.release); append(" ");
        if (equal(option, "-a")) { append(info.version); append(" "); }
        append(info.machine);
    } else return -EINVAL;
    return 0;
}

struct dirent64 {
    uint64_t ino;
    int64_t offset;
    uint16_t size;
    uint8_t type;
    char name[];
};

static int list_directory(int fd) {
    _Alignas(struct dirent64) char entries[4096];
    for (;;) {
        long n = sys(getdents64, fd, entries, sizeof(entries), 0);
        if (n <= 0) return (int)n;
        for (long pos = 0; pos < n;) {
            const struct dirent64 *entry = (const struct dirent64 *)(entries + pos);
            const long head = offsetof(struct dirent64, name);
            if (n - pos <= head || entry->size <= head || entry->size > n - pos ||
                entry->size % _Alignof(struct dirent64)) return -EIO;
            // Account for kernel record padding; keep the name inside the record.
            long len = 0;
            while (len < entry->size - head && entry->name[len]) ++len;
            if (len >= entry->size - head) return -EIO;
            if (!equal(entry->name, ".") && !equal(entry->name, "..")) {
                if (used + (unsigned)len + 1 > sizeof(output)) return -EFBIG;
                append(entry->name); append("\n");
            }
            pos += entry->size;
        }
    }
}

static int read_file(int fd) {
    while (used < sizeof(output)) {
        long count = read_some(fd, output + used, sizeof(output) - used);
        if (count <= 0) return (int)count;
        used += count;
    }
    char extra;
    return read_some(fd, &extra, 1) == 0 ? 0 : -EFBIG;
}

// argv[0] is the absolute nativeLibraryDir path supplied by CompatSession.
// The user cannot supply a program, a search path, or an environment.
static int locate_wc(const char *self) {
    static const char suffix[] = "liborchestella_wc.so";
    unsigned n = length(self);
    while (n && self[n - 1] != '/') --n;
    if (self[0] != '/' || n + sizeof(suffix) > sizeof(wc_path) ||
        !equal(self + n, "liborchestella_compat.so")) return -EINVAL;
    for (unsigned i = 0; i < n; ++i) wc_path[i] = self[i];
    for (unsigned i = 0; i < sizeof(suffix); ++i) wc_path[n + i] = suffix[i];
    return 0;
}

// clone(SIGCHLD) is the fork equivalent on arm64. The independent Linux wc
// gets a regular file on stdin, a pipe on stdout and no open directory FDs.
static int run_wc(int fd, const char *option) {
    int pipe[2];
    int rc = sys(pipe2, pipe, O_CLOEXEC, 0, 0);
    if (rc < 0) return rc;
    long pid = sys(clone, SIGCHLD, 0, 0, 0);
    if (pid == 0) {
        const char *args[] = {"wc", option, NULL};
        const char *env[] = {NULL};
        if (sys(dup3, fd, 0, 0, 0) < 0 || sys(dup3, pipe[1], 1, 0, 0) < 0) finish(126);
        sys(execve, wc_path, args, env, 0);
        finish(126);
    }
    close_fd(pipe[1]);
    if (pid > 0) rc = read_file(pipe[0]);
    close_fd(pipe[0]);
    if (pid < 0) return (int)pid;
    int status;
    long result;
    do {
        result = sys(wait4, pid, &status, 0, 0);
    } while (result == -EINTR);
    if (result < 0) return (int)result;
    if (rc < 0 || !status) return rc;
    used = 0;
    if (status & 127) {
        append("wc terminated by signal "); number(status & 127);
        return 128 + (status & 127);
    }
    int code = (status >> 8) & 255;
    append(code == 126 ? "Cannot start packaged Linux wc" : "wc [-l|-w|-c] FILE");
    return code;
}

static int benchmark(void) {
    struct timespec start, end;
    int rc = sys(clock_gettime, CLOCK_MONOTONIC, &start, 0, 0);
    if (rc < 0) return rc;
    unsigned long total = 0;
    for (unsigned i = 0; i < 1000; ++i) {
        int fd = guest_open("/etc/os-release", READ_FILE);
        if (fd < 0) return fd;
        char buf[256];
        long count = read_some(fd, buf, sizeof(buf));
        close_fd(fd);
        if (count <= 0) return count < 0 ? (int)count : -EIO;
        total += count;
    }
    rc = sys(clock_gettime, CLOCK_MONOTONIC, &end, 0, 0);
    if (rc < 0) return rc;
    long ns = (end.tv_sec - start.tv_sec) * 1000000000L + end.tv_nsec - start.tv_nsec;
    append("1000 mapped open/read/close iterations, ");
    number(total); append(" bytes, "); number(ns / 1000); append(" us");
    return 0;
}

// A deliberately small command language. No expansion, pipelines, scripts or
// fallback to a host shell. Redirection is limited to "echo ... > FILE".
static int parse(char *line, char **args, int *redirect) {
    int count = 0;
    char *out = line;
    while (*line) {
        while (*line == ' ' || *line == '\t') ++line;
        if (!*line) break;
        if (count == MAX_ARGS) return -EINVAL;
        if (*line == '>') {
            if (*redirect >= 0) return -EINVAL;
            *redirect = count;
            ++line;
            continue;
        }
        args[count++] = out;
        char quote = 0;
        while (*line) {
            char c = *line++;
            if (quote) {
                if (c == quote) quote = 0;
                else *out++ = c;
            } else if (c == '\'' || c == '"') quote = c;
            else if (c == ' ' || c == '\t') break;
            else if (c == '>' || c == '<' || c == '|' || c == ';' || c == '&') return -EINVAL;
            else *out++ = c;
        }
        if (quote) return -EINVAL;
        *out++ = 0;
    }
    if (count == 0 || (*redirect >= 0 &&
        (*redirect != count - 1 || *redirect == 0 || !equal(args[0], "echo")))) return -EINVAL;
    return count;
}

static int execute(char *line) {
    char *args[MAX_ARGS];
    int redirect = -1;
    int n = parse(line, args, &redirect);
    if (n < 0) return n;
    const char *cmd = args[0];
    if (n != 1 && (equal(cmd, "help") || equal(cmd, "pwd") || equal(cmd, "bench"))) return -EINVAL;
    if (equal(cmd, "help")) {
        append("pwd | cd [DIR] | ls [DIR] | mkdir DIR | cat FILE\n"
               "echo TEXT [> FILE] | wc [-l|-w|-c] FILE\n"
               "id [-u|-g] | uname [-a|-s|-r|-m|-srm] | bench\n"
               "Writable: /home, /tmp. Packaged Linux ELF: wc.");
        return 0;
    }
    if (equal(cmd, "uname")) return n > 2 ? -EINVAL : uname_command(n == 2 ? args[1] : "-s");
    if (equal(cmd, "id")) {
        if (n == 1) identity();
        else if (n == 2 && equal(args[1], "-u")) number(sys(getuid, 0, 0, 0, 0));
        else if (n == 2 && equal(args[1], "-g")) number(sys(getgid, 0, 0, 0, 0));
        else return -EINVAL;
        return 0;
    }
    if (equal(cmd, "bench")) return benchmark();
    if (equal(cmd, "pwd")) { append(cwd); return 0; }
    if (equal(cmd, "cd")) return n > 2 ? -EINVAL : change_directory(n == 2 ? args[1] : "/home");
    if (equal(cmd, "mkdir")) return n == 2 ? guest_open(args[1], MAKE_DIRECTORY) : -EINVAL;
    if (equal(cmd, "echo")) {
        int end = redirect < 0 ? n : redirect;
        for (int i = 1; i < end; ++i) {
            if (i > 1) append(" ");
            append(args[i]);
        }
        append("\n");
        if (redirect < 0) return 0;
        int fd = guest_open(args[redirect], WRITE_FILE);
        if (fd < 0) return fd;
        int rc = write_all(fd, output, used);
        used = 0;
        close_fd(fd);
        return rc;
    }
    int ls = equal(cmd, "ls");
    int wc = equal(cmd, "wc");
    if (ls || wc || equal(cmd, "cat")) {
        if ((!ls && n == 1) || n > (wc ? 3 : 2)) return -EINVAL;
        int fd = guest_open(n == 1 ? "." : args[n - 1], ls ? DIRECTORY : READ_FILE);
        if (fd < 0) return fd;
        int rc = ls ? list_directory(fd) : wc ? run_wc(fd, n == 3 ? args[1] : NULL) : read_file(fd);
        close_fd(fd);
        return rc;
    }
    append("Command not found. Try help.");
    return 127;
}

static int run(int argc, char **argv) {
    int rc = argc == 1 ? locate_wc(argv[0]) : -EINVAL;
    if (!rc) rc = init_root();
    if (!rc) rc = uname_command("-srm");
    if (rc < 0) {
        respond(describe_error(rc));
        return 1;
    }
    append(" | "); identity();
    append("\nShared kernel, packaged commands only. Type help.");
    if (!respond(0)) return 1;

    uint32_t header;
    char line[COMMAND_CAP + 1];
    while (read_all((char *)&header, sizeof(header))) {
        unsigned n = __builtin_bswap32(header);
        if (!n || n > COMMAND_CAP || !read_all(line, n)) return 2;
        line[n] = 0;
        used = 0;
        rc = 0;
        for (unsigned i = 0; i < n; ++i) {
            if ((unsigned char)line[i] < ' ' && line[i] != '\t') rc = -EINVAL;
        }
        if (!rc) rc = execute(line);
        if (!respond(rc < 0 ? describe_error(rc) : rc)) return 1;
    }
    return 0;
}
