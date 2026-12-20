/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef ORCHESTELLA_HOST_COMPOSITOR_H
#define ORCHESTELLA_HOST_COMPOSITOR_H

#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>

#include <array>
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "native_gles_presenter.h"
#include "src/vk_remoting_proto.h"

namespace orchestella {

struct CompositorStats {
    int64_t compositeFrames = 0;
    int64_t activeLayers = 0;
    int64_t ahbCacheHits = 0;
    int64_t ahbErrors = 0;
    int64_t lastAcquireLatencyUs = 0;
};

struct SceneLayerMeta {
    uint64_t surfaceId = 0;
    int32_t  zOrder = 0;
    int32_t  x = 0;
    int32_t  y = 0;
    int32_t  w = 0;
    int32_t  h = 0;
    int32_t  cropX = 0;
    int32_t  cropY = 0;
    int32_t  cropW = 0;
    int32_t  cropH = 0;
    int32_t  transform = 0;
    float    alpha = 1.0f;
    bool     visible = false;
};

class HostCompositor {
public:
    HostCompositor();
    ~HostCompositor();

    HostCompositor(const HostCompositor&) = delete;
    HostCompositor& operator=(const HostCompositor&) = delete;

    bool startSocket(const std::string& socketPath, const std::string& expectedToken);
    void stopSocket();

    bool onSurfaceCreated(ANativeWindow* window);
    void onSurfaceChanged(int width, int height);
    void onSurfaceDestroyed();
    /** Called on the shared GL render thread right before the shared EGLContext/EGLDisplay is torn down. */
    void onSharedGlContextLost();

    void updateSceneLayer(uint64_t surfaceId, int32_t zOrder,
                          int32_t x, int32_t y, int32_t w, int32_t h,
                          int32_t cropX, int32_t cropY, int32_t cropW, int32_t cropH,
                          int32_t transform, float alpha, bool visible);
    void applySceneLayers(std::vector<SceneLayerMeta> layers);
    void clearSceneLayers();
    bool hasActiveLayers() const { return activeLayers_.load(std::memory_order_acquire) > 0; }

    /**
     * Renders one composite frame (optional SHM/ZRLE base layer at z_order=0 plus
     * ordered AHB layers at z_order > 0).
     * Returns >= 1 if at least one layer or base frame was presented, 0 if not ready/empty,
     * or -1 on fatal EGL/GL error.
     */
    int renderCompositeFrame(NativeGlesPresenter* shmPresenter, int viewportW, int viewportH);

    /**
     * Blocks up to {@code timeoutMs} waiting for a newly received AHB frame or scene update
     * newer than {@code lastSeenSeq}. Returns the new sequence (> lastSeenSeq), 0 on timeout,
     * or -1 when socket/compositor is stopping.
     */
    int64_t waitForIncomingFrame(int64_t lastSeenSeq, int timeoutMs);

    CompositorStats getStats() const;

private:
    struct AhbSlot {
        AHardwareBuffer* ahb = nullptr;
        EGLImageKHR      eglImage = EGL_NO_IMAGE_KHR;
        GLuint           oesTex = 0;
        EGLContext       createdCtx = EGL_NO_CONTEXT;
        EGLDisplay       createdDpy = EGL_NO_DISPLAY;
        uint64_t         generation = 0;
        uint32_t         width = 0;
        uint32_t         height = 0;
        uint32_t         stride = 0;
        uint32_t         format = 0;
        uint32_t         flags = 0;
        int32_t          crop[4] = {0, 0, 0, 0};
        int32_t          dst[4] = {0, 0, 0, 0};
        int32_t          zOrder = 1;
        uint32_t         transform = 0;
        uint32_t         alphaMilli = 1000;
        int              acquireSyncFd = -1;
        int              lastReadFd = -1;
        bool             valid = false;
        bool             pendingAck = false;
        bool             fresh = false;
    };

    struct SurfaceSlotRing {
        uint64_t surfaceId = 0;
        uint32_t latestSlot = 0;
        bool     active = false;
        std::array<AhbSlot, VKREM_COMP_SLOTS_PER_SURFACE> slots;
    };

    struct GcItem {
        AHardwareBuffer* ahb = nullptr;
        EGLImageKHR      eglImage = EGL_NO_IMAGE_KHR;
        GLuint           oesTex = 0;
        EGLContext       createdCtx = EGL_NO_CONTEXT;
        EGLDisplay       createdDpy = EGL_NO_DISPLAY;
    };

    struct DrawableLayer {
        size_t           ringIndex;
        uint64_t         surfaceId;
        uint32_t         slotIdx;
        uint64_t         generation;
        int32_t          zOrder;
        int32_t          dst[4];
        int32_t          crop[4];
        uint32_t         texW;
        uint32_t         texH;
        uint32_t         transform;
        float            alpha;
        uint32_t         flags;
        AHardwareBuffer* ahb;
        EGLImageKHR      eglImage;
        GLuint           oesTex;
        int              acquireSyncFd;
    };

    struct Retire {
        uint64_t surfaceId;
        uint32_t slotIdx;
        uint64_t generation;
        int      fenceFd;
    };

    void socketThreadLoop();
    bool handleIncomingFrame(int clientFd);
    void closeClientLocked();
    void updateActiveLayersLocked();
    void enqueueGcLocked(AhbSlot& slot);
    void drainGcOnGlThread(EGLDisplay dpy, EGLContext ctx);
    void drainGcWithoutGl();

    bool initOwnEgl();
    void destroyOwnEgl();
    bool ensureGlObjects(EGLDisplay dpy, EGLContext ctx);
    void destroyGlObjects();
    bool resolveEglExtensions();
    void sendRetireAck(uint64_t peer, uint64_t surfaceId, uint32_t slotIdx,
                       uint64_t generation, int retireFd);

    mutable std::mutex socketMutex_;
    int                listenFd_ = -1;
    int                clientFd_ = -1;
    uint64_t           peerGeneration_ = 0; // updated with both socketMutex_ and sceneMutex_ held
    int                wakeupPipe_[2] = {-1, -1};
    std::string        socketPath_;
    std::string        expectedToken_;
    std::atomic<bool>  socketRunning_{false};
    std::thread        socketThread_;

    mutable std::mutex            sceneMutex_;
    std::condition_variable       frameCv_;
    int64_t                       incomingFrameSeq_ = 0;
    bool                          stopWaiters_ = false;
    std::vector<SurfaceSlotRing>  surfaces_;
    // An authoritative empty LAYERS frame hides every surface. Only an absent
    // metadata channel permits the legacy per-frame auto-fit placement.
    bool                         hasSceneGraph_ = false;
    std::vector<SceneLayerMeta>   sceneLayers_;
    std::vector<GcItem>           gcQueue_;
    std::atomic<int64_t>          compositeFrames_{0};
    std::atomic<int64_t>          activeLayers_{0};
    std::atomic<int64_t>          ahbCacheHits_{0};
    std::atomic<int64_t>          ahbErrors_{0};
    std::atomic<int64_t>          lastAcquireLatencyUs_{0};

    std::mutex     eglMutex_;
    // Reusable scratch vectors accessed strictly under eglMutex_.
    std::vector<DrawableLayer> scratchDrawList_;
    std::vector<Retire>        scratchRetires_;
    std::vector<EGLImageKHR>   scratchTransientImages_;
    std::vector<GLuint>        scratchTransientTextures_;
    std::vector<Retire>        scratchPostDrawRetires_;
    bool           lastOwnSurfaceHadLayers_ = false;
    ANativeWindow* window_ = nullptr;
    EGLDisplay     ownDisplay_ = EGL_NO_DISPLAY;
    EGLSurface     ownSurface_ = EGL_NO_SURFACE;
    EGLContext     ownContext_ = EGL_NO_CONTEXT;
    EGLConfig      ownConfig_ = nullptr;
    int            surfaceWidth_ = 0;
    int            surfaceHeight_ = 0;

    EGLDisplay activeDpy_ = EGL_NO_DISPLAY;
    EGLContext activeCtx_ = EGL_NO_CONTEXT;
    GLuint     oesProgram_ = 0;
    GLuint     oesVbo_ = 0;
    GLint      attrPos_ = -1;
    GLint      attrUv_ = -1;
    GLint      uniTex_ = -1;
    GLint      uniBgra_ = -1;
    GLint      uniAlpha_ = -1;
    GLint      uniOpaque_ = -1;
    GLint      uniPremult_ = -1;
    float      lastVerts_[16] = {0.0f};
    bool       lastVertsValid_ = false;

    bool                                   eglExtResolved_ = false;
    bool                                   eglExtSupported_ = false;
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC pfnGetNativeClientBuffer_ = nullptr;
    PFNEGLCREATEIMAGEKHRPROC               pfnCreateImageKHR_ = nullptr;
    PFNEGLDESTROYIMAGEKHRPROC              pfnDestroyImageKHR_ = nullptr;
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC    pfnEglImageTargetTex2D_ = nullptr;
    PFNEGLCREATESYNCKHRPROC                pfnCreateSyncKHR_ = nullptr;
    PFNEGLDESTROYSYNCKHRPROC               pfnDestroySyncKHR_ = nullptr;
    PFNEGLWAITSYNCKHRPROC                  pfnWaitSyncKHR_ = nullptr;
    PFNEGLCLIENTWAITSYNCKHRPROC            pfnClientWaitSyncKHR_ = nullptr;
    PFNEGLDUPNATIVEFENCEFDANDROIDPROC      pfnDupNativeFenceFD_ = nullptr;
};

} // namespace orchestella

#endif // ORCHESTELLA_HOST_COMPOSITOR_H
