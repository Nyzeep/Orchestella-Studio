// SPDX-License-Identifier: GPL-3.0-or-later
// Host Android NDK JNI bridge for zero-copy read-only mmap and acquire-ordered
// header loads on the Guest->Host USHM v1 ring buffer (W04.10).

#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

namespace {

constexpr jlong kMaxMmapBytes = 256LL * 1024LL * 1024LL; // 256 MiB hard upper bound

bool validateShmFd(int fd, jlong sizeBytes) {
    struct stat st {};
    if (fstat(fd, &st) != 0) {
        return false;
    }
    if (!S_ISREG(st.st_mode)) {
        return false;
    }
    if ((st.st_mode & 0077) != 0) {
        return false;
    }
    if (st.st_size < static_cast<off_t>(sizeBytes)) {
        return false;
    }
    return true;
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_io_github_nyzeep_orchestella_UmlShmNativeBridge_nativeOpenReadOnlyNoFollow(
        JNIEnv* env, jclass /*clazz*/, jstring pathStr, jlong minSizeBytes) {
    if (pathStr == nullptr || minSizeBytes <= 0 || minSizeBytes > kMaxMmapBytes) {
        return -1;
    }
    const char* path = env->GetStringUTFChars(pathStr, nullptr);
    if (path == nullptr) {
        return -1;
    }
    int fd = open(path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    env->ReleaseStringUTFChars(pathStr, path);
    if (fd < 0) {
        return -1;
    }
    if (!validateShmFd(fd, minSizeBytes)) {
        close(fd);
        return -1;
    }
    return static_cast<jint>(fd);
}

JNIEXPORT void JNICALL
Java_io_github_nyzeep_orchestella_UmlShmNativeBridge_nativeCloseFd(
        JNIEnv* /*env*/, jclass /*clazz*/, jint fd) {
    if (fd >= 0) {
        close(fd);
    }
}

JNIEXPORT jlong JNICALL
Java_io_github_nyzeep_orchestella_UmlShmNativeBridge_nativeMapReadOnly(
        JNIEnv* /*env*/, jclass /*clazz*/, jint fd, jlong sizeBytes) {
    if (fd < 0 || sizeBytes <= 0 || sizeBytes > kMaxMmapBytes) {
        return 0;
    }
    if (!validateShmFd(fd, sizeBytes)) {
        return 0;
    }
    void* mapped = mmap(nullptr, static_cast<size_t>(sizeBytes), PROT_READ, MAP_SHARED, fd, 0);
    if (mapped == MAP_FAILED || mapped == nullptr) {
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(mapped));
}

JNIEXPORT jobject JNICALL
Java_io_github_nyzeep_orchestella_UmlShmNativeBridge_nativeWrapDirectBuffer(
        JNIEnv* env, jclass /*clazz*/, jlong address, jlong sizeBytes) {
    if (address == 0 || sizeBytes <= 0 || sizeBytes > kMaxMmapBytes) {
        return nullptr;
    }
    void* ptr = reinterpret_cast<void*>(static_cast<uintptr_t>(address));
    return env->NewDirectByteBuffer(ptr, sizeBytes);
}

JNIEXPORT jint JNICALL
Java_io_github_nyzeep_orchestella_UmlShmNativeBridge_nativeUnmap(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong address, jlong sizeBytes) {
    if (address == 0 || sizeBytes <= 0 || sizeBytes > kMaxMmapBytes) {
        return EINVAL;
    }
    void* ptr = reinterpret_cast<void*>(static_cast<uintptr_t>(address));
    if (munmap(ptr, static_cast<size_t>(sizeBytes)) != 0) {
        int err = errno;
        return err != 0 ? static_cast<jint>(err) : EIO;
    }
    return 0;
}

JNIEXPORT jlong JNICALL
Java_io_github_nyzeep_orchestella_UmlShmNativeBridge_nativeLoadAcquireLong(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong address, jint byteOffset, jlong capacity) {
    if (address == 0 || byteOffset < 0 || (byteOffset & 7) != 0
        || capacity < 8 || static_cast<int64_t>(byteOffset) + 8 > capacity) {
        return 0;
    }
    const auto* ptr = reinterpret_cast<const uint64_t*>(
        static_cast<uintptr_t>(address) + static_cast<size_t>(byteOffset));
    return static_cast<jlong>(__atomic_load_n(ptr, __ATOMIC_ACQUIRE));
}

JNIEXPORT jint JNICALL
Java_io_github_nyzeep_orchestella_UmlShmNativeBridge_nativeLoadAcquireInt(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong address, jint byteOffset, jlong capacity) {
    if (address == 0 || byteOffset < 0 || (byteOffset & 3) != 0
        || capacity < 4 || static_cast<int64_t>(byteOffset) + 4 > capacity) {
        return 0;
    }
    const auto* ptr = reinterpret_cast<const uint32_t*>(
        static_cast<uintptr_t>(address) + static_cast<size_t>(byteOffset));
    return static_cast<jint>(__atomic_load_n(ptr, __ATOMIC_ACQUIRE));
}

} // extern "C"
