#pragma once

// Minimal freestanding ABI shared by the two debug Linux programs. No bionic,
// dynamic relocations, JNI, signal handlers or changes to the app's seccomp policy.
#include <asm/errno.h>
#include <asm/unistd.h>
#include <linux/auxvec.h>
#include <stdint.h>

static inline long syscall6(long number, long a, long b, long c, long d, long e, long f) {
    register long x8 __asm__("x8") = number;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    register long x5 __asm__("x5") = f;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                     : "memory", "cc");
    return x0;
}

#define sys6(name, a, b, c, d, e, f) syscall6(__NR_##name, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), (long)(f))
#define sys5(name, a, b, c, d, e) sys6(name, a, b, c, d, e, 0)
#define sys(name, a, b, c, d) sys5(name, a, b, c, d, 0)

static inline long read_some(int fd, void *dst, unsigned long capacity) {
    long count;
    do {
        count = sys(read, fd, dst, capacity, 0);
    } while (count == -EINTR);
    return count;
}

static inline int write_all(int fd, const char *src, unsigned long size) {
    while (size) {
        long count = sys(write, fd, src, size, 0);
        if (count == -EINTR) continue;
        if (count <= 0) return count < 0 ? (int)count : -EIO;
        src += count;
        size -= count;
    }
    return 0;
}

// Any unsigned 64-bit value fits in 20 decimal digits.
static inline unsigned decimal(char *dst, unsigned long value) {
    char digits[20];
    unsigned n = 0;
    do {
        digits[n++] = '0' + value % 10;
        value /= 10;
    } while (value);
    for (unsigned i = 0; i < n; ++i) dst[i] = digits[n - 1 - i];
    return n;
}

__attribute__((noinline)) static int run(int argc, char **argv);

__attribute__((noreturn)) static void finish(int status) {
    sys(exit_group, status, 0, 0, 0);
    __builtin_unreachable();
}

// Standalone ELF entry gets argc/argv on the stack. Seed the stack protector
// from the kernel's AT_RANDOM before entering compiler-protected C functions.
uintptr_t __stack_chk_guard;

__attribute__((noreturn)) void __stack_chk_fail(void) {
    finish(125);
}

__attribute__((noreturn, used, no_stack_protector))
static void linux_entry(uintptr_t *stack) {
    int argc = (int)stack[0];
    char **argv = (char **)(stack + 1);
    uintptr_t *env = stack + argc + 2;
    while (*env) ++env;
    for (uintptr_t *aux = env + 1; aux[0] != AT_NULL; aux += 2) {
        if (aux[0] == AT_RANDOM) {
            const unsigned char *bytes = (const unsigned char *)aux[1];
            for (unsigned i = 0; i < sizeof(uintptr_t); ++i) {
                __stack_chk_guard = (__stack_chk_guard << 8) | bytes[i];
            }
            finish(run(argc, argv));
        }
    }
    finish(125);
}

__asm__(".text\n.global _start\n.hidden _start\n_start:\n"
        "mov x0, sp\n"
        "b linux_entry\n");
