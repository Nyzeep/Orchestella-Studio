// SPDX-License-Identifier: GPL-3.0-or-later
// PID 1 of a NIC-free ARM64 test machine. The sole drive is a disposable copy.
#define _GNU_SOURCE
#include <grp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/reboot.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

static void finish(int status) {
    sync();
    printf("\nOE_UML_EXIT status=%d\n", status);
    reboot(RB_POWER_OFF);
    _exit(1);
}

int main(void) {
    if (getpid() != 1) return 1;
    setbuf(stdout, NULL);
    mkdir("/proc", 0755);
    mkdir("/dev", 0755);
    mkdir("/sys", 0755);
    mkdir("/tmp", 0700);
    if (mount("devtmpfs", "/dev", "devtmpfs", 0, NULL) ||
        mount("proc", "/proc", "proc", 0, NULL) ||
        mount("sysfs", "/sys", "sysfs", 0, NULL)) finish(1);
    mkdir("/dev/pts", 0755);
    if (mount("devpts", "/dev/pts", "devpts", 0, NULL)) finish(2);
    for (int i = 0; access("/dev/vda", F_OK) && i < 50; ++i) usleep(100000);
    if (chown("/tmp", 1000, 1000) || chown("/dev/vda", 1000, 1000) ||
        chmod("/dev/vda", 0600)) finish(3);
    char line[4096], nonce[33], token[64], iteration[16];
    int n;
    FILE *fp = fopen("/proc/cmdline", "r");
    if (!fp || !fgets(line, sizeof line, fp)) finish(4);
    fclose(fp);
    char *tag = strstr(line, " lab.id=");
    if (!tag || sscanf(tag, " lab.id=%32[0-9a-f] lab.pass=%d", nonce, &n) != 2 ||
        strlen(nonce) != 32 || n < 1 || n > 4) finish(5); /* 4 = isolated Void write fault */
    snprintf(token, sizeof token, "oe.trial=%s", nonce);
    snprintf(iteration, sizeof iteration, "oe.pass=%d", n);
    pid_t pid = fork();
    if (!pid) {
        if (setgroups(0, NULL) || setgid(1000) || setuid(1000) || chdir("/tmp")) _exit(6);
        setenv("TMPDIR", "/tmp", 1);
        setenv("HOME", "/tmp", 1);
        printf("\nOE_UML_HOST uid=%d\n", getuid());
        printf("OE_UML_HOST_PAGE bytes=%ld\n", sysconf(_SC_PAGESIZE));
        int nixos = strstr(line, " lab.nixos=1") != NULL;
        execl("/linux", "/linux", "mem=1536M", "ncpus=1", "rw", "console=tty0", "loglevel=4",
              "con=null", "ssl=null", "con0=fd:0,fd:1", "seccomp=on", "panic=1",
              "stub_exe=/stub", "ubd0=/dev/vda", "umroot=/dev/ubda", "umrootfstype=ext4",
              nixos ? "uminit=/oe-nixos-init" : "uminit=/sbin/init", "um.standalone=1",
              "orchestella.gpu=0", token, iteration,
              nixos ? "systemd.unit=oe-trial.service" : NULL, (char *)NULL);
        _exit(7);
    }
    int status;
    if (pid < 0 || waitpid(pid, &status, 0) != pid) finish(8);
    finish(WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status));
}
