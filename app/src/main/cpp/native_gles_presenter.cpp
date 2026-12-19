#include <jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include "graphics/native_gles_presenter.h"

extern "C" {

JNIEXPORT jlong JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativeCreate(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    auto* presenter = new orchestella::NativeGlesPresenter();
    return reinterpret_cast<jlong>(presenter);
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativeRelease(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle != 0) {
        auto* presenter = reinterpret_cast<orchestella::NativeGlesPresenter*>(handle);
        delete presenter;
    }
}

JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativeOnSurfaceCreated(
    JNIEnv* env, jclass /*clazz*/, jlong handle, jobject surface) {
    if (handle == 0 || surface == nullptr) {
        return JNI_FALSE;
    }
    auto* presenter = reinterpret_cast<orchestella::NativeGlesPresenter*>(handle);
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (window == nullptr) {
        return JNI_FALSE;
    }
    return presenter->onSurfaceCreated(window) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativeOnSurfaceChanged(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle, jint width, jint height) {
    if (handle != 0) {
        auto* presenter = reinterpret_cast<orchestella::NativeGlesPresenter*>(handle);
        presenter->onSurfaceChanged(width, height);
    }
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativeOnSurfaceDestroyed(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle != 0) {
        auto* presenter = reinterpret_cast<orchestella::NativeGlesPresenter*>(handle);
        presenter->onSurfaceDestroyed();
    }
}

JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativePresent(
    JNIEnv* env, jclass /*clazz*/, jlong handle, jintArray pixels,
    jint width, jint height, jint destX, jint destY,
    jint destWidth, jint destHeight, jint viewportWidth, jint viewportHeight) {
    if (handle == 0 || pixels == nullptr || width <= 0 || height <= 0 || width > 4096 || height > 4096
        || static_cast<int64_t>(width) * height > 4194304
        || env->GetArrayLength(pixels) < static_cast<int64_t>(width) * height) return JNI_FALSE;
    auto* presenter = reinterpret_cast<orchestella::NativeGlesPresenter*>(handle);
    jint* data = env->GetIntArrayElements(pixels, nullptr);
    if (data == nullptr) return JNI_FALSE;
    bool presented = presenter->present(reinterpret_cast<const int32_t*>(data), width, height,
                                       destX, destY, destWidth, destHeight, viewportWidth, viewportHeight);
    env->ReleaseIntArrayElements(pixels, data, JNI_ABORT);
    return presented ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativePresentRgba(
    JNIEnv* env, jclass /*clazz*/, jlong handle, jobject rgbaBuffer, jint offsetBytes,
    jint width, jint height, jint strideBytes, jint destX, jint destY,
    jint destWidth, jint destHeight, jint viewportWidth, jint viewportHeight) {
    if (handle == 0 || rgbaBuffer == nullptr || offsetBytes < 0
        || width <= 0 || height <= 0 || width > 4096 || height > 4096
        || static_cast<int64_t>(width) * height > 4194304
        || strideBytes < static_cast<int64_t>(width) * 4 || (strideBytes & 3) != 0
        || static_cast<int64_t>(strideBytes) * height > 16777216) {
        return JNI_FALSE;
    }
    void* base = env->GetDirectBufferAddress(rgbaBuffer);
    jlong capacity = env->GetDirectBufferCapacity(rgbaBuffer);
    const int64_t requiredBytes = static_cast<int64_t>(strideBytes) * height;
    if (base == nullptr || capacity < static_cast<int64_t>(offsetBytes) + requiredBytes) {
        return JNI_FALSE;
    }
    auto* presenter = reinterpret_cast<orchestella::NativeGlesPresenter*>(handle);
    const auto* rgba = static_cast<const uint8_t*>(base) + offsetBytes;
    bool presented = presenter->presentRgba(
            rgba, width, height, strideBytes,
            destX, destY, destWidth, destHeight, viewportWidth, viewportHeight);
    return presented ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativePresentRgbaDirty(
    JNIEnv* env, jclass /*clazz*/, jlong handle, jobject rgbaBuffer, jint offsetBytes,
    jint width, jint height, jint strideBytes,
    jint dirtyX, jint dirtyY, jint dirtyWidth, jint dirtyHeight,
    jint destX, jint destY, jint destWidth, jint destHeight,
    jint viewportWidth, jint viewportHeight) {
    if (handle == 0 || rgbaBuffer == nullptr || offsetBytes < 0
        || width <= 0 || height <= 0 || width > 4096 || height > 4096
        || static_cast<int64_t>(width) * height > 4194304
        || strideBytes < static_cast<int64_t>(width) * 4 || (strideBytes & 3) != 0
        || static_cast<int64_t>(strideBytes) * height > 16777216
        || dirtyX < 0 || dirtyY < 0 || dirtyWidth <= 0 || dirtyHeight <= 0
        || static_cast<int64_t>(dirtyX) + dirtyWidth > width
        || static_cast<int64_t>(dirtyY) + dirtyHeight > height) {
        return JNI_FALSE;
    }
    void* base = env->GetDirectBufferAddress(rgbaBuffer);
    jlong capacity = env->GetDirectBufferCapacity(rgbaBuffer);
    const int64_t requiredBytes = static_cast<int64_t>(strideBytes) * height;
    if (base == nullptr || capacity < static_cast<int64_t>(offsetBytes) + requiredBytes) {
        return JNI_FALSE;
    }
    auto* presenter = reinterpret_cast<orchestella::NativeGlesPresenter*>(handle);
    const auto* rgba = static_cast<const uint8_t*>(base) + offsetBytes;
    const orchestella::ViewportRect viewport{
        destX, destY, destWidth, destHeight, viewportWidth, viewportHeight
    };
    bool presented = presenter->presentRgbaDirty(
            rgba, width, height, strideBytes,
            dirtyX, dirtyY, dirtyWidth, dirtyHeight, viewport);
    return presented ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativePresentRgbaDirtySeqlock(
    JNIEnv* env, jclass /*clazz*/, jlong handle, jobject rgbaBuffer, jint offsetBytes,
    jint width, jint height, jint strideBytes,
    jint dirtyX, jint dirtyY, jint dirtyWidth, jint dirtyHeight,
    jint destX, jint destY, jint destWidth, jint destHeight,
    jint viewportWidth, jint viewportHeight,
    jlong shmBaseAddress, jint seqByteOffset, jlong expectedWriteSeq) {
    if (handle == 0 || rgbaBuffer == nullptr || offsetBytes < 0
        || shmBaseAddress == 0 || seqByteOffset < 0 || (seqByteOffset & 7) != 0
        || seqByteOffset > 4096 - 8
        || width <= 0 || height <= 0 || width > 4096 || height > 4096
        || static_cast<int64_t>(width) * height > 4194304
        || strideBytes < static_cast<int64_t>(width) * 4 || (strideBytes & 3) != 0
        || static_cast<int64_t>(strideBytes) * height > 16777216
        || dirtyX < 0 || dirtyY < 0 || dirtyWidth <= 0 || dirtyHeight <= 0
        || static_cast<int64_t>(dirtyX) + dirtyWidth > width
        || static_cast<int64_t>(dirtyY) + dirtyHeight > height) {
        return orchestella::NativeGlesPresenter::RESULT_FAILED;
    }
    if (expectedWriteSeq == 0 || (expectedWriteSeq & 1) != 0) {
        return orchestella::NativeGlesPresenter::RESULT_RETRY_TORN;
    }
    void* base = env->GetDirectBufferAddress(rgbaBuffer);
    jlong capacity = env->GetDirectBufferCapacity(rgbaBuffer);
    const int64_t requiredBytes = static_cast<int64_t>(strideBytes) * height;
    if (base == nullptr || capacity < static_cast<int64_t>(offsetBytes) + requiredBytes) {
        return orchestella::NativeGlesPresenter::RESULT_FAILED;
    }
    auto* presenter = reinterpret_cast<orchestella::NativeGlesPresenter*>(handle);
    const auto* rgba = static_cast<const uint8_t*>(base) + offsetBytes;
    const auto* seqPtr = reinterpret_cast<const uint64_t*>(
        static_cast<uintptr_t>(shmBaseAddress) + static_cast<size_t>(seqByteOffset));
    const orchestella::ViewportRect viewport{
        destX, destY, destWidth, destHeight, viewportWidth, viewportHeight
    };
    return static_cast<jint>(presenter->presentRgbaDirtySeqlock(
            rgba, width, height, strideBytes,
            dirtyX, dirtyY, dirtyWidth, dirtyHeight, viewport,
            seqPtr, static_cast<uint64_t>(expectedWriteSeq)));
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativeSetDeferSwap(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle, jboolean defer) {
    if (handle != 0) {
        auto* presenter = reinterpret_cast<orchestella::NativeGlesPresenter*>(handle);
        presenter->setDeferSwap(defer == JNI_TRUE);
    }
}

JNIEXPORT jboolean JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativeFlushDeferredSwap(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle != 0) {
        auto* presenter = reinterpret_cast<orchestella::NativeGlesPresenter*>(handle);
        return presenter->flushDeferredSwap() ? JNI_TRUE : JNI_FALSE;
    }
    return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativeClear(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle, jint argbColor) {
    if (handle != 0) {
        auto* presenter = reinterpret_cast<orchestella::NativeGlesPresenter*>(handle);
        presenter->clear(argbColor);
    }
}

JNIEXPORT jfloat JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativeGetLastPresentTimeMs(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle != 0) {
        auto* presenter = reinterpret_cast<orchestella::NativeGlesPresenter*>(handle);
        return presenter->getLastPresentTimeMs();
    }
    return 0.0f;
}

JNIEXPORT jstring JNICALL
Java_io_github_nyzeep_orchestella_NativeGlesSurfacePresenter_nativeGetVersion(
    JNIEnv* env, jclass /*clazz*/) {
    return env->NewStringUTF("GLES3-PBO-v1.0");
}

} // extern "C"
