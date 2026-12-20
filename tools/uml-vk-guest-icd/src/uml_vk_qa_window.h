/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Test-only single-window control channel. The launcher owns both socketpair
 * endpoints until exec. The ICD borrows the inherited endpoint for its lifetime.
 * No descriptors, paths, credentials or application pixels cross this channel. */
#ifndef ORCHESTELLA_VK_QA_WINDOW_H
#define ORCHESTELLA_VK_QA_WINDOW_H

#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

typedef struct {
    uint64_t id;
    uint32_t wl_id, width, height, reserved;
} QaWindowOffer;

typedef struct {
    uint64_t id, granted_ns;
} QaWindowLease;

_Static_assert(sizeof(QaWindowOffer) == 24 && sizeof(QaWindowLease) == 16, "QA window ABI");

typedef struct {
    int fd;
    uint64_t granted_ns;
    bool offered;
} QaWindow;

static int qa_window_fd(void) {
    const char *s = getenv("ORCHESTELLA_QA_WINDOW_FD");
    if (!s || !*s) return -1;
    char *end = NULL;
    long fd = strtol(s, &end, 10);
    int type;
    socklen_t len = sizeof(type);
    struct sockaddr_storage addr;
    socklen_t addrlen = sizeof(addr);
    struct ucred cred;
    socklen_t credlen = sizeof(cred);
    if (*end || fd < 3 || fd > INT32_MAX ||
        getsockopt((int)fd, SOL_SOCKET, SO_TYPE, &type, &len) || type != SOCK_SEQPACKET ||
        getsockname((int)fd, (struct sockaddr *)&addr, &addrlen) || addr.ss_family != AF_UNIX ||
        getsockopt((int)fd, SOL_SOCKET, SO_PEERCRED, &cred, &credlen) || credlen != sizeof(cred) ||
        cred.pid != getppid() || cred.uid != geteuid() || fcntl((int)fd, F_SETFD, FD_CLOEXEC) < 0)
        return -1;
    return (int)fd;
}

static bool qa_window_offer(QaWindow *window, uint64_t id, uint32_t wl_id, uint32_t w, uint32_t h) {
    const QaWindowOffer msg = {id, wl_id, w, h, 0};
    window->offered = wl_id && send(window->fd, &msg, sizeof(msg),
                                    MSG_DONTWAIT | MSG_NOSIGNAL) == (ssize_t)sizeof(msg);
    return window->offered;
}

/* Drain a bounded queue without ever blocking an application's presentation
 * thread. A zero grant, stale lease, malformed reply, backlog or EOF fails shut. */
static bool qa_window_allowed(QaWindow *window, uint64_t id) {
    if (!window->offered) return false;
    for (int i = 0; i < 16; ++i) {
        QaWindowLease msg;
        ssize_t len = recv(window->fd, &msg, sizeof(msg), MSG_DONTWAIT | MSG_TRUNC);
        if (len < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            struct timespec now;
            if (!window->granted_ns || clock_gettime(CLOCK_MONOTONIC, &now)) return false;
            uint64_t ns = (uint64_t)now.tv_sec * 1000000000u + (uint64_t)now.tv_nsec;
            return ns >= window->granted_ns && ns - window->granted_ns <= 750000000u;
        }
        if (len != (ssize_t)sizeof(msg) || msg.id != id || !msg.granted_ns) {
            window->granted_ns = 0;
            return false;
        }
        window->granted_ns = msg.granted_ns;
    }
    return false;
}
#endif
