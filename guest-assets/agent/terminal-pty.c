/*
 * Guest-only terminal server. stdin/stdout are a dedicated, private full-duplex
 * serial port, never the console, agent, network or a user-selected endpoint.
 * See PtyMultiplexerProtocol. Session ids are opaque, never shell arguments.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pty.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <termios.h>
#include <unistd.h>

enum { DATA = 1, RESIZE, CLOSE, CREATE, READY };
enum { SLOTS = 15, ID = 16, HEADER = 9 + ID, CHUNK = 4096 };
struct slot {
    unsigned char id[ID];
    int master;
    pid_t pid;
};
static struct slot slots[SLOTS];
static const unsigned char hello[ID] = "orchestella-pty1";

static unsigned decode(const unsigned char *p) {
    return (unsigned)p[0] << 24 | (unsigned)p[1] << 16 | (unsigned)p[2] << 8 | p[3];
}

/* Bound a partial frame or a stalled writer; never spill into a different PTY. */
static int transfer(int fd, void *data, size_t n, int writing) {
    unsigned char *p = data;
    struct pollfd f = { .fd = fd, .events = writing ? POLLOUT : POLLIN };
    while (n) {
        int ready = poll(&f, 1, 3000);
        if (ready < 0 && errno == EINTR) continue;
        if (ready <= 0 || !(f.revents & f.events)) return 0;
        ssize_t done = writing ? write(fd, p, n) : read(fd, p, n);
        if (done < 0 && (errno == EINTR || errno == EAGAIN)) continue;
        if (done <= 0) return 0;
        p += done;
        n -= done;
    }
    return 1;
}

static int emit(int type, const unsigned char *id, const unsigned char *data, unsigned n) {
    unsigned char frame[HEADER + CHUNK] = { 'P', 'T', (unsigned char)type, 0, ID };
    memcpy(frame + 5, id, ID);
    frame[HEADER - 2] = n >> 8;
    frame[HEADER - 1] = n;
    if (n) memcpy(frame + HEADER, data, n);
    return transfer(STDOUT_FILENO, frame, HEADER + n, 1);
}

static int retire(struct slot *s, int notify) {
    close(s->master);  /* kernel sends SIGHUP to this PTY's foreground group */
    s->pid = 0;
    return !notify || emit(CLOSE, s->id, NULL, 0);
}

static int create(struct slot *s, const unsigned char *id, struct winsize *size) {
    int ack[2];
    if (!s || pipe2(ack, O_CLOEXEC) != 0) return emit(CLOSE, id, NULL, 0);
    pid_t child = forkpty(&s->master, NULL, NULL, size);
    if (child == 0) {
        /* forkpty has detached the serial port and given us a controlling PTY.
         * Only this guest's normal owner console identity; never run host text. */
        close(ack[0]);
        /* The non-interactive guest launcher starts this helper with '&'.
         * POSIX shells ignore INT/QUIT there, and exec preserves SIG_IGN.
         * A fresh foreground PTY must not silently inherit that policy. */
        signal(SIGINT, SIG_DFL);
        signal(SIGQUIT, SIG_DFL);
        signal(SIGPIPE, SIG_DFL);
        signal(SIGCHLD, SIG_DFL);
#ifndef PTY_TEST
        const int bash = access("/bin/bash", X_OK) == 0;
        clearenv();
        setenv("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", 1);
        setenv("HOME", "/root", 1);
        setenv("USER", "root", 1);
        setenv("LOGNAME", "root", 1);
        setenv("SHELL", bash ? "/bin/bash" : "/bin/sh", 1);
        setenv("LANG", "C.UTF-8", 1);
        if (chdir("/root") != 0) (void)chdir("/");
#endif
        setenv("TERM", "xterm-256color", 1);
        /* Keep shell history private too; do not overwrite the primary history
         * file when this session exits. The interactive history stays in RAM. */
        setenv("HISTFILE", "/dev/null", 1);
#ifdef PTY_TEST
        execl("/bin/bash", "bash", "--noprofile", "--norc", "-i", (char *)NULL);
#else
        if (bash) execl("/bin/bash", "-bash", (char *)NULL);
        else execl("/bin/sh", "-sh", (char *)NULL);
#endif
        ssize_t ignored = write(ack[1], "!", 1);
        (void)ignored;
        _exit(127);
    }
    close(ack[1]);
    if (child < 0) {
        close(ack[0]);
        return emit(CLOSE, id, NULL, 0);
    }
    s->pid = child;
    memcpy(s->id, id, ID);
    struct pollfd watch = { .fd = ack[0], .events = POLLIN };
    char error;
    int started = poll(&watch, 1, 4000) > 0 && read(ack[0], &error, 1) == 0;
    close(ack[0]);
    if (!started || fcntl(s->master, F_SETFD, FD_CLOEXEC) != 0 ||
            fcntl(s->master, F_SETFL, O_NONBLOCK) != 0) {
        return retire(s, 1);
    }
    return emit(CREATE, id, NULL, 0);
}

static int receive(void) {
    unsigned char h[HEADER], body[CHUNK];
    if (!transfer(STDIN_FILENO, h, HEADER, 0) ||
            h[0] != 'P' || h[1] != 'T' || h[3] || h[4] != ID) return 0;
    unsigned len = decode(h + HEADER - 4);
    if (len > CHUNK || !transfer(STDIN_FILENO, body, len, 0)) return 0;
    const unsigned char *id = h + 5;
    for (int i = 0; i < ID; i++) {
        if (!((id[i] >= '0' && id[i] <= '9') || (id[i] >= 'a' && id[i] <= 'f'))) return 0;
    }
    struct slot *s = NULL, *free_slot = NULL;
    for (int i = 0; i < SLOTS; i++) {
        if (!slots[i].pid) free_slot = &slots[i];
        else if (!memcmp(slots[i].id, id, ID)) s = &slots[i];
    }
    if (h[2] == CREATE || h[2] == RESIZE) {
        if (len != 8) return 0;
        unsigned columns = decode(body), rows = decode(body + 4);
        if (!columns || !rows || columns > 4096 || rows > 4096) return 0;
        struct winsize size = { .ws_row = rows, .ws_col = columns };
        if (h[2] == CREATE) return !s && create(free_slot, id, &size);
        return !s || ioctl(s->master, TIOCSWINSZ, &size) == 0 || retire(s, 1);
    }
    if (h[2] == CLOSE && !len) return !s || retire(s, 1);
    if (h[2] == DATA && len) return !s || transfer(s->master, body, len, 1) || retire(s, 1);
    return 0;
}

int main(void) {
    /* Never signal a cached numeric pid (it may have been recycled). The
     * kernel owns the terminal hangup and reaps the detached shell on exit. */
    signal(SIGCHLD, SIG_IGN);
    signal(SIGPIPE, SIG_IGN);
    struct termios tty;
    if (tcgetattr(STDIN_FILENO, &tty) == 0) {
        cfmakeraw(&tty);
        if (tcsetattr(STDIN_FILENO, TCSANOW, &tty) != 0) return 1;
    }
    if (access("/dev/ptmx", R_OK | W_OK) != 0 || access("/bin/sh", X_OK) != 0 ||
            !emit(READY, hello, NULL, 0)) return 1;
    for (;;) {
        struct pollfd watch[SLOTS + 1];
        watch[0] = (struct pollfd){ .fd = STDIN_FILENO, .events = POLLIN };
        for (int i = 0; i < SLOTS; i++) {
            watch[i + 1] = (struct pollfd){
                .fd = slots[i].pid ? slots[i].master : -1, .events = POLLIN
            };
        }
        if (poll(watch, SLOTS + 1, -1) < 0) {
            if (errno == EINTR) continue;
            break;
        }
        /* Handle PTY events from this snapshot before any host-side fd reuse. */
        for (int i = 0; i < SLOTS; i++) {
            if (!watch[i + 1].revents) continue;
            struct slot *s = &slots[i];
            unsigned char buf[CHUNK];
            ssize_t n = read(s->master, buf, sizeof(buf));
            if (n < 0 && (errno == EINTR || errno == EAGAIN)) continue;
            if (n > 0 ? !emit(DATA, s->id, buf, (unsigned)n) : !retire(s, 1)) goto done;
        }
        if (watch[0].revents && !receive()) break;
    }
done:
    for (int i = 0; i < SLOTS; i++) if (slots[i].pid) retire(&slots[i], 0);
    return 0;
}
