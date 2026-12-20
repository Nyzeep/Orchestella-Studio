/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <array>
#include <new>
#include <string>

#include "graphics/host_compositor.h"
#include "graphics/native_gles_presenter.h"

namespace {

std::string jstringToStdString(JNIEnv* env, jstring s) {
    if (!env || !s) return {};
    const char* utf = env->GetStringUTFChars(s, nullptr);
    if (!utf) return {};
    std::string out(utf);
    env->ReleaseStringUTFChars(s, utf);
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeCreate(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    auto* comp = new orchestella::HostCompositor();
    return reinterpret_cast<jlong>(comp);
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeDestroy(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle != 0) {
        auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
        delete comp;
    }
}

JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeStartSocket(
    JNIEnv* env, jclass /*clazz*/, jlong handle, jstring socketPath, jstring expectedToken) {
    if (handle == 0 || socketPath == nullptr || expectedToken == nullptr) {
        return JNI_FALSE;
    }
    auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
    std::string path = jstringToStdString(env, socketPath);
    std::string token = jstringToStdString(env, expectedToken);
    return comp->startSocket(path, token) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeStopSocket(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle != 0) {
        auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
        comp->stopSocket();
    }
}

JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeOnSurfaceCreated(
    JNIEnv* env, jclass /*clazz*/, jlong handle, jobject surface) {
    if (handle == 0 || surface == nullptr) {
        return JNI_FALSE;
    }
    auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (window == nullptr) {
        return JNI_FALSE;
    }
    return comp->onSurfaceCreated(window) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeOnSurfaceChanged(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle, jint width, jint height) {
    if (handle != 0) {
        auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
        comp->onSurfaceChanged(width, height);
    }
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeOnSurfaceDestroyed(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle != 0) {
        auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
        comp->onSurfaceDestroyed();
    }
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeOnSharedGlContextLost(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle != 0) {
        auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
        comp->onSharedGlContextLost();
    }
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeUpdateSceneLayer(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle, jlong surfaceId, jint zOrder,
    jint x, jint y, jint w, jint h,
    jint cropX, jint cropY, jint cropW, jint cropH,
    jint transform, jfloat alpha, jboolean visible) {
    if (handle != 0) {
        auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
        comp->updateSceneLayer(
            static_cast<uint64_t>(surfaceId), zOrder,
            x, y, w, h, cropX, cropY, cropW, cropH,
            transform, alpha, visible == JNI_TRUE);
    }
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeApplySceneLayers(
    JNIEnv* env, jclass /*clazz*/, jlong handle,
    jlongArray surfaceIds, jintArray ints, jfloatArray alphas, jbooleanArray visibles) {
    if (!handle || !surfaceIds || !ints || !alphas || !visibles) return;
    auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
    const jsize count = env->GetArrayLength(surfaceIds);
    if (env->ExceptionCheck() || count > static_cast<jsize>(VKREM_COMP_MAX_SURFACES)) return;
    if (env->GetArrayLength(ints) != count * 10 || env->ExceptionCheck() ||
        env->GetArrayLength(alphas) != count || env->ExceptionCheck() ||
        env->GetArrayLength(visibles) != count || env->ExceptionCheck()) return;
    if (count == 0) {
        comp->applySceneLayers({});
        return;
    }
    std::array<jlong, VKREM_COMP_MAX_SURFACES> ids;
    std::array<jint, VKREM_COMP_MAX_SURFACES * 10u> intBuf;
    std::array<jfloat, VKREM_COMP_MAX_SURFACES> alphaBuf;
    std::array<jboolean, VKREM_COMP_MAX_SURFACES> visBuf;
    env->GetLongArrayRegion(surfaceIds, 0, count, ids.data());
    if (env->ExceptionCheck()) return;
    env->GetIntArrayRegion(ints, 0, count * 10, intBuf.data());
    if (env->ExceptionCheck()) return;
    env->GetFloatArrayRegion(alphas, 0, count, alphaBuf.data());
    if (env->ExceptionCheck()) return;
    env->GetBooleanArrayRegion(visibles, 0, count, visBuf.data());
    if (env->ExceptionCheck()) return;

    std::vector<orchestella::SceneLayerMeta> layers;
    try {
        layers.reserve(static_cast<size_t>(count));
    } catch (const std::bad_alloc&) {
        // Leave the last complete scene intact. C++ exceptions cannot cross JNI.
        jclass error = env->FindClass("java/lang/OutOfMemoryError");
        if (error) env->ThrowNew(error, "Unable to allocate compositor scene");
        return;
    }
    for (jsize i = 0; i < count; ++i) {
        if (ids[static_cast<size_t>(i)] <= 0) return;
        size_t base = static_cast<size_t>(i) * 10u;
        orchestella::SceneLayerMeta m;
        m.surfaceId = static_cast<uint64_t>(ids[static_cast<size_t>(i)]);
        m.zOrder = intBuf[base + 0u];
        m.x = intBuf[base + 1u];
        m.y = intBuf[base + 2u];
        m.w = intBuf[base + 3u];
        m.h = intBuf[base + 4u];
        m.cropX = intBuf[base + 5u];
        m.cropY = intBuf[base + 6u];
        m.cropW = intBuf[base + 7u];
        m.cropH = intBuf[base + 8u];
        m.transform = intBuf[base + 9u];
        m.alpha = alphaBuf[static_cast<size_t>(i)];
        m.visible = (visBuf[static_cast<size_t>(i)] == JNI_TRUE);
        layers.push_back(m);
    }
    comp->applySceneLayers(std::move(layers));
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeClearSceneLayers(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle != 0) {
        auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
        comp->clearSceneLayers();
    }
}

JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeHasActiveLayers(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle == 0) {
        return JNI_FALSE;
    }
    auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
    return comp->hasActiveLayers() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeRenderCompositeFrame(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle, jlong shmPresenterHandle,
    jint viewportW, jint viewportH) {
    if (handle == 0) {
        return -1;
    }
    auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
    auto* shm = (shmPresenterHandle != 0)
        ? reinterpret_cast<orchestella::NativeGlesPresenter*>(shmPresenterHandle)
        : nullptr;
    return static_cast<jint>(comp->renderCompositeFrame(shm, viewportW, viewportH));
}

JNIEXPORT jlong JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeWaitForFrame(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle, jlong lastSeenSeq, jint timeoutMs) {
    if (handle == 0) {
        return -1;
    }
    auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
    return static_cast<jlong>(comp->waitForIncomingFrame(static_cast<int64_t>(lastSeenSeq), timeoutMs));
}

JNIEXPORT jlongArray JNICALL
Java_io_github_nyzeep_orchestella_HostCompositorBridge_nativeGetStats(
    JNIEnv* env, jclass /*clazz*/, jlong handle) {
    jlongArray arr = env->NewLongArray(5);
    if (!arr) return nullptr;
    jlong vals[5] = {0, 0, 0, 0, 0};
    if (handle != 0) {
        auto* comp = reinterpret_cast<orchestella::HostCompositor*>(handle);
        auto st = comp->getStats();
        vals[0] = static_cast<jlong>(st.compositeFrames);
        vals[1] = static_cast<jlong>(st.activeLayers);
        vals[2] = static_cast<jlong>(st.ahbCacheHits);
        vals[3] = static_cast<jlong>(st.ahbErrors);
        vals[4] = static_cast<jlong>(st.lastAcquireLatencyUs);
    }
    env->SetLongArrayRegion(arr, 0, 5, vals);
    return arr;
}

} // extern "C"
