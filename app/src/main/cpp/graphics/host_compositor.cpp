/* SPDX-License-Identifier: GPL-3.0-or-later */
#include "host_compositor.h"

#include <android/log.h>
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstddef>
#include <cstring>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <unistd.h>

#define LOG_TAG "OrchestellaHostComp"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#ifndef EGL_SYNC_NATIVE_FENCE_ANDROID
#define EGL_SYNC_NATIVE_FENCE_ANDROID 0x3144
#endif
#ifndef EGL_SYNC_NATIVE_FENCE_FD_ANDROID
#define EGL_SYNC_NATIVE_FENCE_FD_ANDROID 0x3145
#endif
#ifndef EGL_NO_NATIVE_FENCE_FD_ANDROID
#define EGL_NO_NATIVE_FENCE_FD_ANDROID -1
#endif
#ifndef GL_TEXTURE_EXTERNAL_OES
#define GL_TEXTURE_EXTERNAL_OES 0x8D65
#endif

namespace orchestella {

namespace {

bool isHexToken64(const std::string& tok) {
    if (tok.size() != VKREM_TOKEN_HEX_LEN) return false;
    for (char c : tok) {
        bool ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
        if (!ok) return false;
    }
    return true;
}

bool ctEq64(const char* a, const char* b) {
    if (!a || !b) return false;
    volatile uint8_t diff = 0;
    for (size_t i = 0; i < VKREM_TOKEN_HEX_LEN; ++i) {
        diff |= static_cast<uint8_t>(static_cast<uint8_t>(a[i]) ^ static_cast<uint8_t>(b[i]));
    }
    return diff == 0;
}

bool recvExact(int fd, void* dst, size_t len) {
    auto* p = static_cast<uint8_t*>(dst);
    size_t got = 0;
    while (got < len) {
        ssize_t n = recv(fd, p + got, len - got, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        got += static_cast<size_t>(n);
    }
    return true;
}

bool sendExact(int fd, const void* src, size_t len) {
    const auto* p = static_cast<const uint8_t*>(src);
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = send(fd, p + sent, len - sent, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

bool recvSingleFdPacket(int fd, int* outFd) {
    *outFd = -1;
    uint8_t byteBuf = 0;
    struct iovec iov = { &byteBuf, 1 };
    alignas(struct cmsghdr) uint8_t ctrl[CMSG_SPACE(sizeof(int))];
    memset(ctrl, 0, sizeof(ctrl));
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = ctrl;
    msg.msg_controllen = sizeof(ctrl);

    ssize_t n = -1;
    do {
        n = recvmsg(fd, &msg, MSG_CMSG_CLOEXEC);
    } while (n < 0 && errno == EINTR);
    if (n != 1) return false;

    for (struct cmsghdr* cmsg = CMSG_FIRSTHDR(&msg); cmsg != nullptr; cmsg = CMSG_NXTHDR(&msg, cmsg)) {
        if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS) {
            size_t dataLen = cmsg->cmsg_len >= CMSG_LEN(0) ? (cmsg->cmsg_len - CMSG_LEN(0)) : 0;
            size_t fdCount = dataLen / sizeof(int);
            const int* fds = reinterpret_cast<const int*>(CMSG_DATA(cmsg));
            if (fdCount >= 1 && *outFd < 0) {
                *outFd = fds[0];
            }
            for (size_t i = (*outFd == fds[0]) ? 1 : 0; i < fdCount; ++i) {
                if (fds[i] >= 0) close(fds[i]);
            }
        }
    }
    return *outFd >= 0;
}

const char* const kOesVertex300 = R"glsl(#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vUv = aUv;
}
)glsl";

const char* const kOesFrag300 = R"glsl(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
in vec2 vUv;
out vec4 fragColor;
uniform samplerExternalOES uTex;
uniform int uBgra;
uniform float uAlpha;
uniform int uOpaque;
uniform int uPremult;
void main() {
    vec4 c = texture(uTex, vUv);
    if (uBgra != 0) {
        c = vec4(c.b, c.g, c.r, c.a);
    }
    float a = (uOpaque != 0) ? 1.0 : c.a;
    float outA = a * uAlpha;
    vec3 outRgb = (uPremult != 0) ? (c.rgb * uAlpha) : (c.rgb * outA);
    fragColor = vec4(outRgb, outA);
}
)glsl";

const char* const kOesVertex100 = R"glsl(#version 100
attribute vec2 aPos;
attribute vec2 aUv;
varying vec2 vUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vUv = aUv;
}
)glsl";

const char* const kOesFrag100 = R"glsl(#version 100
#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vUv;
uniform samplerExternalOES uTex;
uniform int uBgra;
uniform float uAlpha;
uniform int uOpaque;
uniform int uPremult;
void main() {
    vec4 c = texture2D(uTex, vUv);
    if (uBgra != 0) {
        c = vec4(c.b, c.g, c.r, c.a);
    }
    float a = (uOpaque != 0) ? 1.0 : c.a;
    float outA = a * uAlpha;
    vec3 outRgb = (uPremult != 0) ? (c.rgb * uAlpha) : (c.rgb * outA);
    gl_FragColor = vec4(outRgb, outA);
}
)glsl";

GLuint compileOesShader(GLenum type, const char* src) {
    GLuint s = glCreateShader(type);
    if (!s) return 0;
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        glDeleteShader(s);
        return 0;
    }
    return s;
}

GLuint linkOesProgram(const char* vsSrc, const char* fsSrc) {
    GLuint vs = compileOesShader(GL_VERTEX_SHADER, vsSrc);
    if (!vs) return 0;
    GLuint fs = compileOesShader(GL_FRAGMENT_SHADER, fsSrc);
    if (!fs) {
        glDeleteShader(vs);
        return 0;
    }
    GLuint p = glCreateProgram();
    if (!p) {
        glDeleteShader(vs);
        glDeleteShader(fs);
        return 0;
    }
    glAttachShader(p, vs);
    glAttachShader(p, fs);
    glBindAttribLocation(p, 0, "aPos");
    glBindAttribLocation(p, 1, "aUv");
    glLinkProgram(p);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint linked = 0;
    glGetProgramiv(p, GL_LINK_STATUS, &linked);
    if (!linked) {
        glDeleteProgram(p);
        return 0;
    }
    return p;
}

void computeEffectiveDstRect(const int32_t rawDst[4], uint32_t texW, uint32_t texH, int vw, int vh,
                             int32_t& dx, int32_t& dy, int32_t& dw, int32_t& dh) {
    dx = rawDst[0];
    dy = rawDst[1];
    dw = rawDst[2];
    dh = rawDst[3];
    if (dw <= 0 || dh <= 0) {
        // Aspect-fit into viewport
        float sx = static_cast<float>(vw) / static_cast<float>(texW ? texW : 1u);
        float sy = static_cast<float>(vh) / static_cast<float>(texH ? texH : 1u);
        float scale = std::min(sx, sy);
        dw = std::max(1, static_cast<int32_t>(static_cast<float>(texW) * scale));
        dh = std::max(1, static_cast<int32_t>(static_cast<float>(texH) * scale));
        dx = (vw - dw) / 2;
        dy = (vh - dh) / 2;
    }
}

void computeQuadVertices(const int32_t rawDst[4], const int32_t crop[4],
                         uint32_t texW, uint32_t texH, uint32_t transform,
                         int vw, int vh, float outVerts[16]) {
    int32_t dx = 0, dy = 0, dw = 0, dh = 0;
    computeEffectiveDstRect(rawDst, texW, texH, vw, vh, dx, dy, dw, dh);

    float x0 = (2.0f * static_cast<float>(dx) / static_cast<float>(vw)) - 1.0f;
    float x1 = (2.0f * (static_cast<float>(dx) + dw) / static_cast<float>(vw)) - 1.0f;
    float yTop = 1.0f - (2.0f * static_cast<float>(dy) / static_cast<float>(vh));
    float yBot = 1.0f - (2.0f * (static_cast<float>(dy) + dh) / static_cast<float>(vh));

    float tw = static_cast<float>(texW ? texW : 1u);
    float th = static_cast<float>(texH ? texH : 1u);
    float u0 = (crop[2] > 0) ? (static_cast<float>(crop[0]) / tw) : 0.0f;
    float v0 = (crop[3] > 0) ? (static_cast<float>(crop[1]) / th) : 0.0f;
    float u1 = (crop[2] > 0) ? ((static_cast<float>(crop[0]) + crop[2]) / tw) : 1.0f;
    float v1 = (crop[3] > 0) ? ((static_cast<float>(crop[1]) + crop[3]) / th) : 1.0f;
    u0 = std::max(0.0f, std::min(1.0f, u0));
    v0 = std::max(0.0f, std::min(1.0f, v0));
    u1 = std::max(0.0f, std::min(1.0f, u1));
    v1 = std::max(0.0f, std::min(1.0f, v1));

    // Apply Wayland transform (0=normal, 1=90, 2=180, 3=270, bit2=flipped)
    float uv[4][2] = {
        {u0, v0}, // Top-Left
        {u0, v1}, // Bottom-Left
        {u1, v0}, // Top-Right
        {u1, v1}, // Bottom-Right
    };
    if (transform & 4u) {
        std::swap(uv[0], uv[2]);
        std::swap(uv[1], uv[3]);
    }
    uint32_t rot = transform & 3u;
    if (rot == 1u) {
        float tmp[2] = {uv[0][0], uv[0][1]};
        uv[0][0] = uv[1][0]; uv[0][1] = uv[1][1];
        uv[1][0] = uv[3][0]; uv[1][1] = uv[3][1];
        uv[3][0] = uv[2][0]; uv[3][1] = uv[2][1];
        uv[2][0] = tmp[0];   uv[2][1] = tmp[1];
    } else if (rot == 2u) {
        std::swap(uv[0], uv[3]);
        std::swap(uv[1], uv[2]);
    } else if (rot == 3u) {
        float tmp[2] = {uv[0][0], uv[0][1]};
        uv[0][0] = uv[2][0]; uv[0][1] = uv[2][1];
        uv[2][0] = uv[3][0]; uv[2][1] = uv[3][1];
        uv[3][0] = uv[1][0]; uv[3][1] = uv[1][1];
        uv[1][0] = tmp[0];   uv[1][1] = tmp[1];
    }

    // Triangle strip: TL, BL, TR, BR
    const float quad[16] = {
        x0, yTop, uv[0][0], uv[0][1],
        x0, yBot, uv[1][0], uv[1][1],
        x1, yTop, uv[2][0], uv[2][1],
        x1, yBot, uv[3][0], uv[3][1],
    };
    memcpy(outVerts, quad, sizeof(quad));
}

} // namespace

HostCompositor::HostCompositor() {
    surfaces_.reserve(VKREM_COMP_MAX_SURFACES);
}

HostCompositor::~HostCompositor() {
    stopSocket();
    onSurfaceDestroyed();
    drainGcWithoutGl();
}

bool HostCompositor::startSocket(const std::string& socketPath, const std::string& expectedToken) {
    if (socketPath.empty() || socketPath.size() > 107u || !isHexToken64(expectedToken)) {
        LOGE("startSocket rejected invalid path length or token format");
        return false;
    }

    stopSocket();

    int pfd[2] = {-1, -1};
    if (pipe2(pfd, O_CLOEXEC | O_NONBLOCK) != 0) {
        LOGE("startSocket pipe2 failed errno=%d", errno);
        return false;
    }

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        close(pfd[0]);
        close(pfd[1]);
        return false;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path, socketPath.c_str(), socketPath.size());
    socklen_t addrLen = static_cast<socklen_t>(offsetof(struct sockaddr_un, sun_path) + socketPath.size() + 1u);

#if defined(ORCHESTELLA_GFX_SCENE_PROBE)
    // Android's shell domain cannot create filesystem sockets. Only the
    // standalone NDK test uses an abstract address. Peer checks stay identical.
    addr.sun_path[0] = '\0';
    if (bind(fd, reinterpret_cast<struct sockaddr*>(&addr), addrLen) != 0 ||
        listen(fd, 4) != 0) {
#else
    unlink(socketPath.c_str());
    if (bind(fd, reinterpret_cast<struct sockaddr*>(&addr), addrLen) != 0 ||
        chmod(socketPath.c_str(), 0600) != 0 ||
        listen(fd, 4) != 0) {
#endif
        LOGE("startSocket bind/chmod/listen failed errno=%d", errno);
        close(fd);
        unlink(socketPath.c_str());
        close(pfd[0]);
        close(pfd[1]);
        return false;
    }

    {
        std::lock_guard<std::mutex> lock(socketMutex_);
        listenFd_ = fd;
        clientFd_ = -1;
        wakeupPipe_[0] = pfd[0];
        wakeupPipe_[1] = pfd[1];
        socketPath_ = socketPath;
        expectedToken_ = expectedToken;
        socketRunning_.store(true);
    }

    {
        std::lock_guard<std::mutex> slock(sceneMutex_);
        stopWaiters_ = false;
    }
    socketThread_ = std::thread(&HostCompositor::socketThreadLoop, this);
    LOGI("HostCompositor socket server started");
    return true;
}

void HostCompositor::stopSocket() {
    socketRunning_.store(false);
    {
        std::lock_guard<std::mutex> slock(sceneMutex_);
        stopWaiters_ = true;
    }
    frameCv_.notify_all();
    {
        std::lock_guard<std::mutex> lock(socketMutex_);
        if (wakeupPipe_[1] >= 0) {
            uint8_t b = 1;
            ssize_t ignored = write(wakeupPipe_[1], &b, 1);
            (void)ignored;
        }
        if (clientFd_ >= 0) {
            shutdown(clientFd_, SHUT_RDWR);
        }
        if (listenFd_ >= 0) {
            shutdown(listenFd_, SHUT_RDWR);
        }
    }

    if (socketThread_.joinable()) {
        socketThread_.join();
    }

    std::lock_guard<std::mutex> lock(socketMutex_);
    closeClientLocked();
    if (listenFd_ >= 0) {
        close(listenFd_);
        listenFd_ = -1;
    }
    if (!socketPath_.empty()) {
        unlink(socketPath_.c_str());
        socketPath_.clear();
    }
    if (wakeupPipe_[0] >= 0) { close(wakeupPipe_[0]); wakeupPipe_[0] = -1; }
    if (wakeupPipe_[1] >= 0) { close(wakeupPipe_[1]); wakeupPipe_[1] = -1; }
    expectedToken_.clear();
}

bool sceneLayersEqual(const std::vector<SceneLayerMeta>& a, const std::vector<SceneLayerMeta>& b) {
    if (a.size() != b.size()) return false;
    for (size_t i = 0; i < a.size(); ++i) {
        if (a[i].surfaceId != b[i].surfaceId ||
            a[i].zOrder != b[i].zOrder ||
            a[i].x != b[i].x || a[i].y != b[i].y ||
            a[i].w != b[i].w || a[i].h != b[i].h ||
            a[i].cropX != b[i].cropX || a[i].cropY != b[i].cropY ||
            a[i].cropW != b[i].cropW || a[i].cropH != b[i].cropH ||
            a[i].transform != b[i].transform ||
            a[i].alpha != b[i].alpha ||
            a[i].visible != b[i].visible) {
            return false;
        }
    }
    return true;
}

float sanitizeAlpha(float alpha) {
    if (std::isnan(alpha)) return 0.0f;
    return std::max(0.0f, std::min(1.0f, alpha));
}

void HostCompositor::updateActiveLayersLocked() {
    int64_t active = 0;
    for (const auto& s : surfaces_) {
        if (!s.active) continue;
        if (hasSceneGraph_) {
            bool visibleInScene = false;
            for (const auto& m : sceneLayers_) {
                if (m.surfaceId == s.surfaceId && m.visible && m.alpha > 0.0f) {
                    visibleInScene = true;
                    break;
                }
            }
            if (!visibleInScene) continue;
        }
        active++;
    }
    activeLayers_.store(active, std::memory_order_release);
}

void HostCompositor::closeClientLocked() {
    if (clientFd_ >= 0) {
        close(clientFd_);
        clientFd_ = -1;
    }
    {
        std::lock_guard<std::mutex> slock(sceneMutex_);
        ++peerGeneration_;
        for (auto& surf : surfaces_) {
            for (auto& slot : surf.slots) {
                enqueueGcLocked(slot);
            }
            surf.active = false;
        }
        // LAYERS uses a separate connection which can publish before the
        // Vulkan producer authenticates. Only its owner or shutdown resets it.
        if (!socketRunning_.load()) {
            hasSceneGraph_ = false;
            sceneLayers_.clear();
        }
        incomingFrameSeq_++;
        activeLayers_.store(0, std::memory_order_release);
    }
    frameCv_.notify_all();
}

void HostCompositor::enqueueGcLocked(AhbSlot& slot) {
    if (slot.lastReadFd >= 0) {
        close(slot.lastReadFd);
        slot.lastReadFd = -1;
    }
    if (slot.acquireSyncFd >= 0) {
        close(slot.acquireSyncFd);
        slot.acquireSyncFd = -1;
    }
    if (slot.ahb != nullptr || slot.eglImage != EGL_NO_IMAGE_KHR || slot.oesTex != 0) {
        GcItem item;
        item.ahb = slot.ahb;
        item.eglImage = slot.eglImage;
        item.oesTex = slot.oesTex;
        item.createdCtx = slot.createdCtx;
        item.createdDpy = slot.createdDpy;
        gcQueue_.push_back(item);
        slot.ahb = nullptr;
        slot.eglImage = EGL_NO_IMAGE_KHR;
        slot.oesTex = 0;
        slot.createdCtx = EGL_NO_CONTEXT;
        slot.createdDpy = EGL_NO_DISPLAY;
    }
    slot.valid = false;
    slot.pendingAck = false;
}

void HostCompositor::drainGcOnGlThread(EGLDisplay dpy, EGLContext ctx) {
    std::vector<GcItem> items;
    {
        std::lock_guard<std::mutex> lock(sceneMutex_);
        if (gcQueue_.empty()) return;
        items.swap(gcQueue_);
    }
    for (auto& item : items) {
        if (item.oesTex != 0 && item.createdCtx == ctx) {
            glDeleteTextures(1, &item.oesTex);
        }
        if (item.eglImage != EGL_NO_IMAGE_KHR && pfnDestroyImageKHR_) {
            EGLDisplay imgDpy = (item.createdDpy != EGL_NO_DISPLAY) ? item.createdDpy : dpy;
            if (imgDpy != EGL_NO_DISPLAY) {
                pfnDestroyImageKHR_(imgDpy, item.eglImage);
            }
        }
        if (item.ahb != nullptr) {
            AHardwareBuffer_release(item.ahb);
        }
    }
}

void HostCompositor::drainGcWithoutGl() {
    std::vector<GcItem> items;
    {
        std::lock_guard<std::mutex> lock(sceneMutex_);
        for (auto& surf : surfaces_) {
            for (auto& slot : surf.slots) {
                enqueueGcLocked(slot);
            }
            surf.active = false;
        }
        activeLayers_.store(0, std::memory_order_release);
        items.swap(gcQueue_);
    }
    for (auto& item : items) {
        if (item.eglImage != EGL_NO_IMAGE_KHR && pfnDestroyImageKHR_ && item.createdDpy != EGL_NO_DISPLAY) {
            pfnDestroyImageKHR_(item.createdDpy, item.eglImage);
        }
        if (item.ahb != nullptr) {
            AHardwareBuffer_release(item.ahb);
        }
    }
}

void HostCompositor::socketThreadLoop() {
    while (socketRunning_.load()) {
        int lfd = -1;
        int cfd = -1;
        int wfd = -1;
        {
            std::lock_guard<std::mutex> lock(socketMutex_);
            lfd = listenFd_;
            cfd = clientFd_;
            wfd = wakeupPipe_[0];
        }
        if (lfd < 0 || wfd < 0) break;

        struct pollfd fds[3];
        nfds_t nfds = 0;
        fds[nfds++] = { wfd, POLLIN, 0 };
        fds[nfds++] = { lfd, POLLIN, 0 };
        if (cfd >= 0) {
            fds[nfds++] = { cfd, POLLIN, 0 };
        }

        int pr = poll(fds, nfds, 500);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (!socketRunning_.load()) break;

        if (fds[0].revents & POLLIN) {
            uint8_t drain[32];
            while (read(wfd, drain, sizeof(drain)) > 0) {}
            if (!socketRunning_.load()) break;
        }

        bool replacedClient = false;
        if (fds[1].revents & POLLIN) {
            int accepted = accept4(lfd, nullptr, nullptr, SOCK_CLOEXEC);
            if (accepted >= 0) {
                struct ucred cred;
                socklen_t clen = sizeof(cred);
                struct timeval tv = { 5, 0 };
                char tokenBuf[VKREM_TOKEN_HEX_LEN];
                bool authOk = false;
                if (getsockopt(accepted, SOL_SOCKET, SO_PEERCRED, &cred, &clen) == 0 &&
                    cred.uid == getuid() &&
                    setsockopt(accepted, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv)) == 0 &&
                    setsockopt(accepted, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv)) == 0 &&
                    recvExact(accepted, tokenBuf, sizeof(tokenBuf))) {
                    std::lock_guard<std::mutex> lock(socketMutex_);
                    authOk = expectedToken_.size() == VKREM_TOKEN_HEX_LEN &&
                             ctEq64(tokenBuf, expectedToken_.data());
                }
                if (authOk) {
                    struct timeval zeroTv = { 0, 0 };
                    setsockopt(accepted, SOL_SOCKET, SO_RCVTIMEO, &zeroTv, sizeof(zeroTv));
                    uint32_t ack = VKREM_COMP_MAGIC;
                    if (sendExact(accepted, &ack, sizeof(ack))) {
                        std::lock_guard<std::mutex> lock(socketMutex_);
                        closeClientLocked();
                        clientFd_ = accepted;
                        replacedClient = true;
                        LOGI("HostCompositor peer authenticated pid=%d", static_cast<int>(cred.pid));
                    } else {
                        close(accepted);
                    }
                } else {
                    LOGW("HostCompositor rejected peer auth");
                    close(accepted);
                }
            }
        }

        if (!replacedClient && cfd >= 0 && nfds == 3 && (fds[2].revents & (POLLIN | POLLHUP | POLLERR))) {
            if (!handleIncomingFrame(cfd)) {
                std::lock_guard<std::mutex> lock(socketMutex_);
                if (clientFd_ == cfd) {
                    closeClientLocked();
                }
            }
        }
    }
}

bool HostCompositor::handleIncomingFrame(int cfd) {
    const auto startT = std::chrono::steady_clock::now();
    VkCompFrameMsg msg;
    if (!recvExact(cfd, &msg, sizeof(msg))) {
        return false;
    }

    if (msg.magic != VKREM_COMP_MAGIC ||
        msg.version != VKREM_COMP_PROTO_VERSION ||
        msg.surface_id == 0) {
        ahbErrors_.fetch_add(1);
        return false;
    }

    if ((msg.flags & VKREM_COMP_FRAME_FLAG_DESTROY) != 0u) {
        if (msg.sync_fd_present != 0u || msg.ahb_sent != 0u) {
            ahbErrors_.fetch_add(1);
            return false;
        }
        bool removed = false;
        bool sceneShrank = false;
        {
            std::lock_guard<std::mutex> lock(sceneMutex_);
            for (auto& s : surfaces_) {
                if (s.active && s.surfaceId == msg.surface_id) {
                    for (auto& slot : s.slots) {
                        enqueueGcLocked(slot);
                    }
                    s.active = false;
                    s.surfaceId = 0;
                    s.latestSlot = 0;
                    removed = true;
                    break;
                }
            }
            size_t beforeLayers = sceneLayers_.size();
            sceneLayers_.erase(
                std::remove_if(sceneLayers_.begin(), sceneLayers_.end(),
                               [&](const SceneLayerMeta& m) { return m.surfaceId == msg.surface_id; }),
                sceneLayers_.end());
            sceneShrank = (sceneLayers_.size() < beforeLayers);
            if (removed || sceneShrank) {
                updateActiveLayersLocked();
                incomingFrameSeq_++;
            }
        }
        if (removed || sceneShrank) {
            frameCv_.notify_all();
        }
        return true;
    }

    if (msg.slot_idx >= VKREM_COMP_SLOTS_PER_SURFACE ||
        msg.width == 0 || msg.width > VKREM_COMP_MAX_EDGE ||
        msg.height == 0 || msg.height > VKREM_COMP_MAX_EDGE) {
        ahbErrors_.fetch_add(1);
        return false;
    }

    int incomingSyncFd = -1;
    if (msg.sync_fd_present) {
        if (!recvSingleFdPacket(cfd, &incomingSyncFd)) {
            ahbErrors_.fetch_add(1);
            return false;
        }
    }

    AHardwareBuffer* incomingAhb = nullptr;
    if (msg.ahb_sent) {
        if (AHardwareBuffer_recvHandleFromUnixSocket(cfd, &incomingAhb) != 0 || !incomingAhb) {
            if (incomingSyncFd >= 0) close(incomingSyncFd);
            ahbErrors_.fetch_add(1);
            return false;
        }
        AHardwareBuffer_Desc desc;
        AHardwareBuffer_describe(incomingAhb, &desc);
        if (desc.width != msg.width || desc.height != msg.height || desc.layers != 1 ||
            !(desc.usage & AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE)) {
            AHardwareBuffer_release(incomingAhb);
            if (incomingSyncFd >= 0) close(incomingSyncFd);
            ahbErrors_.fetch_add(1);
            return false;
        }
    }

    struct ImmediateRetire {
        bool valid = false;
        uint64_t peer = 0;
        uint64_t surfaceId = 0;
        uint32_t slotIdx = 0;
        uint64_t generation = 0;
        int fenceFd = -1;
    } immediateRetire;

    {
        std::lock_guard<std::mutex> lock(sceneMutex_);
        SurfaceSlotRing* ring = nullptr;
        bool isNewRing = false;
        for (auto& s : surfaces_) {
            if (s.active && s.surfaceId == msg.surface_id) {
                ring = &s;
                break;
            }
        }
        if (!ring) {
            for (auto& s : surfaces_) {
                if (!s.active) {
                    ring = &s;
                    break;
                }
            }
            if (!ring) {
                if (surfaces_.size() >= VKREM_COMP_MAX_SURFACES) {
                    if (incomingAhb) AHardwareBuffer_release(incomingAhb);
                    if (incomingSyncFd >= 0) close(incomingSyncFd);
                    ahbErrors_.fetch_add(1);
                    return true;
                }
                surfaces_.emplace_back();
                ring = &surfaces_.back();
            }
            ring->surfaceId = msg.surface_id;
            ring->active = true;
            ring->latestSlot = msg.slot_idx;
            updateActiveLayersLocked();
            isNewRing = true;
        }

        AhbSlot& slot = ring->slots[msg.slot_idx];
        if (slot.pendingAck && slot.generation == msg.generation) {
            if (incomingAhb) AHardwareBuffer_release(incomingAhb);
            if (incomingSyncFd >= 0) close(incomingSyncFd);
            ahbErrors_.fetch_add(1);
            return false;
        }
        if (msg.ahb_sent) {
            enqueueGcLocked(slot);
            slot.ahb = incomingAhb;
        } else if (!slot.ahb || slot.generation != msg.generation) {
            if (incomingSyncFd >= 0) close(incomingSyncFd);
            ahbErrors_.fetch_add(1);
            return true;
        } else {
            ahbCacheHits_.fetch_add(1);
        }

        if (slot.acquireSyncFd >= 0) {
            close(slot.acquireSyncFd);
        }
        slot.acquireSyncFd = incomingSyncFd;
        slot.generation = msg.generation;
        slot.width = msg.width;
        slot.height = msg.height;
        slot.stride = msg.stride;
        slot.format = msg.format;
        slot.flags = msg.flags;
        memcpy(slot.crop, msg.crop, sizeof(slot.crop));
        memcpy(slot.dst, msg.dst, sizeof(slot.dst));
        slot.zOrder = msg.z_order;
        slot.transform = msg.transform;
        slot.alphaMilli = msg.alpha_milli > 1000u ? 1000u : msg.alpha_milli;
        slot.valid = (slot.ahb != nullptr);
        slot.pendingAck = true;
        slot.fresh = true;
        if (!isNewRing && ring->latestSlot < VKREM_COMP_SLOTS_PER_SURFACE &&
            ring->latestSlot != msg.slot_idx) {
            AhbSlot& prev = ring->slots[ring->latestSlot];
            // If the previous latest slot was never picked up by GL (still fresh), retire it
            // immediately without waiting for the next eglSwapBuffers cycle.
            if (prev.pendingAck && prev.fresh) {
                immediateRetire.valid = true;
                immediateRetire.peer = peerGeneration_;
                immediateRetire.surfaceId = ring->surfaceId;
                immediateRetire.slotIdx = ring->latestSlot;
                immediateRetire.generation = prev.generation;
                immediateRetire.fenceFd = prev.acquireSyncFd >= 0 ? prev.acquireSyncFd : prev.lastReadFd;
                prev.acquireSyncFd = -1;
                prev.lastReadFd = -1;
                prev.pendingAck = false;
                prev.valid = false;
                prev.fresh = false;
            }
        }
        ring->latestSlot = msg.slot_idx;
        incomingFrameSeq_++;
    }
    frameCv_.notify_all();
    if (immediateRetire.valid) {
        sendRetireAck(immediateRetire.peer, immediateRetire.surfaceId, immediateRetire.slotIdx,
                      immediateRetire.generation, immediateRetire.fenceFd);
    }

    const auto endT = std::chrono::steady_clock::now();
    lastAcquireLatencyUs_.store(
        std::chrono::duration_cast<std::chrono::microseconds>(endT - startT).count());
    return true;
}

bool HostCompositor::resolveEglExtensions() {
    if (eglExtResolved_) return eglExtSupported_;
    eglExtResolved_ = true;
    pfnGetNativeClientBuffer_ = reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(
        eglGetProcAddress("eglGetNativeClientBufferANDROID"));
    pfnCreateImageKHR_ = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(
        eglGetProcAddress("eglCreateImageKHR"));
    pfnDestroyImageKHR_ = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(
        eglGetProcAddress("eglDestroyImageKHR"));
    pfnEglImageTargetTex2D_ = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(
        eglGetProcAddress("glEGLImageTargetTexture2DOES"));
    pfnCreateSyncKHR_ = reinterpret_cast<PFNEGLCREATESYNCKHRPROC>(
        eglGetProcAddress("eglCreateSyncKHR"));
    pfnDestroySyncKHR_ = reinterpret_cast<PFNEGLDESTROYSYNCKHRPROC>(
        eglGetProcAddress("eglDestroySyncKHR"));
    pfnWaitSyncKHR_ = reinterpret_cast<PFNEGLWAITSYNCKHRPROC>(
        eglGetProcAddress("eglWaitSyncKHR"));
    pfnClientWaitSyncKHR_ = reinterpret_cast<PFNEGLCLIENTWAITSYNCKHRPROC>(
        eglGetProcAddress("eglClientWaitSyncKHR"));
    pfnDupNativeFenceFD_ = reinterpret_cast<PFNEGLDUPNATIVEFENCEFDANDROIDPROC>(
        eglGetProcAddress("eglDupNativeFenceFDANDROID"));

    eglExtSupported_ = (pfnGetNativeClientBuffer_ != nullptr &&
                        pfnCreateImageKHR_ != nullptr &&
                        pfnDestroyImageKHR_ != nullptr &&
                        pfnEglImageTargetTex2D_ != nullptr);
    return eglExtSupported_;
}

bool HostCompositor::initOwnEgl() {
    if (ownDisplay_ != EGL_NO_DISPLAY && ownContext_ != EGL_NO_CONTEXT) {
        return true;
    }
    ownDisplay_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (ownDisplay_ == EGL_NO_DISPLAY) return false;
    EGLint maj = 0, min = 0;
    if (!eglInitialize(ownDisplay_, &maj, &min)) {
        ownDisplay_ = EGL_NO_DISPLAY;
        return false;
    }
    const EGLint cfgAttrs[] = {
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_NONE
    };
    EGLint nCfg = 0;
    if (!eglChooseConfig(ownDisplay_, cfgAttrs, &ownConfig_, 1, &nCfg) || nCfg <= 0) {
        return false;
    }
    const EGLint ctxAttrs[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
    ownContext_ = eglCreateContext(ownDisplay_, ownConfig_, EGL_NO_CONTEXT, ctxAttrs);
    return ownContext_ != EGL_NO_CONTEXT;
}

void HostCompositor::destroyOwnEgl() {
    if (ownDisplay_ != EGL_NO_DISPLAY) {
        eglMakeCurrent(ownDisplay_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (ownSurface_ != EGL_NO_SURFACE) {
            eglDestroySurface(ownDisplay_, ownSurface_);
            ownSurface_ = EGL_NO_SURFACE;
        }
        if (ownContext_ != EGL_NO_CONTEXT) {
            eglDestroyContext(ownDisplay_, ownContext_);
            ownContext_ = EGL_NO_CONTEXT;
        }
        eglTerminate(ownDisplay_);
        ownDisplay_ = EGL_NO_DISPLAY;
        ownConfig_ = nullptr;
    }
}

void HostCompositor::destroyGlObjects() {
    if (oesVbo_ != 0) {
        glDeleteBuffers(1, &oesVbo_);
        oesVbo_ = 0;
    }
    if (oesProgram_ != 0) {
        glDeleteProgram(oesProgram_);
        oesProgram_ = 0;
    }
    lastVertsValid_ = false;
    activeCtx_ = EGL_NO_CONTEXT;
    activeDpy_ = EGL_NO_DISPLAY;
}

bool HostCompositor::ensureGlObjects(EGLDisplay dpy, EGLContext ctx) {
    if (activeCtx_ == ctx && activeDpy_ == dpy && oesProgram_ != 0 && oesVbo_ != 0) {
        return true;
    }
    if (activeCtx_ != EGL_NO_CONTEXT && (activeCtx_ != ctx || activeDpy_ != dpy)) {
        // Context or display changed: enqueue old GL/EGL handles for GC before resetting slots.
        // Note: oesProgram_ / oesVbo_ and foreign-context oesTex handles belong to the previous
        // EGLContext (whose EGLSurface we do not own here), so they cannot be deleted safely on
        // the new context and are reclaimed by the driver when that old context is destroyed.
        // Display-scoped EGLImageKHR handles are destroyed via createdDpy in drainGcOnGlThread().
        std::lock_guard<std::mutex> lock(sceneMutex_);
        for (auto& surf : surfaces_) {
            for (auto& slot : surf.slots) {
                bool dropImg = (activeDpy_ != dpy || slot.createdDpy != dpy);
                if (slot.oesTex != 0 || (dropImg && slot.eglImage != EGL_NO_IMAGE_KHR)) {
                    GcItem item;
                    item.oesTex = slot.oesTex;
                    item.createdCtx = slot.createdCtx;
                    if (dropImg) {
                        item.eglImage = slot.eglImage;
                        item.createdDpy = slot.createdDpy;
                    }
                    gcQueue_.push_back(item);
                }
                slot.oesTex = 0;
                slot.createdCtx = EGL_NO_CONTEXT;
                if (dropImg) {
                    slot.eglImage = EGL_NO_IMAGE_KHR;
                    slot.createdDpy = EGL_NO_DISPLAY;
                }
            }
        }
        oesProgram_ = 0;
        oesVbo_ = 0;
        lastVertsValid_ = false;
    }
    if (!resolveEglExtensions()) return false;

    oesProgram_ = linkOesProgram(kOesVertex300, kOesFrag300);
    if (!oesProgram_) {
        oesProgram_ = linkOesProgram(kOesVertex100, kOesFrag100);
    }
    if (!oesProgram_) {
        LOGE("Failed to link OES shader program");
        return false;
    }
    attrPos_ = glGetAttribLocation(oesProgram_, "aPos");
    attrUv_ = glGetAttribLocation(oesProgram_, "aUv");
    uniTex_ = glGetUniformLocation(oesProgram_, "uTex");
    uniBgra_ = glGetUniformLocation(oesProgram_, "uBgra");
    uniAlpha_ = glGetUniformLocation(oesProgram_, "uAlpha");
    uniOpaque_ = glGetUniformLocation(oesProgram_, "uOpaque");
    uniPremult_ = glGetUniformLocation(oesProgram_, "uPremult");

    glGenBuffers(1, &oesVbo_);
    if (oesVbo_ != 0) {
        glBindBuffer(GL_ARRAY_BUFFER, oesVbo_);
        glBufferData(GL_ARRAY_BUFFER, sizeof(lastVerts_), nullptr, GL_DYNAMIC_DRAW);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
    }
    lastVertsValid_ = false;
    activeDpy_ = dpy;
    activeCtx_ = ctx;
    return oesVbo_ != 0;
}

bool HostCompositor::onSurfaceCreated(ANativeWindow* window) {
    std::lock_guard<std::mutex> lock(eglMutex_);
    if (!window) return false;
    if (window_ == window && ownSurface_ != EGL_NO_SURFACE) {
        ANativeWindow_release(window);
        return true;
    }
    if (ownSurface_ != EGL_NO_SURFACE && ownDisplay_ != EGL_NO_DISPLAY) {
        eglMakeCurrent(ownDisplay_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(ownDisplay_, ownSurface_);
        ownSurface_ = EGL_NO_SURFACE;
    }
    if (window_ != nullptr && window_ != window) {
        ANativeWindow_release(window_);
        window_ = nullptr;
    }
    window_ = window;
    if (!initOwnEgl()) {
        ANativeWindow_release(window_);
        window_ = nullptr;
        return false;
    }
    ownSurface_ = eglCreateWindowSurface(ownDisplay_, ownConfig_, window_, nullptr);
    if (ownSurface_ == EGL_NO_SURFACE) {
        ANativeWindow_release(window_);
        window_ = nullptr;
        return false;
    }
    if (!eglMakeCurrent(ownDisplay_, ownSurface_, ownSurface_, ownContext_)) {
        eglDestroySurface(ownDisplay_, ownSurface_);
        ownSurface_ = EGL_NO_SURFACE;
        ANativeWindow_release(window_);
        window_ = nullptr;
        return false;
    }
    eglSwapInterval(ownDisplay_, 1);
    surfaceWidth_ = ANativeWindow_getWidth(window_);
    surfaceHeight_ = ANativeWindow_getHeight(window_);
    bool ok = ensureGlObjects(ownDisplay_, ownContext_);
    // Release thread affinity so renderCompositeFrame() / onSurfaceDestroyed() on any thread
    // never hit EGL_BAD_ACCESS.
    eglMakeCurrent(ownDisplay_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (!ok) {
        eglDestroySurface(ownDisplay_, ownSurface_);
        ownSurface_ = EGL_NO_SURFACE;
        ANativeWindow_release(window_);
        window_ = nullptr;
    }
    return ok;
}

void HostCompositor::onSurfaceChanged(int width, int height) {
    std::lock_guard<std::mutex> lock(eglMutex_);
    surfaceWidth_ = width;
    surfaceHeight_ = height;
}

void HostCompositor::onSurfaceDestroyed() {
    std::lock_guard<std::mutex> lock(eglMutex_);
    if (ownDisplay_ != EGL_NO_DISPLAY && ownContext_ != EGL_NO_CONTEXT) {
        EGLSurface bindSurf = ownSurface_;
        if (eglMakeCurrent(ownDisplay_, bindSurf, bindSurf, ownContext_)) {
            drainGcOnGlThread(ownDisplay_, ownContext_);
            {
                std::lock_guard<std::mutex> slock(sceneMutex_);
                for (auto& surf : surfaces_) {
                    for (auto& slot : surf.slots) {
                        if (slot.oesTex != 0 && slot.createdCtx == ownContext_) {
                            glDeleteTextures(1, &slot.oesTex);
                        }
                        slot.oesTex = 0;
                        slot.createdCtx = EGL_NO_CONTEXT;
                        if (slot.eglImage != EGL_NO_IMAGE_KHR && slot.createdDpy == ownDisplay_ && pfnDestroyImageKHR_) {
                            pfnDestroyImageKHR_(ownDisplay_, slot.eglImage);
                        }
                        slot.eglImage = EGL_NO_IMAGE_KHR;
                        slot.createdDpy = EGL_NO_DISPLAY;
                    }
                }
            }
            destroyGlObjects();
        } else {
            // eglMakeCurrent failed: still destroy display-scoped EGLImages and reset stale handles.
            std::lock_guard<std::mutex> slock(sceneMutex_);
            for (auto& surf : surfaces_) {
                for (auto& slot : surf.slots) {
                    slot.oesTex = 0;
                    slot.createdCtx = EGL_NO_CONTEXT;
                    if (slot.eglImage != EGL_NO_IMAGE_KHR && pfnDestroyImageKHR_ &&
                        slot.createdDpy != EGL_NO_DISPLAY) {
                        pfnDestroyImageKHR_(slot.createdDpy, slot.eglImage);
                    }
                    slot.eglImage = EGL_NO_IMAGE_KHR;
                    slot.createdDpy = EGL_NO_DISPLAY;
                }
            }
            for (auto& item : gcQueue_) {
                if (item.eglImage != EGL_NO_IMAGE_KHR && pfnDestroyImageKHR_ &&
                    item.createdDpy != EGL_NO_DISPLAY) {
                    pfnDestroyImageKHR_(item.createdDpy, item.eglImage);
                }
                if (item.ahb != nullptr) {
                    AHardwareBuffer_release(item.ahb);
                    item.ahb = nullptr;
                }
                item.eglImage = EGL_NO_IMAGE_KHR;
                item.oesTex = 0;
            }
            gcQueue_.clear();
            oesProgram_ = 0;
            oesVbo_ = 0;
            lastVertsValid_ = false;
            activeCtx_ = EGL_NO_CONTEXT;
            activeDpy_ = EGL_NO_DISPLAY;
        }
    } else {
        std::lock_guard<std::mutex> slock(sceneMutex_);
        for (auto& surf : surfaces_) {
            for (auto& slot : surf.slots) {
                slot.oesTex = 0;
                slot.createdCtx = EGL_NO_CONTEXT;
                if (slot.eglImage != EGL_NO_IMAGE_KHR && pfnDestroyImageKHR_ &&
                    slot.createdDpy != EGL_NO_DISPLAY) {
                    pfnDestroyImageKHR_(slot.createdDpy, slot.eglImage);
                }
                slot.eglImage = EGL_NO_IMAGE_KHR;
                slot.createdDpy = EGL_NO_DISPLAY;
            }
        }
        for (auto& item : gcQueue_) {
            if (item.eglImage != EGL_NO_IMAGE_KHR && pfnDestroyImageKHR_ &&
                item.createdDpy != EGL_NO_DISPLAY) {
                pfnDestroyImageKHR_(item.createdDpy, item.eglImage);
            }
            if (item.ahb != nullptr) {
                AHardwareBuffer_release(item.ahb);
                item.ahb = nullptr;
            }
            item.eglImage = EGL_NO_IMAGE_KHR;
            item.oesTex = 0;
        }
        gcQueue_.clear();
        oesProgram_ = 0;
        oesVbo_ = 0;
        lastVertsValid_ = false;
        activeCtx_ = EGL_NO_CONTEXT;
        activeDpy_ = EGL_NO_DISPLAY;
    }
    destroyOwnEgl();
    if (window_) {
        ANativeWindow_release(window_);
        window_ = nullptr;
    }
    surfaceWidth_ = 0;
    surfaceHeight_ = 0;
    lastOwnSurfaceHadLayers_ = false;
}

void HostCompositor::onSharedGlContextLost() {
    std::lock_guard<std::mutex> lock(eglMutex_);
    if (ownContext_ != EGL_NO_CONTEXT) {
        return;
    }
    EGLDisplay curDpy = eglGetCurrentDisplay();
    EGLContext curCtx = eglGetCurrentContext();
    bool hasMatchingCurrent = (curDpy != EGL_NO_DISPLAY && curCtx != EGL_NO_CONTEXT &&
                               curDpy == activeDpy_ && curCtx == activeCtx_);
    if (hasMatchingCurrent) {
        drainGcOnGlThread(curDpy, curCtx);
    }
    {
        std::lock_guard<std::mutex> slock(sceneMutex_);
        for (auto& surf : surfaces_) {
            for (auto& slot : surf.slots) {
                if (hasMatchingCurrent && slot.oesTex != 0 && slot.createdCtx == curCtx) {
                    glDeleteTextures(1, &slot.oesTex);
                }
                slot.oesTex = 0;
                slot.createdCtx = EGL_NO_CONTEXT;
                // EGLImageKHR is display-scoped; destroy via createdDpy even when !hasMatchingCurrent.
                if (slot.eglImage != EGL_NO_IMAGE_KHR && pfnDestroyImageKHR_ && slot.createdDpy != EGL_NO_DISPLAY) {
                    pfnDestroyImageKHR_(slot.createdDpy, slot.eglImage);
                }
                slot.eglImage = EGL_NO_IMAGE_KHR;
                slot.createdDpy = EGL_NO_DISPLAY;
            }
        }
        // Drop any remaining GC EGLImages/textures tied to the dying shared display/context.
        for (auto& item : gcQueue_) {
            if (hasMatchingCurrent && item.oesTex != 0 && item.createdCtx == curCtx) {
                glDeleteTextures(1, &item.oesTex);
            }
            if (item.eglImage != EGL_NO_IMAGE_KHR && pfnDestroyImageKHR_ && item.createdDpy != EGL_NO_DISPLAY) {
                pfnDestroyImageKHR_(item.createdDpy, item.eglImage);
            }
            if (item.ahb != nullptr) {
                AHardwareBuffer_release(item.ahb);
                item.ahb = nullptr;
            }
            item.eglImage = EGL_NO_IMAGE_KHR;
            item.oesTex = 0;
        }
        gcQueue_.clear();
    }
    if (hasMatchingCurrent) {
        destroyGlObjects();
    } else {
        oesProgram_ = 0;
        oesVbo_ = 0;
        lastVertsValid_ = false;
        activeCtx_ = EGL_NO_CONTEXT;
        activeDpy_ = EGL_NO_DISPLAY;
    }
}

void HostCompositor::updateSceneLayer(uint64_t surfaceId, int32_t zOrder,
                                      int32_t x, int32_t y, int32_t w, int32_t h,
                                      int32_t cropX, int32_t cropY, int32_t cropW, int32_t cropH,
                                      int32_t transform, float alpha, bool visible) {
    if (surfaceId == 0) return;
    std::lock_guard<std::mutex> lock(sceneMutex_);
    SceneLayerMeta* found = nullptr;
    for (auto& l : sceneLayers_) {
        if (l.surfaceId == surfaceId) {
            found = &l;
            break;
        }
    }
    if (!found) {
        if (sceneLayers_.size() >= VKREM_COMP_MAX_SURFACES) return;
        sceneLayers_.emplace_back();
        found = &sceneLayers_.back();
    }
    found->surfaceId = surfaceId;
    found->zOrder = zOrder;
    found->x = x;
    found->y = y;
    found->w = w;
    found->h = h;
    found->cropX = cropX;
    found->cropY = cropY;
    found->cropW = cropW;
    found->cropH = cropH;
    found->transform = transform;
    found->alpha = sanitizeAlpha(alpha);
    found->visible = visible;
    hasSceneGraph_ = true;
    updateActiveLayersLocked();
    incomingFrameSeq_++;
    frameCv_.notify_all();
}

void HostCompositor::applySceneLayers(std::vector<SceneLayerMeta> layers) {
    if (layers.size() > VKREM_COMP_MAX_SURFACES) return;
    for (auto& l : layers) {
        if (l.surfaceId == 0) return;
        l.alpha = sanitizeAlpha(l.alpha);
    }
    bool changed = false;
    {
        std::lock_guard<std::mutex> lock(sceneMutex_);
        if (!hasSceneGraph_ || !sceneLayersEqual(sceneLayers_, layers)) {
            hasSceneGraph_ = true;
            sceneLayers_.swap(layers);
            updateActiveLayersLocked();
            incomingFrameSeq_++;
            changed = true;
        }
    }
    if (changed) {
        frameCv_.notify_all();
    }
}

void HostCompositor::clearSceneLayers() {
    bool changed = false;
    {
        std::lock_guard<std::mutex> lock(sceneMutex_);
        if (hasSceneGraph_) {
            hasSceneGraph_ = false;
            sceneLayers_.clear();
            updateActiveLayersLocked();
            incomingFrameSeq_++;
            changed = true;
        }
    }
    if (changed) {
        frameCv_.notify_all();
    }
}

int64_t HostCompositor::waitForIncomingFrame(int64_t lastSeenSeq, int timeoutMs) {
    int clampedMs = std::max(1, std::min(timeoutMs, 5000));
    std::unique_lock<std::mutex> lock(sceneMutex_);
    bool ready = frameCv_.wait_for(
        lock,
        std::chrono::milliseconds(clampedMs),
        [&]() { return stopWaiters_ || !socketRunning_.load() || incomingFrameSeq_ > lastSeenSeq; });
    if (stopWaiters_ || !socketRunning_.load()) {
        return -1;
    }
    return ready && incomingFrameSeq_ > lastSeenSeq ? incomingFrameSeq_ : 0;
}

void HostCompositor::sendRetireAck(uint64_t peer, uint64_t surfaceId, uint32_t slotIdx,
                                   uint64_t generation, int retireFd) {
    int cfd = -1;
    {
        std::lock_guard<std::mutex> lock(socketMutex_);
        cfd = clientFd_;
        if (cfd < 0 || peer != peerGeneration_) {
            if (retireFd >= 0) close(retireFd);
            return;
        }
        VkCompRetireMsg msg;
        memset(&msg, 0, sizeof(msg));
        msg.magic = VKREM_COMP_RETIRE_MAGIC;
        msg.version = VKREM_COMP_PROTO_VERSION;
        msg.surface_id = surfaceId;
        msg.slot_idx = slotIdx;
        msg.has_retire_fd = (retireFd >= 0) ? 1u : 0u;
        msg.generation = generation;

        struct iovec iov = { &msg, sizeof(msg) };
        struct msghdr mhdr;
        memset(&mhdr, 0, sizeof(mhdr));
        mhdr.msg_iov = &iov;
        mhdr.msg_iovlen = 1;
        alignas(struct cmsghdr) uint8_t ctrl[CMSG_SPACE(sizeof(int))];
        if (retireFd >= 0) {
            memset(ctrl, 0, sizeof(ctrl));
            mhdr.msg_control = ctrl;
            mhdr.msg_controllen = sizeof(ctrl);
            struct cmsghdr* cmsg = CMSG_FIRSTHDR(&mhdr);
            cmsg->cmsg_level = SOL_SOCKET;
            cmsg->cmsg_type = SCM_RIGHTS;
            cmsg->cmsg_len = CMSG_LEN(sizeof(int));
            memcpy(CMSG_DATA(cmsg), &retireFd, sizeof(int));
        }
        ssize_t n;
        do {
            n = sendmsg(cfd, &mhdr, MSG_NOSIGNAL);
        } while (n < 0 && errno == EINTR);
        // A short send has already transferred SCM_RIGHTS. Never send the descriptor twice.
        if (n <= 0 || (static_cast<size_t>(n) < sizeof(msg) &&
                !sendExact(cfd, reinterpret_cast<const uint8_t*>(&msg) + n, sizeof(msg) - n))) {
            ahbErrors_.fetch_add(1);
            shutdown(cfd, SHUT_RDWR);
        }
    }
    if (retireFd >= 0) close(retireFd);
}

int HostCompositor::renderCompositeFrame(NativeGlesPresenter* shmPresenter, int viewportW, int viewportH) {
    std::lock_guard<std::mutex> eglLock(eglMutex_);

    EGLDisplay dpy = EGL_NO_DISPLAY;
    EGLSurface surf = EGL_NO_SURFACE;
    EGLContext ctx = EGL_NO_CONTEXT;
    bool usingOwnSurface = (ownDisplay_ != EGL_NO_DISPLAY && ownSurface_ != EGL_NO_SURFACE && ownContext_ != EGL_NO_CONTEXT);
    if (usingOwnSurface) {
        dpy = ownDisplay_;
        surf = ownSurface_;
        ctx = ownContext_;
    } else if (shmPresenter != nullptr && shmPresenter->isReady()) {
        dpy = shmPresenter->eglDisplay();
        surf = shmPresenter->eglSurface();
        ctx = shmPresenter->eglContext();
    } else {
        return 0;
    }

    if (dpy == EGL_NO_DISPLAY || surf == EGL_NO_SURFACE || ctx == EGL_NO_CONTEXT) {
        return 0;
    }
    if (usingOwnSurface ||
        eglGetCurrentDisplay() != dpy ||
        eglGetCurrentContext() != ctx ||
        eglGetCurrentSurface(EGL_DRAW) != surf ||
        eglGetCurrentSurface(EGL_READ) != surf) {
        if (!eglMakeCurrent(dpy, surf, surf, ctx)) {
            return -1;
        }
    }
    struct OwnEglUnbindGuard {
        EGLDisplay dpy;
        bool active;
        ~OwnEglUnbindGuard() {
            if (active && dpy != EGL_NO_DISPLAY) {
                eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            }
        }
    } unbindGuard{dpy, usingOwnSurface};

    int vw = viewportW > 0 ? viewportW : surfaceWidth_;
    int vh = viewportH > 0 ? viewportH : surfaceHeight_;
    if (vw <= 0 || vh <= 0) {
        eglQuerySurface(dpy, surf, EGL_WIDTH, &vw);
        eglQuerySurface(dpy, surf, EGL_HEIGHT, &vh);
    }
    if (vw <= 0 || vh <= 0) {
        return 0;
    }

    if (!ensureGlObjects(dpy, ctx)) {
        return -1;
    }
    drainGcOnGlThread(dpy, ctx);

    auto& drawList = scratchDrawList_;
    auto& retires = scratchRetires_;
    auto& transientImages = scratchTransientImages_;
    auto& transientTextures = scratchTransientTextures_;
    auto& postDrawRetires = scratchPostDrawRetires_;
    drawList.clear();
    retires.clear();
    transientImages.clear();
    transientTextures.clear();
    postDrawRetires.clear();
    bool drewFreshFrame = false;
    uint64_t peer;
    // LAYERS destinations are in guest output pixels, unlike the legacy auto-fit
    // path. Use the same GL viewport as the SHM texture. Clip space then also
    // clips partially off-desktop layers without changing their texture coordinates.
    int canvasW = vw, canvasH = vh;
    ViewportRect output{0, 0, vw, vh, vw, vh};
    bool coveredByOpaqueLayer = false;
    {
        std::lock_guard<std::mutex> lock(sceneMutex_);
        peer = peerGeneration_;
        if (hasSceneGraph_ && !usingOwnSurface && shmPresenter &&
            shmPresenter->textureWidth() > 0 && shmPresenter->textureHeight() > 0 &&
            shmPresenter->lastViewport().destWidth > 0 && shmPresenter->lastViewport().destHeight > 0) {
            output = shmPresenter->lastViewport();
            canvasW = shmPresenter->textureWidth();
            canvasH = shmPresenter->textureHeight();
        }
        for (auto& ring : surfaces_) {
            if (!ring.active || ring.latestSlot >= VKREM_COMP_SLOTS_PER_SURFACE) continue;
            // The watcher coalesces bursts. Return *every* superseded slot, including
            // frames never sampled by GL. For those the producer's fence is still live.
            for (uint32_t i = 0; i < ring.slots.size(); ++i) {
                AhbSlot& old = ring.slots[i];
                if (i == ring.latestSlot || !old.pendingAck) continue;
                int fd = old.acquireSyncFd >= 0 ? old.acquireSyncFd : old.lastReadFd;
                retires.push_back({ring.surfaceId, i, old.generation, fd});
                old.acquireSyncFd = old.lastReadFd = -1;
                old.pendingAck = false;
                old.valid = false;
            }
            AhbSlot& slot = ring.slots[ring.latestSlot];
            if (!slot.valid || !slot.ahb) continue;

            const SceneLayerMeta* meta = nullptr;
            if (hasSceneGraph_) {
                for (const auto& m : sceneLayers_) {
                    if (m.surfaceId == ring.surfaceId) {
                        meta = &m;
                        break;
                    }
                }
                // Keep the latest slot leased while hidden or absent from sceneLayers_.
                if (!meta || !meta->visible) continue;
            }

            float alpha = meta ? meta->alpha : (static_cast<float>(slot.alphaMilli) / 1000.0f);
            if (alpha <= 0.0f) continue;

            DrawableLayer dl{};
            dl.ringIndex = static_cast<size_t>(&ring - surfaces_.data());
            dl.surfaceId = ring.surfaceId;
            dl.slotIdx = ring.latestSlot;
            dl.generation = slot.generation;
            dl.zOrder = meta ? meta->zOrder : (slot.zOrder > 0 ? slot.zOrder : 1);
            if (meta && meta->w > 0 && meta->h > 0) {
                dl.dst[0] = meta->x; dl.dst[1] = meta->y; dl.dst[2] = meta->w; dl.dst[3] = meta->h;
            } else {
                memcpy(dl.dst, slot.dst, sizeof(dl.dst));
            }
            if (meta && meta->cropW > 0 && meta->cropH > 0) {
                dl.crop[0] = meta->cropX; dl.crop[1] = meta->cropY;
                dl.crop[2] = meta->cropW; dl.crop[3] = meta->cropH;
            } else {
                memcpy(dl.crop, slot.crop, sizeof(dl.crop));
            }
            dl.texW = slot.width;
            dl.texH = slot.height;
            dl.transform = meta ? static_cast<uint32_t>(meta->transform) : slot.transform;
            dl.alpha = alpha;
            dl.flags = slot.flags;
            computeEffectiveDstRect(dl.dst, dl.texW, dl.texH, canvasW, canvasH,
                                    dl.dst[0], dl.dst[1], dl.dst[2], dl.dst[3]);
            drawList.push_back(dl);
        }

        std::sort(drawList.begin(), drawList.end(), [](const DrawableLayer& a, const DrawableLayer& b) {
            if (a.zOrder != b.zOrder) return a.zOrder < b.zOrder;
            return a.surfaceId < b.surfaceId;
        });

        // Cull before taking ownership of the acquire fence. A covered frame
        // stays leased and fresh, ready to sample if its occluder moves away.
        size_t visible = 0;
        for (size_t i = 0; i < drawList.size(); ++i) {
            auto& dl = drawList[i];
            const int left = std::max(0, dl.dst[0]);
            const int top = std::max(0, dl.dst[1]);
            const int64_t right = std::min<int64_t>(canvasW, static_cast<int64_t>(dl.dst[0]) + dl.dst[2]);
            const int64_t bottom = std::min<int64_t>(canvasH, static_cast<int64_t>(dl.dst[1]) + dl.dst[3]);
            if (right <= left || bottom <= top) continue;
            bool covered = false;
            for (size_t j = i + 1; j < drawList.size(); ++j) {
                const auto& over = drawList[j];
                if ((over.flags & VKREM_COMP_FRAME_FLAG_OPAQUE) && over.alpha == 1.0f &&
                    over.dst[0] <= left && over.dst[1] <= top &&
                    static_cast<int64_t>(over.dst[0]) + over.dst[2] >= right &&
                    static_cast<int64_t>(over.dst[1]) + over.dst[3] >= bottom) {
                    covered = true;
                    break;
                }
            }
            if (covered) continue;
            if ((dl.flags & VKREM_COMP_FRAME_FLAG_OPAQUE) && dl.alpha == 1.0f &&
                left == 0 && top == 0 && right == canvasW && bottom == canvasH &&
                output.destX == 0 && output.destY == 0 && output.destWidth == vw && output.destHeight == vh) {
                coveredByOpaqueLayer = true;
            }
            AhbSlot& slot = surfaces_[dl.ringIndex].slots[dl.slotIdx];
            dl.ahb = slot.ahb;
            AHardwareBuffer_acquire(dl.ahb);
            dl.eglImage = slot.eglImage;
            dl.oesTex = slot.oesTex;
            dl.acquireSyncFd = slot.acquireSyncFd;
            slot.acquireSyncFd = -1;
            drewFreshFrame |= slot.fresh;
            slot.fresh = false;
            if (visible != i) drawList[visible] = dl;
            ++visible;
        }
        drawList.resize(visible);
    }
    for (const auto& r : retires) {
        sendRetireAck(peer, r.surfaceId, r.slotIdx, r.generation, r.fenceFd);
    }
    retires.clear();
    auto failFrame = [&]() {
        // A failed acquire/import must not be sampled on a later base-only redraw.
        // Disconnect this peer so the producer immediately falls back to readback.
        ahbErrors_.fetch_add(1);
        std::lock_guard<std::mutex> lock(socketMutex_);
        if (clientFd_ >= 0 && peerGeneration_ == peer) {
            shutdown(clientFd_, SHUT_RDWR);
            closeClientLocked();
        }
        return -1;
    };

    bool drewBase = false;
    bool skipBase = (shmPresenter == nullptr) || coveredByOpaqueLayer;
    if (!skipBase && shmPresenter != nullptr && shmPresenter->isReady() &&
        shmPresenter->eglContext() == ctx && shmPresenter->targetTexture() != 0) {
        drewBase = shmPresenter->drawBaseLayerInCurrentContext(vw, vh);
    }
    if (!drewBase && !coveredByOpaqueLayer) {
        glViewport(0, 0, vw, vh);
        glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT);
    }

    struct DrawListAhbGuard {
        std::vector<DrawableLayer>& list;
        ~DrawListAhbGuard() {
            for (auto& dl : list) {
                if (dl.acquireSyncFd >= 0) {
                    close(dl.acquireSyncFd);
                    dl.acquireSyncFd = -1;
                }
                if (dl.ahb != nullptr) {
                    AHardwareBuffer_release(dl.ahb);
                    dl.ahb = nullptr;
                }
            }
            list.clear();
        }
    } drawListGuard{drawList};

    glViewport(output.destX, std::max(0, vh - output.destY - output.destHeight),
               output.destWidth, output.destHeight);
    glUseProgram(oesProgram_);

    struct TransientGlGuard {
        std::vector<GLuint>& textures;
        std::vector<EGLImageKHR>& images;
        EGLDisplay dpy;
        PFNEGLDESTROYIMAGEKHRPROC destroyImg;
        ~TransientGlGuard() {
            for (GLuint tex : textures) {
                if (tex != 0) glDeleteTextures(1, &tex);
            }
            textures.clear();
            if (destroyImg && dpy != EGL_NO_DISPLAY) {
                for (EGLImageKHR img : images) {
                    if (img != EGL_NO_IMAGE_KHR) destroyImg(dpy, img);
                }
            }
            images.clear();
        }
    } transientGuard{transientTextures, transientImages, dpy, pfnDestroyImageKHR_};

    int drawnAhbCount = 0;
    bool checkGlError = (compositeFrames_.load(std::memory_order_relaxed) == 0);
    int cachedBgra = -1;
    float cachedAlpha = -1.0f;
    int cachedOpaque = -1;
    int cachedPremult = -1;
    int cachedBlendOpaque = -1;
    bool texUnitBound = false;
    bool vboBound = false;

    for (auto& dl : drawList) {
        if (dl.alpha <= 0.0f) continue;
        if (dl.acquireSyncFd >= 0) {
            bool waited = false;
            if (pfnCreateSyncKHR_ && pfnDestroySyncKHR_) {
                const EGLint syncAttrs[] = { EGL_SYNC_NATIVE_FENCE_FD_ANDROID, dl.acquireSyncFd, EGL_NONE };
                EGLSyncKHR sync = pfnCreateSyncKHR_(dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, syncAttrs);
                if (sync != EGL_NO_SYNC_KHR) {
                    dl.acquireSyncFd = -1; // EGL owns the imported descriptor.
                    if (pfnWaitSyncKHR_) {
                        waited = pfnWaitSyncKHR_(dpy, sync, 0) == EGL_TRUE;
                    } else if (pfnClientWaitSyncKHR_) {
                        waited = pfnClientWaitSyncKHR_(dpy, sync, 0, 1000000000ULL)
                                == EGL_CONDITION_SATISFIED_KHR;
                    }
                    pfnDestroySyncKHR_(dpy, sync);
                }
            }
            if (!waited) return failFrame();
        }

        if (dl.eglImage == EGL_NO_IMAGE_KHR) {
            checkGlError = true;
            EGLClientBuffer cb = pfnGetNativeClientBuffer_(dl.ahb);
            if (!cb) return failFrame();
            const EGLint imgAttrs[] = { EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE };
            dl.eglImage = pfnCreateImageKHR_(dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, cb, imgAttrs);
            if (dl.eglImage == EGL_NO_IMAGE_KHR) return failFrame();
            bool storedImage = false;
            {
                std::lock_guard<std::mutex> lock(sceneMutex_);
                for (auto& ring : surfaces_) {
                    if (ring.active && ring.surfaceId == dl.surfaceId) {
                        AhbSlot& slot = ring.slots[dl.slotIdx];
                        if (slot.generation == dl.generation && slot.ahb == dl.ahb) {
                            slot.eglImage = dl.eglImage;
                            slot.createdDpy = dpy;
                            storedImage = true;
                        }
                        break;
                    }
                }
            }
            if (!storedImage) {
                transientImages.push_back(dl.eglImage);
            }
        }

        if (dl.oesTex == 0) {
            checkGlError = true;
            glGenTextures(1, &dl.oesTex);
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, dl.oesTex);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            pfnEglImageTargetTex2D_(GL_TEXTURE_EXTERNAL_OES, dl.eglImage);
            bool storedTex = false;
            {
                std::lock_guard<std::mutex> lock(sceneMutex_);
                for (auto& ring : surfaces_) {
                    if (ring.active && ring.surfaceId == dl.surfaceId) {
                        AhbSlot& slot = ring.slots[dl.slotIdx];
                        if (slot.generation == dl.generation && slot.eglImage == dl.eglImage) {
                            slot.oesTex = dl.oesTex;
                            slot.createdCtx = ctx;
                            storedTex = true;
                        }
                        break;
                    }
                }
            }
            if (!storedTex) {
                transientTextures.push_back(dl.oesTex);
            }
        }

        int isOpaqueBlend = (((dl.flags & VKREM_COMP_FRAME_FLAG_OPAQUE) != 0u) && dl.alpha == 1.0f) ? 1 : 0;
        if (cachedBlendOpaque != isOpaqueBlend) {
            if (isOpaqueBlend) {
                glDisable(GL_BLEND);
            } else {
                glEnable(GL_BLEND);
                // Fragment shader emits premultiplied RGB for both premult and straight-alpha inputs.
                glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            }
            cachedBlendOpaque = isOpaqueBlend;
        }

        float verts[16];
        computeQuadVertices(dl.dst, dl.crop, dl.texW, dl.texH, dl.transform, canvasW, canvasH, verts);

        if (!texUnitBound) {
            glActiveTexture(GL_TEXTURE0);
            glUniform1i(uniTex_, 0);
            texUnitBound = true;
        }
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, dl.oesTex);

        int bgra = (dl.flags & VKREM_COMP_FRAME_FLAG_BGRA) ? 1 : 0;
        if (cachedBgra != bgra) {
            glUniform1i(uniBgra_, bgra);
            cachedBgra = bgra;
        }
        if (cachedAlpha != dl.alpha) {
            glUniform1f(uniAlpha_, dl.alpha);
            cachedAlpha = dl.alpha;
        }
        int opaqueFlag = (dl.flags & VKREM_COMP_FRAME_FLAG_OPAQUE) ? 1 : 0;
        if (cachedOpaque != opaqueFlag) {
            glUniform1i(uniOpaque_, opaqueFlag);
            cachedOpaque = opaqueFlag;
        }
        int premultFlag = (dl.flags & VKREM_COMP_FRAME_FLAG_PREMULT) ? 1 : 0;
        if (cachedPremult != premultFlag) {
            glUniform1i(uniPremult_, premultFlag);
            cachedPremult = premultFlag;
        }

        if (!vboBound) {
            glBindBuffer(GL_ARRAY_BUFFER, oesVbo_);
            glEnableVertexAttribArray(static_cast<GLuint>(attrPos_));
            glVertexAttribPointer(static_cast<GLuint>(attrPos_), 2, GL_FLOAT, GL_FALSE,
                                  4 * sizeof(float), reinterpret_cast<const void*>(0));
            glEnableVertexAttribArray(static_cast<GLuint>(attrUv_));
            glVertexAttribPointer(static_cast<GLuint>(attrUv_), 2, GL_FLOAT, GL_FALSE,
                                  4 * sizeof(float), reinterpret_cast<const void*>(2 * sizeof(float)));
            vboBound = true;
        }
        if (!lastVertsValid_ || memcmp(lastVerts_, verts, sizeof(verts)) != 0) {
            glBufferSubData(GL_ARRAY_BUFFER, 0, sizeof(verts), verts);
            memcpy(lastVerts_, verts, sizeof(verts));
            lastVertsValid_ = true;
        }

        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        drawnAhbCount++;
    }
    if (vboBound) {
        glDisableVertexAttribArray(static_cast<GLuint>(attrPos_));
        glDisableVertexAttribArray(static_cast<GLuint>(attrUv_));
        glBindBuffer(GL_ARRAY_BUFFER, 0);
    }
    if (texUnitBound) {
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    }
    if (cachedBlendOpaque == 0) {
        glDisable(GL_BLEND);
    }

    if (drawnAhbCount == 0 && !drewBase) {
        if (usingOwnSurface && lastOwnSurfaceHadLayers_) {
            lastOwnSurfaceHadLayers_ = false;
            eglSwapBuffers(dpy, surf);
            return 0x10000;
        }
        return 0;
    }
    if (usingOwnSurface) {
        lastOwnSurfaceHadLayers_ = (drawnAhbCount > 0);
    }

    int retireFenceFd = -1;
    if (drawnAhbCount > 0 && pfnCreateSyncKHR_ && pfnDestroySyncKHR_ && pfnDupNativeFenceFD_) {
        const EGLint attrs[] = { EGL_NONE };
        EGLSyncKHR rSync = pfnCreateSyncKHR_(dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, attrs);
        if (rSync != EGL_NO_SYNC_KHR) {
            glFlush();
            retireFenceFd = pfnDupNativeFenceFD_(dpy, rSync);
            pfnDestroySyncKHR_(dpy, rSync);
        }
    }
    if (retireFenceFd < 0 && drawnAhbCount > 0) {
        glFinish();
    }

    if ((checkGlError && glGetError() != GL_NO_ERROR) || !eglSwapBuffers(dpy, surf)) {
        if (retireFenceFd >= 0) close(retireFenceFd);
        return failFrame();
    }

    // The visible layer can be re-sampled by desktop-only repaints. Keep its most
    // recent consumer fence until a newer slot replaces it, never ACK it twice.
    // If a newer slot already arrived while GL was drawing/swapping, retire immediately.
    for (const auto& dl : drawList) {
        int dupFd = (retireFenceFd >= 0) ? fcntl(retireFenceFd, F_DUPFD_CLOEXEC, 0) : -1;
        if (retireFenceFd >= 0 && dupFd < 0) glFinish();
        std::lock_guard<std::mutex> lock(sceneMutex_);
        for (auto& ring : surfaces_) {
            if (!ring.active || ring.surfaceId != dl.surfaceId || peer != peerGeneration_) continue;
            AhbSlot& slot = ring.slots[dl.slotIdx];
            if (slot.ahb == dl.ahb && slot.generation == dl.generation && slot.pendingAck) {
                if (ring.latestSlot != dl.slotIdx) {
                    if (slot.lastReadFd >= 0) {
                        close(slot.lastReadFd);
                        slot.lastReadFd = -1;
                    }
                    if (slot.acquireSyncFd >= 0) {
                        close(slot.acquireSyncFd);
                        slot.acquireSyncFd = -1;
                    }
                    slot.pendingAck = false;
                    slot.valid = false;
                    slot.fresh = false;
                    postDrawRetires.push_back({ring.surfaceId, dl.slotIdx, dl.generation, dupFd});
                    dupFd = -1;
                } else {
                    if (slot.lastReadFd >= 0) close(slot.lastReadFd);
                    slot.lastReadFd = dupFd;
                    dupFd = -1;
                }
            }
            break;
        }
        if (dupFd >= 0) close(dupFd);
    }
    if (retireFenceFd >= 0) {
        close(retireFenceFd);
    }
    for (const auto& r : postDrawRetires) {
        sendRetireAck(peer, r.surfaceId, r.slotIdx, r.generation, r.fenceFd);
    }
    postDrawRetires.clear();

    // A base repaint also swaps successfully, but is not a new producer frame.
    // Keep in sync with HostCompositorBridge.REPAINT_ONLY.
    if (!drewFreshFrame) return 0x10000;
    compositeFrames_.fetch_add(1);
    return drawnAhbCount;
}

CompositorStats HostCompositor::getStats() const {
    CompositorStats st;
    st.compositeFrames = compositeFrames_.load(std::memory_order_relaxed);
    st.ahbCacheHits = ahbCacheHits_.load(std::memory_order_relaxed);
    st.ahbErrors = ahbErrors_.load(std::memory_order_relaxed);
    st.lastAcquireLatencyUs = lastAcquireLatencyUs_.load(std::memory_order_relaxed);
    st.activeLayers = activeLayers_.load(std::memory_order_acquire);
    return st;
}

} // namespace orchestella
