#include "linux_arm64.h"
#include "compat_seccomp.h"

// Independent stdin-only wc for the C locale. Usable on arm64 Linux without
// Android, a shell, a rootfs, or any understanding of the session protocol.
static int run(int argc, char **argv) {
    if (restrict_tool(0)) return ISOLATION_FAILURE;
    if (argc == 2) {
        const char *p = argv[1], *q = TOOL_PROBE;
        while (*p && *p == *q) ++p, ++q;
        if (*p == *q) return write_all(1, TOOL_READY, sizeof(TOOL_READY) - 1) != 0;
    }
    char option = 0;
    if (argc == 2 && argv[1][0] == '-' && argv[1][1] && !argv[1][2]) {
        option = argv[1][1];
        if (option != 'l' && option != 'w' && option != 'c') return 2;
    } else if (argc != 1) {
        return 2;
    }

    unsigned long lines = 0, words = 0, bytes = 0;
    int in_word = 0;
    char buffer[8192];
    for (;;) {
        long count = read_some(0, buffer, sizeof(buffer));
        if (count < 0) return 1;
        if (count == 0) break;
        bytes += count;
        for (long i = 0; i < count; ++i) {
            char c = buffer[i];
            int space = c == ' ' || (c >= '\t' && c <= '\r');
            lines += c == '\n';
            words += !in_word && !space;
            in_word = !space;
        }
    }

    char output[3 * (20 + 1)];
    unsigned used = 0;
    if (!option || option == 'l') used += decimal(output + used, lines);
    if (!option) output[used++] = ' ';
    if (!option || option == 'w') used += decimal(output + used, words);
    if (!option) output[used++] = ' ';
    if (!option || option == 'c') used += decimal(output + used, bytes);
    output[used++] = '\n';
    return write_all(1, output, used) == 0 ? 0 : 1;
}
