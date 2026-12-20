#pragma once

// Byte-oriented filters over the current frame. Never interpret input as
// commands, paths or NUL-terminated strings. The session is single-threaded.
static int is_filter(const char *name) {
    return equal(name, "head") || equal(name, "tail") || equal(name, "sort") ||
           equal(name, "uniq") || equal(name, "grep") || equal(name, "cut");
}

static int positive_count(const char *s) {
    if (!*s) return -1;
    int n = 0;
    while (*s) {
        if (*s < '0' || *s > '9' || n > 10000000) return -1;
        n = 10 * n + *s++ - '0';
    }
    return n;
}

struct Filter {
    const char *name, *pattern, *file;
    int limit, reverse, unique, count, ignore_case, invert, numbered;
    char delimiter;
};

static int parse_filter(struct Filter *f, int n, char **args, int has_input) {
    f->name = args[0];
    f->pattern = f->file = NULL;
    f->limit = 10;
    f->ignore_case = f->invert = f->numbered = f->count = f->reverse = f->unique = 0;
    f->delimiter = '\t';
    int grep = equal(f->name, "grep"), cut = equal(f->name, "cut");
    int slice = equal(f->name, "head") || equal(f->name, "tail");
    int sort = equal(f->name, "sort");
    if (cut) f->limit = 0;
    int i = 1;
    while (i < n && args[i][0] == '-' && args[i][1]) {
        const char *option = args[i++] + 1;
        if (equal(option, "-")) break;
        if (slice || cut) {
            char key = *option++;
            if (!*option && i == n) return -EINVAL;
            const char *value = *option ? option : args[i++];
            if (cut && key == 'd' && *value && !value[1]) f->delimiter = *value;
            else if (key == (cut ? 'f' : 'n')) f->limit = positive_count(value);
            else return -EINVAL;
            if (f->limit < 0) return -EINVAL;
            continue;
        }
        for (; *option; ++option) {
            if (grep && *option == 'F') continue;
            if (grep && *option == 'i') f->ignore_case = 1;
            else if (grep && *option == 'v') f->invert = 1;
            else if (grep && *option == 'n') f->numbered = 1;
            else if (sort && *option == 'r') f->reverse = 1;
            else if (sort && *option == 'u') f->unique = 1;
            else if (!sort && *option == 'c') f->count = 1;
            else return -EINVAL;
        }
    }
    if (cut && !f->limit) return -EINVAL;
    if (grep) {
        if (i == n) return -EINVAL;
        f->pattern = args[i++];
    }
    if (!has_input) {
        if (i == n) return -EINVAL;
        f->file = args[i++];
    }
    return i == n ? 0 : -EINVAL;
}

static char filter_data[sizeof(output)];

// A line starts at a byte index in 0..65535. Include a final unterminated
// line, without inventing another empty line after a trailing LF.
static uint16_t line_start[sizeof(output)], work[sizeof(output)];

static unsigned line_end(unsigned start, unsigned size) {
    while (start < size && filter_data[start] != '\n') ++start;
    return start;
}

static int compare_lines(unsigned a, unsigned b, unsigned size) {
    while (a < size && b < size && filter_data[a] != '\n' && filter_data[b] != '\n') {
        int diff = (unsigned char)filter_data[a++] - (unsigned char)filter_data[b++];
        if (diff) return diff;
    }
    return (a < size && filter_data[a] != '\n') - (b < size && filter_data[b] != '\n');
}

// Bottom-up merge sort keeps space bounded even for 65536 empty lines.
static uint16_t *sort_lines(unsigned lines, unsigned size, int reverse) {
    uint16_t *from = line_start, *to = work;
    for (unsigned width = 1; width < lines; width *= 2) {
        for (unsigned i = 0; i < lines; i += 2 * width) {
            unsigned mid = i + width < lines ? i + width : lines;
            unsigned end = mid + width < lines ? mid + width : lines;
            unsigned left = i, right = mid;
            for (unsigned j = i; j < end; ++j) {
                int take_left = right == end || (left < mid &&
                    compare_lines(from[left], from[right], size) * (reverse ? -1 : 1) <= 0);
                to[j] = take_left ? from[left++] : from[right++];
            }
        }
        uint16_t *temp = from; from = to; to = temp;
    }
    return from;
}

static unsigned char fold(char c, int ignore_case) {
    return ignore_case && c >= 'A' && c <= 'Z' ? c + ('a' - 'A') : (unsigned char)c;
}

// Fixed-string grep. Reuse sort scratch for the KMP prefix table so a
// repeated prefix cannot multiply the 64 KiB input by the pattern length.
static unsigned match_step(const struct Filter *f, unsigned matched, char c) {
    c = fold(c, f->ignore_case);
    while (matched && c != fold(f->pattern[matched], f->ignore_case)) matched = work[matched - 1];
    return matched + (c == fold(f->pattern[matched], f->ignore_case));
}

static int matches(const struct Filter *f, unsigned pos, unsigned end) {
    if (!*f->pattern) return 1;
    unsigned matched = 0;
    while (pos < end) {
        matched = match_step(f, matched, filter_data[pos++]);
        if (!f->pattern[matched]) return 1;
    }
    return 0;
}

static void cut_field(const struct Filter *f, unsigned *start, unsigned *end) {
    unsigned pos = *start, first = *start;
    int field = 1;
    while (pos < *end) {
        if (filter_data[pos] == f->delimiter) {
            if (field == f->limit) break;
            first = pos + 1;
            ++field;
        }
        ++pos;
    }
    if (field == 1 && pos == *end) return; // Pass undelimited lines through.
    *start = field == f->limit ? first : pos;
    *end = pos;
}

static int apply_filter(const struct Filter *f) {
    unsigned size = used, lines = 0;
    for (unsigned i = 0; i < size; ++i) {
        if (!i || output[i - 1] == '\n') line_start[lines++] = (uint16_t)i;
        filter_data[i] = output[i];
    }
    used = 0;
    if (f->pattern) {
        work[0] = 0;
        for (unsigned i = 1; f->pattern[0] && f->pattern[i]; ++i)
            work[i] = (uint16_t)match_step(f, work[i - 1], f->pattern[i]);
    }
    int sort = equal(f->name, "sort"), uniq = equal(f->name, "uniq");
    uint16_t *order = sort ? sort_lines(lines, size, f->reverse) : line_start;
    unsigned first = 0, last = lines, selected = 0;
    if (equal(f->name, "head") && (unsigned)f->limit < lines) last = f->limit;
    if (equal(f->name, "tail") && (unsigned)f->limit < lines) first = lines - f->limit;
    for (unsigned i = first; i < last; ++i) {
        unsigned start = order[i], end = line_end(start, size);
        int newline = end < size || sort || uniq || f->pattern;
        if (f->pattern) {
            if (matches(f, start, end) == f->invert) continue;
            ++selected;
            if (f->count) continue;
            if (f->numbered) { number(i + 1); append(":"); }
        } else if (uniq || f->unique) {
            unsigned begin = i;
            while (i + 1 < last && !compare_lines(start, order[i + 1], size)) ++i;
            if (f->count) { number(i - begin + 1); append(" "); }
        } else if (equal(f->name, "cut")) {
            cut_field(f, &start, &end);
        }
        if (end - start + newline > sizeof(output) - used) return -EFBIG;
        while (start < end) output[used++] = filter_data[start++];
        if (newline) output[used++] = '\n';
    }
    if (f->pattern && f->count) { number(selected); append("\n"); }
    return f->pattern && !selected ? 1 : 0;
}
