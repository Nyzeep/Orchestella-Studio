/* SPDX-License-Identifier: MIT */
/* W02·07 Linux AArch64 guest probe. Build without a libc for a small PTY transfer:
 * aarch64-linux-gnu-gcc -Os -Wall -Wextra -Werror -ffreestanding -nostdlib -static -s \
 *   -Wl,--build-id=none,-z,max-page-size=16384 -o sandbox-probe w0207_sandbox_probe.c
 */
#define _GNU_SOURCE
#include <asm/unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/landlock.h>
#include <linux/prctl.h>
#include <linux/seccomp.h>
#include <stddef.h>

static long kernel_call(long number, long a, long b, long c, long d, long e)
{
    register long x8 __asm__("x8") = number;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4) : "memory", "cc");
    return x0;
}

static void write_text(const char *text, size_t size)
{
    kernel_call(__NR_write, 1, (long)text, size, 0, 0);
}

static void write_field(const char *name, long value)
{
    size_t length = 0;
    while (name[length] != '\0') {
        length++;
    }
    write_text(name, length);
    char digits[22];
    char *next = digits + sizeof(digits);
    *--next = '\n';
    unsigned long magnitude = value < 0 ? 0UL - (unsigned long)value : (unsigned long)value;
    do {
        *--next = '0' + magnitude % 10;
        magnitude /= 10;
    } while (magnitude != 0);
    if (value < 0) {
        *--next = '-';
    }
    write_text(next, (digits + sizeof(digits)) - next);
}

static __attribute__((noreturn)) void finish(int status)
{
    kernel_call(__NR_exit, status, 0, 0, 0, 0);
    __builtin_unreachable();
}

static long require_nonnegative(const char *stage, long result)
{
    if (result < 0) {
        write_field(stage, result);
        finish(1);
    }
    return result;
}

static long try_read(const char *file)
{
    long ret = kernel_call(__NR_openat, AT_FDCWD, (long)file, O_RDONLY | O_CLOEXEC, 0, 0);
    if (ret >= 0) {
        kernel_call(__NR_close, ret, 0, 0, 0, 0);
    }
    return ret;
}

void _start(void)
{
    long abi = kernel_call(__NR_landlock_create_ruleset, 0, 0, LANDLOCK_CREATE_RULESET_VERSION, 0, 0);
    write_field("LANDLOCK_ABI=", abi);
    if (abi < 1) {
        finish(1);
    }
    require_nonnegative("ALLOW_DAC_ERROR=", try_read("allow/fixture"));
    require_nonnegative("DENY_DAC_ERROR=", try_read("deny/fixture"));

    struct landlock_ruleset_attr rules = { .handled_access_fs = LANDLOCK_ACCESS_FS_READ_FILE };
    long ruleset = require_nonnegative("LANDLOCK_RULESET_ERROR=", kernel_call(
            __NR_landlock_create_ruleset, (long)&rules, sizeof(rules), 0, 0, 0));
    long allow_dir = require_nonnegative("LANDLOCK_PATH_ERROR=", kernel_call(
            __NR_openat, AT_FDCWD, (long)"allow", O_PATH | O_DIRECTORY | O_CLOEXEC, 0, 0));
    struct landlock_path_beneath_attr allow = {
        .allowed_access = LANDLOCK_ACCESS_FS_READ_FILE,
        .parent_fd = allow_dir,
    };
    require_nonnegative("LANDLOCK_RULE_ERROR=", kernel_call(
            __NR_landlock_add_rule, ruleset, LANDLOCK_RULE_PATH_BENEATH, (long)&allow, 0, 0));
    kernel_call(__NR_close, allow_dir, 0, 0, 0, 0);
    require_nonnegative("NO_NEW_PRIVS_ERROR=", kernel_call(__NR_prctl, PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0));
    require_nonnegative("LANDLOCK_RESTRICT_ERROR=", kernel_call(__NR_landlock_restrict_self, ruleset, 0, 0, 0, 0));
    kernel_call(__NR_close, ruleset, 0, 0, 0, 0);

    require_nonnegative("LANDLOCK_ALLOW_ERROR=", try_read("allow/fixture"));
    write_field("LANDLOCK_ALLOW=", 1);
    long denied = try_read("deny/fixture");
    write_field("LANDLOCK_DENY_ERRNO=", denied < 0 ? -denied : 0);
    if (denied != -EACCES) {
        finish(1);
    }

    /* getppid is harmless. Restrict only this process with a distinguishable errno. */
    require_nonnegative("SECCOMP_BASELINE_ERROR=", kernel_call(__NR_getppid, 0, 0, 0, 0, 0));
    static const struct sock_filter filter[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_getppid, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog program = {
        .len = sizeof(filter) / sizeof(filter[0]),
        .filter = (struct sock_filter *)filter,
    };
    require_nonnegative("SECCOMP_INSTALL_ERROR=", kernel_call(
            __NR_seccomp, SECCOMP_SET_MODE_FILTER, 0, (long)&program, 0, 0));
    long mode = kernel_call(__NR_prctl, PR_GET_SECCOMP, 0, 0, 0, 0);
    long blocked = kernel_call(__NR_getppid, 0, 0, 0, 0, 0);
    write_field("SECCOMP_MODE=", mode);
    write_field("SECCOMP_DENY_ERRNO=", blocked < 0 ? -blocked : 0);
    finish(mode == SECCOMP_MODE_FILTER && blocked == -EPERM ? 0 : 1);
}
