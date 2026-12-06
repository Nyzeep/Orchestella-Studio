/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Included by uml_vk_guest_icd.c — Guest-Side Wayland WSI (VK_KHR_surface,
 * VK_KHR_wayland_surface, VK_KHR_get_surface_capabilities2, VK_KHR_swapchain).
 *
 * Lazily dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL) ONLY when
 * vkCreateWaylandSurfaceKHR is called (zero DT_NEEDED on libwayland-client.so.0).
 * Presents rendered Host VkImages via staging readback (hostfs fast-path) ->
 * Guest memfd wl_shm wl_buffer -> wl_surface_attach + damage + commit. */

#include <dlfcn.h>
#include <sys/mman.h>
#include <sys/syscall.h>

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001u
#endif

/* Opaque Wayland C ABI forward declarations (zero wayland-client.h dependency) */
struct wl_proxy;
struct wl_event_queue;
struct wl_interface;
struct wl_registry;
struct wl_shm;
struct wl_shm_pool;
struct wl_buffer;

/* Wayland wire opcodes verified against libwayland-client.so.0 */
#define WL_DISPLAY_GET_REGISTRY_OP       1u /* (n) */
#define WL_REGISTRY_BIND_OP              0u /* (usun) */
#define WL_SHM_CREATE_POOL_OP            0u /* (nhi) */
#define WL_SHM_POOL_CREATE_BUFFER_OP     0u /* (niiiiu) */
#define WL_SHM_POOL_DESTROY_OP           1u /* () */
#define WL_BUFFER_DESTROY_OP             0u /* () */
#define WL_SURFACE_ATTACH_OP             1u /* (?oii) */
#define WL_SURFACE_DAMAGE_OP             2u /* (iiii) */
#define WL_SURFACE_COMMIT_OP             6u /* () */
#define WL_SURFACE_DAMAGE_BUFFER_OP      9u /* (4iiii) - version >= 4 */

#define WL_SHM_FORMAT_ARGB8888           0u
#define WL_SHM_FORMAT_XRGB8888           1u

typedef struct wl_event_queue *(*PFN_wl_display_create_queue)(struct wl_display *);
typedef void (*PFN_wl_event_queue_destroy)(struct wl_event_queue *);
typedef void *(*PFN_wl_proxy_create_wrapper)(void *);
typedef void (*PFN_wl_proxy_wrapper_destroy)(void *);
typedef void (*PFN_wl_proxy_set_queue)(struct wl_proxy *, struct wl_event_queue *);
typedef struct wl_proxy *(*PFN_wl_proxy_marshal_constructor)(
    struct wl_proxy *, uint32_t, const struct wl_interface *, ...);
typedef struct wl_proxy *(*PFN_wl_proxy_marshal_constructor_versioned)(
    struct wl_proxy *, uint32_t, const struct wl_interface *, uint32_t, ...);
typedef void (*PFN_wl_proxy_marshal)(struct wl_proxy *, uint32_t, ...);
typedef void (*PFN_wl_proxy_destroy)(struct wl_proxy *);
typedef int (*PFN_wl_proxy_add_listener)(struct wl_proxy *, void (**)(void), void *);
typedef uint32_t (*PFN_wl_proxy_get_version)(struct wl_proxy *);
typedef int (*PFN_wl_display_roundtrip_queue)(struct wl_display *, struct wl_event_queue *);
typedef int (*PFN_wl_display_dispatch_queue_pending)(struct wl_display *, struct wl_event_queue *);
typedef int (*PFN_wl_display_flush)(struct wl_display *);

typedef struct WlClientApi {
    bool                                       loaded;
    bool                                       failed;
    void                                      *lib;
    PFN_wl_display_create_queue                display_create_queue;
    PFN_wl_event_queue_destroy                 event_queue_destroy;
    PFN_wl_proxy_create_wrapper                proxy_create_wrapper;
    PFN_wl_proxy_wrapper_destroy               proxy_wrapper_destroy;
    PFN_wl_proxy_set_queue                     proxy_set_queue;
    PFN_wl_proxy_marshal_constructor           proxy_marshal_constructor;
    PFN_wl_proxy_marshal_constructor_versioned proxy_marshal_constructor_versioned;
    PFN_wl_proxy_marshal                       proxy_marshal;
    PFN_wl_proxy_destroy                       proxy_destroy;
    PFN_wl_proxy_add_listener                  proxy_add_listener;
    PFN_wl_proxy_get_version                   proxy_get_version;
    PFN_wl_display_roundtrip_queue             display_roundtrip_queue;
    PFN_wl_display_dispatch_queue_pending      display_dispatch_queue_pending;
    PFN_wl_display_flush                       display_flush;
    const struct wl_interface                 *registry_interface;
    const struct wl_interface                 *shm_interface;
    const struct wl_interface                 *shm_pool_interface;
    const struct wl_interface                 *buffer_interface;
} WlClientApi;

static pthread_mutex_t g_wl_lock = PTHREAD_MUTEX_INITIALIZER;
static WlClientApi     g_wl;

static bool wl_api_ensure_loaded(void) {
    pthread_mutex_lock(&g_wl_lock);
    if (g_wl.loaded) {
        pthread_mutex_unlock(&g_wl_lock);
        return true;
    }
    if (g_wl.failed) {
        pthread_mutex_unlock(&g_wl_lock);
        return false;
    }
    void *lib = dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        g_wl.failed = true;
        pthread_mutex_unlock(&g_wl_lock);
        return false;
    }
#define WL_SYM(field, name) do { \
    *(void **)(&g_wl.field) = dlsym(lib, #name); \
    if (!g_wl.field) { dlclose(lib); memset(&g_wl, 0, sizeof(g_wl)); g_wl.failed = true; pthread_mutex_unlock(&g_wl_lock); return false; } \
} while (0)
    WL_SYM(display_create_queue, wl_display_create_queue);
    WL_SYM(event_queue_destroy, wl_event_queue_destroy);
    WL_SYM(proxy_create_wrapper, wl_proxy_create_wrapper);
    WL_SYM(proxy_wrapper_destroy, wl_proxy_wrapper_destroy);
    WL_SYM(proxy_set_queue, wl_proxy_set_queue);
    WL_SYM(proxy_marshal_constructor, wl_proxy_marshal_constructor);
    WL_SYM(proxy_marshal_constructor_versioned, wl_proxy_marshal_constructor_versioned);
    WL_SYM(proxy_marshal, wl_proxy_marshal);
    WL_SYM(proxy_destroy, wl_proxy_destroy);
    WL_SYM(proxy_add_listener, wl_proxy_add_listener);
    WL_SYM(proxy_get_version, wl_proxy_get_version);
    WL_SYM(display_roundtrip_queue, wl_display_roundtrip_queue);
    WL_SYM(display_dispatch_queue_pending, wl_display_dispatch_queue_pending);
    WL_SYM(display_flush, wl_display_flush);
    WL_SYM(registry_interface, wl_registry_interface);
    WL_SYM(shm_interface, wl_shm_interface);
    WL_SYM(shm_pool_interface, wl_shm_pool_interface);
    WL_SYM(buffer_interface, wl_buffer_interface);
#undef WL_SYM
    g_wl.lib = lib;
    g_wl.loaded = true;
    pthread_mutex_unlock(&g_wl_lock);
    return true;
}

#define ICD_WL_SURFACE_MAGIC   0x4F574C53u /* "OWLS" */
#define ICD_SWAPCHAIN_MAX_IMGS 8u

typedef struct WsiWlState {
    struct wl_display     *display;
    struct wl_surface     *surface;
    struct wl_event_queue *wl_queue;
    struct wl_display     *wl_display_wrapper;
    struct wl_registry    *wl_registry;
    struct wl_shm         *wl_shm;
    bool                   has_argb8888;
    bool                   has_xrgb8888;
} WsiWlState;

typedef struct IcdWaylandSurface {
    VkIcdSurfaceWayland    base; /* Must be first for Khronos Loader VkIcdSurfaceBase ABI */
    uint32_t               magic;
    IcdInstance           *inst;
} IcdWaylandSurface;

typedef struct WlShmListener {
    void (*format)(void *data, struct wl_shm *wl_shm, uint32_t format);
} WlShmListener;

typedef struct WlRegistryListener {
    void (*global)(void *data, struct wl_registry *wl_registry,
                   uint32_t name, const char *interface, uint32_t version);
    void (*global_remove)(void *data, struct wl_registry *wl_registry, uint32_t name);
} WlRegistryListener;

typedef struct WlBufferListener {
    void (*release)(void *data, struct wl_buffer *wl_buffer);
} WlBufferListener;

static void wsi_shm_format_cb(void *data, struct wl_shm *wl_shm, uint32_t format) {
    (void)wl_shm;
    WsiWlState *s = (WsiWlState *)data;
    if (format == WL_SHM_FORMAT_ARGB8888) s->has_argb8888 = true;
    if (format == WL_SHM_FORMAT_XRGB8888) s->has_xrgb8888 = true;
}

static const WlShmListener g_wsi_shm_listener = {
    .format = wsi_shm_format_cb,
};

static void wsi_registry_global_cb(void *data, struct wl_registry *reg,
                                   uint32_t name, const char *interface, uint32_t version) {
    WsiWlState *s = (WsiWlState *)data;
    if (!s->wl_shm && interface && strcmp(interface, "wl_shm") == 0) {
        uint32_t bind_ver = version >= 1u ? 1u : version;
        struct wl_proxy *p = g_wl.proxy_marshal_constructor_versioned(
            (struct wl_proxy *)reg, WL_REGISTRY_BIND_OP,
            g_wl.shm_interface, bind_ver,
            name, "wl_shm", bind_ver, NULL);
        if (p) {
            s->wl_shm = (struct wl_shm *)p;
            (void)g_wl.proxy_add_listener(p, (void (**)(void))&g_wsi_shm_listener, s);
        }
    }
}

static void wsi_registry_global_remove_cb(void *data, struct wl_registry *reg, uint32_t name) {
    (void)data;
    (void)reg;
    (void)name;
}

static const WlRegistryListener g_wsi_registry_listener = {
    .global = wsi_registry_global_cb,
    .global_remove = wsi_registry_global_remove_cb,
};

static void wsi_wl_state_destroy(WsiWlState *ws);

static bool wsi_wl_state_init(WsiWlState *ws, struct wl_display *display, struct wl_surface *surface) {
    memset(ws, 0, sizeof(*ws));
    if (!display || !surface) return false;
    if (!wl_api_ensure_loaded()) return false;
    ws->display = display;
    ws->surface = surface;
    ws->wl_queue = g_wl.display_create_queue(display);
    if (!ws->wl_queue) return false;
    ws->wl_display_wrapper = (struct wl_display *)g_wl.proxy_create_wrapper(display);
    if (!ws->wl_display_wrapper) {
        g_wl.event_queue_destroy(ws->wl_queue);
        ws->wl_queue = NULL;
        return false;
    }
    g_wl.proxy_set_queue((struct wl_proxy *)ws->wl_display_wrapper, ws->wl_queue);
    struct wl_proxy *reg = g_wl.proxy_marshal_constructor(
        (struct wl_proxy *)ws->wl_display_wrapper, WL_DISPLAY_GET_REGISTRY_OP,
        g_wl.registry_interface, NULL);
    if (!reg) {
        g_wl.proxy_wrapper_destroy(ws->wl_display_wrapper);
        g_wl.event_queue_destroy(ws->wl_queue);
        memset(ws, 0, sizeof(*ws));
        return false;
    }
    ws->wl_registry = (struct wl_registry *)reg;
    (void)g_wl.proxy_add_listener(reg, (void (**)(void))&g_wsi_registry_listener, ws);
    /* Two roundtrips on our private queue: 1) bind wl_shm, 2) receive wl_shm::format events */
    (void)g_wl.display_roundtrip_queue(display, ws->wl_queue);
    if (ws->wl_shm) {
        (void)g_wl.display_roundtrip_queue(display, ws->wl_queue);
        return true;
    }
    wsi_wl_state_destroy(ws);
    return false;
}

static void wsi_wl_state_destroy(WsiWlState *ws) {
    if (!ws || !g_wl.loaded) return;
    if (ws->wl_shm) {
        g_wl.proxy_destroy((struct wl_proxy *)ws->wl_shm);
        ws->wl_shm = NULL;
    }
    if (ws->wl_registry) {
        g_wl.proxy_destroy((struct wl_proxy *)ws->wl_registry);
        ws->wl_registry = NULL;
    }
    if (ws->wl_display_wrapper) {
        g_wl.proxy_wrapper_destroy(ws->wl_display_wrapper);
        ws->wl_display_wrapper = NULL;
    }
    if (ws->wl_queue) {
        g_wl.event_queue_destroy(ws->wl_queue);
        ws->wl_queue = NULL;
    }
}

typedef struct IcdSwapchainImage {
    VkImage           image;
    VkDeviceMemory    image_mem;
    VkBuffer          staging_buf;
    VkDeviceMemory    staging_mem;
    uint64_t          staging_size;
    struct wl_buffer *wl_buffer;
    uint8_t          *shm_pixels;
    size_t            shm_size;
    bool              shm_is_mmap;
    bool              wl_busy;
} IcdSwapchainImage;

typedef struct IcdSwapchain {
    IcdDevice          *dev;
    WsiWlState          wl;
    bool                wl_active;
    bool                force_opaque_alpha;
    uint32_t            width;
    uint32_t            height;
    VkFormat            format;
    bool                needs_rb_swap;
    uint32_t            wl_shm_format;
    uint32_t            image_count;
    uint32_t            next_acquire_idx;
    IcdSwapchainImage   images[ICD_SWAPCHAIN_MAX_IMGS];
    VkCommandPool       cmd_pool;
    uint32_t            cmd_pool_qf;
    VkCommandBuffer     readback_cb;
    VkFence             readback_fence;
    pthread_mutex_t     lock;
} IcdSwapchain;

static void wsi_buffer_release_cb(void *data, struct wl_buffer *wl_buffer) {
    (void)wl_buffer;
    IcdSwapchainImage *im = (IcdSwapchainImage *)data;
    if (im) im->wl_busy = false;
}

static const WlBufferListener g_wsi_buffer_listener = {
    .release = wsi_buffer_release_cb,
};

static int wsi_create_shm_fd(size_t size) {
    int fd = -1;
#ifdef SYS_memfd_create
    fd = (int)syscall(SYS_memfd_create, "orchestella-wsi", (unsigned int)MFD_CLOEXEC);
#endif
    if (fd < 0) {
        char tmpl[] = "/tmp/orchestella-wsi-XXXXXX";
        fd = mkstemp(tmpl);
        if (fd >= 0) {
            unlink(tmpl);
            int flags = fcntl(fd, F_GETFD);
            if (flags >= 0) (void)fcntl(fd, F_SETFD, flags | FD_CLOEXEC);
        }
    }
    if (fd < 0) return -1;
    if (ftruncate(fd, (off_t)size) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static uint32_t wsi_find_mem_type(const VkPhysicalDeviceMemoryProperties *mp,
                                  uint32_t type_bits, VkMemoryPropertyFlags required,
                                  VkMemoryPropertyFlags preferred) {
    uint32_t fallback = UINT32_MAX;
    for (uint32_t i = 0u; i < mp->memoryTypeCount; ++i) {
        if ((type_bits & (1u << i)) == 0u) continue;
        VkMemoryPropertyFlags pf = mp->memoryTypes[i].propertyFlags;
        if ((pf & required) != required) continue;
        if ((pf & preferred) == preferred) return i;
        if (fallback == UINT32_MAX) fallback = i;
    }
    if (fallback != UINT32_MAX) return fallback;
    for (uint32_t i = 0u; i < mp->memoryTypeCount; ++i) {
        if (type_bits & (1u << i)) return i;
    }
    return 0u;
}

static void wsi_swap_rb_inplace(uint8_t *pixels, uint32_t width, uint32_t height, bool force_opaque) {
    size_t count = (size_t)width * (size_t)height;
    for (size_t i = 0u; i < count; ++i) {
        uint8_t *p = pixels + i * 4u;
        uint8_t r = p[0];
        p[0] = p[2];
        p[2] = r;
        if (force_opaque) p[3] = 0xFFu;
    }
}

static void wsi_force_opaque_inplace(uint8_t *pixels, uint32_t width, uint32_t height) {
    size_t count = (size_t)width * (size_t)height;
    for (size_t i = 0u; i < count; ++i) {
        pixels[i * 4u + 3u] = 0xFFu;
    }
}

static IcdQueue *wsi_get_device_queue(IcdDevice *dev) {
    if (!dev) return NULL;
    if (dev->queues) return dev->queues;
    VkQueue q = VK_NULL_HANDLE;
    icd_GetDeviceQueue((VkDevice)dev, dev->primary_qf, 0u, &q);
    return (IcdQueue *)q;
}

static VkResult wsi_ensure_readback_cmd(IcdSwapchain *sc, uint32_t qf) {
    IcdDevice *dev = sc->dev;
    if (sc->cmd_pool != VK_NULL_HANDLE && sc->cmd_pool_qf == qf && sc->readback_cb != VK_NULL_HANDLE) {
        return VK_SUCCESS;
    }
    if (sc->readback_cb != VK_NULL_HANDLE && sc->cmd_pool != VK_NULL_HANDLE) {
        icd_FreeCommandBuffers((VkDevice)dev, sc->cmd_pool, 1u, &sc->readback_cb);
        sc->readback_cb = VK_NULL_HANDLE;
    }
    if (sc->cmd_pool != VK_NULL_HANDLE) {
        icd_DestroyCommandPool((VkDevice)dev, sc->cmd_pool, NULL);
        sc->cmd_pool = VK_NULL_HANDLE;
    }
    VkCommandPoolCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
        .queueFamilyIndex = qf,
    };
    VkResult vr = icd_CreateCommandPool((VkDevice)dev, &cpci, NULL, &sc->cmd_pool);
    if (vr != VK_SUCCESS) return vr;
    sc->cmd_pool_qf = qf;

    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = sc->cmd_pool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1u,
    };
    vr = icd_AllocateCommandBuffers((VkDevice)dev, &cbai, &sc->readback_cb);
    if (vr != VK_SUCCESS) {
        icd_DestroyCommandPool((VkDevice)dev, sc->cmd_pool, NULL);
        sc->cmd_pool = VK_NULL_HANDLE;
        return vr;
    }
    return VK_SUCCESS;
}

/* -------------------------------------------------------------------------
 * VK_KHR_wayland_surface & VK_KHR_surface entrypoints
 * ------------------------------------------------------------------------- */
static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateWaylandSurfaceKHR(
        VkInstance instance, const VkWaylandSurfaceCreateInfoKHR *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkSurfaceKHR *pSurface) {
    (void)pAllocator;
    if (!instance || !pCreateInfo || !pSurface || !pCreateInfo->display || !pCreateInfo->surface) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    IcdWaylandSurface *s = (IcdWaylandSurface *)calloc(1u, sizeof(IcdWaylandSurface));
    if (!s) return VK_ERROR_OUT_OF_HOST_MEMORY;
    s->base.base.platform = VK_ICD_WSI_PLATFORM_WAYLAND;
    s->base.display = pCreateInfo->display;
    s->base.surface = pCreateInfo->surface;
    s->magic = ICD_WL_SURFACE_MAGIC;
    s->inst = (IcdInstance *)instance;
    *pSurface = (VkSurfaceKHR)(uintptr_t)s;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroySurfaceKHR(
        VkInstance instance, VkSurfaceKHR surface, const VkAllocationCallbacks *pAllocator) {
    (void)instance;
    (void)pAllocator;
    if (surface == VK_NULL_HANDLE) return;
    IcdWaylandSurface *s = (IcdWaylandSurface *)(uintptr_t)surface;
    if (s->magic != ICD_WL_SURFACE_MAGIC) return;
    s->magic = 0u;
    free(s);
}

static VKAPI_ATTR VkBool32 VKAPI_CALL icd_GetPhysicalDeviceWaylandPresentationSupportKHR(
        VkPhysicalDevice physicalDevice, uint32_t queueFamilyIndex, struct wl_display *display) {
    (void)physicalDevice;
    (void)queueFamilyIndex;
    return display != NULL ? VK_TRUE : VK_FALSE;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceSurfaceSupportKHR(
        VkPhysicalDevice physicalDevice, uint32_t queueFamilyIndex,
        VkSurfaceKHR surface, VkBool32 *pSupported) {
    (void)physicalDevice;
    (void)queueFamilyIndex;
    (void)surface;
    if (!pSupported) return VK_ERROR_UNKNOWN;
    *pSupported = VK_TRUE;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceSurfaceCapabilitiesKHR(
        VkPhysicalDevice physicalDevice, VkSurfaceKHR surface,
        VkSurfaceCapabilitiesKHR *pSurfaceCapabilities) {
    (void)physicalDevice;
    (void)surface;
    if (!pSurfaceCapabilities) return VK_ERROR_UNKNOWN;
    memset(pSurfaceCapabilities, 0, sizeof(*pSurfaceCapabilities));
    pSurfaceCapabilities->minImageCount = 2u;
    pSurfaceCapabilities->maxImageCount = ICD_SWAPCHAIN_MAX_IMGS;
    /* Wayland surfaces do not prescribe a fixed extent; UINT32_MAX instructs the app to choose. */
    pSurfaceCapabilities->currentExtent.width = 0xFFFFFFFFu;
    pSurfaceCapabilities->currentExtent.height = 0xFFFFFFFFu;
    pSurfaceCapabilities->minImageExtent.width = 1u;
    pSurfaceCapabilities->minImageExtent.height = 1u;
    pSurfaceCapabilities->maxImageExtent.width = 8192u;
    pSurfaceCapabilities->maxImageExtent.height = 8192u;
    pSurfaceCapabilities->maxImageArrayLayers = 1u;
    pSurfaceCapabilities->supportedTransforms = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    pSurfaceCapabilities->currentTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    pSurfaceCapabilities->supportedCompositeAlpha =
        VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR |
        VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR |
        VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
    pSurfaceCapabilities->supportedUsageFlags =
        VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT |
        VK_IMAGE_USAGE_TRANSFER_SRC_BIT |
        VK_IMAGE_USAGE_TRANSFER_DST_BIT |
        VK_IMAGE_USAGE_SAMPLED_BIT |
        VK_IMAGE_USAGE_STORAGE_BIT;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceSurfaceCapabilities2KHR(
        VkPhysicalDevice physicalDevice, const VkPhysicalDeviceSurfaceInfo2KHR *pSurfaceInfo,
        VkSurfaceCapabilities2KHR *pSurfaceCapabilities) {
    if (!pSurfaceInfo || !pSurfaceCapabilities) return VK_ERROR_UNKNOWN;
    VkResult vr = icd_GetPhysicalDeviceSurfaceCapabilitiesKHR(
        physicalDevice, pSurfaceInfo->surface, &pSurfaceCapabilities->surfaceCapabilities);
    for (VkBaseOutStructure *p = (VkBaseOutStructure *)pSurfaceCapabilities->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_SHARED_PRESENT_SURFACE_CAPABILITIES_KHR) {
            VkSharedPresentSurfaceCapabilitiesKHR *sp = (VkSharedPresentSurfaceCapabilitiesKHR *)p;
            sp->sharedPresentSupportedUsageFlags = 0u;
        }
    }
    return vr;
}

static const VkSurfaceFormatKHR g_wsi_surface_formats[] = {
    { VK_FORMAT_B8G8R8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
    { VK_FORMAT_B8G8R8A8_SRGB,  VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
    { VK_FORMAT_R8G8B8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
    { VK_FORMAT_R8G8B8A8_SRGB,  VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
};
#define WSI_SURFACE_FORMATS_COUNT (4u)

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceSurfaceFormatsKHR(
        VkPhysicalDevice physicalDevice, VkSurfaceKHR surface,
        uint32_t *pSurfaceFormatCount, VkSurfaceFormatKHR *pSurfaceFormats) {
    (void)physicalDevice;
    (void)surface;
    if (!pSurfaceFormatCount) return VK_ERROR_UNKNOWN;
    if (!pSurfaceFormats) {
        *pSurfaceFormatCount = WSI_SURFACE_FORMATS_COUNT;
        return VK_SUCCESS;
    }
    uint32_t copy = (*pSurfaceFormatCount < WSI_SURFACE_FORMATS_COUNT)
                        ? *pSurfaceFormatCount : WSI_SURFACE_FORMATS_COUNT;
    memcpy(pSurfaceFormats, g_wsi_surface_formats, (size_t)copy * sizeof(VkSurfaceFormatKHR));
    *pSurfaceFormatCount = copy;
    return (copy < WSI_SURFACE_FORMATS_COUNT) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceSurfaceFormats2KHR(
        VkPhysicalDevice physicalDevice, const VkPhysicalDeviceSurfaceInfo2KHR *pSurfaceInfo,
        uint32_t *pSurfaceFormatCount, VkSurfaceFormat2KHR *pSurfaceFormats) {
    (void)physicalDevice;
    (void)pSurfaceInfo;
    if (!pSurfaceFormatCount) return VK_ERROR_UNKNOWN;
    if (!pSurfaceFormats) {
        *pSurfaceFormatCount = WSI_SURFACE_FORMATS_COUNT;
        return VK_SUCCESS;
    }
    uint32_t copy = (*pSurfaceFormatCount < WSI_SURFACE_FORMATS_COUNT)
                        ? *pSurfaceFormatCount : WSI_SURFACE_FORMATS_COUNT;
    for (uint32_t i = 0u; i < copy; ++i) {
        pSurfaceFormats[i].surfaceFormat = g_wsi_surface_formats[i];
    }
    *pSurfaceFormatCount = copy;
    return (copy < WSI_SURFACE_FORMATS_COUNT) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetPhysicalDeviceSurfacePresentModesKHR(
        VkPhysicalDevice physicalDevice, VkSurfaceKHR surface,
        uint32_t *pPresentModeCount, VkPresentModeKHR *pPresentModes) {
    (void)physicalDevice;
    (void)surface;
    static const VkPresentModeKHR modes[] = {
        VK_PRESENT_MODE_FIFO_KHR,
        VK_PRESENT_MODE_IMMEDIATE_KHR,
    };
    const uint32_t n = 2u;
    if (!pPresentModeCount) return VK_ERROR_UNKNOWN;
    if (!pPresentModes) {
        *pPresentModeCount = n;
        return VK_SUCCESS;
    }
    uint32_t copy = (*pPresentModeCount < n) ? *pPresentModeCount : n;
    memcpy(pPresentModes, modes, (size_t)copy * sizeof(VkPresentModeKHR));
    *pPresentModeCount = copy;
    return (copy < n) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetDeviceGroupPresentCapabilitiesKHR(
        VkDevice device, VkDeviceGroupPresentCapabilitiesKHR *pDeviceGroupPresentCapabilities) {
    (void)device;
    if (!pDeviceGroupPresentCapabilities) return VK_ERROR_UNKNOWN;
    memset(pDeviceGroupPresentCapabilities->presentMask, 0, sizeof(pDeviceGroupPresentCapabilities->presentMask));
    pDeviceGroupPresentCapabilities->presentMask[0] = 1u;
    pDeviceGroupPresentCapabilities->modes = VK_DEVICE_GROUP_PRESENT_MODE_LOCAL_BIT_KHR;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetDeviceGroupSurfacePresentModesKHR(
        VkDevice device, VkSurfaceKHR surface, VkDeviceGroupPresentModeFlagsKHR *pModes) {
    (void)device;
    (void)surface;
    if (pModes) *pModes = VK_DEVICE_GROUP_PRESENT_MODE_LOCAL_BIT_KHR;
    return VK_SUCCESS;
}

/* -------------------------------------------------------------------------
 * VK_KHR_swapchain entrypoints
 * ------------------------------------------------------------------------- */
static void wsi_destroy_swapchain_resources(IcdSwapchain *sc) {
    if (!sc) return;
    IcdDevice *dev = sc->dev;
    if (sc->readback_fence != VK_NULL_HANDLE) {
        icd_DestroyFence((VkDevice)dev, sc->readback_fence, NULL);
        sc->readback_fence = VK_NULL_HANDLE;
    }
    if (sc->readback_cb != VK_NULL_HANDLE && sc->cmd_pool != VK_NULL_HANDLE) {
        icd_FreeCommandBuffers((VkDevice)dev, sc->cmd_pool, 1u, &sc->readback_cb);
        sc->readback_cb = VK_NULL_HANDLE;
    }
    if (sc->cmd_pool != VK_NULL_HANDLE) {
        icd_DestroyCommandPool((VkDevice)dev, sc->cmd_pool, NULL);
        sc->cmd_pool = VK_NULL_HANDLE;
    }
    for (uint32_t i = 0u; i < sc->image_count; ++i) {
        IcdSwapchainImage *im = &sc->images[i];
        if (im->wl_buffer && g_wl.loaded) {
            g_wl.proxy_marshal((struct wl_proxy *)im->wl_buffer, WL_BUFFER_DESTROY_OP);
            g_wl.proxy_destroy((struct wl_proxy *)im->wl_buffer);
            im->wl_buffer = NULL;
        }
        if (im->shm_pixels) {
            if (im->shm_is_mmap) {
                munmap(im->shm_pixels, im->shm_size);
            } else {
                free(im->shm_pixels);
            }
            im->shm_pixels = NULL;
        }
        if (im->staging_buf != VK_NULL_HANDLE) {
            icd_DestroyBuffer((VkDevice)dev, im->staging_buf, NULL);
            im->staging_buf = VK_NULL_HANDLE;
        }
        if (im->staging_mem != VK_NULL_HANDLE) {
            icd_FreeMemory((VkDevice)dev, im->staging_mem, NULL);
            im->staging_mem = VK_NULL_HANDLE;
        }
        if (im->image != VK_NULL_HANDLE) {
            icd_DestroyImage((VkDevice)dev, im->image, NULL);
            im->image = VK_NULL_HANDLE;
        }
        if (im->image_mem != VK_NULL_HANDLE) {
            icd_FreeMemory((VkDevice)dev, im->image_mem, NULL);
            im->image_mem = VK_NULL_HANDLE;
        }
    }
    if (sc->wl_active) {
        wsi_wl_state_destroy(&sc->wl);
        sc->wl_active = false;
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateSwapchainKHR(
        VkDevice device, const VkSwapchainCreateInfoKHR *pCreateInfo,
        const VkAllocationCallbacks *pAllocator, VkSwapchainKHR *pSwapchain) {
    (void)pAllocator;
    IcdDevice *dev = (IcdDevice *)device;
    if (!dev || !pCreateInfo || !pSwapchain) return VK_ERROR_INITIALIZATION_FAILED;
    if (dev->inst->lost) return VK_ERROR_DEVICE_LOST;

    uint32_t width = pCreateInfo->imageExtent.width;
    uint32_t height = pCreateInfo->imageExtent.height;
    if (width == 0u || height == 0u || width > 8192u || height > 8192u) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    uint32_t img_count = pCreateInfo->minImageCount;
    if (img_count < 2u) img_count = 2u;
    if (img_count > ICD_SWAPCHAIN_MAX_IMGS) img_count = ICD_SWAPCHAIN_MAX_IMGS;

    IcdSwapchain *sc = (IcdSwapchain *)calloc(1u, sizeof(IcdSwapchain));
    if (!sc) return VK_ERROR_OUT_OF_HOST_MEMORY;
    sc->dev = dev;
    /* Khronos Loader ICD interface v3+ allocates VkIcdSurfaceWayland directly and never calls
     * icd_CreateWaylandSurfaceKHR. Read VkIcdSurfaceBase->platform and bind wl_shm on our own
     * private wl_event_queue directly from the Loader-owned VkIcdSurfaceWayland struct. */
    if (pCreateInfo->surface != VK_NULL_HANDLE) {
        const VkIcdSurfaceBase *base = (const VkIcdSurfaceBase *)(uintptr_t)pCreateInfo->surface;
        if (base->platform == VK_ICD_WSI_PLATFORM_WAYLAND) {
            const VkIcdSurfaceWayland *wls = (const VkIcdSurfaceWayland *)base;
            if (wls->display && wls->surface) {
                sc->wl_active = wsi_wl_state_init(&sc->wl, wls->display, wls->surface);
            }
        }
    }
    sc->width = width;
    sc->height = height;
    sc->format = pCreateInfo->imageFormat;
    sc->needs_rb_swap = (sc->format == VK_FORMAT_R8G8B8A8_UNORM ||
                         sc->format == VK_FORMAT_R8G8B8A8_SRGB);
    bool want_opaque = (pCreateInfo->compositeAlpha == VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
                       || (pCreateInfo->compositeAlpha == VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR);
    sc->force_opaque_alpha = want_opaque;
    if (want_opaque) {
        sc->wl_shm_format = (sc->wl_active && sc->wl.has_xrgb8888)
                                ? WL_SHM_FORMAT_XRGB8888 : WL_SHM_FORMAT_ARGB8888;
    } else {
        sc->wl_shm_format = (sc->wl_active && sc->wl.has_argb8888)
                                ? WL_SHM_FORMAT_ARGB8888 : WL_SHM_FORMAT_XRGB8888;
    }
    sc->image_count = img_count;
    sc->cmd_pool_qf = dev->primary_qf;
    pthread_mutex_init(&sc->lock, NULL);

    VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    VkResult vr = icd_CreateFence(device, &fci, NULL, &sc->readback_fence);
    if (vr != VK_SUCCESS) {
        pthread_mutex_destroy(&sc->lock);
        free(sc);
        return vr;
    }

    uint64_t staging_sz = (uint64_t)width * (uint64_t)height * 4u;
    uint32_t stride = width * 4u;

    for (uint32_t i = 0u; i < img_count; ++i) {
        IcdSwapchainImage *im = &sc->images[i];
        im->staging_size = staging_sz;

        /* 1. Host VkImage (+ TRANSFER_SRC_BIT for readback) */
        VkImageCreateInfo ici = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
            .imageType = VK_IMAGE_TYPE_2D,
            .format = pCreateInfo->imageFormat,
            .extent = { width, height, 1u },
            .mipLevels = 1u,
            .arrayLayers = pCreateInfo->imageArrayLayers ? pCreateInfo->imageArrayLayers : 1u,
            .samples = VK_SAMPLE_COUNT_1_BIT,
            .tiling = VK_IMAGE_TILING_OPTIMAL,
            .usage = pCreateInfo->imageUsage | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
            .sharingMode = pCreateInfo->imageSharingMode,
            .queueFamilyIndexCount = pCreateInfo->queueFamilyIndexCount,
            .pQueueFamilyIndices = pCreateInfo->pQueueFamilyIndices,
            .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        };
        vr = icd_CreateImage(device, &ici, NULL, &im->image);
        if (vr != VK_SUCCESS) goto fail;

        VkMemoryRequirements imr;
        icd_GetImageMemoryRequirements(device, im->image, &imr);
        uint32_t img_mt = wsi_find_mem_type(
            &dev->phys->mem_props, imr.memoryTypeBits, 0u, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        VkMemoryAllocateInfo imai = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            .allocationSize = imr.size ? imr.size : staging_sz,
            .memoryTypeIndex = img_mt,
        };
        vr = icd_AllocateMemory(device, &imai, NULL, &im->image_mem);
        if (vr != VK_SUCCESS) goto fail;
        vr = icd_BindImageMemory(device, im->image, im->image_mem, 0u);
        if (vr != VK_SUCCESS) goto fail;

        /* 2. Host staging VkBuffer (TRANSFER_DST + HOST_VISIBLE | HOST_COHERENT) */
        VkBufferCreateInfo bci = {
            .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
            .size = staging_sz,
            .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT,
            .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
        };
        vr = icd_CreateBuffer(device, &bci, NULL, &im->staging_buf);
        if (vr != VK_SUCCESS) goto fail;

        VkMemoryRequirements bmr;
        icd_GetBufferMemoryRequirements(device, im->staging_buf, &bmr);
        uint32_t buf_mt = wsi_find_mem_type(
            &dev->phys->mem_props, bmr.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        VkMemoryAllocateInfo bmai = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            .allocationSize = (bmr.size >= staging_sz) ? bmr.size : staging_sz,
            .memoryTypeIndex = buf_mt,
        };
        vr = icd_AllocateMemory(device, &bmai, NULL, &im->staging_mem);
        if (vr != VK_SUCCESS) goto fail;
        vr = icd_BindBufferMemory(device, im->staging_buf, im->staging_mem, 0u);
        if (vr != VK_SUCCESS) goto fail;

        /* 3. Guest memfd + mmap + wl_shm wl_buffer (when real Wayland surface has wl_shm) */
        im->shm_size = (size_t)staging_sz;
        if (sc->wl_active && sc->wl.wl_shm && g_wl.loaded) {
            int fd = wsi_create_shm_fd(im->shm_size);
            if (fd < 0) {
                vr = VK_ERROR_OUT_OF_HOST_MEMORY;
                goto fail;
            }
            void *map = mmap(NULL, im->shm_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
            if (map == MAP_FAILED) {
                close(fd);
                vr = VK_ERROR_OUT_OF_HOST_MEMORY;
                goto fail;
            }
            im->shm_pixels = (uint8_t *)map;
            im->shm_is_mmap = true;

            struct wl_proxy *pool = g_wl.proxy_marshal_constructor(
                (struct wl_proxy *)sc->wl.wl_shm, WL_SHM_CREATE_POOL_OP,
                g_wl.shm_pool_interface, NULL, (int32_t)fd, (int32_t)im->shm_size);
            close(fd);
            if (!pool) {
                vr = VK_ERROR_SURFACE_LOST_KHR;
                goto fail;
            }
            struct wl_proxy *wbuf = g_wl.proxy_marshal_constructor(
                pool, WL_SHM_POOL_CREATE_BUFFER_OP,
                g_wl.buffer_interface, NULL,
                (int32_t)0, (int32_t)width, (int32_t)height, (int32_t)stride,
                sc->wl_shm_format);
            g_wl.proxy_marshal(pool, WL_SHM_POOL_DESTROY_OP);
            g_wl.proxy_destroy(pool);
            if (!wbuf) {
                vr = VK_ERROR_SURFACE_LOST_KHR;
                goto fail;
            }
            im->wl_buffer = (struct wl_buffer *)wbuf;
            (void)g_wl.proxy_add_listener(wbuf, (void (**)(void))&g_wsi_buffer_listener, im);
        } else {
            im->shm_pixels = (uint8_t *)calloc(1u, im->shm_size);
            if (!im->shm_pixels) {
                vr = VK_ERROR_OUT_OF_HOST_MEMORY;
                goto fail;
            }
            im->shm_is_mmap = false;
        }
    }

    if (g_icd_debug) {
        fprintf(stderr, "[orchestella-vk-icd] CreateSwapchain %ux%u fmt=%u imgs=%u wl_active=%d shm_fmt=%u\n",
                width, height, (unsigned)sc->format, img_count, (int)sc->wl_active, sc->wl_shm_format);
    }
    *pSwapchain = (VkSwapchainKHR)(uintptr_t)sc;
    return VK_SUCCESS;

fail:
    wsi_destroy_swapchain_resources(sc);
    pthread_mutex_destroy(&sc->lock);
    free(sc);
    return vr;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroySwapchainKHR(
        VkDevice device, VkSwapchainKHR swapchain, const VkAllocationCallbacks *pAllocator) {
    (void)device;
    (void)pAllocator;
    if (swapchain == VK_NULL_HANDLE) return;
    IcdSwapchain *sc = (IcdSwapchain *)(uintptr_t)swapchain;
    wsi_destroy_swapchain_resources(sc);
    pthread_mutex_destroy(&sc->lock);
    free(sc);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_GetSwapchainImagesKHR(
        VkDevice device, VkSwapchainKHR swapchain,
        uint32_t *pSwapchainImageCount, VkImage *pSwapchainImages) {
    (void)device;
    IcdSwapchain *sc = (IcdSwapchain *)(uintptr_t)swapchain;
    if (!sc || !pSwapchainImageCount) return VK_ERROR_UNKNOWN;
    if (!pSwapchainImages) {
        *pSwapchainImageCount = sc->image_count;
        return VK_SUCCESS;
    }
    uint32_t copy = (*pSwapchainImageCount < sc->image_count) ? *pSwapchainImageCount : sc->image_count;
    for (uint32_t i = 0u; i < copy; ++i) {
        pSwapchainImages[i] = sc->images[i].image;
    }
    *pSwapchainImageCount = copy;
    return (copy < sc->image_count) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_AcquireNextImageKHR(
        VkDevice device, VkSwapchainKHR swapchain, uint64_t timeout,
        VkSemaphore semaphore, VkFence fence, uint32_t *pImageIndex) {
    (void)timeout;
    IcdDevice *dev = (IcdDevice *)device;
    IcdSwapchain *sc = (IcdSwapchain *)(uintptr_t)swapchain;
    if (!dev || !sc || !pImageIndex) return VK_ERROR_UNKNOWN;
    if (dev->inst->lost) return VK_ERROR_DEVICE_LOST;

    pthread_mutex_lock(&sc->lock);
    if (sc->wl_active && sc->wl.wl_queue && g_wl.loaded) {
        (void)g_wl.display_dispatch_queue_pending(sc->wl.display, sc->wl.wl_queue);
    }
    uint32_t chosen = sc->next_acquire_idx;
    for (uint32_t k = 0u; k < sc->image_count; ++k) {
        uint32_t idx = (sc->next_acquire_idx + k) % sc->image_count;
        if (!sc->images[idx].wl_busy) {
            chosen = idx;
            break;
        }
    }
    sc->next_acquire_idx = (chosen + 1u) % sc->image_count;
    *pImageIndex = chosen;
    pthread_mutex_unlock(&sc->lock);

    /* Signal Host semaphore and/or fence via an empty OP_QUEUE_SUBMIT so subsequent
     * vkQueueSubmit calls waiting on them never deadlock on the Host GPU! */
    if (semaphore != VK_NULL_HANDLE || fence != VK_NULL_HANDLE) {
        IcdQueue *q = wsi_get_device_queue(dev);
        if (!q) return VK_ERROR_DEVICE_LOST;
        VkSubmitInfo si = {
            .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
            .signalSemaphoreCount = (semaphore != VK_NULL_HANDLE) ? 1u : 0u,
            .pSignalSemaphores = (semaphore != VK_NULL_HANDLE) ? &semaphore : NULL,
        };
        VkResult vr = icd_QueueSubmit((VkQueue)q, (semaphore != VK_NULL_HANDLE) ? 1u : 0u,
                                      (semaphore != VK_NULL_HANDLE) ? &si : NULL, fence);
        if (vr != VK_SUCCESS) return vr;
    }
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_AcquireNextImage2KHR(
        VkDevice device, const VkAcquireNextImageInfoKHR *pAcquireInfo, uint32_t *pImageIndex) {
    if (!pAcquireInfo) return VK_ERROR_UNKNOWN;
    return icd_AcquireNextImageKHR(
        device, pAcquireInfo->swapchain, pAcquireInfo->timeout,
        pAcquireInfo->semaphore, pAcquireInfo->fence, pImageIndex);
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_QueuePresentKHR(
        VkQueue queue, const VkPresentInfoKHR *pPresentInfo) {
    IcdQueue *q = (IcdQueue *)queue;
    if (!q || !q->dev || !pPresentInfo) return VK_ERROR_UNKNOWN;
    IcdDevice *dev = q->dev;
    if (dev->inst->lost) return VK_ERROR_DEVICE_LOST;
    if (pPresentInfo->swapchainCount == 0u) return VK_SUCCESS;

    VkResult overall = VK_SUCCESS;
    for (uint32_t i = 0u; i < pPresentInfo->swapchainCount; ++i) {
        IcdSwapchain *sc = (IcdSwapchain *)(uintptr_t)pPresentInfo->pSwapchains[i];
        uint32_t img_idx = pPresentInfo->pImageIndices[i];
        if (!sc || img_idx >= sc->image_count) {
            if (pPresentInfo->pResults) pPresentInfo->pResults[i] = VK_ERROR_OUT_OF_DATE_KHR;
            overall = VK_ERROR_OUT_OF_DATE_KHR;
            continue;
        }

        pthread_mutex_lock(&sc->lock);
        IcdSwapchainImage *im = &sc->images[img_idx];
        VkResult vr = wsi_ensure_readback_cmd(sc, q->qf);
        if (vr == VK_SUCCESS) {
            vr = icd_ResetCommandBuffer(sc->readback_cb, 0u);
        }
        if (vr == VK_SUCCESS) {
            VkCommandBufferBeginInfo bi = {
                .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
            };
            vr = icd_BeginCommandBuffer(sc->readback_cb, &bi);
        }
        if (vr == VK_SUCCESS) {
            /* Barrier 1: PRESENT_SRC_KHR (sanitized to TRANSFER_SRC_OPTIMAL) -> TRANSFER_SRC_OPTIMAL */
            VkImageMemoryBarrier imb = {
                .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
                .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT,
                .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
                .oldLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .image = im->image,
                .subresourceRange = {
                    .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT,
                    .baseMipLevel = 0u, .levelCount = 1u,
                    .baseArrayLayer = 0u, .layerCount = 1u,
                },
            };
            icd_CmdPipelineBarrier(sc->readback_cb,
                                   VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                                   VK_PIPELINE_STAGE_TRANSFER_BIT,
                                   0u, 0u, NULL, 0u, NULL, 1u, &imb);

            VkBufferImageCopy region = {
                .bufferOffset = 0u,
                .bufferRowLength = 0u,
                .bufferImageHeight = 0u,
                .imageSubresource = {
                    .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT,
                    .mipLevel = 0u, .baseArrayLayer = 0u, .layerCount = 1u,
                },
                .imageOffset = { 0, 0, 0 },
                .imageExtent = { sc->width, sc->height, 1u },
            };
            icd_CmdCopyImageToBuffer(sc->readback_cb, im->image,
                                     VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                     im->staging_buf, 1u, &region);

            /* Barrier 2: ensure staging buffer transfer writes are visible to Host CPU read
             * and keep image in PRESENT_SRC_KHR (sanitized to TRANSFER_SRC_OPTIMAL) */
            VkBufferMemoryBarrier bmb = {
                .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
                .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
                .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
                .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .buffer = im->staging_buf,
                .offset = 0u,
                .size = VK_WHOLE_SIZE,
            };
            icd_CmdPipelineBarrier(sc->readback_cb,
                                   VK_PIPELINE_STAGE_TRANSFER_BIT,
                                   VK_PIPELINE_STAGE_HOST_BIT,
                                   0u, 0u, NULL, 1u, &bmb, 0u, NULL);

            vr = icd_EndCommandBuffer(sc->readback_cb);
        }

        if (vr == VK_SUCCESS) {
            vr = icd_ResetFences((VkDevice)dev, 1u, &sc->readback_fence);
        }
        if (vr == VK_SUCCESS) {
            uint32_t wcnt = (i == 0u) ? pPresentInfo->waitSemaphoreCount : 0u;
            VkPipelineStageFlags wstages[VKREM_MAX_SEMAPHORES];
            if (wcnt > VKREM_MAX_SEMAPHORES) wcnt = VKREM_MAX_SEMAPHORES;
            for (uint32_t w = 0u; w < wcnt; ++w) {
                wstages[w] = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
            }
            VkSubmitInfo si = {
                .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
                .waitSemaphoreCount = wcnt,
                .pWaitSemaphores = wcnt ? pPresentInfo->pWaitSemaphores : NULL,
                .pWaitDstStageMask = wcnt ? wstages : NULL,
                .commandBufferCount = 1u,
                .pCommandBuffers = &sc->readback_cb,
            };
            vr = icd_QueueSubmit(queue, 1u, &si, sc->readback_fence);
        }
        if (vr == VK_SUCCESS) {
            vr = icd_WaitForFences((VkDevice)dev, 1u, &sc->readback_fence, VK_TRUE, UINT64_MAX);
        }
        if (vr == VK_SUCCESS && im->shm_pixels) {
            vr = mem_read_into_dst(dev, (uint64_t)im->staging_mem, 0u, im->staging_size, im->shm_pixels);
        }
        if (vr == VK_SUCCESS && im->shm_pixels) {
            if (sc->needs_rb_swap) {
                wsi_swap_rb_inplace(im->shm_pixels, sc->width, sc->height, sc->force_opaque_alpha);
            } else if (sc->force_opaque_alpha && sc->wl_shm_format == WL_SHM_FORMAT_ARGB8888) {
                wsi_force_opaque_inplace(im->shm_pixels, sc->width, sc->height);
            }
        }
        if (vr != VK_SUCCESS && g_icd_debug) {
            fprintf(stderr, "[orchestella-vk-icd] QueuePresent failed vr=%d wl_active=%d img=%u\n",
                    (int)vr, (int)sc->wl_active, img_idx);
        }
        if (vr == VK_SUCCESS && im->wl_buffer && sc->wl_active && sc->wl.surface && g_wl.loaded) {
            im->wl_busy = true;
            struct wl_proxy *ws = (struct wl_proxy *)sc->wl.surface;
            g_wl.proxy_marshal(ws, WL_SURFACE_ATTACH_OP, im->wl_buffer, (int32_t)0, (int32_t)0);
            if (g_wl.proxy_get_version(ws) >= 4u) {
                g_wl.proxy_marshal(ws, WL_SURFACE_DAMAGE_BUFFER_OP,
                                   (int32_t)0, (int32_t)0, (int32_t)sc->width, (int32_t)sc->height);
            } else {
                g_wl.proxy_marshal(ws, WL_SURFACE_DAMAGE_OP,
                                   (int32_t)0, (int32_t)0, (int32_t)sc->width, (int32_t)sc->height);
            }
            g_wl.proxy_marshal(ws, WL_SURFACE_COMMIT_OP);
            (void)g_wl.display_flush(sc->wl.display);
        }
        pthread_mutex_unlock(&sc->lock);

        if (pPresentInfo->pResults) pPresentInfo->pResults[i] = vr;
        if (vr != VK_SUCCESS && overall == VK_SUCCESS) overall = vr;
    }
    return overall;
}
