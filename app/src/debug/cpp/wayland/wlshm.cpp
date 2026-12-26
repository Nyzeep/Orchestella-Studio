// SPDX-License-Identifier: GPL-3.0-or-later
// A single trusted xdg_toplevel and a two-commit, single-window compositor.
// Wire format: https://wayland.freedesktop.org/docs/book/Protocol.html
// Interface/opcode sources: protocol/wayland.xml and stable/xdg-shell/xdg-shell.xml
// (v1 bindings only). No generated, linked or downloaded Wayland components.
#include <cerrno>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <initializer_list>
#include <memory>
#include <pthread.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#ifdef __ANDROID__
#include <android/bitmap.h>
#include <android/sharedmem.h>
#include <jni.h>
#endif
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <vector>

namespace {
using Word = uint32_t;
constexpr Word Width = 480, Height = 300, Pixels = Width * Height;
constexpr Word FrameBytes = Pixels * sizeof(Word), PoolBytes = 2 * FrameBytes;
constexpr Word LeftButton = 0x110, Argb8888 = 0;
constexpr Word HomeX = 322, HomeY = 82;

// The bundled client allocates consecutive IDs. The private server accepts
// just this object graph, at these versions and with these exact dimensions.
enum : Word {
    Display = 1, Registry, Discovery, Compositor, Shm, Wm, Surface, XdgSurface,
    Toplevel, ShmPool, Buffer0, Buffer1, Seat, SeatSync, Pointer, Callback0
};
enum : Word { Attach = 1, Damage = 2, Frame = 3, Commit = 6 };
constexpr Word AckConfigure = 4;

struct File {
    int fd = -1;
    File() = default;
    File(const File &) = delete;
    File &operator=(const File &) = delete;
    ~File() { if (fd >= 0) close(fd); }
};

struct Pool {
    void *data = MAP_FAILED;
    ~Pool() { if (data != MAP_FAILED) munmap(data, PoolBytes); }

    bool create(File &file) {
#ifdef __ANDROID__
        file.fd = ASharedMemory_create("Orchestella-wl-shm", PoolBytes);
        if (file.fd < 0) return false;
#else
        file.fd = memfd_create("wl-shm", MFD_CLOEXEC);
        if (file.fd < 0 || ftruncate(file.fd, PoolBytes)) return false;
#endif
        data = mmap(nullptr, PoolBytes, PROT_READ | PROT_WRITE, MAP_SHARED, file.fd, 0);
        if (data == MAP_FAILED) return false;
#ifdef __ANDROID__
        // The existing client mapping stays writable. New mappings are read-only.
        if (ASharedMemory_setProt(file.fd, PROT_READ)) return false;
#endif
        return true;
    }

    bool import(int fd) {
        if (fd < 0) return false;
#ifdef __ANDROID__
        if (ASharedMemory_getSize(fd) != PoolBytes) return false;
#else
        struct stat info{};
        if (fstat(fd, &info) || info.st_size != PoolBytes) return false;
#endif
        data = mmap(nullptr, PoolBytes, PROT_READ, MAP_SHARED, fd, 0);
        return data != MAP_FAILED;
    }
};

// Native-endian words. Even large registry bursts are consumed one event at
// a time. No size, offset, object id or array length from the wire allocates memory.
struct Message {
    Word object, header, args[62];

    Message(Word id = 0, Word opcode = 0) : object(id), header(opcode | 8u << 16), args{} {}
    template<size_t N>
    Message(Word id, Word opcode, const Word (&values)[N])
        : object(id), header(opcode | Word(8 + sizeof(values)) << 16), args{} {
        static_assert(sizeof(values) <= sizeof(args));
        memcpy(args, values, sizeof(values));
    }
    bool is(Word id, Word opcode, Word count) const {
        return object == id && header == (opcode | (8 + count * 4) << 16);
    }
    bool matches(const Message &m) const {
        return object == m.object && header == m.header && !memcmp(args, m.args, (header >> 16) - 8);
    }
};
static_assert(sizeof(Message) == 256);

struct Global {
    Word id;
    const char *name;
    Word number;

    Message registry(bool bind) const {
        const Word length = strlen(name) + 1;
        const Word next = 2 + (length + 3) / 4;
        Message message(Registry, 0, {number, length}); // global / bind
        memcpy(&message.args[2], name, length);
        message.args[next] = 1;
        if (bind) message.args[next + 1] = id;
        message.header = (8 + 4 * (next + 1 + bind)) << 16;
        return message;
    }
    void discover(const Message &m) {
        if (m.object != Registry || (m.header & 0xffff) || m.args[1] != strlen(name) + 1) return;
        const Word next = 2 + (m.args[1] + 3) / 4;
        if (m.is(Registry, 0, next + 1) && !memcmp(m.args + 2, name, m.args[1]) && m.args[next]) {
            number = m.args[0];
        }
    }
};

struct Wire {
    int fd;
    File received;
    explicit Wire(int socket) : fd(socket) {}

    bool send(const Message &m, int descriptor = -1) const {
        iovec body{const_cast<Message *>(&m), m.header >> 16};
        alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))]{};
        msghdr msg{};
        msg.msg_iov = &body;
        msg.msg_iovlen = 1;
        if (descriptor >= 0) {
            msg.msg_control = control;
            msg.msg_controllen = sizeof(control);
            auto *c = CMSG_FIRSTHDR(&msg);
            c->cmsg_level = SOL_SOCKET;
            c->cmsg_type = SCM_RIGHTS;
            c->cmsg_len = CMSG_LEN(sizeof(int));
            memcpy(CMSG_DATA(c), &descriptor, sizeof(int));
        }
        // Tiny, bounded messages. A short write aborts this disposable session.
        ssize_t ret;
        do ret = sendmsg(fd, &msg, MSG_NOSIGNAL); while (ret < 0 && errno == EINTR);
        return ret == static_cast<ssize_t>(body.iov_len);
    }

    // Ancillary data can ride on any byte of a stream. One pool FD is the
    // entire budget; close every excess FD, including on a malformed message.
    bool read(void *buffer, size_t size) {
        auto *cursor = static_cast<char *>(buffer);
        while (size) {
            iovec body{cursor, size};
            alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))]{};
            msghdr msg{};
            msg.msg_iov = &body;
            msg.msg_iovlen = 1;
            msg.msg_control = control;
            msg.msg_controllen = sizeof(control);
            auto n = recvmsg(fd, &msg, MSG_CMSG_CLOEXEC);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return false;
            bool valid = !(msg.msg_flags & MSG_CTRUNC);
            for (auto *c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
                if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) {
                    valid = false;
                    continue;
                }
                for (size_t i = 0; CMSG_LEN(i + sizeof(int)) <= c->cmsg_len; i += sizeof(int)) {
                    int value;
                    memcpy(&value, CMSG_DATA(c) + i, sizeof(value));
                    if (received.fd < 0) received.fd = value;
                    else { close(value); valid = false; }
                }
            }
            if (!valid) return false;
            cursor += n;
            size -= n;
        }
        return true;
    }
    bool receive(Message &m) {
        if (!read(&m, 8)) return false;
        Word bytes = m.header >> 16;
        return bytes >= 8 && bytes <= sizeof(m) && !(bytes % 4) && read(m.args, bytes - 8);
    }
    bool expect(const Message &wanted) {
        Message actual;
        return receive(actual) && actual.matches(wanted);
    }
};

// The client owns its artwork. The compositor only sees a buffer and damage.
Word mix(Word a, Word b, float t) {
    Word color = 0xff000000;
    for (int shift : {0, 8, 16}) {
        color |= Word(((a >> shift) & 255) * (1 - t) + ((b >> shift) & 255) * t) << shift;
    }
    return color;
}

void paint(Word *pixels, int sunX, int sunY) {
    for (int x = 0; x < int(Width); ++x) {
        float far = 147 + 21 * sinf(x * .021f) + 5 * sinf(x * .074f);
        float near = 171 + 20 * sinf(x * .032f + 4) + 6 * sinf(x * .086f);
        int dx = x - sunX;
        for (int y = 0; y < int(Height); ++y) {
            int dy = y - sunY;
            int radius = dx * dx + dy * dy;
            Word seed = (Word(x) * 73856093u ^ Word(y) * 19349663u);
            Word color;
            if (y < 202) {
                color = y < 117 ? mix(0x101b43, 0x6963ae, y / 117.f)
                                : mix(0x6963ae, 0xffaa82, (y - 117) / 85.f);
                if (seed % 599 == 1) color = 0xffb1cff4;
                if (y > far) color = 0xff434577;
                if (y > near) color = 0xff1c2952;
            } else {
                color = mix(0x417493, 0x102047, (y - 202) / 98.f);
                int wave = int(13 * sinf(y * 2.7f)) + dx;
                if (wave * wave < 300 + 4 * (y - 202) && y % 4 == 0)
                    color = mix(color, 0xffc797, (300 - y) / 106.f);
            }
            if (radius < 5184) {
                float light = 1 - radius / 5184.f;
                color = mix(color, 0xffb574, light * light * .78f);
            }
            pixels[y * Width + x] = radius <= 400 ? 0xfffff6d5 : color;
        }
    }
}

struct Client {
    Wire wire;
    Global globals[4] = {{Compositor, "wl_compositor", 0}, {Shm, "wl_shm", 0},
                         {Wm, "xdg_wm_base", 0}, {Seat, "wl_seat", 0}};
    bool argb = false, hasPointer = false, entered = false, pressed = false, clicked = false;
    Word released = 0;
    int x = HomeX, y = HomeY;
    explicit Client(int fd) : wire(fd) {}

    bool position(Word sx, Word sy) {
        // Wayland fixed-point coordinates are signed 24.8 values. Negative
        // values also fail this unsigned bounds check before conversion.
        if (sx >= Width * 256 || sy >= Height * 256) return false;
        x = int(sx >> 8);
        y = int(sy >> 8);
        return true;
    }

    bool waitFor(Word target) {
        for (int i = 0; i < 256; ++i) {
            Message m;
            if (!wire.receive(m) || wire.received.fd >= 0) return false;
            if (m.object == Registry && target == Discovery) {
                for (auto &global : globals) global.discover(m);
            } else if (m.is(Shm, 0, 1)) {
                if (m.args[0] == Argb8888) argb = true;
            } else if (m.is(Wm, 0, 1)) {
                if (!wire.send({Wm, 3, {m.args[0]}})) return false; // pong
            } else if (m.object == Toplevel) {
                if ((m.header & 0xffff) || (m.header >> 16) < 20 ||
                    m.args[2] != (m.header >> 16) - 20) return false; // configure
            } else if (m.is(XdgSurface, 0, 1)) {
                if (!wire.send({XdgSurface, AckConfigure, {m.args[0]}})) return false;
                if (target == XdgSurface) return true;
            } else if (m.is(target, 0, 1)) {
                return true; // wl_callback.done
            } else if (m.is(Seat, 0, 1)) {
                hasPointer = (m.args[0] & 1) != 0;
            } else if (m.is(Pointer, 0, 4)) {
                if (m.args[1] != Surface || !position(m.args[2], m.args[3])) return false;
                entered = true;
            } else if (m.is(Pointer, 2, 3) && entered) { // wl_pointer.motion
                if (!position(m.args[1], m.args[2])) return false;
            } else if (m.is(Pointer, 3, 4) && entered && m.args[2] == LeftButton) {
                if (m.args[3] > 1 || pressed == (m.args[3] == 1)) return false;
                pressed = m.args[3] == 1;
                if (!pressed) clicked = true;
            } else if (m.is(Buffer0, 0, 0) || m.is(Buffer1, 0, 0)) {
                released |= 1u << (m.object - Buffer0);
            } else if (!m.is(Display, 1, 1)) { // delete_id
                return false;
            }
        }
        return false;
    }

    bool run() {
        if (!wire.send({Display, 1, {Registry}}) || !wire.send({Display, 0, {Discovery}}) ||
            !waitFor(Discovery)) return false;
        for (int i = 0; i < 3; ++i) {
            if (!globals[i].number || !wire.send(globals[i].registry(true))) return false;
        }
        if (!wire.send({Compositor, 0, {Surface}}) ||
            !wire.send({Wm, 2, {XdgSurface, Surface}}) ||
            !wire.send({XdgSurface, 1, {Toplevel}}) ||
            !wire.send({Surface, Commit}) || !waitFor(XdgSurface) || !argb) return false;

        File fd;
        Pool pool;
        if (!pool.create(fd) || !wire.send({Shm, 0, {ShmPool, PoolBytes}}, fd.fd)) return false;
        for (Word i : {0u, 1u}) {
            if (!wire.send({ShmPool, 0,
                    {Buffer0 + i, i * FrameBytes, Width, Height, Width * 4, Argb8888}})) return false;
        }
        // A headless compositor may not advertise a pointer or even a seat.
        Word next = Seat;
        if (globals[3].number) {
            if (!wire.send(globals[3].registry(true)) ||
                !wire.send({Display, 0, {SeatSync}}) || !waitFor(SeatSync)) return false;
            next = Pointer;
            if (hasPointer && !wire.send({Seat, 0, {next++}})) return false;
        }
        for (Word i : {0u, 1u}) {
            paint(static_cast<Word *>(pool.data) + i * Pixels, i ? x : -120, i ? y : -120);
            if (!wire.send({Surface, Attach, {Buffer0 + i, 0, 0}}) ||
                !wire.send({Surface, Damage, {0, 0, Width, Height}}) ||
                !wire.send({Surface, Frame, {next}}) ||
                !wire.send({Surface, Commit}) || !waitFor(next)) return false;
            ++next;
        }
        return true;
    }
};

Word millis() {
    timespec now{};
    clock_gettime(CLOCK_MONOTONIC, &now);
    return Word(now.tv_sec * 1000 + now.tv_nsec / 1000000);
}

struct Server {
    Wire wire;
    Word x, y;
    Word *output;
    bool success = false;

    bool done(Word callback) {
        return wire.send({callback, 0, {millis()}}) && wire.send({Display, 1, {callback}});
    }

    bool run() {
        const Global globals[] = {{Compositor, "wl_compositor", 21}, {Shm, "wl_shm", 29},
                                  {Wm, "xdg_wm_base", 46}, {Seat, "wl_seat", 57}};
        if (!wire.expect({Display, 1, {Registry}})) return false;
        for (const auto &global : globals) if (!wire.send(global.registry(false))) return false;
        if (!wire.expect({Display, 0, {Discovery}}) || !done(Discovery)) return false;
        for (int i = 0; i < 3; ++i) if (!wire.expect(globals[i].registry(true))) return false;
        constexpr Word serial = 1;
        if (!wire.send({Shm, 0, {Argb8888}}) || !wire.send({Shm, 0, {1}}) ||
            !wire.expect({Compositor, 0, {Surface}}) ||
            !wire.expect({Wm, 2, {XdgSurface, Surface}}) ||
            !wire.expect({XdgSurface, 1, {Toplevel}}) || !wire.expect({Surface, Commit}) ||
            !wire.send({Toplevel, 0, {Width, Height, 0}}) ||
            !wire.send({XdgSurface, 0, {serial}}) ||
            !wire.expect({XdgSurface, AckConfigure, {serial}})) return false;

        Pool pool;
        if (!wire.expect({Shm, 0, {ShmPool, PoolBytes}}) || !pool.import(wire.received.fd))
            return false;
        for (Word i : {0u, 1u}) {
            if (!wire.expect({ShmPool, 0,
                    {Buffer0 + i, i * FrameBytes, Width, Height, Width * 4, Argb8888}})) return false;
        }
        if (!wire.expect(globals[3].registry(true)) || !wire.send({Seat, 0, {1}}) ||
            !wire.expect({Display, 0, {SeatSync}}) || !done(SeatSync) ||
            !wire.expect({Seat, 0, {Pointer}})) return false;
        for (Word i : {0u, 1u}) {
            if (!wire.expect({Surface, Attach, {Buffer0 + i, 0, 0}}) ||
                !wire.expect({Surface, Damage, {0, 0, Width, Height}}) ||
                !wire.expect({Surface, Frame, {Callback0 + i}}) ||
                !wire.expect({Surface, Commit})) return false;
            auto *source = static_cast<const Word *>(pool.data) + i * Pixels;
            if (i && !memcmp(output, source, FrameBytes)) return false;
            memcpy(output, source, FrameBytes);
            if (!wire.send({Buffer0 + i, 0})) return false;
            if (!i && (!wire.send({Pointer, 0, {2, Surface, HomeX << 8, HomeY << 8}}) ||
                       !wire.send({Pointer, 3, {3, millis(), LeftButton, 1}}) ||
                       !wire.send({Pointer, 2, {millis(), x << 8, y << 8}}) ||
                       !wire.send({Pointer, 3, {4, millis(), LeftButton, 0}}))) return false;
            if (!done(Callback0 + i)) return false;
        }
        return true;
    }
};

bool render(int x, int y, Word *output) {
    if (x < 0 || x >= int(Width) || y < 0 || y >= int(Height) || !output) return false;
    int sockets[2];
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sockets)) return false;
    File a, b;
    a.fd = sockets[0];
    b.fd = sockets[1];
    timeval timeout{2, 0};
    for (int fd : sockets) {
        if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) ||
            setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout))) return false;
    }
    Client client(a.fd);
    Server server{Wire(b.fd), Word(x), Word(y), output};
    pthread_t thread;
    if (pthread_create(&thread, nullptr, [](void *arg) -> void * {
        auto *peer = static_cast<Server *>(arg);
        peer->success = peer->run();
        shutdown(peer->wire.fd, SHUT_RDWR);
        return nullptr;
    }, &server)) return false;
    bool complete = client.run();
    // The final callback can arrive just before the server sends delete_id.
    // Keep the receiving end open until the server has finished that write.
    shutdown(a.fd, complete ? SHUT_WR : SHUT_RDWR);
    pthread_join(thread, nullptr);
    return complete && server.success && client.clicked && client.released == 3;
}
} // namespace

namespace wlhost {
// Accept Android PackageManager nativeLibraryDir files (system:system 0755)
// while rejecting symlinks, group/world write bits, self-owned writable copies,
// and any path writable by the current process.
bool validLoaderPath(const char *path) {
    if (!path || path[0] != '/' || strlen(path) >= 512) return false;
    const char *leaf = strrchr(path, '/');
    if (!leaf || strcmp(leaf, "/liborchestella_musl.so")) return false;
    struct stat st{};
    if (lstat(path, &st) || !S_ISREG(st.st_mode)) return false;
    if (st.st_mode & 0022) return false;
    if (st.st_uid == geteuid() && (st.st_mode & 0200)) return false;
    if (access(path, W_OK) == 0 || access(path, R_OK | X_OK) != 0) return false;
    return true;
}
} // namespace wlhost

namespace wlhost {
#ifndef F_GET_SEALS
#define F_GET_SEALS 1034
#endif
#ifndef F_SEAL_SHRINK
#define F_SEAL_SHRINK 0x0002
#endif

enum : Word {
    ObjDisplay = 1, ObjRegistry = 2, ObjDiscovery = 3, ObjCompositor = 4, ObjShm = 5,
    ObjWm = 6, ObjSurface = 7, ObjXdgSurface = 8, ObjToplevel = 9, ObjShmPool = 10,
    ObjBuffer0 = 11, ObjBuffer1 = 12, ObjSeat = 13, ObjSeatSync = 14,
    ObjPointer = 15, ObjKeyboard = 16
};

enum : int {
    CloseFlagHadSession = 1 << 0,
    CloseFlagReaped = 1 << 1,
    CloseFlagSessionZeroed = 1 << 2,
    CloseFlagDrained = 1 << 3,
    CloseFlagForcedKill = 1 << 4,
    CloseFlagExitedBeforeReap = 1 << 5,
    CloseFlagProtocolError = 1 << 6,
    CloseFlagPeerClosed = 1 << 7,
};

struct ReapResult {
    bool reaped = true;
    int exitCode = -1;
    bool forcedKill = false;
    bool exitedBeforeReap = false;
};

struct CloseReceipt {
    int flags = 0;
    int exitCode = -1;
    int frameCount = 0;
};

struct HostSession {
    Wire wire;
    pid_t pid = -1;
    int wakeFd[2] = {-1, -1};
    File shm;
    void *pool = MAP_FAILED;
    bool argbSent = false;
    bool xdgConfigured = false;
    bool poolReady = false;
    bool hasPointer = false;
    bool hasKeyboard = false;
    bool pointerEntered = false;
    bool kbdEntered = false;
    bool buffers[2] = {false, false};
    Word pendingAttach = 0;
    bool hasDamage = false;
    Word pendingCb = 0;
    Word serial = 1;
    uint64_t token = 0;
    uint64_t generation = 0;
    int refs = 1;
    bool closing = false;
    bool reaped = true;
    bool forcedKill = false;
    bool exitedBeforeReap = false;
    int exitCode = -1;
    int frameCount = 0;
    // stepLock serializes writers. A close can finish before the UI dispatcher
    // consumes step's result, so carry the first fault with the native receipt.
    int stepFault = 0;
    pthread_mutex_t writeLock = PTHREAD_MUTEX_INITIALIZER;
    pthread_mutex_t stepLock = PTHREAD_MUTEX_INITIALIZER;
    pthread_mutex_t reapLock = PTHREAD_MUTEX_INITIALIZER;

    explicit HostSession(int fd) : wire(fd) {
        if (pipe2(wakeFd, O_CLOEXEC | O_NONBLOCK) != 0) {
            wakeFd[0] = -1;
            wakeFd[1] = -1;
        }
    }

    ~HostSession() {
        signalClose();
        reapChild();
        if (pool != MAP_FAILED) munmap(pool, PoolBytes);
        if (wire.fd >= 0) close(wire.fd);
        if (wakeFd[0] >= 0) close(wakeFd[0]);
        if (wakeFd[1] >= 0) close(wakeFd[1]);
        pthread_mutex_destroy(&reapLock);
        pthread_mutex_destroy(&stepLock);
        pthread_mutex_destroy(&writeLock);
    }

    static int decodeWaitStatus(int status) {
        if (WIFEXITED(status)) return WEXITSTATUS(status);
        if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
        return -1;
    }

    // Safe to call concurrently while step()/sendPointer()/sendKey() hold refs:
    // close(wire.fd) and close(wakeFd) only run in ~HostSession when refs == 0.
    void signalClose() {
        if (wakeFd[1] >= 0) {
            char byte = 1;
            ssize_t ignored;
            do { ignored = write(wakeFd[1], &byte, 1); } while (ignored < 0 && errno == EINTR);
            (void)ignored;
        }
        if (wire.fd >= 0) shutdown(wire.fd, SHUT_RDWR);
    }

    void checkAlreadyExited() {
        pthread_mutex_lock(&reapLock);
        if (pid > 0) {
            pid_t target = pid;
            int status = 0;
            pid_t r;
            do { r = waitpid(target, &status, WNOHANG); } while (r < 0 && errno == EINTR);
            if (r == target) {
                pid = -1;
                reaped = true;
                forcedKill = false;
                exitedBeforeReap = true;
                exitCode = decodeWaitStatus(status);
            } else if (r < 0 && errno == ECHILD) {
                pid = -1;
                reaped = true;
                forcedKill = false;
                exitedBeforeReap = true;
                exitCode = -1;
            }
        }
        pthread_mutex_unlock(&reapLock);
    }

    ReapResult reapChild() {
        pthread_mutex_lock(&reapLock);
        if (pid <= 0) {
            ReapResult cached{reaped, exitCode, forcedKill, exitedBeforeReap};
            pthread_mutex_unlock(&reapLock);
            return cached;
        }
        pid_t target = pid;
        int status = 0;
        pid_t r;
        do { r = waitpid(target, &status, WNOHANG); } while (r < 0 && errno == EINTR);
        if (r == target) {
            pid = -1;
            reaped = true;
            forcedKill = false;
            exitedBeforeReap = false;
            exitCode = decodeWaitStatus(status);
            pthread_mutex_unlock(&reapLock);
            return {reaped, exitCode, forcedKill, exitedBeforeReap};
        }
        if (r < 0 && errno == ECHILD) {
            pid = -1;
            reaped = true;
            forcedKill = false;
            exitedBeforeReap = false;
            exitCode = -1;
            pthread_mutex_unlock(&reapLock);
            return {reaped, exitCode, forcedKill, exitedBeforeReap};
        }
        kill(target, SIGTERM);
        for (int i = 0; i < 15; ++i) {
            do { r = waitpid(target, &status, WNOHANG); } while (r < 0 && errno == EINTR);
            if (r == target) {
                pid = -1;
                reaped = true;
                forcedKill = false;
                exitedBeforeReap = false;
                exitCode = decodeWaitStatus(status);
                pthread_mutex_unlock(&reapLock);
                return {reaped, exitCode, forcedKill, exitedBeforeReap};
            }
            if (r < 0 && errno == ECHILD) {
                pid = -1;
                reaped = true;
                forcedKill = false;
                exitedBeforeReap = false;
                exitCode = -1;
                pthread_mutex_unlock(&reapLock);
                return {reaped, exitCode, forcedKill, exitedBeforeReap};
            }
            timespec ts{0, 10000000};
            nanosleep(&ts, nullptr);
        }
        kill(target, SIGKILL);
        for (int i = 0; i < 50; ++i) {
            do { r = waitpid(target, &status, WNOHANG); } while (r < 0 && errno == EINTR);
            if (r == target) {
                pid = -1;
                reaped = true;
                forcedKill = true;
                exitedBeforeReap = false;
                exitCode = decodeWaitStatus(status);
                pthread_mutex_unlock(&reapLock);
                return {reaped, exitCode, forcedKill, exitedBeforeReap};
            }
            if (r < 0 && errno == ECHILD) {
                pid = -1;
                reaped = true;
                forcedKill = true;
                exitedBeforeReap = false;
                exitCode = -1;
                pthread_mutex_unlock(&reapLock);
                return {reaped, exitCode, forcedKill, exitedBeforeReap};
            }
            timespec ts{0, 10000000};
            nanosleep(&ts, nullptr);
        }
        reaped = false;
        forcedKill = true;
        exitedBeforeReap = false;
        exitCode = -1;
        pthread_mutex_unlock(&reapLock);
        return {false, -1, true, false};
    }

    bool sendLocked(const Message &m, int descriptor = -1) {
        pthread_mutex_lock(&writeLock);
        bool ok = wire.send(m, descriptor);
        pthread_mutex_unlock(&writeLock);
        return ok;
    }

    bool done(Word callback) {
        return sendLocked({callback, 0, {millis()}}) && sendLocked({ObjDisplay, 1, {callback}});
    }

    bool sendGlobals() {
        const Global globals[] = {
            {ObjCompositor, "wl_compositor", 21}, {ObjShm, "wl_shm", 29},
            {ObjWm, "xdg_wm_base", 46}, {ObjSeat, "wl_seat", 57}
        };
        for (const auto &g : globals) if (!sendLocked(g.registry(false))) return false;
        return true;
    }

    bool importPool() {
        int fd = wire.received.fd;
        if (fd < 0 || poolReady) return false;
        struct stat st{};
        if (fstat(fd, &st) || st.st_size != static_cast<off_t>(PoolBytes)) return false;
        int seals = fcntl(fd, F_GET_SEALS);
        if (seals < 0 || !(seals & F_SEAL_SHRINK)) return false;
        void *mapped = mmap(nullptr, PoolBytes, PROT_READ, MAP_SHARED, fd, 0);
        if (mapped == MAP_FAILED) return false;
        shm.fd = fd;
        wire.received.fd = -1;
        pool = mapped;
        poolReady = true;
        return true;
    }

    bool isClosing() const {
        return __atomic_load_n(&closing, __ATOMIC_ACQUIRE);
    }

    int finishStep(int result) {
        if (result < 0) {
            if (isClosing()) result = -1; // shutdown() also wakes a blocked receive/send.
            else if (!__atomic_load_n(&stepFault, __ATOMIC_RELAXED)) {
                __atomic_store_n(&stepFault, result == -2 ? CloseFlagProtocolError : CloseFlagPeerClosed,
                                 __ATOMIC_RELEASE);
            }
        }
        pthread_mutex_unlock(&stepLock);
        return result;
    }

    Word nextSerial() { return __atomic_fetch_add(&serial, 1u, __ATOMIC_RELAXED); }

    // Returns: 1 = frame copied, 0 = idle/timeout, -1 = clean exit/closing, -2 = error.
    template<typename CopyFn>
    int stepWithCopy(int timeoutMs, CopyFn &&copyFrame) {
        pthread_mutex_lock(&stepLock);
        if (isClosing()) {
            pthread_mutex_unlock(&stepLock);
            return -1;
        }
        pollfd pfds[2] = {
            {wire.fd, POLLIN, 0},
            {wakeFd[0], POLLIN, 0},
        };
        nfds_t nfds = wakeFd[0] >= 0 ? 2 : 1;
        int ready = poll(pfds, nfds, timeoutMs < 0 ? 0 : timeoutMs);
        if (isClosing()) {
            pthread_mutex_unlock(&stepLock);
            return -1;
        }
        if (ready < 0) {
            return finishStep(errno == EINTR ? 0 : -2);
        }
        if (ready == 0) {
            pthread_mutex_unlock(&stepLock);
            return 0;
        }
        if (nfds == 2 && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
            pthread_mutex_unlock(&stepLock);
            return -1;
        }
        if (pfds[0].revents & (POLLHUP | POLLERR | POLLNVAL)) {
            if (!(pfds[0].revents & POLLIN)) {
                return finishStep(-1);
            }
        }
        int result = 0;
        for (int iter = 0; iter < 64; ++iter) {
            if (isClosing()) { result = -1; break; }
            if (iter > 0) {
                pollfd check{wire.fd, POLLIN, 0};
                if (poll(&check, 1, 0) <= 0) { result = 0; break; }
            }
            Message m;
            if (!wire.receive(m)) { result = -1; break; }
            Word op = m.header & 0xffffu;
            bool isCreatePool = (m.object == ObjShm && op == 0 && (m.header >> 16) == 16);
            if (!isCreatePool && wire.received.fd >= 0) { result = -2; break; }
            if (m.object == ObjDisplay && op == 1 && (m.header >> 16) == 12) {
                if (!sendGlobals()) { result = -2; break; }
            } else if (m.object == ObjDisplay && op == 0 && (m.header >> 16) == 12) {
                Word cb = m.args[0];
                if (!done(cb)) { result = -2; break; }
            } else if (m.object == ObjRegistry && op == 0) {
                if (!argbSent && m.args[0] == 29) {
                    argbSent = true;
                    if (!sendLocked({ObjShm, 0, {Argb8888}}) || !sendLocked({ObjShm, 0, {1}})) {
                        result = -2; break;
                    }
                }
                if (m.args[0] == 57) {
                    if (!sendLocked({ObjSeat, 0, {3}})) { result = -2; break; } // pointer + keyboard
                }
            } else if (m.object == ObjCompositor && op == 0) {
                // create_surface
            } else if (m.object == ObjWm && op == 2) {
                // get_xdg_surface
            } else if (m.object == ObjWm && op == 3) {
                // pong
            } else if (m.object == ObjXdgSurface && op == 1) {
                // get_toplevel
            } else if (m.object == ObjXdgSurface && op == 4) {
                xdgConfigured = true;
            } else if (isCreatePool) {
                if (m.args[0] != ObjShmPool || m.args[1] != PoolBytes || !importPool()) {
                    result = -2; break;
                }
            } else if (m.object == ObjShmPool && op == 0 && (m.header >> 16) == 32) {
                Word id = m.args[0];
                if ((id == ObjBuffer0 || id == ObjBuffer1) && m.args[2] == Width &&
                    m.args[3] == Height && m.args[4] == Width * 4 && m.args[5] == Argb8888) {
                    buffers[id - ObjBuffer0] = true;
                } else { result = -2; break; }
            } else if (m.object == ObjSeat && op == 0 && (m.header >> 16) == 12 && m.args[0] == ObjPointer) {
                __atomic_store_n(&hasPointer, true, __ATOMIC_RELEASE);
            } else if (m.object == ObjSeat && op == 1 && (m.header >> 16) == 12 && m.args[0] == ObjKeyboard) {
                __atomic_store_n(&hasKeyboard, true, __ATOMIC_RELEASE);
            } else if (m.object == ObjSurface && op == Attach && (m.header >> 16) == 20) {
                pendingAttach = m.args[0];
            } else if (m.object == ObjSurface && op == Damage && (m.header >> 16) == 24) {
                hasDamage = true;
            } else if (m.object == ObjSurface && op == Frame && (m.header >> 16) == 12) {
                pendingCb = m.args[0];
            } else if (m.object == ObjSurface && op == Commit) {
                if (!xdgConfigured) {
                    if (!sendLocked({ObjToplevel, 0, {Width, Height, 0}}) ||
                        !sendLocked({ObjXdgSurface, 0, {nextSerial()}})) { result = -2; break; }
                } else if (poolReady && (pendingAttach == ObjBuffer0 || pendingAttach == ObjBuffer1) && hasDamage) {
                    int slot = int(pendingAttach - ObjBuffer0);
                    Word cb = pendingCb;
                    pendingAttach = 0;
                    hasDamage = false;
                    pendingCb = 0;
                    if (!buffers[slot]) { result = -2; break; }
                    auto *src = static_cast<const Word *>(pool) + size_t(slot) * Pixels;
                    if (!copyFrame(src)) { result = -2; break; }
                    __atomic_fetch_add(&frameCount, 1, __ATOMIC_RELEASE);
                    if (!sendLocked({ObjBuffer0 + Word(slot), 0})) { result = -2; break; }
                    if (cb && !done(cb)) { result = -2; break; }
                    result = 1;
                    break;
                }
            }
        }
        return finishStep(result);
    }

    bool sendPointer(int type, int x, int y, int button, int state) {
        pthread_mutex_lock(&writeLock);
        if (isClosing() || !__atomic_load_n(&hasPointer, __ATOMIC_ACQUIRE) ||
            x < 0 || x >= int(Width) || y < 0 || y >= int(Height)) {
            pthread_mutex_unlock(&writeLock);
            return false;
        }
        bool ok = false;
        if (type == 0) {
            if (!pointerEntered) {
                pointerEntered = true;
                ok = wire.send({ObjPointer, 0, {nextSerial(), ObjSurface, Word(x) << 8, Word(y) << 8}});
            } else {
                ok = wire.send({ObjPointer, 2, {millis(), Word(x) << 8, Word(y) << 8}});
            }
        } else if (type == 1) {
            bool enteredOk = true;
            if (!pointerEntered) {
                pointerEntered = true;
                enteredOk = wire.send({ObjPointer, 0, {nextSerial(), ObjSurface, Word(x) << 8, Word(y) << 8}});
            } else {
                enteredOk = wire.send({ObjPointer, 2, {millis(), Word(x) << 8, Word(y) << 8}});
            }
            ok = enteredOk && wire.send({ObjPointer, 3, {nextSerial(), millis(), Word(button), Word(state ? 1 : 0)}});
        }
        pthread_mutex_unlock(&writeLock);
        return ok;
    }

    bool sendKey(int keycode, int state) {
        pthread_mutex_lock(&writeLock);
        if (isClosing() || !__atomic_load_n(&hasKeyboard, __ATOMIC_ACQUIRE)) {
            pthread_mutex_unlock(&writeLock);
            return false;
        }
        bool ok = true;
        if (!kbdEntered) {
            kbdEntered = true;
            ok = wire.send({ObjKeyboard, 1, {nextSerial(), ObjSurface, 0}});
        }
        if (ok) ok = wire.send({ObjKeyboard, 3, {nextSerial(), millis(), Word(keycode), Word(state ? 1 : 0)}});
        pthread_mutex_unlock(&writeLock);
        return ok;
    }
};

pthread_mutex_t gLock = PTHREAD_MUTEX_INITIALIZER;
pthread_cond_t gCond = PTHREAD_COND_INITIALIZER;
HostSession *gSession = nullptr;
uint64_t gNextToken = 1;
uint64_t gFloorGeneration = 0;
uint64_t gAutoGeneration = 0;

uint64_t allocateGeneration() {
    pthread_mutex_lock(&gLock);
    uint64_t base = gAutoGeneration > gFloorGeneration ? gAutoGeneration : gFloorGeneration;
    uint64_t gen = base + 1;
    if (!gen) gen = 1;
    gAutoGeneration = gen;
    pthread_mutex_unlock(&gLock);
    return gen;
}

bool isGenerationStale(uint64_t generation) {
    pthread_mutex_lock(&gLock);
    bool stale = (generation == 0 || generation <= gFloorGeneration);
    pthread_mutex_unlock(&gLock);
    return stale;
}

HostSession *acquireSession(uint64_t token) {
    if (!token) return nullptr;
    pthread_mutex_lock(&gLock);
    HostSession *s = (gSession && !gSession->isClosing() && gSession->token == token) ? gSession : nullptr;
    if (s) ++s->refs;
    pthread_mutex_unlock(&gLock);
    return s;
}

void releaseSession(HostSession *s) {
    if (!s) return;
    bool destroy = false;
    pthread_mutex_lock(&gLock);
    int remaining = --s->refs;
    if (remaining == 0) {
        destroy = true;
    } else if (remaining == 1 && s->isClosing()) {
        pthread_cond_broadcast(&gCond);
    }
    pthread_mutex_unlock(&gLock);
    if (destroy) delete s;
}

CloseReceipt finishDetachedSession(HostSession *s) {
    CloseReceipt receipt{};
    receipt.flags |= CloseFlagHadSession;
    __atomic_store_n(&s->closing, true, __ATOMIC_RELEASE);
    s->checkAlreadyExited();
    s->signalClose();
    ReapResult rr = s->reapChild();
    if (rr.reaped) receipt.flags |= CloseFlagReaped;
    if (rr.forcedKill) receipt.flags |= CloseFlagForcedKill;
    if (rr.exitedBeforeReap) receipt.flags |= CloseFlagExitedBeforeReap;
    receipt.exitCode = rr.exitCode;

    timespec deadline{};
    clock_gettime(CLOCK_REALTIME, &deadline);
    deadline.tv_nsec += 500000000L;
    if (deadline.tv_nsec >= 1000000000L) {
        deadline.tv_sec += 1;
        deadline.tv_nsec -= 1000000000L;
    }
    pthread_mutex_lock(&gLock);
    while (s->refs > 1) {
        if (pthread_cond_timedwait(&gCond, &gLock, &deadline) == ETIMEDOUT) break;
    }
    if (s->refs == 1) receipt.flags |= CloseFlagDrained;
    receipt.flags |= __atomic_load_n(&s->stepFault, __ATOMIC_ACQUIRE);
    receipt.frameCount = __atomic_load_n(&s->frameCount, __ATOMIC_ACQUIRE);
    if (gSession == nullptr) receipt.flags |= CloseFlagSessionZeroed;
    pthread_mutex_unlock(&gLock);

    releaseSession(s);
    return receipt;
}

// Atomically verify monotonic generation ownership before touching gSession.
// A cancelled or superseded start arriving late (generation <= gFloorGeneration)
// tears down only its own detached session and never evicts a newer session.
uint64_t publishSession(HostSession *session, uint64_t generation) {
    if (!session) return 0;
    for (;;) {
        HostSession *previous = nullptr;
        pthread_mutex_lock(&gLock);
        if (generation == 0 || generation <= gFloorGeneration) {
            pthread_mutex_unlock(&gLock);
            finishDetachedSession(session);
            return 0;
        }
        if (gSession) {
            previous = gSession;
            gSession = nullptr;
            __atomic_store_n(&previous->closing, true, __ATOMIC_RELEASE);
            pthread_mutex_unlock(&gLock);
            finishDetachedSession(previous);
            continue;
        }
        gFloorGeneration = generation;
        if (gAutoGeneration < generation) gAutoGeneration = generation;
        uint64_t token = gNextToken++;
        if (!token) token = gNextToken++;
        session->token = token;
        session->generation = generation;
        session->refs = 1;
        session->reaped = (session->pid <= 0);
        gSession = session;
        pthread_mutex_unlock(&gLock);
        return token;
    }
}

CloseReceipt invalidateGeneration(uint64_t generation) {
    HostSession *toClose = nullptr;
    bool zeroed = false;
    pthread_mutex_lock(&gLock);
    if (generation > gFloorGeneration) {
        gFloorGeneration = generation;
        if (gAutoGeneration < generation) gAutoGeneration = generation;
    }
    // The floor blocks late publication, it does not transfer ownership of a
    // different client's wait status to a retry or a host-only preview.
    if (gSession && gSession->generation == generation) {
        toClose = gSession;
        gSession = nullptr;
        __atomic_store_n(&toClose->closing, true, __ATOMIC_RELEASE);
    }
    zeroed = (gSession == nullptr);
    pthread_mutex_unlock(&gLock);
    if (!toClose) {
        CloseReceipt receipt{};
        if (zeroed) receipt.flags |= CloseFlagSessionZeroed;
        return receipt;
    }
    return finishDetachedSession(toClose);
}

CloseReceipt closeSessionByToken(uint64_t token) {
    HostSession *s = nullptr;
    bool zeroed = false;
    pthread_mutex_lock(&gLock);
    if (token && gSession && gSession->token == token) {
        s = gSession;
        gSession = nullptr;
        __atomic_store_n(&s->closing, true, __ATOMIC_RELEASE);
    }
    zeroed = (gSession == nullptr);
    pthread_mutex_unlock(&gLock);
    if (!s) {
        CloseReceipt receipt{};
        if (zeroed) receipt.flags |= CloseFlagSessionZeroed;
        return receipt;
    }
    return finishDetachedSession(s);
}

bool hasActiveSession() {
    pthread_mutex_lock(&gLock);
    bool active = (gSession != nullptr);
    pthread_mutex_unlock(&gLock);
    return active;
}

uint64_t activeGeneration() {
    pthread_mutex_lock(&gLock);
    uint64_t gen = gSession ? gSession->generation : 0;
    pthread_mutex_unlock(&gLock);
    return gen;
}

} // namespace wlhost

#ifdef __ANDROID__
extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_nyzeep_orchestella_compat_CompatWayland_renderNative(
        JNIEnv *env, jclass, jint x, jint y) {
    std::unique_ptr<Word, decltype(&std::free)> frame(
            static_cast<Word *>(std::malloc(FrameBytes)), &std::free);
    if (!render(x, y, frame.get())) return nullptr;
    jintArray pixels = env->NewIntArray(Pixels);
    if (env->ExceptionCheck() || !pixels) return nullptr;
    env->SetIntArrayRegion(pixels, 0, Pixels, reinterpret_cast<const jint *>(frame.get()));
    if (env->ExceptionCheck()) return nullptr;
    return pixels;
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_nyzeep_orchestella_compat_CompatWayland_startClientNative(
        JNIEnv *env, jclass, jstring jLoader, jobjectArray jArgs, jlong jGeneration) {
    if (!jLoader || jGeneration <= 0) return 0;
    const uint64_t generation = static_cast<uint64_t>(jGeneration);
    if (wlhost::isGenerationStale(generation)) return 0;
    const char *loader = env->GetStringUTFChars(jLoader, nullptr);
    if (!loader || !wlhost::validLoaderPath(loader)) {
        if (loader) env->ReleaseStringUTFChars(jLoader, loader);
        return 0;
    }
    std::vector<std::string> storage;
    storage.emplace_back(loader);
    storage.emplace_back("--wayland-client");
    storage.emplace_back("wlclient");
    storage.emplace_back("--");
    env->ReleaseStringUTFChars(jLoader, loader);

    if (jArgs) {
        jsize count = env->GetArrayLength(jArgs);
        if (count > 16) return 0;
        for (jsize i = 0; i < count; ++i) {
            auto jArg = static_cast<jstring>(env->GetObjectArrayElement(jArgs, i));
            if (!jArg) return 0;
            const char *s = env->GetStringUTFChars(jArg, nullptr);
            if (!s || strlen(s) > 32) {
                if (s) env->ReleaseStringUTFChars(jArg, s);
                env->DeleteLocalRef(jArg);
                return 0;
            }
            storage.emplace_back(s);
            env->ReleaseStringUTFChars(jArg, s);
            env->DeleteLocalRef(jArg);
        }
    }
    if (wlhost::isGenerationStale(generation)) return 0;

    int sockets[2];
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sockets)) return 0;
    pid_t pid = fork();
    if (pid < 0) {
        close(sockets[0]);
        close(sockets[1]);
        return 0;
    }
    if (pid == 0) {
        prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
        if (dup2(sockets[1], 3) < 0) _exit(126);
        int devnull = open("/dev/null", O_RDWR | O_CLOEXEC);
        if (devnull >= 0) {
            dup2(devnull, 0);
            dup2(devnull, 1);
            dup2(devnull, 2);
            if (devnull > 3) close(devnull);
        } else {
            close(0); close(1); close(2);
        }
        int maxFd = int(sysconf(_SC_OPEN_MAX));
        if (maxFd < 64 || maxFd > 4096) maxFd = 1024;
        for (int fd = 4; fd < maxFd; ++fd) close(fd);
        std::vector<char *> argv;
        argv.reserve(storage.size() + 1);
        for (auto &item : storage) argv.push_back(item.data());
        argv.push_back(nullptr);
        char *envp[] = {nullptr};
        execve(argv[0], argv.data(), envp);
        _exit(126);
    }
    close(sockets[1]);
    timeval tv{0, 500000};
    setsockopt(sockets[0], SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    setsockopt(sockets[0], SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    auto *session = new wlhost::HostSession(sockets[0]);
    session->pid = pid;
    return static_cast<jlong>(wlhost::publishSession(session, generation));
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_nyzeep_orchestella_compat_CompatWayland_stepClientNative(
        JNIEnv *env, jclass, jlong token, jobject bitmap, jint timeoutMs) {
    if (!token || !bitmap) return -2;
    wlhost::HostSession *s = wlhost::acquireSession(static_cast<uint64_t>(token));
    if (!s) return -1;
    int rc = s->stepWithCopy(timeoutMs, [&](const Word *src) {
        AndroidBitmapInfo info{};
        void *dst = nullptr;
        if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
            info.width != Width || info.height != Height ||
            info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
            AndroidBitmap_lockPixels(env, bitmap, &dst) != ANDROID_BITMAP_RESULT_SUCCESS) {
            return false;
        }
        auto *out = static_cast<Word *>(dst);
        // Wayland ARGB8888 (little-endian BGRA) -> Android RGBA_8888 (swap R/B in one pass).
        for (Word i = 0; i < Pixels; ++i) {
            Word p = src[i];
            out[i] = (p & 0xff00ff00u) | ((p & 0x00ff0000u) >> 16) | ((p & 0x000000ffu) << 16);
        }
        AndroidBitmap_unlockPixels(env, bitmap);
        return true;
    });
    wlhost::releaseSession(s);
    return rc;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_compat_CompatWayland_pointerClientNative(
        JNIEnv *, jclass, jlong token, jint type, jint x, jint y, jint button, jint state) {
    wlhost::HostSession *s = wlhost::acquireSession(static_cast<uint64_t>(token));
    if (!s) return JNI_FALSE;
    bool ok = s->sendPointer(type, x, y, button, state);
    wlhost::releaseSession(s);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_compat_CompatWayland_keyClientNative(
        JNIEnv *, jclass, jlong token, jint keycode, jint state) {
    wlhost::HostSession *s = wlhost::acquireSession(static_cast<uint64_t>(token));
    if (!s) return JNI_FALSE;
    bool ok = s->sendKey(keycode, state);
    wlhost::releaseSession(s);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_nyzeep_orchestella_compat_CompatWayland_closeClientNative(
        JNIEnv *env, jclass, jlong token) {
    wlhost::CloseReceipt receipt = wlhost::closeSessionByToken(static_cast<uint64_t>(token));
    jint values[3] = {receipt.flags, receipt.exitCode, receipt.frameCount};
    jintArray out = env->NewIntArray(3);
    if (env->ExceptionCheck() || !out) return nullptr;
    env->SetIntArrayRegion(out, 0, 3, values);
    return out;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_nyzeep_orchestella_compat_CompatWayland_invalidateGenerationNative(
        JNIEnv *env, jclass, jlong jGeneration) {
    if (jGeneration <= 0) return nullptr;
    wlhost::CloseReceipt receipt = wlhost::invalidateGeneration(static_cast<uint64_t>(jGeneration));
    jint values[3] = {receipt.flags, receipt.exitCode, receipt.frameCount};
    jintArray out = env->NewIntArray(3);
    if (env->ExceptionCheck() || !out) return nullptr;
    env->SetIntArrayRegion(out, 0, 3, values);
    return out;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_compat_CompatWayland_hasActiveSessionNative(
        JNIEnv *, jclass) {
    return wlhost::hasActiveSession() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_nyzeep_orchestella_compat_CompatWayland_activeGenerationNative(
        JNIEnv *, jclass) {
    return static_cast<jlong>(wlhost::activeGeneration());
}
#else
extern "C" bool render_sample(int x, int y, Word *output) { return render(x, y, output); }
extern "C" bool run_sample_client(int fd) { return Client(fd).run(); }
extern "C" bool validate_loader_path(const char *path) { return wlhost::validLoaderPath(path); }
extern "C" uint64_t host_alloc_generation() { return wlhost::allocateGeneration(); }
extern "C" uint64_t host_active_generation() { return wlhost::activeGeneration(); }

extern "C" uint64_t host_start_exec_gen_gate(
        const char *exe, char *const argv[], uint64_t generation,
        int ready_write_fd, int gate_read_fd, int *child_pid_out) {
    if (child_pid_out) *child_pid_out = -1;
    if (!exe || !argv || generation == 0 || wlhost::isGenerationStale(generation)) return 0;
    int sockets[2];
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sockets)) return 0;
    pid_t pid = fork();
    if (pid < 0) {
        close(sockets[0]);
        close(sockets[1]);
        return 0;
    }
    if (pid == 0) {
        prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
        if (ready_write_fd >= 0 && ready_write_fd != sockets[1]) close(ready_write_fd);
        if (gate_read_fd >= 0 && gate_read_fd != sockets[1]) close(gate_read_fd);
        if (dup2(sockets[1], 3) < 0) _exit(126);
        int devnull = open("/dev/null", O_RDWR | O_CLOEXEC);
        if (devnull >= 0) {
            dup2(devnull, 0);
            dup2(devnull, 1);
            dup2(devnull, 2);
            if (devnull > 3) close(devnull);
        }
        int maxFd = int(sysconf(_SC_OPEN_MAX));
        if (maxFd < 64 || maxFd > 4096) maxFd = 1024;
        for (int fd = 4; fd < maxFd; ++fd) close(fd);
        char *envp[] = {nullptr};
        execve(exe, argv, envp);
        _exit(126);
    }
    close(sockets[1]);
    timeval tv{0, 500000};
    setsockopt(sockets[0], SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    setsockopt(sockets[0], SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    auto *session = new wlhost::HostSession(sockets[0]);
    session->pid = pid;
    if (child_pid_out) *child_pid_out = int(pid);
    if (ready_write_fd >= 0) {
        char ready = 1;
        ssize_t ignored;
        do { ignored = write(ready_write_fd, &ready, 1); } while (ignored < 0 && errno == EINTR);
        (void)ignored;
    }
    if (gate_read_fd >= 0) {
        char go = 0;
        ssize_t ignored;
        do { ignored = read(gate_read_fd, &go, 1); } while (ignored < 0 && errno == EINTR);
        (void)ignored;
    }
    return wlhost::publishSession(session, generation);
}

extern "C" uint64_t host_start_exec_gen(
        const char *exe, char *const argv[], uint64_t generation, int *child_pid_out) {
    return host_start_exec_gen_gate(exe, argv, generation, -1, -1, child_pid_out);
}

extern "C" uint64_t host_start_exec(const char *exe, char *const argv[], int *child_pid_out) {
    return host_start_exec_gen(exe, argv, wlhost::allocateGeneration(), child_pid_out);
}

extern "C" int host_invalidate_generation(uint64_t generation, int *exit_code_out, int *frame_count_out) {
    wlhost::CloseReceipt r = wlhost::invalidateGeneration(generation);
    if (exit_code_out) *exit_code_out = r.exitCode;
    if (frame_count_out) *frame_count_out = r.frameCount;
    return r.flags;
}

extern "C" int host_step(uint64_t token, Word *out_pixels, int timeout_ms) {
    wlhost::HostSession *s = wlhost::acquireSession(token);
    if (!s) return -1;
    int rc = s->stepWithCopy(timeout_ms, [&](const Word *src) {
        if (!out_pixels) return false;
        memcpy(out_pixels, src, FrameBytes);
        return true;
    });
    wlhost::releaseSession(s);
    return rc;
}

extern "C" bool host_pointer(uint64_t token, int type, int x, int y, int button, int state) {
    wlhost::HostSession *s = wlhost::acquireSession(token);
    if (!s) return false;
    bool ok = s->sendPointer(type, x, y, button, state);
    wlhost::releaseSession(s);
    return ok;
}

extern "C" bool host_key(uint64_t token, int keycode, int state) {
    wlhost::HostSession *s = wlhost::acquireSession(token);
    if (!s) return false;
    bool ok = s->sendKey(keycode, state);
    wlhost::releaseSession(s);
    return ok;
}

extern "C" int host_close(uint64_t token, int *exit_code_out, int *frame_count_out) {
    wlhost::CloseReceipt r = wlhost::closeSessionByToken(token);
    if (exit_code_out) *exit_code_out = r.exitCode;
    if (frame_count_out) *frame_count_out = r.frameCount;
    return r.flags;
}

extern "C" bool host_has_active_session() {
    return wlhost::hasActiveSession();
}
#endif
