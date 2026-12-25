// SPDX-License-Identifier: GPL-3.0-or-later
// Offline ARM64 UML fixture. No network, credentials or Android host mounts.
// Runs as a service of the distribution, or as PID 1 for a userspace-only test.
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/reboot.h>
#include <sys/statfs.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static long long monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return -1;
    return (long long)ts.tv_sec * 1000LL + (long long)(ts.tv_nsec / 1000000L);
}

static int read_line(const char *file, char *line, size_t size) {
    FILE *fp = fopen(file, "r");
    if (!fp) return 0;
    int ok = fgets(line, size, fp) != NULL;
    fclose(fp);
    if (ok) line[strcspn(line, "\n")] = 0;
    return ok;
}

static int test_userspace(void) {
    // Resolve the shell, core utilities and package manager in the target root.
    static const char check[] =
        "set -e; . \"$1\"; test \"$ID\" = \"$2\"; test \"$(uname -m)\" = aarch64; "
        // Minimal Fedora WSL Base omits awk. Require only the POSIX shell
        // for the pipe and arithmetic test, then the actual package manager.
        "test \"$(printf '12\\n30\\n' | { read -r a; read -r b; echo $((a+b)); })\" = 42; "
        "case \"$ID\" in "
        "ubuntu) dpkg-query --version ;; void) xbps-query -V ;; "
        "chimera) apk --version ;; gentoo) emerge --version ;; "
        "nixos) nix --version ;; fedora) dnf5 --version ;; "
        "almalinux|rocky) dnf --version ;; opensuse-leap) zypper --version ;; "
        "*) exit 1 ;; esac";
    pid_t pid = fork();
    if (pid < 0) return 0;
    if (!pid) {
        execlp("sh", "sh", "-c", check, "probe", RELEASE_FILE, OS_ID, (char *)NULL);
        _exit(127);
    }
    int status;
    return waitpid(pid, &status, 0) == pid && WIFEXITED(status) && WEXITSTATUS(status) == 0;
}

static int persistence(const char *nonce, int pass) {
    const char *file = "/.orchestella-trial-state";
    if (pass == 1) {
        int fd = open(file, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0600);
        if (fd < 0) return 0;
        int ok = write(fd, nonce, 32) == 32 && fsync(fd) == 0;
        return close(fd) == 0 && ok;
    }
    char prior[40];
    return read_line(file, prior, sizeof prior) && !strcmp(nonce, prior);
}

int main(void) {
    char line[8192], init[64], nonce[33] = {0};
    struct utsname u;
    struct statfs root;
    if (!read_line("/proc/cmdline", line, sizeof line) ||
        !strstr(line, "umroot=/dev/ubda ") || !strstr(line, "um.standalone=1 ") ||
        !read_line("/proc/1/comm", init, sizeof init) ||
        uname(&u) || strcmp(u.machine, "aarch64") ||
        statfs("/", &root) || root.f_type != 0xef53) return 2;
    int pass = 0;
    char *tag = strstr(line, " oe.trial=");
    if (!tag || sscanf(tag, " oe.trial=%32[0-9a-f] oe.pass=%d", nonce, &pass) != 2 ||
        strlen(nonce) != 32 || (pass != 1 && pass != 2)) return 3;
    int minimal = getpid() == 1;
    // runit can supervise the service again while the first shutdown is pending.
    if (!minimal) {
        int once = open("/run/oe-trial-started", O_CREAT | O_EXCL | O_NOFOLLOW | O_WRONLY, 0600);
        if (once < 0) return 5;
        close(once);
    }
    int fd = open("/dev/console", O_WRONLY | O_NOCTTY);
    if (fd >= 0) {
        dup2(fd, STDOUT_FILENO);
        dup2(fd, STDERR_FILENO);
        if (fd > 2) close(fd);
    }
    setenv("PATH", TRIAL_PATH, 1);
    setenv("HOME", "/root", 1);
    setenv("LC_ALL", "C", 1);
    long long t_start = monotonic_ms();
    printf("\nOE_TRIAL_START id=%s init=%s pass=%d\n", OS_ID, init, pass);
    fflush(stdout);
    int native = !strcmp(init, INIT_NAME);
    int tools = test_userspace();
    long long t_tools = monotonic_ms();
    int disk = tools && persistence(nonce, pass);
    long long t_disk = monotonic_ms();
    printf("\nOE_TRIAL_RESULT id=%s init=%s mode=%s pass=%d tools=%d disk=%d nonce=%s\n",
           OS_ID, init, minimal ? "userspace" : "native", pass, tools, disk, nonce);
    fflush(stdout);
    sync();
    long long t_sync = monotonic_ms();
    printf("\nOE_TRIAL_TIMING id=%s init=%s mode=%s pass=%d start_ms=%lld tools_ms=%lld disk_ms=%lld sync_ms=%lld\n",
           OS_ID, init, minimal ? "userspace" : "native", pass,
           t_start, t_tools, t_disk, t_sync);
    fflush(stdout);
    if (minimal) return reboot(RB_POWER_OFF);
    // The native run is accepted only if its own service manager shuts down.
    if (!native) return 4;
    if (!strcmp(init, "systemd"))
        return tools && disk ? 0 : 1; // the unit requests poweroff independently of D-Bus
    else if (!strcmp(init, "runit"))
        execl("/sbin/init", "init", "0", (char *)NULL);
    else if (!strcmp(init, "dinit"))
        execlp("poweroff", "poweroff", (char *)NULL);
    return 5;
}
