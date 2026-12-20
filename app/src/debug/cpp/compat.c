#include "compat_root.h"
#include <asm/signal.h>
#include <linux/prctl.h>
#include <linux/time.h>
#include <linux/utsname.h>
#include <stddef.h>

#define COMMAND_CAP 4096
#define MAX_ARGS 64
#define FRAME_MAGIC 0x4f435331u  // OCS1

static char wc_path[4096];
static char lua_path[4096];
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

// Resolve only compile-time names beside the APK-installed session ELF.
// No user-supplied program paths, environment, search path or host shell.
static int locate(const char *self, const char *suffix, char *path) {
    unsigned n = length(self);
    while (n && self[n - 1] != '/') --n;
    if (self[0] != '/' || n + length(suffix) >= sizeof(wc_path) ||
        !equal(self + n, "liborchestella_compat.so")) return -EINVAL;
    for (unsigned i = 0; i < n; ++i) path[i] = self[i];
    do { path[n++] = *suffix; } while (*suffix++);
    return 0;
}

// The only consumer of buffered pipe input is wc. It consumes the entire
// stream before writing its short response, so the two pipes cannot deadlock.
static int run_tool(const char *path, const char **args, int fd, int data, int feed) {
    int out[2], in[2];
    int rc = sys(pipe2, out, O_CLOEXEC, 0, 0);
    if (rc < 0) return rc;
    if (feed) {
        rc = sys(pipe2, in, O_CLOEXEC, 0, 0);
        if (rc < 0) {
            close_fd(out[0]); close_fd(out[1]);
            return rc;
        }
        fd = in[0];
    }
    long parent = sys(getpid, 0, 0, 0, 0);
    long pid = sys(clone, SIGCHLD, 0, 0, 0);
    if (pid == 0) {
        const char *env[] = {NULL};
        if (sys(prctl, PR_SET_PDEATHSIG, SIGKILL, 0, 0) < 0 ||
            sys(getppid, 0, 0, 0, 0) != parent) finish(126);
        if (fd < 0) close_fd(0);
        else if (sys(dup3, fd, 0, 0, 0) < 0) finish(126);
        if (sys(dup3, out[1], 1, 0, 0) < 0 ||
            (data >= 0 && sys(dup3, data, 3, 0, 0) < 0)) finish(126);
        sys(execve, path, args, env, 0);
        finish(126);
    }
    close_fd(out[1]);
    if (feed) {
        close_fd(in[0]);
        if (pid > 0) rc = write_all(in[1], output, used);
        close_fd(in[1]);
    }
    used = 0;
    if (pid > 0 && !rc) rc = read_file(out[0]);
    close_fd(out[0]);
    if (pid < 0) return (int)pid;
    if (rc == -EFBIG) sys(kill, pid, SIGKILL, 0, 0);
    int status;
    long result;
    do {
        result = sys(wait4, pid, &status, 0, 0);
    } while (result == -EINTR);
    if (result < 0) return (int)result;
    if (!status || rc == -EFBIG) return rc;
    if ((status & 127) && (status & 127) != SIGALRM) {
        used = 0;
        append(args[0]); append(" terminated by signal "); number(status & 127);
        return 128 + (status & 127);
    }
    int code = (status & 127) ? 124 : (status >> 8) & 255;
    if (code == 123) return -EFBIG;
    if (code == 124) { used = 0; append("Lua execution limit exceeded"); }
    if (code == 126) { append("Cannot start packaged Linux "); append(args[0]); }
    if (code == 2) append("Invalid command arguments. Try help.");
    return code;
}

static int run_lua(int n, char **args, const char *input) {
    if (n < 2) return -EINVAL;
    const char *argv[MAX_ARGS + 2];
    unsigned count = 0;
    argv[count++] = "lua";
    if (input) argv[count++] = "--input";
    int fd = -1;
    if (equal(args[1], "-v") || equal(args[1], "--license")) {
        if (input || n != 2) return -EINVAL;
        argv[count++] = args[1];
    } else if (equal(args[1], "-e")) {
        if (n < 3) return -EINVAL;
        argv[count++] = "-e";
    } else {
        if (args[1][0] == '-') return -EINVAL;
        char path[PATH_CAP];
        int rc = normalize(args[1], path);
        if (rc < 0) return rc;
        if (!starts_with(path, "/home/") && !starts_with(path, "/tmp/")) return -EPERM;
        fd = open_normalized(path, READ_FILE);
        if (fd < 0) return fd;
        argv[count++] = "-";
    }
    for (int i = 2; i < n; ++i) argv[count++] = args[i];
    argv[count] = NULL;
    int data = input ? guest_open(input, READ_FILE) : -1;
    int rc = input && data < 0 ? data : run_tool(lua_path, argv, fd, data, 0);
    if (data >= 0) close_fd(data);
    if (fd >= 0) close_fd(fd);
    return rc;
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

// Operators are recognized only outside quotes and after a space. No
// substitutions, shell fallback, implicit execution or arbitrary pipelines.
struct Command {
    char *args[MAX_ARGS];
    int count;
    const char *input, *redirect, *wc;
};

static int parse(char *line, struct Command *command) {
    int count = 0, read = -1, write = -1, pipe = -1;
    char *out = line;
    while (*line) {
        while (*line == ' ' || *line == '\t') ++line;
        if (!*line) break;
        if (count == MAX_ARGS) return -EINVAL;
        if (*line == '>' || *line == '<' || *line == '|') {
            if (!count || write >= 0) return -EINVAL;
            if (*line == '>') write = count;
            else if (*line == '|' && pipe < 0) pipe = count;
            else if (*line == '<' && read < 0 && pipe < 0) read = count;
            else return -EINVAL;
            ++line;
            continue;
        }
        command->args[count++] = out;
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
    if (!count) return -EINVAL;
    if (write >= 0) {
        if (write != count - 1) return -EINVAL;
        command->redirect = command->args[--count];
    }
    if (pipe >= 0) {
        if ((count != pipe + 1 && count != pipe + 2) ||
            !equal(command->args[pipe], "wc")) return -EINVAL;
        const char *option = count == pipe + 1 ? "" : command->args[pipe + 1];
        if (*option && !equal(option, "-w") && !equal(option, "-l") &&
            !equal(option, "-c")) return -EINVAL;
        command->wc = option;
        count = pipe;
    }
    if (read >= 0) {
        if (read != count - 1 || !equal(command->args[0], "lua")) return -EINVAL;
        command->input = command->args[--count];
    }
    command->count = count;
    return 0;
}

static int save_output(const char *name) {
    int fd = guest_open(name, WRITE_FILE);
    if (fd < 0) return fd;
    int rc = write_all(fd, output, used);
    used = 0;
    close_fd(fd);
    return rc;
}

static int hex_digit(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

// Multi-line editor transport within the existing one-command frame.
static int writehex(const char *path, const char *hex) {
    unsigned size = length(hex);
    if (!size || size > 3800 || (size & 1)) return -EINVAL;
    for (unsigned i = 0; i < size; i += 2) {
        int hi = hex_digit(hex[i]), lo = hex_digit(hex[i + 1]);
        if (hi < 0 || lo < 0 || !(hi | lo)) return -EINVAL;
        output[used++] = (char)((hi << 4) | lo);
    }
    return save_output(path);
}

static int dispatch(int n, char **args, const char *input) {
    const char *cmd = args[0];
    if (n != 1 && (equal(cmd, "help") || equal(cmd, "pwd") || equal(cmd, "bench"))) return -EINVAL;
    if (equal(cmd, "help")) {
        append("pwd | cd [DIR] | ls [DIR] | mkdir DIR | cat FILE\n"
               "echo TEXT [> FILE] | wc [-l|-w|-c] FILE\n"
               "id [-u|-g] | uname [-a|-s|-r|-m|-srm] | bench\n"
               "lua -v | lua --license | lua SCRIPT [ARGS] | lua -e 'CODE'\n"
               "Lua: < FILE supplies input(), arg[1] is the first argument.\n"
               "Use | wc [-l|-w|-c] or > FILE after a command.\n"
               "Write under /home or /tmp. Lua source, input and output: 64 KiB each.");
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
    if (equal(cmd, "lua")) return run_lua(n, args, input);
    if (equal(cmd, "writehex")) return n == 3 ? writehex(args[1], args[2]) : -EINVAL;
    if (equal(cmd, "echo")) {
        for (int i = 1; i < n; ++i) {
            if (i > 1) append(" ");
            append(args[i]);
        }
        append("\n");
        return 0;
    }
    int ls = equal(cmd, "ls");
    int wc = equal(cmd, "wc");
    if (ls || wc || equal(cmd, "cat")) {
        if ((!ls && n == 1) || n > (wc ? 3 : 2)) return -EINVAL;
        int fd = guest_open(n == 1 ? "." : args[n - 1], ls ? DIRECTORY : READ_FILE);
        if (fd < 0) return fd;
        const char *argv[] = {"wc", n == 3 ? args[1] : NULL, NULL};
        int rc = ls ? list_directory(fd) : wc ? run_tool(wc_path, argv, fd, -1, 0) : read_file(fd);
        close_fd(fd);
        return rc;
    }
    append("Command not found. Try help.");
    return 127;
}

static int execute(char *line) {
    struct Command command;
    command.input = command.redirect = command.wc = NULL;
    int rc = parse(line, &command);
    if (rc < 0) return rc;
    const char *cmd = command.args[0];
    if ((command.wc || command.redirect) &&
        (equal(cmd, "cd") || equal(cmd, "mkdir") || equal(cmd, "writehex"))) return -EINVAL;
    rc = dispatch(command.count, command.args, command.input);
    if (!rc && command.wc) {
        const char *argv[] = {"wc", *command.wc ? command.wc : NULL, NULL};
        rc = run_tool(wc_path, argv, -1, -1, 1);
    }
    return !rc && command.redirect ? save_output(command.redirect) : rc;
}

static int run(int argc, char **argv) {
    // A consumer may fail exec before we finish feeding it.
    uint64_t blocked = 1ULL << (SIGPIPE - 1);
    int rc = sys(rt_sigprocmask, SIG_BLOCK, &blocked, 0, sizeof(blocked));
    if (!rc) rc = argc == 1 ? locate(argv[0], "liborchestella_wc.so", wc_path) : -EINVAL;
    if (!rc) rc = locate(argv[0], "liborchestella_lua.so", lua_path);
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
