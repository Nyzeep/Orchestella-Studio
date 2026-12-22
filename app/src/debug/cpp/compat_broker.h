#pragma once

// One private pair of byte pipes per session. No shared memory, sockets,
// inherited workspace handles, Android IPC or caller-supplied descriptors.
// The trusted broker keeps the outer OCS1/OCF1/OCX1/OCB1/OCP1 channels. It sends
// the worker only a command line or a reply to a bounded workspace request.
enum Operation {
    OP_COMPLETE, OP_BUILTIN, OP_INPUT, OP_PIPE, OP_READ, OP_REPLACE, OP_APPEND,
    OP_DIRECTORY, OP_REGULAR, OP_RESTORE, OP_PROBE, OP_CREATE,
};

struct Request {
    int op, status;
    unsigned words, size;
};
struct Answer {
    int status;
    unsigned path, size;
};

static int execute(const char *line);
static int to_worker, from_worker, worker_pid;

// Worker side. The optional input filename is the first NUL-delimited word.
// Pipe contents and redirection bytes are always separate from the words.
static int workspace(int op, int n, char **args, const char *input) {
    struct Request request = {op, 0, 0, 0};
    char words[COMMAND_CAP + 1];
    for (int i = input ? -1 : 0; i < n; ++i) {
        const char *s = i < 0 ? input : args[i];
        do {
            if (request.words == sizeof(words)) return -EFBIG;
            words[request.words++] = *s;
        } while (*s++);
    }
    if (op == OP_PIPE || op == OP_REPLACE || op == OP_APPEND || op == OP_CREATE) request.size = used;
    struct Answer answer;
    if (write_all(1, (char *)&request, sizeof(request)) || write_all(1, words, request.words) ||
        write_all(1, output, request.size) || !read_all((char *)&answer, sizeof(answer)) ||
        !answer.path || answer.path >= PATH_CAP || answer.size > sizeof(output) ||
        !read_all(cwd, answer.path) || !read_all(output, answer.size)) finish(1);
    cwd[answer.path] = 0;
    if (op != OP_RESTORE) used = answer.size;
    return answer.status;
}

static int workspace_path(int op, const char *name) {
    char *args[] = {(char *)name};
    return workspace(op, 1, args, NULL);
}

static int interpreter(void) {
    if (restrict_interpreter() || write_all(1, TOOL_READY, sizeof(TOOL_READY) - 1)) return 1;
    unsigned size;
    char line[COMMAND_CAP + 1];
    while (read_all((char *)&size, sizeof(size))) {
        if (!size || size > COMMAND_CAP || !read_all(line, size)) return 1;
        line[size] = 0;
        used = 0;
        int rc = execute(line);
        if (rc < 0) rc = describe_error(rc);
        struct Request done = {OP_COMPLETE, rc, 0, used};
        if (write_all(1, (char *)&done, sizeof(done)) || write_all(1, output, used)) return 1;
    }
    return 0;
}

// Broker side. Only the launcher selects executable paths.
// Probe both real child images; even a missing or outdated tool fails startup.
static int verify_tool(const char *name, const char *path) {
    const char *args[] = {name, TOOL_PROBE, NULL};
    int rc = run_tool(path, args, -1, -1, NO_FEED);
    if (rc || used != sizeof(TOOL_READY) - 1) return -EPERM;
    for (unsigned i = 0; i < used; ++i) if (output[i] != TOOL_READY[i]) return -EPERM;
    used = 0;
    return 0;
}

static int start_interpreter(void) {
    if (restrict_broker() || verify_tool("wc", wc_path) || verify_tool("lua", lua_path)) return -EPERM;
    int in[2], out[2];
    if (sys(pipe2, in, O_CLOEXEC, 0, 0) || sys(pipe2, out, O_CLOEXEC, 0, 0)) return -EIO;
    long parent = sys(getpid, 0, 0, 0, 0);
    worker_pid = sys(clone, SIGCHLD, 0, 0, 0);
    if (worker_pid < 0) return worker_pid;
    if (!worker_pid) {
        if (sys(prctl, PR_SET_PDEATHSIG, SIGKILL, 0, 0) || sys(getppid, 0, 0, 0, 0) != parent ||
            sys(dup3, in[0], 0, 0, 0) < 0 || sys(dup3, out[1], 1, 0, 0) < 0) finish(1);
        close_fd(in[0]); close_fd(in[1]); close_fd(out[0]); close_fd(out[1]);
        close_fd(2);
        finish(interpreter());
    }
    close_fd(in[0]); close_fd(out[1]);
    to_worker = in[1];
    from_worker = out[0];
    char ready[sizeof(TOOL_READY)];
    ready[sizeof(ready) - 1] = 0;
    return read_exact(from_worker, ready, sizeof(ready) - 1) && equal(ready, TOOL_READY) ? 0 : -EPERM;
}

static int broker_operation(int op, int count, char **args, const char *original) {
    if (op == OP_PROBE && !count) {
        if (check_broker() || verify_tool("wc", wc_path) || verify_tool("lua", lua_path))
            finish(ISOLATION_FAILURE);
        append("seccomp-v1 no_new_privs=1\n"
               "broker + interpreter + lua + wc: socket/ioctl denied\n"
               "interpreter + lua + wc: openat/execve/PROT_EXEC denied\n"
               "Same app UID. Trusted scripts only.");
        return 0;
    }
    if (op == OP_RESTORE && !count) {
        for (unsigned i = 0; (cwd[i] = original[i]); ++i) {}
        return 0;
    }
    if (!count) return -EINVAL;
    if (op == OP_INPUT) {
        return count >= 2 ? broker_builtin(count - 1, args + 1, args[0], 0) : -EINVAL;
    }
    if (count > MAX_ARGS) return -EINVAL;
    if (op == OP_BUILTIN || op == OP_PIPE) return broker_builtin(count, args, NULL, op == OP_PIPE);
    if (count != 1) return -EINVAL;
    if (op == OP_READ) return read_named(args[0]);
    if (op == OP_CREATE) {
        int rc = publish_file(args[0], output, used, CREATE_ONLY);
        used = 0;
        return rc;
    }
    if (op == OP_APPEND || op == OP_REPLACE) return broker_save(args[0], op == OP_APPEND);
    if (op != OP_DIRECTORY && op != OP_REGULAR) return -EINVAL;
    int fd = guest_open(args[0], op == OP_DIRECTORY ? DIRECTORY : READ_FILE);
    if (fd < 0) return 0;
    close_fd(fd);
    return 1;
}

// Copy every request into broker-owned storage before checking it. Never
// accept a cwd from the worker. The original directory and copy budget are
// per outer command, including loops, script errors and redirects.
static int broker_command(const char *line, unsigned size) {
    char original[PATH_CAP];
    for (unsigned i = 0; (original[i] = cwd[i]); ++i) {}
    copy_budget = PROJECT_BYTES;
    if (write_all(to_worker, (char *)&size, sizeof(size)) || write_all(to_worker, line, size)) finish(1);
    for (;;) {
        struct Request request;
        char words[COMMAND_CAP + 1], *args[MAX_ARGS + 1];
        if (!read_exact(from_worker, (char *)&request, sizeof(request)) ||
            request.words > sizeof(words) || request.size > sizeof(output) ||
            !read_exact(from_worker, words, request.words) ||
            !read_exact(from_worker, output, request.size)) finish(1);
        used = request.size;
        if (request.op == OP_COMPLETE) {
            if (request.words || request.status < 0 || request.status > 255) finish(1);
            return request.status;
        }
        if (request.status || (used && request.op != OP_PIPE && request.op != OP_APPEND &&
                                request.op != OP_REPLACE && request.op != OP_CREATE)) finish(1);
        int count = 0;
        if (request.words && words[request.words - 1]) finish(1);
        for (unsigned i = 0; i < request.words; ++i) {
            if (i && words[i - 1]) continue;
            if (count == MAX_ARGS + 1) finish(1);
            args[count++] = words + i;
        }
        int rc = broker_operation(request.op, count, args, original);
        struct Answer answer = {rc, length(cwd), used};
        if (write_all(to_worker, (char *)&answer, sizeof(answer)) ||
            write_all(to_worker, cwd, answer.path) || write_all(to_worker, output, used)) finish(1);
    }
}
