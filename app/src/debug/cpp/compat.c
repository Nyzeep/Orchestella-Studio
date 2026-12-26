#include "compat_root.h"
#include "compat_seccomp.h"
#include <asm/signal.h>
#include <linux/prctl.h>
#include <linux/time.h>
#include <linux/utsname.h>
#include <stddef.h>

#define COMMAND_CAP 4096
#define MAX_ARGS 64
#define FRAME_MAGIC 0x4f435331u  // OCS1
#define TOOL_COMMAND 0x4f435431u // OCT1: caller can service bounded tool requests
#define APP_REQUEST 0x4f434131u  // OCA1
#define CLI_REQUEST 0x4f434331u  // OCC1: bounded upstream elf-cli-v1 invocation
#define FILE_REQUEST 0x4f434631u // OCF1
#define BINARY_REQUEST 0x4f434231u // OCB1
#define TRANSFER_REQUEST 0x4f435831u // OCX1
#define PROJECT_REQUEST 0x4f435031u // OCP1
#define READ_REQUEST 0xffffffffu

static char wc_path[4096];
static char lua_path[4096];
static char output[65536];
static unsigned used;
static int tool_channel;

static void append(const char *s) {
    while (*s && used < sizeof(output)) output[used++] = *s++;
}

static void number(unsigned long n) {
    char text[21];
    text[decimal(text, n)] = 0;
    append(text);
}

#include "compat_filters.h"

static int read_exact(int fd, char *p, unsigned n) {
    while (n) {
        long count = read_some(fd, p, n);
        if (count <= 0) return 0;
        p += count;
        n -= count;
    }
    return 1;
}

static int read_all(char *p, unsigned n) {
    return read_exact(0, p, n);
}

// Network byte order. Lengths frame binary output (including NULs), so cat
// can never inject a command or fake the boundary of the next response.
static int respond_bytes(int status, const char *data, unsigned size) {
    unsigned cwd_size = length(cwd);
    uint32_t header[] = {
        __builtin_bswap32(FRAME_MAGIC), __builtin_bswap32(status),
        __builtin_bswap32(cwd_size), __builtin_bswap32(size),
    };
    return write_all(1, (const char *)header, sizeof(header)) == 0 &&
           write_all(1, cwd, cwd_size) == 0 && write_all(1, data, size) == 0;
}

static int respond(int status) {
    return respond_bytes(status, output, used);
}

static int describe_error(int rc) {
    used = 0;
    switch (-rc) {
        case EINVAL: append("Invalid arguments. Try help."); return 2;
        case ENOENT: append("No such file or directory"); break;
        case ENOTDIR: append("Not a directory"); break;
        case ENOTEMPTY: append("Directory not empty"); break;
        case EBUSY: append("Directory in use"); break;
        case ENOSPC: append("No space left"); break;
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

// Match PhoneDocuments and CompatFiles. OCX1 accepts a single leaf, never a
// command, a cwd-relative path or a name containing terminal control bytes.
static int transfer_name(const char *name) {
    if (!*name) return 0;
    for (unsigned i = 0; name[i]; ++i) {
        char c = name[i];
        if (i >= 60) return 0;
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) continue;
        if (!i || (c != '.' && c != '-' && c != '_')) return 0;
        if (c == '.' && (!name[i + 1] || name[i + 1] == '.')) return 0;
    }
    return 1;
}

struct Directory {
    _Alignas(struct dirent64) char entries[4096];
    long pos, count;
};

// A name remains valid until the next call. All directory consumers check
// the record boundary and skip only the two kernel navigation entries.
static int next_name(int fd, struct Directory *d, const char **name) {
    for (;;) {
        if (d->pos == d->count) {
            d->count = sys(getdents64, fd, d->entries, sizeof(d->entries), 0);
            if (d->count <= 0) return (int)d->count;
            d->pos = 0;
        }
        const struct dirent64 *entry = (const struct dirent64 *)(d->entries + d->pos);
        const long head = offsetof(struct dirent64, name);
        long left = d->count - d->pos;
        if (left <= head || entry->size <= head || entry->size > left ||
            entry->size % _Alignof(struct dirent64)) return -EIO;
        long len = 0;
        while (len < entry->size - head && entry->name[len]) ++len;
        if (!len || len >= entry->size - head) return -EIO;
        d->pos += entry->size;
        if (equal(entry->name, ".") || equal(entry->name, "..")) continue;
        *name = entry->name;
        return (int)len;
    }
}

static int list_directory(int fd, int for_transfer) {
    struct Directory d;
    d.pos = d.count = 0;
    const char *name;
    int len;
    while ((len = next_name(fd, &d, &name)) > 0) {
        if (for_transfer && (!transfer_name(name) || check_leaf(fd, name, 0))) continue;
        if (used + (unsigned)len + 1 > sizeof(output)) return -EFBIG;
        append(name); append("\n");
    }
    return len;
}

#include "compat_projects.h"
#include "compat_stream.h"

static int read_file(int fd) {
    while (used < sizeof(output)) {
        long count = read_some(fd, output + used, sizeof(output) - used);
        if (count <= 0) return (int)count;
        used += count;
    }
    char extra;
    return read_some(fd, &extra, 1) == 0 ? 0 : -EFBIG;
}

static int read_named(const char *name) {
    int fd = guest_open(name, READ_FILE);
    if (fd < 0) return fd;
    int rc = read_file(fd);
    close_fd(fd);
    return rc;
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

// wc and Lua consume all input before producing output. Feed only those
// protocols: a program which writes before reading could deadlock here.
enum Feed { NO_FEED, FEED_STDIN, FEED_DATA };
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
        if (feed == FEED_DATA) data = in[0];
        else fd = in[0];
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
        close_fd(2);
        if (data < 0) close_fd(3);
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
    // Closing the reader stops further output. Lua also has its independent
    // wall timer, so the broker needs no permission to signal other processes.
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
    if (code == ISOLATION_FAILURE) { used = 0; append("Required tool restrictions unavailable"); }
    if (code == 123) return -EFBIG;
    if (code == 124) { used = 0; append("Lua execution limit exceeded"); }
    if (code == 126) { append("Cannot start packaged Linux "); append(args[0]); }
    if (code == 2) append("Invalid command arguments. Try help.");
    return code;
}

static int run_lua(int n, char **args, const char *input, int piped) {
    if (n < 2) return -EINVAL;
    const char *argv[MAX_ARGS + 2];
    unsigned count = 0;
    argv[count++] = "lua";
    if (input || piped) argv[count++] = "--input";
    int fd = -1;
    if (equal(args[1], "-v") || equal(args[1], "--license")) {
        if (input || piped || n != 2) return -EINVAL;
        argv[count++] = args[1];
    } else if (equal(args[1], "-e")) {
        if (n < 3) return -EINVAL;
        argv[count++] = "-e";
    } else {
        if (args[1][0] == '-') return -EINVAL;
        char path[PATH_CAP];
        int rc = normalize(args[1], path);
        if (rc < 0) return rc;
        if (!writable(path)) return -EPERM;
        fd = open_normalized(path, READ_FILE);
        if (fd < 0) return fd;
        argv[count++] = "-";
    }
    for (int i = 2; i < n; ++i) argv[count++] = args[i];
    argv[count] = NULL;
    int data = input ? guest_open(input, READ_FILE) : -1;
    int rc = input && data < 0 ? data : run_tool(lua_path, argv, fd, data, piped ? FEED_DATA : NO_FEED);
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

static int broker_save(const char *name, int append_mode) {
    if (!append_mode) {
        int rc = publish_file(name, output, used, REPLACE_FILE);
        used = 0;
        return rc;
    }
    int fd = guest_open(name, APPEND_FILE);
    if (fd < 0) return fd;
    struct stat st;
    int rc = sys(fstat, fd, &st, 0, 0);
    if (!rc && st.st_size > FILE_LIMIT - used) rc = -EFBIG;
    if (!rc) rc = write_all(fd, output, used);
    used = 0;
    close_fd(fd);
    return rc;
}

// Use the same closed set as the musl loader, on both sides of the
// interpreter boundary. Only the Android parent can start a dynamic tool.
static int is_app(const char *cmd) {
#define APP(name) if (equal(cmd, #name)) return 1;
#include "compat_apps.h"
#undef APP
    return 0;
}

// Closed allowlist matching UpstreamCliApp (zero GOT/DT_RELA relocations).
static int is_cli_app(const char *cmd) {
    return equal(cmd, "lua54") || equal(cmd, "minigzip") || equal(cmd, "md2html");
}

static int broker_cli_app(int n, char **args, const char *input, int piped) {
    if (!tool_channel) return -EPERM;
    if (n < 1 || n - 1 > 16) return -EINVAL;
    if (input) {
        char path[PATH_CAP];
        int rc = normalize(input, path);
        if (rc) return rc;
        if (!writable(path)) return -EPERM;
        rc = read_named(path);
        if (rc) return rc;
    } else if (!piped) {
        used = 0;
    }
    char argv_buf[COMMAND_CAP];
    unsigned argv_len = 0;
    unsigned argc = (unsigned)(n - 1);
    for (int i = 1; i < n; ++i) {
        unsigned alen = length(args[i]);
        if (alen > 512 || alen + 1 > sizeof(argv_buf) - argv_len) return -EINVAL;
        for (unsigned j = 0; j <= alen; ++j) argv_buf[argv_len++] = args[i][j];
    }
    const char *name = args[0];
    unsigned id = length(name);
    uint32_t header[] = {
        __builtin_bswap32(CLI_REQUEST),
        __builtin_bswap32(id),
        __builtin_bswap32(argc),
        __builtin_bswap32(argv_len),
        __builtin_bswap32(used),
    };
    uint32_t reply[2];
    if (sys(flock, root_fd, LOCK_UN, 0, 0) ||
        write_all(1, (const char *)header, sizeof header) ||
        write_all(1, name, id) ||
        write_all(1, argv_buf, argv_len) ||
        write_all(1, output, used) ||
        !read_all((char *)reply, sizeof reply)) finish(1);
    unsigned status = __builtin_bswap32(reply[0]);
    used = __builtin_bswap32(reply[1]);
    if (status > 255 || used > sizeof output || !read_all(output, used) ||
        sys(flock, root_fd, LOCK_SH, 0, 0)) finish(1);
    return (int)status;
}

static int broker_app(int n, char **args, const char *input, int piped) {
    if (!tool_channel) return -EPERM;
    const char *name = args[0], *argument = "";
    int next = 1;
    if (equal(name, "query") || equal(name, "csvsql")) {
        if (n < 2 || !*args[1]) return -EINVAL;
        argument = args[next++];
    } else if (equal(name, "base64") && n > 1 && equal(args[1], "-d")) {
        name = "unbase64";
        ++next;
    }
    if (!piped && !input && next < n) input = args[next++];
    if (next != n || (!input && !piped)) return -EINVAL;
    if (input) {
        char path[PATH_CAP];
        int rc = normalize(input, path);
        if (rc) return rc;
        if (!writable(path)) return -EPERM;
        rc = read_named(path);
        if (rc) return rc;
    }
    unsigned id = length(name), arg = length(argument);
    uint32_t header[] = {__builtin_bswap32(APP_REQUEST), __builtin_bswap32(id),
                         __builtin_bswap32(arg), __builtin_bswap32(used)};
    uint32_t reply[2];
    // Do not hold a project lock across the round trip. Every subsequent
    // path operation reopens and validates the target, including publication.
    if (sys(flock, root_fd, LOCK_UN, 0, 0) ||
        write_all(1, (const char *)header, sizeof header) || write_all(1, name, id) ||
        write_all(1, argument, arg) || write_all(1, output, used) ||
        !read_all((char *)reply, sizeof reply)) finish(1);
    unsigned status = __builtin_bswap32(reply[0]);
    used = __builtin_bswap32(reply[1]);
    if (status > 255 || used > sizeof output || !read_all(output, used) ||
        sys(flock, root_fd, LOCK_SH, 0, 0)) finish(1);
    return (int)status;
}

// The broker rechecks arity, paths and tool options. It never evaluates
// syntax or accepts an executable path, environment or file descriptor.
static int broker_builtin(int n, char **args, const char *input, int piped) {
    const char *cmd = args[0];
    if (is_app(cmd)) return broker_app(n, args, input, piped);
    if (is_cli_app(cmd)) return broker_cli_app(n, args, input, piped);
    if (equal(cmd, "lua")) return run_lua(n, args, input, piped);
    if (equal(cmd, "wc")) {
        if (!piped && !input) {
            if (n < 2) return -EINVAL;
            input = args[--n];
        }
        if (n > 2 || (n == 2 && !equal(args[1], "-l") &&
            !equal(args[1], "-c") && !equal(args[1], "-w"))) return -EINVAL;
        const char *argv[] = {"wc", n == 2 ? args[1] : NULL, NULL};
        int fd = input ? guest_open(input, READ_FILE) : -1;
        if (input && fd < 0) return fd;
        int rc = run_tool(wc_path, argv, fd, -1, piped ? FEED_STDIN : NO_FEED);
        if (fd >= 0) close_fd(fd);
        return rc;
    }
    if (input || piped) return -EINVAL;
    if (equal(cmd, "bench")) return n == 1 ? benchmark() : -EINVAL;
    if (equal(cmd, "cd")) return n > 2 ? -EINVAL : change_directory(n == 2 ? args[1] : "/home");
    if (equal(cmd, "mkdir")) {
        if (n == 3 && equal(args[1], "-p")) return guest_open(args[2], MAKE_PARENTS);
        return n == 2 && !equal(args[1], "-p") ? guest_open(args[1], MAKE_DIRECTORY) : -EINVAL;
    }
    if (equal(cmd, "touch")) {
        if (n != 2) return -EINVAL;
        int fd = guest_open(args[1], APPEND_FILE);
        if (fd < 0) return fd;
        int rc = sys(utimensat, fd, 0, 0, 0);
        close_fd(fd);
        return rc;
    }
    if (equal(cmd, "mv")) return n == 3 ? remove_or_move(args[1], args[2], 0) : -EINVAL;
    if (equal(cmd, "rm") || equal(cmd, "rmdir")) {
        if (n != 2 || args[1][0] == '-') return -EINVAL;
        return remove_or_move(args[1], NULL, equal(cmd, "rmdir"));
    }
    if (equal(cmd, "cp")) {
        if (n != 3) return -EINVAL;
        int fd = guest_open(args[1], READ_FILE);
        if (fd < 0) return fd;
        int rc = publish_content(args[2], NULL, 0, REPLACE_FILE, fd);
        close_fd(fd);
        return rc;
    }
    if (equal(cmd, "cat")) {
        if (n < 2) return -EINVAL;
        for (int i = 1; i < n; ++i) {
            int rc = read_named(args[i]);
            if (rc) return rc;
        }
        return 0;
    }
    if (equal(cmd, "ls")) {
        if (n > 2) return -EINVAL;
        int fd = guest_open(n == 1 ? "." : args[1], DIRECTORY);
        if (fd < 0) return fd;
        int rc = list_directory(fd, 0);
        close_fd(fd);
        return rc;
    }
    append("Command not found. Try help.");
    return 127;
}

#include "compat_broker.h"

#define MAX_STAGES 8
struct Pipeline {
    char *args[MAX_ARGS];
    int start[MAX_STAGES + 1], stages, append;
    const char *input, *redirect;
};

#include "compat_script.h"

static int delimiter(char c) {
    return !c || sh_space(c) || c == '>' || c == '<' || c == '|';
}

// Operators can abut words, but are literal inside quotes. Tokenize into
// separate storage so neither a pipe payload nor a filename is reparsed.
static int parse(const char *line, struct Pipeline *p, char *storage, struct Script *script) {
    int count = 0;
    char redirect = 0;
    char *out = storage;
    p->start[0] = 0;
    p->stages = 1;
    p->input = p->redirect = NULL;
    p->append = 0;
    while (*line) {
        while (*line == ' ' || *line == '\t') ++line;
        if (!*line) break;
        if (p->redirect) return -EINVAL;
        if (*line == '>' || *line == '<' || *line == '|') {
            if (redirect || p->start[p->stages - 1] == count) return -EINVAL;
            char op = *line++;
            if (op == '|') {
                if (p->stages == MAX_STAGES) return -EINVAL;
                p->start[p->stages++] = count;
            } else {
                if (op == '<' && (p->input || p->stages != 1)) return -EINVAL;
                if (op == '>' && *line == '>') { p->append = 1; ++line; }
                redirect = op;
            }
            continue;
        }
        if (script && !redirect && starts_with(line, "\"$@\"") && delimiter(line[4])) {
            if (p->start[p->stages - 1] == count || (p->input && p->stages == 1)) return -EINVAL;
            for (int i = 1; i < script->argc; ++i) {
                if (count == MAX_ARGS) return -EINVAL;
                const char *arg = script->argv[i];
                unsigned size = length(arg) + 1;
                if (size > (unsigned)(storage + COMMAND_CAP + 1 - out)) return -EFBIG;
                p->args[count++] = out;
                for (unsigned j = 0; j < size; ++j) *out++ = arg[j];
            }
            line += 4;
            continue;
        }
        if (out > storage + COMMAND_CAP) return -EFBIG;
        int program = !redirect && p->start[p->stages - 1] == count;
        if (redirect == '>') p->redirect = out;
        else if (redirect == '<') p->input = out;
        else {
            if (count == MAX_ARGS || (p->input && p->stages == 1)) return -EINVAL;
            p->args[count++] = out;
        }
        redirect = 0;
        char quote = 0;
        while (*line) {
            char c = *line;
            if (!quote && delimiter(c)) break;
            if (script && c == '$' && quote != '\'') {
                // Names of programs must be literal. An assignment's value
                // may still contain parameters, e.g. filename="$1".
                if (program) return -EINVAL;
                int rc = expand(script, &line, &out, storage + COMMAND_CAP);
                if (rc) return rc;
                continue;
            }
            if (out == storage + COMMAND_CAP && c != quote) return -EFBIG;
            if (c == '=' && !quote) program = 0;
            if (quote) {
                if (c == quote) quote = 0;
                else *out++ = c;
            } else if (c == '\'' || c == '"') quote = c;
            else if (c == ';' || c == '&') return -EINVAL;
            else *out++ = c;
            ++line;
        }
        if (quote) return -EINVAL;
        *out++ = 0;
    }
    if (redirect || p->start[p->stages - 1] == count) return -EINVAL;
    p->start[p->stages] = count;
    return 0;
}

static int save_output(const char *name, int append_mode) {
    return workspace_path(append_mode ? OP_APPEND : OP_REPLACE, name);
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
    return save_output(path, 0);
}

static int mutates(const char *cmd) {
    return equal(cmd, "cd") || equal(cmd, "mkdir") || equal(cmd, "writehex") ||
           equal(cmd, "cp") || equal(cmd, "mv") || equal(cmd, "touch") ||
           equal(cmd, "rm") || equal(cmd, "rmdir");
}

// Deliberately small printf grammar. Format strings never reach a variadic
// library function. Values substituted for %s are always literal bytes.
static int print_format(int n, char **args) {
    if (n < 2) return -EINVAL;
    int arg = 2;
    do {
        int before = arg;
        for (const char *p = args[1]; *p; ++p) {
            char c = *p;
            if (c == '%') {
                if (*++p == 's') {
                    if (arg < n) {
                        const char *value = args[arg++];
                        if (length(value) > sizeof(output) - used) return -EFBIG;
                        append(value);
                    }
                    continue;
                }
                if (*p != '%') return -EINVAL;
            } else if (c == '\\') {
                char escape = *++p;
                if (escape == 'n') c = '\n';
                else if (escape == 't') c = '\t';
                else if (escape == 'r') c = '\r';
                else if (escape != '\\') return -EINVAL;
            }
            if (used == sizeof(output)) return -EFBIG;
            output[used++] = c;
        }
        if (before == arg) break;
    } while (arg < n);
    return 0;
}

static int dispatch(int n, char **args) {
    const char *cmd = args[0];
    if (n != 1 && (equal(cmd, "help") || equal(cmd, "pwd") || equal(cmd, "bench"))) return -EINVAL;
    if (equal(cmd, "help")) {
        append("pwd | cd [DIR] | ls [DIR] | mkdir [-p] DIR | cat FILE...\n"
               "touch FILE | cp FILE FILE (4 MiB each, 8 MiB per script) | mv FILE FILE | rm FILE | rmdir DIR\n"
               "echo TEXT [> FILE] | wc [-l|-w|-c] FILE\n"
               "printf FORMAT [ARGS] (%s, %%, \\n, \\r, \\t, \\\\)\n"
               "id [-u|-g] | uname [-a|-s|-r|-m|-srm] | bench\n"
               "isolation checks the broker, interpreter, Lua and wc. Trusted scripts only.\n"
               "lua -v | lua --license | lua SCRIPT [ARGS] | lua -e 'CODE'\n"
               "Lua: < FILE supplies input(), arg[1] is the first argument.\n"
               "sh FILE [ARGS] runs a limited script using only these commands.\n"
               "name=value, $name, $1..$9, $#, $HOME, $PWD, for x in \"$@\"; do ...; done\n"
               "if [ -f \"$x\" ]; then ...; else ...; fi  (-d/-n/-z/= /!=), exit [N]\n"
               "No globbing, eval, bench, nested sh or command substitution. Stops on errors.\n"
               "Filters: grep [-Finvc] TEXT (fixed, ASCII -i), cut [-d SEP] -f N,\n"
               "head/tail [-n N], sort [-nru], uniq [-c]. Pass a file or use < or |.\n"
               "Up to 8 stages. Pipe to filters, apps, Lua input() or a final wc.\n"
               "Packaged apps also work in sh. Use < FILE or pipe input. Output files must be new.\n"
               "Example: printf '%s\\n' a b a | sort | uniq -c | sort -nr > counts\n"
               "> replaces, >> appends under /home or /tmp on success.\n"
               "Lua source, input and each buffered stage: 64 KiB.");
        return 0;
    }
    if (equal(cmd, "uname")) return n > 2 ? -EINVAL : uname_command(n == 2 ? args[1] : "-s");
    if (equal(cmd, "isolation")) {
        if (n != 1) return -EINVAL;
        if (check_worker()) finish(ISOLATION_FAILURE);
        return workspace(OP_PROBE, 0, NULL, NULL);
    }
    if (equal(cmd, "id")) {
        if (n == 1) identity();
        else if (n == 2 && equal(args[1], "-u")) number(sys(getuid, 0, 0, 0, 0));
        else if (n == 2 && equal(args[1], "-g")) number(sys(getgid, 0, 0, 0, 0));
        else return -EINVAL;
        return 0;
    }
    if (equal(cmd, "pwd")) { append(cwd); return 0; }
    if (equal(cmd, "writehex")) return n == 3 ? writehex(args[1], args[2]) : -EINVAL;
    if (equal(cmd, "printf")) return print_format(n, args);
    if (equal(cmd, "echo")) {
        for (int i = 1; i < n; ++i) {
            if (i > 1) append(" ");
            append(args[i]);
        }
        append("\n");
        return 0;
    }
    return workspace(OP_BUILTIN, n, args, NULL);
}

static int stage(struct Pipeline *p, int i) {
    char **args = p->args + p->start[i];
    int n = p->start[i + 1] - p->start[i];
    const char *cmd = args[0], *input = i ? NULL : p->input;
    if (equal(cmd, "lua") || equal(cmd, "wc") || is_app(cmd) || is_cli_app(cmd)) {
        if (equal(cmd, "wc") && i && i + 1 != p->stages) return -EINVAL;
        return workspace(i ? OP_PIPE : input ? OP_INPUT : OP_BUILTIN, n, args, input);
    }
    if (is_filter(cmd)) {
        struct Filter filter;
        int rc = parse_filter(&filter, n, args, i || input);
        if (rc < 0) return rc;
        if (!i) {
            rc = workspace_path(OP_READ, input ? input : filter.file);
            if (rc < 0) return rc;
        }
        return apply_filter(&filter);
    }
    if (i || input) return -EINVAL;
    if ((p->stages > 1 || p->redirect) && mutates(cmd)) return -EINVAL;
    return dispatch(n, args);
}

static int execute_pipeline(struct Pipeline *p, struct Script *script) {
    int app = 0;
    for (int i = 0; i < p->stages; ++i) {
        const char *cmd = p->args[p->start[i]];
        if (is_app(cmd) || is_cli_app(cmd)) {
            app = 1;
            if (p->append) return -EINVAL;
            if (equal(cmd, "gzip") && i + 1 == p->stages && !p->redirect) return -EINVAL;
            if (equal(cmd, "minigzip") && i + 1 == p->stages && !p->redirect) {
                int text_flag = 0;
                for (int k = p->start[i] + 1; k < p->start[i + 1]; ++k) {
                    if (equal(p->args[k], "-d") || equal(p->args[k], "-h") || equal(p->args[k], "-V")) {
                        text_flag = 1;
                        break;
                    }
                }
                if (!text_flag) return -EINVAL;
            }
        }
        if (script && (equal(cmd, "bench") || equal(cmd, "isolation") || equal(cmd, "writehex")))
            return -EINVAL;
        if (script && equal(cmd, "rmdir") && i == 0 && p->start[1] == 2) {
            char target[PATH_CAP];
            if (!normalize(p->args[1], target) && equal(script->caller_cwd, target)) return -EBUSY;
        }
        int rc;
        if (equal(cmd, "sh")) {
            if (i || p->input || script) return -EINVAL;
            rc = run_script(p->start[1], p->args, &app);
            if (!rc && app && p->append) return -EINVAL;
        } else {
            if (equal(cmd, "wc") || equal(cmd, "lua") || is_app(cmd) || is_cli_app(cmd)) {
                rc = within_deadline();
                if (rc) return rc;
            }
            rc = stage(p, i);
        }
        if (rc) return rc;
        // Standalone replies historically omit the final LF. Pipelines,
        // files and scripts consume line-oriented output before framing.
        if ((script || p->stages > 1 || p->redirect) &&
            (equal(cmd, "pwd") || equal(cmd, "id") || equal(cmd, "uname") ||
             equal(cmd, "help") || equal(cmd, "bench"))) append("\n");
    }
    // The script collects stdout across statements. Only output that actually
    // flows into this stream needs the same create-only policy as an app pipe.
    if (script && app && !p->redirect) script->app_stdout = 1;
    if (app && p->redirect) return workspace_path(OP_CREATE, p->redirect);
    return p->redirect ? save_output(p->redirect, p->append) : 0;
}

static int execute(const char *line) {
    struct Pipeline pipeline;
    char storage[COMMAND_CAP + 1];
    int rc = sys(clock_gettime, CLOCK_MONOTONIC, &command_start, 0, 0);
    if (!rc) rc = parse(line, &pipeline, storage, NULL);
    return rc ? rc : execute_pipeline(&pipeline, NULL);
}

// An empty read name lists export candidates. Always re-open and check the
// actual file at selection time, even if it passed the directory filter.
static int transfer_file(const char *name, unsigned size) {
    if (!*name && size == READ_REQUEST) {
        int fd = guest_open("/home", DIRECTORY);
        if (fd < 0) return fd;
        int rc = list_directory(fd, 1);
        close_fd(fd);
        return rc;
    }
    if (!transfer_name(name)) return -EINVAL;
    static const char prefix[] = "/home/";
    char path[PATH_CAP];
    unsigned pos = 0;
    while (prefix[pos]) { path[pos] = prefix[pos]; ++pos; }
    while (*name) path[pos++] = *name++;
    path[pos] = 0;
    return size == READ_REQUEST ? read_named(path) : publish_file(path, output, size, CREATE_ONLY);
}

// OCF1 edits text, OCX1 transfers phone files, OCB1 exchanges tool bytes.
// Only the trusted parent can send these frames. No data goes to the parser.
// An invalid frame size is fatal; a rejected path or payload consumes exactly
// one frame and leaves the next command synchronized.
static int file_request(int *status, unsigned operation) {
    int transfer = operation == TRANSFER_REQUEST;
    uint32_t fields[2];
    char name[PATH_CAP], path[PATH_CAP];
    if (!read_all((char *)fields, sizeof(fields))) return 0;
    unsigned n = __builtin_bswap32(fields[0]), size = __builtin_bswap32(fields[1]);
    if ((!n && !transfer) || n >= PATH_CAP || (size != READ_REQUEST && size > sizeof(output))) return 0;
    if (!read_all(name, n) || (size != READ_REQUEST && !read_all(output, size))) return 0;
    name[n] = 0;
    *status = -EINVAL;
    if (length(name) != n) return 1;
    *status = sys(flock, root_fd, LOCK_SH, 0, 0);
    if (*status < 0) return 1;
    *status = -EINVAL;
    if (transfer) {
        int rc = transfer_file(name, size);
        if (rc) used = 0;
        *status = rc == -EEXIST ? 4 : rc == -EFBIG ? 5 : rc;
        return 1;
    }
    if (name[0] != '/') return 1;
    int rc = normalize(name, path);
    if (rc || !writable(path) || !equal(name, path)) return 1;
    if (operation == BINARY_REQUEST) {
        // A second session may have published a file while the tool ran.
        // Never truncate, replace or append to a pre-existing destination.
        *status = size == READ_REQUEST ? read_named(path) : publish_file(path, output, size, CREATE_ONLY);
        return 1;
    }
    if (size != READ_REQUEST) {
        for (unsigned i = 0; i < size; ++i) if (!output[i]) return 1;
        *status = publish_file(name, output, size, REPLACE_FILE);
    } else {
        const char *leaf;
        int dir = open_parent(path, &leaf, 0);
        if (dir < 0) { *status = dir; return 1; }
        rc = check_leaf(dir, leaf, 0);
        close_fd(dir);
        // Exit 3 means a new file in an existing directory. A failed read
        // must never silently replace an existing file with a template.
        *status = rc == -ENOENT ? 3 : rc ? rc : read_named(name);
    }
    return 1;
}

static int run(int argc, char **argv) {
    // A consumer may fail exec before we finish feeding it.
    uint64_t blocked = 1ULL << (SIGPIPE - 1);
    int rc = sys(rt_sigprocmask, SIG_BLOCK, &blocked, 0, sizeof(blocked));
    if (!rc) rc = argc == 1 ? locate(argv[0], "liborchestella_wc.so", wc_path) : -EINVAL;
    if (!rc) rc = locate(argv[0], "liborchestella_lua.so", lua_path);
    if (!rc && start_interpreter()) {
        used = 0;
        append("Required Linux restrictions unavailable");
        respond(ISOLATION_FAILURE);
        return 1;
    }
    if (!rc) rc = init_root();
    if (!rc) recover_streams();
    if (!rc) rc = uname_command("-srm");
    if (rc < 0) {
        respond(describe_error(rc));
        return 1;
    }
    append(" | "); identity();
    append("\nseccomp-v1 broker interpreter lua wc");
    if (!respond(0)) return 1;

    uint32_t header;
    char line[COMMAND_CAP + 1];
    while (read_all((char *)&header, sizeof(header))) {
        unsigned n = __builtin_bswap32(header);
        used = 0;
        rc = 0;
        if (n == PROJECT_REQUEST) {
            rc = project_request();
            if (rc) return rc;
            continue;
        } else if (n == STREAM_READ_REQUEST) {
            rc = stream_read_request();
            if (rc) return rc;
            continue;
        } else if (n == STREAM_WRITE_REQUEST) {
            rc = stream_write_request();
            if (rc) return rc;
            continue;
        } else if (n == FILE_REQUEST || n == TRANSFER_REQUEST || n == BINARY_REQUEST) {
            if (!file_request(&rc, n)) return 2;
        } else {
            tool_channel = n == TOOL_COMMAND;
            if (tool_channel) {
                if (!read_all((char *)&header, sizeof header)) return 2;
                n = __builtin_bswap32(header);
            }
            if (!n || n > COMMAND_CAP || !read_all(line, n)) return 2;
            line[n] = 0;
            for (unsigned i = 0; i < n; ++i) {
                if ((unsigned char)line[i] < ' ' && line[i] != '\t') rc = -EINVAL;
            }
            if (!rc) rc = sys(flock, root_fd, LOCK_SH, 0, 0);
            if (!rc) rc = broker_command(line, n);
        }
        // Take locks only after consuming a full frame, and never wait for
        // the phone to drain a reply while holding a cross-session lock.
        if (sys(flock, root_fd, LOCK_UN, 0, 0) < 0) return 1;
        if (!respond(rc < 0 ? describe_error(rc) : rc)) return 1;
    }
    close_fd(to_worker);
    close_fd(from_worker);
    while (sys(wait4, worker_pid, 0, 0, 0) == -EINTR) {}
    return 0;
}
