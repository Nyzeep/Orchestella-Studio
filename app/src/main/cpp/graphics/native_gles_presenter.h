#ifndef ORCHESTELLA_NATIVE_GLES_PRESENTER_H
#define ORCHESTELLA_NATIVE_GLES_PRESENTER_H

#include <android/native_window.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <cstdint>
#include <cstddef>

namespace orchestella {

struct ViewportRect {
    int32_t destX;
    int32_t destY;
    int32_t destWidth;
    int32_t destHeight;
    int32_t viewportWidth;
    int32_t viewportHeight;
};

class NativeGlesPresenter {
public:
    NativeGlesPresenter();
    ~NativeGlesPresenter();

    // Non-copyable
    NativeGlesPresenter(const NativeGlesPresenter&) = delete;
    NativeGlesPresenter& operator=(const NativeGlesPresenter&) = delete;

    bool onSurfaceCreated(ANativeWindow* window);
    void onSurfaceChanged(int width, int height);
    void onSurfaceDestroyed();
    void release();

    bool present(const int32_t* pixels, int width, int height,
                 int destX, int destY, int destWidth, int destHeight,
                 int viewportWidth, int viewportHeight);

    bool presentRgba(const uint8_t* rgba, int width, int height, int strideBytes,
                     int destX, int destY, int destWidth, int destHeight,
                     int viewportWidth, int viewportHeight);

    static constexpr int RESULT_PRESENTED = 1;
    static constexpr int RESULT_FAILED = 0;
    static constexpr int RESULT_RETRY_TORN = -1;

    bool presentRgbaDirty(const uint8_t* pixels, int32_t width, int32_t height, int32_t strideBytes,
                          int32_t dirtyX, int32_t dirtyY, int32_t dirtyWidth, int32_t dirtyHeight,
                          const ViewportRect& viewport);

    int presentRgbaDirtySeqlock(const uint8_t* pixels, int32_t width, int32_t height, int32_t strideBytes,
                                int32_t dirtyX, int32_t dirtyY, int32_t dirtyWidth, int32_t dirtyHeight,
                                const ViewportRect& viewport,
                                const uint64_t* seqPtr, uint64_t expectedWriteSeq);

    void clear(int32_t argbColor);

    bool isReady() const { return isReady_; }
    float getLastPresentTimeMs() const { return lastPresentTimeMs_; }

    // Additive accessors for HostCompositor multi-layer base texture sharing
    EGLDisplay eglDisplay() const { return eglDisplay_; }
    EGLSurface eglSurface() const { return eglSurface_; }
    EGLContext eglContext() const { return eglContext_; }
    GLuint targetTexture() const { return targetTexture_; }
    int textureWidth() const { return textureWidth_; }
    int textureHeight() const { return textureHeight_; }
    ViewportRect lastViewport() const { return lastViewport_; }
    int surfaceWidth() const { return surfaceWidth_; }
    int surfaceHeight() const { return surfaceHeight_; }
    bool drawBaseLayerInCurrentContext(int viewportWidth, int viewportHeight);
    bool flushDeferredSwap();
    void setDeferSwap(bool defer) { deferSwap_ = defer; }

private:
    bool initEgl();
    void terminateEgl();
    bool initGlProgram();
    void deleteGlResources();
    bool ensurePboAndTexture(int width, int height, size_t requiredBytes);
    bool presentInternal(const void* pixels, int width, int height, int strideBytes, bool isArgb,
                         int destX, int destY, int destWidth, int destHeight,
                         int viewportWidth, int viewportHeight);
    bool uploadAndRenderPbo(int pboSlot, int uploadX, int uploadY, int uploadWidth, int uploadHeight,
                            int destX, int destY, int destWidth, int destHeight,
                            int viewportWidth, int viewportHeight);

    ANativeWindow* window_ = nullptr;
    EGLDisplay eglDisplay_ = EGL_NO_DISPLAY;
    EGLSurface eglSurface_ = EGL_NO_SURFACE;
    EGLContext eglContext_ = EGL_NO_CONTEXT;
    EGLConfig eglConfig_ = nullptr;

    int surfaceWidth_ = 0;
    int surfaceHeight_ = 0;

    // GL shader program and uniforms
    GLuint program_ = 0;
    GLint posLoc_ = -1;
    GLint texCoordLoc_ = -1;
    GLint samplerLoc_ = -1;
    GLuint vbo_ = 0;

    // Target texture for display
    GLuint targetTexture_ = 0;
    int textureWidth_ = 0;
    int textureHeight_ = 0;
    ViewportRect lastViewport_{0, 0, 0, 0, 0, 0};

    // Ping-pong PBO streaming buffers
    GLuint pboIds_[2] = {0, 0};
    int pboIndex_ = 0;
    bool pboInitialized_ = false;
    size_t pboCapacityBytes_ = 0;
    bool firstFrame_ = true;
    bool needGlErrorCheck_ = true;

    bool isReady_ = false;
    bool deferSwap_ = false;
    float lastPresentTimeMs_ = 0.0f;
};

} // namespace orchestella

#endif // ORCHESTELLA_NATIVE_GLES_PRESENTER_H
