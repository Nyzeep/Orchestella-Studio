/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * Guest-only relay, started by the authenticated U1 or F1 worker.
 * stdin/stdout carry uint16_be length + payload frames (0..65507 bytes)
 * to/from a local SOCK_DGRAM socket connected to 127.0.0.1:<port>.
 * The separate --tcp-editor mode copies a raw stream only to 127.0.0.1:8080.
 */
#include <arpa/inet.h>
#include <errno.h>
#include <limits.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

enum {
    MAX_UDP_PAYLOAD = 65507,
    DEFAULT_IDLE_SECONDS = 300,
    MAX_IDLE_SECONDS = 3600,
    FRAME_IO_TIMEOUT_MS = 3000,
    MAX_ZERO_PROGRESS_UDP_ERRORS = 16
};

static int64_t monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0;
    }
    return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000LL);
}

static int parse_uint_range(const char *text, unsigned long min_val, unsigned long max_val, unsigned long *out) {
    if (!text || text[0] == '\0') return 0;
    if (text[0] == '0' && text[1] != '\0') return 0;
    for (size_t i = 0; text[i] != '\0'; i++) {
        if (text[i] < '0' || text[i] > '9') return 0;
    }
    errno = 0;
    char *end = NULL;
    unsigned long val = strtoul(text, &end, 10);
    if (errno != 0 || !end || *end != '\0' || val < min_val || val > max_val) {
        return 0;
    }
    *out = val;
    return 1;
}

/* Read exact count bytes from fd. Returns: 1=ok, 0=clean EOF before any byte (if allow_clean_eof), -1=error. */
static int read_exact(int fd, uint8_t *buf, size_t n, int allow_clean_eof) {
    size_t got = 0;
    int64_t deadline = monotonic_ms() + FRAME_IO_TIMEOUT_MS;
    while (got < n) {
        int64_t remaining = deadline - monotonic_ms();
        if (remaining <= 0) return -1;
        int wait_ms = remaining > FRAME_IO_TIMEOUT_MS ? FRAME_IO_TIMEOUT_MS : (int)remaining;
        struct pollfd f = { .fd = fd, .events = POLLIN };
        int ready = poll(&f, 1, wait_ms);
        if (ready < 0 && errno == EINTR) continue;
        if (ready <= 0) return -1;
        ssize_t r = read(fd, buf + got, n - got);
        if (r < 0) {
            if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) continue;
            return -1;
        }
        if (r == 0) {
            return (got == 0 && allow_clean_eof) ? 0 : -1;
        }
        got += (size_t)r;
    }
    return 1;
}

static int write_exact(int fd, const uint8_t *buf, size_t n) {
    size_t sent = 0;
    int64_t deadline = monotonic_ms() + FRAME_IO_TIMEOUT_MS;
    while (sent < n) {
        int64_t remaining = deadline - monotonic_ms();
        if (remaining <= 0) return 0;
        int wait_ms = remaining > FRAME_IO_TIMEOUT_MS ? FRAME_IO_TIMEOUT_MS : (int)remaining;
        struct pollfd f = { .fd = fd, .events = POLLOUT };
        int ready = poll(&f, 1, wait_ms);
        if (ready < 0 && errno == EINTR) continue;
        if (ready <= 0) return 0;
        ssize_t w = write(fd, buf + sent, n - sent);
        if (w < 0) {
            if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) continue;
            return 0;
        }
        if (w == 0) return 0;
        sent += (size_t)w;
    }
    return 1;
}

/* One bounded pending buffer per direction. Stop reading that half until drained.
 * In particular, a server FIN on an idle HTTP connection must reach the browser
 * before it reuses the socket. The reverse stream may still have bytes in flight. */
struct stream_half {
    int from, to;
    size_t offset, length;
    uint8_t data[16384];
};

static int relay_editor(int server, int idle_ms) {
    struct stream_half halves[2] = {
        { .from = STDIN_FILENO, .to = server },
        { .from = server, .to = STDOUT_FILENO }
    };
    int64_t deadline = monotonic_ms() + idle_ms;
    while (halves[0].from >= 0 || halves[1].from >= 0) {
        struct pollfd fds[2];
        for (int i = 0; i < 2; ++i) {
            struct stream_half *h = &halves[i];
            fds[i].fd = h->length ? h->to : h->from;
            fds[i].events = h->length ? POLLOUT : POLLIN;
        }
        int64_t remaining = deadline - monotonic_ms();
        int rc = remaining > 0 ? poll(fds, 2, (int)remaining) : 0;
        if (rc < 0 && errno == EINTR) continue;
        if (rc < 0) return 1;
        if (rc == 0) return halves[0].length != 0 || halves[1].length != 0;
        for (int i = 0; i < 2; ++i) {
            struct stream_half *h = &halves[i];
            if (!fds[i].revents) continue;
            ssize_t n;
            if (h->length) {
                n = send(h->to, h->data + h->offset, h->length, MSG_DONTWAIT | MSG_NOSIGNAL);
                if (n == 0) return 1;
                if (n > 0) {
                    h->offset += (size_t)n;
                    h->length -= (size_t)n;
                }
            } else {
                n = recv(h->from, h->data, sizeof(h->data), MSG_DONTWAIT);
                if (n == 0) {
                    if (shutdown(h->to, SHUT_WR) != 0 && errno != ENOTCONN) return 1;
                    h->from = -1;
                    continue;
                }
                if (n > 0) {
                    h->offset = 0;
                    h->length = (size_t)n;
                }
            }
            if (n > 0) deadline = monotonic_ms() + idle_ms;
            else if (errno != EINTR && ((errno != EAGAIN && errno != EWOULDBLOCK) ||
                     (fds[i].revents & (POLLERR | POLLHUP | POLLNVAL)))) return 1;
        }
    }
    return 0;
}

static int connect_editor(int fd, const struct sockaddr_in *addr, int idle_ms) {
    if (connect(fd, (const struct sockaddr *)addr, sizeof(*addr)) == 0) return 1;
    if (errno != EINPROGRESS) return 0;
    struct pollfd p = { .fd = fd, .events = POLLOUT };
    int error = 0;
    socklen_t len = sizeof(error);
    return poll(&p, 1, idle_ms < FRAME_IO_TIMEOUT_MS ? idle_ms : FRAME_IO_TIMEOUT_MS) == 1
            && (p.revents & POLLOUT)
            && getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &len) == 0 && error == 0;
}

int main(int argc, char **argv) {
    int editor = argc == 5 && strcmp(argv[1], "--tcp-editor") == 0;
    if (editor) {
        ++argv;
        --argc;
        if (strcmp(argv[2], "8080") != 0) return 1;
    }
    if (argc != 3 && argc != 4) return 1;
    if (strcmp(argv[1], "127.0.0.1") != 0) return 1;

    unsigned long port_ul = 0;
    if (!parse_uint_range(argv[2], 1, 65535, &port_ul)) return 1;

    unsigned long idle_seconds = DEFAULT_IDLE_SECONDS;
    if (argc == 4 && !parse_uint_range(argv[3], 1, MAX_IDLE_SECONDS, &idle_seconds)) {
        return 1;
    }

    signal(SIGPIPE, SIG_IGN);

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port_ul);
    if (inet_pton(AF_INET, argv[1], &addr.sin_addr) != 1) return 1;
    if (editor) {
        const int idle_ms = (int)idle_seconds * 1000;
        int fd = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK, 0);
        if (fd < 0) return 1;
        int result = connect_editor(fd, &addr, idle_ms) ? relay_editor(fd, idle_ms) : 1;
        close(fd);
        return result;
    }
    int udp_fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (udp_fd < 0) return 1;
    if (connect(udp_fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        close(udp_fd);
        return 1;
    }

    static uint8_t frame_buf[2 + MAX_UDP_PAYLOAD];
    int64_t idle_ms = (int64_t)idle_seconds * 1000LL;
    int64_t idle_deadline = monotonic_ms() + idle_ms;
    int zero_progress_err_count = 0;
    int exit_code = 0;

    for (;;) {
        int64_t remaining = idle_deadline - monotonic_ms();
        if (remaining <= 0) {
            /* Idle timeout: exit cleanly without error. */
            break;
        }
        int wait_ms = remaining > INT_MAX ? INT_MAX : (int)remaining;

        struct pollfd fds[2];
        fds[0] = (struct pollfd){ .fd = STDIN_FILENO, .events = POLLIN };
        fds[1] = (struct pollfd){ .fd = udp_fd, .events = POLLIN };

        int ready = poll(fds, 2, wait_ms);
        if (ready < 0) {
            if (errno == EINTR) continue;
            exit_code = 1;
            break;
        }
        if (ready == 0) {
            /* Idle timeout: exit cleanly without error. */
            break;
        }

        if (fds[0].revents & (POLLERR | POLLNVAL)) {
            exit_code = 1;
            break;
        }

        int made_progress = 0;
        int udp_err_no_progress = 0;

        if (fds[1].revents & (POLLERR | POLLHUP | POLLNVAL)) {
            int sock_err = 0;
            socklen_t err_len = sizeof(sock_err);
            (void)getsockopt(udp_fd, SOL_SOCKET, SO_ERROR, &sock_err, &err_len);
            if (fds[1].revents & POLLNVAL) {
                exit_code = 1;
                break;
            }
            if (!(fds[1].revents & POLLIN)) {
                if (sock_err != 0
                        && sock_err != ECONNREFUSED
                        && sock_err != EAGAIN
                        && sock_err != EWOULDBLOCK
                        && sock_err != EINTR) {
                    exit_code = 1;
                    break;
                }
                if (sock_err == 0) {
                    udp_err_no_progress = 1;
                }
            }
        }

        if (fds[1].revents & POLLIN) {
            ssize_t n = recv(udp_fd, frame_buf + 2, MAX_UDP_PAYLOAD, MSG_DONTWAIT);
            if (n < 0) {
                if (errno != EINTR && errno != EAGAIN && errno != EWOULDBLOCK && errno != ECONNREFUSED) {
                    exit_code = 1;
                    break;
                }
            } else {
                uint16_t plen = (uint16_t)n;
                frame_buf[0] = (uint8_t)(plen >> 8);
                frame_buf[1] = (uint8_t)(plen & 0xffu);
                if (!write_exact(STDOUT_FILENO, frame_buf, 2U + (size_t)plen)) {
                    exit_code = 1;
                    break;
                }
                idle_deadline = monotonic_ms() + idle_ms;
                made_progress = 1;
            }
        }

        if (fds[0].revents & (POLLIN | POLLHUP)) {
            uint8_t hdr[2];
            int hdr_rc = read_exact(STDIN_FILENO, hdr, 2, 1);
            if (hdr_rc == 0) {
                break; /* Clean EOF on stdin. */
            }
            if (hdr_rc < 0) {
                exit_code = 1;
                break;
            }
            uint16_t plen = (uint16_t)(((uint16_t)hdr[0] << 8) | (uint16_t)hdr[1]);
            if (plen > MAX_UDP_PAYLOAD) {
                exit_code = 1;
                break;
            }
            if (plen > 0 && read_exact(STDIN_FILENO, frame_buf, plen, 0) != 1) {
                exit_code = 1;
                break;
            }
            ssize_t sent = send(udp_fd, frame_buf, plen, MSG_DONTWAIT);
            if (sent < 0) {
                if (errno != EINTR && errno != EAGAIN && errno != EWOULDBLOCK && errno != ECONNREFUSED) {
                    exit_code = 1;
                    break;
                }
            } else {
                idle_deadline = monotonic_ms() + idle_ms;
                made_progress = 1;
            }
        }

        if (made_progress) {
            zero_progress_err_count = 0;
        } else if (udp_err_no_progress) {
            zero_progress_err_count++;
            if (zero_progress_err_count >= MAX_ZERO_PROGRESS_UDP_ERRORS) {
                exit_code = 1;
                break;
            }
            struct timespec pause_ts = { .tv_sec = 0, .tv_nsec = 10L * 1000000L };
            (void)nanosleep(&pause_ts, NULL);
        }
    }

    close(udp_fd);
    return exit_code;
}
