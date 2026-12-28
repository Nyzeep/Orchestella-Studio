// SPDX-License-Identifier: GPL-3.0-or-later
// Fixed QA fixtures only. Parent supplies the final commit byte after hashing
// the complete APK asset. A failed transaction leaves its private stage for
// inspection. Never repair, delete or exchange an existing user root.
#pragma once

static int fixture_dir(int parent, const char *leaf) {
    struct stat st;
    int fd = openat(parent, leaf, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return -1;
    if (fstat(fd, &st) || st.st_uid != geteuid() || (st.st_mode & 0002) ||
        ((st.st_mode & 0020) && st.st_gid != getegid())) {
        close(fd);
        return -1;
    }
    return fd;
}

static int fixture_file(int parent, const char *leaf, unsigned size, int executable) {
    int fd = openat(parent, leaf, O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC,
                    executable ? 0700 : 0600);
    if (fd < 0) return 0;
    unsigned char block[32768], back[32768];
    for (unsigned pos = 0; pos < size;) {
        size_t n = size - pos < sizeof block ? size - pos : sizeof block;
        if (fread(block, 1, n, stdin) != n || write(fd, block, n) != (ssize_t)n ||
            pread(fd, back, n, pos) != (ssize_t)n || memcmp(block, back, n)) return 0;
        pos += n;
    }
    struct stat opened, named;
    return !fstat(fd, &opened) && opened.st_nlink == 1 && opened.st_size == (off_t)size &&
           !fstatat(parent, leaf, &named, AT_SYMLINK_NOFOLLOW) && opened.st_dev == named.st_dev &&
           opened.st_ino == named.st_ino && !close(fd);
}

// This helper performs exactly one transaction and exits on any error.
static int fixture_install(const char *dest) {
    if (strcmp(dest, "pair") && strcmp(dest, "terminal")) return 0;
    int base = fixture_dir(AT_FDCWD, ".");
    const char *stage = ".fixture-incomplete";
    struct stat old;
    if (base < 0 || !fstatat(base, dest, &old, AT_SYMLINK_NOFOLLOW) || errno != ENOENT ||
        mkdirat(base, stage, 0700)) return 0;
    int root = fixture_dir(base, stage);
    if (root < 0) return 0;
    unsigned budget = 512u << 20;
    int links = 0;
    for (int i = 0; i < 50000; ++i) {
        int kind = getchar();
        if (!kind) {
            struct stat pinned, named;
            if (!i || getchar() != '!' || getchar() != EOF || ferror(stdin) ||
                fstat(root, &pinned) || fstatat(base, stage, &named, AT_SYMLINK_NOFOLLOW) ||
                pinned.st_dev != named.st_dev || pinned.st_ino != named.st_ino ||
                fstatat(root, "alpine", &named, AT_SYMLINK_NOFOLLOW) || !S_ISDIR(named.st_mode)) return 0;
            return syscall(SYS_renameat2, base, stage, base, dest, RENAME_NOREPLACE) == 0 && !fsync(base);
        }
        unsigned char h[6];
        char path[4096], target[4096];
        if (kind < 1 || kind > 4 || (links && kind != 4) || fread(h, 1, 6, stdin) != 6) return 0;
        unsigned n = h[0] * 256u + h[1];
        unsigned size = ((unsigned)h[2] << 24) | (h[3] << 16) | (h[4] << 8) | h[5];
        if (!n || n >= sizeof path || size > (128u << 20) || size > budget ||
            fread(path, 1, n, stdin) != n || memchr(path, 0, n)) return 0;
        budget -= size;
        path[n] = 0;
        if (strncmp(path, "alpine/", 7) && strcmp(path, "alpine") &&
            (strcmp(dest, "pair") || (strncmp(path, "debian/", 7) && strcmp(path, "debian")))) return 0;
        int parent = dup(root);
        char *rest = path, *leaf;
        for (;;) {
            leaf = strsep(&rest, "/");
            if (parent < 0 || !*leaf || !strcmp(leaf, ".") || !strcmp(leaf, "..")) return 0;
            if (!rest) break;
            int child = fixture_dir(parent, leaf);
            close(parent);
            parent = child;
        }
        if (kind == 4) {
            links = 1;
            if (!size || size >= sizeof target || fread(target, 1, size, stdin) != size ||
                memchr(target, 0, size)) return 0;
            target[size] = 0;
            if (symlinkat(target, parent, leaf)) return 0;
        } else if (kind == 1) {
            if (size || mkdirat(parent, leaf, 0700)) return 0;
        } else if (!fixture_file(parent, leaf, size, kind == 2)) return 0;
        close(parent);
    }
    return 0;
}
