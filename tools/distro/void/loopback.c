// SPDX-License-Identifier: GPL-3.0-or-later
// Read-only fixture for the pinned directory on an isolated guest's loopback.
// Reply with a short body on the first boot, before XBPS can unpack anything.
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/sendfile.h>
#include <sys/stat.h>
#include <unistd.h>

static void serve(int client, int interrupt) {
    char buf[4096], method[5], name[128];
    size_t used = 0;
    while (used < sizeof buf - 1) {
        ssize_t n = read(client, buf + used, sizeof buf - used - 1);
        if (n <= 0) return;
        used += n;
        buf[used] = 0;
        if (strstr(buf, "\r\n\r\n")) break;
    }
    if (sscanf(buf, "%4s /%127[a-zA-Z0-9._+-] HTTP/", method, name) != 2 ||
        (strcmp(method, "HEAD") && strcmp(method, "GET")) || name[0] == '.') return;
    int file = open(name, O_RDONLY | O_NOFOLLOW);
    struct stat st;
    if (file < 0 || fstat(file, &st) || !S_ISREG(st.st_mode)) {
        dprintf(client, "HTTP/1.0 404 Not Found\r\nContent-Length: 0\r\n\r\n");
        if (file >= 0) close(file);
        return;
    }
    off_t offset = 0;
    char *range = strcasestr(buf, "\r\nRange: bytes=");
    if (range && sscanf(range, "\r\n%*[^=]=%ld-", &offset) == 1 &&
        offset > 0 && offset < st.st_size) {
        dprintf(client, "HTTP/1.0 206 Partial Content\r\nContent-Range: bytes %ld-%ld/%ld\r\n",
                offset, st.st_size - 1, st.st_size);
    } else {
        offset = 0;
        dprintf(client, "HTTP/1.0 200 OK\r\n");
    }
    dprintf(client, "Content-Length: %ld\r\nConnection: close\r\n\r\n", st.st_size - offset);
    if (!strcmp(method, "GET")) {
        off_t end = interrupt && !strncmp(name, "libcrypto3-", 11) && st.st_size > 32768
                  ? 32768 : st.st_size;
        printf("OE_XBPS_GET %s offset=%ld end=%ld\n", name, offset, end);
        while (offset < end && sendfile(client, file, &offset, end - offset) > 0) {}
        if (offset == end && end < st.st_size) puts("OE_XBPS_CUT bytes=32768");
    }
    close(file);
}

int main(int argc, char **argv) {
    if (argc != 2 || chdir("/oe-void/repo")) return 1;
    int server = socket(AF_INET, SOCK_STREAM, 0);
    struct sockaddr_in addr = {.sin_family = AF_INET, .sin_port = htons(19223),
                               .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    if (server < 0 || bind(server, (struct sockaddr *)&addr, sizeof addr) || listen(server, 4)) return 2;
    setbuf(stdout, NULL);
    signal(SIGPIPE, SIG_IGN);
    puts("OE_XBPS_LISTEN");
    for (;;) {
        int client = accept(server, NULL, NULL);
        if (client < 0) {
            if (errno == EINTR) continue;
            return 3;
        }
        serve(client, !strcmp(argv[1], "1"));
        close(client);
    }
}
