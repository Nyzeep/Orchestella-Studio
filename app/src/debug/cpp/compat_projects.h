#pragma once
#include <linux/mman.h>
#include "compat_app.h"

// OCP1 uses the same name and body lengths as OCX1. The body starts with
// a one-byte count, then (parent u8, leaf length u8, size u32 BE, leaf,
// bytes) records. Parent 0 is the project, other indices refer to earlier
// directories. No path supplied by the phone is passed to a syscall.
#define PROJECT_COUNT 192
#define PROJECT_DEPTH 6
#define PROJECT_LEAF 255
#define PROJECT_DIR 0xffffffffu
#define PROJECT_CAP (1 + PROJECT_COUNT * (6 + PROJECT_LEAF) + PROJECT_BYTES)

struct ProjectEntry {
    char name[PROJECT_LEAF + 1];
    unsigned parent, depth, size;
    char *data;
    int dir;
    struct stat before;
};

// A session processes one request at a time. Keep the bounded table and
// payload out of the command/pipe buffers, which still have a 64 KiB limit.
static struct ProjectEntry tree[PROJECT_COUNT + 1];
static unsigned project_count, project_bytes;

// OCP1 is a private channel. ProjectRules enforces Unicode categories and
// canonical/caseless uniqueness before PUT and after GET. The freestanding
// broker also checks the encoding, separators and invisible control bytes
// before any name reaches *at(). OCX1 keeps its independent ASCII contract.
static int project_name(const char *name) {
    unsigned n = length(name);
    const unsigned char *s = (const unsigned char *)name;
    if (!n || n > PROJECT_LEAF || !compat_valid_text(s, n)) return 0;
    for (unsigned i = 0; i < n;) {
        unsigned c = s[i++];
        if (c < 0x80) {
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) continue;
            if (i == 1 || (c != '.' && c != '-' && c != '_')) return 0;
            if (c == '.' && (i == n || s[i] == '.')) return 0;
            continue;
        }
        unsigned more = c < 0xe0 ? 1 : c < 0xf0 ? 2 : 3;
        c &= 0x7f >> (more + 1);
        while (more--) c = (c << 6) | (s[i++] & 63);
        if (c <= 0xa0 || c == 0xad || (c >= 0x600 && c <= 0x605) ||
            c == 0x61c || c == 0x6dd || c == 0x70f || c == 0x890 || c == 0x891 ||
            c == 0x8e2 || c == 0x180e || (c >= 0x2000 && c <= 0x200f) ||
            (c >= 0x2028 && c <= 0x202f) || (c >= 0x2060 && c <= 0x206f) ||
            c == 0xfeff || (c >= 0xfff9 && c <= 0xfffb) || c == 0x110bd ||
            c == 0x110cd || (c >= 0x13430 && c <= 0x1343f) ||
            (c >= 0x1bca0 && c <= 0x1bca3) || (c >= 0x1d173 && c <= 0x1d17a) ||
            (c >= 0xe0000 && c <= 0xe007f)) return 0;
    }
    return 1;
}

static int same_leaf(const char *a, const char *b) {
    while (*a && fold(*a, 1) == fold(*b, 1)) ++a, ++b;
    return *a == *b;
}

static int add_entry(unsigned parent, const char *name, unsigned size, char *data) {
    if (parent > project_count || tree[parent].size != PROJECT_DIR) return -EINVAL;
    if (project_count == PROJECT_COUNT || tree[parent].depth == PROJECT_DEPTH) return -EFBIG;
    if (!project_name(name) && !equal(name, ".gitignore") && !equal(name, ".editorconfig"))
        return -EINVAL;
    for (unsigned i = 1; i <= project_count; ++i) {
        if (tree[i].parent == parent && same_leaf(tree[i].name, name)) return -EINVAL;
    }
    if (size != PROJECT_DIR) {
        if (size > PROJECT_EACH || size > PROJECT_BYTES - project_bytes) return -EFBIG;
        project_bytes += size;
    }
    struct ProjectEntry *entry = &tree[++project_count];
    unsigned n = length(name);
    for (unsigned i = 0; i <= n; ++i) entry->name[i] = name[i];
    entry->parent = parent;
    entry->depth = tree[parent].depth + 1;
    entry->size = size;
    entry->data = data;
    entry->dir = -1;
    return 0;
}

static int decode_project(char *project_packet, unsigned size) {
    if (!size) return -EINVAL;
    unsigned count = (unsigned char)project_packet[0], pos = 1;
    if (count > PROJECT_COUNT) return -EFBIG;
    for (unsigned i = 0; i < count; ++i) {
        if (size - pos < 6) return -EINVAL;
        unsigned parent = (unsigned char)project_packet[pos++];
        unsigned n = (unsigned char)project_packet[pos++];
        unsigned bytes = 0;
        for (int j = 0; j < 4; ++j) bytes = (bytes << 8) | (unsigned char)project_packet[pos++];
        if (!n || n > PROJECT_LEAF || n > size - pos) return -EINVAL;
        char leaf[PROJECT_LEAF + 1];
        for (unsigned j = 0; j < n; ++j) leaf[j] = project_packet[pos++];
        leaf[n] = 0;
        if (length(leaf) != n || (bytes != PROJECT_DIR && bytes > size - pos)) return -EINVAL;
        int rc = add_entry(parent, leaf, bytes, project_packet + pos);
        if (rc) return rc;
        if (bytes != PROJECT_DIR) pos += bytes;
    }
    return pos == size ? 0 : -EINVAL;
}

// A file can be replaced or linked between enumeration and open. Compare
// the pinned object with the no-follow lookup, then recheck the whole tree
// after reading. Do not export a partial snapshot on any discrepancy.
static int read_entry(int parent, const char *name, const struct stat *before) {
    int is_dir = S_ISDIR(before->st_mode);
    int flags = is_dir ? DIR_FLAGS : O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC;
    int fd = sys(openat, parent, name, flags, 0);
    if (fd < 0) return fd;
    struct ProjectEntry *entry = &tree[project_count];
    int rc = sys(fstat, fd, &entry->before, 0, 0);
    if (!rc && !unchanged(before, &entry->before)) rc = -ESTALE;
    if (!rc && is_dir) {
        entry->dir = fd;
        return 0;
    }
    if (!rc) rc = check_regular(&entry->before);
    unsigned pos = 0;
    while (!rc && pos < entry->size) {
        long n = read_some(fd, entry->data + pos, entry->size - pos);
        if (n <= 0) rc = -ESTALE;
        else pos += n;
    }
    char extra;
    if (!rc && read_some(fd, &extra, 1) != 0) rc = -ESTALE;
    close_fd(fd);
    return rc;
}

static int snapshot_project(int home, const char *root, char *project_packet, unsigned *reply_size) {
    int fd = sys(openat, home, root, DIR_FLAGS, 0);
    if (fd < 0) return fd;
    tree[0].dir = fd;
    int rc = sys(fstat, fd, &tree[0].before, 0, 0);
    if (rc) return rc;
    unsigned pos = 1;
    for (unsigned parent = 0; parent <= project_count; ++parent) {
        int dir = tree[parent].dir;
        if (dir < 0) continue;
        struct Directory d;
        d.pos = d.count = 0;
        const char *leaf;
        int n;
        while ((n = next_name(dir, &d, &leaf)) > 0) {
            if (n > PROJECT_LEAF) return -EINVAL;
            struct stat st;
            rc = sys(newfstatat, dir, leaf, &st, AT_SYMLINK_NOFOLLOW);
            if (rc) return rc;
            unsigned size = PROJECT_DIR;
            if (!S_ISDIR(st.st_mode)) {
                rc = check_regular(&st);
                if (rc) return rc;
                if (st.st_size < 0 || (unsigned long)st.st_size > PROJECT_EACH) return -EFBIG;
                size = (unsigned)st.st_size;
            }
            unsigned bytes = size == PROJECT_DIR ? 0 : size;
            if (PROJECT_CAP - pos < 6u + n + bytes) return -EFBIG;
            rc = add_entry(parent, leaf, size, project_packet + pos + 6 + n);
            if (rc) return rc;
            project_packet[pos++] = (char)parent;
            project_packet[pos++] = (char)n;
            for (int shift = 24; shift >= 0; shift -= 8) project_packet[pos++] = (char)(size >> shift);
            for (int j = 0; j < n; ++j) project_packet[pos++] = leaf[j];
            rc = read_entry(dir, leaf, &st);
            if (rc) return rc;
            pos += bytes;
        }
        if (n < 0) return n;
    }
    for (int i = (int)project_count; i >= 0; --i) {
        struct ProjectEntry *entry = &tree[i];
        struct stat after;
        int parent = i ? tree[entry->parent].dir : home;
        rc = sys(newfstatat, parent, i ? entry->name : root, &after, AT_SYMLINK_NOFOLLOW);
        if (rc || !unchanged(&entry->before, &after)) return -ESTALE;
    }
    project_packet[0] = (char)project_count;
    *reply_size = pos;
    return 0;
}

// Stage a sibling of /home under the read-only VFS root. A terminal
// cannot modify it, and a crash never exposes an unfinished /home project.
static int publish_project(int home, const char *root) {
    static unsigned serial;
    char temp[64] = ".project-";
    unsigned prefix = 9 + decimal(temp + 9, sys(getpid, 0, 0, 0, 0));
    temp[prefix++] = '-';
    int rc = -EEXIST;
    for (int i = 0; i < 16 && rc == -EEXIST; ++i) {
        temp[prefix + decimal(temp + prefix, ++serial)] = 0;
        rc = sys(mkdirat, root_fd, temp, 0700, 0);
    }
    if (rc) return rc;
    int stage = sys(openat, root_fd, temp, DIR_FLAGS, 0);
    if (stage < 0) rc = stage;
    tree[0].dir = stage;
    unsigned created = 0;
    for (unsigned i = 1; !rc && i <= project_count; ++i) {
        struct ProjectEntry *entry = &tree[i];
        int parent = tree[entry->parent].dir;
        if (entry->size == PROJECT_DIR) {
            rc = sys(mkdirat, parent, entry->name, 0700, 0);
            if (rc) break;
            created = i;
            entry->dir = sys(openat, parent, entry->name, DIR_FLAGS, 0);
            if (entry->dir < 0) rc = entry->dir;
        } else {
            int fd = sys(openat, parent, entry->name,
                         O_CREAT | O_EXCL | O_WRONLY | O_NOFOLLOW | O_CLOEXEC, 0600);
            if (fd < 0) { rc = fd; break; }
            created = i;
            rc = write_all(fd, entry->data, entry->size);
            if (!rc) rc = sys(fstat, fd, &entry->before, 0, 0);
            if (!rc && (check_regular(&entry->before) || entry->before.st_size != entry->size))
                rc = -ESTALE;
            int closed = sys(close, fd, 0, 0, 0);
            if (!rc) rc = closed;
        }
    }
    // Recheck the source of the rename and all pinned parents, even if
    // the destination was absent when we enumerated /home.
    for (int i = (int)created; !rc && i >= 0; --i) {
        struct ProjectEntry *entry = &tree[i];
        struct stat named;
        if (entry->dir >= 0) rc = sys(fstat, entry->dir, &entry->before, 0, 0);
        int parent = i ? tree[entry->parent].dir : root_fd;
        if (!rc) rc = sys(newfstatat, parent, i ? entry->name : temp, &named, AT_SYMLINK_NOFOLLOW);
        if (!rc && !unchanged(&entry->before, &named)) rc = -ESTALE;
    }
    if (!rc) rc = sys5(renameat2, root_fd, temp, home, root, RENAME_NOREPLACE);
    if (rc) {
        // Remove only the entries exclusively created by this request.
        while (created) {
            struct ProjectEntry *entry = &tree[created--];
            int flags = entry->size == PROJECT_DIR ? AT_REMOVEDIR : 0;
            sys(unlinkat, tree[entry->parent].dir, entry->name, flags, 0);
        }
        sys(unlinkat, root_fd, temp, AT_REMOVEDIR, 0);
    }
    return rc;
}

// The app checks Unicode aliases in a bounded, NUL-delimited root listing.
// Never wait on the pipe with a lock held. Compare the exact same listing
// again under the project lock before opening any root or publishing a tree.
static int project_roots(int home, const char *name, int snapshot, int approved) {
    struct Directory d;
    d.pos = d.count = 0;
    unsigned pos = 0;
    int n;
    const char *other;
    while ((n = next_name(home, &d, &other)) > 0) {
        if (name && same_leaf(other, name) && (!snapshot || !equal(other, name))) return -EEXIST;
        if ((unsigned)n > PROJECT_LEAF || pos + n + 1 > sizeof(output)) return -EFBIG;
        if (name && approved < 0 && !equal(other, name)) {
            // Unnegotiated OCP1 cannot disambiguate non-ASCII siblings.
            for (const char *p = other; *p; ++p) if ((unsigned char)*p >= 128) return -EINVAL;
            for (const char *p = name; *p; ++p) if ((unsigned char)*p >= 128) return -EINVAL;
        }
        for (int j = 0; j <= n; ++j, ++pos) {
            if (!name) output[pos] = other[j];
            else if (approved >= 0 && (pos >= (unsigned)approved || output[pos] != other[j])) return -ESTALE;
        }
    }
    if (n < 0) return n;
    if (!name) return (int)pos;
    return approved < 0 || (unsigned)approved == pos ? 0 : -ESTALE;
}

static int project_status(int rc) {
    switch (-rc) {
        case 0: return 0;
        case EINVAL: case EPERM: case ELOOP: case ENOTDIR: return 2;
        case ENOENT: return 3;
        case EEXIST: return 4;
        case EFBIG: return 5;
        case ESTALE: return 6;
        case ENOSPC: return 7;
        default: return 1;
    }
}

// Keep a single bounded, demand-paged frame per active transfer. No pages
// survive a request. Never wait for a pipe while holding the workspace lock.
static int project_request(void) {
    uint32_t fields[2];
    char name[PATH_CAP];
    if (!read_all((char *)fields, sizeof(fields))) return 2;
    unsigned n = __builtin_bswap32(fields[0]), size = __builtin_bswap32(fields[1]);
    int approved = -1;
    if (!n && !size) {
        int home = guest_open("/home", DIRECTORY);
        if (home < 0) return respond(project_status(home)) ? 0 : 1;
        approved = project_roots(home, NULL, 0, -1);
        close_fd(home);
        if (approved < 0) return respond(project_status(approved)) ? 0 : 1;
        if (!respond_bytes(0, output, (unsigned)approved) || !read_all((char *)fields, sizeof(fields))) return 2;
        n = __builtin_bswap32(fields[0]);
        size = __builtin_bswap32(fields[1]);
        if (!n && !size) return 0; // explicit cancellation, no trailing reply
    }
    int snapshot = size == READ_REQUEST;
    if (n >= PATH_CAP || (!snapshot && size > PROJECT_CAP) || !read_all(name, n)) return 2;
    name[n] = 0;
    if (!size) return respond(2) ? 0 : 1;
    unsigned capacity = snapshot ? PROJECT_CAP : size, reply_size = 0;
    long address = sys6(mmap, 0, capacity, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (address < 0) return 1;
    char *packet = (char *)address;
    if (!snapshot && !read_all(packet, size)) return 2; // partial frame ends the session
    project_count = project_bytes = 0;
    tree[0].depth = 0;
    tree[0].size = PROJECT_DIR;
    tree[0].dir = -1;
    int rc = length(name) != n || !project_name(name) ? -EINVAL : 0;
    if (!rc && !snapshot) rc = decode_project(packet, size);
    // Exclusive against other projects and against ordinary shared command,
    // editor and OCX1 operations from every other compat session.
    if (!rc) rc = sys(flock, root_fd, LOCK_EX, 0, 0);
    if (!rc) {
        int home = guest_open("/home", DIRECTORY);
        if (home < 0) rc = home;
        else {
            rc = project_roots(home, name, snapshot, approved);
            if (!rc) rc = snapshot ? snapshot_project(home, name, packet, &reply_size) : publish_project(home, name);
            close_fd(home);
        }
    }
    for (unsigned i = 0; i <= project_count; ++i)
        if (tree[i].dir >= 0) close_fd(tree[i].dir);
    if (sys(flock, root_fd, LOCK_UN, 0, 0) < 0) return 1;
    int sent = respond_bytes(project_status(rc), packet, rc ? 0 : reply_size);
    return sys(munmap, packet, capacity, 0, 0) || !sent ? 1 : 0;
}
