// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

// Trusted-parent bounded streaming channels (64 KiB fixed chunk buffer,
// max 4 MiB = PROJECT_EACH). Never exposed to the interpreter or worker.
// Uses the existing output[65536] buffer so memory overhead is zero bytes.
#define STREAM_READ_REQUEST 0x4f435231u  // OCR1
#define STREAM_WRITE_REQUEST 0x4f435731u // OCW1
#define STREAM_CHUNK_CAP (sizeof(output))

static int stream_status(int rc) {
    switch (-rc) {
        case 0: return 0;
        case EEXIST: return 4;
        case EFBIG: return 5;
        case ESTALE: return 6;
        case ENOSPC: return 7;
        default: return describe_error(rc);
    }
}

static int stream_error(int rc) {
    used = 0;
    int code = stream_status(rc);
    // Populate output text for structured codes too (4/5/6/7).
    if (code >= 4 && code <= 7) {
        if (-rc == ESTALE) append("File changed during transfer");
        else (void)describe_error(rc);
    }
    return code;
}

static int stream_read_request(void) {
    uint32_t path_len_be;
    char name[PATH_CAP], path[PATH_CAP];
    if (!read_all((char *)&path_len_be, sizeof(path_len_be))) return 2;
    unsigned n = __builtin_bswap32(path_len_be);
    if (!n || n >= PATH_CAP || !read_all(name, n)) return 2;
    name[n] = 0;

    int rc = 0;
    if (length(name) != n || name[0] != '/') rc = -EINVAL;
    if (!rc) rc = normalize(name, path);
    if (!rc && (!writable(path) || !equal(name, path))) rc = -EPERM;
    if (rc) return respond(stream_error(rc)) ? 0 : 1;

    rc = sys(flock, root_fd, LOCK_SH, 0, 0);
    if (rc < 0) return respond(stream_error(rc)) ? 0 : 1;
    int fd = guest_open(path, READ_FILE);
    struct stat before;
    if (fd >= 0) {
        rc = sys(fstat, fd, &before, 0, 0);
        if (!rc) rc = check_regular(&before);
        if (!rc && (before.st_size < 0 || (unsigned long)before.st_size > PROJECT_EACH))
            rc = -EFBIG;
    } else {
        rc = fd;
    }
    if (sys(flock, root_fd, LOCK_UN, 0, 0) < 0) {
        if (fd >= 0) close_fd(fd);
        return 1;
    }
    if (rc) {
        if (fd >= 0) close_fd(fd);
        return respond(stream_error(rc)) ? 0 : 1;
    }

    unsigned total = (unsigned)before.st_size;
    uint32_t total_be = __builtin_bswap32(total);
    if (!respond_bytes(0, (const char *)&total_be, sizeof(total_be))) {
        close_fd(fd);
        return 1;
    }

    unsigned sent = 0;
    while (sent < total) {
        unsigned want = total - sent;
        if (want > STREAM_CHUNK_CAP) want = STREAM_CHUNK_CAP;
        long got = read_some(fd, output, want);
        if (got <= 0) {
            rc = got < 0 ? (int)got : -ESTALE;
            break;
        }
        if (!respond_bytes(0, output, (unsigned)got)) {
            close_fd(fd);
            return 1;
        }
        sent += (unsigned)got;
    }
    if (!rc) {
        char extra;
        long tail = read_some(fd, &extra, 1);
        if (tail != 0) rc = tail < 0 ? (int)tail : -ESTALE;
    }
    if (!rc) {
        struct stat after;
        rc = sys(fstat, fd, &after, 0, 0);
        if (!rc && !unchanged(&before, &after)) rc = -ESTALE;
    }
    close_fd(fd);
    if (!rc) {
        int lk = sys(flock, root_fd, LOCK_SH, 0, 0);
        if (lk < 0) rc = lk;
        else {
            const char *leaf = NULL;
            char copy[PATH_CAP];
            for (unsigned i = 0; (copy[i] = path[i]); ++i) {}
            int dir = open_parent(copy, &leaf, 0);
            if (dir < 0) rc = dir;
            else {
                struct stat named;
                rc = sys(newfstatat, dir, leaf, &named, AT_SYMLINK_NOFOLLOW);
                if (!rc && !unchanged(&before, &named)) rc = -ESTALE;
                close_fd(dir);
            }
            if (sys(flock, root_fd, LOCK_UN, 0, 0) < 0) return 1;
        }
    }
    if (rc) return respond(stream_error(rc)) ? 0 : 1;
    return respond_bytes(0, output, 0) ? 0 : 1;
}

// Keep incomplete writes outside the mapped project tree. A killed broker
// releases its staging lock. Only the next broker removes its abandoned slot.
#define STREAM_STAGE "compat-stream-v1"

static int stream_slot(const char *name) {
    if (!starts_with(name, ".compat-")) return 0;
    const char *p = name + 8;
    if (*p < '1' || *p > '9') return 0;
    while (*p >= '0' && *p <= '9') ++p;
    return !*p;
}

static void recover_streams(void) {
    int stage = sys(openat, AT_FDCWD, STREAM_STAGE, DIR_FLAGS, 0);
    if (stage < 0) return;
    if (!sys(flock, root_fd, LOCK_EX, 0, 0)) {
        struct Directory d;
        d.pos = d.count = 0;
        const char *name;
        while (next_name(stage, &d, &name) > 0) {
            if (!stream_slot(name)) continue;
            int fd = sys(openat, stage, name, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC, 0);
            if (fd < 0) continue;
            struct stat st;
            if (!sys(fstat, fd, &st, 0, 0) && !check_regular(&st) &&
                !sys(flock, fd, LOCK_EX | LOCK_NB, 0, 0)) sys(unlinkat, stage, name, 0, 0);
            close_fd(fd);
        }
        sys(flock, root_fd, LOCK_UN, 0, 0);
    }
    close_fd(stage);
}

// One fresh directory descriptor per scan. Repeat under the publication
// lock because another session can create a case alias during the transfer.
static int stream_destination(char *path, const char **leaf) {
    int dir = open_parent(path, leaf, 0);
    if (dir < 0) return dir;
    struct Directory d;
    d.pos = d.count = 0;
    const char *name;
    int n;
    while ((n = next_name(dir, &d, &name)) > 0) {
        if (same_leaf(name, *leaf)) { n = -EEXIST; break; }
    }
    if (n < 0) { close_fd(dir); return n; }
    return dir;
}

static int stream_write_request(void) {
    uint32_t fields[2];
    char name[PATH_CAP], path[PATH_CAP];
    if (!read_all((char *)fields, sizeof(fields))) return 2;
    unsigned n = __builtin_bswap32(fields[0]);
    unsigned total = __builtin_bswap32(fields[1]);
    if (!n || n >= PATH_CAP || total > PROJECT_EACH || !read_all(name, n)) return 2;
    name[n] = 0;

    int rc = 0;
    if (length(name) != n || name[0] != '/') rc = -EINVAL;
    if (!rc) rc = normalize(name, path);
    if (!rc && (!writable(path) || !equal(name, path))) rc = -EPERM;
    if (rc) return respond(stream_error(rc)) ? 0 : 1;

    const char *leaf = NULL;
    char temp[32] = ".compat-";
    temp[8 + decimal(temp + 8, sys(getpid, 0, 0, 0, 0))] = 0;
    int stage = ensure_dir(AT_FDCWD, STREAM_STAGE);
    if (stage < 0) return respond(stream_error(stage)) ? 0 : 1;
    int fd = -1, fatal = 0, cancelled = 0;
    struct stat parent;

    rc = sys(flock, root_fd, LOCK_EX, 0, 0);
    if (!rc) {
        int dir = stream_destination(path, &leaf);
        if (dir < 0) rc = dir;
        else {
            rc = sys(fstat, dir, &parent, 0, 0);
            close_fd(dir);
        }
        if (!rc) {
            fd = sys(openat, stage, temp, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
            rc = fd < 0 ? fd : sys(flock, fd, LOCK_EX | LOCK_NB, 0, 0);
        }
        if (sys(flock, root_fd, LOCK_UN, 0, 0) < 0) fatal = 1;
    }
    if (rc || fatal) goto cleanup;
    if (!respond_bytes(0, output, 0)) { fatal = 1; goto cleanup; }

    unsigned remaining = total;
    while (remaining) {
        uint32_t chunk_be;
        if (!read_all((char *)&chunk_be, sizeof(chunk_be))) { fatal = 2; goto cleanup; }
        unsigned chunk = __builtin_bswap32(chunk_be);
        if (!chunk) { cancelled = 1; goto cleanup; }
        if (chunk > STREAM_CHUNK_CAP || chunk > remaining || !read_all(output, chunk)) {
            fatal = 2;
            goto cleanup;
        }
        // Drain the whole request even after ENOSPC.
        if (!rc) rc = write_all(fd, output, chunk);
        remaining -= chunk;
    }
    struct stat staged;
    if (!rc) rc = sys(fstat, fd, &staged, 0, 0);
    if (!rc && (check_regular(&staged) || staged.st_size != (long)total)) rc = -ESTALE;
    if (!rc) rc = sys(flock, root_fd, LOCK_EX, 0, 0);
    if (!rc) {
        // Close under the same lock as recovery, before making bytes visible.
        rc = sys(close, fd, 0, 0, 0);
        fd = -1;
        struct stat named, now;
        if (!rc) rc = sys(newfstatat, stage, temp, &named, AT_SYMLINK_NOFOLLOW);
        if (!rc && !unchanged(&staged, &named)) rc = -ESTALE;
        if (!rc) {
            int dir = stream_destination(path, &leaf);
            if (dir < 0) rc = dir;
            else {
                rc = sys(fstat, dir, &now, 0, 0);
                if (!rc && (parent.st_ino != now.st_ino || parent.st_dev != now.st_dev)) rc = -ESTALE;
                if (!rc) rc = sys5(renameat2, stage, temp, dir, leaf, RENAME_NOREPLACE);
                close_fd(dir);
            }
        }
        if (rc) sys(unlinkat, stage, temp, 0, 0);
        if (sys(flock, root_fd, LOCK_UN, 0, 0) < 0) fatal = 1;
    }
cleanup:
    if (fd >= 0) {
        sys(unlinkat, stage, temp, 0, 0);
        close_fd(fd);
    }
    close_fd(stage);
    if (fatal) return fatal;
    if (rc) return respond(stream_error(rc)) ? 0 : 1;
    if (cancelled) { used = 0; append("Stream cancelled"); return respond(1) ? 0 : 1; }
    return respond_bytes(0, output, 0) ? 0 : 1;
}
