// SPDX-License-Identifier: GPL-3.0-or-later
// musl resolves "__dls3" by name after self-relocation and TLS setup.
// Interpose there, before it can inspect environment variables or map an app.
//
// Supported fail-closed launch modes:
//   1. <loader> <framed_app>                   (legacy compat_app.c workers)
//   2. <loader> --elf-run <cli_app> -- [args]  (unmodified upstream ARM64 ELFs)
//   3. <loader> --check-elf <app>              (dynamic link/ABI check, no main)
//   4. <loader> --wayland-client <wl_app> -- [args] (fd 3 Wayland client)
#include <stddef.h>

enum OrchestellaMode {
    MODE_FRAMED = 0,
    MODE_ELF_CLI = 1,
    MODE_CHECK_ELF = 2,
    MODE_WAYLAND = 3,
};
static int orchestella_mode;

static int orchestella_env_allowed(const char *entry);
static void orchestella_check_dso(const char *rpath_orig, size_t dyn_mask);
static void orchestella_check_interp(const void *phdr, size_t phnum, size_t phent, const void *base);
static void orchestella_pre_entry(size_t entry, char **sp_after_argc);

#define __dls3 musl_start_fixed_app
#include "dynlink_hooked.c"
#undef __dls3
#include <sys/prctl.h>
#include <sys/time.h>
#include "compat_seccomp.h"

#define ORCHESTELLA_MAX_CLI_ARGS 32
#define ORCHESTELLA_MAX_ARG_LEN 1024
#define ORCHESTELLA_MAX_ARG_BYTES 4096
#define ORCHESTELLA_MUSL_INTERP "/lib/ld-musl-aarch64.so.1"

static int orchestella_env_allowed(const char *entry)
{
    if (!entry || !*entry) return 0;
    if (!strncmp(entry, "LD_", 3)) return 0;
    if (orchestella_mode == MODE_FRAMED) return 0;
    static const char *const allowed[] = {
        "LC_ALL=", "LANG=", "TZ=", "TERM=", "NO_COLOR=", "HOME=", "PWD=", NULL
    };
    for (int i = 0; allowed[i]; ++i) {
        size_t len = strlen(allowed[i]);
        if (!strncmp(entry, allowed[i], len)) {
            if (strlen(entry) > 128) return 0;
            return 1;
        }
    }
    return 0;
}

static void __attribute__((noreturn)) orchestella_fail_isolation(void)
{
    register long x8 __asm__("x8") = 94; /* __NR_exit_group on aarch64 */
    register long x0 __asm__("x0") = 122; /* ISOLATION_FAILURE */
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8) : "memory");
    for (;;) {}
}

// Called from decode_dyn(), including on ldso itself BEFORE reloc_all().
// Must never invoke PLT/GOT library functions (strchr/strstr/_exit).
// Raw DT_NEEDED traversal ('/' and "..") is rejected in load_library().
static void orchestella_check_dso(const char *rpath_orig, size_t dyn_mask)
{
    if (dyn_mask & (1UL << DT_TEXTREL))
        orchestella_fail_isolation();
    if (rpath_orig) {
        // Legacy framed tools forbid RPATH/RUNPATH entirely.
        // Generic ELF modes allow only literal "$ORIGIN" mapped to sys_path.
        if (orchestella_mode == MODE_FRAMED ||
            rpath_orig[0] != '$' || rpath_orig[1] != 'O' || rpath_orig[2] != 'R' ||
            rpath_orig[3] != 'I' || rpath_orig[4] != 'G' || rpath_orig[5] != 'I' ||
            rpath_orig[6] != 'N' || rpath_orig[7] != '\0')
            orchestella_fail_isolation();
    }
}

static void orchestella_check_interp(const void *phdr_ptr, size_t phnum, size_t phent, const void *base)
{
    const Phdr *ph = (const Phdr *)phdr_ptr;
    int has_interp = 0;
    for (size_t i = 0; i < phnum; ++i) {
        const Phdr *seg = (const Phdr *)((const char *)ph + i * phent);
        if (seg->p_type == PT_LOAD) {
            if (seg->p_align < 16384 || (seg->p_flags & (PF_W | PF_X)) == (PF_W | PF_X))
                _exit(ISOLATION_FAILURE);
        } else if (seg->p_type == PT_INTERP) {
            if (orchestella_mode == MODE_FRAMED) _exit(ISOLATION_FAILURE);
            if (seg->p_filesz != sizeof(ORCHESTELLA_MUSL_INTERP)) _exit(ISOLATION_FAILURE);
            const char *interp = (const char *)base + seg->p_vaddr;
            if (strcmp(interp, ORCHESTELLA_MUSL_INTERP)) _exit(ISOLATION_FAILURE);
            has_interp = 1;
        }
    }
    if (orchestella_mode == MODE_CHECK_ELF) {
        dprintf(1, "pt_interp=%s\n", has_interp ? ORCHESTELLA_MUSL_INTERP : "none");
        dprintf(1, "rpath_policy=%s\n", orchestella_mode == MODE_FRAMED ? "none" : "origin-only");
        dprintf(1, "page_align_min=16384\n");
    }
}

static void orchestella_pre_entry(size_t entry, char **sp_after_argc)
{
    if (orchestella_mode == MODE_ELF_CLI) {
        if (restrict_elf_cli()) _exit(ISOLATION_FAILURE);
        const struct itimerval timer = {.it_value.tv_sec = 2};
        if (setitimer(ITIMER_REAL, &timer, NULL) < 0) _exit(ISOLATION_FAILURE);
    } else if (orchestella_mode == MODE_WAYLAND) {
        if (restrict_wayland_client()) _exit(ISOLATION_FAILURE);
    }
    CRTJMP((void *)entry, sp_after_argc);
}

static const char *find_framed_app(const char *name)
{
#define APP(id) if (!strcmp(name, #id)) return "liborchestella_" #id ".so";
#include "compat_apps.h"
#undef APP
    return NULL;
}

static const char *find_cli_app(const char *name)
{
#define CLI_APP(id) if (!strcmp(name, #id)) return "liborchestella_" #id ".so";
#include "compat_cli_apps.h"
#undef CLI_APP
    return NULL;
}

static const char *find_wl_app(const char *name)
{
#define WL_APP(id) if (!strcmp(name, #id)) return "liborchestella_" #id ".so";
#include "compat_wl_apps.h"
#undef WL_APP
    return NULL;
}

static int validate_cli_args(size_t count, char **args)
{
    if (count > ORCHESTELLA_MAX_CLI_ARGS) return 0;
    size_t total = 0;
    for (size_t i = 0; i < count; ++i) {
        if (!args[i]) return 0;
        size_t len = strlen(args[i]);
        if (len > ORCHESTELLA_MAX_ARG_LEN || len > ORCHESTELLA_MAX_ARG_BYTES - total) return 0;
        total += len;
    }
    return 1;
}

void __dls3(size_t *sp, size_t *auxv)
{
    static char path[PATH_MAX], directory[PATH_MAX], argv0_opt[96];
    size_t argc = *sp;
    char **args = (char **)(sp + 1);
    size_t phdr;
    if (argc < 2 || !search_vec(auxv, &phdr, AT_PHDR) || phdr != (size_t)ldso.phdr ||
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
    sys_path = directory;

    const char *image = NULL;
    const char *app_name = NULL;
    int cli_dispatch = 0;

    if (argc == 2) {
        orchestella_mode = MODE_FRAMED;
        image = find_framed_app(args[1]);
        app_name = args[1];
    } else if (argc == 3 && !strcmp(args[1], "--check-elf")) {
        orchestella_mode = MODE_CHECK_ELF;
        app_name = args[2];
        image = find_cli_app(app_name);
        if (!image) image = find_wl_app(app_name);
        if (!image) image = find_framed_app(app_name);
    } else if (argc >= 4 && !strcmp(args[1], "--elf-run") && !strcmp(args[3], "--")) {
        orchestella_mode = MODE_ELF_CLI;
        app_name = args[2];
        image = find_cli_app(app_name);
        cli_dispatch = 1;
        if (!validate_cli_args(argc - 4, args + 4)) _exit(ISOLATION_FAILURE);
    } else if (argc >= 4 && !strcmp(args[1], "--wayland-client") && !strcmp(args[3], "--")) {
        orchestella_mode = MODE_WAYLAND;
        app_name = args[2];
        image = find_wl_app(app_name);
        cli_dispatch = 1;
        if (!validate_cli_args(argc - 4, args + 4)) _exit(ISOLATION_FAILURE);
    } else {
        _exit(ISOLATION_FAILURE);
    }

    if (!image) _exit(ISOLATION_FAILURE);

    // Explicitly validate envp after the argc-sized argv array.
    // Any LD_* or unexpected variable fails closed with ISOLATION_FAILURE.
    char **envp = args + argc + 1;
    size_t env_count = 0;
    for (char **e = envp; *e; ++e) {
        if (++env_count > 16 || !orchestella_env_allowed(*e))
            _exit(ISOLATION_FAILURE);
    }

    int length = snprintf(path, sizeof path, "%s/%s", directory, image);
    if (length <= 0 || (size_t)length >= sizeof path)
        _exit(ISOLATION_FAILURE);

    if (orchestella_mode == MODE_CHECK_ELF) {
        args[0] = "liborchestella_musl.so";
        args[1] = "--list";
        args[2] = path;
    } else if (cli_dispatch) {
        int opt_len = snprintf(argv0_opt, sizeof argv0_opt, "--argv0=%s", app_name);
        if (opt_len <= 0 || (size_t)opt_len >= sizeof argv0_opt)
            _exit(ISOLATION_FAILURE);
        args[0] = "liborchestella_musl.so";
        args[1] = argv0_opt;
        args[2] = "--";
        args[3] = path;
    } else {
        args[0] = "liborchestella_musl.so";
        args[1] = path;
    }
    musl_start_fixed_app(sp, auxv);
}
