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
#include <android/sharedmem.h>
#include <jni.h>
#endif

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
#else
extern "C" bool render_sample(int x, int y, Word *output) { return render(x, y, output); }
extern "C" bool run_sample_client(int fd) { return Client(fd).run(); }
#endif
