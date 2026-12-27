// SPDX-License-Identifier: GPL-3.0-or-later
// Run the same fixed root sessions as the Android QA component under Linux.
#include <stdio.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

static int launch(const char *root, const char *mode) {
    pid_t pid = fork();
    if (!pid) {
        if (chdir("/pair")) _exit(91);
        execl("/lib/libroots.so", "/lib/libroots.so", root, mode, (char *)NULL);
        _exit(92);
    }
    int status;
    if (pid < 0 || waitpid(pid, &status, 0) != pid) return 0;
    printf("root=%s mode=%s exit=%d signal=%d\n", root, mode, WIFEXITED(status) ? WEXITSTATUS(status) : -1,
           WIFSIGNALED(status) ? WTERMSIG(status) : 0);
    int ok = WIFEXITED(status) && WEXITSTATUS(status) == 0;
    if (!ok && strcmp(mode, "diag")) {
        launch(root, "diag");
    }
    return ok;
}

int check_roots(void) {
    if (getuid() != 1001 || geteuid() != 1001) return 0;
    int alpine = launch("alpine", "install") && launch("alpine", "verify");
    int debian = alpine && launch("debian", "install") && launch("debian", "verify");
#ifdef SESSION_ROOTS_DIAG
    if (alpine) launch("alpine", "diag");
    if (debian) launch("debian", "diag");
#endif
    printf("SESSION_ROOTS alpine=%d debian=%d host_uid=%d\n", alpine, debian, getuid());
    return alpine && debian && getuid() == 1001;
}
