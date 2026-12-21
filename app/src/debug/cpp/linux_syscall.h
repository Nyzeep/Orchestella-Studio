#pragma once

// Raw AArch64 Linux syscalls, including for the static musl tool before parsing input.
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
