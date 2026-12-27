// SPDX-License-Identifier: GPL-3.0-or-later
// Optional Linux control, supplied only in the disposable package test image.
#define _GNU_SOURCE
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/wait.h>
#include <unistd.h>

static int session(const char *root, const char *command) {
    pid_t pid = fork();
    if (!pid) {
        if (chdir("/work")) _exit(91);
        char *const env[] = {
            "HOME=/root", "PATH=/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL=C",
            "PROOT_TMP_DIR=/work", "PROOT_LOADER=/lib/libloader.so", NULL,
        };
        execle("/lib/libproot.so", "proot", "-0", "-r", root, "-b", "/dev/null", "-w", "/",
               "/bin/sh", "-ec", command, (char *)NULL, env);
        _exit(92);
    }
    int status;
    if (pid < 0 || waitpid(pid, &status, 0) != pid) return 0;
    printf("root=%s exit=%d signal=%d\n", root, WIFEXITED(status) ? WEXITSTATUS(status) : -1,
           WIFSIGNALED(status) ? WTERMSIG(status) : 0);
    return WIFEXITED(status) && WEXITSTATUS(status) == 0;
}

int check_roots(void) {
    if (getuid() != 1001 || geteuid() != 1001) return 0;
    int alpine = session("/alpine",
        ". /etc/os-release; test \"$ID\" = alpine; test \"$(id -u)\" = 0; "
        "test ! -e /tmp/persist; test -L /usr/bin/tree; "
        "apk --no-network --no-cache add /tmp/tree.apk; test ! -L /usr/bin/tree; "
        "/usr/bin/tree --version; echo alpine > /tmp/persist");
    int debian = session("/debian",
        ". /etc/os-release; test \"$ID\" = debian; test \"$VERSION_ID\" = 13; test \"$(id -u)\" = 0; "
        "test ! -e /tmp/persist; test ! -e /usr/bin/hello; "
        "dpkg -i /tmp/hello.deb; hello; echo debian > /tmp/persist");
    if (alpine) alpine = session("/alpine",
        "test \"$(cat /tmp/persist)\" = alpine; apk info -e tree; /usr/bin/tree --version | grep 'v2.3.2'; "
        "test ! -e /usr/bin/hello");
    if (debian) debian = session("/debian",
        "test \"$(cat /tmp/persist)\" = debian; dpkg -s hello | grep 'Status: install ok installed'; "
        "test \"$(hello)\" = 'Hello, world!'; test ! -e /usr/bin/tree");
    printf("SESSION_ROOTS alpine=%d debian=%d host_uid=%d\n", alpine, debian, getuid());
    return alpine && debian && getuid() == 1001;
}
