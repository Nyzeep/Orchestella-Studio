// SPDX-License-Identifier: GPL-3.0-or-later
// musl resolves "__dls3" by name after self-relocation and TLS setup.
// Interpose there, before it can inspect environment variables or map an app.
#define __dls3 musl_start_fixed_app
#include "ldso/dynlink.c"
#undef __dls3
#include <sys/prctl.h>
#include "compat_seccomp.h"

void __dls3(size_t *sp, size_t *auxv)
{
    static char path[PATH_MAX], directory[PATH_MAX];
    char **args = (char **)(sp + 1);
    size_t phdr;
    if (*sp != 2 || args[3] ||
        !search_vec(auxv, &phdr, AT_PHDR) || phdr != (size_t)ldso.phdr ||
        prctl(PR_SET_NO_NEW_PRIVS, 1UL, 0UL, 0UL, 0UL))
        _exit(ISOLATION_FAILURE);

    // Never use argv[0], cwd, PATH, LD_* or the system library search path.
    // The signed install directory is read-only to this UID. A package update
    // that unlinks the loader changes /proc/self/exe and fails closed.
    ssize_t n = readlink("/proc/self/exe", directory, sizeof directory);
    if (n <= 0 || n >= sizeof directory || directory[0] != '/' ||
        strchr(directory, ':') || strchr(directory, '\n')) _exit(ISOLATION_FAILURE);
    char *leaf = strrchr(directory, '/');
    if (!leaf || leaf == directory || strcmp(leaf, "/liborchestella_musl.so")) _exit(ISOLATION_FAILURE);
    *leaf = 0;
    const char *image = NULL;
#define APP(name) if (!strcmp(args[1], #name)) image = "liborchestella_" #name ".so";
#include "compat_apps.h"
#undef APP
    if (!image) _exit(ISOLATION_FAILURE);
    int length = snprintf(path, sizeof path, "%s/%s", directory, image);
    if (length <= 0 || (size_t)length >= sizeof path)
        _exit(ISOLATION_FAILURE);
    sys_path = directory;
    args[0] = "liborchestella_musl.so";
    args[1] = path;
    musl_start_fixed_app(sp, auxv);
}
