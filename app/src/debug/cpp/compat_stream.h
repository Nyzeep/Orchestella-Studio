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
    char copy[PATH_CAP];
    for (unsigned i = 0; (copy[i] = path[i]); ++i) {}
    int dir = -1, fd = -1;
    char temp[64] = ".compat-";
    static unsigned serial;

    rc = sys(flock, root_fd, LOCK_SH, 0, 0);
    if (rc < 0) return respond(stream_error(rc)) ? 0 : 1;
    dir = mutation_parent(copy, path, &leaf);
    if (dir < 0) rc = dir;
    else {
        struct stat existing;
        int st_rc = sys(newfstatat, dir, leaf, &existing, AT_SYMLINK_NOFOLLOW);
        if (st_rc == 0) rc = -EEXIST;
        else if (st_rc != -ENOENT) rc = st_rc;
    }
    if (!rc) {
        unsigned prefix = 8 + decimal(temp + 8, sys(getpid, 0, 0, 0, 0));
        temp[prefix++] = '-';
        rc = -EEXIST;
        for (int i = 0; i < 16 && rc == -EEXIST; ++i) {
            unsigned len = decimal(temp + prefix, ++serial);
            temp[prefix + len] = 0;
            if (equal(temp, leaf)) continue;
            fd = sys(openat, dir, temp, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
            rc = fd < 0 ? fd : 0;
        }
    }
    if (sys(flock, root_fd, LOCK_UN, 0, 0) < 0) {
        if (fd >= 0) { close_fd(fd); sys(unlinkat, dir, temp, 0, 0); }
        if (dir >= 0) close_fd(dir);
        return 1;
    }
    if (rc) {
        if (fd >= 0) { close_fd(fd); sys(unlinkat, dir, temp, 0, 0); }
        if (dir >= 0) close_fd(dir);
        return respond(stream_error(rc)) ? 0 : 1;
    }

    // Phase 1 succeeded: exclusive hidden staging file created. Tell caller ready.
    if (!respond_bytes(0, output, 0)) {
        close_fd(fd);
        sys(unlinkat, dir, temp, 0, 0);
        close_fd(dir);
        return 1;
    }

    unsigned remaining = total;
    int write_err = 0;
    int cancelled = 0;
    while (remaining > 0) {
        uint32_t chunk_be;
        if (!read_all((char *)&chunk_be, sizeof(chunk_be))) {
            close_fd(fd);
            sys(unlinkat, dir, temp, 0, 0);
            close_fd(dir);
            return 2;
        }
        unsigned chunk = __builtin_bswap32(chunk_be);
        if (chunk == 0) {
            cancelled = 1;
            break;
        }
        if (chunk > STREAM_CHUNK_CAP || chunk > remaining || !read_all(output, chunk)) {
            close_fd(fd);
            sys(unlinkat, dir, temp, 0, 0);
            close_fd(dir);
            return 2;
        }
        if (!write_err) {
            int wrc = write_all(fd, output, chunk);
            if (wrc) write_err = wrc;
        }
        remaining -= chunk;
    }

    if (cancelled) {
        close_fd(fd);
        sys(unlinkat, dir, temp, 0, 0);
        close_fd(dir);
        used = 0;
        append("Stream cancelled");
        return respond(1) ? 0 : 1;
    }

    struct stat staged;
    int close_rc = 0;
    if (!write_err) {
        write_err = sys(fstat, fd, &staged, 0, 0);
        if (!write_err && (check_regular(&staged) || staged.st_size != (long)total))
            write_err = -ESTALE;
    }
    close_rc = sys(close, fd, 0, 0, 0);
    if (!write_err) write_err = close_rc;

    if (!write_err) {
        int lk = sys(flock, root_fd, LOCK_SH, 0, 0);
        if (lk < 0) write_err = lk;
        else {
            write_err = sys5(renameat2, dir, temp, dir, leaf, RENAME_NOREPLACE);
            if (sys(flock, root_fd, LOCK_UN, 0, 0) < 0) {
                if (write_err) sys(unlinkat, dir, temp, 0, 0);
                close_fd(dir);
                return 1;
            }
        }
    }
    if (write_err) {
        sys(unlinkat, dir, temp, 0, 0);
        close_fd(dir);
        return respond(stream_error(write_err)) ? 0 : 1;
    }
    close_fd(dir);
    return respond_bytes(0, output, 0) ? 0 : 1;
}
