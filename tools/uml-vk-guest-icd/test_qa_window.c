/* SPDX-License-Identifier: GPL-3.0-or-later */
#define _GNU_SOURCE
#include "src/uml_vk_qa_window.h"
#include <assert.h>
#include <stdio.h>
#include <sys/wait.h>

static void check_parent_and_display(void) {
    int control[2], display[2];
    assert(socketpair(AF_UNIX, SOCK_SEQPACKET, 0, control) == 0);
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, display) == 0);
    char env[32];
    snprintf(env, sizeof(env), "%d", control[1]);
    assert(setenv("ORCHESTELLA_QA_WINDOW_FD", env, 1) == 0);
    assert(qa_window_fd() == -1); /* peer is this process, not its parent */
    pid_t child = fork();
    assert(child >= 0);
    if (!child) {
        close(control[0]);
        QaWindow window = {.fd = qa_window_fd()};
        assert(window.fd == control[1]);
        assert(fcntl(window.fd, F_GETFD) & FD_CLOEXEC);
        uint64_t sid = ((uint64_t)getpid() << 32) | 8u;
        assert(!qa_window_offer(&window, sid, -1, 3, 640, 480, 15));
        assert(!qa_window_offer(&window, sid, display[1], 0, 640, 480, 15));
        assert(!qa_window_offer(&window, sid, display[1], 3, 640, 480, 0));
        assert(qa_window_offer(&window, sid, display[1], 3, 640, 480, 15));
        _exit(0);
    }
    close(control[1]);
    QaWindowOffer offer;
    assert(recv(control[0], &offer, sizeof(offer), MSG_TRUNC) == (ssize_t)sizeof(offer));
    struct stat st;
    assert(fstat(display[1], &st) == 0 && offer.display_inode == st.st_ino);
    assert(offer.id == (((uint64_t)child << 32) | 8u));
    assert(offer.wl_id == 3 && offer.width == 640 && offer.height == 480 && offer.first_buffer == 15);
    int status;
    assert(waitpid(child, &status, 0) == child && WIFEXITED(status) && WEXITSTATUS(status) == 0);
    close(control[0]);
    close(display[0]);
    close(display[1]);
    unsetenv("ORCHESTELLA_QA_WINDOW_FD");
}

static void check_lease(void) {
    int pair[2];
    assert(socketpair(AF_UNIX, SOCK_SEQPACKET, 0, pair) == 0);
    QaWindow window = {.fd = pair[0], .offered = true};
    struct timespec now;
    assert(clock_gettime(CLOCK_MONOTONIC, &now) == 0);
    uint64_t ns = (uint64_t)now.tv_sec * 1000000000u + (uint64_t)now.tv_nsec;
    QaWindowLease msg = {7, ns};
    assert(!qa_window_allowed(&window, 7));
    assert(send(pair[1], &msg, sizeof(msg), 0) == sizeof(msg));
    assert(qa_window_allowed(&window, 7));
    assert(qa_window_allowed(&window, 7)); /* a second frame on the same lease */
    QaWindowLease pause = {7, 0};
    assert(send(pair[1], &pause, sizeof(pause), 0) == sizeof(pause));
    assert(!qa_window_allowed(&window, 7) && !window.granted_ns);
    assert(send(pair[1], &msg, sizeof(msg), 0) == sizeof(msg));
    assert(!qa_window_allowed(&window, 7)); /* stale renewal cannot undo pause */
    window = (QaWindow){.fd = pair[0], .offered = true};
    assert(qa_window_allowed(&window, 7));
    assert(send(pair[1], &msg, sizeof(msg), 0) == sizeof(msg));
    assert(!qa_window_allowed(&window, 8));
    assert(send(pair[1], &msg, sizeof(msg) - 1, 0) == sizeof(msg) - 1);
    assert(!qa_window_allowed(&window, 7));
    uint64_t wrong_times[] = {0, ns - 750000001u, ns + 1000000000u};
    for (size_t i = 0; i < 3; ++i) {
        window = (QaWindow){.fd = pair[0], .offered = true};
        msg.granted_ns = wrong_times[i];
        assert(send(pair[1], &msg, sizeof(msg), 0) == sizeof(msg));
        assert(!qa_window_allowed(&window, 7));
    }
    msg.granted_ns = ns;
    window = (QaWindow){.fd = pair[0], .offered = true};
    for (int i = 0; i < 16; ++i)
        assert(send(pair[1], &msg, sizeof(msg), 0) == sizeof(msg));
    assert(!qa_window_allowed(&window, 7)); /* excessive backlog */
    window = (QaWindow){.fd = pair[0], .offered = true};
    assert(send(pair[1], &msg, sizeof(msg), 0) == sizeof(msg));
    close(pair[1]);
    assert(!qa_window_allowed(&window, 7)); /* EOF takes precedence over queued grants */
    close(pair[0]);
}

int main(void) {
    assert(!setenv("ORCHESTELLA_QA_WINDOW_FD", "-1", 1) && qa_window_fd() == -1);
    assert(!setenv("ORCHESTELLA_QA_WINDOW_FD", "7x", 1) && qa_window_fd() == -1);
    check_parent_and_display();
    check_lease();
    puts("QA_WINDOW_CONTROL_OK");
    return 0;
}
