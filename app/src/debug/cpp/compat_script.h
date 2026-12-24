#pragma once

// Explicit sh FILE only. A small, fail-fast shell language over the same
// command dispatcher as the terminal. No host shell, environment, eval,
// command substitution, implicit script execution or recursive sourcing.
#define SH_STEPS 256
#define SH_DEPTH 4
#define SH_VARS 24
#define SH_NAME 64

enum ShOp { SIMPLE, FOR, IF, ELSE, END };
struct Statement {
    char *text;
    unsigned line;
    enum ShOp op;
    int end, alternative;
};
struct Binding { char name[SH_NAME], value[COMMAND_CAP + 1]; };
struct Script {
    int argc, vars, count, steps, exiting, app_stdout;
    char **argv;
    unsigned line, bytes;
    const char *caller_cwd;
    struct Binding bindings[SH_VARS];
    struct Statement statements[SH_STEPS];
    char source[sizeof(output) + 1], result[sizeof(output)];
};

static int parse(const char *, struct Pipeline *, char *, struct Script *);
static int execute_pipeline(struct Pipeline *, struct Script *);

static int name_char(char c, int first) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' ||
           (!first && c >= '0' && c <= '9');
}

static int bind_variable(struct Script *s, const char *name, const char *value) {
    unsigned n = length(name), size = length(value);
    if (!n || n >= SH_NAME || size > COMMAND_CAP || equal(name, "PWD") || equal(name, "HOME"))
        return -EINVAL;
    for (unsigned i = 0; i < n; ++i) if (!name_char(name[i], !i)) return -EINVAL;
    int index = 0;
    while (index < s->vars && !equal(name, s->bindings[index].name)) ++index;
    if (index == SH_VARS) return -EFBIG;
    if (index == s->vars) {
        ++s->vars;
        for (unsigned i = 0; i <= n; ++i) s->bindings[index].name[i] = name[i];
    }
    for (unsigned i = 0; i <= size; ++i) s->bindings[index].value[i] = value[i];
    return 0;
}

// Append to one argument, never to the source string. Even a value containing
// quotes, redirections or a complete command cannot change the syntax tree.
static int expand(struct Script *s, const char **cursor, char **dest, char *end) {
    const char *p = *cursor + 1;
    int braced = *p == '{';
    if (braced) ++p;
    const char *value = "";
    char digits[21];
    if (*p >= '0' && *p <= '9') {
        int i = *p++ - '0';
        if (i < s->argc) value = s->argv[i];
    } else if (*p == '#') {
        ++p;
        digits[decimal(digits, s->argc - 1)] = 0;
        value = digits;
    } else {
        char name[SH_NAME];
        unsigned n = 0;
        while (name_char(*p, !n)) {
            if (n == SH_NAME - 1) return -EINVAL;
            name[n++] = *p++;
        }
        if (!n) return -EINVAL;
        name[n] = 0;
        if (equal(name, "PWD")) value = cwd;
        else if (equal(name, "HOME")) value = "/home";
        else for (int i = 0; i < s->vars; ++i) {
            if (equal(name, s->bindings[i].name)) { value = s->bindings[i].value; break; }
        }
    }
    if (braced && *p++ != '}') return -EINVAL;
    while (*value) {
        if (*dest >= end) return -EFBIG;
        *(*dest)++ = *value++;
    }
    *cursor = p;
    return 0;
}

static int sh_space(char c) { return c == ' ' || c == '\t'; }

static char *skip_word(char *text, const char *word) {
    if (!starts_with(text, word)) return NULL;
    char *p = text + length(word);
    if (*p && !sh_space(*p)) return NULL;
    while (sh_space(*p)) ++p;
    return p;
}

// Pair all block delimiters before executing the first statement. Only
// unquoted line breaks and semicolons separate commands in script files.
static int plan_script(struct Script *s, unsigned size) {
    int stack[SH_DEPTH], depth = 0, pending = 0;
    unsigned row = 1;
    for (unsigned i = 0; i < size;) {
        s->line = row;
        char *text = s->source + i;
        char quote = 0;
        unsigned end = i;
        for (; i < size; ++i) {
            char c = s->source[i];
            if (c == '\n') { ++row; break; }
            if (c == '\r' && s->source[i + 1] == '\n') continue;
            if ((unsigned char)c < ' ' && c != '\t') return -EINVAL;
            if (quote) {
                if (quote == c) quote = 0;
            } else if (c == '\'' || c == '"') quote = c;
            else if (c == ';') break;
            else if (c == '#' && (s->source + i == text || sh_space(s->source[i - 1]))) {
                while (i < size && s->source[i] != '\n') ++i;
                if (i < size) ++row;
                break;
            }
            if (quote != '\'' && (c == 96 || (c == '$' && s->source[i + 1] == '('))) return -EINVAL;
            if (!sh_space(c)) end = i + 1;
        }
        ++i;
        if (quote) return -EINVAL;
        s->source[end] = 0;
        while (sh_space(*text)) ++text;
        if (!*text) continue;
        if (pending) {
            text = skip_word(text, pending == FOR ? "do" : "then");
            if (!text) return -EINVAL;
            pending = 0;
            if (!*text) continue;
        }
        if (length(text) > COMMAND_CAP || s->count >= SH_STEPS) return -EFBIG;
        struct Statement *st = &s->statements[s->count];
        st->text = text;
        st->line = s->line;
        st->alternative = -1;
        st->op = SIMPLE;
        char *condition = skip_word(text, "if");
        if (skip_word(text, "for") || condition) {
            if (depth == SH_DEPTH) return -EINVAL;
            stack[depth++] = s->count;
            pending = st->op = condition ? IF : FOR;
            if (condition) st->text = condition;
        } else if (skip_word(text, "else")) {
            if (!depth) return -EINVAL;
            struct Statement *begin = &s->statements[stack[depth - 1]];
            if (begin->op != IF || begin->alternative >= 0) return -EINVAL;
            begin->alternative = s->count;
            st->op = ELSE;
            st->text = skip_word(text, "else");
        } else if (equal(text, "done") || equal(text, "fi")) {
            if (!depth) return -EINVAL;
            struct Statement *begin = &s->statements[stack[--depth]];
            if ((begin->op == FOR) != equal(text, "done")) return -EINVAL;
            begin->end = s->count;
            st->op = END;
        } else if (skip_word(text, "then") || skip_word(text, "do")) return -EINVAL;
        ++s->count;
    }
    return depth || pending ? -EINVAL : 0;
}

// One deadline per terminal command, including an outer pipeline and any
// script. Leave room for the last Lua child's own two-second wall timer.
static struct timespec command_start;

static int within_deadline(void) {
    struct timespec now;
    int rc = sys(clock_gettime, CLOCK_MONOTONIC, &now, 0, 0);
    if (rc < 0) return rc;
    long ns = (now.tv_sec - command_start.tv_sec) * 1000000000L + now.tv_nsec - command_start.tv_nsec;
    if (ns < 1500000000L) return 0;
    used = 0;
    append("command time limit exceeded");
    return 124;
}

static int script_budget(struct Script *s) {
    if (++s->steps <= SH_STEPS) return within_deadline();
    used = 0;
    append("script execution limit exceeded");
    return 124;
}

static int condition_true(int n, char **args) {
    if (equal(args[0], "[")) {
        if (n < 2 || !equal(args[--n], "]")) return -EINVAL;
    } else if (!equal(args[0], "test")) return -EINVAL;
    if (n == 4 && (equal(args[2], "=") || equal(args[2], "!=")))
        return equal(args[1], args[3]) != equal(args[2], "!=");
    if (n != 3) return -EINVAL;
    if (equal(args[1], "-n")) return *args[2] != 0;
    if (equal(args[1], "-z")) return *args[2] == 0;
    if (!equal(args[1], "-f") && !equal(args[1], "-d")) return -EINVAL;
    return workspace_path(equal(args[1], "-d") ? OP_DIRECTORY : OP_REGULAR, args[2]);
}

static int run_block(struct Script *s, int first, int last) {
    for (int i = first; i < last && !s->exiting; ++i) {
        struct Statement *st = &s->statements[i];
        if (st->op == ELSE && !*st->text) continue;
        s->line = st->line;
        used = 0;
        int rc = script_budget(s);
        if (rc) return rc;
        char storage[COMMAND_CAP + 1];
        struct Pipeline p;
        rc = parse(st->text, &p, storage, s);
        if (rc) return rc;
        int n = p.start[1];
        char **args = p.args;
        int simple = p.stages == 1 && !p.input && !p.redirect;
        if (st->op == FOR) {
            if (!simple || n < 3 || !equal(args[2], "in")) return -EINVAL;
            for (int k = 3; k < n && !s->exiting; ++k) {
                rc = script_budget(s);
                if (!rc) rc = bind_variable(s, args[1], args[k]);
                if (!rc) rc = run_block(s, i + 1, st->end);
                if (rc) return rc;
            }
            i = st->end;
            continue;
        }
        if (st->op == IF) {
            int test = simple ? condition_true(n, args) : -EINVAL;
            if (test < 0) return test;
            int alt = st->alternative < 0 ? st->end : st->alternative;
            rc = test ? run_block(s, i + 1, alt) : run_block(s, alt, st->end);
            if (rc) return rc;
            i = st->end;
            continue;
        }
        if (simple && equal(args[0], "exit")) {
            int code = n == 1 ? 0 : n == 2 ? positive_count(args[1]) : -1;
            if (code < 0 || code > 255) return -EINVAL;
            s->exiting = 1;
            return code;
        }
        if (simple && n == 1 && name_char(args[0][0], 1)) {
            char *eq = args[0];
            while (name_char(*eq, 0)) ++eq;
            if (*eq == '=') {
                *eq = 0;
                rc = bind_variable(s, args[0], eq + 1);
                if (rc) return rc;
                continue;
            }
        }
        rc = execute_pipeline(&p, s);
        if (rc) return rc;
        if (used > sizeof(s->result) - s->bytes) return -EFBIG;
        for (unsigned j = 0; j < used; ++j) s->result[s->bytes++] = output[j];
    }
    return 0;
}

static int run_script(int n, char **args, int *app_stdout) {
    if (n < 2 || args[1][0] == '-') return -EINVAL;
    char path[PATH_CAP], saved[PATH_CAP];
    int rc = normalize(args[1], path);
    if (rc < 0) return rc;
    if (!writable(path)) return -EPERM;
    rc = workspace_path(OP_READ, path);
    if (rc) return rc;

    static struct Script s; // Session is sequential; nested sh is rejected.
    s.argc = n - 1;
    s.argv = args + 1;
    s.vars = s.count = s.steps = s.exiting = s.app_stdout = 0;
    s.bytes = 0;
    s.line = 1;
    unsigned size = used;
    used = 0;
    for (unsigned j = 0; j < size; ++j) {
        if (!output[j]) return -EINVAL;
        s.source[j] = output[j];
    }
    s.source[size] = 0;
    unsigned len = length(cwd);
    for (unsigned j = 0; j <= len; ++j) saved[j] = cwd[j];
    s.caller_cwd = saved;
    rc = plan_script(&s, size);
    if (!rc) rc = run_block(&s, 0, s.count);
    if (workspace(OP_RESTORE, 0, NULL, NULL)) finish(1);
    s.caller_cwd = NULL;
    s.argv = NULL;
    if (rc && !s.exiting) {
        if (rc < 0) rc = describe_error(rc);
        if (used) append("\n");
        append("sh: line "); number(s.line);
        if (s.bytes <= sizeof(output) - used) {
            for (unsigned j = used; j; --j) output[s.bytes + j - 1] = output[j - 1];
            for (unsigned j = 0; j < s.bytes; ++j) output[j] = s.result[j];
            used += s.bytes;
        }
        return rc;
    }
    *app_stdout = s.app_stdout;
    used = s.bytes;
    for (unsigned j = 0; j < used; ++j) output[j] = s.result[j];
    return rc;
}
