#include "compat_seccomp.h"
#include "linux_syscall.h"
#include <asm/signal.h>
#include <linux/audit.h>
#include <linux/fcntl.h>
#include <linux/filter.h>
#include <linux/mman.h>
#include <linux/prctl.h>
#include <linux/seccomp.h>
#include <stddef.h>

// Avoid pulling host/musl resource headers into freestanding or loader objects.
#define COMPAT_RLIMIT_CPU 0
#define COMPAT_RLIMIT_FSIZE 1
#define COMPAT_RLIMIT_CORE 4
#define COMPAT_RLIMIT_NOFILE 7
#define COMPAT_RLIMIT_AS 9
#define COMPAT_F_GETFD 1
#define COMPAT_F_SETFD 2
#define COMPAT_F_GETFL 3
#define COMPAT_F_ADD_SEALS 1033
#define COMPAT_F_GET_SEALS 1034

struct compat_rlimit64 {
    uint64_t rlim_cur;
    uint64_t rlim_max;
};

static int set_rlimit_cap(int resource, uint64_t cap) {
    struct compat_rlimit64 old, next;
    if (sys(prlimit64, 0, resource, 0, &old) < 0) return -EPERM;
    uint64_t limit = old.rlim_max < cap ? old.rlim_max : cap;
    next.rlim_cur = limit;
    next.rlim_max = limit;
    return sys(prlimit64, 0, resource, &next, 0) < 0 ? -EPERM : 0;
}

// Separate, single-threaded ELFs. Filters only stack on the Android policy.
// Check the ABI before the syscall number. Unknown calls fail closed.
#define LOAD(field) BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, field))
#define EQ(n, yes, no) BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (n), (yes), (no))
#define ALLOW BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW)
#define DENY BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM)
#define BEGIN LOAD(arch), EQ(AUDIT_ARCH_AARCH64, 1, 0), \
    BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS), LOAD(nr)
#define ACCEPT(name) EQ(__NR_##name, 0, 1), ALLOW
#define ONLY(name, value) EQ(__NR_##name, 0, 4), LOAD(args[0]), EQ(value, 0, 1), ALLOW, DENY
#define ALLOW_FD12(name) EQ(__NR_##name, 0, 5), LOAD(args[0]), EQ(1, 1, 0), EQ(2, 0, 1), ALLOW, DENY
#define ALLOW_FD_LE2(name) EQ(__NR_##name, 0, 4), LOAD(args[0]), \
    BPF_JUMP(BPF_JMP | BPF_JGT | BPF_K, 2, 1, 0), ALLOW, DENY
// No executable pages and no mapping a file, Binder or device descriptor.
#define HEAP ACCEPT(brk), ACCEPT(munmap), ACCEPT(mremap), ACCEPT(madvise), \
    EQ(__NR_mmap, 0, 6), LOAD(args[3]), BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, MAP_ANONYMOUS, 0, 3), \
    LOAD(args[2]), BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, PROT_EXEC, 1, 0), ALLOW, DENY, \
    EQ(__NR_mprotect, 0, 4), LOAD(args[2]), BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, PROT_EXEC, 1, 0), ALLOW, DENY
// Wayland shm client needs MAP_SHARED on its own memfd, still never PROT_EXEC.
#define HEAP_NO_EXEC ACCEPT(brk), ACCEPT(munmap), ACCEPT(mremap), ACCEPT(madvise), \
    EQ(__NR_mmap, 0, 4), LOAD(args[2]), BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, PROT_EXEC, 1, 0), ALLOW, DENY, \
    EQ(__NR_mprotect, 0, 4), LOAD(args[2]), BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, PROT_EXEC, 1, 0), ALLOW, DENY

static int install(const struct sock_filter *instructions, unsigned short count) {
    // Only one thread, before accepting input. Static storage avoids a
    // cross-object GOT relocation for the stack guard in the loaderless ELFs.
    static struct sock_fprog program;
    program.len = count;
    program.filter = (struct sock_filter *)instructions;
    if (sys(prctl, PR_SET_NO_NEW_PRIVS, 1, 0, 0) ||
        sys(prctl, PR_GET_NO_NEW_PRIVS, 0, 0, 0) != 1 ||
        sys(prctl, PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &program, 0)) return -EPERM;
    return 0;
}

#define INSTALL(filter) install(filter, sizeof(filter) / sizeof((filter)[0]))

static int check_transport(void) {
    // A pre-existing Android filter or PR_GET_SECCOMP alone proves nothing.
    // These probes never connect or send anything, even on a broken kernel.
    if (sys(socket, 2, 1, 0, 0) != -EPERM || sys(ioctl, -1, 0, 0, 0) != -EPERM) return -EPERM;
    return 0;
}

int check_broker(void) {
    if (sys(prctl, PR_GET_NO_NEW_PRIVS, 0, 0, 0) != 1 || check_transport()) return -EPERM;
    // Verify prlimit64 stays denied after broker filter install (self and other PIDs).
    if (sys(prlimit64, 1, COMPAT_RLIMIT_CORE, 0, 0) != -EPERM ||
        sys(prlimit64, 0, COMPAT_RLIMIT_AS, 0, 0) != -EPERM) return -EPERM;
    return 0;
}

// Trusted workspace broker. Its only exec sites use the two APK-relative
// constants (wc and lua; musl tools run in separate host-spawned processes).
// It owns path resolution, file/project frames and atomic publish.
// No sockets, Binder ioctls, ptrace, process_vm_*, mounts or general IPC.
int restrict_broker(void) {
    static const struct sock_filter filter[] = {
        BEGIN, ACCEPT(read), ACCEPT(write), ACCEPT(close), ACCEPT(exit_group), ACCEPT(exit),
        ACCEPT(openat), ACCEPT(mkdirat), ACCEPT(unlinkat), ACCEPT(renameat), ACCEPT(renameat2),
        ACCEPT(getdents64), ACCEPT(fstat), ACCEPT(newfstatat), ACCEPT(utimensat), ACCEPT(flock),
        ACCEPT(getpid), ACCEPT(getppid), ACCEPT(getuid), ACCEPT(getgid), ACCEPT(uname),
        ACCEPT(clock_gettime), ACCEPT(pipe2), ACCEPT(dup3), ONLY(clone, SIGCHLD), ACCEPT(wait4),
        ACCEPT(execve),
        EQ(__NR_prctl, 0, 7), LOAD(args[0]), EQ(PR_SET_PDEATHSIG, 3, 0),
        EQ(PR_SET_NO_NEW_PRIVS, 2, 0), EQ(PR_GET_NO_NEW_PRIVS, 1, 0),
        EQ(PR_SET_SECCOMP, 0, 1), ALLOW, DENY,
        // Inherited only by compat's wc/lua children (not musl tools).
        ACCEPT(set_tid_address), ACCEPT(writev), ACCEPT(setitimer), ACCEPT(rt_sigprocmask),
        ACCEPT(rt_sigaction), ACCEPT(rt_sigreturn), ACCEPT(lseek), ACCEPT(geteuid), ACCEPT(getegid),
        ACCEPT(nanosleep), ACCEPT(clock_nanosleep),
        HEAP, DENY,
    };
    if (set_rlimit_cap(COMPAT_RLIMIT_CORE, 0)) return -EPERM;
    return INSTALL(filter) ? -EPERM : check_broker();
}

int check_worker(void) {
    // Probe raw calls outside the guest path mapper and the command parser.
    // An empty executable name cannot launch any binary.
    if (check_transport() || sys(openat, AT_FDCWD, ".", O_RDONLY, 0) != -EPERM ||
        sys(execve, "", 0, 0, 0) != -EPERM || sys(getppid, 0, 0, 0, 0) != -EPERM ||
        sys(read, 4, 0, 0, 0) != -EPERM || sys(write, 2, 0, 0, 0) != -EPERM ||
        sys6(mmap, 0, 0, PROT_EXEC, MAP_ANONYMOUS | MAP_PRIVATE, -1, 0) != -EPERM) return -EPERM;
    return 0;
}

// Terminal parser, filters and sh. Only its two private pipes and metadata.
int restrict_interpreter(void) {
    static const struct sock_filter filter[] = {
        BEGIN, ONLY(read, 0), ONLY(write, 1), ACCEPT(exit_group), ACCEPT(clock_gettime),
        ACCEPT(uname), ACCEPT(getpid), ACCEPT(getuid), ACCEPT(getgid), DENY,
    };
    return INSTALL(filter) ? -EPERM : check_worker();
}

int restrict_tool(int lua) {
    static const struct sock_filter wc_filter[] = {
        BEGIN, ONLY(read, 0), ONLY(write, 1), ACCEPT(exit_group), DENY,
    };
    static const struct sock_filter lua_filter[] = {
        BEGIN, EQ(__NR_read, 0, 5), LOAD(args[0]), EQ(0, 1, 0), EQ(3, 0, 1), ALLOW, DENY,
        ONLY(write, 1), ONLY(writev, 1), ACCEPT(close), ACCEPT(exit), ACCEPT(exit_group),
        ACCEPT(clock_gettime), ACCEPT(setitimer), HEAP, DENY,
    };
    return (lua ? INSTALL(lua_filter) : INSTALL(wc_filter)) ? -EPERM : check_worker();
}

// Dynamically linked tools only need stdin. Even the optional Lua data
// descriptor is denied. All library mapping must finish before this point.
int restrict_app(void) {
    static const struct sock_filter filter[] = {
        BEGIN, ONLY(read, 0), ONLY(write, 1), ONLY(writev, 1), ACCEPT(exit), ACCEPT(exit_group),
        ACCEPT(clock_gettime), ACCEPT(setitimer), HEAP, DENY,
    };
    if (set_rlimit_cap(COMPAT_RLIMIT_CORE, 0) || INSTALL(filter) || sys(read, 3, 0, 0, 0) != -EPERM)
        return -EPERM;
    return check_worker();
}

// Unmodified upstream CLI ELFs loaded by liborchestella_musl.so. Applied right
// before jumping to the target entry point (before .init_array and main).
// Allows stdin(0) via read/readv (musl fread uses readv), stdout(1), stderr(2),
// signals and non-exec heap only. Denies paths, exec, clone/fork, sockets, ioctls, PROT_EXEC.
int restrict_elf_cli(void) {
    static const struct sock_filter filter[] = {
        BEGIN, ONLY(read, 0), ONLY(readv, 0), ALLOW_FD12(write), ALLOW_FD12(writev), ALLOW_FD_LE2(fstat),
        ACCEPT(close), ACCEPT(lseek), ACCEPT(exit), ACCEPT(exit_group),
        ACCEPT(clock_gettime), ACCEPT(setitimer), ACCEPT(nanosleep), ACCEPT(clock_nanosleep),
        ACCEPT(rt_sigaction), ACCEPT(rt_sigprocmask), ACCEPT(rt_sigreturn),
        ACCEPT(getpid), ACCEPT(getuid), ACCEPT(getgid), ACCEPT(geteuid), ACCEPT(getegid),
        ACCEPT(uname), ACCEPT(set_tid_address), HEAP, DENY,
    };
    if (set_rlimit_cap(COMPAT_RLIMIT_CORE, 0) ||
        set_rlimit_cap(COMPAT_RLIMIT_FSIZE, 0) ||
        set_rlimit_cap(COMPAT_RLIMIT_CPU, 2) ||
        set_rlimit_cap(COMPAT_RLIMIT_NOFILE, 16) ||
        set_rlimit_cap(COMPAT_RLIMIT_AS, 256ULL * 1024 * 1024)) return -EPERM;
    if (INSTALL(filter)) return -EPERM;
    if (check_transport() || sys(openat, AT_FDCWD, ".", O_RDONLY, 0) != -EPERM ||
        sys(execve, "", 0, 0, 0) != -EPERM || sys(getppid, 0, 0, 0, 0) != -EPERM ||
        sys(read, 3, 0, 0, 0) != -EPERM || sys(readv, 3, 0, 0, 0) != -EPERM ||
        sys(read, 4, 0, 0, 0) != -EPERM ||
        sys(prlimit64, 0, COMPAT_RLIMIT_AS, 0, 0) != -EPERM ||
        sys6(mmap, 0, 0, PROT_EXEC, MAP_ANONYMOUS | MAP_PRIVATE, -1, 0) != -EPERM) return -EPERM;
    return 0;
}

// Persistent lightweight Linux Wayland client (wl_shm over pre-connected fd 3).
// Creates and seals its own memfd shm pool; cannot open files, sockets or exec.
int restrict_wayland_client(void) {
    static const struct sock_filter filter[] = {
        BEGIN, ONLY(read, 3), ONLY(recvmsg, 3), ONLY(sendmsg, 3),
        ALLOW_FD12(write), ALLOW_FD12(writev), ALLOW_FD_LE2(fstat),
        ACCEPT(memfd_create), ACCEPT(ftruncate),
        EQ(__NR_fcntl, 0, 8), LOAD(args[1]),
        EQ(COMPAT_F_GETFD, 4, 0), EQ(COMPAT_F_SETFD, 3, 0), EQ(COMPAT_F_GETFL, 2, 0),
        EQ(COMPAT_F_ADD_SEALS, 1, 0), EQ(COMPAT_F_GET_SEALS, 0, 1), ALLOW, DENY,
        ACCEPT(close), ACCEPT(exit), ACCEPT(exit_group),
        ACCEPT(clock_gettime), ACCEPT(nanosleep), ACCEPT(clock_nanosleep),
        ACCEPT(rt_sigaction), ACCEPT(rt_sigprocmask), ACCEPT(rt_sigreturn),
        ACCEPT(getpid), ACCEPT(getuid), ACCEPT(getgid), ACCEPT(geteuid), ACCEPT(getegid),
        ACCEPT(uname), ACCEPT(set_tid_address), HEAP_NO_EXEC, DENY,
    };
    if (set_rlimit_cap(COMPAT_RLIMIT_CORE, 0) ||
        // Must allow ftruncate(memfd, POOL_BYTES=1152000); openat is denied so no file can be written.
        set_rlimit_cap(COMPAT_RLIMIT_FSIZE, 2ULL * 1024 * 1024) ||
        set_rlimit_cap(COMPAT_RLIMIT_NOFILE, 16) ||
        set_rlimit_cap(COMPAT_RLIMIT_AS, 256ULL * 1024 * 1024)) return -EPERM;
    if (INSTALL(filter)) return -EPERM;
    if (check_transport() || sys(openat, AT_FDCWD, ".", O_RDONLY, 0) != -EPERM ||
        sys(execve, "", 0, 0, 0) != -EPERM || sys(getppid, 0, 0, 0, 0) != -EPERM ||
        sys(read, 0, 0, 0, 0) != -EPERM || sys(read, 4, 0, 0, 0) != -EPERM ||
        sys(prlimit64, 0, COMPAT_RLIMIT_AS, 0, 0) != -EPERM ||
        sys6(mmap, 0, 0, PROT_EXEC, MAP_ANONYMOUS | MAP_PRIVATE, -1, 0) != -EPERM) return -EPERM;
    return 0;
}
