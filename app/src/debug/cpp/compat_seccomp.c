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
// No executable pages and no mapping a file, Binder or device descriptor.
#define HEAP ACCEPT(brk), ACCEPT(munmap), ACCEPT(mremap), ACCEPT(madvise), \
    EQ(__NR_mmap, 0, 6), LOAD(args[3]), BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, MAP_ANONYMOUS, 0, 3), \
    LOAD(args[2]), BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, PROT_EXEC, 1, 0), ALLOW, DENY, \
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
    return sys(prctl, PR_GET_NO_NEW_PRIVS, 0, 0, 0) == 1 ? check_transport() : -EPERM;
}

// Trusted workspace broker. Its only exec sites use the two APK-relative
// constants. It owns path resolution, file/project frames and atomic publish.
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
        // Inherited across exec. musl startup and the narrower Lua policy need these.
        ACCEPT(set_tid_address), ACCEPT(writev), ACCEPT(setitimer), ACCEPT(rt_sigprocmask),
        HEAP, DENY,
    };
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
    if (INSTALL(filter) || sys(read, 3, 0, 0, 0) != -EPERM) return -EPERM;
    return check_worker();
}
