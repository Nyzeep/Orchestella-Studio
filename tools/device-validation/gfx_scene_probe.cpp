// SPDX-License-Identifier: GPL-3.0-or-later
// Device-only test of the shipping compositor. Synthetic AHB producers use the
// daemon wire format. Only the test consumer reads pixels, never the presenter.
#include "host_compositor.h"
#include <media/NdkImageReader.h>
#include <sys/un.h>
#include <algorithm>
#include <chrono>
#include <cstdio>
#include <memory>
#include <stdexcept>

namespace {
using namespace orchestella;
constexpr int kWidth = 384, kHeight = 240;
constexpr int kRepaint = 0x10000;
constexpr uint64_t kRedId = (uint64_t{31} << 32) | 1;
constexpr uint64_t kBlueId = (uint64_t{31} << 32) | 2;
struct Color { uint8_t r, g, b, a; };
constexpr Color red{255, 0, 0, 255}, green{0, 255, 0, 255}, blue{0, 0, 255, 255};
constexpr Color black{0, 0, 0, 255}, purple{128, 0, 128, 255}, teal{0, 128, 128, 255};

void check(bool ok, const char* reason) {
    if (!ok) throw std::runtime_error(reason);
}

struct Scene {
    char dir[64] = "/data/local/tmp/orch-scene-XXXXXX";
    int fd = -1;
    AImageReader* reader = nullptr;
    NativeGlesPresenter base;
    HostCompositor compositor;
    int pixelChecks = 0;

    ~Scene() {
        if (fd >= 0) close(fd);
        compositor.stopSocket();
        compositor.onSharedGlContextLost();
        base.release();
        if (reader) AImageReader_delete(reader);
        rmdir(dir);
    }

    void start() {
        check(AImageReader_new(kWidth, kHeight, AIMAGE_FORMAT_RGBA_8888, 3, &reader) == AMEDIA_OK,
              "image_reader");
        ANativeWindow* window = nullptr;
        check(AImageReader_getWindow(reader, &window) == AMEDIA_OK, "window");
        ANativeWindow_acquire(window); // presenter consumes this reference
        check(base.onSurfaceCreated(window), "egl_surface");
        base.onSurfaceChanged(kWidth, kHeight);
        base.setDeferSwap(true);
        std::vector<Color> pixels(128 * 72, green);
        check(base.presentRgba(reinterpret_cast<uint8_t*>(pixels.data()), 128, 72, 128 * 4,
                               32, 30, 320, 180, kWidth, kHeight), "base_texture");

        check(mkdtemp(dir) != nullptr, "socket_directory");
        const std::string path = std::string(dir) + "/c.sock";
        std::string token(VKREM_TOKEN_HEX_LEN, '0');
        for (char& c : token) {
            const unsigned nibble = arc4random_uniform(16);
            c = static_cast<char>(nibble < 10 ? '0' + nibble : 'a' + nibble - 10);
        }
        check(compositor.startSocket(path, token), "listen");
        sockaddr_un addr{};
        addr.sun_family = AF_UNIX;
        memcpy(addr.sun_path, path.c_str(), path.size() + 1);
        addr.sun_path[0] = '\0';
        const auto addrLen = offsetof(sockaddr_un, sun_path) + path.size() + 1;
        fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        timeval timeout{3, 0};
        check(fd >= 0 && setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) == 0 &&
              connect(fd, reinterpret_cast<sockaddr*>(&addr), addrLen) == 0, "connect");
        uint32_t ack = 0;
        check(send(fd, token.data(), token.size(), MSG_NOSIGNAL) == ssize_t(token.size()) &&
              recv(fd, &ack, sizeof(ack), MSG_WAITALL) == sizeof(ack) && ack == VKREM_COMP_MAGIC, "auth");
    }

    void publish(uint64_t id, Color color) {
        AHardwareBuffer_Desc desc{};
        desc.width = desc.height = 64;
        desc.layers = 1;
        desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        desc.usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
        AHardwareBuffer* buffer = nullptr;
        check(AHardwareBuffer_allocate(&desc, &buffer) == 0, "allocate");
        std::unique_ptr<AHardwareBuffer, decltype(&AHardwareBuffer_release)> holder(buffer, AHardwareBuffer_release);
        AHardwareBuffer_describe(buffer, &desc);
        void* data = nullptr;
        check(AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &data) == 0,
              "fill_lock");
        for (unsigned y = 0; y < desc.height; ++y) {
            std::fill_n(static_cast<Color*>(data) + y * desc.stride, desc.width, color);
        }
        check(AHardwareBuffer_unlock(buffer, nullptr) == 0, "fill_unlock");
        VkCompFrameMsg msg{};
        msg.magic = VKREM_COMP_MAGIC;
        msg.version = VKREM_COMP_PROTO_VERSION;
        msg.surface_id = id;
        msg.generation = 1;
        msg.width = desc.width;
        msg.height = desc.height;
        msg.stride = desc.stride;
        msg.format = desc.format;
        msg.flags = VKREM_COMP_FRAME_FLAG_OPAQUE;
        msg.alpha_milli = 1000;
        msg.ahb_sent = 1;
        check(send(fd, &msg, sizeof(msg), MSG_NOSIGNAL) == sizeof(msg) &&
              AHardwareBuffer_sendHandleToUnixSocket(buffer, fd) == 0, "send_ahb");
    }

    void awaitActive(int count) {
        for (int i = 0; i < 1000; ++i) {
            if (compositor.getStats().activeLayers == count) return;
            usleep(1000);
        }
        throw std::runtime_error("active_layers");
    }

    // Read one complete queued output, respecting the device's gralloc stride.
    struct Sample { int x, y; Color expected; };
    void draw(const char* phase, int expectedResult, std::initializer_list<Sample> samples) {
        int result = compositor.renderCompositeFrame(&base, kWidth, kHeight);
        if (result != expectedResult) {
            fprintf(stderr, "%s result=%d expected=%d\n", phase, result, expectedResult);
            throw std::runtime_error("draw_count");
        }
        AImage* image = nullptr;
        for (int i = 0; i < 1000; ++i) {
            auto status = AImageReader_acquireNextImage(reader, &image);
            if (status == AMEDIA_OK) break;
            check(status == AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE, "acquire");
            usleep(1000);
        }
        check(image != nullptr, "image_timeout");
        std::unique_ptr<AImage, decltype(&AImage_delete)> owner(image, AImage_delete);
        if (samples.size() == 0) return;
        AHardwareBuffer* buffer = nullptr;
        check(AImage_getHardwareBuffer(image, &buffer) == AMEDIA_OK, "output_ahb");
        AHardwareBuffer_Desc desc{};
        AHardwareBuffer_describe(buffer, &desc);
        check(desc.width == kWidth && desc.height == kHeight &&
              desc.format == AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM, "output_format");
        void* data = nullptr;
        check(AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, nullptr, &data) == 0,
              "output_lock");
        bool matched = true;
        for (auto [x, y, expected] : samples) {
            auto actual = static_cast<Color*>(data)[y * desc.stride + x];
            if (abs(actual.r - expected.r) > 4 || abs(actual.g - expected.g) > 4 ||
                abs(actual.b - expected.b) > 4) {
                fprintf(stderr, "%s pixel[%d,%d]=%u,%u,%u expected=%u,%u,%u\n", phase, x, y,
                        actual.r, actual.g, actual.b, expected.r, expected.g, expected.b);
                matched = false;
            }
            ++pixelChecks;
        }
        check(AHardwareBuffer_unlock(buffer, nullptr) == 0, "output_unlock");
        check(matched, "pixel_mismatch");
    }
};

void run() {
    Scene s;
    s.start();
    s.publish(kRedId, red);
    s.publish(kBlueId, blue);
    s.awaitActive(2);
    auto lower = SceneLayerMeta{kRedId, 1, 8, 12, 64, 48, 0, 0, 0, 0, 0, 1.f, true};
    auto upper = lower;
    upper.surfaceId = kBlueId;
    upper.zOrder = 2;
    s.compositor.applySceneLayers({upper, lower});
    s.draw("occluded", 1, {{92, 120, blue}, {232, 120, green}, {16, 120, black}});
    upper.x = 48;
    s.compositor.applySceneLayers({upper, lower});
    s.draw("move", 2, {{92, 120, red}, {172, 120, blue}, {252, 120, blue}, {332, 120, green}});
    upper.alpha = .5f;
    s.compositor.applySceneLayers({lower, upper});
    s.draw("alpha", kRepaint, {{172, 120, purple}, {252, 120, teal}});
    lower.zOrder = 3;
    s.compositor.applySceneLayers({lower, upper});
    s.draw("reorder", kRepaint, {{172, 120, red}, {252, 120, teal}});
    lower.x = -32;
    upper.visible = false;
    s.compositor.applySceneLayers({upper, lower});
    s.awaitActive(1);
    s.draw("clip", kRepaint, {{16, 120, black}, {52, 120, red}, {172, 120, green}, {252, 120, green}});
    s.compositor.applySceneLayers({});
    s.awaitActive(0);
    s.draw("empty", kRepaint, {{52, 120, green}, {172, 120, green}});
    s.compositor.clearSceneLayers();
    s.awaitActive(2);
    s.draw("auto_fit", kRepaint, {{172, 120, blue}});
    close(s.fd);
    s.fd = -1;
    s.awaitActive(0);
    s.draw("peer_closed", kRepaint, {{172, 120, green}, {16, 120, black}});
    auto stats = s.compositor.getStats();
    check(stats.compositeFrames == 2 && stats.ahbErrors == 0, "stats");
    printf("GFX_SCENE_OK layers=2 pixel_checks=%d new_frames=2 ahb_errors=0\n", s.pixelChecks);
}
} // namespace

int main() {
    try {
        run();
        return 0;
    } catch (const std::exception& error) {
        fprintf(stderr, "GFX_SCENE_FAILED reason=%s\n", error.what());
        return 1;
    }
}
