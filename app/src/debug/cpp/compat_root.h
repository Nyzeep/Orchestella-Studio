#pragma once

#include "linux_arm64.h"
#include <asm/stat.h>
#include <linux/fcntl.h>
#include <linux/fs.h>
#include <linux/stat.h>

// This is a cooperative path mapper for our own programs, not a chroot. Keep
// Android's working directory fixed and never pass a command path to execve.
// /home/ + 255-byte project + 6 * (slash + 255-byte component) + NUL.
// Command, argument, OCX1 and file-content limits remain independent.
#define PATH_CAP 2048
#define FILE_LIMIT (16 * 1024 * 1024)
#define PROJECT_EACH (4u * 1024 * 1024)
#define PROJECT_BYTES (8u * 1024 * 1024)
#define DIR_FLAGS (O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)

static int root_fd;
static char cwd[PATH_CAP] = "/home";

static unsigned length(const char *s) {
    unsigned n = 0;
    while (s[n]) ++n;
    return n;
}

static int equal(const char *a, const char *b) {
    while (*a && *a == *b) ++a, ++b;
    return *a == *b;
}

static int starts_with(const char *s, const char *prefix) {
    while (*prefix) if (*s++ != *prefix++) return 0;
    return 1;
}

static void close_fd(int fd) {
    sys(close, fd, 0, 0, 0);
}

// Return an absolute guest path. Reject traversal above /, even for relative
// inputs. Each component is opened separately below, including the last one.
static int normalize(const char *path, char out[PATH_CAP]) {
    if (!*path) return -EINVAL;
    unsigned used = 0;
    if (*path != '/' && cwd[1]) {
        for (; cwd[used]; ++used) out[used] = cwd[used];
    }
    while (*path) {
        if (*path == '/') {
            ++path;
            continue;
        }
        const char *part = path;
        while (*path && *path != '/') {
            if ((unsigned char)*path < ' ' || *path == 127) return -EINVAL;
            ++path;
        }
        unsigned size = path - part;
        if (size == 1 && *part == '.') continue;
        if (size == 2 && part[0] == '.' && part[1] == '.') {
            if (used == 0) return -EPERM;
            while (out[--used] != '/') {}
            continue;
        }
        if (size > 255 || used + size + 1 >= PATH_CAP) return -ENAMETOOLONG;
        out[used++] = '/';
        for (unsigned i = 0; i < size; ++i) out[used++] = part[i];
    }
    if (!used) out[used++] = '/';
    out[used] = 0;
    return 0;
}

enum Access { DIRECTORY, READ_FILE, APPEND_FILE, MAKE_DIRECTORY, MAKE_PARENTS };

static int writable(const char *normalized) {
    return starts_with(normalized, "/home/") || starts_with(normalized, "/tmp/");
}

static int ensure_dir(int parent, const char *name) {
    int rc = sys(mkdirat, parent, name, 0700, 0);
    if (rc < 0 && rc != -EEXIST) return rc;
    return sys(openat, parent, name, DIR_FLAGS, 0);
}

// This function receives *only* paths returned by normalize. Directory
// descriptors pin every ancestor. O_NOFOLLOW on just the final name would
// still allow a symlink in an intermediate directory to escape the tree.
static int open_parent(char path[PATH_CAP], const char **leaf, int create) {
    int dir = sys(openat, root_fd, ".", DIR_FLAGS, 0);
    if (dir < 0) return dir;
    char *part = path + 1;
    for (char *p = part; *p; ++p) {
        if (*p != '/') continue;
        *p = 0;
        int next = create && part != path + 1 ? ensure_dir(dir, part) :
                   sys(openat, dir, part, DIR_FLAGS, 0);
        *p = '/';
        close_fd(dir);
        if (next < 0) return next;
        dir = next;
        part = p + 1;
    }
    *leaf = part;
    return dir;
}

static int check_regular(const struct stat *st) {
    if (!S_ISREG(st->st_mode) || st->st_nlink != 1) return -EPERM;
    return st->st_size > FILE_LIMIT ? -EFBIG : 0;
}

static int unchanged(const struct stat *a, const struct stat *b) {
    return a->st_dev == b->st_dev && a->st_ino == b->st_ino && a->st_mode == b->st_mode &&
        a->st_nlink == b->st_nlink && a->st_size == b->st_size &&
        a->st_mtime == b->st_mtime && a->st_mtime_nsec == b->st_mtime_nsec &&
        a->st_ctime == b->st_ctime && a->st_ctime_nsec == b->st_ctime_nsec;
}

static int open_normalized(char path[PATH_CAP], enum Access access) {
    if (access != READ_FILE && access != DIRECTORY && !writable(path)) return -EROFS;
    const char *part;
    int dir = open_parent(path, &part, access == MAKE_PARENTS);
    if (dir < 0) return dir;
    if (access == MAKE_DIRECTORY || access == MAKE_PARENTS) {
        int rc = access == MAKE_PARENTS ? ensure_dir(dir, part) : sys(mkdirat, dir, part, 0700, 0);
        close_fd(dir);
        if (access == MAKE_PARENTS && rc >= 0) { close_fd(rc); return 0; }
        return rc;
    }
    if (!*part && access == DIRECTORY) return dir;
    int flags = access == DIRECTORY ? DIR_FLAGS :
        O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK |
        (access == APPEND_FILE ? O_CREAT | O_WRONLY | O_APPEND : O_RDONLY);
    int fd = sys(openat, dir, part, flags, 0600);
    close_fd(dir);
    if (fd < 0 || access == DIRECTORY) return fd;

    // Exclude hard links, devices and pipes, even in a prepopulated directory.
    struct stat st;
    int rc = sys(fstat, fd, &st, 0, 0);
    if (!rc) rc = check_regular(&st);
    if (!rc) return fd;
    close_fd(fd);
    return rc;
}

// Never reinterpret file/. or file/.. as a mutation of a different name.
static int valid_leaf(const char *name) {
    const char *last = name;
    for (const char *p = name; *p; ++p) if (*p == '/') last = p + 1;
    return *last && !equal(last, ".") && !equal(last, "..");
}

static int guest_open(const char *path, enum Access access) {
    if (access == APPEND_FILE && !valid_leaf(path)) return -EINVAL;
    char normalized[PATH_CAP];
    int rc = normalize(path, normalized);
    return rc < 0 ? rc : open_normalized(normalized, access);
}

static int change_directory(const char *path) {
    char normalized[PATH_CAP];
    int rc = normalize(path, normalized);
    if (rc < 0) return rc;
    int fd = open_normalized(normalized, DIRECTORY);
    if (fd < 0) return fd;
    close_fd(fd);
    unsigned n = 0;
    do {
        cwd[n] = normalized[n];
    } while (normalized[n++]);
    return 0;
}

// Use a directory descriptor and a single final component for all mutations.
static int mutation_parent(const char *name, char path[PATH_CAP], const char **leaf) {
    if (!valid_leaf(name)) return -EINVAL;
    int rc = normalize(name, path);
    if (rc < 0) return rc;
    if (!writable(path)) return -EROFS;
    return open_parent(path, leaf, 0);
}

static int check_leaf(int dir, const char *leaf, int allow_missing) {
    struct stat st;
    int rc = sys(newfstatat, dir, leaf, &st, AT_SYMLINK_NOFOLLOW);
    if (allow_missing && rc == -ENOENT) return 0;
    return rc < 0 ? rc : check_regular(&st);
}

static int remove_or_move(const char *name, const char *dest, int directory) {
    char path[PATH_CAP];
    const char *leaf;
    int dir = mutation_parent(name, path, &leaf);
    if (dir < 0) return dir;
    int rc = directory ? (equal(path, cwd) ? -EBUSY : 0) : check_leaf(dir, leaf, 0);
    if (!rc && dest) {
        char target[PATH_CAP];
        const char *to;
        int other = mutation_parent(dest, target, &to);
        if (other < 0) rc = other;
        else {
            rc = check_leaf(other, to, 1);
            if (!rc) rc = sys(renameat, dir, leaf, other, to);
            close_fd(other);
        }
    } else if (!rc) {
        rc = sys(unlinkat, dir, leaf, directory ? AT_REMOVEDIR : 0, 0);
    }
    close_fd(dir);
    return rc;
}

// One budget for a whole command, including all loop iterations in sh.
static unsigned copy_budget;

static int copy_contents(int source, int dest) {
    struct stat before, after;
    int rc = sys(fstat, source, &before, 0, 0);
    if (!rc) rc = check_regular(&before);
    if (rc) return rc;
    if (before.st_size < 0 || before.st_size > PROJECT_EACH || before.st_size > copy_budget)
        return -EFBIG;
    unsigned left = (unsigned)before.st_size;
    copy_budget -= left;
    char chunk[16384];
    while (left) {
        long n = read_some(source, chunk, left < sizeof(chunk) ? left : sizeof(chunk));
        if (n <= 0) return n < 0 ? (int)n : -ESTALE;
        rc = write_all(dest, chunk, n);
        if (rc) return rc;
        left -= n;
    }
    rc = sys(fstat, source, &after, 0, 0);
    if (rc) return rc;
    return unchanged(&before, &after) ? 0 : -ESTALE;
}

// Publish only complete writes. Exclusive creation and rename in the pinned
// destination directory keep the old contents intact on short writes/ENOSPC.
enum Publish { REPLACE_FILE, CREATE_ONLY };

static int publish_content(const char *name, const char *data, unsigned size, enum Publish mode, int source) {
    char path[PATH_CAP];
    const char *leaf;
    int dir = mutation_parent(name, path, &leaf);
    if (dir < 0) return dir;
    int rc = mode == CREATE_ONLY ? 0 : check_leaf(dir, leaf, 1);
    if (!rc) {
        static unsigned serial;
        char temp[64] = ".compat-";
        unsigned prefix = 8 + decimal(temp + 8, sys(getpid, 0, 0, 0, 0));
        temp[prefix++] = '-';
        rc = -EEXIST;
        for (int i = 0; i < 16 && rc == -EEXIST; ++i) {
            unsigned n = decimal(temp + prefix, ++serial);
            temp[prefix + n] = 0;
            if (equal(temp, leaf)) continue;
            int fd = sys(openat, dir, temp, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
            if (fd < 0) { rc = fd; continue; }
            rc = source >= 0 ? copy_contents(source, fd) : write_all(fd, data, size);
            int closed = sys(close, fd, 0, 0, 0);
            if (!rc) rc = closed;
            // A second session can create the destination during the write.
            // Never fall back to replacing it on kernels lacking NOREPLACE.
            if (!rc) rc = mode == CREATE_ONLY
                ? sys5(renameat2, dir, temp, dir, leaf, RENAME_NOREPLACE)
                : sys(renameat, dir, temp, dir, leaf);
            if (rc) sys(unlinkat, dir, temp, 0, 0);
            break;
        }
    }
    close_fd(dir);
    return rc;
}

static int publish_file(const char *name, const char *data, unsigned size, enum Publish mode) {
    return publish_content(name, data, size, mode, -1);
}

static int init_root(void) {
    root_fd = ensure_dir(AT_FDCWD, "compat-lab-v1");
    if (root_fd < 0) return root_fd;
    int home = ensure_dir(root_fd, "home");
    if (home < 0) return home;
    close_fd(home);
    int tmp = ensure_dir(root_fd, "tmp");
    if (tmp < 0) return tmp;
    close_fd(tmp);
    int etc = ensure_dir(root_fd, "etc");
    if (etc < 0) return etc;
    int fd = sys(openat, etc, "os-release", O_CREAT | O_EXCL | O_CLOEXEC | O_WRONLY | O_NOFOLLOW, 0600);
    close_fd(etc);
    if (fd == -EEXIST) {
        fd = guest_open("/etc/os-release", READ_FILE);
        if (fd < 0) return fd;
        close_fd(fd);
        return 0;
    }
    if (fd < 0) return fd;
    static const char release[] = "NAME=\"Orchestella Compat Lab\"\nID=orchestella-compat\n"
                                  "PRETTY_NAME=\"Orchestella shared-kernel prototype\"\n";
    int rc = write_all(fd, release, sizeof(release) - 1);
    close_fd(fd);
    return rc;
}
