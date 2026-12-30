/* Exercise the real FEATURES pipe, child and dispatcher with a deterministic monotonic clock. */
#define _POSIX_C_SOURCE 200809L
#include <assert.h>
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <sys/wait.h>
#include <time.h>

static const char *executable;
static long long elapsed_ns;
enum expiry { NONE, DURING_WAIT, AFTER_REAP };
static enum expiry expiry;
static int ticks, read_ms, reap_ms, pending, reaped;

static int sample(clockid_t id, struct timespec *value) {
    assert(id == CLOCK_MONOTONIC);
    long long ns = 10999000000LL + (ticks++ ? elapsed_ns : 0);
    value->tv_sec = ns / 1000000000;
    value->tv_nsec = ns % 1000000000;
    return 0;
}

static pid_t reap(pid_t child, int *status, int flags) {
    if (flags == WNOHANG && !pending++) return 0; /* Require a wait after the pipe closed. */
    pid_t result = waitpid(child, status, flags);
    if (result == child) {
        reaped = 1;
        if (expiry == AFTER_REAP) elapsed_ns = 3000000000LL;
    }
    return result;
}

static int signal_child(pid_t child, int number) {
    assert(!reaped);
    return kill(child, number);
}

static int observe_poll(struct pollfd *fds, nfds_t count, int timeout) {
    if (count == 0) {
        reap_ms = timeout;
        if (expiry == DURING_WAIT) elapsed_ns = 3000000000LL;
    } else {
        read_ms = timeout;
    }
    return poll(fds, count, timeout);
}

#define ORCHESTELLA_TEST_POWER
#define ORCHESTELLA_PROFILECTL_PATH executable
#define clock_gettime sample
#define waitpid reap
#define kill signal_child
#define poll observe_poll
#define main unused_agent_main
#include "guest-agent.c"
#undef main
#undef poll
#undef kill
#undef waitpid
#undef clock_gettime

static void check(const char *request, long long elapsed, enum expiry expire, int accepted,
                  int read_limit, int reap_limit) {
    int pair[2];
    char reply[128] = {0};
    elapsed_ns = elapsed;
    expiry = expire;
    ticks = read_ms = reap_ms = pending = reaped = 0;
    assert(pipe(pair) == 0);
    assert(handle_features(pair[1], request));
    close(pair[1]);
    assert(read(pair[0], reply, sizeof(reply) - 1) > 0);
    close(pair[0]);
    assert(strcmp(reply, accepted ? "ORCHESTELLA/OK features {}\n"
                                  : "ORCHESTELLA/ERROR features-unavailable\n") == 0);
    assert(read_ms == read_limit && reap_ms == reap_limit);
    assert(waitpid(-1, NULL, WNOHANG) == -1 && errno == ECHILD);
}

int main(int argc, char **argv) {
    if (argc == 3 && strcmp(argv[0], "profilectl") == 0) {
        assert(strcmp(argv[2], "code-server") == 0);
        puts("{}");
        return 0;
    }
    alarm(15);
    executable = argv[0];
    const char *requests[] = {"1 PROBE code-server", "1 STATUS code-server"};
    for (size_t i = 0; i < 2; ++i) {
        check(requests[i], 2001000000LL, NONE, 1, 100, 10);
        check(requests[i], 2913000000LL, NONE, 1, 87, 10);
        check(requests[i], 2999999999LL, NONE, 1, 1, 1);
        check(requests[i], 3000000000LL, NONE, 0, 0, 0);
        check(requests[i], 3000000001LL, NONE, 0, 0, 0);
        check(requests[i], 2998000000LL, DURING_WAIT, 0, 2, 2);
        check(requests[i], 2998000000LL, AFTER_REAP, 0, 2, 2);
    }
    return 0;
}
