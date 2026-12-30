// SPDX-License-Identifier: GPL-3.0-or-later
// Isolated QA only. Each test is a fresh, ordinary app child process.
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>

static const char *inspect_gpu(VkPhysicalDevice gpu) {
    VkPhysicalDeviceProperties props;
    vkGetPhysicalDeviceProperties(gpu, &props);
    uint32_t count = 0;
    if (vkEnumerateDeviceExtensionProperties(gpu, NULL, &count, NULL) || !count || count > 4096)
        return "vk_extensions";
    VkExtensionProperties *ext = calloc(count, sizeof(*ext));
    if (!ext) return "vk_memory";
    if (vkEnumerateDeviceExtensionProperties(gpu, NULL, &count, ext)) {
        free(ext);
        return "vk_extensions";
    }
    int clip = 0, driver = props.apiVersion >= VK_API_VERSION_1_2, ahb = 0;
    for (uint32_t i = 0; i < count; ++i) {
        const char *name = ext[i].extensionName;
        if (!strcmp(name, VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME)) clip = 1;
        if (!strcmp(name, VK_KHR_DRIVER_PROPERTIES_EXTENSION_NAME)) driver = 1;
        if (!strcmp(name, "VK_ANDROID_external_memory_android_hardware_buffer")) ahb = 1;
    }
    free(ext);
    VkPhysicalDeviceDriverProperties info = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES};
    VkPhysicalDeviceProperties2 p = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, .pNext = &info};
    if (driver && props.apiVersion >= VK_API_VERSION_1_1) vkGetPhysicalDeviceProperties2(gpu, &p);
    VkPhysicalDeviceDepthClipEnableFeaturesEXT depth = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT};
    VkPhysicalDeviceFeatures2 features = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2,
                                          .pNext = clip ? &depth : NULL};
    vkGetPhysicalDeviceFeatures2(gpu, &features);
    printf("vk_%u.%u.%u_type_%u_driver_%u_version_%u_turnip_%u_clip_%u_%u_clamp_%u_geometry_%u_point_%u_ahb_%u\n",
           VK_VERSION_MAJOR(props.apiVersion), VK_VERSION_MINOR(props.apiVersion),
           VK_VERSION_PATCH(props.apiVersion), props.deviceType, info.driverID, props.driverVersion,
           info.driverID == VK_DRIVER_ID_MESA_TURNIP,
           clip, depth.depthClipEnable, features.features.depthClamp, features.features.geometryShader,
           features.features.shaderTessellationAndGeometryPointSize, ahb);
    return NULL;
}

static const char *vulkan(void) {
    // Use only the public platform loader. Never use an unverified external ICD.
    VkApplicationInfo app = {.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .apiVersion = VK_API_VERSION_1_1};
    VkInstanceCreateInfo cfg = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &app};
    VkInstance instance;
    if (vkCreateInstance(&cfg, NULL, &instance)) return "vk_instance";
    uint32_t count = 1;
    VkPhysicalDevice gpu;
    const char *result = "vk_no_unique_gpu";
    if (vkEnumeratePhysicalDevices(instance, &count, &gpu) == VK_SUCCESS && count == 1)
        result = inspect_gpu(gpu);
    vkDestroyInstance(instance, NULL);
    return result;
}

#ifdef __ANDROID__
#include <android/hardware_buffer.h>
#include <errno.h>
#include <fcntl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>

static const char *kgsl(void) {
    int fd = open("/dev/kgsl-3d0", O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) {
        if (errno == ENOENT) return "kgsl_absent";
        if (errno == EACCES || errno == EPERM) return "kgsl_denied";
        return "kgsl_open_failed";
    }
    struct stat s;
    int valid = fstat(fd, &s) == 0 && S_ISCHR(s.st_mode);
    close(fd);
    return valid ? "kgsl_read_only" : "kgsl_not_character";
}

enum { W = 800, H = 448 };

static uint32_t pattern(uint32_t x, uint32_t y) {
    return (x * 0x10663u + y * 0x032749u) ^ (y << 24) ^ (x << 16);
}

static int extension(const char *list, const char *name) {
    size_t n = strlen(name);
    if (!list) return 0;
    for (const char *p = list; (p = strstr(p, name)); p += n)
        if ((p == list || p[-1] == ' ') && (!p[n] || p[n] == ' ')) return 1;
    return 0;
}

static const char *read_image(EGLDisplay dpy, EGLContext ctx, AHardwareBuffer *buffer) {
    const char *ext = eglQueryString(dpy, EGL_EXTENSIONS);
    if (!extension(ext, "EGL_ANDROID_get_native_client_buffer") ||
        !extension(ext, "EGL_ANDROID_image_native_buffer") || !extension(ext, "EGL_KHR_image_base") ||
        !extension((const char *)glGetString(GL_EXTENSIONS), "GL_OES_EGL_image"))
        return "ahb_egl_extension";
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC client =
        (PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC)eglGetProcAddress("eglGetNativeClientBufferANDROID");
    PFNEGLCREATEIMAGEKHRPROC create = (PFNEGLCREATEIMAGEKHRPROC)eglGetProcAddress("eglCreateImageKHR");
    PFNEGLDESTROYIMAGEKHRPROC destroy = (PFNEGLDESTROYIMAGEKHRPROC)eglGetProcAddress("eglDestroyImageKHR");
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC bind =
        (PFNGLEGLIMAGETARGETTEXTURE2DOESPROC)eglGetProcAddress("glEGLImageTargetTexture2DOES");
    if (!client || !create || !destroy || !bind) return "ahb_egl_entry";
    EGLClientBuffer native = client(buffer);
    if (!native) return "ahb_client";
    const EGLint attrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    EGLImageKHR image = create(dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, native, attrs);
    if (image == EGL_NO_IMAGE_KHR) return "ahb_import";
    const char *result = "ahb_framebuffer";
    GLuint tex = 0, fbo = 0;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    bind(GL_TEXTURE_2D, image);
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE && glGetError() == GL_NO_ERROR) {
        uint32_t *pixels = calloc(W * H, sizeof(*pixels));
        result = "ahb_readback";
        if (pixels) {
            glReadPixels(0, 0, W, H, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
            if (glGetError() == GL_NO_ERROR && eglGetCurrentContext() == ctx) {
                unsigned mismatch = 0;
                for (unsigned y = 0; y < H; y++)
                    for (unsigned x = 0; x < W; x++)
                        mismatch += pixels[y * W + x] != pattern(x, y);
                result = mismatch ? "ahb_mismatch" : "ahb_host_rgba8_exact";
            }
            free(pixels);
        }
    }
    glDeleteFramebuffers(1, &fbo);
    glDeleteTextures(1, &tex);
    destroy(dpy, image);
    return result;
}

static const char *import_buffer(AHardwareBuffer *buffer) {
    EGLDisplay dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (dpy == EGL_NO_DISPLAY || !eglInitialize(dpy, NULL, NULL)) return "ahb_display";
    EGLConfig config;
    EGLint count;
    const EGLint attrs[] = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_NONE};
    const EGLint size[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
    const char *result = "ahb_context";
    if (eglChooseConfig(dpy, attrs, &config, 1, &count) && count == 1) {
        EGLContext ctx = eglCreateContext(dpy, config, EGL_NO_CONTEXT, version);
        EGLSurface surface = eglCreatePbufferSurface(dpy, config, size);
        if (ctx != EGL_NO_CONTEXT && surface != EGL_NO_SURFACE && eglMakeCurrent(dpy, surface, surface, ctx)) {
            result = read_image(dpy, ctx, buffer);
            eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        }
        if (surface != EGL_NO_SURFACE) eglDestroySurface(dpy, surface);
        if (ctx != EGL_NO_CONTEXT) eglDestroyContext(dpy, ctx);
    }
    eglTerminate(dpy);
    return result;
}

static const char *hardware_buffer(void) {
    AHardwareBuffer_Desc desc = {.width = W, .height = H, .layers = 1,
        .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
        .usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                 AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER};
    if (!AHardwareBuffer_isSupported(&desc)) return "ahb_format";
    AHardwareBuffer *src = NULL, *clone = NULL;
    if (AHardwareBuffer_allocate(&desc, &src)) return "ahb_allocate";
    AHardwareBuffer_describe(src, &desc);
    const char *result = "ahb_layout";
    if (desc.width == W && desc.height == H && desc.layers == 1 && desc.stride >= W &&
        desc.format == AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM) {
        void *data = NULL;
        result = "ahb_lock";
        if (!AHardwareBuffer_lock(src, AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY, -1, NULL, &data)) {
            for (unsigned y = 0; y < H; y++)
                for (unsigned x = 0; x < W; x++)
                    ((uint32_t *)data)[(size_t)y * desc.stride + x] = pattern(x, y);
            int sockets[2];
            result = "ahb_transfer";
            // Synchronous unlock. Send the complete typed handle, never guess gralloc metadata.
            if (!AHardwareBuffer_unlock(src, NULL) &&
                !socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sockets)) {
                if (!AHardwareBuffer_sendHandleToUnixSocket(src, sockets[0]) &&
                    !AHardwareBuffer_recvHandleFromUnixSocket(sockets[1], &clone))
                    result = import_buffer(clone);
                close(sockets[0]);
                close(sockets[1]);
            }
        }
    }
    if (clone) AHardwareBuffer_release(clone);
    AHardwareBuffer_release(src);
    return result;
}
#endif

int main(int argc, char **argv) {
    if (argc != 2) return 2;
    const char *result;
    if (!strcmp(argv[1], "vk")) result = vulkan();
#ifdef __ANDROID__
    else if (!strcmp(argv[1], "kgsl")) result = kgsl();
    else if (!strcmp(argv[1], "ahb")) result = hardware_buffer();
#endif
    else return 2;
    if (result) puts(result);
    return 0;
}
