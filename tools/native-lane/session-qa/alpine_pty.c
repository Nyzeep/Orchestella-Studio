// SPDX-License-Identifier: GPL-3.0-or-later
// Dedicated process for one trusted Alpine QA terminal. No paths or commands
// from the launcher, no inherited host environment, no shared project tree.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

static long long now_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts)) _exit(90);
    return ts.tv_sec * 1000LL + ts.tv_nsec / 1000000;
}

static int resize(int fd, int wide) {
    struct winsize size = {.ws_col = wide ? 120 : 96, .ws_row = wide ? 40 : 32};
    return ioctl(fd, TIOCSWINSZ, &size);
}

static void launch(pid_t owner, const char *name, const char *proot, const char *root) {
    if (prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != owner || setsid() < 0) _exit(91);
    int slave = open(name, O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (slave < 0 || ioctl(slave, TIOCSCTTY, 0)) _exit(92);
    for (int i = 0; i < 3; i++) if (dup2(slave, i) < 0) _exit(93);
    close(slave);
    execl(proot, proot, "--kill-on-exit", "-0", "-r", root, "-b", "/dev/null", "-w", "/root",
          "/bin/sh", "-ec",
          "test -t 0; test -t 1; test \"$(stty size)\" = '32 96'; "
          "test \"$(cat /etc/alpine-release)\" = 3.24.3; test -x /usr/bin/tree; "
          "echo 'Alpine 3.24.3 | PTY 96x32'; exec /bin/sh -i", (char *)NULL);
    _exit(94);
}

// stdin is a private pipe. GS/RS set a fixed size, all other bytes (including
// VINTR) go through the kernel's terminal line discipline. Never send a signal
// to an application PID or use a process group supplied by the UI.
static int pump(int master, pid_t child, int *status) {
    unsigned char input[4096], output[8192];
    size_t in = 0, pos = 0, out = 0, sent = 0;
    int dead = 0, eof = 0;
    long long deadline = 0;
    if (signal(SIGPIPE, SIG_IGN) == SIG_ERR || fcntl(1, F_SETFL, O_NONBLOCK) < 0) return 0;
    for (;;) {
        // An independent stop latch survives a blocked Java pipe writer. The
        // trusted owner removes it even when no more bytes fit in either pipe.
        if (!dead && access(".input-open", F_OK) != 0) return 0;
        if (!dead) {
            pid_t done = waitpid(child, status, WNOHANG);
            if (done == child) {
                dead = 1;
                deadline = now_ms() + 1000;
            } else if (done < 0 && errno != EINTR) return -1;
        }
        if (dead && (now_ms() >= deadline || (eof && sent == out))) return 1;
        struct pollfd fds[] = {
            // poll reports HUP/ERR even with events=0. Keep watching a full input queue.
            { .fd = dead ? -1 : 0, .events = in == pos ? POLLIN : 0 },
            { .fd = eof ? -1 : master, .events = (sent == out ? POLLIN : 0) | (in != pos ? POLLOUT : 0) },
            { .fd = sent == out ? -1 : 1, .events = POLLOUT },
        };
        if (poll(fds, 3, 50) < 0) {
            if (errno == EINTR) continue;
            return dead;
        }
        if (fds[0].revents & (POLLHUP | POLLERR | POLLNVAL)) return 0;
        if (fds[0].revents & POLLIN) {
            ssize_t n = read(0, input, sizeof(input));
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return 0;
            in = (size_t)n;
            pos = 0;
        }
        if (fds[1].revents & POLLOUT) {
            size_t stop = pos;
            while (stop < in && input[stop] != 29 && input[stop] != 30) stop++;
            if (stop == pos && pos < in) {
                if (resize(master, input[pos++] == 30)) return dead;
            } else if (stop > pos) {
                ssize_t n = write(master, input + pos, stop - pos);
                if (n > 0) pos += (size_t)n;
                else if (n == 0 || (errno != EINTR && errno != EAGAIN)) return dead;
            }
        }
        if (sent == out && (fds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t n = read(master, output, sizeof(output));
            if (n > 0) {
                out = (size_t)n;
                sent = 0;
            } else if (n == 0 || errno == EIO) {
                eof = 1;
            } else if (errno != EINTR && errno != EAGAIN) return dead;
        }
        if (fds[2].revents) {
            ssize_t n = write(1, output + sent, out - sent);
            if (n > 0) sent += (size_t)n;
            else if (n == 0 || (errno != EINTR && errno != EAGAIN)) return dead;
        }
    }
}

// Only the dedicated subreaper has this child list. After the tracer dies,
// jobs may be in different sessions. Confirm direct parentage with waitid
// before signalling. No other thread can reap or recycle a PID here.
static int stop_adopted(void) {
    char path[96];
    snprintf(path, sizeof(path), "/proc/self/task/%ld/children", (long)getpid());
    FILE *children = fopen(path, "r");
    if (!children) return 0;
    int stopped = 0;
    int child;
    while (fscanf(children, "%d", &child) == 1) {
        siginfo_t info = {0};
        if (child > 1 && !waitid(P_PID, (id_t)child, &info, WEXITED | WNOHANG | WNOWAIT) &&
            info.si_pid == 0 && kill(child, SIGKILL) == 0) stopped++;
    }
    fclose(children);
    return stopped;
}

// ECHILD is the sole successful receipt. CTRL-C remains terminal input.
// On UI disconnect ask the tracer to retire all tracees, then bound shutdown.
static int finish(pid_t child, int dead, int status) {
    int lost = dead && WIFSIGNALED(status);
    if (!dead) kill(child, SIGQUIT);
    long long start = now_ms();
    int forced = 0;
    while (now_ms() - start < 4000) {
        int extra;
        pid_t got = waitpid(-1, &extra, WNOHANG);
        if (got == child) {
            dead = 1;
            status = extra;
            // A crash can race the stop request. Only the requested signals
            // count as an intentional shutdown. Keep the lock on any other loss.
            if (WIFSIGNALED(status) && WTERMSIG(status) != SIGQUIT &&
                !(forced && WTERMSIG(status) == SIGKILL)) lost = 1;
        } else if (got < 0 && errno == ECHILD && dead) {
            if (lost) return 13; // abnormal tracer loss, reaped but do not reopen
            if (forced) return 11;
            return WIFEXITED(status) && WEXITSTATUS(status) == 0 ? 0 : 10;
        } else if (got < 0 && errno != EINTR) break;
        if (dead && !got && stop_adopted()) lost = 1;
        if (!dead && !forced && now_ms() - start > 2000) {
            if (getsid(child) == child) kill(-child, SIGKILL);
            kill(child, SIGKILL);
            forced = 1;
        }
        if (!got) usleep(10000);
    }
    return 12;
}

int main(int argc, char **argv) {
    (void)argv;
    if (argc != 1 || !getuid() || getuid() != geteuid() || clearenv() ||
        prctl(PR_SET_CHILD_SUBREAPER, 1)) return 1;
    char lib[PATH_MAX], work[PATH_MAX], root[PATH_MAX], loader[PATH_MAX], proot[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", lib, sizeof(lib) - 1);
    if (n <= 0 || n >= (ssize_t)sizeof(lib) - 1 || !getcwd(work, sizeof(work))) return 2;
    lib[n] = 0;
    char *base = strrchr(lib, '/');
    if (!base || strcmp(base, "/libalpinepty.so")) return 3;
    *base = 0;
    if (snprintf(root, sizeof(root), "%s/alpine", work) >= PATH_MAX ||
        snprintf(proot, sizeof(proot), "%s/libproot.so", lib) >= PATH_MAX ||
        snprintf(loader, sizeof(loader), "%s/libloader.so", lib) >= PATH_MAX ||
        setenv("PROOT_LOADER", loader, 1) || setenv("PROOT_TMP_DIR", work, 1) ||
        setenv("PATH", "/usr/sbin:/usr/bin:/sbin:/bin", 1) || setenv("HOME", "/root", 1) ||
        setenv("TERM", "dumb", 1) || setenv("PS1", "qa# ", 1) || setenv("LC_ALL", "C.UTF-8", 1)) return 4;
    int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC | O_NONBLOCK);
    char name[128];
    if (master < 0 || grantpt(master) || unlockpt(master) || ptsname_r(master, name, sizeof(name)) ||
        resize(master, 0)) return 5;
    pid_t owner = getpid();
    pid_t child = fork();
    if (child < 0) return 6;
    if (!child) launch(owner, name, proot, root);
    int status = 0;
    int dead = pump(master, child, &status);
    close(master);
    if (dead < 0) return 12;
    return finish(child, dead, status);
}
