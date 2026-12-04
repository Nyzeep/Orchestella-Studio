// Orchestella W04-06 Track 2 Prototype — Minimal JNI Process & Passt Pump Bridge
// Modeled directly on Orchestella's UmlNativePtyBridge (uml_pty_jni.cpp).
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static bool move_fd_above(int *fd, int last_reserved) {
    if (*fd < 0) return false;
    if (*fd > last_reserved) return true;
    int moved = fcntl(*fd, F_DUPFD_CLOEXEC, last_reserved + 1);
    if (moved < 0) return false;
    close(*fd);
    *fd = moved;
    return true;
}

static void close_from(int first) {
    long max_fd = 1024;
    struct rlimit rl;
    if (getrlimit(RLIMIT_NOFILE, &rl) == 0 && rl.rlim_cur > (rlim_t)first) {
        max_fd = (long)rl.rlim_cur;
        if (max_fd > 4096) max_fd = 4096;
    }
    for (int fd = first; fd < (int)max_fd; ++fd) close(fd);
}

static char **read_str_array(JNIEnv *env, jobjectArray arr, jsize *out_cnt) {
    jsize n = arr ? (*env)->GetArrayLength(env, arr) : 0;
    *out_cnt = n;
    char **res = (char **)calloc((size_t)n + 1, sizeof(char *));
    for (jsize i = 0; i < n; ++i) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, arr, i);
        const char *utf = (*env)->GetStringUTFChars(env, s, NULL);
        res[i] = strdup(utf ? utf : "");
        (*env)->ReleaseStringUTFChars(env, s, utf);
        (*env)->DeleteLocalRef(env, s);
    }
    res[n] = NULL;
    return res;
}

static void free_str_array(char **arr, jsize n) {
    if (!arr) return;
    for (jsize i = 0; i < n; ++i) free(arr[i]);
    free(arr);
}

// Spawn a simple child process redirecting stdout+stderr to logPath. Returns pid.
JNIEXPORT jint JNICALL
Java_io_github_nyzeep_orchestella_spike_vkremote_SpikeActivity_nativeSpawnChild(
        JNIEnv *env, jclass clazz, jobjectArray argvArr, jstring logPathStr) {
    (void)clazz;
    jsize argc = 0;
    char **argv = read_str_array(env, argvArr, &argc);
    const char *log_path = logPathStr ? (*env)->GetStringUTFChars(env, logPathStr, NULL) : NULL;
    char *log_copy = log_path ? strdup(log_path) : NULL;
    if (log_path) (*env)->ReleaseStringUTFChars(env, logPathStr, log_path);

    pid_t parent = getpid();
    pid_t pid = fork();
    if (pid == 0) {
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        if (getppid() != parent) _exit(127);
        int lfd = log_copy ? open(log_copy, O_WRONLY | O_CREAT | O_TRUNC, 0600) : open("/dev/null", O_RDWR);
        int devnull = open("/dev/null", O_RDONLY);
        if (devnull >= 0) { dup2(devnull, 0); if (devnull > 2) close(devnull); }
        if (lfd >= 0) { dup2(lfd, 1); dup2(lfd, 2); if (lfd > 2) close(lfd); }
        close_from(3);
        execv(argv[0], argv);
        _exit(127);
    }
    free(log_copy);
    free_str_array(argv, argc);
    return (jint)pid;
}

// Spawn UML kernel on PTY with vec0 SOCK_DGRAM fd=5. Returns [pid, ptyMasterFd, guestNetFd].
JNIEXPORT jintArray JNICALL
Java_io_github_nyzeep_orchestella_spike_vkremote_SpikeActivity_nativeSpawnUml(
        JNIEnv *env, jclass clazz, jobjectArray argvArr, jobjectArray envpArr, jstring cwdStr) {
    (void)clazz;
    jsize argc = 0, envc = 0;
    char **argv = read_str_array(env, argvArr, &argc);
    char **envp = read_str_array(env, envpArr, &envc);
    const char *cwd_u = (*env)->GetStringUTFChars(env, cwdStr, NULL);
    char *cwd = strdup(cwd_u);
    (*env)->ReleaseStringUTFChars(env, cwdStr, cwd_u);

    int master_fd = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (master_fd < 0 || grantpt(master_fd) != 0 || unlockpt(master_fd) != 0) {
        if (master_fd >= 0) close(master_fd);
        free(cwd); free_str_array(argv, argc); free_str_array(envp, envc);
        return NULL;
    }
    char slave_name[256] = {0};
    ptsname_r(master_fd, slave_name, sizeof(slave_name));
    struct termios tio;
    if (tcgetattr(master_fd, &tio) == 0) {
        cfmakeraw(&tio);
        tcsetattr(master_fd, TCSANOW, &tio);
    }

    int net[2] = {-1, -1};
    socketpair(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0, net);
    int bsz = 1 << 20;
    setsockopt(net[0], SOL_SOCKET, SO_RCVBUF, &bsz, sizeof(bsz));
    setsockopt(net[0], SOL_SOCKET, SO_SNDBUF, &bsz, sizeof(bsz));
    setsockopt(net[1], SOL_SOCKET, SO_RCVBUF, &bsz, sizeof(bsz));
    setsockopt(net[1], SOL_SOCKET, SO_SNDBUF, &bsz, sizeof(bsz));

    // Append vec0 fd transport with locally-administered virtual MAC
    char vec_arg[64];
    snprintf(vec_arg, sizeof(vec_arg),
             "vec0:transport=fd,fd=5,mac=%02x:%02x:%02x:%02x:%02x:%02x",
             0x02, 0x00, 0x00, 0x04, 0x06, 0x02);
    char **argv2 = (char **)calloc((size_t)argc + 2, sizeof(char *));
    for (jsize i = 0; i < argc; ++i) argv2[i] = argv[i];
    argv2[argc] = vec_arg;
    argv2[argc + 1] = NULL;

    pid_t parent = getpid();
    pid_t pid = fork();
    if (pid == 0) {
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        if (getppid() != parent) _exit(127);
        sigset_t empty; sigemptyset(&empty); sigprocmask(SIG_SETMASK, &empty, NULL);
        close(master_fd);
        close(net[0]);
        setsid();
        int slave_fd = open(slave_name, O_RDWR);
        if (slave_fd < 0) _exit(126);
        ioctl(slave_fd, TIOCSCTTY, 0);
        if (!move_fd_above(&slave_fd, 5) || !move_fd_above(&net[1], 5)) _exit(126);
        if (dup2(slave_fd, 0) < 0 || dup2(slave_fd, 1) < 0 || dup2(slave_fd, 2) < 0 || dup2(net[1], 5) < 0) _exit(126);
        close(slave_fd);
        close(net[1]);
        close_from(6);
        if (chdir(cwd) != 0) _exit(125);
        execve(argv2[0], argv2, envp);
        _exit(127);
    }
    close(net[1]);
    free(argv2);
    free(cwd);
    free_str_array(argv, argc);
    free_str_array(envp, envc);

    jintArray res = (*env)->NewIntArray(env, 3);
    jint vals[3] = { (jint)pid, (jint)master_fd, (jint)net[0] };
    (*env)->SetIntArrayRegion(env, res, 0, 3, vals);
    return res;
}

// Spawn passt with SOCK_STREAM fd=3 and PASST_ANDROID_NO_ISOLATION=1. Returns [pid, streamFd].
JNIEXPORT jintArray JNICALL
Java_io_github_nyzeep_orchestella_spike_vkremote_SpikeActivity_nativeSpawnPasst(
        JNIEnv *env, jclass clazz, jobjectArray argvArr, jstring logPathStr) {
    (void)clazz;
    jsize argc = 0;
    char **argv = read_str_array(env, argvArr, &argc);
    const char *lp = logPathStr ? (*env)->GetStringUTFChars(env, logPathStr, NULL) : NULL;
    char *log_copy = lp ? strdup(lp) : NULL;
    if (lp) (*env)->ReleaseStringUTFChars(env, logPathStr, lp);

    int st[2] = {-1, -1};
    socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, st);
    int bsz = 1 << 20;
    setsockopt(st[0], SOL_SOCKET, SO_RCVBUF, &bsz, sizeof(bsz));
    setsockopt(st[0], SOL_SOCKET, SO_SNDBUF, &bsz, sizeof(bsz));
    setsockopt(st[1], SOL_SOCKET, SO_RCVBUF, &bsz, sizeof(bsz));
    setsockopt(st[1], SOL_SOCKET, SO_SNDBUF, &bsz, sizeof(bsz));

    char opt_in[] = "PASST_ANDROID_NO_ISOLATION=1";
    char *envp[] = { opt_in, NULL };

    pid_t parent = getpid();
    pid_t pid = fork();
    if (pid == 0) {
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        if (getppid() != parent) _exit(127);
        close(st[0]);
        if (!move_fd_above(&st[1], 3)) _exit(126);
        int lfd = log_copy ? open(log_copy, O_WRONLY | O_CREAT | O_TRUNC, 0600) : open("/dev/null", O_RDWR);
        int dn = open("/dev/null", O_RDONLY);
        move_fd_above(&lfd, 3);
        move_fd_above(&dn, 3);
        dup2(dn, 0); dup2(lfd, 1); dup2(lfd, 2); dup2(st[1], 3);
        close_from(4);
        sigset_t empty; sigemptyset(&empty); sigprocmask(SIG_SETMASK, &empty, NULL);
        execve(argv[0], argv, envp);
        _exit(127);
    }
    close(st[1]);
    free(log_copy);
    free_str_array(argv, argc);

    jintArray res = (*env)->NewIntArray(env, 2);
    jint vals[2] = { (jint)pid, (jint)st[0] };
    (*env)->SetIntArrayRegion(env, res, 0, 2, vals);
    return res;
}

static bool retryable(void) { return errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR; }

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_spike_vkremote_SpikeActivity_nativePumpPasst(
        JNIEnv *env, jclass clazz, jint guestFd, jint streamFd) {
    (void)env; (void)clazz;
    const size_t HDR = 4, MAXF = 65536, MINF = 14;
    char *to_passt = (char *)malloc(HDR + MAXF);
    char *to_guest = (char *)malloc(MAXF);
    size_t tp_sz = 0, tp_sent = 0, hread = 0, fread_n = 0;
    uint32_t in_hdr = 0;

    while (true) {
        bool have_out = tp_sent < tp_sz;
        struct pollfd fds[2] = {
            { guestFd, (short)(have_out ? 0 : POLLIN), 0 },
            { streamFd, (short)(POLLIN | (have_out ? POLLOUT : 0)), 0 },
        };
        int rc = poll(fds, 2, -1);
        if (rc < 0 && errno == EINTR) continue;
        if (rc < 0 || ((fds[0].revents | fds[1].revents) & (POLLHUP | POLLERR | POLLNVAL))) break;

        if (fds[0].revents & POLLIN) {
            ssize_t sz = recv(guestFd, to_passt + HDR, MAXF, MSG_DONTWAIT | MSG_TRUNC);
            if (sz < 0 && !retryable()) break;
            if (sz >= (ssize_t)MINF && sz <= (ssize_t)MAXF) {
                uint32_t be = htonl((uint32_t)sz);
                memcpy(to_passt, &be, HDR);
                tp_sz = HDR + (size_t)sz;
                tp_sent = 0;
            }
        }
        if (fds[1].revents & POLLOUT) {
            ssize_t sent = send(streamFd, to_passt + tp_sent, tp_sz - tp_sent, MSG_DONTWAIT | MSG_NOSIGNAL);
            if (sent == 0 || (sent < 0 && !retryable())) break;
            if (sent > 0) tp_sent += (size_t)sent;
        }
        if (!(fds[1].revents & POLLIN)) continue;
        if (hread < HDR) {
            ssize_t b = recv(streamFd, ((char *)&in_hdr) + hread, HDR - hread, MSG_DONTWAIT);
            if (b <= 0) { if (b < 0 && retryable()) continue; break; }
            hread += (size_t)b;
            if (hread < HDR) continue;
        }
        size_t flen = ntohl(in_hdr);
        if (flen < MINF || flen > MAXF) break;
        ssize_t b = recv(streamFd, to_guest + fread_n, flen - fread_n, MSG_DONTWAIT);
        if (b <= 0) { if (b < 0 && retryable()) continue; break; }
        fread_n += (size_t)b;
        if (fread_n == flen) {
            ssize_t s = send(guestFd, to_guest, flen, MSG_DONTWAIT | MSG_NOSIGNAL);
            if (s < 0 && !retryable() && errno != ENOBUFS) break;
            hread = 0; fread_n = 0;
        }
    }
    free(to_passt);
    free(to_guest);
}

JNIEXPORT jint JNICALL
Java_io_github_nyzeep_orchestella_spike_vkremote_SpikeActivity_nativeReadFd(
        JNIEnv *env, jclass clazz, jint fd, jbyteArray buf) {
    (void)clazz;
    jsize cap = (*env)->GetArrayLength(env, buf);
    jbyte *p = (*env)->GetByteArrayElements(env, buf, NULL);
    ssize_t n = read(fd, p, (size_t)cap);
    (*env)->ReleaseByteArrayElements(env, buf, p, 0);
    return (jint)n;
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_spike_vkremote_SpikeActivity_nativeCloseFd(
        JNIEnv *env, jclass clazz, jint fd) {
    (void)env; (void)clazz;
    if (fd >= 0) close(fd);
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_spike_vkremote_SpikeActivity_nativeShutdownFd(
        JNIEnv *env, jclass clazz, jint fd) {
    (void)env; (void)clazz;
    if (fd >= 0) shutdown(fd, SHUT_RDWR);
}

JNIEXPORT jint JNICALL
Java_io_github_nyzeep_orchestella_spike_vkremote_SpikeActivity_nativeKillPid(
        JNIEnv *env, jclass clazz, jint pid, jint sig) {
    (void)env; (void)clazz;
    if (pid <= 0) return -1;
    return (jint)kill((pid_t)pid, sig);
}

JNIEXPORT jint JNICALL
Java_io_github_nyzeep_orchestella_spike_vkremote_SpikeActivity_nativeWaitPid(
        JNIEnv *env, jclass clazz, jint pid, jboolean nohang) {
    (void)env; (void)clazz;
    if (pid <= 0) return -1;
    int st = 0;
    pid_t r = waitpid((pid_t)pid, &st, nohang ? WNOHANG : 0);
    if (r <= 0) return (jint)r;
    if (WIFEXITED(st)) return WEXITSTATUS(st);
    if (WIFSIGNALED(st)) return 128 + WTERMSIG(st);
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_spike_vkremote_SpikeActivity_nativeIsAlive(
        JNIEnv *env, jclass clazz, jint pid) {
    (void)env; (void)clazz;
    if (pid <= 0) return JNI_FALSE;
    return (kill((pid_t)pid, 0) == 0 || errno == EPERM) ? JNI_TRUE : JNI_FALSE;
}
