/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Runtime endpoint auto-discovery and hardened hostfs bulk transfer helpers. */
#define _GNU_SOURCE

#include "uml_vk_config.h"

#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static bool is_hex_token_64(const char *s, size_t n) {
    if (!s || n < (size_t)VKREM_TOKEN_HEX_LEN) return false;
    for (size_t i = 0u; i < (size_t)VKREM_TOKEN_HEX_LEN; ++i) {
        unsigned char c = (unsigned char)s[i];
        bool hex = (c >= '0' && c <= '9') ||
                   (c >= 'a' && c <= 'f') ||
                   (c >= 'A' && c <= 'F');
        if (!hex) return false;
    }
    return true;
}

static bool read_token_from_file(const char *path, char out[VKREM_TOKEN_HEX_LEN + 1u]) {
    if (!path || path[0] == '\0') return false;
    int fd = open(path, O_RDONLY | O_NOFOLLOW);
    if (fd < 0) return false;
    char buf[128];
    ssize_t n = read(fd, buf, sizeof(buf) - 1u);
    close(fd);
    if (n <= 0) return false;
    buf[n] = '\0';
    size_t start = 0u;
    while (start < (size_t)n && isspace((unsigned char)buf[start])) start++;
    size_t avail = (size_t)n - start;
    if (!is_hex_token_64(buf + start, avail)) return false;
    memcpy(out, buf + start, VKREM_TOKEN_HEX_LEN);
    out[VKREM_TOKEN_HEX_LEN] = '\0';
    return true;
}

static bool parse_port_str(const char *s, int *out_port) {
    if (!s || s[0] == '\0') return false;
    while (*s && isspace((unsigned char)*s)) s++;
    if (*s < '0' || *s > '9') return false;
    uint32_t v = 0u;
    while (*s >= '0' && *s <= '9') {
        v = v * 10u + (uint32_t)(*s - '0');
        if (v > 65535u) return false;
        s++;
    }
    while (*s && isspace((unsigned char)*s)) s++;
    if (*s != '\0' || v == 0u) return false;
    *out_port = (int)v;
    return true;
}

static bool read_port_from_file(const char *path, int *out_port) {
    if (!path || path[0] == '\0') return false;
    int fd = open(path, O_RDONLY | O_NOFOLLOW);
    if (fd < 0) return false;
    char buf[64];
    ssize_t n = read(fd, buf, sizeof(buf) - 1u);
    close(fd);
    if (n <= 0) return false;
    buf[n] = '\0';
    return parse_port_str(buf, out_port);
}

static bool is_writable_dir(const char *path) {
    if (!path || path[0] == '\0') return false;
    struct stat st;
    if (stat(path, &st) != 0 || !S_ISDIR(st.st_mode)) return false;
    return access(path, R_OK | W_OK | X_OK) == 0;
}

bool uml_vk_resolve_config_with_defaults(const char *run_dir, UmlVkGuestConfig *out) {
    if (!out) return false;
    memset(out, 0, sizeof(*out));
    const char *base_dir = (run_dir && run_dir[0] != '\0') ? run_dir : UML_VK_DEFAULT_RUN_DIR;

    const char *dbg = getenv("ORCHESTELLA_VK_DEBUG");
    out->debug = (dbg && dbg[0] == '1');

    /* 1. Host IP: ORCHESTELLA_VK_HOST, default "10.0.2.2" */
    const char *host_env = getenv("ORCHESTELLA_VK_HOST");
    if (host_env && host_env[0] != '\0') {
        snprintf(out->host, sizeof(out->host), "%s", host_env);
    } else {
        snprintf(out->host, sizeof(out->host), "%s", UML_VK_DEFAULT_HOST);
    }

    /* 2. Port: ORCHESTELLA_VK_PORT -> <run_dir>/gpu.port -> GUEST_GPU_RELAY_PORT (65356) */
    int port = (int)GUEST_GPU_RELAY_PORT;
    const char *port_env = getenv("ORCHESTELLA_VK_PORT");
    if (port_env && port_env[0] != '\0') {
        (void)parse_port_str(port_env, &port);
    } else {
        char port_file[512];
        int pn = snprintf(port_file, sizeof(port_file), "%s/gpu.port", base_dir);
        if (pn > 0 && (size_t)pn < sizeof(port_file)) {
            (void)read_port_from_file(port_file, &port);
        }
    }
    out->port = port;

    /* 3. Token: ORCHESTELLA_VK_TOKEN -> ORCHESTELLA_VK_TOKEN_FILE -> <run_dir>/gpu.token */
    const char *tok_env = getenv("ORCHESTELLA_VK_TOKEN");
    const char *tok_file_env = getenv("ORCHESTELLA_VK_TOKEN_FILE");
    if (tok_env && is_hex_token_64(tok_env, strlen(tok_env))) {
        memcpy(out->token, tok_env, VKREM_TOKEN_HEX_LEN);
        out->token[VKREM_TOKEN_HEX_LEN] = '\0';
        out->has_token = true;
    } else if (tok_file_env && tok_file_env[0] != '\0') {
        out->has_token = read_token_from_file(tok_file_env, out->token);
    } else {
        char tok_file[512];
        int tn = snprintf(tok_file, sizeof(tok_file), "%s/gpu.token", base_dir);
        if (tn > 0 && (size_t)tn < sizeof(tok_file)) {
            out->has_token = read_token_from_file(tok_file, out->token);
        }
    }

    /* 4. Hostfs dir: ORCHESTELLA_VK_HOSTFS_DIR -> writable <run_dir>/gpu-hostfs */
    const char *hfs_env = getenv("ORCHESTELLA_VK_HOSTFS_DIR");
    if (hfs_env && hfs_env[0] != '\0') {
        snprintf(out->hostfs_dir, sizeof(out->hostfs_dir), "%s", hfs_env);
    } else {
        char default_hfs[512];
        int hn = snprintf(default_hfs, sizeof(default_hfs), "%s/gpu-hostfs", base_dir);
        if (hn > 0 && (size_t)hn < sizeof(default_hfs) && is_writable_dir(default_hfs)) {
            snprintf(out->hostfs_dir, sizeof(out->hostfs_dir), "%s", default_hfs);
        }
    }

    return out->has_token && out->port > 0 && out->port <= 65535;
}

bool uml_vk_resolve_config(UmlVkGuestConfig *out) {
    return uml_vk_resolve_config_with_defaults(UML_VK_DEFAULT_RUN_DIR, out);
}

static bool hostfs_valid_filename(const char *name) {
    if (!name || strncmp(name, "xfer_", 5) != 0) return false;
    size_t len = strlen(name);
    if (len < 6u || len > 64u) return false;
    for (size_t i = 0u; i < len; ++i) {
        char c = name[i];
        bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                  (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-';
        if (!ok) return false;
        if (c == '.' && i + 1u < len && name[i + 1u] == '.') return false;
    }
    return true;
}

bool uml_vk_hostfs_write_atomic(const char *dir, const char *filename,
                                const void *data, size_t len) {
    if (!dir || dir[0] == '\0' || !hostfs_valid_filename(filename)) return false;
    if (len > 0u && !data) return false;
    char tmp_path[640];
    char final_path[640];
    int n1 = snprintf(tmp_path, sizeof(tmp_path), "%s/%s.tmp.%ld", dir, filename, (long)getpid());
    int n2 = snprintf(final_path, sizeof(final_path), "%s/%s", dir, filename);
    if (n1 <= 0 || (size_t)n1 >= sizeof(tmp_path) || n2 <= 0 || (size_t)n2 >= sizeof(final_path)) {
        return false;
    }
    unlink(tmp_path);
    int fd = open(tmp_path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0600);
    if (fd < 0) return false;
    const uint8_t *p = (const uint8_t *)data;
    size_t off = 0u;
    while (off < len) {
        ssize_t w = write(fd, p + off, len - off);
        if (w < 0) {
            if (errno == EINTR) continue;
            close(fd);
            unlink(tmp_path);
            return false;
        }
        off += (size_t)w;
    }
    if (close(fd) != 0) {
        unlink(tmp_path);
        return false;
    }
    if (rename(tmp_path, final_path) != 0) {
        unlink(tmp_path);
        return false;
    }
    return true;
}

bool uml_vk_hostfs_read_strict(const char *dir, const char *filename,
                               void *dst, size_t len) {
    if (!dir || dir[0] == '\0' || !hostfs_valid_filename(filename)) return false;
    if (len > 0u && !dst) return false;
    char path[640];
    int n = snprintf(path, sizeof(path), "%s/%s", dir, filename);
    if (n <= 0 || (size_t)n >= sizeof(path)) return false;

    int fd = open(path, O_RDONLY | O_NOFOLLOW);
    if (fd < 0) return false;
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        close(fd);
        return false;
    }
    uint8_t *p = (uint8_t *)dst;
    size_t off = 0u;
    while (off < len) {
        ssize_t rd = read(fd, p + off, len - off);
        if (rd < 0) {
            if (errno == EINTR) continue;
            close(fd);
            return false;
        }
        if (rd == 0) {
            close(fd);
            return false;
        }
        off += (size_t)rd;
    }
    close(fd);
    unlink(path);
    return true;
}
